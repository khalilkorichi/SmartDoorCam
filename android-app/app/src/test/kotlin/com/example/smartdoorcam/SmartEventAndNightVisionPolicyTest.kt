package com.example.smartdoorcam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartEventAndNightVisionPolicyTest {

    private fun makeEvent(
        id: String,
        timestamp: String,
        kind: String,
        title: String,
        details: String = "تفاصيل",
        snapshotUrl: String? = null,
        faceId: String? = null,
        personName: String? = null,
        personRole: String? = null
    ) = DoorEventItem(
        id = id,
        timestamp = timestamp,
        kind = kind,
        severity = if (kind == "face_unknown" || kind == "person_detected") "warning" else "info",
        title = title,
        details = details,
        snapshotUrl = snapshotUrl,
        videoUrl = null,
        faceId = faceId,
        personName = personName,
        personRole = personRole
    )

    @Test
    fun visitCoalescerUpgradesMotionToKnownFaceInPlaceAndSupersededMotionSnapshotIsReturned() {
        val t0 = "2026-04-12T18:47:05"
        val t1 = "2026-04-12T18:47:12"
        val motion = makeEvent(
            id = "ev-motion-1",
            timestamp = t0,
            kind = "motion",
            title = "حركة أمام الباب",
            snapshotUrl = "/media/snapshots/motion_184705.jpg"
        )
        val known = makeEvent(
            id = "ev-known-2",
            timestamp = t1,
            kind = "face_known",
            title = "تم التعرف على شخص معروف",
            snapshotUrl = "/media/snapshots/known_184712.jpg",
            faceId = "face-1",
            personName = "خليل",
            personRole = "العائلة"
        )
        val nowSec = TimeFormatters.resolveEpochSec(0L, t1)
        val decision = VisitEventCoalescer.planPush(
            existing = listOf(motion),
            incoming = known,
            nowEpochSec = nowSec
        )

        assertTrue("face_known within 7s must upgrade generic motion in-place", decision is VisitEventCoalescer.CoalesceDecision.UpgradeInPlace)
        val up = decision as VisitEventCoalescer.CoalesceDecision.UpgradeInPlace
        assertEquals(0, up.targetIndex)
        assertEquals("ev-motion-1", up.mergedEvent.id)
        assertEquals("face_known", up.mergedEvent.kind)
        assertEquals("/media/snapshots/known_184712.jpg", up.mergedEvent.snapshotUrl)
        assertEquals("/media/snapshots/motion_184705.jpg", up.supersededSnapshotUrl)
    }

    @Test
    fun visitCoalescerSuppressesTrailingMotionAfterKnownFaceAndEnrichesDoorOpenWithReusedSnapshot() {
        val tKnown = "2026-04-12T18:47:12"
        val tTrailMotion = "2026-04-12T18:47:20"
        val tDoor = "2026-04-12T18:47:24"

        val known = makeEvent(
            id = "ev-known-1",
            timestamp = tKnown,
            kind = "face_known",
            title = "تم التعرف على خليل",
            snapshotUrl = "/media/snapshots/known_184712.jpg",
            faceId = "face-khalil",
            personName = "خليل",
            personRole = "العائلة"
        )
        val trailingMotion = makeEvent(
            id = "ev-motion-trail",
            timestamp = tTrailMotion,
            kind = "motion",
            title = "حركة أمام الباب",
            snapshotUrl = "/media/snapshots/motion_184720.jpg"
        )

        val dTrail = VisitEventCoalescer.planPush(
            existing = listOf(known),
            incoming = trailingMotion,
            nowEpochSec = TimeFormatters.resolveEpochSec(0L, tTrailMotion)
        )
        assertTrue("Trailing motion within 30s of face_known must be suppressed", dTrail is VisitEventCoalescer.CoalesceDecision.SuppressDuplicate)
        val sup = dTrail as VisitEventCoalescer.CoalesceDecision.SuppressDuplicate
        assertEquals("/media/snapshots/motion_184720.jpg", sup.discardIncomingSnapshotUrl)

        val doorNow = TimeFormatters.resolveEpochSec(0L, tDoor)
        val reused = VisitEventCoalescer.findReusableRecentSnapshotUrl(listOf(known), doorNow)
        assertEquals("/media/snapshots/known_184712.jpg", reused)

        val enriched = VisitEventCoalescer.enrichDoorEventFromRecent(
            existing = listOf(known),
            doorTitle = "تم فتح الباب",
            doorDetails = "تم فتح الباب عن بُعد",
            doorSnapshotUrl = null,
            nowEpochSec = doorNow
        )
        assertEquals("تم فتح الباب • خليل", enriched.title)
        assertEquals("/media/snapshots/known_184712.jpg", enriched.snapshotUrl)
        assertEquals("face-khalil", enriched.faceId)
        assertEquals("خليل", enriched.personName)
    }

    @Test
    fun visitCoalescerSuppressesRapidDuplicateDoorOpenAndSilentShadowSpam() {
        val tDoor1 = "2026-04-12T18:47:24"
        val tDoor2 = "2026-04-12T18:47:29"
        val d1 = makeEvent("d1", tDoor1, "door_open", "تم فتح الباب", snapshotUrl = "/media/snapshots/s1.jpg")
        val d2 = makeEvent("d2", tDoor2, "door_open", "تم فتح الباب", snapshotUrl = "/media/snapshots/s1.jpg")
        val decDoor = VisitEventCoalescer.planPush(listOf(d1), d2, TimeFormatters.resolveEpochSec(0L, tDoor2))
        assertTrue(decDoor is VisitEventCoalescer.CoalesceDecision.SuppressDuplicate)
        assertNull((decDoor as VisitEventCoalescer.CoalesceDecision.SuppressDuplicate).discardIncomingSnapshotUrl)

        val tShad1 = "2026-04-12T18:52:00"
        val tShad2 = "2026-04-12T18:57:00" // 5 minutes later (within 10m shadow coalesce window)
        val s1 = makeEvent("s1", tShad1, "motion", "حركة خفيفة / ظل أمام الباب", snapshotUrl = "/media/snapshots/sh1.jpg")
        val s2 = makeEvent("s2", tShad2, "motion", "حركة خفيفة / ظل أمام الباب", snapshotUrl = "/media/snapshots/sh2.jpg")
        val decShadow = VisitEventCoalescer.planPush(listOf(s1), s2, TimeFormatters.resolveEpochSec(0L, tShad2))
        assertTrue(decShadow is VisitEventCoalescer.CoalesceDecision.SuppressDuplicate)
        assertEquals("/media/snapshots/sh2.jpg", (decShadow as VisitEventCoalescer.CoalesceDecision.SuppressDuplicate).discardIncomingSnapshotUrl)
    }

    @Test
    fun nightIrTwoWalkingPeopleAreClassifiedAsPersonNotShadow() {
        val w = 160
        val h = 90
        val mask = BooleanArray(w * h) { true }

        // Dark Night-IR background (mean luma ~ 38, slight brick texture)
        val prev = ByteArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            (36 + ((x + y) % 5)).toByte()
        }
        val curr = prev.copyOf()

        // Draw TWO upright walking pedestrians (similar to the real 6:52 PM Night-IR scene) with modest contrast (+20..+36 luma)
        fun drawPedestrian(x0: Int, y0: Int, pw: Int, ph: Int) {
            for (y in y0 until (y0 + ph).coerceAtMost(h - 1)) {
                for (x in x0 until (x0 + pw).coerceAtMost(w - 1)) {
                    // Subtle jacket/head/leg contrast variation inside silhouette
                    val v = if (y < y0 + ph / 4) 74 else if (y < y0 + (ph * 2) / 3) 64 else 58
                    curr[y * w + x] = v.toByte()
                }
            }
        }
        drawPedestrian(x0 = 42, y0 = 26, pw = 14, ph = 38)
        drawPedestrian(x0 = 78, y0 = 28, pw = 13, ph = 35)

        val metrics = VehicleShadowClassifier.analyze(prev, curr, w, h, mask)
        assertTrue("Night-IR low-light scene must be detected", metrics.isLowLightScene)
        assertFalse("Two upright pedestrians must NOT be classified as a vehicle", metrics.isVehicleCandidate)
        assertTrue("Two walking people in Night-IR must be classified as person candidate", metrics.isPersonCandidate)
        assertEquals("Both pedestrians should be counted", 2, metrics.personBlobCount)

        val alertDecision = HeadlessBurstPolicy.decideNonFaceNotification(
            peopleVehiclesOnly = true,
            vehicleConfirmed = false,
            motionDetected = true,
            personConfirmed = true
        )
        assertEquals(NonFaceAlertDecision.ALERT_PERSON, alertDecision)

        val (title, details) = NightIrVisionPolicy.formatPersonAlertTitleAndDetails(metrics.personBlobCount, isNight = true)
        assertTrue(title.contains("شخصين"))
        assertTrue(details.contains("الرؤية الليلية"))
    }

    @Test
    fun nightIrDiffuseShadowWithoutCoherentPersonOrVehicleStaysSilent() {
        val w = 160
        val h = 90
        val mask = BooleanArray(w * h) { true }
        val prev = ByteArray(w * h) { 40.toByte() }
        val curr = prev.copyOf()

        // Smooth diffuse light/cloud drift across the whole frame (global auto-exposure shift +6, soft gradient, zero crisp person silhouette)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val drift = 6 + (x * 4) / w
                curr[y * w + x] = (40 + drift).toByte()
            }
        }

        val metrics = VehicleShadowClassifier.analyze(prev, curr, w, h, mask)
        assertFalse("Diffuse IR light drift must NOT trigger person alert", metrics.isPersonCandidate)
        assertFalse("Diffuse IR light drift must NOT trigger vehicle alert", metrics.isVehicleCandidate)

        val decision = HeadlessBurstPolicy.decideNonFaceNotification(
            peopleVehiclesOnly = true,
            vehicleConfirmed = false,
            motionDetected = true,
            personConfirmed = false
        )
        assertEquals(NonFaceAlertDecision.SILENT_LOG_ONLY, decision)
    }

    @Test
    fun nightIrSceneDetectorRecognizesBrightWallMonochromeIrAndClaheLutIsMonotonicAndLiftsShadows() {
        // Simulate monochrome IR camera with bright IR-illuminated foreground wall raising meanLuma to ~98 (previously missed by meanLum < 75!)
        val pixels = IntArray(64 * 36) { idx ->
            val v = if (idx < (64 * 36) / 2) 156 else 40
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val stats = NightIrVisionPolicy.analyzeScene(pixels)
        assertTrue("Monochrome IR frame with meanLuma~98 must still be detected as Night-IR!", stats.isNightIr)
        assertTrue(stats.meanLuma > 85f)
        assertTrue(stats.meanChroma < 1f)

        // Colorful bright daytime scene must NOT be Night-IR
        val dayPixels = IntArray(64 * 36) { (0xFF shl 24) or (170 shl 16) or (135 shl 8) or 90 }
        val dayStats = NightIrVisionPolicy.analyzeScene(dayPixels)
        assertFalse("Colorful bright daytime frame must NOT be flagged as Night-IR", dayStats.isNightIr)

        // Build CLAHE + adaptive gamma LUT on dark Night-IR histogram
        val hist = IntArray(256)
        hist[30] = 600
        hist[45] = 700
        hist[60] = 400
        hist[180] = 300
        val lut = NightIrVisionPolicy.buildNightIrContrastLut(hist, totalPixels = 2000)
        assertEquals(256, lut.size)
        for (i in 1..255) {
            assertTrue("CLAHE LUT must be monotonic non-decreasing at $i", lut[i] >= lut[i - 1])
        }
        assertTrue("Dark IR shadow value 30 must be significantly lifted (got ${lut[30]})", lut[30] >= 55)
        assertTrue("Mid-dark value 45 must be clearly lifted above 30 (got ${lut[45]} vs ${lut[30]})", lut[45] > lut[30])
        assertNotNull(EventsEngine.categoryArabicLabel("person_detected", "warning"))
        assertTrue(EventsEngine.matchesCategory(makeEvent("p1", "2026-04-12T18:52:00", "person_detected", "رصد شخصين ليلاً أمام الباب"), "face"))
        assertTrue(EventsEngine.matchesCategory(makeEvent("p1", "2026-04-12T18:52:00", "person_detected", "رصد شخصين ليلاً أمام الباب"), "face_unknown"))
    }

    @Test
    fun systemAndScheduledEventsNeverCoalesceWithOrSuppressMotion() {
        val t0 = "2026-04-12T19:00:00"
        val t1 = "2026-04-12T19:00:10"
        val now1 = TimeFormatters.resolveEpochSec(0L, t1)
        val motion = makeEvent("m1", t0, "motion", "حركة أمام الباب", snapshotUrl = "/media/snapshots/m1.jpg")
        val nonVisitKinds = listOf("scheduled_photo", "scheduled_video", "night_watch_start", "night_watch_end", "device_restart", "session_flush")

        for (k in nonVisitKinds) {
            val sysEv = makeEvent("s-$k", t1, k, "حدث نظام $k", snapshotUrl = "/media/snapshots/sys_$k.jpg")
            assertFalse("$k must NOT be a visit-lifecycle kind", VisitEventCoalescer.isVisitLifecycleKind(k))
            val d1 = VisitEventCoalescer.planPush(listOf(motion), sysEv, now1)
            assertTrue("$k after motion must InsertNew, never overwrite motion", d1 is VisitEventCoalescer.CoalesceDecision.InsertNew)

            val motionAfter = makeEvent("m2", t1, "motion", "حركة أمام الباب", snapshotUrl = "/media/snapshots/m2.jpg")
            val d2 = VisitEventCoalescer.planPush(listOf(sysEv.copy(timestamp = t0)), motionAfter, now1)
            assertTrue("Motion after $k must InsertNew, never be suppressed", d2 is VisitEventCoalescer.CoalesceDecision.InsertNew)
        }
    }

    @Test
    fun closeUpTouchingPedestrianPairAndNeutralDaylightAndAgcJumpAreClassifiedAccurately() {
        val w = 160
        val h = 90
        val mask = BooleanArray(w * h) { true }

        // 1) Close-up touching pair (cw=40 -> 0.25, ch=36 -> 0.40, aspect=1.11) MUST classify as person (2), NOT vehicle!
        val prev = ByteArray(w * h) { 38.toByte() }
        val pairFrame = prev.copyOf()
        for (y in 26 until 62) {
            for (x in 56 until 96) {
                pairFrame[y * w + x] = (if ((x / 4) % 2 == 0) 76 else 64).toByte()
            }
        }
        val pairMetrics = VehicleShadowClassifier.analyze(prev, pairFrame, w, h, mask)
        assertFalse("Close-up touching pedestrian pair must NOT be misclassified as a vehicle", pairMetrics.isVehicleCandidate)
        assertTrue("Close-up touching pedestrian pair MUST classify as person candidate", pairMetrics.isPersonCandidate)
        assertEquals(2, pairMetrics.personBlobCount)

        // 2) Whole-frame AGC / porch-light jump (+45 luma across frame) MUST be rejected as transient!
        val agcFrame = ByteArray(w * h) { 85.toByte() }
        val agcMetrics = VehicleShadowClassifier.analyze(prev, agcFrame, w, h, mask)
        assertFalse("AGC jump > 32 must NOT trigger person alert", agcMetrics.isPersonCandidate)
        assertFalse("AGC jump > 32 must NOT trigger vehicle alert", agcMetrics.isVehicleCandidate)

        // 3) Overcast/concrete bright neutral daylight (meanLum=135, meanChroma=6) MUST NOT classify as Night-IR!
        val overcastDay = IntArray(64 * 36) { (0xFF shl 24) or (141 shl 16) or (135 shl 8) or 129 }
        val overcastStats = NightIrVisionPolicy.analyzeScene(overcastDay)
        assertFalse("Bright overcast concrete doorway must NOT trigger Night-IR!", overcastStats.isNightIr)

        // 4) Night-IR unknown confirmation threshold transitions smoothly from low-score (2) -> high-score (1)
        assertEquals(2, NightIrVisionPolicy.recommendedUnknownConfirmStreak(isNightIr = true, headlessBurst = true, bestFaceScore = 0.50f))
        assertEquals(1, NightIrVisionPolicy.recommendedUnknownConfirmStreak(isNightIr = true, headlessBurst = true, bestFaceScore = 0.62f))
        assertEquals(2, NightIrVisionPolicy.recommendedUnknownConfirmStreak(isNightIr = false, headlessBurst = true, bestFaceScore = 0.90f))
    }
}
