package com.example.smartdoorcam

import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import androidx.core.app.NotificationCompat
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Centralized Physical Door Security Gate enforced across Widget, Quick Settings Tile,
 * Notification Actions, and In-App triggers:
 * - Blocks silent physical door unlocking whenever the phone screen is locked or App Lock requires door auth.
 * - Enforces user's `safeHoldToOpen` and `confirmOnCellular` (4G/5G) policies by routing to
 *   MainActivity's explicit confirmation dialog instead of silently unlocking.
 * - Deduplicates rapid double-taps across Widget / Tile / Notification / In-App triggers.
 */
object DoorSecurityGate {
    const val EXTRA_CONFIRM_DOOR_REASON = "com.example.smartdoorcam.EXTRA_CONFIRM_DOOR_REASON"
    const val REASON_LOCKED = "locked"
    const val REASON_CELLULAR = "cellular"
    const val REASON_SAFE_MODE = "safe_mode"
    const val REASON_APP_LOCK = "app_lock"

    private const val CONFIRM_NOTIF_ID = 4099
    private const val MIN_COMMAND_GAP_MS = 2_500L
    private val doorCommandInFlight = AtomicBoolean(false)

    @Volatile
    private var lastDoorTriggerMonoMs: Long = 0L

    fun tryAcquireDoorCommand(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastDoorTriggerMonoMs < MIN_COMMAND_GAP_MS) return false
        if (!doorCommandInFlight.compareAndSet(false, true)) return false
        lastDoorTriggerMonoMs = now
        return true
    }

    fun releaseDoorCommand() {
        doorCommandInFlight.set(false)
    }

    fun isDeviceLocked(context: Context): Boolean {
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return true
        return km.isDeviceLocked || km.isKeyguardLocked
    }

    /**
     * Pure policy evaluation (unit-testable on JVM).
     * Returns null ONLY when all physical security checks pass for immediate 1-tap open.
     */
    fun evaluateConfirmationReason(
        deviceLocked: Boolean,
        safeHoldToOpen: Boolean,
        confirmOnCellular: Boolean,
        isCellularNetwork: Boolean,
        appLockRequiresDoorAuth: Boolean = false,
        appCurrentlyLocked: Boolean = false
    ): String? {
        return when {
            deviceLocked -> REASON_LOCKED
            appLockRequiresDoorAuth || appCurrentlyLocked -> REASON_APP_LOCK
            safeHoldToOpen -> REASON_SAFE_MODE
            confirmOnCellular && isCellularNetwork -> REASON_CELLULAR
            else -> null
        }
    }

    fun confirmationReasonOrNull(context: Context, cfg: ServerConfig): String? {
        AppLockManager.init(context)
        val lockCfg = AppLockManager.settings.value
        return evaluateConfirmationReason(
            deviceLocked = isDeviceLocked(context),
            safeHoldToOpen = cfg.safeHoldToOpen,
            confirmOnCellular = cfg.confirmOnCellular,
            isCellularNetwork = NetworkStateMonitor.isCellular(context),
            appLockRequiresDoorAuth = lockCfg.enabled && lockCfg.requireAuthForDoorOpen,
            appCurrentlyLocked = lockCfg.enabled && AppLockManager.isLocked.value
        )
    }

    fun buildConfirmDoorIntent(context: Context, reason: String): Intent {
        return Intent(context, MainActivity::class.java).apply {
            action = IntentSecurityPolicy.ACTION_CONFIRM_DOOR_OPEN
            putExtra(EXTRA_CONFIRM_DOOR_REASON, reason)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
        }
    }

    /**
     * Android 14+ BAL-safe fallback: posts a 1-tap confirmation notification so background
     * widget/notification receivers can always prompt the user cleanly to confirm opening the door.
     */
    fun postBalSafeConfirmNotification(context: Context, reason: String, bodyText: String) {
        if (!SmartNotificationCenter.hasNotificationPermission(context)) return
        runCatching {
            SmartNotificationCenter.ensureChannels(context)
            val pi = PendingIntent.getActivity(
                context,
                CONFIRM_NOTIF_ID,
                buildConfirmDoorIntent(context, reason),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(context, NotificationChannelIds.CH_CRITICAL)
                .setSmallIcon(R.drawable.ic_notif_shield)
                .setContentTitle("تأكيد فتح باب المنزل")
                .setContentText(bodyText)
                .setStyle(NotificationCompat.BigTextStyle().bigText(bodyText))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setAutoCancel(true)
                .setTimeoutAfter(45_000L)
                .setContentIntent(pi)
                .addAction(0, "تأكيد داخل التطبيق", pi)
                .build()
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.notify(CONFIRM_NOTIF_ID, notif)
        }
    }
}

/**
 * Non-exported internal BroadcastReceiver (`android:exported="false"`) handling ONLY trusted
 * PendingIntents created by our own AppWidget and private Notifications.
 */
class DoorActionReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_NOTIFICATION_OPEN = "com.example.smartdoorcam.NOTIFICATION_OPEN_DOOR"
        const val ACTION_WIDGET_OPEN = "com.example.smartdoorcam.WIDGET_OPEN_DOOR"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val act = intent.action
        if (act != ACTION_NOTIFICATION_OPEN && act != ACTION_WIDGET_OPEN) return

        val appCtx = context.applicationContext
        // Legacy pinned widgets route directly into the 2-second hold-to-fill confirmation overlay!
        if (act == ACTION_WIDGET_OPEN) {
            runCatching {
                appCtx.startActivity(
                    Intent(appCtx, DoorWidgetHoldActivity::class.java).apply {
                        action = IntentSecurityPolicy.ACTION_WIDGET_HOLD_OPEN_DOOR
                        addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP
                        )
                    }
                )
            }
            return
        }
        // Read lightweight UI flags on Main Thread (ZERO Keystore Binder IPC in BroadcastReceiver!)
        val fastCfg = AppPrefs.loadFastUiOnly(appCtx)
        val confirmReason = DoorSecurityGate.confirmationReasonOrNull(appCtx, fastCfg)
        if (confirmReason != null) {
            val toastMsg = when (confirmReason) {
                DoorSecurityGate.REASON_LOCKED -> "افتح قفل الهاتف أولاً لتأكيد فتح الباب"
                DoorSecurityGate.REASON_APP_LOCK -> "يلزم التحقق بالبصمة أو رمز PIN لفتح الباب"
                DoorSecurityGate.REASON_CELLULAR -> "يلزم التأكيد لفتح الباب عبر 4G/5G"
                else -> "وضع الأمان مفعّل — أكّد فتح الباب داخل التطبيق"
            }
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(appCtx, toastMsg, Toast.LENGTH_SHORT).show()
            }
            // Post BAL-safe confirmation notification AND attempt activity start (for devices permitting it)
            DoorSecurityGate.postBalSafeConfirmNotification(appCtx, confirmReason, toastMsg)
            runCatching {
                appCtx.startActivity(DoorSecurityGate.buildConfirmDoorIntent(appCtx, confirmReason))
            }
            return
        }

        if (!DoorSecurityGate.tryAcquireDoorCommand()) {
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(appCtx, "جاري تنفيذ أمر فتح الباب بالفعل...", Toast.LENGTH_SHORT).show()
            }
            return
        }

        val pending = goAsync()
        thread(isDaemon = true, name = "DoorActionWorker") {
            try {
                val cfg = AppPrefs.load(appCtx)
                val (ok, msg) = DoorRepository.openDoorSync(appCtx, cfg)
                if (ok) {
                    SmartNotificationCenter.dispatch(
                        ctx = appCtx,
                        payload = NotificationEventPayload(
                            kind = "door_open",
                            severity = "info",
                            title = "تم فتح الباب",
                            details = msg
                        ),
                        cfgOverride = cfg
                    )
                }
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
                }
            } finally {
                DoorSecurityGate.releaseDoorCommand()
                pending.finish()
            }
        }
    }
}
