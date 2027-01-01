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
                        val creds = if (DoorRepository.usesDirectCloud(cfg)) {
                            runCatching { SecureCredentialsStore.load(appCtx) }.getOrNull()?.takeIf { it.isConfigured() }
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

                FcmWakeEventKind.MISSED_RING -> {
                    // Delayed/offline doorbell ring reported by PRIMARY or Worker cron -> NEVER ring live!
                    // Record cleanly as a Missed Doorbell Ring at its true original timestamp with visitor photo.
                    val creds = if (DoorRepository.usesDirectCloud(cfg)) {
                        runCatching { SecureCredentialsStore.load(appCtx) }.getOrNull()?.takeIf { it.isConfigured() }
                    } else {
                        null
                    }
                    DoorbellCallCoordinator.recordMissedDoorbellRingAsync(
                        ctx = appCtx,
                        cfg = cfg,
                        creds = creds,
                        eventTimestampMs = payload.timestampMs,
                        eventId = payload.eventId,
                        reason = MissedDoorbellReason.OFFLINE_OR_DELAYED
                    )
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
                        eventId = payload.eventId,
                        eventTimestampMs = payload.timestampMs,
                        handoffWakeLock = handoffWakeLock
                    )
                }

                FcmWakeEventKind.DOOR -> {
                    // If another family phone just opened the door while this phone is ringing, end the doorbell call immediately!
                    DoorbellCallCoordinator.dismissActiveCallOnDoorOpened(appCtx, openedRemotely = true)
                    if (AlertMonitorService.isLanSseActive) {
                        return false
                    }
                    val freshDoorJpeg = LocalMediaStore.latestFrameJpeg?.takeIf {
                        System.currentTimeMillis() - LocalMediaStore.latestFrameAtMs <= 90_000L
                    }
                    SmartNotificationCenter.dispatchSync(
                        ctx = appCtx,
                        payload = NotificationEventPayload(
                            kind = "door_open",
                            severity = "info",
                            title = "نشاط عند الباب",
                            details = "تم تسجيل فتح أو غلق الباب",
                            inlineJpegBytes = freshDoorJpeg,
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
                    val alertJpeg = resolveAlertWakePhotoSync(appCtx, cfg, role, payload.eventId, payload.timestampMs)
                    val alertSnapUrl = alertJpeg?.let { bytes ->
                        runCatching { LocalMediaStore.saveSnapshotBytes(appCtx, bytes, "night").second }.getOrNull()
                    }
                    SmartNotificationCenter.dispatchSync(
                        ctx = appCtx,
                        payload = NotificationEventPayload(
                            kind = "suspicious_night",
                            severity = "critical",
                            title = "تنبيه أمني عاجل",
                            details = "تم رصد نشاط مهم أمام الباب",
                            snapshotUrl = alertSnapUrl,
                            inlineJpegBytes = alertJpeg,
                            epochSec = payload.timestampMs / 1000L
                        ),
                        cfgOverride = cfg
                    )
                    return false
                }

                FcmWakeEventKind.SYNC_FACES -> {
                    // Silent Zero-Knowledge cloud face pull (no user-facing notification spam!)
                    if (cfg.cloudFaceSyncEnabled && role != DeviceRole.PRIMARY && role != DeviceRole.CAMERA_NODE) {
                        runCatching {
                            FaceSyncManager.pullFacesFromCloudBlocking(
                                ctx = appCtx,
                                cfg = cfg,
                                manual = false
                            )
                        }
                    }
                    return false
                }

                FcmWakeEventKind.CAM_STREAM -> {
                    // On-demand viewer wake directed to the Android Camera Node phone!
                    if (role == DeviceRole.CAMERA_NODE) {
                        CameraNodeService.acceptIncomingStream(appCtx, payload.eventId)
                    }
                    return false
                }

                FcmWakeEventKind.CAM_RESET -> {
                    // Remote session flush directed to the Android Camera Node phone!
                    if (role == DeviceRole.CAMERA_NODE) {
                        CameraNodeService.resetStuckSession(appCtx)
                    }
                    return false
                }

                FcmWakeEventKind.CAM_ALERT -> {
                    // Urgent audio/motion alert from the Android Camera Node -> alert all viewer/family phones!
                    if (role == DeviceRole.CAMERA_NODE) return false
                    var camJpeg = runCatching {
                        FcmFamilyKeyManager.fetchDecryptedRelayPhotoSync(
                            context = appCtx,
                            cfg = cfg,
                            eventId = payload.eventId,
                            allowLatestFallback = false
                        )
                    }.getOrNull()
                    if (camJpeg == null) {
                        // Brief single retry if FCM wake beat the photo upload completion
                        runCatching { Thread.sleep(1_200L) }
                        camJpeg = runCatching {
                            FcmFamilyKeyManager.fetchDecryptedRelayPhotoSync(
                                context = appCtx,
                                cfg = cfg,
                                eventId = payload.eventId,
                                allowLatestFallback = false
                            )
                        }.getOrNull()
                    }
                    val camSnapUrl = camJpeg?.let { bytes ->
                        runCatching { LocalMediaStore.saveSnapshotBytes(appCtx, bytes, "camnode").second }.getOrNull()
                    }
                    val camName = cfg.roomCameraName.ifBlank { "كاميرا الغرفة" }
                    val evIdLower = payload.eventId.lowercase(java.util.Locale.ROOT)
                    val (roomKind, severity, title, details) = when {
                        evIdLower.contains("urgent") -> arrayOf(
                            "room_urgent", "critical", "تنبيه فوري — $camName", "رصد صوت مرتفع وحركة مفاجئة"
                        )
                        evIdLower.contains("sound") -> arrayOf(
                            "room_sound", "critical", "صوت مرتفع — $camName", "رصد صوت مرتفع في الغرفة"
                        )
                        evIdLower.contains("intense") -> arrayOf(
                            "room_intense_motion", "critical", "حركة مفاجئة — $camName", "رصد حركة قوية في الغرفة"
                        )
                        else -> arrayOf(
                            "room_motion", "warning", "حركة في $camName", "رصد حركة داخل الغرفة"
                        )
                    }
                    runCatching {
                        LocalMediaStore.pushEvent(
                            ctx = appCtx,
                            kind = roomKind,
                            severity = severity,
                            title = title,
                            details = details,
                            snapshotUrl = camSnapUrl
                        )
                    }
                    SmartNotificationCenter.dispatchSync(
                        ctx = appCtx,
                        payload = NotificationEventPayload(
                            kind = roomKind,
                            severity = severity,
                            title = title,
                            details = details,
                            snapshotUrl = camSnapUrl,
                            inlineJpegBytes = camJpeg,
                            epochSec = payload.timestampMs / 1000L
                        ),
                        cfgOverride = cfg
                    )
                    return false
                }
            }
        }

        private fun resolveAlertWakePhotoSync(
            appCtx: Context,
            cfg: ServerConfig,
            role: DeviceRole,
            eventId: String,
            eventTimestampMs: Long
        ): ByteArray? {
            if (DoorRepository.usesDirectCloud(cfg)) {
                val creds = runCatching { SecureCredentialsStore.load(appCtx) }.getOrNull()?.takeIf { it.isConfigured() }
                if (creds != null) {
                    TuyaAlarmSnapshotClient.init(appCtx)
                    val direct = runCatching {
                        TuyaAlarmSnapshotClient.fetchAlarmSnapshotSync(
                            creds = creds,
                            alarmPayload = null,
                            expectedEventTsMs = eventTimestampMs,
                            preferDoorbellOnly = false,
                            allowShadowLookup = true,
                            allowCloudCaptureFallback = false,
                            fastDoorbellTimeout = true,
                            shadowMaxAgeMs = TuyaAlarmSnapshotProtocol.SHADOW_CRON_MAX_AGE_MS,
                            allowLogLookup = true
                        )?.jpegBytes
                    }.getOrNull()
                    if (direct != null) return direct
                }
            }
            if (cfg.fcmEnabled) {
                val relayed = runCatching {
                    FcmFamilyKeyManager.fetchDecryptedRelayPhotoSync(
                        context = appCtx,
                        cfg = cfg,
                        eventId = eventId,
                        allowLatestFallback = true
                    )
                }.getOrNull()
                if (relayed != null) return relayed
            }
            if (role == DeviceRole.HOME_SERVER_CLIENT || !DoorRepository.usesDirectCloud(cfg)) {
                fetchHomeServerMotionSnapshotSync(appCtx, cfg)?.let { return it }
            }
            return LocalMediaStore.latestFrameJpeg?.takeIf {
                System.currentTimeMillis() - LocalMediaStore.latestFrameAtMs <= 90_000L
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
            // ALWAYS deliver the background push notification when a genuine motion wake arrives
            // (never silently swallow real doorway alerts while the app is closed in background!)
            if (!pushRes.suppressed) {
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
         * 2. Photo Resolver Chain (0 WebRTC collisions on FAMILY_MEMBER!):
         *    - Tier A: Fast exact-moment hardware snapshot (`TuyaAlarmSnapshotClient`).
         *    - Tier B: Ephemeral 120s-TTL E2EE `SDCP1:` doorway photo uploaded by `PRIMARY` to the standalone relay
         *      (decrypted locally inside Android Keystore; retries once after 3.2s when Mode B `cf_` beat PRIMARY's burst).
         *    - Tier C: Home Server LAN snapshot (`/api/events` / `/api/live.jpg`) for `HOME_SERVER_CLIENT`.
         * 3. Whenever a real JPEG arrives -> runs local On-Device Face AI -> saves encrypted photo into `LocalMediaStore`
         *    -> renders full Photo Event Card + sends BigPicture photo notification!
         * 4. On `PRIMARY` when no photo arrived yet -> hands off bounded 28s WakeLock to a burst worker, saves photo,
         *    and uploads E2EE `SDCP1:` photo so `FAMILY_MEMBER` phones get it too!
         */
        private fun handleMotionWakeWithSnapshotOrSaveSync(
            appCtx: Context,
            cfg: ServerConfig,
            role: DeviceRole,
            eventId: String,
            eventTimestampMs: Long,
            handoffWakeLock: PowerManager.WakeLock?
        ): Boolean {
            val epochSec = (eventTimestampMs / 1_000L).takeIf { it > 0L } ?: (System.currentTimeMillis() / 1_000L)
            // Dedup against a local Pulsar/burst visit already captured for the exact same camera trigger!
            if (LocalMediaStore.hasRecentVisitEventWithin(appCtx, epochSec, windowSec = 55L)) {
                return false
            }

            val creds = if (DoorRepository.usesDirectCloud(cfg)) {
                runCatching { SecureCredentialsStore.load(appCtx) }.getOrNull()?.takeIf { it.isConfigured() }
            } else null

            TuyaQuotaTracker.init(appCtx)
            val quotaTier = TuyaQuotaTracker.currentTier()
            val hasRelay = cfg.fcmEnabled &&
                cfg.effectiveFcmRelayUrl().isNotBlank() &&
                !ServerConfig.isLoopbackUrl(cfg.effectiveFcmRelayUrl())
            val preferRelayFirst = TuyaQuotaEconomyPolicy.shouldPreferFreeRelayPhotoFirst(role, cfg.fcmEnabled, hasRelay, eventId)

            var resolvedJpeg: ByteArray? = null

            // Economy Priority on FAMILY_MEMBER: check FREE E2EE SDCP1 photo in Worker RAM FIRST (0 Tuya calls!)
            // so 2-3 family phones never duplicate Tuya movement-configs API calls for the same visit!
            if (preferRelayFirst && hasRelay) {
                resolvedJpeg = runCatching {
                    FcmFamilyKeyManager.fetchDecryptedRelayPhotoSync(
                        context = appCtx,
                        cfg = cfg,
                        eventId = eventId,
                        allowLatestFallback = false
                    )
                }.getOrNull()
            }

            // Tier A: Direct Tuya hardware alarm snapshot (~0.45s via movement-configs, 0 WebRTC sessions!)
            // Respects Quota Economy Guard so STRICT_RESERVE preserves remaining quota for Doorbell + Door Open.
            if (resolvedJpeg == null && creds != null &&
                TuyaQuotaEconomyPolicy.shouldAllowApiCall(TuyaApiCategory.SNAPSHOT, quotaTier)
            ) {
                TuyaAlarmSnapshotClient.init(appCtx)
                resolvedJpeg = runCatching {
                    TuyaAlarmSnapshotClient.fetchAlarmSnapshotSync(
                        creds = creds,
                        alarmPayload = null,
                        expectedEventTsMs = eventTimestampMs,
                        preferDoorbellOnly = false,
                        allowShadowLookup = true,
                        allowCloudCaptureFallback = false,
                        fastDoorbellTimeout = true,
                        shadowMaxAgeMs = TuyaAlarmSnapshotProtocol.SHADOW_CRON_MAX_AGE_MS,
                        allowLogLookup = (quotaTier == QuotaEconomyTier.NORMAL)
                    )?.jpegBytes
                }.getOrNull()
            }

            // When PRIMARY resolved the exact hardware photo via Tier A (e.g. woken by 24/7 Cloudflare Cron),
            // upload the E2EE SDCP1 photo to the relay so FAMILY_MEMBER phones without Tuya creds get it too!
            if (resolvedJpeg != null && role == DeviceRole.PRIMARY && cfg.fcmEnabled) {
                FcmFamilyKeyManager.uploadEncryptedRelayPhotoAsync(
                    context = appCtx,
                    cfg = cfg,
                    eventId = eventId.ifBlank { "mot_$eventTimestampMs" },
                    jpegBytes = resolvedJpeg
                )
            }

            // Tier B fallback: Ephemeral E2EE SDCP1 photo from PRIMARY phone via standalone relay (zero WebRTC conflict!)
            if (resolvedJpeg == null && role != DeviceRole.PRIMARY && hasRelay) {
                val isCronWake = eventId.startsWith("cf_")
                if (!preferRelayFirst || isCronWake) {
                    resolvedJpeg = runCatching {
                        FcmFamilyKeyManager.fetchDecryptedRelayPhotoSync(
                            context = appCtx,
                            cfg = cfg,
                            eventId = eventId,
                            allowLatestFallback = isCronWake
                        )
                    }.getOrNull()
                }
                if (resolvedJpeg == null && isCronWake) {
                    runCatching { Thread.sleep(3_200L) }
                    resolvedJpeg = runCatching {
                        FcmFamilyKeyManager.fetchDecryptedRelayPhotoSync(
                            context = appCtx,
                            cfg = cfg,
                            eventId = eventId,
                            allowLatestFallback = true
                        )
                    }.getOrNull()
                }
            }

            // Tier C: Home Server LAN snapshot fallback (for HOME_SERVER_CLIENT on Wi-Fi)
            if (resolvedJpeg == null && (role == DeviceRole.HOME_SERVER_CLIENT || !DoorRepository.usesDirectCloud(cfg))) {
                resolvedJpeg = runCatching { fetchHomeServerMotionSnapshotSync(appCtx, cfg) }.getOrNull()
            }

            if (resolvedJpeg != null) {
                val analysis = if (cfg.onDeviceAiEnabled) {
                    runCatching { OnDeviceVisionEngine.analyzeInstantAlarmSnapshot(appCtx, resolvedJpeg) }.getOrNull()
                } else null
                if (analysis?.blankFrame != true) {
                    val knownName = analysis?.knownName?.takeIf { it.isNotBlank() }
                    if (knownName != null) {
                        val knownRole = analysis.knownRole?.takeIf { it.isNotBlank() } ?: "عائلة"
                        val (_, snapUrl) = LocalMediaStore.saveSnapshotBytes(appCtx, resolvedJpeg, "face")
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
                                    inlineJpegBytes = resolvedJpeg,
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
                        val (_, snapUrl) = LocalMediaStore.saveSnapshotBytes(appCtx, resolvedJpeg, if (isNight) "night" else "unknown")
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
                                    inlineJpegBytes = resolvedJpeg,
                                    epochSec = epochSec
                                ),
                                cfgOverride = cfg
                            )
                        }
                        return false
                    }
                    // Real doorway photo saved without frontal face -> full Photo Event Card + BigPicture photo notification!
                    val isNight = analysis?.isNightWatchActive ?: HeadlessBurstCoordinator.isNightWatchActiveNow(appCtx)
                    val (_, snapUrl) = LocalMediaStore.saveSnapshotBytes(appCtx, resolvedJpeg, if (isNight) "night" else "motion")
                    persistFallbackMotionEventAndNotify(
                        appCtx = appCtx,
                        cfg = cfg,
                        epochSec = epochSec,
                        isNightWatch = isNight,
                        snapUrl = snapUrl,
                        inlineJpeg = resolvedJpeg
                    )
                    return false
                }
            }

            // Fallback on PRIMARY phone when woken by 24/7 Cloudflare Cron and hardware snapshot API isn't available:
            // extend/hand off WakeLock BEFORE spawning burst thread so Doze never suspends the burst,
            // capture real doorway photo, and upload E2EE SDCP1 blob so FAMILY_MEMBER phones receive it too!
            if (creds != null &&
                role == DeviceRole.PRIMARY &&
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
                            val capJpeg = outcome.capturedPhotoJpeg
                            if (outcome.executed && capJpeg != null && outcome.alertDispatched) {
                                FcmFamilyKeyManager.uploadEncryptedRelayPhotoSync(
                                    context = appCtx,
                                    cfg = cfg,
                                    eventId = eventId.ifBlank { "mot_$eventTimestampMs" },
                                    jpegBytes = capJpeg
                                )
                            } else if (outcome.executed && !outcome.alertDispatched) {
                                TuyaAlarmSnapshotClient.markCloudTriggerHandledLocally(appCtx, creds, eventTimestampMs)
                            }
                            if ((!outcome.executed || outcome.framesDecoded == 0) &&
                                outcome.skipReason != BurstSkipReason.FOREGROUND_ACTIVE &&
                                !LocalMediaStore.hasRecentVisitEventWithin(appCtx, epochSec, windowSec = 85L)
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

            // Always persist so the doorway event is NEVER missing from EventsPage (respecting Night Watch & People-Only)
            persistFallbackMotionEventAndNotify(
                appCtx = appCtx,
                cfg = cfg,
                epochSec = epochSec,
                isNightWatch = HeadlessBurstCoordinator.isNightWatchActiveNow(appCtx)
            )
            return false
        }

        private fun fetchHomeServerMotionSnapshotSync(appCtx: Context, cfg: ServerConfig): ByteArray? {
            val targetUrl = cfg.serverUrl.trim().trimEnd('/')
            if (targetUrl.isBlank() || cfg.apiToken.isBlank()) return null
            val host = LanTlsTrust.extractHost(targetUrl)
            val netKind = NetworkStateMonitor.currentKind(appCtx)
            if (netKind == NetworkKind.NONE || (SecurityCrypto.isLoopbackOrPrivateLanHost(host) && netKind == NetworkKind.CELLULAR)) {
                return null
            }
            val serverCfg = cfg.copy(serverUrl = targetUrl)
            var mediaPath = "/api/live.jpg"
            val evResp = runCatching { DoorApiClient.requestJsonSync(serverCfg, "/api/events", "GET") }.getOrNull()
            val arr = evResp?.optJSONArray("events")
            val nowSec = System.currentTimeMillis() / 1_000L
            if (arr != null) {
                for (i in 0 until minOf(arr.length(), 5)) {
                    val item = arr.optJSONObject(i) ?: continue
                    val ts = item.optLong("unix_ts", 0L)
                    if (ts <= 0L || (nowSec - ts) > 90L) continue
                    val snap = item.optString("snapshot_url", "").takeIf { it.isNotBlank() && it != "null" }
                    if (snap != null) {
                        mediaPath = snap
                        break
                    }
                }
            }
            return runCatching { DoorApiClient.fetchMediaBytesSync(serverCfg, mediaPath) }
                .getOrNull()
                ?.takeIf { it.size > 512 }
        }
    }
}
