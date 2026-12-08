package com.example.smartdoorcam

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

/**
 * Hardened Home Screen Widget:
 * - Exported ONLY for launcher `APPWIDGET_UPDATE` broadcasts (never listens for door-open actions).
 * - Click PendingIntent targets strictly non-exported `DoorActionReceiver`, which enforces lock-screen,
 *   cellular 4G/5G confirmation, and safe-hold policies via `DoorSecurityGate`.
 */
class DoorOpenWidget : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            val views = RemoteViews(context.packageName, R.layout.widget_door_open)
            val intent = Intent(context, DoorActionReceiver::class.java).apply {
                action = DoorActionReceiver.ACTION_WIDGET_OPEN
            }
            val pending = PendingIntent.getBroadcast(
                context,
                3000 + id,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_root, pending)
            appWidgetManager.updateAppWidget(id, views)
        }
    }
}
