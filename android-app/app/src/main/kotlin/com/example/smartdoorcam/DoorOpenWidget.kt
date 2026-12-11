package com.example.smartdoorcam

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.RemoteViews

/**
 * Hardened Home Screen Widget:
 * - Exported ONLY for launcher `APPWIDGET_UPDATE` broadcasts (never listens for door-open actions).
 * - Tap launches strictly non-exported translucent `DoorWidgetHoldActivity` directly via `PendingIntent.getActivity`
 *   (100% exempt from Android 14+ BAL restrictions, zero camera/WebView wakeup) so the user confirms with a
 *   2-second continuous hold-to-fill sweep on both Wi-Fi and 4G/5G without accidental pocket/launcher taps.
 */
class DoorOpenWidget : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            appWidgetManager.updateAppWidget(id, buildWidgetViews(context, id))
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)
        appWidgetManager.updateAppWidget(appWidgetId, buildWidgetViews(context, appWidgetId))
    }

    companion object {
        fun buildWidgetViews(context: Context, widgetId: Int): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_door_open)
            val intent = Intent(context, DoorWidgetHoldActivity::class.java).apply {
                action = IntentSecurityPolicy.ACTION_WIDGET_HOLD_OPEN_DOOR
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            }
            val pending = PendingIntent.getActivity(
                context,
                3000 + widgetId,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_root, pending)
            return views
        }

        /** Rebinds all pinned Home Screen widgets cleanly (after app install/upgrade, boot, or cold launch). */
        fun updateAllWidgets(context: Context) {
            runCatching {
                val appCtx = context.applicationContext
                val mgr = AppWidgetManager.getInstance(appCtx) ?: return
                val ids = mgr.getAppWidgetIds(ComponentName(appCtx, DoorOpenWidget::class.java))
                for (id in ids) {
                    mgr.updateAppWidget(id, buildWidgetViews(appCtx, id))
                }
            }
        }
    }
}
