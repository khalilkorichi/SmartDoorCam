package com.example.smartdoorcam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

@Immutable
data class LiveAiOverlayState(
    val faces: List<RecognizedFaceOverlay> = emptyList(),
    val motionInRoi: Boolean = false,
    val loiterElapsedSec: Float = 0f,
    val suspiciousActive: Boolean = false,
    val suspiciousReason: String = "",
    val recordingActive: Boolean = false,
    val aiReady: Boolean = false,
    val updatedAtMs: Long = 0L
)

/**
 * 100% On-Device Vision, Suspicious Behavior, Door ROI Polygon, Pre-Event H.264 Auto-Recorder,
 * and Smart Local Schedule Engine for Standalone Android Mode (zero PC required!).
 * Includes full gap-protection & consecutive streak checks so snapshots/reconnects NEVER fire false alarms.
 */
object OnDeviceVisionEngine {
    private const val LUMA_W = 160
    private const val LUMA_H = 90

    private val lock = ReentrantLock()
    private val watchdogCond = lock.newCondition()
    private val encoderWriteLock = Any()
    private val recordingActiveFlag = AtomicBoolean(false)
    private val recorderIoExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "LocalRecIO").apply { isDaemon = true }
    }
    private val _overlayState = MutableStateFlow(LiveAiOverlayState())

    // Cached 160x90 ROI boolean mask (eliminates 14,400 pointInPolygon calls/frame!)
    @Volatile
    private var cachedRoiKey: String = ""
    @Volatile
    private var cachedRoiMask: BooleanArray? = null
    @Volatile
    private var cachedRoiTotalPixels: Int = 0

    // Static-scene motion-gated YuNet throttle (drops idle doorway CNN power by ~75% / ~88% in Power-Save mode)
    @Volatile
    private var powerSaveEnabled: Boolean = false
    @Volatile
    private var lastFaceDetectMs = 0L

    fun setPowerSaveMode(enabled: Boolean) {
        powerSaveEnabled = enabled
    }
    @Volatile
    private var prevFaceSeen = false
    @Volatile
    private var lastOverlays: List<RecognizedFaceOverlay> = emptyList()
    @Volatile
    private var lastHeadlessSummary: HeadlessFrameSummary = HeadlessFrameSummary()
    @Volatile
    private var headlessModeSuppressGenericMotion: Boolean = false
    @Volatile
    private var headlessDoorbellReplaceNotifId: Int? = null
    @Volatile
    private var headlessBypassFaceCooldown: Boolean = false
    @Volatile
    private var headlessSuppressFaceNotifications: Boolean = false
    val overlayState: StateFlow<LiveAiOverlayState> = _overlayState.asStateFlow()

    /** Configures headless background burst hooks (in-place doorbell enrichment, cooldown bypass, & generic motion deferral). */
    fun setHeadlessBurstContext(
        active: Boolean,
        doorbellNotifId: Int? = null,
        bypassFaceCooldown: Boolean = false,
        suppressFaceNotifications: Boolean = false
    ) {
        headlessModeSuppressGenericMotion = active
        headlessDoorbellReplaceNotifId = if (active) doorbellNotifId else null
        headlessBypassFaceCooldown = active && bypassFaceCooldown
        headlessSuppressFaceNotifications = active && suppressFaceNotifications
    }

    /** Analyzes one decoded headless frame and returns structured summary for HeadlessBurstCoordinator. */
    fun analyzeHeadlessFrame(ctx: Context, bmp: Bitmap, jpegBytes: ByteArray): HeadlessFrameSummary {
        lastHeadlessSummary = HeadlessFrameSummary()
        analyzeDecodedBitmap(ctx, bmp, jpegBytes)
        return lastHeadlessSummary
    }

    data class InstantAlarmAnalysis(
        val analyzed: Boolean = false,
        val blankFrame: Boolean = false,
        val knownFaceId: String? = null,
        val knownName: String? = null,
        val knownRole: String? = null,
        val knownScorePct: Int = 0,
        val unknownFaceDetected: Boolean = false,
        val isNightWatchActive: Boolean = false,
        val isNightIr: Boolean = false
    )

    /** Fast helper checking whether a JPEG snapshot is blank-black and whether Night Watch is active right now. */
    fun checkBlankAndNightWatch(ctx: Context, jpegBytes: ByteArray): Pair<Boolean, Boolean> {
        init(ctx)
        val cfg = settingsJson ?: LocalMediaStore.loadSettings(ctx).also { settingsJson = it }
        val rules = cfg.optJSONObject("suspicious_rules") ?: JSONObject()
        val nightActive = rules.optBoolean("night_watch_enabled", true) && inTimeWindow(
            rules.optString("night_start", "00:00"),
            rules.optString("night_end", "05:30")
        )
        if (jpegBytes.isEmpty()) return true to nightActive
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return true to nightActive
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = ImageSizingMath.computeInSampleSize(bounds.outWidth, bounds.outHeight, 320)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, decodeOpts)
            ?: return true to nightActive
        return try {
            val blank = LocalMediaStore.isBlankBlackBitmap(bmp)
            if (!blank) LocalMediaStore.updateLatestFrame(jpegBytes)
            blank to nightActive
        } finally {
            bmp.recycle()
        }
    }

    /**
     * Single-frame high-accuracy ONNX face analysis for instant hardware alarm snapshots delivered via
     * Tuya Pulsar / Cloud Capture (~0.2s, ZERO WebRTC session needed!).
     * Never requires multi-frame streaks because the hardware snapshot captures the exact trigger instant.
     */
    fun analyzeInstantAlarmSnapshot(ctx: Context, jpegBytes: ByteArray): InstantAlarmAnalysis {
        init(ctx)
        if (jpegBytes.isEmpty()) return InstantAlarmAnalysis()
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, bounds)
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        if (rawW <= 0 || rawH <= 0) return InstantAlarmAnalysis()

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = ImageSizingMath.computeInSampleSize(rawW, rawH, 1440)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, decodeOpts)
            ?: return InstantAlarmAnalysis()

        return try {
            if (LocalMediaStore.isBlankBlackBitmap(bmp)) {
                return InstantAlarmAnalysis(analyzed = false, blankFrame = true)
            }
            LocalMediaStore.updateLatestFrame(jpegBytes)

            val cfg = settingsJson ?: LocalMediaStore.loadSettings(ctx).also { settingsJson = it }
            val rules = cfg.optJSONObject("suspicious_rules") ?: JSONObject()
            val faceThresh = rules.optDouble("face_match_threshold", 0.36).toFloat()
            val nightEnabled = rules.optBoolean("night_watch_enabled", true)
            val nightActive = nightEnabled && inTimeWindow(
                rules.optString("night_start", "00:00"),
                rules.optString("night_end", "05:30")
            )

            // Quick monochrome-IR + luminance scene analysis for Night-IR CLAHE enhancement decision
            val small = Bitmap.createScaledBitmap(bmp, 64, 36, false)
            val px = IntArray(64 * 36)
            try {
                small.getPixels(px, 0, 64, 0, 0, 64, 36)
            } finally {
                if (small !== bmp) small.recycle()
            }
            val sceneStats = NightIrVisionPolicy.analyzeScene(px)

            if (!FaceAiEngine.ensureInitialized(ctx)) {
                return InstantAlarmAnalysis(
                    analyzed = true,
                    isNightWatchActive = nightActive,
                    isNightIr = sceneStats.isNightIr
                )
            }

            val detThresh = NightIrVisionPolicy.recommendedFaceThreshold(
                isNightIr = sceneStats.isNightIr,
                headlessBurst = true
            )
            var rawFaces = FaceAiEngine.detectFaces(ctx, bmp, scoreThreshold = detThresh)
            var boostedBmp: Bitmap? = null
            var faceSourceBmp: Bitmap = bmp
            try {
                if (rawFaces.isEmpty() && sceneStats.isNightIr) {
                    boostedBmp = createLowLightBoostedBitmap(bmp)
                    if (boostedBmp != null) {
                        val retryThresh = (detThresh - 0.04f).coerceAtLeast(0.44f)
                        val boostedFaces = FaceAiEngine.detectFaces(ctx, boostedBmp, scoreThreshold = retryThresh)
                        if (boostedFaces.isNotEmpty()) {
                            rawFaces = boostedFaces
                            faceSourceBmp = boostedBmp
                        }
                    }
                }

                val faceFrameW = faceSourceBmp.width
                var bestKnown: FaceAiEngine.FaceMatchDetail? = null
                var unknownClear = false
                for (f in rawFaces) {
                    // Align & score on `faceSourceBmp` (CLAHE-boosted when Night-IR retry detected the face!)
                    val aligned = FaceAiEngine.alignFace112(faceSourceBmp, f.landmarks)
                    val feat = try {
                        FaceAiEngine.extractEmbedding(ctx, aligned)
                    } finally {
                        aligned.recycle()
                    }
                    val match = if (feat != null) FaceAiEngine.matchEmbeddingDetailed(feat) else null
                    val bestScore = match?.score ?: 0f
                    val sharp = FaceAiEngine.computeLaplacianSharpness(faceSourceBmp, f)
                    val acceptedMatch = match?.takeIf {
                        KnownFaceQualityGate.acceptKnownMatch(
                            faceW = f.w,
                            faceH = f.h,
                            detScore = f.score,
                            sharpness = sharp,
                            matchScore = bestScore,
                            matchMargin = it.margin,
                            baseFaceThresh = faceThresh,
                            isNightIr = sceneStats.isNightIr,
                            frameWidth = faceFrameW
                        )
                    }
                    if (acceptedMatch != null) {
                        if (bestKnown == null || acceptedMatch.score > bestKnown.score) {
                            bestKnown = acceptedMatch
                        }
                    } else if (KnownFaceQualityGate.isPlausibleUnknownFace(
                            faceW = f.w,
                            faceH = f.h,
                            detScore = f.score,
                            sharpness = sharp,
                            bestKnownScore = bestScore,
                            baseFaceThresh = faceThresh,
                            isNightIr = sceneStats.isNightIr,
                            frameWidth = faceFrameW
                        )
                    ) {
                        unknownClear = true
                    }
                }

                InstantAlarmAnalysis(
                    analyzed = true,
                    knownFaceId = bestKnown?.id,
                    knownName = bestKnown?.name,
                    knownRole = bestKnown?.role,
                    knownScorePct = bestKnown?.let { (it.score * 100f).toInt().coerceIn(1, 100) } ?: 0,
                    unknownFaceDetected = bestKnown == null && unknownClear,
                    isNightWatchActive = nightActive,
                    isNightIr = sceneStats.isNightIr
                )
            } finally {
                boostedBmp?.recycle()
            }
        } finally {
            bmp.recycle()
        }
    }

    @Volatile
    private var appCtx: Context? = null

    @Volatile
    private var settingsJson: JSONObject? = null

    @Volatile
    private var initializedOnce = false

    @Volatile
    private var watchdogStarted = false

    // Circular Pre-Event JPEG buffer (up to 40 frames @ ~1.6 FPS = ~25s, < 1.5 MB RAM!)
    private val preBuffer = ArrayDeque<Pair<Long, ByteArray>>()
    private var prevLuma: ByteArray? = null
    private var lastAnalyzeMs = 0L

    // Suspicious behavior trackers (gap-safe & streak-protected)
    private var loiterAccumSec = 0.0
    private var motionStreak = 0
    private var tamperDarkStreak = 0
    private var lastLoiterAlertMs = 0L
    private var lastNightAlertMs = 0L
    private var lastTamperAlertMs = 0L
    private var lastRepeatedAlertMs = 0L
    private var lastUnknownEventMs = 0L
    private var lastMotionEventMs = 0L
    private var lastNightCheckMs = 0L
    private var prevUnknownPresent = false
    private var unknownConsecutiveStreak = 0
    private val lastKnownSeenMs = HashMap<String, Long>()
    private val lastAdaptiveLearnMs = HashMap<String, Long>()
    private val unknownVisitClusters = ArrayDeque<Pair<Long, FloatArray?>>()

    private data class KnownFaceDetection(
        val match: FaceAiEngine.FaceMatchDetail,
        val rawFace: DetectedFaceRaw,
        val embedding: FloatArray,
        val sharpness: Float,
        val maxExistingCosine: Float
    )

    private data class PendingVideoEvent(
        val kind: String,
        val severity: String,
        val title: String,
        val details: String,
        val snapshotUrl: String?,
        val scheduleName: String? = null,
        val targetEventId: String? = null,
        val faceId: String? = null,
        val personName: String? = null,
        val personRole: String? = null
    )

    // Active H.264 recorder (for AI suspicious auto-recordings, schedules, or fallback manual record)
    @Volatile
    private var activeEncoder: LocalH264VideoEncoder? = null
    private var recKind: String? = null
    private var recFilename: String? = null
    private var recEndMs = 0L
    private var recStartedMs = 0L
    private var recLastFrameMs = 0L
    private var recPendingEvent: PendingVideoEvent? = null
    private var recDetectedPerson: MediaPersonTag? = null

    @Volatile
    private var stopRequested = false

    @Volatile
    private var lastAutoFinalizedManual: Pair<Long, Triple<String, String, Long>>? = null

    private data class DetachedRecording(
        val encoder: LocalH264VideoEncoder,
        val kind: String?,
        val pendingEvent: PendingVideoEvent?,
        val detectedPerson: MediaPersonTag? = null
    )

    // Schedule trackers
    private val lastSchedulePhotoMs = HashMap<String, Long>()
    private val lastScheduleVideoEndMs = HashMap<String, Long>()
    private var lastRetentionCleanupMs = 0L

    fun init(ctx: Context) {
        val c = ctx.applicationContext
        appCtx = c
        if (initializedOnce) return
        val shouldClean = lock.withLock {
            if (initializedOnce) false else {
                initializedOnce = true
                true
            }
        }
        if (shouldClean) {
            // Clean orphaned .tmp_*.mp4 from a prior crash ONCE at process start — NEVER during active recordings!
            LocalMediaStore.cleanupTempFiles(c)
            reloadSettings(c)
        }
    }

    private fun ensureWatchdogStartedLocked() {
        if (watchdogStarted) return
        watchdogStarted = true
        thread(isDaemon = true, name = "LocalRecWatchdog") {
            while (true) {
                val detached = lock.withLock {
                    while (activeEncoder == null) {
                        try {
                            watchdogCond.await()
                        } catch (_: InterruptedException) {
                            return@thread
                        }
                    }
                    try {
                        watchdogCond.await(500L, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        return@thread
                    }
                    val enc = activeEncoder ?: return@withLock null
                    val now = System.currentTimeMillis()
                    val expired = now >= recEndMs
                    val stalled = enc.framesWritten > 0 && (now - recLastFrameMs) > 6500L
                    val neverFed = enc.framesWritten == 0 && (now - recStartedMs) > 9500L
                    if (expired || stalled || neverFed) {
                        detachRecordingLocked()
                    } else null
                }
                if (detached != null) {
                    recorderIoExecutor.execute {
                        finalizeDetachedRecording(detached, fromManualStop = false)
                    }
                }
            }
        }
    }

    fun reloadSettings(ctx: Context) {
        appCtx = ctx.applicationContext
        settingsJson = LocalMediaStore.loadSettings(ctx)
        FaceAiEngine.reloadFaceCache(ctx)
    }

    /** Lock-free status check safe to call on Dispatchers.Main with zero lock contention. */
    fun isRecordingActive(): Boolean = recordingActiveFlag.get()

    /**
     * Called when the live stream stops or app exits: finalizes any active recording asynchronously,
     * releases pre-buffer RAM, and resets stale AI overlays cleanly.
     */
    fun onStreamStopped() {
        val detached = lock.withLock {
            preBuffer.clear()
            prevLuma = null
            loiterAccumSec = 0.0
            motionStreak = 0
            tamperDarkStreak = 0
            prevUnknownPresent = false
            unknownConsecutiveStreak = 0
            prevFaceSeen = false
            lastOverlays = emptyList()
            lastFaceDetectMs = 0L
            detachRecordingLocked()
        }
        _overlayState.update { cur ->
            LiveAiOverlayState(
                recordingActive = false,
                aiReady = cur.aiReady,
                updatedAtMs = System.currentTimeMillis()
            )
        }
        if (detached != null) {
            recorderIoExecutor.execute {
                finalizeDetachedRecording(detached, fromManualStop = false)
            }
        }
    }

    fun pushRecordingFrameOnly(ctx: Context, jpegBytes: ByteArray): JSONObject {
        init(ctx)
        LocalMediaStore.updateLatestFrame(jpegBytes)
        // Yield immediately if user tapped Stop so stopManualRecording never blocks behind queued frames!
        if (stopRequested) {
            return JSONObject()
                .put("ok", true)
                .put("recording_active", false)
                .put("frames", 0)
        }
        val enc = lock.withLock {
            if (stopRequested) null else activeEncoder
        }
        if (enc == null) {
            return JSONObject()
                .put("ok", true)
                .put("recording_active", false)
                .put("frames", 0)
        }
        var framesNow = 0
        synchronized(encoderWriteLock) {
            if (activeEncoder === enc && !stopRequested) {
                enc.writeJpegFrame(jpegBytes)
                framesNow = enc.framesWritten
            }
        }
        val now = System.currentTimeMillis()
        var detachedForFinalize: DetachedRecording? = null
        var activeNow = false
        lock.withLock {
            if (activeEncoder === enc && !stopRequested) {
                recLastFrameMs = now
                if (now >= recEndMs) {
                    detachedForFinalize = detachRecordingLocked()
                    activeNow = false
                } else {
                    activeNow = true
                }
            }
        }
        val toFin = detachedForFinalize
        if (toFin != null) {
            val fin = finalizeDetachedRecording(toFin, fromManualStop = false)
            return JSONObject()
                .put("ok", true)
                .put("recording_active", false)
                .put("filename", fin?.first ?: JSONObject.NULL)
                .put("size_bytes", fin?.third ?: 0L)
        }
        return JSONObject()
            .put("ok", true)
            .put("recording_active", activeNow)
            .put("frames", framesNow)
    }

    fun startManualRecording(ctx: Context, seconds: Int = 60, fps: Int = 8): JSONObject {
        init(ctx)
        val latest = LocalMediaStore.latestFrameJpeg
            ?: lock.withLock { preBuffer.lastOrNull()?.second }
            ?: return JSONObject().put("ok", false).put("error", "انتظر بدء البث المباشر أولاً")
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(latest, 0, latest.size, opts)
        val w = opts.outWidth.takeIf { it > 0 } ?: 640
        val h = opts.outHeight.takeIf { it > 0 } ?: 360
        stopRequested = false
        lastAutoFinalizedManual = null

        // Detach and fully release any non-manual hardware encoder BEFORE allocating a new AVC encoder!
        val previousDetached = lock.withLock {
            if (activeEncoder != null && recKind != "manual_record") {
                detachRecordingLocked()
            } else null
        }
        if (previousDetached != null) {
            finalizeDetachedRecording(previousDetached, fromManualStop = false)
        }

        val startedPair = lock.withLock {
            val started = startRecordingLocked(ctx, w, h, seconds, "manual_record", fps, includePreBuffer = false)
                ?: return@withLock null
            started.first to activeEncoder
        } ?: return JSONObject().put("ok", false).put("error", "تعذر بدء تسجيل الفيديو")

        val (startedName, enc) = startedPair
        if (enc != null) {
            synchronized(encoderWriteLock) {
                if (activeEncoder === enc && !stopRequested) {
                    enc.writeJpegFrame(latest)
                }
            }
            lock.withLock {
                if (activeEncoder === enc) recLastFrameMs = System.currentTimeMillis()
            }
        }
        return JSONObject()
            .put("ok", true)
            .put("recording_active", true)
            .put("filename", startedName)
            .put("url", "/media/recordings/$startedName")
    }

    fun stopManualRecording(ctx: Context): JSONObject {
        init(ctx)
        // Signal queued frame pushes to yield immediately BEFORE acquiring lock!
        stopRequested = true
        return try {
            val detached = lock.withLock { detachRecordingLocked() }
            if (detached != null) {
                val fin = finalizeDetachedRecording(detached, fromManualStop = true)
                if (fin != null) {
                    JSONObject()
                        .put("ok", true)
                        .put("filename", fin.first)
                        .put("url", fin.second)
                        .put("size_bytes", fin.third)
                } else {
                    JSONObject()
                        .put("ok", false)
                        .put("error", "تعذر حفظ مقطع الفيديو (المقطع قصير جداً)")
                        .put("filename", JSONObject.NULL)
                        .put("size_bytes", 0)
                }
            } else {
                // If watchdog/max-duration finalized the manual clip just moments ago, return that saved clip cleanly!
                val recent = lastAutoFinalizedManual
                lastAutoFinalizedManual = null
                if (recent != null && (System.currentTimeMillis() - recent.first) <= 15_000L) {
                    val fin = recent.second
                    JSONObject()
                        .put("ok", true)
                        .put("filename", fin.first)
                        .put("url", fin.second)
                        .put("size_bytes", fin.third)
                } else {
                    JSONObject().put("ok", true).put("filename", JSONObject.NULL).put("size_bytes", 0)
                }
            }
        } finally {
            stopRequested = false
        }
    }

    /**
     * Starts a new encoder or extends an active one. Returns (filename, preBufferFramesToWriteOutsideLock).
     * Never encodes pre-buffer JPEGs or finalizes old encoders while holding `lock`!
     */
    private fun startRecordingLocked(
        ctx: Context,
        w: Int,
        h: Int,
        seconds: Int,
        kind: String,
        fps: Int,
        includePreBuffer: Boolean
    ): Pair<String, List<Pair<Long, ByteArray>>>? {
        val now = System.currentTimeMillis()
        if (activeEncoder != null) {
            recEndMs = max(recEndMs, now + max(5, seconds) * 1000L)
            return (recFilename ?: return null) to emptyList()
        }
        val prefix = when {
            kind.startsWith("suspicious") -> "suspicious"
            kind.startsWith("scheduled") -> "sched"
            else -> "rec"
        }
        val fname = "${prefix}_${LocalMediaStore.fileStamp()}.mp4"
        val enc = LocalH264VideoEncoder(ctx, fname, w, h, fps = fps.coerceIn(2, 15))
        if (!enc.start()) return null

        activeEncoder = enc
        recordingActiveFlag.set(true)
        ensureWatchdogStartedLocked()
        watchdogCond.signalAll()
        recKind = kind
        recFilename = fname
        recStartedMs = now
        recLastFrameMs = now
        recEndMs = now + max(5, seconds) * 1000L
        recPendingEvent = null
        recDetectedPerson = null

        val preFrames = if (includePreBuffer) {
            val rules = settingsJson?.optJSONObject("suspicious_rules")
            val preSecs = rules?.optInt("pre_buffer_seconds", 12) ?: 12
            val cutoff = now - preSecs * 1000L
            preBuffer.filter { it.first >= cutoff }.toList()
        } else emptyList()
        _overlayState.update { it.copy(recordingActive = true) }
        return fname to preFrames
    }

    private fun detachRecordingLocked(): DetachedRecording? {
        val enc = activeEncoder ?: return null
        val detached = DetachedRecording(enc, recKind, recPendingEvent, recDetectedPerson)
        activeEncoder = null
        recordingActiveFlag.set(false)
        recKind = null
        recFilename = null
        recEndMs = 0L
        recPendingEvent = null
        recDetectedPerson = null
        _overlayState.update { it.copy(recordingActive = false) }
        return detached
    }

    private fun finalizeDetachedRecording(
        detached: DetachedRecording,
        fromManualStop: Boolean
    ): Triple<String, String, Long>? {
        val rawRes = synchronized(encoderWriteLock) {
            detached.encoder.finish()
        }
        val finalRes = if (rawRes != null && appCtx != null) {
            val ctx = appCtx!!
            val outFile = java.io.File(LocalMediaStore.recordingsDir(ctx), rawRes.first)
            val plainSize = LocalMediaStore.encryptRecordingFileInPlace(ctx, outFile)
            val fin = Triple(rawRes.first, rawRes.second, plainSize)
            if (plainSize >= 1024L) {
                detached.detectedPerson?.let { person ->
                    LocalMediaStore.tagMediaWithPerson(
                        ctx, fin.second, person.faceId, person.personName, person.personRole
                    )
                }
                val pending = detached.pendingEvent
                if (pending != null) {
                    val patched = pending.targetEventId != null &&
                        LocalMediaStore.patchEventVideoUrl(ctx, pending.targetEventId, fin.second, pending.details)
                    if (!patched) {
                        LocalMediaStore.pushEvent(
                            ctx,
                            pending.kind,
                            pending.severity,
                            pending.title,
                            pending.details,
                            snapshotUrl = pending.snapshotUrl,
                            videoUrl = fin.second,
                            faceId = pending.faceId ?: detached.detectedPerson?.faceId,
                            personName = pending.personName ?: detached.detectedPerson?.personName,
                            personRole = pending.personRole ?: detached.detectedPerson?.personRole
                        )
                    }
                    if (pending.kind == "scheduled_video") {
                        SmartNotificationCenter.dispatch(
                            ctx = ctx,
                            payload = NotificationEventPayload(
                                kind = "scheduled_video",
                                severity = pending.severity,
                                title = pending.title,
                                details = pending.details,
                                scheduleName = pending.scheduleName,
                                snapshotUrl = pending.snapshotUrl,
                                videoUrl = fin.second
                            )
                        )
                    }
                } else if (detached.kind == "manual_record") {
                    LocalMediaStore.pushEvent(
                        ctx, "scheduled_video", "info",
                        "تسجيل فيديو يدوي",
                        "مقطع فيديو محفوظ",
                        videoUrl = fin.second
                    )
                    if (!fromManualStop) {
                        lastAutoFinalizedManual = System.currentTimeMillis() to fin
                    }
                }
            }
            fin
        } else rawRes
        _overlayState.update { it.copy(recordingActive = recordingActiveFlag.get()) }
        return finalRes
    }

    /**
     * Full on-device frame analysis (called at ~1.6 FPS from mobile_player.html over 127.0.0.1):
     *   1. ROI Motion & Lens Tamper check (gap-protected + streak-protected!)
     *   2. ONNX Runtime YuNet + SFace Face Detection & Recognition
     *   3. Known/Unknown visitor events + Suspicious Behavior rules + Pre-Event H.264 Auto-Record
     *   4. Smart Local Scheduled Photo / Video Engine + Auto Retention Cleanup
     */
    fun analyzeFrame(ctx: Context, jpegBytes: ByteArray): JSONObject {
        init(ctx)
        val bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
            ?: return JSONObject().put("ok", false)

        return try {
            analyzeDecodedBitmap(ctx, bmp, jpegBytes)
        } finally {
            bmp.recycle()
        }
    }

    private fun getRoiMask(roiPoly: List<Pair<Float, Float>>): Pair<BooleanArray, Int> {
        val key = buildString(roiPoly.size * 12) {
            for ((x, y) in roiPoly) {
                append((x * 1000f).toInt()).append(',').append((y * 1000f).toInt()).append(';')
            }
        }
        val existing = cachedRoiMask
        if (existing != null && cachedRoiKey == key) {
            return existing to cachedRoiTotalPixels
        }
        val mask = BooleanArray(LUMA_W * LUMA_H)
        var count = 0
        for (py in 0 until LUMA_H) {
            val ny = py.toFloat() / LUMA_H
            val rowOff = py * LUMA_W
            for (px in 0 until LUMA_W) {
                val nx = px.toFloat() / LUMA_W
                if (pointInPolygon(nx, ny, roiPoly)) {
                    mask[rowOff + px] = true
                    count++
                }
            }
        }
        cachedRoiKey = key
        cachedRoiMask = mask
        cachedRoiTotalPixels = count
        return mask to count
    }

    private fun analyzeDecodedBitmap(ctx: Context, bmp: Bitmap, jpegBytes: ByteArray): JSONObject {
        val now = System.currentTimeMillis()
        val w = bmp.width
        val h = bmp.height
        val cfg = settingsJson ?: LocalMediaStore.loadSettings(ctx).also { settingsJson = it }
        val roiPoly = parseRoiPolygon(cfg.optJSONArray("roi_polygon"))
        val rules = cfg.optJSONObject("suspicious_rules") ?: JSONObject()
        val susEnabled = rules.optBoolean("enabled", true)
        val faceThresh = rules.optDouble("face_match_threshold", 0.36).toFloat()
        val loiterLimit = rules.optDouble("loiter_seconds", 15.0)
        val autoRecSecs = rules.optInt("auto_record_seconds", 20)
        val tamperThresh = rules.optDouble("tamper_dark_threshold", 16.0)

        // Downsampled grayscale for fast (<1ms) motion & luminance analysis BEFORE heavy YuNet CNN!
        val small = Bitmap.createScaledBitmap(bmp, LUMA_W, LUMA_H, false)
        val smallPx = IntArray(LUMA_W * LUMA_H)
        try {
            small.getPixels(smallPx, 0, LUMA_W, 0, 0, LUMA_W, LUMA_H)
        } finally {
            if (small !== bmp) small.recycle()
        }

        val luma = ByteArray(LUMA_W * LUMA_H)
        var sumLum = 0.0
        for (i in smallPx.indices) {
            val px = smallPx[i]
            val r = (px shr 16) and 0xFF
            val g = (px shr 8) and 0xFF
            val b = px and 0xFF
            val y = (r * 77 + g * 150 + b * 29) shr 8
            luma[i] = y.toByte()
            sumLum += y
        }
        val meanLum = sumLum / luma.size
        var varLum = 0.0
        for (b in luma) {
            val d = (b.toInt() and 0xFF) - meanLum
            varLum += d * d
        }
        val stdLum = kotlin.math.sqrt(varLum / luma.size)
        // Skip pure digital-black unrendered frames (real occluded camera sensors always have CMOS noise)
        if (meanLum < 1.2 && stdLum < 0.8) {
            return JSONObject().put("ok", true).put("skipped", "blank_frame")
        }
        // Store only verified non-black frames so instant snapshots never save a blank image
        LocalMediaStore.updateLatestFrame(jpegBytes)

        // Detect monochrome Night-IR scenes directly from already-extracted smallPx (handles bright IR walls > 75 luma!)
        val sceneStats = NightIrVisionPolicy.analyzeScene(smallPx)

        // Fast cached-mask ROI motion + multi-blob Person/Vehicle vs Shadow check (<0.5ms!) BEFORE invoking heavy ONNX YuNet CNN
        val (roiMask, totalInRoi) = getRoiMask(roiPoly)
        var motionInRoi = false
        var vehicleCandidateNow = false
        var personCandidateNow = false
        var personBlobCountNow = 0
        var dtSec = 999.0
        var isContinuous = false
        var shouldRunFaceAi = true
        lock.withLock {
            dtSec = if (lastAnalyzeMs > 0L) (now - lastAnalyzeMs) / 1000.0 else 999.0
            isContinuous = dtSec in 0.05..3.5
            lastAnalyzeMs = now
            if (!isContinuous) {
                prevLuma = luma
                loiterAccumSec = 0.0
                motionStreak = 0
                tamperDarkStreak = 0
                shouldRunFaceAi = true
            } else {
                val prev = prevLuma
                if (prev != null && prev.size == luma.size && totalInRoi > 0) {
                    var changedInRoi = 0
                    for (i in luma.indices) {
                        if (roiMask[i]) {
                            val diff = abs((luma[i].toInt() and 0xFF) - (prev[i].toInt() and 0xFF))
                            if (diff > 40) changedInRoi++
                        }
                    }
                    // Require significant close-up movement (>12% of ROI) OR coherent Night-IR upright person / vehicle blob!
                    val motionMetrics = VehicleShadowClassifier.analyze(prev, luma, LUMA_W, LUMA_H, roiMask)
                    vehicleCandidateNow = motionMetrics.isVehicleCandidate
                    personCandidateNow = motionMetrics.isPersonCandidate
                    personBlobCountNow = motionMetrics.personBlobCount
                    if (changedInRoi.toDouble() / totalInRoi.toDouble() > 0.12 ||
                        vehicleCandidateNow ||
                        personCandidateNow
                    ) {
                        motionInRoi = true
                    }
                }
                prevLuma = luma
                motionStreak = if (motionInRoi) motionStreak + 1 else 0
                // Adaptive Motion-Gated AI: on completely static doorways with no face present,
                // run YuNet once every 3.2s (or 8.0s in Power-Save / Battery Saver mode) instead of every 750ms.
                // NEVER throttle during an on-demand Headless background burst (person may be standing still looking at the door)!
                val staticScene = !motionInRoi && !prevFaceSeen && !prevUnknownPresent
                val throttleMs = if (staticScene && !headlessModeSuppressGenericMotion) {
                    val sysSaver = runCatching {
                        (ctx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)?.isPowerSaveMode == true
                    }.getOrDefault(false)
                    if (powerSaveEnabled || sysSaver) 8_000L else 3_200L
                } else 0L
                shouldRunFaceAi = headlessModeSuppressGenericMotion || !staticScene || (now - lastFaceDetectMs >= throttleMs)
            }
        }

        // Run ONNX Face Detection & Recognition OUTSIDE main lock so recording watchdog stays responsive
        if (now - lastNightCheckMs > 30_000L) {
            lastNightCheckMs = now
            NightWatchTransitionTracker.checkAndNotify(ctx, rules)
        }
        val aiReady = FaceAiEngine.ensureInitialized(ctx)
        val overlays = mutableListOf<RecognizedFaceOverlay>()
        val knownInRoi = mutableListOf<KnownFaceDetection>()
        var unknownInRoi = false
        var unknownQualityPass = false
        var maxUnknownDetScore = 0f
        var primaryUnknownEmbedding: FloatArray? = null

        if (aiReady && shouldRunFaceAi) {
            lastFaceDetectMs = now
            val detThresh = NightIrVisionPolicy.recommendedFaceThreshold(
                isNightIr = sceneStats.isNightIr,
                headlessBurst = headlessModeSuppressGenericMotion
            )
            var rawFaces = FaceAiEngine.detectFaces(ctx, bmp, scoreThreshold = detThresh)
            var boostedBmp: Bitmap? = null
            var faceSourceBmp: Bitmap = bmp
            try {
                // Night-IR clipped-CDF CLAHE + adaptive gamma retry whenever monochrome/low-light raw YuNet finds 0 faces!
                if (rawFaces.isEmpty() && sceneStats.isNightIr && (headlessModeSuppressGenericMotion || motionInRoi)) {
                    boostedBmp = createLowLightBoostedBitmap(bmp)
                    if (boostedBmp != null) {
                        val retryThresh = (detThresh - 0.04f).coerceAtLeast(0.44f)
                        val boostedFaces = FaceAiEngine.detectFaces(ctx, boostedBmp, scoreThreshold = retryThresh)
                        if (boostedFaces.isNotEmpty()) {
                            rawFaces = boostedFaces
                            faceSourceBmp = boostedBmp
                        }
                    }
                }
                val faceFrameW = faceSourceBmp.width
                for (f in rawFaces) {
                    val cx = (f.x + f.w * 0.5f) / w.toFloat()
                    val cy = (f.y + f.h * 0.5f) / h.toFloat()
                    // During on-demand headless bursts, never drop a clear human face near the doorway edge!
                    val inRoi = headlessModeSuppressGenericMotion || pointInPolygon(cx, cy, roiPoly)
                    // Align & score strictly on `faceSourceBmp` (CLAHE-boosted when Night-IR retry detected the face!)
                    val aligned = FaceAiEngine.alignFace112(faceSourceBmp, f.landmarks)
                    val feat = try {
                        FaceAiEngine.extractEmbedding(ctx, aligned)
                    } finally {
                        aligned.recycle()
                    }
                    val match = if (feat != null) FaceAiEngine.matchEmbeddingDetailed(feat) else null
                    val bestName = match?.name
                    val bestScore = match?.score ?: 0f
                    val sharp = FaceAiEngine.computeLaplacianSharpness(faceSourceBmp, f)
                    val acceptedMatch = match?.takeIf {
                        KnownFaceQualityGate.acceptKnownMatch(
                            faceW = f.w,
                            faceH = f.h,
                            detScore = f.score,
                            sharpness = sharp,
                            matchScore = bestScore,
                            matchMargin = it.margin,
                            baseFaceThresh = faceThresh,
                            isNightIr = sceneStats.isNightIr,
                            frameWidth = faceFrameW
                        )
                    }
                    val isKnown = acceptedMatch != null
                    if (inRoi) {
                        if (acceptedMatch != null && feat != null) {
                            val maxCos = FaceAiEngine.maxCosineForFace(acceptedMatch.id, feat)
                            knownInRoi.add(KnownFaceDetection(acceptedMatch, f, feat, sharp, maxCos))
                        } else if (!isKnown && bestScore < faceThresh) {
                            unknownInRoi = true
                            // Quality gate for unknown-stranger alerting (frameWidth-scaled, aspect + detScore + sharpness!)
                            if (KnownFaceQualityGate.isPlausibleUnknownFace(
                                    faceW = f.w,
                                    faceH = f.h,
                                    detScore = f.score,
                                    sharpness = sharp,
                                    bestKnownScore = bestScore,
                                    baseFaceThresh = faceThresh,
                                    isNightIr = sceneStats.isNightIr,
                                    frameWidth = faceFrameW
                                )
                            ) {
                                unknownQualityPass = true
                                if (f.score > maxUnknownDetScore) maxUnknownDetScore = f.score
                                if (primaryUnknownEmbedding == null && feat != null) {
                                    primaryUnknownEmbedding = feat
                                }
                            }
                        }
                    }
                    overlays.add(
                        RecognizedFaceOverlay(
                            bboxNorm = floatArrayOf(
                                (f.x / w).coerceIn(0f, 1f),
                                (f.y / h).coerceIn(0f, 1f),
                                (f.w / w).coerceIn(0f, 1f),
                                (f.h / h).coerceIn(0f, 1f)
                            ),
                            known = isKnown,
                            name = if (isKnown && bestName != null) bestName else "مجهول",
                            score = bestScore,
                            inRoi = inRoi
                        )
                    )
                }
            } finally {
                boostedBmp?.recycle()
            }
            prevFaceSeen = overlays.isNotEmpty()
            lastOverlays = overlays
        } else {
            overlays.addAll(lastOverlays)
        }

        // Prepare adaptive learning crops OUTSIDE lock ONLY for candidates passing quality/cooldown/dedup policy!
        val adaptiveActions = HashMap<String, Pair<AdaptiveLearningAction, ByteArray?>>()
        for (kd in knownInRoi) {
            val prevLearn = lock.withLock { lastAdaptiveLearnMs[kd.match.id] ?: 0L }
            val decision = SmartAdaptiveLearningPolicy.decide(
                learningPercent = kd.match.learningPercent,
                matchScore = kd.match.score,
                matchMargin = kd.match.margin,
                faceWidthPx = kd.rawFace.w,
                faceHeightPx = kd.rawFace.h,
                sharpness = kd.sharpness,
                maxExistingCosine = kd.maxExistingCosine,
                nowMs = now,
                lastLearnedOrSuggestedMs = prevLearn
            )
            if (decision != AdaptiveLearningAction.SKIP) {
                val crop = FaceAiEngine.cropFaceJpegBytes(bmp, kd.rawFace)
                if (crop != null && crop.isNotEmpty()) {
                    adaptiveActions[kd.match.id] = decision to crop
                }
            }
        }

        var suspiciousActive = false
        var suspiciousReason = ""
        var loiterElapsed = 0.0
        var recActiveNow = false
        var unknownConfirmedNow = false
        val preFramesToEncode = mutableListOf<Pair<Long, ByteArray>>()
        var encoderToFeed: LocalH264VideoEncoder? = null
        var expiredDetached: DetachedRecording? = null
        var retentionDaysToRun: Int? = null

        lock.withLock {
            // Unconditional hourly disk retention cleanup (even when all schedules are disabled!)
            if (now - lastRetentionCleanupMs > 3_600_000L) {
                lastRetentionCleanupMs = now
                retentionDaysToRun = rules.optInt("retention_days", 14).coerceIn(1, 90)
            }

            // Tag active recording with recognized known person so RecordingsPage displays their profile badge!
            if (activeEncoder != null && knownInRoi.isNotEmpty() && recDetectedPerson == null) {
                val topKnown = knownInRoi.maxByOrNull { it.match.score }!!.match
                recDetectedPerson = MediaPersonTag(topKnown.id, topKnown.name, topKnown.role, now)
            }

            // 3. Known Face Visitor Events + Smart Adaptive Learning (Auto-Learn <85% / Suggest >=85%)
            for (kd in knownInRoi) {
                val kMatch = kd.match
                val kName = kMatch.name
                val kRole = kMatch.role
                val kScorePct = (kMatch.score * 100).toInt().coerceIn(1, 100)
                val adaptive = adaptiveActions[kMatch.id]
                var autoLearnedNow = false
                var createdSuggestion: FaceLearningSuggestion? = null

                val prevTs = lastKnownSeenMs[kName] ?: 0L
                val bypassCd = headlessBypassFaceCooldown
                val willEmitEvent = bypassCd || now - prevTs > 90_000L
                val savedSnapUrl = if (willEmitEvent) {
                    LocalMediaStore.saveSnapshotBytes(ctx, jpegBytes, "known").second
                } else null

                if (adaptive != null) {
                    val (action, cropBytes) = adaptive
                    if (action == AdaptiveLearningAction.AUTO_ENROLL && cropBytes != null) {
                        val out = FaceAiEngine.addSampleDirect(
                            ctx = ctx,
                            faceId = kMatch.id,
                            embedding = kd.embedding,
                            qualityScore = kd.sharpness,
                            faceCropJpeg = cropBytes,
                            source = FaceSampleRecord.SOURCE_AUTO_LEARN,
                            isUserVerified = false,
                            sourceMediaUrl = savedSnapUrl
                        )
                        if (out.status == LocalMediaStore.AppendEmbeddingStatus.ADDED ||
                            out.status == LocalMediaStore.AppendEmbeddingStatus.REPLACED_WEAKER
                        ) {
                            lastAdaptiveLearnMs[kMatch.id] = now
                            autoLearnedNow = true
                        }
                    } else if (action == AdaptiveLearningAction.SUGGEST_FOR_APPROVAL && cropBytes != null) {
                        createdSuggestion = LocalMediaStore.addLearningSuggestion(
                            ctx = ctx,
                            faceId = kMatch.id,
                            personName = kName,
                            personRole = kRole,
                            embedding = kd.embedding,
                            qualityScore = kd.sharpness,
                            matchScore = kMatch.score,
                            faceCropJpeg = cropBytes,
                            eventId = null
                        )
                        if (createdSuggestion != null) {
                            lastAdaptiveLearnMs[kMatch.id] = now
                        }
                    }
                }

                if (willEmitEvent && savedSnapUrl != null) {
                    if (bypassCd) headlessBypassFaceCooldown = false
                    lastKnownSeenMs[kName] = now
                    val snapUrl = savedSnapUrl
                    LocalMediaStore.tagMediaWithPerson(ctx, snapUrl, kMatch.id, kName, kRole)
                    val roleTag = if (kRole.isNotBlank()) " ($kRole)" else ""
                    val learnSuffix = if (autoLearnedNow) " • تم تعزيز التعرف تلقائياً" else ""
                    val pushedEv = LocalMediaStore.pushEvent(
                        ctx = ctx,
                        kind = "face_known",
                        severity = "info",
                        title = "تم التعرف على: $kName$roleTag",
                        details = "وصل $kName$roleTag أمام الباب (تطابق $kScorePct%)$learnSuffix",
                        snapshotUrl = snapUrl,
                        faceId = kMatch.id,
                        personName = kName,
                        personRole = kRole,
                        suggestionId = createdSuggestion?.id
                    )
                    if (createdSuggestion != null) {
                        LocalMediaStore.attachEventIdToSuggestion(ctx, createdSuggestion.id, pushedEv.id)
                    }
                    if (!headlessSuppressFaceNotifications) {
                        val replaceId = headlessDoorbellReplaceNotifId
                        if (replaceId != null) headlessDoorbellReplaceNotifId = null
                        SmartNotificationCenter.dispatch(
                            ctx = ctx,
                            payload = NotificationEventPayload(
                                kind = "face_known",
                                severity = "info",
                                personName = kName,
                                personRole = kRole,
                                matchConfidencePct = kScorePct,
                                snapshotUrl = snapUrl,
                                fallbackImageUrl = kMatch.imageUrl,
                                inlineJpegBytes = jpegBytes,
                                replaceNotificationId = replaceId,
                                silentUpdate = replaceId != null
                            ),
                            bypassCooldown = bypassCd || replaceId != null
                        )
                    }
                }
            }

            // Require consecutive quality-gated unknown frames (1 strong frame in Night-IR burst, 2 in normal daylight)
            val requiredUnknownStreak = NightIrVisionPolicy.recommendedUnknownConfirmStreak(
                isNightIr = sceneStats.isNightIr,
                headlessBurst = headlessModeSuppressGenericMotion,
                bestFaceScore = maxUnknownDetScore
            )
            if (unknownInRoi && unknownQualityPass && knownInRoi.isEmpty()) {
                unknownConsecutiveStreak++
            } else {
                unknownConsecutiveStreak = 0
            }
            val confirmedUnknownEntry = unknownConsecutiveStreak >= requiredUnknownStreak && !prevUnknownPresent
            if (confirmedUnknownEntry) {
                unknownVisitClusters.addLast(now to primaryUnknownEmbedding)
                while (unknownVisitClusters.size > 40) unknownVisitClusters.removeFirst()
                val bypassUnk = headlessBypassFaceCooldown
                if (bypassUnk || now - lastUnknownEventMs > 35_000L) {
                    if (bypassUnk) headlessBypassFaceCooldown = false
                    lastUnknownEventMs = now
                    val (_, snapUrl) = LocalMediaStore.saveSnapshotBytes(ctx, jpegBytes, "unknown")
                    val pushRes = LocalMediaStore.pushEventDetailed(
                        ctx, "face_unknown", "warning",
                        "شخص مجهول أمام الباب",
                        "وجه غير مسجل أمام الباب",
                        snapshotUrl = snapUrl
                    )
                    if (!pushRes.suppressed && !headlessSuppressFaceNotifications) {
                        val replaceId = headlessDoorbellReplaceNotifId
                        if (replaceId != null) headlessDoorbellReplaceNotifId = null
                        SmartNotificationCenter.dispatch(
                            ctx = ctx,
                            payload = NotificationEventPayload(
                                kind = "face_unknown",
                                severity = "warning",
                                snapshotUrl = snapUrl,
                                inlineJpegBytes = jpegBytes,
                                replaceNotificationId = replaceId,
                                silentUpdate = replaceId != null
                            ),
                            bypassCooldown = bypassUnk || replaceId != null
                        )
                    }
                }
            }
            unknownConfirmedNow = unknownConsecutiveStreak >= requiredUnknownStreak
            prevUnknownPresent = unknownConfirmedNow

            // 4. Suspicious Behavior Engine (strictly continuous stream, never hijacks manual recording!)
            if (susEnabled && isContinuous) {
                // Rule A: Loitering (unknown human face OR sustained large close-up door-area motion >= 3 frames)
                if (unknownInRoi || (motionStreak >= 3 && knownInRoi.isEmpty())) {
                    loiterAccumSec += min(dtSec, 1.5)
                    loiterElapsed = loiterAccumSec
                    if (loiterElapsed >= loiterLimit) {
                        suspiciousActive = true
                        suspiciousReason = "تسكع / وقوف مشبوه قرب الباب (${loiterElapsed.toInt()}ث)"
                        if (now - lastLoiterAlertMs > 60_000L) {
                            lastLoiterAlertMs = now
                            val (_, snapUrl) = LocalMediaStore.saveSnapshotBytes(ctx, jpegBytes, "suspicious_loiter")
                            val startedRec = if (recKind != "manual_record") {
                                startRecordingLocked(ctx, w, h, autoRecSecs, "suspicious_loitering", fps = 2, includePreBuffer = true)
                            } else null
                            val vid = startedRec?.first
                            if (startedRec != null && startedRec.second.isNotEmpty()) {
                                preFramesToEncode.addAll(startedRec.second)
                            }
                            // Publish immediate alert with real snapshot; patch videoUrl onto this exact event once encrypted MP4 finishes!
                            val initialEv = LocalMediaStore.pushEvent(
                                ctx, "suspicious_loitering", "critical",
                                "سلوك مشبوه: وقوف طويل أمام الباب",
                                "$suspiciousReason — جارٍ تسجيل المقطع تلقائياً",
                                snapshotUrl = snapUrl,
                                videoUrl = null
                            )
                            if (vid != null && recPendingEvent == null) {
                                recPendingEvent = PendingVideoEvent(
                                    kind = "suspicious_loitering",
                                    severity = "critical",
                                    title = "سلوك مشبوه: وقوف طويل أمام الباب",
                                    details = "$suspiciousReason — اكتمل حفظ مقطع الفيديو",
                                    snapshotUrl = snapUrl,
                                    targetEventId = initialEv.id
                                )
                            }
                            SmartNotificationCenter.dispatch(
                                ctx = ctx,
                                payload = NotificationEventPayload(
                                    kind = "suspicious_loitering",
                                    severity = "critical",
                                    details = suspiciousReason,
                                    loiterSec = loiterElapsed.toInt(),
                                    snapshotUrl = snapUrl,
                                    inlineJpegBytes = jpegBytes
                                )
                            )
                        }
                    }
                } else {
                    loiterAccumSec = max(0.0, loiterAccumSec - dtSec * 1.5)
                }

                // Rule B: Night Watch
                if (rules.optBoolean("night_watch_enabled", true) && (unknownInRoi || motionStreak >= 2)) {
                    if (inTimeWindow(rules.optString("night_start", "00:00"), rules.optString("night_end", "05:30"))) {
                        suspiciousActive = true
                        suspiciousReason = "حركة ليلية في ساعات المراقبة الحساسة"
                        if (now - lastNightAlertMs > 90_000L) {
                            lastNightAlertMs = now
                            val (_, snapUrl) = LocalMediaStore.saveSnapshotBytes(ctx, jpegBytes, "suspicious_night")
                            val startedRec = if (recKind != "manual_record") {
                                startRecordingLocked(ctx, w, h, autoRecSecs, "suspicious_night", fps = 2, includePreBuffer = true)
                            } else null
                            val vid = startedRec?.first
                            if (startedRec != null && startedRec.second.isNotEmpty()) {
                                preFramesToEncode.addAll(startedRec.second)
                            }
                            val initialEv = LocalMediaStore.pushEvent(
                                ctx, "suspicious_night", "critical",
                                "تنبيه ليلي أمام الباب",
                                "تم رصد حركة/شخص خلال ساعات المراقبة الليلية — جارٍ التسجيل تلقائياً",
                                snapshotUrl = snapUrl,
                                videoUrl = null
                            )
                            if (vid != null && recPendingEvent == null) {
                                recPendingEvent = PendingVideoEvent(
                                    kind = "suspicious_night",
                                    severity = "critical",
                                    title = "تنبيه ليلي أمام الباب",
                                    details = "تم رصد حركة/شخص ليلاً — اكتمل حفظ المقطع التلقائي",
                                    snapshotUrl = snapUrl,
                                    targetEventId = initialEv.id
                                )
                            }
                            SmartNotificationCenter.dispatch(
                                ctx = ctx,
                                payload = NotificationEventPayload(
                                    kind = "suspicious_night",
                                    severity = "critical",
                                    details = suspiciousReason,
                                    snapshotUrl = snapUrl,
                                    inlineJpegBytes = jpegBytes
                                )
                            )
                        }
                    }
                }

                // Rule C: Repeated Unknown Visits (clustered by 128-D SFace cosine >= 0.34 so distinct strangers aren't merged!)
                val repLimit = rules.optInt("repeated_visits_limit", 3)
                val repWinMs = rules.optInt("repeated_window_minutes", 60) * 60_000L
                val curEmb = primaryUnknownEmbedding
                val recentCount = if (curEmb != null) {
                    unknownVisitClusters.count { (ts, emb) ->
                        (now - ts <= repWinMs) && (emb == null || FaceAiEngine.cosineSimilarity(curEmb, emb) >= 0.34f)
                    }
                } else {
                    unknownVisitClusters.count { now - it.first <= repWinMs }
                }
                if (recentCount >= repLimit && unknownConsecutiveStreak >= 2) {
                    suspiciousActive = true
                    suspiciousReason = "تكرار مريب لزائر مجهول ($recentCount مرات)"
                    if (now - lastRepeatedAlertMs > 300_000L) {
                        lastRepeatedAlertMs = now
                        val (_, snapUrl) = LocalMediaStore.saveSnapshotBytes(ctx, jpegBytes, "suspicious_repeat")
                        val startedRec = if (recKind != "manual_record") {
                            startRecordingLocked(ctx, w, h, autoRecSecs, "suspicious_repeated", fps = 2, includePreBuffer = true)
                        } else null
                        val vid = startedRec?.first
                        if (startedRec != null && startedRec.second.isNotEmpty()) {
                            preFramesToEncode.addAll(startedRec.second)
                        }
                        val initialEv = LocalMediaStore.pushEvent(
                            ctx, "suspicious_repeated", "critical",
                            "تكرار مريب أمام الباب",
                            "تكرر ظهور شخص مجهول $recentCount مرات خلال ساعة — جارٍ التسجيل",
                            snapshotUrl = snapUrl,
                            videoUrl = null
                        )
                        if (vid != null && recPendingEvent == null) {
                            recPendingEvent = PendingVideoEvent(
                                kind = "suspicious_repeated",
                                severity = "critical",
                                title = "تكرار مريب أمام الباب",
                                details = "تكرر ظهور زائر مجهول ($recentCount مرات) — اكتمل حفظ المقطع",
                                snapshotUrl = snapUrl,
                                targetEventId = initialEv.id
                            )
                        }
                        SmartNotificationCenter.dispatch(
                            ctx = ctx,
                            payload = NotificationEventPayload(
                                kind = "suspicious_repeated",
                                severity = "critical",
                                details = suspiciousReason,
                                snapshotUrl = snapUrl,
                                inlineJpegBytes = jpegBytes
                            )
                        )
                    }
                }

                // Rule D: Lens Occlusion / Tamper (>= 8 continuous dark frames)
                if (meanLum < tamperThresh && stdLum < 6.0) {
                    tamperDarkStreak++
                    if (tamperDarkStreak >= 8) {
                        suspiciousActive = true
                        suspiciousReason = "احتمال تغطية العدسة أو عبث بالكاميرا"
                        if (now - lastTamperAlertMs > 120_000L) {
                            lastTamperAlertMs = now
                            val (_, snapUrl) = LocalMediaStore.saveSnapshotBytes(ctx, jpegBytes, "suspicious_tamper")
                            val startedRec = if (recKind != "manual_record") {
                                startRecordingLocked(ctx, w, h, autoRecSecs, "suspicious_tamper", fps = 2, includePreBuffer = true)
                            } else null
                            val vid = startedRec?.first
                            if (startedRec != null && startedRec.second.isNotEmpty()) {
                                preFramesToEncode.addAll(startedRec.second)
                            }
                            val initialEv = LocalMediaStore.pushEvent(
                                ctx, "suspicious_tamper", "critical",
                                "تحذير عبث أو تغطية الكاميرا",
                                "انخفضت إضاءة الصورة فجأة بشكل غير طبيعي — جارٍ حفظ المقطع",
                                snapshotUrl = snapUrl,
                                videoUrl = null
                            )
                            if (vid != null && recPendingEvent == null) {
                                recPendingEvent = PendingVideoEvent(
                                    kind = "suspicious_tamper",
                                    severity = "critical",
                                    title = "تحذير عبث أو تغطية الكاميرا",
                                    details = "اشتباه تغطية العدسة — اكتمل حفظ مقطع الفيديو",
                                    snapshotUrl = snapUrl,
                                    targetEventId = initialEv.id
                                )
                            }
                            SmartNotificationCenter.dispatch(
                                ctx = ctx,
                                payload = NotificationEventPayload(
                                    kind = "suspicious_tamper",
                                    severity = "critical",
                                    details = suspiciousReason,
                                    snapshotUrl = snapUrl,
                                    inlineJpegBytes = jpegBytes
                                )
                            )
                        }
                    }
                } else {
                    tamperDarkStreak = 0
                }
            }

            // 4B. Close-up ROI Person/Motion Alert (suppressed during Headless Burst so coordinator applies People+Vehicles filter cleanly!)
            if (!headlessModeSuppressGenericMotion && isContinuous && motionStreak >= 2 && knownInRoi.isEmpty() && !unknownInRoi && !suspiciousActive) {
                if (now - lastMotionEventMs > 60_000L) {
                    lastMotionEventMs = now
                    if (personCandidateNow) {
                        val (pTitle, pDetails) = NightIrVisionPolicy.formatPersonAlertTitleAndDetails(
                            personCount = personBlobCountNow,
                            isNight = sceneStats.isNightIr
                        )
                        val (_, snapUrl) = LocalMediaStore.saveSnapshotBytes(ctx, jpegBytes, "person")
                        val pushRes = LocalMediaStore.pushEventDetailed(
                            ctx, "person_detected", "warning",
                            pTitle,
                            pDetails,
                            snapshotUrl = snapUrl
                        )
                        if (!pushRes.suppressed) {
                            SmartNotificationCenter.dispatch(
                                ctx = ctx,
                                payload = NotificationEventPayload(
                                    kind = "person_detected",
                                    severity = "warning",
                                    title = pTitle,
                                    details = pDetails,
                                    snapshotUrl = snapUrl,
                                    inlineJpegBytes = jpegBytes
                                )
                            )
                        }
                    } else {
                        val (_, snapUrl) = LocalMediaStore.saveSnapshotBytes(ctx, jpegBytes, "motion")
                        val pushRes = LocalMediaStore.pushEventDetailed(
                            ctx, "motion", "info",
                            "حركة أمام الباب",
                            "حركة قرب الباب",
                            snapshotUrl = snapUrl
                        )
                        if (!pushRes.suppressed) {
                            SmartNotificationCenter.dispatch(
                                ctx = ctx,
                                payload = NotificationEventPayload(
                                    kind = "motion",
                                    severity = "info",
                                    details = "تم رصد حركة واضحة داخل نطاق مراقبة الكاميرا",
                                    snapshotUrl = snapUrl,
                                    inlineJpegBytes = jpegBytes
                                )
                            )
                        }
                    }
                }
            }

            // 5. Smart Local Schedules (Periodic JPEG Photo or Scheduled H.264 MP4 Video)
            val schedulesArr = cfg.optJSONArray("schedules")
            if (schedulesArr != null) {
                val cal = Calendar.getInstance()
                val weekdayMon0 = (cal.get(Calendar.DAY_OF_WEEK) + 5) % 7 // Mon=0 .. Sun=6
                for (i in 0 until schedulesArr.length()) {
                    val sch = schedulesArr.optJSONObject(i) ?: continue
                    if (!sch.optBoolean("enabled", false)) continue
                    val daysArr = sch.optJSONArray("days")
                    var dayOk = daysArr == null || daysArr.length() == 0
                    if (daysArr != null) {
                        for (d in 0 until daysArr.length()) {
                            if (daysArr.optInt(d, -1) == weekdayMon0) { dayOk = true; break }
                        }
                    }
                    if (!dayOk) continue
                    if (!inTimeWindow(sch.optString("start_time", "00:00"), sch.optString("end_time", "23:59"))) continue

                    val retDays = sch.optInt("retention_days", 14)
                    retentionDaysToRun?.let { curRet ->
                        retentionDaysToRun = min(curRet, retDays.coerceIn(1, 90))
                    }

                    val sid = sch.optString("id", "sch_$i")
                    val mode = sch.optString("mode", "video")
                    val schName = sch.optString("name", "جدول")
                    if (mode == "photo") {
                        val ivMs = max(5, sch.optInt("interval_seconds", 60)) * 1000L
                        val lastP = lastSchedulePhotoMs[sid] ?: 0L
                        if (now - lastP >= ivMs) {
                            lastSchedulePhotoMs[sid] = now
                            val (_, snapUrl) = LocalMediaStore.saveSnapshotBytes(ctx, jpegBytes, "sched_photo")
                            LocalMediaStore.pushEvent(
                                ctx, "scheduled_photo", "info",
                                "لقطة مجدولة ($schName)",
                                "صورة مجدولة محفوظة",
                                snapshotUrl = snapUrl
                            )
                            SmartNotificationCenter.dispatch(
                                ctx = ctx,
                                payload = NotificationEventPayload(
                                    kind = "scheduled_photo",
                                    severity = "info",
                                    scheduleName = schName,
                                    details = "تم التقاط صورة ضمن الجدول «$schName»",
                                    snapshotUrl = snapUrl,
                                    inlineJpegBytes = jpegBytes
                                )
                            )
                        }
                    } else if (mode == "video") {
                        val clipDur = max(15, sch.optInt("clip_duration_seconds", 30))
                        val nextEnd = lastScheduleVideoEndMs[sid] ?: 0L
                        if (activeEncoder == null && now >= nextEnd) {
                            val startedRec = startRecordingLocked(ctx, w, h, clipDur, "scheduled_video", fps = 2, includePreBuffer = false)
                            val vid = startedRec?.first
                            lastScheduleVideoEndMs[sid] = now + (clipDur + 2) * 1000L
                            if (vid != null) {
                                val (_, posterSnapUrl) = LocalMediaStore.saveSnapshotBytes(ctx, jpegBytes, "sched_vid")
                                // Defer scheduled_video event until the encrypted MP4 finishes finalizing on disk!
                                recPendingEvent = PendingVideoEvent(
                                    kind = "scheduled_video",
                                    severity = "info",
                                    title = "تسجيل فيديو مجدول ($schName)",
                                    details = "تم حفظ مقطع فيديو مجدول ($clipDur ثانية) محلياً",
                                    snapshotUrl = posterSnapUrl,
                                    scheduleName = schName
                                )
                            }
                        }
                    }
                }
            }

            // 6. Update Circular Pre-Event Buffer & Capture Active Encoder Ref (encode OUTSIDE lock!)
            preBuffer.addLast(now to jpegBytes)
            while (preBuffer.size > 40) preBuffer.removeFirst()

            val enc = activeEncoder
            if (enc != null) {
                encoderToFeed = enc
                recLastFrameMs = now
                if (now >= recEndMs) {
                    expiredDetached = detachRecordingLocked()
                }
            }
            recActiveNow = activeEncoder != null
        }

        // Encode pre-buffer & current frame (reusing already-decoded `bmp` -> ZERO double JPEG decode!) OUTSIDE `lock`
        val feedEnc = encoderToFeed
        if (feedEnc != null) {
            synchronized(encoderWriteLock) {
                if (preFramesToEncode.isNotEmpty()) {
                    val baseTs = preFramesToEncode.first().first
                    for ((fts, pbFrame) in preFramesToEncode) {
                        if (stopRequested) break
                        val relUs = ((fts - baseTs).coerceAtLeast(0L)) * 1000L
                        feedEnc.writeJpegFrame(pbFrame, ptsUsOverride = relUs)
                    }
                }
                if (!stopRequested) {
                    feedEnc.writeBitmapFrame(bmp)
                }
            }
            lock.withLock {
                if (activeEncoder === feedEnc) recLastFrameMs = System.currentTimeMillis()
            }
        }
        val toFinalize = expiredDetached
        if (toFinalize != null) {
            recorderIoExecutor.execute {
                finalizeDetachedRecording(toFinalize, fromManualStop = false)
            }
        }
        val retDaysBg = retentionDaysToRun
        if (retDaysBg != null) {
            recorderIoExecutor.execute {
                runCatching { LocalMediaStore.cleanupRetention(ctx, retDaysBg) }
            }
        }

        val topKnown = knownInRoi.maxByOrNull { it.match.score }
        lastHeadlessSummary = HeadlessFrameSummary(
            analyzed = true,
            knownFaceCount = knownInRoi.size,
            primaryKnownName = topKnown?.match?.name,
            primaryKnownRole = topKnown?.match?.role,
            primaryKnownScorePct = topKnown?.let { (it.match.score * 100f).toInt().coerceIn(1, 100) } ?: 0,
            primaryKnownSharpness = topKnown?.sharpness ?: 0f,
            unknownFaceDetected = unknownInRoi,
            unknownConfirmed = unknownConfirmedNow,
            suspiciousActive = suspiciousActive,
            suspiciousReason = suspiciousReason,
            motionInRoi = motionInRoi,
            vehicleCandidate = vehicleCandidateNow && knownInRoi.isEmpty() && !unknownInRoi,
            personCandidate = personCandidateNow && knownInRoi.isEmpty() && !unknownInRoi,
            personBlobCount = if (personCandidateNow && knownInRoi.isEmpty() && !unknownInRoi) personBlobCountNow else 0,
            isNightIr = sceneStats.isNightIr
        )

        _overlayState.value = LiveAiOverlayState(
            faces = overlays,
            motionInRoi = motionInRoi,
            loiterElapsedSec = loiterElapsed.toFloat(),
            suspiciousActive = suspiciousActive,
            suspiciousReason = suspiciousReason,
            recordingActive = recActiveNow,
            aiReady = aiReady,
            updatedAtMs = now
        )

        val facesJson = JSONArray()
        for (o in overlays) {
            facesJson.put(
                JSONObject()
                    .put("bbox_norm", JSONArray().put(o.bboxNorm[0]).put(o.bboxNorm[1]).put(o.bboxNorm[2]).put(o.bboxNorm[3]))
                    .put("known", o.known)
                    .put("name", o.name)
                    .put("score", o.score)
                    .put("in_roi", o.inRoi)
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("overlay", JSONObject()
                .put("faces", facesJson)
                .put("motion_in_roi", motionInRoi)
                .put("loiter_elapsed_sec", loiterElapsed)
                .put("suspicious_active", suspiciousActive)
                .put("suspicious_reason", suspiciousReason)
                .put("recording_active", recActiveNow)
                .put("ai_online", aiReady))
    }

    /**
     * Fast (~4ms, bounded row-strip RAM) clipped-CDF CLAHE + adaptive gamma luminance boost for Night-IR frames.
     * Lifts dim IR walking silhouettes & faces without blowing out bright IR foreground walls/pillars.
     */
    private fun createLowLightBoostedBitmap(src: Bitmap): Bitmap? {
        return runCatching {
            val w = src.width
            val h = src.height
            if (w <= 0 || h <= 0) return null
            // 1) Build luma histogram from fast downsampled thumbnail (<0.4ms)
            val sw = min(w, 160)
            val sh = min(h, 90)
            val sample = if (sw == w && sh == h) src else Bitmap.createScaledBitmap(src, sw, sh, false)
            val samplePx = IntArray(sw * sh)
            try {
                sample.getPixels(samplePx, 0, sw, 0, 0, sw, sh)
            } finally {
                if (sample !== src) sample.recycle()
            }
            val hist = IntArray(256)
            for (c in samplePx) {
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val y = ((r * 77 + g * 150 + b * 29) shr 8).coerceIn(0, 255)
                hist[y]++
            }
            val lut = NightIrVisionPolicy.buildNightIrContrastLut(hist, samplePx.size)

            // 2) Apply LUT in bounded 64-row strips (<512 KB temp buffer even on 1080p!)
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            try {
                val stripH = min(64, h)
                val rowBuf = IntArray(w * stripH)
                var y0 = 0
                while (y0 < h) {
                    val rows = min(stripH, h - y0)
                    val count = w * rows
                    src.getPixels(rowBuf, 0, w, 0, y0, w, rows)
                    for (i in 0 until count) {
                        val p = rowBuf[i]
                        val a = p and 0xFF000000.toInt()
                        val r = lut[(p shr 16) and 0xFF]
                        val g = lut[(p shr 8) and 0xFF]
                        val b = lut[p and 0xFF]
                        rowBuf[i] = a or (r shl 16) or (g shl 8) or b
                    }
                    out.setPixels(rowBuf, 0, w, 0, y0, w, rows)
                    y0 += rows
                }
                out
            } catch (t: Throwable) {
                out.recycle()
                throw t
            }
        }.getOrNull()
    }

    private fun parseRoiPolygon(arr: JSONArray?): List<Pair<Float, Float>> {
        if (arr == null || arr.length() < 3) {
            return listOf(0.02f to 0.02f, 0.98f to 0.02f, 0.98f to 0.98f, 0.02f to 0.98f)
        }
        return buildList {
            for (i in 0 until arr.length()) {
                val pt = arr.optJSONArray(i) ?: continue
                if (pt.length() >= 2) add(pt.optDouble(0).toFloat() to pt.optDouble(1).toFloat())
            }
        }
    }

    private fun pointInPolygon(x: Float, y: Float, poly: List<Pair<Float, Float>>): Boolean {
        if (poly.size < 3) return true
        var inside = false
        var j = poly.size - 1
        for (i in poly.indices) {
            val xi = poly[i].first; val yi = poly[i].second
            val xj = poly[j].first; val yj = poly[j].second
            val intersect = ((yi > y) != (yj > y)) &&
                (x < (xj - xi) * (y - yi) / ((yj - yi) + 1e-7f) + xi)
            if (intersect) inside = !inside
            j = i
        }
        return inside
    }

    private fun inTimeWindow(startHhMm: String, endHhMm: String): Boolean {
        return try {
            val sp = startHhMm.split(":")
            val ep = endHhMm.split(":")
            val startM = sp[0].toInt() * 60 + sp[1].toInt()
            val endM = ep[0].toInt() * 60 + ep[1].toInt()
            val cal = Calendar.getInstance()
            val nowM = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
            if (startM <= endM) nowM in startM..endM else (nowM >= startM || nowM <= endM)
        } catch (_: Exception) {
            false
        }
    }

    fun fireLocalNotification(ctx: Context, title: String, details: String, critical: Boolean) {
        val freshFrame = LocalMediaStore.latestFrameJpeg?.takeIf {
            System.currentTimeMillis() - LocalMediaStore.latestFrameAtMs <= 90_000L
        }
        SmartNotificationCenter.dispatch(
            ctx = ctx,
            payload = NotificationEventPayload(
                kind = if (critical) "suspicious_general" else "general",
                severity = if (critical) "critical" else "info",
                title = title,
                details = details,
                inlineJpegBytes = freshFrame
            )
        )
    }
}
