package com.example.smartdoorcam

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore as AsyncSemaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.spec.SecretKeySpec

data class LocalFaceRecord(
    val id: String,
    val name: String,
    val role: String,
    val createdAt: String,
    val updatedAt: Long,
    val deleted: Boolean,
    val imageFile: String,
    val embedding: FloatArray?,
    val extraEmbeddings: List<FloatArray> = emptyList(),
    /** Optional per-sample sharpness/quality scores aligned with [primary, *extraEmbeddings]. */
    val sampleQualities: List<Float> = emptyList(),
    /** Authoritative total sample count across the per-person encrypted sample store (0 = fallback to inline list). */
    val totalSampleCount: Int = 0,
    /** Cached learning percentage across all unlimited samples (-1 = compute from inline list). */
    val cachedLearningPercent: Int = -1,
    /** Cached average sample sharpness across all unlimited samples (-1f = compute from inline list). */
    val cachedAvgQuality: Float = -1f
) {
    fun allEmbeddings(): List<FloatArray> = buildList(1 + extraEmbeddings.size) {
        embedding?.let { add(it) }
        addAll(extraEmbeddings)
    }

    fun effectiveSampleCount(): Int =
        if (totalSampleCount > 0) totalSampleCount else allEmbeddings().size

    fun effectiveAvgQuality(): Float =
        if (cachedAvgQuality >= 0f) cachedAvgQuality
        else if (sampleQualities.isNotEmpty()) sampleQualities.average().toFloat()
        else FaceTransferEngine.DEFAULT_SAMPLE_QUALITY

    fun toJson(includeEmbedding: Boolean = true, compactDecimals: Boolean = false): JSONObject {
        fun fmtVal(v: Float): Double =
            if (compactDecimals) kotlin.math.round(v.toDouble() * 1_000_000.0) / 1_000_000.0 else v.toDouble()

        val j = JSONObject()
            .put("id", id)
            .put("name", name)
            .put("role", role)
            .put("created_at", createdAt)
            .put("updated_at", updatedAt)
            .put("deleted", deleted)
            .put("image_file", imageFile)
        if (totalSampleCount > 0) j.put("total_sample_count", totalSampleCount)
        if (cachedLearningPercent >= 0) j.put("cached_learning_percent", cachedLearningPercent)
        if (cachedAvgQuality >= 0f) {
            j.put("cached_avg_quality", kotlin.math.round(cachedAvgQuality.toDouble() * 100.0) / 100.0)
        }
        if (includeEmbedding && embedding != null) {
            val arr = JSONArray()
            for (v in embedding) arr.put(fmtVal(v))
            j.put("embedding", arr)
        }
        if (includeEmbedding && extraEmbeddings.isNotEmpty()) {
            val outer = JSONArray()
            for (extra in extraEmbeddings) {
                val inner = JSONArray()
                for (v in extra) inner.put(fmtVal(v))
                outer.put(inner)
            }
            j.put("extra_embeddings", outer)
        }
        if (includeEmbedding && sampleQualities.isNotEmpty()) {
            val qArr = JSONArray()
            for (q in sampleQualities) {
                qArr.put(kotlin.math.round(q.toDouble() * 100.0) / 100.0)
            }
            j.put("sample_qualities", qArr)
        }
        return j
    }

    companion object {
        fun fromJson(j: JSONObject): LocalFaceRecord {
            val embArr = j.optJSONArray("embedding")
            val emb = if (embArr != null && embArr.length() == 128) {
                FloatArray(128) { idx -> embArr.optDouble(idx, 0.0).toFloat() }
            } else null
            val extrasArr = j.optJSONArray("extra_embeddings")
            val extras = if (extrasArr != null && extrasArr.length() > 0) {
                buildList {
                    for (i in 0 until extrasArr.length()) {
                        val sub = extrasArr.optJSONArray(i) ?: continue
                        if (sub.length() == 128) {
                            add(FloatArray(128) { idx -> sub.optDouble(idx, 0.0).toFloat() })
                        }
                    }
                }
            } else emptyList()
            val qualArr = j.optJSONArray("sample_qualities")
            val qualities = if (qualArr != null && qualArr.length() > 0) {
                buildList(qualArr.length()) {
                    for (i in 0 until qualArr.length()) {
                        val q = qualArr.optDouble(i, -1.0).toFloat()
                        if (q >= 0f) add(q)
                    }
                }
            } else emptyList()
            return LocalFaceRecord(
                id = j.optString("id", UUID.randomUUID().toString()),
                name = j.optString("name", ""),
                role = j.optString("role", "عائلة"),
                createdAt = j.optString("created_at", ""),
                updatedAt = j.optLong("updated_at", System.currentTimeMillis()),
                deleted = j.optBoolean("deleted", false),
                imageFile = j.optString("image_file", ""),
                embedding = emb,
                extraEmbeddings = extras,
                sampleQualities = qualities,
                totalSampleCount = j.optInt("total_sample_count", 0).coerceAtLeast(0),
                cachedLearningPercent = j.optInt("cached_learning_percent", -1),
                cachedAvgQuality = j.optDouble("cached_avg_quality", -1.0).toFloat()
            )
        }
    }
}

object ImageSizingMath {
    fun computeInSampleSize(srcW: Int, srcH: Int, maxDim: Int): Int {
        var sample = 1
        if (srcW <= 0 || srcH <= 0 || maxDim <= 0) return 1
        while (srcW / (sample * 2) >= maxDim || srcH / (sample * 2) >= maxDim) {
            sample *= 2
        }
        return sample
    }
}

/**
 * Complete on-device persistent storage for Standalone Android mode:
 * - Local snapshots, H.264/WebM recordings, and enrolled face thumbnails
 * - Local events log (last 300), face records + 128-D embeddings + tombstones (for LAN Auto-Sync)
 * - Local AI settings (ROI polygon, suspicious rules, schedules, door close config)
 * - 1-tap Gallery export via Android MediaStore
 */
object LocalMediaStore {
    private val ioLock = Any()

    // Byte-weighted memory-aware LruCaches (prevents OOM while keeping timeline/gallery scrolling at 60/120fps)
    private val thumbCacheKb: Int = ((Runtime.getRuntime().maxMemory() / 1024L) / 14L)
        .toInt()
        .coerceIn(6 * 1024, 20 * 1024)

    private val thumbCache = object : LruCache<String, Bitmap>(thumbCacheKb) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            (value.allocationByteCount / 1024).coerceAtLeast(1)
    }

    private val previewCache = object : LruCache<String, Bitmap>(12 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            (value.allocationByteCount / 1024).coerceAtLeast(1)
    }

    // Tracks blank/black status off-main-thread so MediaThumbnail NEVER calls getPixel() on UI thread!
    private val thumbBlankCache = ConcurrentHashMap<String, Boolean>(256)

    // Caps simultaneous native MediaMetadataRetriever video decodes to 2 so scrolling stays locked at 60/120fps!
    private val videoThumbSemaphore = Semaphore(2)
    // Suspending, cancellation-cooperative semaphores for Compose MediaThumbnail scrolling:
    // Offscreen cards immediately cancel their waiting coroutine before touching disk/AES/MediaMetadataRetriever!
    internal val photoDecodeSemaphore = AsyncSemaphore(permits = 3)
    internal val videoDecodeSemaphore = AsyncSemaphore(permits = 2)

    @Volatile
    private var cachedEvents: List<DoorEventItem>? = null

    @Volatile
    private var cachedSettingsJson: JSONObject? = null

    @Volatile
    private var cachedFaceRecords: List<LocalFaceRecord>? = null

    /** Monotonic local mutation counter allowing zero-cost O(1) tab re-entry checks and cached recordings reuse. */
    val dataVersion = AtomicLong(1L)

    // Single immutable Pair reference prevents torn reads between version and recordings snapshot!
    @Volatile
    private var cachedRecordingsEntry: Pair<Long, List<RecordingItem>>? = null

    private fun bumpDataVersion() {
        dataVersion.incrementAndGet()
    }

    fun invalidateRecordingsCache() {
        cachedRecordingsEntry = null
    }

    // Encrypted persistent disk thumbnail cache (cacheDir/thumb_cache/, 28 MB LRU cap):
    // Keeps 0 KB network & 0 MediaMetadataRetriever re-decodes after process restart or TRIM_MEMORY_BACKGROUND!
    private const val DISK_THUMB_MAX_BYTES = 28L * 1024L * 1024L
    private val diskThumbWriteCounter = AtomicInteger(0)
    private val diskThumbPruneLock = Any()

    private fun diskThumbDir(ctx: Context): File = File(ctx.applicationContext.cacheDir, "thumb_cache").apply { mkdirs() }

    private fun diskThumbFile(ctx: Context, key: String): File {
        val hex = MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(diskThumbDir(ctx), "$hex.sdt")
    }

    fun readDiskThumb(ctx: Context, key: String): Bitmap? {
        val f = diskThumbFile(ctx, key)
        if (!f.exists() || !f.isFile || f.length() <= 0L) return null
        val plain = readDecryptedBytes(ctx, f) ?: run {
            runCatching { f.delete() }
            return null
        }
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
        val bmp = runCatching { BitmapFactory.decodeByteArray(plain, 0, plain.size, opts) }.getOrNull() ?: return null
        val now = System.currentTimeMillis()
        if (now - f.lastModified() > 60_000L) runCatching { f.setLastModified(now) }
        putCachedThumb(key, bmp)
        return bmp
    }

    fun writeDiskThumb(ctx: Context, key: String, bmp: Bitmap) {
        if (bmp.isRecycled) return
        runCatching {
            val baos = ByteArrayOutputStream(16 * 1024)
            if (!bmp.compress(Bitmap.CompressFormat.JPEG, 82, baos)) return@runCatching
            val jpeg = baos.toByteArray()
            if (jpeg.size < 100) return@runCatching
            writeEncryptedBytes(ctx, diskThumbFile(ctx, key), jpeg)
            if (diskThumbWriteCounter.incrementAndGet() % 20 == 0) {
                pruneDiskThumbCacheLocked(ctx)
            }
        }
    }

    private fun pruneDiskThumbCacheLocked(ctx: Context) = synchronized(diskThumbPruneLock) {
        val dir = diskThumbDir(ctx)
        val files = dir.listFiles()?.filter { it.isFile && !it.name.startsWith(".") } ?: return@synchronized
        var total = files.sumOf { it.length() }
        if (total <= DISK_THUMB_MAX_BYTES) return@synchronized
        val oldestFirst = files.sortedBy { it.lastModified() }
        val targetBytes = (DISK_THUMB_MAX_BYTES * 8L) / 10L
        for (f in oldestFirst) {
            if (total <= targetBytes) break
            val len = f.length()
            if (runCatching { f.delete() }.getOrDefault(false)) total -= len
        }
    }

    fun getCachedPreview(key: String): Bitmap? = synchronized(previewCache) {
        previewCache.get(key)?.takeIf { !it.isRecycled }
    }

    fun putCachedPreview(key: String, bmp: Bitmap) {
        if (!bmp.isRecycled) {
            synchronized(previewCache) { previewCache.put(key, bmp) }
        }
    }

    fun getCachedThumb(key: String): Bitmap? = synchronized(thumbCache) {
        thumbCache.get(key)?.takeIf { !it.isRecycled }
    }

    fun isCachedThumbBlank(key: String): Boolean = thumbBlankCache[key] == true

    fun putCachedThumb(key: String, bmp: Bitmap, isBlank: Boolean? = null) {
        if (!bmp.isRecycled) {
            if (thumbBlankCache.size > 2048) thumbBlankCache.clear()
            thumbBlankCache[key] = isBlank ?: isBlankBlackBitmap(bmp)
            synchronized(thumbCache) { thumbCache.put(key, bmp) }
        }
    }

    fun invalidateThumb(key: String, ctx: Context? = null) {
        thumbBlankCache.remove(key)
        synchronized(thumbCache) {
            thumbCache.remove(key)
            thumbCache.snapshot().keys.filter { it.startsWith("$key@") }.forEach { thumbCache.remove(it) }
        }
        synchronized(previewCache) {
            previewCache.remove(key)
            previewCache.snapshot().keys.filter { it.startsWith("$key@") }.forEach { previewCache.remove(it) }
        }
        if (ctx != null) {
            runCatching { diskThumbFile(ctx, key).delete() }
        }
    }

    /** Evicts bitmap caches proportionally when Android reports memory pressure or UI hidden. */
    @Suppress("DEPRECATION")
    fun trimMemory(level: Int) {
        synchronized(previewCache) { previewCache.evictAll() }
        if (level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE
        ) {
            synchronized(thumbCache) { thumbCache.evictAll() }
        } else {
            // Keep warm subset in RAM across app switching (TRIM_MEMORY_UI_HIDDEN / BACKGROUND);
            // persistent diskThumbDir covers any evicted entries with 0 KB network!
            synchronized(thumbCache) { thumbCache.trimToSize((thumbCache.maxSize() / 3).coerceAtLeast(1024)) }
        }
    }

    /** Removes decrypted temporary share & export files older than `maxAgeMs` (default 10 minutes) for privacy & storage hygiene. */
    fun cleanupOldShareTempFiles(ctx: Context, maxAgeMs: Long = 10 * 60_000L) {
        val now = System.currentTimeMillis()
        listOf("share_tmp", "sdcf_export").forEach { sub ->
            val dir = File(ctx.cacheDir, sub)
            if (dir.exists()) {
                dir.listFiles()?.forEach { f ->
                    if (f.isFile && (maxAgeMs <= 0L || now - f.lastModified() >= maxAgeMs)) {
                        runCatching { f.delete() }
                    }
                }
            }
        }
    }

    fun computeInSampleSize(srcW: Int, srcH: Int, maxDim: Int): Int =
        ImageSizingMath.computeInSampleSize(srcW, srcH, maxDim)

    fun decodeSampledBitmap(bytes: ByteArray, maxDimension: Int = 1440): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxDimension)
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: Exception) {
            null
        }
    }

    @Volatile
    var latestFrameJpeg: ByteArray? = null

    @Volatile
    var latestFrameAtMs: Long = 0L

    fun updateLatestFrame(bytes: ByteArray) {
        latestFrameJpeg = bytes
        latestFrameAtMs = System.currentTimeMillis()
    }

    private fun rootDir(ctx: Context): File = File(ctx.filesDir, "local_media").apply { mkdirs() }
    fun snapshotsDir(ctx: Context): File = File(rootDir(ctx), "snapshots").apply { mkdirs() }
    fun recordingsDir(ctx: Context): File = File(rootDir(ctx), "recordings").apply { mkdirs() }
    fun facesDir(ctx: Context): File = File(rootDir(ctx), "faces_db").apply { mkdirs() }
    fun faceSamplesRootDir(ctx: Context): File = File(rootDir(ctx), "face_samples").apply { mkdirs() }
    fun faceSuggestionsDir(ctx: Context): File = File(rootDir(ctx), "face_suggestions").apply { mkdirs() }

    private fun safeSegment(raw: String): String? {
        val clean = raw.trim()
        if (clean.isEmpty() || clean.length > 128) return null
        if (clean.contains("..") || clean.contains('/') || clean.contains('\\') || clean.startsWith('.')) return null
        return clean
    }

    fun faceSampleDir(ctx: Context, faceId: String): File {
        val safe = safeSegment(faceId) ?: "unknown"
        return File(faceSamplesRootDir(ctx), safe).apply { mkdirs() }
    }

    private fun eventsFile(ctx: Context): File = File(ctx.filesDir, "local_events.json")
    private fun settingsFile(ctx: Context): File = File(ctx.filesDir, "local_settings.json")
    private fun facesFile(ctx: Context): File = File(ctx.filesDir, "local_faces.json")
    private fun mediaTitlesFile(ctx: Context): File = File(ctx.filesDir, "local_media_titles.json")
    private fun mediaFacesFile(ctx: Context): File = File(ctx.filesDir, "local_media_faces.json")
    private fun faceNegativesFile(ctx: Context): File = File(ctx.filesDir, "local_face_negatives.json")
    private fun suggestionsIndexFile(ctx: Context): File = File(faceSuggestionsDir(ctx), "suggestions_index.json")
    fun shareTempDir(ctx: Context): File = File(ctx.cacheDir, "share_tmp").apply { mkdirs() }
    fun sdcfExportDir(ctx: Context): File = File(ctx.cacheDir, "sdcf_export").apply { mkdirs() }

    @Volatile
    private var cachedMediaTitles: Map<String, String>? = null

    @Volatile
    private var cachedMediaPersonTags: Map<String, MediaPersonTag>? = null

    @Volatile
    private var cachedSuggestions: List<FaceLearningSuggestion>? = null

    @Volatile
    private var cachedNegatives: List<FaceContrastiveNegative>? = null

    private val cachedSamplesByFace = ConcurrentHashMap<String, List<FaceSampleRecord>>()

    /** Zero-blocking O(1) RAM peek safe to call on Main Thread during Compose initialization (null if not yet warmed). */
    fun peekCachedMediaTitles(): Map<String, String>? = cachedMediaTitles

    fun getMediaTitles(ctx: Context): Map<String, String> {
        cachedMediaTitles?.let { return it }
        return synchronized(ioLock) {
            cachedMediaTitles?.let { return@synchronized it }
            val f = mediaTitlesFile(ctx)
            val parsed = LinkedHashMap<String, String>()
            if (f.exists()) {
                runCatching {
                    val txt = readDecryptedText(ctx, f)
                    if (!txt.isNullOrBlank()) {
                        val obj = JSONObject(txt)
                        val keys = obj.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            val v = RecordingsEngine.sanitizeCustomTitle(obj.optString(k, ""))
                            if (k.isNotBlank() && v.isNotBlank()) parsed[k] = v
                        }
                    }
                }
            }
            cachedMediaTitles = parsed
            parsed
        }
    }

    fun renameMediaTitle(ctx: Context, relativeUrl: String, newTitleRaw: String): Pair<Boolean, String> = synchronized(ioLock) {
        if (relativeUrl.isBlank()) return false to "مسار الملف غير صالح"
        val clean = RecordingsEngine.sanitizeCustomTitle(newTitleRaw)
        val updated = LinkedHashMap(getMediaTitles(ctx))
        if (clean.isBlank()) {
            updated.remove(relativeUrl)
        } else {
            updated[relativeUrl] = clean
        }
        val obj = JSONObject()
        for ((k, v) in updated) obj.put(k, v)
        writeEncryptedText(ctx, mediaTitlesFile(ctx), obj.toString())
        cachedMediaTitles = updated
        bumpDataVersion()
        true to if (clean.isBlank()) "تمت استعادة الاسم الافتراضي" else "تم تغيير الاسم إلى «$clean»"
    }

    fun removeMediaTitle(ctx: Context, relativeUrl: String) = synchronized(ioLock) {
        val cur = getMediaTitles(ctx)
        if (!cur.containsKey(relativeUrl)) return@synchronized
        val updated = LinkedHashMap(cur)
        updated.remove(relativeUrl)
        val obj = JSONObject()
        for ((k, v) in updated) obj.put(k, v)
        writeEncryptedText(ctx, mediaTitlesFile(ctx), obj.toString())
        cachedMediaTitles = updated
        bumpDataVersion()
    }

    // --- HARDWARE-KEYSTORE-BACKED AES-256-GCM AT-REST FILE I/O (<0.3ms via RAM-cached DEK) ---
    private fun writeEncryptedBytes(ctx: Context, file: File, plainBytes: ByteArray) {
        val sealed = SecureCredentialsStore.encryptLocalBytes(ctx, plainBytes)
        val tmp = File(file.parentFile, ".tmp_${file.name}_${System.nanoTime()}")
        try {
            tmp.writeBytes(sealed)
            if (!tmp.renameTo(file)) {
                file.writeBytes(sealed)
                tmp.delete()
            }
        } catch (e: Exception) {
            runCatching { tmp.delete() }
            throw e
        }
    }

    private fun readDecryptedBytes(ctx: Context, file: File): ByteArray? {
        if (!file.exists() || !file.isFile) return null
        val raw = runCatching { file.readBytes() }.getOrNull() ?: return null
        return SecureCredentialsStore.decryptLocalBytes(ctx, raw)
    }

    private fun writeEncryptedText(ctx: Context, file: File, text: String) {
        writeEncryptedBytes(ctx, file, text.toByteArray(Charsets.UTF_8))
    }

    private fun readDecryptedText(ctx: Context, file: File): String? {
        val bytes = readDecryptedBytes(ctx, file) ?: return null
        return String(bytes, Charsets.UTF_8)
    }

    fun writeFaceImageBytes(ctx: Context, imageFile: String, jpegBytes: ByteArray) {
        if (imageFile.isBlank() || imageFile.contains("..") || imageFile.contains('/') || imageFile.contains('\\')) return
        writeEncryptedBytes(ctx, File(facesDir(ctx), imageFile), jpegBytes)
    }

    fun readFaceImageBytes(ctx: Context, imageFile: String): ByteArray? {
        val f = resolveMediaFile(ctx, "faces_db", imageFile) ?: return null
        return readDecryptedBytes(ctx, f)
    }

    fun readMediaBytes(ctx: Context, folder: String, filename: String): ByteArray? {
        val f = resolveMediaFile(ctx, folder, filename) ?: return null
        return if (folder == "snapshots" || folder == "faces_db" || folder == "face_samples" || folder == "face_suggestions") {
            readDecryptedBytes(ctx, f)
        } else {
            runCatching { f.readBytes() }.getOrNull()
        }
    }

    /**
     * One-time background migration that seals any pre-v3.10 plaintext JSONs, face photos, snapshots,
     * and MP4/WebM recordings with AES-256-GCM (`SDCE1` / seekable `SDCV1`). Guarded by a persisted flag
     * so subsequent cold starts skip full directory scans in <0.1ms!
     */
    fun migrateLegacyPlaintextToEncrypted(ctx: Context) {
        val sp = ctx.applicationContext.getSharedPreferences("smartdoor_store_meta", Context.MODE_PRIVATE)
        if (sp.getBoolean("legacy_enc_migrated_v1", false)) return
        synchronized(ioLock) {
            if (sp.getBoolean("legacy_enc_migrated_v1", false)) return
            fun sealIfPlain(f: File) {
                if (!f.exists() || !f.isFile || f.name.startsWith(".")) return
                val raw = runCatching { f.readBytes() }.getOrNull() ?: return
                if (raw.isEmpty() || SecurityCrypto.isEncryptedEnvelope(raw)) return
                runCatching { writeEncryptedBytes(ctx, f, raw) }
            }
            sealIfPlain(facesFile(ctx))
            sealIfPlain(eventsFile(ctx))
            sealIfPlain(settingsFile(ctx))
            facesDir(ctx).listFiles()?.forEach { sealIfPlain(it) }
            snapshotsDir(ctx).listFiles()?.forEach { sealIfPlain(it) }
            recordingsDir(ctx).listFiles()?.forEach { f ->
                if (f.isFile && !f.name.startsWith(".") && f.length() >= 1024L &&
                    !SecurityCrypto.isSeekableEncryptedVideo(f)
                ) {
                    runCatching { encryptRecordingFileInPlace(ctx, f) }
                }
            }
            sp.edit().putBoolean("legacy_enc_migrated_v1", true).apply()
        }
    }

    /** Cache of SDCV1 plain lengths keyed by absolutePath -> (lastModified, fileLen, plainSize) to skip repeated header reads. */
    private val sdcvPlainLenCache = ConcurrentHashMap<String, Triple<Long, Long, Long>>()

    private fun cachedVideoPlainLength(file: File): Long {
        val lm = file.lastModified()
        val diskLen = file.length()
        val path = file.absolutePath
        val hit = sdcvPlainLenCache[path]
        if (hit != null && hit.first == lm && hit.second == diskLen) {
            return hit.third
        }
        val plain = SecurityCrypto.readSeekableVideoPlainLength(file)
        sdcvPlainLenCache[path] = Triple(lm, diskLen, plain)
        return plain
    }

    /** Atomically encrypts a finalized plaintext recording MP4/WebM in place into seekable `SDCV1` format. */
    fun encryptRecordingFileInPlace(ctx: Context, file: File): Long {
        sdcvPlainLenCache.remove(file.absolutePath)
        if (!file.exists() || !file.isFile) return 0L
        if (SecurityCrypto.isSeekableEncryptedVideo(file)) {
            return SecurityCrypto.readSeekableVideoPlainLength(file)
        }
        val dek = SecureCredentialsStore.getOrCreateDataKey(ctx)
        val tmpEnc = File(file.parentFile, ".tmp_enc_${file.name}")
        return try {
            val plainSize = SecurityCrypto.encryptSeekableVideoFile(dek, file, tmpEnc)
            if (!tmpEnc.renameTo(file)) {
                tmpEnc.copyTo(file, overwrite = true)
                tmpEnc.delete()
            }
            bumpDataVersion()
            plainSize
        } catch (_: Exception) {
            runCatching { tmpEnc.delete() }
            file.length()
        }
    }

    fun nowTimestamp(): String = formatTimestamp(System.currentTimeMillis())

    fun formatTimestamp(epochMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(epochMs))

    fun fileStamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    fun resolveMediaFile(ctx: Context, folder: String, filename: String): File? {
        if (folder == "face_samples") {
            val segs = filename.split("/", limit = 2)
            if (segs.size != 2) return null
            val safeFace = safeSegment(segs[0]) ?: return null
            val safeFile = safeSegment(segs[1]) ?: return null
            val f = File(File(faceSamplesRootDir(ctx), safeFace), safeFile)
            return if (f.exists() && f.isFile) f else null
        }
        val safeFile = safeSegment(filename) ?: return null
        val dir = when (folder) {
            "recordings" -> recordingsDir(ctx)
            "snapshots" -> snapshotsDir(ctx)
            "faces_db" -> facesDir(ctx)
            "face_suggestions" -> faceSuggestionsDir(ctx)
            else -> return null
        }
        val f = File(dir, safeFile)
        return if (f.exists() && f.isFile) f else null
    }

    fun cleanupTempFiles(ctx: Context) {
        recordingsDir(ctx).listFiles()?.forEach { f ->
            if (f.name.startsWith(".tmp_")) runCatching { f.delete() }
        }
        listOf("share_tmp", "sdcf_export").forEach { sub ->
            runCatching {
                val sDir = File(ctx.cacheDir, sub)
                if (sDir.exists()) sDir.listFiles()?.forEach { runCatching { it.delete() } }
            }
        }
    }

    // --- SNAPSHOTS & RECORDINGS ---
    fun saveSnapshotBytes(ctx: Context, jpegBytes: ByteArray, prefix: String = "manual"): Pair<String, String> {
        val fname = "${prefix}_${fileStamp()}_${(System.currentTimeMillis() % 1000).toString().padStart(3, '0')}.jpg"
        val out = File(snapshotsDir(ctx), fname)
        writeEncryptedBytes(ctx, out, jpegBytes)
        bumpDataVersion()
        return fname to "/media/snapshots/$fname"
    }

    fun saveUploadedRecording(ctx: Context, bytes: ByteArray, ext: String): Triple<String, String, Long> {
        val safeExt = if (ext.lowercase() == "mp4") "mp4" else "webm"
        val fname = "rec_${fileStamp()}.$safeExt"
        val tmpPlain = File(recordingsDir(ctx), ".tmp_plain_$fname")
        val tmpEnc = File(recordingsDir(ctx), ".tmp_$fname")
        val dst = File(recordingsDir(ctx), fname)
        return try {
            tmpPlain.writeBytes(bytes)
            val dek = SecureCredentialsStore.getOrCreateDataKey(ctx)
            val plainSize = SecurityCrypto.encryptSeekableVideoFile(dek, tmpPlain, tmpEnc)
            tmpPlain.delete()
            if (!tmpEnc.renameTo(dst)) {
                tmpEnc.copyTo(dst, overwrite = true)
                tmpEnc.delete()
            }
            bumpDataVersion()
            Triple(fname, "/media/recordings/$fname", plainSize)
        } finally {
            if (tmpPlain.exists()) runCatching { tmpPlain.delete() }
            if (tmpEnc.exists()) runCatching { tmpEnc.delete() }
        }
    }

    fun listRecordings(ctx: Context): List<RecordingItem> {
        val ver = dataVersion.get()
        val cached = cachedRecordingsEntry
        if (cached != null && cached.first == ver) {
            return cached.second
        }
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val titles = getMediaTitles(ctx)
        val mediaTags = getMediaPersonTags(ctx)
        val activeFaces = loadAllFaceRecords(ctx).filter { !it.deleted }
        val faceById = activeFaces.associateBy { it.id }
        val faceByNormName = activeFaces.associateBy { FaceTransferEngine.normalizePersonName(it.name) }

        // Build URL -> person fallback map from known-face events (covers pre-existing snapshots/videos too!)
        val eventTagByUrl = HashMap<String, MediaPersonTag>()
        for (ev in getEvents(ctx)) {
            if (ev.kind != "face_known" && ev.faceId.isNullOrBlank()) continue
            val matchedFace = ev.faceId?.let { faceById[it] }
                ?: PersonAnalyticsEngine.extractPersonNameFromEvent(ev)?.let { nm ->
                    faceByNormName[FaceTransferEngine.normalizePersonName(nm)]
                }
            val fid = matchedFace?.id ?: ev.faceId ?: continue
            val pName = matchedFace?.name ?: ev.personName ?: PersonAnalyticsEngine.extractPersonNameFromEvent(ev) ?: continue
            val pRole = matchedFace?.role ?: ev.personRole ?: FaceRoles.extractRoleFromKnownEvent(ev) ?: "عائلة"
            val tag = MediaPersonTag(fid, pName, pRole)
            ev.snapshotUrl?.substringBefore('?')?.trim()?.takeIf { it.isNotBlank() }?.let { eventTagByUrl.putIfAbsent(it, tag) }
            ev.videoUrl?.substringBefore('?')?.trim()?.takeIf { it.isNotBlank() }?.let { eventTagByUrl.putIfAbsent(it, tag) }
        }

        val out = mutableListOf<RecordingItem>()
        for ((dir, folder) in listOf(recordingsDir(ctx) to "recordings", snapshotsDir(ctx) to "snapshots")) {
            dir.listFiles()?.forEach { f ->
                if (!f.isFile || f.name.startsWith(".")) return@forEach
                val lower = f.name.lowercase()
                val kind = when {
                    lower.endsWith(".mp4") || lower.endsWith(".webm") -> "video"
                    lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") -> "photo"
                    else -> return@forEach
                }
                val sz = if (kind == "video") cachedVideoPlainLength(f) else f.length()
                if (kind == "video" && sz < 1024L) return@forEach
                val lm = f.lastModified()
                val relUrl = "/media/$folder/${f.name}"
                val rawTag = mediaTags[relUrl] ?: eventTagByUrl[relUrl]
                val liveFace = rawTag?.let { t ->
                    faceById[t.faceId] ?: faceByNormName[FaceTransferEngine.normalizePersonName(t.personName)]
                }
                out.add(
                    RecordingItem(
                        filename = f.name,
                        folder = folder,
                        kind = kind,
                        url = relUrl,
                        sizeBytes = sz,
                        modifiedAt = fmt.format(Date(lm)),
                        modifiedUnix = lm / 1000L,
                        customTitle = titles[relUrl],
                        faceId = liveFace?.id ?: rawTag?.faceId,
                        personName = liveFace?.name ?: rawTag?.personName,
                        personRole = liveFace?.role ?: rawTag?.personRole,
                        faceImageUrl = liveFace?.imageFile?.takeIf { it.isNotBlank() }?.let { "/media/faces_db/$it" }
                    )
                )
            }
        }
        val result = out.sortedByDescending { it.modifiedUnix }.take(1000)
        cachedRecordingsEntry = ver to result
        return result
    }

    private fun splitMediaPath(relativeUrl: String): Pair<String, String>? {
        val clean = relativeUrl.substringBefore('?').trim().removePrefix("/media/")
        val parts = clean.split("/", limit = 2)
        if (parts.size != 2 || parts[0].isBlank() || parts[1].isBlank()) return null
        return parts[0] to parts[1]
    }

    private data class BitmapFrameMetrics(
        val meanLuma: Double,
        val stdLuma: Double,
        val meanSpatialEdge: Double,
        val meanGreenExcess: Double,
        val greenDominantFraction: Double
    )

    private fun sampleBitmapFrameMetrics(bmp: Bitmap): BitmapFrameMetrics? {
        if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return null
        val cols = 10
        val rows = 8
        val lumGrid = IntArray(rows * cols)
        var sum = 0.0
        var sumSq = 0.0
        var greenExcessSum = 0.0
        var greenExcessPixels = 0
        var n = 0
        for (r in 0 until rows) {
            val y = ((r + 0.5) * bmp.height / rows).toInt().coerceIn(0, bmp.height - 1)
            for (c in 0 until cols) {
                val x = ((c + 0.5) * bmp.width / cols).toInt().coerceIn(0, bmp.width - 1)
                val px = bmp.getPixel(x, y)
                val rv = (px shr 16) and 0xFF
                val gv = (px shr 8) and 0xFF
                val bv = px and 0xFF
                val lum = (rv * 77 + gv * 150 + bv * 29) shr 8
                lumGrid[n] = lum
                sum += lum
                sumSq += lum * lum
                val gExcess = gv - ((rv + bv) * 0.5)
                greenExcessSum += gExcess
                if (gExcess >= 7.0) greenExcessPixels++
                n++
            }
        }
        if (n == 0) return null
        val mean = sum / n
        val stdDev = kotlin.math.sqrt((sumSq / n - mean * mean).coerceAtLeast(0.0))
        var edgeSum = 0
        var edgePairs = 0
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val idx = r * cols + c
                if (c + 1 < cols) {
                    edgeSum += kotlin.math.abs(lumGrid[idx] - lumGrid[idx + 1])
                    edgePairs++
                }
                if (r + 1 < rows) {
                    edgeSum += kotlin.math.abs(lumGrid[idx] - lumGrid[idx + cols])
                    edgePairs++
                }
            }
        }
        val meanEdge = if (edgePairs > 0) edgeSum.toDouble() / edgePairs else 0.0
        return BitmapFrameMetrics(
            meanLuma = mean,
            stdLuma = stdDev,
            meanSpatialEdge = meanEdge,
            meanGreenExcess = greenExcessSum / n,
            greenDominantFraction = greenExcessPixels.toDouble() / n
        )
    }

    /** Strict (<0.1ms) check for pitch-black or extreme YUV-zero frames (safe for static snapshots & tamper detection). */
    fun isBlankBlackBitmap(bmp: Bitmap): Boolean {
        val m = sampleBitmapFrameMetrics(bmp) ?: return true
        return FrameQualityPolicy.isStrictlyBlankOrYuvZero(
            meanLuma = m.meanLuma,
            stdLuma = m.stdLuma,
            meanSpatialEdge = m.meanSpatialEdge,
            meanGreenExcess = m.meanGreenExcess,
            greenDominantFraction = m.greenDominantFraction
        )
    }

    /** Bounded initial-frame smear filter used ONLY on the first `<= 3` decoded frames of a headless WebRTC stream. */
    fun isCorruptInitialVideoFrameBitmap(bmp: Bitmap): Boolean {
        val m = sampleBitmapFrameMetrics(bmp) ?: return true
        return FrameQualityPolicy.isCorruptInitialVideoFrame(
            meanLuma = m.meanLuma,
            stdLuma = m.stdLuma,
            meanSpatialEdge = m.meanSpatialEdge,
            meanGreenExcess = m.meanGreenExcess,
            greenDominantFraction = m.greenDominantFraction
        )
    }

    fun deleteMedia(ctx: Context, relativeUrl: String): Boolean {
        val (folder, fname) = splitMediaPath(relativeUrl) ?: return false
        val f = resolveMediaFile(ctx, folder, fname) ?: return false
        invalidateThumb(relativeUrl, ctx)
        sdcvPlainLenCache.remove(f.absolutePath)
        val deleted = f.delete()
        if (deleted) {
            removeMediaTitle(ctx, relativeUrl)
            removeMediaPersonTag(ctx, relativeUrl)
            bumpDataVersion()
        }
        return deleted
    }

    fun cleanupRetention(ctx: Context, maxDays: Int = 14, maxBytes: Long = 500L * 1024L * 1024L) {
        val cutoffMs = System.currentTimeMillis() - maxDays.coerceAtLeast(1) * 86_400_000L
        val allFiles = mutableListOf<Pair<String, File>>()
        fun deleteAndPurge(folder: String, f: File): Boolean {
            val relUrl = "/media/$folder/${f.name}"
            invalidateThumb(relUrl, ctx)
            sdcvPlainLenCache.remove(f.absolutePath)
            val ok = runCatching { f.delete() }.getOrDefault(false)
            if (ok) {
                runCatching { removeMediaTitle(ctx, relUrl) }
                runCatching { removeMediaPersonTag(ctx, relUrl) }
                bumpDataVersion()
            }
            return ok
        }
        val targets = listOf("recordings" to recordingsDir(ctx), "snapshots" to snapshotsDir(ctx))
        for ((folder, dir) in targets) {
            dir.listFiles()?.forEach { f ->
                if (!f.isFile || f.name.startsWith(".")) return@forEach
                val limit = if (f.name.startsWith("suspicious_")) cutoffMs - maxDays * 86_400_000L else cutoffMs
                if (f.lastModified() < limit) {
                    deleteAndPurge(folder, f)
                } else {
                    allFiles.add(folder to f)
                }
            }
        }
        // Cap total local cache size (500 MB default) oldest-first
        var total = allFiles.sumOf { it.second.length() }
        if (total > maxBytes) {
            allFiles.sortBy { it.second.lastModified() }
            for ((folder, f) in allFiles) {
                if (total <= maxBytes) break
                val len = f.length()
                if (deleteAndPurge(folder, f)) total -= len
            }
        }
        cleanupOldShareTempFiles(ctx)
    }

    fun exportToGallery(ctx: Context, relativeUrl: String, isVideo: Boolean): Pair<Boolean, String> {
        val (folder, fname) = splitMediaPath(relativeUrl) ?: return false to "مسار الملف غير صالح"
        val src = resolveMediaFile(ctx, folder, fname) ?: return false to "الملف غير موجود محلياً"
        return try {
            val mime = when {
                src.name.endsWith(".mp4", true) -> "video/mp4"
                src.name.endsWith(".webm", true) -> "video/webm"
                src.name.endsWith(".png", true) -> "image/png"
                else -> "image/jpeg"
            }
            val collection = if (isVideo) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            }
            val ext = src.extension.ifBlank { if (isVideo) "mp4" else "jpg" }
            val customBase = getMediaTitles(ctx)[relativeUrl]
                ?.replace(Regex("[\\\\/:*?\"<>|]"), "_")
                ?.take(50)
                ?.trim()
                .orEmpty()
            val exportDisplayName = if (customBase.isNotBlank()) "${customBase}_${src.nameWithoutExtension.takeLast(6)}.$ext" else src.name
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, exportDisplayName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        if (isVideo) "${Environment.DIRECTORY_MOVIES}/SmartDoorCam"
                        else "${Environment.DIRECTORY_PICTURES}/SmartDoorCam"
                    )
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
            }
            val uri = ctx.contentResolver.insert(collection, values)
                ?: return false to "تعذر إنشاء الملف في المعرض"
            var writeSucceeded = false
            try {
                val outStream = ctx.contentResolver.openOutputStream(uri)
                    ?: return false to "تعذر فتح مسار الكتابة في المعرض"
                outStream.use { out ->
                    if (!isVideo) {
                        val plain = readDecryptedBytes(ctx, src)
                            ?: return false to "تعذر فك تشفير الصورة للتصدير"
                        out.write(plain)
                    } else if (SecurityCrypto.isSeekableEncryptedVideo(src)) {
                        val dek = SecureCredentialsStore.getOrCreateDataKey(ctx)
                        SecurityCrypto.decryptSeekableVideoToStream(dek, src, out)
                    } else {
                        src.inputStream().use { inp -> inp.copyTo(out) }
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                    ctx.contentResolver.update(uri, done, null, null)
                }
                writeSucceeded = true
            } finally {
                if (!writeSucceeded) {
                    runCatching { ctx.contentResolver.delete(uri, null, null) }
                }
            }
            true to "تم حفظ ${if (isVideo) "الفيديو" else "الصورة"} في معرض الهاتف بنجاح"
        } catch (e: Exception) {
            false to "تعذر الحفظ في المعرض: ${e.message}"
        }
    }

    /** Decrypts a single local media file into cacheDir/share_tmp/ for transient Android share-sheet delivery. */
    fun prepareShareTempFile(ctx: Context, relativeUrl: String, isVideo: Boolean): File? {
        val (folder, fname) = splitMediaPath(relativeUrl) ?: return null
        val src = resolveMediaFile(ctx, folder, fname) ?: return null
        return try {
            cleanupOldShareTempFiles(ctx)
            val dir = shareTempDir(ctx)
            val ext = src.extension.ifBlank { if (isVideo) "mp4" else "jpg" }
            val safeBase = getMediaTitles(ctx)[relativeUrl]
                ?.replace(Regex("[\\\\/:*?\"<>|]"), "_")
                ?.take(40)
                ?.trim()
                .orEmpty()
                .ifBlank { src.nameWithoutExtension }
            val dst = File(dir, "${safeBase}_${System.currentTimeMillis() % 10000}.$ext")
            dst.outputStream().use { out ->
                if (!isVideo) {
                    val plain = readDecryptedBytes(ctx, src) ?: return null
                    out.write(plain)
                } else if (SecurityCrypto.isSeekableEncryptedVideo(src)) {
                    val dek = SecureCredentialsStore.getOrCreateDataKey(ctx)
                    SecurityCrypto.decryptSeekableVideoToStream(dek, src, out)
                } else {
                    src.inputStream().use { inp -> inp.copyTo(out) }
                }
            }
            dst
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Extracts a crisp decoded video frame from a local (plaintext OR seekable SDCV1 AES-256-GCM encrypted)
     * MP4/WebM recording for Active Face Attribution Correction.
     */
    fun extractVideoFrameForFaceAi(ctx: Context, relativeUrl: String): Bitmap? {
        val (folder, fname) = splitMediaPath(relativeUrl) ?: return null
        val f = resolveMediaFile(ctx, folder, fname) ?: return null
        val retriever = MediaMetadataRetriever()
        var encSrc: EncryptedVideoMediaDataSource? = null
        return try {
            if (SecurityCrypto.isSeekableEncryptedVideo(f)) {
                val dek = SecureCredentialsStore.getOrCreateDataKey(ctx)
                encSrc = EncryptedVideoMediaDataSource(dek, f)
                retriever.setDataSource(encSrc)
            } else {
                retriever.setDataSource(f.absolutePath)
            }
            val probeTimesUs = longArrayOf(1_000_000L, 400_000L, 2_200_000L, 0L)
            var fallback: Bitmap? = null
            for (tUs in probeTimesUs) {
                val raw = runCatching {
                    retriever.getFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                }.getOrNull() ?: continue
                if (!isBlankBlackBitmap(raw)) {
                    fallback?.recycle()
                    return raw
                }
                if (fallback == null) fallback = raw else raw.recycle()
            }
            fallback
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
            runCatching { encSrc?.close() }
        }
    }

    fun loadLocalBitmap(ctx: Context, relativeUrl: String, maxDimension: Int = 1440): Bitmap? {
        val normUrl = relativeUrl.substringBefore('?').trim()
        val cacheKey = "$normUrl@$maxDimension"
        synchronized(previewCache) {
            previewCache.get(cacheKey)?.takeIf { !it.isRecycled }?.let { return it }
        }
        val (folder, fname) = splitMediaPath(normUrl) ?: return null
        val bytes = readMediaBytes(ctx, folder, fname) ?: return null
        val bmp = decodeSampledBitmap(bytes, maxDimension) ?: return null
        synchronized(previewCache) { previewCache.put(cacheKey, bmp) }
        return bmp
    }

    private fun scaleThumb(src: Bitmap, maxWidth: Int = 360): Bitmap {
        if (src.width <= maxWidth || src.width <= 0 || src.height <= 0) return src
        val targetH = ((src.height.toFloat() / src.width.toFloat()) * maxWidth).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(src, maxWidth, targetH, true)
        if (scaled !== src) src.recycle()
        return scaled
    }

    fun loadPhotoThumbnail(ctx: Context, relativeUrl: String, maxWidth: Int = 360): Bitmap? {
        val normUrl = relativeUrl.substringBefore('?').trim()
        val cacheKey = if (maxWidth == 360) normUrl else "$normUrl@$maxWidth"
        getCachedThumb(cacheKey)?.let { return it }
        val (folder, fname) = splitMediaPath(normUrl) ?: return null
        val bytes = readMediaBytes(ctx, folder, fname) ?: return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxWidth)
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
            val thumb = scaleThumb(decoded, maxWidth)
            putCachedThumb(cacheKey, thumb)
            thumb
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Seekable AES-256-GCM MediaDataSource with a 24-chunk (1.5 MB) LRU cache, reusable encrypted scratch buffer,
     * reusable Cipher instance, and synchronized close/readAt lifecycle (zero GC churn & 0-decrypt looping!).
     */
    private class EncryptedVideoMediaDataSource(
        private val dek: SecretKeySpec,
        file: File
    ) : MediaDataSource(), AbortableMediaDataSource {
        private val raf: RandomAccessFile
        private val hdr: SecurityCrypto.SeekableVideoHeader
        private val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        private val closed = AtomicBoolean(false)
        private val encScratch: ByteArray
        private val maxCachedChunks = 24
        private val chunkLru = object : LinkedHashMap<Long, ByteArray>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean =
                size > maxCachedChunks
        }

        init {
            val opened = RandomAccessFile(file, "r")
            try {
                hdr = SecurityCrypto.readSeekableVideoHeader(opened)
                    ?: throw IllegalStateException("Not an SDCV1 encrypted video")
                raf = opened
                encScratch = ByteArray(hdr.chunkSize + SecurityCrypto.SDCV1_TAG_SIZE)
            } catch (e: Exception) {
                runCatching { opened.close() }
                throw e
            }
        }

        override fun getSize(): Long = hdr.plainSize

        override fun abortActiveIo() {
            closed.set(true)
        }

        private fun getDecryptedChunkLocked(chunkIdx: Long): ByteArray {
            chunkLru[chunkIdx]?.let { return it }
            val plain = SecurityCrypto.decryptSeekableVideoChunk(
                dek = dek,
                hdr = hdr,
                raf = raf,
                chunkIdx = chunkIdx,
                cipher = cipher,
                encScratch = encScratch
            )
            chunkLru[chunkIdx] = plain
            return plain
        }

        @Synchronized
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (closed.get() || position < 0L || position >= hdr.plainSize || size <= 0) return -1
            val toCopyTotal = minOf(size.toLong(), hdr.plainSize - position).toInt()
            var copied = 0
            var curPos = position
            while (copied < toCopyTotal) {
                if (closed.get()) return -1
                val chunkIdx = curPos / hdr.chunkSize.toLong()
                val inChunkOff = (curPos % hdr.chunkSize.toLong()).toInt()
                val plainChunk = getDecryptedChunkLocked(chunkIdx)
                val avail = plainChunk.size - inChunkOff
                val step = minOf(avail, toCopyTotal - copied)
                System.arraycopy(plainChunk, inChunkOff, buffer, offset + copied, step)
                copied += step
                curPos += step.toLong()
            }
            return copied
        }

        @Synchronized
        override fun close() {
            if (!closed.compareAndSet(false, true)) {
                // abortActiveIo() may have already flipped closed=true; still clear & close RAF once
            }
            chunkLru.clear()
            runCatching { raf.close() }
        }
    }

    /**
     * Opens a local recording for direct native Android MediaPlayer playback (supports seekable SDCV1
     * AES-256-GCM encryption AND plaintext MP4/WebM with zero WebView overhead or black FBO bugs).
     */
    fun openVideoMediaSource(ctx: Context, relativeUrl: String): Pair<MediaDataSource?, File?> {
        val (folder, fname) = splitMediaPath(relativeUrl) ?: return null to null
        val f = resolveMediaFile(ctx, folder, fname) ?: return null to null
        return try {
            if (SecurityCrypto.isSeekableEncryptedVideo(f)) {
                val dek = SecureCredentialsStore.getOrCreateDataKey(ctx)
                EncryptedVideoMediaDataSource(dek, f) to null
            } else {
                null to f
            }
        } catch (_: Exception) {
            null to null
        }
    }

    fun extractBestVideoFrame(retriever: MediaMetadataRetriever): Bitmap? {
        // 3 fast keyframe-aligned probes (matches our 1s H.264 GOP interval without expensive OPTION_CLOSEST full-GOP decodes)
        val probes = longArrayOf(1_000_000L, 0L, 2_000_000L)
        var fallbackDark: Bitmap? = null
        for (tsUs in probes) {
            val frame = runCatching {
                retriever.getFrameAtTime(tsUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }.getOrNull() ?: continue
            if (!isBlankBlackBitmap(frame)) {
                fallbackDark?.recycle()
                return frame
            }
            if (fallbackDark == null) fallbackDark = frame else frame.recycle()
        }
        return fallbackDark
    }

    /**
     * Cancellation-cooperative bounded photo thumbnail decoder (max 3 concurrent encrypted disk decodes).
     * Cards scrolled offscreen cancel immediately before acquiring a permit or decrypting AES-256-GCM.
     */
    suspend fun loadPhotoThumbnailAsync(ctx: Context, relativeUrl: String, maxWidth: Int = 360): Bitmap? {
        val normUrl = relativeUrl.substringBefore('?').trim()
        val cacheKey = if (maxWidth == 360) normUrl else "$normUrl@$maxWidth"
        getCachedThumb(cacheKey)?.let { return it }
        return photoDecodeSemaphore.withPermit {
            kotlin.coroutines.coroutineContext.ensureActive()
            getCachedThumb(cacheKey)?.let { return@withPermit it }
            withContext(Dispatchers.IO) {
                kotlin.coroutines.coroutineContext.ensureActive()
                loadPhotoThumbnail(ctx, normUrl, maxWidth)
            }
        }
    }

    /**
     * Cancellation-cooperative bounded video thumbnail decoder (max 2 concurrent MediaMetadataRetriever decodes).
     * Avoids blocking IO threads behind scrolled-past video cards during rapid flings.
     */
    suspend fun loadVideoThumbnailAsync(ctx: Context, relativeUrl: String, maxWidth: Int = 360): Bitmap? {
        val normUrl = relativeUrl.substringBefore('?').trim()
        getCachedThumb(normUrl)?.let { return it }
        return videoDecodeSemaphore.withPermit {
            kotlin.coroutines.coroutineContext.ensureActive()
            getCachedThumb(normUrl)?.let { return@withPermit it }
            withContext(Dispatchers.IO) {
                kotlin.coroutines.coroutineContext.ensureActive()
                loadVideoThumbnail(ctx, normUrl, maxWidth)
            }
        }
    }

    fun loadVideoThumbnail(ctx: Context, relativeUrl: String, maxWidth: Int = 360): Bitmap? {
        val normUrl = relativeUrl.substringBefore('?').trim()
        getCachedThumb(normUrl)?.let { return it }
        val (folder, fname) = splitMediaPath(normUrl) ?: return null
        val f = resolveMediaFile(ctx, folder, fname) ?: return null
        videoThumbSemaphore.acquire()
        val retriever = MediaMetadataRetriever()
        var encSource: EncryptedVideoMediaDataSource? = null
        return try {
            // Re-check cache after semaphore wait in case a duplicate request just populated it
            getCachedThumb(normUrl)?.let { return it }
            if (SecurityCrypto.isSeekableEncryptedVideo(f)) {
                val dek = SecureCredentialsStore.getOrCreateDataKey(ctx)
                encSource = EncryptedVideoMediaDataSource(dek, f)
                retriever.setDataSource(encSource)
            } else {
                retriever.setDataSource(f.absolutePath)
            }
            val raw = extractBestVideoFrame(retriever) ?: return null
            val thumb = scaleThumb(raw, maxWidth)
            putCachedThumb(normUrl, thumb)
            thumb
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
            runCatching { encSource?.close() }
            videoThumbSemaphore.release()
        }
    }

    // --- EVENTS (RAM-CACHED FOR O(1) INSTANT TAB READS) ---
    fun getEvents(ctx: Context): List<DoorEventItem> {
        cachedEvents?.let { return it }
        return synchronized(ioLock) {
            cachedEvents?.let { return@synchronized it }
            val f = eventsFile(ctx)
            if (!f.exists()) {
                cachedEvents = emptyList()
                return@synchronized emptyList()
            }
            val parsed = try {
                val text = readDecryptedText(ctx, f) ?: return@synchronized emptyList()
                val arr = JSONArray(text)
                buildList(arr.length()) {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        add(
                            DoorEventItem(
                                id = o.optString("id"),
                                timestamp = o.optString("timestamp"),
                                kind = o.optString("kind"),
                                severity = o.optString("severity", "info"),
                                title = stripEmojis(o.optString("title")),
                                details = stripEmojis(o.optString("details")),
                                snapshotUrl = o.optString("snapshot_url").takeIf { it.isNotBlank() && it != "null" },
                                videoUrl = o.optString("video_url").takeIf { it.isNotBlank() && it != "null" },
                                faceId = o.optString("face_id").takeIf { it.isNotBlank() && it != "null" },
                                personName = o.optString("person_name").takeIf { it.isNotBlank() && it != "null" },
                                personRole = o.optString("person_role").takeIf { it.isNotBlank() && it != "null" },
                                suggestionId = o.optString("suggestion_id").takeIf { it.isNotBlank() && it != "null" }
                            )
                        )
                    }
                }
            } catch (_: Exception) {
                emptyList()
            }
            cachedEvents = parsed
            parsed
        }
    }

    data class PushEventResult(
        val event: DoorEventItem,
        val suppressed: Boolean
    )

    /**
     * Atomically reuses any active-visit snapshot (<= 30s), enriches the door action with recognized person metadata,
     * and persists the event under a single `ioLock` acquisition (zero TOCTOU race with concurrent face/motion upgrades!).
     */
    fun pushDoorActionEventAtomic(
        ctx: Context,
        kind: String,
        title: String,
        details: String,
        fallbackFrameJpeg: ByteArray?
    ): PushEventResult {
        var orphanSnapshotToDelete: String? = null
        val res = synchronized(ioLock) {
            val nowSec = System.currentTimeMillis() / 1000L
            val existing = getEvents(ctx)
            val reusedSnap = VisitEventCoalescer.findReusableRecentSnapshotUrl(existing, nowSec)
            val snapUrl = reusedSnap ?: fallbackFrameJpeg?.let {
                saveSnapshotBytes(ctx, it, kind).second
            }
            val enriched = VisitEventCoalescer.enrichDoorEventFromRecent(
                existing = existing,
                doorTitle = title,
                doorDetails = details,
                doorSnapshotUrl = snapUrl,
                nowEpochSec = nowSec
            )
            val (pushRes, orphan) = pushEventLocked(
                ctx = ctx,
                kind = kind,
                severity = "info",
                title = enriched.title,
                details = enriched.details,
                snapshotUrl = enriched.snapshotUrl,
                videoUrl = null,
                faceId = enriched.faceId,
                personName = enriched.personName,
                personRole = enriched.personRole,
                suggestionId = null,
                coalesce = true
            )
            orphanSnapshotToDelete = orphan
            pushRes
        }
        orphanSnapshotToDelete?.let { orphanUrl ->
            runCatching { deleteMedia(ctx, orphanUrl) }
        }
        return res
    }

    private fun isSafeOrphanSnapshot(url: String?, liveEvents: List<DoorEventItem>): Boolean {
        if (url.isNullOrBlank()) return false
        if (!url.startsWith("/media/snapshots/")) return false
        return liveEvents.none { it.snapshotUrl == url || it.videoUrl == url }
    }

    private fun pushEventLocked(
        ctx: Context,
        kind: String,
        severity: String,
        title: String,
        details: String,
        snapshotUrl: String?,
        videoUrl: String?,
        faceId: String?,
        personName: String?,
        personRole: String?,
        suggestionId: String?,
        coalesce: Boolean
    ): Pair<PushEventResult, String?> {
        val item = DoorEventItem(
            id = UUID.randomUUID().toString(),
            timestamp = nowTimestamp(),
            kind = kind,
            severity = severity,
            title = stripEmojis(title),
            details = stripEmojis(details),
            snapshotUrl = snapshotUrl,
            videoUrl = videoUrl,
            faceId = faceId?.takeIf { it.isNotBlank() },
            personName = personName?.let { stripEmojis(it) }?.takeIf { it.isNotBlank() },
            personRole = personRole?.let { stripEmojis(it) }?.takeIf { it.isNotBlank() },
            suggestionId = suggestionId?.takeIf { it.isNotBlank() }
        )
        val existing = getEvents(ctx).toMutableList()
        val decision = if (coalesce) {
            VisitEventCoalescer.planPush(
                existing = existing,
                incoming = item,
                nowEpochSec = System.currentTimeMillis() / 1000L
            )
        } else {
            VisitEventCoalescer.CoalesceDecision.InsertNew
        }

        return when (decision) {
            is VisitEventCoalescer.CoalesceDecision.InsertNew -> {
                existing.add(0, item)
                saveEventsLocked(ctx, existing.take(300))
                PushEventResult(item, suppressed = false) to null
            }
            is VisitEventCoalescer.CoalesceDecision.UpgradeInPlace -> {
                if (decision.targetIndex in existing.indices) {
                    existing.removeAt(decision.targetIndex)
                }
                existing.add(0, decision.mergedEvent)
                val trimmed = existing.take(300)
                saveEventsLocked(ctx, trimmed)
                val orphan = decision.supersededSnapshotUrl?.takeIf { isSafeOrphanSnapshot(it, trimmed) }
                PushEventResult(decision.mergedEvent, suppressed = false) to orphan
            }
            is VisitEventCoalescer.CoalesceDecision.SuppressDuplicate -> {
                val orphan = decision.discardIncomingSnapshotUrl?.takeIf { isSafeOrphanSnapshot(it, existing) }
                PushEventResult(decision.existingEvent, suppressed = true) to orphan
            }
        }
    }

    fun pushEventDetailed(
        ctx: Context,
        kind: String,
        severity: String,
        title: String,
        details: String,
        snapshotUrl: String? = null,
        videoUrl: String? = null,
        faceId: String? = null,
        personName: String? = null,
        personRole: String? = null,
        suggestionId: String? = null,
        coalesce: Boolean = true
    ): PushEventResult {
        val (resultItem, orphanSnapshotToDelete) = synchronized(ioLock) {
            pushEventLocked(
                ctx = ctx,
                kind = kind,
                severity = severity,
                title = title,
                details = details,
                snapshotUrl = snapshotUrl,
                videoUrl = videoUrl,
                faceId = faceId,
                personName = personName,
                personRole = personRole,
                suggestionId = suggestionId,
                coalesce = coalesce
            )
        }
        // Delete superseded/redundant snapshot file outside ioLock to avoid nested lock hold during filesystem I/O
        orphanSnapshotToDelete?.let { orphanUrl ->
            runCatching { deleteMedia(ctx, orphanUrl) }
        }
        return resultItem
    }

    fun pushEvent(
        ctx: Context,
        kind: String,
        severity: String,
        title: String,
        details: String,
        snapshotUrl: String? = null,
        videoUrl: String? = null,
        faceId: String? = null,
        personName: String? = null,
        personRole: String? = null,
        suggestionId: String? = null,
        coalesce: Boolean = true
    ): DoorEventItem = pushEventDetailed(
        ctx = ctx,
        kind = kind,
        severity = severity,
        title = title,
        details = details,
        snapshotUrl = snapshotUrl,
        videoUrl = videoUrl,
        faceId = faceId,
        personName = personName,
        personRole = personRole,
        suggestionId = suggestionId,
        coalesce = coalesce
    ).event

    /** Fast local check whether a visit-lifecycle event already exists within ±[windowSec] of [targetEpochSec]. */
    fun hasRecentVisitEventWithin(ctx: Context, targetEpochSec: Long, windowSec: Long = 85L): Boolean {
        if (targetEpochSec <= 0L) return false
        return getEvents(ctx).any { ev ->
            if (!VisitEventCoalescer.isVisitLifecycleKind(ev.kind)) return@any false
            val s = TimeFormatters.resolveEpochSec(0L, ev.timestamp)
            s > 0L && kotlin.math.abs(s - targetEpochSec) <= windowSec
        }
    }

    /**
     * Atomically updates an active doorbell event in-place (e.g., attaching visitor photo/identity,
     * upgrading an unanswered ring to `doorbell_missed`, or marking answered/declined/door-opened)
     * without creating a duplicate card or shifting its original ring timestamp.
     */
    fun updateDoorbellEventInPlaceAtomic(
        ctx: Context,
        eventId: String,
        newKind: String? = null,
        newSeverity: String? = null,
        newTitle: String? = null,
        newDetails: String? = null,
        snapshotUrl: String? = null,
        faceId: String? = null,
        personName: String? = null,
        personRole: String? = null
    ): DoorEventItem? {
        if (eventId.isBlank()) return null
        return synchronized(ioLock) {
            val list = getEvents(ctx).toMutableList()
            val idx = list.indexOfFirst { it.id == eventId }
            if (idx < 0) return@synchronized null
            val cur = list[idx]
            val updated = cur.copy(
                kind = newKind?.takeIf { it.isNotBlank() } ?: cur.kind,
                severity = newSeverity?.takeIf { it.isNotBlank() } ?: cur.severity,
                title = stripEmojis(newTitle?.takeIf { it.isNotBlank() } ?: cur.title),
                details = stripEmojis(newDetails?.takeIf { it.isNotBlank() } ?: cur.details),
                snapshotUrl = snapshotUrl?.takeIf { it.isNotBlank() } ?: cur.snapshotUrl,
                faceId = faceId?.takeIf { it.isNotBlank() } ?: cur.faceId,
                personName = personName?.let { stripEmojis(it) }?.takeIf { it.isNotBlank() } ?: cur.personName,
                personRole = personRole?.let { stripEmojis(it) }?.takeIf { it.isNotBlank() } ?: cur.personRole
            )
            list[idx] = updated
            saveEventsLocked(ctx, list)
            updated
        }
    }

    /**
     * Atomically records a missed doorbell ring at its TRUE chronological timestamp (e.g., when
     * offline/delayed rings arrive after reconnect), deduplicating against any existing doorbell ring
     * or missed ring within ±75s so Pulsar + Cloud Poll + Backfill + FCM never duplicate the same visit.
     * Returns the newly inserted [DoorEventItem], or `null` if an entry for that ring already exists.
     */
    fun recordMissedDoorbellEventAtomic(
        ctx: Context,
        originalTimestampMs: Long,
        title: String,
        details: String,
        snapshotUrl: String? = null,
        faceId: String? = null,
        personName: String? = null,
        personRole: String? = null,
        eventIdOverride: String? = null
    ): DoorEventItem? {
        val normMs = DoorbellCallEngine.normalizeEpochMillis(originalTimestampMs)
            .takeIf { it > 0L } ?: System.currentTimeMillis()
        val targetSec = normMs / 1_000L
        var orphanToDelete: String? = null
        val inserted = synchronized(ioLock) {
            val existing = getEvents(ctx).toMutableList()
            val cleanSnap = snapshotUrl?.trim()?.takeIf { it.isNotBlank() }
            val duplicateIdx = existing.indexOfFirst { ev ->
                if (ev.kind != "doorbell_ring" && ev.kind != "doorbell_missed") return@indexOfFirst false
                val evSec = TimeFormatters.resolveEpochSec(0L, ev.timestamp)
                evSec > 0L && kotlin.math.abs(evSec - targetSec) <= 75L
            }
            if (duplicateIdx >= 0) {
                // Upgrade existing photoless/nameless missed ring in-place if we now have better media/identity
                val cur = existing[duplicateIdx]
                val canEnrich = (cur.snapshotUrl.isNullOrBlank() && cleanSnap != null) ||
                    (cur.personName.isNullOrBlank() && !personName.isNullOrBlank())
                if (canEnrich) {
                    existing[duplicateIdx] = cur.copy(
                        snapshotUrl = cur.snapshotUrl?.takeIf { it.isNotBlank() } ?: cleanSnap,
                        faceId = cur.faceId?.takeIf { it.isNotBlank() } ?: faceId?.takeIf { it.isNotBlank() },
                        personName = cur.personName?.takeIf { it.isNotBlank() }
                            ?: personName?.let { stripEmojis(it) }?.takeIf { it.isNotBlank() },
                        personRole = cur.personRole?.takeIf { it.isNotBlank() }
                            ?: personRole?.let { stripEmojis(it) }?.takeIf { it.isNotBlank() }
                    )
                    saveEventsLocked(ctx, existing)
                } else if (cleanSnap != null && cleanSnap != cur.snapshotUrl && isSafeOrphanSnapshot(cleanSnap, existing)) {
                    orphanToDelete = cleanSnap
                }
                return@synchronized null
            }

            val item = DoorEventItem(
                id = eventIdOverride?.takeIf { it.isNotBlank() } ?: "missed_${normMs}_${UUID.randomUUID().toString().take(6)}",
                timestamp = formatTimestamp(normMs),
                kind = "doorbell_missed",
                severity = "warning",
                title = stripEmojis(title),
                details = stripEmojis(details),
                snapshotUrl = cleanSnap,
                videoUrl = null,
                faceId = faceId?.takeIf { it.isNotBlank() },
                personName = personName?.let { stripEmojis(it) }?.takeIf { it.isNotBlank() },
                personRole = personRole?.let { stripEmojis(it) }?.takeIf { it.isNotBlank() }
            )
            existing.add(item)
            existing.sortByDescending { TimeFormatters.resolveEpochSec(0L, it.timestamp) }
            saveEventsLocked(ctx, existing.take(300))
            item
        }
        orphanToDelete?.let { url -> runCatching { deleteMedia(ctx, url) } }
        return inserted
    }

    /**
     * Atomically inserts backfilled cloud events at their true chronological timestamps (newest-first),
     * comparing ONLY against pre-existing local events (never dropping a doorbell ring due to generic motion!),
     * and cleans up any orphan snapshot files belonging to skipped items strictly outside `ioLock`.
     */
    fun insertBackfilledCloudEvents(
        ctx: Context,
        incoming: List<Pair<Long, DoorEventItem>>
    ): Int = insertBackfilledCloudEventsDetailed(ctx, incoming).size

    fun insertBackfilledCloudEventsDetailed(
        ctx: Context,
        incoming: List<Pair<Long, DoorEventItem>>
    ): List<DoorEventItem> {
        if (incoming.isEmpty()) return emptyList()
        val orphanSnapshotsToDelete = ArrayList<String>()
        val insertedItems = synchronized(ioLock) {
            val existing = getEvents(ctx).toMutableList()
            val existingIds = existing.mapTo(HashSet()) { it.id }
            val preExistingVisitSecs = existing
                .filter { VisitEventCoalescer.isVisitLifecycleKind(it.kind) }
                .mapNotNull { TimeFormatters.resolveEpochSec(0L, it.timestamp).takeIf { s -> s > 0L } }
            val preExistingDoorbellSecs = existing
                .filter { it.kind == "doorbell_ring" || it.kind == "doorbell_missed" }
                .mapNotNull { TimeFormatters.resolveEpochSec(0L, it.timestamp).takeIf { s -> s > 0L } }
            val liveReferencedUrls = HashSet<String>(existing.size * 2)
            for (ev in existing) {
                ev.snapshotUrl?.substringBefore('?')?.trim()?.takeIf { it.isNotBlank() }?.let { liveReferencedUrls.add(it) }
                ev.videoUrl?.substringBefore('?')?.trim()?.takeIf { it.isNotBlank() }?.let { liveReferencedUrls.add(it) }
            }

            val added = ArrayList<DoorEventItem>()
            for ((tsMs, item) in incoming) {
                val sec = tsMs / 1_000L
                val isDoorbell = item.kind == "doorbell_ring" || item.kind == "doorbell_missed"
                val alreadyCovered = (item.id in existingIds) || if (isDoorbell) {
                    preExistingDoorbellSecs.any { kotlin.math.abs(it - sec) <= 90L }
                } else {
                    preExistingVisitSecs.any { kotlin.math.abs(it - sec) <= 90L }
                }
                if (alreadyCovered) {
                    val snap = item.snapshotUrl?.substringBefore('?')?.trim().orEmpty()
                    if (snap.startsWith("/media/snapshots/") && snap !in liveReferencedUrls) {
                        orphanSnapshotsToDelete.add(snap)
                    }
                    continue
                }
                val cleanItem = item.copy(
                    title = stripEmojis(item.title),
                    details = stripEmojis(item.details)
                )
                existing.add(cleanItem)
                existingIds.add(cleanItem.id)
                cleanItem.snapshotUrl?.substringBefore('?')?.trim()?.takeIf { it.isNotBlank() }?.let { liveReferencedUrls.add(it) }
                added.add(cleanItem)
            }
            if (added.isNotEmpty()) {
                existing.sortByDescending { TimeFormatters.resolveEpochSec(0L, it.timestamp) }
                saveEventsLocked(ctx, existing.take(300))
            }
            added
        }
        for (orphanUrl in orphanSnapshotsToDelete) {
            runCatching { deleteMedia(ctx, orphanUrl) }
        }
        return insertedItems
    }

    /**
     * Atomically attaches a newly decrypted hardware alarm photo (and optional On-Device Face AI identity
     * upgrade) onto an existing photoless local event (`motion` / `doorbell_ring`) without duplicating the
     * card or altering its timestamp. Cleans up the newly written snapshot strictly outside `ioLock` if the
     * target event was already deleted or already acquired a photo concurrently.
     */
    fun enrichPhotolessEventAtomic(
        ctx: Context,
        eventId: String,
        snapshotUrl: String,
        newKind: String? = null,
        newSeverity: String? = null,
        newTitle: String? = null,
        newDetails: String? = null,
        faceId: String? = null,
        personName: String? = null,
        personRole: String? = null
    ): Boolean {
        val cleanSnap = snapshotUrl.trim()
        if (eventId.isBlank() || cleanSnap.isBlank()) return false
        var shouldDeleteOrphan = false
        val updated = synchronized(ioLock) {
            val list = getEvents(ctx).toMutableList()
            val idx = list.indexOfFirst { it.id == eventId }
            if (idx < 0 || !list[idx].snapshotUrl.isNullOrBlank()) {
                val baseSnap = cleanSnap.substringBefore('?')
                val referencedElsewhere = list.any { ev ->
                    ev.snapshotUrl?.substringBefore('?')?.trim() == baseSnap ||
                        ev.videoUrl?.substringBefore('?')?.trim() == baseSnap
                }
                if (!referencedElsewhere && baseSnap.startsWith("/media/snapshots/")) {
                    shouldDeleteOrphan = true
                }
                return@synchronized false
            }
            val cur = list[idx]
            val upgradedKind = newKind?.takeIf { it.isNotBlank() } ?: cur.kind
            val upgradedSev = newSeverity?.takeIf { it.isNotBlank() } ?: cur.severity
            val upgradedTitle = stripEmojis(newTitle?.takeIf { it.isNotBlank() } ?: cur.title)
            val upgradedDetails = stripEmojis(newDetails?.takeIf { it.isNotBlank() } ?: cur.details)
            list[idx] = cur.copy(
                kind = upgradedKind,
                severity = upgradedSev,
                title = upgradedTitle,
                details = upgradedDetails,
                snapshotUrl = cleanSnap,
                faceId = faceId?.takeIf { it.isNotBlank() } ?: cur.faceId,
                personName = personName?.takeIf { it.isNotBlank() } ?: cur.personName,
                personRole = personRole?.takeIf { it.isNotBlank() } ?: cur.personRole
            )
            saveEventsLocked(ctx, list)
            true
        }
        if (shouldDeleteOrphan) {
            runCatching { deleteMedia(ctx, cleanSnap) }
        }
        return updated
    }

    fun patchEventSuggestionId(ctx: Context, eventId: String, suggestionId: String?): Boolean = synchronized(ioLock) {
        val list = getEvents(ctx).toMutableList()
        val idx = list.indexOfFirst { it.id == eventId }
        if (idx < 0) return@synchronized false
        list[idx] = list[idx].copy(suggestionId = suggestionId?.takeIf { it.isNotBlank() })
        saveEventsLocked(ctx, list)
        true
    }

    fun clearSuggestionFromEvents(ctx: Context, suggestionId: String) = synchronized(ioLock) {
        if (suggestionId.isBlank()) return@synchronized
        val list = getEvents(ctx)
        var changed = false
        val updated = list.map { ev ->
            if (ev.suggestionId == suggestionId) {
                changed = true
                ev.copy(suggestionId = null)
            } else ev
        }
        if (changed) saveEventsLocked(ctx, updated)
    }

    /**
     * Patches the finalized auto-recorded encrypted MP4 onto an existing suspicious event
     * so the Events Timeline shows ONE unified card (snapshot + playable video) with zero duplicates.
     */
    fun patchEventVideoUrl(
        ctx: Context,
        eventId: String,
        videoUrl: String,
        updatedDetails: String? = null
    ): Boolean = synchronized(ioLock) {
        val list = getEvents(ctx).toMutableList()
        val idx = list.indexOfFirst { it.id == eventId }
        if (idx < 0) return@synchronized false
        val old = list[idx]
        list[idx] = old.copy(
            videoUrl = videoUrl,
            details = updatedDetails?.let { stripEmojis(it) } ?: old.details
        )
        saveEventsLocked(ctx, list)
        true
    }

    fun deleteEvent(ctx: Context, id: String): Boolean = synchronized(ioLock) {
        val list = getEvents(ctx)
        val filtered = list.filterNot { it.id == id }
        if (filtered.size != list.size) {
            saveEventsLocked(ctx, filtered)
            true
        } else false
    }

    fun deleteEventsBatch(ctx: Context, ids: Collection<String>): Int = synchronized(ioLock) {
        if (ids.isEmpty()) return 0
        val idSet = ids.toHashSet()
        val list = getEvents(ctx)
        val filtered = list.filterNot { it.id in idSet }
        val removed = list.size - filtered.size
        if (removed > 0) saveEventsLocked(ctx, filtered)
        removed
    }

    private fun saveEventsLocked(ctx: Context, list: List<DoorEventItem>) {
        val arr = JSONArray()
        for (e in list) {
            arr.put(
                JSONObject()
                    .put("id", e.id)
                    .put("timestamp", e.timestamp)
                    .put("kind", e.kind)
                    .put("severity", e.severity)
                    .put("title", e.title)
                    .put("details", e.details)
                    .put("snapshot_url", e.snapshotUrl ?: JSONObject.NULL)
                    .put("video_url", e.videoUrl ?: JSONObject.NULL)
                    .put("face_id", e.faceId ?: JSONObject.NULL)
                    .put("person_name", e.personName ?: JSONObject.NULL)
                    .put("person_role", e.personRole ?: JSONObject.NULL)
                    .put("suggestion_id", e.suggestionId ?: JSONObject.NULL)
            )
        }
        writeEncryptedText(ctx, eventsFile(ctx), arr.toString())
        cachedEvents = list.toList()
        bumpDataVersion()
    }

    // --- LOCAL SETTINGS (SAME SCHEMA AS WINDOWS settings.json!) ---
    fun defaultSettingsJson(creds: TuyaCredentials): JSONObject {
        val roi = JSONArray()
            .put(JSONArray().put(0.08).put(0.08))
            .put(JSONArray().put(0.92).put(0.08))
            .put(JSONArray().put(0.92).put(0.92))
            .put(JSONArray().put(0.08).put(0.92))

        val rules = JSONObject()
            .put("enabled", true)
            .put("loiter_seconds", 15)
            .put("night_watch_enabled", true)
            .put("night_start", "00:00")
            .put("night_end", "05:30")
            .put("repeated_visits_limit", 3)
            .put("repeated_window_minutes", 60)
            .put("tamper_dark_threshold", 16)
            .put("auto_record_seconds", 20)
            .put("pre_buffer_seconds", 12)
            .put("face_match_threshold", 0.36)

        val daysAll = JSONArray().put(0).put(1).put(2).put(3).put(4).put(5).put(6)
        val schedules = JSONArray()
            .put(
                JSONObject()
                    .put("id", "night-watch-video")
                    .put("name", "تسجيل ليلي مجدول (فيديو)")
                    .put("enabled", false)
                    .put("mode", "video")
                    .put("start_time", "23:00")
                    .put("end_time", "06:00")
                    .put("days", daysAll)
                    .put("interval_seconds", 30)
                    .put("clip_duration_seconds", 30)
                    .put("retention_days", 14)
            )
            .put(
                JSONObject()
                    .put("id", "day-snapshots")
                    .put("name", "التقاط صور دورية نهارية")
                    .put("enabled", false)
                    .put("mode", "photo")
                    .put("start_time", "08:00")
                    .put("end_time", "20:00")
                    .put("days", daysAll)
                    .put("interval_seconds", 60)
                    .put("clip_duration_seconds", 30)
                    .put("retention_days", 14)
            )

        val doorClose = JSONObject()
            .put("enabled", creds.doorCloseEnabled)
            .put("device_id", creds.doorCloseDeviceId.ifBlank { creds.deviceId })
            .put("dp_code", creds.doorCloseDpCode.ifBlank { "accessory_lock2" })
            .put("dp_value", true)
            .put("label", "غلق الباب")

        return JSONObject()
            .put("roi_polygon", roi)
            .put("suspicious_rules", rules)
            .put("schedules", schedules)
            .put("door_close", doorClose)
            .put("stream_resolution", "hd")
    }

    fun loadSettings(ctx: Context): JSONObject {
        cachedSettingsJson?.let { return it }
        return synchronized(ioLock) {
            cachedSettingsJson?.let { return@synchronized it }
            val creds = SecureCredentialsStore.load(ctx)
            val f = settingsFile(ctx)
            val result = if (!f.exists()) {
                val def = defaultSettingsJson(creds)
                writeEncryptedText(ctx, f, def.toString())
                def
            } else {
                try {
                    val text = readDecryptedText(ctx, f)
                    if (text == null) {
                        val def = defaultSettingsJson(creds)
                        cachedSettingsJson = def
                        return@synchronized def
                    }
                    val parsed = JSONObject(text)
                    // Keep door_close synced with SecureCredentialsStore
                    val dc = parsed.optJSONObject("door_close") ?: JSONObject()
                    dc.put("enabled", creds.doorCloseEnabled)
                    dc.put("device_id", creds.doorCloseDeviceId.ifBlank { creds.deviceId })
                    dc.put("dp_code", creds.doorCloseDpCode.ifBlank { "accessory_lock2" })
                    parsed.put("door_close", dc)
                    parsed
                } catch (_: Exception) {
                    defaultSettingsJson(creds)
                }
            }
            cachedSettingsJson = result
            result
        }
    }

    fun saveSettings(ctx: Context, cfg: JSONObject) = synchronized(ioLock) {
        writeEncryptedText(ctx, settingsFile(ctx), cfg.toString())
        cachedSettingsJson = cfg
        bumpDataVersion()
        // Mirror door_close flags into encrypted credentials store too
        val dc = cfg.optJSONObject("door_close")
        if (dc != null) {
            val cur = SecureCredentialsStore.load(ctx)
            val updated = cur.copy(
                doorCloseEnabled = dc.optBoolean("enabled", cur.doorCloseEnabled),
                doorCloseDeviceId = dc.optString("device_id", cur.doorCloseDeviceId).ifBlank { cur.deviceId },
                doorCloseDpCode = dc.optString("dp_code", cur.doorCloseDpCode).ifBlank { "accessory_lock2" }
            )
            SecureCredentialsStore.save(ctx, updated)
        }
    }

    // --- FACES DATABASE (ENCRYPTED AT REST + RAM-CACHED FOR O(1) INSTANT READS) ---
    fun loadAllFaceRecords(ctx: Context): List<LocalFaceRecord> {
        cachedFaceRecords?.let { return it }
        return synchronized(ioLock) {
            cachedFaceRecords?.let { return@synchronized it }
            val f = facesFile(ctx)
            if (!f.exists()) {
                cachedFaceRecords = emptyList()
                return@synchronized emptyList()
            }
            val parsed = try {
                val text = readDecryptedText(ctx, f) ?: return@synchronized emptyList()
                val arr = JSONArray(text)
                buildList(arr.length()) {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        add(LocalFaceRecord.fromJson(o))
                    }
                }
            } catch (_: Exception) {
                emptyList()
            }
            cachedFaceRecords = parsed
            parsed
        }
    }

    fun saveAllFaceRecords(ctx: Context, list: List<LocalFaceRecord>) = synchronized(ioLock) {
        val arr = JSONArray()
        for (r in list) arr.put(r.toJson(includeEmbedding = true))
        writeEncryptedText(ctx, facesFile(ctx), arr.toString())
        cachedFaceRecords = list.toList()
        bumpDataVersion()
    }

    fun getActiveFaces(ctx: Context): List<FaceItem> {
        val pendingByFace = getPendingSuggestionsCountByFace(ctx)
        return loadAllFaceRecords(ctx)
            .filter { !it.deleted }
            .sortedByDescending { it.updatedAt }
            .map { rec ->
                val totalSamples = rec.effectiveSampleCount()
                val avgQ = rec.effectiveAvgQuality()
                val pct = if (rec.cachedLearningPercent >= 0) {
                    rec.cachedLearningPercent.coerceIn(0, 100)
                } else {
                    FaceRecognitionMath.computeRecordLearningPercent(rec)
                }
                FaceItem(
                    id = rec.id,
                    name = rec.name,
                    role = rec.role,
                    createdAt = rec.createdAt,
                    imageUrl = if (rec.imageFile.isNotBlank()) "/media/faces_db/${rec.imageFile}" else "",
                    sampleCount = totalSamples,
                    learningPercent = pct,
                    avgQuality = avgQ,
                    pendingSuggestionsCount = pendingByFace[rec.id] ?: 0
                )
            }
    }

    // --- MEDIA-TO-PERSON INDEX (ENCRYPTED AT REST, LINKS RECORDINGS & SNAPSHOTS TO PERSON PROFILES) ---
    fun getMediaPersonTags(ctx: Context): Map<String, MediaPersonTag> {
        cachedMediaPersonTags?.let { return it }
        return synchronized(ioLock) {
            cachedMediaPersonTags?.let { return@synchronized it }
            val f = mediaFacesFile(ctx)
            val parsed = LinkedHashMap<String, MediaPersonTag>()
            if (f.exists()) {
                runCatching {
                    val txt = readDecryptedText(ctx, f)
                    if (!txt.isNullOrBlank()) {
                        val obj = JSONObject(txt)
                        val keys = obj.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            val sub = obj.optJSONObject(k) ?: continue
                            val fid = sub.optString("face_id", "").trim()
                            val nm = stripEmojis(sub.optString("person_name", "")).trim()
                            val role = stripEmojis(sub.optString("person_role", "عائلة")).trim().ifBlank { "عائلة" }
                            if (k.isNotBlank() && fid.isNotBlank() && nm.isNotBlank()) {
                                parsed[k] = MediaPersonTag(fid, nm, role, sub.optLong("tagged_at_ms", 0L))
                            }
                        }
                    }
                }
            }
            cachedMediaPersonTags = parsed
            parsed
        }
    }

    fun tagMediaWithPerson(
        ctx: Context,
        relativeUrl: String,
        faceId: String,
        personName: String,
        personRole: String
    ) = synchronized(ioLock) {
        val normUrl = relativeUrl.substringBefore('?').trim()
        if (normUrl.isBlank() || faceId.isBlank() || personName.isBlank()) return@synchronized
        val updated = LinkedHashMap(getMediaPersonTags(ctx))
        updated[normUrl] = MediaPersonTag(
            faceId = faceId.trim(),
            personName = stripEmojis(personName).trim(),
            personRole = stripEmojis(personRole).trim().ifBlank { "عائلة" },
            taggedAtMs = System.currentTimeMillis()
        )
        // Bound index size cleanly to latest 1500 entries
        val trimmed = if (updated.size > 1500) {
            updated.entries.sortedByDescending { it.value.taggedAtMs }.take(1500)
                .associateTo(LinkedHashMap()) { it.key to it.value }
        } else updated
        saveMediaPersonTagsLocked(ctx, trimmed)
    }

    fun removeMediaPersonTag(ctx: Context, relativeUrl: String) = synchronized(ioLock) {
        val normUrl = relativeUrl.substringBefore('?').trim()
        val cur = getMediaPersonTags(ctx)
        if (!cur.containsKey(normUrl)) return@synchronized
        val updated = LinkedHashMap(cur)
        updated.remove(normUrl)
        saveMediaPersonTagsLocked(ctx, updated)
    }

    private fun saveMediaPersonTagsLocked(ctx: Context, map: Map<String, MediaPersonTag>) {
        val obj = JSONObject()
        for ((k, v) in map) {
            obj.put(
                k,
                JSONObject()
                    .put("face_id", v.faceId)
                    .put("person_name", v.personName)
                    .put("person_role", v.personRole)
                    .put("tagged_at_ms", v.taggedAtMs)
            )
        }
        writeEncryptedText(ctx, mediaFacesFile(ctx), obj.toString())
        cachedMediaPersonTags = map
        bumpDataVersion()
    }

    // --- UNLIMITED PER-PERSON ENCRYPTED SAMPLE STORE (`face_samples/<faceId>/`) ---
    private fun samplesIndexFile(ctx: Context, faceId: String): File =
        File(faceSampleDir(ctx, faceId), "samples_index.json")

    private fun sampleImageUrl(faceId: String, imageFile: String?): String? {
        val safeFace = safeSegment(faceId) ?: return null
        val safeFile = imageFile?.let { safeSegment(it) } ?: return null
        return "/media/face_samples/$safeFace/$safeFile"
    }

    private fun serializeSample(s: FaceSampleRecord): JSONObject {
        val embArr = JSONArray()
        for (v in s.embedding) embArr.put(kotlin.math.round(v.toDouble() * 1_000_000.0) / 1_000_000.0)
        return JSONObject()
            .put("sample_id", s.sampleId)
            .put("image_file", s.imageFile ?: JSONObject.NULL)
            .put("embedding", embArr)
            .put("quality_score", kotlin.math.round(s.qualityScore.toDouble() * 100.0) / 100.0)
            .put("created_at", s.createdAt)
            .put("created_at_ms", s.createdAtMs)
            .put("source", s.source)
            .put("is_user_verified", s.isUserVerified)
            .put("source_event_id", s.sourceEventId ?: JSONObject.NULL)
            .put("source_media_url", s.sourceMediaUrl ?: JSONObject.NULL)
    }

    private fun parseSample(faceId: String, primaryFaceImageFile: String, idx: Int, o: JSONObject): FaceSampleRecord? {
        val embArr = o.optJSONArray("embedding") ?: return null
        if (embArr.length() != 128) return null
        val emb = FloatArray(128) { i -> embArr.optDouble(i, 0.0).toFloat() }
        val sid = o.optString("sample_id", "").ifBlank { "s_${idx}_${UUID.randomUUID().toString().take(8)}" }
        val imgFile = o.optString("image_file", "").takeIf { it.isNotBlank() && it != "null" }
        val resolvedUrl = when {
            imgFile != null -> sampleImageUrl(faceId, imgFile)
            idx == 0 && primaryFaceImageFile.isNotBlank() -> "/media/faces_db/$primaryFaceImageFile"
            else -> null
        }
        val src = o.optString("source", FaceSampleRecord.SOURCE_GALLERY).ifBlank { FaceSampleRecord.SOURCE_GALLERY }
        return FaceSampleRecord(
            sampleId = sid,
            imageFile = imgFile,
            imageUrl = resolvedUrl,
            embedding = emb,
            qualityScore = o.optDouble("quality_score", FaceTransferEngine.DEFAULT_SAMPLE_QUALITY.toDouble()).toFloat(),
            createdAt = o.optString("created_at", ""),
            createdAtMs = o.optLong("created_at_ms", 0L),
            source = src,
            isUserVerified = o.optBoolean("is_user_verified", src == FaceSampleRecord.SOURCE_CORRECTION),
            sourceEventId = o.optString("source_event_id", "").takeIf { it.isNotBlank() && it != "null" },
            sourceMediaUrl = o.optString("source_media_url", "").takeIf { it.isNotBlank() && it != "null" }
        )
    }

    private fun synthesizeLegacySamples(rec: LocalFaceRecord): List<FaceSampleRecord> {
        val allEmbs = rec.allEmbeddings()
        if (allEmbs.isEmpty()) return emptyList()
        val baseTs = rec.updatedAt.takeIf { it > 0L } ?: System.currentTimeMillis()
        return allEmbs.mapIndexed { idx, emb ->
            val q = rec.sampleQualities.getOrElse(idx) { FaceTransferEngine.DEFAULT_SAMPLE_QUALITY }
            val imgUrl = if (idx == 0 && rec.imageFile.isNotBlank()) "/media/faces_db/${rec.imageFile}" else null
            FaceSampleRecord(
                sampleId = "legacy_${rec.id.take(8)}_$idx",
                imageFile = null,
                imageUrl = imgUrl,
                embedding = emb,
                qualityScore = q,
                createdAt = rec.createdAt,
                createdAtMs = (baseTs - (allEmbs.size - idx) * 1000L).coerceAtLeast(0L),
                source = if (idx == 0) FaceSampleRecord.SOURCE_GALLERY else FaceSampleRecord.SOURCE_IMPORTED
            )
        }
    }

    private fun saveSamplesIndexLocked(ctx: Context, faceId: String, samples: List<FaceSampleRecord>) {
        val arr = JSONArray()
        for (s in samples) arr.put(serializeSample(s))
        writeEncryptedText(ctx, samplesIndexFile(ctx, faceId), arr.toString())
        cachedSamplesByFace[faceId] = samples.toList()
        bumpDataVersion()
    }

    /**
     * Lists ALL unlimited samples for a person (lazy-migrates legacy `local_faces.json` embeddings seamlessly).
     */
    fun listFaceSamples(ctx: Context, faceId: String, fallbackRecord: LocalFaceRecord? = null): List<FaceSampleRecord> {
        cachedSamplesByFace[faceId]?.let { return it }
        return synchronized(ioLock) {
            cachedSamplesByFace[faceId]?.let { return@synchronized it }
            val rec = fallbackRecord ?: loadAllFaceRecords(ctx).firstOrNull { it.id == faceId }
            val primaryImg = rec?.imageFile ?: ""
            val idxFile = samplesIndexFile(ctx, faceId)
            val parsed: List<FaceSampleRecord> = if (idxFile.exists() && idxFile.isFile) {
                runCatching {
                    val txt = readDecryptedText(ctx, idxFile) ?: return@runCatching emptyList()
                    val arr = JSONArray(txt)
                    buildList(arr.length()) {
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            parseSample(faceId, primaryImg, i, o)?.let { add(it) }
                        }
                    }
                }.getOrDefault(emptyList())
            } else {
                if (rec != null) synthesizeLegacySamples(rec) else emptyList()
            }
            cachedSamplesByFace[faceId] = parsed
            parsed
        }
    }

    /** Fast unlimited embeddings + qualities loader for FaceAiEngine centroid/matching & SDCF3 export. */
    fun loadFaceEmbeddingsAndQualities(ctx: Context, rec: LocalFaceRecord): Pair<List<FloatArray>, List<Float>> {
        val samples = listFaceSamples(ctx, rec.id, fallbackRecord = rec)
        if (samples.isNotEmpty()) {
            return samples.map { it.embedding } to samples.map { it.qualityScore }
        }
        val embs = rec.allEmbeddings()
        val quals = List(embs.size) { idx ->
            rec.sampleQualities.getOrElse(idx) { FaceTransferEngine.DEFAULT_SAMPLE_QUALITY }
        }
        return embs to quals
    }

    /** Materializes ALL unlimited embeddings/qualities onto a LocalFaceRecord for SDCF3 export / LAN sync. */
    fun materializeFullFaceRecord(ctx: Context, rec: LocalFaceRecord): LocalFaceRecord {
        if (rec.deleted) return rec
        val (embs, quals) = loadFaceEmbeddingsAndQualities(ctx, rec)
        if (embs.isEmpty()) return rec
        val pct = FaceRecognitionMath.computeLearningPercentFromSamples(embs, quals)
        val avgQ = if (quals.isNotEmpty()) quals.average().toFloat() else FaceTransferEngine.DEFAULT_SAMPLE_QUALITY
        return rec.copy(
            embedding = embs.first(),
            extraEmbeddings = if (embs.size > 1) embs.drop(1) else emptyList(),
            sampleQualities = quals,
            totalSampleCount = embs.size,
            cachedLearningPercent = pct,
            cachedAvgQuality = avgQ
        )
    }

    /** Keeps `local_faces.json` lightweight (~8 inline extras max) while storing ALL unlimited samples on disk per person. */
    private fun compactRecordFromSamples(old: LocalFaceRecord, samples: List<FaceSampleRecord>): LocalFaceRecord {
        val embs = samples.map { it.embedding }
        val quals = samples.map { it.qualityScore }
        val pct = FaceRecognitionMath.computeLearningPercentFromSamples(embs, quals)
        val avgQ = if (quals.isNotEmpty()) quals.average().toFloat() else FaceTransferEngine.DEFAULT_SAMPLE_QUALITY
        val inlineCap = 8
        return old.copy(
            embedding = embs.firstOrNull(),
            extraEmbeddings = if (embs.size > 1) embs.drop(1).take(inlineCap) else emptyList(),
            sampleQualities = quals.take(1 + inlineCap),
            totalSampleCount = embs.size,
            cachedLearningPercent = pct,
            cachedAvgQuality = avgQ,
            updatedAt = System.currentTimeMillis()
        )
    }

    /**
     * Syncs an imported/merged full LocalFaceRecord (from SDCF3 or PC sync) into the per-person encrypted sample store,
     * preserving existing sample JPEGs and appending any newly imported embeddings seamlessly.
     */
    fun syncFaceSamplesFromMergedRecord(ctx: Context, rec: LocalFaceRecord): LocalFaceRecord = synchronized(ioLock) {
        if (rec.deleted) return rec
        val existingSamples = listFaceSamples(ctx, rec.id, fallbackRecord = null).toMutableList()
        val incomingEmbs = rec.allEmbeddings()
        if (incomingEmbs.isEmpty()) return rec
        var changed = !samplesIndexFile(ctx, rec.id).exists()
        val nowMs = System.currentTimeMillis()
        val tsStr = rec.createdAt.ifBlank { nowTimestamp() }
        for (i in incomingEmbs.indices) {
            val cand = incomingEmbs[i]
            val q = rec.sampleQualities.getOrElse(i) { FaceTransferEngine.DEFAULT_SAMPLE_QUALITY }
            val isDup = existingSamples.any {
                FaceTransferEngine.cosineSimilarityPure(it.embedding, cand) > FaceTransferEngine.DUPLICATE_COSINE_THRESHOLD
            }
            if (!isDup) {
                val sid = "imp_${UUID.randomUUID().toString().take(10)}"
                val url = if (existingSamples.isEmpty() && rec.imageFile.isNotBlank()) "/media/faces_db/${rec.imageFile}" else null
                existingSamples.add(
                    FaceSampleRecord(
                        sampleId = sid,
                        imageFile = null,
                        imageUrl = url,
                        embedding = cand,
                        qualityScore = q,
                        createdAt = tsStr,
                        createdAtMs = nowMs + i,
                        source = FaceSampleRecord.SOURCE_IMPORTED
                    )
                )
                changed = true
            }
        }
        if (changed && existingSamples.isNotEmpty()) {
            saveSamplesIndexLocked(ctx, rec.id, existingSamples)
        }
        return if (existingSamples.isNotEmpty()) compactRecordFromSamples(rec, existingSamples) else rec
    }

    /**
     * Creates a new person record AND persists their first encrypted sample crop into `face_samples/<faceId>/`.
     */
    fun createPersonWithInitialSample(
        ctx: Context,
        record: LocalFaceRecord,
        faceCropJpeg: ByteArray,
        qualityScore: Float,
        source: String = FaceSampleRecord.SOURCE_GALLERY,
        isUserVerified: Boolean = false,
        sourceEventId: String? = null,
        sourceMediaUrl: String? = null
    ): FaceSampleRecord = synchronized(ioLock) {
        if (record.imageFile.isNotBlank()) {
            writeFaceImageBytes(ctx, record.imageFile, faceCropJpeg)
            invalidateThumb("/media/faces_db/${record.imageFile}")
        }
        val sid = "smp_${UUID.randomUUID().toString().take(12)}"
        val sampleFile = "$sid.jpg"
        val dir = faceSampleDir(ctx, record.id)
        writeEncryptedBytes(ctx, File(dir, sampleFile), faceCropJpeg)
        val firstSample = FaceSampleRecord(
            sampleId = sid,
            imageFile = sampleFile,
            imageUrl = sampleImageUrl(record.id, sampleFile),
            embedding = record.embedding ?: FloatArray(128),
            qualityScore = qualityScore,
            createdAt = record.createdAt.ifBlank { nowTimestamp() },
            createdAtMs = System.currentTimeMillis(),
            source = source,
            isUserVerified = isUserVerified,
            sourceEventId = sourceEventId?.takeIf { it.isNotBlank() },
            sourceMediaUrl = sourceMediaUrl?.substringBefore('?')?.trim()?.takeIf { it.isNotBlank() }
        )
        val samples = listOf(firstSample)
        saveSamplesIndexLocked(ctx, record.id, samples)
        val compacted = compactRecordFromSamples(record, samples)
        val list = loadAllFaceRecords(ctx).toMutableList()
        val idx = list.indexOfFirst { it.id == record.id }
        if (idx >= 0) list[idx] = compacted else list.add(0, compacted)
        saveAllFaceRecords(ctx, list)
        firstSample
    }

    /**
     * Appends an unlimited encrypted face sample (image crop + 128-D embedding + metadata) to a person's profile
     * with near-duplicate filtering (>0.96 cosine) and zero hard sample cap!
     * When [isUserVerified] is true and a near-duplicate sample already exists, promotes that sample to verified
     * and attaches the encrypted crop if missing so Active Correction Learning always takes effect.
     */
    fun appendFaceSampleUnlimited(
        ctx: Context,
        faceId: String,
        newEmb: FloatArray,
        qualityScore: Float = FaceTransferEngine.DEFAULT_SAMPLE_QUALITY,
        faceCropJpeg: ByteArray? = null,
        source: String = FaceSampleRecord.SOURCE_GALLERY,
        duplicateThreshold: Float = FaceTransferEngine.DUPLICATE_COSINE_THRESHOLD,
        isUserVerified: Boolean = false,
        sourceEventId: String? = null,
        sourceMediaUrl: String? = null
    ): AppendEmbeddingOutcome = synchronized(ioLock) {
        val list = loadAllFaceRecords(ctx).toMutableList()
        val idx = list.indexOfFirst { it.id == faceId && !it.deleted }
        if (idx < 0) return AppendEmbeddingOutcome(AppendEmbeddingStatus.NOT_FOUND)
        val old = list[idx]
        val samples = listFaceSamples(ctx, faceId, fallbackRecord = old).toMutableList()
        val normMediaUrl = sourceMediaUrl?.substringBefore('?')?.trim()?.takeIf { it.isNotBlank() }

        // Duplicate angle guard (> 0.96 cosine against any existing sample for this person)
        val dupIdx = samples.indexOfFirst { FaceTransferEngine.cosineSimilarityPure(it.embedding, newEmb) > duplicateThreshold }
        if (dupIdx >= 0) {
            if (isUserVerified) {
                val existing = samples[dupIdx]
                var imgFile = existing.imageFile
                var imgUrl = existing.imageUrl
                if (imgFile.isNullOrBlank() && faceCropJpeg != null && faceCropJpeg.isNotEmpty()) {
                    imgFile = "${existing.sampleId}.jpg"
                    writeEncryptedBytes(ctx, File(faceSampleDir(ctx, faceId), imgFile), faceCropJpeg)
                    imgUrl = sampleImageUrl(faceId, imgFile)
                }
                samples[dupIdx] = existing.copy(
                    imageFile = imgFile,
                    imageUrl = imgUrl,
                    qualityScore = maxOf(existing.qualityScore, qualityScore),
                    source = FaceSampleRecord.SOURCE_CORRECTION,
                    isUserVerified = true,
                    sourceEventId = sourceEventId?.takeIf { it.isNotBlank() } ?: existing.sourceEventId,
                    sourceMediaUrl = normMediaUrl ?: existing.sourceMediaUrl
                )
                saveSamplesIndexLocked(ctx, faceId, samples)
                val updatedRec = compactRecordFromSamples(list[idx], samples)
                list[idx] = updatedRec
                saveAllFaceRecords(ctx, list)
                return AppendEmbeddingOutcome(
                    status = AppendEmbeddingStatus.REPLACED_WEAKER,
                    totalSamples = updatedRec.effectiveSampleCount(),
                    learningPercent = updatedRec.cachedLearningPercent.coerceIn(0, 100),
                    sampleId = existing.sampleId
                )
            }
            val pct = FaceRecognitionMath.computeLearningPercentFromSamples(
                samples.map { it.embedding },
                samples.map { it.qualityScore }
            )
            return AppendEmbeddingOutcome(
                status = AppendEmbeddingStatus.DUPLICATE_SKIPPED,
                totalSamples = samples.size,
                learningPercent = pct
            )
        }

        val sid = "smp_${UUID.randomUUID().toString().take(12)}"
        var savedFile: String? = null
        if (faceCropJpeg != null && faceCropJpeg.isNotEmpty()) {
            savedFile = "$sid.jpg"
            writeEncryptedBytes(ctx, File(faceSampleDir(ctx, faceId), savedFile), faceCropJpeg)
            // If person had no primary avatar yet, promote this crop!
            if (old.imageFile.isBlank()) {
                val primaryName = "face_${faceId.take(8)}.jpg"
                writeFaceImageBytes(ctx, primaryName, faceCropJpeg)
                list[idx] = old.copy(imageFile = primaryName)
            }
        }
        val newSample = FaceSampleRecord(
            sampleId = sid,
            imageFile = savedFile,
            imageUrl = if (savedFile != null) sampleImageUrl(faceId, savedFile) else null,
            embedding = newEmb,
            qualityScore = qualityScore,
            createdAt = nowTimestamp(),
            createdAtMs = System.currentTimeMillis(),
            source = source,
            isUserVerified = isUserVerified,
            sourceEventId = sourceEventId?.takeIf { it.isNotBlank() },
            sourceMediaUrl = normMediaUrl
        )
        samples.add(newSample)
        saveSamplesIndexLocked(ctx, faceId, samples)
        val updatedRec = compactRecordFromSamples(list[idx], samples)
        list[idx] = updatedRec
        saveAllFaceRecords(ctx, list)
        AppendEmbeddingOutcome(
            status = AppendEmbeddingStatus.ADDED,
            totalSamples = updatedRec.effectiveSampleCount(),
            learningPercent = updatedRec.cachedLearningPercent.coerceIn(0, 100),
            sampleId = sid
        )
    }

    /**
     * Deletes a single learning sample from a person's profile, cleans up its encrypted JPEG, promotes a new
     * primary avatar if needed, and immediately recalculates Learning % & sample count!
     */
    fun deleteFaceSample(
        ctx: Context,
        faceId: String,
        sampleId: String
    ): Triple<Boolean, String, LocalFaceRecord?> = synchronized(ioLock) {
        val list = loadAllFaceRecords(ctx).toMutableList()
        val idx = list.indexOfFirst { it.id == faceId && !it.deleted }
        if (idx < 0) return Triple(false, "تعذر العثور على الملف الشخصي", null)
        val old = list[idx]
        val samples = listFaceSamples(ctx, faceId, fallbackRecord = old).toMutableList()
        if (samples.size <= 1) {
            return Triple(false, "لا يمكن حذف آخر عينة متبقية — احذف الملف الشخصي بالكامل إن أردت", old)
        }
        val targetIdx = samples.indexOfFirst { it.sampleId == sampleId }
        if (targetIdx < 0) return Triple(false, "تعذر العثور على العينة المحددة", old)
        val removed = samples.removeAt(targetIdx)

        // Delete encrypted sample JPEG if present on disk
        removed.imageFile?.let { fname ->
            sampleImageUrl(faceId, fname)?.let { invalidateThumb(it) }
            runCatching { File(faceSampleDir(ctx, faceId), fname).delete() }
        }

        // If the primary (index 0) sample was deleted and another sample has a stored JPEG, promote it as profile avatar!
        var baseRec = old
        if (targetIdx == 0) {
            val replacement = samples.firstOrNull { !it.imageFile.isNullOrBlank() }
            if (replacement != null && !replacement.imageFile.isNullOrBlank()) {
                val repFile = File(faceSampleDir(ctx, faceId), replacement.imageFile)
                val repBytes = readDecryptedBytes(ctx, repFile)
                if (repBytes != null && repBytes.isNotEmpty()) {
                    val primaryName = old.imageFile.ifBlank { "face_${faceId.take(8)}.jpg" }
                    writeFaceImageBytes(ctx, primaryName, repBytes)
                    invalidateThumb("/media/faces_db/$primaryName")
                    baseRec = old.copy(imageFile = primaryName)
                }
            }
        }

        saveSamplesIndexLocked(ctx, faceId, samples)
        val updated = compactRecordFromSamples(baseRec, samples)
        list[idx] = updated
        saveAllFaceRecords(ctx, list)
        Triple(true, "تم استبعاد العينة وتحديث دقة التعرف (${updated.cachedLearningPercent}%)", updated)
    }

    // --- SMART LEARNING SUGGESTIONS STORE (`face_suggestions/`) ---
    fun listLearningSuggestions(ctx: Context, faceId: String? = null): List<FaceLearningSuggestion> {
        val all = cachedSuggestions ?: synchronized(ioLock) {
            cachedSuggestions ?: run {
                val f = suggestionsIndexFile(ctx)
                val parsed = if (f.exists() && f.isFile) {
                    runCatching {
                        val txt = readDecryptedText(ctx, f) ?: return@runCatching emptyList()
                        val arr = JSONArray(txt)
                        buildList(arr.length()) {
                            for (i in 0 until arr.length()) {
                                val o = arr.optJSONObject(i) ?: continue
                                val embArr = o.optJSONArray("embedding") ?: continue
                                if (embArr.length() != 128) continue
                                val emb = FloatArray(128) { k -> embArr.optDouble(k, 0.0).toFloat() }
                                val id = o.optString("id", "").ifBlank { continue }
                                val fid = o.optString("face_id", "").ifBlank { continue }
                                val imgFile = o.optString("image_file", "").ifBlank { continue }
                                add(
                                    FaceLearningSuggestion(
                                        id = id,
                                        faceId = fid,
                                        personName = stripEmojis(o.optString("person_name", "")),
                                        personRole = stripEmojis(o.optString("person_role", "عائلة")).ifBlank { "عائلة" },
                                        imageFile = imgFile,
                                        imageUrl = "/media/face_suggestions/$imgFile",
                                        embedding = emb,
                                        qualityScore = o.optDouble("quality_score", 55.0).toFloat(),
                                        matchScore = o.optDouble("match_score", 0.5).toFloat(),
                                        eventId = o.optString("event_id", "").takeIf { it.isNotBlank() && it != "null" },
                                        createdAt = o.optString("created_at", ""),
                                        createdAtMs = o.optLong("created_at_ms", 0L)
                                    )
                                )
                            }
                        }
                    }.getOrDefault(emptyList())
                } else emptyList()
                cachedSuggestions = parsed
                parsed
            }
        }
        return if (faceId.isNullOrBlank()) all else all.filter { it.faceId == faceId }
    }

    fun getPendingSuggestionsCountByFace(ctx: Context): Map<String, Int> {
        val all = listLearningSuggestions(ctx)
        if (all.isEmpty()) return emptyMap()
        val counts = HashMap<String, Int>()
        for (s in all) counts[s.faceId] = (counts[s.faceId] ?: 0) + 1
        return counts
    }

    private fun saveSuggestionsLocked(ctx: Context, list: List<FaceLearningSuggestion>) {
        val arr = JSONArray()
        for (s in list) {
            val embArr = JSONArray()
            for (v in s.embedding) embArr.put(kotlin.math.round(v.toDouble() * 1_000_000.0) / 1_000_000.0)
            arr.put(
                JSONObject()
                    .put("id", s.id)
                    .put("face_id", s.faceId)
                    .put("person_name", s.personName)
                    .put("person_role", s.personRole)
                    .put("image_file", s.imageFile)
                    .put("embedding", embArr)
                    .put("quality_score", kotlin.math.round(s.qualityScore.toDouble() * 100.0) / 100.0)
                    .put("match_score", kotlin.math.round(s.matchScore.toDouble() * 1000.0) / 1000.0)
                    .put("event_id", s.eventId ?: JSONObject.NULL)
                    .put("created_at", s.createdAt)
                    .put("created_at_ms", s.createdAtMs)
            )
        }
        writeEncryptedText(ctx, suggestionsIndexFile(ctx), arr.toString())
        cachedSuggestions = list.toList()
        bumpDataVersion()
    }

    fun addLearningSuggestion(
        ctx: Context,
        faceId: String,
        personName: String,
        personRole: String,
        embedding: FloatArray,
        qualityScore: Float,
        matchScore: Float,
        faceCropJpeg: ByteArray,
        eventId: String? = null
    ): FaceLearningSuggestion? = synchronized(ioLock) {
        if (faceId.isBlank() || embedding.size != 128 || faceCropJpeg.isEmpty()) return null
        val cur = listLearningSuggestions(ctx).toMutableList()
        val forFace = cur.filter { it.faceId == faceId }
        // Avoid queueing near-identical pending suggestions for the same person
        if (forFace.any { FaceTransferEngine.cosineSimilarityPure(it.embedding, embedding) > SmartAdaptiveLearningPolicy.SUGGESTION_DUP_COSINE }) {
            return null
        }
        val sid = "sug_${UUID.randomUUID().toString().take(12)}"
        val imgFile = "$sid.jpg"
        writeEncryptedBytes(ctx, File(faceSuggestionsDir(ctx), imgFile), faceCropJpeg)
        val item = FaceLearningSuggestion(
            id = sid,
            faceId = faceId,
            personName = stripEmojis(personName).trim(),
            personRole = stripEmojis(personRole).trim().ifBlank { "عائلة" },
            imageFile = imgFile,
            imageUrl = "/media/face_suggestions/$imgFile",
            embedding = embedding,
            qualityScore = qualityScore,
            matchScore = matchScore,
            eventId = eventId?.takeIf { it.isNotBlank() },
            createdAt = nowTimestamp(),
            createdAtMs = System.currentTimeMillis()
        )
        cur.add(0, item)
        // Enforce bounded per-face suggestion queue (keep newest 10 per person)
        val sameFaceItems = cur.filter { it.faceId == faceId }
        if (sameFaceItems.size > SmartAdaptiveLearningPolicy.MAX_PENDING_SUGGESTIONS_PER_FACE) {
            val toDrop = sameFaceItems.drop(SmartAdaptiveLearningPolicy.MAX_PENDING_SUGGESTIONS_PER_FACE)
            for (d in toDrop) {
                cur.removeAll { it.id == d.id }
                invalidateThumb(d.imageUrl)
                runCatching { File(faceSuggestionsDir(ctx), d.imageFile).delete() }
            }
        }
        saveSuggestionsLocked(ctx, cur.take(120))
        item
    }

    fun attachEventIdToSuggestion(ctx: Context, suggestionId: String, eventId: String) = synchronized(ioLock) {
        if (suggestionId.isBlank() || eventId.isBlank()) return@synchronized
        val cur = listLearningSuggestions(ctx)
        var changed = false
        val updated = cur.map { s ->
            if (s.id == suggestionId) {
                changed = true
                s.copy(eventId = eventId)
            } else s
        }
        if (changed) saveSuggestionsLocked(ctx, updated)
    }

    fun dismissLearningSuggestion(ctx: Context, suggestionId: String): Boolean = synchronized(ioLock) {
        val cur = listLearningSuggestions(ctx).toMutableList()
        val target = cur.firstOrNull { it.id == suggestionId } ?: return false
        cur.removeAll { it.id == suggestionId }
        invalidateThumb(target.imageUrl)
        runCatching { File(faceSuggestionsDir(ctx), target.imageFile).delete() }
        saveSuggestionsLocked(ctx, cur)
        clearSuggestionFromEvents(ctx, suggestionId)
        true
    }

    fun approveLearningSuggestion(ctx: Context, suggestionId: String): Pair<Boolean, String> = synchronized(ioLock) {
        val cur = listLearningSuggestions(ctx).toMutableList()
        val target = cur.firstOrNull { it.id == suggestionId }
            ?: return false to "تعذر العثور على هذا الاقتراح"
        val cropBytes = readDecryptedBytes(ctx, File(faceSuggestionsDir(ctx), target.imageFile))
        val outcome = appendFaceSampleUnlimited(
            ctx = ctx,
            faceId = target.faceId,
            newEmb = target.embedding,
            qualityScore = target.qualityScore,
            faceCropJpeg = cropBytes,
            source = FaceSampleRecord.SOURCE_SUGGESTION
        )
        // Remove suggestion cleanly regardless of duplicate vs added
        cur.removeAll { it.id == suggestionId }
        invalidateThumb(target.imageUrl)
        runCatching { File(faceSuggestionsDir(ctx), target.imageFile).delete() }
        saveSuggestionsLocked(ctx, cur)
        clearSuggestionFromEvents(ctx, suggestionId)

        when (outcome.status) {
            AppendEmbeddingStatus.ADDED, AppendEmbeddingStatus.REPLACED_WEAKER ->
                true to "تمت إضافة اللقطة لملف ${target.personName} (${outcome.totalSamples} عينة • تعلم ${outcome.learningPercent}%)"
            AppendEmbeddingStatus.DUPLICATE_SKIPPED ->
                true to "زاوية مشابهة محفوظة مسبقاً — تم إغلاق الاقتراح"
            else ->
                false to "تعذر إضافة العينة — ربما تم حذف الملف الشخصي"
        }
    }

    fun clearSuggestionsForFace(ctx: Context, faceId: String) = synchronized(ioLock) {
        val cur = listLearningSuggestions(ctx)
        val removed = cur.filter { it.faceId == faceId }
        if (removed.isEmpty()) return@synchronized
        val remaining = cur.filterNot { it.faceId == faceId }
        for (s in removed) {
            invalidateThumb(s.imageUrl)
            runCatching { File(faceSuggestionsDir(ctx), s.imageFile).delete() }
            clearSuggestionFromEvents(ctx, s.id)
        }
        saveSuggestionsLocked(ctx, remaining)
    }

    enum class AppendEmbeddingStatus {
        ADDED,
        REPLACED_WEAKER,
        DUPLICATE_SKIPPED,
        CAPACITY_REACHED,
        NOT_FOUND
    }

    data class AppendEmbeddingOutcome(
        val status: AppendEmbeddingStatus,
        val totalSamples: Int = 0,
        val learningPercent: Int = 0,
        val sampleId: String? = null
    )

    fun updateFaceMetadata(ctx: Context, id: String, newName: String, newRole: String): Boolean = synchronized(ioLock) {
        val cleanName = stripEmojis(newName).trim()
        if (cleanName.isBlank()) return false
        val cleanRole = stripEmojis(newRole).trim().ifBlank { "عائلة" }
        val list = loadAllFaceRecords(ctx).toMutableList()
        val idx = list.indexOfFirst { it.id == id && !it.deleted }
        if (idx < 0) return false
        list[idx] = list[idx].copy(
            name = cleanName,
            role = cleanRole,
            updatedAt = System.currentTimeMillis()
        )
        saveAllFaceRecords(ctx, list)
        true
    }

    /**
     * Replaces a person's profile avatar with a freshly encrypted versioned JPEG without altering any
     * recognition embeddings or training samples. Updating `imageFile` + `updatedAt` guarantees instant
     * cache-free UI refresh across Faces, Person Profile, Events, Recordings, and Cloud Face Sync!
     */
    fun updateFaceAvatar(ctx: Context, id: String, avatarJpegBytes: ByteArray): Pair<Boolean, String> {
        if (avatarJpegBytes.size !in 200..900_000) {
            return false to "حجم الصورة المختارة غير صالح"
        }
        val appCtx = ctx.applicationContext
        val nowMs = System.currentTimeMillis()
        val safePrefix = id.replace(Regex("[^A-Za-z0-9_-]"), "").take(12).ifBlank { "person" }
        val newFileName = "avatar_${safePrefix}_${nowMs}.jpg"
        var oldFileToDelete: String? = null
        val saved = synchronized(ioLock) {
            val list = loadAllFaceRecords(appCtx).toMutableList()
            val idx = list.indexOfFirst { it.id == id && !it.deleted }
            if (idx < 0) return@synchronized false
            val existing = list[idx]
            val prevFile = existing.imageFile.trim()
            writeFaceImageBytes(appCtx, newFileName, avatarJpegBytes)
            list[idx] = existing.copy(
                imageFile = newFileName,
                updatedAt = nowMs
            )
            saveAllFaceRecords(appCtx, list)
            if (prevFile.isNotBlank() && prevFile != newFileName && list.none { !it.deleted && it.imageFile == prevFile }) {
                oldFileToDelete = prevFile
            }
            true
        }
        if (!saved) {
            runCatching { File(facesDir(appCtx), newFileName).delete() }
            return false to "تعذر العثور على ملف الشخص لتحديث صورته"
        }
        oldFileToDelete?.let { oldFile ->
            invalidateThumb("/media/faces_db/$oldFile", appCtx)
            runCatching { File(facesDir(appCtx), oldFile).delete() }
        }
        return true to "/media/faces_db/$newFileName"
    }

    /**
     * Appends a new angle/lighting embedding (up to 30 total samples) with automatic near-duplicate rejection
     * (`cosine > 0.96`) and quality-score tracking.
     */
    fun appendFaceEmbeddingDetailed(
        ctx: Context,
        id: String,
        newEmb: FloatArray,
        qualityScore: Float = FaceTransferEngine.DEFAULT_SAMPLE_QUALITY,
        maxTotal: Int = FaceTransferEngine.MAX_FACE_SAMPLES,
        duplicateThreshold: Float = FaceTransferEngine.DUPLICATE_COSINE_THRESHOLD,
        faceCropJpeg: ByteArray? = null,
        source: String = FaceSampleRecord.SOURCE_GALLERY
    ): AppendEmbeddingOutcome {
        // Delegate to unlimited encrypted per-person sample store when maxTotal is uncapped
        if (maxTotal >= 1000) {
            return appendFaceSampleUnlimited(
                ctx = ctx,
                faceId = id,
                newEmb = newEmb,
                qualityScore = qualityScore,
                faceCropJpeg = faceCropJpeg,
                source = source,
                duplicateThreshold = duplicateThreshold
            )
        }
        return appendFaceSampleUnlimited(
            ctx = ctx,
            faceId = id,
            newEmb = newEmb,
            qualityScore = qualityScore,
            faceCropJpeg = faceCropJpeg,
            source = source,
            duplicateThreshold = duplicateThreshold
        )
    }

    fun appendFaceEmbedding(ctx: Context, id: String, newEmb: FloatArray, maxExtra: Int = FaceTransferEngine.MAX_EXTRA_EMBEDDINGS): Boolean {
        val out = appendFaceSampleUnlimited(ctx, id, newEmb)
        return out.status == AppendEmbeddingStatus.ADDED || out.status == AppendEmbeddingStatus.REPLACED_WEAKER
    }

    fun upsertFaceRecord(ctx: Context, record: LocalFaceRecord, jpegBytes: ByteArray? = null) = synchronized(ioLock) {
        if (jpegBytes != null && record.imageFile.isNotBlank()) {
            writeFaceImageBytes(ctx, record.imageFile, jpegBytes)
        }
        val list = loadAllFaceRecords(ctx).toMutableList()
        val idx = list.indexOfFirst { it.id == record.id }
        if (idx >= 0) list[idx] = record else list.add(0, record)
        saveAllFaceRecords(ctx, list)
    }

    fun markFaceDeleted(ctx: Context, id: String): Boolean = synchronized(ioLock) {
        val list = loadAllFaceRecords(ctx).toMutableList()
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) return false
        val old = list[idx]
        list[idx] = old.copy(deleted = true, updatedAt = System.currentTimeMillis())
        if (old.imageFile.isNotBlank()) {
            invalidateThumb("/media/faces_db/${old.imageFile}")
            runCatching { File(facesDir(ctx), old.imageFile).delete() }
        }
        // Clean up per-person encrypted sample directory & any pending learning suggestions
        cachedSamplesByFace.remove(id)
        val sDir = safeSegment(id)?.let { File(faceSamplesRootDir(ctx), it) }
        if (sDir != null && sDir.exists()) {
            sDir.listFiles()?.forEach { f ->
                sampleImageUrl(id, f.name)?.let { invalidateThumb(it) }
                runCatching { f.delete() }
            }
            runCatching { sDir.delete() }
        }
        clearSuggestionsForFace(ctx, id)
        clearContrastiveNegativesForFaceLocked(ctx, id)
        saveAllFaceRecords(ctx, list)
        true
    }

    // --- ENCRYPTED CONTRASTIVE NEGATIVES STORE (ACTIVE CORRECTION LEARNING) ---
    fun loadContrastiveNegatives(ctx: Context): List<FaceContrastiveNegative> {
        cachedNegatives?.let { return it }
        return synchronized(ioLock) {
            cachedNegatives?.let { return@synchronized it }
            val f = faceNegativesFile(ctx)
            val parsed = if (f.exists() && f.isFile) {
                runCatching {
                    val txt = readDecryptedText(ctx, f) ?: return@runCatching emptyList()
                    val arr = JSONArray(txt)
                    buildList(arr.length()) {
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            val wrongId = o.optString("wrong_face_id", "").trim()
                            val correctId = o.optString("correct_face_id", "").trim()
                            val embArr = o.optJSONArray("embedding") ?: continue
                            if (wrongId.isBlank() || correctId.isBlank() || embArr.length() != 128) continue
                            val emb = FloatArray(128) { k -> embArr.optDouble(k, 0.0).toFloat() }
                            add(FaceContrastiveNegative(wrongId, correctId, emb, o.optLong("created_at_ms", 0L)))
                        }
                    }
                }.getOrDefault(emptyList())
            } else emptyList()
            cachedNegatives = parsed
            parsed
        }
    }

    fun getContrastiveNegativesByWrongFace(ctx: Context): Map<String, List<FloatArray>> {
        val all = loadContrastiveNegatives(ctx)
        if (all.isEmpty()) return emptyMap()
        val map = HashMap<String, MutableList<FloatArray>>()
        for (n in all) {
            map.getOrPut(n.wrongFaceId) { mutableListOf() }.add(n.embedding)
        }
        return map
    }

    private fun saveContrastiveNegativesLocked(ctx: Context, list: List<FaceContrastiveNegative>) {
        val arr = JSONArray()
        for (n in list) {
            val embArr = JSONArray()
            for (v in n.embedding) embArr.put(kotlin.math.round(v.toDouble() * 1_000_000.0) / 1_000_000.0)
            arr.put(
                JSONObject()
                    .put("wrong_face_id", n.wrongFaceId)
                    .put("correct_face_id", n.correctFaceId)
                    .put("embedding", embArr)
                    .put("created_at_ms", n.createdAtMs)
            )
        }
        writeEncryptedText(ctx, faceNegativesFile(ctx), arr.toString())
        cachedNegatives = list.toList()
    }

    private fun recordContrastiveNegativeLocked(
        ctx: Context,
        wrongFaceId: String,
        correctFaceId: String,
        embedding: FloatArray
    ) {
        if (wrongFaceId.isBlank() || correctFaceId.isBlank() || wrongFaceId == correctFaceId || embedding.size != 128) return
        val cur = loadContrastiveNegatives(ctx).toMutableList()
        // If user previously rejected this angle for correctFaceId by mistake, remove that reversed negative!
        cur.removeAll {
            it.wrongFaceId == correctFaceId &&
                FaceTransferEngine.cosineSimilarityPure(it.embedding, embedding) >= 0.88f
        }
        // Avoid storing duplicate negative vectors for the same wrong person
        val dup = cur.any {
            it.wrongFaceId == wrongFaceId &&
                FaceTransferEngine.cosineSimilarityPure(it.embedding, embedding) >= 0.94f
        }
        if (!dup) {
            cur.add(0, FaceContrastiveNegative(wrongFaceId, correctFaceId, embedding, System.currentTimeMillis()))
        }
        // Keep bounded ring buffer (at most 60 negatives per wrong face, 600 global)
        val perFaceCount = HashMap<String, Int>()
        val trimmed = cur.filter { n ->
            val c = (perFaceCount[n.wrongFaceId] ?: 0) + 1
            perFaceCount[n.wrongFaceId] = c
            c <= 60
        }.take(600)
        saveContrastiveNegativesLocked(ctx, trimmed)
    }

    private fun clearContrastiveNegativesForFaceLocked(ctx: Context, faceId: String) {
        val cur = loadContrastiveNegatives(ctx)
        val filtered = cur.filterNot { it.wrongFaceId == faceId || it.correctFaceId == faceId }
        if (filtered.size != cur.size) {
            saveContrastiveNegativesLocked(ctx, filtered)
        }
    }

    /**
     * Atomic Active Face Attribution Correction:
     * 1. Unlearns misattributed auto/suggested samples from [wrongFaceId] & recalculates its Centroid + Learning %.
     * 2. Dismisses stale learning suggestions on [wrongFaceId] and records a contrastive negative embedding.
     * 3. Adds (or upgrades) a high-priority `isUserVerified = true` sample on [targetFaceId] (or creates a new person
     *    profile when [createNewName] is provided) so future recognition strongly favors the verified identity.
     * 4. Atomically updates linked Events (`local_events.json`) and Recording media tags (`local_media_faces.json`)
     *    so EventsPage, RecordingsPage badges, and PersonVisitStats reflect the correction immediately!
     */
    fun correctFaceAttribution(
        ctx: Context,
        eventId: String? = null,
        snapshotUrl: String? = null,
        videoUrl: String? = null,
        wrongFaceId: String? = null,
        targetFaceId: String? = null,
        createNewName: String? = null,
        createNewRole: String = "عائلة",
        extractedEmbedding: FloatArray? = null,
        qualityScore: Float = FaceTransferEngine.DEFAULT_SAMPLE_QUALITY,
        faceCropJpeg: ByteArray? = null
    ): FaceAttributionCorrectionResult = synchronized(ioLock) {
        val normSnap = snapshotUrl?.substringBefore('?')?.trim()?.takeIf { it.isNotBlank() }
        val normVid = videoUrl?.substringBefore('?')?.trim()?.takeIf { it.isNotBlank() }
        val mediaUrls = buildSet {
            normSnap?.let { add(it) }
            normVid?.let { add(it) }
        }
        val cleanNewName = createNewName?.let { stripEmojis(it).trim() }?.takeIf { it.isNotBlank() }
        val cleanNewRole = stripEmojis(createNewRole).trim().ifBlank { "عائلة" }
        val primaryMediaUrl = normSnap ?: normVid

        // 1) Resolve or create the correct target Person Profile
        var resolvedTargetFace: LocalFaceRecord?
        var createdNew = false
        var verifiedAdded = false

        if (cleanNewName != null) {
            if (extractedEmbedding == null || extractedEmbedding.size != 128 || faceCropJpeg == null || faceCropJpeg.isEmpty()) {
                return@synchronized FaceAttributionCorrectionResult(
                    ok = false,
                    message = "لم يُرصد وجه واضح في اللقطة لإنشاء ملف شخصي جديد — اختر شخصاً مسجلاً أو جرّب لقطة أوضح"
                )
            }
            val newId = UUID.randomUUID().toString()
            val imgFile = "face_${newId.take(8)}.jpg"
            val newRec = LocalFaceRecord(
                id = newId,
                name = cleanNewName,
                role = cleanNewRole,
                createdAt = nowTimestamp(),
                updatedAt = System.currentTimeMillis(),
                deleted = false,
                imageFile = imgFile,
                embedding = extractedEmbedding,
                extraEmbeddings = emptyList(),
                sampleQualities = listOf(qualityScore)
            )
            createPersonWithInitialSample(
                ctx = ctx,
                record = newRec,
                faceCropJpeg = faceCropJpeg,
                qualityScore = qualityScore,
                source = FaceSampleRecord.SOURCE_CORRECTION,
                isUserVerified = true,
                sourceEventId = eventId,
                sourceMediaUrl = primaryMediaUrl
            )
            resolvedTargetFace = loadAllFaceRecords(ctx).firstOrNull { it.id == newId && !it.deleted } ?: newRec
            createdNew = true
            verifiedAdded = true
        } else {
            val wantedId = targetFaceId?.trim()?.takeIf { it.isNotBlank() }
                ?: return@synchronized FaceAttributionCorrectionResult(ok = false, message = "يرجى اختيار الشخص الصحيح")
            resolvedTargetFace = loadAllFaceRecords(ctx).firstOrNull { it.id == wantedId && !it.deleted }
                ?: return@synchronized FaceAttributionCorrectionResult(ok = false, message = "تعذر العثور على الملف الشخصي المختار")
        }

        val correctId = resolvedTargetFace.id
        val effectiveWrongId = wrongFaceId?.trim()?.takeIf { it.isNotBlank() && it != correctId }

        // 2) Unlearn misattributed samples & stale suggestions from wrongFaceId + record contrastive negative
        var unlearnedCount = 0
        var dismissedSugCount = 0
        if (effectiveWrongId != null) {
            val allFaces = loadAllFaceRecords(ctx).toMutableList()
            val wIdx = allFaces.indexOfFirst { it.id == effectiveWrongId && !it.deleted }
            if (wIdx >= 0) {
                val wrongRec = allFaces[wIdx]
                val wrongSamples = listFaceSamples(ctx, effectiveWrongId, fallbackRecord = wrongRec).toMutableList()
                if (wrongSamples.size > 1) {
                    val kept = mutableListOf<FaceSampleRecord>()
                    val removed = mutableListOf<FaceSampleRecord>()
                    for (s in wrongSamples) {
                        val shouldDrop = ActiveCorrectionPolicy.shouldUnlearnSampleFromWrongPerson(
                            sample = s,
                            eventId = eventId,
                            mediaUrls = mediaUrls,
                            extractedEmbedding = extractedEmbedding
                        )
                        // Always preserve at least 1 base sample so the wrong person's profile stays valid
                        if (shouldDrop && (kept.size + (wrongSamples.size - kept.size - removed.size - 1)) >= 1) {
                            removed.add(s)
                        } else {
                            kept.add(s)
                        }
                    }
                    if (removed.isNotEmpty() && kept.isNotEmpty()) {
                        unlearnedCount = removed.size
                        for (rem in removed) {
                            rem.imageFile?.let { fname ->
                                sampleImageUrl(effectiveWrongId, fname)?.let { invalidateThumb(it) }
                                runCatching { File(faceSampleDir(ctx, effectiveWrongId), fname).delete() }
                            }
                        }
                        saveSamplesIndexLocked(ctx, effectiveWrongId, kept)
                        allFaces[wIdx] = compactRecordFromSamples(wrongRec, kept)
                        saveAllFaceRecords(ctx, allFaces)
                    }
                }
            }

            // Dismiss any pending learning suggestions attached to the misattributed event/face
            val allSugs = listLearningSuggestions(ctx).toMutableList()
            val toDrop = allSugs.filter { sug ->
                sug.faceId == effectiveWrongId && (
                    (!eventId.isNullOrBlank() && sug.eventId == eventId) ||
                        (extractedEmbedding != null && extractedEmbedding.size == 128 &&
                            FaceTransferEngine.cosineSimilarityPure(sug.embedding, extractedEmbedding) >= ActiveCorrectionPolicy.DISMISS_SUGGESTION_COSINE)
                    )
            }
            if (toDrop.isNotEmpty()) {
                dismissedSugCount = toDrop.size
                for (d in toDrop) {
                    allSugs.removeAll { it.id == d.id }
                    invalidateThumb(d.imageUrl)
                    runCatching { File(faceSuggestionsDir(ctx), d.imageFile).delete() }
                    clearSuggestionFromEvents(ctx, d.id)
                }
                saveSuggestionsLocked(ctx, allSugs)
            }

            // Record contrastive negative embedding so FaceAiEngine actively separates wrongFaceId vs correctId
            if (extractedEmbedding != null && extractedEmbedding.size == 128) {
                recordContrastiveNegativeLocked(ctx, effectiveWrongId, correctId, extractedEmbedding)
            }
        }

        // 3) Add (or upgrade) high-priority user-verified sample on correctId (if not just created)
        if (!createdNew && extractedEmbedding != null && extractedEmbedding.size == 128) {
            val appendRes = appendFaceSampleUnlimited(
                ctx = ctx,
                faceId = correctId,
                newEmb = extractedEmbedding,
                qualityScore = qualityScore,
                faceCropJpeg = faceCropJpeg,
                source = FaceSampleRecord.SOURCE_CORRECTION,
                isUserVerified = true,
                sourceEventId = eventId,
                sourceMediaUrl = primaryMediaUrl
            )
            verifiedAdded = appendRes.status == AppendEmbeddingStatus.ADDED ||
                appendRes.status == AppendEmbeddingStatus.REPLACED_WEAKER
        }

        // Refresh resolved target face after sample update
        resolvedTargetFace = loadAllFaceRecords(ctx).firstOrNull { it.id == correctId && !it.deleted } ?: resolvedTargetFace

        // 4) Atomically update linked events & media-to-person tags (instantly updates EventsPage, RecordingsPage, & PersonVisitStats!)
        val currentEvents = getEvents(ctx)
        val (updatedEvents, updatedEvCount) = ActiveCorrectionPolicy.reattributeEventsPure(
            events = currentEvents,
            eventId = eventId,
            mediaUrls = mediaUrls,
            targetFaceId = resolvedTargetFace.id,
            targetName = resolvedTargetFace.name,
            targetRole = resolvedTargetFace.role
        )
        if (updatedEvCount > 0) {
            saveEventsLocked(ctx, updatedEvents)
        }

        // Tag both snapshotUrl and videoUrl (plus any media URLs on matched events!) so RecordingsPage badges update immediately
        val allUrlsToTag = LinkedHashSet<String>(mediaUrls)
        if (!eventId.isNullOrBlank()) {
            updatedEvents.firstOrNull { it.id == eventId }?.let { ev ->
                ev.snapshotUrl?.substringBefore('?')?.trim()?.takeIf { it.isNotBlank() }?.let { allUrlsToTag.add(it) }
                ev.videoUrl?.substringBefore('?')?.trim()?.takeIf { it.isNotBlank() }?.let { allUrlsToTag.add(it) }
            }
        }
        for (u in allUrlsToTag) {
            tagMediaWithPerson(ctx, u, resolvedTargetFace.id, resolvedTargetFace.name, resolvedTargetFace.role)
        }

        val totalSamples = resolvedTargetFace.effectiveSampleCount()
        val learningPct = if (resolvedTargetFace.cachedLearningPercent >= 0) {
            resolvedTargetFace.cachedLearningPercent.coerceIn(0, 100)
        } else {
            FaceRecognitionMath.computeRecordLearningPercent(resolvedTargetFace)
        }

        val summary = buildString {
            if (createdNew) {
                append("تم إنشاء ملف «${resolvedTargetFace.name}» وتصحيح النسبة بنجاح")
            } else {
                append("تم تصحيح الشخص إلى «${resolvedTargetFace.name}»")
            }
            if (verifiedAdded) {
                append(" • تعلّم مؤكد ($totalSamples عينة • $learningPct%)")
            }
            if (unlearnedCount > 0) {
                append(" • تنظيف $unlearnedCount عينة خاطئة")
            }
        }

        FaceAttributionCorrectionResult(
            ok = true,
            message = summary,
            targetFaceId = resolvedTargetFace.id,
            targetFaceName = resolvedTargetFace.name,
            targetFaceRole = resolvedTargetFace.role,
            createdNewPerson = createdNew,
            unlearnedWrongSamples = unlearnedCount,
            dismissedWrongSuggestions = dismissedSugCount,
            updatedEventCount = updatedEvCount,
            verifiedSampleAdded = verifiedAdded,
            newSampleCount = totalSamples,
            newLearningPercent = learningPct
        )
    }
}
