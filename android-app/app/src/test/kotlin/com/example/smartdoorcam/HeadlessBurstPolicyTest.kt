package com.example.smartdoorcam

import org.junit.Assert.*
import org.junit.Test

class HeadlessBurstPolicyTest {

    @Test
    fun preFlightEnforcesForegroundPriorityBatteryCellularAndCooldownGuards() {
        val t0 = 5_000_000L

        // Ready on Wi-Fi and 4G/5G (default allowCellular = true)
        assertEquals(
            BurstSkipReason.NONE,
            HeadlessBurstPolicy.evaluatePreFlight(
                enabled = true,
                onDeviceAiEnabled = true,
                trigger = BurstTriggerKind.MOTION,
                hasActiveSession = false,
                foregroundLiveRequested = false,
                cameraRebooting = false,
                guardCoolingDown = false,
                isOnline = true,
                isCellular = true,
                allowCellular = true,
                batteryPct = 65,
                isCharging = false,
                minBatteryPct = 15,
                nowMs = t0,
                lastBurstEndMs = 0L
            )
        )

        // Foreground active session MUST block background burst (0 conflict!)
        assertEquals(
            BurstSkipReason.FOREGROUND_ACTIVE,
            HeadlessBurstPolicy.evaluatePreFlight(
                enabled = true, onDeviceAiEnabled = true, trigger = BurstTriggerKind.DOORBELL,
                hasActiveSession = true, foregroundLiveRequested = false, cameraRebooting = false,
                guardCoolingDown = false, isOnline = true, isCellular = false, allowCellular = true,
                batteryPct = 80, isCharging = false, minBatteryPct = 15, nowMs = t0, lastBurstEndMs = 0L
            )
        )

        // Camera rebooting blocks burst
        assertEquals(
            BurstSkipReason.CAMERA_REBOOTING,
            HeadlessBurstPolicy.evaluatePreFlight(
                enabled = true, onDeviceAiEnabled = true, trigger = BurstTriggerKind.MOTION,
                hasActiveSession = false, foregroundLiveRequested = false, cameraRebooting = true,
                guardCoolingDown = false, isOnline = true, isCellular = false, allowCellular = true,
                batteryPct = 80, isCharging = false, minBatteryPct = 15, nowMs = t0, lastBurstEndMs = 0L
            )
        )

        // Cellular disallowed when user switches to Wi-Fi-only
        assertEquals(
            BurstSkipReason.CELLULAR_DISALLOWED,
            HeadlessBurstPolicy.evaluatePreFlight(
                enabled = true, onDeviceAiEnabled = true, trigger = BurstTriggerKind.MOTION,
                hasActiveSession = false, foregroundLiveRequested = false, cameraRebooting = false,
                guardCoolingDown = false, isOnline = true, isCellular = true, allowCellular = false,
                batteryPct = 80, isCharging = false, minBatteryPct = 15, nowMs = t0, lastBurstEndMs = 0L
            )
        )

        // Low battery blocks unplugged, but allows when plugged in / charging!
        assertEquals(
            BurstSkipReason.LOW_BATTERY,
            HeadlessBurstPolicy.evaluatePreFlight(
                enabled = true, onDeviceAiEnabled = true, trigger = BurstTriggerKind.MOTION,
                hasActiveSession = false, foregroundLiveRequested = false, cameraRebooting = false,
                guardCoolingDown = false, isOnline = true, isCellular = false, allowCellular = true,
                batteryPct = 10, isCharging = false, minBatteryPct = 15, nowMs = t0, lastBurstEndMs = 0L
            )
        )
        assertEquals(
            BurstSkipReason.NONE,
            HeadlessBurstPolicy.evaluatePreFlight(
                enabled = true, onDeviceAiEnabled = true, trigger = BurstTriggerKind.MOTION,
                hasActiveSession = false, foregroundLiveRequested = false, cameraRebooting = false,
                guardCoolingDown = false, isOnline = true, isCellular = false, allowCellular = true,
                batteryPct = 10, isCharging = true, minBatteryPct = 15, nowMs = t0, lastBurstEndMs = 0L
            )
        )

        // Cooldown: 20s after previous burst blocks MOTION (45s), but ALLOWS DOORBELL (15s)!
        assertEquals(
            BurstSkipReason.COOLDOWN_ACTIVE,
            HeadlessBurstPolicy.evaluatePreFlight(
                enabled = true, onDeviceAiEnabled = true, trigger = BurstTriggerKind.MOTION,
                hasActiveSession = false, foregroundLiveRequested = false, cameraRebooting = false,
                guardCoolingDown = false, isOnline = true, isCellular = false, allowCellular = true,
                batteryPct = 80, isCharging = false, minBatteryPct = 15, nowMs = t0 + 20_000L, lastBurstEndMs = t0
            )
        )
        assertEquals(
            BurstSkipReason.NONE,
            HeadlessBurstPolicy.evaluatePreFlight(
                enabled = true, onDeviceAiEnabled = true, trigger = BurstTriggerKind.DOORBELL,
                hasActiveSession = false, foregroundLiveRequested = false, cameraRebooting = false,
                guardCoolingDown = false, isOnline = true, isCellular = false, allowCellular = true,
                batteryPct = 80, isCharging = false, minBatteryPct = 15, nowMs = t0 + 20_000L, lastBurstEndMs = t0
            )
        )
    }

    @Test
    fun dynamicWindowEarlyExitsOnKnownExtendsOnUnknownAndRespectsHardWatchdog() {
        // Known sharp hit after 3.5s -> immediate early exit!
        assertEquals(
            HeadlessBurstAction.STOP_KNOWN_CONFIRMED,
            HeadlessBurstPolicy.evaluateWindow(
                elapsedSinceBurstStartMs = 5_000L,
                elapsedSinceFirstFrameMs = 3_500L,
                preemptRequested = false,
                knownConfirmedFrames = 1,
                bestKnownSharpness = 35f,
                unknownConfirmed = false,
                suspiciousActive = false,
                nightWatchActive = false
            )
        )

        // No face after 7.2s -> normal close (frees camera slot fast!)
        assertEquals(
            HeadlessBurstAction.STOP_NORMAL_TIMEOUT,
            HeadlessBurstPolicy.evaluateWindow(
                elapsedSinceBurstStartMs = 9_000L,
                elapsedSinceFirstFrameMs = 7_200L,
                preemptRequested = false,
                knownConfirmedFrames = 0,
                bestKnownSharpness = 0f,
                unknownConfirmed = false,
                suspiciousActive = false,
                nightWatchActive = false
            )
        )

        // Unknown confirmed at 12s -> CONTINUES (extended up to 20s for loitering/tamper!)
        assertEquals(
            HeadlessBurstAction.CONTINUE,
            HeadlessBurstPolicy.evaluateWindow(
                elapsedSinceBurstStartMs = 14_000L,
                elapsedSinceFirstFrameMs = 12_000L,
                preemptRequested = false,
                knownConfirmedFrames = 0,
                bestKnownSharpness = 0f,
                unknownConfirmed = true,
                suspiciousActive = false,
                nightWatchActive = false
            )
        )

        // Unknown confirmed at 20.5s -> closes cleanly
        assertEquals(
            HeadlessBurstAction.STOP_EXTENDED_TIMEOUT,
            HeadlessBurstPolicy.evaluateWindow(
                elapsedSinceBurstStartMs = 22_000L,
                elapsedSinceFirstFrameMs = 20_500L,
                preemptRequested = false,
                knownConfirmedFrames = 0,
                bestKnownSharpness = 0f,
                unknownConfirmed = true,
                suspiciousActive = false,
                nightWatchActive = false
            )
        )

        // Hard 25s watchdog ALWAYS stops even if first-frame elapsed is small
        assertEquals(
            HeadlessBurstAction.STOP_HARD_WATCHDOG,
            HeadlessBurstPolicy.evaluateWindow(
                elapsedSinceBurstStartMs = 25_000L,
                elapsedSinceFirstFrameMs = 5_000L,
                preemptRequested = false,
                knownConfirmedFrames = 0,
                bestKnownSharpness = 0f,
                unknownConfirmed = true,
                suspiciousActive = true,
                nightWatchActive = true
            )
        )

        // Foreground preempt ALWAYS wins immediately
        assertEquals(
            HeadlessBurstAction.STOP_PREEMPTED,
            HeadlessBurstPolicy.evaluateWindow(
                elapsedSinceBurstStartMs = 2_000L,
                elapsedSinceFirstFrameMs = 1_000L,
                preemptRequested = true,
                knownConfirmedFrames = 0,
                bestKnownSharpness = 0f,
                unknownConfirmed = true,
                suspiciousActive = true,
                nightWatchActive = false
            )
        )
    }

    @Test
    fun vehicleShadowClassifierDetectsCoherentVehicleAndMutesDiffuseShadows() {
        val w = 160
        val h = 90
        val base = ByteArray(w * h) { 120.toByte() }

        // 1) Diffuse cloud shadow: smoothly darkens large area by -30 with ZERO structural edge change!
        val shadowFrame = base.copyOf()
        for (y in 20 until 75) {
            for (x in 25 until 135) {
                shadowFrame[y * w + x] = 88.toByte()
            }
        }
        val shadowMetrics = VehicleShadowClassifier.analyze(base, shadowFrame, w, h)
        assertFalse(
            "Diffuse cloud shadow must NOT trigger Vehicle alert (edge=${shadowMetrics.meanEdgeEnergy})",
            shadowMetrics.isVehicleCandidate
        )

        // 2) Coherent Vehicle: structured rectangular vehicle body with bright headlights, dark windshield & grille lines!
        val vehicleFrame = base.copyOf()
        for (y in 35 until 72) {
            for (x in 30 until 110) {
                val px = when {
                    y in 42..52 && x in 42..98 -> 25 // dark windshield
                    y in 56..63 && (x in 34..46 || x in 94..106) -> 240 // bright headlights
                    y in 56..66 && x in 50..90 && (x % 4 < 2) -> 30 // radiator grille bars
                    else -> 215 // metallic car body
                }
                vehicleFrame[y * w + x] = px.toByte()
            }
        }
        val vehicleMetrics = VehicleShadowClassifier.analyze(base, vehicleFrame, w, h)
        assertTrue(
            "Structured vehicle must be detected (w=${vehicleMetrics.bboxWidthFrac}, fill=${vehicleMetrics.fillDensity}, edge=${vehicleMetrics.meanEdgeEnergy})",
            vehicleMetrics.isVehicleCandidate
        )

        // 3) Policy decision: peopleVehiclesOnly=true -> Vehicle alerts, Shadow logs silently!
        assertEquals(
            NonFaceAlertDecision.ALERT_VEHICLE,
            HeadlessBurstPolicy.decideNonFaceNotification(peopleVehiclesOnly = true, vehicleConfirmed = true, motionDetected = true)
        )
        assertEquals(
            NonFaceAlertDecision.SILENT_LOG_ONLY,
            HeadlessBurstPolicy.decideNonFaceNotification(peopleVehiclesOnly = true, vehicleConfirmed = false, motionDetected = true)
        )
        assertEquals(
            NonFaceAlertDecision.ALERT_MOTION,
            HeadlessBurstPolicy.decideNonFaceNotification(peopleVehiclesOnly = false, vehicleConfirmed = false, motionDetected = true)
        )
    }

    @Test
    fun tuyaSdpSanitizerAndIceCandidateFilterMatchHardwareRules() {
        val raw = "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\na=extmap:1 urn:ietf:params:rtp-hdrext:ssrc-audio-level\r\na=candidate:1 1 udp 2122260223 192.168.1.5 50000 typ host\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\n"
        val clean = HeadlessBurstPolicy.sanitizeTuyaOfferSdp(raw)
        assertFalse(clean.contains("a=extmap"))
        assertFalse(clean.contains("a=candidate:"))
        assertTrue(clean.contains("m=video 9"))

        assertTrue(HeadlessBurstPolicy.isValidTuyaLocalCandidate("candidate:1 1 udp 2122260223 192.168.1.5 50000 typ host"))
        assertFalse(HeadlessBurstPolicy.isValidTuyaLocalCandidate("candidate:1 1 udp 2122260223 abc.local 50000 typ host"))
        assertFalse(HeadlessBurstPolicy.isValidTuyaLocalCandidate("candidate:1 1 udp 2122260223 169.254.1.2 50000 typ host"))
        assertFalse(HeadlessBurstPolicy.isValidTuyaLocalCandidate("candidate:1 1 udp 2122260223 fe80::1 50000 typ host"))
    }

    @Test
    fun freshInitialTriggerIsNotSwallowedAndPersistedTimestampsDeduplicate() {
        val now = 2_000_000L
        // Fresh motion 10s ago right after user enabled background AI -> MUST fire!
        assertTrue(HeadlessBurstPolicy.shouldFireTriggerOnPoll(persistedLastTs = 0L, incomingTs = now - 10_000L, nowMs = now))
        // Old motion 5 minutes ago on initial baseline -> MUST NOT fire!
        assertFalse(HeadlessBurstPolicy.shouldFireTriggerOnPoll(persistedLastTs = 0L, incomingTs = now - 300_000L, nowMs = now))
        // Persisted timestamp already seen -> MUST NOT double-fire!
        assertFalse(HeadlessBurstPolicy.shouldFireTriggerOnPoll(persistedLastTs = now - 10_000L, incomingTs = now - 10_000L, nowMs = now))
        // Strictly newer event after persisted timestamp -> MUST fire!
        assertTrue(HeadlessBurstPolicy.shouldFireTriggerOnPoll(persistedLastTs = now - 10_000L, incomingTs = now - 2_000L, nowMs = now))
    }

    @Test
    fun cellularDataBudgetEnforcesLongerCooldownHourlyMotionCapShortWindowsAndSkipsRedundantFollowUp() {
        val t0 = 9_000_000L

        // 1) Cellular motion cooldown is 120s (75s blocked on 4G/5G, allowed on Wi-Fi!)
        assertEquals(
            BurstSkipReason.COOLDOWN_ACTIVE,
            HeadlessBurstPolicy.evaluatePreFlight(
                enabled = true, onDeviceAiEnabled = true, trigger = BurstTriggerKind.MOTION,
                hasActiveSession = false, foregroundLiveRequested = false, cameraRebooting = false,
                guardCoolingDown = false, isOnline = true, isCellular = true, allowCellular = true,
                batteryPct = 80, isCharging = false, minBatteryPct = 15,
                nowMs = t0 + 75_000L, lastBurstEndMs = t0, recentCellularMotionBurstsLastHour = 1
            )
        )
        assertEquals(
            BurstSkipReason.NONE,
            HeadlessBurstPolicy.evaluatePreFlight(
                enabled = true, onDeviceAiEnabled = true, trigger = BurstTriggerKind.MOTION,
                hasActiveSession = false, foregroundLiveRequested = false, cameraRebooting = false,
                guardCoolingDown = false, isOnline = true, isCellular = false, allowCellular = true,
                batteryPct = 80, isCharging = false, minBatteryPct = 15,
                nowMs = t0 + 75_000L, lastBurstEndMs = t0, recentCellularMotionBurstsLastHour = 6
            )
        )

        // 2) Cellular hourly cap (6/hr) blocks 7th MOTION burst, NEVER blocks DOORBELL!
        assertEquals(
            BurstSkipReason.CELLULAR_BUDGET_EXCEEDED,
            HeadlessBurstPolicy.evaluatePreFlight(
                enabled = true, onDeviceAiEnabled = true, trigger = BurstTriggerKind.MOTION,
                hasActiveSession = false, foregroundLiveRequested = false, cameraRebooting = false,
                guardCoolingDown = false, isOnline = true, isCellular = true, allowCellular = true,
                batteryPct = 80, isCharging = false, minBatteryPct = 15,
                nowMs = t0 + 180_000L, lastBurstEndMs = t0,
                recentCellularMotionBurstsLastHour = HeadlessBurstPolicy.CELLULAR_HOURLY_MOTION_CAP
            )
        )
        assertEquals(
            BurstSkipReason.NONE,
            HeadlessBurstPolicy.evaluatePreFlight(
                enabled = true, onDeviceAiEnabled = true, trigger = BurstTriggerKind.DOORBELL,
                hasActiveSession = false, foregroundLiveRequested = false, cameraRebooting = false,
                guardCoolingDown = false, isOnline = true, isCellular = true, allowCellular = true,
                batteryPct = 80, isCharging = false, minBatteryPct = 15,
                nowMs = t0 + 180_000L, lastBurstEndMs = t0,
                recentCellularMotionBurstsLastHour = HeadlessBurstPolicy.CELLULAR_HOURLY_MOTION_CAP + 5
            )
        )

        // 3) Cellular windows cap normal at 5s and extended at 10s (halving 4G/5G video transfer!)
        assertEquals(
            HeadlessBurstAction.STOP_NORMAL_TIMEOUT,
            HeadlessBurstPolicy.evaluateWindow(
                elapsedSinceBurstStartMs = 7_000L, elapsedSinceFirstFrameMs = 5_100L,
                preemptRequested = false, knownConfirmedFrames = 0, bestKnownSharpness = 0f,
                unknownConfirmed = false, suspiciousActive = false, nightWatchActive = false,
                isCellular = true
            )
        )
        assertEquals(
            HeadlessBurstAction.STOP_EXTENDED_TIMEOUT,
            HeadlessBurstPolicy.evaluateWindow(
                elapsedSinceBurstStartMs = 12_000L, elapsedSinceFirstFrameMs = 10_200L,
                preemptRequested = false, knownConfirmedFrames = 0, bestKnownSharpness = 0f,
                unknownConfirmed = true, suspiciousActive = false, nightWatchActive = false,
                isCellular = true
            )
        )

        // 4) Follow-up burst after instant alarm snapshot skips daytime 4G/5G while allowing Wi-Fi & Night Watch
        assertFalse(HeadlessBurstPolicy.shouldRunFollowUpBurstAfterInstantSnapshot(isCellular = true, allowCellular = true, isNight = false))
        assertTrue(HeadlessBurstPolicy.shouldRunFollowUpBurstAfterInstantSnapshot(isCellular = true, allowCellular = true, isNight = true))
        assertTrue(HeadlessBurstPolicy.shouldRunFollowUpBurstAfterInstantSnapshot(isCellular = false, allowCellular = false, isNight = false))
    }
}
