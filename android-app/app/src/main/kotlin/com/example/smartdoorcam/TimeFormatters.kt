package com.example.smartdoorcam

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min

/**
 * Pure time formatting & interactive zoom math helpers (100% JVM unit-testable).
 * - Zero-allocation integer parser + ThreadLocal Calendar (eliminates SimpleDateFormat GC spikes on main thread!)
 * - 12-hour Arabic clock formatting (ص / م)
 * - Natural Arabic relative time labels (منذ لحظات، منذ دقيقة، منذ دقيقتين، منذ ساعة، منذ ساعتين، منذ يوم...)
 * - Pinch-to-zoom, 1-finger pan clamping, and double-tap focal-point zoom math shared by Photo & Video viewers
 */
object TimeFormatters {

    private val localCal: ThreadLocal<Calendar> = ThreadLocal.withInitial { Calendar.getInstance() }
    private val parsedEpochCache = ConcurrentHashMap<String, Long>(256)

    private fun parseDigits(s: String, start: Int, len: Int): Int {
        if (start + len > s.length) return -1
        var v = 0
        for (i in start until start + len) {
            val d = s[i] - '0'
            if (d !in 0..9) return -1
            v = v * 10 + d
        }
        return v
    }

    fun resolveEpochSec(modifiedUnix: Long, modifiedAt: String): Long {
        if (modifiedUnix > 10_000_000_000L) return modifiedUnix / 1000L
        if (modifiedUnix > 1_000_000_000L) return modifiedUnix
        val trimmed = modifiedAt.trim()
        if (trimmed.isEmpty()) return 0L
        parsedEpochCache[trimmed]?.let { return it }

        // Fast 0-allocation path for standard "yyyy-MM-dd HH:mm:ss" timestamps
        var resolved = 0L
        if (trimmed.length >= 19 && trimmed[4] == '-' && trimmed[7] == '-' &&
            (trimmed[10] == ' ' || trimmed[10] == 'T') && trimmed[13] == ':' && trimmed[16] == ':'
        ) {
            val yr = parseDigits(trimmed, 0, 4)
            val mo = parseDigits(trimmed, 5, 2)
            val dy = parseDigits(trimmed, 8, 2)
            val hr = parseDigits(trimmed, 11, 2)
            val mn = parseDigits(trimmed, 14, 2)
            val sc = parseDigits(trimmed, 17, 2)
            if (yr in 1970..2200 && mo in 1..12 && dy in 1..31 && hr in 0..23 && mn in 0..59 && sc in 0..59) {
                val cal = localCal.get()!!
                cal.clear()
                cal.set(yr, mo - 1, dy, hr, mn, sc)
                resolved = cal.timeInMillis / 1000L
            }
        }
        if (resolved == 0L) {
            resolved = try {
                val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply { isLenient = false }
                (fmt.parse(trimmed)?.time ?: 0L) / 1000L
            } catch (_: Exception) {
                0L
            }
        }
        if (parsedEpochCache.size > 1500) parsedEpochCache.clear()
        parsedEpochCache[trimmed] = resolved
        return resolved
    }

    fun formatArabicRelativeTime(epochSec: Long, nowEpochSec: Long = System.currentTimeMillis() / 1000L): String {
        if (epochSec <= 0L) return "الآن"
        val diff = (nowEpochSec - epochSec).coerceAtLeast(0L)
        if (diff < 45L) return "منذ لحظات"
        if (diff < 90L) return "منذ دقيقة"

        val minutes = diff / 60L
        if (minutes < 60L) {
            return when (minutes) {
                1L -> "منذ دقيقة"
                2L -> "منذ دقيقتين"
                in 3L..10L -> "منذ $minutes دقائق"
                else -> "منذ $minutes دقيقة"
            }
        }

        val hours = diff / 3600L
        if (hours < 24L) {
            return when (hours) {
                1L -> "منذ ساعة"
                2L -> "منذ ساعتين"
                in 3L..10L -> "منذ $hours ساعات"
                else -> "منذ $hours ساعة"
            }
        }

        val days = diff / 86_400L
        if (days < 30L) {
            return when (days) {
                1L -> "منذ يوم"
                2L -> "منذ يومين"
                in 3L..10L -> "منذ $days أيام"
                else -> "منذ $days يوماً"
            }
        }

        val months = days / 30L
        if (days < 365L) {
            return when (months) {
                1L -> "منذ شهر"
                2L -> "منذ شهرين"
                in 3L..10L -> "منذ $months أشهر"
                else -> "منذ $months شهراً"
            }
        }

        val years = days / 365L
        return when (years) {
            1L -> "منذ سنة"
            2L -> "منذ سنتين"
            in 3L..10L -> "منذ $years سنوات"
            else -> "منذ $years سنة"
        }
    }

    private fun extractHourMinSec(modifiedAt: String, epochSec: Long): Triple<Int, Int, Int>? {
        val timePart = modifiedAt.trim().split(" ").lastOrNull() ?: ""
        val segs = timePart.split(":")
        if (segs.size >= 2) {
            val h = segs[0].toIntOrNull()
            val m = segs[1].toIntOrNull()
            val s = segs.getOrNull(2)?.toIntOrNull() ?: 0
            if (h != null && m != null && h in 0..23 && m in 0..59) {
                return Triple(h, m, s.coerceIn(0, 59))
            }
        }
        val resolved = resolveEpochSec(epochSec, "")
        if (resolved > 0L) {
            val cal = localCal.get()!!
            cal.timeInMillis = resolved * 1000L
            return Triple(
                cal.get(Calendar.HOUR_OF_DAY),
                cal.get(Calendar.MINUTE),
                cal.get(Calendar.SECOND)
            )
        }
        return null
    }

    /** Formats time into clean 12-hour Arabic label like "8:13 م" or "12:05 ص". */
    fun format12HourShort(modifiedAt: String, epochSec: Long = 0L): String {
        val (h24, min, _) = extractHourMinSec(modifiedAt, epochSec)
            ?: return modifiedAt.split(" ").lastOrNull() ?: modifiedAt
        val period = if (h24 < 12) "ص" else "م"
        val h12 = when (val mod = h24 % 12) {
            0 -> 12
            else -> mod
        }
        return "$h12:${min.toString().padStart(2, '0')} $period"
    }

    /** Formats full date + 12-hour time like "2026-12-06 • 8:13:39 م". */
    fun format12HourFull(modifiedAt: String, epochSec: Long = 0L): String {
        val hms = extractHourMinSec(modifiedAt, epochSec) ?: return modifiedAt
        val (h24, min, sec) = hms
        val period = if (h24 < 12) "ص" else "م"
        val h12 = when (val mod = h24 % 12) {
            0 -> 12
            else -> mod
        }
        val datePart = modifiedAt.trim().split(" ").firstOrNull()?.takeIf { it.contains("-") } ?: ""
        val tStr = "$h12:${min.toString().padStart(2, '0')}:${sec.toString().padStart(2, '0')} $period"
        return if (datePart.isNotEmpty()) "$datePart • $tStr" else tStr
    }

    fun formatMediaDuration(seconds: Float): String {
        val total = seconds.toInt().coerceAtLeast(0)
        val mm = (total / 60).toString().padStart(2, '0')
        val ss = (total % 60).toString().padStart(2, '0')
        return "$mm:$ss"
    }

    /** Validates strict 24-hour HH:MM string (00:00..23:59). */
    fun isValidHhMm(hhmm: String): Boolean {
        val parts = hhmm.trim().split(":")
        if (parts.size != 2) return false
        val h = parts[0].toIntOrNull() ?: return false
        val m = parts[1].toIntOrNull() ?: return false
        return h in 0..23 && m in 0..59 && parts[0].length in 1..2 && parts[1].length == 2
    }

    /** Formats a 24-hour "HH:MM" schedule time into 12-hour Arabic ("22:00" -> "10:00 م"). */
    fun format12HourHm(hhmm: String): String {
        val parts = hhmm.trim().split(":")
        if (parts.size < 2) return hhmm
        val h24 = parts[0].toIntOrNull() ?: return hhmm
        val min = parts[1].toIntOrNull() ?: return hhmm
        if (h24 !in 0..23 || min !in 0..59) return hhmm
        val period = if (h24 < 12) "ص" else "م"
        val h12 = if (h24 % 12 == 0) 12 else h24 % 12
        return "$h12:${min.toString().padStart(2, '0')} $period"
    }

    /** Summarizes schedule days [0=Mon .. 6=Sun] in Arabic. */
    fun formatDaysArabic(days: List<Int>): String {
        val labels = listOf("الإثنين", "الثلاثاء", "الأربعاء", "الخميس", "الجمعة", "السبت", "الأحد")
        val clean = days.filter { it in 0..6 }.distinct().sorted()
        if (clean.isEmpty() || clean.size == 7) return "كل الأيام"
        return clean.joinToString("، ") { labels[it] }
    }
}

object MediaZoomMath {

    fun clampPan(
        px: Float,
        py: Float,
        scale: Float,
        boxW: Float,
        boxH: Float,
        contentAspect: Float = 16f / 9f
    ): Pair<Float, Float> {
        if (scale <= 1.005f || boxW <= 1f || boxH <= 1f) return 0f to 0f
        val safeAspect = contentAspect.coerceIn(0.25f, 4f)
        val renderedW = min(boxW, boxH * safeAspect)
        val renderedH = renderedW / safeAspect
        val maxX = ((renderedW * scale - boxW).coerceAtLeast(0f)) / 2f
        val maxY = ((renderedH * scale - boxH).coerceAtLeast(0f)) / 2f
        return px.coerceIn(-maxX, maxX) to py.coerceIn(-maxY, maxY)
    }

    fun computePinchZoom(
        oldScale: Float,
        zoomChange: Float,
        panX: Float,
        panY: Float,
        panChangeX: Float,
        panChangeY: Float,
        centroidX: Float,
        centroidY: Float,
        boxW: Float,
        boxH: Float,
        contentAspect: Float = 16f / 9f,
        maxScale: Float = 5f
    ): Triple<Float, Float, Float> {
        val newScale = (oldScale * zoomChange).coerceIn(1f, maxScale)
        val ratio = if (oldScale > 0.001f) newScale / oldScale else 1f
        val dx = centroidX - boxW / 2f
        val dy = centroidY - boxH / 2f
        val nextTx = dx - ratio * (dx - panX) + panChangeX
        val nextTy = dy - ratio * (dy - panY) + panChangeY
        val (cx, cy) = clampPan(nextTx, nextTy, newScale, boxW, boxH, contentAspect)
        return Triple(newScale, cx, cy)
    }

    fun computeDoubleTapZoom(
        oldScale: Float,
        tapX: Float,
        tapY: Float,
        boxW: Float,
        boxH: Float,
        contentAspect: Float = 16f / 9f,
        targetScale: Float = 2.6f
    ): Triple<Float, Float, Float> {
        if (boxW <= 1f || boxH <= 1f) return Triple(1f, 0f, 0f)
        if (oldScale > 1.08f) return Triple(1f, 0f, 0f)
        val dx = tapX - boxW / 2f
        val dy = tapY - boxH / 2f
        val rawTx = dx - dx * targetScale
        val rawTy = dy - dy * targetScale
        val (cx, cy) = clampPan(rawTx, rawTy, targetScale, boxW, boxH, contentAspect)
        return Triple(targetScale, cx, cy)
    }
}
