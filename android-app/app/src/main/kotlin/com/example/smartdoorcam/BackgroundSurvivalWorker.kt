package com.example.smartdoorcam

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Lightweight periodic WorkManager Watchdog (every 15 min) ensuring `AlertMonitorService`
 * stays alive after OEM task killing, Doze wakeups, or Android 15 FGS 6-hour timeouts.
 * Never opens camera streams or touches WebRTC/MQTT sessions — strictly keeps alert monitoring healthy.
 */
class MonitorWatchdogWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val cfg = AppPrefs.loadFastUiOnly(ctx)
        if (!cfg.alertsEnabled) {
            cancel(ctx)
            AlertMonitorService.stopIfRunning(ctx)
            return Result.success()
        }

        if (cfg.resolvedDeviceRole() == DeviceRole.CAMERA_NODE) {
            if (!CameraNodeService.isHealthy()) {
                CameraNodeService.startMonitoring(ctx)
            } else {
                CameraNodeService.keepAlivePulse(ctx)
            }
            return Result.success()
        }

        // Keep Night Watch start/end notifications accurate even if FGS was temporarily paused
        runCatching { NightWatchTransitionTracker.checkAndNotify(ctx) }

        if (!AlertMonitorService.isActive) {
            AlertMonitorService.ensureRunning(ctx)
        }
        // Backfill missed doorway events ONLY on PRIMARY when Pulsar was NOT connected (every 3h max)
        // so healthy Pulsar incurs 0 blind hourly Tuya log calls!
        val role = cfg.resolvedDeviceRole()
        if (DoorRepository.usesDirectCloud(cfg) && role == DeviceRole.PRIMARY) {
            runCatching {
                TuyaQuotaTracker.init(ctx)
                val sp = ctx.getSharedPreferences(WATCHDOG_PREFS, android.content.Context.MODE_PRIVATE)
                val nowMs = System.currentTimeMillis()
                val lastMs = sp.getLong(KEY_LAST_WATCHDOG_BACKFILL_MS, 0L)
                val allowBackfill = TuyaQuotaEconomyPolicy.shouldRunAutoCloudBackfill(
                    offlineDurationMs = 0L,
                    pulsarConnected = TuyaPulsarClient.isConnected(),
                    nowMs = nowMs,
                    lastBackfillMs = lastMs,
                    tier = TuyaQuotaTracker.currentTier(nowMs)
                )
                if (allowBackfill && !TuyaCloudClient.isQuotaExhaustedNow()) {
                    val creds = SecureCredentialsStore.load(ctx)
                    if (creds.isConfigured()) {
                        sp.edit().putLong(KEY_LAST_WATCHDOG_BACKFILL_MS, nowMs).apply()
                        TuyaAlarmSnapshotClient.syncMissedCloudEventsSync(
                            ctx = ctx,
                            creds = creds,
                            cfg = cfg,
                            lookbackHours = 12,
                            force = false
                        )
                    }
                }
            }
        }
        return Result.success()
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "smartdoorcam_monitor_watchdog_v1"
        private const val WATCHDOG_PREFS = "sdc_watchdog_state"
        private const val KEY_LAST_WATCHDOG_BACKFILL_MS = "last_watchdog_backfill_ms"

        fun schedule(ctx: Context) {
            runCatching {
                val req = PeriodicWorkRequestBuilder<MonitorWatchdogWorker>(15L, TimeUnit.MINUTES)
                    .build()
                WorkManager.getInstance(ctx.applicationContext).enqueueUniquePeriodicWork(
                    UNIQUE_WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    req
                )
            }
        }

        fun cancel(ctx: Context) {
            runCatching {
                WorkManager.getInstance(ctx.applicationContext).cancelUniqueWork(UNIQUE_WORK_NAME)
            }
        }
    }
}

/**
 * Automatically restores `AlertMonitorService` and the periodic `MonitorWatchdogWorker`
 * after device reboot (`BOOT_COMPLETED`) or app update (`MY_PACKAGE_REPLACED`).
 * Never starts the live camera stream; strictly keeps background alert monitoring ready.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!IntentSecurityPolicy.isProtectedBootAction(intent.action)) return

        val appCtx = context.applicationContext
        val um = appCtx.getSystemService(Context.USER_SERVICE) as? UserManager
        if (um != null && !um.isUserUnlocked) return

        DoorOpenWidget.updateAllWidgets(appCtx)
        val cfg = runCatching { AppPrefs.loadFastUiOnly(appCtx) }.getOrNull() ?: return
        if (cfg.autoCheckUpdates) {
            UpdateCheckWorker.schedule(appCtx)
        } else {
            UpdateCheckWorker.cancel(appCtx)
        }
        if (!cfg.alertsEnabled) return

        SmartNotificationCenter.ensureChannels(appCtx)
        MonitorWatchdogWorker.schedule(appCtx)
        if (cfg.resolvedDeviceRole() == DeviceRole.CAMERA_NODE) {
            CameraNodeService.startMonitoring(appCtx)
        } else {
            AlertMonitorService.ensureRunning(appCtx)
        }
    }
}

/**
 * Lightweight 24-hour WorkManager worker checking public GitHub Releases (`khalilkorichi/SmartDoorCam`)
 * strictly when network is connected, notifying the user at most once per release tag.
 */
class UpdateCheckWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val cfg = AppPrefs.loadFastUiOnly(ctx)
        if (!cfg.autoCheckUpdates) {
            cancel(ctx)
            return Result.success()
        }
        val release = AppUpdateDownloader.checkForUpdates(ctx, silent = true)
        if (release != null) {
            SmartNotificationCenter.notifyAppUpdateAvailable(ctx, release)
        }
        return Result.success()
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "smartdoorcam_github_update_check_v1"

        fun schedule(ctx: Context) {
            runCatching {
                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
                val req = PeriodicWorkRequestBuilder<UpdateCheckWorker>(24L, TimeUnit.HOURS)
                    .setConstraints(constraints)
                    .build()
                WorkManager.getInstance(ctx.applicationContext).enqueueUniquePeriodicWork(
                    UNIQUE_WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    req
                )
            }
        }

        fun cancel(ctx: Context) {
            runCatching {
                WorkManager.getInstance(ctx.applicationContext).cancelUniqueWork(UNIQUE_WORK_NAME)
            }
        }
    }
}
