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
    GUARD_COOLING_DOWN,
    CELLULAR_BUDGET_EXCEEDED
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
    ALERT_PERSON,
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
    val personCandidate: Boolean = false,
    val personBlobCount: Int = 0,
    val isNightIr: Boolean = false,
    val latestSnapshotUrl: String? = null
)

object HeadlessBurstPolicy {
    const val MOTION_COOLDOWN_MS = 45_000L
    const val CELLULAR_MOTION_COOLDOWN_MS = 120_000L
    const val CELLULAR_HOURLY_MOTION_CAP = 6
    const val DOORBELL_COOLDOWN_MS = 15_000L
    const val CONNECT_TIMEOUT_MS = 12_000L
    const val FRESH_INITIAL_TRIGGER_WINDOW_MS = 35_000L
    const val KNOWN_EARLY_EXIT_MIN_MS = 3_000L
    const val KNOWN_SHARP_THRESHOLD = 28f
    const val NORMAL_WINDOW_MS = 7_000L
    const val CELLULAR_NORMAL_WINDOW_MS = 5_000L
    const val EXTENDED_WINDOW_MS = 20_000L
    const val CELLULAR_EXTENDED_WINDOW_MS = 10_000L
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
        BurstSkipReason.CELLULAR_BUDGET_EXCEEDED -> "تم بلوغ الحد الساعي لتوفير بيانات الجوال"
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
        lastBurstEndMs: Long,
        recentCellularMotionBurstsLastHour: Int = 0
    ): BurstSkipReason {
        if (!enabled || !onDeviceAiEnabled) return BurstSkipReason.DISABLED
        if (hasActiveSession || foregroundLiveRequested) return BurstSkipReason.FOREGROUND_ACTIVE
        if (cameraRebooting) return BurstSkipReason.CAMERA_REBOOTING
        if (guardCoolingDown) return BurstSkipReason.GUARD_COOLING_DOWN
        if (!isOnline) return BurstSkipReason.OFFLINE
        if (isCellular && !allowCellular) return BurstSkipReason.CELLULAR_DISALLOWED
        if (!isCharging && batteryPct in 1 until minBatteryPct) return BurstSkipReason.LOW_BATTERY

        // Protect 4G/5G data plans against windy/busy-street motion burst storms (DOORBELL is never capped!)
        if (trigger == BurstTriggerKind.MOTION && isCellular && recentCellularMotionBurstsLastHour >= CELLULAR_HOURLY_MOTION_CAP) {
            return BurstSkipReason.CELLULAR_BUDGET_EXCEEDED
        }

        val cooldown = when {
            trigger == BurstTriggerKind.DOORBELL -> DOORBELL_COOLDOWN_MS
            isCellular -> CELLULAR_MOTION_COOLDOWN_MS
            else -> MOTION_COOLDOWN_MS
        }
        if (lastBurstEndMs > 0L && (nowMs - lastBurstEndMs) < cooldown) {
            return BurstSkipReason.COOLDOWN_ACTIVE
        }
        return BurstSkipReason.NONE
    }

    /**
     * When Tuya's exact-moment alarm snapshot already succeeded (`SAVED_NEEDS_OPTIONAL_BURST`),
     * skip expensive WebRTC follow-up bursts on metered 4G/5G daytime motion to prevent data drain.
     */
    fun shouldRunFollowUpBurstAfterInstantSnapshot(
        isCellular: Boolean,
        allowCellular: Boolean,
        isNight: Boolean
    ): Boolean {
        if (!isCellular) return true
        return allowCellular && isNight
    }

    /**
     * Evaluates whether an active Headless burst should continue analyzing, extend up to 20s (10s on 4G/5G), or close immediately.
     */
    fun evaluateWindow(
        elapsedSinceBurstStartMs: Long,
        elapsedSinceFirstFrameMs: Long,
        preemptRequested: Boolean,
        knownConfirmedFrames: Int,
        bestKnownSharpness: Float,
        unknownConfirmed: Boolean,
        suspiciousActive: Boolean,
        nightWatchActive: Boolean,
        isCellular: Boolean = false
    ): HeadlessBurstAction {
        if (preemptRequested) return HeadlessBurstAction.STOP_PREEMPTED
        if (elapsedSinceBurstStartMs >= HARD_WATCHDOG_MS) return HeadlessBurstAction.STOP_HARD_WATCHDOG

        val normalWindowMs = if (isCellular) CELLULAR_NORMAL_WINDOW_MS else NORMAL_WINDOW_MS
        val extendedWindowMs = if (isCellular) CELLULAR_EXTENDED_WINDOW_MS else EXTENDED_WINDOW_MS

        val shouldExtend = unknownConfirmed || suspiciousActive || (nightWatchActive && unknownConfirmed)
        if (shouldExtend) {
            return if (elapsedSinceFirstFrameMs >= extendedWindowMs) {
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

        if (elapsedSinceFirstFrameMs >= normalWindowMs) {
            return HeadlessBurstAction.STOP_NORMAL_TIMEOUT
        }
        return HeadlessBurstAction.CONTINUE
    }

    /**
     * Decides final notification behavior when a motion burst ends WITHOUT detecting a clear frontal face.
     * - `personConfirmed = true`: ALWAYS alerts (`ALERT_PERSON`) so walking night-IR pedestrians are NEVER misclassified as shadows!
     * - `vehicleConfirmed = true`: alerts (`ALERT_VEHICLE`).
     * - `!motionDetected && hasCameraFrame`: genuine hardware motion trigger whose visitor already stepped past
     *   before WebRTC connected (calm doorway now -> NOT continuous swaying tree wind!) -> alerts (`ALERT_MOTION`) WITH photo!
     * - Continuous non-person/non-vehicle motion (`motionDetected = true`) with `peopleVehiclesOnly = true`: mutes wind/shadow (`SILENT_LOG_ONLY`).
     */
    fun decideNonFaceNotification(
        peopleVehiclesOnly: Boolean,
        vehicleConfirmed: Boolean,
        motionDetected: Boolean,
        personConfirmed: Boolean = false,
        hasCameraFrame: Boolean = false
    ): NonFaceAlertDecision {
        if (personConfirmed) return NonFaceAlertDecision.ALERT_PERSON
        if (vehicleConfirmed) return NonFaceAlertDecision.ALERT_VEHICLE
        if (!motionDetected && hasCameraFrame) return NonFaceAlertDecision.ALERT_MOTION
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
 * - Tier 5 (`KNOWN_FACE`): prefers highest sharpness / confidence
 * - Tier 4 (`UNKNOWN_FACE`): prefers earliest clear unknown face frame
 * - Tier 3 (`PERSON_SILHOUETTE`): prefers earliest coherent upright human silhouette frame
 * - Tier 2 (`ACTIVE_MOTION_OR_VEHICLE`): prefers EARLIEST active motion/vehicle frame
 * - Tier 1 (`FIRST_CLEAR`): locks strictly onto the VERY FIRST non-blank decoded frame (closest to trigger time!)
 */
enum class HeadlessFrameTier(val rank: Int) {
    NONE(0),
    FIRST_CLEAR(1),
    ACTIVE_MOTION_OR_VEHICLE(2),
    PERSON_SILHOUETTE(3),
    UNKNOWN_FACE(4),
    KNOWN_FACE(5)
}

object HeadlessFrameSelector {
    fun classifyFrame(
        nonBlank: Boolean,
        knownFaceCount: Int,
        unknownFaceDetected: Boolean,
        motionInRoi: Boolean,
        vehicleCandidate: Boolean,
        personCandidate: Boolean = false
    ): HeadlessFrameTier {
        if (!nonBlank) return HeadlessFrameTier.NONE
        return when {
            knownFaceCount > 0 -> HeadlessFrameTier.KNOWN_FACE
            unknownFaceDetected -> HeadlessFrameTier.UNKNOWN_FACE
            personCandidate -> HeadlessFrameTier.PERSON_SILHOUETTE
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
        val isVehicleCandidate: Boolean,
        val isPersonCandidate: Boolean = false,
        val personBlobCount: Int = 0,
        val isLowLightScene: Boolean = false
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

        // Pass 1: Estimate frame mean luma & global illumination shift (adapts cleanly to Night-IR vs daylight!)
        var lumSum = 0L
        var signedDiffSum = 0L
        var roiCount = 0
        for (i in 0 until total) {
            if (roiMask != null && i < roiMask.size && !roiMask[i]) continue
            val cur = currLuma[i].toInt() and 0xFF
            val prv = prevLuma[i].toInt() and 0xFF
            lumSum += cur
            signedDiffSum += (cur - prv)
            roiCount++
        }
        val meanLum = if (roiCount > 0) lumSum.toFloat() / roiCount.toFloat() else 128f
        val globalMeanShift = if (roiCount > 0) (signedDiffSum.toFloat() / roiCount.toFloat()) else 0f
        val isLowLight = meanLum < 92f

        // Adaptive Night-IR thresholds: dim IR walkers often differ by 14..22 luma levels rather than >24!
        val diffThresh = when {
            meanLum < 60f -> 14
            meanLum < 95f -> 17
            else -> 22
        }
        val edgeScale = (meanLum / 120f).coerceIn(0.42f, 1.0f)

        // Pass 2: Build foreground binary mask + global bounding stats + per-pixel structural edge delta
        val fgMask = BooleanArray(total)
        val edgeMap = IntArray(total)
        var minX = width
        var maxX = -1
        var minY = height
        var maxY = -1
        var changed = 0
        var edgeSum = 0L
        var edgeCount = 0

        // Reject sudden whole-frame AGC / IR-LED / porch-light jumps (|globalMeanShift| > 32)
        if (abs(globalMeanShift) > 32f) {
            return MotionMetrics(0, 0f, 0f, 0f, 0f, 0f, 0f, false, false, 0, isLowLight)
        }

        // Only subtract small uniform global auto-exposure shift if nearly half the scene shifted uniformly
        val rawShiftedApprox = if (abs(globalMeanShift) in 4f..32f) {
            var uniformHits = 0
            val shiftInt = globalMeanShift.toInt()
            for (i in 0 until total step 4) {
                if (roiMask != null && i < roiMask.size && !roiMask[i]) continue
                val d = (currLuma[i].toInt() and 0xFF) - (prevLuma[i].toInt() and 0xFF)
                if (abs(d - shiftInt) <= 6) uniformHits++
            }
            if (roiCount > 0 && (uniformHits * 4).toFloat() / roiCount.toFloat() > 0.55f) shiftInt else 0
        } else 0

        for (y in 1 until height - 1) {
            val rowOff = y * width
            for (x in 1 until width - 1) {
                val idx = rowOff + x
                if (roiMask != null && idx < roiMask.size && !roiMask[idx]) continue
                val cur = currLuma[idx].toInt() and 0xFF
                val prv = prevLuma[idx].toInt() and 0xFF
                val diff = abs((cur - prv) - rawShiftedApprox)
                if (diff > diffThresh) {
                    fgMask[idx] = true
                    changed++
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y

                    // Structural edge energy delta (high on human silhouettes & vehicle bodies, near-zero on diffuse shadows!)
                    val curGx = abs((currLuma[idx + 1].toInt() and 0xFF) - (currLuma[idx - 1].toInt() and 0xFF))
                    val curGy = abs((currLuma[idx + width].toInt() and 0xFF) - (currLuma[idx - width].toInt() and 0xFF))
                    val prvGx = abs((prevLuma[idx + 1].toInt() and 0xFF) - (prevLuma[idx - 1].toInt() and 0xFF))
                    val prvGy = abs((prevLuma[idx + width].toInt() and 0xFF) - (prevLuma[idx - width].toInt() and 0xFF))
                    val edgeDelta = abs((curGx + curGy) - (prvGx + prvGy))
                    edgeMap[idx] = edgeDelta
                    edgeSum += edgeDelta
                    edgeCount++
                }
            }
        }

        if (changed < 32 || maxX <= minX || maxY <= minY ||
            (roiCount > 0 && changed.toFloat() / roiCount.toFloat() > 0.65f)
        ) {
            return MotionMetrics(changed, 0f, 0f, 0f, 0f, 0f, 0f, false, false, 0, isLowLight)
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

        // Pass 3: Fast 4-connected component labeling (CCL) so 2+ walking people are measured individually
        // instead of smeared into one sparse low-density global box!
        val visited = BooleanArray(total)
        val queue = IntArray(total)
        var personBlobs = 0
        var personComponentCount = 0
        var personAreaSum = 0f
        var componentVehicle = false
        val minPersonEdge = (11.0f * edgeScale).coerceAtLeast(5.5f)
        val minVehicleEdge = (18.0f * edgeScale).coerceAtLeast(9.0f)
        val minPersonPix = if (isLowLight) 38 else 64
        val minPersonHFrac = if (isLowLight) 0.14f else 0.18f
        val minPersonArea = if (isLowLight) 0.004f else 0.008f
        val minPersonFill = if (isLowLight) 0.25f else 0.34f
        val minPersonBottomYFrac = if (isLowLight) 0.36f else 0.46f
        val effPersonEdge = if (isLowLight) minPersonEdge else (minPersonEdge * 1.15f)

        for (y in minY..maxY) {
            val rowOff = y * width
            for (x in minX..maxX) {
                val startIdx = rowOff + x
                if (!fgMask[startIdx] || visited[startIdx]) continue
                var head = 0
                var tail = 0
                queue[tail++] = startIdx
                visited[startIdx] = true
                var cMinX = x; var cMaxX = x
                var cMinY = y; var cMaxY = y
                var cPix = 0
                var cEdge = 0L

                while (head < tail) {
                    val u = queue[head++]
                    val ux = u % width
                    val uy = u / width
                    cPix++
                    cEdge += edgeMap[u]
                    if (ux < cMinX) cMinX = ux
                    if (ux > cMaxX) cMaxX = ux
                    if (uy < cMinY) cMinY = uy
                    if (uy > cMaxY) cMaxY = uy

                    // 4-connected neighbors
                    val n1 = u - 1
                    if (ux > 1 && fgMask[n1] && !visited[n1]) { visited[n1] = true; queue[tail++] = n1 }
                    val n2 = u + 1
                    if (ux < width - 2 && fgMask[n2] && !visited[n2]) { visited[n2] = true; queue[tail++] = n2 }
                    val n3 = u - width
                    if (uy > 1 && fgMask[n3] && !visited[n3]) { visited[n3] = true; queue[tail++] = n3 }
                    val n4 = u + width
                    if (uy < height - 2 && fgMask[n4] && !visited[n4]) { visited[n4] = true; queue[tail++] = n4 }
                }

                if (cPix < 36) continue // Ignore tiny noise / moths / wind leaves
                val cw = (cMaxX - cMinX + 1).toFloat()
                val ch = (cMaxY - cMinY + 1).toFloat()
                val cwFrac = cw / width.toFloat()
                val chFrac = ch / height.toFloat()
                val cAreaFrac = (cw * ch) / total.toFloat()
                val cAspect = cw / ch
                val cFill = (cPix.toFloat() / (cw * ch)).coerceIn(0f, 1f)
                val cMeanEdge = cEdge.toFloat() / cPix.toFloat()
                val cBottomYFrac = cMaxY.toFloat() / height.toFloat()

                // Reject upper-canopy hanging tree leaves / sky flicker (real doorway pedestrians extend into ground zone!)
                val reachesGroundZone = cBottomYFrac >= minPersonBottomYFrac

                // Coherent upright human silhouette check FIRST so close-up touching pedestrian pairs (aspect 0.95..1.35)
                // are NEVER misclassified as a vehicle! Rejects diffuse shadows (low cMeanEdge) & wind foliage.
                val isUprightPerson = reachesGroundZone &&
                    cPix >= minPersonPix &&
                    chFrac >= minPersonHFrac &&
                    cwFrac in 0.03f..0.40f &&
                    cAreaFrac in minPersonArea..0.38f &&
                    cAspect in 0.16f..0.95f &&
                    cFill >= minPersonFill &&
                    cMeanEdge >= effPersonEdge
                // Pair walking closely side-by-side touching in silhouette (wider upright pair, still tall & high-edge)
                val isTouchingPair = !isUprightPerson &&
                    reachesGroundZone &&
                    cPix >= minPersonPix &&
                    chFrac >= 0.20f &&
                    cwFrac in 0.12f..0.46f &&
                    cAspect in 0.95f..1.35f &&
                    cFill >= (minPersonFill + 0.02f) &&
                    cMeanEdge >= effPersonEdge * 1.1f
                if (isUprightPerson) {
                    personBlobs++
                    personComponentCount++
                    personAreaSum += cAreaFrac
                    continue
                } else if (isTouchingPair) {
                    personBlobs += 2
                    personComponentCount++
                    personAreaSum += cAreaFrac
                    continue
                }

                // Component vehicle check: large wide horizontal ground-zone body with strong structural edges
                val isCompVehicle = reachesGroundZone &&
                    cwFrac >= 0.24f &&
                    chFrac >= 0.16f &&
                    cAreaFrac in 0.08f..0.82f &&
                    cAspect in 1.36f..3.8f &&
                    cFill >= 0.26f &&
                    cMeanEdge >= minVehicleEdge
                if (isCompVehicle) {
                    componentVehicle = true
                }
            }
        }

        // Reject scattered windy-foliage bursts (>= 4 tiny disconnected blobs averaging < 2.5% frame area = leaves, not 5 people!)
        val avgPersonArea = if (personComponentCount > 0) personAreaSum / personComponentCount.toFloat() else 0f
        var rejectedFoliageSwarm = false
        if (!isLowLight && personComponentCount >= 4 && avgPersonArea < 0.025f) {
            personBlobs = 0
            rejectedFoliageSwarm = true
        }

        // Global vehicle signature (strictly gated on ground-zone reach and non-foliage-swarm so swaying tree
        // canopies in the upper frame can NEVER fall through into false "vehicle" alerts!)
        val globalBottomYFrac = maxY.toFloat() / height.toFloat()
        val globalVehicle = globalBottomYFrac >= minPersonBottomYFrac &&
            !rejectedFoliageSwarm &&
            wFrac >= 0.24f &&
            hFrac >= 0.16f &&
            bboxAreaFrac in 0.08f..0.82f &&
            aspect in 0.75f..3.8f &&
            fillDensity >= 0.26f &&
            meanEdgeEnergy >= minVehicleEdge &&
            personBlobs == 0

        val isVehicle = componentVehicle || globalVehicle
        val isPerson = !isVehicle && personBlobs >= 1

        return MotionMetrics(
            changedPixels = changed,
            bboxWidthFrac = wFrac,
            bboxHeightFrac = hFrac,
            bboxAreaFrac = bboxAreaFrac,
            aspectRatio = aspect,
            fillDensity = fillDensity,
            meanEdgeEnergy = meanEdgeEnergy,
            isVehicleCandidate = isVehicle,
            isPersonCandidate = isPerson,
            personBlobCount = if (isPerson) personBlobs.coerceAtMost(4) else 0,
            isLowLightScene = isLowLight
        )
    }
}
