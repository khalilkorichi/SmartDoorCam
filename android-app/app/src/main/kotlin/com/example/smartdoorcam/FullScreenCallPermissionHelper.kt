package com.example.smartdoorcam

import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

/**
 * Pure JVM-testable notification posting plan for `CH_DOORBELL_CALL` ensuring:
 * 1. Android 14–16 (`targetSdk = 36`) `Notification.CallStyle` requirement (`fullScreenIntent != null`
 *    when posted via `nm.notify()`) is ALWAYS satisfied when `allowFullScreen == true` — if OS permission
 *    is denied, AOSP automatically sets `FLAG_FSI_REQUESTED_BUT_DENIED` and renders the floating CallStyle banner.
 * 2. When `allowFullScreen == false`, uses a non-`CallStyle` high-priority heads-up notification so no
 *    full-screen launch can occur and no `IllegalArgumentException` is thrown.
 * 3. `FLAG_INSISTENT`, `onlyAlertOnce`, and `silent` are cleanly decoupled so photo updates at t=2s keep
 *    ringing without restarting audio, and Mute ALWAYS clears looping ringtone & vibration.
 * 4. Remaining OS `setTimeoutAfter` tracks true elapsed time rather than resetting the 35–45s timer on updates.
 */
data class DoorbellCallNotificationPlan(
    val expired: Boolean,
    val remainingTimeoutMs: Long,
    val useCallStyle: Boolean,
    val attachFullScreenIntent: Boolean,
    val onlyAlertOnce: Boolean,
    val silent: Boolean,
    val insistent: Boolean
)

object DoorbellCallNotificationPolicy {
    fun remainingTimeoutMillis(
        startedAtMs: Long,
        timeoutSeconds: Int,
        nowMs: Long
    ): Long {
        val totalMs = DoorbellCallEngine.timeoutMillis(timeoutSeconds)
        val elapsedMs = (nowMs - startedAtMs).coerceAtLeast(0L)
        val rem = totalMs - elapsedMs
        return if (rem <= 0L) 0L else rem.coerceIn(1_000L, totalMs)
    }

    fun computePlan(
        allowFullScreen: Boolean,
        muted: Boolean,
        silentUpdate: Boolean,
        startedAtMs: Long,
        timeoutSeconds: Int,
        nowMs: Long
    ): DoorbellCallNotificationPlan {
        val remMs = remainingTimeoutMillis(startedAtMs, timeoutSeconds, nowMs)
        if (remMs <= 0L) {
            return DoorbellCallNotificationPlan(
                expired = true,
                remainingTimeoutMs = 0L,
                useCallStyle = false,
                attachFullScreenIntent = false,
                onlyAlertOnce = true,
                silent = true,
                insistent = false
            )
        }
        // When allowFullScreen == true: ALWAYS attach fullScreenIntent on CallStyle so Android 14-16 NMS
        // validates CallStyle and gracefully degrades to floating CallStyle banner if OS FSI grant is denied.
        val useCallStyle = allowFullScreen
        val attachFsi = allowFullScreen

        // Alerting matrix:
        // - Muted: onlyAlertOnce = false + silent = true + insistent = false -> NMS enters buzzBeepBlink and stops audio!
        // - Photo/name in-place update while unmuted: onlyAlertOnce = true + silent = false + insistent = true
        // - Initial ring / unmute while unmuted: onlyAlertOnce = false + silent = false + insistent = true
        val onlyAlertOnce = if (muted) false else silentUpdate
        val silent = muted
        val insistent = !muted

        return DoorbellCallNotificationPlan(
            expired = false,
            remainingTimeoutMs = remMs,
            useCallStyle = useCallStyle,
            attachFullScreenIntent = attachFsi,
            onlyAlertOnce = onlyAlertOnce,
            silent = silent,
            insistent = insistent
        )
    }
}

/**
 * Pure JVM-testable Android 10–15+ policy for `USE_FULL_SCREEN_INTENT` permission gating
 * and graceful fallback to floating `CallStyle` notifications.
 */
object FullScreenCallPolicy {
    const val ANDROID_14_API = 34

    fun requiresSpecialRuntimeGrant(sdkInt: Int): Boolean = sdkInt >= ANDROID_14_API

    fun shouldAttachFullScreenIntent(
        sdkInt: Int,
        userEnabledFullScreen: Boolean,
        osCanUseFullScreenIntent: Boolean
    ): Boolean {
        if (!userEnabledFullScreen) return false
        return if (requiresSpecialRuntimeGrant(sdkInt)) osCanUseFullScreenIntent else true
    }

    fun shouldShowOneTimePermissionPrompt(
        sdkInt: Int,
        userEnabledFullScreen: Boolean,
        osCanUseFullScreenIntent: Boolean,
        alreadyPromptedOnce: Boolean
    ): Boolean {
        if (!userEnabledFullScreen || alreadyPromptedOnce) return false
        return requiresSpecialRuntimeGrant(sdkInt) && !osCanUseFullScreenIntent
    }

    fun statusArabicLabel(sdkInt: Int, osCanUseFullScreenIntent: Boolean): String {
        if (!requiresSpecialRuntimeGrant(sdkInt)) {
            return "مفعّل تلقائياً على هذا الإصدار من أندرويد"
        }
        return if (osCanUseFullScreenIntent) {
            "مسموح — تظهر شاشة المكالمة الكاملة فوق القفل"
        } else {
            "يحتاج إذن الظهور بملء الشاشة (يعمل الإشعار العائم تلقائياً كبديل)"
        }
    }
}

/**
 * Stateless Android 14/15+ `USE_FULL_SCREEN_INTENT` live permission manager:
 * - NEVER uses `ContextCompat.checkSelfPermission(USE_FULL_SCREEN_INTENT)` (which falsely returns
 *   GRANTED on Android 14+ even when the user revoked the special access in Settings).
 * - NEVER caches the grant status in memory — always queries `NotificationManager.canUseFullScreenIntent()` live.
 */
object FullScreenCallPermissionHelper {
    private const val PREF_NAME = "sdc_fsi_prompt_prefs"
    private const val KEY_PROMPTED_ONCE = "fsi_prompted_once_v1"

    /** Always performs a live OS query without caching (`android-permissions-security`). */
    fun canUseFullScreenIntentLive(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return true
        return runCatching {
            val nm = ctx.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.canUseFullScreenIntent() ?: false
        }.getOrDefault(false)
    }

    fun hasPromptedOnce(ctx: Context): Boolean =
        ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_PROMPTED_ONCE, false)

    fun markPromptedOnce(ctx: Context) {
        ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PROMPTED_ONCE, true)
            .apply()
    }

    fun shouldShowOneTimePrompt(ctx: Context, userEnabledFullScreen: Boolean): Boolean =
        FullScreenCallPolicy.shouldShowOneTimePermissionPrompt(
            sdkInt = Build.VERSION.SDK_INT,
            userEnabledFullScreen = userEnabledFullScreen,
            osCanUseFullScreenIntent = canUseFullScreenIntentLive(ctx),
            alreadyPromptedOnce = hasPromptedOnce(ctx)
        )

    /**
     * Opens the official Android 14+ `Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT` screen
     * for this app package, with safe fallbacks on OEM ROMs lacking the screen.
     */
    fun openManageFullScreenIntentSettings(ctx: Context): Boolean {
        val pkgUri = Uri.fromParts("package", ctx.packageName, null)
        val needsNewTask = ctx !is Activity
        val intents = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                add(
                    Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, pkgUri).apply {
                        if (needsNewTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
            }
            add(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                    if (needsNewTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
            add(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri).apply {
                    if (needsNewTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        }
        for (intent in intents) {
            val launched = runCatching {
                ctx.startActivity(intent)
                true
            }.getOrDefault(false)
            if (launched) return true
        }
        return false
    }
}

/**
 * Reusable Frame-0 RTL `SmartActionDialog` guiding the user once to grant Android 14/15+
 * Full-Screen Intent access, with live `ON_RESUME` re-checking, `.rtlButtonShimmer(busy)` double-tap
 * protection, and a Skip option that falls back smoothly to floating `CallStyle` banners.
 */
@Composable
fun FullScreenCallPermissionDialog(
    onDismiss: () -> Unit,
    onPermissionResult: (granted: Boolean) -> Unit
) {
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val latestOnResult by rememberUpdatedState(onPermissionResult)
    val latestOnDismiss by rememberUpdatedState(onDismiss)
    var confirmBusy by remember { mutableStateOf(false) }

    DisposableEffect(lifecycleOwner, ctx) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                confirmBusy = false
                val granted = FullScreenCallPermissionHelper.canUseFullScreenIntentLive(ctx)
                if (granted) {
                    latestOnResult(true)
                    latestOnDismiss()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    SmartActionDialog(
        title = "إذن شاشة مكالمة الجرس فوق القفل",
        icon = AppIcons.Bell,
        bodyText = "على أندرويد 14 وما أحدث، يتيح هذا الإذن فتح شاشة رنين جرس الباب بملء الشاشة تلقائياً عند قفل الهاتف مع صورة الزائر الحية. يمكنك تخطيه وسيستمر ظهور إشعار المكالمة العائم كبديل تلقائي.",
        confirmLabel = "فتح إعدادات الإذن",
        dismissLabel = "تخطي الآن",
        confirmBusy = confirmBusy,
        onDismiss = {
            FullScreenCallPermissionHelper.markPromptedOnce(ctx)
            onPermissionResult(FullScreenCallPermissionHelper.canUseFullScreenIntentLive(ctx))
            onDismiss()
        },
        onConfirm = {
            if (!confirmBusy) {
                confirmBusy = true
                FullScreenCallPermissionHelper.markPromptedOnce(ctx)
                if (!FullScreenCallPermissionHelper.openManageFullScreenIntentSettings(ctx)) {
                    confirmBusy = false
                }
            }
        }
    )
}
