package com.example.smartdoorcam

import androidx.compose.runtime.Immutable
import java.util.Calendar
import java.util.Locale

enum class DateRangeFilter(val label: String) {
    ALL("كل الأيام"),
    TODAY("اليوم"),
    YESTERDAY("أمس"),
    LAST_7_DAYS("آخر 7 أيام"),
    SPECIFIC_DAY("يوم محدد")
}

enum class TimeOfDayFilter(val label: String) {
    ALL("كل الأوقات"),
    DAY("نهاراً"),
    NIGHT("ليلاً")
}

enum class RecordingsSort(val label: String) {
    NEWEST("الأحدث"),
    OLDEST("الأقدم"),
    LARGEST("الأكبر")
}

data class DayRecordingSection(
    val dayKey: String,
    val arabicTitle: String,
    val items: List<RecordingItem>
)

@Immutable
data class RecordingCardTitleSpec(
    val title: String,
    val isPersonLink: Boolean
)

@Immutable
data class RecordingCardMetaParts(
    val relativeTime: String,
    val sizeLabel: String
) {
    fun formatSummary(): String =
        if (relativeTime.isNotEmpty()) "$relativeTime • $sizeLabel" else sizeLabel
}

@Immutable
data class CalendarDayCell(
    val dayOfMonth: Int, // 0 = empty padding cell
    val dayKey: String,  // "yyyy-MM-dd" or ""
    val itemCount: Int,
    val isToday: Boolean
)

/**
 * Pure JVM-testable engine for Recordings filtering, search, sorting, Arabic calendar generation,
 * day grouping, size formatting, and safe custom title sanitization.
 */
object RecordingsEngine {

    private val tlCal: ThreadLocal<Calendar> = ThreadLocal.withInitial { Calendar.getInstance() }
    private val tlNowCal: ThreadLocal<Calendar> = ThreadLocal.withInitial { Calendar.getInstance() }

    private val arabicMonths = listOf(
        "يناير", "فبراير", "مارس", "أبريل", "مايو", "يونيو",
        "يوليو", "أغسطس", "سبتمبر", "أكتوبر", "نوفمبر", "ديسمبر"
    )

    private val arabicWeekdays = mapOf(
        Calendar.SATURDAY to "السبت",
        Calendar.SUNDAY to "الأحد",
        Calendar.MONDAY to "الإثنين",
        Calendar.TUESDAY to "الثلاثاء",
        Calendar.WEDNESDAY to "الأربعاء",
        Calendar.THURSDAY to "الخميس",
        Calendar.FRIDAY to "الجمعة"
    )

    val calendarWeekdayHeaders = listOf("سبت", "أحد", "إثن", "ثلا", "أرب", "خمي", "جمع")

    fun arabicMonthYearTitle(year: Int, month1To12: Int): String {
        val m = arabicMonths.getOrElse((month1To12 - 1).coerceIn(0, 11)) { "" }
        return "$m $year"
    }

    /** Formats a local epoch second or timestamp string into a stable "yyyy-MM-dd" day key. */
    fun dayKeyFor(modifiedUnix: Long, modifiedAt: String): String {
        val trimmed = modifiedAt.trim()
        val prefix = trimmed.split(" ").firstOrNull() ?: ""
        if (prefix.length == 10 && prefix[4] == '-' && prefix[7] == '-') {
            val y = prefix.substring(0, 4).toIntOrNull()
            val m = prefix.substring(5, 7).toIntOrNull()
            val d = prefix.substring(8, 10).toIntOrNull()
            if (y != null && m != null && d != null && m in 1..12 && d in 1..31) {
                return prefix
            }
        }
        val ep = TimeFormatters.resolveEpochSec(modifiedUnix, modifiedAt)
        if (ep <= 0L) return ""
        return dayKeyFromEpoch(ep)
    }

    fun dayKeyFromEpoch(epochSec: Long): String {
        if (epochSec <= 0L) return ""
        val cal = tlCal.get()!!
        cal.timeInMillis = epochSec * 1000L
        return formatYmd(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH))
    }

    fun offsetDayKey(nowEpochSec: Long, deltaDays: Int): String {
        val cal = tlCal.get()!!
        cal.timeInMillis = nowEpochSec * 1000L
        if (deltaDays != 0) cal.add(Calendar.DAY_OF_YEAR, deltaDays)
        return formatYmd(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH))
    }

    fun formatYmd(year: Int, month1To12: Int, day: Int): String =
        "${year.toString().padStart(4, '0')}-${month1To12.toString().padStart(2, '0')}-${day.toString().padStart(2, '0')}"

    fun hourOfDayFor(modifiedUnix: Long, modifiedAt: String): Int {
        val timePart = modifiedAt.trim().split(" ").lastOrNull() ?: ""
        val h = timePart.split(":").firstOrNull()?.toIntOrNull()
        if (h != null && h in 0..23) return h
        val ep = TimeFormatters.resolveEpochSec(modifiedUnix, modifiedAt)
        if (ep <= 0L) return 12
        val cal = tlCal.get()!!
        cal.timeInMillis = ep * 1000L
        return cal.get(Calendar.HOUR_OF_DAY)
    }

    fun formatArabicDayHeader(dayKey: String, nowEpochSec: Long = System.currentTimeMillis() / 1000L): String {
        if (dayKey.length != 10) return dayKey.ifBlank { "غير مؤرخ" }
        val y = dayKey.substring(0, 4).toIntOrNull() ?: return dayKey
        val m = dayKey.substring(5, 7).toIntOrNull() ?: return dayKey
        val d = dayKey.substring(8, 10).toIntOrNull() ?: return dayKey
        val todayKey = offsetDayKey(nowEpochSec, 0)
        val yesterdayKey = offsetDayKey(nowEpochSec, -1)

        val cal = tlCal.get()!!
        cal.clear()
        cal.set(y, (m - 1).coerceIn(0, 11), d.coerceIn(1, 31))
        val weekday = arabicWeekdays[cal.get(Calendar.DAY_OF_WEEK)] ?: ""
        val monthName = arabicMonths.getOrElse((m - 1).coerceIn(0, 11)) { "" }
        val nowCal = tlNowCal.get()!!
        nowCal.timeInMillis = nowEpochSec * 1000L
        val dateText = if (nowCal.get(Calendar.YEAR) == y) "$weekday $d $monthName" else "$weekday $d $monthName $y"

        return when (dayKey) {
            todayKey -> "اليوم • $dateText"
            yesterdayKey -> "أمس • $dateText"
            else -> dateText
        }
    }

    fun formatShortDayBadge(dayKey: String, nowEpochSec: Long = System.currentTimeMillis() / 1000L): String {
        if (dayKey.length != 10) return dayKey
        if (dayKey == offsetDayKey(nowEpochSec, 0)) return "اليوم"
        if (dayKey == offsetDayKey(nowEpochSec, -1)) return "أمس"
        val m = dayKey.substring(5, 7).toIntOrNull() ?: return dayKey
        val d = dayKey.substring(8, 10).toIntOrNull() ?: return dayKey
        val monthName = arabicMonths.getOrElse((m - 1).coerceIn(0, 11)) { "" }
        return "$d $monthName"
    }

    fun formatSize(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe >= 1_073_741_824L -> String.format(Locale.US, "%.2f GB", safe / 1_073_741_824.0)
            safe >= 1_048_576L -> String.format(Locale.US, "%.1f MB", safe / 1_048_576.0)
            safe >= 1024L -> "${safe / 1024L} KB"
            else -> "$safe B"
        }
    }

    private val WHITESPACE_REGEX = Regex("\\s+")

    /** Sanitizes user-entered capture title (strips control chars/emojis, trims, caps to 80 chars). */
    fun sanitizeCustomTitle(raw: String): String {
        val noEmoji = stripEmojis(raw)
        val cleaned = buildString(noEmoji.length) {
            for (ch in noEmoji) {
                if (ch == '\n' || ch == '\r' || ch == '\t') append(' ')
                else if (ch.code >= 32) append(ch)
            }
        }.replace(WHITESPACE_REGEX, " ").trim()
        return if (cleaned.length > 80) cleaned.substring(0, 80).trim() else cleaned
    }

    fun defaultArabicLabel(filename: String, kind: String): String {
        val f = filename.lowercase(Locale.US)
        return when {
            f.startsWith("suspicious") -> "سلوك مشبوه"
            f.startsWith("door_open") -> "فتح الباب"
            f.startsWith("door_close") -> "غلق الباب"
            f.startsWith("known") || f.startsWith("face") -> "وجه معروف"
            f.startsWith("unknown") -> "شخص مجهول"
            f.startsWith("sched") -> if (kind == "video") "فيديو مجدول" else "صورة مجدولة"
            f.startsWith("manual") -> "لقطة سريعة"
            f.startsWith("rec") -> "تسجيل يدوي"
            else -> if (kind == "video") "مقطع فيديو" else "لقطة صورة"
        }
    }

    /**
     * Resolves the single-line card title for a recording:
     * - Replaces generic face labels ("وجه معروف" / corrected "شخص مجهول") with the actual person name
     *   and marks `isPersonLink = true` so tapping the name opens PersonProfileScreen directly.
     * - Preserves user custom titles and non-face capture titles ("فتح الباب"، "لقطة صورة"، إلخ).
     */
    fun resolveCardTitle(item: RecordingItem, linkedPersonName: String? = null): RecordingCardTitleSpec {
        val effectivePerson = linkedPersonName?.trim()?.takeIf { it.isNotEmpty() }
            ?: item.personName?.trim()?.takeIf { it.isNotEmpty() }
        val custom = item.customTitle?.trim()?.takeIf { it.isNotEmpty() }
        if (custom != null) {
            return if (custom == "وجه معروف" && effectivePerson != null) {
                RecordingCardTitleSpec(title = effectivePerson, isPersonLink = true)
            } else {
                RecordingCardTitleSpec(title = custom, isPersonLink = false)
            }
        }
        val baseLabel = defaultArabicLabel(item.filename, item.kind)
        return if ((baseLabel == "وجه معروف" || baseLabel == "شخص مجهول") && effectivePerson != null) {
            RecordingCardTitleSpec(title = effectivePerson, isPersonLink = true)
        } else {
            RecordingCardTitleSpec(title = baseLabel, isPersonLink = false)
        }
    }

    fun displayTitleFor(item: RecordingItem, linkedPersonName: String? = null): String =
        resolveCardTitle(item, linkedPersonName).title

    /** Resolves the clean single-line bottom metadata ("منذ ساعة" + "34 KB") without repeating "صورة". */
    fun resolveCardMetaParts(relativeTimeAr: String, sizeBytes: Long): RecordingCardMetaParts =
        RecordingCardMetaParts(
            relativeTime = relativeTimeAr.trim(),
            sizeLabel = formatSize(sizeBytes)
        )

    /** Builds a 7-column Saturday-first Arabic calendar month grid with active capture counts per day. */
    fun buildCalendarMonth(
        year: Int,
        month1To12: Int,
        dayCounts: Map<String, Int>,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L
    ): List<CalendarDayCell> {
        val cal = tlCal.get()!!
        cal.clear()
        cal.set(year, (month1To12 - 1).coerceIn(0, 11), 1)
        val daysInMonth = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
        // Saturday = 0, Sunday = 1, ..., Friday = 6
        val firstDow = when (cal.get(Calendar.DAY_OF_WEEK)) {
            Calendar.SATURDAY -> 0
            Calendar.SUNDAY -> 1
            Calendar.MONDAY -> 2
            Calendar.TUESDAY -> 3
            Calendar.WEDNESDAY -> 4
            Calendar.THURSDAY -> 5
            else -> 6
        }
        val todayKey = offsetDayKey(nowEpochSec, 0)
        val cells = ArrayList<CalendarDayCell>(firstDow + daysInMonth)
        repeat(firstDow) {
            cells.add(CalendarDayCell(dayOfMonth = 0, dayKey = "", itemCount = 0, isToday = false))
        }
        for (day in 1..daysInMonth) {
            val key = formatYmd(year, month1To12, day)
            cells.add(
                CalendarDayCell(
                    dayOfMonth = day,
                    dayKey = key,
                    itemCount = dayCounts[key] ?: 0,
                    isToday = key == todayKey
                )
            )
        }
        while (cells.size % 7 != 0) {
            cells.add(CalendarDayCell(dayOfMonth = 0, dayKey = "", itemCount = 0, isToday = false))
        }
        return cells
    }

    /** Counts how many recordings exist on each "yyyy-MM-dd" day key. */
    fun countByDay(items: List<RecordingItem>): Map<String, Int> {
        val map = LinkedHashMap<String, Int>()
        for (it in items) {
            val key = dayKeyFor(it.modifiedUnix, it.modifiedAt)
            if (key.isNotEmpty()) map[key] = (map[key] ?: 0) + 1
        }
        return map
    }

    /** Applies type, date range, time-of-day, search query, and sorting cleanly. */
    fun filterAndSort(
        items: List<RecordingItem>,
        kindFilter: String = "all",
        dateRange: DateRangeFilter = DateRangeFilter.ALL,
        selectedDayKey: String? = null,
        timeOfDay: TimeOfDayFilter = TimeOfDayFilter.ALL,
        query: String = "",
        sort: RecordingsSort = RecordingsSort.NEWEST,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L
    ): List<RecordingItem> {
        val q = query.trim().lowercase(Locale.ROOT)
        val todayKey = offsetDayKey(nowEpochSec, 0)
        val yesterdayKey = offsetDayKey(nowEpochSec, -1)
        val weekStartKey = offsetDayKey(nowEpochSec, -6)

        val filtered = items.filter { rec ->
            if (kindFilter != "all" && rec.kind != kindFilter) return@filter false

            val dKey = dayKeyFor(rec.modifiedUnix, rec.modifiedAt)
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
                val hr = hourOfDayFor(rec.modifiedUnix, rec.modifiedAt)
                val isDaytime = hr in 6..17
                if (timeOfDay == TimeOfDayFilter.DAY && !isDaytime) return@filter false
                if (timeOfDay == TimeOfDayFilter.NIGHT && isDaytime) return@filter false
            }

            if (q.isNotEmpty()) {
                val ep = TimeFormatters.resolveEpochSec(rec.modifiedUnix, rec.modifiedAt)
                val title = displayTitleFor(rec).lowercase(Locale.ROOT)
                val person = rec.personName?.lowercase(Locale.ROOT).orEmpty()
                val kindAr = if (rec.kind == "video") "فيديو mp4 video" else "صورة صور jpeg jpg photo"
                val time12 = TimeFormatters.format12HourShort(rec.modifiedAt, ep).lowercase(Locale.ROOT)
                val matched = title.contains(q) ||
                    (person.isNotEmpty() && person.contains(q)) ||
                    rec.filename.lowercase(Locale.US).contains(q) ||
                    dKey.contains(q) ||
                    time12.contains(q) ||
                    kindAr.contains(q)
                if (!matched) return@filter false
            }

            true
        }

        return when (sort) {
            RecordingsSort.NEWEST -> filtered.sortedByDescending { TimeFormatters.resolveEpochSec(it.modifiedUnix, it.modifiedAt) }
            RecordingsSort.OLDEST -> filtered.sortedBy { TimeFormatters.resolveEpochSec(it.modifiedUnix, it.modifiedAt) }
            RecordingsSort.LARGEST -> filtered.sortedByDescending { it.sizeBytes }
        }
    }

    /** Groups a sorted recording list into ordered Day sections (preserving sort order). */
    fun groupByDay(
        sortedItems: List<RecordingItem>,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L
    ): List<DayRecordingSection> {
        val grouped = LinkedHashMap<String, MutableList<RecordingItem>>()
        for (it in sortedItems) {
            val key = dayKeyFor(it.modifiedUnix, it.modifiedAt)
            grouped.getOrPut(key) { mutableListOf() }.add(it)
        }
        return grouped.entries.map { (k, list) ->
            DayRecordingSection(
                dayKey = k,
                arabicTitle = formatArabicDayHeader(k, nowEpochSec),
                items = list
            )
        }
    }
}
