package com.example.smartdoorcam

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Callback hook connecting Cycle 3's non-exported `DoorbellCallActionReceiver` to Cycle 4's
 * full `DoorbellCallCoordinator` without circular startup coupling.
 */
interface DoorbellCallActionHandler {
    fun onDeclineFromNotification(ctx: Context, callId: String)
    fun onMuteFromNotification(ctx: Context, callId: String)
    fun onDismissedFromNotification(ctx: Context, callId: String)
}

object DoorbellCallActionBridge {
    @Volatile
    var handler: DoorbellCallActionHandler? = null
}

/**
 * Strictly non-exported (`android:exported="false"`) internal receiver handling CallStyle
 * notification Decline / Mute / Dismiss actions via explicit `PendingIntent.FLAG_IMMUTABLE`.
 * Note: "Answer" uses an explicit Activity `PendingIntent` targeting `MainActivity` directly to comply
 * with Android 12+ notification trampoline restrictions.
 */
class DoorbellCallActionReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_DECLINE = "com.example.smartdoorcam.ACTION_DECLINE_DOORBELL_CALL"
        const val ACTION_MUTE = "com.example.smartdoorcam.ACTION_MUTE_DOORBELL_CALL"
        const val ACTION_DISMISS = "com.example.smartdoorcam.ACTION_DISMISS_DOORBELL_CALL"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        if (IntentSecurityPolicy.hasForbiddenUriGrantFlags(intent.flags)) return
        val action = intent.action ?: return
        val rawCallId = runCatching {
            intent.getStringExtra(NotificationChannelIds.EXTRA_DOORBELL_CALL_ID)?.trim().orEmpty()
        }.getOrDefault("")
        val validCallId = if (IntentSecurityPolicy.isValidCallId(rawCallId)) rawCallId else ""
        val appCtx = context.applicationContext

        when (action) {
            ACTION_DECLINE -> {
                SmartNotificationCenter.cancelIncomingDoorbellCallNotification(appCtx)
                DoorbellCallActionBridge.handler?.onDeclineFromNotification(appCtx, validCallId)
            }
            ACTION_MUTE -> {
                val activeHandler = DoorbellCallActionBridge.handler
                if (activeHandler != null) {
                    activeHandler.onMuteFromNotification(appCtx, validCallId)
                } else {
                    // Process was recreated while notification was ringing: cancel immediately so FLAG_INSISTENT audio stops!
                    SmartNotificationCenter.cancelIncomingDoorbellCallNotification(appCtx)
                }
            }
            ACTION_DISMISS -> {
                SmartNotificationCenter.cancelIncomingDoorbellCallNotification(appCtx)
                DoorbellCallActionBridge.handler?.onDismissedFromNotification(appCtx, validCallId)
            }
        }
    }
}
