package com.example.smartdoorcam

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Internal non-exported Wakeup Receiver triggered by AlarmManager (ELAPSED_REALTIME_WAKEUP).
 * Guarantees background cloud trigger polling runs reliably even while the phone screen is OFF
 * and the Android Linux kernel suspends CLOCK_MONOTONIC (where plain Thread.sleep freezes).
 */
class BackgroundPollReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AlertMonitorService.ACTION_ALARM_WAKE_POLL) return
        val appCtx = context.applicationContext
        val cfgFast = runCatching { AppPrefs.loadFastUiOnly(appCtx) }.getOrNull() ?: return
        val effectivePollSec = TuyaPulsarProtocol.effectiveFallbackPollSeconds(
            configuredPollSeconds = cfgFast.cloudPollSeconds,
            pulsarInstantEnabled = cfgFast.pulsarInstantEnabled,
            pulsarState = TuyaPulsarClient.status.value.state
        )
        if (!cfgFast.alertsEnabled || effectivePollSec <= 0) {
            AlertMonitorService.cancelWakeAlarm(appCtx)
            return
        }
        // Hold a tiny 8s bounded WakeLock strictly while handing off wakeup to the running service loop
        AlertMonitorService.acquireShortPollWakeLock(appCtx, 8_000L)
        if (AlertMonitorService.isActive) {
            AlertMonitorService.signalImmediatePoll()
        } else {
            AlertMonitorService.ensureRunning(appCtx, wakeImmediate = true)
        }
    }
}

/**
 * Dual-Mode Real-Time Alert Monitor:
 * - In Standalone Direct Cloud mode: monitors Night Watch transitions + AlarmManager-backed low-quota
 *   Tuya Cloud shadow poller (doorbell & motion triggers) with 0 idle WebRTC sessions, waking cleanly
 *   even when screen is locked and running silent on-demand Headless Native WebRTC AI bursts.
 * - In PC Server mode: real-time SSE listener (/api/sse) from Windows server with full photo support.
 */
class AlertMonitorService : Service() {

    companion object {
        private const val TAG = "AlertMonitorService"
        private const val CH_SERVICE = NotificationChannelIds.CH_SERVICE
        private const val FG_ID = NotificationChannelIds.FG_SERVICE_ID
        private const val MONITOR_PREFS = "sdc_monitor_state"
        private const val KEY_LAST_MOTION_TS = "last_seen_motion_ts"
        private const val KEY_LAST_DOORBELL_TS = "last_seen_doorbell_ts"
        private const val ALARM_REQ_CODE = 4412

        const val ACTION_ALARM_WAKE_POLL = "com.example.smartdoorcam.ACTION_ALARM_WAKE_POLL"
        const val ACTION_WAKE_IMMEDIATE = "com.example.smartdoorcam.ACTION_WAKE_IMMEDIATE"

        @Volatile
        var isActive: Boolean = false
            private set

        private val pollWakeSignal = Semaphore(0)
        private val pollWakeLockLock = Any()
        private var shortPollWakeLock: PowerManager.WakeLock? = null
        private var pulsarEventWakeLock: PowerManager.WakeLock? = null
        private var pulsarWakeRefCount: Int = 0

        fun signalImmediatePoll() {
            if (pollWakeSignal.availablePermits() == 0) {
                pollWakeSignal.release()
            }
        }

        internal fun acquirePulsarEventWakeLock(ctx: Context, timeoutMs: Long = 10_000L) {
            synchronized(pollWakeLockLock) {
                runCatching {
                    val pm = ctx.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
                    val wl = pulsarEventWakeLock ?: pm.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "SmartDoorCam:PulsarInstantWake"
                    ).apply {
                        setReferenceCounted(false)
                        pulsarEventWakeLock = this
                    }
                    pulsarWakeRefCount++
                    wl.acquire(timeoutMs.coerceIn(3_000L, 15_000L))
                }
            }
        }

        internal fun releasePulsarEventWakeLock(force: Boolean = false) {
            synchronized(pollWakeLockLock) {
                runCatching {
                    pulsarWakeRefCount = if (force) 0 else (pulsarWakeRefCount - 1).coerceAtLeast(0)
                    if (pulsarWakeRefCount == 0) {
                        val wl = pulsarEventWakeLock
                        if (wl?.isHeld == true) wl.release()
                    }
                }
            }
        }

        internal fun acquireShortPollWakeLock(ctx: Context, timeoutMs: Long = 8_000L) {
            synchronized(pollWakeLockLock) {
                runCatching {
                    val pm = ctx.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
                    val wl = shortPollWakeLock ?: pm.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "SmartDoorCam:ShadowPollWake"
                    ).apply {
                        setReferenceCounted(false)
                        shortPollWakeLock = this
                    }
                    wl.acquire(timeoutMs.coerceIn(2_000L, 12_000L))
                }
            }
        }

        internal fun releaseShortPollWakeLock() {
            synchronized(pollWakeLockLock) {
                runCatching {
                    val wl = shortPollWakeLock
                    if (wl?.isHeld == true) wl.release()
                }
            }
        }

        internal fun scheduleWakeAlarm(ctx: Context, delayMs: Long) {
            runCatching {
                val appCtx = ctx.applicationContext
                val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
                val pi = buildAlarmPendingIntent(appCtx)
                val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(15_000L)
                val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
                if (canExact) {
                    am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                } else {
                    am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                }
            }
        }

        internal fun cancelWakeAlarm(ctx: Context) {
            runCatching {
                val appCtx = ctx.applicationContext
                val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
                am.cancel(buildAlarmPendingIntent(appCtx))
            }
        }

        private fun buildAlarmPendingIntent(appCtx: Context): PendingIntent {
            val intent = Intent(appCtx, BackgroundPollReceiver::class.java).apply {
                action = ACTION_ALARM_WAKE_POLL
            }
            return PendingIntent.getBroadcast(
                appCtx,
                ALARM_REQ_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        /**
         * Starts AlertMonitorService safely across Android 8–15 (catches ForegroundServiceStartNotAllowedException
         * gracefully when invoked from a restricted background context without crashing).
         */
        fun ensureRunning(ctx: Context, wakeImmediate: Boolean = false): Boolean {
            val appCtx = ctx.applicationContext
            val cfgFast = runCatching { AppPrefs.loadFastUiOnly(appCtx) }.getOrNull() ?: return false
            if (!cfgFast.alertsEnabled) {
                stopIfRunning(appCtx)
                return false
            }
            val intent = Intent(appCtx, AlertMonitorService::class.java).apply {
                if (wakeImmediate) action = ACTION_WAKE_IMMEDIATE
            }
            val ok = runCatching {
                ContextCompat.startForegroundService(appCtx, intent)
                true
            }.getOrDefault(false)
            if (wakeImmediate) signalImmediatePoll()
            return ok
        }

        fun stopIfRunning(ctx: Context) {
            isActive = false
            cancelWakeAlarm(ctx)
            releaseShortPollWakeLock()
            releasePulsarEventWakeLock(force = true)
            runCatching {
                ctx.applicationContext.stopService(Intent(ctx.applicationContext, AlertMonitorService::class.java))
            }
        }
    }

    private val running = AtomicBoolean(false)
    private val workerThread = AtomicReference<Thread?>(null)
    private val activeSseConn = AtomicReference<HttpURLConnection?>(null)
    private val triggerDedupLock = Any()
    private var dedupHydrated = false
    private var lastPersistedDoorbellTs = 0L
    private var lastPersistedMotionTs = 0L
    private var lastMotionHandledTs = 0L
    @Volatile private var lastOAuthPrewarmFailMs = 0L
    @Volatile private var lastOAuthPrewarmNetKind: NetworkKind? = null
    @Volatile private var lastOAuthPrewarmCredsHash: Int = 0
    private val executorLock = Any()
    private var doorbellEventExecutor: ExecutorService? = null
    private var motionEventExecutor: ExecutorService? = null

    private fun ensureExecutorsReady() {
        synchronized(executorLock) {
            if (doorbellEventExecutor == null || doorbellEventExecutor?.isShutdown == true) {
                doorbellEventExecutor = Executors.newSingleThreadExecutor { r ->
                    Thread(r, "SmartDoorInstantDoorbell").apply { isDaemon = true }
                }
            }
            if (motionEventExecutor == null || motionEventExecutor?.isShutdown == true) {
                motionEventExecutor = Executors.newSingleThreadExecutor { r ->
                    Thread(r, "SmartDoorInstantMotion").apply { isDaemon = true }
                }
            }
        }
    }

    private fun submitInstantEvent(isDoorbell: Boolean, task: () -> Unit): Boolean {
        val exec = synchronized(executorLock) {
            if (!running.get()) return false
            if (isDoorbell) doorbellEventExecutor else motionEventExecutor
        } ?: return false
        if (exec.isShutdown) return false
        return runCatching {
            exec.execute(task)
            true
        }.getOrDefault(false)
    }

    private fun hydrateDedupStateIfNeeded() {
        synchronized(triggerDedupLock) {
            if (dedupHydrated) return
            val statePrefs = applicationContext.getSharedPreferences(MONITOR_PREFS, Context.MODE_PRIVATE)
            lastPersistedDoorbellTs = statePrefs.getLong(KEY_LAST_DOORBELL_TS, 0L)
            lastPersistedMotionTs = statePrefs.getLong(KEY_LAST_MOTION_TS, 0L)
            DoorbellCallCoordinator.hydrateLastAcceptedTimestamp(lastPersistedDoorbellTs)
            lastMotionHandledTs = DoorbellCallEngine.normalizeEpochMillis(lastPersistedMotionTs)
            dedupHydrated = true
        }
    }

    override fun onCreate() {
        super.onCreate()
        SmartNotificationCenter.ensureChannels(this)
        runCatching { NetworkStateMonitor.start(applicationContext) }
        runCatching { TuyaWebRtcMqttManager.init(applicationContext) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        SmartNotificationCenter.ensureChannels(this)
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // Use fast Main-Thread-safe UI prefs (ZERO Keystore Binder IPC!) before startForeground()
        val cfgFast = AppPrefs.loadFastUiOnly(applicationContext)
        val fgText = buildIdleBannerText(cfgFast)

        val fgNotif = NotificationCompat.Builder(this, CH_SERVICE)
            .setSmallIcon(R.drawable.ic_notif_shield)
            .setContentTitle("مراقبة كاميرا الباب نشطة")
            .setContentText(fgText)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, FG_ID, fgNotif, fgsType)

        if (!cfgFast.alertsEnabled) {
            running.set(false)
            isActive = false
            cancelWakeAlarm(applicationContext)
            stopSelf()
            return START_NOT_STICKY
        }

        isActive = true
        ensureExecutorsReady()
        if (running.compareAndSet(false, true)) {
            val worker = thread(isDaemon = true, name = "SmartDoorMonitorLoop") {
                val statePrefs = applicationContext.getSharedPreferences(MONITOR_PREFS, Context.MODE_PRIVATE)
                val loopStartedAtMs = System.currentTimeMillis()
                var sseFailureStreak = 0
                TuyaAlarmSnapshotClient.init(applicationContext)
                hydrateDedupStateIfNeeded()

                while (running.get() && !Thread.currentThread().isInterrupted) {
                    try {
                        val cfg = AppPrefs.load(applicationContext)
                        if (!cfg.alertsEnabled) {
                            running.set(false)
                            cancelWakeAlarm(applicationContext)
                            stopSelf()
                            break
                        }

                        // Always monitor automatic Night Watch start & end schedule transitions
                        NightWatchTransitionTracker.checkAndNotify(applicationContext)

                        if (DoorRepository.usesDirectCloud(cfg)) {
                            val creds = SecureCredentialsStore.load(applicationContext)
                            // Start or keep 1–2s Tuya Pulsar WSS consumer synchronized with user setting & credentials
                            TuyaPulsarClient.startOrUpdate(
                                creds = creds,
                                enabled = cfg.alertsEnabled && cfg.pulsarInstantEnabled,
                                isOnline = { NetworkStateMonitor.currentKind(applicationContext) != NetworkKind.NONE },
                                onStateFallbackNeeded = { signalImmediatePoll() },
                                onEvent = { parsedEvent ->
                                    val isDoorbell = parsedEvent.kind == PulsarEventKind.DOORBELL
                                    // Acquire bounded WakeLock BEFORE returning from WSS read loop so Doze cannot freeze dispatch!
                                    acquirePulsarEventWakeLock(applicationContext, 15_000L)
                                    val queued = submitInstantEvent(isDoorbell = isDoorbell) {
                                        try {
                                            handleInstantPulsarEvent(parsedEvent)
                                        } finally {
                                            releasePulsarEventWakeLock()
                                        }
                                    }
                                    if (!queued) releasePulsarEventWakeLock()
                                }
                            )

                            val pollSec = TuyaPulsarProtocol.effectiveFallbackPollSeconds(
                                configuredPollSeconds = cfg.cloudPollSeconds,
                                pulsarInstantEnabled = cfg.pulsarInstantEnabled,
                                pulsarState = TuyaPulsarClient.status.value.state
                            )
                            if (pollSec <= 0) {
                                cancelWakeAlarm(applicationContext)
                                releaseShortPollWakeLock()
                                // Keep Tuya OAuth token warm in RAM (~0ms when valid; refreshes every ~118m) so instant
                                // Pulsar motion/doorbell bursts skip the OAuth round-trip (~500ms faster first frame).
                                // Stagger by 3.5s after service start to avoid racing MainActivity's initial health OAuth call!
                                // Applies 10-minute backoff on auth/network failure so invalid creds or captive portals never spam quota!
                                val netNow = NetworkStateMonitor.currentKind(applicationContext)
                                val nowMs = System.currentTimeMillis()
                                val pastStartupStagger = (nowMs - loopStartedAtMs) >= 3_500L
                                if (pastStartupStagger && creds.isConfigured() && cfg.pulsarInstantEnabled && netNow != NetworkKind.NONE) {
                                    val credsSig = "${creds.endpoint}|${creds.accessId}|${creds.deviceId}".hashCode()
                                    val backoffExpired = (nowMs - lastOAuthPrewarmFailMs) >= 600_000L ||
                                        lastOAuthPrewarmNetKind != netNow ||
                                        lastOAuthPrewarmCredsHash != credsSig
                                    if (backoffExpired) {
                                        val ok = runCatching { TuyaCloudClient.getTokenSync(creds).isNotBlank() }.getOrDefault(false)
                                        if (ok) {
                                            lastOAuthPrewarmFailMs = 0L
                                        } else {
                                            lastOAuthPrewarmFailMs = nowMs
                                            lastOAuthPrewarmNetKind = netNow
                                            lastOAuthPrewarmCredsHash = credsSig
                                        }
                                    }
                                }
                                // Interruptible wait so enabling background AI or Pulsar fallback wakes the loop in <50ms!
                                val idleWaitMs = if (!pastStartupStagger) 4_000L else 60_000L
                                pollWakeSignal.tryAcquire(idleWaitMs, TimeUnit.MILLISECONDS)
                                continue
                            }

                            // Hold a bounded 8s WakeLock strictly for the ~300ms shadow poll so screen-off CPU sleep can't interrupt HTTPS
                            acquireShortPollWakeLock(applicationContext, 8_000L)
                            try {
                                val netKind = NetworkStateMonitor.currentKind(applicationContext)
                                if (creds.isConfigured() && netKind != NetworkKind.NONE) {
                                    val nowMs = System.currentTimeMillis()
                                    val trig = TuyaCloudClient.pollTriggerShadowSync(creds)
                                    HeadlessBurstCoordinator.recordCloudPoll(
                                        nowMs = nowMs,
                                        lastMotionTs = trig.lastMotionTs,
                                        lastDoorbellTs = trig.lastDoorbellTs
                                    )

                                    val (doorbellFired, motionFired) = synchronized(triggerDedupLock) {
                                        val dbFired = HeadlessBurstPolicy.shouldFireTriggerOnPoll(
                                            persistedLastTs = lastPersistedDoorbellTs,
                                            incomingTs = trig.lastDoorbellTs,
                                            nowMs = nowMs
                                        )
                                        val motFired = HeadlessBurstPolicy.shouldFireTriggerOnPoll(
                                            persistedLastTs = lastPersistedMotionTs,
                                            incomingTs = trig.lastMotionTs,
                                            nowMs = nowMs
                                        )
                                        if (trig.lastDoorbellTs > lastPersistedDoorbellTs) {
                                            lastPersistedDoorbellTs = trig.lastDoorbellTs
                                            statePrefs.edit().putLong(KEY_LAST_DOORBELL_TS, lastPersistedDoorbellTs).apply()
                                        }
                                        if (trig.lastMotionTs > lastPersistedMotionTs) {
                                            lastPersistedMotionTs = trig.lastMotionTs
                                            statePrefs.edit().putLong(KEY_LAST_MOTION_TS, lastPersistedMotionTs).apply()
                                        }
                                        dbFired to motFired
                                    }

                                    val doorbellAccepted = if (doorbellFired) {
                                        dispatchDoorbellTrigger(
                                            cfg = cfg,
                                            creds = creds,
                                            source = DoorbellTriggerSource.CLOUD_POLL,
                                            eventId = "poll_${trig.lastDoorbellTs}",
                                            eventTimestampMs = trig.lastDoorbellTs,
                                            alarmPayload = null
                                        )
                                    } else {
                                        false
                                    }
                                    if (!doorbellAccepted && motionFired) {
                                        dispatchMotionTrigger(
                                            cfg = cfg,
                                            creds = creds,
                                            eventTimestampMs = trig.lastMotionTs,
                                            alarmPayload = null
                                        )
                                    }
                                } else if (!creds.isConfigured()) {
                                    HeadlessBurstCoordinator.recordCloudPollError("بيانات ربط الكاميرا غير مكتملة")
                                } else {
                                    HeadlessBurstCoordinator.recordCloudPollError("لا يوجد اتصال بالإنترنت")
                                }
                            } finally {
                                releaseShortPollWakeLock()
                            }

                            val waitMs = pollSec.coerceAtLeast(15) * 1000L
                            // Arm hardware ELAPSED_REALTIME_WAKEUP alarm BEFORE releasing CPU so screen-off sleep wakes right on time!
                            scheduleWakeAlarm(applicationContext, waitMs)
                            pollWakeSignal.drainPermits()
                            pollWakeSignal.tryAcquire(waitMs + 5_000L, TimeUnit.MILLISECONDS)
                        } else {
                            TuyaPulsarClient.stop("وضع خادم الكمبيوتر المحلي نشط")
                            cancelWakeAlarm(applicationContext)
                            releaseShortPollWakeLock()
                            val netKind = NetworkStateMonitor.currentKind(applicationContext)
                            val targetHost = LanTlsTrust.extractHost(cfg.serverUrl)
                            val isPrivateLanTarget = SecurityCrypto.isLoopbackOrPrivateLanHost(targetHost)
                            val lanReachable = !isPrivateLanTarget || netKind == NetworkKind.WIFI || netKind == NetworkKind.OTHER
                            if (netKind == NetworkKind.NONE || !lanReachable) {
                                sseFailureStreak = 0
                                pollWakeSignal.tryAcquire(
                                    DataBudgetDecisions.computeSseBackoffMs(0, isLanReachableNetwork = false),
                                    TimeUnit.MILLISECONDS
                                )
                                continue
                            }
                            var receivedAnyEvent = false
                            DoorApiClient.listenSseBlocking(
                                cfg = cfg,
                                isRunning = { running.get() && !Thread.currentThread().isInterrupted },
                                onConnOpened = { conn -> activeSseConn.set(conn) }
                            ) { msg ->
                                receivedAnyEvent = true
                                sseFailureStreak = 0
                                if (msg.optString("type") == "event") {
                                    val data = msg.optJSONObject("data") ?: return@listenSseBlocking
                                    handleIncomingSseEvent(data, cfg)
                                }
                            }
                            activeSseConn.set(null)
                            if (!running.get()) break
                            if (!receivedAnyEvent) sseFailureStreak++
                            val sseWaitMs = DataBudgetDecisions.computeSseBackoffMs(sseFailureStreak, isLanReachableNetwork = true)
                            pollWakeSignal.tryAcquire(sseWaitMs, TimeUnit.MILLISECONDS)
                        }
                    } catch (_: InterruptedException) {
                        break
                    } catch (e: Exception) {
                        Log.w(TAG, "Monitor loop poll warning: ${LogRedactionPolicy.redact(e.message)}")
                        HeadlessBurstCoordinator.recordCloudPollError("تعذر الفحص السحابي — جاري المحاولة مجدداً")
                        activeSseConn.set(null)
                        releaseShortPollWakeLock()
                        if (!running.get()) break
                        val retryMs = 15_000L
                        val cfgFallback = runCatching { AppPrefs.loadFastUiOnly(applicationContext) }.getOrNull()
                        val effectiveFallbackPoll = if (cfgFallback != null && DoorRepository.usesDirectCloud(cfgFallback)) {
                            TuyaPulsarProtocol.effectiveFallbackPollSeconds(
                                configuredPollSeconds = cfgFallback.cloudPollSeconds,
                                pulsarInstantEnabled = cfgFallback.pulsarInstantEnabled,
                                pulsarState = TuyaPulsarClient.status.value.state
                            )
                        } else {
                            0
                        }
                        if (effectiveFallbackPoll > 0) {
                            scheduleWakeAlarm(applicationContext, retryMs)
                        }
                        try {
                            pollWakeSignal.tryAcquire(retryMs, TimeUnit.MILLISECONDS)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
                cancelWakeAlarm(applicationContext)
                releaseShortPollWakeLock()
                activeSseConn.set(null)
                workerThread.compareAndSet(Thread.currentThread(), null)
            }
            workerThread.set(worker)
        } else {
            // Worker already active: immediately refresh banner & wake sleeping loop when settings/alarm updated!
            updateServiceBanner(cfgFast, null)
            if (intent?.action == ACTION_WAKE_IMMEDIATE || intent?.action == ACTION_ALARM_WAKE_POLL) {
                signalImmediatePoll()
            }
        }
        return START_STICKY
    }

    private fun handleInstantPulsarEvent(event: ParsedPulsarEvent) {
        if (!running.get()) return
        val cfg = runCatching { AppPrefs.load(applicationContext) }.getOrNull() ?: return
        if (!cfg.alertsEnabled || !DoorRepository.usesDirectCloud(cfg)) return
        val creds = runCatching { SecureCredentialsStore.load(applicationContext) }.getOrNull() ?: return
        if (!creds.isConfigured()) return

        hydrateDedupStateIfNeeded()
        val statePrefs = applicationContext.getSharedPreferences(MONITOR_PREFS, Context.MODE_PRIVATE)
        val ts = event.eventTimestampMs.takeIf { it > 0L } ?: System.currentTimeMillis()
        when (event.kind) {
            PulsarEventKind.DOORBELL -> {
                synchronized(triggerDedupLock) {
                    if (ts > lastPersistedDoorbellTs) {
                        lastPersistedDoorbellTs = ts
                        statePrefs.edit().putLong(KEY_LAST_DOORBELL_TS, ts).apply()
                    }
                }
                dispatchDoorbellTrigger(
                    cfg = cfg,
                    creds = creds,
                    source = DoorbellTriggerSource.PULSAR_INSTANT,
                    eventId = event.eventId,
                    eventTimestampMs = ts,
                    alarmPayload = event.alarmPayload
                )
            }
            PulsarEventKind.MOTION -> {
                synchronized(triggerDedupLock) {
                    if (ts > lastPersistedMotionTs) {
                        lastPersistedMotionTs = ts
                        statePrefs.edit().putLong(KEY_LAST_MOTION_TS, ts).apply()
                    }
                }
                dispatchMotionTrigger(
                    cfg = cfg,
                    creds = creds,
                    eventTimestampMs = ts,
                    alarmPayload = event.alarmPayload
                )
            }
            PulsarEventKind.OTHER -> Unit
        }
    }

    private fun dispatchDoorbellTrigger(
        cfg: ServerConfig,
        creds: TuyaCredentials,
        source: DoorbellTriggerSource,
        eventId: String,
        eventTimestampMs: Long,
        alarmPayload: TuyaAlarmPayload? = null
    ): Boolean {
        // Single authoritative dedup + incoming call orchestration lives in DoorbellCallCoordinator!
        return DoorbellCallCoordinator.startRealDoorbellCall(
            ctx = applicationContext,
            cfg = cfg,
            creds = creds,
            source = source,
            eventId = eventId,
            eventTimestampMs = eventTimestampMs,
            initialSnapshotUrl = null, // Never persist expiring remote HTTPS URLs into LocalMediaStore events
            alarmPayload = alarmPayload,
            onServiceBannerChanged = { banner -> updateServiceBanner(cfg, banner) }
        )
    }

    private enum class InstantMotionResult {
        HANDLED_DONE,
        SAVED_NEEDS_OPTIONAL_BURST,
        UNUSABLE_FALLBACK
    }

    private fun dispatchMotionTrigger(
        cfg: ServerConfig,
        creds: TuyaCredentials,
        eventTimestampMs: Long,
        alarmPayload: TuyaAlarmPayload? = null
    ) {
        val normTs = DoorbellCallEngine.normalizeEpochMillis(eventTimestampMs)
        val allowMotion = synchronized(triggerDedupLock) {
            if (normTs > 0L && lastMotionHandledTs > 0L && (normTs - lastMotionHandledTs) < 25_000L) {
                false
            } else {
                if (normTs > lastMotionHandledTs) lastMotionHandledTs = normTs
                true
            }
        }
        if (!allowMotion) return

        // Respect foreground Live View: avoid duplicate alerts, redundant snapshots, and FaceAiEngine.lock contention!
        if (TuyaWebRtcMqttManager.hasActiveSession() || HeadlessBurstCoordinator.isForegroundLiveActive()) {
            return
        }

        // FAST PATH (~0.5–1.8s): Grab the camera's OWN exact-moment encrypted alarm snapshot (or Tuya Cloud Capture)
        // BEFORE the person leaves the doorway — ZERO 12s WebRTC startup delay and ZERO P2P slot contention!
        val instantSnap = runCatching {
            TuyaAlarmSnapshotClient.fetchAlarmSnapshotSync(
                creds = creds,
                alarmPayload = alarmPayload,
                expectedEventTsMs = normTs,
                preferDoorbellOnly = false,
                allowShadowLookup = true,
                allowCloudCaptureFallback = true
            )
        }.getOrNull()

        if (instantSnap != null) {
            when (handleInstantMotionSnapshot(cfg, instantSnap)) {
                InstantMotionResult.HANDLED_DONE -> return
                InstantMotionResult.SAVED_NEEDS_OPTIONAL_BURST -> {
                    // Exact-moment photo is already preserved in Events; optionally run a brief headless check
                    // without saving a duplicate late empty frame if the visitor already left.
                    if (cfg.backgroundHeadlessAiEnabled && cfg.onDeviceAiEnabled) {
                        HeadlessBurstCoordinator.runBurstSync(
                            ctx = applicationContext,
                            cfg = cfg,
                            creds = creds,
                            trigger = BurstTriggerKind.MOTION,
                            suppressSilentMotionLog = true,
                            onServiceBannerChanged = { banner -> updateServiceBanner(cfg, banner) }
                        )
                    }
                    return
                }
                InstantMotionResult.UNUSABLE_FALLBACK -> {
                    // Blank/corrupt instant snapshot -> fall through identically to instantSnap == null
                }
            }
        }

        // FALLBACK PATH: Only used if instant alarm snapshot was unavailable or blank.
        if (cfg.backgroundHeadlessAiEnabled && cfg.onDeviceAiEnabled) {
            val outcome = HeadlessBurstCoordinator.runBurstSync(
                ctx = applicationContext,
                cfg = cfg,
                creds = creds,
                trigger = BurstTriggerKind.MOTION,
                onServiceBannerChanged = { banner -> updateServiceBanner(cfg, banner) }
            )
            // Only emit legacy generic motion alert if burst skipped AND user didn't choose people+vehicles-only
            if (!outcome.executed &&
                outcome.skipReason != BurstSkipReason.FOREGROUND_ACTIVE &&
                !cfg.backgroundHeadlessPeopleVehiclesOnly
            ) {
                dispatchLegacyMotionAlert(cfg)
            }
        } else {
            dispatchLegacyMotionAlert(cfg)
        }
    }

    /**
     * Inspects and persists the camera's exact-moment alarm snapshot with On-Device Face AI.
     */
    private fun handleInstantMotionSnapshot(
        cfg: ServerConfig,
        snap: InstantSnapshotResult
    ): InstantMotionResult {
        val jpeg = snap.jpegBytes
        val analysis = if (cfg.onDeviceAiEnabled) {
            runCatching { OnDeviceVisionEngine.analyzeInstantAlarmSnapshot(applicationContext, jpeg) }.getOrNull()
        } else null

        val blankAndNight = if (analysis == null) {
            runCatching { OnDeviceVisionEngine.checkBlankAndNightWatch(applicationContext, jpeg) }.getOrDefault(false to false)
        } else {
            analysis.blankFrame to analysis.isNightWatchActive
        }
        if (blankAndNight.first) return InstantMotionResult.UNUSABLE_FALLBACK
        val isNight = blankAndNight.second

        // 1. Known face recognized directly on the exact-moment hardware snapshot!
        val knownName = analysis?.knownName?.takeIf { it.isNotBlank() }
        if (knownName != null) {
            val name = knownName
            val role = analysis.knownRole?.takeIf { it.isNotBlank() } ?: "عائلة"
            val scorePct = analysis.knownScorePct
            val (_, snapUrl) = LocalMediaStore.saveSnapshotBytes(applicationContext, jpeg, "face")
            analysis.knownFaceId?.let { fid ->
                LocalMediaStore.tagMediaWithPerson(applicationContext, snapUrl, fid, name, role)
            }
            val title = "تم التعرف على: $name ($role)"
            val details = if (scorePct > 0) "وصل $name أمام الباب (تطابق $scorePct% • لقطة فورية)" else "وصل $name أمام الباب (لقطة فورية)"
            LocalMediaStore.pushEvent(
                applicationContext, "face_known", "info", title, details,
                snapshotUrl = snapUrl,
                faceId = analysis.knownFaceId,
                personName = name,
                personRole = role
            )
            SmartNotificationCenter.dispatch(
                ctx = applicationContext,
                payload = NotificationEventPayload(
                    kind = "face_known",
                    severity = "info",
                    title = title,
                    details = details,
                    personName = name,
                    personRole = role,
                    snapshotUrl = snapUrl,
                    inlineJpegBytes = jpeg
                ),
                cfgOverride = cfg
            )
            HeadlessBurstCoordinator.recordInstantAlarmOutcome("تم التعرف على $name", snap.elapsedMs)
            return InstantMotionResult.HANDLED_DONE
        }

        // 2. Unknown face detected on the exact-moment hardware snapshot!
        if (analysis?.unknownFaceDetected == true) {
            val kind = if (isNight) "suspicious_night" else "face_unknown"
            val sev = if (isNight) "critical" else "warning"
            val title = if (isNight) "تنبيه ليلي: شخص مجهول أمام الباب" else "شخص مجهول أمام الباب"
            val details = if (isNight) "رُصد وجه غير مسجل خلال المراقبة الليلية (لقطة فورية)" else "تم رصد وجه غير مسجل أمام الباب (لقطة فورية)"
            val (_, snapUrl) = LocalMediaStore.saveSnapshotBytes(applicationContext, jpeg, if (isNight) "night" else "unknown")
            LocalMediaStore.pushEvent(applicationContext, kind, sev, title, details, snapshotUrl = snapUrl)
            SmartNotificationCenter.dispatch(
                ctx = applicationContext,
                payload = NotificationEventPayload(
                    kind = kind,
                    severity = sev,
                    title = title,
                    details = details,
                    snapshotUrl = snapUrl,
                    inlineJpegBytes = jpeg
                ),
                cfgOverride = cfg
            )
            HeadlessBurstCoordinator.recordInstantAlarmOutcome(if (isNight) "شخص مجهول (ليلي)" else "شخص مجهول", snap.elapsedMs)
            return InstantMotionResult.HANDLED_DONE
        }

        // 3. No clear front face in the instant snapshot (e.g. person opening door quickly / side angle):
        // ALWAYS preserve the exact-moment camera snapshot immediately so the moment is NEVER lost!
        val (_, snapUrl) = LocalMediaStore.saveSnapshotBytes(applicationContext, jpeg, "motion")
        val cmdLower = snap.cmd.lowercase(java.util.Locale.ROOT)
        val cameraHumanFlag = cmdLower.contains("human") || cmdLower.contains("person") || cmdLower.contains("face")
        val shouldSuppressMotionPush = cfg.backgroundHeadlessAiEnabled &&
            cfg.backgroundHeadlessPeopleVehiclesOnly &&
            !isNight &&
            !cameraHumanFlag
        if (!shouldSuppressMotionPush) {
            val kind = if (isNight) "suspicious_night" else "motion"
            val sev = if (isNight) "critical" else "info"
            val title = when {
                isNight -> "حركة ليلية أمام الباب"
                cameraHumanFlag -> "شخص أمام الباب"
                else -> "حركة أمام الباب"
            }
            val details = if (isNight) {
                "تم رصد حركة والتقاط صورة فورية أثناء المراقبة الليلية"
            } else {
                "تم التقاط صورة فورية لحظة رصد الحركة أمام الباب"
            }
            LocalMediaStore.pushEvent(applicationContext, kind, sev, title, details, snapshotUrl = snapUrl)
            SmartNotificationCenter.dispatch(
                ctx = applicationContext,
                payload = NotificationEventPayload(
                    kind = kind,
                    severity = sev,
                    title = title,
                    details = details,
                    snapshotUrl = snapUrl,
                    inlineJpegBytes = jpeg
                ),
                cfgOverride = cfg
            )
            HeadlessBurstCoordinator.recordInstantAlarmOutcome("لقطة حركة فورية", snap.elapsedMs)
            return InstantMotionResult.HANDLED_DONE
        }

        // People+Vehicles-only filter is ON and instant snapshot had no visible front face:
        // Log the exact-moment photo silently so it's preserved in timeline, and allow optional follow-up AI check.
        LocalMediaStore.pushEvent(
            applicationContext,
            "motion",
            "info",
            "حركة أمام الباب — لقطة فورية",
            "تم حفظ اللقطة الفورية لحظة الحركة (جاري التحقق الإضافي من وجود وجه أو مركبة)",
            snapshotUrl = snapUrl
        )
        HeadlessBurstCoordinator.recordInstantAlarmOutcome("حفظ لقطة فورية", snap.elapsedMs)
        return InstantMotionResult.SAVED_NEEDS_OPTIONAL_BURST
    }

    private fun buildIdleBannerText(cfg: ServerConfig): String {
        return if (DoorRepository.usesDirectCloud(cfg)) {
            when {
                cfg.pulsarInstantEnabled && cfg.cloudPollSeconds > 0 && cfg.backgroundHeadlessAiEnabled ->
                    "استقبال فوري للجرس + فحص ذكي احتياطي (كل ${cfg.cloudPollSeconds}ث • 0 جلسات خاملة)"
                cfg.pulsarInstantEnabled && cfg.cloudPollSeconds > 0 ->
                    "استقبال فوري للجرس + مراقبة احتياطية (كل ${cfg.cloudPollSeconds}ث)"
                cfg.pulsarInstantEnabled ->
                    "استقبال فوري لجرس الباب نشط (0 جلسات كاميرا خاملة)"
                cfg.cloudPollSeconds > 0 && cfg.backgroundHeadlessAiEnabled ->
                    "مراقبة ذكية في الخلفية (كل ${cfg.cloudPollSeconds}ث • 0 جلسات خاملة)"
                cfg.cloudPollSeconds > 0 ->
                    "مراقبة الجرس والمراقبة الليلية نشطة (كل ${cfg.cloudPollSeconds}ث)"
                else -> "مراقبة الفترات الليلية والتنبيهات جاهزة"
            }
        } else {
            "استقبال تنبيهات الجرس والوجوه والصور فورياً"
        }
    }

    private fun dispatchLegacyMotionAlert(cfg: ServerConfig) {
        val fresh = LocalMediaStore.latestFrameJpeg?.takeIf {
            System.currentTimeMillis() - LocalMediaStore.latestFrameAtMs <= 90_000L
        }
        val snapUrl = fresh?.let {
            runCatching { LocalMediaStore.saveSnapshotBytes(applicationContext, it, "motion").second }.getOrNull()
        }
        LocalMediaStore.pushEvent(
            applicationContext, "motion", "info",
            "حركة أمام الباب", "تم رصد حركة قرب الباب",
            snapshotUrl = snapUrl
        )
        SmartNotificationCenter.dispatch(
            ctx = applicationContext,
            payload = NotificationEventPayload(
                kind = "motion",
                severity = "info",
                details = "تم رصد حركة قرب الباب",
                snapshotUrl = snapUrl,
                inlineJpegBytes = fresh
            ),
            cfgOverride = cfg
        )
    }

    private fun updateServiceBanner(cfg: ServerConfig, overrideText: String?) {
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager ?: return
            val openAppIntent = PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(this, CH_SERVICE)
                .setSmallIcon(R.drawable.ic_notif_shield)
                .setContentTitle("مراقبة كاميرا الباب نشطة")
                .setContentText(overrideText ?: buildIdleBannerText(cfg))
                .setContentIntent(openAppIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build()
            nm.notify(FG_ID, notif)
        }
    }

    private fun handleIncomingSseEvent(evt: JSONObject, cfg: ServerConfig) {
        val kind = evt.optString("kind", "").trim()
        val title = stripEmojis(evt.optString("title", ""))
        val details = stripEmojis(evt.optString("details", ""))
        val severity = evt.optString("severity", "info")
        val snapUrl = evt.optString("snapshot_url", "").takeIf { it.isNotBlank() && it != "null" }
        val vidUrl = evt.optString("video_url", "").takeIf { it.isNotBlank() && it != "null" }
        val personName = evt.optString("person_name", "").takeIf { it.isNotBlank() && it != "null" }
        val personRole = evt.optString("person_role", "").takeIf { it.isNotBlank() && it != "null" }
        val scheduleName = evt.optString("schedule_name", "").takeIf { it.isNotBlank() && it != "null" }
        if (kind.equals("doorbell_ring", ignoreCase = true) || kind.equals("doorbell", ignoreCase = true)) {
            DoorbellCallCoordinator.startRealDoorbellCall(
                ctx = applicationContext,
                cfg = cfg,
                creds = null,
                source = DoorbellTriggerSource.PC_SERVER_SSE,
                eventId = evt.optString("id", ""),
                eventTimestampMs = System.currentTimeMillis(),
                initialVisitorName = personName,
                initialVisitorRole = personRole,
                initialSnapshotUrl = snapUrl
            )
            return
        }
        SmartNotificationCenter.dispatch(
            ctx = applicationContext,
            payload = NotificationEventPayload(
                kind = kind,
                severity = severity,
                title = title,
                details = details,
                personName = personName,
                personRole = personRole,
                scheduleName = scheduleName,
                snapshotUrl = snapUrl,
                videoUrl = vidUrl
            ),
            cfgOverride = cfg
        )
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // When user swipes app out of Recents, finalize any active local recording and force-flush
        // camera sessions (non-silent) to strictly protect camera hardware P2P slots!
        runCatching { HeadlessBurstCoordinator.preemptForForegroundSync(900L) }
        runCatching { OnDeviceVisionEngine.onStreamStopped() }
        val appCtx = applicationContext
        Thread {
            runCatching { TuyaWebRtcMqttManager.stopAll(silent = false) }
            runCatching {
                val cfg = AppPrefs.load(appCtx)
                if (!DoorRepository.usesDirectCloud(cfg) && cfg.serverUrl.isNotBlank()) {
                    DoorApiClient.stopWebRtcSessionSync(cfg, clientId = "", forceDisconnect = true)
                }
            }
        }.apply {
            start()
            try { join(900) } catch (_: InterruptedException) {}
        }
        super.onTaskRemoved(rootIntent)
    }

    /** Android 15 (API 35+) dataSync FGS 6-hour quota graceful handler to prevent ForegroundServiceTimeoutException. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopWorkerSafely()
        MonitorWatchdogWorker.schedule(applicationContext)
        stopSelf(startId)
    }

    private fun stopWorkerSafely() {
        running.set(false)
        isActive = false
        runCatching { TuyaPulsarClient.stop("توقفت خدمة المراقبة الخلفية") }
        cancelWakeAlarm(applicationContext)
        releaseShortPollWakeLock()
        releasePulsarEventWakeLock(force = true)
        signalImmediatePoll()
        runCatching { HeadlessBurstCoordinator.preemptForForegroundSync(800L) }
        runCatching { activeSseConn.getAndSet(null)?.disconnect() }
        workerThread.getAndSet(null)?.interrupt()
        synchronized(executorLock) {
            runCatching { doorbellEventExecutor?.shutdownNow() }
            runCatching { motionEventExecutor?.shutdownNow() }
            doorbellEventExecutor = null
            motionEventExecutor = null
        }
    }

    override fun onDestroy() {
        stopWorkerSafely()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
