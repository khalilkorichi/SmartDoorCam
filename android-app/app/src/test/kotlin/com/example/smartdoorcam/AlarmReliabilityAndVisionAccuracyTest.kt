package com.example.smartdoorcam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class AlarmReliabilityAndVisionAccuracyTest {

    private fun b64Json(json: String): String =
        Base64.getEncoder().encodeToString(json.toByteArray(Charsets.UTF_8))

    @Test
    fun typedShadowRoutesInitiativeMessageDoorbellAndMotionAccurately() {
        val dbVal = b64Json(
            """{"v":"5.0","cmd":"ipc_doorbell","type":"image","alarm":true,"time":1796900000,"files":[["ty-eu-storage30","/abc/detect/1796900000.jpeg","1234567890abcdef","1799900000"]]}"""
        )
        val shadowDoorbellJson = """
            {"success":true,"result":{"properties":[
                {"code":"doorbell_active","time":1700000000000,"value":""},
                {"code":"doorbell_pic","time":1700000001000,"value":null},
                {"code":"motion_switch","time":1796910000000,"value":true},
                {"code":"initiative_message","time":1796900000500,"value":"$dbVal"}
            ]}}
        """.trimIndent()

        val parsedDb = TuyaAlarmSnapshotProtocol.parseTypedTriggerShadow(shadowDoorbellJson)
        assertEquals(1796900000500L, parsedDb.lastDoorbellTs)
        assertEquals(0L, parsedDb.lastMotionTs)
        assertNotNull(parsedDb.doorbellPayload)
        assertEquals("ipc_doorbell", parsedDb.doorbellPayload?.cmd)
        assertEquals("ty-eu-storage30", parsedDb.doorbellPayload?.encryptedRef?.bucket)

        val motVal = b64Json(
            """{"v":"5.0","cmd":"ipc_motion","type":"image","alarm":true,"time":1796914024,"files":[["ty-eu-storage30","/abc/detect/1796914024.jpeg","1234567890abcdef","1799914024"]]}"""
        )
        val shadowMotionJson = """
            {"success":true,"result":{"properties":[
                {"code":"initiative_message","time":1796914026000,"value":"$motVal"}
            ]}}
        """.trimIndent()
        val parsedMot = TuyaAlarmSnapshotProtocol.parseTypedTriggerShadow(shadowMotionJson)
        assertEquals(1796914026000L, parsedMot.lastMotionTs)
        assertEquals(0L, parsedMot.lastDoorbellTs)
        assertEquals("ipc_motion", parsedMot.motionPayload?.cmd)
    }

    @Test
    fun reportLogsParsingAndBackfillCollapseDoorbellPairsAndSkipLocalCoveredEvents() {
        val db154 = b64Json("""{"v":"5.0","cmd":"ipc_doorbell_to_154","type":"image","files":[]}""")
        val dbMain = b64Json("""{"v":"5.0","cmd":"ipc_doorbell","type":"image","files":[]}""")
        val mot1 = b64Json("""{"v":"5.0","cmd":"ipc_motion","type":"image","files":[]}""")
        val mot2 = b64Json("""{"v":"5.0","cmd":"ipc_motion","type":"image","files":[]}""")

        val logsJson = """
            {"success":true,"result":{"logs":[
                {"code":"initiative_message","event_time":1796914026000,"value":"$mot2"},
                {"code":"initiative_message","event_time":1796905000000,"value":"$mot1"},
                {"code":"initiative_message","event_time":1796898414000,"value":"$dbMain"},
                {"code":"initiative_message","event_time":1796898413000,"value":"$db154"}
            ]}}
        """.trimIndent()

        val entries = TuyaAlarmSnapshotProtocol.parseReportLogsEntries(logsJson)
        assertEquals(4, entries.size)

        // Suppose local EventsPage already captured mot1 65s later via 1-min Cloudflare Cron AND a generic motion right next to doorbell!
        val toImport = TuyaAlarmSnapshotProtocol.collapseAndFilterBackfill(
            entries = entries,
            existingVisitEpochSecs = listOf(1796905065L, 1796898420L),
            minTsExclusiveMs = 0L,
            nowMs = 1796915000000L,
            existingDoorbellEpochSecs = emptyList()
        )
        // db154 + dbMain collapsed into 1 doorbell AND NOT dropped by generic motion; mot1 filtered; mot2 kept!
        assertEquals(2, toImport.size)
        assertFalse(toImport[0].isDoorbell)
        assertEquals(1796914026000L, toImport[0].eventTimeMs)
        assertTrue(toImport[1].isDoorbell)
        assertEquals(1796898413000L, toImport[1].eventTimeMs)

        // Once cursor advances to 1796914026000L, deleted events must NEVER be re-imported!
        val afterCursor = TuyaAlarmSnapshotProtocol.collapseAndFilterBackfill(
            entries = entries,
            existingVisitEpochSecs = emptyList(),
            minTsExclusiveMs = 1796914026000L,
            nowMs = 1796915000000L
        )
        assertTrue(afterCursor.isEmpty())
    }

    @Test
    fun frameQualityPolicyRejectsGreenH264SmearsButKeepsRealNightIrAndDaylight() {
        // Pitch black
        assertTrue(FrameQualityPolicy.isCorruptInitialVideoFrame(0.5, 0.2, 0.1, 0.0, 0.0))
        // Green hazy P-frame smear (like 1:56 PM corrupt door frame)
        assertTrue(FrameQualityPolicy.isCorruptInitialVideoFrame(126.0, 9.5, 4.2, 16.0, 0.88))
        assertTrue(FrameQualityPolicy.isCorruptInitialVideoFrame(118.0, 12.0, 6.0, 6.2, 0.55))
        // Genuine Night-IR scene (monochrome, near-zero green excess, real edges)
        assertFalse(FrameQualityPolicy.isCorruptInitialVideoFrame(48.0, 26.0, 14.5, 0.4, 0.02))
        // Genuine outdoor daylight scene with green tree canopy
        assertFalse(FrameQualityPolicy.isCorruptInitialVideoFrame(145.0, 52.0, 28.0, 9.0, 0.35))
        // Strict static snapshot check must NEVER hide misty uniform daylight wall, only pitch-black / extreme YUV-zero
        assertFalse(FrameQualityPolicy.isStrictlyBlankOrYuvZero(130.0, 6.5, 5.0, 1.0, 0.05))
        assertTrue(FrameQualityPolicy.isStrictlyBlankOrYuvZero(0.8, 0.3, 0.1, 0.0, 0.0))
        assertTrue(FrameQualityPolicy.isStrictlyBlankOrYuvZero(115.0, 6.0, 4.0, 20.0, 0.90))
    }

    @Test
    fun knownFaceQualityGateBlocksTinyBlurryFoliageMatchesWhileAcceptingRealVisitorsAndSdStreams() {
        // Tiny 18x18 blurry distant figure / tree bark patch on 1280p -> REJECTED!
        assertFalse(
            KnownFaceQualityGate.acceptKnownMatch(
                faceW = 18f, faceH = 20f, detScore = 0.72f, sharpness = 18f,
                matchScore = 0.45f, matchMargin = 0.08f, baseFaceThresh = 0.36f, isNightIr = false, frameWidth = 1280
            )
        )
        // Small 36x38 face with marginal 0.39 cosine on 1280p -> REJECTED!
        assertFalse(
            KnownFaceQualityGate.acceptKnownMatch(
                faceW = 36f, faceH = 38f, detScore = 0.70f, sharpness = 15f,
                matchScore = 0.39f, matchMargin = 0.05f, baseFaceThresh = 0.36f, isNightIr = false, frameWidth = 1280
            )
        )
        // Low-sharpness smear -> REJECTED!
        assertFalse(
            KnownFaceQualityGate.acceptKnownMatch(
                faceW = 64f, faceH = 72f, detScore = 0.85f, sharpness = 5.0f,
                matchScore = 0.55f, matchMargin = 0.12f, baseFaceThresh = 0.36f, isNightIr = false, frameWidth = 1280
            )
        )
        // Real daytime visitor at the door -> ACCEPTED!
        assertTrue(
            KnownFaceQualityGate.acceptKnownMatch(
                faceW = 68f, faceH = 78f, detScore = 0.84f, sharpness = 24f,
                matchScore = 0.49f, matchMargin = 0.09f, baseFaceThresh = 0.36f, isNightIr = false, frameWidth = 1280
            )
        )
        // Real daytime visitor on 640x360 SD headless stream (26x30px = 52x60px equivalent on 1280p) -> ACCEPTED!
        assertTrue(
            KnownFaceQualityGate.acceptKnownMatch(
                faceW = 26f, faceH = 30f, detScore = 0.78f, sharpness = 19f,
                matchScore = 0.49f, matchMargin = 0.09f, baseFaceThresh = 0.36f, isNightIr = false, frameWidth = 640
            )
        )
        // Real Night-IR visitor detected at 0.48f retry threshold -> ACCEPTED!
        assertTrue(
            KnownFaceQualityGate.acceptKnownMatch(
                faceW = 34f, faceH = 38f, detScore = 0.48f, sharpness = 9.5f,
                matchScore = 0.52f, matchMargin = 0.08f, baseFaceThresh = 0.36f, isNightIr = true, frameWidth = 1280
            )
        )
        // Known family member whose small face missed strict known gate MUST NEVER invert into "unknown stranger"!
        assertFalse(
            KnownFaceQualityGate.isPlausibleUnknownFace(
                faceW = 42f, faceH = 46f, detScore = 0.75f, sharpness = 16f,
                bestKnownScore = 0.41f, baseFaceThresh = 0.36f, isNightIr = false, frameWidth = 1280
            )
        )
        // Genuine unknown stranger (low cosine vs enrolled faces, good aspect/det/sharpness) -> ACCEPTED as unknown!
        assertTrue(
            KnownFaceQualityGate.isPlausibleUnknownFace(
                faceW = 54f, faceH = 62f, detScore = 0.80f, sharpness = 18f,
                bestKnownScore = 0.19f, baseFaceThresh = 0.36f, isNightIr = false, frameWidth = 1280
            )
        )
    }

    @Test
    fun vehicleShadowClassifierRejectsUpperCanopyTreeWindWithoutFalseVehicleFallback() {
        val w = 160
        val h = 90
        val prev = ByteArray(w * h) { 145.toByte() }
        val currCanopy = prev.copyOf()
        // Simulate 5 hanging willow branch clusters moving strictly in upper canopy (y = 4..34 -> bottomY = 0.38 < 0.46)
        for (b in 0 until 5) {
            val x0 = 15 + b * 24
            for (y in 4..34) {
                for (x in x0..(x0 + 8)) {
                    val v = if ((x + y) % 2 == 0) 60 else 210
                    currCanopy[y * w + x] = v.toByte()
                }
            }
        }
        val canopyMetrics = VehicleShadowClassifier.analyze(prev, currCanopy, w, h)
        assertFalse("Upper tree canopy wind must NOT fire '5 people' false alarm!", canopyMetrics.isPersonCandidate)
        assertFalse("Upper tree canopy wind must NOT fall through into false 'vehicle' alert!", canopyMetrics.isVehicleCandidate)
        assertEquals(0, canopyMetrics.personBlobCount)

        // Now simulate a genuine daytime pedestrian walking in front of the door (y = 28..76 -> bottomY = 0.84)
        val currWalker = prev.copyOf()
        for (y in 28..76) {
            for (x in 65..84) {
                val v = if (x == 65 || x == 84 || y == 28 || y == 76) 40 else 75
                currWalker[y * w + x] = v.toByte()
            }
        }
        val walkerMetrics = VehicleShadowClassifier.analyze(prev, currWalker, w, h)
        assertTrue("Real ground-zone pedestrian must still be detected!", walkerMetrics.isPersonCandidate)
        assertEquals(1, walkerMetrics.personBlobCount)

        // Now simulate two touching pedestrians side-by-side in ground zone (aspect ~1.05 -> personBlobCount == 2)
        val currPair = prev.copyOf()
        for (y in 34..78) {
            for (x in 52..98) {
                val v = if ((x + y) % 3 == 0) 35 else 80
                currPair[y * w + x] = v.toByte()
            }
        }
        val pairMetrics = VehicleShadowClassifier.analyze(prev, currPair, w, h)
        assertTrue("Touching pedestrian pair in ground zone must be detected as people!", pairMetrics.isPersonCandidate)
        assertFalse("Touching pedestrian pair must NOT be misclassified as a vehicle!", pairMetrics.isVehicleCandidate)
        assertEquals(2, pairMetrics.personBlobCount)
    }

    @Test
    fun ephemeralE2eePhotoEnvelopeRoundTripsAndRejectsWrongEventIdOrNonImageBytes() {
        val key = FcmPrivacyEngine.generateFamilySecretKey()
        val fakeJpeg = ByteArray(512) { idx ->
            when (idx) {
                0 -> 0xFF.toByte()
                1 -> 0xD8.toByte()
                2 -> 0xFF.toByte()
                3 -> 0xE0.toByte()
                else -> (idx and 0xFF).toByte()
            }
        }
        val wire = FcmPrivacyEngine.encryptPhotoBlob(fakeJpeg, "mot_1796927789511", key)
        assertNotNull(wire)
        assertTrue(wire!!.startsWith(FcmPrivacyEngine.PHOTO_WIRE_PREFIX))

        // Exact eventId + key decrypts byte-for-byte
        val decrypted = FcmPrivacyEngine.decryptPhotoBlob(wire, "mot_1796927789511", key)
        assertNotNull(decrypted)
        assertTrue(fakeJpeg.contentEquals(decrypted!!))

        // Swapped eventId fails GCM AAD authentication!
        assertEquals(null, FcmPrivacyEngine.decryptPhotoBlob(wire, "mot_9999999999999", key))

        // Wrong family key fails GCM authentication!
        val wrongKey = FcmPrivacyEngine.generateFamilySecretKey()
        assertEquals(null, FcmPrivacyEngine.decryptPhotoBlob(wire, "mot_1796927789511", wrongKey))

        // Plaintext non-JPEG bytes refused at encryption boundary!
        val notImage = "not a jpeg image at all — just text padding".repeat(10).toByteArray()
        assertEquals(null, FcmPrivacyEngine.encryptPhotoBlob(notImage, "mot_1796927789511", key))
    }

    @Test
    fun quickVisitorWhoLeftBeforeWebRtcConnectsStillAlertsWithPhotoWhileWindyFoliageStaysMuted() {
        // Real doorway visitor stepped out for 2s & stepped back inside before WebRTC connected
        // (calm doorway frame now -> motionDetected=false, hasCameraFrame=true) -> MUST alert with photo!
        assertEquals(
            NonFaceAlertDecision.ALERT_MOTION,
            HeadlessBurstPolicy.decideNonFaceNotification(
                peopleVehiclesOnly = true,
                vehicleConfirmed = false,
                motionDetected = false,
                personConfirmed = false,
                hasCameraFrame = true
            )
        )
        // Continuous daytime swaying wind/shadow (motionDetected=true, no person/vehicle) -> STILL muted!
        assertEquals(
            NonFaceAlertDecision.SILENT_LOG_ONLY,
            HeadlessBurstPolicy.decideNonFaceNotification(
                peopleVehiclesOnly = true,
                vehicleConfirmed = false,
                motionDetected = true,
                personConfirmed = false,
                hasCameraFrame = true
            )
        )
    }

    @Test
    fun shadowFreshnessSupportsCronWakeWindowWhileRejectingStaleOrExpiredSnapshots() {
        val nowMs = 1_796_928_065_000L
        val eventMs = 1_796_928_000_000L // 65s ago (typical 1-minute Cloudflare Cron jitter)
        val validExpireSec = (nowMs / 1_000L) + 86_400L

        // Default tight 45s window rejects 65s-old entry, whereas Cron 120s window accepts it cleanly
        assertFalse(
            TuyaAlarmSnapshotProtocol.isFreshShadowCandidate(
                itemTsMs = eventMs,
                expectedEventTsMs = eventMs,
                expireTsSec = validExpireSec,
                nowMs = nowMs
            )
        )
        assertTrue(
            TuyaAlarmSnapshotProtocol.isFreshShadowCandidate(
                itemTsMs = eventMs,
                expectedEventTsMs = eventMs,
                expireTsSec = validExpireSec,
                nowMs = nowMs,
                maxAgeMs = TuyaAlarmSnapshotProtocol.SHADOW_CRON_MAX_AGE_MS
            )
        )
        // Stale 5-minute-old photo MUST still be rejected even with Cron window
        assertFalse(
            TuyaAlarmSnapshotProtocol.isFreshShadowCandidate(
                itemTsMs = nowMs - 300_000L,
                expectedEventTsMs = eventMs,
                expireTsSec = validExpireSec,
                nowMs = nowMs,
                maxAgeMs = TuyaAlarmSnapshotProtocol.SHADOW_CRON_MAX_AGE_MS
            )
        )
        // Expired S3 file MUST be rejected
        assertFalse(
            TuyaAlarmSnapshotProtocol.isFreshShadowCandidate(
                itemTsMs = eventMs,
                expectedEventTsMs = eventMs,
                expireTsSec = (nowMs / 1_000L) - 5L,
                nowMs = nowMs,
                maxAgeMs = TuyaAlarmSnapshotProtocol.SHADOW_CRON_MAX_AGE_MS
            )
        )
    }

    @Test
    fun photolessCloudLogMatcherPairsOneToOneByTypeAndSkipsExpiredOrDuplicateTargets() {
        val nowSec = 1_796_930_000L
        val validExp = nowSec + 86_400L
        val expiredExp = nowSec - 100L

        val motValidPayload = TuyaAlarmSnapshotProtocol.parseAlarmPayload(
            b64Json("""{"v":"5.0","cmd":"ipc_motion","type":"image","alarm":true,"time":1796927785,"files":[["ty-eu-storage30","/abc/unify/1796927785.jpeg","1234567890abcdef","$validExp"]]}""")
        )!!
        val motExpiredPayload = TuyaAlarmSnapshotProtocol.parseAlarmPayload(
            b64Json("""{"v":"5.0","cmd":"ipc_motion","type":"image","alarm":true,"time":1796914026,"files":[["ty-eu-storage30","/abc/unify/1796914026.jpeg","1234567890abcdef","$expiredExp"]]}""")
        )!!
        val dbValidPayload = TuyaAlarmSnapshotProtocol.parseAlarmPayload(
            b64Json("""{"v":"5.0","cmd":"ipc_doorbell","type":"image","alarm":true,"time":1796920000,"files":[["ty-eu-storage30","/abc/unify/1796920000.jpeg","1234567890abcdef","$validExp"]]}""")
        )!!

        val cloud = listOf(
            TuyaAlarmHistoryEntry(1_796_927_789_000L, isDoorbell = false, cmd = "ipc_motion", alarmPayload = motValidPayload),
            TuyaAlarmHistoryEntry(1_796_914_026_000L, isDoorbell = false, cmd = "ipc_motion", alarmPayload = motExpiredPayload),
            TuyaAlarmHistoryEntry(1_796_920_000_000L, isDoorbell = true, cmd = "ipc_doorbell", alarmPayload = dbValidPayload)
        )

        // Two duplicate photoless local motion events (7:36 & 7:37) + one expired motion + one doorbell + wrong-type near doorbell
        val photoless = listOf(
            "ev_737" to (1_796_927_835L to false),
            "ev_736" to (1_796_927_790L to false),
            "ev_expired" to (1_796_914_026L to false),
            "ev_motion_at_db" to (1_796_920_002L to false),
            "ev_db" to (1_796_920_005L to true)
        )

        val matched = TuyaAlarmSnapshotProtocol.matchPhotolessEventsToCloudLogs(
            photolessLocalEvents = photoless,
            cloudEntries = cloud,
            nowSec = nowSec,
            matchSlackSec = 90L,
            maxMatches = 8
        )
        // Only ONE of (ev_737, ev_736) may consume the 7:36 cloud photo; ev_db gets db photo; expired & wrong-type skipped!
        assertEquals(2, matched.size)
        val byId = matched.toMap()
        assertTrue(byId.containsKey("ev_db"))
        assertEquals(1_796_920_000_000L, byId["ev_db"]?.eventTimeMs)
        // Exact closest match ("ev_736", 1s away) wins over "ev_737" (46s away) and never duplicates!
        assertTrue(byId.containsKey("ev_736"))
        assertFalse(byId.containsKey("ev_737"))
        assertFalse(byId.containsKey("ev_expired"))
        assertFalse(byId.containsKey("ev_motion_at_db"))
    }
}
