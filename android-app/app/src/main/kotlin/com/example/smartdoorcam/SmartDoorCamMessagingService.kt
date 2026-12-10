package com.example.smartdoorcam

import android.content.Context
import android.os.PowerManager
import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * Zero-Knowledge E2EE Firebase Cloud Messaging wake receiver.
 *
 * Security & Privacy guarantees:
 * - Declared `android:exported="false"` in AndroidManifest.xml (internal Firebase binding only).
 * - Ignores any raw `remoteMessage.notification` payload; processes ONLY encrypted `data["sdcm"]` (`SDCM1:`).
 * - Decrypts with the Android Keystore-wrapped 256-bit Family Secret, enforces PII rejection & 90s anti-replay,
 *   and deduplicates across FCM + Tuya Pulsar + Cloud Poll + LAN SSE.
 * - Executes synchronously on Firebase's background `EnhancedIntentService` worker thread (never blocks Main
 *   Thread and never gets prematurely cancelled by `Service.onDestroy()`).
 * - Never prints FCM tokens, family secret bytes, or raw wire payloads to `Log.*`.
 */
class SmartDoorCamMessagingService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        // Firebase runs onNewToken on a background worker thread (EnhancedIntentService);
        // run synchronously here so stopSelfResult()/onDestroy() NEVER aborts Keystore save or server registration!
        val appCtx = applicationContext
        runCatching {
            FcmFamilyKeyManager.persistNewTokenSync(appCtx, token)
            val cfg = AppPrefs.load(appCtx)
            if (!cfg.fcmEnabled) return
            val relayTok = SecureCredentialsStore.loadFcmRelayToken(appCtx)
            val (targetUrl, authTok) = DoorApiClient.resolveRelayTarget(cfg, relayTok)
            if (targetUrl.isBlank() || ServerConfig.isLoopbackUrl(targetUrl) || authTok.isBlank()) return
            val (ok, _) = FcmFamilyKeyManager.syncRegistrationBlocking(
                context = appCtx,
                cfg = cfg,
                tokenOverride = token
            )
            if (!ok) {
                runCatching { Thread.sleep(1_500L) }
                FcmFamilyKeyManager.syncRegistrationBlocking(
                    context = appCtx,
                    cfg = cfg,
                    tokenOverride = token
                )
            }
        }
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        // Strictly ignore any cleartext notification payload — Zero-Knowledge Data-Only E2EE ONLY!
        val wire = remoteMessage.data["sdcm"] ?: return
        val appCtx = applicationContext
        val wakeLock = acquireBoundedWakeLock(appCtx)
        try {
            handleEncryptedWakeSync(appCtx, wire)
        } finally {
            runCatching {
                if (wakeLock?.isHeld == true) wakeLock.release()
            }
        }
    }

    companion object {
        private const val TAG = "SmartDoorFcmSvc"
        private const val WAKE_LOCK_TIMEOUT_MS = 12_000L

        private fun acquireBoundedWakeLock(appCtx: Context): PowerManager.WakeLock? = runCatching {
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return@runCatching null
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SmartDoorCam:FcmE2eeWake").apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        }.getOrNull()

        /**
         * Shared wake handler invoked both by live Firebase [onMessageReceived] and by local E2EE self-tests.
         * Always runs synchronously on a background worker thread while WakeLock is held.
         */
        internal fun handleEncryptedWakeSync(appCtx: Context, wirePayload: String): Boolean {
            val cfg = runCatching { AppPrefs.load(appCtx) }.getOrNull() ?: return false
            if (!cfg.alertsEnabled || !cfg.fcmEnabled) return false

            val role = cfg.resolvedDeviceRole()
            val caps = MultiDeviceRolePolicy.capabilitiesFor(role, cfg.operationMode, cfg.fcmEnabled)
            if (!caps.allowFcmWake) return false

            val secretKey = SecureCredentialsStore.loadFcmE2eeSecret(appCtx)
            if (secretKey == null) {
                Log.w(TAG, "Ignored encrypted wake: family key not configured")
                return false
            }

            val nowMs = System.currentTimeMillis()
            val validated = try {
                FcmPrivacyEngine.decryptAndValidateWake(
                    wirePayload = wirePayload,
                    secretKey32 = secretKey,
                    nowMs = nowMs,
                    enforceFreshness = true
                )
            } finally {
                secretKey.fill(0)
            }

            val payload = when (validated) {
                is FcmWakeValidationResult.Accepted -> validated.payload
                is FcmWakeValidationResult.Rejected -> {
                    Log.w(TAG, "Rejected encrypted wake: reason=${validated.reason}")
                    return false
                }
            }

            // Record dedup ONLY after verifying fresh config & capabilities so disabled FCM never poisons dedup!
            if (!FcmWakeDedupRegistry.recordIfFresh(payload.eventId, nowMs)) {
                return false
            }

            SmartNotificationCenter.ensureChannels(appCtx)

            return when (payload.eventKind) {
                FcmWakeEventKind.RING -> {
                    if (payload.source == "test") {
                        // BAL-safe remote test wake: posts CallStyle full-screen notification synchronously
                        // without direct background startActivity()!
                        DoorbellCallCoordinator.startSimulatedCall(appCtx, cfg, fromBackgroundService = true)
                    } else {
                        val creds = if (caps.allowDoorbellBackgroundBurst && DoorRepository.usesDirectCloud(cfg)) {
                            runCatching { SecureCredentialsStore.load(appCtx) }.getOrNull()
                        } else {
                            null
                        }
                        DoorbellCallCoordinator.startRealDoorbellCall(
                            ctx = appCtx,
                            cfg = cfg,
                            creds = creds,
                            source = DoorbellTriggerSource.FCM_WAKE,
                            eventId = payload.eventId,
                            eventTimestampMs = payload.timestampMs,
                            initialSnapshotUrl = null,
                            alarmPayload = null
                        )
                    }
                }

                FcmWakeEventKind.MOTION -> {
                    // Whenever LAN SSE is actively connected on Wi-Fi (any role), let rich SSE deliver
                    // the photo + person name instead of racing a generic text-only wake!
                    if (AlertMonitorService.isLanSseActive) {
                        return true
                    }
                    SmartNotificationCenter.dispatchSync(
                        ctx = appCtx,
                        payload = NotificationEventPayload(
                            kind = "motion",
                            severity = "info",
                            title = "حركة أمام الباب",
                            details = "تم رصد حركة قرب الباب",
                            epochSec = payload.timestampMs / 1000L
                        ),
                        cfgOverride = cfg
                    )
                    true
                }

                FcmWakeEventKind.DOOR -> {
                    if (AlertMonitorService.isLanSseActive) {
                        return true
                    }
                    SmartNotificationCenter.dispatchSync(
                        ctx = appCtx,
                        payload = NotificationEventPayload(
                            kind = "door_open",
                            severity = "info",
                            title = "نشاط عند الباب",
                            details = "تم تسجيل فتح أو غلق الباب",
                            epochSec = payload.timestampMs / 1000L
                        ),
                        cfgOverride = cfg
                    )
                    true
                }

                FcmWakeEventKind.ALERT -> {
                    if (AlertMonitorService.isLanSseActive) {
                        return true
                    }
                    SmartNotificationCenter.dispatchSync(
                        ctx = appCtx,
                        payload = NotificationEventPayload(
                            kind = "suspicious_night",
                            severity = "critical",
                            title = "تنبيه أمني عاجل",
                            details = "تم رصد نشاط مهم أمام الباب",
                            epochSec = payload.timestampMs / 1000L
                        ),
                        cfgOverride = cfg
                    )
                    true
                }
            }
        }
    }
}
