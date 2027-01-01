package com.example.smartdoorcam

import java.net.URI
import java.util.Locale

/**
 * Source of an incoming doorbell trigger so the UI and dedup engine can distinguish
 * 1–2s instant Pulsar push, 15s Tuya Cloud shadow fallback, local PC SSE, and manual test mode.
 */
enum class DoorbellTriggerSource {
    PULSAR_INSTANT,
    CLOUD_POLL,
    PC_SERVER_SSE,
    FCM_WAKE,
    SIMULATED_TEST
}

/**
 * Classified business event decoded from a decrypted Tuya Pulsar Message Service payload.
 */
enum class PulsarEventKind {
    DOORBELL,
    MOTION,
    OTHER
}

data class ParsedPulsarEvent(
    val kind: PulsarEventKind,
    val deviceId: String,
    val eventCode: String,
    val eventId: String,
    val eventTimestampMs: Long,
    val snapshotHint: String? = null,
    val alarmPayload: TuyaAlarmPayload? = null
)

/**
 * Immutable pure-Kotlin Doorbell Incoming Call state machine (zero Android framework imports).
 */
sealed class DoorbellCallState {
    data object Idle : DoorbellCallState()

    data class Ringing(
        val callId: String,
        val startedAtMs: Long,
        val timeoutSeconds: Int = DoorbellCallEngine.DEFAULT_TIMEOUT_SECONDS,
        val source: DoorbellTriggerSource = DoorbellTriggerSource.CLOUD_POLL,
        val photoLoading: Boolean = true,
        val snapshotUrl: String? = null,
        val photoVersion: Long = 0L,
        val visitorName: String? = null,
        val visitorRole: String? = null,
        val matchConfidencePct: Int? = null,
        val isKnown: Boolean = false,
        val isSimulated: Boolean = false,
        val muted: Boolean = false,
        val mutedByVolumeKey: Boolean = false
    ) : DoorbellCallState()

    data class Answered(
        val callId: String,
        val endedAtMs: Long,
        val source: DoorbellTriggerSource,
        val visitorName: String? = null,
        val snapshotUrl: String? = null,
        val isSimulated: Boolean = false
    ) : DoorbellCallState()

    data class Declined(
        val callId: String,
        val endedAtMs: Long,
        val source: DoorbellTriggerSource,
        val visitorName: String? = null,
        val snapshotUrl: String? = null,
        val isSimulated: Boolean = false
    ) : DoorbellCallState()

    data class TimedOut(
        val callId: String,
        val endedAtMs: Long,
        val source: DoorbellTriggerSource,
        val visitorName: String? = null,
        val snapshotUrl: String? = null,
        val isSimulated: Boolean = false
    ) : DoorbellCallState()

    data class Ended(
        val callId: String,
        val endedAtMs: Long,
        val reason: String = ""
    ) : DoorbellCallState()
}

enum class DoorbellDedupReason {
    ACCEPTED,
    DUPLICATE_ACTIVE_CALL,
    DUPLICATE_EVENT_ID,
    DUPLICATE_TIMESTAMP,
    COOLDOWN_ACTIVE
}

data class DoorbellDedupDecision(
    val accepted: Boolean,
    val reason: DoorbellDedupReason
)

enum class DoorbellFreshness {
    LIVE_NOW,
    STALE_MISSED
}

enum class MissedDoorbellReason(val detailsAr: String) {
    OFFLINE_OR_DELAYED("فاتت أثناء عدم الاتصال"),
    UNANSWERED_TIMEOUT("لم يتم الرد على الجرس")
}

/**
 * Snapshot of deduplication history kept pure so both JVM tests and Android runtime
 * share identical cross-source deduplication behavior (Pulsar vs Cloud Poll vs retries).
 */
data class DoorbellDedupSnapshot(
    val lastAcceptedWallMs: Long = 0L,
    val lastAcceptedEventTsMs: Long = 0L,
    val recentEventIds: List<String> = emptyList()
)

data class CircularDragEvaluation(
    val clampedDx: Float,
    val clampedDy: Float,
    val progress: Float,
    val thresholdReached: Boolean
)

/**
 * Pure-Kotlin, zero-Android-dependency Doorbell Incoming Call engine:
 * - State transitions (`Idle` <-> `Ringing` -> `Answered` / `Declined` / `TimedOut` / `Ended`)
 * - Configurable ring timeout clamped strictly to 35..45s (default 40s)
 * - Samsung One UI 360-degree circular drag threshold math & hardware volume-key mute policy
 * - Privacy-by-default post-answer microphone mute invariant (`ANSWER_STARTS_MIC_MUTED = true`)
 * - Cross-source deduplication between 1–2s Tuya Pulsar push and 15s Tuya Cloud shadow fallback
 * - Strict depth-bounded JSON parser & allowlisted classifier for decrypted Tuya Pulsar payloads
 * - Zero-emoji Arabic display helpers for incoming call screen & CallStyle notifications
 */
object DoorbellCallEngine {
    const val MIN_TIMEOUT_SECONDS = 35
    const val DEFAULT_TIMEOUT_SECONDS = 40
    const val MAX_TIMEOUT_SECONDS = 45

    const val SAMSUNG_DRAG_TRIGGER_THRESHOLD = 0.82f
    const val DOOR_OPEN_HOLD_MS = 650L
    const val ANSWER_STARTS_MIC_MUTED = true

    const val RING_COOLDOWN_MS = 20_000L
    const val EVENT_TS_DEDUP_WINDOW_MS = 25_000L
    const val LIVE_RING_MAX_AGE_MS = 45_000L
    internal const val MAX_RECENT_EVENT_IDS = 32
    internal const val MAX_JSON_DEPTH = 64
    internal const val MAX_JSON_CHARS = 256 * 1024
    private val MISSED_RING_ID_TS_RE = Regex("""(?:^|_)(?:cf_)?mr_(\d{10,13})(?:$|[^0-9])""")

    // Explicit trigger allowlists ONLY — never match configuration DPs like doorbell_volume or motion_sensitivity!
    private val DOORBELL_CODES = setOf(
        "ipc_doorbell",
        "doorbell_pic",
        "doorbell_active",
        "doorbell_ring",
        "doorbell_ring_exist",
        "doorbell_press",
        "doorbell_call"
    )

    private val MOTION_CODES = setOf(
        "motion_switch",
        "ipc_motion",
        "pir",
        "pir_state",
        "movement_detect_pic",
        "human_detect",
        "person_detect",
        "alarm_message"
    )

    private val DOORBELL_WORD_RE = Regex("""(?i)(?:^|[^a-z0-9])(ipc_doorbell|doorbell_ring|doorbell|ring)(?:$|[^a-z0-9])""")
    private val IPV4_RE = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")

    fun clampTimeoutSeconds(seconds: Int): Int =
        seconds.coerceIn(MIN_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS)

    fun timeoutMillis(seconds: Int): Long =
        clampTimeoutSeconds(seconds) * 1_000L

    fun elapsedSeconds(ringing: DoorbellCallState.Ringing, nowMs: Long): Int {
        val deltaSec = (nowMs - ringing.startedAtMs).coerceAtLeast(0L) / 1_000L
        return deltaSec.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    fun remainingSeconds(ringing: DoorbellCallState.Ringing, nowMs: Long): Int {
        val total = clampTimeoutSeconds(ringing.timeoutSeconds)
        val elapsed = elapsedSeconds(ringing, nowMs)
        return (total - elapsed).coerceAtLeast(0)
    }

    fun isTimedOut(ringing: DoorbellCallState.Ringing, nowMs: Long): Boolean {
        val totalMs = timeoutMillis(ringing.timeoutSeconds)
        return (nowMs - ringing.startedAtMs) >= totalMs
    }

    fun formatCallTimer(elapsedSec: Int): String {
        val clamped = elapsedSec.coerceAtLeast(0)
        val mins = clamped / 60
        val secs = clamped % 60
        return String.format(Locale.US, "%02d:%02d", mins, secs)
    }

    fun sourceArabicLabel(source: DoorbellTriggerSource): String = when (source) {
        DoorbellTriggerSource.PULSAR_INSTANT -> "استقبال فوري"
        DoorbellTriggerSource.CLOUD_POLL -> "سحابة"
        DoorbellTriggerSource.PC_SERVER_SSE -> "خادم محلي"
        DoorbellTriggerSource.FCM_WAKE -> "إشعار عائلي مشفّر"
        DoorbellTriggerSource.SIMULATED_TEST -> "معاينة تجريبية"
    }

    fun visitorDisplayName(ringing: DoorbellCallState.Ringing): String {
        val cleanName = ringing.visitorName?.trim().orEmpty()
        return when {
            ringing.isKnown && cleanName.isNotEmpty() -> cleanName
            ringing.photoLoading -> "جاري التعرف على الزائر..."
            cleanName.isNotEmpty() -> cleanName
            else -> "زائر مجهول"
        }
    }

    fun visitorRoleBadge(ringing: DoorbellCallState.Ringing): String {
        val cleanRole = ringing.visitorRole?.trim().orEmpty()
        return when {
            ringing.isKnown && cleanRole.isNotEmpty() -> cleanRole
            ringing.isKnown -> "شخص معروف"
            ringing.photoLoading -> "جاري التقاط الصورة"
            else -> "زائر غير مسجل"
        }
    }

    /**
     * Pure 360-degree circular drag physics math matching Samsung One UI incoming call rings:
     * - Clamps raw drag displacement `(dx, dy)` smoothly onto the outer ring radius `maxRadiusPx`.
     * - Computes normalized radial progress in `0f..1f`.
     * - Triggers action ONLY when `progress >= triggerThreshold` (default `0.82f`), guarding against accidental taps.
     */
    fun evaluateCircularDrag(
        dx: Float,
        dy: Float,
        maxRadiusPx: Float,
        triggerThreshold: Float = SAMSUNG_DRAG_TRIGGER_THRESHOLD
    ): CircularDragEvaluation {
        if (!dx.isFinite() || !dy.isFinite() || !maxRadiusPx.isFinite() || maxRadiusPx <= 0f) {
            return CircularDragEvaluation(0f, 0f, 0f, false)
        }
        val dist = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (!dist.isFinite() || dist <= 0f) {
            return CircularDragEvaluation(0f, 0f, 0f, false)
        }
        val scale = if (dist > maxRadiusPx) maxRadiusPx / dist else 1f
        val clampedDx = dx * scale
        val clampedDy = dy * scale
        val progress = (dist / maxRadiusPx).coerceIn(0f, 1f)
        val safeThreshold = if (triggerThreshold.isFinite()) triggerThreshold.coerceIn(0.5f, 1.0f) else SAMSUNG_DRAG_TRIGGER_THRESHOLD
        return CircularDragEvaluation(
            clampedDx = clampedDx,
            clampedDy = clampedDy,
            progress = progress,
            thresholdReached = progress >= safeThreshold
        )
    }

    /**
     * Hardware Volume Up / Volume Down keys MUST intercept and silence ringing without altering OS media volume
     * or dismissing the call screen whenever the doorbell call is actively ringing.
     */
    fun shouldInterceptVolumeKey(state: DoorbellCallState): Boolean =
        state is DoorbellCallState.Ringing

    /**
     * Privacy-by-default invariant: answering a doorbell call NEVER opens the home microphone automatically.
     * Even if a caller/intent omits or overrides an extra, the live session starts strictly muted until manual tap.
     */
    @Suppress("UNUSED_PARAMETER")
    fun resolvePostAnswerMicMuted(requestedStartMutedExtra: Boolean? = null): Boolean =
        ANSWER_STARTS_MIC_MUTED

    /**
     * Evaluates whether a new incoming doorbell trigger should initiate a call or be deduplicated.
     * Returns both the decision and the updated [DoorbellDedupSnapshot] (unchanged if rejected).
     */
    fun evaluateAndRecordTrigger(
        currentState: DoorbellCallState,
        history: DoorbellDedupSnapshot,
        source: DoorbellTriggerSource,
        nowMs: Long,
        eventId: String? = null,
        eventTimestampMs: Long = 0L,
        cooldownMs: Long = RING_COOLDOWN_MS
    ): Pair<DoorbellDedupDecision, DoorbellDedupSnapshot> {
        if (currentState is DoorbellCallState.Ringing) {
            return DoorbellDedupDecision(false, DoorbellDedupReason.DUPLICATE_ACTIVE_CALL) to history
        }

        // Manual local simulator bypasses real-event cooldowns/timestamp dedup when no call is active.
        if (source == DoorbellTriggerSource.SIMULATED_TEST) {
            return DoorbellDedupDecision(true, DoorbellDedupReason.ACCEPTED) to history
        }

        val cleanId = eventId?.trim().orEmpty()
        if (cleanId.isNotEmpty() && cleanId in history.recentEventIds) {
            return DoorbellDedupDecision(false, DoorbellDedupReason.DUPLICATE_EVENT_ID) to history
        }

        val normalizedEventTs = normalizeEpochMillis(eventTimestampMs)
        if (normalizedEventTs > 0L && history.lastAcceptedEventTsMs > 0L) {
            if (normalizedEventTs <= history.lastAcceptedEventTsMs ||
                (normalizedEventTs - history.lastAcceptedEventTsMs) < EVENT_TS_DEDUP_WINDOW_MS
            ) {
                return DoorbellDedupDecision(false, DoorbellDedupReason.DUPLICATE_TIMESTAMP) to history
            }
        }

        val effectiveCooldown = cooldownMs.coerceAtLeast(0L)
        val wallElapsed = nowMs - history.lastAcceptedWallMs
        // Guard against backward NTP/manual wall-clock steps (negative elapsed must not lock out calls!)
        if (history.lastAcceptedWallMs > 0L && wallElapsed in 0L until effectiveCooldown) {
            return DoorbellDedupDecision(false, DoorbellDedupReason.COOLDOWN_ACTIVE) to history
        }

        val nextIds = if (cleanId.isNotEmpty()) {
            (history.recentEventIds + cleanId).takeLast(MAX_RECENT_EVENT_IDS)
        } else {
            history.recentEventIds
        }
        val nextEventTs = maxOf(history.lastAcceptedEventTsMs, normalizedEventTs)
        val updated = DoorbellDedupSnapshot(
            lastAcceptedWallMs = nowMs,
            lastAcceptedEventTsMs = nextEventTs,
            recentEventIds = nextIds
        )
        return DoorbellDedupDecision(true, DoorbellDedupReason.ACCEPTED) to updated
    }

    fun startRinging(
        callId: String,
        startedAtMs: Long,
        timeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS,
        source: DoorbellTriggerSource = DoorbellTriggerSource.CLOUD_POLL,
        initialSnapshotUrl: String? = null,
        isSimulated: Boolean = (source == DoorbellTriggerSource.SIMULATED_TEST)
    ): DoorbellCallState.Ringing {
        val cleanSnap = initialSnapshotUrl?.trim()?.takeIf { it.isNotEmpty() }
        return DoorbellCallState.Ringing(
            callId = callId,
            startedAtMs = startedAtMs,
            timeoutSeconds = clampTimeoutSeconds(timeoutSeconds),
            source = source,
            photoLoading = cleanSnap == null,
            snapshotUrl = cleanSnap,
            photoVersion = if (cleanSnap != null) 1L else 0L,
            isSimulated = isSimulated,
            muted = false
        )
    }

    /**
     * Resolves a guaranteed high-contrast ARGB text/icon color for the 3rd custom CallStyle action
     * ("كتم" / "صوت") across all OEM notification templates:
     * - Samsung One UI (and similar OEM skins) paint the 3rd CallStyle pill solid white (#FFFFFF)
     *   even in Dark Mode while inheriting white default button text -> invisible white-on-white unless
     *   overridden via explicit dark `ForegroundColorSpan` (#111827 = 17.7:1 contrast).
     * - Light Mode on all devices also receives crisp deep charcoal (#111827).
     * - Stock AOSP/Pixel Dark Mode (dark neutral pill) receives crisp light slate (#F8FAFC).
     */
    fun resolveCallStyleMuteActionTextColor(
        manufacturer: String,
        isNightMode: Boolean
    ): Int {
        val m = manufacturer.trim().lowercase(Locale.US)
        val usesLightThirdPillInDark =
            m.contains("samsung") ||
                m.contains("xiaomi") ||
                m.contains("redmi") ||
                m.contains("poco") ||
                m.contains("oppo") ||
                m.contains("realme") ||
                m.contains("oneplus") ||
                m.contains("vivo") ||
                m.contains("huawei") ||
                m.contains("honor")
        return if (!isNightMode || usesLightThirdPillInDark) {
            0xFF111827.toInt()
        } else {
            0xFFF8FAFC.toInt()
        }
    }

    /**
     * Live enrichment hook invoked as soon as `HeadlessBurstCoordinator` captures a clear frame
     * and/or `FaceAiEngine` identifies the visitor. Never downgrades an already confirmed known person
     * back to unknown, and ignores stale updates from previous call IDs.
     */
    fun enrichRinging(
        current: DoorbellCallState,
        callId: String,
        snapshotUrl: String? = null,
        visitorName: String? = null,
        visitorRole: String? = null,
        isKnown: Boolean? = null,
        matchConfidencePct: Int? = null,
        photoLoading: Boolean? = null,
        incrementPhotoVersion: Boolean = false
    ): DoorbellCallState {
        if (current !is DoorbellCallState.Ringing || current.callId != callId) return current

        val cleanIncomingSnap = snapshotUrl?.trim()?.takeIf { it.isNotEmpty() }
        val nextSnap = cleanIncomingSnap ?: current.snapshotUrl
        val snapChanged = cleanIncomingSnap != null && cleanIncomingSnap != current.snapshotUrl

        val incomingKnown = isKnown == true && !visitorName.isNullOrBlank()
        val resolvedKnown = current.isKnown || incomingKnown

        val resolvedName = when {
            incomingKnown -> visitorName.trim()
            current.isKnown -> current.visitorName
            !visitorName.isNullOrBlank() -> visitorName.trim()
            else -> current.visitorName
        }
        val incomingCleanRole = visitorRole?.trim()?.takeIf { it.isNotEmpty() }
        val resolvedRole = when {
            incomingKnown -> incomingCleanRole
                ?: if (resolvedName == current.visitorName) current.visitorRole else null
            current.isKnown -> current.visitorRole
            incomingCleanRole != null -> incomingCleanRole
            else -> current.visitorRole
        }
        val clampedConfidence = matchConfidencePct?.coerceIn(0, 100)
        val resolvedConfidence = when {
            incomingKnown -> clampedConfidence
                ?: if (resolvedName == current.visitorName) current.matchConfidencePct else null
            current.isKnown -> current.matchConfidencePct
            else -> clampedConfidence ?: current.matchConfidencePct
        }
        val resolvedLoading = when {
            photoLoading != null -> photoLoading
            nextSnap != null || incrementPhotoVersion -> false
            else -> current.photoLoading
        }
        val nextVersion = if (incrementPhotoVersion || snapChanged) {
            current.photoVersion + 1L
        } else {
            current.photoVersion
        }

        return current.copy(
            photoLoading = resolvedLoading,
            snapshotUrl = nextSnap,
            photoVersion = nextVersion,
            visitorName = resolvedName,
            visitorRole = resolvedRole,
            matchConfidencePct = resolvedConfidence,
            isKnown = resolvedKnown
        )
    }

    fun setMuted(current: DoorbellCallState, callId: String, muted: Boolean): DoorbellCallState {
        if (current !is DoorbellCallState.Ringing || current.callId != callId) return current
        return current.copy(muted = muted, mutedByVolumeKey = if (muted) current.mutedByVolumeKey else false)
    }

    fun muteByVolumeKey(current: DoorbellCallState, callId: String): DoorbellCallState {
        if (current !is DoorbellCallState.Ringing) return current
        if (callId.isNotBlank() && current.callId != callId) return current
        return current.copy(muted = true, mutedByVolumeKey = true)
    }

    fun toggleMute(current: DoorbellCallState, callId: String): DoorbellCallState {
        if (current !is DoorbellCallState.Ringing || current.callId != callId) return current
        val nextMuted = !current.muted
        return current.copy(muted = nextMuted, mutedByVolumeKey = if (nextMuted) current.mutedByVolumeKey else false)
    }

    fun answer(current: DoorbellCallState, callId: String, nowMs: Long): DoorbellCallState {
        if (current !is DoorbellCallState.Ringing || current.callId != callId) return current
        return DoorbellCallState.Answered(
            callId = current.callId,
            endedAtMs = nowMs,
            source = current.source,
            visitorName = current.visitorName,
            snapshotUrl = current.snapshotUrl,
            isSimulated = current.isSimulated
        )
    }

    fun decline(current: DoorbellCallState, callId: String, nowMs: Long): DoorbellCallState {
        if (current !is DoorbellCallState.Ringing || current.callId != callId) return current
        return DoorbellCallState.Declined(
            callId = current.callId,
            endedAtMs = nowMs,
            source = current.source,
            visitorName = current.visitorName,
            snapshotUrl = current.snapshotUrl,
            isSimulated = current.isSimulated
        )
    }

    fun timeout(current: DoorbellCallState, callId: String, nowMs: Long): DoorbellCallState {
        if (current !is DoorbellCallState.Ringing || current.callId != callId) return current
        return DoorbellCallState.TimedOut(
            callId = current.callId,
            endedAtMs = nowMs,
            source = current.source,
            visitorName = current.visitorName,
            snapshotUrl = current.snapshotUrl,
            isSimulated = current.isSimulated
        )
    }

    /**
     * Classifies whether an incoming doorbell press is truly happening RIGHT NOW (`<= 45s` old)
     * or arrived late after an offline/reconnect/cron delay (`> 45s` old -> `STALE_MISSED`).
     * Stale rings MUST NEVER ring full-screen as live calls — they are recorded cleanly as Missed Rings.
     */
    fun classifyDoorbellFreshness(
        eventTimestampMs: Long,
        nowMs: Long,
        source: DoorbellTriggerSource
    ): DoorbellFreshness {
        if (source == DoorbellTriggerSource.SIMULATED_TEST) return DoorbellFreshness.LIVE_NOW
        val normTs = normalizeEpochMillis(eventTimestampMs)
        if (normTs <= 0L) return DoorbellFreshness.LIVE_NOW
        val ageMs = nowMs - normTs
        return if (ageMs > LIVE_RING_MAX_AGE_MS) {
            DoorbellFreshness.STALE_MISSED
        } else {
            DoorbellFreshness.LIVE_NOW
        }
    }

    /**
     * Extracts the true original ring timestamp from a zero-knowledge missed-ring event ID
     * (`mr_<tsMs>` or `cf_mr_<tsMs>`), falling back to [fallbackTsMs] normalized to epoch millis.
     */
    fun extractMissedRingOriginalTimestampMs(eventId: String?, fallbackTsMs: Long): Long {
        val clean = eventId?.trim().orEmpty()
        if (clean.isNotEmpty()) {
            val match = MISSED_RING_ID_TS_RE.find(clean)
            val parsed = match?.groupValues?.getOrNull(1)?.toLongOrNull()
            if (parsed != null && parsed > 0L) {
                return normalizeEpochMillis(parsed)
            }
        }
        return normalizeEpochMillis(fallbackTsMs)
    }

    /**
     * Immediately ends an active ringing doorbell call when the door is opened (from the call screen,
     * notification action, in-app button, widget, or a sibling family phone). Passing blank [callId]
     * closes any currently ringing call cleanly.
     */
    fun endByDoorOpened(
        current: DoorbellCallState,
        callId: String = "",
        nowMs: Long
    ): DoorbellCallState {
        if (current !is DoorbellCallState.Ringing) return current
        if (callId.isNotBlank() && current.callId != callId) return current
        return DoorbellCallState.Ended(
            callId = current.callId,
            endedAtMs = nowMs,
            reason = "door_opened"
        )
    }

    fun end(current: DoorbellCallState, callId: String, nowMs: Long, reason: String = ""): DoorbellCallState {
        if (current is DoorbellCallState.Ended || current is DoorbellCallState.Idle) return current
        val activeId = when (current) {
            is DoorbellCallState.Ringing -> current.callId
            is DoorbellCallState.Answered -> current.callId
            is DoorbellCallState.Declined -> current.callId
            is DoorbellCallState.TimedOut -> current.callId
        }
        if (activeId != callId) return current
        return DoorbellCallState.Ended(callId = callId, endedAtMs = nowMs, reason = reason)
    }

    fun normalizeEpochMillis(rawTs: Long): Long {
        if (rawTs <= 0L) return 0L
        return if (rawTs < 10_000_000_000L) rawTs * 1_000L else rawTs
    }

    /**
     * Parses a decrypted Tuya Message Service (Pulsar) business payload JSON purely in Kotlin.
     * Supports:
     * 1. DP status reports (`{"devId":"...","status":[{"code":"doorbell_pic","t":...,"value":...}]}`)
     * 2. v2 bizCode wrappers (`{"bizCode":"ipc_doorbell","bizData":{"devId":"...","ts":...}}`)
     * 3. `initiative_message` doorbell/motion payloads (including JSON-encoded string values).
     *
     * Fails CLOSED when [targetDeviceId] is non-blank and the payload omits or mismatches deviceId,
     * matches strictly against allowlisted trigger codes (ignoring config DPs like `doorbell_volume`),
     * ignores inactive resets (`false`/`0`), and sanitizes snapshot URLs against SSRF/control chars.
     */
    fun parsePulsarBusinessPayload(
        decryptedJson: String?,
        targetDeviceId: String = "",
        fallbackEventId: String = ""
    ): ParsedPulsarEvent? {
        if (decryptedJson.isNullOrBlank()) return null
        val root = PureJsonParser.parseObject(decryptedJson) ?: return null

        val bizData = root["bizData"] as? Map<*, *>
        val devId = firstNonBlankString(
            root["devId"],
            root["deviceId"],
            root["dev_id"],
            root["device_id"],
            bizData?.get("devId"),
            bizData?.get("deviceId"),
            bizData?.get("dev_id"),
            bizData?.get("device_id")
        )

        val expectedDev = targetDeviceId.trim()
        // Fail CLOSED: if targetDeviceId is configured, missing or mismatched devId MUST be rejected.
        if (expectedDev.isNotEmpty() && !devId.equals(expectedDev, ignoreCase = true)) {
            return null
        }

        val eventId = firstNonBlankString(
            root["dataId"],
            root["msgId"],
            bizData?.get("dataId"),
            bizData?.get("msgId"),
            fallbackEventId
        )
        val rootTs = normalizeEpochMillis(
            firstPositiveLong(
                root["t"],
                root["ts"],
                root["time"],
                root["timestamp"],
                bizData?.get("t"),
                bizData?.get("ts"),
                bizData?.get("time"),
                bizData?.get("timestamp")
            )
        )
        val bizCode = firstNonBlankString(root["bizCode"], root["code"], bizData?.get("code"))
            .lowercase(Locale.ROOT)

        // Inspect status[] / properties[] / propertiesList[] arrays (standard Tuya protocol=4 statusReport AND v2 devicePropertyMessage).
        // Use first NON-EMPTY list so an empty root["status"]=[] never shadows a populated bizData["properties"]!
        val statusList = listOf(
            root["status"] as? List<*>,
            bizData?.get("status") as? List<*>,
            root["properties"] as? List<*>,
            bizData?.get("properties") as? List<*>,
            root["propertiesList"] as? List<*>,
            bizData?.get("propertiesList") as? List<*>
        ).firstOrNull { !it.isNullOrEmpty() }

        if (!statusList.isNullOrEmpty()) {
            var bestDoorbell: ParsedPulsarEvent? = null
            var bestMotion: ParsedPulsarEvent? = null
            for (entry in statusList) {
                val map = entry as? Map<*, *> ?: continue
                val code = (map["code"] as? String)?.trim()?.lowercase(Locale.ROOT).orEmpty()
                if (code.isEmpty()) continue
                val rawValue = map["value"]
                val parsedAlarm = TuyaAlarmSnapshotProtocol.parseAlarmPayload(rawValue)
                val itemTs = normalizeEpochMillis(
                    firstPositiveLong(
                        map["t"],
                        map["ts"],
                        map["time"],
                        parsedAlarm?.eventTimeSec ?: 0L,
                        rootTs
                    )
                )

                val kind = classifyDpEvent(code, rawValue, allowNullAsActive = false, parsedAlarm = parsedAlarm)
                val snapHint = parsedAlarm?.directHttpsUrl
                    ?: extractSnapshotHint(rawValue)
                    ?: extractSnapshotHint(map)
                val candidate = when (kind) {
                    PulsarEventKind.DOORBELL, PulsarEventKind.MOTION -> ParsedPulsarEvent(
                        kind = kind,
                        deviceId = devId,
                        eventCode = code,
                        eventId = eventId,
                        eventTimestampMs = itemTs,
                        snapshotHint = snapHint,
                        alarmPayload = parsedAlarm
                    )
                    PulsarEventKind.OTHER -> null
                } ?: continue

                val candidateHasMedia = candidate.alarmPayload != null || candidate.snapshotHint != null
                if (kind == PulsarEventKind.DOORBELL) {
                    val prevHasMedia = bestDoorbell?.alarmPayload != null || bestDoorbell?.snapshotHint != null
                    if (bestDoorbell == null || (!prevHasMedia && candidateHasMedia)) {
                        bestDoorbell = candidate
                    }
                } else if (kind == PulsarEventKind.MOTION) {
                    val prevHasMedia = bestMotion?.alarmPayload != null || bestMotion?.snapshotHint != null
                    if (bestMotion == null || (!prevHasMedia && candidateHasMedia)) {
                        bestMotion = candidate
                    }
                }
            }
            return bestDoorbell ?: bestMotion
        }

        // Check direct bizCode / bizData envelope (e.g. bizCode = "ipc_doorbell" or "initiative_message")
        if (bizCode.isNotEmpty()) {
            val rawVal = bizData?.get("value") ?: root["value"]
            val effectiveVal = if (bizCode == "initiative_message" || bizCode == "alarm_message") (rawVal ?: bizData) else rawVal
            val parsedAlarm = TuyaAlarmSnapshotProtocol.parseAlarmPayload(effectiveVal)
                ?: TuyaAlarmSnapshotProtocol.parseAlarmPayload(bizData)
            val allowNull = bizCode != "initiative_message" && bizCode != "alarm_message"
            val kind = classifyDpEvent(bizCode, effectiveVal, allowNullAsActive = allowNull, parsedAlarm = parsedAlarm)
            val snapHint = parsedAlarm?.directHttpsUrl
                ?: extractSnapshotHint(rawVal)
                ?: extractSnapshotHint(bizData)
                ?: extractSnapshotHint(root)
            val effectiveTs = normalizeEpochMillis(
                firstPositiveLong(rootTs, parsedAlarm?.eventTimeSec ?: 0L)
            )
            if (kind == PulsarEventKind.DOORBELL) {
                return ParsedPulsarEvent(
                    kind = PulsarEventKind.DOORBELL,
                    deviceId = devId,
                    eventCode = bizCode,
                    eventId = eventId,
                    eventTimestampMs = effectiveTs,
                    snapshotHint = snapHint,
                    alarmPayload = parsedAlarm
                )
            } else if (kind == PulsarEventKind.MOTION) {
                return ParsedPulsarEvent(
                    kind = PulsarEventKind.MOTION,
                    deviceId = devId,
                    eventCode = bizCode,
                    eventId = eventId,
                    eventTimestampMs = effectiveTs,
                    snapshotHint = snapHint,
                    alarmPayload = parsedAlarm
                )
            }
        }

        return null
    }

    private fun classifyDpEvent(
        codeLower: String,
        rawValue: Any?,
        allowNullAsActive: Boolean,
        parsedAlarm: TuyaAlarmPayload? = null
    ): PulsarEventKind {
        if (codeLower in DOORBELL_CODES) {
            return if (isTriggerValueActive(rawValue, allowNullAsActive)) {
                PulsarEventKind.DOORBELL
            } else {
                PulsarEventKind.OTHER
            }
        }

        if (codeLower == "initiative_message" || codeLower == "alarm_message") {
            if (!isTriggerValueActive(rawValue, allowNullAsActive = false)) return PulsarEventKind.OTHER
            // Classify strictly from semantic command/type fields (NEVER raw bucket/file paths like "/doorbell-1/detect/1.jpeg"!)
            val semanticEvidence = if (parsedAlarm != null && (parsedAlarm.cmd.isNotEmpty() || parsedAlarm.type.isNotEmpty() || parsedAlarm.encryptedRef != null)) {
                listOf(parsedAlarm.cmd, parsedAlarm.type).filter { it.isNotBlank() }.joinToString(" ").trim()
                    .ifEmpty { "motion" }
            } else {
                flattenInitiativeEvidence(rawValue)
            }
            if (semanticEvidence.isEmpty()) return PulsarEventKind.OTHER
            return if (DOORBELL_WORD_RE.containsMatchIn(semanticEvidence)) {
                PulsarEventKind.DOORBELL
            } else {
                PulsarEventKind.MOTION
            }
        }

        if (codeLower in MOTION_CODES) {
            return if (isTriggerValueActive(rawValue, allowNullAsActive)) {
                PulsarEventKind.MOTION
            } else {
                PulsarEventKind.OTHER
            }
        }

        return PulsarEventKind.OTHER
    }

    private fun flattenInitiativeEvidence(rawValue: Any?): String {
        return when (rawValue) {
            is String -> rawValue.trim()
            is Map<*, *> -> listOfNotNull(
                rawValue["cmd"],
                rawValue["type"],
                rawValue["code"],
                rawValue["msg"],
                rawValue["event"],
                rawValue["action"],
                rawValue["value"]
            ).joinToString(" ") { it.toString().trim() }.trim()
            else -> rawValue?.toString()?.trim().orEmpty()
        }
    }

    private fun isTriggerValueActive(value: Any?, allowNullAsActive: Boolean): Boolean {
        return when (value) {
            null -> allowNullAsActive
            is Boolean -> value
            is Number -> value.toDouble() != 0.0
            is String -> {
                val s = value.trim().lowercase(Locale.ROOT)
                s.isNotEmpty() && s != "false" && s != "0" && s != "off" && s != "none" && s != "null"
            }
            is Map<*, *> -> value.isNotEmpty()
            is List<*> -> value.isNotEmpty()
            else -> true
        }
    }

    internal fun sanitizeSnapshotUrl(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val s = raw.trim()
        if (s.length > 2048) return null
        for (ch in s) {
            if (ch.code <= 0x20 || ch.code == 0x7F) return null
        }
        val uri = try {
            URI(s)
        } catch (_: Exception) {
            return null
        }
        if (!"https".equals(uri.scheme, ignoreCase = true)) return null
        if (uri.rawUserInfo != null) return null
        if (uri.port != -1 && uri.port != 443) return null
        val host = uri.host?.lowercase(Locale.ROOT)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (isPrivateOrLoopbackHost(host)) return null
        return s
    }

    private fun isPrivateOrLoopbackHost(hostLower: String): Boolean {
        val h = hostLower.removePrefix("[").removeSuffix("]")
        if (h == "localhost" || h.endsWith(".localhost") || h == "::1" || h == "0:0:0:0:0:0:0:1" || h == "::") {
            return true
        }
        if (h.contains(':')) {
            // IPv6 literal checks: link-local (fe80::), ULA (fc00::/7), or IPv4-mapped (::ffff:...)
            if (h.startsWith("fe80:") || h.startsWith("fc") || h.startsWith("fd") || h.contains("ffff:")) {
                return true
            }
            return false
        }
        // Reject non-dotted decimal/hex/octal IPv4 obfuscations (e.g. 2130706433, 0x7f000001)
        if (!h.contains('.') && (h.all { it.isDigit() } || h.startsWith("0x"))) {
            return true
        }
        val m = IPV4_RE.matchEntire(h) ?: return false
        val a = m.groupValues[1].toIntOrNull() ?: return true
        val b = m.groupValues[2].toIntOrNull() ?: return true
        val c = m.groupValues[3].toIntOrNull() ?: return true
        val d = m.groupValues[4].toIntOrNull() ?: return true
        if (a !in 0..255 || b !in 0..255 || c !in 0..255 || d !in 0..255) return true
        return a == 0 ||
            a == 10 ||
            a == 127 ||
            (a == 100 && b in 64..127) ||
            (a == 169 && b == 254) ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168)
    }

    private fun extractSnapshotHint(value: Any?): String? {
        return when (value) {
            is String -> {
                val trimmed = value.trim()
                sanitizeSnapshotUrl(trimmed)?.let { return it }
                if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                    val nested = PureJsonParser.parseObject(trimmed)
                    if (nested != null) return extractSnapshotHint(nested)
                }
                null
            }
            is Map<*, *> -> {
                val candidate = firstNonBlankString(
                    value["picUrl"],
                    value["pic_url"],
                    value["url"],
                    value["snapshot"],
                    value["path"]
                )
                sanitizeSnapshotUrl(candidate)
            }
            else -> null
        }
    }

    private fun firstNonBlankString(vararg values: Any?): String {
        for (v in values) {
            val s = (v as? String)?.trim()
            if (!s.isNullOrEmpty() && !s.equals("null", ignoreCase = true)) return s
        }
        return ""
    }

    private fun firstPositiveLong(vararg values: Any?): Long {
        for (v in values) {
            val n = when (v) {
                is Long -> v
                is Int -> v.toLong()
                is Number -> v.toLong()
                is String -> v.trim().toLongOrNull() ?: 0L
                else -> 0L
            }
            if (n > 0L) return n
        }
        return 0L
    }

    /**
     * Strict, depth-bounded, size-bounded minimal pure-Kotlin JSON parser (RFC 8259 subset, zero `org.json`).
     * Rejects trailing commas, truncated/infinite numbers, signed `\uXXXX` escapes, oversized inputs, and deep nesting.
     */
    internal object PureJsonParser {
        private val PARSE_ERROR = Any()

        fun parseObject(input: String): Map<String, Any?>? {
            if (input.length > MAX_JSON_CHARS) return null
            val cursor = Cursor(input)
            cursor.skipWhitespace()
            if (cursor.peek() != '{') return null
            val parsed = cursor.parseObject()
            if (parsed === PARSE_ERROR) return null
            cursor.skipWhitespace()
            if (!cursor.isAtEnd()) return null
            @Suppress("UNCHECKED_CAST")
            return parsed as? Map<String, Any?>
        }

        private class Cursor(private val s: String) {
            private var i = 0
            private var depth = 0

            fun isAtEnd(): Boolean = i >= s.length
            fun peek(): Char? = if (i < s.length) s[i] else null

            fun skipWhitespace() {
                while (i < s.length && s[i] in " \t\r\n") i++
            }

            fun parseValue(): Any? {
                skipWhitespace()
                return when (peek()) {
                    '{' -> parseObject()
                    '[' -> parseArray()
                    '"' -> parseString()
                    't' -> if (s.startsWith("true", i)) { i += 4; true } else PARSE_ERROR
                    'f' -> if (s.startsWith("false", i)) { i += 5; false } else PARSE_ERROR
                    'n' -> if (s.startsWith("null", i)) { i += 4; null } else PARSE_ERROR
                    '-', in '0'..'9' -> parseNumber()
                    else -> PARSE_ERROR
                }
            }

            fun parseObject(): Any {
                if (peek() != '{') return PARSE_ERROR
                if (++depth > MAX_JSON_DEPTH) return PARSE_ERROR
                try {
                    i++
                    val map = LinkedHashMap<String, Any?>()
                    skipWhitespace()
                    if (peek() == '}') {
                        i++
                        return map
                    }
                    while (true) {
                        skipWhitespace()
                        val key = parseString()
                        if (key !is String) return PARSE_ERROR
                        skipWhitespace()
                        if (peek() != ':') return PARSE_ERROR
                        i++
                        val value = parseValue()
                        if (value === PARSE_ERROR) return PARSE_ERROR
                        map[key] = value
                        skipWhitespace()
                        when (peek()) {
                            ',' -> i++
                            '}' -> {
                                i++
                                return map
                            }
                            else -> return PARSE_ERROR
                        }
                    }
                } finally {
                    depth--
                }
            }

            private fun parseArray(): Any {
                if (peek() != '[') return PARSE_ERROR
                if (++depth > MAX_JSON_DEPTH) return PARSE_ERROR
                try {
                    i++
                    val list = ArrayList<Any?>()
                    skipWhitespace()
                    if (peek() == ']') {
                        i++
                        return list
                    }
                    while (true) {
                        val value = parseValue()
                        if (value === PARSE_ERROR) return PARSE_ERROR
                        list.add(value)
                        skipWhitespace()
                        when (peek()) {
                            ',' -> i++
                            ']' -> {
                                i++
                                return list
                            }
                            else -> return PARSE_ERROR
                        }
                    }
                } finally {
                    depth--
                }
            }

            private fun parseString(): Any {
                if (peek() != '"') return PARSE_ERROR
                i++
                val sb = StringBuilder()
                while (i < s.length) {
                    val c = s[i++]
                    when (c) {
                        '"' -> return sb.toString()
                        '\\' -> {
                            if (i >= s.length) return PARSE_ERROR
                            when (val esc = s[i++]) {
                                '"', '\\', '/' -> sb.append(esc)
                                'b' -> sb.append('\b')
                                'f' -> sb.append('\u000C')
                                'n' -> sb.append('\n')
                                'r' -> sb.append('\r')
                                't' -> sb.append('\t')
                                'u' -> {
                                    if (i + 4 > s.length) return PARSE_ERROR
                                    val hex = s.substring(i, i + 4)
                                    if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                                        return PARSE_ERROR
                                    }
                                    val code = hex.toInt(16)
                                    sb.append(code.toChar())
                                    i += 4
                                }
                                else -> return PARSE_ERROR
                            }
                        }
                        else -> {
                            if (c.code < 0x20) return PARSE_ERROR
                            sb.append(c)
                        }
                    }
                }
                return PARSE_ERROR
            }

            private fun parseNumber(): Any {
                val start = i
                if (peek() == '-') i++
                if (i >= s.length || s[i] !in '0'..'9') return PARSE_ERROR
                if (s[i] == '0') {
                    i++
                } else {
                    while (i < s.length && s[i] in '0'..'9') i++
                }
                var isFloat = false
                if (i < s.length && s[i] == '.') {
                    isFloat = true
                    i++
                    if (i >= s.length || s[i] !in '0'..'9') return PARSE_ERROR
                    while (i < s.length && s[i] in '0'..'9') i++
                }
                if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                    isFloat = true
                    i++
                    if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                    if (i >= s.length || s[i] !in '0'..'9') return PARSE_ERROR
                    while (i < s.length && s[i] in '0'..'9') i++
                }
                val token = s.substring(start, i)
                return if (isFloat) {
                    token.toDoubleOrNull()?.takeIf { it.isFinite() } ?: PARSE_ERROR
                } else {
                    token.toLongOrNull() ?: token.toDoubleOrNull()?.takeIf { it.isFinite() } ?: PARSE_ERROR
                }
            }
        }
    }
}
