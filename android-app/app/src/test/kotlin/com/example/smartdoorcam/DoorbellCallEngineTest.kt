package com.example.smartdoorcam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DoorbellCallEngineTest {

    @Test
    fun stateMachineTransitionsCoverRingEnrichMuteAnswerDeclineTimeoutAndEnd() {
        val t0 = 1_765_000_000_000L
        val ringing = DoorbellCallEngine.startRinging(
            callId = "call-1",
            startedAtMs = t0,
            timeoutSeconds = 40,
            source = DoorbellTriggerSource.PULSAR_INSTANT
        )
        assertTrue(ringing.photoLoading)
        assertNull(ringing.snapshotUrl)
        assertFalse(ringing.muted)
        assertEquals(40, DoorbellCallEngine.remainingSeconds(ringing, t0))
        assertEquals("00:00", DoorbellCallEngine.formatCallTimer(0))
        assertEquals("جاري التعرف على الزائر...", DoorbellCallEngine.visitorDisplayName(ringing))

        // Blank snapshotUrl must NOT spuriously bump photoVersion
        val blankSnap = DoorbellCallEngine.enrichRinging(
            current = ringing,
            callId = "call-1",
            snapshotUrl = "   "
        ) as DoorbellCallState.Ringing
        assertEquals(0L, blankSnap.photoVersion)
        assertTrue(blankSnap.photoLoading)

        // Live photo arrives first (before face identity finishes)
        val withPhoto = DoorbellCallEngine.enrichRinging(
            current = blankSnap,
            callId = "call-1",
            snapshotUrl = "/media/snapshots/doorbell_1.jpg",
            photoLoading = false
        ) as DoorbellCallState.Ringing
        assertFalse(withPhoto.photoLoading)
        assertEquals("/media/snapshots/doorbell_1.jpg", withPhoto.snapshotUrl)
        assertEquals(1L, withPhoto.photoVersion)
        assertEquals("زائر مجهول", DoorbellCallEngine.visitorDisplayName(withPhoto))

        // Same snapshotUrl with whitespace must NOT bump photoVersion again
        val sameSnap = DoorbellCallEngine.enrichRinging(
            current = withPhoto,
            callId = "call-1",
            snapshotUrl = " /media/snapshots/doorbell_1.jpg "
        ) as DoorbellCallState.Ringing
        assertEquals(1L, sameSnap.photoVersion)

        // Face recognition resolves known person (with clamped confidence)
        val withKnown = DoorbellCallEngine.enrichRinging(
            current = sameSnap,
            callId = "call-1",
            visitorName = "خليل",
            visitorRole = "عائلة",
            isKnown = true,
            matchConfidencePct = 140
        ) as DoorbellCallState.Ringing
        assertTrue(withKnown.isKnown)
        assertEquals("خليل", DoorbellCallEngine.visitorDisplayName(withKnown))
        assertEquals("عائلة", DoorbellCallEngine.visitorRoleBadge(withKnown))
        assertEquals(100, withKnown.matchConfidencePct)

        // Later unknown frame MUST NOT downgrade an already-confirmed known identity
        val afterUnknownFrame = DoorbellCallEngine.enrichRinging(
            current = withKnown,
            callId = "call-1",
            visitorName = "زائر مجهول",
            visitorRole = "مجهول",
            isKnown = false
        ) as DoorbellCallState.Ringing
        assertTrue(afterUnknownFrame.isKnown)
        assertEquals("خليل", afterUnknownFrame.visitorName)
        assertEquals("عائلة", afterUnknownFrame.visitorRole)

        // Switching to a different known person with null role must NOT leak previous person's role
        val diffKnown = DoorbellCallEngine.enrichRinging(
            current = afterUnknownFrame,
            callId = "call-1",
            visitorName = "أحمد",
            visitorRole = null,
            isKnown = true
        ) as DoorbellCallState.Ringing
        assertEquals("أحمد", diffKnown.visitorName)
        assertNull(diffKnown.visitorRole)

        // Stale callId enrichment is ignored
        val staleIgnored = DoorbellCallEngine.enrichRinging(
            current = afterUnknownFrame,
            callId = "old-call-0",
            snapshotUrl = "/media/snapshots/other.jpg"
        ) as DoorbellCallState.Ringing
        assertEquals("/media/snapshots/doorbell_1.jpg", staleIgnored.snapshotUrl)

        // Mute toggle works strictly on matching callId
        val muted = DoorbellCallEngine.toggleMute(staleIgnored, "call-1") as DoorbellCallState.Ringing
        assertTrue(muted.muted)
        assertTrue((DoorbellCallEngine.toggleMute(muted, "wrong-id") as DoorbellCallState.Ringing).muted)

        // Terminal transitions + idempotent end()
        val answered = DoorbellCallEngine.answer(muted, "call-1", t0 + 8_000L)
        assertTrue(answered is DoorbellCallState.Answered)
        assertEquals("خليل", (answered as DoorbellCallState.Answered).visitorName)

        val declined = DoorbellCallEngine.decline(muted, "call-1", t0 + 10_000L)
        assertTrue(declined is DoorbellCallState.Declined)

        val timedOut = DoorbellCallEngine.timeout(muted, "call-1", t0 + 40_000L)
        assertTrue(timedOut is DoorbellCallState.TimedOut)

        val ended = DoorbellCallEngine.end(timedOut, "call-1", t0 + 41_000L, "dismissed")
        assertTrue(ended is DoorbellCallState.Ended)
        assertEquals("dismissed", (ended as DoorbellCallState.Ended).reason)
        val endedTwice = DoorbellCallEngine.end(ended, "call-1", t0 + 99_000L, "overwritten")
        assertEquals(ended, endedTwice)
    }

    @Test
    fun timeoutBoundsEnforce35To45SecondsAndAccurateExpiryChecks() {
        assertEquals(35, DoorbellCallEngine.clampTimeoutSeconds(10))
        assertEquals(35, DoorbellCallEngine.clampTimeoutSeconds(35))
        assertEquals(40, DoorbellCallEngine.clampTimeoutSeconds(40))
        assertEquals(45, DoorbellCallEngine.clampTimeoutSeconds(45))
        assertEquals(45, DoorbellCallEngine.clampTimeoutSeconds(120))

        val t0 = 100_000L
        val r = DoorbellCallEngine.startRinging("c-t", t0, timeoutSeconds = 99)
        assertEquals(45, r.timeoutSeconds)
        assertFalse(DoorbellCallEngine.isTimedOut(r, t0 + 44_999L))
        assertEquals(1, DoorbellCallEngine.remainingSeconds(r, t0 + 44_000L))
        assertTrue(DoorbellCallEngine.isTimedOut(r, t0 + 45_000L))
        assertEquals(0, DoorbellCallEngine.remainingSeconds(r, t0 + 60_000L))
        assertEquals("01:05", DoorbellCallEngine.formatCallTimer(65))
    }

    @Test
    fun dedupPreventsDuplicateRingsHandlesClockStepBackEvictsOldIdsAndGuardsSimulator() {
        val baseWall = 2_000_000_000L
        val eventTs = 1_765_100_000_000L
        var history = DoorbellDedupSnapshot()

        // 1. Instant Pulsar event accepted when Idle
        val (d1, h1) = DoorbellCallEngine.evaluateAndRecordTrigger(
            currentState = DoorbellCallState.Idle,
            history = history,
            source = DoorbellTriggerSource.PULSAR_INSTANT,
            nowMs = baseWall,
            eventId = "msg-101",
            eventTimestampMs = eventTs
        )
        assertTrue(d1.accepted)
        assertEquals(DoorbellDedupReason.ACCEPTED, d1.reason)
        history = h1

        val activeCall = DoorbellCallEngine.startRinging("c1", baseWall, 40, DoorbellTriggerSource.PULSAR_INSTANT)

        // 2. Duplicate trigger AND simulator rejected while call is already active
        val (d2, _) = DoorbellCallEngine.evaluateAndRecordTrigger(
            currentState = activeCall,
            history = history,
            source = DoorbellTriggerSource.CLOUD_POLL,
            nowMs = baseWall + 2_000L,
            eventId = "poll-101",
            eventTimestampMs = eventTs + 500L
        )
        assertFalse(d2.accepted)
        assertEquals(DoorbellDedupReason.DUPLICATE_ACTIVE_CALL, d2.reason)

        val (dSimBusy, _) = DoorbellCallEngine.evaluateAndRecordTrigger(
            currentState = activeCall,
            history = history,
            source = DoorbellTriggerSource.SIMULATED_TEST,
            nowMs = baseWall + 2_000L
        )
        assertFalse(dSimBusy.accepted)
        assertEquals(DoorbellDedupReason.DUPLICATE_ACTIVE_CALL, dSimBusy.reason)

        // 3. Even after user declines at +5s, 15s cloud poll seeing the same doorbell press is deduplicated!
        val declined = DoorbellCallEngine.decline(activeCall, "c1", baseWall + 5_000L)
        val (d3, _) = DoorbellCallEngine.evaluateAndRecordTrigger(
            currentState = declined,
            history = history,
            source = DoorbellTriggerSource.CLOUD_POLL,
            nowMs = baseWall + 14_000L,
            eventId = "",
            eventTimestampMs = eventTs + 1_000L
        )
        assertFalse(d3.accepted)
        assertEquals(DoorbellDedupReason.DUPLICATE_TIMESTAMP, d3.reason)

        // 4. Duplicate eventId rejected even after cooldown
        val (d4, _) = DoorbellCallEngine.evaluateAndRecordTrigger(
            currentState = declined,
            history = history,
            source = DoorbellTriggerSource.PULSAR_INSTANT,
            nowMs = baseWall + 60_000L,
            eventId = "msg-101",
            eventTimestampMs = eventTs + 60_000L
        )
        assertFalse(d4.accepted)
        assertEquals(DoorbellDedupReason.DUPLICATE_EVENT_ID, d4.reason)

        // 5. Cooldown rejects rapid bounce before 20s even with newer timestamp
        val (d5, _) = DoorbellCallEngine.evaluateAndRecordTrigger(
            currentState = declined,
            history = history,
            source = DoorbellTriggerSource.PULSAR_INSTANT,
            nowMs = baseWall + 12_000L,
            eventId = "msg-102",
            eventTimestampMs = eventTs + 30_000L
        )
        assertFalse(d5.accepted)
        assertEquals(DoorbellDedupReason.COOLDOWN_ACTIVE, d5.reason)

        // 6. Backward NTP wall-clock step MUST NOT lock out a legitimately newer real press!
        val (dBackClock, _) = DoorbellCallEngine.evaluateAndRecordTrigger(
            currentState = declined,
            history = history,
            source = DoorbellTriggerSource.PULSAR_INSTANT,
            nowMs = baseWall - 300_000L,
            eventId = "msg-clock-step",
            eventTimestampMs = eventTs + 40_000L
        )
        assertTrue(dBackClock.accepted)

        // 7. Manual simulator bypasses real-event cooldown when idle
        val (dSim, _) = DoorbellCallEngine.evaluateAndRecordTrigger(
            currentState = declined,
            history = history,
            source = DoorbellTriggerSource.SIMULATED_TEST,
            nowMs = baseWall + 6_000L
        )
        assertTrue(dSim.accepted)

        // 8. Ring-buffer eviction of recentEventIds keeps strictly last MAX_RECENT_EVENT_IDS (32)
        var rolling = DoorbellDedupSnapshot()
        for (idx in 0 until 40) {
            val step = idx * 30_000L
            val (dec, nextHist) = DoorbellCallEngine.evaluateAndRecordTrigger(
                currentState = DoorbellCallState.Idle,
                history = rolling,
                source = DoorbellTriggerSource.PULSAR_INSTANT,
                nowMs = baseWall + step,
                eventId = "id-$idx",
                eventTimestampMs = eventTs + step
            )
            assertTrue(dec.accepted)
            rolling = nextHist
        }
        assertEquals(DoorbellCallEngine.MAX_RECENT_EVENT_IDS, rolling.recentEventIds.size)
        assertFalse("id-0" in rolling.recentEventIds)
        assertTrue("id-39" in rolling.recentEventIds)
    }

    @Test
    fun pulsarPayloadParserEnforcesAllowlistsDeviceIdCloseFailureSnapshotSafetyAndDepthLimits() {
        val targetDev = "dev_door_01"

        // 1. Standard DP statusReport with doorbell_pic + DOORBELL wins over earlier MOTION in same status[]
        val picJson = """
            {
              "devId": "dev_door_01",
              "dataId": "ev-pic-1",
              "status": [
                { "code": "motion_switch", "t": 1765100000100, "value": true },
                { "code": "doorbell_pic", "t": 1765100000123, "value": "https://images.tuyaeu.com/door/1.jpg" }
              ]
            }
        """.trimIndent()
        val parsedPic = DoorbellCallEngine.parsePulsarBusinessPayload(picJson, targetDev)
        assertNotNull(parsedPic)
        assertEquals(PulsarEventKind.DOORBELL, parsedPic!!.kind)
        assertEquals("doorbell_pic", parsedPic.eventCode)
        assertEquals("ev-pic-1", parsedPic.eventId)
        assertEquals(1765100000123L, parsedPic.eventTimestampMs)
        assertEquals("https://images.tuyaeu.com/door/1.jpg", parsedPic.snapshotHint)

        // 2. v2 bizCode ipc_doorbell with non-null value=true AND bizData.picUrl extracts picUrl + normalizes seconds
        val ipcJson = """
            {
              "bizCode": "ipc_doorbell",
              "bizData": {
                "dev_id": "dev_door_01",
                "ts": 1765100025,
                "msgId": "ev-ipc-2",
                "value": true,
                "picUrl": "https://images.tuyaeu.com/door/2.jpg"
              }
            }
        """.trimIndent()
        val parsedIpc = DoorbellCallEngine.parsePulsarBusinessPayload(ipcJson, targetDev)
        assertNotNull(parsedIpc)
        assertEquals(PulsarEventKind.DOORBELL, parsedIpc!!.kind)
        assertEquals(1765100025000L, parsedIpc.eventTimestampMs)
        assertEquals("https://images.tuyaeu.com/door/2.jpg", parsedIpc.snapshotHint)

        // 3. Config DPs (doorbell_volume, doorbell_led, motion_sensitivity) MUST NEVER trigger phantom rings/motion!
        val configDps = """
            {
              "devId": "dev_door_01",
              "status": [
                { "code": "doorbell_volume", "t": 1765100030000, "value": 85 },
                { "code": "doorbell_ringtone", "t": 1765100030000, "value": "2" },
                { "code": "motion_sensitivity", "t": 1765100030000, "value": "high" }
              ]
            }
        """.trimIndent()
        assertNull(DoorbellCallEngine.parsePulsarBusinessPayload(configDps, targetDev))

        // 4. Inactive resets (false, 0, "0", "false", "") MUST be ignored and must NOT fall through to bizCode!
        for (inactive in listOf("false", "0", "\"0\"", "\"false\"", "\"\"")) {
            val resetJson = """
                {
                  "devId": "dev_door_01",
                  "bizCode": "ipc_doorbell",
                  "status": [
                    { "code": "doorbell_active", "t": 1765100050000, "value": $inactive }
                  ]
                }
            """.trimIndent()
            assertNull("Inactive value $inactive must be ignored", DoorbellCallEngine.parsePulsarBusinessPayload(resetJson, targetDev))
        }

        // 5. Missing devId MUST fail CLOSED when targetDeviceId is configured
        val missingDevJson = """{"bizCode":"ipc_doorbell","bizData":{"ts":1765100060000,"value":true}}"""
        assertNull(DoorbellCallEngine.parsePulsarBusinessPayload(missingDevJson, targetDev))

        // 6. Different deviceId on same Tuya project MUST be ignored
        val otherDevJson = """{"devId":"dev_garden_99","status":[{"code":"ipc_doorbell","t":1765100060000,"value":true}]}"""
        assertNull(DoorbellCallEngine.parsePulsarBusinessPayload(otherDevJson, targetDev))

        // 7. initiative_message: doorbell vs motion vs "loitering"/"monitoring" (must NOT false-match "ring"!)
        val initDoorbell = """
            {
              "devId": "dev_door_01",
              "status": [
                { "code": "initiative_message", "t": 1765100070000, "value": "{\"cmd\":\"ipc_doorbell\",\"picUrl\":\"https://images.tuyaeu.com/db.jpg\"}" }
              ]
            }
        """.trimIndent()
        val pInitDb = DoorbellCallEngine.parsePulsarBusinessPayload(initDoorbell, targetDev)
        assertEquals(PulsarEventKind.DOORBELL, pInitDb?.kind)
        assertEquals("https://images.tuyaeu.com/db.jpg", pInitDb?.snapshotHint)

        val initLoitering = """
            {
              "bizCode": "initiative_message",
              "bizData": {
                "devId": "dev_door_01",
                "ts": 1765100075000,
                "cmd": "ipc_loitering_monitoring"
              }
            }
        """.trimIndent()
        val pInitLoiter = DoorbellCallEngine.parsePulsarBusinessPayload(initLoitering, targetDev)
        assertEquals(PulsarEventKind.MOTION, pInitLoiter?.kind)

        // 8. Snapshot URL sanitizer blocks cleartext, file, javascript, control chars, userinfo, and private/loopback SSRF
        assertNull(DoorbellCallEngine.sanitizeSnapshotUrl("http://images.tuyaeu.com/a.jpg"))
        assertNull(DoorbellCallEngine.sanitizeSnapshotUrl("file:///sdcard/a.jpg"))
        assertNull(DoorbellCallEngine.sanitizeSnapshotUrl("javascript:alert(1)"))
        assertNull(DoorbellCallEngine.sanitizeSnapshotUrl("https://"))
        assertNull(DoorbellCallEngine.sanitizeSnapshotUrl("https://user:pass@images.tuyaeu.com/a.jpg"))
        assertNull(DoorbellCallEngine.sanitizeSnapshotUrl("https://127.0.0.1/secret"))
        assertNull(DoorbellCallEngine.sanitizeSnapshotUrl("https://localhost/secret"))
        assertNull(DoorbellCallEngine.sanitizeSnapshotUrl("https://192.168.1.5/cam"))
        assertNull(DoorbellCallEngine.sanitizeSnapshotUrl("https://images.tuyaeu.com/a.jpg\r\nX-Hdr: 1"))
        assertNotNull(DoorbellCallEngine.sanitizeSnapshotUrl("https://images.tuyaeu.com/safe/snap.jpg"))

        // 9. Malformed JSON, signed \u escapes, Infinity numbers, and deeply nested payloads fail safely without StackOverflowError
        assertNull(DoorbellCallEngine.parsePulsarBusinessPayload("""{"devId":"dev_door_01",}""", targetDev))
        assertNull(DoorbellCallEngine.parsePulsarBusinessPayload("""{"devId":"\u-001"}""", targetDev))
        assertNull(DoorbellCallEngine.parsePulsarBusinessPayload("""{"devId":"dev_door_01","t":1e999}""", targetDev))
        val deepNested = "{\"a\":".repeat(500) + "1" + "}".repeat(500)
        assertNull(DoorbellCallEngine.parsePulsarBusinessPayload(deepNested, targetDev))
    }

    @Test
    fun samsungCircularDragMathClamps360AndEnforces82PercentThreshold() {
        val maxR = 100f

        // 1. Center / tiny accidental tap must NOT trigger
        val tap = DoorbellCallEngine.evaluateCircularDrag(0f, 0f, maxR)
        assertEquals(0f, tap.clampedDx, 0.001f)
        assertEquals(0f, tap.clampedDy, 0.001f)
        assertEquals(0f, tap.progress, 0.001f)
        assertFalse(tap.thresholdReached)

        // 2. Short drag (81% < 82%) must NOT trigger
        val shortDrag = DoorbellCallEngine.evaluateCircularDrag(81f, 0f, maxR)
        assertEquals(81f, shortDrag.clampedDx, 0.001f)
        assertEquals(0f, shortDrag.clampedDy, 0.001f)
        assertEquals(0.81f, shortDrag.progress, 0.001f)
        assertFalse(shortDrag.thresholdReached)

        // 3. Exact boundary (82%) triggers cleanly
        val exactBoundary = DoorbellCallEngine.evaluateCircularDrag(0f, -82f, maxR)
        assertEquals(0f, exactBoundary.clampedDx, 0.001f)
        assertEquals(-82f, exactBoundary.clampedDy, 0.001f)
        assertEquals(0.82f, exactBoundary.progress, 0.001f)
        assertTrue(exactBoundary.thresholdReached)

        // 4. Diagonal overshoot (120, -160 -> dist=200 > maxR=100) clamps strictly onto circle radius 100
        val diagOvershoot = DoorbellCallEngine.evaluateCircularDrag(120f, -160f, maxR)
        assertEquals(60f, diagOvershoot.clampedDx, 0.01f)
        assertEquals(-80f, diagOvershoot.clampedDy, 0.01f)
        assertEquals(1.0f, diagOvershoot.progress, 0.001f)
        assertTrue(diagOvershoot.thresholdReached)

        // 5. Invalid/zero/NaN inputs fail safely without NaN propagation
        for (bad in listOf(
            DoorbellCallEngine.evaluateCircularDrag(Float.NaN, 10f, maxR),
            DoorbellCallEngine.evaluateCircularDrag(10f, Float.POSITIVE_INFINITY, maxR),
            DoorbellCallEngine.evaluateCircularDrag(90f, 0f, 0f),
            DoorbellCallEngine.evaluateCircularDrag(90f, 0f, -50f)
        )) {
            assertFalse(bad.thresholdReached)
            assertEquals(0f, bad.progress, 0.001f)
            assertEquals(0f, bad.clampedDx, 0.001f)
            assertEquals(0f, bad.clampedDy, 0.001f)
        }
    }

    @Test
    fun hardwareVolumeKeyMuteAndDefaultMutedPostAnswerMicPolicyAreEnforced() {
        val t0 = 1_765_500_000_000L
        assertFalse(DoorbellCallEngine.shouldInterceptVolumeKey(DoorbellCallState.Idle))

        val ringing = DoorbellCallEngine.startRinging("call-vol-1", t0)
        assertTrue(DoorbellCallEngine.shouldInterceptVolumeKey(ringing))
        assertFalse(ringing.muted)
        assertFalse(ringing.mutedByVolumeKey)

        // Volume key press mutes immediately and marks mutedByVolumeKey=true
        val mutedOnce = DoorbellCallEngine.muteByVolumeKey(ringing, "call-vol-1") as DoorbellCallState.Ringing
        assertTrue(mutedOnce.muted)
        assertTrue(mutedOnce.mutedByVolumeKey)
        assertTrue(DoorbellCallEngine.shouldInterceptVolumeKey(mutedOnce))

        // Second volume press is idempotent (stays muted, never unmutes or ends call)
        val mutedTwice = DoorbellCallEngine.muteByVolumeKey(mutedOnce, "call-vol-1") as DoorbellCallState.Ringing
        assertTrue(mutedTwice.muted)
        assertTrue(mutedTwice.mutedByVolumeKey)

        // Mismatched callId is ignored
        val wrongId = DoorbellCallEngine.muteByVolumeKey(ringing, "other-call") as DoorbellCallState.Ringing
        assertFalse(wrongId.muted)

        // Post-answer privacy invariant: microphone ALWAYS starts muted even if caller asks for false
        assertTrue(DoorbellCallEngine.ANSWER_STARTS_MIC_MUTED)
        assertTrue(DoorbellCallEngine.resolvePostAnswerMicMuted(null))
        assertTrue(DoorbellCallEngine.resolvePostAnswerMicMuted(true))
        assertTrue(DoorbellCallEngine.resolvePostAnswerMicMuted(false))

        // Answered state no longer intercepts hardware volume keys
        val answered = DoorbellCallEngine.answer(mutedTwice, "call-vol-1", t0 + 3_000L)
        assertFalse(DoorbellCallEngine.shouldInterceptVolumeKey(answered))
    }

    @Test
    fun progressivePhotoFirstThenIdentityEnrichmentDoesNotBumpPhotoVersionOrFlicker() {
        val t0 = 1_765_600_000_000L
        val ringing = DoorbellCallEngine.startRinging("call-fast-1", t0, source = DoorbellTriggerSource.PULSAR_INSTANT)
        assertTrue(ringing.photoLoading)
        assertEquals(0L, ringing.photoVersion)

        // Phase 1: Instant photo published BEFORE ONNX Face AI finishes -> photoVersion bumps 0 -> 1, photoLoading = false
        val withInstantPhoto = DoorbellCallEngine.enrichRinging(
            current = ringing,
            callId = "call-fast-1",
            photoLoading = false,
            incrementPhotoVersion = true
        ) as DoorbellCallState.Ringing
        assertFalse(withInstantPhoto.photoLoading)
        assertEquals(1L, withInstantPhoto.photoVersion)
        assertFalse(withInstantPhoto.isKnown)

        // Phase 2: ONNX resolves visitor identity -> enriches Name/Role/Confidence WITHOUT bumping photoVersion!
        val withIdentity = DoorbellCallEngine.enrichRinging(
            current = withInstantPhoto,
            callId = "call-fast-1",
            visitorName = "خليل",
            visitorRole = "عائلة",
            isKnown = true,
            matchConfidencePct = 95,
            photoLoading = false,
            incrementPhotoVersion = false
        ) as DoorbellCallState.Ringing
        assertEquals(1L, withIdentity.photoVersion)
        assertFalse(withIdentity.photoLoading)
        assertTrue(withIdentity.isKnown)
        assertEquals("خليل", DoorbellCallEngine.visitorDisplayName(withIdentity))
        assertEquals("عائلة", DoorbellCallEngine.visitorRoleBadge(withIdentity))
        assertEquals(95, withIdentity.matchConfidencePct)
    }
}
