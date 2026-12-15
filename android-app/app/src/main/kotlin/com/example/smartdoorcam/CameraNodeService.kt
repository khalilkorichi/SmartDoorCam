package com.example.smartdoorcam

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.Image
import android.media.ImageReader
import android.media.MediaRecorder
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class CameraNodeRuntimeState(
    val running: Boolean = false,
    val streaming: Boolean = false,
    val batteryPct: Int = -1,
    val charging: Boolean = false,
    val audioLevel: Float = 0f,
    val motionLevel: Float = 0f,
    val frontCamera: Boolean = false,
    val torchOn: Boolean = false,
    val hdQuality: Boolean = true,
    val lastAlertLabel: String = "",
    val lastAlertAtMs: Long = 0L,
    val statusTextAr: String = "المراقبة متوقفة"
)

/**
 * 24/7 screen-off-capable Camera Node ForegroundService for dedicated Android camera phones (e.g. Redmi 8A Dual).
 * - Low-power local visual motion + continuous local audio/loud-voice monitoring with 0 KB internet in standby.
 * - Instant encrypted `SDCP1:` snapshot + `SDCM1:` `cam_alert` FCM broadcast to family phones on alert.
 * - On-demand hardware WebRTC live streaming (`CameraNodeWebRtcPublisher`) woken via FCM `cam_stream` or relay poll.
 */
class CameraNodeService : Service() {

    companion object {
        private const val TAG = "CameraNodeService"
        private const val CHANNEL_ID = "smartdoorcam_camera_node"
        private const val NOTIF_ID = 4910
        const val ACTION_START = "com.example.smartdoorcam.CAMNODE_START"
        const val ACTION_STOP = "com.example.smartdoorcam.CAMNODE_STOP"
        const val ACTION_ACCEPT_STREAM = "com.example.smartdoorcam.CAMNODE_ACCEPT_STREAM"
        const val ACTION_RESET_SESSION = "com.example.smartdoorcam.CAMNODE_RESET_SESSION"
        const val ACTION_KEEPALIVE_ALARM = "com.example.smartdoorcam.CAMNODE_KEEPALIVE"
        const val EXTRA_SESSION_ID = "session_id"
        private const val KEEPALIVE_ALARM_INTERVAL_MS = 90_000L
        private const val KEEPALIVE_REQ_CODE = 4911

        private val _state = MutableStateFlow(CameraNodeRuntimeState())
        val state: StateFlow<CameraNodeRuntimeState> = _state.asStateFlow()

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var lastHeartbeatElapsedMs: Long = 0L
            private set

        private val activeInstance = AtomicReference<CameraNodeService?>(null)

        fun isHealthy(): Boolean {
            if (!isRunning) return false
            val last = lastHeartbeatElapsedMs
            return last == 0L || (SystemClock.elapsedRealtime() - last) < 240_000L
        }

        fun startMonitoring(ctx: Context) {
            val intent = Intent(ctx, CameraNodeService::class.java).apply { action = ACTION_START }
            runCatching { ContextCompat.startForegroundService(ctx, intent) }
        }

        fun keepAlivePulse(ctx: Context) {
            val inst = activeInstance.get()
            if (isRunning && inst != null && !inst.destroyed.get()) {
                // Already running in-process: pulse directly without re-entering startForegroundService()
                // (avoids Android 14+ background camera/microphone FGS SecurityException!).
                inst.triggerKeepAlivePulseDirect()
                return
            }
            val intent = Intent(ctx, CameraNodeService::class.java).apply { action = ACTION_KEEPALIVE_ALARM }
            runCatching { ContextCompat.startForegroundService(ctx, intent) }
        }

        fun stopMonitoring(ctx: Context) {
            cancelKeepAliveAlarm(ctx)
            val intent = Intent(ctx, CameraNodeService::class.java).apply { action = ACTION_STOP }
            runCatching { ctx.startService(intent) }
        }

        fun acceptIncomingStream(ctx: Context, sessionId: String) {
            val intent = Intent(ctx, CameraNodeService::class.java).apply {
                action = ACTION_ACCEPT_STREAM
                putExtra(EXTRA_SESSION_ID, sessionId)
            }
            runCatching { ContextCompat.startForegroundService(ctx, intent) }
        }

        fun resetStuckSession(ctx: Context) {
            val intent = Intent(ctx, CameraNodeService::class.java).apply {
                action = ACTION_RESET_SESSION
            }
            runCatching { ContextCompat.startForegroundService(ctx, intent) }
        }

        internal fun scheduleKeepAliveAlarm(ctx: Context, delayMs: Long = KEEPALIVE_ALARM_INTERVAL_MS) {
            runCatching {
                val appCtx = ctx.applicationContext
                val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
                val pi = buildKeepAlivePendingIntent(appCtx)
                val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(30_000L)
                val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
                if (canExact) {
                    am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                } else {
                    am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                }
            }
        }

        internal fun cancelKeepAliveAlarm(ctx: Context) {
            runCatching {
                val appCtx = ctx.applicationContext
                val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
                am.cancel(buildKeepAlivePendingIntent(appCtx))
            }
        }

        private fun buildKeepAlivePendingIntent(appCtx: Context): PendingIntent {
            val intent = Intent(appCtx, BackgroundPollReceiver::class.java).apply {
                action = ACTION_KEEPALIVE_ALARM
            }
            return PendingIntent.getBroadcast(
                appCtx,
                KEEPALIVE_REQ_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }

    private val destroyed = AtomicBoolean(false)
    private val streamingActive = AtomicBoolean(false)
    private val lastFrameProcessedMs = AtomicLong(0L)
    private val latestYuvJpeg = AtomicReference<ByteArray?>(null)
    private val lastHandledSessionId = AtomicReference<String?>(null)
    private val sessionLock = Any()

    private val motionDetector = CameraNodeMotionDetector()
    private val audioDetector = CameraNodeAudioDetector()
    private val alertPolicy = CameraNodeAlertPolicy()

    private val streamExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CamNodeStreamIO").apply { isDaemon = true }
    }
    private val alertExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CamNodeAlertIO").apply { isDaemon = true }
    }
    @Volatile private var cachedBattery: Pair<Int, Boolean> = -1 to false
    @Volatile private var cachedBatteryElapsedMs: Long = 0L
    @Volatile private var lastStreamClosedElapsedMs: Long = 0L
    private val cameraReopenScheduled = AtomicBoolean(false)

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null

    private var audioThread: Thread? = null
    private val audioStopFlag = AtomicBoolean(false)

    private var heartbeatThread: Thread? = null
    private val heartbeatStopFlag = AtomicBoolean(false)

    private var activePublisher: CameraNodeWebRtcPublisher? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile private var frontCamera = false
    @Volatile private var torchOn = false
    @Volatile private var hdQuality = true

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance.set(this)
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        if (action == ACTION_STOP) {
            cancelKeepAliveAlarm(applicationContext)
            stopSelfCleanly()
            return START_NOT_STICKY
        }

        promoteToForeground()
        val directStreamSid = if (action == ACTION_ACCEPT_STREAM) {
            intent?.getStringExtra(EXTRA_SESSION_ID).orEmpty().trim()
        } else {
            ""
        }
        val isDirectStreamWake = directStreamSid.isNotBlank()

        if (!isRunning) {
            isRunning = true
            destroyed.set(false)
            acquireMonitoringWakeLock()
            scheduleKeepAliveAlarm(applicationContext)
            val cfg = AppPrefs.load(applicationContext)
            frontCamera = cfg.roomCameraFrontDefault
            // Skip opening local Camera2 motion on cold FCM stream wake to avoid racing WebRTC Camera2!
            if (!isDirectStreamWake) {
                startLocalDetectors()
            }
            startHeartbeatAndSignalWatcher()
            updateUiState(status = if (isDirectStreamWake) "جاري ربط البث المباشر..." else "المراقبة نشطة — وضع الاستعداد")
        }

        when (action) {
            ACTION_ACCEPT_STREAM -> {
                if (isDirectStreamWake) {
                    streamExecutor.execute { runCatching { startOnDemandStream(directStreamSid) } }
                }
            }
            ACTION_RESET_SESSION -> {
                streamExecutor.execute { runCatching { flushStuckSessionNow() } }
            }
            ACTION_KEEPALIVE_ALARM -> {
                triggerKeepAlivePulseDirect()
            }
        }
        return START_STICKY
    }

    private fun triggerKeepAlivePulseDirect() {
        acquireMonitoringWakeLock()
        scheduleKeepAliveAlarm(applicationContext)
        if (heartbeatThread?.isAlive != true && !destroyed.get() && isRunning) {
            startHeartbeatAndSignalWatcher()
        }
        runCatching {
            streamExecutor.execute { runCatching { publishImmediateHeartbeatAndCheckPending() } }
        }
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "خدمة الكاميرا الإضافية",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "إشعار مستمر لتشغيل الكاميرا ورصد الحركة والصوت في الخلفية"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this, 4910, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("وضع الكاميرا الإضافية نشط")
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(pi)
            .build()
    }

    private fun promoteToForeground() {
        val notif = buildNotification("رصد الحركة والصوت يعمل في الخلفية")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            if (hasPermission(Manifest.permission.CAMERA)) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
            if (hasPermission(Manifest.permission.RECORD_AUDIO)) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            try {
                startForeground(NOTIF_ID, notif, types)
            } catch (se: SecurityException) {
                // On Android 14+ (API 34+), background AlarmManager/FCM starts cannot claim camera|microphone
                // FGS types directly unless already eligible; fall back to DATA_SYNC instead of crashing.
                Log.w(TAG, "FGS camera/mic type denied from background; falling back to dataSync: ${se.message}")
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            }
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun hasPermission(perm: String): Boolean =
        ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED

    private fun acquireMonitoringWakeLock() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SmartDoorCam:CameraNodeMonitor").apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld != true) {
                // Bounded 12-hour lock refreshed in heartbeat so screen-off monitoring never freezes on MIUI
                wakeLock?.acquire(12 * 60 * 60_000L)
            }
        }
        // Keep Wi-Fi radio awake on unplugged screen-off devices so on-demand viewer requests connect in ~2s!
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            if (wifiLock == null) {
                val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(lockMode, "SmartDoorCam:CameraNodeWifi").apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld != true) {
                wifiLock?.acquire()
            }
        }
    }

    private fun readBatteryInfo(forceRefresh: Boolean = false): Pair<Int, Boolean> {
        val nowMono = SystemClock.elapsedRealtime()
        if (!forceRefresh && cachedBatteryElapsedMs > 0L && (nowMono - cachedBatteryElapsedMs) < 30_000L) {
            return cachedBattery
        }
        return runCatching {
            val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val pct = if (level >= 0 && scale > 0) ((level * 100f) / scale).toInt().coerceIn(0, 100) else -1
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            (pct to charging).also {
                cachedBattery = it
                cachedBatteryElapsedMs = nowMono
            }
        }.getOrDefault(cachedBattery)
    }

    private fun startLocalDetectors() {
        if (streamingActive.get() || destroyed.get()) return
        motionDetector.reset()
        audioDetector.reset()
        startLocalCamera2Motion()
        startLocalAudioLoop()
    }

    private fun stopLocalDetectors() {
        stopLocalCamera2Motion()
        stopLocalAudioLoop()
    }

    @SuppressLint("MissingPermission")
    private fun startLocalCamera2Motion() {
        if (!hasPermission(Manifest.permission.CAMERA) || streamingActive.get()) return
        stopLocalCamera2Motion()
        runCatching {
            val ht = HandlerThread("CamNodeCamera2").apply { start() }
            cameraThread = ht
            val handler = Handler(ht.looper)
            cameraHandler = handler

            val cm = getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
            val targetFacing = if (frontCamera) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
            val camId = cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == targetFacing
            } ?: cm.cameraIdList.firstOrNull() ?: return

            val reader = ImageReader.newInstance(320, 240, ImageFormat.YUV_420_888, 2)
            imageReader = reader
            reader.setOnImageAvailableListener({ r ->
                val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                try {
                    processLocalMotionImage(img)
                } finally {
                    runCatching { img.close() }
                }
            }, handler)

            cm.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) {
                    if (destroyed.get() || streamingActive.get()) {
                        runCatching { cam.close() }
                        return
                    }
                    cameraDevice = cam
                    runCatching {
                        val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(reader.surface)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        }
                        @Suppress("DEPRECATION")
                        cam.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(session: CameraCaptureSession) {
                                if (destroyed.get() || streamingActive.get()) {
                                    runCatching { session.close() }
                                    return
                                }
                                captureSession = session
                                runCatching { session.setRepeatingRequest(req.build(), null, handler) }
                            }
                            override fun onConfigureFailed(session: CameraCaptureSession) {
                                scheduleLocalCameraReopen(4_000L)
                            }
                        }, handler)
                    }
                }
                override fun onDisconnected(cam: CameraDevice) {
                    runCatching { cam.close() }
                    if (cameraDevice === cam) cameraDevice = null
                    scheduleLocalCameraReopen(3_000L)
                }
                override fun onError(cam: CameraDevice, error: Int) {
                    runCatching { cam.close() }
                    if (cameraDevice === cam) cameraDevice = null
                    scheduleLocalCameraReopen(6_000L)
                }
            }, handler)
        }.onFailure {
            Log.w(TAG, "Local Camera2 start failed: ${it.message}")
            scheduleLocalCameraReopen(10_000L)
        }
    }

    private fun scheduleLocalCameraReopen(delayMs: Long) {
        if (destroyed.get() || !isRunning || streamingActive.get()) return
        if (!cameraReopenScheduled.compareAndSet(false, true)) return
        runCatching {
            streamExecutor.execute {
                try {
                    Thread.sleep(delayMs)
                    if (!destroyed.get() && isRunning && !streamingActive.get()) {
                        startLocalCamera2Motion()
                    }
                } catch (_: InterruptedException) {
                } finally {
                    cameraReopenScheduled.set(false)
                }
            }
        }.onFailure { cameraReopenScheduled.set(false) }
    }

    private fun stopLocalCamera2Motion() {
        runCatching { captureSession?.close() }
        runCatching { cameraDevice?.close() }
        runCatching { imageReader?.close() }
        runCatching { cameraThread?.quitSafely() }
        captureSession = null
        cameraDevice = null
        imageReader = null
        cameraThread = null
        cameraHandler = null
    }

    private fun processLocalMotionImage(img: Image) {
        val now = System.currentTimeMillis()
        val (batt, chg) = readBatteryInfo()
        val intervalMs = CameraNodeMotionDetector.resolveAnalysisIntervalMs(batt, chg)
        if (now - lastFrameProcessedMs.get() < intervalMs) return
        lastFrameProcessedMs.set(now)

        val cfg = AppPrefs.load(applicationContext)
        if (!cfg.roomCameraMotionEnabled) return

        val yPlane = img.planes[0]
        val yBuf = yPlane.buffer
        val w = img.width
        val h = img.height
        val rowStride = yPlane.rowStride
        val step = 2
        val dw = (w / step).coerceAtLeast(1)
        val dh = (h / step).coerceAtLeast(1)
        val downLuma = ByteArray(dw * dh)
        var outIdx = 0
        for (y in 0 until dh) {
            val rowOff = (y * step) * rowStride
            for (x in 0 until dw) {
                val pos = rowOff + (x * step)
                if (pos < yBuf.limit()) {
                    downLuma[outIdx++] = yBuf.get(pos)
                }
            }
        }

        val sens = CameraNodeSensitivity.fromWire(cfg.roomCameraMotionSensitivity)
        val res = motionDetector.analyzeFrame(downLuma, sens)
        _state.update { it.copy(motionLevel = (res.changedRatio * 4f).coerceIn(0f, 1f)) }

        if (res.motionDetected || res.intenseSustainedMotion) {
            val jpeg = yuvImageToJpeg(img)
            if (jpeg != null) latestYuvJpeg.set(jpeg)
            val alertKind = alertPolicy.evaluate(
                nowMs = now,
                motionEnabled = cfg.roomCameraMotionEnabled,
                audioEnabled = cfg.roomCameraAudioEnabled,
                motion = res,
                audio = null
            )
            if (alertKind != null) {
                dispatchCameraNodeAlert(cfg, alertKind, jpeg ?: latestYuvJpeg.get())
            }
        }
    }

    private fun yuvImageToJpeg(image: Image): ByteArray? = runCatching {
        val w = image.width
        val h = image.height
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val yBuf = yPlane.buffer.duplicate().apply { rewind() }
        val uBuf = uPlane.buffer.duplicate().apply { rewind() }
        val vBuf = vPlane.buffer.duplicate().apply { rewind() }
        val nv21 = ByteArray(w * h * 3 / 2)
        val yRowStride = yPlane.rowStride
        var dst = 0
        for (r in 0 until h) {
            yBuf.position(r * yRowStride)
            yBuf.get(nv21, dst, w)
            dst += w
        }
        val uvRowStride = vPlane.rowStride
        val uvPixelStride = vPlane.pixelStride
        val chromaH = h / 2
        val chromaW = w / 2
        for (r in 0 until chromaH) {
            for (c in 0 until chromaW) {
                val off = r * uvRowStride + c * uvPixelStride
                if (off < vBuf.limit() && off < uBuf.limit() && dst + 1 < nv21.size) {
                    nv21[dst++] = vBuf.get(off)
                    nv21[dst++] = uBuf.get(off)
                }
            }
        }
        val baos = ByteArrayOutputStream()
        YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), 78, baos)
        baos.toByteArray()
    }.getOrNull()

    @SuppressLint("MissingPermission")
    private fun startLocalAudioLoop() {
        if (!hasPermission(Manifest.permission.RECORD_AUDIO) || streamingActive.get()) return
        stopLocalAudioLoop()
        audioStopFlag.set(false)
        audioThread = Thread({
            val sampleRate = 16_000
            val chunkSamples = 4_000 // 250ms window
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(chunkSamples * 2)
            val recorder = runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
            }.getOrNull() ?: return@Thread
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { recorder.release() }
                return@Thread
            }
            val pcm = ShortArray(chunkSamples)
            try {
                recorder.startRecording()
                while (!audioStopFlag.get() && !destroyed.get() && !streamingActive.get()) {
                    val read = recorder.read(pcm, 0, pcm.size)
                    if (read < 0) {
                        try { Thread.sleep(250L) } catch (_: InterruptedException) { break }
                        continue
                    }
                    if (read == 0) continue
                    val cfg = AppPrefs.load(applicationContext)
                    if (!cfg.roomCameraAudioEnabled) {
                        _state.update { it.copy(audioLevel = 0f) }
                        continue
                    }
                    val sens = CameraNodeSensitivity.fromWire(cfg.roomCameraAudioSensitivity)
                    val res = audioDetector.analyzePcm16(pcm, read, sens)
                    _state.update { it.copy(audioLevel = (res.rmsNorm * 4f).coerceIn(0f, 1f)) }

                    if (res.loudSoundDetected || res.sharpVocalBurst) {
                        val alertKind = alertPolicy.evaluate(
                            nowMs = System.currentTimeMillis(),
                            motionEnabled = cfg.roomCameraMotionEnabled,
                            audioEnabled = cfg.roomCameraAudioEnabled,
                            motion = null,
                            audio = res
                        )
                        if (alertKind != null) {
                            dispatchCameraNodeAlert(cfg, alertKind, latestYuvJpeg.get())
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
            }
        }, "CamNodeAudio").apply { isDaemon = true; start() }
    }

    private fun stopLocalAudioLoop() {
        audioStopFlag.set(true)
        runCatching { audioThread?.interrupt() }
        audioThread = null
    }

    private fun dispatchCameraNodeAlert(cfg: ServerConfig, kind: CameraNodeAlertKind, jpegBytes: ByteArray?) {
        val nowMs = System.currentTimeMillis()
        val eventId = "cam_${kind.wireValue}_$nowMs"
        _state.update {
            it.copy(
                lastAlertLabel = kind.titleAr,
                lastAlertAtMs = nowMs
            )
        }
        runCatching {
            alertExecutor.execute {
                runCatching {
                    val snapUrl = jpegBytes?.let { bytes ->
                        LocalMediaStore.saveSnapshotBytes(applicationContext, bytes, "camnode").second
                    }
                    LocalMediaStore.pushEvent(
                        ctx = applicationContext,
                        kind = kind.wireValue,
                        severity = kind.severity,
                        title = kind.titleAr,
                        details = kind.detailsAr,
                        snapshotUrl = snapUrl
                    )
                    CameraNodeRelayClient.sendZeroKnowledgeWakeSync(
                        ctx = applicationContext,
                        cfg = cfg,
                        eventKind = FcmWakeEventKind.CAM_ALERT,
                        eventId = eventId,
                        jpegBytes = jpegBytes
                    )
                }
            }
        }
    }

    private fun publishImmediateHeartbeatAndCheckPending() {
        if (destroyed.get()) return
        val cfg = AppPrefs.load(applicationContext)
        val (batt, chg) = readBatteryInfo(forceRefresh = true)
        _state.update { it.copy(batteryPct = batt, charging = chg) }
        val statusSnap = CameraNodeStatusSnapshot(
            online = true,
            monitoring = true,
            streaming = streamingActive.get(),
            cameraName = cfg.roomCameraName,
            batteryPct = batt,
            charging = chg,
            torchOn = torchOn,
            frontCamera = frontCamera,
            hdQuality = hdQuality,
            motionEnabled = cfg.roomCameraMotionEnabled,
            audioEnabled = cfg.roomCameraAudioEnabled,
            updatedAtMs = System.currentTimeMillis()
        )
        if (CameraNodeRelayClient.publishEncryptedStatusSync(applicationContext, cfg, statusSnap)) {
            lastHeartbeatElapsedMs = SystemClock.elapsedRealtime()
        }
        val pending = CameraNodeRelayClient.pollPendingStreamSessionSync(applicationContext, cfg)
        if (pending != null) {
            val (sid, ageMs) = pending
            if (ageMs <= 65_000L && sid != lastHandledSessionId.get()) {
                startOnDemandStream(sid)
            }
        }
    }

    private fun startHeartbeatAndSignalWatcher() {
        heartbeatStopFlag.set(false)
        heartbeatThread = Thread({
            var lastHeartbeatOkAt = 0L
            var lastHeartbeatAttemptAt = 0L
            var lastFcmSyncOkAt = 0L
            var lastFcmSyncAttemptAt = 0L
            while (!heartbeatStopFlag.get() && !destroyed.get()) {
                try {
                    val now = System.currentTimeMillis()
                    val cfg = AppPrefs.load(applicationContext)
                    val (batt, chg) = readBatteryInfo()
                    _state.update { it.copy(batteryPct = batt, charging = chg) }

                    // Ensure this Camera Node's FCM token is registered so viewers can wake it from deep MIUI Doze!
                    val needFcmSync = cfg.fcmEnabled && (
                        (lastFcmSyncOkAt == 0L && now - lastFcmSyncAttemptAt >= 60_000L) ||
                            (lastFcmSyncOkAt > 0L && now - lastFcmSyncOkAt >= 6 * 3600_000L && now - lastFcmSyncAttemptAt >= 300_000L)
                        )
                    if (needFcmSync) {
                        lastFcmSyncAttemptAt = now
                        val (syncOk, _) = runCatching {
                            FcmFamilyKeyManager.syncRegistrationBlocking(
                                context = applicationContext,
                                cfg = cfg,
                                syncFamilyKeyIfPrimary = false
                            )
                        }.getOrDefault(false to "")
                        if (syncOk) lastFcmSyncOkAt = now
                    }

                    // Send heartbeat every 40s (or retry after 10s if a transient Wi-Fi blip failed)
                    val heartbeatDue = (now - lastHeartbeatOkAt >= 40_000L) &&
                        (now - lastHeartbeatAttemptAt >= 10_000L)
                    if (heartbeatDue) {
                        lastHeartbeatAttemptAt = now
                        acquireMonitoringWakeLock()
                        val statusSnap = CameraNodeStatusSnapshot(
                            online = true,
                            monitoring = true,
                            streaming = streamingActive.get(),
                            cameraName = cfg.roomCameraName,
                            batteryPct = batt,
                            charging = chg,
                            torchOn = torchOn,
                            frontCamera = frontCamera,
                            hdQuality = hdQuality,
                            motionEnabled = cfg.roomCameraMotionEnabled,
                            audioEnabled = cfg.roomCameraAudioEnabled,
                            updatedAtMs = now
                        )
                        val sent = CameraNodeRelayClient.publishEncryptedStatusSync(applicationContext, cfg, statusSnap)
                        if (sent) {
                            lastHeartbeatOkAt = now
                            lastHeartbeatElapsedMs = SystemClock.elapsedRealtime()
                        }
                    }

                    // Always check for a newer viewer session (uses Cloudflare server-side age_ms -> 100% clock-skew proof!)
                    val pending = CameraNodeRelayClient.pollPendingStreamSessionSync(applicationContext, cfg)
                    if (pending != null) {
                        val (sid, ageMs) = pending
                        if (ageMs <= 65_000L && sid != lastHandledSessionId.get()) {
                            streamExecutor.execute { runCatching { startOnDemandStream(sid) } }
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Heartbeat loop iteration error: ${t.message}")
                }

                // FCM CAM_STREAM wakes the camera in <1s once synced; poll every 10s as a fallback (cutting
                // Worker + DO requests by 60%), staying at 4s while FCM isn't synced or right after a stream closes.
                val recentlyStreamed = lastStreamClosedElapsedMs > 0L &&
                    (SystemClock.elapsedRealtime() - lastStreamClosedElapsedMs) < 60_000L
                val sleepMs = when {
                    streamingActive.get() -> 5_000L
                    lastFcmSyncOkAt == 0L || recentlyStreamed -> 4_000L
                    else -> 10_000L
                }
                try {
                    Thread.sleep(sleepMs)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "CamNodeHeartbeat").apply { isDaemon = true; start() }
    }

    private fun flushStuckSessionNow() = synchronized(sessionLock) {
        if (destroyed.get()) return
        Log.i(TAG, "Flushing stuck camera session & refreshing HAL")
        val stale = activePublisher
        activePublisher = null
        streamingActive.set(false)
        lastHandledSessionId.set(null)
        torchOn = false
        runCatching { stale?.close() }
        stopLocalDetectors()
        runCatching { Thread.sleep(500L) }
        if (!destroyed.get() && isRunning) {
            startLocalDetectors()
            updateUiState(streaming = false, status = "تم تحديث الاتصال — جاهزة")
            val cfg = AppPrefs.load(applicationContext)
            val (batt, chg) = readBatteryInfo()
            CameraNodeRelayClient.publishEncryptedStatusSync(
                applicationContext,
                cfg,
                CameraNodeStatusSnapshot(
                    online = true,
                    monitoring = true,
                    streaming = false,
                    cameraName = cfg.roomCameraName,
                    batteryPct = batt,
                    charging = chg,
                    torchOn = false,
                    frontCamera = frontCamera,
                    hdQuality = hdQuality,
                    motionEnabled = cfg.roomCameraMotionEnabled,
                    audioEnabled = cfg.roomCameraAudioEnabled,
                    updatedAtMs = System.currentTimeMillis()
                )
            )
        }
    }

    private fun startOnDemandStream(sessionId: String) = synchronized(sessionLock) {
        if (destroyed.get()) return
        // Atomically deduplicate simultaneous FCM cam_stream + relay pending poll for the SAME sessionId!
        if (sessionId == lastHandledSessionId.get()) return
        lastHandledSessionId.set(sessionId)
        // Cleanly preempt any stale publisher from a previous crashed/restarted viewer
        val stalePub = activePublisher
        if (stalePub != null) {
            activePublisher = null
            streamingActive.set(false)
            runCatching { stalePub.close() }
            // Wait for stale CameraCapturer.dispose() to finish releasing Camera2 HAL before opening a new session!
            runCatching { Thread.sleep(550L) }
        }
        streamingActive.set(true)
        Log.i(TAG, "Accepting on-demand stream sid=$sessionId")
        stopLocalDetectors()
        // Allow Android Camera2 HAL ~350ms to finish releasing the sensor before WebRTC Camera2Enumerator opens it!
        runCatching { Thread.sleep(350L) }
        updateUiState(streaming = true, status = "بث مباشر نشط مع أحد أجهزة العائلة")
        val cfg = AppPrefs.load(applicationContext)
        val pub = CameraNodeWebRtcPublisher(
            context = applicationContext,
            cfg = cfg,
            sessionId = sessionId,
            initialFrontCamera = frontCamera,
            initialHd = hdQuality,
            onStateChanged = { connected, isFront, isTorch, isHd ->
                frontCamera = isFront
                torchOn = isTorch
                hdQuality = isHd
                updateUiState(
                    streaming = true,
                    status = if (connected) "بث مباشر متصل الآن" else "جاري ربط البث المباشر..."
                )
            },
            onClosed = {
                if (lastHandledSessionId.get() == sessionId) {
                    activePublisher = null
                    streamingActive.set(false)
                    lastStreamClosedElapsedMs = SystemClock.elapsedRealtime()
                    torchOn = false
                    if (!destroyed.get() && isRunning) {
                        startLocalDetectors()
                        updateUiState(streaming = false, status = "المراقبة نشطة — وضع الاستعداد")
                    }
                }
            }
        )
        activePublisher = pub
        pub.start()
    }

    private fun updateUiState(streaming: Boolean = streamingActive.get(), status: String) {
        val (batt, chg) = readBatteryInfo()
        _state.update {
            it.copy(
                running = isRunning,
                streaming = streaming,
                batteryPct = batt,
                charging = chg,
                frontCamera = frontCamera,
                torchOn = torchOn,
                hdQuality = hdQuality,
                statusTextAr = status
            )
        }
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.notify(NOTIF_ID, buildNotification(status))
        }
    }

    private fun stopSelfCleanly() {
        destroyed.set(true)
        isRunning = false
        lastHeartbeatElapsedMs = 0L
        heartbeatStopFlag.set(true)
        runCatching { heartbeatThread?.interrupt() }
        runCatching { activePublisher?.close() }
        activePublisher = null
        streamingActive.set(false)
        stopLocalDetectors()
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null
        _state.value = CameraNodeRuntimeState(running = false, statusTextAr = "المراقبة متوقفة")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** Android 15 (API 35+) FGS timeout handler to prevent ForegroundServiceTimeoutException. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        scheduleKeepAliveAlarm(applicationContext, 60_000L)
        MonitorWatchdogWorker.schedule(applicationContext)
        stopSelfCleanly()
    }

    override fun onDestroy() {
        activeInstance.compareAndSet(this, null)
        stopSelfCleanly()
        streamExecutor.shutdownNow()
        alertExecutor.shutdownNow()
        super.onDestroy()
    }
}
