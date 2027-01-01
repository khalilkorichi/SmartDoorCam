package com.example.smartdoorcam

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import java.net.URLEncoder
import java.util.Base64
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HttpsURLConnection

/**
 * Reference to a camera-captured, cloud-encrypted alarm snapshot embedded inside Tuya DP payloads
 * (`initiative_message` v5.0 `files: [[bucket, path, aesKey, expireTs]]` or legacy v3.0/v4.0
 * `bucket` + `files: [[path, aesKey]]`).
 */
data class TuyaEncryptedSnapshotRef(
    val bucket: String,
    val objectPath: String,
    val aesKey: String,
    val expireTsSec: Long = 0L,
    val cmd: String = "",
    val eventTimeSec: Long = 0L,
    val version: String = "",
    val explicitIvHex: String = ""
)

/**
 * Decoded metadata extracted from a Tuya IPC alarm/doorbell DP value (`initiative_message`,
 * `doorbell_pic`, `movement_detect_pic`, `alarm_message`).
 */
data class TuyaAlarmPayload(
    val cmd: String = "",
    val type: String = "",
    val isAlarm: Boolean = false,
    val eventTimeSec: Long = 0L,
    val directHttpsUrl: String? = null,
    val encryptedRef: TuyaEncryptedSnapshotRef? = null,
    val rawDecodedJson: String? = null
)

enum class SnapshotFetchSource {
    DIRECT_URL,
    ENCRYPTED_ALARM_PIC,
    SHADOW_ALARM_PIC,
    CLOUD_CAMERA_CAPTURE
}

data class InstantSnapshotResult(
    val jpegBytes: ByteArray,
    val source: SnapshotFetchSource,
    val elapsedMs: Long,
    val eventTimeSec: Long = 0L,
    val cmd: String = ""
)

/**
 * Typed Tuya shadow trigger snapshot that decodes `initiative_message` Base64 `cmd` so cameras
 * reporting BOTH doorbell rings (`ipc_doorbell*`) and motion (`ipc_motion`) on DP 212 never miss rings!
 */
data class TypedTriggerShadow(
    val lastMotionTs: Long = 0L,
    val lastDoorbellTs: Long = 0L,
    val motionSwitch: Boolean = true,
    val motionPayload: TuyaAlarmPayload? = null,
    val doorbellPayload: TuyaAlarmPayload? = null
)

data class TuyaAlarmHistoryEntry(
    val eventTimeMs: Long,
    val isDoorbell: Boolean,
    val cmd: String,
    val alarmPayload: TuyaAlarmPayload? = null
)

/**
 * Pure-Kotlin, zero-Android-dependency parser and AES-CBC decryptor for Tuya IPC instant alarm
 * snapshots (`initiative_message` v5.0 / v3.0 / v4.0, `doorbell_pic`, `movement_detect_pic`,
 * `alarm_message`). 100% JVM-testable with strict SSRF, path-traversal, and image-magic validation.
 */
object TuyaAlarmSnapshotProtocol {
    private val DEVICE_ID_RE = Regex("^[A-Za-z0-9_-]{6,64}$")
    private val BUCKET_RE = Regex("^[A-Za-z0-9._-]{3,128}$")
    private val OBJECT_PATH_RE = Regex("^/[A-Za-z0-9/._-]{1,511}$")
    private val HEX_32_RE = Regex("^[0-9a-fA-F]{32}$")
    private val BASE64_CANDIDATE_RE = Regex("^[A-Za-z0-9+/=_-]{16,8192}$")
    private val DOORBELL_CMD_RE = Regex("""(?i)(?:^|[^a-z0-9])(ipc_doorbell|doorbell_ring|doorbell|ring)(?:$|[^a-z0-9])""")

    const val MAX_SNAPSHOT_BYTES = 8 * 1024 * 1024
    const val TUYA_HEADER_BYTES = 64
    const val TUYA_IV_OFFSET = 4
    const val TUYA_IV_LEN = 16
    const val SHADOW_MAX_AGE_MS = 45_000L
    const val SHADOW_CRON_MAX_AGE_MS = 120_000L
    const val SHADOW_EXPECTED_SLACK_MS = 10_000L

    fun isValidDeviceId(deviceId: String?): Boolean =
        !deviceId.isNullOrBlank() && DEVICE_ID_RE.matches(deviceId.trim())

    /** Tuya OpenAPI error codes indicating the endpoint is unsubscribed or denied on this project/device. */
    fun isPermanentPermissionError(errorCode: Int): Boolean =
        errorCode == 28841106 || errorCode == 28841101 || errorCode == 28841105 || errorCode == 1106

    /** Tuya OpenAPI error codes indicating IoT Core trial quota exhaustion or expired cloud subscription. */
    fun isQuotaError(errorCode: Int): Boolean =
        errorCode == 28841004 || errorCode == 28841002 || errorCode == 28841006

    /**
     * Strict freshness + expiry guard for shadow-fetched alarm snapshots so a stale hours-old photo
     * of a previous visitor can NEVER be mistaken for the person currently at the door.
     */
    fun isFreshShadowCandidate(
        itemTsMs: Long,
        expectedEventTsMs: Long,
        expireTsSec: Long,
        nowMs: Long,
        maxAgeMs: Long = SHADOW_MAX_AGE_MS
    ): Boolean {
        val normItem = DoorbellCallEngine.normalizeEpochMillis(itemTsMs)
        if (normItem <= 0L) return false
        if (kotlin.math.abs(nowMs - normItem) > maxAgeMs) return false
        val normExpected = DoorbellCallEngine.normalizeEpochMillis(expectedEventTsMs)
        if (normExpected > 0L && normItem < normExpected - SHADOW_EXPECTED_SLACK_MS) return false
        if (expireTsSec > 0L && (nowMs / 1_000L) >= expireTsSec) return false
        return true
    }

    fun isDoorbellPayload(code: String, payload: TuyaAlarmPayload): Boolean {
        val c = code.trim().lowercase(Locale.ROOT)
        if (c == "doorbell_pic" || c == "doorbell_active") return true
        return DOORBELL_CMD_RE.containsMatchIn(payload.cmd)
    }

    /** Validates JPEG (`FF D8 FF`) or PNG (`89 50 4E 47 0D 0A 1A 0A`) magic bytes. */
    fun isValidImageMagic(bytes: ByteArray?): Boolean {
        if (bytes == null || bytes.size < 16) return false
        val isJpeg = (bytes[0].toInt() and 0xFF) == 0xFF &&
            (bytes[1].toInt() and 0xFF) == 0xD8 &&
            (bytes[2].toInt() and 0xFF) == 0xFF
        val isPng = (bytes[0].toInt() and 0xFF) == 0x89 &&
            (bytes[1].toInt() and 0xFF) == 0x50 &&
            (bytes[2].toInt() and 0xFF) == 0x4E &&
            (bytes[3].toInt() and 0xFF) == 0x47 &&
            (bytes[4].toInt() and 0xFF) == 0x0D &&
            (bytes[5].toInt() and 0xFF) == 0x0A &&
            (bytes[6].toInt() and 0xFF) == 0x1A &&
            (bytes[7].toInt() and 0xFF) == 0x0A
        return isJpeg || isPng
    }

    /** Safely Base64-decodes a Tuya DP raw string into UTF-8 JSON if it looks like Base64-encoded JSON. */
    fun tryDecodeBase64Json(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        // Return plaintext JSON untouched (before stripping spaces!) so string values stay intact.
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) return trimmed
        val compact = trimmed.replace("\r", "").replace("\n", "").replace(" ", "")
        if (!BASE64_CANDIDATE_RE.matches(compact)) return null
        val normalized = compact.replace('-', '+').replace('_', '/')
        val padded = when (normalized.length % 4) {
            2 -> "$normalized=="
            3 -> "$normalized="
            1 -> return null
            else -> normalized
        }
        val decoded = try {
            String(Base64.getDecoder().decode(padded), Charsets.UTF_8).trim()
        } catch (_: Exception) {
            return null
        }
        return decoded.takeIf { it.startsWith("{") && it.endsWith("}") }
    }

    /**
     * Parses raw Tuya DP values (`String`, Base64 JSON string, or `Map`) into structured [TuyaAlarmPayload].
     * Supports:
     * - Direct HTTPS snapshot URLs
     * - Tuya `v5.0` `initiative_message`: `{"v":"5.0","cmd":"ipc_motion","type":"image","files":[[bucket, path, key, expireTs]]}`
     * - Tuya `v3.0`/`v4.0`: `{"v":"3.0","bucket":"ty-eu-...","files":[[path, key]]}`
     */
    fun parseAlarmPayload(rawValue: Any?): TuyaAlarmPayload? {
        return when (rawValue) {
            null -> null
            is String -> {
                val trimmed = rawValue.trim()
                if (trimmed.isEmpty()) return null
                DoorbellCallEngine.sanitizeSnapshotUrl(trimmed)?.let { direct ->
                    return TuyaAlarmPayload(directHttpsUrl = direct)
                }
                val jsonText = tryDecodeBase64Json(trimmed) ?: return null
                val map = DoorbellCallEngine.PureJsonParser.parseObject(jsonText) ?: return null
                parseAlarmMap(map, jsonText)
            }
            is Map<*, *> -> parseAlarmMap(rawValue, null)
            else -> null
        }
    }

    private fun parseAlarmMap(map: Map<*, *>, rawJson: String?): TuyaAlarmPayload? {
        val cmd = strField(map["cmd"]).ifEmpty { strField(map["event"]) }.ifEmpty { strField(map["action"]) }
        val type = strField(map["type"])
        val version = strField(map["v"])
        val isAlarm = (map["alarm"] as? Boolean) == true
        val eventTimeSec = normalizeSec(longField(map["time"]).takeIf { it > 0L } ?: longField(map["t"]))
        val topBucket = strField(map["bucket"])
        val topIvHex = strField(map["iv"])

        val directUrl = listOf(
            map["picUrl"], map["pic_url"], map["url"], map["snapshot"], map["image_url"]
        ).firstNotNullOfOrNull { DoorbellCallEngine.sanitizeSnapshotUrl(it as? String) }

        val encryptedRef = extractEncryptedFileRef(
            filesObj = map["files"],
            topBucket = topBucket,
            cmd = cmd,
            eventTimeSec = eventTimeSec,
            version = version,
            topIvHex = topIvHex
        )

        if (cmd.isEmpty() && type.isEmpty() && directUrl == null && encryptedRef == null && !isAlarm) {
            return null
        }
        return TuyaAlarmPayload(
            cmd = cmd,
            type = type,
            isAlarm = isAlarm,
            eventTimeSec = eventTimeSec,
            directHttpsUrl = directUrl,
            encryptedRef = encryptedRef,
            rawDecodedJson = rawJson
        )
    }

    private fun extractEncryptedFileRef(
        filesObj: Any?,
        topBucket: String,
        cmd: String,
        eventTimeSec: Long,
        version: String,
        topIvHex: String
    ): TuyaEncryptedSnapshotRef? {
        val list = filesObj as? List<*> ?: return null
        for (item in list) {
            val tuple = item as? List<*> ?: continue
            if (tuple.size < 2) continue

            var bucket = ""
            var path = ""
            var key = ""
            var expireSec = 0L
            var ivHex = topIvHex

            when {
                // Tuya v5.0 4-tuple: [bucket, objectPath, aesKey, expireTs] (or 3-tuple [bucket, objectPath, aesKey])
                tuple.size >= 3 && !strField(tuple[0]).startsWith("/") && strField(tuple[1]).startsWith("/") -> {
                    bucket = strField(tuple[0])
                    path = strField(tuple[1])
                    key = strField(tuple[2])
                    if (tuple.size >= 4) {
                        expireSec = normalizeSec(longField(tuple[3]))
                    }
                }
                // Legacy v3.0/v4.0: top-level bucket + [objectPath, aesKey] (or [objectPath, aesKey, iv])
                topBucket.isNotEmpty() -> {
                    bucket = topBucket
                    path = strField(tuple[0])
                    key = strField(tuple[1])
                    if (tuple.size >= 3 && ivHex.isEmpty()) {
                        val third = strField(tuple[2])
                        if (HEX_32_RE.matches(third)) ivHex = third
                    }
                }
                else -> continue
            }

            val cleanPath = sanitizeObjectPath(path) ?: continue
            if (!BUCKET_RE.matches(bucket)) continue
            if (!isValidAesKeyString(key)) continue

            return TuyaEncryptedSnapshotRef(
                bucket = bucket,
                objectPath = cleanPath,
                aesKey = key,
                expireTsSec = expireSec,
                cmd = cmd,
                eventTimeSec = eventTimeSec,
                version = version,
                explicitIvHex = ivHex
            )
        }
        return null
    }

    fun sanitizeObjectPath(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        val withSlash = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
        if (!OBJECT_PATH_RE.matches(withSlash)) return null
        if (withSlash.contains("..") || withSlash.contains("//")) return null
        return withSlash
    }

    private fun isValidAesKeyString(key: String): Boolean {
        val utf8Len = key.toByteArray(Charsets.UTF_8).size
        return utf8Len == 16 || utf8Len == 24 || utf8Len == 32
    }

    /**
     * Builds validated, alphabetically-sorted Tuya OpenAPI query paths for `GET /v1.0/devices/{id}/movement-configs`.
     * Returns raw-slash variant first (matching `@tuya/tuya-connector-nodejs` / Tuya v2 signing) and URL-encoded
     * variant second as fallback in case gateway requires encoded `%2F`.
     */
    fun buildMovementConfigsPaths(deviceId: String, bucket: String, objectPath: String): List<String> {
        val dev = deviceId.trim()
        val bkt = bucket.trim()
        val path = sanitizeObjectPath(objectPath) ?: return emptyList()
        if (!DEVICE_ID_RE.matches(dev) || !BUCKET_RE.matches(bkt)) return emptyList()

        val encBucket = URLEncoder.encode(bkt, "UTF-8").replace("+", "%20")
        val encPath = URLEncoder.encode(path, "UTF-8").replace("+", "%20")
        val rawPathQuery = "/v1.0/devices/$dev/movement-configs?bucket=$encBucket&file_path=$path"
        val encPathQuery = "/v1.0/devices/$dev/movement-configs?bucket=$encBucket&file_path=$encPath"
        return if (rawPathQuery == encPathQuery) listOf(rawPathQuery) else listOf(rawPathQuery, encPathQuery)
    }

    /**
     * Decrypts a downloaded Tuya cloud alarm image file into a verified JPEG/PNG byte array:
     * 1. Returns plaintext JPEG/PNG directly if the server already returned an unencrypted image.
     * 2. Decrypts Tuya's standard 64-byte encrypted container (`IV = bytes[4..20]`, `cipher = bytes[64..]`,
     *    `AES/CBC/PKCS5Padding`) and verifies JPEG/PNG magic bytes.
     * 3. Falls back safely to explicit IV or 16-byte IV prefix (`IV = bytes[0..16]`, `cipher = bytes[16..]`)
     *    ONLY when the resulting buffer starts with genuine JPEG/PNG magic bytes.
     */
    fun decryptTuyaEncryptedImage(
        rawBytes: ByteArray,
        aesKey: String,
        explicitIvHex: String = ""
    ): ByteArray? {
        if (rawBytes.isEmpty()) return null
        if (isValidImageMagic(rawBytes)) return rawBytes

        val keyCandidates = buildAesKeyCandidates(aesKey)
        if (keyCandidates.isEmpty()) return null
        val explicitIv = parseHexBytes(explicitIvHex)?.takeIf { it.size == 16 }

        for (keyBytes in keyCandidates) {
            // 1. Standard Tuya encrypted file header (64 bytes, IV at [4..20], ciphertext at [64..])
            if (rawBytes.size > TUYA_HEADER_BYTES) {
                val headerIv = rawBytes.copyOfRange(TUYA_IV_OFFSET, TUYA_IV_OFFSET + TUYA_IV_LEN)
                val cipherBody = rawBytes.copyOfRange(TUYA_HEADER_BYTES, rawBytes.size)
                tryAesCbcDecrypt(cipherBody, keyBytes, headerIv)?.let { return it }

                if (explicitIv != null) {
                    tryAesCbcDecrypt(cipherBody, keyBytes, explicitIv)?.let { return it }
                }
            }

            // 2. Explicit IV over full ciphertext buffer (v4.0 variant without 64-byte header)
            if (explicitIv != null && rawBytes.size >= 16) {
                tryAesCbcDecrypt(rawBytes, keyBytes, explicitIv)?.let { return it }
            }

            // 3. Compact 16-byte IV prefix + ciphertext
            if (rawBytes.size > 32) {
                val prefixIv = rawBytes.copyOfRange(0, 16)
                val body = rawBytes.copyOfRange(16, rawBytes.size)
                tryAesCbcDecrypt(body, keyBytes, prefixIv)?.let { return it }
            }
        }
        return null
    }

    private fun buildAesKeyCandidates(aesKey: String): List<ByteArray> {
        val clean = aesKey.trim()
        if (clean.isEmpty()) return emptyList()
        val out = ArrayList<ByteArray>(2)
        val utf8 = clean.toByteArray(Charsets.UTF_8)
        if (utf8.size == 16 || utf8.size == 24 || utf8.size == 32) {
            out.add(utf8)
        }
        if (HEX_32_RE.matches(clean)) {
            parseHexBytes(clean)?.let { raw16 ->
                if (raw16.size == 16) out.add(raw16)
            }
        }
        return out
    }

    private fun tryAesCbcDecrypt(cipherBytes: ByteArray, keyBytes: ByteArray, ivBytes: ByteArray): ByteArray? {
        if (cipherBytes.isEmpty() || cipherBytes.size % 16 != 0 || ivBytes.size != 16) return null
        return try {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
            val plain = cipher.doFinal(cipherBytes)
            plain.takeIf { isValidImageMagic(it) }
        } catch (_: Exception) {
            null
        }
    }

    /** Safely extracts an SSRF-checked HTTPS URL from a Tuya OpenAPI JSON response (`result` string or `result.url`). */
    fun extractHttpsUrlFromApiResponse(responseJson: String?): String? {
        if (responseJson.isNullOrBlank()) return null
        val root = DoorbellCallEngine.PureJsonParser.parseObject(responseJson) ?: return null
        if (root["success"] == false) return null
        val res = root["result"] ?: return null
        return when (res) {
            is String -> DoorbellCallEngine.sanitizeSnapshotUrl(res)
            is Map<*, *> -> listOf(
                res["url"], res["download_url"], res["pic_url"], res["picUrl"], res["file_url"]
            ).firstNotNullOfOrNull { DoorbellCallEngine.sanitizeSnapshotUrl(it as? String) }
            else -> null
        }
    }

    private fun parseHexBytes(hex: String): ByteArray? {
        val clean = hex.trim()
        if (clean.isEmpty() || clean.length % 2 != 0) return null
        return try {
            ByteArray(clean.length / 2) { idx ->
                clean.substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun strField(v: Any?): String = (v as? String)?.trim().orEmpty()

    private fun longField(v: Any?): Long = when (v) {
        is Long -> v
        is Int -> v.toLong()
        is Number -> v.toLong()
        is String -> v.trim().toLongOrNull() ?: 0L
        else -> 0L
    }

    private fun normalizeSec(raw: Long): Long {
        if (raw <= 0L) return 0L
        return if (raw > 10_000_000_000L) raw / 1_000L else raw
    }

    /**
     * Pure JVM-testable parser for `/v2.0/cloud/thing/{id}/shadow/properties` that decodes
     * `initiative_message` (`dp_id=212`) Base64 `cmd` to separate `ipc_doorbell*` rings from `ipc_motion`,
     * while preserving compatibility with legacy `doorbell_active` / `doorbell_pic` DPs.
     */
    fun parseTypedTriggerShadow(shadowJson: String?): TypedTriggerShadow {
        if (shadowJson.isNullOrBlank()) return TypedTriggerShadow()
        val root = DoorbellCallEngine.PureJsonParser.parseObject(shadowJson) ?: return TypedTriggerShadow()
        if (root["success"] == false) return TypedTriggerShadow()
        val result = root["result"] as? Map<*, *> ?: return TypedTriggerShadow()
        val props = result["properties"] as? List<*> ?: return TypedTriggerShadow()

        var lastMotionTs = 0L
        var lastDoorbellTs = 0L
        var motionSwitch = true
        var motionPayload: TuyaAlarmPayload? = null
        var doorbellPayload: TuyaAlarmPayload? = null

        for (item in props) {
            val map = item as? Map<*, *> ?: continue
            val code = strField(map["code"]).lowercase(Locale.ROOT)
            val ts = DoorbellCallEngine.normalizeEpochMillis(longField(map["time"]))
            val rawVal = map["value"]
            when (code) {
                "motion_switch" -> {
                    if (rawVal is Boolean) motionSwitch = rawVal
                }
                "doorbell_active", "doorbell_pic" -> {
                    if (ts > lastDoorbellTs) {
                        val parsed = parseAlarmPayload(rawVal)
                        doorbellPayload = when {
                            parsed != null -> parsed
                            ts > lastDoorbellTs + 5_000L -> null
                            else -> doorbellPayload
                        }
                        lastDoorbellTs = ts
                    }
                }
                "initiative_message", "alarm_message", "movement_detect_pic" -> {
                    val parsed = parseAlarmPayload(rawVal)
                    val isDb = parsed != null && isDoorbellPayload(code, parsed)
                    if (isDb) {
                        if (ts > lastDoorbellTs) {
                            lastDoorbellTs = ts
                            doorbellPayload = parsed
                        }
                    } else if (ts > lastMotionTs) {
                        motionPayload = when {
                            parsed != null -> parsed
                            ts > lastMotionTs + 5_000L -> null
                            else -> motionPayload
                        }
                        lastMotionTs = ts
                    }
                }
            }
        }
        return TypedTriggerShadow(
            lastMotionTs = lastMotionTs,
            lastDoorbellTs = lastDoorbellTs,
            motionSwitch = motionSwitch,
            motionPayload = motionPayload,
            doorbellPayload = doorbellPayload
        )
    }

    /**
     * Pure JVM-testable parser for `/v2.0/cloud/thing/{id}/report-logs?codes=initiative_message,...`.
     * Extracts exact camera-side timestamps and classifies each entry (`ipc_doorbell*` vs motion).
     */
    fun parseReportLogsEntries(logsJson: String?): List<TuyaAlarmHistoryEntry> {
        if (logsJson.isNullOrBlank()) return emptyList()
        val root = DoorbellCallEngine.PureJsonParser.parseObject(logsJson) ?: return emptyList()
        if (root["success"] == false) return emptyList()
        val result = root["result"] as? Map<*, *> ?: return emptyList()
        val logs = (result["logs"] as? List<*>) ?: (result["list"] as? List<*>) ?: return emptyList()

        val out = ArrayList<TuyaAlarmHistoryEntry>(logs.size)
        for (item in logs) {
            val map = item as? Map<*, *> ?: continue
            val code = strField(map["code"]).lowercase(Locale.ROOT)
            if (code != "initiative_message" &&
                code != "doorbell_pic" &&
                code != "doorbell_active" &&
                code != "movement_detect_pic" &&
                code != "alarm_message"
            ) {
                continue
            }
            val tsMs = DoorbellCallEngine.normalizeEpochMillis(
                longField(map["event_time"]).takeIf { it > 0L } ?: longField(map["time"])
            )
            if (tsMs <= 0L) continue
            val rawVal = map["value"]
            val parsed = parseAlarmPayload(rawVal)
            val isDb = code == "doorbell_pic" || code == "doorbell_active" ||
                (parsed != null && isDoorbellPayload(code, parsed))
            val cmd = parsed?.cmd?.ifBlank { code } ?: code
            out.add(
                TuyaAlarmHistoryEntry(
                    eventTimeMs = tsMs,
                    isDoorbell = isDb,
                    cmd = cmd,
                    alarmPayload = parsed
                )
            )
        }
        return out.sortedByDescending { it.eventTimeMs }
    }

    /**
     * Collapses closely spaced cloud triggers (e.g. `ipc_doorbell_to_154` + `ipc_doorbell` 1s apart)
     * and filters out events already captured locally (within ±45s) or older than [minTsExclusiveMs].
     * Always prefers doorbell rings over generic motion inside the same 25s collapse window, and when
     * [existingDoorbellEpochSecs] is supplied, never lets a generic local motion suppress a doorbell ring!
     */
    fun collapseAndFilterBackfill(
        entries: List<TuyaAlarmHistoryEntry>,
        existingVisitEpochSecs: List<Long>,
        minTsExclusiveMs: Long,
        nowMs: Long,
        collapseWindowMs: Long = 25_000L,
        localMatchSlackSec: Long = 90L,
        existingDoorbellEpochSecs: List<Long>? = null
    ): List<TuyaAlarmHistoryEntry> {
        if (entries.isEmpty()) return emptyList()
        // Sort oldest -> newest so collapsing merges bursts cleanly in chronological order
        val fresh = entries
            .filter { it.eventTimeMs > minTsExclusiveMs && it.eventTimeMs <= nowMs + 60_000L }
            .sortedBy { it.eventTimeMs }
        if (fresh.isEmpty()) return emptyList()

        val collapsed = ArrayList<TuyaAlarmHistoryEntry>(fresh.size)
        for (entry in fresh) {
            val prev = collapsed.lastOrNull()
            if (prev != null && (entry.eventTimeMs - prev.eventTimeMs) <= collapseWindowMs) {
                // Within same trigger burst: keep doorbell if either is doorbell, and keep payload with encryptedRef
                val keepEntry = when {
                    entry.isDoorbell && !prev.isDoorbell -> entry
                    !entry.isDoorbell && prev.isDoorbell -> prev
                    prev.alarmPayload?.encryptedRef == null && entry.alarmPayload?.encryptedRef != null -> entry
                    else -> prev
                }
                collapsed[collapsed.lastIndex] = keepEntry
            } else {
                collapsed.add(entry)
            }
        }

        // Exclude any entry already covered locally within ±45s (doorbell rings check doorbell timestamps only when supplied!)
        return collapsed.filter { item ->
            val sec = item.eventTimeMs / 1_000L
            val compareSecs = if (item.isDoorbell && existingDoorbellEpochSecs != null) {
                existingDoorbellEpochSecs
            } else {
                existingVisitEpochSecs
            }
            compareSecs.none { existingSec ->
                kotlin.math.abs(existingSec - sec) <= localMatchSlackSec
            }
        }.sortedByDescending { it.eventTimeMs }
    }

    /**
     * One-to-one matcher pairing recent photoless local events (`motion` / `doorbell_ring`) with their
     * closest unexpired cloud alarm entry (within [matchSlackSec]) so upgrading after API authorization
     * or transient network hiccups populates real hardware photos in-place without duplicate attachments.
     */
    fun matchPhotolessEventsToCloudLogs(
        photolessLocalEvents: List<Pair<String, Pair<Long, Boolean>>>, // (eventId, (epochSec, isDoorbell))
        cloudEntries: List<TuyaAlarmHistoryEntry>,
        nowSec: Long,
        matchSlackSec: Long = 90L,
        maxMatches: Int = 8
    ): List<Pair<String, TuyaAlarmHistoryEntry>> {
        if (photolessLocalEvents.isEmpty() || cloudEntries.isEmpty() || maxMatches <= 0) return emptyList()
        val eligibleCloud = cloudEntries.filter { entry ->
            val p = entry.alarmPayload ?: return@filter false
            val hasDirect = p.directHttpsUrl != null
            val ref = p.encryptedRef
            val hasUnexpiredEnc = ref != null && (ref.expireTsSec <= 0L || nowSec < ref.expireTsSec)
            hasDirect || hasUnexpiredEnc
        }
        if (eligibleCloud.isEmpty()) return emptyList()

        val candidates = ArrayList<Triple<Long, Int, String>>()
        for ((eventId, meta) in photolessLocalEvents) {
            val (localSec, isDoorbell) = meta
            if (localSec <= 0L) continue
            for (i in eligibleCloud.indices) {
                val c = eligibleCloud[i]
                if (c.isDoorbell != isDoorbell) continue
                val delta = kotlin.math.abs((c.eventTimeMs / 1_000L) - localSec)
                if (delta <= matchSlackSec) {
                    candidates.add(Triple(delta, i, eventId))
                }
            }
        }
        // Closest timestamp pairs win first (tie-break: newest cloud entry first) for strict 1-to-1 accuracy
        candidates.sortWith(compareBy<Triple<Long, Int, String>> { it.first }.thenByDescending { eligibleCloud[it.second].eventTimeMs })

        val usedCloudIndices = HashSet<Int>(eligibleCloud.size)
        val usedLocalIds = HashSet<String>(photolessLocalEvents.size)
        val matches = ArrayList<Pair<String, TuyaAlarmHistoryEntry>>(minOf(photolessLocalEvents.size, maxMatches))
        for ((_, cloudIdx, eventId) in candidates) {
            if (matches.size >= maxMatches) break
            if (cloudIdx in usedCloudIndices || eventId in usedLocalIds) continue
            usedCloudIndices.add(cloudIdx)
            usedLocalIds.add(eventId)
            matches.add(eventId to eligibleCloud[cloudIdx])
        }
        return matches.sortedByDescending { it.second.eventTimeMs }
    }
}

/**
 * Isolated HTTPS resolver for instant Tuya IPC alarm snapshots (0.5–1.8s latency, ZERO WebRTC needed!):
 * 1. Direct HTTPS URL (if provided in Pulsar DP payload)
 * 2. Encrypted hardware alarm JPEG (`initiative_message` / `doorbell_pic`) resolved via `movement-configs` + AES-CBC
 * 3. Shadow lookup fallback (`GET /v2.0/cloud/thing/{id}/shadow/properties`) when triggered by shadow polling
 * 4. Tuya Camera Service fast cloud capture (`POST /v1.0/cameras/{id}/actions/capture`)
 *
 * Strictly enforces HTTPS-only, zero-SSRF redirect validation, bounded timeouts (5s/7s), and 8 MB body cap.
 */
object TuyaAlarmSnapshotClient {
    private const val TAG = "TuyaAlarmSnapshot"
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 7_000
    private const val FAST_DOORBELL_CONNECT_TIMEOUT_MS = 2_800
    private const val FAST_DOORBELL_READ_TIMEOUT_MS = 4_000
    private const val MAX_REDIRECTS = 2
    private const val UNSUPPORTED_CACHE_TTL_MS = 24L * 60L * 60L * 1_000L
    private const val MOVEMENT_CONFIGS_UNSUPPORTED_TTL_MS = 2L * 60L * 60L * 1_000L
    private const val CAP_PREFS_NAME = "sdc_tuya_cap_cache"
    private const val KEY_CAP_CACHE_VERSION = "__cap_cache_version__"
    private const val CURRENT_CAP_CACHE_VERSION = 2
    private const val HISTORY_PREFS_NAME = "sdc_cloud_history_sync"
    private const val KEY_LAST_BACKFILL_CURSOR_MS = "last_backfill_cursor_ms"
    private const val KEY_HANDLED_TRIGGER_SECS = "handled_trigger_secs"
    private const val BACKFILL_MIN_INTERVAL_MS = 300_000L
    private const val MAX_BACKFILL_SNAPSHOTS_PER_SYNC = 8
    private const val MAX_ENRICH_SNAPSHOTS_PER_SYNC = 8
    private const val V1_ALARM_LOG_CODES = "initiative_message,doorbell_pic"

    private val unsupportedUntilMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val backfillLock = Any()
    @Volatile
    private var lastBackfillAttemptMs = 0L
    @Volatile
    private var appCtxRef: Context? = null
    @Volatile
    private var prefsHydrated = false

    /** Binds ApplicationContext so unsupported capability entries persist across restarts, auto-clearing stale pre-authorization cache on version bump. */
    fun init(ctx: Context) {
        val appCtx = ctx.applicationContext
        appCtxRef = appCtx
        if (!prefsHydrated) {
            prefsHydrated = true
            runCatching {
                val sp = appCtx.getSharedPreferences(CAP_PREFS_NAME, Context.MODE_PRIVATE)
                val storedVer = sp.getInt(KEY_CAP_CACHE_VERSION, 1)
                if (storedVer < CURRENT_CAP_CACHE_VERSION) {
                    unsupportedUntilMs.clear()
                    sp.edit().clear().putInt(KEY_CAP_CACHE_VERSION, CURRENT_CAP_CACHE_VERSION).apply()
                    return@runCatching
                }
                val now = System.currentTimeMillis()
                for ((k, v) in sp.all) {
                    if (k == KEY_CAP_CACHE_VERSION) continue
                    val until = (v as? Long) ?: continue
                    if (until > now) unsupportedUntilMs.putIfAbsent(k, until)
                }
            }
        }
    }

    private fun capabilityKey(creds: TuyaCredentials, feature: String): String =
        "${creds.endpoint.trim()}|${creds.accessId.trim()}|${creds.deviceId.trim()}|$feature"

    private fun isFeatureCachedUnsupported(creds: TuyaCredentials, feature: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val key = capabilityKey(creds, feature)
        val until = unsupportedUntilMs[key] ?: return false
        if (nowMs >= until) {
            unsupportedUntilMs.remove(key, until)
            runCatching {
                appCtxRef?.getSharedPreferences(CAP_PREFS_NAME, Context.MODE_PRIVATE)?.edit()?.remove(key)?.apply()
            }
            return false
        }
        return true
    }

    internal fun markFeatureUnsupported(creds: TuyaCredentials, feature: String, nowMs: Long = System.currentTimeMillis()) {
        val key = capabilityKey(creds, feature)
        val ttl = if (feature == "movement_configs") MOVEMENT_CONFIGS_UNSUPPORTED_TTL_MS else UNSUPPORTED_CACHE_TTL_MS
        val until = nowMs + ttl
        unsupportedUntilMs[key] = until
        runCatching {
            appCtxRef?.getSharedPreferences(CAP_PREFS_NAME, Context.MODE_PRIVATE)?.edit()
                ?.putInt(KEY_CAP_CACHE_VERSION, CURRENT_CAP_CACHE_VERSION)
                ?.putLong(key, until)
                ?.apply()
        }
    }

    internal fun isFeatureUnsupportedForTests(creds: TuyaCredentials, feature: String, nowMs: Long = System.currentTimeMillis()): Boolean =
        isFeatureCachedUnsupported(creds, feature, nowMs)

    fun clearCapabilityCache() {
        unsupportedUntilMs.clear()
        runCatching {
            appCtxRef?.getSharedPreferences(CAP_PREFS_NAME, Context.MODE_PRIVATE)?.edit()
                ?.clear()
                ?.putInt(KEY_CAP_CACHE_VERSION, CURRENT_CAP_CACHE_VERSION)
                ?.apply()
        }
    }

    fun fetchAlarmSnapshotSync(
        creds: TuyaCredentials,
        alarmPayload: TuyaAlarmPayload? = null,
        expectedEventTsMs: Long = 0L,
        preferDoorbellOnly: Boolean = false,
        allowShadowLookup: Boolean = true,
        allowCloudCaptureFallback: Boolean = true,
        fastDoorbellTimeout: Boolean = false,
        shadowMaxAgeMs: Long = TuyaAlarmSnapshotProtocol.SHADOW_MAX_AGE_MS,
        allowLogLookup: Boolean = false
    ): InstantSnapshotResult? {
        if (!creds.isConfigured() || !TuyaAlarmSnapshotProtocol.isValidDeviceId(creds.deviceId)) return null
        if (TuyaCloudClient.isQuotaExhaustedNow(creds)) return null
        val t0 = System.currentTimeMillis()
        val connectTimeout = if (fastDoorbellTimeout) FAST_DOORBELL_CONNECT_TIMEOUT_MS else CONNECT_TIMEOUT_MS
        val readTimeout = if (fastDoorbellTimeout) FAST_DOORBELL_READ_TIMEOUT_MS else READ_TIMEOUT_MS

        // Tier 1 + 2: Resolve directly from Pulsar-delivered payload (exact hardware trigger moment!)
        if (alarmPayload != null) {
            resolveFromPayloadSync(creds, alarmPayload, t0, fromShadow = false, connectTimeout, readTimeout)?.let { return it }
        }

        // Tier 3: If payload was absent (e.g. triggered via shadow poll or Cloudflare Cron FCM wake),
        // fetch latest FRESH DP value from shadow properties (skipping immediately if movement-configs is cached unsupported).
        if (alarmPayload == null && allowShadowLookup && !isFeatureCachedUnsupported(creds, "movement_configs", t0)) {
            val shadowPayload = fetchLatestAlarmPayloadFromShadowSync(
                creds = creds,
                expectedEventTsMs = expectedEventTsMs,
                preferDoorbellOnly = preferDoorbellOnly,
                nowMs = t0,
                maxAgeMs = shadowMaxAgeMs
            )
            if (shadowPayload != null) {
                resolveFromPayloadSync(creds, shadowPayload, t0, fromShadow = true, connectTimeout, readTimeout)?.let { return it }
            }
            // Tier 3b: Targeted v1 logs lookup when shadow was overwritten or delayed past shadow window
            if (allowLogLookup && expectedEventTsMs > 0L && !TuyaCloudClient.isQuotaExhaustedNow(creds) && !isFeatureCachedUnsupported(creds, "movement_configs", t0)) {
                val logPayload = fetchAlarmPayloadFromLogsSync(
                    creds = creds,
                    expectedEventTsMs = expectedEventTsMs,
                    preferDoorbellOnly = preferDoorbellOnly,
                    nowMs = t0
                )
                if (logPayload != null) {
                    resolveFromPayloadSync(creds, logPayload, t0, fromShadow = true, connectTimeout, readTimeout)?.let { return it }
                }
            }
        }

        // Tier 4: Fast Tuya Camera Service cloud capture (~1–2s, zero WebRTC slot burn!)
        // Skip immediately (0ms!) if previously denied (1106) or IoT Core quota is exhausted.
        if (allowCloudCaptureFallback && !TuyaCloudClient.isQuotaExhaustedNow(creds) && !isFeatureCachedUnsupported(creds, "camera_capture", t0)) {
            captureViaCameraServiceSync(creds, t0, connectTimeout, readTimeout)?.let { return it }
        }

        return null
    }

    private fun resolveFromPayloadSync(
        creds: TuyaCredentials,
        payload: TuyaAlarmPayload,
        startedAtMs: Long,
        fromShadow: Boolean,
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = READ_TIMEOUT_MS
    ): InstantSnapshotResult? {
        // 1) Direct HTTPS URL
        payload.directHttpsUrl?.let { directUrl ->
            val raw = downloadHttpsBytesSync(directUrl, connectTimeoutMs, readTimeoutMs)
            if (raw != null && TuyaAlarmSnapshotProtocol.isValidImageMagic(raw)) {
                val elapsed = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(1L)
                if (BuildConfig.DEBUG) {
                    Log.d(TAG, "Instant snapshot ok via DIRECT_URL (${raw.size}B in ${elapsed}ms)")
                }
                return InstantSnapshotResult(
                    jpegBytes = raw,
                    source = if (fromShadow) SnapshotFetchSource.SHADOW_ALARM_PIC else SnapshotFetchSource.DIRECT_URL,
                    elapsedMs = elapsed,
                    eventTimeSec = payload.eventTimeSec,
                    cmd = payload.cmd
                )
            }
        }

        // 2) Encrypted hardware alarm snapshot (bucket + objectPath + AES-CBC key)
        val ref = payload.encryptedRef ?: return null
        if (ref.expireTsSec > 0L && (startedAtMs / 1_000L) >= ref.expireTsSec) return null
        if (isFeatureCachedUnsupported(creds, "movement_configs", startedAtMs)) return null
        val candidatePaths = TuyaAlarmSnapshotProtocol.buildMovementConfigsPaths(
            deviceId = creds.deviceId,
            bucket = ref.bucket,
            objectPath = ref.objectPath
        )
        for (apiPath in candidatePaths) {
            val signedResp = runCatching {
                TuyaCloudClient.signedRequestSync(creds, "GET", apiPath)
            }.getOrNull() ?: break

            val downloadUrl = TuyaAlarmSnapshotProtocol.extractHttpsUrlFromApiResponse(signedResp.toString())
            if (downloadUrl != null) {
                val raw = downloadHttpsBytesSync(downloadUrl, connectTimeoutMs, readTimeoutMs)
                if (raw != null) {
                    val plain = TuyaAlarmSnapshotProtocol.decryptTuyaEncryptedImage(
                        rawBytes = raw,
                        aesKey = ref.aesKey,
                        explicitIvHex = ref.explicitIvHex
                    )
                    if (plain != null) {
                        val elapsed = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(1L)
                        if (BuildConfig.DEBUG) {
                            Log.d(TAG, "Instant alarm snapshot decrypted (${plain.size}B in ${elapsed}ms, cmd=${ref.cmd})")
                        }
                        return InstantSnapshotResult(
                            jpegBytes = plain,
                            source = if (fromShadow) SnapshotFetchSource.SHADOW_ALARM_PIC else SnapshotFetchSource.ENCRYPTED_ALARM_PIC,
                            elapsedMs = elapsed,
                            eventTimeSec = ref.eventTimeSec.takeIf { it > 0L } ?: payload.eventTimeSec,
                            cmd = ref.cmd.ifEmpty { payload.cmd }
                        )
                    } else if (BuildConfig.DEBUG) {
                        Log.w(TAG, "Encrypted snapshot downloaded (${raw.size}B) but AES-CBC decrypt/magic check failed")
                    }
                }
                break
            } else {
                val errCode = signedResp.optInt("code", 0)
                if (BuildConfig.DEBUG) {
                    val safeMsg = LogRedactionPolicy.redact(signedResp.optString("msg", ""), 80)
                    Log.d(TAG, "movement-configs returned code=$errCode ($safeMsg)")
                }
                if (TuyaAlarmSnapshotProtocol.isPermanentPermissionError(errCode)) {
                    markFeatureUnsupported(creds, "movement_configs")
                    break
                }
                // Only retry alternate encoding on signature mismatch (1004); stop immediately on other errors
                if (errCode != 1004) break
            }
        }
        return null
    }

    /**
     * Typed 1-call shadow trigger poll that decodes `initiative_message` Base64 `cmd` so doorbell presses
     * reported on DP 212 (`ipc_doorbell` / `ipc_doorbell_to_154`) trigger incoming calls immediately
     * and carry their parsed [TuyaAlarmPayload] with zero duplicate shadow round-trips.
     */
    fun pollTypedTriggerShadowSync(creds: TuyaCredentials): TypedTriggerShadow {
        val devId = creds.deviceId.trim()
        if (!creds.isConfigured() || !TuyaAlarmSnapshotProtocol.isValidDeviceId(devId)) {
            return TypedTriggerShadow()
        }
        if (TuyaCloudClient.isQuotaExhaustedNow(creds)) {
            return TypedTriggerShadow()
        }
        val shadow = TuyaCloudClient.signedRequestSync(
            creds,
            "GET",
            "/v2.0/cloud/thing/$devId/shadow/properties?codes=initiative_message,doorbell_pic,doorbell_active,motion_switch,alarm_message,movement_detect_pic"
        )
        return TuyaAlarmSnapshotProtocol.parseTypedTriggerShadow(shadow.toString())
    }

    /**
     * Records a cloud motion trigger timestamp that PRIMARY already inspected and intentionally filtered
     * (e.g. empty wind/shadow muted by People & Vehicles Only), preventing cloud history backfill from
     * resurrecting it later as a photoless `حركة أمام الباب` card.
     */
    fun markCloudTriggerHandledLocally(ctx: Context, creds: TuyaCredentials, triggerTsMs: Long) {
        val devId = creds.deviceId.trim()
        val normMs = DoorbellCallEngine.normalizeEpochMillis(triggerTsMs)
        if (!TuyaAlarmSnapshotProtocol.isValidDeviceId(devId) || normMs <= 0L) return
        val sec = normMs / 1_000L
        val appCtx = ctx.applicationContext
        synchronized(backfillLock) {
            runCatching {
                val sp = appCtx.getSharedPreferences(HISTORY_PREFS_NAME, Context.MODE_PRIVATE)
                val key = "${KEY_HANDLED_TRIGGER_SECS}_$devId"
                val cutoff = (System.currentTimeMillis() / 1_000L) - 86_400L
                val existing = sp.getString(key, "").orEmpty()
                    .split(',')
                    .mapNotNull { it.trim().toLongOrNull() }
                    .filter { it >= cutoff }
                    .toMutableList()
                if (existing.none { kotlin.math.abs(it - sec) <= 20L }) {
                    existing.add(sec)
                }
                val trimmed = existing.takeLast(64).joinToString(",")
                sp.edit().putString(key, trimmed).apply()
            }
        }
    }

    /**
     * Backfills any doorway motion/doorbell events missed during phone sleep, Doze, offline periods,
     * or `family_member` role gaps by querying Tuya's subscribed `/v1.0/devices/{id}/logs?type=7`
     * (which preserves plaintext `[bucket, path, aesKey16]` file tuples!) with `/v2.0/cloud/thing/{id}/report-logs` fallback.
     */
    fun syncMissedCloudEventsSync(
        ctx: Context,
        creds: TuyaCredentials,
        cfg: ServerConfig,
        lookbackHours: Int = 12,
        force: Boolean = false
    ): Int {
        val appCtx = ctx.applicationContext
        init(appCtx)
        val devId = creds.deviceId.trim()
        if (!creds.isConfigured() || !TuyaAlarmSnapshotProtocol.isValidDeviceId(devId)) return 0
        if (NetworkStateMonitor.currentKind(appCtx) == NetworkKind.NONE) return 0

        synchronized(backfillLock) {
            val nowMs = System.currentTimeMillis()
            if (force) {
                TuyaCloudClient.clearQuotaBackoff()
            } else {
                if (TuyaCloudClient.isQuotaExhaustedNow(creds, nowMs)) return 0
                if ((nowMs - lastBackfillAttemptMs) < BACKFILL_MIN_INTERVAL_MS) return 0
            }
            lastBackfillAttemptMs = nowMs

            val sp = appCtx.getSharedPreferences(HISTORY_PREFS_NAME, Context.MODE_PRIVATE)
            val cursorKey = "${KEY_LAST_BACKFILL_CURSOR_MS}_$devId"
            val prevCursorMs = sp.getLong(cursorKey, 0L)
            val safeLookbackMs = lookbackHours.coerceIn(1, 24) * 3_600_000L
            val existing = LocalMediaStore.getEvents(appCtx)
            val canFetchEncryptedPics = !isFeatureCachedUnsupported(creds, "movement_configs", nowMs)
            val enrichCutoffSec = (nowMs - 24L * 3_600_000L) / 1_000L
            val photolessRecent = if (canFetchEncryptedPics) {
                existing.mapNotNull { ev ->
                    if (!ev.snapshotUrl.isNullOrBlank()) return@mapNotNull null
                    if (ev.kind != "motion" && ev.kind != "doorbell_ring" && ev.kind != "doorbell_missed") return@mapNotNull null
                    val sec = TimeFormatters.resolveEpochSec(0L, ev.timestamp)
                    if (sec < enrichCutoffSec) return@mapNotNull null
                    ev.id to (sec to (ev.kind == "doorbell_ring" || ev.kind == "doorbell_missed"))
                }
            } else emptyList()

            val baseStartMs = if (prevCursorMs > 0L) {
                maxOf(prevCursorMs - 5_000L, nowMs - safeLookbackMs)
            } else {
                nowMs - safeLookbackMs
            }
            val oldestPhotolessMs = photolessRecent.minOfOrNull { it.second.first * 1_000L }
            val startMs = if (oldestPhotolessMs != null) {
                minOf(baseStartMs, maxOf(oldestPhotolessMs - 90_000L, nowMs - 24L * 3_600_000L))
            } else {
                baseStartMs
            }

            // Prefer /v1.0/devices/{id}/logs?codes=initiative_message,doorbell_pic&type=7 (returns 30 pure alarm
            // entries with plaintext [bucket,path,aesKey] tuples, free of motion_switch/sd_status noise).
            // Only fall back when the primary endpoint returned a non-quota error — NEVER burn 2 extra API calls
            // when success=true simply means 0 new events occurred!
            val v1FilteredPath = "/v1.0/devices/$devId/logs?codes=$V1_ALARM_LOG_CODES&end_time=$nowMs&size=30&start_time=$startMs&type=7"
            val v1FilteredResp = runCatching { TuyaCloudClient.signedRequestSync(creds, "GET", v1FilteredPath) }.getOrNull()
            val v1FilteredOk = v1FilteredResp?.optBoolean("success", false) == true
            if (v1FilteredResp != null && !v1FilteredOk && TuyaAlarmSnapshotProtocol.isQuotaError(v1FilteredResp.optInt("code", 0))) {
                return 0
            }
            var parsed = if (v1FilteredOk) {
                TuyaAlarmSnapshotProtocol.parseReportLogsEntries(v1FilteredResp.toString())
            } else emptyList()
            if (!v1FilteredOk && parsed.isEmpty()) {
                val v1Path = "/v1.0/devices/$devId/logs?end_time=$nowMs&size=30&start_time=$startMs&type=7"
                val v1Resp = runCatching { TuyaCloudClient.signedRequestSync(creds, "GET", v1Path) }.getOrNull()
                val v1Ok = v1Resp?.optBoolean("success", false) == true
                if (v1Resp != null && !v1Ok && TuyaAlarmSnapshotProtocol.isQuotaError(v1Resp.optInt("code", 0))) {
                    return 0
                }
                if (v1Ok) {
                    parsed = TuyaAlarmSnapshotProtocol.parseReportLogsEntries(v1Resp.toString())
                } else {
                    val path = "/v2.0/cloud/thing/$devId/report-logs?codes=initiative_message,doorbell_pic,doorbell_active,movement_detect_pic,alarm_message&end_time=$nowMs&size=30&start_time=$startMs"
                    val resp = runCatching { TuyaCloudClient.signedRequestSync(creds, "GET", path) }.getOrNull() ?: return 0
                    if (!resp.optBoolean("success", false)) return 0
                    parsed = TuyaAlarmSnapshotProtocol.parseReportLogsEntries(resp.toString())
                }
            }
            if (parsed.isEmpty()) return 0

            val handledMutedSecs = sp.getString("${KEY_HANDLED_TRIGGER_SECS}_$devId", "").orEmpty()
                .split(',')
                .mapNotNull { it.trim().toLongOrNull() }
            val existingVisitSecs = existing
                .filter { VisitEventCoalescer.isVisitLifecycleKind(it.kind) }
                .mapNotNull { ev -> TimeFormatters.resolveEpochSec(0L, ev.timestamp).takeIf { it > 0L } } + handledMutedSecs
            val existingDoorbellSecs = existing
                .filter { it.kind == "doorbell_ring" || it.kind == "doorbell_missed" }
                .mapNotNull { ev -> TimeFormatters.resolveEpochSec(0L, ev.timestamp).takeIf { it > 0L } }

            val toImport = TuyaAlarmSnapshotProtocol.collapseAndFilterBackfill(
                entries = parsed,
                existingVisitEpochSecs = existingVisitSecs,
                minTsExclusiveMs = prevCursorMs,
                nowMs = nowMs,
                existingDoorbellEpochSecs = existingDoorbellSecs
            )

            // 1) In-place upgrade of recent photoless local cards (e.g., created before movement-configs activation
            //    or during transient network errors) with exact-moment hardware photos + On-Device Face AI!
            var enrichedCount = 0
            if (photolessRecent.isNotEmpty() && !isFeatureCachedUnsupported(creds, "movement_configs", nowMs)) {
                val pairs = TuyaAlarmSnapshotProtocol.matchPhotolessEventsToCloudLogs(
                    photolessLocalEvents = photolessRecent,
                    cloudEntries = parsed,
                    nowSec = nowMs / 1_000L,
                    matchSlackSec = 90L,
                    maxMatches = MAX_ENRICH_SNAPSHOTS_PER_SYNC
                )
                for ((localEventId, entry) in pairs) {
                    if (TuyaCloudClient.isQuotaExhaustedNow(creds) || isFeatureCachedUnsupported(creds, "movement_configs", System.currentTimeMillis())) break
                    val payload = entry.alarmPayload ?: continue
                    val snap = runCatching {
                        fetchAlarmSnapshotSync(
                            creds = creds,
                            alarmPayload = payload,
                            expectedEventTsMs = entry.eventTimeMs,
                            preferDoorbellOnly = entry.isDoorbell,
                            allowShadowLookup = false,
                            allowCloudCaptureFallback = false
                        )
                    }.getOrNull() ?: continue
                    val analysis = if (cfg.onDeviceAiEnabled) {
                        runCatching { OnDeviceVisionEngine.analyzeInstantAlarmSnapshot(appCtx, snap.jpegBytes) }.getOrNull()
                    } else null
                    if (analysis?.blankFrame == true) continue

                    val knownName = analysis?.knownName?.takeIf { it.isNotBlank() }
                    var newKind: String? = null
                    var newSev: String? = null
                    var newTitle: String? = null
                    var newDetails: String? = null
                    var faceId: String? = null
                    var personName: String? = null
                    var personRole: String? = null
                    val savedUrl: String

                    if (knownName != null) {
                        val role = analysis.knownRole?.takeIf { it.isNotBlank() } ?: "عائلة"
                        savedUrl = LocalMediaStore.saveSnapshotBytes(
                            appCtx,
                            snap.jpegBytes,
                            if (entry.isDoorbell) "doorbell" else "face"
                        ).second
                        analysis.knownFaceId?.let { fid ->
                            LocalMediaStore.tagMediaWithPerson(appCtx, savedUrl, fid, knownName, role)
                        }
                        faceId = analysis.knownFaceId
                        personName = knownName
                        personRole = role
                        if (entry.isDoorbell) {
                            newDetails = "ضغط على الجرس • $knownName"
                        } else {
                            newKind = "face_known"
                            newSev = "info"
                            newTitle = "تم التعرف على: $knownName ($role)"
                            newDetails = if (analysis.knownScorePct > 0) "تطابق ${analysis.knownScorePct}%" else "رصد أمام الباب"
                        }
                    } else if (analysis?.unknownFaceDetected == true && !entry.isDoorbell) {
                        savedUrl = LocalMediaStore.saveSnapshotBytes(appCtx, snap.jpegBytes, "unknown").second
                        newKind = "face_unknown"
                        newSev = "warning"
                        newTitle = "شخص مجهول أمام الباب"
                        newDetails = "وجه غير مسجل أمام الباب"
                    } else {
                        savedUrl = LocalMediaStore.saveSnapshotBytes(
                            appCtx,
                            snap.jpegBytes,
                            if (entry.isDoorbell) "doorbell" else "motion"
                        ).second
                    }

                    if (LocalMediaStore.enrichPhotolessEventAtomic(
                            ctx = appCtx,
                            eventId = localEventId,
                            snapshotUrl = savedUrl,
                            newKind = newKind,
                            newSeverity = newSev,
                            newTitle = newTitle,
                            newDetails = newDetails,
                            faceId = faceId,
                            personName = personName,
                            personRole = personRole
                        )
                    ) {
                        enrichedCount++
                    }
                }
            }

            val newestSeenMs = parsed.maxOfOrNull { it.eventTimeMs } ?: prevCursorMs
            if (toImport.isEmpty()) {
                if (newestSeenMs > prevCursorMs) {
                    sp.edit().putLong(cursorKey, newestSeenMs).apply()
                }
                return enrichedCount
            }

            val canFetchImportPics = !isFeatureCachedUnsupported(creds, "movement_configs", nowMs)
            val quotaTier = TuyaQuotaTracker.currentTier(nowMs)
            val snapCapPerSync = if (quotaTier == QuotaEconomyTier.NORMAL) MAX_BACKFILL_SNAPSHOTS_PER_SYNC else 4
            var attemptedSnaps = 0
            val prepared = ArrayList<Pair<Long, DoorEventItem>>(toImport.size)

            for (entry in toImport) {
                var snapUrl: String? = null
                val isMissedOfflineDoorbell = entry.isDoorbell &&
                    DoorbellCallEngine.classifyDoorbellFreshness(
                        entry.eventTimeMs,
                        nowMs,
                        DoorbellTriggerSource.CLOUD_POLL
                    ) == DoorbellFreshness.STALE_MISSED
                var kind = when {
                    isMissedOfflineDoorbell -> "doorbell_missed"
                    entry.isDoorbell -> "doorbell_ring"
                    else -> "motion"
                }
                var severity = if (isMissedOfflineDoorbell) "warning" else "info"
                var title = when {
                    isMissedOfflineDoorbell -> "رنة جرس فائتة"
                    entry.isDoorbell -> "رنين جرس الباب"
                    else -> "حركة أمام الباب"
                }
                var details = when {
                    isMissedOfflineDoorbell -> MissedDoorbellReason.OFFLINE_OR_DELAYED.detailsAr
                    entry.isDoorbell -> "ضغط على جرس الباب"
                    else -> "حركة قرب الباب"
                }
                var faceId: String? = null
                var personName: String? = null
                var personRole: String? = null

                val payload = entry.alarmPayload
                val allowSnapForEntry = entry.isDoorbell || TuyaQuotaEconomyPolicy.shouldAllowApiCall(TuyaApiCategory.SNAPSHOT, quotaTier)
                val canTrySnap = payload != null &&
                    allowSnapForEntry &&
                    !TuyaCloudClient.isQuotaExhaustedNow(creds) &&
                    (payload.directHttpsUrl != null || (canFetchImportPics && payload.encryptedRef != null))
                if (canTrySnap && attemptedSnaps < snapCapPerSync) {
                    attemptedSnaps++
                    val snap = runCatching {
                        fetchAlarmSnapshotSync(
                            creds = creds,
                            alarmPayload = payload,
                            expectedEventTsMs = entry.eventTimeMs,
                            preferDoorbellOnly = entry.isDoorbell,
                            allowShadowLookup = false,
                            allowCloudCaptureFallback = false
                        )
                    }.getOrNull()
                    if (snap != null) {
                        val analysis = if (cfg.onDeviceAiEnabled) {
                            runCatching { OnDeviceVisionEngine.analyzeInstantAlarmSnapshot(appCtx, snap.jpegBytes) }.getOrNull()
                        } else null
                        if (analysis?.blankFrame != true) {
                            val knownName = analysis?.knownName?.takeIf { it.isNotBlank() }
                            if (knownName != null) {
                                val role = analysis.knownRole?.takeIf { it.isNotBlank() } ?: "عائلة"
                                val (_, savedUrl) = LocalMediaStore.saveSnapshotBytes(
                                    appCtx,
                                    snap.jpegBytes,
                                    if (entry.isDoorbell) "doorbell" else "face"
                                )
                                analysis.knownFaceId?.let { fid ->
                                    LocalMediaStore.tagMediaWithPerson(appCtx, savedUrl, fid, knownName, role)
                                }
                                snapUrl = savedUrl
                                faceId = analysis.knownFaceId
                                personName = knownName
                                personRole = role
                                if (isMissedOfflineDoorbell) {
                                    title = "رنة جرس فائتة — $knownName"
                                    details = MissedDoorbellReason.OFFLINE_OR_DELAYED.detailsAr
                                } else if (entry.isDoorbell) {
                                    details = "ضغط على الجرس • $knownName"
                                } else {
                                    kind = "face_known"
                                    title = "تم التعرف على: $knownName ($role)"
                                    details = if (analysis.knownScorePct > 0) "تطابق ${analysis.knownScorePct}%" else "رصد أمام الباب"
                                }
                            } else if (analysis?.unknownFaceDetected == true && !entry.isDoorbell) {
                                snapUrl = LocalMediaStore.saveSnapshotBytes(appCtx, snap.jpegBytes, "unknown").second
                                kind = "face_unknown"
                                severity = "warning"
                                title = "شخص مجهول أمام الباب"
                                details = "وجه غير مسجل أمام الباب"
                            } else {
                                snapUrl = LocalMediaStore.saveSnapshotBytes(
                                    appCtx,
                                    snap.jpegBytes,
                                    if (entry.isDoorbell) "doorbell" else "motion"
                                ).second
                            }
                        }
                    }
                }

                val tsFormatted = LocalMediaStore.formatTimestamp(entry.eventTimeMs)
                prepared.add(
                    entry.eventTimeMs to DoorEventItem(
                        id = "cloud_${entry.eventTimeMs}_${if (entry.isDoorbell) "db" else "mt"}",
                        timestamp = tsFormatted,
                        kind = kind,
                        severity = severity,
                        title = title,
                        details = details,
                        snapshotUrl = snapUrl,
                        videoUrl = null,
                        faceId = faceId,
                        personName = personName,
                        personRole = personRole
                    )
                )
            }

            val newlyInserted = LocalMediaStore.insertBackfilledCloudEventsDetailed(appCtx, prepared)
            // Advance backfill cursor strictly AFTER atomic persistence completes so process kills never lose events!
            if (newestSeenMs > prevCursorMs) {
                sp.edit().putLong(cursorKey, newestSeenMs).apply()
            }
            // Post ONE calm, non-ringing missed-doorbell summary notification whenever offline missed rings arrive!
            val newlyMissedRings = newlyInserted.filter { it.kind == "doorbell_missed" }
            if (newlyMissedRings.isNotEmpty() && cfg.alertsEnabled) {
                SmartNotificationCenter.postOfflineMissedDoorbellSummaryNotification(appCtx, cfg, newlyMissedRings)
            }
            return newlyInserted.size + enrichedCount
        }
    }

    /** Targeted 1-call lookup in `/v1.0/devices/{id}/logs?codes=initiative_message,doorbell_pic&type=7` near [expectedEventTsMs]. */
    fun fetchAlarmPayloadFromLogsSync(
        creds: TuyaCredentials,
        expectedEventTsMs: Long,
        preferDoorbellOnly: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        windowMs: Long = 35_000L
    ): TuyaAlarmPayload? {
        val devId = creds.deviceId.trim()
        val normExpected = DoorbellCallEngine.normalizeEpochMillis(expectedEventTsMs)
        if (!creds.isConfigured() || !TuyaAlarmSnapshotProtocol.isValidDeviceId(devId) || normExpected <= 0L) return null
        val startMs = (normExpected - windowMs).coerceAtLeast(1L)
        val endMs = minOf(nowMs + 10_000L, normExpected + windowMs)
        val path = "/v1.0/devices/$devId/logs?codes=$V1_ALARM_LOG_CODES&end_time=$endMs&size=6&start_time=$startMs&type=7"
        val resp = runCatching { TuyaCloudClient.signedRequestSync(creds, "GET", path) }.getOrNull() ?: return null
        if (!resp.optBoolean("success", false)) return null
        val entries = TuyaAlarmSnapshotProtocol.parseReportLogsEntries(resp.toString())
        val nowSec = nowMs / 1_000L
        return entries
            .filter { entry ->
                if (preferDoorbellOnly && !entry.isDoorbell) return@filter false
                val p = entry.alarmPayload ?: return@filter false
                val ref = p.encryptedRef
                p.directHttpsUrl != null || (ref != null && (ref.expireTsSec <= 0L || nowSec < ref.expireTsSec))
            }
            .minByOrNull { kotlin.math.abs(it.eventTimeMs - normExpected) }
            ?.alarmPayload
    }

    /** Reads the latest FRESH `initiative_message` / `doorbell_pic` / `alarm_message` Base64 value from Tuya Shadow Properties. */
    fun fetchLatestAlarmPayloadFromShadowSync(
        creds: TuyaCredentials,
        expectedEventTsMs: Long = 0L,
        preferDoorbellOnly: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = TuyaAlarmSnapshotProtocol.SHADOW_MAX_AGE_MS
    ): TuyaAlarmPayload? {
        val devId = creds.deviceId.trim()
        if (!creds.isConfigured() || !TuyaAlarmSnapshotProtocol.isValidDeviceId(devId)) return null
        val resp = runCatching {
            TuyaCloudClient.signedRequestSync(
                creds,
                "GET",
                "/v2.0/cloud/thing/$devId/shadow/properties?codes=initiative_message,doorbell_pic,alarm_message"
            )
        }.getOrNull() ?: return null
        if (!resp.optBoolean("success", false)) return null
        val props = resp.optJSONObject("result")?.optJSONArray("properties") ?: return null

        var bestTs = -1L
        var bestPayload: TuyaAlarmPayload? = null
        for (i in 0 until props.length()) {
            val item = props.optJSONObject(i) ?: continue
            val code = item.optString("code", "")
            val ts = item.optLong("time", 0L)
            val rawVal = item.opt("value")?.toString() ?: continue
            val parsed = TuyaAlarmSnapshotProtocol.parseAlarmPayload(rawVal) ?: continue
            if (parsed.directHttpsUrl == null && parsed.encryptedRef == null) continue
            if (preferDoorbellOnly && !TuyaAlarmSnapshotProtocol.isDoorbellPayload(code, parsed)) continue
            val effectiveTs = if (ts > 0L) ts else parsed.eventTimeSec
            val expireSec = parsed.encryptedRef?.expireTsSec ?: 0L
            if (!TuyaAlarmSnapshotProtocol.isFreshShadowCandidate(effectiveTs, expectedEventTsMs, expireSec, nowMs, maxAgeMs)) {
                continue
            }
            val normTs = DoorbellCallEngine.normalizeEpochMillis(effectiveTs)
            if (normTs >= bestTs) {
                bestTs = normTs
                bestPayload = parsed
            }
        }
        return bestPayload
    }

    private fun captureViaCameraServiceSync(
        creds: TuyaCredentials,
        startedAtMs: Long,
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = READ_TIMEOUT_MS
    ): InstantSnapshotResult? {
        val devId = creds.deviceId.trim()
        if (!TuyaAlarmSnapshotProtocol.isValidDeviceId(devId)) return null
        val resp = runCatching {
            TuyaCloudClient.signedRequestSync(
                creds,
                "POST",
                "/v1.0/cameras/$devId/actions/capture",
                JSONObject()
            )
        }.getOrNull() ?: return null

        val url = TuyaAlarmSnapshotProtocol.extractHttpsUrlFromApiResponse(resp.toString())
        if (url == null) {
            val errCode = resp.optInt("code", 0)
            if (BuildConfig.DEBUG) {
                val safeMsg = LogRedactionPolicy.redact(resp.optString("msg", ""), 80)
                Log.d(TAG, "cameras/actions/capture code=$errCode ($safeMsg)")
            }
            if (TuyaAlarmSnapshotProtocol.isPermanentPermissionError(errCode)) {
                markFeatureUnsupported(creds, "camera_capture")
            }
            return null
        }

        val raw = downloadHttpsBytesSync(url, connectTimeoutMs, readTimeoutMs) ?: return null
        if (!TuyaAlarmSnapshotProtocol.isValidImageMagic(raw)) return null
        val elapsed = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(1L)
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "Cloud Camera Capture ok (${raw.size}B in ${elapsed}ms)")
        }
        return InstantSnapshotResult(
            jpegBytes = raw,
            source = SnapshotFetchSource.CLOUD_CAMERA_CAPTURE,
            elapsedMs = elapsed,
            eventTimeSec = System.currentTimeMillis() / 1_000L
        )
    }

    /** Rejects DNS-rebound private, loopback, link-local, multicast, or CGNAT (100.64.0.0/10) target IPs. */
    private fun resolvesStrictlyToPublicIps(host: String): Boolean {
        val addrs = runCatching { java.net.InetAddress.getAllByName(host) }.getOrNull() ?: return false
        if (addrs.isEmpty()) return false
        for (addr in addrs) {
            if (addr.isAnyLocalAddress ||
                addr.isLoopbackAddress ||
                addr.isLinkLocalAddress ||
                addr.isSiteLocalAddress ||
                addr.isMulticastAddress
            ) {
                return false
            }
            val raw = addr.address
            if (raw.size == 4) {
                val b0 = raw[0].toInt() and 0xFF
                val b1 = raw[1].toInt() and 0xFF
                if (b0 == 0 || (b0 == 100 && (b1 and 0xC0) == 64)) return false
            } else if (raw.size == 16) {
                val b0 = raw[0].toInt() and 0xFF
                // Unique Local IPv6 (fc00::/7)
                if ((b0 and 0xFE) == 0xFC) return false
            }
        }
        return true
    }

    /** SSRF-safe HTTPS image download with DNS public-IP check, strict redirect verification, keep-alive reuse, and 8 MB hard limit. */
    private fun downloadHttpsBytesSync(
        initialUrl: String,
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = READ_TIMEOUT_MS
    ): ByteArray? {
        var currentUrl = DoorbellCallEngine.sanitizeSnapshotUrl(initialUrl) ?: return null
        for (hop in 0..MAX_REDIRECTS) {
            var conn: HttpsURLConnection? = null
            var keepPooledSocket = false
            try {
                val parsedUri = runCatching { java.net.URI(currentUrl) }.getOrNull() ?: return null
                val host = parsedUri.host?.takeIf { it.isNotBlank() } ?: return null
                if (!resolvesStrictlyToPublicIps(host)) return null
                conn = (URL(currentUrl).openConnection() as? HttpsURLConnection) ?: return null
                conn.requestMethod = "GET"
                conn.connectTimeout = connectTimeoutMs
                conn.readTimeout = readTimeoutMs
                conn.useCaches = false
                conn.instanceFollowRedirects = false
                // Allow HTTP/1.1 keep-alive & TLS session reuse across consecutive alarm snapshots (~150-400ms faster!)
                val code = conn.responseCode
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    val loc = conn.getHeaderField("Location")?.trim().orEmpty()
                    currentUrl = DoorbellCallEngine.sanitizeSnapshotUrl(loc) ?: return null
                    continue
                }
                if (code !in 200..299) return null
                val cl = conn.contentLengthLong
                if (cl > TuyaAlarmSnapshotProtocol.MAX_SNAPSHOT_BYTES) return null

                val out = ByteArrayOutputStream(if (cl > 0) cl.toInt().coerceAtMost(256 * 1024) else 64 * 1024)
                val buf = ByteArray(16 * 1024)
                conn.inputStream.use { inp ->
                    var total = 0
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > TuyaAlarmSnapshotProtocol.MAX_SNAPSHOT_BYTES) {
                            throw IOException("Snapshot exceeds max size limit")
                        }
                        out.write(buf, 0, n)
                    }
                }
                keepPooledSocket = true
                return out.toByteArray().takeIf { it.isNotEmpty() }
            } catch (e: Exception) {
                if (BuildConfig.DEBUG) {
                    Log.w(TAG, "HTTPS snapshot download warning: ${LogRedactionPolicy.redact(e.message, 100)}")
                }
                return null
            } finally {
                if (!keepPooledSocket) {
                    runCatching { conn?.disconnect() }
                }
            }
        }
        return null
    }
}
