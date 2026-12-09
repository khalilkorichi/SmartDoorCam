package com.example.smartdoorcam

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.Immutable
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

enum class UpdatePhase {
    IDLE,
    CHECKING,
    UP_TO_DATE,
    AVAILABLE,
    DOWNLOADING,
    PAUSED,
    VERIFYING,
    READY_TO_INSTALL,
    ERROR
}

@Immutable
data class UpdateDownloadState(
    val phase: UpdatePhase = UpdatePhase.IDLE,
    val release: ReleaseInfo? = null,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val progressFraction: Float = 0f,
    val speedBytesPerSec: Double = 0.0,
    val etaText: String = "",
    val statusMessage: String = "",
    val errorMessage: String? = null,
    val readyApkFileName: String? = null,
    val verifiedSha256: Boolean = false,
    val lastCheckedAtMs: Long = 0L
) {
    val hasAvailableUpdate: Boolean
        get() {
            val rel = release ?: return false
            if (!AppUpdateEngine.isNewerVersion(rel.tagName, BuildConfig.VERSION_NAME)) return false
            return phase in setOf(
                UpdatePhase.AVAILABLE,
                UpdatePhase.DOWNLOADING,
                UpdatePhase.PAUSED,
                UpdatePhase.VERIFYING,
                UpdatePhase.READY_TO_INSTALL,
                UpdatePhase.ERROR
            )
        }

    val progressPercent: Int
        get() = (progressFraction.coerceIn(0f, 1f) * 100f).toInt().coerceIn(0, 100)
}

data class TransferProgressSnapshot(
    val downloadedBytes: Long,
    val totalBytes: Long,
    val progressFraction: Float,
    val speedBytesPerSec: Double,
    val etaText: String
)

sealed class TransferOutcome {
    data class Completed(val finalFile: File, val actualSha256: String, val verifiedWithExpected: Boolean) : TransferOutcome()
    data class Paused(val downloadedBytes: Long, val totalBytes: Long) : TransferOutcome()
    data class Failed(val message: String) : TransferOutcome()
}

/**
 * Pure JVM-testable resumable HTTP downloader & SHA-256 verifier.
 * - Validates every HTTP redirect hop against `urlValidator` (never follows redirects blindly).
 * - Supports HTTP `Range: bytes=<offset>-` resume (`206 Partial Content` with `Content-Range` start validation)
 *   and safe truncate fallback when server replies `200 OK`.
 * - Interrupts blocked socket reads cleanly via `activeConnectionRef`, checks `ensureActive()` during I/O
 *   and SHA-256 hashing, enforces a 512 MB hard download cap, and never swallows `CancellationException`.
 */
object ResumableUpdateTransfer {
    private const val MAX_REDIRECT_HOPS = 5
    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 20_000
    private const val BUFFER_BYTES = 16 * 1024
    private const val PROGRESS_EMIT_INTERVAL_MS = 120L
    const val MAX_APK_BYTES = 512L * 1024L * 1024L // Hard safety cap (512 MB)

    data class BoundedTextResponse(
        val code: Int,
        val body: String?,
        val etag: String?
    )

    fun openValidatedConnection(
        initialUrl: String,
        urlValidator: (String) -> Boolean,
        rangeStart: Long = 0L,
        acceptHeader: String = "application/octet-stream",
        userAgent: String = "SmartDoorCam-Android",
        ifNoneMatch: String? = null,
        activeConnectionRef: AtomicReference<HttpURLConnection?>? = null
    ): HttpURLConnection {
        var currentUrl = initialUrl.trim()
        var hops = 0
        while (true) {
            if (!urlValidator(currentUrl)) {
                throw SecurityException("تم حظر رابط تنزيل غير موثوق خارج نطاق GitHub الرسمي")
            }
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Accept", acceptHeader)
                setRequestProperty("User-Agent", userAgent)
                if (!ifNoneMatch.isNullOrBlank()) {
                    setRequestProperty("If-None-Match", ifNoneMatch.trim())
                }
                if (rangeStart > 0L) {
                    setRequestProperty("Range", "bytes=$rangeStart-")
                }
            }
            activeConnectionRef?.set(conn)
            val code = conn.responseCode
            if (code in setOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location")?.trim()
                activeConnectionRef?.compareAndSet(conn, null)
                conn.disconnect()
                if (loc.isNullOrEmpty() || hops >= MAX_REDIRECT_HOPS) {
                    throw IOException("تحويلات HTTP غير صالحة أثناء الاتصال بخادم التحديث")
                }
                currentUrl = URI(currentUrl).resolve(loc).toString()
                hops++
                continue
            }
            return conn
        }
    }

    fun fetchBoundedTextWithHeaders(
        url: String,
        urlValidator: (String) -> Boolean,
        acceptHeader: String = "application/vnd.github+json",
        userAgent: String = "SmartDoorCam-Android",
        ifNoneMatch: String? = null,
        maxBytes: Int = 512 * 1024
    ): BoundedTextResponse {
        var conn: HttpURLConnection? = null
        return try {
            conn = openValidatedConnection(
                initialUrl = url,
                urlValidator = urlValidator,
                rangeStart = 0L,
                acceptHeader = acceptHeader,
                userAgent = userAgent,
                ifNoneMatch = ifNoneMatch
            )
            val code = conn.responseCode
            val etag = conn.getHeaderField("ETag")?.trim()?.takeIf { it.isNotBlank() }
            if (code == 304) return BoundedTextResponse(code = 304, body = null, etag = etag ?: ifNoneMatch)
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            if (stream == null) return BoundedTextResponse(code, null, etag)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            stream.use { inp ->
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > maxBytes) return BoundedTextResponse(code, null, etag)
                    out.write(buf, 0, n)
                }
            }
            BoundedTextResponse(code, String(out.toByteArray(), Charsets.UTF_8), etag)
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    fun fetchBoundedText(
        url: String,
        urlValidator: (String) -> Boolean,
        acceptHeader: String = "application/vnd.github+json",
        userAgent: String = "SmartDoorCam-Android",
        maxBytes: Int = 512 * 1024
    ): Pair<Int, String?> {
        val resp = fetchBoundedTextWithHeaders(
            url = url,
            urlValidator = urlValidator,
            acceptHeader = acceptHeader,
            userAgent = userAgent,
            ifNoneMatch = null,
            maxBytes = maxBytes
        )
        return resp.code to resp.body
    }

    suspend fun computeFileSha256Hex(file: File): String = withContext(Dispatchers.IO) {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16 * 1024)
        FileInputStream(file).use { inp ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = inp.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        md.digest().joinToString("") { "%02x".format(it) }
    }

    /** Parses the start offset from an HTTP `Content-Range: bytes <start>-<end>/<total>` header. */
    internal fun parseContentRangeStart(header: String?): Long? {
        if (header.isNullOrBlank()) return null
        val m = Regex("""(?i)^bytes\s+(\d+)-(\d+|\*)/(\d+|\*)$""").matchEntire(header.trim()) ?: return null
        return m.groupValues[1].toLongOrNull()
    }

    suspend fun downloadResumable(
        downloadUrl: String,
        partFile: File,
        finalFile: File,
        expectedSizeBytes: Long,
        expectedSha256: String?,
        urlValidator: (String) -> Boolean,
        pauseRequested: AtomicBoolean,
        activeConnectionRef: AtomicReference<HttpURLConnection?>? = null,
        userAgent: String = "SmartDoorCam-Android",
        onProgress: (TransferProgressSnapshot) -> Unit,
        onVerifying: () -> Unit = {}
    ): TransferOutcome {
        partFile.parentFile?.mkdirs()
        var existingBytes = if (partFile.exists() && partFile.isFile) partFile.length() else 0L
        if (expectedSizeBytes > 0L && existingBytes > expectedSizeBytes) {
            runCatching { partFile.delete() }
            existingBytes = 0L
        }

        var conn: HttpURLConnection? = null
        try {
            currentCoroutineContext().ensureActive()
            conn = openValidatedConnection(
                initialUrl = downloadUrl,
                urlValidator = urlValidator,
                rangeStart = existingBytes,
                acceptHeader = "application/octet-stream",
                userAgent = userAgent,
                activeConnectionRef = activeConnectionRef
            )
            var code = conn.responseCode
            // If Range is unsatisfiable (416), restart cleanly from byte 0
            if (code == 416 && existingBytes > 0L) {
                activeConnectionRef?.compareAndSet(conn, null)
                conn.disconnect()
                runCatching { partFile.delete() }
                existingBytes = 0L
                conn = openValidatedConnection(
                    initialUrl = downloadUrl,
                    urlValidator = urlValidator,
                    rangeStart = 0L,
                    acceptHeader = "application/octet-stream",
                    userAgent = userAgent,
                    activeConnectionRef = activeConnectionRef
                )
                code = conn.responseCode
            }

            if (code != 200 && code != 206) {
                return TransferOutcome.Failed("تعذر بدء التحميل من الخادم (HTTP $code)")
            }

            // Validate Content-Range offset matches existingBytes on 206 Partial Content
            val rangeHeaderStart = if (code == 206) parseContentRangeStart(conn.getHeaderField("Content-Range")) else null
            val appendMode = (code == 206 && existingBytes > 0L && (rangeHeaderStart == null || rangeHeaderStart == existingBytes))
            if (code == 206 && existingBytes > 0L && rangeHeaderStart != null && rangeHeaderStart != existingBytes) {
                // Mismatched range start -> restart cleanly from 0
                activeConnectionRef?.compareAndSet(conn, null)
                conn.disconnect()
                runCatching { partFile.delete() }
                existingBytes = 0L
                conn = openValidatedConnection(
                    initialUrl = downloadUrl,
                    urlValidator = urlValidator,
                    rangeStart = 0L,
                    acceptHeader = "application/octet-stream",
                    userAgent = userAgent,
                    activeConnectionRef = activeConnectionRef
                )
                code = conn.responseCode
                if (code != 200) return TransferOutcome.Failed("تعذر استئناف التحميل بشكل آمن (HTTP $code)")
            } else if (!appendMode && existingBytes > 0L) {
                existingBytes = 0L
            }

            val contentLenHeader = conn.contentLengthLong.takeIf { it > 0L } ?: 0L
            val totalBytes = when {
                appendMode && contentLenHeader > 0L -> existingBytes + contentLenHeader
                !appendMode && contentLenHeader > 0L -> contentLenHeader
                expectedSizeBytes > 0L -> expectedSizeBytes
                else -> 0L
            }
            if (totalBytes > MAX_APK_BYTES) {
                return TransferOutcome.Failed("حجم ملف التحديث يتجاوز الحد الأقصى المسموح به")
            }

            var downloaded = existingBytes
            var emaSpeed = 0.0
            var lastTickNs = System.nanoTime()
            var bytesSinceTick = 0L
            var lastEmitMs = 0L

            onProgress(
                TransferProgressSnapshot(
                    downloadedBytes = downloaded,
                    totalBytes = totalBytes,
                    progressFraction = if (totalBytes > 0L) (downloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f,
                    speedBytesPerSec = 0.0,
                    etaText = "جاري الاتصال..."
                )
            )

            val buf = ByteArray(BUFFER_BYTES)
            conn.inputStream.use { inp ->
                FileOutputStream(partFile, appendMode).use { fos ->
                    while (true) {
                        if (pauseRequested.get()) {
                            fos.flush()
                            return TransferOutcome.Paused(downloaded, totalBytes)
                        }
                        currentCoroutineContext().ensureActive()
                        val n = inp.read(buf)
                        if (n <= 0) break
                        if (downloaded + n > MAX_APK_BYTES) {
                            return TransferOutcome.Failed("تجاوز الملف المحمّل الحد الأقصى المسموح به")
                        }
                        fos.write(buf, 0, n)
                        downloaded += n
                        bytesSinceTick += n

                        val nowMs = System.currentTimeMillis()
                        if (nowMs - lastEmitMs >= PROGRESS_EMIT_INTERVAL_MS) {
                            val nowNs = System.nanoTime()
                            val elapsedSec = ((nowNs - lastTickNs).coerceAtLeast(1_000_000L)) / 1_000_000_000.0
                            val instantSpeed = bytesSinceTick / elapsedSec
                            emaSpeed = AppUpdateEngine.computeEmaSpeed(emaSpeed, instantSpeed)
                            lastTickNs = nowNs
                            bytesSinceTick = 0L
                            lastEmitMs = nowMs

                            val frac = if (totalBytes > 0L) (downloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
                            val rem = if (totalBytes > downloaded) totalBytes - downloaded else 0L
                            onProgress(
                                TransferProgressSnapshot(
                                    downloadedBytes = downloaded,
                                    totalBytes = totalBytes,
                                    progressFraction = frac,
                                    speedBytesPerSec = emaSpeed,
                                    etaText = AppUpdateEngine.formatEtaArabic(rem, emaSpeed)
                                )
                            )
                        }
                    }
                    fos.flush()
                }
            }

            if (pauseRequested.get()) {
                return TransferOutcome.Paused(downloaded, totalBytes)
            }
            currentCoroutineContext().ensureActive()

            if (totalBytes > 0L && downloaded < totalBytes) {
                return TransferOutcome.Paused(downloaded, totalBytes)
            }

            onProgress(
                TransferProgressSnapshot(
                    downloadedBytes = downloaded,
                    totalBytes = maxOf(totalBytes, downloaded),
                    progressFraction = 1f,
                    speedBytesPerSec = emaSpeed,
                    etaText = "مكتمل"
                )
            )
            onVerifying()

            val actualSha = computeFileSha256Hex(partFile)
            if (!AppUpdateEngine.verifySha256Hex(actualSha, expectedSha256)) {
                runCatching { partFile.delete() }
                return TransferOutcome.Failed("فشل التحقق الأمني (SHA-256) للملف المحمّل — تم حذفه لحمايتك")
            }

            if (finalFile.exists()) runCatching { finalFile.delete() }
            val renamed = partFile.renameTo(finalFile)
            if (!renamed) {
                partFile.copyTo(finalFile, overwrite = true)
                runCatching { partFile.delete() }
            }
            return TransferOutcome.Completed(
                finalFile = finalFile,
                actualSha256 = actualSha,
                verifiedWithExpected = !expectedSha256.isNullOrBlank()
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (se: SecurityException) {
            return TransferOutcome.Failed(se.message ?: "رابط تنزيل غير موثوق")
        } catch (e: Exception) {
            if (pauseRequested.get()) {
                val curLen = if (partFile.exists() && partFile.isFile) partFile.length() else existingBytes
                return TransferOutcome.Paused(curLen, expectedSizeBytes)
            }
            return TransferOutcome.Failed("تعذر إكمال التحميل: ${LogRedactionPolicy.redact(e.message, 80).ifEmpty { "خطأ في الشبكة" }}")
        } finally {
            activeConnectionRef?.compareAndSet(conn, null)
            runCatching { conn?.disconnect() }
        }
    }
}

/**
 * Process-scoped structured coroutine controller managing GitHub Releases checks,
 * resumable APK downloads inside `cacheDir/updates/`, SHA-256 verification, and safe installation.
 * - Serializes start/pause/cancel transitions via `transferMutex` + per-transfer generation ID + `cancelAndJoin()`.
 * - Keys `.part` and `.apk` filenames by release tag + asset identity to prevent cross-version corruption.
 * - Verifies SHA-256 even on cached `readyFile` APKs before marking `verifiedSha256 = true`.
 * - Zero `GlobalScope`; atomic `StateFlow.update {}`; live stateless `canRequestPackageInstalls()`.
 */
object AppUpdateDownloader {
    private const val PREFS_NAME = "sdc_update_prefs"
    private const val KEY_LAST_CHECKED_MS = "last_checked_ms"
    private const val KEY_LAST_ERROR_MS = "last_error_ms"
    private const val KEY_LAST_NOTIFIED_TAG = "last_notified_tag"
    private const val KEY_CACHED_ETAG = "cached_release_etag"
    private const val KEY_CACHED_BODY = "cached_release_body"
    const val SILENT_LAUNCH_COOLDOWN_MS = DataBudgetDecisions.SILENT_UPDATE_COOLDOWN_MS

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val checkCoalescer = InFlightCoalescer<String, ReleaseInfo?>(scope)
    private val coalescedWantsUiFeedback = AtomicBoolean(false)
    private val transferMutex = Mutex()
    private val transferGen = AtomicLong(0L)
    private val activeDownloadJob = AtomicReference<Job?>(null)
    private val activePauseFlag = AtomicReference<AtomicBoolean?>(null)
    private val activeConnRef = AtomicReference<HttpURLConnection?>(null)

    private val _state = MutableStateFlow(UpdateDownloadState())
    val state: StateFlow<UpdateDownloadState> = _state.asStateFlow()

    fun updatesDir(ctx: Context): File = File(ctx.applicationContext.cacheDir, "updates").apply { mkdirs() }

    /** Deterministic, release+asset-scoped filename preventing cross-version `.part` corruption. */
    internal fun scopedBaseName(tagName: String, assetName: String): String {
        val cleanTag = tagName.replace(Regex("[^A-Za-z0-9._-]"), "_").take(28).ifEmpty { "latest" }
        val hashHex = MessageDigest.getInstance("SHA-256")
            .digest("$tagName|$assetName".toByteArray(Charsets.UTF_8))
            .take(4)
            .joinToString("") { "%02x".format(it) }
        return "SmartDoorCam_${cleanTag}_$hashHex"
    }

    internal fun partFileFor(ctx: Context, tagName: String, assetName: String): File =
        File(updatesDir(ctx), "${scopedBaseName(tagName, assetName)}.apk.part")

    internal fun finalFileFor(ctx: Context, tagName: String, assetName: String): File =
        File(updatesDir(ctx), "${scopedBaseName(tagName, assetName)}.apk")

    private fun isNewerRelease(rel: ReleaseInfo?): Boolean =
        rel != null && AppUpdateEngine.isNewerVersion(rel.tagName, BuildConfig.VERSION_NAME)

    fun hydrateSavedMeta(ctx: Context) {
        scope.launch {
            val sp = ctx.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val savedTs = sp.getLong(KEY_LAST_CHECKED_MS, 0L)
            if (savedTs > 0L) {
                _state.update { cur -> if (cur.lastCheckedAtMs == 0L) cur.copy(lastCheckedAtMs = savedTs) else cur }
            }
        }
    }

    fun shouldRunSilentLaunchCheck(ctx: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val appCtx = ctx.applicationContext
        val sp = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastMs = sp.getLong(KEY_LAST_CHECKED_MS, 0L)
        val lastErrMs = sp.getLong(KEY_LAST_ERROR_MS, 0L)
        val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val isUnmetered = runCatching {
            val net = cm?.activeNetwork
            if (net == null) false else !cm.isActiveNetworkMetered
        }.getOrElse { NetworkStateMonitor.isWifi(appCtx) }
        return DataBudgetDecisions.shouldRunSilentUpdateCheck(
            nowMs = nowMs,
            lastCheckedMs = lastMs,
            lastErrorMs = lastErrMs,
            isUnmeteredNetwork = isUnmetered,
            cooldownMs = SILENT_LAUNCH_COOLDOWN_MS
        )
    }

    fun getLastNotifiedTag(ctx: Context): String =
        ctx.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_NOTIFIED_TAG, "") ?: ""

    fun markTagNotified(ctx: Context, tagName: String) {
        ctx.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_NOTIFIED_TAG, tagName)
            .apply()
    }

    /** Launches manual check on process-scoped `scope` so switching tabs never cancels/deadlocks `CHECKING`. */
    fun checkForUpdatesAsync(
        ctx: Context,
        silent: Boolean = false,
        onComplete: ((ReleaseInfo?, UpdatePhase) -> Unit)? = null
    ) {
        val appCtx = ctx.applicationContext
        scope.launch {
            val found = checkForUpdates(appCtx, silent = silent)
            onComplete?.invoke(found, _state.value.phase)
        }
    }

    /**
     * Checks GitHub Releases public API (`BuildConfig.GITHUB_LATEST_RELEASE_API`) off Main Thread.
     * Safe to invoke from both UI and `UpdateCheckWorker` (24h background check).
     */
    suspend fun checkForUpdates(
        ctx: Context,
        silent: Boolean = false
    ): ReleaseInfo? {
        val appCtx = ctx.applicationContext
        val prevState = _state.value
        if (prevState.phase == UpdatePhase.DOWNLOADING || prevState.phase == UpdatePhase.VERIFYING) {
            return prevState.release
        }
        if (!silent) {
            // Upgrade any already in-flight silent check so manual UI taps always get CHECKING/ERROR feedback!
            coalescedWantsUiFeedback.set(true)
            _state.update { cur ->
                if (cur.phase == UpdatePhase.DOWNLOADING || cur.phase == UpdatePhase.VERIFYING) cur
                else cur.copy(
                    phase = UpdatePhase.CHECKING,
                    errorMessage = null,
                    statusMessage = "جاري التحقق من أحدث إصدار على GitHub..."
                )
            }
        }
        val result = checkCoalescer.coalesce("github_latest") {
            try {
                performCheckForUpdates(appCtx, silent)
            } finally {
                coalescedWantsUiFeedback.set(false)
            }
        }
        // Guard against narrow race where a manual tap joined an in-flight silent check right as it returned null/error
        if (!silent && _state.value.phase == UpdatePhase.CHECKING) {
            _state.update { cur ->
                if (cur.phase != UpdatePhase.CHECKING) cur
                else if (result != null) {
                    val newer = isNewerRelease(result)
                    cur.copy(
                        phase = if (newer) UpdatePhase.AVAILABLE else UpdatePhase.UP_TO_DATE,
                        release = result,
                        errorMessage = null,
                        statusMessage = if (newer) "يتوفر إصدار جديد ${result.tagName}" else "لديك أحدث إصدار بالفعل (v${BuildConfig.VERSION_NAME})"
                    )
                } else {
                    cur.copy(
                        phase = if (isNewerRelease(cur.release)) UpdatePhase.AVAILABLE else UpdatePhase.ERROR,
                        errorMessage = "تعذر التحقق من التحديثات حالياً — تحقق من الإنترنت وحاول مجدداً",
                        statusMessage = "تعذر التحقق من التحديثات"
                    )
                }
            }
        }
        return result
    }

    private suspend fun performCheckForUpdates(
        appCtx: Context,
        initialSilent: Boolean
    ): ReleaseInfo? = withContext(Dispatchers.IO) {
        val prevState = _state.value
        if (prevState.phase == UpdatePhase.DOWNLOADING || prevState.phase == UpdatePhase.VERIFYING) {
            return@withContext prevState.release
        }
        fun isSilentNow(): Boolean = initialSilent && !coalescedWantsUiFeedback.get()
        if (!isSilentNow()) {
            _state.update { cur ->
                if (cur.phase == UpdatePhase.DOWNLOADING || cur.phase == UpdatePhase.VERIFYING) cur
                else cur.copy(
                    phase = UpdatePhase.CHECKING,
                    errorMessage = null,
                    statusMessage = "جاري التحقق من أحدث إصدار على GitHub..."
                )
            }
        }
        val nowMs = System.currentTimeMillis()
        try {
            val sp = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val cachedEtag = sp.getString(KEY_CACHED_ETAG, null)?.takeIf { it.isNotBlank() }
            val cachedBody = sp.getString(KEY_CACHED_BODY, null)?.takeIf { it.isNotBlank() }
            val ua = "SmartDoorCam-Android/${BuildConfig.VERSION_NAME}"
            val resp = ResumableUpdateTransfer.fetchBoundedTextWithHeaders(
                url = BuildConfig.GITHUB_LATEST_RELEASE_API,
                urlValidator = AppUpdateEngine::isAllowedGitHubDownloadUrl,
                acceptHeader = "application/vnd.github+json",
                userAgent = ua,
                ifNoneMatch = if (cachedBody != null) cachedEtag else null,
                maxBytes = 512 * 1024
            )
            val code = resp.code
            val body = if (code == 304 && !cachedBody.isNullOrBlank()) cachedBody else resp.body
            if (code == 404) {
                saveLastChecked(appCtx, nowMs)
                _state.update { cur ->
                    if (cur.phase == UpdatePhase.DOWNLOADING || cur.phase == UpdatePhase.VERIFYING) cur
                    else cur.copy(
                        phase = UpdatePhase.UP_TO_DATE,
                        release = null,
                        errorMessage = null,
                        statusMessage = "لا توجد إصدارات منشورة بعد — نسختك الحالية هي الأحدث",
                        lastCheckedAtMs = nowMs
                    )
                }
                return@withContext null
            }
            if (code == 403 || code == 429) {
                saveLastError(appCtx, nowMs)
                if (!isSilentNow()) {
                    _state.update { cur ->
                        if (cur.phase == UpdatePhase.DOWNLOADING || cur.phase == UpdatePhase.VERIFYING) cur
                        else cur.copy(
                            phase = if (isNewerRelease(cur.release)) UpdatePhase.AVAILABLE else UpdatePhase.ERROR,
                            errorMessage = "تم بلوغ حد طلبات GitHub المؤقت — حاول مجدداً بعد قليل",
                            lastCheckedAtMs = nowMs
                        )
                    }
                }
                return@withContext null
            }
            if ((code !in 200..299 && code != 304) || body.isNullOrBlank()) {
                saveLastError(appCtx, nowMs)
                if (!isSilentNow()) {
                    _state.update { cur ->
                        if (cur.phase == UpdatePhase.DOWNLOADING || cur.phase == UpdatePhase.VERIFYING) cur
                        else cur.copy(
                            phase = if (isNewerRelease(cur.release)) UpdatePhase.AVAILABLE else UpdatePhase.ERROR,
                            errorMessage = "تعذر الاتصال بخادم التحديثات (HTTP $code)",
                            lastCheckedAtMs = nowMs
                        )
                    }
                }
                return@withContext null
            }

            val abis = Build.SUPPORTED_ABIS?.toList().orEmpty()
            var parsed = AppUpdateEngine.parseGitHubReleaseJson(body, abis)
            saveLastChecked(
                appCtx = appCtx,
                tsMs = nowMs,
                etag = if (code == 304) cachedEtag else resp.etag,
                body = if (code in 200..299) body else null,
                keepExistingCache = (code == 304)
            )

            if (parsed == null) {
                _state.update { cur ->
                    if (cur.phase == UpdatePhase.DOWNLOADING || cur.phase == UpdatePhase.VERIFYING) cur
                    else cur.copy(
                        phase = UpdatePhase.UP_TO_DATE,
                        release = null,
                        errorMessage = null,
                        statusMessage = "تطبيقك محدث إلى أحدث إصدار متاح",
                        lastCheckedAtMs = nowMs
                    )
                }
                return@withContext null
            }

            // Check version BEFORE fetching checksums.txt so up-to-date users incur ZERO extra HTTPS calls!
            val newer = AppUpdateEngine.isNewerVersion(parsed.tagName, BuildConfig.VERSION_NAME)
            if (!newer) {
                _state.update { cur ->
                    if (cur.phase == UpdatePhase.DOWNLOADING || cur.phase == UpdatePhase.VERIFYING) cur
                    else cur.copy(
                        phase = UpdatePhase.UP_TO_DATE,
                        release = parsed,
                        errorMessage = null,
                        statusMessage = "لديك أحدث إصدار بالفعل (v${BuildConfig.VERSION_NAME})",
                        lastCheckedAtMs = nowMs
                    )
                }
                return@withContext null
            }

            val asset = parsed.selectedAsset
            if (asset != null && parsed.expectedSha256.isNullOrBlank() && !parsed.checksumAssetUrl.isNullOrBlank()) {
                val (cCode, cText) = runCatching {
                    ResumableUpdateTransfer.fetchBoundedText(
                        url = parsed.checksumAssetUrl,
                        urlValidator = AppUpdateEngine::isAllowedGitHubDownloadUrl,
                        acceptHeader = "text/plain",
                        userAgent = ua,
                        maxBytes = 64 * 1024
                    )
                }.getOrDefault(0 to null)
                if (cCode in 200..299 && !cText.isNullOrBlank()) {
                    val foundSha = AppUpdateEngine.extractSha256ForAsset(cText, asset.name)
                    if (!foundSha.isNullOrBlank()) {
                        parsed = parsed.copy(expectedSha256 = foundSha)
                    }
                }
            }

            // Inspect ONLY files scoped to this exact release tag + asset identity (purging stale cross-version files!)
            val assetName = asset?.name.orEmpty()
            val expectedSize = asset?.sizeBytes ?: 0L
            val readyFile = if (asset != null) finalFileFor(appCtx, parsed.tagName, assetName) else null
            val partFile = if (asset != null) partFileFor(appCtx, parsed.tagName, assetName) else null

            // Clean any stale .part/.apk belonging to older/other releases so cross-version corruption is impossible
            if (_state.value.phase !in setOf(UpdatePhase.DOWNLOADING, UpdatePhase.VERIFYING)) {
                val keepNames = setOfNotNull(readyFile?.name, partFile?.name)
                updatesDir(appCtx).listFiles()?.forEach { f ->
                    if (f.isFile && f.name !in keepNames) runCatching { f.delete() }
                }
            }

            // Verify SHA-256 on any cached readyFile before trusting it!
            var cachedReadyVerified = false
            val readyValid = if (readyFile != null && readyFile.exists() && readyFile.length() > 0L &&
                (expectedSize <= 0L || readyFile.length() == expectedSize)
            ) {
                if (!parsed.expectedSha256.isNullOrBlank()) {
                    val actualSha = runCatching { ResumableUpdateTransfer.computeFileSha256Hex(readyFile) }.getOrNull()
                    if (actualSha != null && AppUpdateEngine.verifySha256Hex(actualSha, parsed.expectedSha256)) {
                        cachedReadyVerified = true
                        true
                    } else {
                        runCatching { readyFile.delete() }
                        false
                    }
                } else {
                    true
                }
            } else {
                false
            }

            _state.update { cur ->
                if (cur.phase == UpdatePhase.DOWNLOADING || cur.phase == UpdatePhase.VERIFYING) {
                    cur
                } else if (readyValid && readyFile != null) {
                    cur.copy(
                        phase = UpdatePhase.READY_TO_INSTALL,
                        release = parsed,
                        downloadedBytes = readyFile.length(),
                        totalBytes = maxOf(expectedSize, readyFile.length()),
                        progressFraction = 1f,
                        speedBytesPerSec = 0.0,
                        etaText = "جاهز للتثبيت",
                        readyApkFileName = readyFile.name,
                        verifiedSha256 = cachedReadyVerified,
                        errorMessage = null,
                        statusMessage = if (cachedReadyVerified) "التحديث مؤكد بالبصمة الأمنية وجاهز للتثبيت" else "التحديث جاهز للتثبيت",
                        lastCheckedAtMs = nowMs
                    )
                } else if (partFile != null && partFile.exists() && partFile.length() > 0L &&
                    (expectedSize <= 0L || partFile.length() < expectedSize)
                ) {
                    val dl = partFile.length()
                    val frac = if (expectedSize > 0L) (dl.toFloat() / expectedSize.toFloat()).coerceIn(0f, 1f) else 0f
                    cur.copy(
                        phase = UpdatePhase.PAUSED,
                        release = parsed,
                        downloadedBytes = dl,
                        totalBytes = expectedSize,
                        progressFraction = frac,
                        speedBytesPerSec = 0.0,
                        etaText = "متوقف مؤقتاً",
                        readyApkFileName = null,
                        verifiedSha256 = false,
                        errorMessage = null,
                        statusMessage = "يمكنك استئناف التحميل من حيث توقفت",
                        lastCheckedAtMs = nowMs
                    )
                } else {
                    cur.copy(
                        phase = UpdatePhase.AVAILABLE,
                        release = parsed,
                        downloadedBytes = 0L,
                        totalBytes = expectedSize,
                        progressFraction = 0f,
                        speedBytesPerSec = 0.0,
                        etaText = "",
                        readyApkFileName = null,
                        verifiedSha256 = false,
                        errorMessage = null,
                        statusMessage = "يتوفر إصدار جديد ${AppUpdateEngine.normalizeVersionLabel(parsed.tagName)}",
                        lastCheckedAtMs = nowMs
                    )
                }
            }
            return@withContext parsed
        } catch (ce: CancellationException) {
            if (!isSilentNow()) {
                _state.update { cur ->
                    if (cur.phase == UpdatePhase.CHECKING) {
                        cur.copy(
                            phase = if (isNewerRelease(cur.release)) UpdatePhase.AVAILABLE else prevState.phase.takeIf { it != UpdatePhase.CHECKING } ?: UpdatePhase.IDLE,
                            statusMessage = ""
                        )
                    } else cur
                }
            }
            throw ce
        } catch (e: Exception) {
            saveLastError(appCtx, nowMs)
            if (!isSilentNow()) {
                _state.update { cur ->
                    if (cur.phase == UpdatePhase.DOWNLOADING || cur.phase == UpdatePhase.VERIFYING) cur
                    else cur.copy(
                        phase = if (isNewerRelease(cur.release)) UpdatePhase.AVAILABLE else UpdatePhase.ERROR,
                        errorMessage = "تعذر التحقق من التحديثات: ${LogRedactionPolicy.redact(e.message, 80).ifEmpty { "تحقق من الإنترنت" }}",
                        lastCheckedAtMs = nowMs
                    )
                }
            }
            return@withContext null
        }
    }

    private fun saveLastChecked(
        appCtx: Context,
        tsMs: Long,
        etag: String? = null,
        body: String? = null,
        keepExistingCache: Boolean = false
    ) {
        val ed = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_CHECKED_MS, tsMs)
            .putLong(KEY_LAST_ERROR_MS, 0L)
        if (!keepExistingCache) {
            // Persist ETag strictly paired with its matching body (clear both if body exceeds cap -> zero ETag/body desync!)
            if (!etag.isNullOrBlank() && !body.isNullOrBlank() && body.length <= 128 * 1024) {
                ed.putString(KEY_CACHED_ETAG, etag)
                ed.putString(KEY_CACHED_BODY, body)
            } else {
                ed.remove(KEY_CACHED_ETAG)
                ed.remove(KEY_CACHED_BODY)
            }
        }
        ed.apply()
    }

    private fun saveLastError(appCtx: Context, tsMs: Long) {
        appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_ERROR_MS, tsMs)
            .apply()
    }

    fun startOrResumeDownload(ctx: Context) {
        val appCtx = ctx.applicationContext
        val release = _state.value.release ?: return
        val asset = release.selectedAsset
        if (asset == null || !AppUpdateEngine.isAllowedGitHubDownloadUrl(asset.downloadUrl)) {
            _state.update {
                it.copy(
                    phase = UpdatePhase.ERROR,
                    errorMessage = "لا يوجد ملف APK متوافق مع معمارية هذا الجهاز في هذا الإصدار"
                )
            }
            return
        }

        // Launch serialized controller transition off Main Thread (zero main-thread mkdirs/races!)
        scope.launch {
            transferMutex.withLock {
                if (activeDownloadJob.get()?.isActive == true) return@withLock

                val myGen = transferGen.incrementAndGet()
                val myPauseFlag = AtomicBoolean(false)
                activePauseFlag.set(myPauseFlag)

                val pFile = partFileFor(appCtx, release.tagName, asset.name)
                val fFile = finalFileFor(appCtx, release.tagName, asset.name)
                val ua = "SmartDoorCam-Android/${BuildConfig.VERSION_NAME}"

                _state.update {
                    it.copy(
                        phase = UpdatePhase.DOWNLOADING,
                        totalBytes = maxOf(it.totalBytes, asset.sizeBytes),
                        errorMessage = null,
                        statusMessage = "جاري تحميل التحديث..."
                    )
                }

                val worker = scope.launch {
                    try {
                        val outcome = ResumableUpdateTransfer.downloadResumable(
                            downloadUrl = asset.downloadUrl,
                            partFile = pFile,
                            finalFile = fFile,
                            expectedSizeBytes = asset.sizeBytes,
                            expectedSha256 = release.expectedSha256,
                            urlValidator = AppUpdateEngine::isAllowedGitHubDownloadUrl,
                            pauseRequested = myPauseFlag,
                            activeConnectionRef = activeConnRef,
                            userAgent = ua,
                            onProgress = { snap ->
                                if (transferGen.get() != myGen) return@downloadResumable
                                _state.update { cur ->
                                    if (cur.phase != UpdatePhase.DOWNLOADING) cur else cur.copy(
                                        downloadedBytes = snap.downloadedBytes,
                                        totalBytes = snap.totalBytes,
                                        progressFraction = snap.progressFraction,
                                        speedBytesPerSec = snap.speedBytesPerSec,
                                        etaText = snap.etaText,
                                        statusMessage = "جاري التحميل..."
                                    )
                                }
                            },
                            onVerifying = {
                                if (transferGen.get() != myGen) return@downloadResumable
                                _state.update { cur ->
                                    cur.copy(
                                        phase = UpdatePhase.VERIFYING,
                                        progressFraction = 1f,
                                        speedBytesPerSec = 0.0,
                                        etaText = "جاري التحقق...",
                                        statusMessage = "جاري التحقق من سلامة الملف (SHA-256)..."
                                    )
                                }
                            }
                        )
                        if (transferGen.get() != myGen) return@launch
                        when (outcome) {
                            is TransferOutcome.Completed -> {
                                updatesDir(appCtx).listFiles()?.forEach { f ->
                                    if (f.isFile && f.name != fFile.name) runCatching { f.delete() }
                                }
                                _state.update { cur ->
                                    cur.copy(
                                        phase = UpdatePhase.READY_TO_INSTALL,
                                        downloadedBytes = outcome.finalFile.length(),
                                        totalBytes = maxOf(cur.totalBytes, outcome.finalFile.length()),
                                        progressFraction = 1f,
                                        speedBytesPerSec = 0.0,
                                        etaText = "جاهز للتثبيت",
                                        readyApkFileName = fFile.name,
                                        verifiedSha256 = outcome.verifiedWithExpected,
                                        errorMessage = null,
                                        statusMessage = if (outcome.verifiedWithExpected) {
                                            "تم التحقق من البصمة الأمنية SHA-256 — التحديث جاهز للتثبيت"
                                        } else {
                                            "اكتمل التحميل — التحديث جاهز للتثبيت"
                                        }
                                    )
                                }
                            }
                            is TransferOutcome.Paused -> {
                                val frac = if (outcome.totalBytes > 0L) {
                                    (outcome.downloadedBytes.toFloat() / outcome.totalBytes.toFloat()).coerceIn(0f, 1f)
                                } else _state.value.progressFraction
                                _state.update { cur ->
                                    cur.copy(
                                        phase = UpdatePhase.PAUSED,
                                        downloadedBytes = outcome.downloadedBytes,
                                        totalBytes = maxOf(cur.totalBytes, outcome.totalBytes),
                                        progressFraction = frac,
                                        speedBytesPerSec = 0.0,
                                        etaText = "متوقف مؤقتاً",
                                        statusMessage = "تم إيقاف التحميل مؤقتاً — يمكنك الاستئناف في أي وقت"
                                    )
                                }
                            }
                            is TransferOutcome.Failed -> {
                                _state.update { cur ->
                                    cur.copy(
                                        phase = UpdatePhase.ERROR,
                                        speedBytesPerSec = 0.0,
                                        etaText = "",
                                        errorMessage = outcome.message,
                                        statusMessage = "توقف التحميل"
                                    )
                                }
                            }
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } finally {
                        activeDownloadJob.compareAndSet(currentCoroutineContext()[Job], null)
                    }
                }
                activeDownloadJob.set(worker)
            }
        }
    }

    fun pauseDownload() {
        // Immediately signal pause & interrupt any blocked socket read
        activePauseFlag.get()?.set(true)
        runCatching { activeConnRef.getAndSet(null)?.disconnect() }
        scope.launch {
            transferMutex.withLock {
                transferGen.incrementAndGet()
                val job = activeDownloadJob.getAndSet(null)
                job?.cancelAndJoin()
                _state.update { cur ->
                    if (cur.phase == UpdatePhase.DOWNLOADING) {
                        cur.copy(
                            phase = UpdatePhase.PAUSED,
                            speedBytesPerSec = 0.0,
                            etaText = "متوقف مؤقتاً",
                            statusMessage = "تم إيقاف التحميل مؤقتاً — يمكنك الاستئناف في أي وقت"
                        )
                    } else cur
                }
            }
        }
    }

    fun cancelDownload(ctx: Context) {
        val appCtx = ctx.applicationContext
        activePauseFlag.get()?.set(false)
        runCatching { activeConnRef.getAndSet(null)?.disconnect() }
        scope.launch {
            transferMutex.withLock {
                transferGen.incrementAndGet()
                val job = activeDownloadJob.getAndSet(null)
                job?.cancelAndJoin()
                updatesDir(appCtx).listFiles()?.forEach { f ->
                    if (f.isFile) runCatching { f.delete() }
                }
                _state.update { cur ->
                    val hasRel = isNewerRelease(cur.release)
                    cur.copy(
                        phase = if (hasRel) UpdatePhase.AVAILABLE else UpdatePhase.IDLE,
                        downloadedBytes = 0L,
                        progressFraction = 0f,
                        speedBytesPerSec = 0.0,
                        etaText = "",
                        readyApkFileName = null,
                        verifiedSha256 = false,
                        errorMessage = null,
                        statusMessage = if (hasRel) "تم إلغاء التحميل" else ""
                    )
                }
            }
        }
    }

    /** Stateless live OS permission query (NEVER cached in memory per android-permissions-security). */
    fun canInstallPackagesLive(ctx: Context): Boolean {
        return runCatching { ctx.applicationContext.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
    }

    fun buildUnknownSourcesSettingsIntent(ctx: Context): Intent {
        return Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${ctx.packageName}")
        ).apply {
            if (ctx !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /**
     * Launches Android's system package installer strictly via `FileProvider` scoped to `cacheDir/updates/`.
     * Recovers cleanly back to `UpdatePhase.AVAILABLE` if the OS purged cached files under storage pressure.
     */
    fun launchApkInstaller(ctx: Context): Pair<Boolean, String> {
        if (!canInstallPackagesLive(ctx)) {
            return false to "يرجى تفعيل إذن تثبيت التطبيقات من هذا المصدر أولاً"
        }
        val apkName = _state.value.readyApkFileName ?: return false to "ملف التحديث غير جاهز بعد"
        val dir = updatesDir(ctx)
        val apkFile = File(dir, File(apkName).name)
        if (!apkFile.exists() || !apkFile.isFile || apkFile.length() <= 0L) {
            _state.update { cur ->
                cur.copy(
                    phase = if (isNewerRelease(cur.release)) UpdatePhase.AVAILABLE else UpdatePhase.IDLE,
                    downloadedBytes = 0L,
                    progressFraction = 0f,
                    readyApkFileName = null,
                    verifiedSha256 = false,
                    statusMessage = "تم تنظيف الملف المؤقت من النظام — أعد التحميل للتثبيت"
                )
            }
            return false to "تم تنظيف ملف التحديث المؤقت — اضغط تحميل التحديث مجدداً"
        }
        return try {
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                clipData = ClipData.newUri(ctx.contentResolver, "SmartDoorCam Update", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (ctx !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
            true to "تم فتح شاشة تثبيت التحديث"
        } catch (_: SecurityException) {
            false to "رفض النظام تثبيت الحزمة — تأكد من منح صلاحية التثبيت"
        } catch (_: Exception) {
            false to "تعذر فتح مثبّت أندرويد"
        }
    }
}
