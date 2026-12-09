package com.example.smartdoorcam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class TimelineAndZoomTest {

    @Test
    fun format12HourShort_handlesAllClockBoundaries() {
        assertEquals("12:05 ص", TimeFormatters.format12HourShort("2026-12-06 00:05:12"))
        assertEquals("1:09 ص", TimeFormatters.format12HourShort("2026-12-06 01:09:00"))
        assertEquals("11:59 ص", TimeFormatters.format12HourShort("2026-12-06 11:59:59"))
        assertEquals("12:00 م", TimeFormatters.format12HourShort("2026-12-06 12:00:00"))
        assertEquals("1:45 م", TimeFormatters.format12HourShort("2026-12-06 13:45:00"))
        assertEquals("8:13 م", TimeFormatters.format12HourShort("2026-12-06 20:13:39"))
        assertEquals("11:59 م", TimeFormatters.format12HourShort("2026-12-06 23:59:59"))
    }

    @Test
    fun format12HourFull_preservesDateAndSeconds() {
        assertEquals("2026-12-06 • 8:13:39 م", TimeFormatters.format12HourFull("2026-12-06 20:13:39"))
        assertEquals("2026-12-06 • 12:00:05 ص", TimeFormatters.format12HourFull("2026-12-06 00:00:05"))
    }

    @Test
    fun formatArabicRelativeTime_coversMomentsMinutesHoursDaysMonthsYears() {
        val now = 1_796_580_000L
        assertEquals("منذ لحظات", TimeFormatters.formatArabicRelativeTime(now - 10, now))
        assertEquals("منذ دقيقة", TimeFormatters.formatArabicRelativeTime(now - 60, now))
        assertEquals("منذ دقيقتين", TimeFormatters.formatArabicRelativeTime(now - 125, now))
        assertEquals("منذ 5 دقائق", TimeFormatters.formatArabicRelativeTime(now - 5 * 60, now))
        assertEquals("منذ 15 دقيقة", TimeFormatters.formatArabicRelativeTime(now - 15 * 60, now))
        assertEquals("منذ ساعة", TimeFormatters.formatArabicRelativeTime(now - 3600, now))
        assertEquals("منذ ساعتين", TimeFormatters.formatArabicRelativeTime(now - 2 * 3600, now))
        assertEquals("منذ 5 ساعات", TimeFormatters.formatArabicRelativeTime(now - 5 * 3600, now))
        assertEquals("منذ 14 ساعة", TimeFormatters.formatArabicRelativeTime(now - 14 * 3600, now))
        assertEquals("منذ يوم", TimeFormatters.formatArabicRelativeTime(now - 86_400, now))
        assertEquals("منذ يومين", TimeFormatters.formatArabicRelativeTime(now - 2 * 86_400, now))
        assertEquals("منذ 5 أيام", TimeFormatters.formatArabicRelativeTime(now - 5 * 86_400, now))
        assertEquals("منذ 15 يوماً", TimeFormatters.formatArabicRelativeTime(now - 15 * 86_400, now))
        assertEquals("منذ شهر", TimeFormatters.formatArabicRelativeTime(now - 35 * 86_400, now))
        assertEquals("منذ شهرين", TimeFormatters.formatArabicRelativeTime(now - 65 * 86_400, now))
        assertEquals("منذ سنة", TimeFormatters.formatArabicRelativeTime(now - 400 * 86_400, now))
        assertEquals("منذ سنتين", TimeFormatters.formatArabicRelativeTime(now - 750 * 86_400, now))
    }

    @Test
    fun resolveEpochSec_normalizesSecondsMillisAndDateString() {
        assertEquals(1_796_580_000L, TimeFormatters.resolveEpochSec(1_796_580_000L, ""))
        assertEquals(1_796_580_000L, TimeFormatters.resolveEpochSec(1_796_580_000_123L, ""))
        val parsed = TimeFormatters.resolveEpochSec(0L, "2026-12-06 20:13:39")
        assertTrue("Expected positive parsed epoch seconds, got $parsed", parsed > 1_700_000_000L)
    }

    @Test
    fun formatMediaDuration_formatsMmSsCleanly() {
        assertEquals("00:00", TimeFormatters.formatMediaDuration(0f))
        assertEquals("00:09", TimeFormatters.formatMediaDuration(9.4f))
        assertEquals("01:05", TimeFormatters.formatMediaDuration(65.9f))
    }

    @Test
    fun mediaZoomMath_clampPanRespectsScaleAndBounds() {
        val (x1, y1) = MediaZoomMath.clampPan(200f, -200f, scale = 1f, boxW = 900f, boxH = 506f)
        assertEquals(0f, x1, 0.01f)
        assertEquals(0f, y1, 0.01f)

        // At 2x on 900x506 (16:9), maxX = (1800 - 900) / 2 = 450, maxY = (1012 - 506) / 2 = 253
        val (x2, y2) = MediaZoomMath.clampPan(999f, -999f, scale = 2f, boxW = 900f, boxH = 506.25f, contentAspect = 16f / 9f)
        assertEquals(450f, x2, 0.5f)
        assertEquals(-253.125f, y2, 0.5f)
    }

    @Test
    fun mediaZoomMath_doubleTapTogglesZoomAtExactFocalSpot() {
        // Double-tap right-bottom quadrant -> should zoom to 2.6x and pan negative so tapped spot stays under finger
        val (s1, tx1, ty1) = MediaZoomMath.computeDoubleTapZoom(
            oldScale = 1f, tapX = 700f, tapY = 400f, boxW = 900f, boxH = 506.25f
        )
        assertEquals(2.6f, s1, 0.001f)
        assertTrue("Expected negative panX for right tap, got $tx1", tx1 < 0f)
        assertTrue("Expected negative panY for bottom tap, got $ty1", ty1 < 0f)

        // Second double-tap while zoomed -> cleanly resets to 1.0x, (0, 0)
        val (s2, tx2, ty2) = MediaZoomMath.computeDoubleTapZoom(
            oldScale = s1, tapX = 700f, tapY = 400f, boxW = 900f, boxH = 506.25f
        )
        assertEquals(1f, s2, 0.001f)
        assertEquals(0f, tx2, 0.001f)
        assertEquals(0f, ty2, 0.001f)
    }

    @Test
    fun mediaZoomMath_pinchZoomClampsMaxScaleAndPreservesCentroid() {
        val (sMax, _, _) = MediaZoomMath.computePinchZoom(
            oldScale = 4f, zoomChange = 3f, panX = 0f, panY = 0f,
            panChangeX = 0f, panChangeY = 0f, centroidX = 450f, centroidY = 253f,
            boxW = 900f, boxH = 506.25f
        )
        assertEquals(5f, sMax, 0.001f)

        val (sMid, tx, ty) = MediaZoomMath.computePinchZoom(
            oldScale = 1f, zoomChange = 2f, panX = 0f, panY = 0f,
            panChangeX = 10f, panChangeY = -5f, centroidX = 600f, centroidY = 300f,
            boxW = 900f, boxH = 506.25f
        )
        assertEquals(2f, sMid, 0.001f)
        assertTrue(abs(tx - (-140f)) < 1f)
        assertTrue(abs(ty - (-51.875f)) < 1f)
    }

    @Test
    fun recordingsEngine_filtersByTypeDateTimeOfDaySearchAndSortsCleanly() {
        val now = TimeFormatters.resolveEpochSec(0L, "2026-12-06 22:00:00")
        val items = listOf(
            RecordingItem("manual_1.jpg", "snapshots", "photo", "/media/snapshots/manual_1.jpg", 27_000L, "2026-12-06 14:15:00", TimeFormatters.resolveEpochSec(0L, "2026-12-06 14:15:00"), customTitle = "زيارة عامل التوصيل"),
            RecordingItem("rec_2.mp4", "recordings", "video", "/media/recordings/rec_2.mp4", 4_500_000L, "2026-12-06 21:30:00", TimeFormatters.resolveEpochSec(0L, "2026-12-06 21:30:00")),
            RecordingItem("suspicious_3.mp4", "recordings", "video", "/media/recordings/suspicious_3.mp4", 2_100_000L, "2026-12-05 03:10:00", TimeFormatters.resolveEpochSec(0L, "2026-12-05 03:10:00")),
            RecordingItem("manual_4.jpg", "snapshots", "photo", "/media/snapshots/manual_4.jpg", 31_000L, "2026-11-20 09:00:00", TimeFormatters.resolveEpochSec(0L, "2026-11-20 09:00:00"))
        )

        // Default sort: newest first
        val allNewest = RecordingsEngine.filterAndSort(items, sort = RecordingsSort.NEWEST, nowEpochSec = now)
        assertEquals(listOf("rec_2.mp4", "manual_1.jpg", "suspicious_3.mp4", "manual_4.jpg"), allNewest.map { it.filename })

        // Oldest first
        val allOldest = RecordingsEngine.filterAndSort(items, sort = RecordingsSort.OLDEST, nowEpochSec = now)
        assertEquals("manual_4.jpg", allOldest.first().filename)

        // Largest first
        val allLargest = RecordingsEngine.filterAndSort(items, sort = RecordingsSort.LARGEST, nowEpochSec = now)
        assertEquals("rec_2.mp4", allLargest.first().filename)

        // Filter: Today + Night
        val todayNight = RecordingsEngine.filterAndSort(
            items,
            dateRange = DateRangeFilter.TODAY,
            timeOfDay = TimeOfDayFilter.NIGHT,
            nowEpochSec = now
        )
        assertEquals(listOf("rec_2.mp4"), todayNight.map { it.filename })

        // Filter: Yesterday
        val yesterday = RecordingsEngine.filterAndSort(items, dateRange = DateRangeFilter.YESTERDAY, nowEpochSec = now)
        assertEquals(listOf("suspicious_3.mp4"), yesterday.map { it.filename })

        // Filter: Specific calendar day
        val specific = RecordingsEngine.filterAndSort(
            items,
            dateRange = DateRangeFilter.SPECIFIC_DAY,
            selectedDayKey = "2026-11-20",
            nowEpochSec = now
        )
        assertEquals(listOf("manual_4.jpg"), specific.map { it.filename })

        // Search by custom Arabic title
        val searched = RecordingsEngine.filterAndSort(items, query = "التوصيل", nowEpochSec = now)
        assertEquals(listOf("manual_1.jpg"), searched.map { it.filename })

        // Group by day preserves section headers
        val sections = RecordingsEngine.groupByDay(allNewest, nowEpochSec = now)
        assertEquals(3, sections.size)
        assertTrue(sections[0].arabicTitle.startsWith("اليوم"))
        assertEquals(2, sections[0].items.size)
        assertTrue(sections[1].arabicTitle.startsWith("أمس"))
    }

    @Test
    fun recordingsEngine_buildsSaturdayFirstCalendarAndSanitizesCustomTitles() {
        val now = TimeFormatters.resolveEpochSec(0L, "2026-12-06 22:00:00")
        val counts = mapOf("2026-12-06" to 5, "2026-12-01" to 2)
        val cells = RecordingsEngine.buildCalendarMonth(2026, 12, counts, nowEpochSec = now)
        assertEquals(0, cells.size % 7)
        assertEquals(31, cells.count { it.dayOfMonth in 1..31 })
        val dec6 = cells.first { it.dayKey == "2026-12-06" }
        assertTrue(dec6.isToday)
        assertEquals(5, dec6.itemCount)

        // Custom title sanitization removes emojis/control chars and caps at 80 chars
        assertEquals("زيارة سريعة", RecordingsEngine.sanitizeCustomTitle("  زيارة\n\tسريعة  "))
        val longTitle = "أ".repeat(120)
        assertEquals(80, RecordingsEngine.sanitizeCustomTitle(longTitle).length)

        // Human-readable size formatting
        assertEquals("512 B", RecordingsEngine.formatSize(512L))
        assertEquals("27 KB", RecordingsEngine.formatSize(27 * 1024L))
        assertEquals("4.5 MB", RecordingsEngine.formatSize((4.5 * 1024 * 1024).toLong()))
    }

    @Test
    fun recordingsEngine_replacesKnownFaceTitleWithPersonNameAndPreservesOtherTitles() {
        val ts = 1_796_580_000L
        val knownPhoto = RecordingItem(
            filename = "known_20261209_184700.jpg",
            folder = "snapshots",
            kind = "photo",
            url = "/media/snapshots/known_20261209_184700.jpg",
            sizeBytes = 34 * 1024L,
            modifiedAt = "2026-12-09 18:47:00",
            modifiedUnix = ts,
            faceId = "face_1",
            personName = "سعيد حرفيش"
        )
        val knownSpec = RecordingsEngine.resolveCardTitle(knownPhoto)
        assertEquals("سعيد حرفيش", knownSpec.title)
        assertTrue(knownSpec.isPersonLink)
        assertEquals("سعيد حرفيش", RecordingsEngine.displayTitleFor(knownPhoto))

        // Live face name override wins over stale embedded name
        val overriddenSpec = RecordingsEngine.resolveCardTitle(knownPhoto, linkedPersonName = "عبد الله القذافي")
        assertEquals("عبد الله القذافي", overriddenSpec.title)
        assertTrue(overriddenSpec.isPersonLink)

        // Background face_* snapshot also resolves to person name
        val bgFacePhoto = knownPhoto.copy(filename = "face_20261209_184705.jpg", personName = "عبد الله القذافي")
        assertEquals(RecordingCardTitleSpec("عبد الله القذافي", isPersonLink = true), RecordingsEngine.resolveCardTitle(bgFacePhoto))

        // Known capture without personName falls back cleanly to "وجه معروف" (non-link)
        val knownNoName = knownPhoto.copy(personName = null)
        assertEquals(RecordingCardTitleSpec("وجه معروف", isPersonLink = false), RecordingsEngine.resolveCardTitle(knownNoName))

        // Unknown capture corrected to a known person replaces "شخص مجهول" with person name; unattributed stays "شخص مجهول"
        val correctedUnknown = knownPhoto.copy(filename = "unknown_20261209_184710.jpg", personName = "سعيد حرفيش")
        assertEquals(RecordingCardTitleSpec("سعيد حرفيش", isPersonLink = true), RecordingsEngine.resolveCardTitle(correctedUnknown))
        val plainUnknown = knownPhoto.copy(filename = "unknown_20261209_184710.jpg", personName = null)
        assertEquals(RecordingCardTitleSpec("شخص مجهول", isPersonLink = false), RecordingsEngine.resolveCardTitle(plainUnknown))

        // Non-face titles (فتح الباب، غلق الباب، لقطة صورة، تسجيل يدوي، سلوك مشبوه، customTitle) are strictly preserved!
        val doorOpen = knownPhoto.copy(filename = "door_open_20261209_184720.jpg", personName = "سعيد حرفيش")
        assertEquals(RecordingCardTitleSpec("فتح الباب", isPersonLink = false), RecordingsEngine.resolveCardTitle(doorOpen))

        val doorClose = knownPhoto.copy(filename = "door_close_20261209_184730.jpg", personName = null)
        assertEquals(RecordingCardTitleSpec("غلق الباب", isPersonLink = false), RecordingsEngine.resolveCardTitle(doorClose))

        val genericPhoto = knownPhoto.copy(filename = "snap_20261209_184740.jpg", personName = null)
        assertEquals(RecordingCardTitleSpec("لقطة صورة", isPersonLink = false), RecordingsEngine.resolveCardTitle(genericPhoto))

        val manualRec = knownPhoto.copy(filename = "rec_20261209_184750.mp4", kind = "video", personName = null)
        assertEquals(RecordingCardTitleSpec("تسجيل يدوي", isPersonLink = false), RecordingsEngine.resolveCardTitle(manualRec))

        val customRenamed = knownPhoto.copy(customTitle = "زيارة عائلية")
        assertEquals(RecordingCardTitleSpec("زيارة عائلية", isPersonLink = false), RecordingsEngine.resolveCardTitle(customRenamed))

        // Bottom metadata line merges relative time + size without repeating "صورة"
        val metaFull = RecordingsEngine.resolveCardMetaParts("منذ ساعة", 34 * 1024L)
        assertEquals("منذ ساعة", metaFull.relativeTime)
        assertEquals("34 KB", metaFull.sizeLabel)
        assertEquals("منذ ساعة • 34 KB", metaFull.formatSummary())
        assertFalse(metaFull.formatSummary().contains("صورة"))

        val metaBlankRel = RecordingsEngine.resolveCardMetaParts("   ", 34 * 1024L)
        assertEquals("", metaBlankRel.relativeTime)
        assertEquals("34 KB", metaBlankRel.formatSummary())

        // Search in RecordingsPage finds captures by person name
        val hits = RecordingsEngine.filterAndSort(
            items = listOf(knownPhoto, genericPhoto, doorOpen),
            query = "سعيد",
            nowEpochSec = ts + 60L
        )
        assertEquals(listOf(knownPhoto.filename, doorOpen.filename).toSet(), hits.map { it.filename }.toSet())
    }

    @Test
    fun sessionLifecyclePolicy_handlesTabSwitchAppExitAndKeepAliveCorrectly() {
        // Leaving LIVE while session active & keep-alive not chosen -> show floating confirmation box
        assertEquals(
            SessionTransitionDecision.SHOW_FLOATING_PROMPT,
            SessionLifecyclePolicy.decideTabSwitch(fromIsLive = true, targetIsLive = false, isSessionActive = true, keepSessionAlive = false)
        )
        // Leaving LIVE when user already chose Keep Session Alive -> switch directly without re-prompting
        assertEquals(
            SessionTransitionDecision.PROCEED_DIRECTLY,
            SessionLifecyclePolicy.decideTabSwitch(fromIsLive = true, targetIsLive = false, isSessionActive = true, keepSessionAlive = true)
        )
        // Leaving LIVE when session already closed/inactive -> switch directly
        assertEquals(
            SessionTransitionDecision.PROCEED_DIRECTLY,
            SessionLifecyclePolicy.decideTabSwitch(fromIsLive = true, targetIsLive = false, isSessionActive = false, keepSessionAlive = false)
        )
        // Switching between non-LIVE tabs -> switch directly
        assertEquals(
            SessionTransitionDecision.PROCEED_DIRECTLY,
            SessionLifecyclePolicy.decideTabSwitch(fromIsLive = false, targetIsLive = false, isSessionActive = true, keepSessionAlive = false)
        )

        // Exiting app while session active -> ALWAYS show floating prompt so user decides Terminate vs Keep Open
        assertEquals(
            SessionTransitionDecision.SHOW_FLOATING_PROMPT,
            SessionLifecyclePolicy.decideAppExit(isSessionActive = true)
        )
        assertEquals(
            SessionTransitionDecision.PROCEED_DIRECTLY,
            SessionLifecyclePolicy.decideAppExit(isSessionActive = false)
        )

        // Backgrounding (ON_STOP): Keep Alive keeps camera open; otherwise immediately disconnect to free P2P slot
        assertEquals(
            SessionCloseMode.KEEP_ALIVE,
            SessionLifecyclePolicy.decideBackgroundStop(isSessionActive = true, keepSessionAlive = true, suppressUntilMs = 0L, nowMs = 10_000L)
        )
        assertEquals(
            SessionCloseMode.IMMEDIATE_DISCONNECT,
            SessionLifecyclePolicy.decideBackgroundStop(isSessionActive = true, keepSessionAlive = false, suppressUntilMs = 0L, nowMs = 10_000L)
        )
        assertEquals(
            SessionCloseMode.NONE,
            SessionLifecyclePolicy.decideBackgroundStop(isSessionActive = true, keepSessionAlive = false, suppressUntilMs = 20_000L, nowMs = 10_000L)
        )

        // Foreground resume (ON_START): NEVER silently reconnect if user explicitly terminated the session
        assertEquals(false, SessionLifecyclePolicy.shouldAutoResumeOnForeground(pausedByLifecycle = true, terminatedByUser = true, keepSessionAlive = false))
        assertEquals(false, SessionLifecyclePolicy.shouldAutoResumeOnForeground(pausedByLifecycle = false, terminatedByUser = false, keepSessionAlive = true))
        assertEquals(true, SessionLifecyclePolicy.shouldAutoResumeOnForeground(pausedByLifecycle = true, terminatedByUser = false, keepSessionAlive = false))
    }

    @Test
    fun instantFlush_detectsBasicPrivateSupportAndFormatsHonestSummary() {
        assertTrue(SessionLifecyclePolicy.hasBasicPrivateCapability(listOf("basic_flip", "basic_private"), listOf(103, 105)))
        assertTrue(SessionLifecyclePolicy.hasBasicPrivateCapability(listOf("basic_flip"), listOf(103, 105)))
        assertEquals(
            false,
            SessionLifecyclePolicy.hasBasicPrivateCapability(
                listOf("basic_flip", "basic_osd", "motion_switch", "device_restart"),
                listOf(103, 104, 134, 162)
            )
        )
        assertEquals(false, SessionLifecyclePolicy.hasBasicPrivateCapability(emptyList(), emptyList()))

        val (msgPulsed, delayPulsed) = SessionLifecyclePolicy.formatInstantFlushSummary(
            pcCleared = true, tokenRefreshed = true, basicPrivateSupported = true, privacyPulsed = true
        )
        assertTrue(msgPulsed.contains("جميع الأجهزة"))
        assertTrue(msgPulsed.contains("الكمبيوتر"))
        assertEquals(2600L, delayPulsed)

        val (msgUnsupported, delayUnsupported) = SessionLifecyclePolicy.formatInstantFlushSummary(
            pcCleared = false, tokenRefreshed = true, basicPrivateSupported = false, privacyPulsed = false, zombiesPurged = 2
        )
        assertTrue(msgUnsupported.contains("جلسات الهاتف"))
        assertTrue(msgUnsupported.contains("2"))
        assertFalse("User-facing flush summary must avoid technical jargon", msgUnsupported.contains("basic_private"))
        assertEquals(1800L, delayUnsupported)

        // Zero-overlap toast placement & dynamic dock geometry
        assertEquals(ToastPlacement.TOP_OVERLAY, SessionLifecyclePolicy.decideToastPlacement(isFullscreen = false, navOnTop = false))
        assertEquals(ToastPlacement.BOTTOM_OVERLAY, SessionLifecyclePolicy.decideToastPlacement(isFullscreen = false, navOnTop = true))
        assertEquals(ToastPlacement.TOP_FULLSCREEN_SAFE, SessionLifecyclePolicy.decideToastPlacement(isFullscreen = true, navOnTop = false))
        assertEquals(ToastPlacement.TOP_FULLSCREEN_SAFE, SessionLifecyclePolicy.decideToastPlacement(isFullscreen = true, navOnTop = true))

        val bottomGeom = SessionLifecyclePolicy.computeFloatingDockClearances(dockHeightDp = 70f, navOnTop = false)
        assertTrue("Prompt offset must strictly exceed dock height + margins", bottomGeom.promptOffsetDp > bottomGeom.dockOccupiedDp)
        assertTrue("Page bottom clearance must clear the bottom floating dock", bottomGeom.pageBottomClearanceDp > bottomGeom.dockOccupiedDp)
        assertEquals(10f, bottomGeom.pageTopClearanceDp, 0.01f)

        val topGeom = SessionLifecyclePolicy.computeFloatingDockClearances(dockHeightDp = 70f, navOnTop = true)
        assertTrue("Page top clearance must clear the top floating dock", topGeom.pageTopClearanceDp > topGeom.dockOccupiedDp)
        assertEquals(18f, topGeom.pageBottomClearanceDp, 0.01f)

        // Post-flush escalation triggers ONLY when close_reason=100 repeats right after flush on a non-basic_private model
        assertTrue(
            SessionLifecyclePolicy.shouldSuggestSoftRebootFallback(
                closeReason = 100, flushCompletedAtMs = 10_000L, nowMs = 15_000L, basicPrivateSupported = false
            )
        )
        assertEquals(
            false,
            SessionLifecyclePolicy.shouldSuggestSoftRebootFallback(
                closeReason = 100, flushCompletedAtMs = 10_000L, nowMs = 15_000L, basicPrivateSupported = true
            )
        )
        assertEquals(
            false,
            SessionLifecyclePolicy.shouldSuggestSoftRebootFallback(
                closeReason = 0, flushCompletedAtMs = 10_000L, nowMs = 15_000L, basicPrivateSupported = false
            )
        )
    }

    @Test
    fun cameraImageGrading_preservesIdentityAndAppliesAll7ParametersAndPresets() {
        val def = CameraImageGrading.DEFAULT
        assertTrue(def.isDefault())
        assertEquals(0, def.activeAdjustmentCount())
        assertEquals(8, CameraImageGrading.PRESETS.size)
        assertEquals(7, CameraGradeParam.entries.size)

        val idLut = CameraImageGrading.buildToneLut(def, steps = 16)
        assertEquals(0.0, idLut.first(), 0.0001)
        assertEquals(1.0, idLut.last(), 0.0001)
        assertEquals(0.5, CameraImageGrading.evalTone(0.5, def), 0.0001)

        val bright = def.withParam(CameraGradeParam.EXPOSURE, 150).withParam(CameraGradeParam.BRIGHTNESS, 40)
        assertEquals(100, bright.exposure)
        assertTrue(CameraImageGrading.evalTone(0.4, bright) > 0.4)

        val shd = def.withParam(CameraGradeParam.SHADOWS, 80)
        assertTrue(CameraImageGrading.evalTone(0.15, shd) > 0.25)
        assertEquals(1.0, CameraImageGrading.evalTone(1.0, shd), 0.0001)

        val antiGlare = CameraImageGrading.PRESETS.first { it.id == "anti_glare" }.state
        assertTrue(antiGlare.whites < 0)
        assertTrue(antiGlare.shadows > 0)
        assertTrue(CameraImageGrading.evalTone(0.95, antiGlare) < 0.95)

        val mono = CameraImageGrading.PRESETS.first { it.id == "mono_sharp" }.state
        assertEquals(0.0, CameraImageGrading.effectiveSaturation(mono), 0.0001)
    }

    @Test
    fun eventsEngine_filtersSearchesSortsGroupsAndPaginatesLazily() {
        val nowSec = TimeFormatters.resolveEpochSec(0L, "2026-12-07 14:30:00")
        val sample = listOf(
            DoorEventItem("e1", "2026-12-07 14:15:00", "door_open", "info", "تم فتح الباب", "فتح من الهاتف", "/media/snapshots/door_1.jpg", null),
            DoorEventItem("e2", "2026-12-07 02:10:00", "suspicious_night", "critical", "تنبيه ليلي", "حركة ليلية", "/media/snapshots/n1.jpg", "/media/recordings/n1.mp4"),
            DoorEventItem("e3", "2026-12-06 10:00:00", "face_known", "info", "تم التعرف على: أحمد", "وصل أحمد أمام الباب", "/media/snapshots/f1.jpg", null),
            DoorEventItem("e4", "2026-12-05 22:00:00", "doorbell_ring", "warning", "رنين جرس الباب", "شخص عند الباب", null, null)
        )

        // Category + media filters
        assertEquals(1, EventsEngine.filterAndSort(sample, categoryFilter = "suspicious", nowEpochSec = nowSec).size)
        assertEquals(1, EventsEngine.filterAndSort(sample, categoryFilter = "face", nowEpochSec = nowSec).size)
        assertEquals(2, EventsEngine.filterAndSort(sample, categoryFilter = "door", nowEpochSec = nowSec).size)
        assertEquals(3, EventsEngine.filterAndSort(sample, categoryFilter = "media", nowEpochSec = nowSec).size)

        // Date & Time-of-Day filters
        assertEquals(2, EventsEngine.filterAndSort(sample, dateRange = DateRangeFilter.TODAY, nowEpochSec = nowSec).size)
        assertEquals(1, EventsEngine.filterAndSort(sample, dateRange = DateRangeFilter.YESTERDAY, nowEpochSec = nowSec).size)
        assertEquals(2, EventsEngine.filterAndSort(sample, timeOfDay = TimeOfDayFilter.NIGHT, nowEpochSec = nowSec).size)
        assertEquals(2, EventsEngine.filterAndSort(sample, timeOfDay = TimeOfDayFilter.DAY, nowEpochSec = nowSec).size)

        // Priority sort places critical -> warning -> info
        val byPrio = EventsEngine.filterAndSort(sample, sort = EventsSort.PRIORITY, nowEpochSec = nowSec)
        assertEquals(listOf("e2", "e4", "e1", "e3"), byPrio.map { it.id })

        // Arabic search + primary media preference (video over snapshot)
        val searchHits = EventsEngine.filterAndSort(sample, query = "أحمد", nowEpochSec = nowSec)
        assertEquals(listOf("e3"), searchHits.map { it.id })
        assertEquals("/media/recordings/n1.mp4", EventsEngine.primaryMediaUrl(sample[1]))
        assertEquals("video", EventsEngine.primaryMediaKind(sample[1]))
        assertEquals(false, EventsEngine.hasMedia(sample[3]))

        // Day counts & day grouping
        val counts = EventsEngine.countByDay(sample)
        assertEquals(2, counts["2026-12-07"])
        assertEquals(1, counts["2026-12-06"])
        val grouped = EventsEngine.groupByDay(byPrio, nowEpochSec = nowSec)
        assertEquals(3, grouped.size)

        // True lazy pagination ("عرض أكثر" windowing)
        val many = (1..27).map { i ->
            DoorEventItem("id_$i", "2026-12-07 10:${(i % 60).toString().padStart(2, '0')}:00", "motion", "info", "حدث $i", "تفاصيل", null, null)
        }
        val page1 = EventsEngine.paginate(many, visibleLimit = 12, pageSize = 12)
        assertEquals(12, page1.visibleItems.size)
        assertEquals(15, page1.remainingCount)
        assertEquals(12, page1.nextBatchCount)
        assertTrue(page1.hasMore)

        val page2 = EventsEngine.paginate(many, visibleLimit = 24, pageSize = 12)
        assertEquals(24, page2.visibleItems.size)
        assertEquals(3, page2.remainingCount)
        assertEquals(3, page2.nextBatchCount)
        assertTrue(page2.hasMore)

        val page3 = EventsEngine.paginate(many, visibleLimit = 36, pageSize = 12)
        assertEquals(27, page3.visibleItems.size)
        assertEquals(0, page3.remainingCount)
        assertEquals(false, page3.hasMore)
    }

    @Test
    fun floatingDockDragSnap_snapsMagneticallyOnPartialDragAndFlicks() {
        val minY = 20f
        val maxY = 1820f // 1800px travel span

        // Starting from TOP: small accidental 10% nudge returns to TOP
        assertTrue(SessionLifecyclePolicy.decideDockSnapToTop(200f, minY, maxY, startedOnTop = true, velocityYPxPerSec = 0f))
        // Dragging down to ~30% or lower-middle automatically snaps to BOTTOM!
        assertEquals(false, SessionLifecyclePolicy.decideDockSnapToTop(560f, minY, maxY, startedOnTop = true, velocityYPxPerSec = 0f))
        assertEquals(false, SessionLifecyclePolicy.decideDockSnapToTop(1200f, minY, maxY, startedOnTop = true, velocityYPxPerSec = 0f))

        // Starting from BOTTOM: small 10% nudge returns to BOTTOM
        assertEquals(false, SessionLifecyclePolicy.decideDockSnapToTop(1650f, minY, maxY, startedOnTop = false, velocityYPxPerSec = 0f))
        // Dragging up past 22% from bottom (<=78% fraction) automatically snaps to TOP!
        assertTrue(SessionLifecyclePolicy.decideDockSnapToTop(1300f, minY, maxY, startedOnTop = false, velocityYPxPerSec = 0f))
        assertTrue(SessionLifecyclePolicy.decideDockSnapToTop(600f, minY, maxY, startedOnTop = false, velocityYPxPerSec = 0f))

        // Fast flicks snap immediately in flick direction regardless of distance
        assertTrue(SessionLifecyclePolicy.decideDockSnapToTop(1750f, minY, maxY, startedOnTop = false, velocityYPxPerSec = -900f))
        assertEquals(false, SessionLifecyclePolicy.decideDockSnapToTop(80f, minY, maxY, startedOnTop = true, velocityYPxPerSec = 900f))
    }

    @Test
    fun horizontalTabSwipe_respectsRtlLeftToRightNextAndBounds() {
        // In Arabic RTL: Left -> Right (+dx) advances to the NEXT tab (0 -> 1 -> 2 -> 3 -> 4)
        assertEquals(1, SessionLifecyclePolicy.resolveSwipeTabIndex(0, 5, deltaXPx = 180f, minSwipePx = 90f, isRtl = true))
        assertEquals(2, SessionLifecyclePolicy.resolveSwipeTabIndex(1, 5, deltaXPx = 180f, minSwipePx = 90f, isRtl = true))
        // Right -> Left (-dx) returns to the PREVIOUS tab (2 -> 1 -> 0)
        assertEquals(1, SessionLifecyclePolicy.resolveSwipeTabIndex(2, 5, deltaXPx = -180f, minSwipePx = 90f, isRtl = true))
        // Boundary clamping: no wrap past first or last tab
        assertEquals(null, SessionLifecyclePolicy.resolveSwipeTabIndex(0, 5, deltaXPx = -180f, minSwipePx = 90f, isRtl = true))
        assertEquals(null, SessionLifecyclePolicy.resolveSwipeTabIndex(4, 5, deltaXPx = 180f, minSwipePx = 90f, isRtl = true))
        // Micro jitter below threshold is ignored
        assertEquals(null, SessionLifecyclePolicy.resolveSwipeTabIndex(1, 5, deltaXPx = 40f, minSwipePx = 90f, isRtl = true))
    }

    @Test
    fun livePageViewportVisibilityAndZeroLagShift_neverLeaksIntoOtherTabs() {
        // Page 0 settled -> visible with 0px shift
        assertTrue(SessionLifecyclePolicy.isLivePageOnScreen(0, 0f))
        assertEquals(0f, SessionLifecyclePolicy.computeLivePageSwipeShiftPx(0, 0f, 1080f, isRtl = true), 0.01f)

        // Swiping Page 0 -> Page 1 (30% progress in RTL -> Page 0 shifts +324px right)
        assertTrue(SessionLifecyclePolicy.isLivePageOnScreen(0, 0.3f))
        assertEquals(324f, SessionLifecyclePolicy.computeLivePageSwipeShiftPx(0, 0.3f, 1080f, isRtl = true), 0.01f)

        // Swiping Page 0 -> Page 1 (70% progress: currentPage flipped to 1, offset = -0.3 -> +756px right)
        assertTrue(SessionLifecyclePolicy.isLivePageOnScreen(1, -0.3f))
        assertEquals(756f, SessionLifecyclePolicy.computeLivePageSwipeShiftPx(1, -0.3f, 1080f, isRtl = true), 0.01f)

        // Settled on Page 1 (Events) OR swiping Page 1 -> Page 2 (Recordings) -> NEVER visible!
        assertEquals(false, SessionLifecyclePolicy.isLivePageOnScreen(1, 0f))
        assertEquals(false, SessionLifecyclePolicy.isLivePageOnScreen(1, 0.4f))
        assertEquals(false, SessionLifecyclePolicy.isLivePageOnScreen(2, -0.4f))
        assertEquals(false, SessionLifecyclePolicy.isLivePageOnScreen(2, 0f))
        assertEquals(false, SessionLifecyclePolicy.isLivePageOnScreen(4, 0f))

        // Tab jump animation policy: smooth for neighbors only, instant for multi-tab jumps
        assertTrue(SessionLifecyclePolicy.shouldAnimateTabJump(0, 1))
        assertTrue(SessionLifecyclePolicy.shouldAnimateTabJump(3, 2))
        assertEquals(false, SessionLifecyclePolicy.shouldAnimateTabJump(0, 4))
        assertEquals(false, SessionLifecyclePolicy.shouldAnimateTabJump(1, 3))
    }

    @Test
    fun fastTimeParserMatchesSimpleDateFormatAndHandlesEdges() {
        val sdf = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
        val samples = listOf(
            "2026-12-07 01:45:09",
            "2024-02-29 23:59:59",
            "2026-01-01 00:00:00",
            "2026-07-15T14:30:05",
            "2026-12-06 12:00:00.789"
        )
        for (raw in samples) {
            val normalized = raw.replace('T', ' ').substring(0, 19)
            val expectedSec = (sdf.parse(normalized)?.time ?: 0L) / 1000L
            val parsed1 = TimeFormatters.resolveEpochSec(0L, raw)
            val parsed2 = TimeFormatters.resolveEpochSec(0L, raw) // cached hit
            assertEquals("Mismatch for $raw", expectedSec, parsed1)
            assertEquals("Cache mismatch for $raw", expectedSec, parsed2)
        }
        // Invalid/blank strings return 0L safely without throwing
        assertEquals(0L, TimeFormatters.resolveEpochSec(0L, ""))
        assertEquals(0L, TimeFormatters.resolveEpochSec(0L, "not-a-date"))
        assertEquals(0L, TimeFormatters.resolveEpochSec(0L, "2026-99-99 99:99:99"))
        // Direct unix timestamp takes priority over string
        assertEquals(1796590000L, TimeFormatters.resolveEpochSec(1796590000L, "2020-01-01 00:00:00"))
    }

    @Test
    fun calendarMonthBuilderWithThreadLocalCalendarMatchesLeapYearAndCounts() {
        val feb2024 = RecordingsEngine.buildCalendarMonth(
            year = 2024,
            month1To12 = 2,
            dayCounts = mapOf("2024-02-29" to 5, "2024-02-01" to 2),
            nowEpochSec = TimeFormatters.resolveEpochSec(0L, "2024-02-29 12:00:00")
        )
        val realDays = feb2024.filter { it.dayOfMonth > 0 }
        assertEquals(29, realDays.size)
        assertEquals(0, feb2024.size % 7)
        val leapCell = realDays.first { it.dayKey == "2024-02-29" }
        assertEquals(5, leapCell.itemCount)
        assertTrue(leapCell.isToday)
        val firstCell = realDays.first { it.dayKey == "2024-02-01" }
        assertEquals(2, firstCell.itemCount)
        assertEquals(false, firstCell.isToday)
    }

    @Test
    fun streamAudioControlNormalAndBoostMathIsExact() {
        // Clamping & boundaries
        assertEquals(0, StreamAudioControl.clampPercent(-25))
        assertEquals(0, StreamAudioControl.clampPercent(0))
        assertEquals(100, StreamAudioControl.clampPercent(100))
        assertEquals(200, StreamAudioControl.clampPercent(200))
        assertEquals(200, StreamAudioControl.clampPercent(999))

        assertTrue(StreamAudioControl.isMuted(0))
        assertEquals(false, StreamAudioControl.isMuted(1))
        assertEquals(false, StreamAudioControl.isBoosted(0))
        assertEquals(false, StreamAudioControl.isBoosted(100))
        assertTrue(StreamAudioControl.isBoosted(101))
        assertTrue(StreamAudioControl.isBoosted(200))

        // Gain curve continuity across 100% boundary & boost max (~3.2x)
        assertEquals(0f, StreamAudioControl.computeWebAudioGain(0), 0.001f)
        assertEquals(0.5f, StreamAudioControl.computeWebAudioGain(50), 0.001f)
        assertEquals(1.0f, StreamAudioControl.computeWebAudioGain(100), 0.001f)
        assertEquals(2.1f, StreamAudioControl.computeWebAudioGain(150), 0.001f)
        assertEquals(3.2f, StreamAudioControl.computeWebAudioGain(200), 0.001f)

        // Track coordinate mapping round-trip (normal limit sits at NORMAL_TRACK_SPLIT = 0.60f)
        assertEquals(0f, StreamAudioControl.percentToTrackFraction(0), 0.001f)
        assertEquals(StreamAudioControl.NORMAL_TRACK_SPLIT, StreamAudioControl.percentToTrackFraction(100), 0.001f)
        assertEquals(1f, StreamAudioControl.percentToTrackFraction(200), 0.001f)
        for (pct in listOf(0, 25, 50, 100, 125, 150, 175, 200)) {
            val f = StreamAudioControl.percentToTrackFraction(pct)
            val back = StreamAudioControl.trackFractionToPercent(f)
            assertTrue("Round-trip drift for $pct -> $back", kotlin.math.abs(pct - back) <= 1)
        }
    }

    @Test
    fun rtlShimmerMathSweepsStrictlyRightToLeftAndSynchronizesAcrossWindow() {
        val screenW = 1080f
        val samples = listOf(0.0f, 0.25f, 0.50f, 0.75f, 1.0f).map { p ->
            RtlShimmerMath.computeRtlBand(progress = p, refWidthPx = screenW, itemOffsetXPx = 0f)
        }
        // Strict monotonic Right -> Left movement (startX decreases as progress advances 0 -> 1)
        for (i in 0 until samples.lastIndex) {
            assertTrue(
                "RTL Shimmer must decrease X strictly right-to-left: ${samples[i].first} -> ${samples[i + 1].first}",
                samples[i].first > samples[i + 1].first
            )
            assertTrue(
                "Band width must remain positive and constant",
                samples[i].second > samples[i].first
            )
        }
        // Starts fully beyond right edge and exits fully beyond left edge
        assertTrue("Start band must enter from right edge", samples.first().first >= screenW)
        assertTrue("End band must exit past left edge", samples.last().second <= 0.01f)

        // Window-level coordinate synchronization shifts local coordinates by exact itemOffsetXPx
        val (leftCardStart, leftCardEnd) = RtlShimmerMath.computeRtlBand(0.5f, screenW, itemOffsetXPx = 40f)
        val (rightCardStart, rightCardEnd) = RtlShimmerMath.computeRtlBand(0.5f, screenW, itemOffsetXPx = 560f)
        assertEquals(520f, leftCardStart - rightCardStart, 0.01f)
        assertEquals(520f, leftCardEnd - rightCardEnd, 0.01f)

        // Theme-adaptive skeleton tones stay distinct across Light, Dark, and Dark Media Stage
        val lightTone = skeletonToneFor(WindowsLightPalette, darkStage = false)
        val darkTone = skeletonToneFor(ObsidianDarkPalette, darkStage = false)
        val stageTone = skeletonToneFor(WindowsLightPalette, darkStage = true)
        assertTrue(lightTone.base != darkTone.base)
        assertTrue(lightTone.highlight != lightTone.base)
        assertTrue(darkTone.highlight != darkTone.base)
        assertTrue(stageTone.base != lightTone.base && stageTone.highlight != stageTone.base)
    }

    @Test
    fun cameraRebootMathComputesMonotonicCountdownProgressAndBlockingMessage() {
        val start = 100_000L
        val end = start + CameraRebootMath.DEFAULT_REBOOT_MS // 125_000L

        assertEquals(25, CameraRebootMath.computeRemainingSec(start, end))
        assertEquals(0f, CameraRebootMath.computeProgress(start, start, end), 0.001f)

        assertEquals(13, CameraRebootMath.computeRemainingSec(start + 12_500L, end))
        assertEquals(0.5f, CameraRebootMath.computeProgress(start + 12_500L, start, end), 0.001f)

        assertEquals(1, CameraRebootMath.computeRemainingSec(end - 200L, end))
        assertEquals(0, CameraRebootMath.computeRemainingSec(end, end))
        assertEquals(0, CameraRebootMath.computeRemainingSec(end + 5_000L, end))
        assertEquals(1f, CameraRebootMath.computeProgress(end + 5_000L, start, end), 0.001f)

        // State flags & user-facing blocking message when user taps Connect during active reboot
        val idle = CameraRebootState()
        assertEquals(false, idle.isRebooting)
        val sending = CameraRebootState(sending = true, remainingSec = 25)
        assertTrue(sending.isRebooting)
        assertTrue(CameraRebootMath.formatBlockingConnectMessage(true, 25).contains("جاري إرسال"))

        val counting = CameraRebootState(sending = false, countdownActive = true, remainingSec = 14, progress = 0.44f)
        assertTrue(counting.isRebooting)
        val msg = CameraRebootMath.formatBlockingConnectMessage(false, 14)
        assertTrue("Expected Arabic reboot explanation: $msg", msg.contains("قيد إعادة التشغيل"))
        assertTrue("Expected remaining seconds in message: $msg", msg.contains("14ث"))
    }

    @Test
    fun uiGeometryMathEnforcesConcentricRadiiDialogGapAndLogicalPromptSlide() {
        // Exact concentric corner math for FloatingNavDock: R_outer - inset = R_inner
        assertEquals(
            18f,
            UiGeometryMath.concentricInnerRadiusDp(
                UiGeometryMath.DOCK_OUTER_RADIUS_DP,
                UiGeometryMath.DOCK_INSET_PADDING_DP
            ),
            0.001f
        )
        assertEquals(12f, UiGeometryMath.concentricInnerRadiusDp(16f, 4f), 0.001f)
        assertEquals(6f, UiGeometryMath.concentricInnerRadiusDp(8f, 10f), 0.001f)

        // Dialog button separation must be strictly >= 12.dp so Confirm & Cancel borders never touch
        assertTrue(UiGeometryMath.DIALOG_BUTTON_GAP_DP >= 12f)
        assertTrue(UiGeometryMath.DIALOG_BUTTON_HEIGHT_DP >= 44f)

        // Bottom-anchored SessionExitFloatingBox MUST use positive +Y offset (enters UP from bottom, exits DOWN to bottom)
        val bottomSlide = UiGeometryMath.sessionPromptSlideOffsetPx(heightPx = 220, navOnTop = false)
        assertTrue("Bottom prompt must enter from below (+Y), got $bottomSlide", bottomSlide > 220)

        // Top-anchored mirror MUST use negative -Y offset (enters DOWN from top, exits UP to top)
        val topSlide = UiGeometryMath.sessionPromptSlideOffsetPx(heightPx = 220, navOnTop = true)
        assertTrue("Top prompt must enter from above (-Y), got $topSlide", topSlide < -220)
        assertEquals(-bottomSlide, topSlide)
    }

    @Test
    fun notificationCatalogFormatsKnownUnknownNightWatchAndEnforcesDoorSafety() {
        // 1. Known face carries person name, role, match %, and allows trusted quick open-door action
        val knownSpec = NotificationCatalog.buildSpec(
            NotificationEventPayload(
                kind = "face_known",
                personName = "خليل",
                personRole = "عائلة",
                matchConfidencePct = 94,
                timestampText = "08:15 م"
            )
        )
        assertEquals("face_known", knownSpec.normalizedKind)
        assertEquals(NotificationChannelIds.CH_PEOPLE, knownSpec.channelId)
        assertTrue(knownSpec.title.contains("خليل"))
        assertTrue(knownSpec.title.contains("عائلة"))
        assertTrue(knownSpec.shortBody.contains("94%"))
        assertTrue(knownSpec.allowDoorOpenAction)
        assertEquals(NotificationNavTarget.LIVE, knownSpec.primaryNavTarget)

        // 2. Unknown face explicitly uses "مجهول" and NEVER attaches open-door action
        val unknownSpec = NotificationCatalog.buildSpec(
            NotificationEventPayload(kind = "face_unknown", timestampText = "09:00 م")
        )
        assertEquals("face_unknown", unknownSpec.normalizedKind)
        assertTrue(unknownSpec.title.contains("مجهول"))
        assertTrue(unknownSpec.shortBody.contains("مجهول"))
        assertEquals(false, unknownSpec.allowDoorOpenAction)

        // 3. Known face with empty/missing name safely degrades to unknown ("مجهول") with NO open-door action
        val blankKnown = NotificationCatalog.buildSpec(
            NotificationEventPayload(kind = "face_known", personName = "   ")
        )
        assertEquals("face_unknown", blankKnown.normalizedKind)
        assertTrue(blankKnown.title.contains("مجهول"))
        assertEquals(false, blankKnown.allowDoorOpenAction)

        // 4. Legacy SSE title person extraction works
        assertEquals("أحمد", NotificationCatalog.extractPersonFromText("وجه معروف: أحمد (عائلة)", ""))
        assertEquals(null, NotificationCatalog.extractPersonFromText("شخص مجهول أمام الباب", ""))

        // 5. Doorbell is critical + allows DoorSecurityGate-protected quick open
        val bellSpec = NotificationCatalog.buildSpec(NotificationEventPayload(kind = "doorbell_ring"))
        assertEquals(NotificationChannelIds.CH_CRITICAL, bellSpec.channelId)
        assertTrue(bellSpec.allowDoorOpenAction)

        // 6. Tamper, loitering, night intrusion, repeated visits are critical and NEVER allow door open
        val tamper = NotificationCatalog.buildSpec(NotificationEventPayload(kind = "suspicious_tamper"))
        assertEquals(NotificationChannelIds.CH_CRITICAL, tamper.channelId)
        assertEquals(false, tamper.allowDoorOpenAction)
        assertTrue(tamper.allowDarkEvidencePhoto)

        val loiter = NotificationCatalog.buildSpec(NotificationEventPayload(kind = "suspicious_loitering", loiterSec = 22))
        assertEquals(NotificationChannelIds.CH_CRITICAL, loiter.channelId)
        assertTrue(loiter.title.contains("22"))
        assertEquals(false, loiter.allowDoorOpenAction)

        val susNight = NotificationCatalog.buildSpec(NotificationEventPayload(kind = "suspicious_night"))
        assertEquals(NotificationChannelIds.CH_CRITICAL, susNight.channelId)
        assertEquals(false, susNight.allowDoorOpenAction)

        val repeated = NotificationCatalog.buildSpec(NotificationEventPayload(kind = "suspicious_repeated"))
        assertEquals(NotificationChannelIds.CH_CRITICAL, repeated.channelId)
        assertEquals(false, repeated.allowDoorOpenAction)

        // 7. Motion alert
        val motion = NotificationCatalog.buildSpec(NotificationEventPayload(kind = "motion"))
        assertEquals(NotificationChannelIds.CH_PEOPLE, motion.channelId)
        assertEquals(false, motion.allowDoorOpenAction)

        // 8. Night Watch start & end notifications route to CH_ACTIVITY with moon icon and schedule range
        val nwStart = NotificationCatalog.buildSpec(
            NotificationEventPayload(kind = "night_watch_start", nightStart = "23:00", nightEnd = "05:30")
        )
        assertEquals(NotificationChannelIds.CH_ACTIVITY, nwStart.channelId)
        assertEquals("moon", nwStart.iconKey)
        assertTrue(nwStart.title.contains("بدأت"))
        assertTrue(nwStart.shortBody.contains("23:00") && nwStart.shortBody.contains("05:30"))
        assertEquals(false, nwStart.allowDoorOpenAction)

        val nwEnd = NotificationCatalog.buildSpec(
            NotificationEventPayload(kind = "night_watch_end", nightStart = "23:00", nightEnd = "05:30")
        )
        assertEquals(NotificationChannelIds.CH_ACTIVITY, nwEnd.channelId)
        assertTrue(nwEnd.title.contains("انتهت"))

        // 9. Scheduled photo & video route to RECORDINGS and include schedule name
        val schPhoto = NotificationCatalog.buildSpec(
            NotificationEventPayload(kind = "scheduled_photo", scheduleName = "صور نهارية")
        )
        assertEquals(NotificationChannelIds.CH_ACTIVITY, schPhoto.channelId)
        assertEquals(NotificationNavTarget.RECORDINGS, schPhoto.primaryNavTarget)
        assertTrue(schPhoto.title.contains("صور نهارية"))

        val schVideo = NotificationCatalog.buildSpec(
            NotificationEventPayload(kind = "scheduled_video", scheduleName = "تسجيل ليلي")
        )
        assertEquals(NotificationChannelIds.CH_ACTIVITY, schVideo.channelId)
        assertEquals(NotificationNavTarget.RECORDINGS, schVideo.primaryNavTarget)
        assertTrue(schVideo.title.contains("تسجيل ليلي"))

        // 10. Granular user preferences gate each category accurately
        val baseCfg = ServerConfig(
            serverUrl = "https://192.168.1.2:8787",
            apiToken = "",
            safeHoldToOpen = false,
            alertsEnabled = true,
            notifyPeopleFaces = false,
            notifyMotionAndSecurity = true,
            notifyNightWatch = false,
            notifyScheduledCaptures = false
        )
        assertEquals(false, NotificationCatalog.isAllowedByPreferences("face_known", baseCfg))
        assertEquals(false, NotificationCatalog.isAllowedByPreferences("face_unknown", baseCfg))
        assertTrue(NotificationCatalog.isAllowedByPreferences("suspicious_tamper", baseCfg))
        assertTrue(NotificationCatalog.isAllowedByPreferences("doorbell_ring", baseCfg))
        assertEquals(false, NotificationCatalog.isAllowedByPreferences("night_watch_start", baseCfg))
        assertEquals(false, NotificationCatalog.isAllowedByPreferences("scheduled_photo", baseCfg))
        assertEquals(false, NotificationCatalog.isAllowedByPreferences("doorbell_ring", baseCfg.copy(alertsEnabled = false)))
    }

    @Test
    fun nightWatchTransitionTrackerHandlesMidnightWrapAndDeduplicatesPerDay() {
        // Midnight wrap window: 22:00 -> 06:00
        assertEquals(false, NightWatchTransitionTracker.isInsideNightWindow(21 * 60 + 59, "22:00", "06:00"))
        assertTrue(NightWatchTransitionTracker.isInsideNightWindow(22 * 60, "22:00", "06:00"))
        assertTrue(NightWatchTransitionTracker.isInsideNightWindow(0, "22:00", "06:00"))
        assertTrue(NightWatchTransitionTracker.isInsideNightWindow(5 * 60 + 59, "22:00", "06:00"))
        assertEquals(false, NightWatchTransitionTracker.isInsideNightWindow(6 * 60, "22:00", "06:00"))

        // Same-day early morning window: 00:00 -> 05:30
        assertTrue(NightWatchTransitionTracker.isInsideNightWindow(0, "00:00", "05:30"))
        assertTrue(NightWatchTransitionTracker.isInsideNightWindow(5 * 60 + 29, "00:00", "05:30"))
        assertEquals(false, NightWatchTransitionTracker.isInsideNightWindow(5 * 60 + 30, "00:00", "05:30"))
        assertEquals(false, NightWatchTransitionTracker.isInsideNightWindow(23 * 60, "00:00", "05:30"))

        // Equal start/end returns false safely
        assertEquals(false, NightWatchTransitionTracker.isInsideNightWindow(12 * 60, "00:00", "00:00"))

        // Silent baseline on first boot (prevInWindow == null)
        assertEquals(
            null,
            NightWatchTransitionTracker.evaluateTransition(true, null, true, "2026-12-07", "", "")
        )
        // Entering window triggers START once per day
        assertEquals(
            NightWatchTransition.START,
            NightWatchTransitionTracker.evaluateTransition(true, false, true, "2026-12-07", "", "")
        )
        assertEquals(
            null,
            NightWatchTransitionTracker.evaluateTransition(true, false, true, "2026-12-07", "2026-12-07", "")
        )
        // Exiting window triggers END once per day
        assertEquals(
            NightWatchTransition.END,
            NightWatchTransitionTracker.evaluateTransition(true, true, false, "2026-12-07", "2026-12-07", "")
        )
        assertEquals(
            null,
            NightWatchTransitionTracker.evaluateTransition(true, true, false, "2026-12-07", "2026-12-07", "2026-12-07")
        )
        // Disabled night watch never fires
        assertEquals(
            null,
            NightWatchTransitionTracker.evaluateTransition(false, false, true, "2026-12-08", "", "")
        )
    }
}
