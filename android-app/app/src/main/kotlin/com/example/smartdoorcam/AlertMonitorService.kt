package com.example.smartdoorcam

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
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
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Internal non-exported Wakeup Receiver triggered by AlarmManager (ELAPSED_REALTIME_WAKEUP).
 * Guarantees background cloud trigger polling runs reliably even while the phone screen is OFF
 * and the Android Linux kernel suspends CLOCK_MONOTONIC (where plain Thread.sleep freezes).
 */
class BackgroundPollReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val appCtx = context.applicationContext
        if (intent.action == CameraNodeService.ACTION_KEEPALIVE_ALARM) {
            val cfgFast = runCatching { AppPrefs.loadFastUiOnly(appCtx) }.getOrNull() ?: return
            if (!cfgFast.alertsEnabled || cfgFast.resolvedDeviceRole() != DeviceRole.CAMERA_NODE) {
                CameraNodeService.cancelKeepAliveAlarm(appCtx)
                return
            }
            AlertMonitorService.acquireShortPollWakeLock(appCtx, 10_000L)
            CameraNodeService.scheduleKeepAliveAlarm(appCtx)
            CameraNodeService.keepAlivePulse(appCtx)
            return
        }
        if (intent.action != AlertMonitorService.ACTION_ALARM_WAKE_POLL) return
        val cfgFast = runCatching { AppPrefs.loadFastUiOnly(appCtx) }.getOrNull() ?: return
        val roleCaps = MultiDeviceRolePolicy.capabilitiesFor(cfgFast.resolvedDeviceRole(), cfgFast.operationMode, cfgFast.fcmEnabled)
        val effectivePollSec = if (roleCaps.allowFallbackCloudPoll) {
            TuyaPulsarProtocol.effectiveFallbackPollSeconds(
                configuredPollSeconds = cfgFast.cloudPollSeconds,
                pulsarInstantEnabled = cfgFast.pulsarInstantEnabled && roleCaps.allowTuyaPulsar,
                pulsarState = TuyaPulsarClient.status.value.state
            )
        } else {
            0
        }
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

        @Volatile
        var isLanSseActive: Boolean = false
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
            if (!cfgFast.alertsEnabled || cfgFast.resolvedDeviceRole() == DeviceRole.CAMERA_NODE) {
                stopIfRunning(appCtx)
                return false
            }
            // Avoid repeatedly re-promoting and flashing the transient startup notice when already active!
            if (isActive) {
                if (wakeImmediate) signalImmediatePoll()
                return true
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
    private val mainHandler = Handler(Looper.getMainLooper())
    private val fgHideGeneration = AtomicLong(0L)
    private val fgHideToken = Any()
    private val workerThread = AtomicReference<Thread?>(null)
    private val activeSseConn = AtomicReference<HttpURLConnection?>(null)
    private val triggerDedupLock = Any()
    private var dedupHydrated = false
    private var lastPersistedDoorbellTs = 0L
    private var lastPersistedMotionTs = 0L
    private var lastMotionHandledTs = 0L
    @Volatile private var lastBackgroundBackfillMs: Long = 0L
    @Volatile private var pendingReconnectOfflineMs: Long = 0L
    @Volatile private var lastSentPulsarOnlineState: Boolean = false
    private val reconnectListener: (Long, NetworkKind) -> Unit = { offlineMs, _ ->
        if (offlineMs >= TuyaQuotaEconomyPolicy.OFFLINE_RECONNECT_MIN_GAP_MS) {
            pendingReconnectOfflineMs = maxOf(pendingReconnectOfflineMs, offlineMs)
            signalImmediatePoll()
        }
    }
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
        TuyaQuotaTracker.init(applicationContext)
        runCatching { NetworkStateMonitor.start(applicationContext) }
        runCatching { NetworkStateMonitor.addReconnectListener(reconnectListener) }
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

        // Brief non-pinned startup confirmation banner: satisfies Android startForeground() contract
        // cleanly and auto-hides after 5s via stopForeground(STOP_FOREGROUND_REMOVE) so users NEVER
        // have a permanently pinned status notification cluttering their shade!
        val fgNotif = NotificationCompat.Builder(this, CH_SERVICE)
            .setSmallIcon(R.drawable.ic_notif_shield)
            .setContentTitle("مراقبة كاميرا الباب نشطة")
            .setContentText(fgText)
            .setContentIntent(openAppIntent)
            .setOngoing(false)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()

        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, FG_ID, fgNotif, fgsType)

        if (!cfgFast.alertsEnabled || cfgFast.resolvedDeviceRole() == DeviceRole.CAMERA_NODE) {
            running.set(false)
            isActive = false
            cancelWakeAlarm(applicationContext)
            stopSelf()
            return START_NOT_STICKY
        }

        // Keep PRIMARY Pulsar WSS service promoted in foreground (silent minimal channel) so Android/Samsung One UI
        // never freezes instant 0-API-call doorbell & motion delivery; auto-hide on FAMILY_MEMBER / non-Pulsar roles.
        val keepForegroundForPulsar = cfgFast.resolvedDeviceRole() == DeviceRole.PRIMARY &&
            DoorRepository.usesDirectCloud(cfgFast) &&
            cfgFast.pulsarInstantEnabled
        if (!keepForegroundForPulsar && HapticSignaturePolicy.shouldAutoHideServiceBanner(isForegroundServiceBanner = true)) {
            scheduleTransientForegroundHide(fgHideGeneration.incrementAndGet())
        }

        isActive = true
        ensureExecutorsReady()
        if (running.compareAndSet(false, true)) {
            val worker = thread(isDaemon = true, name = "SmartDoorMonitorLoop") {
                val statePrefs = applicationContext.getSharedPreferences(MONITOR_PREFS, Context.MODE_PRIVATE)
                val loopStartedAtMs = System.currentTimeMillis()
                var sseFailureStreak = 0
                var pollFailureStreak = 0
                TuyaAlarmSnapshotClient.init(applicationContext)
                hydrateDedupStateIfNeeded()

                while (running.get() && !Thread.currentThread().isInterrupted) {
                    try {
                        val cfg = AppPrefs.load(applicationContext)
                        if (!cfg.alertsEnabled || cfg.resolvedDeviceRole() == DeviceRole.CAMERA_NODE) {
                            running.set(false)
                            cancelWakeAlarm(applicationContext)
                            stopSelf()
                            break
                        }

                        // Always monitor automatic Night Watch start & end schedule transitions
                        NightWatchTransitionTracker.checkAndNotify(applicationContext)

                        val role = cfg.resolvedDeviceRole()
                        val useDirectCloudMonitor = DoorRepository.usesDirectCloud(cfg) && role != DeviceRole.HOME_SERVER_CLIENT
                        if (useDirectCloudMonitor) {
                            isLanSseActive = false
                            val roleCaps = MultiDeviceRolePolicy.capabilitiesFor(role, cfg.operationMode, cfg.fcmEnabled)
                            val allowPulsar = MultiDeviceRolePolicy.shouldRunTuyaPulsar(
                                role = role,
                                operationMode = cfg.operationMode,
                                alertsEnabled = cfg.alertsEnabled,
                                pulsarInstantEnabled = cfg.pulsarInstantEnabled
                            )
                            val creds = SecureCredentialsStore.load(applicationContext)
                            // Enforce MultiDeviceRolePolicy: ONLY PRIMARY connects to Tuya Pulsar WSS;
                            // FAMILY_MEMBER & HOME_SERVER_CLIENT rely on encrypted FCM wake (0 Failover stealing!).
                            if (allowPulsar) {
                                TuyaPulsarClient.startOrUpdate(
                                    creds = creds,
                                    enabled = true,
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
                            } else {
                                TuyaPulsarClient.stop("مُدار عبر الإشعارات العائلية (${role.labelAr})")
                            }

                            val pollSec = if (roleCaps.allowFallbackCloudPoll) {
                                TuyaPulsarProtocol.effectiveFallbackPollSeconds(
                                    configuredPollSeconds = cfg.cloudPollSeconds,
                                    pulsarInstantEnabled = allowPulsar,
                                    pulsarState = TuyaPulsarClient.status.value.state
                                )
                            } else {
                                0
                            }
                            if (pollSec <= 0) {
                                cancelWakeAlarm(applicationContext)
                                releaseShortPollWakeLock()
                                // Economy Mode:
                                // 1. NEVER pre-warm Tuya OAuth token on idle timers (saves 12+ /v1.0/token calls/day!).
                                // 2. Send lightweight PRIMARY Pulsar heartbeat to Cloudflare Worker so Worker skips its
                                //    fallback Tuya cron completely (0 Tuya API calls/day while PRIMARY Pulsar is live!).
                                // 3. Trigger 1-call cloud backfill ONLY after genuine offline reconnect (>=45s) or >=3h
                                //    without Pulsar — never blind hourly polling!
                                val netNow = NetworkStateMonitor.currentKind(applicationContext)
                                val nowMs = System.currentTimeMillis()
                                val pastStartupStagger = (nowMs - loopStartedAtMs) >= 3_500L
                                val pulsarConnectedNow = allowPulsar && TuyaPulsarClient.isConnected()
                                if (allowPulsar && netNow != NetworkKind.NONE && cfg.fcmEnabled) {
                                    if (pulsarConnectedNow) {
                                        FcmFamilyKeyManager.sendPrimaryPulsarHeartbeatAsync(
                                            context = applicationContext,
                                            cfg = cfg,
                                            pulsarConnected = true,
                                            force = !lastSentPulsarOnlineState
                                        )
                                        lastSentPulsarOnlineState = true
                                    } else if (lastSentPulsarOnlineState) {
                                        FcmFamilyKeyManager.sendPrimaryPulsarHeartbeatAsync(
                                            context = applicationContext,
                                            cfg = cfg,
                                            pulsarConnected = false,
                                            force = true
                                        )
                                        lastSentPulsarOnlineState = false
                                    }
                                }
                                if (pastStartupStagger && creds.isConfigured() && netNow != NetworkKind.NONE) {
                                    val offlineGapMs = pendingReconnectOfflineMs
                                    val isPrimaryOrReconnect = allowPulsar || offlineGapMs >= TuyaQuotaEconomyPolicy.OFFLINE_RECONNECT_MIN_GAP_MS
                                    val backfillDue = isPrimaryOrReconnect &&
                                        !TuyaCloudClient.isQuotaExhaustedNow(creds, nowMs) &&
                                        TuyaQuotaEconomyPolicy.shouldRunAutoCloudBackfill(
                                            offlineDurationMs = offlineGapMs,
                                            pulsarConnected = pulsarConnectedNow,
                                            nowMs = nowMs,
                                            lastBackfillMs = lastBackgroundBackfillMs,
                                            tier = TuyaQuotaTracker.currentTier(nowMs)
                                        )
                                    if (backfillDue) {
                                        pendingReconnectOfflineMs = 0L
                                        lastBackgroundBackfillMs = nowMs
                                        runCatching {
                                            TuyaAlarmSnapshotClient.syncMissedCloudEventsSync(
                                                ctx = applicationContext,
                                                creds = creds,
                                                cfg = cfg,
                                                lookbackHours = 12,
                                                force = false
                                            )
                                        }
                                    }
                                }
                                // Interruptible wait so enabling background AI, reconnect, or Pulsar fallback wakes in <50ms!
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
                                    val trig = TuyaAlarmSnapshotClient.pollTypedTriggerShadowSync(creds)
                                    pollFailureStreak = 0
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
                                        if (DoorbellCallEngine.classifyDoorbellFreshness(
                                                trig.lastDoorbellTs,
                                                nowMs,
                                                DoorbellTriggerSource.CLOUD_POLL
                                            ) == DoorbellFreshness.STALE_MISSED
                                        ) {
                                            DoorbellCallCoordinator.recordMissedDoorbellRingAsync(
                                                ctx = applicationContext,
                                                cfg = cfg,
                                                creds = creds,
                                                eventTimestampMs = trig.lastDoorbellTs,
                                                eventId = "mr_${trig.lastDoorbellTs}",
                                                reason = MissedDoorbellReason.OFFLINE_OR_DELAYED,
                                                alarmPayload = trig.doorbellPayload
                                            )
                                            false
                                        } else {
                                            dispatchDoorbellTrigger(
                                                cfg = cfg,
                                                creds = creds,
                                                source = DoorbellTriggerSource.CLOUD_POLL,
                                                eventId = "poll_${trig.lastDoorbellTs}",
                                                eventTimestampMs = trig.lastDoorbellTs,
                                                alarmPayload = trig.doorbellPayload
                                            )
                                        }
                                    } else {
                                        false
                                    }
                                    val motionIsFresh = trig.lastMotionTs > 0L && (nowMs - trig.lastMotionTs) <= 120_000L
                                    if (!doorbellAccepted && motionFired && motionIsFresh) {
                                        dispatchMotionTrigger(
                                            cfg = cfg,
                                            creds = creds,
                                            eventTimestampMs = trig.lastMotionTs,
                                            alarmPayload = trig.motionPayload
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

                            val waitMs = if (TuyaCloudClient.isQuotaExhaustedNow()) {
                                15L * 60L * 1_000L
                            } else {
                                pollSec.coerceAtLeast(180) * 1000L
                            }
                            // Arm hardware ELAPSED_REALTIME_WAKEUP alarm BEFORE releasing CPU so screen-off sleep wakes right on time!
                            scheduleWakeAlarm(applicationContext, waitMs)
                            pollWakeSignal.drainPermits()
                            pollWakeSignal.tryAcquire(waitMs + 5_000L, TimeUnit.MILLISECONDS)
                        } else {
                            TuyaPulsarClient.stop("وضع خادم المنزل المحلي نشط")
                            cancelWakeAlarm(applicationContext)
                            releaseShortPollWakeLock()
                            val sseTargetUrl = cfg.serverUrl.trim().trimEnd('/').ifBlank { cfg.fcmRelayUrl.trim().trimEnd('/') }
                            val sseCfg = if (sseTargetUrl.isNotBlank()) cfg.copy(serverUrl = sseTargetUrl) else cfg
                            val netKind = NetworkStateMonitor.currentKind(applicationContext)
                            val targetHost = LanTlsTrust.extractHost(sseCfg.serverUrl)
                            val isPrivateLanTarget = SecurityCrypto.isLoopbackOrPrivateLanHost(targetHost)
                            val lanReachable = !isPrivateLanTarget || netKind == NetworkKind.WIFI || netKind == NetworkKind.OTHER
                            if (sseTargetUrl.isBlank() || netKind == NetworkKind.NONE || !lanReachable) {
                                isLanSseActive = false
                                sseFailureStreak = 0
                                pollWakeSignal.tryAcquire(
                                    DataBudgetDecisions.computeSseBackoffMs(0, isLanReachableNetwork = false),
                                    TimeUnit.MILLISECONDS
                                )
                                continue
                            }
                            var receivedAnyEvent = false
                            DoorApiClient.listenSseBlocking(
                                cfg = sseCfg,
                                isRunning = { running.get() && !Thread.currentThread().isInterrupted },
                                onConnOpened = { conn ->
                                    activeSseConn.set(conn)
                                    isLanSseActive = true
                                }
                            ) { msg ->
                                receivedAnyEvent = true
                                sseFailureStreak = 0
                                if (msg.optString("type") == "event") {
                                    val data = msg.optJSONObject("data") ?: return@listenSseBlocking
                                    handleIncomingSseEvent(data, sseCfg)
                                }
                            }
                            isLanSseActive = false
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
                        val quotaOut = TuyaCloudClient.isQuotaExhaustedNow()
                        HeadlessBurstCoordinator.recordCloudPollError(
                            if (quotaOut) TuyaCloudClient.QUOTA_EXHAUSTED_MSG_AR
                            else "تعذر الفحص السحابي — جاري المحاولة مجدداً"
                        )
                        activeSseConn.set(null)
                        releaseShortPollWakeLock()
                        if (!running.get()) break
                        val retryMs = if (quotaOut) {
                            15L * 60L * 1_000L
                        } else {
                            val step = pollFailureStreak.coerceIn(0, 3)
                            pollFailureStreak++
                            (60_000L shl step).coerceAtMost(300_000L)
                        }
                        val cfgFallback = runCatching { AppPrefs.loadFastUiOnly(applicationContext) }.getOrNull()
                        val fbCaps = cfgFallback?.let {
                            MultiDeviceRolePolicy.capabilitiesFor(it.resolvedDeviceRole(), it.operationMode, it.fcmEnabled)
                        }
                        val effectiveFallbackPoll = if (cfgFallback != null && DoorRepository.usesDirectCloud(cfgFallback) && fbCaps?.allowFallbackCloudPoll == true) {
                            TuyaPulsarProtocol.effectiveFallbackPollSeconds(
                                configuredPollSeconds = cfgFallback.cloudPollSeconds,
                                pulsarInstantEnabled = cfgFallback.pulsarInstantEnabled && fbCaps.allowTuyaPulsar,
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
            // Worker already active: immediately refresh banner, abort any blocked LAN SSE socket off Main Thread
            // (so role/URL switches like HOME_SERVER_CLIENT -> PRIMARY/FAMILY_MEMBER take effect immediately!),
            // and wake sleeping loop when settings/alarm updated.
            updateServiceBanner(cfgFast, null)
            if (intent?.action == ACTION_WAKE_IMMEDIATE) {
                val sseConn = activeSseConn.getAndSet(null)
                if (sseConn != null) {
                    isLanSseActive = false
                    Thread({
                        runCatching { sseConn.disconnect() }
                        signalImmediatePoll()
                    }, "SmartDoorSseAbort").apply { isDaemon = true; start() }
                } else {
                    signalImmediatePoll()
                }
            } else if (intent?.action == ACTION_ALARM_WAKE_POLL) {
                signalImmediatePoll()
            }
        }
        return START_STICKY
    }

    private fun handleInstantPulsarEvent(event: ParsedPulsarEvent) {
        if (!running.get()) return
        val cfg = runCatching { AppPrefs.load(applicationContext) }.getOrNull() ?: return
        if (!cfg.alertsEnabled || !DoorRepository.usesDirectCloud(cfg)) return
        if (!MultiDeviceRolePolicy.shouldRunTuyaPulsar(cfg.resolvedDeviceRole(), cfg.operationMode, cfg.alertsEnabled, cfg.pulsarInstantEnabled)) return
        if (event.eventId.isNotBlank() && !FcmWakeDedupRegistry.recordIfFresh(event.eventId)) return
        val creds = runCatching { SecureCredentialsStore.load(applicationContext) }.getOrNull() ?: return
        if (!creds.isConfigured()) return

        hydrateDedupStateIfNeeded()
        val statePrefs = applicationContext.getSharedPreferences(MONITOR_PREFS, Context.MODE_PRIVATE)
        val nowMs = System.currentTimeMillis()
        val ts = event.eventTimestampMs.takeIf { it > 0L } ?: nowMs
        when (event.kind) {
            PulsarEventKind.DOORBELL -> {
                synchronized(triggerDedupLock) {
                    if (ts > lastPersistedDoorbellTs) {
                        lastPersistedDoorbellTs = ts
                        statePrefs.edit().putLong(KEY_LAST_DOORBELL_TS, ts).apply()
                    }
                }
                // Guard against Pulsar offline-backlog replays: if this ring happened > 45s ago while the phone
                // was offline, NEVER ring live — record it cleanly as a Missed Doorbell Ring + notify family!
                if (DoorbellCallEngine.classifyDoorbellFreshness(ts, nowMs, DoorbellTriggerSource.PULSAR_INSTANT) == DoorbellFreshness.STALE_MISSED) {
                    val missedId = "mr_$ts"
                    DoorbellCallCoordinator.recordMissedDoorbellRingAsync(
                        ctx = applicationContext,
                        cfg = cfg,
                        creds = creds,
                        eventTimestampMs = ts,
                        eventId = missedId,
                        reason = MissedDoorbellReason.OFFLINE_OR_DELAYED,
                        alarmPayload = event.alarmPayload
                    )
                    FcmFamilyKeyManager.broadcastZeroKnowledgeWakeAsync(
                        context = applicationContext,
                        cfg = cfg,
                        eventKind = FcmWakeEventKind.MISSED_RING,
                        eventId = missedId,
                        timestampMs = nowMs
                    )
                } else {
                    dispatchDoorbellTrigger(
                        cfg = cfg,
                        creds = creds,
                        source = DoorbellTriggerSource.PULSAR_INSTANT,
                        eventId = event.eventId,
                        eventTimestampMs = ts,
                        alarmPayload = event.alarmPayload
                    )
                }
            }
            PulsarEventKind.MOTION -> {
                synchronized(triggerDedupLock) {
                    if (ts > lastPersistedMotionTs) {
                        lastPersistedMotionTs = ts
                        statePrefs.edit().putLong(KEY_LAST_MOTION_TS, ts).apply()
                    }
                }
                // Ignore stale > 2m Pulsar motion backlog replayed on reconnect (backfill logs visits cleanly)
                if ((nowMs - ts) > 120_000L) return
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
        val started = DoorbellCallCoordinator.startRealDoorbellCall(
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
        if (started && source != DoorbellTriggerSource.FCM_WAKE) {
            // 100% Rust/PC-independent Zero-Knowledge wake fan-out from PRIMARY phone to standalone relay
            FcmFamilyKeyManager.broadcastZeroKnowledgeWakeAsync(
                context = applicationContext,
                cfg = cfg,
                eventKind = FcmWakeEventKind.RING,
                eventId = eventId,
                timestampMs = eventTimestampMs
            )
        }
        return started
    }

    private sealed class InstantMotionResult {
        data object HandledDone : InstantMotionResult()
        data object UnusableFallback : InstantMotionResult()
    }

    private fun dispatchMotionTrigger(
        cfg: ServerConfig,
        creds: TuyaCredentials,
        eventTimestampMs: Long,
        alarmPayload: TuyaAlarmPayload? = null
    ) {
        val normTs = DoorbellCallEngine.normalizeEpochMillis(eventTimestampMs)
        val quotaTier = TuyaQuotaTracker.currentTier()
        val motionCooldownMs = TuyaQuotaEconomyPolicy.effectiveMotionSnapshotCooldownMs(quotaTier)
        val allowMotion = synchronized(triggerDedupLock) {
            if (normTs > 0L && lastMotionHandledTs > 0L && (normTs - lastMotionHandledTs) < minOf(motionCooldownMs, 90_000L)) {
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

        // Strict Reserve Economy Guard: preserve remaining monthly Tuya quota strictly for Doorbell, Live & Door Open!
        if (!TuyaQuotaEconomyPolicy.shouldAllowApiCall(TuyaApiCategory.SNAPSHOT, quotaTier)) {
            dispatchLegacyMotionAlert(cfg)
            return
        }

        val wakeEventId = "mot_$normTs"

        // FAST PATH (~0.5–1.8s): Grab the camera's OWN exact-moment encrypted alarm snapshot (or Tuya Cloud Capture)
        // BEFORE the person leaves the doorway — ZERO 12s WebRTC startup delay and ZERO P2P slot contention!
        val instantSnap = runCatching {
            TuyaAlarmSnapshotClient.fetchAlarmSnapshotSync(
                creds = creds,
                alarmPayload = alarmPayload,
                expectedEventTsMs = normTs,
                preferDoorbellOnly = false,
                allowShadowLookup = true,
                allowCloudCaptureFallback = (quotaTier == QuotaEconomyTier.NORMAL),
                allowLogLookup = (quotaTier == QuotaEconomyTier.NORMAL)
            )
        }.getOrNull()

        if (instantSnap != null) {
            when (handleInstantMotionSnapshot(cfg, instantSnap)) {
                InstantMotionResult.HandledDone -> {
                    if (cfg.notifyMotionAndSecurity) {
                        FcmFamilyKeyManager.broadcastZeroKnowledgeWakeAsync(
                            context = applicationContext,
                            cfg = cfg,
                            eventKind = FcmWakeEventKind.MOTION,
                            eventId = wakeEventId,
                            timestampMs = normTs,
                            jpegBytes = instantSnap.jpegBytes
                        )
                    }
                    return
                }
                InstantMotionResult.UnusableFallback -> {
                    // Blank/corrupt instant snapshot -> fall through identically to instantSnap == null
                }
            }
        }

        // FALLBACK PATH: Capture crisp live doorway photo via bounded Headless WebRTC burst FIRST,
        // upload E2EE SDCP1 photo to relay, THEN wake family phones so EVERY phone receives the real photo!
        if (cfg.backgroundHeadlessAiEnabled && cfg.onDeviceAiEnabled) {
            val outcome = HeadlessBurstCoordinator.runBurstSync(
                ctx = applicationContext,
                cfg = cfg,
                creds = creds,
                trigger = BurstTriggerKind.MOTION,
                onServiceBannerChanged = { banner -> updateServiceBanner(cfg, banner) }
            )
            if (outcome.executed && outcome.framesDecoded > 0) {
                if (outcome.alertDispatched) {
                    if (cfg.notifyMotionAndSecurity) {
                        FcmFamilyKeyManager.broadcastZeroKnowledgeWakeAsync(
                            context = applicationContext,
                            cfg = cfg,
                            eventKind = FcmWakeEventKind.MOTION,
                            eventId = wakeEventId,
                            timestampMs = normTs,
                            jpegBytes = outcome.capturedPhotoJpeg
                        )
                    }
                } else {
                    // Intentionally filtered continuous daytime shadow/wind (People & Vehicles Only): record handled
                    // timestamp so cloud history backfill NEVER resurrects this muted trigger later as photoless motion!
                    TuyaAlarmSnapshotClient.markCloudTriggerHandledLocally(applicationContext, creds, normTs)
                }
            } else if (outcome.skipReason != BurstSkipReason.FOREGROUND_ACTIVE) {
                // Burst skipped (e.g., low battery / cooldown / offline) or decoded 0 frames:
                // ALWAYS notify in background so the user NEVER misses a genuine doorway motion alert!
                dispatchLegacyMotionAlert(cfg)
                if (cfg.notifyMotionAndSecurity) {
                    FcmFamilyKeyManager.broadcastZeroKnowledgeWakeAsync(
                        context = applicationContext,
                        cfg = cfg,
                        eventKind = FcmWakeEventKind.MOTION,
                        eventId = wakeEventId,
                        timestampMs = normTs
                    )
                }
            }
        } else {
            dispatchLegacyMotionAlert(cfg)
            if (cfg.notifyMotionAndSecurity) {
                FcmFamilyKeyManager.broadcastZeroKnowledgeWakeAsync(
                    context = applicationContext,
                    cfg = cfg,
                    eventKind = FcmWakeEventKind.MOTION,
                    eventId = wakeEventId,
                    timestampMs = normTs
                )
            }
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
        if (blankAndNight.first) return InstantMotionResult.UnusableFallback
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
            val details = if (scorePct > 0) "تطابق $scorePct%" else "رصد أمام الباب"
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
            return InstantMotionResult.HandledDone
        }

        // 2. Unknown face detected on the exact-moment hardware snapshot!
        if (analysis?.unknownFaceDetected == true) {
            val kind = if (isNight) "suspicious_night" else "face_unknown"
            val sev = if (isNight) "critical" else "warning"
            val title = if (isNight) "تنبيه ليلي: شخص مجهول أمام الباب" else "شخص مجهول أمام الباب"
            val details = if (isNight) "وجه غير مسجل خلال المراقبة الليلية" else "وجه غير مسجل أمام الباب"
            val (_, snapUrl) = LocalMediaStore.saveSnapshotBytes(applicationContext, jpeg, if (isNight) "night" else "unknown")
            val pushRes = LocalMediaStore.pushEventDetailed(applicationContext, kind, sev, title, details, snapshotUrl = snapUrl)
            if (!pushRes.suppressed) {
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
            }
            HeadlessBurstCoordinator.recordInstantAlarmOutcome(if (isNight) "شخص مجهول (ليلي)" else "شخص مجهول", snap.elapsedMs)
            return InstantMotionResult.HandledDone
        }

        // 3. No clear front face in the exact-moment hardware snapshot (e.g. person hooded, side-angle, or walking away):
        // ALWAYS save the hardware alarm JPEG, notify immediately with BigPicture photo, and broadcast E2EE SDCP1
        // to family phones (0 redundant 10s WebRTC follow-up streams, 0 silent drops on 4G/5G!).
        val (_, snapUrl) = LocalMediaStore.saveSnapshotBytes(applicationContext, jpeg, if (isNight) "night" else "motion")
        val cmdLower = snap.cmd.lowercase(java.util.Locale.ROOT)
        val cameraHumanFlag = cmdLower.contains("human") || cmdLower.contains("person") || cmdLower.contains("face")
        val kind = if (isNight) "suspicious_night" else "motion"
        val sev = if (isNight) "critical" else "info"
        val title = when {
            isNight -> "حركة ليلية أمام الباب"
            cameraHumanFlag -> "شخص أمام الباب"
            else -> "حركة أمام الباب"
        }
        val details = if (isNight) {
            "حركة خلال المراقبة الليلية"
        } else {
            "حركة قرب الباب"
        }
        val pushRes = LocalMediaStore.pushEventDetailed(applicationContext, kind, sev, title, details, snapshotUrl = snapUrl)
        if (!pushRes.suppressed) {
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
        }
        HeadlessBurstCoordinator.recordInstantAlarmOutcome("لقطة حركة فورية", snap.elapsedMs)
        return InstantMotionResult.HandledDone
    }

    private fun buildIdleBannerText(cfg: ServerConfig): String {
        val role = cfg.resolvedDeviceRole()
        if (role == DeviceRole.FAMILY_MEMBER) {
            return "وضع فرد العائلة • استقبال الإشعارات الفورية بدون تعارض"
        }
        if (role == DeviceRole.HOME_SERVER_CLIENT || !DoorRepository.usesDirectCloud(cfg)) {
            return "متصل بخادم المنزل • استقبال التنبيهات فورياً"
        }
        return when {
            cfg.pulsarInstantEnabled && cfg.cloudPollSeconds > 0 && cfg.backgroundHeadlessAiEnabled ->
                "استقبال فوري للجرس ومراقبة ذكية نشطة"
            cfg.pulsarInstantEnabled && cfg.cloudPollSeconds > 0 ->
                "استقبال فوري للجرس ومراقبة احتياطية"
            cfg.pulsarInstantEnabled ->
                "استقبال فوري لجرس الباب نشط"
            cfg.cloudPollSeconds > 0 && cfg.backgroundHeadlessAiEnabled ->
                "مراقبة ذكية في الخلفية نشطة"
            cfg.cloudPollSeconds > 0 ->
                "مراقبة الجرس والحماية الليلية نشطة"
            else -> "المراقبة والتنبيهات جاهزة"
        }
    }

    private fun dispatchLegacyMotionAlert(cfg: ServerConfig) {
        val fresh = LocalMediaStore.latestFrameJpeg?.takeIf {
            System.currentTimeMillis() - LocalMediaStore.latestFrameAtMs <= 90_000L
        }
        val snapUrl = fresh?.let {
            runCatching { LocalMediaStore.saveSnapshotBytes(applicationContext, it, "motion").second }.getOrNull()
        }
        val pushRes = LocalMediaStore.pushEventDetailed(
            applicationContext, "motion", "info",
            "حركة أمام الباب", "تم رصد حركة قرب الباب",
            snapshotUrl = snapUrl
        )
        if (!pushRes.suppressed) {
            SmartNotificationCenter.dispatch(
                ctx = applicationContext,
                payload = NotificationEventPayload(
                    kind = "motion",
                    severity = "info",
                    title = "حركة أمام الباب",
                    details = "حركة قرب الباب",
                    snapshotUrl = snapUrl,
                    inlineJpegBytes = fresh
                ),
                cfgOverride = cfg
            )
        }
    }

    private fun scheduleTransientForegroundHide(generation: Long) {
        mainHandler.removeCallbacksAndMessages(fgHideToken)
        mainHandler.postAtTime({
            if (fgHideGeneration.get() == generation && running.get()) {
                runCatching {
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                }
                runCatching {
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
                    nm?.cancel(FG_ID)
                }
            }
        }, fgHideToken, SystemClock.uptimeMillis() + HapticSignaturePolicy.SERVICE_BANNER_AUTO_HIDE_MS)
    }

    private fun updateServiceBanner(cfg: ServerConfig, overrideText: String?) {
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager ?: return
            // Never re-pin an idle status banner permanently on non-Pulsar roles;
            // on PRIMARY Pulsar FGS keep the silent collapsed notification intact so the socket stays alive.
            if (overrideText.isNullOrBlank()) {
                val keepFg = cfg.resolvedDeviceRole() == DeviceRole.PRIMARY &&
                    DoorRepository.usesDirectCloud(cfg) &&
                    cfg.pulsarInstantEnabled
                if (!keepFg) nm.cancel(FG_ID)
                return
            }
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
                .setContentText(overrideText.ifBlank { buildIdleBannerText(cfg) })
                .setContentIntent(openAppIntent)
                .setOngoing(false)
                .setAutoCancel(true)
                .setSilent(true)
                .setOnlyAlertOnce(true)
                .setTimeoutAfter(HapticSignaturePolicy.SERVICE_BANNER_AUTO_HIDE_MS)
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
        // Only deduplicate doorbell_ring via shared registry (DoorbellCallCoordinator also deduplicates by eventId);
        // always allow rich LAN SSE non-ring events (carrying personName + snapshotUrl) to render/enrich!
        if (kind.equals("doorbell_ring", ignoreCase = true) || kind.equals("doorbell", ignoreCase = true)) {
            val sseEvtId = evt.optString("id", "").trim()
            if (sseEvtId.isNotEmpty() && !FcmWakeDedupRegistry.recordIfFresh(sseEvtId)) {
                return
            }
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
        // camera sessions (non-silent) off the Main Thread with a tight bounded handoff so we NEVER ANR!
        val appCtx = applicationContext
        Thread({
            runCatching { HeadlessBurstCoordinator.preemptForForegroundSync(600L) }
            runCatching { OnDeviceVisionEngine.onStreamStopped() }
            runCatching { TuyaWebRtcMqttManager.stopAll(silent = false) }
            runCatching {
                val cfg = AppPrefs.load(appCtx)
                if (!DoorRepository.usesDirectCloud(cfg) && cfg.serverUrl.isNotBlank()) {
                    DoorApiClient.stopWebRtcSessionSync(cfg, clientId = "", forceDisconnect = true)
                }
            }
        }, "SmartDoorCam-TaskRemovedCleanup").apply {
            start()
            try { join(250) } catch (_: InterruptedException) {}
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
        fgHideGeneration.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(fgHideToken)
        running.set(false)
        isActive = false
        isLanSseActive = false
        runCatching { NetworkStateMonitor.removeReconnectListener(reconnectListener) }
        if (lastSentPulsarOnlineState) {
            lastSentPulsarOnlineState = false
            runCatching {
                val cfgStop = AppPrefs.loadFastUiOnly(applicationContext)
                FcmFamilyKeyManager.sendPrimaryPulsarHeartbeatAsync(applicationContext, cfgStop, pulsarConnected = false, force = true)
            }
        }
        runCatching { TuyaPulsarClient.stop("توقفت خدمة المراقبة الخلفية") }
        cancelWakeAlarm(applicationContext)
        releaseShortPollWakeLock()
        releasePulsarEventWakeLock(force = true)
        signalImmediatePoll()
        // Offload blocking headless teardown & socket disconnect off Main Thread to eliminate ANR stalls!
        val sseToClose = activeSseConn.getAndSet(null)
        Thread({
            runCatching { HeadlessBurstCoordinator.preemptForForegroundSync(800L) }
            runCatching { sseToClose?.disconnect() }
        }, "SmartDoorCam-StopWorkerCleanup").start()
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
