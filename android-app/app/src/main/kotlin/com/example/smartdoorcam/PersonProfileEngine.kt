package com.example.smartdoorcam

import androidx.compose.runtime.Immutable
import java.util.Calendar
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pure JVM-testable data models, visit analytics engine, and smart adaptive learning policy
 * powering SmartDoorCam's Person Profiles, unlimited encrypted training samples, and cross-tab linking.
 */

@Immutable
data class FaceSampleRecord(
    val sampleId: String,
    val imageFile: String?,
    val imageUrl: String?,
    val embedding: FloatArray,
    val qualityScore: Float,
    val createdAt: String,
    val createdAtMs: Long,
    val source: String = SOURCE_GALLERY,
    val isUserVerified: Boolean = false,
    val sourceEventId: String? = null,
    val sourceMediaUrl: String? = null
) {
    companion object {
        const val SOURCE_GALLERY = "gallery"
        const val SOURCE_AUTO_LEARN = "auto_learn"
        const val SOURCE_SUGGESTION = "suggestion"
        const val SOURCE_EVENT = "event"
        const val SOURCE_IMPORTED = "imported"
        const val SOURCE_LIVE = "live"
        const val SOURCE_CORRECTION = "user_correction"

        fun arabicSourceLabel(source: String): String = when (source.trim().lowercase(Locale.US)) {
            SOURCE_CORRECTION -> "تصحيح مؤكد"
            SOURCE_AUTO_LEARN -> "تعلم تلقائي"
            SOURCE_SUGGESTION -> "اقتراح ذكي"
            SOURCE_EVENT -> "لقطة حدث"
            SOURCE_IMPORTED -> "مستوردة"
            SOURCE_LIVE -> "كاميرا مباشرة"
            else -> "معرض الصور"
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FaceSampleRecord) return false
        return sampleId == other.sampleId &&
            imageFile == other.imageFile &&
            imageUrl == other.imageUrl &&
            qualityScore == other.qualityScore &&
            createdAt == other.createdAt &&
            createdAtMs == other.createdAtMs &&
            source == other.source &&
            isUserVerified == other.isUserVerified &&
            sourceEventId == other.sourceEventId &&
            sourceMediaUrl == other.sourceMediaUrl
    }

    override fun hashCode(): Int {
        var r = sampleId.hashCode()
        r = 31 * r + (imageUrl?.hashCode() ?: 0)
        r = 31 * r + createdAtMs.hashCode()
        r = 31 * r + isUserVerified.hashCode()
        return r
    }
}

/**
 * Encrypted hard-negative record created whenever a user corrects a misattribution (wrongFaceId -> correctFaceId).
 * Used by FaceRecognitionMath to apply a contrastive separation margin against wrongFaceId on similar poses.
 */
data class FaceContrastiveNegative(
    val wrongFaceId: String,
    val correctFaceId: String,
    val embedding: FloatArray,
    val createdAtMs: Long
)

@Immutable
data class FaceAttributionCorrectionResult(
    val ok: Boolean,
    val message: String,
    val targetFaceId: String? = null,
    val targetFaceName: String? = null,
    val targetFaceRole: String? = null,
    val createdNewPerson: Boolean = false,
    val unlearnedWrongSamples: Int = 0,
    val dismissedWrongSuggestions: Int = 0,
    val updatedEventCount: Int = 0,
    val verifiedSampleAdded: Boolean = false,
    val newSampleCount: Int = 0,
    val newLearningPercent: Int = 0
)

/**
 * Pure JVM-testable rules for Active Face Attribution Correction:
 * - Surgical unlearning of misattributed auto-learned/suggested samples from the wrong profile
 * - Atomic event re-attribution (updates title, details, faceId, personName, personRole, clears stale suggestions)
 */
object ActiveCorrectionPolicy {
    const val UNLEARN_EMBEDDING_COSINE = 0.90f
    const val DISMISS_SUGGESTION_COSINE = 0.88f

    fun shouldUnlearnSampleFromWrongPerson(
        sample: FaceSampleRecord,
        eventId: String?,
        mediaUrls: Set<String>,
        extractedEmbedding: FloatArray?
    ): Boolean {
        // Never silently remove a sample the user explicitly verified as belonging to that person via gallery/correction
        // unless it was explicitly linked to this exact misattributed event or media URL!
        val linkedByEvent = !eventId.isNullOrBlank() && sample.sourceEventId == eventId
        val linkedByMedia = !sample.sourceMediaUrl.isNullOrBlank() &&
            mediaUrls.contains(sample.sourceMediaUrl.substringBefore('?').trim())
        if (linkedByEvent || linkedByMedia) return true

        val src = sample.source.trim().lowercase(Locale.US)
        val isAutoOrEventSource = src == FaceSampleRecord.SOURCE_AUTO_LEARN ||
            src == FaceSampleRecord.SOURCE_SUGGESTION ||
            src == FaceSampleRecord.SOURCE_EVENT
        if (!isAutoOrEventSource || sample.isUserVerified) return false
        if (extractedEmbedding != null && extractedEmbedding.size == 128 && sample.embedding.size == 128) {
            val cos = FaceTransferEngine.cosineSimilarityPure(sample.embedding, extractedEmbedding)
            if (cos >= UNLEARN_EMBEDDING_COSINE) return true
        }
        return false
    }

    /**
     * Re-attributes matching event(s) (by eventId or shared snapshot/video URL) from a misattributed or unknown
     * identity onto the verified target person so EventsPage AND PersonVisitStats update instantaneously.
     */
    fun reattributeEventsPure(
        events: List<DoorEventItem>,
        eventId: String?,
        mediaUrls: Set<String>,
        targetFaceId: String,
        targetName: String,
        targetRole: String
    ): Pair<List<DoorEventItem>, Int> {
        val cleanName = stripEmojis(targetName).trim()
        val cleanRole = stripEmojis(targetRole).trim().ifBlank { "عائلة" }
        val normUrls = mediaUrls.map { it.substringBefore('?').trim() }.filter { it.isNotBlank() }.toSet()
        val roleSuffix = if (cleanRole.isNotBlank()) " ($cleanRole)" else ""
        var updatedCount = 0
        val out = events.map { ev ->
            val matchId = !eventId.isNullOrBlank() && ev.id == eventId
            val evSnap = ev.snapshotUrl?.substringBefore('?')?.trim()
            val evVid = ev.videoUrl?.substringBefore('?')?.trim()
            val matchUrl = (evSnap != null && evSnap in normUrls) || (evVid != null && evVid in normUrls)
            if (matchId || matchUrl) {
                updatedCount++
                val isFaceOrUnknown = ev.kind == "face_known" ||
                    ev.kind == "face_unknown" ||
                    ev.kind == "person_detected" ||
                    ev.kind == "motion"
                ev.copy(
                    kind = if (isFaceOrUnknown) "face_known" else ev.kind,
                    severity = if (ev.kind == "face_unknown" || ev.kind == "person_detected") "info" else ev.severity,
                    title = if (isFaceOrUnknown) "تم التعرف على: $cleanName$roleSuffix" else ev.title,
                    details = if (isFaceOrUnknown) {
                        "تم تصحيح الهوية إلى $cleanName$roleSuffix • تم تعزيز التعلم النشط"
                    } else {
                        "${ev.details.substringBefore(" • تم تصحيح")} • تم تصحيح الهوية إلى $cleanName"
                    },
                    faceId = targetFaceId,
                    personName = cleanName,
                    personRole = cleanRole,
                    suggestionId = null
                )
            } else {
                ev
            }
        }
        return out to updatedCount
    }
}

@Immutable
data class FaceLearningSuggestion(
    val id: String,
    val faceId: String,
    val personName: String,
    val personRole: String,
    val imageFile: String,
    val imageUrl: String,
    val embedding: FloatArray,
    val qualityScore: Float,
    val matchScore: Float,
    val eventId: String? = null,
    val createdAt: String,
    val createdAtMs: Long
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FaceLearningSuggestion) return false
        return id == other.id &&
            faceId == other.faceId &&
            imageUrl == other.imageUrl &&
            eventId == other.eventId &&
            createdAtMs == other.createdAtMs
    }

    override fun hashCode(): Int {
        var r = id.hashCode()
        r = 31 * r + faceId.hashCode()
        r = 31 * r + createdAtMs.hashCode()
        return r
    }
}

@Immutable
data class MediaPersonTag(
    val faceId: String,
    val personName: String,
    val personRole: String,
    val taggedAtMs: Long = 0L
)

enum class PeakTimePeriod(val arabicLabel: String, val rangeHint: String) {
    MORNING("صباحاً", "6 ص – 12 م"),
    AFTERNOON("ظهراً", "12 م – 5 م"),
    EVENING("مساءً", "5 م – 10 م"),
    NIGHT("ليلاً", "10 م – 6 ص"),
    NONE("—", "لا توجد بيانات")
}

@Immutable
data class WeekdayVisitCount(
    val calendarDayOfWeek: Int,
    val shortLabel: String,
    val fullLabel: String,
    val count: Int,
    val fractionOfMax: Float
)

@Immutable
data class PersonVisitStats(
    val totalVisits: Int = 0,
    val lastVisitTimestamp: String? = null,
    val lastVisitEpochSec: Long = 0L,
    val lastVisitFormatted12h: String = "لا توجد زيارات بعد",
    val lastVisitRelative: String = "—",
    val firstVisitTimestamp: String? = null,
    val firstVisitEpochSec: Long = 0L,
    val firstVisitFormatted12h: String = "—",
    val avgVisitsPerWeek: Float = 0f,
    val avgVisitsPerDay: Float = 0f,
    val visitRateLabel: String = "لا توجد زيارات بعد",
    val weekdayBreakdown: List<WeekdayVisitCount> = emptyList(),
    val topWeekdaysLabel: String = "—",
    val peakPeriod: PeakTimePeriod = PeakTimePeriod.NONE,
    val peakPeriodCount: Int = 0,
    val periodCounts: Map<PeakTimePeriod, Int> = emptyMap(),
    val relatedEvents: List<DoorEventItem> = emptyList()
)

@Immutable
data class PersonProfileData(
    val face: FaceItem,
    val samples: List<FaceSampleRecord>,
    val suggestions: List<FaceLearningSuggestion>,
    val stats: PersonVisitStats
)

object PersonAnalyticsEngine {

    private val ARABIC_WEEKDAYS = listOf(
        Triple(Calendar.SATURDAY, "سبت", "السبت"),
        Triple(Calendar.SUNDAY, "أحد", "الأحد"),
        Triple(Calendar.MONDAY, "إثنين", "الإثنين"),
        Triple(Calendar.TUESDAY, "ثلاثاء", "الثلاثاء"),
        Triple(Calendar.WEDNESDAY, "أربعاء", "الأربعاء"),
        Triple(Calendar.THURSDAY, "خميس", "الخميس"),
        Triple(Calendar.FRIDAY, "جمعة", "الجمعة")
    )

    /** Extracts a person's display name from a known-face DoorEventItem (direct field or legacy Arabic title). */
    fun extractPersonNameFromEvent(event: DoorEventItem): String? {
        event.personName?.trim()?.takeIf { it.isNotBlank() }?.let { return it }
        if (event.kind != "face_known") return null
        val t = event.title.trim()
        val afterColon = when {
            t.contains(":") -> t.substringAfter(":").trim()
            else -> t
        }
        val withoutRole = if (afterColon.contains("(")) {
            afterColon.substringBefore("(").trim()
        } else {
            afterColon
        }
        return withoutRole.takeIf { it.isNotBlank() }
    }

    /** Resolves which active FaceItem an event belongs to (exact faceId first, then normalized name). */
    fun resolveFaceForEvent(event: DoorEventItem, faces: List<FaceItem>): FaceItem? {
        if (faces.isEmpty()) return null
        val fid = event.faceId?.trim()?.takeIf { it.isNotBlank() }
        if (fid != null) {
            faces.firstOrNull { it.id == fid }?.let { return it }
        }
        if (event.kind != "face_known") return null
        val rawName = extractPersonNameFromEvent(event) ?: return null
        val norm = FaceTransferEngine.normalizePersonName(rawName)
        if (norm.isBlank()) return null
        return faces.firstOrNull { FaceTransferEngine.normalizePersonName(it.name) == norm }
    }

    fun matchesPerson(event: DoorEventItem, faceId: String, personName: String): Boolean {
        val evFaceId = event.faceId?.trim()
        if (!evFaceId.isNullOrBlank() && evFaceId == faceId) return true
        if (event.kind != "face_known") return false
        val extracted = extractPersonNameFromEvent(event) ?: return false
        val normTarget = FaceTransferEngine.normalizePersonName(personName)
        if (normTarget.isBlank()) return false
        return FaceTransferEngine.normalizePersonName(extracted) == normTarget
    }

    fun classifyTimePeriod(hour24: Int): PeakTimePeriod = when (hour24) {
        in 6..11 -> PeakTimePeriod.MORNING
        in 12..16 -> PeakTimePeriod.AFTERNOON
        in 17..21 -> PeakTimePeriod.EVENING
        in 0..23 -> PeakTimePeriod.NIGHT
        else -> PeakTimePeriod.NONE
    }

    /**
     * Computes complete visit statistics for a person purely on JVM (zero Android dependencies!).
     * Safe to run on Dispatchers.Default for thousands of events in < 1 ms.
     */
    fun computeVisitStats(
        faceId: String,
        personName: String,
        events: List<DoorEventItem>,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L
    ): PersonVisitStats {
        val matched = ArrayList<Pair<DoorEventItem, Long>>()
        for (ev in events) {
            if (matchesPerson(ev, faceId, personName)) {
                val ep = TimeFormatters.resolveEpochSec(0L, ev.timestamp)
                matched.add(ev to ep)
            }
        }
        val emptyDays = ARABIC_WEEKDAYS.map { (calDay, shortLbl, fullLbl) ->
            WeekdayVisitCount(calDay, shortLbl, fullLbl, 0, 0f)
        }
        if (matched.isEmpty()) {
            return PersonVisitStats(
                totalVisits = 0,
                weekdayBreakdown = emptyDays,
                periodCounts = mapOf(
                    PeakTimePeriod.MORNING to 0,
                    PeakTimePeriod.AFTERNOON to 0,
                    PeakTimePeriod.EVENING to 0,
                    PeakTimePeriod.NIGHT to 0
                )
            )
        }

        // Sort newest-first
        matched.sortByDescending { it.second }
        val sortedEvents = matched.map { it.first }
        val total = matched.size
        val latest = matched.first()
        val earliest = matched.last()

        val dayCounts = HashMap<Int, Int>(7)
        val periodCounts = LinkedHashMap<PeakTimePeriod, Int>(4).apply {
            put(PeakTimePeriod.MORNING, 0)
            put(PeakTimePeriod.AFTERNOON, 0)
            put(PeakTimePeriod.EVENING, 0)
            put(PeakTimePeriod.NIGHT, 0)
        }

        val cal = Calendar.getInstance()
        for ((_, ep) in matched) {
            if (ep <= 0L) continue
            cal.timeInMillis = ep * 1000L
            val dow = cal.get(Calendar.DAY_OF_WEEK)
            dayCounts[dow] = (dayCounts[dow] ?: 0) + 1
            val hour = cal.get(Calendar.HOUR_OF_DAY)
            val period = classifyTimePeriod(hour)
            if (period != PeakTimePeriod.NONE) {
                periodCounts[period] = (periodCounts[period] ?: 0) + 1
            }
        }

        val maxDayCount = dayCounts.values.maxOrNull() ?: 0
        val weekdayBreakdown = ARABIC_WEEKDAYS.map { (calDay, shortLbl, fullLbl) ->
            val c = dayCounts[calDay] ?: 0
            val frac = if (maxDayCount > 0) (c.toFloat() / maxDayCount.toFloat()).coerceIn(0f, 1f) else 0f
            WeekdayVisitCount(calDay, shortLbl, fullLbl, c, frac)
        }

        val topDays = weekdayBreakdown
            .filter { it.count > 0 && it.count == maxDayCount }
            .map { it.fullLabel }
        val topWeekdaysLabel = when {
            topDays.isEmpty() -> "—"
            topDays.size == 1 -> topDays.first()
            topDays.size == 2 -> "${topDays[0]} و${topDays[1]}"
            else -> topDays.take(2).joinToString("، ") + " (+${topDays.size - 2})"
        }

        val peakEntry = periodCounts.entries.maxByOrNull { it.value }
        val peakPeriod = if (peakEntry != null && peakEntry.value > 0) peakEntry.key else PeakTimePeriod.NONE
        val peakPeriodCount = peakEntry?.value ?: 0

        val refEndEpoch = max(nowEpochSec, latest.second)
        val spanSec = if (earliest.second > 0L && refEndEpoch >= earliest.second) {
            (refEndEpoch - earliest.second).coerceAtLeast(86_400L)
        } else {
            86_400L
        }
        val spanDays = (spanSec.toFloat() / 86_400f).coerceAtLeast(1f)
        val spanWeeks = (spanDays / 7f).coerceAtLeast(1f)
        val avgPerDay = total.toFloat() / spanDays
        val avgPerWeek = total.toFloat() / spanWeeks

        val visitRateLabel = when {
            total == 1 -> "زيارة واحدة مسجلة"
            avgPerDay >= 1.0f -> String.format(Locale.US, "%.1f زيارة / يوم", avgPerDay)
            else -> String.format(Locale.US, "%.1f زيارة / أسبوع", avgPerWeek)
        }

        val lastFormatted = TimeFormatters.format12HourFull(latest.first.timestamp, latest.second)
        val lastRel = TimeFormatters.formatArabicRelativeTime(latest.second, nowEpochSec)
        val firstFormatted = TimeFormatters.format12HourFull(earliest.first.timestamp, earliest.second)

        return PersonVisitStats(
            totalVisits = total,
            lastVisitTimestamp = latest.first.timestamp,
            lastVisitEpochSec = latest.second,
            lastVisitFormatted12h = lastFormatted,
            lastVisitRelative = lastRel,
            firstVisitTimestamp = earliest.first.timestamp,
            firstVisitEpochSec = earliest.second,
            firstVisitFormatted12h = firstFormatted,
            avgVisitsPerWeek = (avgPerWeek * 10f).roundToInt() / 10f,
            avgVisitsPerDay = (avgPerDay * 10f).roundToInt() / 10f,
            visitRateLabel = visitRateLabel,
            weekdayBreakdown = weekdayBreakdown,
            topWeekdaysLabel = topWeekdaysLabel,
            peakPeriod = peakPeriod,
            peakPeriodCount = peakPeriodCount,
            periodCounts = periodCounts,
            relatedEvents = sortedEvents
        )
    }
}

enum class AdaptiveLearningAction {
    SKIP,
    AUTO_ENROLL,
    SUGGEST_FOR_APPROVAL
}

/**
 * Pure JVM-testable decision engine for Smart Adaptive Learning:
 * - High-quality, confident, non-duplicate face frames from live detection:
 *   - Learning < 85% -> AUTO_ENROLL directly into the person's unlimited encrypted sample store.
 *   - Learning >= 85% -> SUGGEST_FOR_APPROVAL (creates an optional prompt card without silently mutating a mature profile).
 * - Protects against visit spam via per-person cooldown and near-duplicate cosine filtering (> 0.96).
 */
object SmartAdaptiveLearningPolicy {
    const val WELL_LEARNED_THRESHOLD_PCT = 85
    const val VISIT_COOLDOWN_MS = 120_000L
    const val MIN_FACE_SIZE_PX = 44f
    const val MIN_SHARPNESS = 18f
    const val MIN_MATCH_SCORE = 0.44f
    const val MIN_MATCH_MARGIN = 0.045f
    const val MAX_PENDING_SUGGESTIONS_PER_FACE = 10
    const val SUGGESTION_DUP_COSINE = 0.94f

    fun decide(
        learningPercent: Int,
        matchScore: Float,
        matchMargin: Float,
        faceWidthPx: Float,
        faceHeightPx: Float,
        sharpness: Float,
        maxExistingCosine: Float,
        nowMs: Long,
        lastLearnedOrSuggestedMs: Long
    ): AdaptiveLearningAction {
        if (faceWidthPx < MIN_FACE_SIZE_PX || faceHeightPx < MIN_FACE_SIZE_PX) {
            return AdaptiveLearningAction.SKIP
        }
        if (sharpness < MIN_SHARPNESS) {
            return AdaptiveLearningAction.SKIP
        }
        if (matchScore < MIN_MATCH_SCORE || matchMargin < MIN_MATCH_MARGIN) {
            return AdaptiveLearningAction.SKIP
        }
        if (maxExistingCosine > FaceRecognitionMath.DUPLICATE_COSINE_THRESHOLD) {
            return AdaptiveLearningAction.SKIP
        }
        if (lastLearnedOrSuggestedMs > 0L && (nowMs - lastLearnedOrSuggestedMs) < VISIT_COOLDOWN_MS) {
            return AdaptiveLearningAction.SKIP
        }
        return if (learningPercent < WELL_LEARNED_THRESHOLD_PCT) {
            AdaptiveLearningAction.AUTO_ENROLL
        } else {
            AdaptiveLearningAction.SUGGEST_FOR_APPROVAL
        }
    }
}
