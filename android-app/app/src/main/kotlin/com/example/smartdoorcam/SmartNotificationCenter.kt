package com.example.smartdoorcam

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.SystemClock
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

object NotificationChannelIds {
    const val GROUP_MAIN = "sdc_group_main"
    const val CH_CRITICAL = "sdc_ch_critical_v3"
    const val CH_PEOPLE = "sdc_ch_people_v4"
    const val CH_ACTIVITY = "sdc_ch_activity_v3"
    const val CH_SERVICE = "smartdoor_bg_monitor"
    const val CH_UPDATES = "sdc_ch_updates_v1"
    const val CH_DOORBELL_CALL = "sdc_ch_doorbell_call_v2"
    const val GROUP_KEY_ALERTS = "com.example.smartdoorcam.ALERTS_GROUP"
    const val FG_SERVICE_ID = 1001
    const val SUMMARY_ID = 2000
    const val DOORBELL_LIVE_NOTIF_ID = 2501
    const val DOORBELL_CALL_NOTIF_ID = 2502
    const val UPDATE_NOTIF_ID = 2601

    const val EXTRA_NAV_PAGE = "com.example.smartdoorcam.EXTRA_NAV_PAGE"
    const val EXTRA_NAV_SECURITY_TAB = "com.example.smartdoorcam.EXTRA_NAV_SECURITY_TAB"
    const val EXTRA_NAV_SETTINGS_TAB = "com.example.smartdoorcam.EXTRA_NAV_SETTINGS_TAB"
    const val EXTRA_NAV_EVENTS_CATEGORY = "com.example.smartdoorcam.EXTRA_NAV_EVENTS_CATEGORY"
    const val EXTRA_DOORBELL_CALL_ID = "com.example.smartdoorcam.EXTRA_DOORBELL_CALL_ID"
    const val EXTRA_START_MIC_MUTED = "com.example.smartdoorcam.EXTRA_START_MIC_MUTED"
}

enum class NotificationNavTarget(
    val pageKey: String,
    val securityTabKey: String? = null,
    val settingsTabKey: String? = null,
    val eventsCategoryKey: String? = null
) {
    LIVE("LIVE"),
    EVENTS("EVENTS"),
    EVENTS_MISSED("EVENTS", null, null, "missed"),
    RECORDINGS("RECORDINGS"),
    SECURITY_FACES("SECURITY_HUB", "FACES"),
    SECURITY_SCHEDULES("SECURITY_HUB", "SCHEDULES"),
    SECURITY_SUSPICIOUS("SECURITY_HUB", "SUSPICIOUS"),
    SETTINGS_UPDATES("SETTINGS", null, "UPDATES")
}

data class NotificationEventPayload(
    val kind: String,
    val severity: String = "info",
    val title: String = "",
    val details: String = "",
    val personName: String? = null,
    val personRole: String? = null,
    val matchConfidencePct: Int? = null,
    val scheduleName: String? = null,
    val loiterSec: Int? = null,
    val nightStart: String? = null,
    val nightEnd: String? = null,
    val snapshotUrl: String? = null,
    val videoUrl: String? = null,
    val fallbackImageUrl: String? = null,
    val inlineJpegBytes: ByteArray? = null,
    val timestampText: String? = null,
    val epochSec: Long = 0L,
    val replaceNotificationId: Int? = null,
    val silentUpdate: Boolean = false
)

data class NotificationVisualSpec(
    val normalizedKind: String,
    val channelId: String,
    val iconKey: String,
    val accentColorArgb: Int,
    val priority: Int,
    val category: String,
    val title: String,
    val shortBody: String,
    val expandedBody: String,
    val subText: String,
    val lockscreenSummary: String,
    val allowDoorOpenAction: Boolean,
    val secondaryActionLabel: String,
    val secondaryActionTarget: NotificationNavTarget,
    val primaryNavTarget: NotificationNavTarget,
    val cooldownMs: Long,
    val allowDarkEvidencePhoto: Boolean = false
)

/**
 * Pure JVM-testable notification intelligence catalog:
 * - Formats rich Arabic titles, subtitles, and expanded bodies for every SmartDoorCam event
 * - Explicitly names known people (with role & confidence) and labels unrecognized visitors as "مجهول"
 * - Enforces strict physical-door security policy (open-door action ONLY on doorbell or known face)
 * - Evaluates granular per-category user notification preferences
 */
object NotificationCatalog {
    const val UNKNOWN_PERSON_AR = "مجهول"

    private const val COLOR_EMERALD = 0xFF059669.toInt()
    private const val COLOR_RED = 0xFFDC2626.toInt()
    private const val COLOR_AMBER = 0xFFD97706.toInt()
    private const val COLOR_BLUE = 0xFF2563EB.toInt()
    private const val COLOR_INDIGO = 0xFF4F46E5.toInt()
    private const val COLOR_SKY = 0xFF0284C7.toInt()
    private const val COLOR_PURPLE = 0xFF7C3AED.toInt()
    private const val COLOR_SLATE = 0xFF475569.toInt()

    fun isAllowedByPreferences(kindRaw: String, cfg: ServerConfig): Boolean {
        if (!cfg.alertsEnabled) return false
        val k = kindRaw.trim().lowercase(Locale.ROOT)
        return when {
            k == "test_preview" || k == "doorbell_ring" || k == "doorbell_missed" -> true
            k == "face_known" || k == "face_unknown" -> cfg.notifyPeopleFaces
            k == "person_detected" -> cfg.notifyPeopleFaces || cfg.notifyMotionAndSecurity
            k == "motion" || k == "vehicle" || k.startsWith("suspicious") -> cfg.notifyMotionAndSecurity
            k.startsWith("room_") -> cfg.notifyMotionAndSecurity
            k == "night_watch_start" || k == "night_watch_end" -> cfg.notifyNightWatch
            k == "scheduled_photo" || k == "scheduled_video" -> cfg.notifyScheduledCaptures
            k == "door_open" || k == "door_close" -> cfg.notifyMotionAndSecurity
            else -> true
        }
    }

    /** Extracts a recognized person's name from legacy SSE Arabic title strings such as "وجه معروف: خليل" when explicit personName is absent. */
    fun extractPersonFromText(title: String, details: String): String? {
        val cleanTitle = stripEmojis(title).trim()
        val prefixes = listOf(
            "وجه معروف:",
            "تم التعرف على:",
            "زائر معروف:",
            "شخص معروف:"
        )
        for (p in prefixes) {
            val idx = cleanTitle.indexOf(p)
            if (idx >= 0) {
                val tail = cleanTitle.substring(idx + p.length)
                    .substringBefore("(")
                    .substringBefore("—")
                    .substringBefore("-")
                    .trim()
                if (tail.isNotEmpty() && tail != UNKNOWN_PERSON_AR) return tail
            }
        }
        val cleanDetails = stripEmojis(details).trim()
        val detIdx = cleanDetails.indexOf("الاسم:")
        if (detIdx >= 0) {
            val tail = cleanDetails.substring(detIdx + "الاسم:".length)
                .substringBefore("\n")
                .substringBefore("(")
                .substringBefore("—")
                .trim()
            if (tail.isNotEmpty() && tail != UNKNOWN_PERSON_AR) return tail
        }
        return null
    }

    private fun formatNightRange(start: String?, end: String?): String {
        val s = start?.trim().orEmpty()
        val e = end?.trim().orEmpty()
        return if (s.isNotEmpty() && e.isNotEmpty()) " ($s إلى $e)" else ""
    }

    fun buildSpec(payload: NotificationEventPayload): NotificationVisualSpec {
        val rawKind = payload.kind.trim().lowercase(Locale.ROOT)
        val cleanTitle = stripEmojis(payload.title).trim()
        val cleanDetails = stripEmojis(payload.details).trim()
        val timeLabel = payload.timestampText?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (payload.epochSec > 0L) TimeFormatters.format12HourShort("", payload.epochSec) else ""
        val timeSuffix = if (timeLabel.isNotEmpty()) " • $timeLabel" else ""

        // Normalize known face with missing name cleanly into unknown face ("مجهول")
        val resolvedPersonName = stripEmojis(payload.personName.orEmpty()).trim()
            .ifEmpty { if (rawKind == "face_known") extractPersonFromText(cleanTitle, cleanDetails).orEmpty() else "" }
            .takeIf { it.isNotEmpty() && it != UNKNOWN_PERSON_AR }

        val effectiveKind = if (rawKind == "face_known" && resolvedPersonName == null) "face_unknown" else rawKind

        return when (effectiveKind) {
            "doorbell_ring" -> NotificationVisualSpec(
                normalizedKind = "doorbell_ring",
                channelId = NotificationChannelIds.CH_CRITICAL,
                iconKey = "bell",
                accentColorArgb = COLOR_EMERALD,
                priority = NotificationCompat.PRIORITY_MAX,
                category = NotificationCompat.CATEGORY_ALARM,
                title = cleanTitle.ifEmpty { "رنين جرس الباب الآن" },
                shortBody = cleanDetails.ifEmpty { "شخص ما يضغط على جرس الباب$timeSuffix" },
                expandedBody = "${cleanDetails.ifEmpty { "شخص ما يضغط على جرس الباب الآن — يمكنك فتح الكاميرا للمعاينة أو فتح الباب." }}$timeSuffix",
                subText = "جرس الباب",
                lockscreenSummary = "رنين جرس الباب — افتح قفل الهاتف للمعاينة",
                allowDoorOpenAction = true,
                secondaryActionLabel = "فتح الكاميرا",
                secondaryActionTarget = NotificationNavTarget.LIVE,
                primaryNavTarget = NotificationNavTarget.LIVE,
                cooldownMs = 0L
            )

            "doorbell_missed" -> {
                val visitorPrefix = if (resolvedPersonName != null) " — $resolvedPersonName" else ""
                NotificationVisualSpec(
                    normalizedKind = "doorbell_missed",
                    channelId = NotificationChannelIds.CH_PEOPLE,
                    iconKey = "bell",
                    accentColorArgb = 0xFFE11D48.toInt(),
                    priority = NotificationCompat.PRIORITY_HIGH,
                    category = NotificationCompat.CATEGORY_MISSED_CALL,
                    title = cleanTitle.ifEmpty { "رنة جرس فائتة$visitorPrefix" },
                    shortBody = "${cleanDetails.ifEmpty { "لم يتم الرد على جرس الباب" }}$timeSuffix",
                    expandedBody = "${cleanDetails.ifEmpty { "فاتتك رنة جرس الباب — اضغط لعرض سجل الرنات الفائتة." }}$timeSuffix",
                    subText = "رنة فائتة",
                    lockscreenSummary = "لديك رنة جرس فائتة — افتح القفل للمعاينة",
                    allowDoorOpenAction = false,
                    secondaryActionLabel = "الرنات الفائتة",
                    secondaryActionTarget = NotificationNavTarget.EVENTS_MISSED,
                    primaryNavTarget = NotificationNavTarget.EVENTS_MISSED,
                    cooldownMs = 0L,
                    allowDarkEvidencePhoto = true
                )
            }

            "face_known" -> {
                val name = resolvedPersonName!!
                val role = stripEmojis(payload.personRole.orEmpty()).trim()
                val roleParens = if (role.isNotEmpty()) " ($role)" else ""
                val confText = payload.matchConfidencePct?.takeIf { it in 1..100 }?.let { " • تطابق $it%" } ?: ""
                NotificationVisualSpec(
                    normalizedKind = "face_known",
                    channelId = NotificationChannelIds.CH_PEOPLE,
                    iconKey = "person",
                    accentColorArgb = COLOR_EMERALD,
                    priority = NotificationCompat.PRIORITY_HIGH,
                    category = NotificationCompat.CATEGORY_EVENT,
                    title = "تم التعرف على: $name$roleParens",
                    shortBody = "الشخص: $name$roleParens أمام الباب$confText",
                    expandedBody = buildString {
                        append("الاسم: ").append(name)
                        if (role.isNotEmpty()) append("\nالصفة: ").append(role)
                        if (payload.matchConfidencePct != null && payload.matchConfidencePct in 1..100) {
                            append("\nدقة التطابق: ").append(payload.matchConfidencePct).append('%')
                        }
                        append("\nالحالة: ظهر داخل نطاق كاميرا الباب").append(timeSuffix)
                    },
                    subText = "شخص معروف",
                    lockscreenSummary = "تم التعرف على شخص أمام الباب — افتح القفل للعرض",
                    allowDoorOpenAction = true,
                    secondaryActionLabel = "سجل الأحداث",
                    secondaryActionTarget = NotificationNavTarget.EVENTS,
                    primaryNavTarget = NotificationNavTarget.LIVE,
                    cooldownMs = 25_000L
                )
            }

            "face_unknown" -> NotificationVisualSpec(
                normalizedKind = "face_unknown",
                channelId = NotificationChannelIds.CH_PEOPLE,
                iconKey = "person",
                accentColorArgb = COLOR_AMBER,
                priority = NotificationCompat.PRIORITY_HIGH,
                category = NotificationCompat.CATEGORY_EVENT,
                title = "شخص $UNKNOWN_PERSON_AR أمام الباب",
                shortBody = "الاسم: $UNKNOWN_PERSON_AR — لم يتم التعرف على هذا الوجه$timeSuffix",
                expandedBody = "الاسم: $UNKNOWN_PERSON_AR (غير مسجل في قائمة الوجوه المعروفة)\nتم التقاط صورة توثيقية أمام الباب$timeSuffix",
                subText = "زائر $UNKNOWN_PERSON_AR",
                lockscreenSummary = "تم رصد زائر أمام الباب — افتح القفل للعرض",
                allowDoorOpenAction = false,
                secondaryActionLabel = "فتح الكاميرا",
                secondaryActionTarget = NotificationNavTarget.LIVE,
                primaryNavTarget = NotificationNavTarget.EVENTS,
                cooldownMs = 25_000L
            )

            "person_detected" -> NotificationVisualSpec(
                normalizedKind = "person_detected",
                channelId = NotificationChannelIds.CH_PEOPLE,
                iconKey = "person",
                accentColorArgb = COLOR_AMBER,
                priority = NotificationCompat.PRIORITY_HIGH,
                category = NotificationCompat.CATEGORY_EVENT,
                title = cleanTitle.ifEmpty { "شخص أمام الباب" },
                shortBody = cleanDetails.ifEmpty { "تم رصد حركة شخص قرب الباب$timeSuffix" },
                expandedBody = "${cleanDetails.ifEmpty { "تم رصد شخص يتحرك أمام الباب وتوثيق اللقطة محلياً." }}$timeSuffix",
                subText = "رصد شخص",
                lockscreenSummary = "تم رصد شخص أمام الباب — افتح القفل للعرض",
                allowDoorOpenAction = false,
                secondaryActionLabel = "فتح الكاميرا",
                secondaryActionTarget = NotificationNavTarget.LIVE,
                primaryNavTarget = NotificationNavTarget.EVENTS,
                cooldownMs = 25_000L,
                allowDarkEvidencePhoto = true
            )

            "vehicle" -> NotificationVisualSpec(
                normalizedKind = "vehicle",
                channelId = NotificationChannelIds.CH_ACTIVITY,
                iconKey = "activity",
                accentColorArgb = COLOR_BLUE,
                priority = NotificationCompat.PRIORITY_DEFAULT,
                category = NotificationCompat.CATEGORY_EVENT,
                title = cleanTitle.ifEmpty { "مركبة أمام الباب" },
                shortBody = cleanDetails.ifEmpty { "تم رصد حركة سيارة أو مركبة قرب الباب$timeSuffix" },
                expandedBody = "${cleanDetails.ifEmpty { "تم رصد حركة مركبة واضحة أمام الباب وتوثيق اللقطة محلياً." }}$timeSuffix",
                subText = "مركبة",
                lockscreenSummary = "تم رصد مركبة أمام الباب — افتح القفل للعرض",
                allowDoorOpenAction = false,
                secondaryActionLabel = "سجل الأحداث",
                secondaryActionTarget = NotificationNavTarget.EVENTS,
                primaryNavTarget = NotificationNavTarget.EVENTS,
                cooldownMs = 30_000L
            )

            "suspicious_tamper" -> NotificationVisualSpec(
                normalizedKind = "suspicious_tamper",
                channelId = NotificationChannelIds.CH_CRITICAL,
                iconKey = "shield",
                accentColorArgb = COLOR_RED,
                priority = NotificationCompat.PRIORITY_MAX,
                category = NotificationCompat.CATEGORY_ALARM,
                title = "تحذير عاجل: تلاعب أو تغطية العدسة",
                shortBody = cleanDetails.ifEmpty { "إظلام مفاجئ أو محاولة تغطية عدسة الكاميرا$timeSuffix" },
                expandedBody = "${cleanDetails.ifEmpty { "تم رصد تغطية أو تلاعب بعدسة كاميرا الباب وحفظ لقطة توثيقية فورية — يُرجى التحقق فوراً." }}$timeSuffix",
                subText = "إنذار تلاعب",
                lockscreenSummary = "تنبيه أمان عاجل من كاميرا الباب — افتح القفل",
                allowDoorOpenAction = false,
                secondaryActionLabel = "سجل الأحداث",
                secondaryActionTarget = NotificationNavTarget.EVENTS,
                primaryNavTarget = NotificationNavTarget.LIVE,
                cooldownMs = 10_000L,
                allowDarkEvidencePhoto = true
            )

            "suspicious_loitering" -> {
                val sec = payload.loiterSec?.takeIf { it > 0 }
                val secBadge = if (sec != null) " (${sec}ث)" else ""
                NotificationVisualSpec(
                    normalizedKind = "suspicious_loitering",
                    channelId = NotificationChannelIds.CH_CRITICAL,
                    iconKey = "shield",
                    accentColorArgb = COLOR_RED,
                    priority = NotificationCompat.PRIORITY_HIGH,
                    category = NotificationCompat.CATEGORY_ALARM,
                    title = "وقوف مطوّل أمام الباب$secBadge",
                    shortBody = cleanDetails.ifEmpty {
                        if (sec != null) "شخص $UNKNOWN_PERSON_AR يقف قرب الباب منذ $sec ثانية"
                        else "شخص $UNKNOWN_PERSON_AR يقف بشكل مطوّل أمام الباب"
                    },
                    expandedBody = "${cleanDetails.ifEmpty { "تم رصد وقوف شخص $UNKNOWN_PERSON_AR أمام الباب لفترة طويلة وتوثيق الحدث بالصورة." }}$timeSuffix",
                    subText = "وقوف مشبوه",
                    lockscreenSummary = "تنبيه وقوف مشبوه أمام الباب — افتح القفل",
                    allowDoorOpenAction = false,
                    secondaryActionLabel = "فتح الكاميرا",
                    secondaryActionTarget = NotificationNavTarget.LIVE,
                    primaryNavTarget = NotificationNavTarget.EVENTS,
                    cooldownMs = 25_000L
                )
            }

            "suspicious_night" -> NotificationVisualSpec(
                normalizedKind = "suspicious_night",
                channelId = NotificationChannelIds.CH_CRITICAL,
                iconKey = "shield",
                accentColorArgb = COLOR_RED,
                priority = NotificationCompat.PRIORITY_MAX,
                category = NotificationCompat.CATEGORY_ALARM,
                title = "نشاط ليلي مشبوه أمام الباب",
                shortBody = cleanDetails.ifEmpty { "تم رصد شخص $UNKNOWN_PERSON_AR خلال فترة المراقبة الليلية$timeSuffix" },
                expandedBody = "${cleanDetails.ifEmpty { "تم رصد حضور شخص $UNKNOWN_PERSON_AR أمام الباب أثناء المراقبة الليلية المشددة وتم حفظ اللقطة." }}$timeSuffix",
                subText = "إنذار ليلي",
                lockscreenSummary = "تنبيه أمان ليلي — افتح قفل الهاتف للمعاينة",
                allowDoorOpenAction = false,
                secondaryActionLabel = "سجل الأحداث",
                secondaryActionTarget = NotificationNavTarget.EVENTS,
                primaryNavTarget = NotificationNavTarget.LIVE,
                cooldownMs = 20_000L,
                allowDarkEvidencePhoto = true
            )

            "suspicious_repeated" -> NotificationVisualSpec(
                normalizedKind = "suspicious_repeated",
                channelId = NotificationChannelIds.CH_CRITICAL,
                iconKey = "shield",
                accentColorArgb = COLOR_AMBER,
                priority = NotificationCompat.PRIORITY_HIGH,
                category = NotificationCompat.CATEGORY_ALARM,
                title = "زيارات متكررة لشخص $UNKNOWN_PERSON_AR",
                shortBody = cleanDetails.ifEmpty { "تكرر ظهور شخص غير معروف أمام الباب خلال فترة قصيرة$timeSuffix" },
                expandedBody = "${cleanDetails.ifEmpty { "تم رصد تردد شخص $UNKNOWN_PERSON_AR على الباب عدة مرات ضمن النافذة الزمنية المحددة." }}$timeSuffix",
                subText = "تردد مشبوه",
                lockscreenSummary = "تنبيه زيارات متكررة — افتح القفل للعرض",
                allowDoorOpenAction = false,
                secondaryActionLabel = "فتح الكاميرا",
                secondaryActionTarget = NotificationNavTarget.LIVE,
                primaryNavTarget = NotificationNavTarget.EVENTS,
                cooldownMs = 25_000L
            )

            "motion" -> NotificationVisualSpec(
                normalizedKind = "motion",
                channelId = NotificationChannelIds.CH_PEOPLE,
                iconKey = "camera",
                accentColorArgb = COLOR_BLUE,
                priority = NotificationCompat.PRIORITY_HIGH,
                category = NotificationCompat.CATEGORY_EVENT,
                title = "رصد حركة أمام الباب",
                shortBody = cleanDetails.ifEmpty { "تم رصد حركة واضحة داخل نطاق مراقبة الكاميرا$timeSuffix" },
                expandedBody = "${cleanDetails.ifEmpty { "التقطت الكاميرا حركة أمام الباب وتم توثيق اللحظة بصورة." }}$timeSuffix",
                subText = "كشف الحركة",
                lockscreenSummary = "تم رصد حركة أمام الباب — افتح القفل للعرض",
                allowDoorOpenAction = false,
                secondaryActionLabel = "سجل الأحداث",
                secondaryActionTarget = NotificationNavTarget.EVENTS,
                primaryNavTarget = NotificationNavTarget.LIVE,
                cooldownMs = 45_000L
            )

            "night_watch_start" -> {
                val range = formatNightRange(payload.nightStart, payload.nightEnd)
                NotificationVisualSpec(
                    normalizedKind = "night_watch_start",
                    channelId = NotificationChannelIds.CH_ACTIVITY,
                    iconKey = "moon",
                    accentColorArgb = COLOR_INDIGO,
                    priority = NotificationCompat.PRIORITY_DEFAULT,
                    category = NotificationCompat.CATEGORY_STATUS,
                    title = "بدأت فترة المراقبة الليلية",
                    shortBody = "الحماية الليلية المشددة مفعّلة الآن$range",
                    expandedBody = "تم تفعيل فترة المراقبة الليلية المشددة تلقائياً$range.\nسيتم إرسال تنبيه عاجل مصوّر فور رصد أي شخص مجهول أمام الباب$timeSuffix",
                    subText = "المراقبة الليلية",
                    lockscreenSummary = "بدأت فترة المراقبة الليلية",
                    allowDoorOpenAction = false,
                    secondaryActionLabel = "إعدادات الأمان",
                    secondaryActionTarget = NotificationNavTarget.SECURITY_SUSPICIOUS,
                    primaryNavTarget = NotificationNavTarget.SECURITY_SUSPICIOUS,
                    cooldownMs = 0L
                )
            }

            "night_watch_end" -> {
                val range = formatNightRange(payload.nightStart, payload.nightEnd)
                NotificationVisualSpec(
                    normalizedKind = "night_watch_end",
                    channelId = NotificationChannelIds.CH_ACTIVITY,
                    iconKey = "moon",
                    accentColorArgb = COLOR_SKY,
                    priority = NotificationCompat.PRIORITY_LOW,
                    category = NotificationCompat.CATEGORY_STATUS,
                    title = "انتهت فترة المراقبة الليلية",
                    shortBody = "عادت الكاميرا إلى وضع المراقبة النهاري المعتاد$range",
                    expandedBody = "انتهت نافذة المراقبة الليلية$range وعاد النظام إلى الوضع النهاري الاعتيادي بسلام$timeSuffix",
                    subText = "المراقبة الليلية",
                    lockscreenSummary = "انتهت فترة المراقبة الليلية",
                    allowDoorOpenAction = false,
                    secondaryActionLabel = "سجل الأحداث",
                    secondaryActionTarget = NotificationNavTarget.EVENTS,
                    primaryNavTarget = NotificationNavTarget.EVENTS,
                    cooldownMs = 0L
                )
            }

            "scheduled_photo" -> {
                val sch = stripEmojis(payload.scheduleName.orEmpty()).trim()
                NotificationVisualSpec(
                    normalizedKind = "scheduled_photo",
                    channelId = NotificationChannelIds.CH_ACTIVITY,
                    iconKey = "camera",
                    accentColorArgb = COLOR_SKY,
                    priority = NotificationCompat.PRIORITY_LOW,
                    category = NotificationCompat.CATEGORY_STATUS,
                    title = if (sch.isNotEmpty()) "صورة مجدولة: $sch" else "تم التقاط صورة مجدولة",
                    shortBody = cleanDetails.ifEmpty { "تم حفظ لقطة مجدولة جديدة في مكتبة التسجيلات$timeSuffix" },
                    expandedBody = "${cleanDetails.ifEmpty { "تم تنفيذ التقاط الصورة المجدولة بنجاح وحفظها مشفرة في المكتبة." }}$timeSuffix",
                    subText = "التقاط مجدول",
                    lockscreenSummary = "تم حفظ صورة مجدولة جديدة",
                    allowDoorOpenAction = false,
                    secondaryActionLabel = "مكتبة التسجيلات",
                    secondaryActionTarget = NotificationNavTarget.RECORDINGS,
                    primaryNavTarget = NotificationNavTarget.RECORDINGS,
                    cooldownMs = 15_000L
                )
            }

            "scheduled_video" -> {
                val sch = stripEmojis(payload.scheduleName.orEmpty()).trim()
                NotificationVisualSpec(
                    normalizedKind = "scheduled_video",
                    channelId = NotificationChannelIds.CH_ACTIVITY,
                    iconKey = "camera",
                    accentColorArgb = COLOR_PURPLE,
                    priority = NotificationCompat.PRIORITY_LOW,
                    category = NotificationCompat.CATEGORY_STATUS,
                    title = if (sch.isNotEmpty()) "فيديو مجدول: $sch" else "تم حفظ تسجيل فيديو مجدول",
                    shortBody = cleanDetails.ifEmpty { "اكتمل حفظ مقطع الفيديو المجدول في المكتبة$timeSuffix" },
                    expandedBody = "${cleanDetails.ifEmpty { "تم تسجيل مقطع الفيديو المجدول وحفظه مشفراً بنجاح — اضغط للمشاهدة." }}$timeSuffix",
                    subText = "تسجيل مجدول",
                    lockscreenSummary = "تم حفظ تسجيل فيديو مجدول",
                    allowDoorOpenAction = false,
                    secondaryActionLabel = "مكتبة التسجيلات",
                    secondaryActionTarget = NotificationNavTarget.RECORDINGS,
                    primaryNavTarget = NotificationNavTarget.RECORDINGS,
                    cooldownMs = 15_000L
                )
            }

            "door_open" -> NotificationVisualSpec(
                normalizedKind = "door_open",
                channelId = NotificationChannelIds.CH_ACTIVITY,
                iconKey = "bell",
                accentColorArgb = COLOR_EMERALD,
                priority = NotificationCompat.PRIORITY_DEFAULT,
                category = NotificationCompat.CATEGORY_STATUS,
                title = cleanTitle.ifEmpty { "تم فتح الباب" },
                shortBody = cleanDetails.ifEmpty { "تم تنفيذ أمر فتح الباب الذكي بنجاح$timeSuffix" },
                expandedBody = "${cleanDetails.ifEmpty { "تم فتح الباب وتوثيق الحدث في السجل." }}$timeSuffix",
                subText = "تحكم الباب",
                lockscreenSummary = "نشاط فتح الباب — افتح القفل للعرض",
                allowDoorOpenAction = false,
                secondaryActionLabel = "سجل الأحداث",
                secondaryActionTarget = NotificationNavTarget.EVENTS,
                primaryNavTarget = NotificationNavTarget.EVENTS,
                cooldownMs = 10_000L
            )

            "door_close" -> NotificationVisualSpec(
                normalizedKind = "door_close",
                channelId = NotificationChannelIds.CH_ACTIVITY,
                iconKey = "shield",
                accentColorArgb = COLOR_SLATE,
                priority = NotificationCompat.PRIORITY_LOW,
                category = NotificationCompat.CATEGORY_STATUS,
                title = cleanTitle.ifEmpty { "تم غلق الباب" },
                shortBody = cleanDetails.ifEmpty { "تم إرسال أمر غلق الباب بنجاح$timeSuffix" },
                expandedBody = "${cleanDetails.ifEmpty { "تم غلق الباب وتوثيق الحدث في السجل." }}$timeSuffix",
                subText = "تحكم الباب",
                lockscreenSummary = "نشاط غلق الباب",
                allowDoorOpenAction = false,
                secondaryActionLabel = "سجل الأحداث",
                secondaryActionTarget = NotificationNavTarget.EVENTS,
                primaryNavTarget = NotificationNavTarget.EVENTS,
                cooldownMs = 10_000L
            )

            "room_motion" -> NotificationVisualSpec(
                normalizedKind = "room_motion",
                channelId = NotificationChannelIds.CH_PEOPLE,
                iconKey = "camera",
                accentColorArgb = COLOR_BLUE,
                priority = NotificationCompat.PRIORITY_HIGH,
                category = NotificationCompat.CATEGORY_EVENT,
                title = cleanTitle.ifEmpty { "حركة في كاميرا الغرفة" },
                shortBody = cleanDetails.ifEmpty { "تم رصد حركة داخل الغرفة$timeSuffix" },
                expandedBody = "${cleanDetails.ifEmpty { "تم رصد حركة داخل الغرفة وتوثيق اللقطة." }}$timeSuffix",
                subText = "كاميرا الغرفة",
                lockscreenSummary = "نشاط في كاميرا الغرفة — افتح القفل للعرض",
                allowDoorOpenAction = false,
                secondaryActionLabel = "سجل الأحداث",
                secondaryActionTarget = NotificationNavTarget.EVENTS,
                primaryNavTarget = NotificationNavTarget.LIVE,
                cooldownMs = 45_000L,
                allowDarkEvidencePhoto = true
            )

            "room_sound", "room_intense_motion", "room_urgent" -> NotificationVisualSpec(
                normalizedKind = effectiveKind,
                channelId = NotificationChannelIds.CH_CRITICAL,
                iconKey = "shield",
                accentColorArgb = if (effectiveKind == "room_urgent") COLOR_RED else COLOR_AMBER,
                priority = NotificationCompat.PRIORITY_MAX,
                category = NotificationCompat.CATEGORY_ALARM,
                title = cleanTitle.ifEmpty {
                    when (effectiveKind) {
                        "room_sound" -> "صوت مرتفع — كاميرا الغرفة"
                        "room_intense_motion" -> "حركة مفاجئة — كاميرا الغرفة"
                        else -> "تنبيه فوري — كاميرا الغرفة"
                    }
                },
                shortBody = cleanDetails.ifEmpty { "تم رصد نشاط عاجل داخل الغرفة$timeSuffix" },
                expandedBody = "${cleanDetails.ifEmpty { "تم رصد نشاط عاجل داخل الغرفة — يُرجى التحقق." }}$timeSuffix",
                subText = "كاميرا الغرفة",
                lockscreenSummary = "تنبيه فوري من كاميرا الغرفة — افتح القفل",
                allowDoorOpenAction = false,
                secondaryActionLabel = "سجل الأحداث",
                secondaryActionTarget = NotificationNavTarget.EVENTS,
                primaryNavTarget = NotificationNavTarget.LIVE,
                cooldownMs = 25_000L,
                allowDarkEvidencePhoto = true
            )

            "test_preview" -> NotificationVisualSpec(
                normalizedKind = "test_preview",
                channelId = NotificationChannelIds.CH_PEOPLE,
                iconKey = "person",
                accentColorArgb = COLOR_EMERALD,
                priority = NotificationCompat.PRIORITY_HIGH,
                category = NotificationCompat.CATEGORY_EVENT,
                title = cleanTitle.ifEmpty { "تم التعرف على: زائر تجريبي (عائلة)" },
                shortBody = cleanDetails.ifEmpty { "معاينة الإشعار المصوّر الذكي في شريط الحالة$timeSuffix" },
                expandedBody = "الاسم: زائر تجريبي (عائلة)\nالصورة مرفقة داخل شريط الحالة وتظهر بوضوح عند توسيع الإشعار$timeSuffix",
                subText = "اختبار الإشعارات",
                lockscreenSummary = "إشعار تجريبي من كاميرا الباب الذكية",
                allowDoorOpenAction = false,
                secondaryActionLabel = "سجل الأحداث",
                secondaryActionTarget = NotificationNavTarget.EVENTS,
                primaryNavTarget = NotificationNavTarget.EVENTS,
                cooldownMs = 0L
            )

            else -> {
                val isCritical = payload.severity.equals("critical", ignoreCase = true)
                NotificationVisualSpec(
                    normalizedKind = effectiveKind.ifEmpty { "general" },
                    channelId = if (isCritical) NotificationChannelIds.CH_CRITICAL else NotificationChannelIds.CH_PEOPLE,
                    iconKey = if (isCritical) "shield" else "bell",
                    accentColorArgb = if (isCritical) COLOR_RED else COLOR_BLUE,
                    priority = if (isCritical) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT,
                    category = NotificationCompat.CATEGORY_EVENT,
                    title = cleanTitle.ifEmpty { "تنبيه من كاميرا الباب الذكية" },
                    shortBody = cleanDetails.ifEmpty { "تم تسجيل حدث جديد أمام الباب$timeSuffix" },
                    expandedBody = "${cleanDetails.ifEmpty { "تم تسجيل حدث جديد في سجل كاميرا الباب." }}$timeSuffix",
                    subText = "كاميرا الباب",
                    lockscreenSummary = "لديك تنبيه جديد من كاميرا الباب — افتح القفل",
                    allowDoorOpenAction = false,
                    secondaryActionLabel = "سجل الأحداث",
                    secondaryActionTarget = NotificationNavTarget.EVENTS,
                    primaryNavTarget = NotificationNavTarget.EVENTS,
                    cooldownMs = 15_000L
                )
            }
        }
    }
}

enum class NightWatchTransition { START, END }

/**
 * Tracks automatic Night Watch window entry & exit transitions with persisted per-day deduplication
 * so users receive a crisp notification right when Night Watch begins and when it ends.
 */
object NightWatchTransitionTracker {
    private const val PREF_NAME = "smartdoor_night_watch_state"
    private const val KEY_INITIALIZED = "initialized"
    private const val KEY_IN_WINDOW = "in_window"
    private const val KEY_LAST_START_DAY = "last_start_day"
    private const val KEY_LAST_END_DAY = "last_end_day"

    private val lock = Any()

    fun parseHhMmMinutes(hhMm: String): Int? {
        val parts = hhMm.trim().split(":")
        if (parts.size != 2) return null
        val h = parts[0].toIntOrNull() ?: return null
        val m = parts[1].toIntOrNull() ?: return null
        if (h !in 0..23 || m !in 0..59) return null
        return h * 60 + m
    }

    /** Pure JVM-testable check supporting midnight wrap-around (e.g. 22:00..06:00) and same-day windows (00:00..05:30). */
    fun isInsideNightWindow(nowMinuteOfDay: Int, startHhMm: String, endHhMm: String): Boolean {
        val s = parseHhMmMinutes(startHhMm) ?: return false
        val e = parseHhMmMinutes(endHhMm) ?: return false
        if (s == e) return false
        val now = nowMinuteOfDay.coerceIn(0, 1439)
        return if (s < e) {
            now in s until e
        } else {
            now >= s || now < e
        }
    }

    /** Pure JVM-testable transition detector with same-day deduplication and silent initial baseline. */
    fun evaluateTransition(
        enabled: Boolean,
        prevInWindow: Boolean?,
        nowInWindow: Boolean,
        dayKey: String,
        lastStartDayKey: String,
        lastEndDayKey: String
    ): NightWatchTransition? {
        if (!enabled || prevInWindow == null || prevInWindow == nowInWindow) return null
        return if (nowInWindow) {
            if (lastStartDayKey == dayKey) null else NightWatchTransition.START
        } else {
            if (lastEndDayKey == dayKey) null else NightWatchTransition.END
        }
    }

    fun checkAndNotify(ctx: Context, rulesOverride: JSONObject? = null) {
        val appCtx = ctx.applicationContext
        val rules = rulesOverride
            ?: runCatching { LocalMediaStore.loadSettings(appCtx).optJSONObject("suspicious_rules") }.getOrNull()
            ?: return
        val enabled = rules.optBoolean("enabled", true) && rules.optBoolean("night_watch_enabled", true)
        val nightStart = rules.optString("night_start", "00:00").ifBlank { "00:00" }
        val nightEnd = rules.optString("night_end", "05:30").ifBlank { "05:30" }

        val cal = Calendar.getInstance()
        val nowMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val dayKey = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
        val nowInWindow = isInsideNightWindow(nowMin, nightStart, nightEnd)

        val transition: NightWatchTransition? = synchronized(lock) {
            val sp = appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            if (!enabled) {
                if (sp.getBoolean(KEY_INITIALIZED, false)) {
                    sp.edit().putBoolean(KEY_INITIALIZED, false).apply()
                }
                return@synchronized null
            }
            val wasInitialized = sp.getBoolean(KEY_INITIALIZED, false)
            val prevInWindow: Boolean? = if (wasInitialized) {
                sp.getBoolean(KEY_IN_WINDOW, false)
            } else {
                null
            }
            val lastStart = sp.getString(KEY_LAST_START_DAY, "") ?: ""
            val lastEnd = sp.getString(KEY_LAST_END_DAY, "") ?: ""
            val tr = evaluateTransition(
                enabled = true,
                prevInWindow = prevInWindow,
                nowInWindow = nowInWindow,
                dayKey = dayKey,
                lastStartDayKey = lastStart,
                lastEndDayKey = lastEnd
            )
            // Persist ONLY when state actually changed (prevents ~2,880 redundant flash writes/day!)
            if (!wasInitialized || prevInWindow != nowInWindow || tr != null) {
                val ed = sp.edit()
                    .putBoolean(KEY_INITIALIZED, true)
                    .putBoolean(KEY_IN_WINDOW, nowInWindow)
                if (tr == NightWatchTransition.START) ed.putString(KEY_LAST_START_DAY, dayKey)
                if (tr == NightWatchTransition.END) ed.putString(KEY_LAST_END_DAY, dayKey)
                ed.apply()
            }
            tr
        }

        if (transition == null) return

        val freshFrame = LocalMediaStore.latestFrameJpeg?.takeIf {
            System.currentTimeMillis() - LocalMediaStore.latestFrameAtMs <= 90_000L
        }
        val snapUrl = freshFrame?.let { bytes ->
            runCatching {
                LocalMediaStore.saveSnapshotBytes(
                    appCtx,
                    bytes,
                    if (transition == NightWatchTransition.START) "night_start" else "night_end"
                ).second
            }.getOrNull()
        }

        val kind = if (transition == NightWatchTransition.START) "night_watch_start" else "night_watch_end"
        val title = if (transition == NightWatchTransition.START) "بدأت فترة المراقبة الليلية" else "انتهت فترة المراقبة الليلية"
        val details = if (transition == NightWatchTransition.START) {
            "الحماية الليلية ($nightStart – $nightEnd)"
        } else {
            "العودة للوضع النهاري"
        }
        LocalMediaStore.pushEvent(
            ctx = appCtx,
            kind = kind,
            severity = "info",
            title = title,
            details = details,
            snapshotUrl = snapUrl
        )
        SmartNotificationCenter.dispatch(
            ctx = appCtx,
            payload = NotificationEventPayload(
                kind = kind,
                severity = "info",
                title = title,
                details = details,
                nightStart = nightStart,
                nightEnd = nightEnd,
                snapshotUrl = snapUrl,
                inlineJpegBytes = freshFrame
            ),
            bypassCooldown = true
        )
    }
}

/**
 * Modern Android Notification Engine (API 26-36):
 * - 4 granular channels inside a unified NotificationChannelGroup
 * - Off-main-thread OOM-safe BigPictureStyle + square largeIcon + API 31+ showBigPictureWhenCollapsed
 * - Lockscreen privacy via setPublicVersion (never exposes faces/names while locked)
 * - Smart InboxStyle grouping when >= 2 alerts are active
 * - Deep-link tap navigation & DoorSecurityGate-protected quick open action
 */
/**
 * Temporary non-critical alert snooze manager (15m / 1h).
 * Critical security alerts (doorbell ring, suspicious activity, unknown loitering/tamper) always bypass snooze!
 */
object AlertSnoozeManager {
    private const val PREF = "smart_door_snooze_prefs"
    private const val KEY_UNTIL_MS = "snooze_until_ms"

    @Volatile
    private var cachedUntilMs: Long = -1L

    fun snoozeUntilMs(ctx: Context): Long {
        if (cachedUntilMs >= 0L) return cachedUntilMs
        val sp = ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val v = sp.getLong(KEY_UNTIL_MS, 0L)
        cachedUntilMs = v
        return v
    }

    fun snoozeForMinutes(ctx: Context, minutes: Int) {
        val until = System.currentTimeMillis() + minutes.coerceIn(1, 720) * 60_000L
        cachedUntilMs = until
        ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putLong(KEY_UNTIL_MS, until).apply()
    }

    fun cancelSnooze(ctx: Context) {
        cachedUntilMs = 0L
        ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putLong(KEY_UNTIL_MS, 0L).apply()
    }

    fun remainingMinutes(ctx: Context, nowMs: Long = System.currentTimeMillis()): Int {
        val rem = snoozeUntilMs(ctx) - nowMs
        if (rem <= 0L) return 0
        return ((rem + 59_999L) / 60_000L).toInt()
    }

    fun isSnoozedForKind(ctx: Context, kind: String, severity: String): Boolean {
        if (remainingMinutes(ctx) <= 0) return false
        val k = kind.trim().lowercase()
        // Never mute critical security alerts, room urgent alerts, or doorbell rings/missed rings!
        if (severity == "critical" || k == "doorbell_ring" || k == "doorbell_missed" || k.startsWith("suspicious") ||
            k == "room_urgent" || k == "room_sound" || k == "room_intense_motion"
        ) return false
        return true
    }
}

object SmartNotificationCenter {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lastSentMonoMs = ConcurrentHashMap<String, Long>()
    private val notifIdSeq = AtomicInteger(3000)

    @Volatile
    private var channelsReady = false

    fun ensureChannels(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val appCtx = ctx.applicationContext
        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching {
            nm.createNotificationChannelGroup(
                NotificationChannelGroup(NotificationChannelIds.GROUP_MAIN, "كاميرا الباب الذكية")
            )
            val critical = NotificationChannel(
                NotificationChannelIds.CH_CRITICAL,
                "تنبيهات الطوارئ وجرس الباب",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                group = NotificationChannelIds.GROUP_MAIN
                description = "رنين الجرس، التلاعب بالعدسة، الوقوف المشبوه، والإنذار الليلي"
                enableVibration(true)
                vibrationPattern = HapticSignaturePolicy.waveformFor(HapticProfile.CRITICAL_SECURITY).timingsMs
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    HapticVibrationEngine.buildChannelVibrationEffect(HapticProfile.CRITICAL_SECURITY)?.let {
                        setVibrationEffect(it)
                    }
                }
                enableLights(true)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
            val people = NotificationChannel(
                NotificationChannelIds.CH_PEOPLE,
                "الأشخاص والتعرف على الوجوه والحركة",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                group = NotificationChannelIds.GROUP_MAIN
                description = "إشعارات فورية للتعرف على الأشخاص، الزوار المجهولين، ورصد الحركة"
                enableVibration(true)
                vibrationPattern = HapticSignaturePolicy.waveformFor(HapticProfile.MOTION).timingsMs
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    HapticVibrationEngine.buildChannelVibrationEffect(HapticProfile.MOTION)?.let {
                        setVibrationEffect(it)
                    }
                }
                enableLights(true)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
            val activity = NotificationChannel(
                NotificationChannelIds.CH_ACTIVITY,
                "المراقبة الليلية والتسجيلات المجدولة",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                group = NotificationChannelIds.GROUP_MAIN
                description = "بدء وانتهاء فترة المراقبة الليلية، الصور والفيديوهات المجدولة، وحالة الباب"
                enableVibration(false)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
            val service = NotificationChannel(
                NotificationChannelIds.CH_SERVICE,
                "مراقبة الباب بالخلفية",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                group = NotificationChannelIds.GROUP_MAIN
                description = "يبقي الاتصال الفوري بالكاميرا نشطاً بصمت دون أيقونة مزعجة"
                enableVibration(false)
                setSound(null, null)
                setShowBadge(false)
            }
            val updates = NotificationChannel(
                NotificationChannelIds.CH_UPDATES,
                "تحديثات التطبيق",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                group = NotificationChannelIds.GROUP_MAIN
                description = "إشعارات توفر إصدار جديد لتطبيق كاميرا الباب الذكية من GitHub"
                setShowBadge(true)
            }
            val doorbellCall = NotificationChannel(
                NotificationChannelIds.CH_DOORBELL_CALL,
                "مكالمة جرس الباب الفورية",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                group = NotificationChannelIds.GROUP_MAIN
                description = "رنين فوري وشاشة مكالمة كاملة عند ضغط جرس الباب مع صورة الزائر"
                val ringtoneUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                val ringAttrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                setSound(ringtoneUri, ringAttrs)
                enableVibration(true)
                vibrationPattern = HapticSignaturePolicy.waveformFor(HapticProfile.DOORBELL_CALL).timingsMs
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    HapticVibrationEngine.buildChannelVibrationEffect(HapticProfile.DOORBELL_CALL)?.let {
                        setVibrationEffect(it)
                    }
                }
                enableLights(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            // Migrate legacy channel IDs cleanly so existing installs immediately adopt refined Taptic patterns
            listOf(
                "sdc_ch_critical_v2",
                "sdc_ch_people_v2",
                "sdc_ch_people_v3",
                "sdc_ch_activity_v2",
                "sdc_ch_doorbell_call_v1"
            ).forEach { legacyId -> runCatching { nm.deleteNotificationChannel(legacyId) } }
            nm.createNotificationChannels(listOf(critical, people, activity, service, updates, doorbellCall))
            channelsReady = true
        }
    }

    fun hasNotificationPermission(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            ctx.applicationContext,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun dispatch(
        ctx: Context,
        payload: NotificationEventPayload,
        cfgOverride: ServerConfig? = null,
        bypassCooldown: Boolean = false
    ) {
        val appCtx = ctx.applicationContext
        if (!hasNotificationPermission(appCtx)) return
        val cfg = cfgOverride ?: AppPrefs.loadFastUiOnly(appCtx)
        if (cfg.resolvedDeviceRole() == DeviceRole.CAMERA_NODE && payload.kind != "test_preview") return
        if (!NotificationCatalog.isAllowedByPreferences(payload.kind, cfg)) return
        if (!bypassCooldown && AlertSnoozeManager.isSnoozedForKind(appCtx, payload.kind, payload.severity)) return

        val enrichedPayload = if (payload.timestampText.isNullOrBlank()) {
            val nowSec = if (payload.epochSec > 0L) payload.epochSec else System.currentTimeMillis() / 1000L
            payload.copy(
                timestampText = TimeFormatters.format12HourShort("", nowSec),
                epochSec = nowSec
            )
        } else {
            payload
        }
        val spec = NotificationCatalog.buildSpec(enrichedPayload)

        if (!bypassCooldown && spec.cooldownMs > 0L) {
            val nowMono = SystemClock.elapsedRealtime()
            val dedupKey = if (spec.normalizedKind == "face_known") {
                val resolvedName = enrichedPayload.personName?.trim().orEmpty()
                    .ifBlank { enrichedPayload.title.trim().substringAfter(":", "").trim() }
                    .ifBlank { spec.title.trim() }
                "face_known:$resolvedName"
            } else {
                spec.normalizedKind
            }
            val prev = lastSentMonoMs[dedupKey] ?: 0L
            if (nowMono - prev < spec.cooldownMs) return
            lastSentMonoMs[dedupKey] = nowMono
        }

        scope.launch {
            runCatching {
                val fullCfg = cfgOverride ?: AppPrefs.load(appCtx)
                postNotificationOnIo(appCtx, enrichedPayload, spec, fullCfg)
            }
        }
    }

    /**
     * Synchronous dispatch for background worker threads (e.g., FCM Doze WakeLock window)
     * so notification posting completes BEFORE the caller releases its WakeLock.
     */
    fun dispatchSync(
        ctx: Context,
        payload: NotificationEventPayload,
        cfgOverride: ServerConfig? = null,
        bypassCooldown: Boolean = false
    ) {
        val appCtx = ctx.applicationContext
        if (!hasNotificationPermission(appCtx)) return
        val cfg = cfgOverride ?: AppPrefs.load(appCtx)
        if (cfg.resolvedDeviceRole() == DeviceRole.CAMERA_NODE && payload.kind != "test_preview") return
        if (!NotificationCatalog.isAllowedByPreferences(payload.kind, cfg)) return
        if (!bypassCooldown && AlertSnoozeManager.isSnoozedForKind(appCtx, payload.kind, payload.severity)) return

        val enrichedPayload = if (payload.timestampText.isNullOrBlank()) {
            val nowSec = if (payload.epochSec > 0L) payload.epochSec else System.currentTimeMillis() / 1000L
            payload.copy(
                timestampText = TimeFormatters.format12HourShort("", nowSec),
                epochSec = nowSec
            )
        } else {
            payload
        }
        val spec = NotificationCatalog.buildSpec(enrichedPayload)
        if (!bypassCooldown && spec.cooldownMs > 0L) {
            val nowMono = SystemClock.elapsedRealtime()
            val dedupKey = if (spec.normalizedKind == "face_known") {
                val resolvedName = enrichedPayload.personName?.trim().orEmpty()
                    .ifBlank { enrichedPayload.title.trim().substringAfter(":", "").trim() }
                    .ifBlank { spec.title.trim() }
                "face_known:$resolvedName"
            } else {
                spec.normalizedKind
            }
            val prev = lastSentMonoMs[dedupKey] ?: 0L
            if (nowMono - prev < spec.cooldownMs) return
            lastSentMonoMs[dedupKey] = nowMono
        }
        runCatching { postNotificationOnIo(appCtx, enrichedPayload, spec, cfg) }
    }

    /** Sends an immediate rich photo notification so the user can preview status-bar photos right away. */
    fun sendRichTestNotification(ctx: Context, cfgOverride: ServerConfig? = null) {
        val appCtx = ctx.applicationContext
        scope.launch {
            runCatching {
                ensureChannels(appCtx)
                if (!hasNotificationPermission(appCtx)) return@runCatching
                val cfg = cfgOverride ?: AppPrefs.load(appCtx)
                val latestPhoto = LocalMediaStore.listRecordings(appCtx)
                    .firstOrNull { it.kind == "photo" }
                val existingBytes = latestPhoto?.let {
                    LocalMediaStore.readMediaBytes(appCtx, it.folder, it.filename)
                }
                val jpegBytes = existingBytes ?: buildSyntheticPreviewJpegBytes()
                val nowSec = System.currentTimeMillis() / 1000L
                val payload = NotificationEventPayload(
                    kind = "test_preview",
                    severity = "info",
                    title = "تم التعرف على: زائر تجريبي (عائلة)",
                    details = "إشعار مصوّر تجريبي — هكذا تظهر صورة الكاميرا داخل شريط الحالة",
                    inlineJpegBytes = jpegBytes,
                    timestampText = TimeFormatters.format12HourShort("", nowSec),
                    epochSec = nowSec
                )
                val spec = NotificationCatalog.buildSpec(payload)
                postNotificationOnIo(appCtx, payload, spec, cfg)
            }
        }
    }

    private fun postNotificationOnIo(
        appCtx: Context,
        payload: NotificationEventPayload,
        spec: NotificationVisualSpec,
        cfg: ServerConfig
    ) {
        if (!channelsReady) ensureChannels(appCtx)
        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return

        val smallIconRes = resolveSmallIconRes(spec.iconKey)
        val notifId = payload.replaceNotificationId ?: nextNotificationId()
        val bigBitmap: Bitmap? = if (cfg.notifyShowPhotos) {
            resolveNotificationBitmap(appCtx, payload, spec, cfg)
        } else {
            null
        }
        val squareIcon: Bitmap? = bigBitmap?.let { makeCenterSquareIcon(it, 256) }

        val contentIntent = buildNavPendingIntent(appCtx, notifId * 10 + 1, spec.primaryNavTarget)
        val publicVersion = NotificationCompat.Builder(appCtx, spec.channelId)
            .setSmallIcon(smallIconRes)
            .setColor(spec.accentColorArgb)
            .setContentTitle("كاميرا الباب الذكية")
            .setContentText(spec.lockscreenSummary)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()

        val builder = NotificationCompat.Builder(appCtx, spec.channelId)
            .setSmallIcon(smallIconRes)
            .setColor(spec.accentColorArgb)
            .setContentTitle(spec.title)
            .setContentText(spec.shortBody)
            .setSubText(spec.subText)
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .setShowWhen(true)
            .setWhen(if (payload.epochSec > 0L) payload.epochSec * 1000L else System.currentTimeMillis())
            .setPriority(spec.priority)
            .setCategory(spec.category)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setGroup(NotificationChannelIds.GROUP_KEY_ALERTS)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setOnlyAlertOnce(payload.silentUpdate)

        if (bigBitmap != null) {
            if (squareIcon != null) builder.setLargeIcon(squareIcon)
            val picStyle = NotificationCompat.BigPictureStyle()
                .bigPicture(bigBitmap)
                .bigLargeIcon(null as Bitmap?)
                .setBigContentTitle(spec.title)
                .setSummaryText(spec.shortBody)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                picStyle.showBigPictureWhenCollapsed(true)
            }
            builder.setStyle(picStyle)
        } else {
            builder.setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(spec.expandedBody)
                    .setBigContentTitle(spec.title)
                    .setSummaryText(spec.subText)
            )
        }

        if (spec.allowDoorOpenAction) {
            val openDoorPi = PendingIntent.getBroadcast(
                appCtx,
                notifId * 10 + 2,
                Intent(appCtx, DoorActionReceiver::class.java).apply {
                    action = DoorActionReceiver.ACTION_NOTIFICATION_OPEN
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(R.drawable.ic_door_open, "فتح الباب الآن", openDoorPi)
        }

        val secondaryPi = buildNavPendingIntent(appCtx, notifId * 10 + 3, spec.secondaryActionTarget)
        builder.addAction(resolveActionIconRes(spec.secondaryActionTarget), spec.secondaryActionLabel, secondaryPi)

        // Photo alerts (motion, face recognition, security) NEVER auto-expire; only background service banners auto-hide!
        nm.notify(notifId, builder.build())
        if (!payload.silentUpdate && cfg.notifyDistinctHaptics) {
            HapticVibrationEngine.playForEvent(
                ctx = appCtx,
                kind = spec.normalizedKind,
                severity = payload.severity,
                channelId = spec.channelId,
                hapticsEnabled = cfg.notifyDistinctHaptics,
                silentUpdate = payload.silentUpdate
            )
        }
        updateGroupSummaryIfNeeded(appCtx, nm)
    }

    private fun updateGroupSummaryIfNeeded(appCtx: Context, nm: NotificationManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val activeAlerts = runCatching {
            nm.activeNotifications.filter { sbn ->
                sbn.id != NotificationChannelIds.SUMMARY_ID &&
                    sbn.id != NotificationChannelIds.FG_SERVICE_ID &&
                    sbn.notification.group == NotificationChannelIds.GROUP_KEY_ALERTS
            }
        }.getOrNull().orEmpty()

        if (activeAlerts.size < 2) return

        val inbox = NotificationCompat.InboxStyle()
            .setBigContentTitle("${activeAlerts.size} تنبيهات من كاميرا الباب")
            .setSummaryText("كاميرا الباب الذكية")
        activeAlerts.sortedByDescending { it.postTime }.take(5).forEach { sbn ->
            val t = sbn.notification.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            val body = sbn.notification.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
            val line = if (t.isNotBlank() && body.isNotBlank()) "$t — $body" else t.ifBlank { body }
            if (line.isNotBlank()) inbox.addLine(line)
        }

        val openEvents = buildNavPendingIntent(appCtx, 2001, NotificationNavTarget.EVENTS)
        val summary = NotificationCompat.Builder(appCtx, NotificationChannelIds.CH_PEOPLE)
            .setSmallIcon(R.drawable.ic_notif_shield)
            .setColor(0xFF059669.toInt())
            .setContentTitle("كاميرا الباب الذكية")
            .setContentText("لديك ${activeAlerts.size} تنبيهات حديثة")
            .setStyle(inbox)
            .setContentIntent(openEvents)
            .setGroup(NotificationChannelIds.GROUP_KEY_ALERTS)
            .setGroupSummary(true)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setAutoCancel(true)
            .build()
        nm.notify(NotificationChannelIds.SUMMARY_ID, summary)
    }

    private fun resolveNotificationBitmap(
        appCtx: Context,
        payload: NotificationEventPayload,
        spec: NotificationVisualSpec,
        cfg: ServerConfig
    ): Bitmap? {
        fun accept(bmp: Bitmap?): Bitmap? {
            if (bmp == null || bmp.isRecycled || bmp.width < 16 || bmp.height < 16) return null
            if (!spec.allowDarkEvidencePhoto && LocalMediaStore.isBlankBlackBitmap(bmp)) return null
            return bmp
        }

        // 1) Direct in-memory camera frame (zero disk decrypt overhead!)
        payload.inlineJpegBytes?.takeIf { it.isNotEmpty() }?.let { bytes ->
            accept(LocalMediaStore.decodeSampledBitmap(bytes, 960))?.let { return it }
        }

        // 2) Local encrypted snapshot
        val snapUrl = payload.snapshotUrl?.takeIf { it.isNotBlank() }
        if (snapUrl != null) {
            accept(LocalMediaStore.loadLocalBitmap(appCtx, snapUrl, 960))?.let { return it }
        }

        // 3) Local encrypted video thumbnail (for scheduled_video / suspicious video)
        val vidUrl = payload.videoUrl?.takeIf { it.isNotBlank() }
        if (vidUrl != null) {
            accept(LocalMediaStore.loadVideoThumbnail(appCtx, vidUrl, 720))?.let { return it }
        }

        // 4) Remote LAN PC-server snapshot (in pc_server / hybrid modes)
        if (snapUrl != null && !DoorRepository.usesDirectCloud(cfg)) {
            val remoteBytes = DoorApiClient.fetchMediaBytesSync(cfg, snapUrl)
            if (remoteBytes != null) {
                accept(LocalMediaStore.decodeSampledBitmap(remoteBytes, 960))?.let { return it }
            }
        }

        // 5) Fallback enrolled face image (for known person if camera frame was unavailable)
        val fallbackUrl = payload.fallbackImageUrl?.takeIf { it.isNotBlank() }
        if (fallbackUrl != null) {
            accept(LocalMediaStore.loadLocalBitmap(appCtx, fallbackUrl, 640))?.let { return it }
            if (!DoorRepository.usesDirectCloud(cfg)) {
                val remoteFace = DoorApiClient.fetchMediaBytesSync(cfg, fallbackUrl)
                if (remoteFace != null) {
                    accept(LocalMediaStore.decodeSampledBitmap(remoteFace, 640))?.let { return it }
                }
            }
        }

        val isRoomEvent = spec.normalizedKind.startsWith("room_")

        // 6) Fresh latest live frame in RAM (< 90s old — door camera only; NEVER attach an unrelated frame to a room alert or stale missed ring!)
        if (!isRoomEvent && spec.normalizedKind != "doorbell_missed") {
            val freshBytes = LocalMediaStore.latestFrameJpeg
            if (freshBytes != null && System.currentTimeMillis() - LocalMediaStore.latestFrameAtMs <= 90_000L) {
                accept(LocalMediaStore.decodeSampledBitmap(freshBytes, 960))?.let { return it }
            }
        }

        // 7) Recent encrypted snapshot on disk (<= 90s old), strictly scoped to matching camera source (door vs room)!
        val allowRecentDiskFallback = isRoomEvent || spec.normalizedKind in setOf(
            "motion", "person_detected", "vehicle", "face_known", "face_unknown",
            "door_open", "door_close", "doorbell_ring", "night_watch_start"
        ) || spec.normalizedKind.startsWith("suspicious")
        if (allowRecentDiskFallback) {
            val nowSec = System.currentTimeMillis() / 1_000L
            val recentSnapUrl = runCatching {
                LocalMediaStore.getEvents(appCtx)
                    .asSequence()
                    .filter { !it.snapshotUrl.isNullOrBlank() && it.kind.startsWith("room_") == isRoomEvent }
                    .firstOrNull { ev ->
                        val sec = TimeFormatters.resolveEpochSec(0L, ev.timestamp)
                        sec > 0L && kotlin.math.abs(nowSec - sec) <= 90L
                    }
                    ?.snapshotUrl
            }.getOrNull()
            if (!recentSnapUrl.isNullOrBlank()) {
                accept(LocalMediaStore.loadLocalBitmap(appCtx, recentSnapUrl, 960))?.let { return it }
            }
        }

        return null
    }

    private fun makeCenterSquareIcon(src: Bitmap, sizePx: Int): Bitmap? {
        return runCatching {
            val side = minOf(src.width, src.height).coerceAtLeast(1)
            val left = (src.width - side) / 2
            val top = (src.height - side) / 2
            val cropped = Bitmap.createBitmap(src, left, top, side, side)
            if (side == sizePx) {
                if (cropped === src) cropped.copy(cropped.config ?: Bitmap.Config.ARGB_8888, false) else cropped
            } else {
                val scaled = Bitmap.createScaledBitmap(cropped, sizePx, sizePx, true)
                if (scaled !== cropped && cropped !== src) cropped.recycle()
                scaled
            }
        }.getOrNull()
    }

    internal fun buildSyntheticPreviewJpegBytes(): ByteArray {
        val w = 960
        val h = 540
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, w.toFloat(), h.toFloat(),
                intArrayOf(0xFF0A141E.toInt(), 0xFF0E2A26.toInt(), 0xFF0B111C.toInt()),
                null,
                Shader.TileMode.CLAMP
            )
        }
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bgPaint)

        // Subtle surveillance grid
        val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x1A94A3B8
            strokeWidth = 1.5f
        }
        for (gx in 1..5) c.drawLine(w * gx / 6f, 0f, w * gx / 6f, h.toFloat(), gridPaint)
        for (gy in 1..3) c.drawLine(0f, h * gy / 4f, w.toFloat(), h * gy / 4f, gridPaint)

        // Recognized person silhouette + emerald AI bounding box
        val boxRect = RectF(340f, 92f, 620f, 405f)
        val boxFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x2210B981
            style = Paint.Style.FILL
        }
        val boxStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF10B981.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 5f
        }
        c.drawRoundRect(boxRect, 26f, 26f, boxFill)
        c.drawRoundRect(boxRect, 26f, 26f, boxStroke)

        val personPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFD1FAE5.toInt()
            style = Paint.Style.FILL
        }
        c.drawCircle(480f, 195f, 48f, personPaint)
        c.drawArc(RectF(392f, 258f, 568f, 415f), 180f, 180f, true, personPaint)

        // Top-right LIVE badge pill
        val badgeRect = RectF(w - 255f, 28f, w - 28f, 82f)
        val badgeBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC059669.toInt() }
        c.drawRoundRect(badgeRect, 27f, 27f, badgeBg)
        val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        c.drawText("كاميرا الباب الذكية", badgeRect.centerX(), badgeRect.centerY() + 9f, badgeText)

        // Bottom recognition overlay banner
        val bannerRect = RectF(44f, h - 102f, w - 44f, h - 28f)
        val bannerBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xD90F172A.toInt() }
        c.drawRoundRect(bannerRect, 22f, 22f, bannerBg)
        val bannerText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFF8FAFC.toInt()
            textSize = 30f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        c.drawText("تم التعرف على: زائر تجريبي (عائلة)  •  تطابق 96%", bannerRect.centerX(), bannerRect.centerY() + 10f, bannerText)

        val out = java.io.ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 88, out)
        bmp.recycle()
        return out.toByteArray()
    }

    /**
     * Posts or updates in-place an incoming doorbell `NotificationCompat.CallStyle.forIncomingCall`
     * notification on `CH_DOORBELL_CALL`:
     * - Appears as a crisp floating incoming-call banner above active apps when unlocked.
     * - Automatically launches `DoorbellCallActivity` full-screen over lockscreen when locked/off;
     *   when `allowFullScreen == true`, `setFullScreenIntent` stays attached so Android 14–16 NMS
     *   validates `CallStyle` and natively degrades to the floating banner (`FLAG_FSI_REQUESTED_BUT_DENIED`)
     *   if the user has not granted full-screen access.
     * - All PendingIntents use explicit component targets + `PendingIntent.FLAG_IMMUTABLE`; Answer
     *   targets `MainActivity` directly (zero trampoline violations on Android 12+).
     */
    fun postIncomingDoorbellCallNotification(
        ctx: Context,
        ringing: DoorbellCallState.Ringing,
        allowFullScreen: Boolean,
        callerAvatar: Bitmap? = null,
        silentUpdate: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val appCtx = ctx.applicationContext
        if (!hasNotificationPermission(appCtx)) return false
        ensureChannels(appCtx)
        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false

        val plan = DoorbellCallNotificationPolicy.computePlan(
            allowFullScreen = allowFullScreen,
            muted = ringing.muted,
            silentUpdate = silentUpdate,
            startedAtMs = ringing.startedAtMs,
            timeoutSeconds = ringing.timeoutSeconds,
            nowMs = nowMs
        )
        if (plan.expired) {
            cancelIncomingDoorbellCallNotification(appCtx)
            return false
        }

        val callerTitle = when {
            ringing.isKnown && !ringing.visitorName.isNullOrBlank() -> {
                val rolePart = ringing.visitorRole?.trim()?.takeIf { it.isNotEmpty() }?.let { " • $it" }.orEmpty()
                "${ringing.visitorName.trim()}$rolePart"
            }
            !ringing.photoLoading && !ringing.visitorName.isNullOrBlank() -> ringing.visitorName.trim()
            !ringing.photoLoading -> "زائر أمام الباب"
            else -> "جرس الباب الذكي"
        }

        // Downscale avatar to <= 256x256 square to prevent Binder TransactionTooLargeException
        val safeAvatar = callerAvatar?.takeIf { !it.isRecycled }?.let { bmp ->
            runCatching { makeCenterSquareIcon(bmp, 256) }.getOrNull()
        }

        val callerPerson = Person.Builder()
            .setName(callerTitle)
            .setImportant(true)
            .apply {
                if (safeAvatar != null && !safeAvatar.isRecycled) {
                    setIcon(IconCompat.createWithBitmap(safeAvatar))
                }
            }
            .build()

        val fullScreenIntent = Intent(appCtx, DoorbellCallActivity::class.java).apply {
            action = IntentSecurityPolicy.ACTION_SHOW_DOORBELL_CALL
            putExtra(NotificationChannelIds.EXTRA_DOORBELL_CALL_ID, ringing.callId)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_NO_USER_ACTION
            )
        }
        val fullScreenPi = PendingIntent.getActivity(
            appCtx,
            NotificationChannelIds.DOORBELL_CALL_NOTIF_ID * 10 + 1,
            fullScreenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Direct Activity PendingIntent for Answer (trampoline-free on Android 12–15, mic ALWAYS starts muted!)
        val answerIntent = Intent(appCtx, MainActivity::class.java).apply {
            action = IntentSecurityPolicy.ACTION_ANSWER_DOORBELL_CALL
            putExtra(NotificationChannelIds.EXTRA_DOORBELL_CALL_ID, ringing.callId)
            putExtra(NotificationChannelIds.EXTRA_START_MIC_MUTED, DoorbellCallEngine.ANSWER_STARTS_MIC_MUTED)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
        }
        val answerPi = PendingIntent.getActivity(
            appCtx,
            NotificationChannelIds.DOORBELL_CALL_NOTIF_ID * 10 + 2,
            answerIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Explicit non-exported receiver PendingIntents for Decline, Dismiss & Mute
        val declineIntent = Intent(appCtx, DoorbellCallActionReceiver::class.java).apply {
            action = DoorbellCallActionReceiver.ACTION_DECLINE
            putExtra(NotificationChannelIds.EXTRA_DOORBELL_CALL_ID, ringing.callId)
        }
        val declinePi = PendingIntent.getBroadcast(
            appCtx,
            NotificationChannelIds.DOORBELL_CALL_NOTIF_ID * 10 + 3,
            declineIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val dismissIntent = Intent(appCtx, DoorbellCallActionReceiver::class.java).apply {
            action = DoorbellCallActionReceiver.ACTION_DISMISS
            putExtra(NotificationChannelIds.EXTRA_DOORBELL_CALL_ID, ringing.callId)
        }
        val dismissPi = PendingIntent.getBroadcast(
            appCtx,
            NotificationChannelIds.DOORBELL_CALL_NOTIF_ID * 10 + 4,
            dismissIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val muteIntent = Intent(appCtx, DoorbellCallActionReceiver::class.java).apply {
            action = DoorbellCallActionReceiver.ACTION_MUTE
            putExtra(NotificationChannelIds.EXTRA_DOORBELL_CALL_ID, ringing.callId)
        }
        val mutePi = PendingIntent.getBroadcast(
            appCtx,
            NotificationChannelIds.DOORBELL_CALL_NOTIF_ID * 10 + 5,
            muteIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val sourceText = DoorbellCallEngine.sourceArabicLabel(ringing.source)
        val contentSubtitle = when {
            ringing.muted -> "الرنين مكتوم • جرس الباب ($sourceText)"
            ringing.isKnown -> "جرس الباب يرن الآن • $sourceText"
            ringing.photoLoading -> "جاري التقاط صورة الزائر... • $sourceText"
            else -> "زائر عند الباب الآن • $sourceText"
        }

        fun buildBaseNotification(useCallStyle: Boolean): Notification {
            val builder = NotificationCompat.Builder(appCtx, NotificationChannelIds.CH_DOORBELL_CALL)
                .setSmallIcon(R.drawable.ic_notif_bell)
                .setContentTitle(callerTitle)
                .setContentText(contentSubtitle)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setAutoCancel(false)
                .setTimeoutAfter(plan.remainingTimeoutMs)
                .setColor(if (ringing.isKnown) 0xFF059669.toInt() else 0xFFD97706.toInt())
                .setContentIntent(fullScreenPi)
                .setDeleteIntent(dismissPi)
                .setOnlyAlertOnce(plan.onlyAlertOnce)
                .setSilent(plan.silent)

            if (plan.silent) {
                builder.setSound(null)
                builder.setVibrate(null)
            }

            if (useCallStyle) {
                val callStyle = NotificationCompat.CallStyle.forIncomingCall(callerPerson, declinePi, answerPi)
                    .setIsVideo(true)
                    .setAnswerButtonColorHint(0xFF059669.toInt())
                    .setDeclineButtonColorHint(0xFFDC2626.toInt())
                builder.setStyle(callStyle)
                val rawMuteLabel = if (ringing.muted) "صوت" else "كتم"
                val isNightMode = (appCtx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                    Configuration.UI_MODE_NIGHT_YES
                val muteActionColor = DoorbellCallEngine.resolveCallStyleMuteActionTextColor(
                    manufacturer = Build.MANUFACTURER.orEmpty(),
                    isNightMode = isNightMode
                )
                val styledMuteTitle = SpannableString(rawMuteLabel).apply {
                    setSpan(ForegroundColorSpan(muteActionColor), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    setSpan(StyleSpan(Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                val tintedMuteIcon = IconCompat.createWithResource(appCtx, R.drawable.ic_notif_bell).apply {
                    setTint(muteActionColor)
                }
                builder.addAction(
                    NotificationCompat.Action.Builder(
                        tintedMuteIcon,
                        styledMuteTitle,
                        mutePi
                    ).build()
                )
                if (plan.attachFullScreenIntent) {
                    builder.setFullScreenIntent(fullScreenPi, true)
                }
            } else {
                if (safeAvatar != null && !safeAvatar.isRecycled) {
                    builder.setLargeIcon(safeAvatar)
                }
                val fullPhoto = callerAvatar?.takeIf { !it.isRecycled }
                if (fullPhoto != null) {
                    val picStyle = NotificationCompat.BigPictureStyle()
                        .bigPicture(fullPhoto)
                        .bigLargeIcon(null as Bitmap?)
                        .setBigContentTitle(callerTitle)
                        .setSummaryText(contentSubtitle)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        picStyle.showBigPictureWhenCollapsed(true)
                    }
                    builder.setStyle(picStyle)
                }
                builder.addAction(R.drawable.ic_notif_camera, "الرد", answerPi)
                builder.addAction(R.drawable.ic_notif_bell, "رفض", declinePi)
                builder.addAction(
                    R.drawable.ic_notif_bell,
                    if (ringing.muted) "إلغاء الكتم" else "كتم",
                    mutePi
                )
            }

            val notif = builder.build()
            if (plan.insistent) {
                notif.flags = notif.flags or Notification.FLAG_INSISTENT
            }
            return notif
        }

        return try {
            val postedPrimary = runCatching {
                nm.notify(NotificationChannelIds.DOORBELL_CALL_NOTIF_ID, buildBaseNotification(useCallStyle = plan.useCallStyle))
                true
            }.getOrDefault(false)

            if (postedPrimary) {
                true
            } else if (plan.useCallStyle) {
                // Automatic fallback to high-priority heads-up call notification if CallStyle is ever rejected by OEM/NMS
                runCatching {
                    nm.notify(NotificationChannelIds.DOORBELL_CALL_NOTIF_ID, buildBaseNotification(useCallStyle = false))
                    true
                }.getOrDefault(false)
            } else {
                false
            }
        } finally {
            if (safeAvatar != null && safeAvatar !== callerAvatar && !safeAvatar.isRecycled) {
                runCatching { safeAvatar.recycle() }
            }
        }
    }

    fun cancelIncomingDoorbellCallNotification(ctx: Context) {
        HapticVibrationEngine.stopDoorbellCallRinging(ctx)
        runCatching {
            val nm = ctx.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(NotificationChannelIds.DOORBELL_CALL_NOTIF_ID)
            nm?.cancel(NotificationChannelIds.DOORBELL_LIVE_NOTIF_ID)
        }
    }

    /**
     * Posts a clean Arabic notification when a newer GitHub Release is detected.
     * Deduplicates per release tag so users are notified at most once per version, and opens
     * Settings -> Updates directly via an explicit `PendingIntent.FLAG_IMMUTABLE`.
     */
    fun notifyAppUpdateAvailable(ctx: Context, release: ReleaseInfo, force: Boolean = false) {
        val appCtx = ctx.applicationContext
        if (!hasNotificationPermission(appCtx)) return
        if (!force && AppUpdateDownloader.getLastNotifiedTag(appCtx) == release.tagName) return
        ensureChannels(appCtx)
        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val verLabel = AppUpdateEngine.normalizeVersionLabel(release.tagName)
        val sizePart = release.selectedAsset?.sizeBytes?.takeIf { it > 0L }?.let { " • ${AppUpdateEngine.formatBytes(it)}" }.orEmpty()
        val firstChange = release.changelogItems.firstOrNull().orEmpty()
        val shortText = if (firstChange.isNotEmpty()) "$firstChange$sizePart" else "اضغط لفتح التحديثات وتثبيت $verLabel$sizePart"
        val expandedText = buildString {
            append("يتوفر الإصدار $verLabel للتثبيت المباشر من المستودع الرسمي$sizePart.")
            if (release.changelogItems.isNotEmpty()) {
                append('\n')
                release.changelogItems.take(4).forEach { item ->
                    append("• ").append(item).append('\n')
                }
            }
        }.trim()
        val openUpdatesPi = buildNavPendingIntent(appCtx, NotificationChannelIds.UPDATE_NOTIF_ID * 10 + 1, NotificationNavTarget.SETTINGS_UPDATES)
        val notif = NotificationCompat.Builder(appCtx, NotificationChannelIds.CH_UPDATES)
            .setSmallIcon(R.drawable.ic_notif_shield)
            .setContentTitle("يتوفر تحديث جديد ($verLabel)")
            .setContentText(shortText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(expandedText))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setContentIntent(openUpdatesPi)
            .addAction(0, "فتح التحديثات", openUpdatesPi)
            .build()
        runCatching {
            nm.notify(NotificationChannelIds.UPDATE_NOTIF_ID, notif)
            AppUpdateDownloader.markTagNotified(appCtx, release.tagName)
        }
    }

    /**
     * Posts ONE calm, non-ringing notification summarizing missed doorbell rings discovered after
     * coming back online (never replays them as live ringing CallStyle alerts!).
     */
    fun postOfflineMissedDoorbellSummaryNotification(
        ctx: Context,
        cfg: ServerConfig,
        missedEvents: List<DoorEventItem>
    ) {
        if (missedEvents.isEmpty()) return
        val appCtx = ctx.applicationContext
        if (cfg.resolvedDeviceRole() == DeviceRole.CAMERA_NODE) return
        val sorted = missedEvents.sortedByDescending { TimeFormatters.resolveEpochSec(0L, it.timestamp) }
        val latest = sorted.first()
        val latestEpochSec = TimeFormatters.resolveEpochSec(0L, latest.timestamp)
        val latestTimeAr = if (latestEpochSec > 0L) TimeFormatters.format12HourShort(latest.timestamp, latestEpochSec) else ""
        val firstWithPhoto = sorted.firstOrNull { !it.snapshotUrl.isNullOrBlank() }

        if (sorted.size == 1) {
            val who = latest.personName?.trim()?.takeIf { it.isNotEmpty() }
            val title = if (who != null) "رنة جرس فائتة — $who" else "رنة جرس فائتة"
            val details = if (who != null) "فاتت أثناء عدم الاتصال • $who" else "فاتت أثناء عدم الاتصال"
            dispatchSync(
                ctx = appCtx,
                payload = NotificationEventPayload(
                    kind = "doorbell_missed",
                    severity = "warning",
                    title = title,
                    details = details,
                    personName = who,
                    personRole = latest.personRole,
                    snapshotUrl = latest.snapshotUrl,
                    timestampText = latestTimeAr,
                    epochSec = latestEpochSec
                ),
                cfgOverride = cfg,
                bypassCooldown = true
            )
            return
        }

        val count = sorted.size
        val knownNames = sorted.mapNotNull { it.personName?.trim()?.takeIf { n -> n.isNotEmpty() } }.distinct().take(2)
        val summaryDetails = buildString {
            append("فاتتك $count رنات جرس أثناء عدم الاتصال")
            if (knownNames.isNotEmpty()) {
                append(" • ").append(knownNames.joinToString("، "))
            }
        }
        dispatchSync(
            ctx = appCtx,
            payload = NotificationEventPayload(
                kind = "doorbell_missed",
                severity = "warning",
                title = "$count رنات جرس فائتة",
                details = summaryDetails,
                snapshotUrl = firstWithPhoto?.snapshotUrl,
                timestampText = latestTimeAr,
                epochSec = latestEpochSec
            ),
            cfgOverride = cfg,
            bypassCooldown = true
        )
    }

    private fun buildNavPendingIntent(
        appCtx: Context,
        requestCode: Int,
        target: NotificationNavTarget
    ): PendingIntent {
        val intent = Intent(appCtx, MainActivity::class.java).apply {
            action = "com.example.smartdoorcam.ACTION_OPEN_FROM_NOTIFICATION_${target.name}"
            putExtra(NotificationChannelIds.EXTRA_NAV_PAGE, target.pageKey)
            if (target.securityTabKey != null) {
                putExtra(NotificationChannelIds.EXTRA_NAV_SECURITY_TAB, target.securityTabKey)
            }
            if (target.settingsTabKey != null) {
                putExtra(NotificationChannelIds.EXTRA_NAV_SETTINGS_TAB, target.settingsTabKey)
            }
            if (target.eventsCategoryKey != null) {
                putExtra(NotificationChannelIds.EXTRA_NAV_EVENTS_CATEGORY, target.eventsCategoryKey)
            }
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
        }
        return PendingIntent.getActivity(
            appCtx,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun resolveSmallIconRes(iconKey: String): Int = when (iconKey) {
        "bell" -> R.drawable.ic_notif_bell
        "person" -> R.drawable.ic_notif_person
        "moon" -> R.drawable.ic_notif_moon
        "camera" -> R.drawable.ic_notif_camera
        else -> R.drawable.ic_notif_shield
    }

    private fun resolveActionIconRes(target: NotificationNavTarget): Int = when (target) {
        NotificationNavTarget.LIVE -> R.drawable.ic_notif_camera
        NotificationNavTarget.RECORDINGS -> R.drawable.ic_notif_camera
        NotificationNavTarget.EVENTS -> R.drawable.ic_notif_bell
        else -> R.drawable.ic_notif_shield
    }

    private fun nextNotificationId(): Int {
        val id = notifIdSeq.incrementAndGet()
        if (id > 900_000) notifIdSeq.set(3000)
        return id
    }
}
