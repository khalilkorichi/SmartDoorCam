package com.example.smartdoorcam

import java.util.Locale

enum class EventsSort(val label: String) {
    NEWEST("الأحدث"),
    OLDEST("الأقدم"),
    PRIORITY("الأهم")
}

data class DayEventSection(
    val dayKey: String,
    val arabicTitle: String,
    val items: List<DoorEventItem>
)

data class EventsPageWindow(
    val visibleItems: List<DoorEventItem>,
    val totalCount: Int,
    val remainingCount: Int,
    val nextBatchCount: Int,
    val hasMore: Boolean
)

enum class TimelineNodeTone {
    SUSPICIOUS,
    DOORBELL,
    DOORBELL_MISSED,
    UNKNOWN_OR_ALERT,
    KNOWN_OR_DOOR,
    DOOR_ACTION,
    MEDIA_CAPTURE,
    NIGHT_WATCH_START,
    NIGHT_WATCH_END,
    CAMERA_SYSTEM,
    INFO_ACCENT,
    NEUTRAL
}

data class EventTimelineEntry(
    val event: DoorEventItem,
    val dayKey: String,
    val dayHeaderArabic: String,
    val dayItemCount: Int,
    val timeShortArabic: String,
    val timeClockPart: String,
    val timePeriodPart: String,
    val isFirstInDay: Boolean,
    val isLastInDay: Boolean,
    val showDaySeparatorBefore: Boolean,
    val isFirstDaySection: Boolean,
    val nodeTone: TimelineNodeTone
)

/**
 * Pure JVM-testable engine for Events filtering, instant Arabic/date/time search,
 * day/night filtering, sorting, Arabic calendar day counts, day grouping, and lazy pagination.
 */
object EventsEngine {

    const val DEFAULT_PAGE_SIZE: Int = 12
    private val MATCH_PCT_REGEX = Regex("(?:تطابق\\s*)?(\\d{1,3})\\s*%")
    private val TIME_RANGE_REGEX = Regex("(\\d{2}:\\d{2})\\s*إلى\\s*(\\d{2}:\\d{2})")
    private val SECONDS_REGEX = Regex("(\\d+)\\s*ث")
    private val COUNT_REGEX = Regex("(\\d+)\\s*(?:مرات|مرة)")

    fun isMissedDoorbellEvent(kind: String, title: String): Boolean =
        kind == "doorbell_missed" || (kind == "doorbell_ring" && title.contains("فائتة"))

    fun isMissedDoorbellEvent(e: DoorEventItem): Boolean = isMissedDoorbellEvent(e.kind, e.title)

    /**
     * Authoritative suspicious-event predicate:
     * Doorbell presses (`doorbell_ring`, `doorbell_missed`) are NEVER classified as suspicious alerts,
     * even for legacy persisted records on disk that stored `severity == "critical"`.
     */
    fun isSuspiciousEvent(kind: String, severity: String): Boolean {
        if (kind == "doorbell_ring" || kind == "doorbell_missed") return false
        return kind.startsWith("suspicious") || severity == "critical"
    }

    fun isSuspiciousEvent(e: DoorEventItem): Boolean = isSuspiciousEvent(e.kind, e.severity)

    /**
     * Returns `true` ONLY for non-camera system/status/action alerts without a photo
     * (night watch start/end, camera reconnect/restart, manual video alerts, door open/close or answered doorbell
     * notices without photo). Doorway camera activity & missed doorbell rings ALWAYS use the full Event Card layout
     * (with photo thumbnail frame, title, 1-line summary, and relative time) so they stay visually consistent.
     */
    fun isCompactAlertCard(e: DoorEventItem, hasIdentityChip: Boolean = false): Boolean {
        if (hasIdentityChip) return false
        if (!e.snapshotUrl.isNullOrBlank()) return false
        if (isMissedDoorbellEvent(e)) return false
        val isCameraActivityEvent = e.kind == "motion" ||
            e.kind == "person_detected" ||
            e.kind == "vehicle" ||
            e.kind == "face_known" ||
            e.kind == "face_unknown" ||
            isSuspiciousEvent(e)
        return !isCameraActivityEvent
    }

    fun classifyTimelineNodeTone(e: DoorEventItem): TimelineNodeTone = when {
        isMissedDoorbellEvent(e) -> TimelineNodeTone.DOORBELL_MISSED
        e.kind == "doorbell_ring" -> TimelineNodeTone.DOORBELL
        isSuspiciousEvent(e) -> TimelineNodeTone.SUSPICIOUS
        e.kind == "face_unknown" || e.kind == "person_detected" || e.severity == "warning" -> TimelineNodeTone.UNKNOWN_OR_ALERT
        e.kind == "face_known" -> TimelineNodeTone.KNOWN_OR_DOOR
        e.kind == "door_open" || e.kind == "door_close" -> TimelineNodeTone.DOOR_ACTION
        e.kind == "scheduled_video" || e.kind == "scheduled_photo" -> TimelineNodeTone.MEDIA_CAPTURE
        e.kind == "night_watch_start" -> TimelineNodeTone.NIGHT_WATCH_START
        e.kind == "night_watch_end" -> TimelineNodeTone.NIGHT_WATCH_END
        e.kind == "device_restart" || e.kind == "session_flush" -> TimelineNodeTone.CAMERA_SYSTEM
        e.kind == "vehicle" -> TimelineNodeTone.INFO_ACCENT
        else -> TimelineNodeTone.NEUTRAL
    }

    fun splitTimeClockAndPeriod(time12Short: String): Pair<String, String> {
        val trimmed = time12Short.trim()
        if (trimmed.isEmpty()) return "" to ""
        val spaceIdx = trimmed.lastIndexOf(' ')
        return if (spaceIdx > 0 && spaceIdx < trimmed.lastIndex) {
            trimmed.substring(0, spaceIdx).trim() to trimmed.substring(spaceIdx + 1).trim()
        } else {
            trimmed to ""
        }
    }

    /**
     * Builds O(N) timeline metadata for visible events so the RTL vertical rail renders continuous lines
     * inside each day and breaks cleanly with a distinct day separator whenever the calendar day changes
     * (works both when grouped by day and in flat/priority lists).
     */
    fun buildTimelineEntries(
        visibleItems: List<DoorEventItem>,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
        fullDayCounts: Map<String, Int> = emptyMap()
    ): List<EventTimelineEntry> {
        if (visibleItems.isEmpty()) return emptyList()
        val n = visibleItems.size
        val dayKeys = Array(n) { i -> RecordingsEngine.dayKeyFor(0L, visibleItems[i].timestamp) }
        val runLengths = IntArray(n)
        var runStart = 0
        while (runStart < n) {
            var runEnd = runStart + 1
            while (runEnd < n && dayKeys[runEnd] == dayKeys[runStart]) runEnd++
            val len = runEnd - runStart
            for (k in runStart until runEnd) runLengths[k] = len
            runStart = runEnd
        }

        val headerCache = HashMap<String, String>()
        return List(n) { i ->
            val ev = visibleItems[i]
            val dKey = dayKeys[i]
            val isFirst = i == 0 || dKey != dayKeys[i - 1]
            val isLast = i == n - 1 || dKey != dayKeys[i + 1]
            val ep = TimeFormatters.resolveEpochSec(0L, ev.timestamp)
            val shortAr = TimeFormatters.format12HourShort(ev.timestamp, ep)
            val (clockPart, periodPart) = splitTimeClockAndPeriod(shortAr)
            val headerAr = headerCache.getOrPut(dKey) {
                RecordingsEngine.formatArabicDayHeader(dKey, nowEpochSec)
            }
            EventTimelineEntry(
                event = ev,
                dayKey = dKey,
                dayHeaderArabic = headerAr,
                dayItemCount = fullDayCounts[dKey] ?: runLengths[i],
                timeShortArabic = shortAr,
                timeClockPart = clockPart,
                timePeriodPart = periodPart,
                isFirstInDay = isFirst,
                isLastInDay = isLast,
                showDaySeparatorBefore = isFirst,
                isFirstDaySection = i == 0,
                nodeTone = classifyTimelineNodeTone(ev)
            )
        }
    }

    /** Extracts a 1..100 match confidence percentage (e.g. "تطابق 59%") strictly from a `face_known` event. */
    fun extractMatchConfidencePct(event: DoorEventItem): Int? {
        if (event.kind != "face_known") return null
        val m = MATCH_PCT_REGEX.find(event.details) ?: MATCH_PCT_REGEX.find(event.title) ?: return null
        return m.groupValues.getOrNull(1)?.toIntOrNull()?.takeIf { it in 1..100 }
    }

    /**
     * Returns a clean, concise, single-line Arabic card title free of technical jargon
     * and eliminating repetition when a dedicated Person Identity Chip is displayed below.
     */
    fun formatCleanEventTitle(event: DoorEventItem, hasIdentityChip: Boolean): String {
        if (hasIdentityChip) {
            return when {
                isMissedDoorbellEvent(event) -> "رنة جرس فائتة"
                event.kind == "doorbell_ring" -> "رنين جرس الباب"
                event.kind == "face_known" -> "تم التعرف على شخص معروف"
                event.kind == "door_open" -> "تم فتح الباب"
                event.kind == "door_close" -> "تم غلق الباب"
                else -> event.title
            }
        }
        return when {
            event.kind == "doorbell_missed" -> event.title.ifBlank { "رنة جرس فائتة" }
            event.kind == "doorbell_ring" && event.title.trim() == "رنين جرس الباب!" -> "رنين جرس الباب"
            event.kind == "session_flush" -> "تحديث اتصال الكاميرا"
            event.kind == "motion" && event.title.contains("لقطة فورية") -> "حركة أمام الباب"
            event.kind == "scheduled_video" && event.title.contains("يدوي") -> "تسجيل فيديو يدوي"
            event.kind == "scheduled_photo" && event.title.contains("يدوية") -> "لقطة يدوية"
            else -> event.title
        }
    }

    /**
     * Condenses BOTH newly created and legacy persisted event descriptions into a crisp,
     * single-line, jargon-free Arabic summary (zero KB/API/session jargon, zero filler).
     */
    fun formatCleanEventDetails(event: DoorEventItem, hasIdentityChip: Boolean): String {
        val raw = event.details.trim()
        return when (event.kind) {
            "session_flush" -> "تم تحديث الاتصال بالكاميرا"
            "device_restart" -> "تمت إعادة تشغيل الكاميرا"
            "scheduled_photo" -> when {
                event.title.contains("يدوية") || raw.contains("البث المباشر") -> "صورة من البث المباشر"
                else -> "صورة مجدولة محفوظة"
            }
            "scheduled_video" -> when {
                event.title.contains("يدوي") || raw.contains("KB", ignoreCase = true) -> "مقطع فيديو محفوظ"
                else -> "فيديو مجدول محفوظ"
            }
            "motion" -> when {
                VisitEventCoalescer.isSilentShadowMotion(event.kind, event.title) ||
                    raw.contains("بصمت") || raw.contains("ظل") -> "حركة خفيفة بدون إشعار"
                else -> "حركة قرب الباب"
            }
            "night_watch_start" -> {
                val range = TIME_RANGE_REGEX.find(raw)
                if (range != null) "الحماية الليلية (${range.groupValues[1]} – ${range.groupValues[2]})"
                else "بدء الحماية الليلية"
            }
            "night_watch_end" -> "العودة للوضع النهاري"
            "face_known" -> when {
                raw.contains("تصحيح") || raw.contains("مصحح") -> "تم تحديث هوية الشخص"
                hasIdentityChip -> "رصد أمام الباب"
                else -> "زائر معروف أمام الباب"
            }
            "face_unknown" -> "وجه غير مسجل أمام الباب"
            "person_detected" -> when {
                raw.contains("شخصين") && raw.contains("الليل") -> "شخصان في الرؤية الليلية"
                raw.contains("شخصين") -> "شخصان أمام الباب"
                raw.contains("الليل") -> "شخص في الرؤية الليلية"
                else -> "شخص يتحرك أمام الباب"
            }
            "vehicle" -> "مركبة قرب الباب"
            "door_open" -> "فتح الباب عن بُعد"
            "door_close" -> "غلق الباب عن بُعد"
            "doorbell_missed" -> when {
                raw.contains("عدم الاتصال") || raw.contains("أوفلاين") -> "فاتت أثناء عدم الاتصال"
                else -> "لم يتم الرد على الجرس"
            }
            "doorbell_ring" -> when {
                raw.contains("فتح الباب") -> "تم فتح الباب للزائر"
                event.title.contains("رفض") || raw.contains("رفض") -> "حُفظت لقطة الزائر"
                event.title.contains("فائتة") -> "لم يتم الرد على الجرس"
                else -> "ضغط على جرس الباب"
            }
            "suspicious_loitering" -> {
                val sec = SECONDS_REGEX.find(raw)?.groupValues?.getOrNull(1)
                if (sec != null) "وقوف طويل قرب الباب (${sec}ث)" else "وقوف طويل قرب الباب"
            }
            "suspicious_night" -> "حركة خلال المراقبة الليلية"
            "suspicious_repeated" -> {
                val cnt = COUNT_REGEX.find(raw)?.groupValues?.getOrNull(1)
                if (cnt != null) "تردد مجهول ($cnt مرات)" else "تردد مجهول أمام الباب"
            }
            "suspicious_tamper" -> "تغطية أو إظلام مفاجئ للعدسة"
            else -> raw
        }
    }

    fun matchesCategory(e: DoorEventItem, category: String): Boolean = when (category) {
        "missed" -> isMissedDoorbellEvent(e)
        "suspicious" -> isSuspiciousEvent(e)
        "face" -> e.kind.startsWith("face") || e.kind == "person_detected"
        "face_unknown" -> e.kind == "face_unknown" || e.kind == "person_detected"
        "face_known" -> e.kind == "face_known"
        "door" -> e.kind.startsWith("door") || e.kind == "doorbell_ring" || e.kind == "doorbell_missed"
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
        kind == "doorbell_missed" -> "رنة فائتة"
        kind == "doorbell_ring" -> "جرس الباب"
        isSuspiciousEvent(kind, severity) -> "تنبيه مشبوه"
        kind.startsWith("face_known") -> "وجه معروف"
        kind.startsWith("face") -> "زائر مجهول"
        kind == "door_open" -> "فتح الباب"
        kind == "door_close" -> "غلق الباب"
        kind == "scheduled_video" -> "فيديو مجدول"
        kind == "scheduled_photo" -> "صورة مجدولة"
        kind == "night_watch_start" || kind == "night_watch_end" -> "مراقبة ليلية"
        kind == "person_detected" -> "شخص أمام الباب"
        kind == "vehicle" -> "مركبة"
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
