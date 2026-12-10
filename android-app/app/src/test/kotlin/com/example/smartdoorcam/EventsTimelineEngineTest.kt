package com.example.smartdoorcam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EventsTimelineEngineTest {

    private fun ev(
        id: String,
        ts: String,
        kind: String,
        severity: String = "info",
        title: String = "حدث",
        details: String = "تفاصيل",
        personName: String? = null,
        personRole: String? = null
    ) = DoorEventItem(
        id = id,
        timestamp = ts,
        kind = kind,
        severity = severity,
        title = title,
        details = details,
        snapshotUrl = "/media/snapshots/$id.jpg",
        videoUrl = null,
        faceId = if (kind == "face_known") "face-1" else null,
        personName = personName,
        personRole = personRole
    )

    @Test
    fun buildTimelineEntriesConnectsSameDayEventsAndSplitsAcrossDaysCleanly() {
        val nowSec = TimeFormatters.resolveEpochSec(0L, "2026-12-09 21:00:00")
        val items = listOf(
            ev("e1", "2026-12-09 18:52:00", "person_detected", "warning", "رصد شخصين ليلاً"),
            ev("e2", "2026-12-09 18:47:20", "face_known", "info", "تم التعرف على: خليل (العائلة)"),
            ev("e3", "2026-12-09 18:47:05", "door_open", "info", "تم فتح الباب • خليل"),
            ev("e4", "2026-12-08 21:44:00", "suspicious_night", "critical", "تنبيه ليلي"),
            ev("e5", "2026-12-08 20:10:00", "motion", "info", "حركة أمام الباب")
        )
        val dayCounts = mapOf("2026-12-09" to 12, "2026-12-08" to 8)

        val entries = EventsEngine.buildTimelineEntries(items, nowSec, dayCounts)
        assertEquals(5, entries.size)

        // Day 1 — item 0 (first in day & first day section)
        assertTrue(entries[0].isFirstInDay)
        assertFalse(entries[0].isLastInDay)
        assertTrue(entries[0].showDaySeparatorBefore)
        assertTrue(entries[0].isFirstDaySection)
        assertEquals(12, entries[0].dayItemCount)
        assertEquals("6:52", entries[0].timeClockPart)
        assertEquals("م", entries[0].timePeriodPart)
        assertEquals(TimelineNodeTone.UNKNOWN_OR_ALERT, entries[0].nodeTone)

        // Day 1 — item 1 (middle of day: connects both up and down!)
        assertFalse(entries[1].isFirstInDay)
        assertFalse(entries[1].isLastInDay)
        assertFalse(entries[1].showDaySeparatorBefore)
        assertEquals("6:47", entries[1].timeClockPart)
        assertEquals("م", entries[1].timePeriodPart)
        assertEquals(TimelineNodeTone.KNOWN_OR_DOOR, entries[1].nodeTone)

        // Day 1 — item 2 (last in day: breaks bottom rail before day gap!)
        assertFalse(entries[2].isFirstInDay)
        assertTrue(entries[2].isLastInDay)
        assertFalse(entries[2].showDaySeparatorBefore)
        assertEquals(TimelineNodeTone.DOOR_ACTION, entries[2].nodeTone)

        // Day 2 — item 3 (distinct day separator with breathing gap before it!)
        assertTrue(entries[3].isFirstInDay)
        assertFalse(entries[3].isLastInDay)
        assertTrue(entries[3].showDaySeparatorBefore)
        assertFalse(entries[3].isFirstDaySection)
        assertEquals(8, entries[3].dayItemCount)
        assertEquals("9:44", entries[3].timeClockPart)
        assertEquals("م", entries[3].timePeriodPart)
        assertEquals(TimelineNodeTone.SUSPICIOUS, entries[3].nodeTone)

        // Day 2 — item 4 (last in day)
        assertFalse(entries[4].isFirstInDay)
        assertTrue(entries[4].isLastInDay)
        assertEquals(TimelineNodeTone.NEUTRAL, entries[4].nodeTone)
    }

    @Test
    fun buildTimelineEntriesHandlesSingleEventDayAndInterleavedPriorityDays() {
        val nowSec = TimeFormatters.resolveEpochSec(0L, "2026-12-09 21:00:00")
        val items = listOf(
            ev("p1", "2026-12-09 10:00:00", "suspicious_loitering", "critical"),
            ev("p2", "2026-12-07 09:30:00", "suspicious_tamper", "critical"),
            ev("p3", "2026-12-09 08:15:00", "face_unknown", "warning")
        )
        val entries = EventsEngine.buildTimelineEntries(items, nowSec)
        assertEquals(3, entries.size)
        // Each isolated day run is both first and last in its run and gets a separator before it
        entries.forEachIndexed { idx, entry ->
            assertTrue("Entry $idx must be first in its contiguous day run", entry.isFirstInDay)
            assertTrue("Entry $idx must be last in its contiguous day run", entry.isLastInDay)
            assertTrue("Entry $idx must show day separator before it", entry.showDaySeparatorBefore)
            assertEquals(idx == 0, entry.isFirstDaySection)
        }
        assertEquals("10:00", entries[0].timeClockPart)
        assertEquals("ص", entries[0].timePeriodPart)
    }

    @Test
    fun cleanKnownEventPresentationEliminatesTripleTextRepetitionAndExtractsConfidence() {
        val knownEv = ev(
            id = "k1",
            ts = "2026-12-09 18:47:12",
            kind = "face_known",
            title = "تم التعرف على: خليل (العائلة)",
            details = "وصل خليل (العائلة) أمام الباب (تطابق 59% • لقطة فورية)",
            personName = "خليل",
            personRole = "العائلة"
        )
        assertEquals(59, EventsEngine.extractMatchConfidencePct(knownEv))
        assertEquals("تم التعرف على شخص معروف", EventsEngine.formatCleanEventTitle(knownEv, hasIdentityChip = true))
        assertEquals("تم التعرف على: خليل (العائلة)", EventsEngine.formatCleanEventTitle(knownEv, hasIdentityChip = false))
        assertEquals("رصد أمام الباب", EventsEngine.formatCleanEventDetails(knownEv, hasIdentityChip = true))

        val doorEv = ev(
            id = "d1",
            ts = "2026-12-09 18:47:20",
            kind = "door_open",
            title = "تم فتح الباب • خليل",
            details = "تم تنفيذ أمر فتح الباب عن بُعد (البطارية 88%)",
            personName = "خليل",
            personRole = "العائلة"
        )
        // Non-face events must NEVER parse unrelated '%' text as face-match confidence!
        assertNull(EventsEngine.extractMatchConfidencePct(doorEv))
        assertEquals("تم فتح الباب", EventsEngine.formatCleanEventTitle(doorEv, hasIdentityChip = true))
        assertEquals("فتح الباب عن بُعد", EventsEngine.formatCleanEventDetails(doorEv, hasIdentityChip = true))
    }

    @Test
    fun legacyVerboseAndJargonEventDescriptionsAreCondensedToCleanOneLineArabic() {
        val flushEv = ev("f1", "2026-12-09 20:00:00", "session_flush", title = "تفريغ فوري لجلسات الكاميرا", details = "تم تفريغ جلسات الهاتف — جاري إعادة الاتصال...")
        assertEquals("تحديث اتصال الكاميرا", EventsEngine.formatCleanEventTitle(flushEv, hasIdentityChip = false))
        assertEquals("تم تحديث الاتصال بالكاميرا", EventsEngine.formatCleanEventDetails(flushEv, hasIdentityChip = false))

        val shadowEv = ev("sh1", "2026-12-09 19:49:00", "motion", title = "حركة خفيفة / ظل أمام الباب", details = "تم حفظ الحدث بصمت بدون إشعار (لم يُرصد شخص أو مركبة)")
        assertEquals("حركة خفيفة بدون إشعار", EventsEngine.formatCleanEventDetails(shadowEv, hasIdentityChip = false))

        val vidEv = ev("v1", "2026-12-09 20:12:00", "scheduled_video", title = "تم حفظ تسجيل فيديو يدوي", details = "تم حفظ مقطع فيديو (4016 KB) على الهاتف")
        assertEquals("تسجيل فيديو يدوي", EventsEngine.formatCleanEventTitle(vidEv, hasIdentityChip = false))
        assertEquals("مقطع فيديو محفوظ", EventsEngine.formatCleanEventDetails(vidEv, hasIdentityChip = false))
        assertFalse(EventsEngine.formatCleanEventDetails(vidEv, hasIdentityChip = false).contains("KB"))

        val snapEv = ev("p1", "2026-12-09 20:11:00", "scheduled_photo", title = "تم التقاط لقطة يدوية", details = "تم حفظ صورة عالية الدقة من البث المباشر على الهاتف")
        assertEquals("لقطة يدوية", EventsEngine.formatCleanEventTitle(snapEv, hasIdentityChip = false))
        assertEquals("صورة من البث المباشر", EventsEngine.formatCleanEventDetails(snapEv, hasIdentityChip = false))

        val nwStart = ev("nw1", "2026-12-09 00:00:00", "night_watch_start", title = "بدأت فترة المراقبة الليلية", details = "تم تفعيل الحماية الليلية المشددة (00:00 إلى 05:30)")
        assertEquals("الحماية الليلية (00:00 – 05:30)", EventsEngine.formatCleanEventDetails(nwStart, hasIdentityChip = false))

        val nwEnd = ev("nw2", "2026-12-09 05:30:00", "night_watch_end", title = "انتهت فترة المراقبة الليلية", details = "انتهت الحماية الليلية (00:00 إلى 05:30) وعاد الوضع النهاري المعتاد")
        assertEquals("العودة للوضع النهاري", EventsEngine.formatCleanEventDetails(nwEnd, hasIdentityChip = false))
    }

    @Test
    fun activeCorrectionUpgradesNightPersonDetectedToKnownFaceCleanly() {
        val nightPerson = ev(
            id = "np1",
            ts = "2026-12-09 18:52:00",
            kind = "person_detected",
            severity = "warning",
            title = "رصد شخصين ليلاً أمام الباب",
            details = "تم رصد شخصين يتحركان في الرؤية الليلية"
        )
        val (updated, count) = ActiveCorrectionPolicy.reattributeEventsPure(
            events = listOf(nightPerson),
            eventId = "np1",
            mediaUrls = setOf("/media/snapshots/np1.jpg"),
            targetFaceId = "face-khalil",
            targetName = "خليل",
            targetRole = "عائلة"
        )
        assertEquals(1, count)
        val fixed = updated.single()
        assertEquals("face_known", fixed.kind)
        assertEquals("info", fixed.severity)
        assertEquals("face-khalil", fixed.faceId)
        assertEquals("خليل", fixed.personName)
        assertEquals("عائلة", fixed.personRole)
        assertEquals(TimelineNodeTone.KNOWN_OR_DOOR, EventsEngine.classifyTimelineNodeTone(fixed))
        assertEquals("تم التعرف على شخص معروف", EventsEngine.formatCleanEventTitle(fixed, hasIdentityChip = true))
        assertEquals("تم تحديث هوية الشخص", EventsEngine.formatCleanEventDetails(fixed, hasIdentityChip = true))
    }

    @Test
    fun timelineNodeToneMatchesAllEventSemantics() {
        assertEquals(TimelineNodeTone.SUSPICIOUS, EventsEngine.classifyTimelineNodeTone(ev("1", "2026-12-09 12:00:00", "suspicious_loitering", "critical")))
        assertEquals(TimelineNodeTone.UNKNOWN_OR_ALERT, EventsEngine.classifyTimelineNodeTone(ev("2", "2026-12-09 12:00:00", "face_unknown", "warning")))
        assertEquals(TimelineNodeTone.UNKNOWN_OR_ALERT, EventsEngine.classifyTimelineNodeTone(ev("3", "2026-12-09 12:00:00", "person_detected", "warning")))
        assertEquals(TimelineNodeTone.DOORBELL, EventsEngine.classifyTimelineNodeTone(ev("4", "2026-12-09 12:00:00", "doorbell_ring", "info")))
        assertEquals(TimelineNodeTone.KNOWN_OR_DOOR, EventsEngine.classifyTimelineNodeTone(ev("5", "2026-12-09 12:00:00", "face_known", "info")))
        assertEquals(TimelineNodeTone.DOOR_ACTION, EventsEngine.classifyTimelineNodeTone(ev("6", "2026-12-09 12:00:00", "door_open", "info")))
        assertEquals(TimelineNodeTone.DOOR_ACTION, EventsEngine.classifyTimelineNodeTone(ev("6b", "2026-12-09 12:00:00", "door_close", "info")))
        assertEquals(TimelineNodeTone.MEDIA_CAPTURE, EventsEngine.classifyTimelineNodeTone(ev("7a", "2026-12-09 12:00:00", "scheduled_video", "info")))
        assertEquals(TimelineNodeTone.MEDIA_CAPTURE, EventsEngine.classifyTimelineNodeTone(ev("7b", "2026-12-09 12:00:00", "scheduled_photo", "info")))
        assertEquals(TimelineNodeTone.NIGHT_WATCH_START, EventsEngine.classifyTimelineNodeTone(ev("7c", "2026-12-09 00:00:00", "night_watch_start", "info")))
        assertEquals(TimelineNodeTone.NIGHT_WATCH_END, EventsEngine.classifyTimelineNodeTone(ev("7d", "2026-12-09 05:30:00", "night_watch_end", "info")))
        assertEquals(TimelineNodeTone.CAMERA_SYSTEM, EventsEngine.classifyTimelineNodeTone(ev("7e", "2026-12-09 12:00:00", "session_flush", "info")))
        assertEquals(TimelineNodeTone.CAMERA_SYSTEM, EventsEngine.classifyTimelineNodeTone(ev("7f", "2026-12-09 12:00:00", "device_restart", "info")))
        assertEquals(TimelineNodeTone.INFO_ACCENT, EventsEngine.classifyTimelineNodeTone(ev("7g", "2026-12-09 12:00:00", "vehicle", "info")))
        assertEquals(TimelineNodeTone.NEUTRAL, EventsEngine.classifyTimelineNodeTone(ev("8", "2026-12-09 12:00:00", "motion", "info")))
    }

    @Test
    fun compactAlertCardClassifierSeparatesNonPhotoAlertsFromPhotoAndIdentityCards() {
        val noPhotoRing = ev("c1", "2026-12-09 14:49:00", "doorbell_ring", "info").copy(snapshotUrl = null)
        val manualVid = ev("c2", "2026-12-09 20:12:00", "scheduled_video", "info").copy(snapshotUrl = null, videoUrl = "/media/videos/v1.mp4")
        val nightStart = ev("c3", "2026-12-09 00:00:00", "night_watch_start", "info").copy(snapshotUrl = null)
        val camFlush = ev("c4", "2026-12-09 10:59:00", "session_flush", "info").copy(snapshotUrl = null)
        val photoMotion = ev("p1", "2026-12-09 19:49:00", "motion", "info", details = "حركة")
        val noPhotoMotion = ev("m1", "2026-12-10 19:37:00", "motion", "info", title = "حركة أمام الباب", details = "حركة قرب الباب").copy(snapshotUrl = null)
        val knownNoPhoto = ev("k1", "2026-12-09 18:47:00", "face_known", "info", personName = "خليل").copy(snapshotUrl = null)

        assertTrue(EventsEngine.isCompactAlertCard(noPhotoRing))
        assertTrue(EventsEngine.isCompactAlertCard(manualVid))
        assertTrue(EventsEngine.isCompactAlertCard(nightStart))
        assertTrue(EventsEngine.isCompactAlertCard(camFlush))
        assertFalse(EventsEngine.isCompactAlertCard(photoMotion))
        // Doorway motion cards ALWAYS render with the full Event Card layout (never compact grey strip!)
        assertFalse(EventsEngine.isCompactAlertCard(noPhotoMotion))
        assertFalse(EventsEngine.isCompactAlertCard(knownNoPhoto, hasIdentityChip = true))
    }

    @Test
    fun doorbellRingIsNeverClassifiedAsSuspiciousEvenWhenLegacySeverityIsCritical() {
        val legacyRing = ev(
            id = "ring-legacy",
            ts = "2026-12-09 14:49:00",
            kind = "doorbell_ring",
            severity = "critical",
            title = "رنين جرس الباب!",
            details = "ضغط على جرس الباب"
        )
        val newRing = ev(
            id = "ring-new",
            ts = "2026-12-09 15:10:00",
            kind = "doorbell_ring",
            severity = "info",
            title = "رنين جرس الباب",
            details = "ضغط على جرس الباب"
        )
        for (ring in listOf(legacyRing, newRing)) {
            assertFalse("Doorbell ring must never be suspicious", EventsEngine.isSuspiciousEvent(ring))
            assertFalse("Doorbell ring must not match suspicious filter", EventsEngine.matchesCategory(ring, "suspicious"))
            assertTrue("Doorbell ring must match door filter", EventsEngine.matchesCategory(ring, "door"))
            assertEquals("جرس الباب", EventsEngine.categoryArabicLabel(ring.kind, ring.severity))
            assertEquals(TimelineNodeTone.DOORBELL, EventsEngine.classifyTimelineNodeTone(ring))
            assertEquals("رنين جرس الباب", EventsEngine.formatCleanEventTitle(ring, hasIdentityChip = false))
        }

        // Genuine suspicious alerts remain classified as suspicious
        val tamper = ev("sus-1", "2026-12-09 16:00:00", "suspicious_tamper", "critical", "تلاعب بالعدسة")
        assertTrue(EventsEngine.isSuspiciousEvent(tamper))
        assertTrue(EventsEngine.matchesCategory(tamper, "suspicious"))
        assertEquals("تنبيه مشبوه", EventsEngine.categoryArabicLabel(tamper.kind, tamper.severity))
        assertEquals(TimelineNodeTone.SUSPICIOUS, EventsEngine.classifyTimelineNodeTone(tamper))
    }
}
