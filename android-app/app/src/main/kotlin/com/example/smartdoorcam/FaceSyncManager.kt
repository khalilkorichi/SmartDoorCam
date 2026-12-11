package com.example.smartdoorcam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.max
import kotlin.math.round

data class FaceSyncStatus(
    val syncing: Boolean = false,
    val lastSyncedLabel: String = "محفوظة بأمان على الهاتف",
    val syncedWithPc: Boolean = false
)

data class CloudFaceSyncStatus(
    val busy: Boolean = false,
    val hasPassphrase: Boolean = false,
    val passphraseTag: String = "",
    val lastActionLabel: String = "غير مزامن سحابياً بعد",
    val lastError: String = "",
    val lastSyncedFaceCount: Int = 0,
    val lastVaultSizeKb: Int = 0,
    val vaultReady: Boolean = false
)

/**
 * Shared built-in and custom relationship roles for FacesPage, EventsPage, and Notifications.
 * Pure JVM + Android compatible so role sanitization, filtering, and event extraction are unit-tested.
 */
object FaceRoles {
    val BUILTIN_ROLES: List<String> = listOf(
        "عائلة",
        "موثوق",
        "ضيف",
        "جار",
        "توصيل / خدمات"
    )
    const val CUSTOM_ROLE_OPTION = "علاقة مخصصة"
    const val MAX_ROLE_LENGTH = 24

    fun isBuiltIn(role: String): Boolean = role.trim() in BUILTIN_ROLES

    fun sanitizeRole(raw: String): String {
        val cleaned = stripEmojis(raw)
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(MAX_ROLE_LENGTH)
            .trim()
        return cleaned.ifBlank { "عائلة" }
    }

    /** Returns ["الكل"] + all 5 built-in roles + any distinct user-created custom roles saved on faces. */
    fun collectFilterRoles(faces: List<FaceItem>): List<String> {
        val out = ArrayList<String>(BUILTIN_ROLES.size + 4)
        out.add("الكل")
        out.addAll(BUILTIN_ROLES)
        for (f in faces) {
            val r = f.role.trim()
            if (r.isNotBlank() && r !in out) out.add(r)
        }
        return out
    }

    /** Extracts the person's relationship role tag from a `face_known` event title/details, e.g. "تم التعرف على: أحمد (جار)". */
    fun extractRoleFromKnownEvent(event: DoorEventItem): String? {
        if (event.kind != "face_known") return null
        val match = Regex("\\(([^()]{1,32})\\)").findAll(event.title).lastOrNull()
            ?: Regex("\\(([^()]{1,32})\\)").findAll(event.details).firstOrNull { m ->
                val v = m.groupValues[1].trim()
                !v.startsWith("تطابق") && !v.endsWith("%")
            }
        val raw = match?.groupValues?.getOrNull(1)?.trim().orEmpty()
        if (raw.isBlank() || raw.startsWith("تطابق") || raw.endsWith("%")) return null
        return raw
    }

    /** Collects distinct roles present across `face_known` events for EventsPage role filtering. */
    fun collectEventRoleFilters(events: List<DoorEventItem>): List<String> {
        val found = LinkedHashSet<String>()
        for (ev in events) {
            val r = extractRoleFromKnownEvent(ev)
            if (!r.isNullOrBlank()) found.add(r)
        }
        if (found.isEmpty()) return emptyList()
        return listOf("الكل") + found.toList()
    }
}

data class IncomingFacePayload(
    val record: LocalFaceRecord,
    val imageB64: String? = null
)

data class FaceMergeSummary(
    val mergedRecords: List<LocalFaceRecord>,
    val addedCount: Int,
    val updatedCount: Int,
    val anglesAddedCount: Int,
    val skippedCount: Int,
    val imagesToWrite: Map<String, String>,
    val filesToDelete: Set<String>
)

data class DecryptedFaceBundleResult(
    val ok: Boolean,
    val payloads: List<IncomingFacePayload> = emptyList(),
    val errorMessage: String = ""
)

/**
 * Pure JVM + Android face transfer serialization, PIN bundle encryption/decryption, and multi-angle merge engine.
 * Zero Android framework dependency so the exact production bundle/merge code runs inside JVM unit tests!
 */
object FaceTransferEngine {
    const val BUNDLE_PREFIX_V3 = "SDCF3:"
    const val BUNDLE_PREFIX_V2 = "SDCF2:"
    const val BUNDLE_PREFIX_V1 = "SDCF1:"

    /** Unlimited sample storage per person (no 30-photo ceiling). */
    const val UNLIMITED_SAMPLES = Int.MAX_VALUE
    const val MAX_FACE_SAMPLES = UNLIMITED_SAMPLES
    const val MAX_EXTRA_EMBEDDINGS = UNLIMITED_SAMPLES
    /** Suggested visual target where learning saturates smoothly toward 100%. */
    const val RECOMMENDED_FACE_SAMPLES = 30
    const val DUPLICATE_COSINE_THRESHOLD = 0.96f
    const val DEFAULT_SAMPLE_QUALITY = 55f

    /** Normalizes Arabic/Latin names so matching persons across phones merge cleanly instead of duplicating. */
    fun normalizePersonName(raw: String): String {
        val trimmed = raw.trim().lowercase(Locale.ROOT)
        if (trimmed.isEmpty()) return ""
        val sb = StringBuilder(trimmed.length)
        var prevSpace = false
        for (ch in trimmed) {
            if (ch.isWhitespace()) {
                if (!prevSpace && sb.isNotEmpty()) {
                    sb.append(' ')
                    prevSpace = true
                }
                continue
            }
            // Strip Arabic diacritics (Tashkeel) and Tatweel
            if (ch in '\u064B'..'\u065F' || ch == '\u0670' || ch == '\u0640') continue
            prevSpace = false
            val mapped = when (ch) {
                'أ', 'إ', 'آ', 'ٱ' -> 'ا'
                'ى' -> 'ي'
                'ة' -> 'ه'
                else -> ch
            }
            sb.append(mapped)
        }
        return sb.toString().trim()
    }

    fun cosineSimilarityPure(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var dot = 0f
        for (i in a.indices) dot += a[i] * b[i]
        return dot
    }

    data class MergedEmbeddingsResult(
        val primary: FloatArray?,
        val extras: List<FloatArray>,
        val qualities: List<Float>,
        val addedCount: Int,
        val duplicateSkippedCount: Int
    )

    /**
     * Merges incoming face embeddings + qualities into existing samples with automatic duplicate filtering
     * (`cosine > duplicateThreshold`, default 0.96) up to `maxTotal` (default 30 samples per person).
     */
    fun mergeEmbeddingsDeduplicated(
        existingPrimary: FloatArray?,
        existingExtras: List<FloatArray>,
        existingQualities: List<Float>,
        incomingEmbeddings: List<FloatArray>,
        incomingQualities: List<Float> = emptyList(),
        maxTotal: Int = MAX_FACE_SAMPLES,
        duplicateThreshold: Float = DUPLICATE_COSINE_THRESHOLD
    ): MergedEmbeddingsResult {
        val kept = mutableListOf<FloatArray>()
        val keptQuals = mutableListOf<Float>()

        val initialAll = buildList {
            if (existingPrimary != null && existingPrimary.size == 128) add(existingPrimary)
            for (e in existingExtras) {
                if (e.size == 128) add(e)
            }
        }
        for (idx in initialAll.indices) {
            if (kept.size >= maxTotal) break
            kept.add(initialAll[idx])
            keptQuals.add(existingQualities.getOrElse(idx) { DEFAULT_SAMPLE_QUALITY })
        }

        var added = 0
        var dupSkipped = 0
        for (idx in incomingEmbeddings.indices) {
            val cand = incomingEmbeddings[idx]
            if (cand.size != 128) continue
            val isDup = kept.any { prev -> cosineSimilarityPure(prev, cand) > duplicateThreshold }
            if (isDup) {
                dupSkipped++
                continue
            }
            if (kept.size >= maxTotal) {
                // If already at capacity (30), replace the weakest sample ONLY if candidate has higher quality
                val candQ = incomingQualities.getOrElse(idx) { DEFAULT_SAMPLE_QUALITY }
                var minIdx = -1
                var minQ = candQ
                for (k in 1 until keptQuals.size) { // keep index 0 (primary thumbnail sample) stable
                    if (keptQuals[k] < minQ - 5f) {
                        minQ = keptQuals[k]
                        minIdx = k
                    }
                }
                if (minIdx >= 1) {
                    kept[minIdx] = cand
                    keptQuals[minIdx] = candQ
                    added++
                }
                continue
            }
            kept.add(cand)
            keptQuals.add(incomingQualities.getOrElse(idx) { DEFAULT_SAMPLE_QUALITY })
            added++
        }

        val primary = kept.firstOrNull()
        val extras = if (kept.size > 1) kept.subList(1, kept.size).toList() else emptyList()
        return MergedEmbeddingsResult(
            primary = primary,
            extras = extras,
            qualities = keptQuals.toList(),
            addedCount = added,
            duplicateSkippedCount = dupSkipped
        )
    }

    /**
     * Unified non-destructive merge for BOTH explicit PIN imports (`isExplicitPinImport = true`)
     * and background PC LAN sync (`isExplicitPinImport = false`).
     * - Matches by `id` first, then (for active faces) by normalized `name` to avoid duplicate profiles.
     * - Unions multi-angle embeddings with >0.96 duplicate filtering up to 30 samples so PC sync never strips angles.
     * - Explicit PIN imports restore previously tombstoned faces and merge angles regardless of clock skew.
     */
    fun mergeFaces(
        existing: List<LocalFaceRecord>,
        incoming: List<IncomingFacePayload>,
        isExplicitPinImport: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): FaceMergeSummary {
        val records = existing.toMutableList()
        val imagesToWrite = LinkedHashMap<String, String>()
        val filesToDelete = LinkedHashSet<String>()
        var addedCount = 0
        var updatedCount = 0
        var anglesAddedCount = 0
        var skippedCount = 0

        for (payload in incoming) {
            val inc = payload.record
            val cleanName = inc.name.trim()
            if (isExplicitPinImport && (inc.deleted || cleanName.isBlank())) {
                skippedCount++
                continue
            }

            // 1) Match by ID first; 2) For active records, match existing active record by normalized name
            val byIdIdx = records.indexOfFirst { it.id == inc.id }
            val incNormName = normalizePersonName(cleanName)
            val matchIdx = when {
                byIdIdx >= 0 -> byIdIdx
                !inc.deleted && incNormName.isNotEmpty() -> records.indexOfFirst {
                    !it.deleted && normalizePersonName(it.name) == incNormName
                }
                else -> -1
            }

            if (matchIdx < 0) {
                // Brand-new face record
                val safeId = inc.id.ifBlank { UUID.randomUUID().toString() }
                val imgFile = sanitizeImageFilename(inc.imageFile, safeId)
                val deduped = mergeEmbeddingsDeduplicated(
                    existingPrimary = null,
                    existingExtras = emptyList(),
                    existingQualities = emptyList(),
                    incomingEmbeddings = inc.allEmbeddings(),
                    incomingQualities = inc.sampleQualities
                )
                val newRec = inc.copy(
                    id = safeId,
                    name = cleanName,
                    role = inc.role.trim().ifBlank { "عائلة" },
                    imageFile = imgFile,
                    updatedAt = if (isExplicitPinImport) max(inc.updatedAt, nowMs) else inc.updatedAt,
                    embedding = deduped.primary,
                    extraEmbeddings = deduped.extras,
                    sampleQualities = deduped.qualities
                )
                records.add(0, newRec)
                if (!inc.deleted) {
                    addedCount++
                    if (!payload.imageB64.isNullOrBlank()) {
                        imagesToWrite[imgFile] = payload.imageB64
                    }
                }
                continue
            }

            val ex = records[matchIdx]

            // Handle deletion tombstones ONLY during PC LAN sync (explicit PIN imports never delete local faces)
            if (inc.deleted && !isExplicitPinImport) {
                if (inc.updatedAt > ex.updatedAt && !ex.deleted) {
                    records[matchIdx] = ex.copy(deleted = true, updatedAt = inc.updatedAt)
                    if (ex.imageFile.isNotBlank()) filesToDelete.add(ex.imageFile)
                    updatedCount++
                } else {
                    skippedCount++
                }
                continue
            }

            // Handle restoring a previously deleted face on explicit PIN import or newer PC record
            if (ex.deleted) {
                val shouldRestore = isExplicitPinImport || inc.updatedAt > ex.updatedAt
                if (!shouldRestore) {
                    skippedCount++
                    continue
                }
                val imgFile = sanitizeImageFilename(inc.imageFile.ifBlank { ex.imageFile }, ex.id)
                val deduped = mergeEmbeddingsDeduplicated(
                    existingPrimary = null,
                    existingExtras = emptyList(),
                    existingQualities = emptyList(),
                    incomingEmbeddings = inc.allEmbeddings(),
                    incomingQualities = inc.sampleQualities
                )
                records[matchIdx] = inc.copy(
                    id = ex.id,
                    name = cleanName.ifBlank { ex.name },
                    role = inc.role.trim().ifBlank { ex.role.ifBlank { "عائلة" } },
                    deleted = false,
                    imageFile = imgFile,
                    updatedAt = max(max(ex.updatedAt, inc.updatedAt), nowMs),
                    embedding = deduped.primary,
                    extraEmbeddings = deduped.extras,
                    sampleQualities = deduped.qualities
                )
                if (!payload.imageB64.isNullOrBlank()) {
                    imagesToWrite[imgFile] = payload.imageB64
                }
                addedCount++
                continue
            }

            // Both existing and incoming are active -> non-destructive multi-angle merge!
            val mergedEmb = mergeEmbeddingsDeduplicated(
                existingPrimary = ex.embedding,
                existingExtras = ex.extraEmbeddings,
                existingQualities = ex.sampleQualities,
                incomingEmbeddings = inc.allEmbeddings(),
                incomingQualities = inc.sampleQualities
            )
            val incomingNewer = inc.updatedAt > ex.updatedAt
            val nextName = if (incomingNewer && cleanName.isNotBlank()) cleanName else ex.name.ifBlank { cleanName }
            val nextRole = when {
                incomingNewer && inc.role.isNotBlank() -> inc.role.trim()
                ex.role.isBlank() && inc.role.isNotBlank() -> inc.role.trim()
                else -> ex.role
            }
            val metaChanged = nextName != ex.name || nextRole != ex.role
            val imgFile = sanitizeImageFilename(ex.imageFile.ifBlank { inc.imageFile }, ex.id)
            val shouldWriteImage = !payload.imageB64.isNullOrBlank() &&
                (ex.imageFile.isBlank() || incomingNewer || (isExplicitPinImport && ex.embedding == null))

            if (mergedEmb.addedCount > 0 || metaChanged || shouldWriteImage) {
                records[matchIdx] = ex.copy(
                    name = nextName,
                    role = nextRole,
                    imageFile = imgFile,
                    updatedAt = if (isExplicitPinImport || mergedEmb.addedCount > 0) {
                        max(max(ex.updatedAt, inc.updatedAt), nowMs)
                    } else {
                        max(ex.updatedAt, inc.updatedAt)
                    },
                    embedding = mergedEmb.primary,
                    extraEmbeddings = mergedEmb.extras,
                    sampleQualities = mergedEmb.qualities
                )
                if (shouldWriteImage && !payload.imageB64.isNullOrBlank()) {
                    imagesToWrite[imgFile] = payload.imageB64
                }
                updatedCount++
                anglesAddedCount += mergedEmb.addedCount
            } else {
                skippedCount++
            }
        }

        return FaceMergeSummary(
            mergedRecords = records,
            addedCount = addedCount,
            updatedCount = updatedCount,
            anglesAddedCount = anglesAddedCount,
            skippedCount = skippedCount,
            imagesToWrite = imagesToWrite,
            filesToDelete = filesToDelete
        )
    }

    private fun sanitizeImageFilename(raw: String, fallbackId: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank() || trimmed.contains("..") || trimmed.contains('/') || trimmed.contains('\\')) {
            return "face_${fallbackId.take(8)}.jpg"
        }
        return trimmed
    }

    /** Formats a clear Arabic summary after importing a PIN face bundle. */
    fun formatImportSummaryArabic(summary: FaceMergeSummary, totalActive: Int): String {
        return when {
            summary.addedCount > 0 && summary.updatedCount > 0 -> {
                val ang = if (summary.anglesAddedCount > 0) " (+${summary.anglesAddedCount} زوايا)" else ""
                "تم استيراد ${summary.addedCount} وجه جديد ودمج ${summary.updatedCount} وجه$ang • الإجمالي $totalActive"
            }
            summary.addedCount > 0 -> {
                "تم استيراد ${summary.addedCount} وجه جديد بنجاح • الإجمالي $totalActive"
            }
            summary.updatedCount > 0 -> {
                val ang = if (summary.anglesAddedCount > 0) " وإضافة ${summary.anglesAddedCount} زوايا جديدة" else ""
                "تم تحديث ودمج ${summary.updatedCount} وجه$ang • الإجمالي $totalActive"
            }
            else -> {
                "جميع الوجوه في الحزمة موجودة مسبقاً بنفس الزوايا ($totalActive وجه)"
            }
        }
    }

    // ==================== PURE-KOTLIN COMPACT JSON CODEC (JVM + ANDROID IDENTICAL) ====================

    private fun appendJsonString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) {
                    sb.append(String.format(Locale.US, "\\u%04x", ch.code))
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
    }

    private fun appendCompactFloatArray(sb: StringBuilder, arr: FloatArray) {
        sb.append('[')
        for (i in arr.indices) {
            if (i > 0) sb.append(',')
            val rounded = round(arr[i].toDouble() * 100_000.0) / 100_000.0
            if (rounded == 0.0) sb.append('0') else sb.append(rounded)
        }
        sb.append(']')
    }

    /** Encodes face records into compact JSON (pure Kotlin, zero org.json stub issues on JVM). */
    fun encodeBundleJson(
        records: List<LocalFaceRecord>,
        imageB64Provider: (LocalFaceRecord) -> String? = { null },
        includeTombstones: Boolean = false
    ): String {
        val selected = if (includeTombstones) {
            records.filter { it.deleted || it.name.isNotBlank() }
        } else {
            records.filter { !it.deleted && it.name.isNotBlank() }
        }
        val sb = StringBuilder(selected.size * 2048 + 128)
        sb.append("{\"v\":3,\"faces\":[")
        for (idx in selected.indices) {
            if (idx > 0) sb.append(',')
            val r = selected[idx]
            sb.append("{\"id\":"); appendJsonString(sb, r.id)
            sb.append(",\"name\":"); appendJsonString(sb, r.name)
            sb.append(",\"role\":"); appendJsonString(sb, r.role)
            sb.append(",\"created_at\":"); appendJsonString(sb, r.createdAt)
            sb.append(",\"updated_at\":").append(r.updatedAt)
            sb.append(",\"deleted\":").append(if (r.deleted) "true" else "false")
            sb.append(",\"image_file\":"); appendJsonString(sb, r.imageFile)
            if (!r.deleted) {
                r.embedding?.let { emb ->
                    if (emb.size == 128) {
                        sb.append(",\"embedding\":")
                        appendCompactFloatArray(sb, emb)
                    }
                }
                if (r.extraEmbeddings.isNotEmpty()) {
                    sb.append(",\"extra_embeddings\":[")
                    var first = true
                    for (ex in r.extraEmbeddings) {
                        if (ex.size != 128) continue
                        if (!first) sb.append(',')
                        first = false
                        appendCompactFloatArray(sb, ex)
                    }
                    sb.append(']')
                }
                if (r.sampleQualities.isNotEmpty()) {
                    sb.append(",\"sample_qualities\":[")
                    for (qi in r.sampleQualities.indices) {
                        if (qi > 0) sb.append(',')
                        sb.append(round(r.sampleQualities[qi].toDouble() * 100.0) / 100.0)
                    }
                    sb.append(']')
                }
                val imgB64 = imageB64Provider(r)
                if (!imgB64.isNullOrBlank()) {
                    sb.append(",\"image_b64\":")
                    appendJsonString(sb, imgB64)
                }
            }
            sb.append('}')
        }
        sb.append("]}")
        return sb.toString()
    }

    /** Pure-Kotlin RFC-8259 recursive-descent JSON parser for face bundles (supports SDCF1, SDCF2, SDCF3). */
    @Suppress("UNCHECKED_CAST")
    fun decodeBundleJson(jsonText: String): List<IncomingFacePayload>? {
        val parsed = MiniJsonParser(jsonText).parseRoot() ?: return null
        val facesList = when (parsed) {
            is Map<*, *> -> parsed["faces"] as? List<*>
            is List<*> -> parsed
            else -> null
        } ?: return null

        val out = mutableListOf<IncomingFacePayload>()
        for (elem in facesList) {
            val map = elem as? Map<*, *> ?: continue
            val id = (map["id"] as? String)?.trim()?.ifBlank { UUID.randomUUID().toString() }
                ?: UUID.randomUUID().toString()
            val name = (map["name"] as? String)?.trim() ?: ""
            val role = (map["role"] as? String)?.trim()?.ifBlank { "عائلة" } ?: "عائلة"
            val createdAt = (map["created_at"] as? String) ?: ""
            val updatedAt = (map["updated_at"] as? Number)?.toLong() ?: System.currentTimeMillis()
            val deleted = (map["deleted"] as? Boolean) ?: false
            val imageFile = (map["image_file"] as? String)?.trim() ?: ""
            val emb = parseFloat128(map["embedding"])
            val extras = (map["extra_embeddings"] as? List<*>)?.mapNotNull { parseFloat128(it) } ?: emptyList()
            val quals = (map["sample_qualities"] as? List<*>)?.mapNotNull {
                (it as? Number)?.toFloat()?.takeIf { q -> q >= 0f }
            } ?: emptyList()
            val imgB64 = (map["image_b64"] as? String)?.trim()?.takeIf { it.isNotBlank() }

            out.add(
                IncomingFacePayload(
                    record = LocalFaceRecord(
                        id = id,
                        name = name,
                        role = role,
                        createdAt = createdAt,
                        updatedAt = updatedAt,
                        deleted = deleted,
                        imageFile = imageFile,
                        embedding = emb,
                        extraEmbeddings = extras,
                        sampleQualities = quals
                    ),
                    imageB64 = imgB64
                )
            )
        }
        return out
    }

    private fun parseFloat128(raw: Any?): FloatArray? {
        val list = raw as? List<*> ?: return null
        if (list.size != 128) return null
        val out = FloatArray(128)
        for (i in 0 until 128) {
            val n = list[i] as? Number ?: return null
            out[i] = n.toFloat()
        }
        return out
    }

    /** Exports active faces into a compact GZIP + PBKDF2-600k + AES-256-GCM `SDCF3:` bundle. */
    fun exportBundlePure(
        records: List<LocalFaceRecord>,
        pin: String,
        imageB64Provider: (LocalFaceRecord) -> String? = { null }
    ): Pair<Boolean, String> {
        val active = records.filter { !it.deleted && it.name.isNotBlank() }
        if (active.isEmpty()) {
            return false to "لا توجد وجوه مسجلة لنقلها"
        }
        val normPin = SecurityCrypto.normalizePinDigits(pin)
        if (normPin.length < SecurityCrypto.MIN_PIN_LENGTH) {
            return false to "أدخل رمز حماية من ${SecurityCrypto.MIN_PIN_LENGTH} خانات على الأقل"
        }
        val jsonBytes = encodeBundleJson(active, imageB64Provider).toByteArray(Charsets.UTF_8)
        val token = SecurityCrypto.encryptPinBundleCompressed(
            plainBytes = jsonBytes,
            pin = normPin,
            v3Prefix = BUNDLE_PREFIX_V3
        )
        return true to token
    }

    /** Decrypts and parses `SDCF3:`, `SDCF2:`, or legacy `SDCF1:` bundles with clear Arabic diagnostics. */
    fun decryptAndParseBundlePure(encoded: String, pin: String): DecryptedFaceBundleResult {
        if (encoded.isBlank()) {
            return DecryptedFaceBundleResult(false, errorMessage = "الصق رمز النقل أو اختر ملف الحزمة أولاً")
        }
        if (pin.trim().isEmpty()) {
            return DecryptedFaceBundleResult(false, errorMessage = "أدخل رمز الحماية (PIN) أولاً")
        }
        val prefixes = listOf(BUNDLE_PREFIX_V3, BUNDLE_PREFIX_V2, BUNDLE_PREFIX_V1)
        val sanitized = SecurityCrypto.sanitizeBundleToken(encoded, prefixes)
            ?: return DecryptedFaceBundleResult(
                false,
                errorMessage = "رمز النقل غير صالح أو غير مكتمل — تأكد من نسخه بالكامل أو استيراده كملف"
            )
        val plain = SecurityCrypto.decryptPinBundle(
            encoded = sanitized.first + sanitized.second,
            pin = pin,
            v2Prefix = BUNDLE_PREFIX_V2,
            legacyPrefix = BUNDLE_PREFIX_V1,
            v3CompressedPrefix = BUNDLE_PREFIX_V3
        ) ?: return DecryptedFaceBundleResult(
            false,
            errorMessage = "رمز الحماية (PIN) غير صحيح أو تم اقتطاع جزء من رمز النقل"
        )
        val jsonText = String(plain, Charsets.UTF_8)
        val payloads = decodeBundleJson(jsonText)
            ?: return DecryptedFaceBundleResult(false, errorMessage = "تنسيق بيانات الوجوه داخل الحزمة غير صالح")
        val activePayloads = payloads.filter { !it.record.deleted && it.record.name.isNotBlank() }
        if (activePayloads.isEmpty()) {
            return DecryptedFaceBundleResult(false, errorMessage = "الحزمة لا تحتوي على أي وجوه نشطة")
        }
        return DecryptedFaceBundleResult(true, payloads = activePayloads)
    }

    private class MiniJsonParser(private val s: String) {
        private var pos = 0

        fun parseRoot(): Any? {
            return try {
                skipWs()
                if (pos >= s.length) return null
                parseValue()
            } catch (_: Exception) {
                null
            }
        }

        private fun skipWs() {
            while (pos < s.length) {
                val c = s[pos]
                if (c == ' ' || c == '\n' || c == '\r' || c == '\t') pos++ else break
            }
        }

        private fun parseValue(): Any? {
            skipWs()
            if (pos >= s.length) throw IllegalArgumentException("Unexpected EOF")
            return when (s[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> { expectLiteral("true"); true }
                'f' -> { expectLiteral("false"); false }
                'n' -> { expectLiteral("null"); null }
                '-', in '0'..'9' -> parseNumber()
                else -> throw IllegalArgumentException("Unexpected char ${s[pos]}")
            }
        }

        private fun expectLiteral(lit: String) {
            if (!s.startsWith(lit, pos)) throw IllegalArgumentException("Expected $lit")
            pos += lit.length
        }

        private fun parseObject(): Map<String, Any?> {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (pos < s.length && s[pos] == '}') {
                pos++
                return map
            }
            while (pos < s.length) {
                skipWs()
                val key = parseString()
                skipWs()
                if (pos >= s.length || s[pos] != ':') throw IllegalArgumentException("Expected ':'")
                pos++
                val value = parseValue()
                map[key] = value
                skipWs()
                if (pos >= s.length) throw IllegalArgumentException("Unterminated object")
                when (s[pos]) {
                    ',' -> pos++
                    '}' -> { pos++; return map }
                    else -> throw IllegalArgumentException("Expected ',' or '}'")
                }
            }
            throw IllegalArgumentException("Unterminated object")
        }

        private fun parseArray(): List<Any?> {
            pos++ // '['
            val list = ArrayList<Any?>()
            skipWs()
            if (pos < s.length && s[pos] == ']') {
                pos++
                return list
            }
            while (pos < s.length) {
                list.add(parseValue())
                skipWs()
                if (pos >= s.length) throw IllegalArgumentException("Unterminated array")
                when (s[pos]) {
                    ',' -> pos++
                    ']' -> { pos++; return list }
                    else -> throw IllegalArgumentException("Expected ',' or ']'")
                }
            }
            throw IllegalArgumentException("Unterminated array")
        }

        private fun parseString(): String {
            if (s[pos] != '"') throw IllegalArgumentException("Expected '\"'")
            pos++
            val sb = StringBuilder()
            while (pos < s.length) {
                val c = s[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= s.length) throw IllegalArgumentException("Bad escape")
                        when (val e = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) throw IllegalArgumentException("Bad unicode")
                                val code = s.substring(pos, pos + 4).toInt(16)
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> sb.append(e)
                        }
                    }
                    else -> sb.append(c)
                }
            }
            throw IllegalArgumentException("Unterminated string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (s[pos] == '-') pos++
            var isFloat = false
            while (pos < s.length) {
                val c = s[pos]
                if (c in '0'..'9') {
                    pos++
                } else if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') {
                    if (c == '-' && pos == start) {
                        pos++
                    } else {
                        isFloat = true
                        pos++
                    }
                } else {
                    break
                }
            }
            val token = s.substring(start, pos)
            return if (isFloat) token.toDouble() else token.toLongOrNull() ?: token.toDouble()
        }
    }
}

/**
 * Privacy-First End-to-End Encrypted Bi-Directional LAN Auto-Sync & Cross-Device PIN Transfer for Faces:
 * - Biometric 128-D embeddings and face photos are ALWAYS encrypted end-to-end with AES-256-GCM.
 * - Phone-to-phone PIN bundles use compact GZIP + OWASP 600,000-iteration PBKDF2-HMAC-SHA256 (`SDCF3:`,
 *   backward-compatible with `SDCF2:` and `SDCF1:`) plus `.sdcf` file export/import fallback.
 * - Non-destructive multi-angle merge preserves up to 30 distinct angles per person across phones & PC.
 */
object FaceSyncManager {
    private const val SYNC_META_PREFS = "sdc_face_sync_meta"
    private const val KEY_LAST_SUCCESS_MS = "last_success_ms"
    private const val KEY_LAST_FAILURE_MS = "last_failure_ms"
    private const val KEY_LAST_SYNCED_HASH = "last_synced_hash"
    private const val KEY_CLOUD_LAST_PUSH_LOCAL_HASH = "cloud_last_push_local_hash"
    private const val KEY_CLOUD_LAST_REMOTE_SHA = "cloud_last_remote_sha"
    private const val KEY_CLOUD_LAST_PUSH_MS = "cloud_last_push_ms"
    private const val KEY_CLOUD_LAST_PULL_MS = "cloud_last_pull_ms"
    private const val KEY_CLOUD_LAST_META_CHECK_MS = "cloud_last_meta_check_ms"
    private const val KEY_CLOUD_LAST_VAULT_KB = "cloud_last_vault_kb"

    private val _status = MutableStateFlow(FaceSyncStatus())
    val status: StateFlow<FaceSyncStatus> = _status.asStateFlow()
    private val _cloudStatus = MutableStateFlow(CloudFaceSyncStatus())
    val cloudStatus: StateFlow<CloudFaceSyncStatus> = _cloudStatus.asStateFlow()
    private val syncMutex = Mutex()
    private val cloudMutex = Mutex()
    private val cloudBgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val autoPushLock = Any()
    private var pendingAutoPushJob: Job? = null

    @Volatile
    private var lastAttemptMs = 0L

    /**
     * Re-compresses a face portrait to a crisp ~15–25 KB JPEG (max 240x240px, capped <= 28 KB)
     * so family devices display clear face portraits immediately while keeping the encrypted vault fast.
     */
    private fun compactThumbnailForCloudSync(rawJpeg: ByteArray): ByteArray {
        if (rawJpeg.size in 500..25_000) return rawJpeg
        return try {
            val bmp = LocalMediaStore.decodeSampledBitmap(rawJpeg, maxDimension = 260) ?: return rawJpeg
            try {
                val maxSide = 240
                val scale = if (bmp.width > maxSide || bmp.height > maxSide) {
                    maxSide.toFloat() / max(bmp.width, bmp.height).toFloat()
                } else 1f
                val targetW = (bmp.width * scale).toInt().coerceIn(72, maxSide)
                val targetH = (bmp.height * scale).toInt().coerceIn(72, maxSide)
                val scaled = if (bmp.width != targetW || bmp.height != targetH) {
                    Bitmap.createScaledBitmap(bmp, targetW, targetH, true)
                } else bmp
                try {
                    for (quality in intArrayOf(82, 72, 62, 52)) {
                        val baos = ByteArrayOutputStream()
                        scaled.compress(Bitmap.CompressFormat.JPEG, quality, baos)
                        val out = baos.toByteArray()
                        if (out.size <= 26_000 || quality == 52) {
                            return if (out.size in 256 until rawJpeg.size || rawJpeg.size > 28_000) out else rawJpeg
                        }
                    }
                    rawJpeg
                } finally {
                    if (scaled !== bmp) scaled.recycle()
                }
            } finally {
                bmp.recycle()
            }
        } catch (_: Exception) {
            rawJpeg
        }
    }

    /** Hydrates local Cloud Face Sync status & passphrase tag strictly off the Main Thread. */
    suspend fun refreshCloudSyncStatus(ctx: Context): CloudFaceSyncStatus = withContext(Dispatchers.IO) {
        val appCtx = ctx.applicationContext
        val pass = SecureCredentialsStore.loadFaceSyncPassphrase(appCtx)
        val hasPass = CloudFaceSyncEngine.isValidPassphrase(pass)
        val tag = CloudFaceSyncEngine.passphraseCheckTag(pass)
        val prefs = appCtx.getSharedPreferences(SYNC_META_PREFS, Context.MODE_PRIVATE)
        val pushMs = prefs.getLong(KEY_CLOUD_LAST_PUSH_MS, 0L)
        val pullMs = prefs.getLong(KEY_CLOUD_LAST_PULL_MS, 0L)
        val remoteSha = prefs.getString(KEY_CLOUD_LAST_REMOTE_SHA, "").orEmpty()
        val kb = prefs.getInt(KEY_CLOUD_LAST_VAULT_KB, 0)
        val activeCnt = LocalMediaStore.getActiveFaces(appCtx).size
        val latestMs = max(pushMs, pullMs)
        val lbl = when {
            latestMs > 0L && pushMs >= pullMs -> {
                val t = SimpleDateFormat("HH:mm", Locale.US).format(Date(pushMs))
                "آخر رفع ($t) • $activeCnt وجه"
            }
            latestMs > 0L -> {
                val t = SimpleDateFormat("HH:mm", Locale.US).format(Date(pullMs))
                "آخر تحديث ($t) • $activeCnt وجه"
            }
            hasPass -> "رمز المزامنة جاهز محلياً"
            else -> "أدخل رمز مزامنة عائلي محلي للبدء"
        }
        val next = _cloudStatus.value.copy(
            hasPassphrase = hasPass,
            passphraseTag = tag,
            lastActionLabel = lbl,
            lastSyncedFaceCount = activeCnt,
            lastVaultSizeKb = kb,
            vaultReady = remoteSha.isNotBlank()
        )
        _cloudStatus.value = next
        next
    }

    suspend fun saveCloudSyncPassphrase(ctx: Context, rawPassphrase: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val norm = CloudFaceSyncEngine.normalizePassphrase(rawPassphrase)
        if (norm.length < CloudFaceSyncEngine.MIN_PASSPHRASE_LENGTH) {
            return@withContext false to "أدخل رمز مزامنة عائلي من ${CloudFaceSyncEngine.MIN_PASSPHRASE_LENGTH} خانات على الأقل"
        }
        if (norm.length > CloudFaceSyncEngine.MAX_PASSPHRASE_LENGTH) {
            return@withContext false to "رمز المزامنة طويل جداً"
        }
        SecureCredentialsStore.saveFaceSyncPassphrase(ctx.applicationContext, norm)
        refreshCloudSyncStatus(ctx)
        true to "تم حفظ رمز المزامنة محلياً بأمان"
    }

    /**
     * Unified mutation hook called after ANY local face add, rename, role edit, delete, angle append,
     * batch import, or suggestion approval:
     * - Triggers Home Wi-Fi PC sync (existing behavior)
     * - On PRIMARY when Cloud Face Sync + Auto-Push are enabled, schedules a 2.5s debounced
     *   Zero-Knowledge E2EE cloud upload + `SDCM1: sync_faces` family wake!
     */
    suspend fun notifyFacesMutated(ctx: Context, cfg: ServerConfig) {
        val appCtx = ctx.applicationContext
        if (NetworkStateMonitor.isWifi(appCtx)) {
            syncWithPcOnLan(appCtx, cfg, manual = false)
        }
        if (cfg.resolvedDeviceRole() == DeviceRole.PRIMARY &&
            cfg.cloudFaceSyncEnabled &&
            cfg.cloudFaceSyncAutoPush &&
            SecureCredentialsStore.hasFaceSyncPassphrase(appCtx)
        ) {
            scheduleDebouncedCloudFacePush(appCtx)
        }
    }

    fun scheduleDebouncedCloudFacePush(ctx: Context, delayMs: Long = 2_500L) {
        val appCtx = ctx.applicationContext
        synchronized(autoPushLock) {
            pendingAutoPushJob?.cancel()
            pendingAutoPushJob = cloudBgScope.launch {
                delay(delayMs.coerceIn(500L, 10_000L))
                val latestCfg = AppPrefs.load(appCtx)
                if (latestCfg.resolvedDeviceRole() == DeviceRole.PRIMARY &&
                    latestCfg.cloudFaceSyncEnabled &&
                    latestCfg.cloudFaceSyncAutoPush
                ) {
                    pushFacesToCloud(appCtx, latestCfg, manual = false)
                }
            }
        }
    }

    /**
     * PRIMARY-only Zero-Knowledge encrypted face upload (`SDCFS1:` PBKDF2-210k + HKDF + AES-256-GCM)
     * with ~15–25 KB face thumbnails & tombstones, followed by a tiny `< 200 B` `SDCM1: sync_faces` FCM wake!
     */
    suspend fun pushFacesToCloud(
        ctx: Context,
        cfg: ServerConfig,
        manual: Boolean
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val appCtx = ctx.applicationContext
        if (cfg.resolvedDeviceRole() != DeviceRole.PRIMARY) {
            return@withContext false to "الرفع السحابي متاح من الهاتف الرئيسي فقط"
        }
        if (NetworkStateMonitor.currentKind(appCtx) == NetworkKind.NONE) {
            return@withContext false to "لا يوجد اتصال بالإنترنت حالياً"
        }
        val passphrase = SecureCredentialsStore.loadFaceSyncPassphrase(appCtx)
        if (!CloudFaceSyncEngine.isValidPassphrase(passphrase)) {
            return@withContext false to "احفظ رمز المزامنة العائلية المحلي أولاً"
        }
        val relayTok = SecureCredentialsStore.loadFcmRelayToken(appCtx)
        val (targetUrl, authTok) = DoorApiClient.resolveRelayTarget(cfg, relayTok)
        if (targetUrl.isBlank() || authTok.isBlank() || ServerConfig.isLoopbackUrl(targetUrl)) {
            return@withContext false to "اضبط رابط الوسيط السحابي ورمز الوصول في إعدادات الاتصال أولاً"
        }

        val prefs = appCtx.getSharedPreferences(SYNC_META_PREFS, Context.MODE_PRIVATE)
        val localHash = computeLocalFacesSyncFingerprint(appCtx)
        if (!manual && localHash == prefs.getString(KEY_CLOUD_LAST_PUSH_LOCAL_HASH, "")) {
            return@withContext true to ""
        }
        if (!cloudMutex.tryLock()) {
            return@withContext false to if (manual) "المزامنة السحابية قيد التنفيذ حالياً..." else ""
        }
        _cloudStatus.update { it.copy(busy = true, lastError = "") }
        var familyKey: ByteArray? = null
        try {
            val allRecords = LocalMediaStore.loadAllFaceRecords(appCtx)
                .map { LocalMediaStore.materializeFullFaceRecord(appCtx, it) }
            val activeCount = allRecords.count { !it.deleted && it.name.isNotBlank() }
            if (allRecords.isEmpty()) {
                _cloudStatus.update { it.copy(busy = false) }
                return@withContext false to "لا توجد وجوه مسجلة لرفعها بعد"
            }

            familyKey = SecureCredentialsStore.loadFcmE2eeSecret(appCtx)
            val (encOk, wireOrErr) = withContext(Dispatchers.Default) {
                CloudFaceSyncEngine.encryptFacesVaultPure(
                    records = allRecords,
                    passphrase = passphrase,
                    familyKey32 = familyKey,
                    imageB64Provider = { r ->
                        if (r.deleted || r.imageFile.isBlank()) null
                        else {
                            val raw = LocalMediaStore.readFaceImageBytes(appCtx, r.imageFile)
                            if (raw != null && raw.size in 100..550_000) {
                                val compact = compactThumbnailForCloudSync(raw)
                                Base64.encodeToString(compact, Base64.NO_WRAP)
                            } else null
                        }
                    }
                )
            }
            if (!encOk) {
                _cloudStatus.update { it.copy(busy = false, lastError = wireOrErr) }
                return@withContext false to wireOrErr
            }

            val rev = System.currentTimeMillis()
            val upRes = DoorApiClient.uploadEncryptedCloudFacesSync(
                cfg = cfg,
                wireSdcfs = wireOrErr,
                rev = rev,
                relayTokenOverride = relayTok
            )
            if (!upRes.ok) {
                val err = upRes.errorMessage.ifBlank { "تعذر رفع حزمة الوجوه المشفّرة" }
                _cloudStatus.update { it.copy(busy = false, lastError = err) }
                return@withContext false to err
            }

            val kb = ((upRes.sizeBytes + 1023) / 1024).coerceAtLeast(1)
            prefs.edit()
                .putString(KEY_CLOUD_LAST_PUSH_LOCAL_HASH, localHash)
                .putString(KEY_CLOUD_LAST_REMOTE_SHA, upRes.sha256)
                .putLong(KEY_CLOUD_LAST_PUSH_MS, rev)
                .putInt(KEY_CLOUD_LAST_VAULT_KB, kb)
                .apply()

            // Notify joined family devices via Zero-Knowledge `< 200 B` `SDCM1: sync_faces` FCM wake!
            if (cfg.fcmEnabled) {
                FcmFamilyKeyManager.broadcastZeroKnowledgeWakeAsync(
                    context = appCtx,
                    cfg = cfg,
                    eventKind = FcmWakeEventKind.SYNC_FACES,
                    eventId = "faces_$rev",
                    timestampMs = rev
                )
            }

            val hhmm = SimpleDateFormat("HH:mm", Locale.US).format(Date(rev))
            _cloudStatus.update {
                it.copy(
                    busy = false,
                    hasPassphrase = true,
                    passphraseTag = CloudFaceSyncEngine.passphraseCheckTag(passphrase),
                    lastActionLabel = "آخر رفع ($hhmm) • $activeCount وجه",
                    lastError = "",
                    lastSyncedFaceCount = activeCount,
                    lastVaultSizeKb = kb,
                    vaultReady = true
                )
            }
            true to "تم رفع ومزامنة $activeCount وجه مشفّر مع العائلة"
        } catch (ce: CancellationException) {
            _cloudStatus.update { it.copy(busy = false) }
            throw ce
        } catch (_: Exception) {
            val err = "تعذر إتمام المزامنة السحابية حالياً"
            _cloudStatus.update { it.copy(busy = false, lastError = err) }
            false to err
        } finally {
            familyKey?.fill(0)
            cloudMutex.unlock()
        }
    }

    /**
     * Pulls and merges the Zero-Knowledge encrypted `SDCFS1:` cloud face vault onto this device:
     * - Checks delta SHA-256 (`0 KB` download when nothing changed!).
     * - Decrypts locally using the never-uploaded Sync Passphrase + Keystore Family Key.
     * - Merges multi-angle embeddings, ~15–25 KB portraits, renames, roles, and deletions cleanly!
     */
    suspend fun pullFacesFromCloud(
        ctx: Context,
        cfg: ServerConfig,
        manual: Boolean
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        pullFacesFromCloudBlocking(ctx, cfg, manual)
    }

    fun pullFacesFromCloudBlocking(
        ctx: Context,
        cfg: ServerConfig,
        manual: Boolean = false
    ): Pair<Boolean, String> {
        val appCtx = ctx.applicationContext
        if (NetworkStateMonitor.currentKind(appCtx) == NetworkKind.NONE) {
            return false to "لا يوجد اتصال بالإنترنت حالياً"
        }
        val passphrase = SecureCredentialsStore.loadFaceSyncPassphrase(appCtx)
        if (!CloudFaceSyncEngine.isValidPassphrase(passphrase)) {
            return false to if (manual) "أدخل واحفظ نفس رمز المزامنة من الهاتف الرئيسي أولاً" else ""
        }
        val relayTok = SecureCredentialsStore.loadFcmRelayToken(appCtx)
        val (targetUrl, authTok) = DoorApiClient.resolveRelayTarget(cfg, relayTok)
        if (targetUrl.isBlank() || authTok.isBlank() || ServerConfig.isLoopbackUrl(targetUrl)) {
            return false to if (manual) "اضبط رابط الوسيط السحابي ورمز الوصول أولاً" else ""
        }

        val prefs = appCtx.getSharedPreferences(SYNC_META_PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!manual) {
            val lastCheck = prefs.getLong(KEY_CLOUD_LAST_META_CHECK_MS, 0L)
            if (now - lastCheck < 15_000L) return false to ""
        }
        if (!cloudMutex.tryLock()) {
            return false to if (manual) "المزامنة السحابية قيد التنفيذ حالياً..." else ""
        }
        _cloudStatus.update { it.copy(busy = true, lastError = "") }
        var familyKey: ByteArray? = null
        try {
            prefs.edit().putLong(KEY_CLOUD_LAST_META_CHECK_MS, now).apply()
            val lastSha = if (manual) "" else prefs.getString(KEY_CLOUD_LAST_REMOTE_SHA, "").orEmpty()
            val dlRes = DoorApiClient.downloadEncryptedCloudFacesSync(
                cfg = cfg,
                ifNoneMatchSha256 = lastSha,
                relayTokenOverride = relayTok
            )
            if (dlRes.notFound) {
                val msg = "لا توجد نسخة وجوه مرفوعة من الهاتف الرئيسي بعد"
                _cloudStatus.update { it.copy(busy = false, vaultReady = false, lastError = if (manual) msg else "") }
                return false to if (manual) msg else ""
            }
            if (!dlRes.ok) {
                val err = dlRes.errorMessage.ifBlank { "تعذر سحب نسخة الوجوه السحابية" }
                _cloudStatus.update { it.copy(busy = false, lastError = if (manual) err else "") }
                return false to if (manual) err else ""
            }
            if (dlRes.unchanged) {
                val activeCnt = LocalMediaStore.getActiveFaces(appCtx).size
                _cloudStatus.update { it.copy(busy = false, lastError = "", vaultReady = true, lastSyncedFaceCount = activeCnt) }
                return true to if (manual) "الوجوه محدثة بالفعل ($activeCnt وجه)" else ""
            }

            familyKey = SecureCredentialsStore.loadFcmE2eeSecret(appCtx)
            val dec = CloudFaceSyncEngine.decryptFacesVaultPure(
                wireSdcfs = dlRes.sdcfs,
                passphrase = passphrase,
                familyKey32 = familyKey
            )
            if (!dec.ok) {
                _cloudStatus.update { it.copy(busy = false, lastError = dec.errorMessage) }
                return false to dec.errorMessage
            }

            val summary = applyMergedFacePayloads(appCtx, dec.payloads, isExplicitPinImport = false)
            val activeCnt = LocalMediaStore.getActiveFaces(appCtx).size
            val kb = ((dlRes.sizeBytes + 1023) / 1024).coerceAtLeast(1)
            val doneMs = System.currentTimeMillis()
            prefs.edit()
                .putString(KEY_CLOUD_LAST_REMOTE_SHA, dlRes.sha256)
                .putLong(KEY_CLOUD_LAST_PULL_MS, doneMs)
                .putInt(KEY_CLOUD_LAST_VAULT_KB, kb)
                .apply()

            val hhmm = SimpleDateFormat("HH:mm", Locale.US).format(Date(doneMs))
            _cloudStatus.update {
                it.copy(
                    busy = false,
                    hasPassphrase = true,
                    passphraseTag = CloudFaceSyncEngine.passphraseCheckTag(passphrase),
                    lastActionLabel = "آخر تحديث ($hhmm) • $activeCnt وجه",
                    lastError = "",
                    lastSyncedFaceCount = activeCnt,
                    lastVaultSizeKb = kb,
                    vaultReady = true
                )
            }
            val msg = if (summary.addedCount == 0 && summary.updatedCount == 0) {
                "الوجوه متطابقة ومحدثة ($activeCnt وجه)"
            } else {
                FaceTransferEngine.formatImportSummaryArabic(summary, activeCnt)
            }
            return true to msg
        } catch (_: Exception) {
            val err = "تعذر سحب ودمج الوجوه السحابية"
            _cloudStatus.update { it.copy(busy = false, lastError = if (manual) err else "") }
            return false to if (manual) err else ""
        } finally {
            familyKey?.fill(0)
            cloudMutex.unlock()
        }
    }

    suspend fun deleteCloudFacesVault(ctx: Context, cfg: ServerConfig): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val appCtx = ctx.applicationContext
        if (cfg.resolvedDeviceRole() != DeviceRole.PRIMARY) {
            return@withContext false to "المسح متاح من الهاتف الرئيسي فقط"
        }
        if (!cloudMutex.tryLock()) {
            return@withContext false to "المزامنة قيد التنفيذ حالياً..."
        }
        _cloudStatus.update { it.copy(busy = true, lastError = "") }
        try {
            val relayTok = SecureCredentialsStore.loadFcmRelayToken(appCtx)
            val (ok, msg) = DoorApiClient.deleteEncryptedCloudFacesSync(cfg, relayTokenOverride = relayTok)
            if (ok) {
                appCtx.getSharedPreferences(SYNC_META_PREFS, Context.MODE_PRIVATE).edit()
                    .remove(KEY_CLOUD_LAST_PUSH_LOCAL_HASH)
                    .remove(KEY_CLOUD_LAST_REMOTE_SHA)
                    .putInt(KEY_CLOUD_LAST_VAULT_KB, 0)
                    .apply()
                _cloudStatus.update {
                    it.copy(
                        busy = false,
                        vaultReady = false,
                        lastVaultSizeKb = 0,
                        lastActionLabel = "تم مسح النسخة السحابية",
                        lastError = ""
                    )
                }
            } else {
                _cloudStatus.update { it.copy(busy = false, lastError = msg) }
            }
            ok to msg
        } finally {
            cloudMutex.unlock()
        }
    }

    private fun computeLocalFacesSyncFingerprint(ctx: Context): String {
        val records = LocalMediaStore.loadAllFaceRecords(ctx)
        val md = MessageDigest.getInstance("SHA-256")
        val sorted = records.sortedBy { it.id }
        for (r in sorted) {
            val line = "${r.id}|${r.name}|${r.role}|${r.deleted}|${r.updatedAt}|${r.imageFile}|${r.effectiveSampleCount()}\n"
            md.update(line.toByteArray(Charsets.UTF_8))
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** Re-compresses a face thumbnail to compact 144x144 JPEG (~3-5 KB) so clipboard PIN bundles stay tiny & reliable. */
    private fun compactThumbnailForTransfer(rawJpeg: ByteArray): ByteArray {
        if (rawJpeg.size <= 7_000) return rawJpeg
        return try {
            val bmp = LocalMediaStore.decodeSampledBitmap(rawJpeg, maxDimension = 160) ?: return rawJpeg
            try {
                val targetW = 144
                val targetH = if (bmp.width > 0 && bmp.height > 0) {
                    ((bmp.height.toFloat() / bmp.width.toFloat()) * targetW).toInt().coerceIn(72, 160)
                } else 144
                val scaled = if (bmp.width > targetW || bmp.height > targetH) {
                    Bitmap.createScaledBitmap(bmp, targetW, targetH, true)
                } else bmp
                try {
                    val baos = ByteArrayOutputStream()
                    scaled.compress(Bitmap.CompressFormat.JPEG, 72, baos)
                    val out = baos.toByteArray()
                    if (out.size in 200 until rawJpeg.size) out else rawJpeg
                } finally {
                    if (scaled !== bmp) scaled.recycle()
                }
            } finally {
                bmp.recycle()
            }
        } catch (_: Exception) {
            rawJpeg
        }
    }

    private fun buildLanSyncPayload(ctx: Context): JSONObject {
        val records = LocalMediaStore.loadAllFaceRecords(ctx).map { LocalMediaStore.materializeFullFaceRecord(ctx, it) }
        val arr = JSONArray()
        for (r in records) {
            val j = r.toJson(includeEmbedding = true, compactDecimals = true)
            if (!r.deleted && r.imageFile.isNotBlank()) {
                val imgBytes = LocalMediaStore.readFaceImageBytes(ctx, r.imageFile)
                if (imgBytes != null && imgBytes.size in 100..400_000) {
                    val compactBytes = compactThumbnailForTransfer(imgBytes)
                    j.put("image_b64", Base64.encodeToString(compactBytes, Base64.NO_WRAP))
                }
            }
            arr.put(j)
        }
        return JSONObject().put("faces", arr)
    }

    /**
     * Silently syncs faces bi-directionally with Windows PC when on Home Wi-Fi using AES-256-GCM encryption.
     * Never sends plaintext biometric data over LAN, and never disrupts Standalone mode if PC is offline.
     */
    suspend fun syncWithPcOnLan(
        ctx: Context,
        cfg: ServerConfig,
        manual: Boolean = false
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!manual && !NetworkStateMonitor.isWifi(ctx)) {
            return@withContext false to "المزامنة التلقائية تعمل على شبكة المنزل"
        }
        if (cfg.apiToken.isBlank()) {
            return@withContext false to if (manual) "أدخل رمز الربط مع الكمبيوتر في الإعدادات أولاً" else ""
        }
        val now = System.currentTimeMillis()
        val metaPrefs = ctx.applicationContext.getSharedPreferences(SYNC_META_PREFS, Context.MODE_PRIVATE)
        val currentHash = computeLocalFacesSyncFingerprint(ctx)
        if (!manual) {
            if (now - lastAttemptMs < 15_000L) return@withContext false to ""
            val shouldRun = DataBudgetDecisions.shouldRunAutoFaceSync(
                manual = false,
                isWifi = true,
                hasApiToken = cfg.apiToken.isNotBlank(),
                nowMs = now,
                lastSuccessMs = metaPrefs.getLong(KEY_LAST_SUCCESS_MS, 0L),
                lastFailureMs = metaPrefs.getLong(KEY_LAST_FAILURE_MS, 0L),
                currentPayloadHash = currentHash,
                lastSyncedHash = metaPrefs.getString(KEY_LAST_SYNCED_HASH, "") ?: ""
            )
            if (!shouldRun) return@withContext false to ""
        }
        if (!syncMutex.tryLock()) {
            return@withContext false to if (manual) "المزامنة قيد التنفيذ حالياً..." else ""
        }
        lastAttemptMs = now
        _status.update { it.copy(syncing = true) }

        try {
            val workingBase = discoverPcFast(ctx, cfg.serverUrl)
                ?: run {
                    metaPrefs.edit().putLong(KEY_LAST_FAILURE_MS, System.currentTimeMillis()).apply()
                    _status.update { cur ->
                        cur.copy(
                            syncing = false,
                            lastSyncedLabel = if (manual) "الكمبيوتر غير متصل حالياً — الوجوه محفوظة على الهاتف"
                            else cur.lastSyncedLabel
                        )
                    }
                    return@withContext false to "الكمبيوتر غير متصل على الشبكة حالياً"
                }

            val plainPayload = buildLanSyncPayload(ctx).toString().toByteArray(Charsets.UTF_8)
            val env = SecurityCrypto.encryptLanSyncPayload(cfg.apiToken, plainPayload)
            val wireJson = JSONObject()
                .put("enc_v", 1)
                .put("ts", env.ts)
                .put("iv", env.ivB64)
                .put("ct", env.ctB64)
                .toString()
                .toByteArray(Charsets.UTF_8)

            val (statusCode, respText) = httpExchange(
                ctx = ctx,
                baseUrl = workingBase,
                method = "POST",
                path = "/api/faces/sync",
                apiToken = cfg.apiToken,
                body = wireJson,
                connectTimeoutMs = 5_000,
                readTimeoutMs = 10_000
            )
            if (statusCode !in 200..299) {
                val errMsg = runCatching { JSONObject(respText).optString("error") }.getOrNull()
                    ?.takeIf { it.isNotBlank() } ?: "تعذر إتمام مزامنة الوجوه"
                _status.update { it.copy(syncing = false) }
                return@withContext false to errMsg
            }

            val outer = JSONObject(respText)
            if (!outer.optBoolean("ok", false)) {
                _status.update { it.copy(syncing = false) }
                return@withContext false to outer.optString("error", "تعذر إتمام مزامنة الوجوه")
            }

            // Require authenticated AES-256-GCM encrypted response from server
            val innerJson: JSONObject = if (outer.optInt("enc_v", 0) == 1) {
                val ts = outer.optLong("ts", 0L)
                val iv = outer.optString("iv", "")
                val ct = outer.optString("ct", "")
                val decBytes = SecurityCrypto.decryptLanSyncPayload(cfg.apiToken, ts, iv, ct)
                    ?: run {
                        _status.update { it.copy(syncing = false) }
                        return@withContext false to "تحقق من صحة رمز الربط مع الكمبيوتر في الإعدادات"
                    }
                JSONObject(String(decBytes, Charsets.UTF_8))
            } else {
                _status.update { it.copy(syncing = false) }
                return@withContext false to "يرجى تحديث برنامج الكمبيوتر لإتمام المزامنة"
            }

            val mergedArr = innerJson.optJSONArray("faces") ?: JSONArray()
            val incomingPayloads = buildList(mergedArr.length()) {
                for (i in 0 until mergedArr.length()) {
                    val o = mergedArr.optJSONObject(i) ?: continue
                    val rec = LocalFaceRecord.fromJson(o)
                    val imgB64 = o.optString("image_b64", "").takeIf { it.isNotBlank() && it.length <= 700_000 }
                    add(IncomingFacePayload(rec, imgB64))
                }
            }
            applyMergedFacePayloads(ctx, incomingPayloads, isExplicitPinImport = false)

            val postSyncHash = computeLocalFacesSyncFingerprint(ctx)
            metaPrefs.edit()
                .putLong(KEY_LAST_SUCCESS_MS, System.currentTimeMillis())
                .putLong(KEY_LAST_FAILURE_MS, 0L)
                .putString(KEY_LAST_SYNCED_HASH, postSyncHash)
                .apply()

            val hhmm = SimpleDateFormat("HH:mm", Locale.US).format(Date())
            val activeCount = FaceAiEngine.activeFaceCount()
            val lbl = "تمت المزامنة ($hhmm) • $activeCount وجه"
            _status.value = FaceSyncStatus(syncing = false, lastSyncedLabel = lbl, syncedWithPc = true)
            true to "تمت مزامنة الوجوه ($activeCount وجه)"
        } catch (ce: CancellationException) {
            _status.update { it.copy(syncing = false) }
            throw ce
        } catch (_: Exception) {
            metaPrefs.edit().putLong(KEY_LAST_FAILURE_MS, System.currentTimeMillis()).apply()
            _status.update { it.copy(syncing = false) }
            false to "تعذرت المزامنة مع الكمبيوتر"
        } finally {
            syncMutex.unlock()
        }
    }

    private fun discoverPcFast(ctx: Context, currentUrl: String): String? {
        val trimmed = currentUrl.trim()
        val candidates = buildList {
            if (trimmed.isNotBlank()) add(LanTlsTrust.normalizeLanServerUrl(trimmed))
            else {
                add("https://10.0.2.2:8787")
                add("http://127.0.0.1:8787")
            }
        }.filter { SecurityCrypto.isAllowedServerUrl(it) }.distinct()

        for (base in candidates) {
            try {
                val (code, txt) = httpExchange(
                    ctx = ctx,
                    baseUrl = base,
                    method = "GET",
                    path = "/api/ping",
                    apiToken = "",
                    body = null,
                    connectTimeoutMs = 900,
                    readTimeoutMs = 900
                )
                if (code == 200 && txt.contains("SmartDoorCam")) return base
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun httpExchange(
        ctx: Context,
        baseUrl: String,
        method: String,
        path: String,
        apiToken: String,
        body: ByteArray?,
        connectTimeoutMs: Int,
        readTimeoutMs: Int
    ): Pair<Int, String> {
        val normalized = LanTlsTrust.normalizeLanServerUrl(baseUrl)
        if (!SecurityCrypto.isAllowedServerUrl(normalized)) {
            throw SecurityException("Cleartext internet access blocked")
        }
        val uri = URI(normalized)
        val scheme = uri.scheme?.lowercase() ?: throw IllegalArgumentException("Missing scheme")
        val host = uri.host ?: throw IllegalArgumentException("Missing host")
        val port = if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80

        if (scheme == "https" || host == "127.0.0.1" || host == "localhost") {
            val parsed = URL("$normalized$path")
            val conn = (parsed.openConnection() as HttpURLConnection).apply {
                LanTlsTrust.configureConnection(ctx, this, host)
                requestMethod = method
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                if (apiToken.isNotBlank()) setRequestProperty("Authorization", "Bearer $apiToken")
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            }
            return try {
                if (body != null) conn.outputStream.use { it.write(body) }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val txt = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: "{}"
                code to txt
            } finally {
                conn.disconnect()
            }
        }

        if (!SecurityCrypto.isLoopbackOrPrivateLanHost(host)) {
            throw SecurityException("Non-LAN HTTP blocked")
        }
        Socket().use { sock ->
            sock.connect(InetSocketAddress(host, port), connectTimeoutMs)
            sock.soTimeout = readTimeoutMs
            val sb = StringBuilder()
            sb.append("$method $path HTTP/1.0\r\n")
            sb.append("Host: $host:$port\r\n")
            if (apiToken.isNotBlank()) sb.append("Authorization: Bearer $apiToken\r\n")
            if (body != null) {
                sb.append("Content-Type: application/json; charset=utf-8\r\n")
                sb.append("Content-Length: ${body.size}\r\n")
            }
            sb.append("Connection: close\r\n\r\n")
            val out = sock.getOutputStream()
            out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            if (body != null) out.write(body)
            out.flush()

            val inp = BufferedInputStream(sock.getInputStream())
            val all = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (all.size() < 20 * 1024 * 1024) {
                val n = inp.read(buf)
                if (n <= 0) break
                all.write(buf, 0, n)
            }
            val raw = all.toByteArray()
            val splitIdx = findHeaderEnd(raw)
            if (splitIdx < 0) return 0 to "{}"
            val headText = String(raw, 0, splitIdx, Charsets.ISO_8859_1)
            val statusCode = headText.lineSequence().firstOrNull()?.split(' ')?.getOrNull(1)?.toIntOrNull() ?: 0
            val bodyText = String(raw, splitIdx + 4, raw.size - splitIdx - 4, Charsets.UTF_8)
            return statusCode to bodyText
        }
    }

    private fun findHeaderEnd(bytes: ByteArray): Int {
        for (i in 0..bytes.size - 4) {
            if (bytes[i] == '\r'.code.toByte() &&
                bytes[i + 1] == '\n'.code.toByte() &&
                bytes[i + 2] == '\r'.code.toByte() &&
                bytes[i + 3] == '\n'.code.toByte()
            ) return i
        }
        return -1
    }

    private fun applyMergedFacePayloads(
        ctx: Context,
        incoming: List<IncomingFacePayload>,
        isExplicitPinImport: Boolean
    ): FaceMergeSummary {
        val current = LocalMediaStore.loadAllFaceRecords(ctx).map { LocalMediaStore.materializeFullFaceRecord(ctx, it) }
        val summary = FaceTransferEngine.mergeFaces(
            existing = current,
            incoming = incoming,
            isExplicitPinImport = isExplicitPinImport
        )

        // Write imported thumbnails securely to encrypted Keystore storage
        for ((imgFileName, imgB64) in summary.imagesToWrite) {
            if (imgB64.length <= 800_000) {
                runCatching {
                    val clean = imgB64.substringAfterLast(',')
                    val bytes = Base64.decode(clean, Base64.DEFAULT)
                    if (bytes.size in 101..550_000) {
                        LocalMediaStore.writeFaceImageBytes(ctx, imgFileName, bytes)
                        LocalMediaStore.invalidateThumb("/media/faces_db/$imgFileName")
                    }
                }
            }
        }
        for (delFile in summary.filesToDelete) {
            LocalMediaStore.invalidateThumb("/media/faces_db/$delFile")
            runCatching { File(LocalMediaStore.facesDir(ctx), delFile).delete() }
        }

        // Backfill missing primary embedding & sync all unlimited samples into per-person encrypted sample store
        val finalized = summary.mergedRecords.map { rec ->
            val withEmb = if (!rec.deleted && rec.embedding == null && rec.imageFile.isNotBlank()) {
                val imgBytes = LocalMediaStore.readFaceImageBytes(ctx, rec.imageFile)
                var extractedEmb: FloatArray? = null
                if (imgBytes != null) {
                    val bmp = LocalMediaStore.decodeSampledBitmap(imgBytes, maxDimension = 640)
                    if (bmp != null) {
                        try {
                            val det = FaceAiEngine.detectFaces(ctx, bmp, 0.5f).maxByOrNull { it.w * it.h }
                            if (det != null) {
                                val aligned = FaceAiEngine.alignFace112(bmp, det.landmarks)
                                extractedEmb = try { FaceAiEngine.extractEmbedding(ctx, aligned) } finally { aligned.recycle() }
                            }
                        } finally {
                            bmp.recycle()
                        }
                    }
                }
                if (extractedEmb != null) rec.copy(embedding = extractedEmb) else rec
            } else {
                rec
            }
            if (!withEmb.deleted) LocalMediaStore.syncFaceSamplesFromMergedRecord(ctx, withEmb) else withEmb
        }

        LocalMediaStore.saveAllFaceRecords(ctx, finalized)
        FaceAiEngine.reloadFaceCache(ctx)
        return summary.copy(mergedRecords = finalized)
    }

    /**
     * PIN-encrypted compact Face Bundle export (`SDCF3:` = GZIP + 600k PBKDF2-HMAC-SHA256 + AES-256-GCM).
     * Exports ALL unlimited samples per person cleanly. Always invoke off main thread.
     */
    fun exportEncryptedBundleResult(ctx: Context, pin: String): Pair<Boolean, String> {
        val records = LocalMediaStore.loadAllFaceRecords(ctx).map { LocalMediaStore.materializeFullFaceRecord(ctx, it) }
        return FaceTransferEngine.exportBundlePure(
            records = records,
            pin = pin,
            imageB64Provider = { r ->
                if (r.deleted || r.imageFile.isBlank()) null
                else {
                    val rawBytes = LocalMediaStore.readFaceImageBytes(ctx, r.imageFile)
                    if (rawBytes != null && rawBytes.size in 100..450_000) {
                        val compact = compactThumbnailForTransfer(rawBytes)
                        Base64.encodeToString(compact, Base64.NO_WRAP)
                    } else null
                }
            }
        )
    }

    /** Convenience export returning raw bundle token (throws IllegalStateException if empty/invalid). */
    fun exportEncryptedBundle(ctx: Context, pin: String): String {
        val (ok, result) = exportEncryptedBundleResult(ctx, pin)
        if (!ok) throw IllegalStateException(result)
        return result
    }

    /** Exports encrypted `SDCF3:` face bundle to a transient `.sdcf` file in `sdcf_export/` for Android Share Sheet. */
    fun exportEncryptedBundleToShareFile(ctx: Context, pin: String): Pair<File?, String> {
        val (ok, tokenOrErr) = exportEncryptedBundleResult(ctx, pin)
        if (!ok) return null to tokenOrErr
        return try {
            LocalMediaStore.cleanupOldShareTempFiles(ctx)
            val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
            val outFile = File(LocalMediaStore.sdcfExportDir(ctx), "SmartDoorCam_Faces_$stamp.sdcf")
            outFile.writeText(tokenOrErr, Charsets.UTF_8)
            outFile to "تم تجهيز ملف الوجوه المشفّر للمشاركة"
        } catch (_: Exception) {
            null to "تعذر إنشاء ملف نقل الوجوه"
        }
    }

    /**
     * Imports & merges a PIN-encrypted Face Bundle (`SDCF3:`, `SDCF2:`, or legacy `SDCF1:`).
     * Tolerates line-wraps, spaces, surrounding text, bidi marks, and Arabic-Indic PIN digits.
     * Always invoke off the main thread (`Dispatchers.Default`).
     */
    fun importEncryptedBundle(ctx: Context, encoded: String, pin: String): Pair<Boolean, String> {
        return try {
            val dec = FaceTransferEngine.decryptAndParseBundlePure(encoded, pin)
            if (!dec.ok) return false to dec.errorMessage
            val summary = applyMergedFacePayloads(ctx, dec.payloads, isExplicitPinImport = true)
            val activeCount = LocalMediaStore.getActiveFaces(ctx).size
            true to FaceTransferEngine.formatImportSummaryArabic(summary, activeCount)
        } catch (_: Exception) {
            false to "تعذر استيراد الحزمة — تأكد من رمز الحماية وصلاحية الرمز"
        }
    }

    /** Imports a PIN-encrypted `.sdcf` / `.txt` face bundle directly from a user-selected document URI. */
    fun importEncryptedBundleFromUri(ctx: Context, uri: Uri, pin: String): Pair<Boolean, String> {
        return try {
            val bytes = ctx.contentResolver.openInputStream(uri)?.use { inp ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > 15 * 1024 * 1024) {
                        return false to "حجم الملف المختار كبير جداً"
                    }
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            } ?: return false to "تعذر قراءة ملف نقل الوجوه"
            val text = String(bytes, Charsets.UTF_8)
            importEncryptedBundle(ctx, text, pin)
        } catch (_: Exception) {
            false to "تعذر فتح ملف نقل الوجوه المختار"
        }
    }
}
