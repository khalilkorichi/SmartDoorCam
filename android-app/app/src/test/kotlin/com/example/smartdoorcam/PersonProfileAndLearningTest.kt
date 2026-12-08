package com.example.smartdoorcam

import org.junit.Assert.*
import org.junit.Test
import java.util.Calendar
import kotlin.math.sqrt

class PersonProfileAndLearningTest {

    private fun unitVec(seed: Int): FloatArray {
        val v = FloatArray(128) { i ->
            (((seed * 37 + i * 19 + (seed * i) % 13) % 97) - 48).toFloat()
        }
        var sumSq = 0.0
        for (x in v) sumSq += x * x
        val norm = sqrt(sumSq).toFloat().coerceAtLeast(1e-6f)
        return FloatArray(128) { v[it] / norm }
    }

    @Test
    fun visitAnalyticsComputesCountsWeekdaysPeakPeriodAndLegacyNameMatching() {
        val events = listOf(
            // Direct faceId match (Monday morning)
            DoorEventItem(
                id = "e1",
                timestamp = "2026-12-07 09:15:00", // Monday morning
                kind = "face_known",
                severity = "info",
                title = "تم التعرف على: بابا جمال (عائلة)",
                details = "وصل أمام الباب",
                snapshotUrl = "/media/snapshots/k1.jpg",
                videoUrl = null,
                faceId = "face-baba"
            ),
            // Legacy event without faceId (matched via Arabic title extraction! Monday evening)
            DoorEventItem(
                id = "e2",
                timestamp = "2026-12-07 19:40:00", // Monday evening
                kind = "face_known",
                severity = "info",
                title = "تم التعرف على: بابا جمال (عائلة)",
                details = "وصل أمام الباب",
                snapshotUrl = "/media/snapshots/k2.jpg",
                videoUrl = null
            ),
            // Earlier Friday evening visit
            DoorEventItem(
                id = "e3",
                timestamp = "2026-12-04 18:20:00", // Friday evening
                kind = "face_known",
                severity = "info",
                title = "تم التعرف على: بابا جمال (عائلة)",
                details = "وصل أمام الباب",
                snapshotUrl = "/media/snapshots/k3.jpg",
                videoUrl = null,
                faceId = "face-baba"
            ),
            // Different person -> must NOT be counted
            DoorEventItem(
                id = "e4",
                timestamp = "2026-12-07 11:00:00",
                kind = "face_known",
                severity = "info",
                title = "تم التعرف على: خليل تاعنا (عائلة)",
                details = "وصل أمام الباب",
                snapshotUrl = null,
                videoUrl = null,
                faceId = "face-khalil"
            ),
            // Unknown visitor -> must NOT be counted
            DoorEventItem(
                id = "e5",
                timestamp = "2026-12-07 20:00:00",
                kind = "face_unknown",
                severity = "warning",
                title = "شخص مجهول أمام الباب",
                details = "وجه غير مسجل",
                snapshotUrl = null,
                videoUrl = null
            )
        )

        val nowEp = TimeFormatters.resolveEpochSec(0L, "2026-12-07 21:00:00")
        val stats = PersonAnalyticsEngine.computeVisitStats("face-baba", "بابا جمال", events, nowEpochSec = nowEp)

        assertEquals(3, stats.totalVisits)
        assertEquals("2026-12-07 19:40:00", stats.lastVisitTimestamp)
        assertEquals("2026-12-04 18:20:00", stats.firstVisitTimestamp)
        assertEquals(PeakTimePeriod.EVENING, stats.peakPeriod)
        assertEquals(2, stats.peakPeriodCount)
        assertEquals(7, stats.weekdayBreakdown.size)
        val mondayEntry = stats.weekdayBreakdown.first { it.calendarDayOfWeek == Calendar.MONDAY }
        val fridayEntry = stats.weekdayBreakdown.first { it.calendarDayOfWeek == Calendar.FRIDAY }
        assertEquals(2, mondayEntry.count)
        assertEquals(1f, mondayEntry.fractionOfMax, 0.001f)
        assertEquals(1, fridayEntry.count)
        assertEquals(0.5f, fridayEntry.fractionOfMax, 0.001f)
        assertEquals("الإثنين", stats.topWeekdaysLabel)
        assertEquals(3, stats.relatedEvents.size)
        assertEquals("e2", stats.relatedEvents.first().id)

        // Empty visits for another person
        val emptyStats = PersonAnalyticsEngine.computeVisitStats("face-none", "سعيد", events, nowEpochSec = nowEp)
        assertEquals(0, emptyStats.totalVisits)
        assertEquals(PeakTimePeriod.NONE, emptyStats.peakPeriod)
        assertEquals(7, emptyStats.weekdayBreakdown.size)
    }

    @Test
    fun smartAdaptiveLearningPolicyDistinguishesAutoEnrollSuggestAndGuards() {
        val t0 = 1_000_000L

        // Case A: Learning < 85% + clear distinct frame -> AUTO_ENROLL
        assertEquals(
            AdaptiveLearningAction.AUTO_ENROLL,
            SmartAdaptiveLearningPolicy.decide(
                learningPercent = 62,
                matchScore = 0.56f,
                matchMargin = 0.14f,
                faceWidthPx = 92f,
                faceHeightPx = 96f,
                sharpness = 45f,
                maxExistingCosine = 0.72f,
                nowMs = t0,
                lastLearnedOrSuggestedMs = 0L
            )
        )

        // Case B: Learning >= 85% + clear distinct frame -> SUGGEST_FOR_APPROVAL (never auto-mutate!)
        assertEquals(
            AdaptiveLearningAction.SUGGEST_FOR_APPROVAL,
            SmartAdaptiveLearningPolicy.decide(
                learningPercent = 91,
                matchScore = 0.64f,
                matchMargin = 0.18f,
                faceWidthPx = 92f,
                faceHeightPx = 96f,
                sharpness = 50f,
                maxExistingCosine = 0.78f,
                nowMs = t0,
                lastLearnedOrSuggestedMs = 0L
            )
        )

        // Duplicate angle (> 0.96) -> SKIP
        assertEquals(
            AdaptiveLearningAction.SKIP,
            SmartAdaptiveLearningPolicy.decide(
                learningPercent = 45,
                matchScore = 0.90f,
                matchMargin = 0.30f,
                faceWidthPx = 90f,
                faceHeightPx = 90f,
                sharpness = 55f,
                maxExistingCosine = 0.975f,
                nowMs = t0,
                lastLearnedOrSuggestedMs = 0L
            )
        )

        // Cooldown protection (within 120s of last learn/suggestion) -> SKIP
        assertEquals(
            AdaptiveLearningAction.SKIP,
            SmartAdaptiveLearningPolicy.decide(
                learningPercent = 50,
                matchScore = 0.58f,
                matchMargin = 0.12f,
                faceWidthPx = 90f,
                faceHeightPx = 90f,
                sharpness = 40f,
                maxExistingCosine = 0.70f,
                nowMs = t0 + 30_000L,
                lastLearnedOrSuggestedMs = t0
            )
        )

        // Blurry or small face -> SKIP
        assertEquals(
            AdaptiveLearningAction.SKIP,
            SmartAdaptiveLearningPolicy.decide(
                learningPercent = 40,
                matchScore = 0.60f,
                matchMargin = 0.12f,
                faceWidthPx = 30f,
                faceHeightPx = 30f,
                sharpness = 40f,
                maxExistingCosine = 0.70f,
                nowMs = t0,
                lastLearnedOrSuggestedMs = 0L
            )
        )
        assertEquals(
            AdaptiveLearningAction.SKIP,
            SmartAdaptiveLearningPolicy.decide(
                learningPercent = 40,
                matchScore = 0.60f,
                matchMargin = 0.12f,
                faceWidthPx = 80f,
                faceHeightPx = 80f,
                sharpness = 10f,
                maxExistingCosine = 0.70f,
                nowMs = t0,
                lastLearnedOrSuggestedMs = 0L
            )
        )
    }

    @Test
    fun unlimitedSamplesFastDiversityAndSdcf3RoundTripFor60Samples() {
        val sixty = (1..60).map { unitVec(500 + it) }
        val quals = List(60) { 68f + (it % 20) }

        val t0 = System.nanoTime()
        val div = FaceRecognitionMath.computeDiversityScore(sixty)
        val pct = FaceRecognitionMath.computeLearningPercentFromSamples(sixty, quals)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0

        assertTrue("Diversity should be high for distinct vectors ($div)", div > 0.7f)
        assertEquals(100, pct)
        assertTrue("Subsampled diversity for 60 samples must be ultra-fast (<50ms, was ${elapsedMs}ms)", elapsedMs < 50.0)

        // Full SDCF3 round-trip with 60 samples (verifies zero 30-sample truncation on export/import!)
        val rec = LocalFaceRecord(
            id = "unlimited-60",
            name = "خليل تاعنا",
            role = "عائلة",
            createdAt = "2026-12-07 12:00:00",
            updatedAt = 3_000_000L,
            deleted = false,
            imageFile = "face_k60.jpg",
            embedding = sixty.first(),
            extraEmbeddings = sixty.drop(1),
            sampleQualities = quals
        )
        val (ok, token) = FaceTransferEngine.exportBundlePure(listOf(rec), "248619")
        assertTrue("SDCF3 export for 60 samples must succeed", ok)
        assertTrue(token.startsWith(FaceTransferEngine.BUNDLE_PREFIX_V3))

        val dec = FaceTransferEngine.decryptAndParseBundlePure(token, "248619")
        assertTrue("SDCF3 decrypt must succeed: ${dec.errorMessage}", dec.ok)
        assertEquals(1, dec.payloads.size)
        assertEquals("All 60 unlimited samples must survive SDCF3 round-trip", 60, dec.payloads.first().record.allEmbeddings().size)
        assertEquals(60, dec.payloads.first().record.sampleQualities.size)
    }
}
