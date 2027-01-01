package com.example.smartdoorcam

import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Pure JVM-testable policies for:
 * 1) Smart Visit Event Coalescing (`VisitEventCoalescer`): upgrades generic `motion` events in-place
 *    when a richer identity/person/vehicle/door event arrives within <= 30s, suppresses trailing duplicate
 *    motion cards, and reuses recent visit snapshots so ONE visit never creates 3 cards & 3 encrypted JPEGs!
 * 2) Night-IR Vision Enhancement & Thresholding (`NightIrVisionPolicy`): detects monochrome IR night scenes
 *    even when foreground IR pillars raise mean luma > 75, builds a clipped-CDF CLAHE + adaptive gamma LUT,
 *    and adapts YuNet/unknown-face quality gates for low-contrast Night-IR frames.
 */
object VisitEventCoalescer {
    const val DEFAULT_COALESCE_WINDOW_SEC: Long = 30L
    const val SILENT_SHADOW_COALESCE_WINDOW_SEC: Long = 600L

    sealed class CoalesceDecision {
        data object InsertNew : CoalesceDecision()
        data class UpgradeInPlace(
            val targetIndex: Int,
            val mergedEvent: DoorEventItem,
            val supersededSnapshotUrl: String?
        ) : CoalesceDecision()
        data class SuppressDuplicate(
            val existingEvent: DoorEventItem,
            val discardIncomingSnapshotUrl: String?
        ) : CoalesceDecision()
    }

    fun isVisitLifecycleKind(kind: String): Boolean =
        kind == "motion" ||
            kind == "person_detected" ||
            kind == "vehicle" ||
            kind == "face_known" ||
            kind == "face_unknown" ||
            kind == "door_open" ||
            kind == "door_close" ||
            kind == "doorbell_ring" ||
            kind == "doorbell_missed" ||
            kind.startsWith("suspicious")

    fun isSilentShadowMotion(kind: String, title: String): Boolean {
        if (kind != "motion") return false
        return title.contains("ظل") || title.contains("خفيفة")
    }

    fun eventTier(kind: String, title: String): Int = when {
        kind.startsWith("suspicious") -> 4
        kind == "face_known" || kind == "face_unknown" || kind == "door_open" || kind == "door_close" || kind == "doorbell_ring" || kind == "doorbell_missed" -> 3
        kind == "person_detected" || kind == "vehicle" -> 2
        isSilentShadowMotion(kind, title) -> 0
        kind == "motion" -> 1
        else -> -1
    }

    private fun resolveEventEpoch(ev: DoorEventItem): Long =
        TimeFormatters.resolveEpochSec(0L, ev.timestamp)

    /**
     * Finds a reusable encrypted snapshot URL from an active visit within [windowSec] so
     * follow-up `door_open` / `door_close` events do not re-encrypt & write duplicate JPEGs to disk.
     */
    fun findReusableRecentSnapshotUrl(
        existing: List<DoorEventItem>,
        nowEpochSec: Long,
        windowSec: Long = DEFAULT_COALESCE_WINDOW_SEC
    ): String? {
        for (ev in existing.take(10)) {
            val snap = ev.snapshotUrl?.takeIf { it.isNotBlank() } ?: continue
            val ts = resolveEventEpoch(ev)
            if (ts <= 0L) continue
            val age = nowEpochSec - ts
            if (age in -5L..windowSec) {
                if (ev.kind in setOf("face_known", "face_unknown", "person_detected", "motion", "doorbell_ring", "doorbell_missed", "vehicle") ||
                    ev.kind.startsWith("suspicious")
                ) {
                    return snap
                }
            }
        }
        return null
    }

    /**
     * Evaluates whether [incoming] should be inserted as a new card, upgrade an existing recent
     * lower-tier event in-place (returning any replaced generic snapshot URL for cleanup), or be
     * suppressed as a redundant trailing duplicate within the active visit window.
     */
    fun planPush(
        existing: List<DoorEventItem>,
        incoming: DoorEventItem,
        nowEpochSec: Long,
        windowSec: Long = DEFAULT_COALESCE_WINDOW_SEC
    ): CoalesceDecision {
        if (existing.isEmpty() || !isVisitLifecycleKind(incoming.kind)) return CoalesceDecision.InsertNew
        val inTier = eventTier(incoming.kind, incoming.title)
        val inIsShadow = isSilentShadowMotion(incoming.kind, incoming.title)

        // Scan only recent head entries (list is newest-first)
        val scanLimit = minOf(existing.size, 12)
        for (idx in 0 until scanLimit) {
            val cur = existing[idx]
            if (!isVisitLifecycleKind(cur.kind)) continue
            val curTs = resolveEventEpoch(cur)
            if (curTs <= 0L) continue
            val age = nowEpochSec - curTs
            if (age < -5L) continue

            val curTier = eventTier(cur.kind, cur.title)
            val curIsShadow = isSilentShadowMotion(cur.kind, cur.title)

            // Silent shadow events coalesce over a wider 10-minute window to prevent endless shadow spam
            if (inIsShadow && curIsShadow && age <= SILENT_SHADOW_COALESCE_WINDOW_SEC) {
                return CoalesceDecision.SuppressDuplicate(
                    existingEvent = cur,
                    discardIncomingSnapshotUrl = incoming.snapshotUrl?.takeIf { it != cur.snapshotUrl }
                )
            }

            if (age > windowSec) continue

            // Rule 1: Incoming generic motion/shadow right after a richer event -> suppress trailing noise!
            if (inTier <= 1 && curTier >= 2) {
                return CoalesceDecision.SuppressDuplicate(
                    existingEvent = cur,
                    discardIncomingSnapshotUrl = incoming.snapshotUrl?.takeIf { it != cur.snapshotUrl }
                )
            }

            // Rule 2: Incoming richer event (face_known / face_unknown / person_detected / vehicle / door_open / suspicious)
            // upgrades a recent generic `motion` or silent shadow event IN-PLACE -> 1 unified card, 0 duplicate motion card!
            if (inTier >= 2 && curTier <= 1) {
                val chosenSnap = incoming.snapshotUrl?.takeIf { it.isNotBlank() } ?: cur.snapshotUrl
                val chosenVideo = incoming.videoUrl?.takeIf { it.isNotBlank() } ?: cur.videoUrl
                val replacedSnap = cur.snapshotUrl?.takeIf { it.isNotBlank() && it != chosenSnap }
                val merged = incoming.copy(
                    id = cur.id, // Preserve existing card identity cleanly
                    snapshotUrl = chosenSnap,
                    videoUrl = chosenVideo
                )
                return CoalesceDecision.UpgradeInPlace(
                    targetIndex = idx,
                    mergedEvent = merged,
                    supersededSnapshotUrl = replacedSnap
                )
            }

            // Rule 3: Incoming `face_known` / `face_unknown` upgrades a recent non-face `person_detected` in-place!
            if ((incoming.kind == "face_known" || incoming.kind == "face_unknown") && cur.kind == "person_detected") {
                val chosenSnap = incoming.snapshotUrl?.takeIf { it.isNotBlank() } ?: cur.snapshotUrl
                val replacedSnap = cur.snapshotUrl?.takeIf { it.isNotBlank() && it != chosenSnap }
                val merged = incoming.copy(
                    id = cur.id,
                    snapshotUrl = chosenSnap,
                    videoUrl = incoming.videoUrl?.takeIf { it.isNotBlank() } ?: cur.videoUrl
                )
                return CoalesceDecision.UpgradeInPlace(
                    targetIndex = idx,
                    mergedEvent = merged,
                    supersededSnapshotUrl = replacedSnap
                )
            }

            // Rule 4: Duplicate generic motion within 30s -> upgrade in-place (keep better/newer non-shadow title)
            if (inTier <= 1 && curTier <= 1) {
                if (inTier > curTier) {
                    val chosenSnap = incoming.snapshotUrl?.takeIf { it.isNotBlank() } ?: cur.snapshotUrl
                    val chosenVideo = incoming.videoUrl?.takeIf { it.isNotBlank() } ?: cur.videoUrl
                    val replacedSnap = cur.snapshotUrl?.takeIf { it.isNotBlank() && it != chosenSnap }
                    return CoalesceDecision.UpgradeInPlace(
                        targetIndex = idx,
                        mergedEvent = incoming.copy(id = cur.id, snapshotUrl = chosenSnap, videoUrl = chosenVideo),
                        supersededSnapshotUrl = replacedSnap
                    )
                }
                return CoalesceDecision.SuppressDuplicate(
                    existingEvent = cur,
                    discardIncomingSnapshotUrl = incoming.snapshotUrl?.takeIf { it != cur.snapshotUrl }
                )
            }

            // Rule 5: Same recognized person (`face_known` with same `faceId`) within 30s -> coalesce in-place!
            if (incoming.kind == "face_known" && cur.kind == "face_known" &&
                !incoming.faceId.isNullOrBlank() && incoming.faceId == cur.faceId
            ) {
                val chosenSnap = incoming.snapshotUrl?.takeIf { it.isNotBlank() } ?: cur.snapshotUrl
                val replacedSnap = cur.snapshotUrl?.takeIf { it.isNotBlank() && it != chosenSnap }
                val merged = cur.copy(
                    timestamp = incoming.timestamp,
                    title = incoming.title,
                    details = incoming.details,
                    snapshotUrl = chosenSnap,
                    videoUrl = incoming.videoUrl?.takeIf { it.isNotBlank() } ?: cur.videoUrl,
                    suggestionId = incoming.suggestionId ?: cur.suggestionId
                )
                return CoalesceDecision.UpgradeInPlace(
                    targetIndex = idx,
                    mergedEvent = merged,
                    supersededSnapshotUrl = replacedSnap
                )
            }

            // Rule 6: Rapid duplicate `door_open` / `door_close` within 10s -> suppress double-tap duplicate
            // (Door actions after `face_known` are enriched via enrichDoorEventFromRecent() with reused snapshot!)
            if ((incoming.kind == "door_open" || incoming.kind == "door_close") && cur.kind == incoming.kind && age <= 10L) {
                return CoalesceDecision.SuppressDuplicate(
                    existingEvent = cur,
                    discardIncomingSnapshotUrl = incoming.snapshotUrl?.takeIf { it != cur.snapshotUrl }
                )
            }
        }
        return CoalesceDecision.InsertNew
    }

    /** Enriches an outgoing `door_open` event with recent recognized person metadata & snapshot URL (0 duplicate JPEGs!). */
    fun enrichDoorEventFromRecent(
        existing: List<DoorEventItem>,
        doorTitle: String,
        doorDetails: String,
        doorSnapshotUrl: String?,
        nowEpochSec: Long,
        windowSec: Long = DEFAULT_COALESCE_WINDOW_SEC
    ): DoorEventEnrichment {
        for (ev in existing.take(8)) {
            val ts = resolveEventEpoch(ev)
            if (ts <= 0L) continue
            val age = nowEpochSec - ts
            if (age !in -5L..windowSec) continue
            if (ev.kind == "face_known" && !ev.personName.isNullOrBlank()) {
                val name = ev.personName
                val title = if (doorTitle.contains(name)) doorTitle else "$doorTitle • $name"
                val snap = doorSnapshotUrl?.takeIf { it.isNotBlank() } ?: ev.snapshotUrl
                return DoorEventEnrichment(
                    title = title,
                    details = doorDetails,
                    snapshotUrl = snap,
                    faceId = ev.faceId,
                    personName = name,
                    personRole = ev.personRole
                )
            }
        }
        val reusedSnap = doorSnapshotUrl?.takeIf { it.isNotBlank() }
            ?: findReusableRecentSnapshotUrl(existing, nowEpochSec, windowSec)
        return DoorEventEnrichment(
            title = doorTitle,
            details = doorDetails,
            snapshotUrl = reusedSnap
        )
    }

    data class DoorEventEnrichment(
        val title: String,
        val details: String,
        val snapshotUrl: String?,
        val faceId: String? = null,
        val personName: String? = null,
        val personRole: String? = null
    )
}

/**
 * Pure JVM-testable Night-IR scene detector, clipped-CDF CLAHE + adaptive gamma contrast LUT builder,
 * and low-light face/person threshold policy (`onnx-vision-deploy` compliant).
 */
object NightIrVisionPolicy {
    data class NightIrSceneStats(
        val meanLuma: Float,
        val meanChroma: Float,
        val p10Luma: Int,
        val p90Luma: Int,
        val isNightIr: Boolean
    )

    /**
     * Classifies whether a sampled ARGB frame is in Night-IR / low-light mode.
     * Detects dim scenes (`meanLuma < 82`) AND genuine monochrome IR cameras (`meanChroma < 3.8 && meanLuma < 175`)
     * even when a bright IR wall/pillar raises `meanLuma > 82`, while excluding neutral overcast daylight.
     */
    fun analyzeScene(argbPixels: IntArray): NightIrSceneStats {
        if (argbPixels.isEmpty()) return NightIrSceneStats(0f, 0f, 0, 0, true)
        val hist = IntArray(256)
        var sumLum = 0L
        var sumChroma = 0L
        for (c in argbPixels) {
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val lum = ((r * 77 + g * 150 + b * 29) shr 8).coerceIn(0, 255)
            val chroma = (abs(r - g) + abs(g - b)) / 2
            hist[lum]++
            sumLum += lum
            sumChroma += chroma
        }
        val n = argbPixels.size
        val meanLum = sumLum.toFloat() / n.toFloat()
        val meanChroma = sumChroma.toFloat() / n.toFloat()

        val p10Target = (n * 0.10f).toInt().coerceAtLeast(1)
        val p90Target = (n * 0.90f).toInt().coerceAtLeast(1)
        var acc = 0
        var p10 = 0
        var p90 = 255
        var got10 = false
        for (i in 0..255) {
            acc += hist[i]
            if (!got10 && acc >= p10Target) {
                p10 = i
                got10 = true
            }
            if (acc >= p90Target) {
                p90 = i
                break
            }
        }

        // True when dim overall scene OR genuine monochrome IR (R≈G≈B -> meanChroma < 3.8, avoiding neutral gray daylight concrete!)
        val isNightIr = meanLum < 82.0f || (meanChroma < 3.8f && meanLum < 175.0f)
        return NightIrSceneStats(
            meanLuma = meanLum,
            meanChroma = meanChroma,
            p10Luma = p10,
            p90Luma = p90,
            isNightIr = isNightIr
        )
    }

    /**
     * Builds a monotonic 256-entry clipped-CDF CLAHE + adaptive gamma lookup table that lifts
     * dim Night-IR human silhouettes & faces (`20..60 -> 80..150`) without blowing out bright IR pillars!
     */
    fun buildNightIrContrastLut(
        hist: IntArray,
        totalPixels: Int,
        clipLimitFactor: Float = 4.0f,
        gamma: Float = 0.54f
    ): IntArray {
        val lut = IntArray(256) { it }
        if (hist.size < 256 || totalPixels <= 0) return lut

        // 1) Clip histogram bins (CLAHE-style) and redistribute excess evenly across all 256 bins
        val avgBin = (totalPixels.toFloat() / 256f).coerceAtLeast(1f)
        val clipLimit = (avgBin * clipLimitFactor).roundToInt().coerceAtLeast(1)
        val clipped = IntArray(256)
        var excess = 0L
        for (i in 0..255) {
            val v = hist[i].coerceAtLeast(0)
            if (v > clipLimit) {
                clipped[i] = clipLimit
                excess += (v - clipLimit)
            } else {
                clipped[i] = v
            }
        }
        val addPerBin = (excess / 256L).toInt()
        val rem = (excess % 256L).toInt()
        for (i in 0..255) {
            clipped[i] += addPerBin + if (i < rem) 1 else 0
        }

        // 2) Compute normalized CDF without collapsing the darkest populated bin down to 0
        var cdf = 0L
        val cdfArr = LongArray(256)
        for (i in 0..255) {
            cdf += clipped[i]
            cdfArr[i] = cdf
        }
        val denom = totalPixels.toLong().coerceAtLeast(1L).toDouble()

        // 3) Blend 40% clipped-CDF equalization + 60% adaptive Night-IR gamma lift (lifts dark IR faces cleanly, never blows out bright IR walls!)
        val safeGamma = gamma.coerceIn(0.45f, 1.0f).toDouble()
        var prev = 0
        for (i in 0..255) {
            if (i == 0) {
                lut[0] = 0
                prev = 0
                continue
            }
            val eqNorm = (cdfArr[i].toDouble() / denom).coerceIn(0.0, 1.0)
            val gammaNorm = (i.toDouble() / 255.0).pow(safeGamma)
            val blended = (0.40 * eqNorm + 0.60 * gammaNorm) * 255.0
            val out = blended.roundToInt().coerceIn(prev, 255)
            lut[i] = out
            prev = out
        }
        return lut
    }

    fun recommendedFaceThreshold(isNightIr: Boolean, headlessBurst: Boolean): Float = when {
        isNightIr && headlessBurst -> 0.48f
        isNightIr -> 0.54f
        headlessBurst -> 0.62f
        else -> 0.68f
    }

    fun recommendedUnknownMinFacePx(isNightIr: Boolean): Float = if (isNightIr) 28f else 40f

    fun recommendedUnknownMinSharpness(isNightIr: Boolean): Float = if (isNightIr) 8.5f else 14f

    fun recommendedUnknownConfirmStreak(isNightIr: Boolean, headlessBurst: Boolean, bestFaceScore: Float): Int =
        if (isNightIr && headlessBurst && bestFaceScore >= 0.58f) 1 else 2

    fun formatPersonAlertTitleAndDetails(personCount: Int, isNight: Boolean): Pair<String, String> {
        val count = personCount.coerceAtLeast(1)
        val title = when {
            count == 2 -> if (isNight) "رصد شخصين ليلاً أمام الباب" else "رصد شخصين أمام الباب"
            count >= 3 -> if (isNight) "رصد $count أشخاص ليلاً أمام الباب" else "رصد $count أشخاص أمام الباب"
            else -> if (isNight) "شخص أمام الباب ليلاً" else "شخص أمام الباب"
        }
        val details = when {
            count == 2 && isNight -> "شخصان في الرؤية الليلية"
            count >= 3 && isNight -> "$count أشخاص في الرؤية الليلية"
            isNight -> "شخص في الرؤية الليلية"
            count == 2 -> "شخصان أمام الباب"
            count >= 3 -> "$count أشخاص أمام الباب"
            else -> "شخص يتحرك أمام الباب"
        }
        return title to details
    }
}

/**
 * Pure JVM-testable blank & corrupt initial H.264 frame filter:
 * - [isStrictlyBlankOrYuvZero] rejects ONLY pitch-black or extreme YUV-zero green decode failures so
 *   static misty/uniform doorway snapshots are NEVER falsely hidden or marked as camera-tamper dark.
 * - [isCorruptInitialVideoFrame] adds the hazy grey-green P-frame smear check used ONLY on the first
 *   few frames (`<= 3`) of a fresh headless WebRTC stream before the first clean IDR keyframe arrives.
 */
object FrameQualityPolicy {
    fun isStrictlyBlankOrYuvZero(
        meanLuma: Double,
        stdLuma: Double,
        meanSpatialEdge: Double,
        meanGreenExcess: Double,
        greenDominantFraction: Double
    ): Boolean {
        // 1) Pitch-black or completely blank buffer
        if (meanLuma < 2.2 && stdLuma < 1.2) return true
        // 2) Severe green YUV-zero / missing-reference H.264 decode failure
        if (meanGreenExcess >= 16.0 && greenDominantFraction >= 0.78 && meanSpatialEdge < 14.0) return true
        return false
    }

    fun isCorruptInitialVideoFrame(
        meanLuma: Double,
        stdLuma: Double,
        meanSpatialEdge: Double,
        meanGreenExcess: Double,
        greenDominantFraction: Double
    ): Boolean {
        if (isStrictlyBlankOrYuvZero(meanLuma, stdLuma, meanSpatialEdge, meanGreenExcess, greenDominantFraction)) {
            return true
        }
        // 2) Moderate green YUV-zero decode artifact
        if (meanGreenExcess >= 14.0 && greenDominantFraction >= 0.72 && meanSpatialEdge < 18.0) return true
        // 3) Flat hazy grey-green P-frame smear (low variance + near-zero edges + green cast or uniform fog)
        if (meanLuma in 55.0..185.0 && stdLuma < 16.0 && meanSpatialEdge < 8.5 &&
            (meanGreenExcess >= 4.5 || stdLuma < 8.0)
        ) {
            return true
        }
        return false
    }
}

/**
 * Pure JVM-testable Known & Unknown Face Recognition Quality Gate:
 * - Normalizes pixel cutoffs by `frameWidth` (so 640x360 SD headless streams and 1280x720 HD streams
 *   apply identical angular face-size gates!).
 * - Eliminates false identity matches on tiny distant figures, tree foliage, or blurry patches.
 * - Guarantees a known family member (`bestKnownScore >= baseFaceThresh`) whose detection missed strict
 *   sharpness/size checks is NEVER inverted into a false `"شخص مجهول"` stranger alert!
 */
object KnownFaceQualityGate {
    fun resolutionScale(frameWidth: Int): Float =
        (frameWidth.coerceAtLeast(320) / 1280f).coerceIn(0.45f, 1.0f)

    fun acceptKnownMatch(
        faceW: Float,
        faceH: Float,
        detScore: Float,
        sharpness: Float,
        matchScore: Float,
        matchMargin: Float,
        baseFaceThresh: Float,
        isNightIr: Boolean,
        frameWidth: Int = 1280
    ): Boolean {
        val scale = resolutionScale(frameWidth)
        val minPx = (if (isNightIr) 24f else 32f) * scale
        if (faceW < minPx || faceH < minPx) return false
        val aspect = faceW / faceH.coerceAtLeast(1f)
        if (aspect !in 0.55f..1.45f) return false
        // Aligned with NightIrVisionPolicy.recommendedFaceThreshold (0.48f Night-IR burst / 0.54f Night-IR)
        val minDet = if (isNightIr) 0.46f else 0.56f
        if (detScore < minDet) return false
        val minSharp = if (isNightIr) 7.5f else 11.0f
        if (sharpness < minSharp) return false

        val smallCutoff = 48f * scale
        val minDim = minOf(faceW, faceH)
        return if (minDim < smallCutoff) {
            val strictThresh = maxOf(baseFaceThresh + 0.08f, 0.46f)
            matchScore >= strictThresh && (matchScore >= 0.56f || matchMargin >= 0.06f)
        } else {
            matchScore >= baseFaceThresh && (matchScore >= 0.48f || matchMargin >= 0.04f)
        }
    }

    fun isPlausibleUnknownFace(
        faceW: Float,
        faceH: Float,
        detScore: Float,
        sharpness: Float,
        bestKnownScore: Float,
        baseFaceThresh: Float,
        isNightIr: Boolean,
        frameWidth: Int = 1280
    ): Boolean {
        // NEVER invert a known family member match into a false unknown-stranger alert!
        if (bestKnownScore >= baseFaceThresh) return false
        val scale = resolutionScale(frameWidth)
        val minUnknownPx = NightIrVisionPolicy.recommendedUnknownMinFacePx(isNightIr) * scale
        if (faceW < minUnknownPx || faceH < minUnknownPx) return false
        val aspect = faceW / faceH.coerceAtLeast(1f)
        if (aspect !in 0.55f..1.45f) return false
        val minDet = if (isNightIr) 0.46f else 0.58f
        if (detScore < minDet) return false
        val minUnknownSharp = NightIrVisionPolicy.recommendedUnknownMinSharpness(isNightIr)
        return sharpness >= minUnknownSharp
    }
}
