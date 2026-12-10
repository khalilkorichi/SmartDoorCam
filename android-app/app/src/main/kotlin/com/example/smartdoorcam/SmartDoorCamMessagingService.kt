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
                tokenOverride = token,
                syncFamilyKeyIfPrimary = (cfg.resolvedDeviceRole() == DeviceRole.PRIMARY)
            )
            if (!ok) {
                runCatching { Thread.sleep(1_500L) }
                FcmFamilyKeyManager.syncRegistrationBlocking(
                    context = appCtx,
                    cfg = cfg,
                    tokenOverride = token,
                    syncFamilyKeyIfPrimary = (cfg.resolvedDeviceRole() == DeviceRole.PRIMARY)
                )
            }
        }
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        // Strictly ignore any cleartext notification payload — Zero-Knowledge Data-Only E2EE ONLY!
        val wire = remoteMessage.data["sdcm"] ?: return
        val appCtx = applicationContext
        val wakeLock = acquireBoundedWakeLock(appCtx)
        var wakeLockTransferred = false
        try {
            wakeLockTransferred = handleEncryptedWakeSync(appCtx, wire, handoffWakeLock = wakeLock)
        } finally {
            if (!wakeLockTransferred) {
                runCatching {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                }
            }
        }
    }

    companion object {
        private const val TAG = "SmartDoorFcmSvc"
        private const val WAKE_LOCK_TIMEOUT_MS = 12_000L
        private const val BURST_WAKE_LOCK_TIMEOUT_MS = 28_000L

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
         * Returns `true` ONLY when [handoffWakeLock] ownership was transferred to an async burst worker
         * (so caller skips releasing it in `finally`); returns `false` in all other cases.
         */
        internal fun handleEncryptedWakeSync(
            appCtx: Context,
            wirePayload: String,
            handoffWakeLock: PowerManager.WakeLock? = null
        ): Boolean {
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

            when (payload.eventKind) {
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
                    return false
                }

                FcmWakeEventKind.MOTION -> {
                    // Whenever LAN SSE is actively connected on Wi-Fi (any role), let rich SSE deliver
                    // the photo + person name instead of racing a generic text-only wake!
                    if (AlertMonitorService.isLanSseActive) {
                        return false
                    }
                    // Skip background push/burst when the user is already watching the live camera in foreground!
                    if (HeadlessBurstCoordinator.isForegroundLiveActive()) {
                        return false
                    }
                    // If PRIMARY phone's FGS was killed by OEM Doze, revive it immediately so Pulsar resumes!
                    if (role == DeviceRole.PRIMARY && !AlertMonitorService.isActive) {
                        runCatching { AlertMonitorService.ensureRunning(appCtx, wakeImmediate = true) }
                    }
                    return handleMotionWakeWithSnapshotOrSaveSync(
                        appCtx = appCtx,
                        cfg = cfg,
                        role = role,
                        eventTimestampMs = payload.timestampMs,
                        handoffWakeLock = handoffWakeLock
                    )
                }

                FcmWakeEventKind.DOOR -> {
                    if (AlertMonitorService.isLanSseActive) {
                        return false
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
                    return false
                }

                FcmWakeEventKind.ALERT -> {
                    if (AlertMonitorService.isLanSseActive) {
                        return false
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
                    return false
                }
            }
        }

        private fun persistFallbackMotionEventAndNotify(
            appCtx: Context,
            cfg: ServerConfig,
            epochSec: Long,
            isNightWatch: Boolean,
            snapUrl: String? = null,
            inlineJpeg: ByteArray? = null
        ) {
            val kind = if (isNightWatch) "suspicious_night" else "motion"
            val sev = if (isNightWatch) "critical" else "info"
            val title = if (isNightWatch) "تنبيه ليلي: حركة أمام الباب" else "حركة أمام الباب"
            val details = if (isNightWatch) "حركة خلال المراقبة الليلية" else "حركة قرب الباب"
            val pushRes = LocalMediaStore.pushEventDetailed(
                appCtx, kind, sev, title, details, snapshotUrl = snapUrl
            )
            // Respect People & Vehicles Only filter on daytime text-only generic motion (always notify Night Watch or photo!)
            val suppressGenericDaytimePush = !isNightWatch && inlineJpeg == null && cfg.backgroundHeadlessPeopleVehiclesOnly
            if (!pushRes.suppressed && !suppressGenericDaytimePush) {
                SmartNotificationCenter.dispatchSync(
                    ctx = appCtx,
                    payload = NotificationEventPayload(
                        kind = kind,
                        severity = sev,
                        title = title,
                        details = details,
                        snapshotUrl = snapUrl,
                        inlineJpegBytes = inlineJpeg,
                        epochSec = epochSec
                    ),
                    cfgOverride = cfg
                )
            }
        }

        /**
         * Rich Zero-Knowledge MOTION wake handler (works even when the app is completely closed!):
         * 1. Deduplicates against recent local Pulsar/burst visits (±55s) so Mode B Cron never duplicates Mode A.
         * 2. Attempts fast-timeout exact-moment hardware snapshot (`fastDoorbellTimeout = true`, 0 WebRTC sessions,
         *    safe for BOTH PRIMARY and FAMILY_MEMBER!) + local On-Device Face AI -> saves photo & person name.
         * 3. If hardware snapshot API isn't subscribed yet and this is PRIMARY with Headless AI enabled,
         *    hands off a bounded 28s WakeLock to a burst worker (zero Doze gap!) and persists fallback if skipped.
         * 4. Otherwise persists the doorway event cleanly (respecting Night Watch severity & People-Only filter).
         * Returns `true` ONLY if [handoffWakeLock] ownership was handed off to the async burst thread.
         */
        private fun handleMotionWakeWithSnapshotOrSaveSync(
            appCtx: Context,
            cfg: ServerConfig,
            role: DeviceRole,
            eventTimestampMs: Long,
            handoffWakeLock: PowerManager.WakeLock?
        ): Boolean {
            val epochSec = (eventTimestampMs / 1_000L).takeIf { it > 0L } ?: (System.currentTimeMillis() / 1_000L)
            // Dedup against a local Pulsar/burst visit already captured for the exact same camera trigger!
            if (LocalMediaStore.hasRecentVisitEventWithin(appCtx, epochSec, windowSec = 55L)) {
                return false
            }

            if (DoorRepository.usesDirectCloud(cfg)) {
                val creds = runCatching { SecureCredentialsStore.load(appCtx) }.getOrNull()
                if (creds != null && creds.isConfigured()) {
                    TuyaAlarmSnapshotClient.init(appCtx)
                    val snap = runCatching {
                        TuyaAlarmSnapshotClient.fetchAlarmSnapshotSync(
                            creds = creds,
                            alarmPayload = null,
                            expectedEventTsMs = eventTimestampMs,
                            preferDoorbellOnly = false,
                            allowShadowLookup = true,
                            allowCloudCaptureFallback = false,
                            fastDoorbellTimeout = true
                        )
                    }.getOrNull()
                    if (snap != null) {
                        val analysis = if (cfg.onDeviceAiEnabled) {
                            runCatching { OnDeviceVisionEngine.analyzeInstantAlarmSnapshot(appCtx, snap.jpegBytes) }.getOrNull()
                        } else null
                        if (analysis?.blankFrame != true) {
                            val knownName = analysis?.knownName?.takeIf { it.isNotBlank() }
                            if (knownName != null) {
                                val knownRole = analysis.knownRole?.takeIf { it.isNotBlank() } ?: "عائلة"
                                val (_, snapUrl) = LocalMediaStore.saveSnapshotBytes(appCtx, snap.jpegBytes, "face")
                                analysis.knownFaceId?.let { fid ->
                                    LocalMediaStore.tagMediaWithPerson(appCtx, snapUrl, fid, knownName, knownRole)
                                }
                                val title = "تم التعرف على: $knownName ($knownRole)"
                                val details = if (analysis.knownScorePct > 0) "تطابق ${analysis.knownScorePct}%" else "رصد أمام الباب"
                                val pushRes = LocalMediaStore.pushEventDetailed(
                                    appCtx, "face_known", "info", title, details,
                                    snapshotUrl = snapUrl,
                                    faceId = analysis.knownFaceId,
                                    personName = knownName,
                                    personRole = knownRole
                                )
                                if (!pushRes.suppressed) {
                                    SmartNotificationCenter.dispatchSync(
                                        ctx = appCtx,
                                        payload = NotificationEventPayload(
                                            kind = "face_known",
                                            severity = "info",
                                            title = title,
                                            details = details,
                                            personName = knownName,
                                            personRole = knownRole,
                                            matchConfidencePct = analysis.knownScorePct.takeIf { it > 0 },
                                            snapshotUrl = snapUrl,
                                            inlineJpegBytes = snap.jpegBytes,
                                            epochSec = epochSec
                                        ),
                                        cfgOverride = cfg
                                    )
                                }
                                return false
                            }
                            if (analysis?.unknownFaceDetected == true) {
                                val isNight = analysis.isNightWatchActive
                                val kind = if (isNight) "suspicious_night" else "face_unknown"
                                val sev = if (isNight) "critical" else "warning"
                                val title = if (isNight) "تنبيه ليلي: شخص مجهول أمام الباب" else "شخص مجهول أمام الباب"
                                val details = if (isNight) "وجه غير مسجل خلال المراقبة الليلية" else "وجه غير مسجل أمام الباب"
                                val (_, snapUrl) = LocalMediaStore.saveSnapshotBytes(appCtx, snap.jpegBytes, if (isNight) "night" else "unknown")
                                val pushRes = LocalMediaStore.pushEventDetailed(appCtx, kind, sev, title, details, snapshotUrl = snapUrl)
                                if (!pushRes.suppressed) {
                                    SmartNotificationCenter.dispatchSync(
                                        ctx = appCtx,
                                        payload = NotificationEventPayload(
                                            kind = kind,
                                            severity = sev,
                                            title = title,
                                            details = details,
                                            snapshotUrl = snapUrl,
                                            inlineJpegBytes = snap.jpegBytes,
                                            epochSec = epochSec
                                        ),
                                        cfgOverride = cfg
                                    )
                                }
                                return false
                            }
                            // Hardware snapshot saved without frontal face -> honor Night Watch severity & include crisp photo!
                            val isNight = analysis?.isNightWatchActive ?: HeadlessBurstCoordinator.isNightWatchActiveNow(appCtx)
                            val (_, snapUrl) = LocalMediaStore.saveSnapshotBytes(appCtx, snap.jpegBytes, if (isNight) "night" else "motion")
                            persistFallbackMotionEventAndNotify(
                                appCtx = appCtx,
                                cfg = cfg,
                                epochSec = epochSec,
                                isNightWatch = isNight,
                                snapUrl = snapUrl,
                                inlineJpeg = snap.jpegBytes
                            )
                            return false
                        }
                    }

                    // Fallback on PRIMARY phone when woken by 24/7 Cloudflare Cron and hardware snapshot API isn't available:
                    // extend/hand off WakeLock BEFORE spawning burst thread so Doze never suspends the burst!
                    if (role == DeviceRole.PRIMARY &&
                        cfg.backgroundHeadlessAiEnabled &&
                        cfg.onDeviceAiEnabled &&
                        !TuyaWebRtcMqttManager.hasActiveSession() &&
                        !HeadlessBurstCoordinator.isForegroundLiveActive() &&
                        !HeadlessBurstCoordinator.isBurstActive()
                    ) {
                        runCatching { handoffWakeLock?.acquire(BURST_WAKE_LOCK_TIMEOUT_MS) }
                        val started = runCatching {
                            Thread({
                                try {
                                    val outcome = HeadlessBurstCoordinator.runBurstSync(
                                        ctx = appCtx,
                                        cfg = cfg,
                                        creds = creds,
                                        trigger = BurstTriggerKind.MOTION
                                    )
                                    // If burst was skipped (e.g. battery/cooldown/cellular budget) rather than foreground-active,
                                    // ensure the doorway event is still logged so EventsPage never drops it!
                                    if (!outcome.executed &&
                                        outcome.skipReason != BurstSkipReason.FOREGROUND_ACTIVE &&
                                        !LocalMediaStore.hasRecentVisitEventWithin(appCtx, epochSec, windowSec = 55L)
                                    ) {
                                        persistFallbackMotionEventAndNotify(
                                            appCtx = appCtx,
                                            cfg = cfg,
                                            epochSec = epochSec,
                                            isNightWatch = HeadlessBurstCoordinator.isNightWatchActiveNow(appCtx)
                                        )
                                    }
                                } catch (_: Exception) {
                                } finally {
                                    runCatching {
                                        if (handoffWakeLock?.isHeld == true) handoffWakeLock.release()
                                    }
                                }
                            }, "FcmWakeMotionBurst").apply { isDaemon = true; start() }
                            true
                        }.getOrDefault(false)
                        if (started) {
                            return handoffWakeLock != null
                        }
                    }
                }
            }

            // Always persist so the doorway event is NEVER missing from EventsPage (respecting Night Watch & People-Only)
            persistFallbackMotionEventAndNotify(
                appCtx = appCtx,
                cfg = cfg,
                epochSec = epochSec,
                isNightWatch = HeadlessBurstCoordinator.isNightWatchActiveNow(appCtx)
            )
            return false
        }
    }
}
