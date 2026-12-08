package com.example.smartdoorcam

import androidx.compose.runtime.Immutable
import kotlin.math.abs

/**
 * Pure JVM-testable policy engine for On-Demand Headless Native WebRTC Bursts:
 * - Zero persistent WebRTC slots in background (>98% camera free time)
 * - Strict pre-flight safety gate (foreground priority, reboot guard, battery, network, cooldown)
 * - Dynamic windowing (3-6s early exit on known face, 5-8s normal scan, up to 20s for unknown/suspicious, 25s hard watchdog)
 * - Coherent Vehicle vs Shadow/Foliage motion classifier (`VehicleShadowClassifier`) so "People & Vehicles Only"
 *   mutes shadow/wind false alerts while keeping silent log entries intact.
 */

enum class BurstTriggerKind {
    DOORBELL,
    MOTION
}

enum class BurstSkipReason {
    NONE,
    DISABLED,
    FOREGROUND_ACTIVE,
    CAMERA_REBOOTING,
    OFFLINE,
    CELLULAR_DISALLOWED,
    LOW_BATTERY,
    COOLDOWN_ACTIVE,
    GUARD_COOLING_DOWN
}

enum class HeadlessBurstAction {
    CONTINUE,
    STOP_KNOWN_CONFIRMED,
    STOP_NORMAL_TIMEOUT,
    STOP_EXTENDED_TIMEOUT,
    STOP_HARD_WATCHDOG,
    STOP_PREEMPTED
}

enum class NonFaceAlertDecision {
    ALERT_VEHICLE,
    ALERT_MOTION,
    SILENT_LOG_ONLY
}

@Immutable
data class HeadlessBurstStatus(
    val active: Boolean = false,
    val activeTrigger: BurstTriggerKind? = null,
    val lastBurstAtMs: Long = 0L,
    val lastOutcomeLabel: String = "خامل • 0 جلسات نشطة",
    val totalBurstsToday: Int = 0,
    val lastDurationMs: Long = 0L,
    val lastPollAtMs: Long = 0L,
    val lastPollSummary: String = "",
    val lastMotionSeenAtMs: Long = 0L,
    val lastSkipReason: BurstSkipReason = BurstSkipReason.NONE
)

data class HeadlessFrameSummary(
    val analyzed: Boolean = false,
    val knownFaceCount: Int = 0,
    val primaryKnownName: String? = null,
    val primaryKnownRole: String? = null,
    val primaryKnownScorePct: Int = 0,
    val primaryKnownSharpness: Float = 0f,
    val unknownFaceDetected: Boolean = false,
    val unknownConfirmed: Boolean = false,
    val suspiciousActive: Boolean = false,
    val suspiciousReason: String = "",
    val motionInRoi: Boolean = false,
    val vehicleCandidate: Boolean = false,
    val latestSnapshotUrl: String? = null
)

object HeadlessBurstPolicy {
    const val MOTION_COOLDOWN_MS = 45_000L
    const val DOORBELL_COOLDOWN_MS = 15_000L
    const val CONNECT_TIMEOUT_MS = 12_000L
    const val FRESH_INITIAL_TRIGGER_WINDOW_MS = 35_000L
    const val KNOWN_EARLY_EXIT_MIN_MS = 3_000L
    const val KNOWN_SHARP_THRESHOLD = 28f
    const val NORMAL_WINDOW_MS = 7_000L
    const val EXTENDED_WINDOW_MS = 20_000L
    const val HARD_WATCHDOG_MS = 25_000L
    const val WAKELOCK_TIMEOUT_MS = 30_000L
    const val POST_BURST_AI_IDLE_RELEASE_MS = 60_000L

    /**
     * Pure trigger detector that never swallows a brand-new event right after enabling background monitoring:
     * - When [persistedLastTs] > 0: triggers strictly when [incomingTs] > [persistedLastTs].
     * - On very first poll ([persistedLastTs] == 0): triggers if [incomingTs] occurred within the last 35s
     *   (e.g., user just enabled background AI and walked straight to the door!), otherwise baselines cleanly.
     */
    fun shouldFireTriggerOnPoll(
        persistedLastTs: Long,
        incomingTs: Long,
        nowMs: Long
    ): Boolean {
        if (incomingTs <= 0L) return false
        if (persistedLastTs > 0L) return incomingTs > persistedLastTs
        val ageMs = nowMs - incomingTs
        return ageMs in -60_000L..FRESH_INITIAL_TRIGGER_WINDOW_MS
    }

    fun arabicSkipLabel(reason: BurstSkipReason): String = when (reason) {
        BurstSkipReason.NONE -> ""
        BurstSkipReason.DISABLED -> "متوقف في الإعدادات"
        BurstSkipReason.FOREGROUND_ACTIVE -> "البث المباشر مفتوح بالفعل"
        BurstSkipReason.CAMERA_REBOOTING -> "الكاميرا قيد إعادة التشغيل"
        BurstSkipReason.OFFLINE -> "لا يوجد اتصال بالإنترنت"
        BurstSkipReason.CELLULAR_DISALLOWED -> "موقوف على بيانات الجوال (4G/5G)"
        BurstSkipReason.LOW_BATTERY -> "البطارية أقل من الحد الآمن"
        BurstSkipReason.COOLDOWN_ACTIVE -> "تهدئة قصيرة بعد آخر فحص"
        BurstSkipReason.GUARD_COOLING_DOWN -> "تهدئة حماية الكاميرا مؤقتاً"
    }

    fun evaluatePreFlight(
        enabled: Boolean,
        onDeviceAiEnabled: Boolean,
        trigger: BurstTriggerKind,
        hasActiveSession: Boolean,
        foregroundLiveRequested: Boolean,
        cameraRebooting: Boolean,
        guardCoolingDown: Boolean,
        isOnline: Boolean,
        isCellular: Boolean,
        allowCellular: Boolean,
        batteryPct: Int,
        isCharging: Boolean,
        minBatteryPct: Int,
        nowMs: Long,
        lastBurstEndMs: Long
    ): BurstSkipReason {
        if (!enabled || !onDeviceAiEnabled) return BurstSkipReason.DISABLED
        if (hasActiveSession || foregroundLiveRequested) return BurstSkipReason.FOREGROUND_ACTIVE
        if (cameraRebooting) return BurstSkipReason.CAMERA_REBOOTING
        if (guardCoolingDown) return BurstSkipReason.GUARD_COOLING_DOWN
        if (!isOnline) return BurstSkipReason.OFFLINE
        if (isCellular && !allowCellular) return BurstSkipReason.CELLULAR_DISALLOWED
        if (!isCharging && batteryPct in 1 until minBatteryPct) return BurstSkipReason.LOW_BATTERY

        val cooldown = if (trigger == BurstTriggerKind.DOORBELL) DOORBELL_COOLDOWN_MS else MOTION_COOLDOWN_MS
        if (lastBurstEndMs > 0L && (nowMs - lastBurstEndMs) < cooldown) {
            return BurstSkipReason.COOLDOWN_ACTIVE
        }
        return BurstSkipReason.NONE
    }

    /**
     * Evaluates whether an active Headless burst should continue analyzing, extend up to 20s, or close immediately.
     */
    fun evaluateWindow(
        elapsedSinceBurstStartMs: Long,
        elapsedSinceFirstFrameMs: Long,
        preemptRequested: Boolean,
        knownConfirmedFrames: Int,
        bestKnownSharpness: Float,
        unknownConfirmed: Boolean,
        suspiciousActive: Boolean,
        nightWatchActive: Boolean
    ): HeadlessBurstAction {
        if (preemptRequested) return HeadlessBurstAction.STOP_PREEMPTED
        if (elapsedSinceBurstStartMs >= HARD_WATCHDOG_MS) return HeadlessBurstAction.STOP_HARD_WATCHDOG

        val shouldExtend = unknownConfirmed || suspiciousActive || (nightWatchActive && unknownConfirmed)
        if (shouldExtend) {
            return if (elapsedSinceFirstFrameMs >= EXTENDED_WINDOW_MS) {
                HeadlessBurstAction.STOP_EXTENDED_TIMEOUT
            } else {
                HeadlessBurstAction.CONTINUE
            }
        }

        // Fast early exit on high-confidence known face (3-6s window!)
        val strongKnownHit = knownConfirmedFrames >= 2 ||
            (knownConfirmedFrames >= 1 && bestKnownSharpness >= KNOWN_SHARP_THRESHOLD)
        if (strongKnownHit && elapsedSinceFirstFrameMs >= KNOWN_EARLY_EXIT_MIN_MS) {
            return HeadlessBurstAction.STOP_KNOWN_CONFIRMED
        }

        if (elapsedSinceFirstFrameMs >= NORMAL_WINDOW_MS) {
            return HeadlessBurstAction.STOP_NORMAL_TIMEOUT
        }
        return HeadlessBurstAction.CONTINUE
    }

    /**
     * Decides final notification behavior when a motion burst ends WITHOUT detecting any human face.
     * - `peopleVehiclesOnly = true`: alerts ONLY if coherent vehicle motion was confirmed; shadows/wind are logged silently!
     * - `peopleVehiclesOnly = false`: alerts on standard motion too.
     */
    fun decideNonFaceNotification(
        peopleVehiclesOnly: Boolean,
        vehicleConfirmed: Boolean,
        motionDetected: Boolean
    ): NonFaceAlertDecision {
        if (vehicleConfirmed) return NonFaceAlertDecision.ALERT_VEHICLE
        if (!motionDetected) return NonFaceAlertDecision.SILENT_LOG_ONLY
        return if (peopleVehiclesOnly) NonFaceAlertDecision.SILENT_LOG_ONLY else NonFaceAlertDecision.ALERT_MOTION
    }

    /** Pure SDP sanitizer matching proven Tuya firmware requirements (strips extmap & candidate lines). */
    fun sanitizeTuyaOfferSdp(rawSdp: String): String {
        return rawSdp
            .replace(Regex("\r?\na=extmap[^\r\n]*"), "")
            .replace(Regex("\r?\na=candidate:[^\r\n]*"), "")
    }

    /** Filters invalid local ICE candidates (mDNS .local, link-local 169.254., IPv6 colons) matching mobile_player.html. */
    fun isValidTuyaLocalCandidate(candidateSdp: String): Boolean {
        val c = candidateSdp.trim()
        if (c.isEmpty()) return false
        val lower = c.lowercase()
        if (lower.contains(".local")) return false
        if (lower.contains("169.254.")) return false
        // Skip raw IPv6 candidates (contain >= 2 colons in address token)
        val parts = c.split(' ')
        val ip = parts.getOrNull(4) ?: ""
        if (ip.count { it == ':' } >= 2) return false
        return true
    }
}

/**
 * Semantic frame-selection policy for Headless background bursts:
 * Prevents late empty closed-door frames (which often have larger JPEG byte size due to static outdoor brightness)
 * from overwriting the earliest person/motion frame captured right after the door opened!
 *
 * Strict priority order:
 * - Tier 4 (`KNOWN_FACE`): prefers highest sharpness / confidence
 * - Tier 3 (`UNKNOWN_FACE`): prefers earliest clear unknown face frame
 * - Tier 2 (`ACTIVE_MOTION_OR_VEHICLE`): prefers EARLIEST active motion/vehicle frame
 * - Tier 1 (`FIRST_CLEAR`): locks strictly onto the VERY FIRST non-blank decoded frame (closest to trigger time!)
 */
enum class HeadlessFrameTier(val rank: Int) {
    NONE(0),
    FIRST_CLEAR(1),
    ACTIVE_MOTION_OR_VEHICLE(2),
    UNKNOWN_FACE(3),
    KNOWN_FACE(4)
}

object HeadlessFrameSelector {
    fun classifyFrame(
        nonBlank: Boolean,
        knownFaceCount: Int,
        unknownFaceDetected: Boolean,
        motionInRoi: Boolean,
        vehicleCandidate: Boolean
    ): HeadlessFrameTier {
        if (!nonBlank) return HeadlessFrameTier.NONE
        return when {
            knownFaceCount > 0 -> HeadlessFrameTier.KNOWN_FACE
            unknownFaceDetected -> HeadlessFrameTier.UNKNOWN_FACE
            motionInRoi || vehicleCandidate -> HeadlessFrameTier.ACTIVE_MOTION_OR_VEHICLE
            else -> HeadlessFrameTier.FIRST_CLEAR
        }
    }

    fun shouldReplace(
        currentTier: HeadlessFrameTier,
        currentSharpness: Float,
        incomingTier: HeadlessFrameTier,
        incomingSharpness: Float
    ): Boolean {
        if (incomingTier == HeadlessFrameTier.NONE) return false
        if (currentTier == HeadlessFrameTier.NONE) return true
        if (incomingTier.rank > currentTier.rank) return true
        if (incomingTier.rank < currentTier.rank) return false
        // Same tier: ONLY upgrade known face when sharper; for FIRST_CLEAR / MOTION / UNKNOWN keep the EARLIEST frame!
        return incomingTier == HeadlessFrameTier.KNOWN_FACE && incomingSharpness > currentSharpness + 2f
    }
}

/**
 * Lightweight (<1ms, zero-allocation-friendly) pure JVM classifier distinguishing coherent moving Vehicles
 * (cars, motorcycles, vans) from diffuse illumination Shadows / Tree-leaf flicker inside the 160x90 luma frame.
 *
 * Physics basis:
 * - Passing clouds/shadows smoothly shift pixel brightness with low spatial edge-gradient delta & scattered blobs.
 * - Real vehicles introduce a large coherent moving bounding box with strong horizontal/vertical structural edges
 *   (windshield, wheels, body panels, headlights) and solid fill density.
 */
object VehicleShadowClassifier {
    data class MotionMetrics(
        val changedPixels: Int,
        val bboxWidthFrac: Float,
        val bboxHeightFrac: Float,
        val bboxAreaFrac: Float,
        val aspectRatio: Float,
        val fillDensity: Float,
        val meanEdgeEnergy: Float,
        val isVehicleCandidate: Boolean
    )

    fun analyze(
        prevLuma: ByteArray,
        currLuma: ByteArray,
        width: Int,
        height: Int,
        roiMask: BooleanArray? = null
    ): MotionMetrics {
        val total = width * height
        if (width < 16 || height < 16 || prevLuma.size < total || currLuma.size < total) {
            return MotionMetrics(0, 0f, 0f, 0f, 0f, 0f, 0f, false)
        }
        var minX = width
        var maxX = -1
        var minY = height
        var maxY = -1
        var changed = 0
        var edgeSum = 0L
        var edgeCount = 0

        for (y in 1 until height - 1) {
            val rowOff = y * width
            for (x in 1 until width - 1) {
                val idx = rowOff + x
                if (roiMask != null && idx < roiMask.size && !roiMask[idx]) continue
                val cur = currLuma[idx].toInt() and 0xFF
                val prv = prevLuma[idx].toInt() and 0xFF
                val diff = abs(cur - prv)
                if (diff > 24) {
                    changed++
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y

                    // Structural edge energy delta (high on vehicle panels/grille/wheels, near-zero on diffuse shadows!)
                    val curGx = abs((currLuma[idx + 1].toInt() and 0xFF) - (currLuma[idx - 1].toInt() and 0xFF))
                    val curGy = abs((currLuma[idx + width].toInt() and 0xFF) - (currLuma[idx - width].toInt() and 0xFF))
                    val prvGx = abs((prevLuma[idx + 1].toInt() and 0xFF) - (prevLuma[idx - 1].toInt() and 0xFF))
                    val prvGy = abs((prevLuma[idx + width].toInt() and 0xFF) - (prevLuma[idx - width].toInt() and 0xFF))
                    val edgeDelta = abs((curGx + curGy) - (prvGx + prvGy))
                    edgeSum += edgeDelta
                    edgeCount++
                }
            }
        }

        if (changed < 40 || maxX <= minX || maxY <= minY) {
            return MotionMetrics(changed, 0f, 0f, 0f, 0f, 0f, 0f, false)
        }

        val bw = (maxX - minX + 1).toFloat()
        val bh = (maxY - minY + 1).toFloat()
        val wFrac = bw / width.toFloat()
        val hFrac = bh / height.toFloat()
        val bboxArea = bw * bh
        val bboxAreaFrac = bboxArea / total.toFloat()
        val aspect = bw / bh
        val fillDensity = (changed.toFloat() / bboxArea).coerceIn(0f, 1f)
        val meanEdgeEnergy = if (edgeCount > 0) edgeSum.toFloat() / edgeCount.toFloat() else 0f

        // Coherent vehicle signature: substantial horizontal/solid body + strong structural edge change (rejects soft shadows & wind leaves!)
        val isVehicle = wFrac >= 0.24f &&
            hFrac >= 0.16f &&
            bboxAreaFrac in 0.08f..0.82f &&
            aspect in 0.75f..3.8f &&
            fillDensity >= 0.26f &&
            meanEdgeEnergy >= 18f

        return MotionMetrics(
            changedPixels = changed,
            bboxWidthFrac = wFrac,
            bboxHeightFrac = hFrac,
            bboxAreaFrac = bboxAreaFrac,
            aspectRatio = aspect,
            fillDensity = fillDensity,
            meanEdgeEnergy = meanEdgeEnergy,
            isVehicleCandidate = isVehicle
        )
    }
}
