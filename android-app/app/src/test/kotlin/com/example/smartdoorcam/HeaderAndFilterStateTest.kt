package com.example.smartdoorcam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeaderAndFilterStateTest {

    @Test
    fun headerContextPolicyBuildsCleanContextualArabicSubtitles() {
        assertEquals(
            "جاري تحميل سجل الأحداث...",
            HeaderContextPolicy.buildEventsSubtitle(0, 0, 0, isLoading = true)
        )
        assertEquals(
            "54 حدث • 40 بوسائط • 4 تنبيه مهم",
            HeaderContextPolicy.buildEventsSubtitle(54, 40, 4, isLoading = false)
        )
        assertEquals(
            "12 حدث • 9 بوسائط",
            HeaderContextPolicy.buildEventsSubtitle(12, 9, 0, isLoading = false)
        )

        assertEquals(
            "جاري تحميل المكتبة...",
            HeaderContextPolicy.buildRecordingsSubtitle(0, 0, 0, 0L, isLoading = true)
        )
        assertEquals(
            "63 عنصر • 60 صورة • 3 فيديو • 9.4 MB",
            HeaderContextPolicy.buildRecordingsSubtitle(63, 60, 3, (9.4 * 1_048_576).toLong(), isLoading = false)
        )

        assertEquals(
            "5 وجه محفوظ • التعرف على العائلة والضيوف",
            HeaderContextPolicy.buildSecuritySubtitle("FACES", facesCount = 5, schedulesCount = 2, suspiciousActive = false, isLoading = false)
        )
        assertEquals(
            "2 جدول • تسجيل تلقائي حسب الأوقات",
            HeaderContextPolicy.buildSecuritySubtitle("SCHEDULES", facesCount = 5, schedulesCount = 2, suspiciousActive = false, isLoading = false)
        )
        assertEquals(
            "تنبيه سلوك مشبوه نشط الآن",
            HeaderContextPolicy.buildSecuritySubtitle("SUSPICIOUS", facesCount = 5, schedulesCount = 2, suspiciousActive = true, isLoading = false)
        )
        assertEquals(
            "جاري تحميل بيانات الحماية...",
            HeaderContextPolicy.buildSecuritySubtitle("FACES", facesCount = 0, schedulesCount = 0, suspiciousActive = false, isLoading = true)
        )
        assertEquals(
            "التعرف على أفراد العائلة والضيوف",
            HeaderContextPolicy.buildSecuritySubtitle("FACES", facesCount = 0, schedulesCount = 0, suspiciousActive = false, isLoading = false)
        )
        assertEquals(
            "تسجيل تلقائي حسب الأوقات والأيام",
            HeaderContextPolicy.buildSecuritySubtitle("SCHEDULES", facesCount = 0, schedulesCount = 0, suspiciousActive = false, isLoading = false)
        )
        assertEquals(
            "قواعد الرصد والتنبيه التلقائي",
            HeaderContextPolicy.buildSecuritySubtitle("SUSPICIOUS", facesCount = 0, schedulesCount = 0, suspiciousActive = false, isLoading = false)
        )

        assertEquals(
            "تحديث جديد متاح (v3.33.0) • v3.32.1",
            HeaderContextPolicy.buildSettingsSubtitle("3.32.1", hasAvailableUpdate = true, latestTag = "v3.33.0", isConnected = true, isDirectCloud = true)
        )
        assertEquals(
            "v3.32.1 • متصل بالكاميرا مباشرة",
            HeaderContextPolicy.buildSettingsSubtitle("3.32.1", hasAvailableUpdate = false, latestTag = null, isConnected = true, isDirectCloud = true)
        )
        assertEquals(
            "v3.32.1 • متصل بالخادم المحلي",
            HeaderContextPolicy.buildSettingsSubtitle("3.32.1", hasAvailableUpdate = false, latestTag = null, isConnected = true, isDirectCloud = false)
        )
        assertEquals(
            "v3.32.1 • الاتصال، الأمان، المظهر",
            HeaderContextPolicy.buildSettingsSubtitle("3.32.1", hasAvailableUpdate = false, latestTag = null, isConnected = false, isDirectCloud = true)
        )
    }

    @Test
    fun eventsAdvancedFilterCountAndActiveSecondaryChipsAreAccurate() {
        val nowSec = 1_796_730_000L

        // Default state: 0 advanced badge count, 0 secondary chips, hasAny = false
        assertEquals(
            0,
            LibraryFilterPolicy.countEventsAdvancedFilters(
                dateRange = DateRangeFilter.ALL,
                timeOfDay = TimeOfDayFilter.ALL,
                sortMode = EventsSort.NEWEST,
                groupByDay = true
            )
        )
        assertFalse(
            LibraryFilterPolicy.hasAnyEventsFilter(
                categoryFilter = "all",
                knownRoleFilter = "الكل",
                dateRange = DateRangeFilter.ALL,
                selectedDayKey = null,
                timeOfDay = TimeOfDayFilter.ALL,
                searchQuery = "   ",
                sortMode = EventsSort.NEWEST,
                groupByDay = true
            )
        )
        assertTrue(
            LibraryFilterPolicy.buildEventsActiveSecondaryChips(
                dateRange = DateRangeFilter.ALL,
                selectedDayKey = null,
                timeOfDay = TimeOfDayFilter.ALL,
                sortMode = EventsSort.NEWEST,
                groupByDay = true,
                nowEpochSec = nowSec
            ).isEmpty()
        )

        // Calendar SPECIFIC_DAY does not inflate tray badge (Calendar button owns it) but DOES emit removable chip + hasAny=true
        assertEquals(
            0,
            LibraryFilterPolicy.countEventsAdvancedFilters(
                dateRange = DateRangeFilter.SPECIFIC_DAY,
                timeOfDay = TimeOfDayFilter.ALL,
                sortMode = EventsSort.NEWEST,
                groupByDay = true
            )
        )
        val calChips = LibraryFilterPolicy.buildEventsActiveSecondaryChips(
            dateRange = DateRangeFilter.SPECIFIC_DAY,
            selectedDayKey = "2026-12-01",
            timeOfDay = TimeOfDayFilter.ALL,
            sortMode = EventsSort.NEWEST,
            groupByDay = true,
            nowEpochSec = nowSec
        )
        assertEquals(1, calChips.size)
        assertEquals(SecondaryFilterKind.SPECIFIC_DAY, calChips[0].kind)

        // All 4 tray options active -> badge = 4 and 4 removable secondary chips
        assertEquals(
            4,
            LibraryFilterPolicy.countEventsAdvancedFilters(
                dateRange = DateRangeFilter.LAST_7_DAYS,
                timeOfDay = TimeOfDayFilter.NIGHT,
                sortMode = EventsSort.PRIORITY,
                groupByDay = false
            )
        )
        val allChips = LibraryFilterPolicy.buildEventsActiveSecondaryChips(
            dateRange = DateRangeFilter.TODAY,
            selectedDayKey = null,
            timeOfDay = TimeOfDayFilter.DAY,
            sortMode = EventsSort.OLDEST,
            groupByDay = false,
            nowEpochSec = nowSec
        )
        assertEquals(
            listOf(
                SecondaryFilterKind.DATE_RANGE,
                SecondaryFilterKind.TIME_OF_DAY,
                SecondaryFilterKind.SORT,
                SecondaryFilterKind.FLAT_LIST
            ),
            allChips.map { it.kind }
        )
        assertTrue(
            LibraryFilterPolicy.hasAnyEventsFilter(
                categoryFilter = "face_known",
                knownRoleFilter = "عائلة",
                dateRange = DateRangeFilter.ALL,
                selectedDayKey = null,
                timeOfDay = TimeOfDayFilter.ALL,
                searchQuery = "",
                sortMode = EventsSort.NEWEST,
                groupByDay = true
            )
        )
    }

    @Test
    fun recordingsAdvancedFilterCountAndActiveSecondaryChipsAreAccurate() {
        val nowSec = 1_796_730_000L

        assertEquals(
            0,
            LibraryFilterPolicy.countRecordingsAdvancedFilters(
                dateRange = DateRangeFilter.ALL,
                timeOfDay = TimeOfDayFilter.ALL,
                sortMode = RecordingsSort.NEWEST,
                groupByDay = true
            )
        )
        assertEquals(
            3,
            LibraryFilterPolicy.countRecordingsAdvancedFilters(
                dateRange = DateRangeFilter.YESTERDAY,
                timeOfDay = TimeOfDayFilter.NIGHT,
                sortMode = RecordingsSort.LARGEST,
                groupByDay = true
            )
        )
        assertTrue(
            LibraryFilterPolicy.hasAnyRecordingsFilter(
                kindFilter = "all",
                dateRange = DateRangeFilter.ALL,
                selectedDayKey = null,
                timeOfDay = TimeOfDayFilter.ALL,
                searchQuery = "",
                sortMode = RecordingsSort.LARGEST,
                groupByDay = true
            )
        )
        val chips = LibraryFilterPolicy.buildRecordingsActiveSecondaryChips(
            dateRange = DateRangeFilter.YESTERDAY,
            selectedDayKey = null,
            timeOfDay = TimeOfDayFilter.NIGHT,
            sortMode = RecordingsSort.LARGEST,
            groupByDay = false,
            nowEpochSec = nowSec
        )
        assertEquals(4, chips.size)
        assertEquals("أمس", chips[0].label)
        assertEquals("الوقت: ليلاً", chips[1].label)
        assertEquals("الترتيب: الأكبر", chips[2].label)
        assertEquals("قائمة متصلة", chips[3].label)
    }
}
