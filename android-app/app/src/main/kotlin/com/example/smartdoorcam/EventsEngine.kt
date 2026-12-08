package com.example.smartdoorcam

import androidx.compose.runtime.Immutable
import java.util.Locale

enum class EventsSort(val label: String) {
    NEWEST("الأحدث"),
    OLDEST("الأقدم"),
    PRIORITY("الأهم")
}

@Immutable
data class DayEventSection(
    val dayKey: String,
    val arabicTitle: String,
    val items: List<DoorEventItem>
)

@Immutable
data class EventsPageWindow(
    val visibleItems: List<DoorEventItem>,
    val totalCount: Int,
    val remainingCount: Int,
    val nextBatchCount: Int,
    val hasMore: Boolean
)

/**
 * Pure JVM-testable engine for Events filtering, instant Arabic/date/time search,
 * day/night filtering, sorting, Arabic calendar day counts, day grouping, and lazy pagination.
 */
object EventsEngine {

    const val DEFAULT_PAGE_SIZE: Int = 12

    fun matchesCategory(e: DoorEventItem, category: String): Boolean = when (category) {
        "suspicious" -> e.kind.startsWith("suspicious") || e.severity == "critical"
        "face" -> e.kind.startsWith("face")
        "face_unknown" -> e.kind == "face_unknown"
        "face_known" -> e.kind == "face_known"
        "door" -> e.kind.startsWith("door") || e.kind == "doorbell_ring"
        "media" -> hasMedia(e)
        else -> true
    }

    fun hasMedia(e: DoorEventItem): Boolean =
        !e.videoUrl.isNullOrBlank() || !e.snapshotUrl.isNullOrBlank()

    fun hasVideo(e: DoorEventItem): Boolean = !e.videoUrl.isNullOrBlank()

    /**
     * Resolves primary preview target (url + kind) and optional fallback URL for thumbnail loading.
     * Prefer video playback when a video exists, while keeping snapshot/video thumbnail cross-fallback.
     */
    fun primaryMediaUrl(e: DoorEventItem): String? =
        e.videoUrl?.takeIf { it.isNotBlank() } ?: e.snapshotUrl?.takeIf { it.isNotBlank() }

    fun primaryMediaKind(e: DoorEventItem): String =
        if (!e.videoUrl.isNullOrBlank()) "video" else "photo"

    fun severityRank(severity: String): Int = when (severity) {
        "critical" -> 3
        "warning" -> 2
        else -> 1
    }

    fun categoryArabicLabel(kind: String, severity: String): String = when {
        kind.startsWith("suspicious") || severity == "critical" -> "تنبيه مشبوه"
        kind == "doorbell_ring" -> "جرس الباب"
        kind.startsWith("face_known") -> "وجه معروف"
        kind.startsWith("face") -> "زائر مجهول"
        kind == "door_open" -> "فتح الباب"
        kind == "door_close" -> "غلق الباب"
        kind == "scheduled_video" -> "فيديو مجدول"
        kind == "scheduled_photo" -> "صورة مجدولة"
        kind == "night_watch_start" || kind == "night_watch_end" -> "مراقبة ليلية"
        kind == "motion" -> "حركة"
        kind == "device_restart" || kind == "session_flush" -> "الكاميرا"
        else -> "حدث"
    }

    fun countByDay(items: List<DoorEventItem>): Map<String, Int> {
        val map = LinkedHashMap<String, Int>()
        for (it in items) {
            val key = RecordingsEngine.dayKeyFor(0L, it.timestamp)
            if (key.isNotEmpty()) map[key] = (map[key] ?: 0) + 1
        }
        return map
    }

    fun filterAndSort(
        items: List<DoorEventItem>,
        categoryFilter: String = "all",
        dateRange: DateRangeFilter = DateRangeFilter.ALL,
        selectedDayKey: String? = null,
        timeOfDay: TimeOfDayFilter = TimeOfDayFilter.ALL,
        query: String = "",
        sort: EventsSort = EventsSort.NEWEST,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L
    ): List<DoorEventItem> {
        val q = query.trim().lowercase(Locale.ROOT)
        val todayKey = RecordingsEngine.offsetDayKey(nowEpochSec, 0)
        val yesterdayKey = RecordingsEngine.offsetDayKey(nowEpochSec, -1)
        val weekStartKey = RecordingsEngine.offsetDayKey(nowEpochSec, -6)

        val filtered = items.filter { ev ->
            if (!matchesCategory(ev, categoryFilter)) return@filter false

            val dKey = RecordingsEngine.dayKeyFor(0L, ev.timestamp)
            when (dateRange) {
                DateRangeFilter.ALL -> {}
                DateRangeFilter.TODAY -> if (dKey != todayKey) return@filter false
                DateRangeFilter.YESTERDAY -> if (dKey != yesterdayKey) return@filter false
                DateRangeFilter.LAST_7_DAYS -> if (dKey.isEmpty() || dKey < weekStartKey) return@filter false
                DateRangeFilter.SPECIFIC_DAY -> {
                    val target = selectedDayKey?.trim().orEmpty()
                    if (target.isNotEmpty() && dKey != target) return@filter false
                }
            }

            if (timeOfDay != TimeOfDayFilter.ALL) {
                val hr = RecordingsEngine.hourOfDayFor(0L, ev.timestamp)
                val isDaytime = hr in 6..17
                if (timeOfDay == TimeOfDayFilter.DAY && !isDaytime) return@filter false
                if (timeOfDay == TimeOfDayFilter.NIGHT && isDaytime) return@filter false
            }

            if (q.isNotEmpty()) {
                val ep = TimeFormatters.resolveEpochSec(0L, ev.timestamp)
                val time12 = TimeFormatters.format12HourShort(ev.timestamp, ep).lowercase(Locale.ROOT)
                val catAr = categoryArabicLabel(ev.kind, ev.severity).lowercase(Locale.ROOT)
                val mediaAr = when {
                    !ev.videoUrl.isNullOrBlank() -> "فيديو مقطع"
                    !ev.snapshotUrl.isNullOrBlank() -> "صورة لقطة"
                    else -> ""
                }
                val matched = ev.title.lowercase(Locale.ROOT).contains(q) ||
                    ev.details.lowercase(Locale.ROOT).contains(q) ||
                    catAr.contains(q) ||
                    mediaAr.contains(q) ||
                    dKey.contains(q) ||
                    time12.contains(q)
                if (!matched) return@filter false
            }

            true
        }

        return when (sort) {
            EventsSort.NEWEST -> filtered.sortedByDescending { TimeFormatters.resolveEpochSec(0L, it.timestamp) }
            EventsSort.OLDEST -> filtered.sortedBy { TimeFormatters.resolveEpochSec(0L, it.timestamp) }
            EventsSort.PRIORITY -> filtered.sortedWith(
                compareByDescending<DoorEventItem> { severityRank(it.severity) }
                    .thenByDescending { TimeFormatters.resolveEpochSec(0L, it.timestamp) }
            )
        }
    }

    fun groupByDay(
        sortedItems: List<DoorEventItem>,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L
    ): List<DayEventSection> {
        val grouped = LinkedHashMap<String, MutableList<DoorEventItem>>()
        for (it in sortedItems) {
            val key = RecordingsEngine.dayKeyFor(0L, it.timestamp)
            grouped.getOrPut(key) { mutableListOf() }.add(it)
        }
        return grouped.entries.map { (key, list) ->
            DayEventSection(
                dayKey = key,
                arabicTitle = RecordingsEngine.formatArabicDayHeader(key, nowEpochSec),
                items = list
            )
        }
    }

    fun paginate(
        sortedItems: List<DoorEventItem>,
        visibleLimit: Int,
        pageSize: Int = DEFAULT_PAGE_SIZE
    ): EventsPageWindow {
        val safePage = pageSize.coerceAtLeast(1)
        val clampedLimit = visibleLimit.coerceAtLeast(safePage).coerceAtMost(sortedItems.size)
        val visible = sortedItems.take(clampedLimit)
        val remaining = (sortedItems.size - visible.size).coerceAtLeast(0)
        return EventsPageWindow(
            visibleItems = visible,
            totalCount = sortedItems.size,
            remainingCount = remaining,
            nextBatchCount = remaining.coerceAtMost(safePage),
            hasMore = remaining > 0
        )
    }
}
