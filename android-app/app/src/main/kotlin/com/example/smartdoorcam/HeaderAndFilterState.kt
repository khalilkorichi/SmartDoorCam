package com.example.smartdoorcam

import androidx.compose.runtime.Immutable

/**
 * Identifies a removable secondary filter chip surfaced inside the single Quick Filter Row
 * whenever a non-default advanced filter or calendar day is active.
 */
enum class SecondaryFilterKind {
    SORT,
    DATE_RANGE,
    SPECIFIC_DAY,
    TIME_OF_DAY,
    FLAT_LIST
}

@Immutable
data class ActiveSecondaryFilterChip(
    val kind: SecondaryFilterKind,
    val label: String
)

/**
 * Pure JVM-testable Arabic subtitle builders for the unified contextual [TopAppHeaderCard].
 * Keeps zero Android framework dependencies and zero emojis.
 */
object HeaderContextPolicy {

    fun buildEventsSubtitle(
        totalCount: Int,
        mediaCount: Int,
        suspiciousCount: Int,
        isLoading: Boolean,
        missedCount: Int = 0
    ): String {
        if (isLoading) return "جاري تحميل سجل الأحداث..."
        val safeTotal = totalCount.coerceAtLeast(0)
        val safeMedia = mediaCount.coerceAtLeast(0)
        val safeSus = suspiciousCount.coerceAtLeast(0)
        val safeMissed = missedCount.coerceAtLeast(0)
        return buildString {
            append("$safeTotal حدث • $safeMedia بوسائط")
            if (safeMissed > 0) {
                append(" • $safeMissed فائتة")
            }
            if (safeSus > 0) {
                append(" • $safeSus تنبيه مهم")
            }
        }
    }

    fun buildRecordingsSubtitle(
        totalCount: Int,
        photoCount: Int,
        videoCount: Int,
        totalBytes: Long,
        isLoading: Boolean
    ): String {
        if (isLoading) return "جاري تحميل المكتبة..."
        val safeTotal = totalCount.coerceAtLeast(0)
        val safePhotos = photoCount.coerceAtLeast(0)
        val safeVideos = videoCount.coerceAtLeast(0)
        val sizeText = RecordingsEngine.formatSize(totalBytes.coerceAtLeast(0L))
        return "$safeTotal عنصر • $safePhotos صورة • $safeVideos فيديو • $sizeText"
    }

    fun buildSecuritySubtitle(
        tabKey: String,
        facesCount: Int,
        schedulesCount: Int,
        suspiciousActive: Boolean,
        isLoading: Boolean
    ): String {
        if (isLoading) return "جاري تحميل بيانات الحماية..."
        val safeFaces = facesCount.coerceAtLeast(0)
        val safeSchedules = schedulesCount.coerceAtLeast(0)
        return when (tabKey) {
            "FACES" -> if (safeFaces > 0) {
                "$safeFaces وجه محفوظ • التعرف على العائلة والضيوف"
            } else {
                "التعرف على أفراد العائلة والضيوف"
            }
            "SCHEDULES" -> if (safeSchedules > 0) {
                "$safeSchedules جدول • تسجيل تلقائي حسب الأوقات"
            } else {
                "تسجيل تلقائي حسب الأوقات والأيام"
            }
            "SUSPICIOUS" -> if (suspiciousActive) {
                "تنبيه سلوك مشبوه نشط الآن"
            } else {
                "قواعد الرصد والتنبيه التلقائي"
            }
            else -> "$safeFaces وجه • $safeSchedules جدول"
        }
    }

    fun buildSettingsSubtitle(
        versionName: String,
        hasAvailableUpdate: Boolean,
        latestTag: String?,
        isConnected: Boolean,
        isDirectCloud: Boolean
    ): String {
        val cleanVer = versionName.trim().removePrefix("v").removePrefix("V").ifEmpty { "0.0.0" }
        if (hasAvailableUpdate && !latestTag.isNullOrBlank()) {
            val cleanTag = AppUpdateEngine.normalizeVersionLabel(latestTag)
            return "تحديث جديد متاح ($cleanTag) • v$cleanVer"
        }
        val connText = when {
            isConnected && isDirectCloud -> "متصل بالكاميرا مباشرة"
            isConnected -> "متصل بالخادم المحلي"
            else -> "الاتصال، الأمان، المظهر"
        }
        return "v$cleanVer • $connText"
    }
}

/**
 * Pure JVM-testable advanced filter counter and removable active-chip builder shared by
 * EventsPage and RecordingsPage.
 */
object LibraryFilterPolicy {

    /**
     * Counts non-default options owned by the expandable Advanced Filter & Sort tray on EventsPage.
     * Calendar `SPECIFIC_DAY` is tracked by the dedicated Calendar button badge/highlight rather
     * than double-counting inside the Advanced Filter tray badge.
     */
    fun countEventsAdvancedFilters(
        dateRange: DateRangeFilter,
        timeOfDay: TimeOfDayFilter,
        sortMode: EventsSort,
        groupByDay: Boolean
    ): Int {
        var count = 0
        if (dateRange == DateRangeFilter.TODAY ||
            dateRange == DateRangeFilter.YESTERDAY ||
            dateRange == DateRangeFilter.LAST_7_DAYS
        ) {
            count++
        }
        if (timeOfDay != TimeOfDayFilter.ALL) count++
        if (sortMode != EventsSort.NEWEST) count++
        if (!groupByDay) count++
        return count
    }

    /**
     * Counts non-default options owned by the expandable Advanced Filter & Sort tray on RecordingsPage.
     */
    fun countRecordingsAdvancedFilters(
        dateRange: DateRangeFilter,
        timeOfDay: TimeOfDayFilter,
        sortMode: RecordingsSort,
        groupByDay: Boolean
    ): Int {
        var count = 0
        if (dateRange == DateRangeFilter.TODAY ||
            dateRange == DateRangeFilter.YESTERDAY ||
            dateRange == DateRangeFilter.LAST_7_DAYS
        ) {
            count++
        }
        if (timeOfDay != TimeOfDayFilter.ALL) count++
        if (sortMode != RecordingsSort.NEWEST) count++
        if (!groupByDay) count++
        return count
    }

    fun hasAnyEventsFilter(
        categoryFilter: String,
        knownRoleFilter: String,
        dateRange: DateRangeFilter,
        selectedDayKey: String?,
        timeOfDay: TimeOfDayFilter,
        searchQuery: String,
        sortMode: EventsSort,
        groupByDay: Boolean
    ): Boolean =
        categoryFilter != "all" ||
            knownRoleFilter != "الكل" ||
            dateRange != DateRangeFilter.ALL ||
            !selectedDayKey.isNullOrBlank() ||
            timeOfDay != TimeOfDayFilter.ALL ||
            searchQuery.isNotBlank() ||
            sortMode != EventsSort.NEWEST ||
            !groupByDay

    fun hasAnyRecordingsFilter(
        kindFilter: String,
        dateRange: DateRangeFilter,
        selectedDayKey: String?,
        timeOfDay: TimeOfDayFilter,
        searchQuery: String,
        sortMode: RecordingsSort,
        groupByDay: Boolean
    ): Boolean =
        kindFilter != "all" ||
            dateRange != DateRangeFilter.ALL ||
            !selectedDayKey.isNullOrBlank() ||
            timeOfDay != TimeOfDayFilter.ALL ||
            searchQuery.isNotBlank() ||
            sortMode != RecordingsSort.NEWEST ||
            !groupByDay

    fun buildEventsActiveSecondaryChips(
        dateRange: DateRangeFilter,
        selectedDayKey: String?,
        timeOfDay: TimeOfDayFilter,
        sortMode: EventsSort,
        groupByDay: Boolean,
        nowEpochSec: Long
    ): List<ActiveSecondaryFilterChip> {
        val out = ArrayList<ActiveSecondaryFilterChip>(4)
        if (dateRange == DateRangeFilter.SPECIFIC_DAY && !selectedDayKey.isNullOrBlank()) {
            out.add(
                ActiveSecondaryFilterChip(
                    kind = SecondaryFilterKind.SPECIFIC_DAY,
                    label = RecordingsEngine.formatShortDayBadge(selectedDayKey, nowEpochSec)
                )
            )
        } else if (dateRange == DateRangeFilter.TODAY ||
            dateRange == DateRangeFilter.YESTERDAY ||
            dateRange == DateRangeFilter.LAST_7_DAYS
        ) {
            out.add(ActiveSecondaryFilterChip(SecondaryFilterKind.DATE_RANGE, dateRange.label))
        }
        if (timeOfDay != TimeOfDayFilter.ALL) {
            out.add(ActiveSecondaryFilterChip(SecondaryFilterKind.TIME_OF_DAY, "الوقت: ${timeOfDay.label}"))
        }
        if (sortMode != EventsSort.NEWEST) {
            out.add(ActiveSecondaryFilterChip(SecondaryFilterKind.SORT, "الترتيب: ${sortMode.label}"))
        }
        if (!groupByDay) {
            out.add(ActiveSecondaryFilterChip(SecondaryFilterKind.FLAT_LIST, "قائمة متصلة"))
        }
        return out
    }

    fun buildRecordingsActiveSecondaryChips(
        dateRange: DateRangeFilter,
        selectedDayKey: String?,
        timeOfDay: TimeOfDayFilter,
        sortMode: RecordingsSort,
        groupByDay: Boolean,
        nowEpochSec: Long
    ): List<ActiveSecondaryFilterChip> {
        val out = ArrayList<ActiveSecondaryFilterChip>(4)
        if (dateRange == DateRangeFilter.SPECIFIC_DAY && !selectedDayKey.isNullOrBlank()) {
            out.add(
                ActiveSecondaryFilterChip(
                    kind = SecondaryFilterKind.SPECIFIC_DAY,
                    label = RecordingsEngine.formatShortDayBadge(selectedDayKey, nowEpochSec)
                )
            )
        } else if (dateRange == DateRangeFilter.TODAY ||
            dateRange == DateRangeFilter.YESTERDAY ||
            dateRange == DateRangeFilter.LAST_7_DAYS
        ) {
            out.add(ActiveSecondaryFilterChip(SecondaryFilterKind.DATE_RANGE, dateRange.label))
        }
        if (timeOfDay != TimeOfDayFilter.ALL) {
            out.add(ActiveSecondaryFilterChip(SecondaryFilterKind.TIME_OF_DAY, "الوقت: ${timeOfDay.label}"))
        }
        if (sortMode != RecordingsSort.NEWEST) {
            out.add(ActiveSecondaryFilterChip(SecondaryFilterKind.SORT, "الترتيب: ${sortMode.label}"))
        }
        if (!groupByDay) {
            out.add(ActiveSecondaryFilterChip(SecondaryFilterKind.FLAT_LIST, "قائمة متصلة"))
        }
        return out
    }
}
