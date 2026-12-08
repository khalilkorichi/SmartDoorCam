package com.example.smartdoorcam

import android.app.PendingIntent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import kotlin.concurrent.thread

/**
 * Hardened Quick Settings Tile:
 * - NEVER unlocks the physical door while the screen is locked — always requires `unlockAndRun {}`.
 * - Respects `safeHoldToOpen` and `confirmOnCellular` (4G/5G) policies via `DoorSecurityGate`.
 */
class DoorOpenTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            label = "فتح الباب"
            state = Tile.STATE_INACTIVE
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        if (isLocked || DoorSecurityGate.isDeviceLocked(applicationContext)) {
            unlockAndRun { handleUnlockedTileClick() }
        } else {
            handleUnlockedTileClick()
        }
    }

    @Suppress("DEPRECATION")
    private fun handleUnlockedTileClick() {
        val appCtx = applicationContext
        val fastCfg = AppPrefs.loadFastUiOnly(appCtx)
        val confirmReason = DoorSecurityGate.confirmationReasonOrNull(appCtx, fastCfg)
        if (confirmReason != null) {
            val confirmIntent = DoorSecurityGate.buildConfirmDoorIntent(appCtx, confirmReason)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pi = PendingIntent.getActivity(
                    appCtx,
                    4010,
                    confirmIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pi)
            } else {
                startActivityAndCollapse(confirmIntent)
            }
            return
        }

        if (!DoorSecurityGate.tryAcquireDoorCommand()) {
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(appCtx, "جاري تنفيذ أمر فتح الباب بالفعل...", Toast.LENGTH_SHORT).show()
            }
            return
        }

        qsTile?.apply {
            state = Tile.STATE_ACTIVE
            label = "جاري الفتح..."
            updateTile()
        }
        thread(isDaemon = true, name = "DoorTileWorker") {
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
                    runCatching {
                        qsTile?.apply {
                            state = Tile.STATE_INACTIVE
                            label = "فتح الباب"
                            updateTile()
                        }
                    }
                }
            } finally {
                DoorSecurityGate.releaseDoorCommand()
            }
        }
    }
}
