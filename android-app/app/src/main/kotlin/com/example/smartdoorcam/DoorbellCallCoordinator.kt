package com.example.smartdoorcam

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

enum class DoorbellAnswerResolution {
    START_LIVE_CAMERA,
    SIMULATED_STANDBY_ONLY,
    IGNORED_UNKNOWN_CALL
}

/**
 * Process-scoped Incoming Doorbell Call Orchestrator (Single Authoritative Dedup & Lifecycle Owner):
 * - Coordinates `DoorbellCallEngine` state transitions, `CallStyle` floating/full-screen notifications,
 *   35–45s auto-timeout watchdog, and 2–4.5s `HeadlessBurstCoordinator` live visitor photo/identity enrichment
 *   followed by immediate `protocol:302` camera teardown.
 * - Real doorbell presses preempt any active simulated test preview so real visitors are never blocked.
 * - Strictly enforces `DoorSecurityGate` & `AppLockManager.requireAuthForDoorOpen` on lockscreen door open
 *   with BAL-safe confirmation fallback.
 * - Uses unguessable random `callId` handoff tokens so spoofed external Intents cannot hijack the camera.
 * - Clears preview Bitmap references immediately upon call end (without calling `recycle()` while Compose draws).
 */
object DoorbellCallCoordinator : DoorbellCallActionHandler {
    private const val TAG = "DoorbellCallCoord"
    private const val MAX_PREVIEW_DIM_PX = 480
    private const val ANSWER_HANDOFF_TTL_MS = 60_000L

    private val callLock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val timerScheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "DoorbellCallTimer").apply { isDaemon = true }
    }
    private val timeoutFutureRef = AtomicReference<ScheduledFuture<*>?>(null)
    private val activeBurstJobRef = AtomicReference<Job?>(null)

    private val _state = MutableStateFlow<DoorbellCallState>(DoorbellCallState.Idle)
    val state: StateFlow<DoorbellCallState> = _state.asStateFlow()

    private var dedupSnapshot = DoorbellDedupSnapshot()
    private var activeAllowFullScreen: Boolean = true
    private var activeSnapshotSavedUrl: String? = null
    private var activeSnapshotSaveInFlight: Boolean = false
    private var activeRelayPhotoUploadedCallId: String = ""
    private var activeRelayEventId: String = ""
    private var activeCallConfig: ServerConfig? = null
    private var lastLaunchedCallActivityId: String = ""
    private var activeRingEventId: String? = null
    private var activeRingOriginalTsMs: Long = 0L
    private var activeVisitorFaceId: String? = null
    private var activeVisitorName: String? = null
    private var activeVisitorRole: String? = null

    /** Atomically claims single-launch ownership for [DoorbellCallActivity] per unique [callId]. */
    fun claimCallActivityLaunch(callId: String): Boolean = synchronized(callLock) {
        if (callId.isBlank() || lastLaunchedCallActivityId == callId) return false
        lastLaunchedCallActivityId = callId
        true
    }

    private data class PendingAnsweredHandoff(
        val callId: String,
        val isSimulated: Boolean,
        val createdAtMs: Long
    )

    private var pendingAnswerHandoff: PendingAnsweredHandoff? = null

    private data class CachedPreview(
        val callId: String,
        val version: Long,
        val jpegBytes: ByteArray,
        val bitmap: Bitmap
    )

    private val previewRef = AtomicReference<CachedPreview?>(null)

    init {
        DoorbellCallActionBridge.handler = this
    }

    private fun mintCallId(prefix: String, nowMs: Long): String {
        val rand = UUID.randomUUID().toString().replace("-", "").take(12)
        return "${prefix}_${nowMs}_$rand"
    }

    fun currentPreviewBitmap(callId: String): Bitmap? {
        val cached = previewRef.get() ?: return null
        if (cached.callId != callId || cached.bitmap.isRecycled) return null
        return cached.bitmap
    }

    fun hydrateLastAcceptedTimestamp(tsMs: Long) {
        val normalized = DoorbellCallEngine.normalizeEpochMillis(tsMs)
        if (normalized <= 0L) return
        synchronized(callLock) {
            if (normalized > dedupSnapshot.lastAcceptedEventTsMs) {
                dedupSnapshot = dedupSnapshot.copy(lastAcceptedEventTsMs = normalized)
            }
        }
    }

    /**
     * Single authoritative entry point for every real doorbell trigger (1–2s Tuya Pulsar, 15s Shadow Poll, PC SSE).
     * Preempts any active simulated preview so real visitors are never blocked, immediately starts ringing
     * (`photoLoading = true`), posts the CallStyle/Full-Screen notification, and captures the first clear 2–4s
     * visitor frame + identity via `HeadlessBurstCoordinator` (or fetches PC server snapshot).
     */
    fun startRealDoorbellCall(
        ctx: Context,
        cfg: ServerConfig,
        creds: TuyaCredentials?,
        source: DoorbellTriggerSource,
        eventId: String = "",
        eventTimestampMs: Long = 0L,
        initialVisitorName: String? = null,
        initialVisitorRole: String? = null,
        initialSnapshotUrl: String? = null,
        alarmPayload: TuyaAlarmPayload? = null,
        onServiceBannerChanged: (String?) -> Unit = {}
    ): Boolean {
        val appCtx = ctx.applicationContext
        val nowMs = System.currentTimeMillis()
        // Strictly block stale/offline doorbell rings (> 45s old) from ringing as live incoming calls!
        // Record them cleanly as Missed Doorbell Rings with their true original timestamp & visitor photo.
        if (DoorbellCallEngine.classifyDoorbellFreshness(eventTimestampMs, nowMs, source) == DoorbellFreshness.STALE_MISSED) {
            recordMissedDoorbellRingAsync(
                ctx = appCtx,
                cfg = cfg,
                creds = creds,
                eventTimestampMs = eventTimestampMs,
                eventId = eventId,
                reason = MissedDoorbellReason.OFFLINE_OR_DELAYED,
                alarmPayload = alarmPayload,
                initialSnapshotUrl = initialSnapshotUrl,
                initialVisitorName = initialVisitorName,
                initialVisitorRole = initialVisitorRole
            )
            return false
        }
        val callId = mintCallId("call", nowMs)
        val role = cfg.resolvedDeviceRole()
        val roleCaps = MultiDeviceRolePolicy.capabilitiesFor(role, cfg.operationMode, cfg.fcmEnabled)
        val shouldFetchFromServer = roleCaps.fetchVisitorFromHomeServer ||
            (!initialSnapshotUrl.isNullOrBlank() && !DoorRepository.usesDirectCloud(cfg))
        val shouldRunDirectBurst = !shouldFetchFromServer &&
            roleCaps.allowDoorbellBackgroundBurst &&
            creds != null &&
            creds.isConfigured() &&
            DoorRepository.usesDirectCloud(cfg)
        val isCleanFamilyMemberRing = !shouldFetchFromServer && !shouldRunDirectBurst && role == DeviceRole.FAMILY_MEMBER

        val ringing: DoorbellCallState.Ringing
        synchronized(callLock) {
            // A real visitor press ALWAYS preempts any local simulated preview!
            val effectiveCurrent = when (val cur = _state.value) {
                is DoorbellCallState.Ringing -> if (cur.isSimulated) DoorbellCallState.Idle else cur
                else -> cur
            }
            val (decision, nextHist) = DoorbellCallEngine.evaluateAndRecordTrigger(
                currentState = effectiveCurrent,
                history = dedupSnapshot,
                source = source,
                nowMs = nowMs,
                eventId = eventId,
                eventTimestampMs = eventTimestampMs
            )
            if (!decision.accepted) return false
            dedupSnapshot = nextHist
            activeAllowFullScreen = cfg.doorbellFullScreenEnabled
            activeSnapshotSavedUrl = null
            activeSnapshotSaveInFlight = false
            activeRelayPhotoUploadedCallId = ""
            activeRelayEventId = eventId.trim().replace(Regex("[^A-Za-z0-9._-]"), "").take(64).ifBlank { callId }
            activeCallConfig = cfg
            activeRingEventId = null
            activeRingOriginalTsMs = DoorbellCallEngine.normalizeEpochMillis(eventTimestampMs).takeIf { it > 0L } ?: nowMs
            activeVisitorFaceId = null
            activeVisitorName = initialVisitorName?.trim()?.takeIf { it.isNotEmpty() }
            activeVisitorRole = initialVisitorRole?.trim()?.takeIf { it.isNotEmpty() }
            previewRef.set(null)
            activeBurstJobRef.getAndSet(null)?.cancel()

            val canFetchFamilyDirectHttps = isCleanFamilyMemberRing &&
                DoorRepository.usesDirectCloud(cfg) &&
                creds != null &&
                creds.isConfigured()
            val canFetchFamilyRelayPhoto = isCleanFamilyMemberRing &&
                cfg.fcmEnabled &&
                cfg.effectiveFcmRelayUrl().isNotBlank() &&
                !ServerConfig.isLoopbackUrl(cfg.effectiveFcmRelayUrl())
            val canFetchFamilyAnyPhoto = canFetchFamilyDirectHttps || canFetchFamilyRelayPhoto

            var initial = DoorbellCallEngine.startRinging(
                callId = callId,
                startedAtMs = nowMs,
                timeoutSeconds = cfg.doorbellRingTimeoutSec,
                source = source,
                initialSnapshotUrl = null, // Keep photoLoading = true until preview Bitmap is decoded
                isSimulated = false
            )
            if (isCleanFamilyMemberRing && !canFetchFamilyAnyPhoto) {
                initial = initial.copy(photoLoading = false)
            }
            if (!initialVisitorName.isNullOrBlank()) {
                val enriched = DoorbellCallEngine.enrichRinging(
                    current = initial,
                    callId = callId,
                    visitorName = initialVisitorName,
                    visitorRole = initialVisitorRole,
                    isKnown = true,
                    photoLoading = !isCleanFamilyMemberRing || canFetchFamilyAnyPhoto
                )
                if (enriched is DoorbellCallState.Ringing) initial = enriched
            }
            ringing = initial
            _state.value = ringing
        }

        scheduleAutoTimeout(appCtx, callId, ringing.timeoutSeconds)

        val canFetchFamilyDirectHttpsNow = isCleanFamilyMemberRing &&
            DoorRepository.usesDirectCloud(cfg) &&
            creds != null &&
            creds.isConfigured()
        val canFetchFamilyRelayPhotoNow = isCleanFamilyMemberRing &&
            cfg.fcmEnabled &&
            cfg.effectiveFcmRelayUrl().isNotBlank() &&
            !ServerConfig.isLoopbackUrl(cfg.effectiveFcmRelayUrl())
        val canFetchFamilyAnyPhotoNow = canFetchFamilyDirectHttpsNow || canFetchFamilyRelayPhotoNow

        // Start visitor photo fetch FIRST on Frame 0 so HTTPS/burst never waits for notification or disk event log!
        if (!isCleanFamilyMemberRing || canFetchFamilyAnyPhotoNow) {
            val job = scope.launch {
                when {
                    shouldFetchFromServer -> {
                        fetchVisitorFromHomeServer(
                            appCtx = appCtx,
                            cfg = cfg,
                            callId = callId,
                            eventId = eventId,
                            initialSnapshotUrl = initialSnapshotUrl,
                            initialVisitorName = initialVisitorName,
                            initialVisitorRole = initialVisitorRole
                        )
                    }
                    shouldRunDirectBurst -> {
                        enrichDoorbellVisitorFastThenBurst(appCtx, cfg, creds, callId, eventTimestampMs, alarmPayload, onServiceBannerChanged)
                    }
                    canFetchFamilyAnyPhotoNow -> {
                        fetchEncryptedDoorbellPhotoFromRelay(
                            appCtx = appCtx,
                            cfg = cfg,
                            creds = if (canFetchFamilyDirectHttpsNow) creds else null,
                            callId = callId,
                            eventId = eventId,
                            eventTimestampMs = eventTimestampMs
                        )
                    }
                    else -> {
                        val fresh = LocalMediaStore.latestFrameJpeg?.takeIf {
                            System.currentTimeMillis() - LocalMediaStore.latestFrameAtMs <= 90_000L
                        }
                        if (fresh != null) {
                            applyCapturedVisitorFrame(appCtx, callId, fresh, null, null, null, false)
                        } else {
                            markPhotoLoadingFinished(appCtx, callId)
                        }
                    }
                }
            }
            activeBurstJobRef.set(job)
            if ((_state.value as? DoorbellCallState.Ringing)?.callId != callId) {
                job.cancel()
            }
        }

        SmartNotificationCenter.postIncomingDoorbellCallNotification(
            ctx = appCtx,
            ringing = ringing,
            allowFullScreen = cfg.doorbellFullScreenEnabled,
            callerAvatar = null,
            silentUpdate = false,
            nowMs = nowMs
        )
        if (!ringing.muted && cfg.notifyDistinctHaptics) {
            HapticVibrationEngine.startDoorbellCallRinging(appCtx, hapticsEnabled = true)
        }

        // Persist doorbell ring event asynchronously so ioLock/AES disk write NEVER delays photo arrival!
        // Capture its event ID so photo enrichment, door open, decline, or unanswered timeout upgrade it
        // in-place (ZERO duplicate cards!).
        scope.launch {
            runCatching {
                val created = LocalMediaStore.pushEvent(
                    appCtx, "doorbell_ring", "info",
                    "رنين جرس الباب", "ضغط على جرس الباب",
                    snapshotUrl = initialSnapshotUrl,
                    personName = initialVisitorName,
                    personRole = initialVisitorRole
                )
                val snapReady: String?
                val faceIdReady: String?
                val nameReady: String?
                val roleReady: String?
                synchronized(callLock) {
                    val cur = _state.value
                    val matchesActive = (cur is DoorbellCallState.Ringing && cur.callId == callId) ||
                        (cur is DoorbellCallState.Answered && cur.callId == callId) ||
                        (cur is DoorbellCallState.Declined && cur.callId == callId) ||
                        (cur is DoorbellCallState.TimedOut && cur.callId == callId) ||
                        (cur is DoorbellCallState.Ended && cur.callId == callId)
                    if (matchesActive) {
                        activeRingEventId = created.id
                        snapReady = activeSnapshotSavedUrl
                        faceIdReady = activeVisitorFaceId
                        nameReady = activeVisitorName
                        roleReady = activeVisitorRole
                    } else {
                        snapReady = null
                        faceIdReady = null
                        nameReady = null
                        roleReady = null
                    }
                }
                if (snapReady != null || nameReady != null) {
                    LocalMediaStore.updateDoorbellEventInPlaceAtomic(
                        ctx = appCtx,
                        eventId = created.id,
                        snapshotUrl = snapReady,
                        faceId = faceIdReady,
                        personName = nameReady,
                        personRole = roleReady
                    )
                }
            }
        }
        return true
    }

    /**
     * Records an offline or delayed (> 45s old) doorbell press cleanly as a `doorbell_missed` event
     * at its exact original ring timestamp, fetches the exact visitor snapshot + runs On-Device Face AI,
     * and posts ONE calm non-ringing missed-call notification (never launches DoorbellCallActivity!).
     */
    fun recordMissedDoorbellRingAsync(
        ctx: Context,
        cfg: ServerConfig,
        creds: TuyaCredentials?,
        eventTimestampMs: Long,
        eventId: String = "",
        reason: MissedDoorbellReason = MissedDoorbellReason.OFFLINE_OR_DELAYED,
        alarmPayload: TuyaAlarmPayload? = null,
        initialSnapshotUrl: String? = null,
        initialVisitorName: String? = null,
        initialVisitorRole: String? = null
    ) {
        val appCtx = ctx.applicationContext
        if (cfg.resolvedDeviceRole() == DeviceRole.CAMERA_NODE) return
        val origTsMs = DoorbellCallEngine.extractMissedRingOriginalTimestampMs(eventId, eventTimestampMs)
            .takeIf { it > 0L } ?: System.currentTimeMillis()
        scope.launch {
            runCatching {
                var snapUrl = initialSnapshotUrl?.trim()?.takeIf { it.isNotBlank() }
                var inlineJpeg: ByteArray? = null
                var faceId: String? = null
                var personName = initialVisitorName?.trim()?.takeIf { it.isNotEmpty() }
                var personRole = initialVisitorRole?.trim()?.takeIf { it.isNotEmpty() }

                val role = cfg.resolvedDeviceRole()
                val hasRelay = cfg.fcmEnabled && cfg.effectiveFcmRelayUrl().isNotBlank() &&
                    !ServerConfig.isLoopbackUrl(cfg.effectiveFcmRelayUrl())
                val preferRelay = TuyaQuotaEconomyPolicy.shouldPreferFreeRelayPhotoFirst(role, cfg.fcmEnabled, hasRelay, eventId)

                if (snapUrl == null && preferRelay && eventId.isNotBlank()) {
                    inlineJpeg = runCatching {
                        FcmFamilyKeyManager.fetchDecryptedRelayPhotoSync(
                            context = appCtx,
                            cfg = cfg,
                            eventId = eventId,
                            allowLatestFallback = false
                        )
                    }.getOrNull()
                }
                if (snapUrl == null && inlineJpeg == null && creds != null && creds.isConfigured() &&
                    DoorRepository.usesDirectCloud(cfg) &&
                    !TuyaCloudClient.isQuotaExhaustedNow(creds)
                ) {
                    TuyaAlarmSnapshotClient.init(appCtx)
                    inlineJpeg = runCatching {
                        TuyaAlarmSnapshotClient.fetchAlarmSnapshotSync(
                            creds = creds,
                            alarmPayload = alarmPayload,
                            expectedEventTsMs = origTsMs,
                            preferDoorbellOnly = true,
                            allowShadowLookup = false,
                            allowCloudCaptureFallback = false,
                            fastDoorbellTimeout = true,
                            allowLogLookup = true
                        )?.jpegBytes
                    }.getOrNull()
                }

                if (inlineJpeg != null) {
                    val analysis = if (cfg.onDeviceAiEnabled) {
                        runCatching { OnDeviceVisionEngine.analyzeInstantAlarmSnapshot(appCtx, inlineJpeg) }.getOrNull()
                    } else null
                    if (analysis?.blankFrame != true) {
                        val saved = LocalMediaStore.saveSnapshotBytes(appCtx, inlineJpeg, "doorbell").second
                        snapUrl = saved
                        val known = analysis?.knownName?.takeIf { it.isNotBlank() }
                        if (known != null) {
                            personName = known
                            personRole = analysis.knownRole?.takeIf { it.isNotBlank() } ?: "عائلة"
                            faceId = analysis.knownFaceId
                            faceId?.let { fid ->
                                LocalMediaStore.tagMediaWithPerson(appCtx, saved, fid, known, personRole)
                            }
                        }
                    } else {
                        inlineJpeg = null
                    }
                }

                val title = if (!personName.isNullOrBlank()) "رنة جرس فائتة — $personName" else "رنة جرس فائتة"
                val details = reason.detailsAr
                val inserted = LocalMediaStore.recordMissedDoorbellEventAtomic(
                    ctx = appCtx,
                    originalTimestampMs = origTsMs,
                    title = title,
                    details = details,
                    snapshotUrl = snapUrl,
                    faceId = faceId,
                    personName = personName,
                    personRole = personRole
                )
                if (inserted != null) {
                    val epochSec = origTsMs / 1_000L
                    SmartNotificationCenter.dispatchSync(
                        ctx = appCtx,
                        payload = NotificationEventPayload(
                            kind = "doorbell_missed",
                            severity = "warning",
                            title = title,
                            details = details,
                            personName = personName,
                            personRole = personRole,
                            snapshotUrl = inserted.snapshotUrl,
                            inlineJpegBytes = inlineJpeg,
                            timestampText = TimeFormatters.format12HourShort("", epochSec),
                            epochSec = epochSec
                        ),
                        cfgOverride = cfg,
                        bypassCooldown = true
                    )
                }
            }
        }
    }

    /**
     * Immediately dismisses any active incoming doorbell call (stops ringtone + vibration,
     * cancels CallStyle notification, closes DoorbellCallActivity, cancels 40s timeout watchdog,
     * and preempts background burst) whenever the door is opened from any entry point.
     * Returns `true` if an active ringing call was dismissed.
     */
    fun dismissActiveCallOnDoorOpened(
        ctx: Context,
        callId: String = "",
        openedRemotely: Boolean = false
    ): Boolean {
        val appCtx = ctx.applicationContext
        val nowMs = System.currentTimeMillis()
        var closed = false
        var wasSimulated = false
        val ringEventId: String?
        val snapUrl: String?
        val faceId: String?
        val name: String?
        val role: String?
        synchronized(callLock) {
            val cur = _state.value
            if (cur is DoorbellCallState.Ringing && (callId.isBlank() || cur.callId == callId)) {
                wasSimulated = cur.isSimulated
                _state.value = DoorbellCallEngine.endByDoorOpened(cur, callId, nowMs)
                closed = true
                ringEventId = activeRingEventId
                snapUrl = activeSnapshotSavedUrl ?: cur.snapshotUrl
                faceId = activeVisitorFaceId
                name = activeVisitorName ?: cur.visitorName
                role = activeVisitorRole ?: cur.visitorRole
                activeRingEventId = null
                previewRef.set(null)
                activeBurstJobRef.getAndSet(null)?.cancel()
            } else {
                ringEventId = null
                snapUrl = null
                faceId = null
                name = null
                role = null
            }
        }
        if (closed) {
            cancelAutoTimeout()
            SmartNotificationCenter.cancelIncomingDoorbellCallNotification(appCtx)
            if (!wasSimulated) {
                scope.launch {
                    HeadlessBurstCoordinator.preemptForForegroundSync(1_000L)
                    if (!ringEventId.isNullOrBlank()) {
                        runCatching {
                            LocalMediaStore.updateDoorbellEventInPlaceAtomic(
                                ctx = appCtx,
                                eventId = ringEventId,
                                newDetails = if (openedRemotely) "تم فتح الباب من هاتف آخر" else "تم فتح الباب للزائر",
                                snapshotUrl = snapUrl,
                                faceId = faceId,
                                personName = name,
                                personRole = role
                            )
                        }
                    }
                }
            }
        }
        return closed
    }

    /**
     * Fetches the latest visitor photo & identity locally from the user's Home Server (`rust-app`)
     * without opening any competing direct Tuya WebRTC session (used by `HOME_SERVER_CLIENT` & PC SSE).
     * - Prefers `cfg.serverUrl` (falling back to `fcmRelayUrl` only if `serverUrl` is blank).
     * - Fast-fails private LAN IPs on metered cellular to avoid a 12.5s TCP timeout stall.
     * - Matches a single coherent event (`eventId` first, then newest recent doorbell/face event with valid `unix_ts`)
     *   so name, role, and snapshot never mix across different visitors.
     * - Guarantees `markPhotoLoadingFinished` in `finally` if decode fails or bytes are corrupt.
     */
    private fun fetchVisitorFromHomeServer(
        appCtx: Context,
        cfg: ServerConfig,
        callId: String,
        eventId: String,
        initialSnapshotUrl: String?,
        initialVisitorName: String?,
        initialVisitorRole: String?
    ) {
        try {
            val targetUrl = cfg.serverUrl.trim().trimEnd('/').ifBlank { cfg.fcmRelayUrl.trim().trimEnd('/') }
            if (targetUrl.isBlank() || cfg.apiToken.isBlank()) return
            val targetHost = LanTlsTrust.extractHost(targetUrl)
            val netKind = NetworkStateMonitor.currentKind(appCtx)
            if (netKind == NetworkKind.NONE || (SecurityCrypto.isLoopbackOrPrivateLanHost(targetHost) && netKind == NetworkKind.CELLULAR)) {
                return
            }

            val serverCfg = cfg.copy(serverUrl = targetUrl)
            var resolvedSnapUrl = initialSnapshotUrl?.takeIf { it.isNotBlank() }
            var resolvedName = initialVisitorName?.takeIf { it.isNotBlank() }
            var resolvedRole = initialVisitorRole?.takeIf { it.isNotBlank() }

            if (resolvedSnapUrl == null) {
                val evResp = runCatching { DoorApiClient.requestJsonSync(serverCfg, "/api/events", "GET") }.getOrNull()
                val arr = evResp?.optJSONArray("events")
                val nowSec = System.currentTimeMillis() / 1000L
                if (arr != null && arr.length() > 0) {
                    val cleanTargetId = eventId.trim()
                    var matchedItem: org.json.JSONObject? = null
                    for (i in 0 until minOf(arr.length(), 6)) {
                        val item = arr.optJSONObject(i) ?: continue
                        val unixTs = item.optLong("unix_ts", 0L)
                        if (unixTs <= 0L || (nowSec - unixTs) > 90L) continue
                        val itemId = item.optString("id", "").trim()
                        if (cleanTargetId.isNotEmpty() && itemId == cleanTargetId) {
                            matchedItem = item
                            break
                        }
                        val kind = item.optString("kind", "").lowercase()
                        val hasSnap = item.optString("snapshot_url", "").let { it.isNotBlank() && it != "null" }
                        if (matchedItem == null && hasSnap && (kind == "doorbell_ring" || kind == "face_known" || kind == "face_unknown")) {
                            matchedItem = item
                        }
                    }
                    if (matchedItem != null) {
                        resolvedSnapUrl = matchedItem.optString("snapshot_url", "").takeIf { it.isNotBlank() && it != "null" }
                        resolvedName = resolvedName ?: matchedItem.optString("person_name", "").takeIf { it.isNotBlank() && it != "null" }
                        resolvedRole = resolvedRole ?: matchedItem.optString("person_role", "").takeIf { it.isNotBlank() && it != "null" }
                    }
                }
            }

            val mediaPath = resolvedSnapUrl ?: "/api/live.jpg"
            val bytes = runCatching { DoorApiClient.fetchMediaBytesSync(serverCfg, mediaPath) }.getOrNull()
            if (bytes != null && bytes.size > 512) {
                applyCapturedVisitorFrame(
                    appCtx = appCtx,
                    callId = callId,
                    jpegBytes = bytes,
                    knownName = resolvedName,
                    knownRole = resolvedRole,
                    knownScorePct = null,
                    isKnown = !resolvedName.isNullOrBlank(),
                    saveToMediaStore = false
                )
            }
        } finally {
            if (previewRef.get()?.callId != callId) {
                markPhotoLoadingFinished(appCtx, callId)
            }
        }
    }

    /**
     * Zero-WebRTC encrypted visitor photo pull for `FAMILY_MEMBER` doorbell calls:
     * 1. Fast pure-HTTPS hardware alarm snapshot via `TuyaAlarmSnapshotClient` (~0.45s, 0 WebRTC collisions!)
     *    whenever direct Tuya creds are configured locally — works even if PRIMARY phone is powered off!
     * 2. Fallback to the ephemeral 120s-TTL `SDCP1:` photo uploaded by `PRIMARY` to the standalone relay.
     * Decrypts locally inside Android Keystore, renders immediately on `DoorbellCallActivity`, and runs Face AI.
     */
    private suspend fun fetchEncryptedDoorbellPhotoFromRelay(
        appCtx: Context,
        cfg: ServerConfig,
        creds: TuyaCredentials?,
        callId: String,
        eventId: String,
        eventTimestampMs: Long
    ) {
        try {
            var jpeg: ByteArray? = null
            val hasRelay = cfg.fcmEnabled &&
                cfg.effectiveFcmRelayUrl().isNotBlank() &&
                !ServerConfig.isLoopbackUrl(cfg.effectiveFcmRelayUrl())
            val preferRelayFirst = TuyaQuotaEconomyPolicy.shouldPreferFreeRelayPhotoFirst(
                role = cfg.resolvedDeviceRole(),
                fcmEnabled = cfg.fcmEnabled,
                hasRelayUrl = hasRelay,
                eventId = eventId
            )

            // Economy Priority: on FAMILY_MEMBER for PRIMARY-relayed wakes, pull the FREE E2EE SDCP1 photo
            // from Cloudflare Worker RAM FIRST (0 Tuya API calls!) before falling back to direct Tuya HTTPS!
            if (preferRelayFirst && hasRelay) {
                for (attempt in 0..1) {
                    if ((_state.value as? DoorbellCallState.Ringing)?.callId != callId) return
                    jpeg = runCatching {
                        FcmFamilyKeyManager.fetchDecryptedRelayPhotoSync(
                            context = appCtx,
                            cfg = cfg,
                            eventId = eventId,
                            allowLatestFallback = true
                        )
                    }.getOrNull()
                    if (jpeg != null) break
                    if (attempt == 0) delay(1_200L)
                }
            }

            if (jpeg == null && creds != null && creds.isConfigured() && (_state.value as? DoorbellCallState.Ringing)?.callId == callId) {
                TuyaAlarmSnapshotClient.init(appCtx)
                jpeg = runCatching {
                    TuyaAlarmSnapshotClient.fetchAlarmSnapshotSync(
                        creds = creds,
                        alarmPayload = null,
                        expectedEventTsMs = eventTimestampMs,
                        preferDoorbellOnly = true,
                        allowShadowLookup = true,
                        allowCloudCaptureFallback = false,
                        fastDoorbellTimeout = true,
                        shadowMaxAgeMs = TuyaAlarmSnapshotProtocol.SHADOW_CRON_MAX_AGE_MS,
                        allowLogLookup = true
                    )?.jpegBytes
                }.getOrNull()
            }
            if (jpeg == null && hasRelay && !preferRelayFirst) {
                for (attempt in 0..2) {
                    if ((_state.value as? DoorbellCallState.Ringing)?.callId != callId) return
                    jpeg = runCatching {
                        FcmFamilyKeyManager.fetchDecryptedRelayPhotoSync(
                            context = appCtx,
                            cfg = cfg,
                            eventId = eventId,
                            allowLatestFallback = true
                        )
                    }.getOrNull()
                    if (jpeg != null) break
                    if (attempt < 2) delay(2_000L)
                }
            }
            if (jpeg != null && (_state.value as? DoorbellCallState.Ringing)?.callId == callId) {
                val bmp = decodeBoundedPreviewBitmap(jpeg, MAX_PREVIEW_DIM_PX)
                if (bmp != null && !LocalMediaStore.isBlankBlackBitmap(bmp)) {
                    publishDecodedPreviewImmediately(
                        appCtx = appCtx,
                        callId = callId,
                        jpegBytes = jpeg,
                        decodedBmp = bmp,
                        knownName = null,
                        knownRole = null,
                        knownScorePct = null,
                        isKnown = false,
                        saveToMediaStore = true
                    )
                    if (cfg.onDeviceAiEnabled && (_state.value as? DoorbellCallState.Ringing)?.callId == callId) {
                        val analysis = runCatching { OnDeviceVisionEngine.analyzeInstantAlarmSnapshot(appCtx, jpeg) }.getOrNull()
                        val knownName = analysis?.knownName?.takeIf { it.isNotBlank() }
                        if (knownName != null) {
                            applyVisitorIdentityOnly(
                                appCtx = appCtx,
                                callId = callId,
                                knownName = knownName,
                                knownRole = analysis.knownRole,
                                knownScorePct = analysis.knownScorePct.takeIf { it > 0 },
                                knownFaceId = analysis.knownFaceId
                            )
                        }
                    }
                } else {
                    runCatching { bmp?.recycle() }
                }
            }
        } finally {
            if (previewRef.get()?.callId != callId) {
                markPhotoLoadingFinished(appCtx, callId)
            }
        }
    }

    /**
     * 100% Camera-Free Local Incoming Call Simulator (ZERO WebRTC, ZERO Tuya API, ZERO WebView):
     * Immediately loads and publishes the local visitor photo off Main Thread (~15–30ms, ZERO artificial delay)
     * so `DoorbellCallActivity` displays the crisp visitor photo immediately upon opening.
     * When [fromBackgroundService] is true (e.g., remote FCM `src="test"` wake), posts the `CallStyle`
     * full-screen notification synchronously and skips direct `startActivity()` to comply with Android 10–15 BAL.
     */
    fun startSimulatedCall(ctx: Context, cfg: ServerConfig, fromBackgroundService: Boolean = false): Boolean {
        val appCtx = ctx.applicationContext
        val nowMs = System.currentTimeMillis()
        val callId = mintCallId("sim", nowMs)

        val ringing: DoorbellCallState.Ringing
        synchronized(callLock) {
            val (decision, _) = DoorbellCallEngine.evaluateAndRecordTrigger(
                currentState = _state.value,
                history = dedupSnapshot,
                source = DoorbellTriggerSource.SIMULATED_TEST,
                nowMs = nowMs
            )
            if (!decision.accepted) return false
            activeAllowFullScreen = cfg.doorbellFullScreenEnabled
            activeSnapshotSavedUrl = null
            activeSnapshotSaveInFlight = false
            previewRef.set(null)
            activeBurstJobRef.getAndSet(null)?.cancel()
            ringing = DoorbellCallEngine.startRinging(
                callId = callId,
                startedAtMs = nowMs,
                timeoutSeconds = cfg.doorbellRingTimeoutSec,
                source = DoorbellTriggerSource.SIMULATED_TEST,
                isSimulated = true
            )
            _state.value = ringing
        }

        scheduleAutoTimeout(appCtx, callId, ringing.timeoutSeconds)

        if (fromBackgroundService) {
            val localFace = runCatching {
                LocalMediaStore.loadAllFaceRecords(appCtx).firstOrNull { !it.deleted && it.imageFile.isNotBlank() }
            }.getOrNull()
            val sampleBytes = localFace?.imageFile?.let { imgFile ->
                runCatching { LocalMediaStore.readFaceImageBytes(appCtx, imgFile) }.getOrNull()
            } ?: SmartNotificationCenter.buildSyntheticPreviewJpegBytes()
            val sampleName = localFace?.name?.takeIf { it.isNotBlank() } ?: "زائر تجريبي"
            val sampleRole = localFace?.role?.takeIf { it.isNotBlank() } ?: "عائلة"
            val decodedBmp = decodeBoundedPreviewBitmap(sampleBytes, MAX_PREVIEW_DIM_PX)
            val publishedRinging: DoorbellCallState.Ringing?
            synchronized(callLock) {
                val cur = _state.value
                if (cur !is DoorbellCallState.Ringing || cur.callId != callId) {
                    runCatching { decodedBmp?.recycle() }
                    return false
                }
                val next = DoorbellCallEngine.enrichRinging(
                    current = cur,
                    callId = callId,
                    visitorName = sampleName,
                    visitorRole = sampleRole,
                    isKnown = true,
                    matchConfidencePct = 96,
                    photoLoading = false,
                    incrementPhotoVersion = decodedBmp != null
                ) as? DoorbellCallState.Ringing
                if (next != null) {
                    if (decodedBmp != null) {
                        previewRef.set(CachedPreview(callId, next.photoVersion, sampleBytes, decodedBmp))
                    }
                    _state.value = next
                }
                publishedRinging = next
            }
            if (publishedRinging != null) {
                SmartNotificationCenter.postIncomingDoorbellCallNotification(
                    ctx = appCtx,
                    ringing = publishedRinging,
                    allowFullScreen = cfg.doorbellFullScreenEnabled,
                    callerAvatar = decodedBmp,
                    silentUpdate = false,
                    nowMs = nowMs
                )
                if (!publishedRinging.muted && cfg.notifyDistinctHaptics) {
                    HapticVibrationEngine.startDoorbellCallRinging(appCtx, hapticsEnabled = true)
                }
            }
            return true
        }

        // Launch photo decode FIRST on Dispatchers.IO (zero artificial delay!) so photo is ready by Frame 0–1
        val job = scope.launch {
            val localFace = runCatching {
                LocalMediaStore.loadAllFaceRecords(appCtx).firstOrNull { !it.deleted && it.imageFile.isNotBlank() }
            }.getOrNull()
            val sampleBytes = localFace?.imageFile?.let { imgFile ->
                runCatching { LocalMediaStore.readFaceImageBytes(appCtx, imgFile) }.getOrNull()
            } ?: SmartNotificationCenter.buildSyntheticPreviewJpegBytes()

            val sampleName = localFace?.name?.takeIf { it.isNotBlank() } ?: "زائر تجريبي"
            val sampleRole = localFace?.role?.takeIf { it.isNotBlank() } ?: "عائلة"

            val decodedBmp = decodeBoundedPreviewBitmap(sampleBytes, MAX_PREVIEW_DIM_PX)
            val publishedRinging: DoorbellCallState.Ringing?
            synchronized(callLock) {
                val cur = _state.value
                if (cur !is DoorbellCallState.Ringing || cur.callId != callId) {
                    runCatching { decodedBmp?.recycle() }
                    return@launch
                }
                val next = DoorbellCallEngine.enrichRinging(
                    current = cur,
                    callId = callId,
                    visitorName = sampleName,
                    visitorRole = sampleRole,
                    isKnown = true,
                    matchConfidencePct = 96,
                    photoLoading = false,
                    incrementPhotoVersion = decodedBmp != null
                ) as? DoorbellCallState.Ringing
                if (next != null) {
                    if (decodedBmp != null) {
                        previewRef.set(CachedPreview(callId, next.photoVersion, sampleBytes, decodedBmp))
                    }
                    _state.value = next
                }
                publishedRinging = next
            }

            if (publishedRinging == null) return@launch
            val activeNow = _state.value as? DoorbellCallState.Ringing
            if (activeNow == null || activeNow.callId != callId) return@launch
            SmartNotificationCenter.postIncomingDoorbellCallNotification(
                ctx = appCtx,
                ringing = activeNow,
                allowFullScreen = cfg.doorbellFullScreenEnabled,
                callerAvatar = decodedBmp,
                silentUpdate = false,
                nowMs = nowMs
            )
            if (!activeNow.muted && cfg.notifyDistinctHaptics) {
                HapticVibrationEngine.startDoorbellCallRinging(appCtx, hapticsEnabled = true)
            }
        }
        activeBurstJobRef.set(job)
        if ((_state.value as? DoorbellCallState.Ringing)?.callId != callId) {
            job.cancel()
        }

        // Open DoorbellCallActivity immediately in parallel while IO finishes (~15ms),
        // claiming single-launch ownership so MainActivity's foreground observer doesn't double-launch.
        if (claimCallActivityLaunch(callId)) {
            runCatching {
                val showIntent = Intent(appCtx, DoorbellCallActivity::class.java).apply {
                    action = IntentSecurityPolicy.ACTION_SHOW_DOORBELL_CALL
                    putExtra(NotificationChannelIds.EXTRA_DOORBELL_CALL_ID, callId)
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP
                    )
                }
                appCtx.startActivity(showIntent)
            }
        }
        return true
    }

    /**
     * Progressive instant-photo doorbell visitor enrichment:
     * 1. Fetches & decrypts the camera's instant hardware alarm snapshot using fast doorbell timeouts.
     * 2. IMMEDIATELY decodes & publishes the crisp visitor photo to `DoorbellCallActivity` (< 15ms) BEFORE
     *    ONNX Face AI (`400–1800ms`), BEFORE AES disk save, and BEFORE notification Binder IPC!
     * 3. Runs On-Device Face AI right after and enriches Name/Role/Match `%` smoothly in-place without photo flicker.
     * 4. Falls back to `enrichFromLiveHeadlessBurst` only when needed & permitted by `DataBudgetDecisions`.
     */
    private fun enrichDoorbellVisitorFastThenBurst(
        appCtx: Context,
        cfg: ServerConfig,
        creds: TuyaCredentials,
        callId: String,
        eventTimestampMs: Long,
        alarmPayload: TuyaAlarmPayload?,
        onServiceBannerChanged: (String?) -> Unit
    ) {
        var resolvedKnownFast = false
        var capturedFastSnapshot = false
        try {
            val instant = TuyaAlarmSnapshotClient.fetchAlarmSnapshotSync(
                creds = creds,
                alarmPayload = alarmPayload,
                expectedEventTsMs = eventTimestampMs,
                preferDoorbellOnly = true,
                allowShadowLookup = true,
                allowCloudCaptureFallback = true,
                fastDoorbellTimeout = true,
                shadowMaxAgeMs = TuyaAlarmSnapshotProtocol.SHADOW_CRON_MAX_AGE_MS,
                allowLogLookup = true
            )
            val stillRinging = (_state.value as? DoorbellCallState.Ringing)?.callId == callId
            if (instant != null && stillRinging) {
                val previewBmp = decodeBoundedPreviewBitmap(instant.jpegBytes, MAX_PREVIEW_DIM_PX)
                if (previewBmp != null && !LocalMediaStore.isBlankBlackBitmap(previewBmp)) {
                    capturedFastSnapshot = true
                    // PHASE 1 (INSTANT): Show the visitor photo on screen RIGHT NOW before ONNX or disk IO!
                    publishDecodedPreviewImmediately(
                        appCtx = appCtx,
                        callId = callId,
                        jpegBytes = instant.jpegBytes,
                        decodedBmp = previewBmp,
                        knownName = null,
                        knownRole = null,
                        knownScorePct = null,
                        isKnown = false,
                        saveToMediaStore = true
                    )

                    // PHASE 2 (BACKGROUND ENRICH): Run ONNX Face AI while user ALREADY sees the visitor photo!
                    val stillRingingForAi = (_state.value as? DoorbellCallState.Ringing)?.callId == callId
                    if (cfg.onDeviceAiEnabled && stillRingingForAi) {
                        val analysis = runCatching {
                            OnDeviceVisionEngine.analyzeInstantAlarmSnapshot(appCtx, instant.jpegBytes)
                        }.getOrNull()
                        val knownName = analysis?.knownName?.takeIf { it.isNotBlank() }
                        if (knownName != null) {
                            resolvedKnownFast = true
                            applyVisitorIdentityOnly(
                                appCtx = appCtx,
                                callId = callId,
                                knownName = knownName,
                                knownRole = analysis.knownRole,
                                knownScorePct = analysis.knownScorePct.takeIf { it > 0 },
                                knownFaceId = analysis.knownFaceId
                            )
                            HeadlessBurstCoordinator.recordInstantAlarmOutcome(
                                summaryLabel = "زائر جرس: $knownName",
                                elapsedMs = instant.elapsedMs
                            )
                        }
                    }
                } else {
                    runCatching { previewBmp?.recycle() }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Instant doorbell snapshot warning: ${LogRedactionPolicy.redact(e.message, 120)}")
        }

        val stillRingingAfterFast = (_state.value as? DoorbellCallState.Ringing)?.callId == callId
        val isCellularNow = NetworkStateMonitor.currentKind(appCtx) == NetworkKind.CELLULAR
        // Skip multi-megabyte headless WebRTC burst when a crisp instant hardware photo was already captured
        // unless user explicitly enabled Background Headless AI and network policy permits it.
        if (!DataBudgetDecisions.shouldRunDoorbellWebRtcFallback(
                capturedFastSnapshot = capturedFastSnapshot,
                resolvedKnownFast = resolvedKnownFast,
                stillRinging = stillRingingAfterFast,
                onDeviceAiEnabled = cfg.onDeviceAiEnabled,
                backgroundHeadlessAiEnabled = cfg.backgroundHeadlessAiEnabled,
                isCellular = isCellularNow,
                allowCellular = cfg.backgroundHeadlessAllowCellular
            )
        ) {
            markPhotoLoadingFinished(appCtx, callId)
            return
        }
        enrichFromLiveHeadlessBurst(
            appCtx = appCtx,
            cfg = cfg,
            creds = creds,
            callId = callId,
            onlyUpdateOnKnownFace = capturedFastSnapshot,
            onServiceBannerChanged = onServiceBannerChanged
        )
    }

    private fun enrichFromLiveHeadlessBurst(
        appCtx: Context,
        cfg: ServerConfig,
        creds: TuyaCredentials,
        callId: String,
        onlyUpdateOnKnownFace: Boolean = false,
        onServiceBannerChanged: (String?) -> Unit
    ) {
        try {
            if (HeadlessBurstCoordinator.isBurstActive() &&
                HeadlessBurstCoordinator.status.value.activeTrigger == BurstTriggerKind.MOTION
            ) {
                HeadlessBurstCoordinator.preemptForForegroundSync(1_200L)
            }
            val stillRinging = (_state.value as? DoorbellCallState.Ringing)?.callId == callId
            if (!stillRinging) return

            HeadlessBurstCoordinator.runBurstSync(
                ctx = appCtx,
                cfg = cfg,
                creds = creds,
                trigger = BurstTriggerKind.DOORBELL,
                doorbellNotifId = null,
                manualTest = false,
                fastDoorbellCallCapture = true,
                onLiveVisitorUpdate = { jpegBytes, knownName, knownRole, knownScorePct, isKnown ->
                    // Never overwrite an already-captured exact-moment doorbell snapshot with an unidentified later frame!
                    if (onlyUpdateOnKnownFace && !isKnown) return@runBurstSync
                    applyCapturedVisitorFrame(
                        appCtx = appCtx,
                        callId = callId,
                        jpegBytes = jpegBytes,
                        knownName = knownName,
                        knownRole = knownRole,
                        knownScorePct = knownScorePct,
                        isKnown = isKnown,
                        saveToMediaStore = true
                    )
                },
                onServiceBannerChanged = onServiceBannerChanged
            )
        } catch (e: Exception) {
            Log.w(TAG, "Live doorbell visitor capture warning: ${LogRedactionPolicy.redact(e.message, 120)}")
        } finally {
            markPhotoLoadingFinished(appCtx, callId)
        }
    }

    private fun applyCapturedVisitorFrame(
        appCtx: Context,
        callId: String,
        jpegBytes: ByteArray,
        knownName: String?,
        knownRole: String?,
        knownScorePct: Int?,
        isKnown: Boolean,
        saveToMediaStore: Boolean = true
    ) {
        val decodedBmp = decodeBoundedPreviewBitmap(jpegBytes, MAX_PREVIEW_DIM_PX) ?: return
        publishDecodedPreviewImmediately(
            appCtx = appCtx,
            callId = callId,
            jpegBytes = jpegBytes,
            decodedBmp = decodedBmp,
            knownName = knownName,
            knownRole = knownRole,
            knownScorePct = knownScorePct,
            isKnown = isKnown,
            saveToMediaStore = saveToMediaStore
        )
    }

    /**
     * Zero-wait photo publisher: pushes `previewRef` + `_state.value` to Compose UI FIRST (0 disk/IPC delay),
     * then asynchronously persists the encrypted snapshot to `LocalMediaStore` and updates the CallStyle avatar.
     */
    private fun publishDecodedPreviewImmediately(
        appCtx: Context,
        callId: String,
        jpegBytes: ByteArray,
        decodedBmp: Bitmap,
        knownName: String?,
        knownRole: String?,
        knownScorePct: Int?,
        isKnown: Boolean,
        saveToMediaStore: Boolean
    ) {
        val updatedRinging: DoorbellCallState.Ringing?
        val allowFsi: Boolean
        var shouldLaunchDiskSave = false
        synchronized(callLock) {
            val cur = _state.value
            if (cur !is DoorbellCallState.Ringing || cur.callId != callId) {
                // Safe to recycle here because decodedBmp was NEVER published to Compose UI
                runCatching { decodedBmp.recycle() }
                return
            }
            val next = DoorbellCallEngine.enrichRinging(
                current = cur,
                callId = callId,
                snapshotUrl = activeSnapshotSavedUrl,
                visitorName = knownName,
                visitorRole = knownRole,
                isKnown = isKnown,
                matchConfidencePct = knownScorePct,
                photoLoading = false,
                incrementPhotoVersion = true
            ) as? DoorbellCallState.Ringing ?: return
            previewRef.set(CachedPreview(callId, next.photoVersion, jpegBytes, decodedBmp))
            _state.value = next
            updatedRinging = next
            allowFsi = activeAllowFullScreen
            if (saveToMediaStore && activeSnapshotSavedUrl == null && !activeSnapshotSaveInFlight) {
                activeSnapshotSaveInFlight = true
                shouldLaunchDiskSave = true
            }
        }

        if (updatedRinging != null) {
            scope.launch {
                val active = _state.value as? DoorbellCallState.Ringing
                if (active == null || active.callId != callId) return@launch
                SmartNotificationCenter.postIncomingDoorbellCallNotification(
                    ctx = appCtx,
                    ringing = active,
                    allowFullScreen = allowFsi,
                    callerAvatar = decodedBmp,
                    silentUpdate = true
                )
            }
        }

        if (shouldLaunchDiskSave) {
            // Upload E2EE SDCP1 visitor photo from PRIMARY so FAMILY_MEMBER doorbell screens show the live photo too!
            val uploadCfg = activeCallConfig
            val uploadEventId = activeRelayEventId
            val shouldUploadRelay = synchronized(callLock) {
                if (uploadCfg != null && uploadCfg.resolvedDeviceRole() == DeviceRole.PRIMARY &&
                    uploadCfg.fcmEnabled && activeRelayPhotoUploadedCallId != callId && uploadEventId.length >= 4
                ) {
                    activeRelayPhotoUploadedCallId = callId
                    true
                } else false
            }
            if (shouldUploadRelay && uploadCfg != null) {
                FcmFamilyKeyManager.uploadEncryptedRelayPhotoAsync(appCtx, uploadCfg, uploadEventId, jpegBytes)
            }
            scope.launch {
                val savedUrl = try {
                    runCatching { LocalMediaStore.saveSnapshotBytes(appCtx, jpegBytes, "doorbell").second }.getOrNull()
                } finally {
                    synchronized(callLock) { activeSnapshotSaveInFlight = false }
                }
                if (savedUrl != null) {
                    var ringEventToUpdate: String? = null
                    synchronized(callLock) {
                        val cur = _state.value
                        if (cur is DoorbellCallState.Ringing && cur.callId == callId) {
                            activeSnapshotSavedUrl = savedUrl
                            ringEventToUpdate = activeRingEventId
                            // Attach savedUrl silently without bumping photoVersion (zero UI flicker)
                            _state.value = cur.copy(snapshotUrl = savedUrl)
                        }
                    }
                    ringEventToUpdate?.let { evId ->
                        runCatching {
                            LocalMediaStore.updateDoorbellEventInPlaceAtomic(
                                ctx = appCtx,
                                eventId = evId,
                                snapshotUrl = savedUrl
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * Enriches an already-visible visitor photo with resolved face identity (Name, Role, Match %)
     * without re-decoding the photo or bumping `photoVersion`.
     */
    private fun applyVisitorIdentityOnly(
        appCtx: Context,
        callId: String,
        knownName: String,
        knownRole: String?,
        knownScorePct: Int?,
        knownFaceId: String? = null
    ) {
        val updated: DoorbellCallState.Ringing?
        val allowFsi: Boolean
        var ringEventToUpdate: String? = null
        synchronized(callLock) {
            val cur = _state.value
            if (cur !is DoorbellCallState.Ringing || cur.callId != callId) return
            val next = DoorbellCallEngine.enrichRinging(
                current = cur,
                callId = callId,
                visitorName = knownName,
                visitorRole = knownRole,
                isKnown = true,
                matchConfidencePct = knownScorePct,
                photoLoading = false,
                incrementPhotoVersion = false
            ) as? DoorbellCallState.Ringing ?: return
            _state.value = next
            updated = next
            allowFsi = activeAllowFullScreen
            activeVisitorFaceId = knownFaceId?.takeIf { it.isNotBlank() } ?: activeVisitorFaceId
            activeVisitorName = knownName.trim()
            activeVisitorRole = knownRole?.trim()?.takeIf { it.isNotEmpty() } ?: activeVisitorRole
            ringEventToUpdate = activeRingEventId
        }
        if (updated != null) {
            scope.launch {
                ringEventToUpdate?.let { evId ->
                    runCatching {
                        LocalMediaStore.updateDoorbellEventInPlaceAtomic(
                            ctx = appCtx,
                            eventId = evId,
                            faceId = knownFaceId,
                            personName = knownName,
                            personRole = knownRole
                        )
                    }
                }
                val active = _state.value as? DoorbellCallState.Ringing
                if (active == null || active.callId != callId) return@launch
                SmartNotificationCenter.postIncomingDoorbellCallNotification(
                    ctx = appCtx,
                    ringing = active,
                    allowFullScreen = allowFsi,
                    callerAvatar = currentPreviewBitmap(callId),
                    silentUpdate = true
                )
            }
        }
    }

    private fun markPhotoLoadingFinished(appCtx: Context, callId: String) {
        val updated: DoorbellCallState.Ringing?
        val allowFsi: Boolean
        synchronized(callLock) {
            val cur = _state.value
            if (cur !is DoorbellCallState.Ringing || cur.callId != callId || !cur.photoLoading) return
            val next = DoorbellCallEngine.enrichRinging(
                current = cur,
                callId = callId,
                photoLoading = false
            ) as? DoorbellCallState.Ringing ?: return
            _state.value = next
            updated = next
            allowFsi = activeAllowFullScreen
        }
        if (updated != null) {
            SmartNotificationCenter.postIncomingDoorbellCallNotification(
                ctx = appCtx,
                ringing = updated,
                allowFullScreen = allowFsi,
                callerAvatar = currentPreviewBitmap(callId),
                silentUpdate = true
            )
        }
    }

    fun muteIfRinging(ctx: Context, callId: String) {
        val appCtx = ctx.applicationContext
        val updated: DoorbellCallState.Ringing?
        val allowFsi: Boolean
        synchronized(callLock) {
            val cur = _state.value
            if (cur !is DoorbellCallState.Ringing || cur.muted) return
            val effectiveId = callId.ifBlank { cur.callId }
            val next = DoorbellCallEngine.setMuted(cur, effectiveId, muted = true) as? DoorbellCallState.Ringing ?: return
            _state.value = next
            updated = next
            allowFsi = activeAllowFullScreen
        }
        if (updated != null) {
            HapticVibrationEngine.stopDoorbellCallRinging(appCtx)
            scope.launch {
                val active = _state.value as? DoorbellCallState.Ringing
                if (active == null || active.callId != updated.callId) return@launch
                SmartNotificationCenter.postIncomingDoorbellCallNotification(
                    ctx = appCtx,
                    ringing = active,
                    allowFullScreen = allowFsi,
                    callerAvatar = currentPreviewBitmap(active.callId),
                    silentUpdate = active.muted
                )
            }
        }
    }

    /**
     * Hardware Volume Up / Volume Down instant mute:
     * Silences ringtone & vibration immediately (via silent CallStyle notification update that strips
     * `FLAG_INSISTENT`) while keeping `DoorbellCallActivity` open and marking `mutedByVolumeKey = true`.
     * Idempotent on subsequent volume presses and guarded against stale/terminated call notifications.
     */
    fun muteByVolumeKey(ctx: Context, callId: String): Boolean {
        val appCtx = ctx.applicationContext
        val updated: DoorbellCallState.Ringing?
        val wasAlreadyMuted: Boolean
        val allowFsi: Boolean
        synchronized(callLock) {
            val cur = _state.value
            if (cur !is DoorbellCallState.Ringing) return false
            wasAlreadyMuted = cur.muted
            val effectiveId = callId.ifBlank { cur.callId }
            if (cur.callId != effectiveId) return false
            if (cur.muted && cur.mutedByVolumeKey) return true
            val next = DoorbellCallEngine.muteByVolumeKey(cur, effectiveId) as? DoorbellCallState.Ringing ?: return false
            if (next === cur || !next.muted) return false
            _state.value = next
            updated = next
            allowFsi = activeAllowFullScreen
        }
        if (updated != null && !wasAlreadyMuted) {
            HapticVibrationEngine.stopDoorbellCallRinging(appCtx)
            scope.launch {
                val active = _state.value as? DoorbellCallState.Ringing
                if (active == null || active.callId != updated.callId) return@launch
                SmartNotificationCenter.postIncomingDoorbellCallNotification(
                    ctx = appCtx,
                    ringing = active,
                    allowFullScreen = allowFsi,
                    callerAvatar = currentPreviewBitmap(active.callId),
                    silentUpdate = true
                )
            }
        }
        return true
    }

    fun toggleMute(ctx: Context, callId: String) {
        val appCtx = ctx.applicationContext
        val updated: DoorbellCallState.Ringing?
        val allowFsi: Boolean
        var cancelOrphaned = false
        synchronized(callLock) {
            val cur = _state.value
            if (cur !is DoorbellCallState.Ringing) {
                // Process restarted while FLAG_INSISTENT notification remained alive -> cancel so audio stops!
                cancelOrphaned = true
                updated = null
                allowFsi = false
            } else {
                val effectiveId = callId.ifBlank { cur.callId }
                val next = DoorbellCallEngine.toggleMute(cur, effectiveId) as? DoorbellCallState.Ringing
                if (next != null) {
                    _state.value = next
                    updated = next
                    allowFsi = activeAllowFullScreen
                } else {
                    cancelOrphaned = true
                    updated = null
                    allowFsi = false
                }
            }
        }
        if (cancelOrphaned) {
            SmartNotificationCenter.cancelIncomingDoorbellCallNotification(appCtx)
            return
        }
        if (updated != null) {
            if (updated.muted) {
                HapticVibrationEngine.stopDoorbellCallRinging(appCtx)
            } else if (activeCallConfig?.notifyDistinctHaptics != false) {
                HapticVibrationEngine.startDoorbellCallRinging(appCtx, hapticsEnabled = true)
            }
            scope.launch {
                val active = _state.value as? DoorbellCallState.Ringing
                if (active == null || active.callId != updated.callId) return@launch
                SmartNotificationCenter.postIncomingDoorbellCallNotification(
                    ctx = appCtx,
                    ringing = active,
                    allowFullScreen = allowFsi,
                    callerAvatar = currentPreviewBitmap(active.callId),
                    silentUpdate = active.muted
                )
            }
        }
    }

    /**
     * Marks an active call as Answered (stops ringing, cancels notification, cancels/preempts background burst),
     * clears preview memory, and records a verified handoff token for `MainActivity`.
     */
    fun answerCall(ctx: Context, callId: String): Boolean {
        val appCtx = ctx.applicationContext
        val nowMs = System.currentTimeMillis()
        var wasSimulated = false
        synchronized(callLock) {
            val cur = _state.value
            if (cur is DoorbellCallState.Ringing) {
                val effectiveCallId = callId.ifBlank { cur.callId }
                if (cur.callId == effectiveCallId) {
                    wasSimulated = cur.isSimulated
                    _state.value = DoorbellCallEngine.answer(cur, effectiveCallId, nowMs)
                    pendingAnswerHandoff = PendingAnsweredHandoff(effectiveCallId, wasSimulated, nowMs)
                }
            }
            previewRef.set(null)
            activeBurstJobRef.getAndSet(null)?.cancel()
        }
        cancelAutoTimeout()
        SmartNotificationCenter.cancelIncomingDoorbellCallNotification(appCtx)
        if (!wasSimulated) {
            scope.launch { HeadlessBurstCoordinator.preemptForForegroundSync(1_200L) }
        }
        return wasSimulated
    }

    /**
     * Stops ringing & background burst immediately when `MainActivity` receives `ACTION_ANSWER_DOORBELL_CALL`
     * while `AppLockOverlay` is still locked — keeping the verified handoff token alive until the user unlocks!
     */
    fun silencePendingUnlock(ctx: Context, callId: String) {
        val appCtx = ctx.applicationContext
        val nowMs = System.currentTimeMillis()
        var shouldPreempt = false
        synchronized(callLock) {
            val cur = _state.value
            if (cur is DoorbellCallState.Ringing && cur.callId == callId) {
                val sim = cur.isSimulated
                _state.value = DoorbellCallEngine.answer(cur, callId, nowMs)
                pendingAnswerHandoff = PendingAnsweredHandoff(callId, sim, nowMs)
                previewRef.set(null)
                activeBurstJobRef.getAndSet(null)?.cancel()
                shouldPreempt = !sim
            }
        }
        cancelAutoTimeout()
        SmartNotificationCenter.cancelIncomingDoorbellCallNotification(appCtx)
        if (shouldPreempt) {
            scope.launch { HeadlessBurstCoordinator.preemptForForegroundSync(1_200L) }
        }
    }

    /**
     * Called strictly by `MainActivity` after validating `ACTION_ANSWER_DOORBELL_CALL` AND confirming `!appIsLocked`.
     * Prevents spoofed external Intents from activating the camera by requiring a minted random `callId`
     * belonging to a currently Ringing or recently Answered call.
     */
    fun consumeAnsweredLiveStart(ctx: Context, callId: String): DoorbellAnswerResolution {
        val appCtx = ctx.applicationContext
        val nowMs = System.currentTimeMillis()
        val resolution: DoorbellAnswerResolution
        synchronized(callLock) {
            val cur = _state.value
            if (cur is DoorbellCallState.Ringing && cur.callId == callId) {
                val sim = cur.isSimulated
                _state.value = DoorbellCallEngine.answer(cur, callId, nowMs)
                pendingAnswerHandoff = null
                previewRef.set(null)
                activeBurstJobRef.getAndSet(null)?.cancel()
                resolution = if (sim) DoorbellAnswerResolution.SIMULATED_STANDBY_ONLY else DoorbellAnswerResolution.START_LIVE_CAMERA
            } else {
                val pending = pendingAnswerHandoff
                if (pending != null && pending.callId == callId && (nowMs - pending.createdAtMs) <= ANSWER_HANDOFF_TTL_MS) {
                    pendingAnswerHandoff = null
                    resolution = if (pending.isSimulated) {
                        DoorbellAnswerResolution.SIMULATED_STANDBY_ONLY
                    } else {
                        DoorbellAnswerResolution.START_LIVE_CAMERA
                    }
                } else {
                    resolution = DoorbellAnswerResolution.IGNORED_UNKNOWN_CALL
                }
            }
        }
        if (resolution != DoorbellAnswerResolution.IGNORED_UNKNOWN_CALL) {
            cancelAutoTimeout()
            SmartNotificationCenter.cancelIncomingDoorbellCallNotification(appCtx)
            if (resolution == DoorbellAnswerResolution.START_LIVE_CAMERA) {
                scope.launch { HeadlessBurstCoordinator.preemptForForegroundSync(1_200L) }
            }
        }
        return resolution
    }

    fun declineCall(ctx: Context, callId: String) {
        val appCtx = ctx.applicationContext
        val nowMs = System.currentTimeMillis()
        var shouldSaveSnapshot = false
        var isSimulated = false
        var snapBytes: ByteArray? = null
        var ringEventId: String? = null
        var savedSnapUrl: String? = null
        var visFaceId: String? = null
        var visName: String? = null
        var visRole: String? = null
        synchronized(callLock) {
            val cur = _state.value
            if (cur is DoorbellCallState.Ringing) {
                val effectiveId = callId.ifBlank { cur.callId }
                if (cur.callId == effectiveId) {
                    isSimulated = cur.isSimulated
                    _state.value = DoorbellCallEngine.decline(cur, effectiveId, nowMs)
                    ringEventId = activeRingEventId
                    savedSnapUrl = activeSnapshotSavedUrl ?: cur.snapshotUrl
                    visFaceId = activeVisitorFaceId
                    visName = activeVisitorName ?: cur.visitorName
                    visRole = activeVisitorRole ?: cur.visitorRole
                    activeRingEventId = null
                    if (!isSimulated && activeSnapshotSavedUrl == null && !activeSnapshotSaveInFlight) {
                        snapBytes = previewRef.get()?.takeIf { it.callId == effectiveId }?.jpegBytes
                        shouldSaveSnapshot = snapBytes != null
                    }
                }
            }
            previewRef.set(null)
            activeBurstJobRef.getAndSet(null)?.cancel()
        }
        cancelAutoTimeout()
        SmartNotificationCenter.cancelIncomingDoorbellCallNotification(appCtx)
        val bytesToSave = snapBytes
        scope.launch {
            if (!isSimulated) {
                HeadlessBurstCoordinator.preemptForForegroundSync(1_000L)
                val finalSnapUrl = if (shouldSaveSnapshot && bytesToSave != null) {
                    runCatching { LocalMediaStore.saveSnapshotBytes(appCtx, bytesToSave, "doorbell").second }.getOrNull()
                } else {
                    savedSnapUrl
                }
                if (!ringEventId.isNullOrBlank()) {
                    runCatching {
                        LocalMediaStore.updateDoorbellEventInPlaceAtomic(
                            ctx = appCtx,
                            eventId = ringEventId,
                            newTitle = "تم رفض مكالمة الجرس",
                            newDetails = if (finalSnapUrl != null) "حُفظت لقطة الزائر" else "تم رفض المكالمة",
                            snapshotUrl = finalSnapUrl,
                            faceId = visFaceId,
                            personName = visName,
                            personRole = visRole
                        )
                    }
                } else if (finalSnapUrl != null) {
                    runCatching {
                        LocalMediaStore.pushEvent(
                            appCtx, "doorbell_ring", "info",
                            "تم رفض مكالمة الجرس", "حُفظت لقطة الزائر",
                            snapshotUrl = finalSnapUrl,
                            faceId = visFaceId,
                            personName = visName,
                            personRole = visRole
                        )
                    }
                }
            }
        }
    }

    /**
     * Strict Rule #5 Gate-Protected Door Open from the Incoming Call Screen:
     * NEVER bypasses `DoorSecurityGate` or `AppLockManager.requireAuthForDoorOpen`!
     * - Mutes ringing on handoff so audio does not blare during authentication.
     * - Falls back cleanly to BAL-safe confirmation notification if `startActivity` fails.
     */
    fun requestDoorOpenFromCall(
        activity: Activity,
        callId: String,
        onResult: (ok: Boolean, message: String) -> Unit
    ) {
        val appCtx = activity.applicationContext
        val cur = _state.value as? DoorbellCallState.Ringing
        if (cur == null || cur.callId != callId) {
            onResult(false, "انتهت المكالمة")
            return
        }
        if (cur.isSimulated) {
            AppLockManager.onAppForegrounded(appCtx)
            val cfgFast = AppPrefs.loadFastUiOnly(appCtx)
            val reason = DoorSecurityGate.confirmationReasonOrNull(appCtx, cfgFast)
            val msg = if (reason != null) {
                "وضع التجربة: بوابة الأمان فعّالة (يتطلب التحقق قبل فتح الباب)"
            } else {
                "وضع التجربة: أُنهيت المعاينة — لن يُفتح الباب الحقيقي"
            }
            if (reason == null) {
                dismissActiveCallOnDoorOpened(appCtx, callId)
            }
            onResult(reason == null, msg)
            return
        }

        AppLockManager.onAppForegrounded(appCtx)
        val cfgFast = AppPrefs.loadFastUiOnly(appCtx)
        val confirmReason = DoorSecurityGate.confirmationReasonOrNull(appCtx, cfgFast)
        if (confirmReason != null) {
            muteIfRinging(appCtx, callId)
            val confirmIntent = DoorSecurityGate.buildConfirmDoorIntent(appCtx, confirmReason)
            val km = appCtx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && km?.isKeyguardLocked == true) {
                km.requestDismissKeyguard(activity, object : KeyguardManager.KeyguardDismissCallback() {
                    override fun onDismissSucceeded() {
                        val launched = runCatching {
                            activity.startActivity(confirmIntent)
                            true
                        }.getOrDefault(false)
                        if (!launched) {
                            DoorSecurityGate.postBalSafeConfirmNotification(
                                appCtx,
                                confirmReason,
                                "أكمل تأكيد فتح باب المنزل بأمان داخل التطبيق"
                            )
                        }
                        onResult(false, "أكمل تأكيد فتح الباب بأمان داخل التطبيق")
                    }

                    override fun onDismissCancelled() {
                        onResult(false, "تم إلغاء فتح القفل — بقي الباب مغلقاً بأمان")
                    }

                    override fun onDismissError() {
                        DoorSecurityGate.postBalSafeConfirmNotification(
                            appCtx,
                            confirmReason,
                            "افتح القفل لتأكيد فتح باب المنزل بأمان"
                        )
                        onResult(false, "افتح قفل الهاتف أولاً لتأكيد فتح الباب")
                    }
                })
            } else {
                val launched = runCatching {
                    activity.startActivity(confirmIntent)
                    true
                }.getOrDefault(false)
                if (!launched) {
                    DoorSecurityGate.postBalSafeConfirmNotification(
                        appCtx,
                        confirmReason,
                        "أكّد فتح باب المنزل بأمان داخل التطبيق"
                    )
                }
                val promptMsg = when (confirmReason) {
                    DoorSecurityGate.REASON_APP_LOCK -> "يلزم التحقق بالبصمة أو رمز PIN لفتح الباب"
                    DoorSecurityGate.REASON_CELLULAR -> "يلزم التأكيد لفتح الباب عبر 4G/5G"
                    else -> "أكّد فتح الباب من الشاشة الآمنة داخل التطبيق"
                }
                onResult(false, promptMsg)
            }
            return
        }

        if (!DoorSecurityGate.tryAcquireDoorCommand()) {
            onResult(false, "أمر فتح الباب قيد التنفيذ...")
            return
        }
        scope.launch {
            try {
                val fullCfg = AppPrefs.load(appCtx)
                AppLockManager.onAppForegrounded(appCtx)
                val recheck = DoorSecurityGate.confirmationReasonOrNull(appCtx, fullCfg)
                if (recheck != null) {
                    DoorSecurityGate.postBalSafeConfirmNotification(
                        appCtx,
                        recheck,
                        "يلزم التأكيد لفتح باب المنزل بأمان"
                    )
                    onResult(false, "يلزم تأكيد فتح الباب داخل التطبيق")
                    return@launch
                }
                val (ok, msg) = DoorRepository.openDoor(appCtx, fullCfg)
                if (ok) {
                    // Guarantee immediate call dismissal even if openDoorSync didn't match an edge state
                    dismissActiveCallOnDoorOpened(appCtx, callId)
                    onResult(true, "تم فتح الباب وإنهاء المكالمة")
                } else {
                    onResult(false, msg)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Door open from call warning: ${LogRedactionPolicy.redact(e.message, 120)}")
                onResult(false, "تعذر إرسال أمر فتح الباب")
            } finally {
                DoorSecurityGate.releaseDoorCommand()
            }
        }
    }

    // ==================== DoorbellCallActionHandler ====================
    override fun onDeclineFromNotification(ctx: Context, callId: String) {
        declineCall(ctx, callId)
    }

    override fun onMuteFromNotification(ctx: Context, callId: String) {
        toggleMute(ctx, callId)
    }

    override fun onDismissedFromNotification(ctx: Context, callId: String) {
        declineCall(ctx, callId)
    }

    private fun scheduleAutoTimeout(appCtx: Context, callId: String, timeoutSeconds: Int) {
        cancelAutoTimeout()
        val delayMs = DoorbellCallEngine.timeoutMillis(timeoutSeconds)
        val future = timerScheduler.schedule({
            val timedOut: DoorbellCallState.TimedOut?
            val ringEventId: String?
            val origTsMs: Long
            val visFaceId: String?
            val visName: String?
            val visRole: String?
            val snapUrl: String?
            val snapBytes: ByteArray?
            val cfgSnap: ServerConfig?
            synchronized(callLock) {
                val cur = _state.value
                if (cur is DoorbellCallState.Ringing && cur.callId == callId) {
                    val next = DoorbellCallEngine.timeout(cur, callId, System.currentTimeMillis())
                    _state.value = next
                    timedOut = next as? DoorbellCallState.TimedOut
                    ringEventId = activeRingEventId
                    origTsMs = activeRingOriginalTsMs.takeIf { it > 0L } ?: cur.startedAtMs
                    visFaceId = activeVisitorFaceId
                    visName = activeVisitorName ?: cur.visitorName
                    visRole = activeVisitorRole ?: cur.visitorRole
                    snapUrl = activeSnapshotSavedUrl ?: cur.snapshotUrl
                    snapBytes = previewRef.get()?.takeIf { it.callId == callId }?.jpegBytes
                    cfgSnap = activeCallConfig
                    activeRingEventId = null
                    previewRef.set(null)
                    activeBurstJobRef.getAndSet(null)?.cancel()
                } else {
                    timedOut = null
                    ringEventId = null
                    origTsMs = 0L
                    visFaceId = null
                    visName = null
                    visRole = null
                    snapUrl = null
                    snapBytes = null
                    cfgSnap = null
                }
            }
            if (timedOut != null) {
                SmartNotificationCenter.cancelIncomingDoorbellCallNotification(appCtx)
                if (!timedOut.isSimulated) {
                    scope.launch {
                        HeadlessBurstCoordinator.preemptForForegroundSync(1_000L)
                        val finalSnapUrl = snapUrl ?: snapBytes?.let { bytes ->
                            runCatching { LocalMediaStore.saveSnapshotBytes(appCtx, bytes, "doorbell").second }.getOrNull()
                        }
                        val cleanName = visName?.trim()?.takeIf { it.isNotEmpty() }
                        val title = if (cleanName != null) "رنة جرس فائتة — $cleanName" else "رنة جرس فائتة"
                        val details = MissedDoorbellReason.UNANSWERED_TIMEOUT.detailsAr
                        val updatedExisting = if (!ringEventId.isNullOrBlank()) {
                            runCatching {
                                LocalMediaStore.updateDoorbellEventInPlaceAtomic(
                                    ctx = appCtx,
                                    eventId = ringEventId,
                                    newKind = "doorbell_missed",
                                    newSeverity = "warning",
                                    newTitle = title,
                                    newDetails = details,
                                    snapshotUrl = finalSnapUrl,
                                    faceId = visFaceId,
                                    personName = cleanName,
                                    personRole = visRole
                                )
                            }.getOrNull()
                        } else null
                        if (updatedExisting == null) {
                            runCatching {
                                LocalMediaStore.recordMissedDoorbellEventAtomic(
                                    ctx = appCtx,
                                    originalTimestampMs = origTsMs,
                                    title = title,
                                    details = details,
                                    snapshotUrl = finalSnapUrl,
                                    faceId = visFaceId,
                                    personName = cleanName,
                                    personRole = visRole
                                )
                            }
                        }
                        val epochSec = origTsMs / 1_000L
                        SmartNotificationCenter.dispatchSync(
                            ctx = appCtx,
                            payload = NotificationEventPayload(
                                kind = "doorbell_missed",
                                severity = "warning",
                                title = title,
                                details = details,
                                personName = cleanName,
                                personRole = visRole,
                                snapshotUrl = finalSnapUrl,
                                inlineJpegBytes = snapBytes,
                                timestampText = TimeFormatters.format12HourShort("", epochSec),
                                epochSec = epochSec
                            ),
                            cfgOverride = cfgSnap,
                            bypassCooldown = true
                        )
                    }
                }
            }
        }, delayMs, TimeUnit.MILLISECONDS)
        timeoutFutureRef.set(future)
    }

    private fun cancelAutoTimeout() {
        timeoutFutureRef.getAndSet(null)?.cancel(false)
    }

    private fun decodeBoundedPreviewBitmap(jpegBytes: ByteArray, maxDim: Int): Bitmap? {
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, bounds)
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) return null
            var sample = 1
            while ((w / sample) > maxDim * 2 || (h / sample) > maxDim * 2) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                // Opaque camera JPEGs need zero alpha: RGB_565 decodes ~2x faster and halves GPU upload + RAM!
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts)
        }.getOrNull()
    }
}
