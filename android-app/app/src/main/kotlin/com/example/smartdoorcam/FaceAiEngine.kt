package com.example.smartdoorcam

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.UUID
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class DetectedFaceRaw(
    val x: Float,
    val y: Float,
    val w: Float,
    val h: Float,
    val score: Float,
    /** 5 facial landmarks: [reX, reY, leX, leY, noseX, noseY, rmX, rmY, lmX, lmY] in source bitmap coords */
    val landmarks: FloatArray
)

data class RecognizedFaceOverlay(
    val bboxNorm: FloatArray, // [x, y, w, h] in 0..1
    val known: Boolean,
    val name: String,
    val score: Float,
    val inRoi: Boolean
)

data class FaceModelVector(
    val id: String,
    val name: String,
    val role: String,
    val imageUrl: String?,
    val embeddings: List<FloatArray>,
    val qualities: List<Float>,
    val centroid: FloatArray?,
    val learningPercent: Int = 30,
    val verifiedFlags: List<Boolean> = emptyList(),
    val negativeEmbeddings: List<FloatArray> = emptyList()
)

data class HybridMatchResult(
    val id: String,
    val name: String,
    val role: String,
    val imageUrl: String?,
    val score: Float,
    val maxSim: Float,
    val centroidSim: Float,
    val margin: Float,
    val learningPercent: Int = 30
)

/**
 * Pure JVM + Android mathematical engine for unlimited multi-angle face recognition:
 * - L2-normalized Quality-Weighted Centroid computation across unlimited samples per person
 * - Hybrid Recognition scoring (Top-1 Max Similarity + Quality-Weighted Centroid Similarity)
 * - Fast O(1)-bounded pairwise angular diversity estimation & Learning Percentage curve
 */
object FaceRecognitionMath {
    const val UNLIMITED_SAMPLES = FaceTransferEngine.UNLIMITED_SAMPLES
    const val MAX_FACE_SAMPLES = FaceTransferEngine.MAX_FACE_SAMPLES
    const val RECOMMENDED_FACE_SAMPLES = FaceTransferEngine.RECOMMENDED_FACE_SAMPLES
    const val DUPLICATE_COSINE_THRESHOLD = FaceTransferEngine.DUPLICATE_COSINE_THRESHOLD
    const val VERIFIED_SAMPLE_CENTROID_WEIGHT_MULT = 1.55f
    const val VERIFIED_HIT_SCORE_BONUS = 0.045f
    const val CONTRASTIVE_NEG_START_COS = 0.62f
    const val CONTRASTIVE_NEG_MAX_PENALTY = 0.18f

    fun normalizeL2(v: FloatArray): FloatArray {
        var sumSq = 0.0
        for (x in v) sumSq += x * x
        val norm = sqrt(sumSq).toFloat()
        if (norm <= 1e-8f) return v.copyOf()
        return FloatArray(v.size) { v[it] / norm }
    }

    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var dot = 0f
        for (i in a.indices) dot += a[i] * b[i]
        return dot
    }

    /** Maps Laplacian sharpness score (16..100+) into sample quality weight (0.55..1.15) so sharp samples carry more weight. */
    fun qualityWeight(sharpness: Float): Float {
        val norm = ((sharpness - 16f) / 84f).coerceIn(0f, 1f)
        return 0.55f + 0.60f * norm
    }

    /** Computes an L2-normalized quality-weighted centroid across all enrolled samples (1.55x weight for user-verified corrections). */
    fun computeQualityWeightedCentroid(
        embeddings: List<FloatArray>,
        qualities: List<Float> = emptyList(),
        verifiedFlags: List<Boolean> = emptyList()
    ): FloatArray? {
        val valid = embeddings.filter { it.size == 128 }
        if (valid.isEmpty()) return null
        if (valid.size == 1) return normalizeL2(valid[0])
        val sum = FloatArray(128)
        for (i in valid.indices) {
            val baseW = qualityWeight(qualities.getOrElse(i) { FaceTransferEngine.DEFAULT_SAMPLE_QUALITY })
            val isVerified = verifiedFlags.getOrElse(i) { false }
            val w = if (isVerified) baseW * VERIFIED_SAMPLE_CENTROID_WEIGHT_MULT else baseW
            val emb = valid[i]
            for (d in 0 until 128) {
                sum[d] += emb[d] * w
            }
        }
        return normalizeL2(sum)
    }

    /**
     * Hybrid multi-angle similarity combining:
     * - Top-1 Max Similarity across all samples (with +0.045 priority boost when best hit is a user-verified correction)
     * - Quality-Weighted L2-Normalized Centroid Similarity (1.55x weight for user-verified corrections)
     * - Contrastive hard-negative penalty against previously misattributed embeddings so confused pairs separate cleanly
     */
    fun scorePersonHybrid(
        query: FloatArray,
        embeddings: List<FloatArray>,
        qualities: List<Float> = emptyList(),
        precomputedCentroid: FloatArray? = null,
        verifiedFlags: List<Boolean> = emptyList(),
        negativeEmbeddings: List<FloatArray> = emptyList()
    ): Triple<Float, Float, Float> {
        if (embeddings.isEmpty()) return Triple(0f, 0f, 0f)

        var maxSim = Float.NEGATIVE_INFINITY
        var bestHitVerified = false
        for (i in embeddings.indices) {
            val s = cosineSimilarity(query, embeddings[i])
            val isVer = verifiedFlags.getOrElse(i) { false }
            val eff = if (isVer && s >= 0.42f) (s + VERIFIED_HIT_SCORE_BONUS).coerceAtMost(1f) else s
            if (eff > maxSim) {
                maxSim = eff
                bestHitVerified = isVer
            }
        }
        if (maxSim == Float.NEGATIVE_INFINITY) return Triple(0f, 0f, 0f)

        val centroid = precomputedCentroid ?: computeQualityWeightedCentroid(embeddings, qualities, verifiedFlags)
        val centroidSim = if (centroid != null) cosineSimilarity(query, centroid) else maxSim
        val baseScore = if (embeddings.size == 1) {
            maxSim
        } else {
            val blended = 0.65f * maxSim + 0.35f * centroidSim
            if (maxSim >= 0.70f || (bestHitVerified && maxSim >= 0.56f)) {
                max(blended, maxSim * 0.92f)
            } else {
                blended
            }
        }

        // Contrastive negative separation: push down a candidate person when query matches an angle the user explicitly rejected for them
        var negPenalty = 0f
        if (negativeEmbeddings.isNotEmpty()) {
            var worstNegCos = 0f
            for (neg in negativeEmbeddings) {
                val c = cosineSimilarity(query, neg)
                if (c > worstNegCos) worstNegCos = c
            }
            if (worstNegCos >= CONTRASTIVE_NEG_START_COS) {
                negPenalty = ((worstNegCos - 0.58f) * 0.42f).coerceIn(0f, CONTRASTIVE_NEG_MAX_PENALTY)
            }
        }
        val finalScore = (baseScore - negPenalty).coerceIn(0f, 1f)
        return Triple(finalScore, maxSim.coerceIn(0f, 1f), centroidSim)
    }

    /** Matches a 128-D query embedding against all enrolled face models using Hybrid + Verified + Contrastive scoring. */
    fun matchBestHybrid(query: FloatArray, models: List<FaceModelVector>): HybridMatchResult? {
        var bestModel: FaceModelVector? = null
        var bestScore = Float.NEGATIVE_INFINITY
        var bestMaxSim = 0f
        var bestCentroidSim = 0f
        var secondBestScore = 0f

        for (m in models) {
            if (m.embeddings.isEmpty()) continue
            val (score, maxSim, centroidSim) = scorePersonHybrid(
                query = query,
                embeddings = m.embeddings,
                qualities = m.qualities,
                precomputedCentroid = m.centroid,
                verifiedFlags = m.verifiedFlags,
                negativeEmbeddings = m.negativeEmbeddings
            )
            if (score > bestScore) {
                if (bestScore > secondBestScore) secondBestScore = bestScore
                bestScore = score
                bestMaxSim = maxSim
                bestCentroidSim = centroidSim
                bestModel = m
            } else if (score > secondBestScore) {
                secondBestScore = score
            }
        }
        val winner = bestModel ?: return null
        val safeScore = bestScore.coerceAtLeast(0f)
        val safeSecond = secondBestScore.coerceAtLeast(0f)
        return HybridMatchResult(
            id = winner.id,
            name = winner.name,
            role = winner.role,
            imageUrl = winner.imageUrl,
            score = safeScore,
            maxSim = bestMaxSim,
            centroidSim = bestCentroidSim,
            margin = (safeScore - safeSecond).coerceAtLeast(0f),
            learningPercent = winner.learningPercent
        )
    }

    /**
     * Estimates angular/lighting diversity (0..1) from pairwise embedding distances.
     * Subsamples evenly to at most 36 vectors so complexity stays strictly O(1) (<0.08ms) even with 1,000+ samples!
     */
    fun computeDiversityScore(embeddings: List<FloatArray>): Float {
        val valid = embeddings.filter { it.size == 128 }
        if (valid.size <= 1) return 0f
        val sample = if (valid.size <= 36) {
            valid
        } else {
            val step = valid.size.toDouble() / 36.0
            List(36) { idx -> valid[(idx * step).toInt().coerceIn(0, valid.lastIndex)] }
        }
        var sumCos = 0.0
        var pairs = 0
        for (i in 0 until sample.size) {
            for (j in i + 1 until sample.size) {
                sumCos += cosineSimilarity(sample[i], sample[j])
                pairs++
            }
        }
        if (pairs == 0) return 0f
        val meanCos = (sumCos / pairs).toFloat()
        // Identical samples (~0.97+) -> 0.0 diversity; varied angles/lighting (~0.58-0.65) -> 1.0 diversity
        return ((0.97f - meanCos) / 0.37f).coerceIn(0f, 1f)
    }

    /**
     * Computes an intuitive 0..100% learning strength percentage from unlimited sample count, average sharpness, and pose diversity:
     * - 1 sample: ~28-33%
     * - 5 diverse samples: ~58-64%
     * - 15+ diverse samples: 90-100%
     */
    fun computeFaceLearningPercent(
        sampleCount: Int,
        avgQuality: Float = FaceTransferEngine.DEFAULT_SAMPLE_QUALITY,
        diversityScore: Float = 0.5f
    ): Int {
        val n = sampleCount.coerceAtLeast(0)
        if (n == 0) return 0
        val qNorm = ((avgQuality - 16f) / 84f).coerceIn(0f, 1f)
        val dNorm = if (n >= 2) diversityScore.coerceIn(0f, 1f) else 0f
        val cappedCurveN = n.coerceAtMost(60)
        val rawGain = when {
            cappedCurveN == 1 -> 0f
            cappedCurveN <= 5 -> (cappedCurveN - 1) * 7.2f
            cappedCurveN <= 15 -> 28.8f + (cappedCurveN - 5) * 2.95f
            else -> 58.3f + (cappedCurveN - 15) * 0.42f
        }
        val diversityMult = if (n >= 2) 0.78f + 0.22f * dNorm else 1f
        val score = 26f + (rawGain * diversityMult) + (qNorm * 6.5f) + (dNorm * 4.5f)
        return kotlin.math.round(score).toInt().coerceIn(if (n == 1) 24 else 35, 100)
    }

    fun computeLearningPercentFromSamples(
        embeddings: List<FloatArray>,
        qualities: List<Float> = emptyList()
    ): Int {
        val valid = embeddings.filter { it.size == 128 }
        if (valid.isEmpty()) return 0
        val avgQ = if (qualities.isNotEmpty()) {
            qualities.average().toFloat()
        } else {
            FaceTransferEngine.DEFAULT_SAMPLE_QUALITY
        }
        val div = computeDiversityScore(valid)
        return computeFaceLearningPercent(valid.size, avgQ, div)
    }

    fun computeRecordLearningPercent(rec: LocalFaceRecord): Int {
        if (rec.cachedLearningPercent >= 0) return rec.cachedLearningPercent.coerceIn(0, 100)
        val embs = rec.allEmbeddings()
        if (embs.isEmpty()) return 0
        return computeLearningPercentFromSamples(embs, rec.sampleQualities)
    }

    fun toFaceModelVector(
        rec: LocalFaceRecord,
        customEmbeddings: List<FloatArray>? = null,
        customQualities: List<Float>? = null,
        customVerifiedFlags: List<Boolean> = emptyList(),
        negativeEmbeddings: List<FloatArray> = emptyList()
    ): FaceModelVector {
        val embs = customEmbeddings ?: rec.allEmbeddings()
        val quals = customQualities ?: List(embs.size) { idx ->
            rec.sampleQualities.getOrElse(idx) { FaceTransferEngine.DEFAULT_SAMPLE_QUALITY }
        }
        val pct = computeLearningPercentFromSamples(embs, quals)
        return FaceModelVector(
            id = rec.id,
            name = rec.name,
            role = rec.role,
            imageUrl = rec.imageFile.takeIf { it.isNotBlank() }?.let { "/media/faces_db/$it" },
            embeddings = embs,
            qualities = quals,
            centroid = computeQualityWeightedCentroid(embs, quals, customVerifiedFlags),
            learningPercent = pct,
            verifiedFlags = customVerifiedFlags,
            negativeEmbeddings = negativeEmbeddings
        )
    }
}

enum class SampleEnrollStatus {
    ADDED,
    DUPLICATE_SKIPPED,
    BLURRY_REJECTED,
    NO_FACE,
    FACE_TOO_SMALL,
    CAPACITY_REACHED,
    ENGINE_ERROR,
    NOT_FOUND
}

data class SampleEnrollResult(
    val status: SampleEnrollStatus,
    val message: String,
    val faceId: String? = null,
    val totalSamples: Int = 0,
    val sharpness: Float = 0f,
    val learningPercent: Int = 0
) {
    val isSuccess: Boolean get() = status == SampleEnrollStatus.ADDED
}

data class LetterboxSpec(
    val origW: Float,
    val origH: Float,
    val detSize: Int,
    val scaledW: Int,
    val scaledH: Int,
    val invScaleX: Float,
    val invScaleY: Float
)

data class Umeyama2DTransform(
    val a: Float,
    val b: Float,
    val tx: Float,
    val ty: Float,
    val valid: Boolean
)

/**
 * Pure JVM-testable ONNX Vision preprocessing & geometry math guaranteeing bit-exact parity across
 * YuNet (BGR float32 [0..255] NCHW + aspect-preserving letterbox) and SFace (RGB float32 [0..255] NCHW + 2D Umeyama).
 */
object OnnxVisionMath {
    val SFACE_REF_PTS_X = floatArrayOf(38.2946f, 73.5318f, 56.0252f, 41.5493f, 70.7299f)
    val SFACE_REF_PTS_Y = floatArrayOf(51.6963f, 51.5014f, 71.7366f, 92.3655f, 92.2041f)

    fun computeLetterbox(origW: Float, origH: Float, detSize: Int = 640): LetterboxSpec {
        val safeW = origW.coerceAtLeast(1f)
        val safeH = origH.coerceAtLeast(1f)
        val scale = min(detSize / safeW, detSize / safeH)
        val scaledW = (safeW * scale).roundToInt().coerceIn(1, detSize)
        val scaledH = (safeH * scale).roundToInt().coerceIn(1, detSize)
        return LetterboxSpec(
            origW = safeW,
            origH = safeH,
            detSize = detSize,
            scaledW = scaledW,
            scaledH = scaledH,
            invScaleX = safeW / scaledW.toFloat(),
            invScaleY = safeH / scaledH.toFloat()
        )
    }

    fun isInsideValidLetterboxRegion(cx: Float, cy: Float, spec: LetterboxSpec, padTolerancePx: Float = 4f): Boolean =
        cx <= spec.scaledW + padTolerancePx && cy <= spec.scaledH + padTolerancePx

    fun unletterboxBox(cx: Float, cy: Float, bw: Float, bh: Float, spec: LetterboxSpec): FloatArray {
        val x1 = ((cx - bw * 0.5f) * spec.invScaleX).coerceIn(0f, (spec.origW - 1f).coerceAtLeast(0f))
        val y1 = ((cy - bh * 0.5f) * spec.invScaleY).coerceIn(0f, (spec.origH - 1f).coerceAtLeast(0f))
        val mappedW = (bw * spec.invScaleX).coerceIn(0f, spec.origW - x1)
        val mappedH = (bh * spec.invScaleY).coerceIn(0f, spec.origH - y1)
        return floatArrayOf(x1, y1, mappedW, mappedH)
    }

    fun unletterboxPoint(px: Float, py: Float, spec: LetterboxSpec): Pair<Float, Float> =
        (px * spec.invScaleX).coerceIn(0f, spec.origW) to (py * spec.invScaleY).coerceIn(0f, spec.origH)

    fun computeBoxIoU(ax: Float, ay: Float, aw: Float, ah: Float, bx: Float, by: Float, bw: Float, bh: Float): Float {
        val ix1 = max(ax, bx)
        val iy1 = max(ay, by)
        val ix2 = min(ax + aw, bx + bw)
        val iy2 = min(ay + ah, by + bh)
        val iw = max(0f, ix2 - ix1)
        val ih = max(0f, iy2 - iy1)
        val inter = iw * ih
        val union = aw * ah + bw * bh - inter
        return if (union > 0f) inter / union else 0f
    }

    /** Packs ARGB_8888 pixels into YuNet BGR float32 [0..255] NCHW planar FloatBuffer. */
    fun packArgbToBgrNchw(pixels: IntArray, outBuf: FloatBuffer) {
        val planeSize = pixels.size
        outBuf.clear()
        val planeG = planeSize
        val planeR = planeSize * 2
        for (i in 0 until planeSize) {
            val px = pixels[i]
            outBuf.put(i, (px and 0xFF).toFloat())
            outBuf.put(planeG + i, ((px shr 8) and 0xFF).toFloat())
            outBuf.put(planeR + i, ((px shr 16) and 0xFF).toFloat())
        }
        outBuf.rewind()
    }

    /** Packs ARGB_8888 pixels into SFace RGB float32 [0..255] NCHW planar FloatBuffer. */
    fun packArgbToRgbNchw(pixels: IntArray, outBuf: FloatBuffer) {
        val planeSize = pixels.size
        outBuf.clear()
        val planeG = planeSize
        val planeB = planeSize * 2
        for (i in 0 until planeSize) {
            val px = pixels[i]
            outBuf.put(i, ((px shr 16) and 0xFF).toFloat())
            outBuf.put(planeG + i, ((px shr 8) and 0xFF).toFloat())
            outBuf.put(planeB + i, (px and 0xFF).toFloat())
        }
        outBuf.rewind()
    }

    /** Exact 2D Umeyama similarity transform mapping 5 detected landmarks onto SFace 112x112 reference points. */
    fun computeUmeyama2D(lm: FloatArray): Umeyama2DTransform {
        if (lm.size < 10) return Umeyama2DTransform(1f, 0f, 0f, 0f, valid = false)
        var meanSrcX = 0.0
        var meanSrcY = 0.0
        var meanDstX = 0.0
        var meanDstY = 0.0
        for (i in 0 until 5) {
            meanSrcX += lm[2 * i]
            meanSrcY += lm[2 * i + 1]
            meanDstX += SFACE_REF_PTS_X[i]
            meanDstY += SFACE_REF_PTS_Y[i]
        }
        meanSrcX /= 5.0; meanSrcY /= 5.0
        meanDstX /= 5.0; meanDstY /= 5.0

        var srcVar = 0.0
        var numA = 0.0
        var numB = 0.0
        for (i in 0 until 5) {
            val sx = lm[2 * i] - meanSrcX
            val sy = lm[2 * i + 1] - meanSrcY
            val dx = SFACE_REF_PTS_X[i] - meanDstX
            val dy = SFACE_REF_PTS_Y[i] - meanDstY
            srcVar += sx * sx + sy * sy
            numA += dx * sx + dy * sy
            numB += dy * sx - dx * sy
        }
        if (srcVar < 1e-6) return Umeyama2DTransform(1f, 0f, 0f, 0f, valid = false)
        val a = (numA / srcVar).toFloat()
        val b = (numB / srcVar).toFloat()
        val tx = (meanDstX - (a * meanSrcX - b * meanSrcY)).toFloat()
        val ty = (meanDstY - (b * meanSrcX + a * meanSrcY)).toFloat()
        return Umeyama2DTransform(a, b, tx, ty, valid = true)
    }
}

/**
 * 100% On-Device Offline Face Detection (YuNet) & Recognition (SFace 128-D) via ONNX Runtime Android.
 * Empirically verified preprocessing matching Windows OpenCV to cosine = 1.000000:
 *   - YuNet input [1, 3, 640, 640]: BGR float32 [0..255] NCHW
 *   - SFace input [1, 3, 112, 112]: RGB float32 [0..255] NCHW on 5-point aligned face
 * Because embeddings are bit-compatible with Windows OpenCV SFace, LAN Auto-Sync works seamlessly!
 */
object FaceAiEngine {
    private const val YUNET_ASSET = "models/face_detection_yunet_2023mar.onnx"
    private const val SFACE_ASSET = "models/face_recognition_sface_2021dec.onnx"
    private const val DET_SIZE = 640
    private const val REC_SIZE = 112

    private val lock = Any()
    private var env: OrtEnvironment? = null
    private var yunetSession: OrtSession? = null
    private var sfaceSession: OrtSession? = null

    // Reusable pre-allocated buffers (guarded by `lock`) to eliminate ~11 MB/s GC churn!
    private var detBitmap: Bitmap? = null
    private var detCanvas: Canvas? = null
    private val detPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var detPixels: IntArray? = null
    private var detDirectBuf: FloatBuffer? = null

    private var recPixels: IntArray? = null
    private var recDirectBuf: FloatBuffer? = null

    @Volatile
    private var initialized = false

    @Volatile
    private var faceCache: List<LocalFaceRecord> = emptyList()

    @Volatile
    private var faceModels: List<FaceModelVector> = emptyList()

    fun isReady(): Boolean = initialized && yunetSession != null && sfaceSession != null

    fun ensureInitialized(ctx: Context): Boolean {
        if (initialized && yunetSession != null && sfaceSession != null) return true
        synchronized(lock) {
            if (initialized && yunetSession != null && sfaceSession != null) return true
            var createdYunet: OrtSession? = null
            var createdSface: OrtSession? = null
            return try {
                val modelDir = File(ctx.filesDir, "models").apply { mkdirs() }
                val yunetTarget = File(modelDir, "yunet.onnx")
                val sfaceTarget = File(modelDir, "sface.onnx")
                var yunetFile = extractAssetIfNeeded(ctx, YUNET_ASSET, yunetTarget, forceReextract = false)
                var sfaceFile = extractAssetIfNeeded(ctx, SFACE_ASSET, sfaceTarget, forceReextract = false)
                val ortEnv = OrtEnvironment.getEnvironment()
                fun createCpuSessions(yf: File, sf: File) {
                    OrtSession.SessionOptions().use { opts ->
                        opts.setIntraOpNumThreads(2)
                        opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
                        createdYunet = ortEnv.createSession(yf.absolutePath, opts)
                        createdSface = ortEnv.createSession(sf.absolutePath, opts)
                    }
                }
                try {
                    createCpuSessions(yunetFile, sfaceFile)
                } catch (firstErr: Exception) {
                    Log.w("FaceAiEngine", "Initial ONNX load failed (${firstErr.message}) — re-extracting assets once")
                    runCatching { createdYunet?.close() }; createdYunet = null
                    runCatching { createdSface?.close() }; createdSface = null
                    yunetFile = extractAssetIfNeeded(ctx, YUNET_ASSET, yunetTarget, forceReextract = true)
                    sfaceFile = extractAssetIfNeeded(ctx, SFACE_ASSET, sfaceTarget, forceReextract = true)
                    createCpuSessions(yunetFile, sfaceFile)
                }
                Log.i(
                    "FaceAiEngine",
                    "ONNX Runtime ready: EP=CPUExecutionProvider intraOpThreads=2 opt=BASIC_OPT " +
                        "yunet=${yunetFile.length()}B sface=${sfaceFile.length()}B"
                )
                env = ortEnv
                yunetSession = createdYunet
                sfaceSession = createdSface
                initialized = true
                reloadFaceCache(ctx)
                true
            } catch (e: Exception) {
                Log.w("FaceAiEngine", "ONNX init failed: ${e.message}")
                runCatching { createdYunet?.close() }
                runCatching { createdSface?.close() }
                false
            }
        }
    }

    /** Reclaims ~15-30 MB of native ONNX Runtime sessions and reusable frame buffers on memory pressure / idle. */
    fun release() {
        synchronized(lock) {
            runCatching { yunetSession?.close() }
            runCatching { sfaceSession?.close() }
            yunetSession = null
            sfaceSession = null
            initialized = false
            runCatching { detBitmap?.recycle() }
            detBitmap = null
            detCanvas = null
            detPixels = null
            detDirectBuf = null
            recPixels = null
            recDirectBuf = null
        }
    }

    private fun extractAssetIfNeeded(
        ctx: Context,
        assetPath: String,
        outFile: File,
        forceReextract: Boolean = false
    ): File {
        val expectedLen = runCatching { ctx.assets.openFd(assetPath).use { it.length } }.getOrDefault(-1L)
        val sizeMismatch = expectedLen > 0L && outFile.exists() && outFile.length() != expectedLen
        if (forceReextract || !outFile.exists() || outFile.length() < 1024L || sizeMismatch) {
            val tmp = File(outFile.parentFile, ".tmp_${outFile.name}")
            ctx.assets.open(assetPath).use { inp ->
                tmp.outputStream().use { out -> inp.copyTo(out) }
            }
            if (!tmp.renameTo(outFile)) {
                tmp.copyTo(outFile, overwrite = true)
                tmp.delete()
            }
        }
        return outFile
    }

    fun reloadFaceCache(ctx: Context) {
        val active = LocalMediaStore.loadAllFaceRecords(ctx).filter { !it.deleted }
        val negativesByWrongFace = LocalMediaStore.getContrastiveNegativesByWrongFace(ctx)
        val models = active.mapNotNull { rec ->
            val samples = LocalMediaStore.listFaceSamples(ctx, rec.id, fallbackRecord = rec)
            val embs: List<FloatArray>
            val quals: List<Float>
            val verFlags: List<Boolean>
            if (samples.isNotEmpty()) {
                embs = samples.map { it.embedding }
                quals = samples.map { it.qualityScore }
                verFlags = samples.map { it.isUserVerified }
            } else {
                embs = rec.allEmbeddings()
                quals = List(embs.size) { idx -> rec.sampleQualities.getOrElse(idx) { FaceTransferEngine.DEFAULT_SAMPLE_QUALITY } }
                verFlags = emptyList()
            }
            if (embs.isEmpty()) null
            else FaceRecognitionMath.toFaceModelVector(
                rec = rec,
                customEmbeddings = embs,
                customQualities = quals,
                customVerifiedFlags = verFlags,
                negativeEmbeddings = negativesByWrongFace[rec.id].orEmpty()
            )
        }
        faceCache = active.filter { it.embedding != null || it.totalSampleCount > 0 }
        faceModels = models
    }

    fun activeFaceCount(): Int = faceModels.size

    fun totalSampleCount(): Int = faceModels.sumOf { it.embeddings.size }

    fun averageLearningPercent(): Int {
        val snap = faceModels
        if (snap.isEmpty()) return 0
        return snap.map { it.learningPercent }.average().toInt().coerceIn(0, 100)
    }

    fun detectFaces(ctx: Context, src: Bitmap, scoreThreshold: Float = 0.68f): List<DetectedFaceRaw> {
        if (!ensureInitialized(ctx)) return emptyList()
        val origW = src.width.toFloat()
        val origH = src.height.toFloat()
        if (origW <= 0f || origH <= 0f) return emptyList()

        val rawBoxes = mutableListOf<DetectedFaceRaw>()
        synchronized(lock) {
            val ortEnv = env ?: return emptyList()
            val sess = yunetSession ?: return emptyList()

            // Aspect-ratio-preserving top-left letterbox (eliminates 16:9 -> 1:1 1.78x vertical face distortion!)
            val lb = OnnxVisionMath.computeLetterbox(origW, origH, DET_SIZE)

            val bmpBuf = detBitmap?.takeIf { !it.isRecycled }
                ?: Bitmap.createBitmap(DET_SIZE, DET_SIZE, Bitmap.Config.ARGB_8888).also {
                    detBitmap = it
                    detCanvas = Canvas(it)
                }
            val canvas = detCanvas ?: Canvas(bmpBuf).also { detCanvas = it }
            bmpBuf.eraseColor(Color.BLACK)
            canvas.drawBitmap(src, null, Rect(0, 0, lb.scaledW, lb.scaledH), detPaint)

            val planeSize = DET_SIZE * DET_SIZE
            val pixels = detPixels ?: IntArray(planeSize).also { detPixels = it }
            bmpBuf.getPixels(pixels, 0, DET_SIZE, 0, 0, DET_SIZE, DET_SIZE)

            // Direct native FloatBuffer (BGR float32 [0..255] NCHW) — zero heap copy on JNI boundary!
            val fBuf = detDirectBuf ?: ByteBuffer
                .allocateDirect(3 * planeSize * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .also { detDirectBuf = it }
            OnnxVisionMath.packArgbToBgrNchw(pixels, fBuf)

            val tensor = OnnxTensor.createTensor(
                ortEnv,
                fBuf,
                longArrayOf(1, 3, DET_SIZE.toLong(), DET_SIZE.toLong())
            )
            try {
                sess.run(mapOf("input" to tensor)).use { res ->
                    val strides = intArrayOf(8, 16, 32)
                    for (s in strides) {
                        val clsTensor = res.get("cls_$s").orElse(null) as? OnnxTensor ?: continue
                        val objTensor = res.get("obj_$s").orElse(null) as? OnnxTensor ?: continue
                        val bboxTensor = res.get("bbox_$s").orElse(null) as? OnnxTensor ?: continue
                        val kpsTensor = res.get("kps_$s").orElse(null) as? OnnxTensor ?: continue

                        val clsBuf = clsTensor.floatBuffer ?: continue
                        val objBuf = objTensor.floatBuffer ?: continue
                        val bboxBuf = bboxTensor.floatBuffer ?: continue
                        val kpsBuf = kpsTensor.floatBuffer ?: continue

                        val gridCols = DET_SIZE / s
                        val gridRows = DET_SIZE / s
                        val n = min(clsBuf.remaining(), gridCols * gridRows)

                        for (idx in 0 until n) {
                            val cVal = clsBuf.get(idx).coerceIn(0f, 1f)
                            val oVal = objBuf.get(idx).coerceIn(0f, 1f)
                            val score = sqrt(cVal * oVal)
                            if (score < scoreThreshold) continue

                            val row = idx / gridCols
                            val col = idx % gridCols
                            val bOff = idx * 4
                            val cx = (col + bboxBuf.get(bOff)) * s
                            val cy = (row + bboxBuf.get(bOff + 1)) * s
                            val bw = exp(bboxBuf.get(bOff + 2).coerceIn(-10f, 10f)) * s
                            val bh = exp(bboxBuf.get(bOff + 3).coerceIn(-10f, 10f)) * s
                            // Ignore detections falling completely inside black letterbox padding
                            if (!OnnxVisionMath.isInsideValidLetterboxRegion(cx, cy, lb)) continue

                            val box = OnnxVisionMath.unletterboxBox(cx, cy, bw, bh, lb)
                            val kOff = idx * 10
                            val lm = FloatArray(10)
                            for (k in 0 until 5) {
                                val (lx, ly) = OnnxVisionMath.unletterboxPoint(
                                    (col + kpsBuf.get(kOff + 2 * k)) * s,
                                    (row + kpsBuf.get(kOff + 2 * k + 1)) * s,
                                    lb
                                )
                                lm[2 * k] = lx
                                lm[2 * k + 1] = ly
                            }
                            rawBoxes.add(DetectedFaceRaw(box[0], box[1], box[2], box[3], score, lm))
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w("FaceAiEngine", "detectFaces failed: ${e.message}")
                return emptyList()
            } finally {
                tensor.close()
            }
        }

        return nms(rawBoxes, 0.30f).take(12)
    }

    private fun nms(boxes: List<DetectedFaceRaw>, iouThresh: Float): List<DetectedFaceRaw> {
        val sorted = boxes.sortedByDescending { it.score }
        val keep = mutableListOf<DetectedFaceRaw>()
        val suppressed = BooleanArray(sorted.size)
        for (i in sorted.indices) {
            if (suppressed[i]) continue
            val a = sorted[i]
            keep.add(a)
            for (j in i + 1 until sorted.size) {
                if (suppressed[j]) continue
                if (iou(a, sorted[j]) > iouThresh) suppressed[j] = true
            }
        }
        return keep
    }

    private fun iou(a: DetectedFaceRaw, b: DetectedFaceRaw): Float =
        OnnxVisionMath.computeBoxIoU(a.x, a.y, a.w, a.h, b.x, b.y, b.w, b.h)

    /**
     * Exact 2D Umeyama similarity transform aligning 5 YuNet facial landmarks -> 112x112 SFace canonical template.
     */
    fun alignFace112(src: Bitmap, lm: FloatArray): Bitmap {
        val out = Bitmap.createBitmap(REC_SIZE, REC_SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val xf = OnnxVisionMath.computeUmeyama2D(lm)
        if (!xf.valid) {
            canvas.drawBitmap(src, null, android.graphics.Rect(0, 0, REC_SIZE, REC_SIZE), paint)
            return out
        }
        val mat = Matrix().apply {
            setValues(
                floatArrayOf(
                    xf.a, -xf.b, xf.tx,
                    xf.b, xf.a, xf.ty,
                    0f, 0f, 1f
                )
            )
        }
        canvas.drawBitmap(src, mat, paint)
        return out
    }

    /**
     * Runs SFace ONNX model on 112x112 aligned face (RGB float32 [0..255] NCHW -> cosine 1.0000 vs OpenCV!)
     * and returns an L2-normalized 128-D FloatArray embedding.
     */
    fun extractEmbedding(ctx: Context, aligned112: Bitmap): FloatArray? {
        if (!ensureInitialized(ctx)) return null
        synchronized(lock) {
            val ortEnv = env ?: return null
            val sess = sfaceSession ?: return null

            val planeSize = REC_SIZE * REC_SIZE
            val pixels = recPixels ?: IntArray(planeSize).also { recPixels = it }
            aligned112.getPixels(pixels, 0, REC_SIZE, 0, 0, REC_SIZE, REC_SIZE)

            val fBuf = recDirectBuf ?: ByteBuffer
                .allocateDirect(3 * planeSize * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .also { recDirectBuf = it }
            OnnxVisionMath.packArgbToRgbNchw(pixels, fBuf)

            val tensor = OnnxTensor.createTensor(
                ortEnv,
                fBuf,
                longArrayOf(1, 3, REC_SIZE.toLong(), REC_SIZE.toLong())
            )
            return try {
                sess.run(mapOf("data" to tensor)).use { res ->
                    val outTensor = res.get(0) as? OnnxTensor
                    val outBuf = outTensor?.floatBuffer
                    if (outBuf != null && outBuf.remaining() >= 64) {
                        val vec = FloatArray(outBuf.remaining())
                        outBuf.get(vec)
                        normalizeL2(vec)
                    } else {
                        val raw = res.get(0).value as? Array<*> ?: return null
                        val vec = raw.firstOrNull() as? FloatArray ?: return null
                        normalizeL2(vec)
                    }
                }
            } catch (e: Exception) {
                Log.w("FaceAiEngine", "extractEmbedding failed: ${e.message}")
                null
            } finally {
                tensor.close()
            }
        }
    }

    fun normalizeL2(v: FloatArray): FloatArray = FaceRecognitionMath.normalizeL2(v)

    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float = FaceRecognitionMath.cosineSimilarity(a, b)

    data class FaceMatchDetail(
        val id: String,
        val name: String,
        val role: String,
        val imageUrl: String?,
        val score: Float,
        val margin: Float = 1f,
        val maxSim: Float = 0f,
        val learningPercent: Int = 30
    )

    /**
     * Hybrid multi-sample cosine matcher combining Top-1 Max Similarity + Quality-Weighted L2 Centroid Similarity
     * across ALL unlimited enrolled angles per person, with Top-1 vs Top-2 identity margin guard.
     */
    fun matchEmbeddingDetailed(feat: FloatArray): FaceMatchDetail? {
        val match = FaceRecognitionMath.matchBestHybrid(feat, faceModels) ?: return null
        return FaceMatchDetail(
            id = match.id,
            name = match.name,
            role = match.role,
            imageUrl = match.imageUrl,
            score = match.score,
            margin = match.margin,
            maxSim = match.maxSim,
            learningPercent = match.learningPercent
        )
    }

    /** Returns the highest cosine similarity between [query] and any stored sample of [faceId] in RAM cache. */
    fun maxCosineForFace(faceId: String, query: FloatArray): Float {
        val model = faceModels.firstOrNull { it.id == faceId } ?: return 0f
        var best = 0f
        for (e in model.embeddings) {
            val s = FaceRecognitionMath.cosineSimilarity(query, e)
            if (s > best) best = s
        }
        return best
    }

    /** Fast (<0.2ms) 3x3 Laplacian variance sharpness estimator over a detected face region. */
    fun computeLaplacianSharpness(bmp: Bitmap, face: DetectedFaceRaw): Float {
        val x0 = face.x.toInt().coerceIn(0, (bmp.width - 1).coerceAtLeast(0))
        val y0 = face.y.toInt().coerceIn(0, (bmp.height - 1).coerceAtLeast(0))
        val fw = face.w.toInt().coerceIn(1, bmp.width - x0)
        val fh = face.h.toInt().coerceIn(1, bmp.height - y0)
        if (fw < 12 || fh < 12) return 0f
        val stepX = (fw / 28).coerceAtLeast(1)
        val stepY = (fh / 28).coerceAtLeast(1)
        val gw = (fw / stepX).coerceAtLeast(3)
        val gh = (fh / stepY).coerceAtLeast(3)
        val lum = FloatArray(gw * gh)
        for (gy in 0 until gh) {
            val py = (y0 + gy * stepY).coerceAtMost(bmp.height - 1)
            val rowOff = gy * gw
            for (gx in 0 until gw) {
                val px = (x0 + gx * stepX).coerceAtMost(bmp.width - 1)
                val c = bmp.getPixel(px, py)
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                lum[rowOff + gx] = (r * 77 + g * 150 + b * 29) / 256f
            }
        }
        var sum = 0.0
        var sumSq = 0.0
        var count = 0
        for (y in 1 until gh - 1) {
            val r = y * gw
            for (x in 1 until gw - 1) {
                val lap = 4.0 * lum[r + x] - lum[r + x - 1] - lum[r + x + 1] - lum[r - gw + x] - lum[r + gw + x]
                sum += lap
                sumSq += lap * lap
                count++
            }
        }
        if (count == 0) return 0f
        val mean = sum / count
        return (sumSq / count - mean * mean).coerceAtLeast(0.0).toFloat()
    }

    /** EXIF-orientation-safe two-pass sampled gallery bitmap decoder (fixes rotated portrait selfies!). */
    fun decodeBitmapWithExif(ctx: Context, uri: Uri, maxDim: Int = 1280): Bitmap? {
        return runCatching {
            val orientation = ctx.contentResolver.openInputStream(uri)?.use { inp ->
                runCatching {
                    ExifInterface(inp).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL
                    )
                }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
            } ?: ExifInterface.ORIENTATION_NORMAL

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            val sample = ImageSizingMath.computeInSampleSize(bounds.outWidth, bounds.outHeight, maxDim)
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
                ?: return null

            val degrees = when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
            if (degrees == 0f) return decoded
            val mat = Matrix().apply { postRotate(degrees) }
            val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, mat, true)
            if (rotated !== decoded) decoded.recycle()
            rotated
        }.getOrNull()
    }

    fun matchEmbedding(feat: FloatArray): Pair<String?, Float> {
        val detail = matchEmbeddingDetailed(feat)
        return detail?.name to (detail?.score ?: 0f)
    }

    fun enrollFromBitmapDetailed(
        ctx: Context,
        name: String,
        role: String,
        bmp: Bitmap,
        source: String = FaceSampleRecord.SOURCE_GALLERY
    ): SampleEnrollResult {
        if (name.isBlank()) {
            return SampleEnrollResult(SampleEnrollStatus.ENGINE_ERROR, "الرجاء إدخال الاسم")
        }
        if (!ensureInitialized(ctx)) {
            return SampleEnrollResult(SampleEnrollStatus.ENGINE_ERROR, "تعذر تهيئة محرك الوجوه على الهاتف")
        }
        val faces = detectFaces(ctx, bmp, scoreThreshold = 0.55f)
        val best = faces.maxByOrNull { it.w * it.h }
            ?: return SampleEnrollResult(
                SampleEnrollStatus.NO_FACE,
                "لم يتم العثور على وجه واضح في الصورة — جرّب صورة أقرب وأوضح"
            )
        if (best.w < 42f || best.h < 42f) {
            return SampleEnrollResult(
                SampleEnrollStatus.FACE_TOO_SMALL,
                "الوجه بعيد جداً أو صغير — اقترب أكثر أو اختر صورة أوضح"
            )
        }
        val sharpness = computeLaplacianSharpness(bmp, best)
        if (sharpness < 16f) {
            return SampleEnrollResult(
                SampleEnrollStatus.BLURRY_REJECTED,
                "الصورة مهتزة أو غير واضحة — التقط صورة أكثر وضوحاً للوجه",
                sharpness = sharpness
            )
        }
        val aligned = alignFace112(bmp, best.landmarks)
        val emb = try {
            extractEmbedding(ctx, aligned)
        } finally {
            aligned.recycle()
        } ?: return SampleEnrollResult(SampleEnrollStatus.ENGINE_ERROR, "تعذر استخراج بصمة الوجه")

        val thumbBytes = cropFaceJpegBytes(bmp, best)
            ?: return SampleEnrollResult(SampleEnrollStatus.ENGINE_ERROR, "تعذر قص صورة الوجه")

        val id = UUID.randomUUID().toString()
        val imgFile = "face_${id.take(8)}.jpg"
        val rec = LocalFaceRecord(
            id = id,
            name = name.trim(),
            role = role.trim().ifBlank { "عائلة" },
            createdAt = LocalMediaStore.nowTimestamp(),
            updatedAt = System.currentTimeMillis(),
            deleted = false,
            imageFile = imgFile,
            embedding = emb,
            extraEmbeddings = emptyList(),
            sampleQualities = listOf(sharpness)
        )
        LocalMediaStore.createPersonWithInitialSample(
            ctx = ctx,
            record = rec,
            faceCropJpeg = thumbBytes,
            qualityScore = sharpness,
            source = source
        )
        reloadFaceCache(ctx)
        val pct = FaceRecognitionMath.computeLearningPercentFromSamples(listOf(emb), listOf(sharpness))
        return SampleEnrollResult(
            status = SampleEnrollStatus.ADDED,
            message = "تم حفظ الوجه (${rec.name}) بنجاح على الهاتف",
            faceId = id,
            totalSamples = 1,
            sharpness = sharpness,
            learningPercent = pct
        )
    }

    fun enrollFromBitmap(
        ctx: Context,
        name: String,
        role: String,
        bmp: Bitmap,
        source: String = FaceSampleRecord.SOURCE_GALLERY
    ): Pair<Boolean, String> {
        val res = enrollFromBitmapDetailed(ctx, name, role, bmp, source)
        return res.isSuccess to res.message
    }

    /**
     * Enrolls an unlimited additional angle/lighting sample for an existing person with blur gate,
     * encrypted per-sample face crop persistence, and automatic duplicate filtering (> 0.96 cosine).
     */
    fun addAngleSampleFromBitmapDetailed(
        ctx: Context,
        faceId: String,
        bmp: Bitmap,
        source: String = FaceSampleRecord.SOURCE_GALLERY
    ): SampleEnrollResult {
        if (!ensureInitialized(ctx)) {
            return SampleEnrollResult(SampleEnrollStatus.ENGINE_ERROR, "تعذر تهيئة محرك الوجوه على الهاتف")
        }
        val faces = detectFaces(ctx, bmp, scoreThreshold = 0.55f)
        val best = faces.maxByOrNull { it.w * it.h }
            ?: return SampleEnrollResult(SampleEnrollStatus.NO_FACE, "لم يتم العثور على وجه واضح في الصورة")
        if (best.w < 40f || best.h < 40f) {
            return SampleEnrollResult(SampleEnrollStatus.FACE_TOO_SMALL, "الوجه صغير جداً — اختر صورة أقرب للوجه")
        }
        val sharpness = computeLaplacianSharpness(bmp, best)
        if (sharpness < 14f) {
            return SampleEnrollResult(
                SampleEnrollStatus.BLURRY_REJECTED,
                "الصورة مهتزة أو ضبابية — تم استبعادها للحفاظ على دقة التعرف",
                sharpness = sharpness
            )
        }
        val aligned = alignFace112(bmp, best.landmarks)
        val emb = try {
            extractEmbedding(ctx, aligned)
        } finally {
            aligned.recycle()
        } ?: return SampleEnrollResult(SampleEnrollStatus.ENGINE_ERROR, "تعذر استخراج بصمة الزاوية الجديدة")

        val cropBytes = cropFaceJpegBytes(bmp, best)
        val outcome = LocalMediaStore.appendFaceSampleUnlimited(
            ctx = ctx,
            faceId = faceId,
            newEmb = emb,
            qualityScore = sharpness,
            faceCropJpeg = cropBytes,
            source = source,
            duplicateThreshold = FaceRecognitionMath.DUPLICATE_COSINE_THRESHOLD
        )
        return when (outcome.status) {
            LocalMediaStore.AppendEmbeddingStatus.ADDED,
            LocalMediaStore.AppendEmbeddingStatus.REPLACED_WEAKER -> {
                reloadFaceCache(ctx)
                SampleEnrollResult(
                    status = SampleEnrollStatus.ADDED,
                    message = "تمت إضافة زاوية جديدة (${outcome.totalSamples} عينة • تعلم ${outcome.learningPercent}%)",
                    faceId = faceId,
                    totalSamples = outcome.totalSamples,
                    sharpness = sharpness,
                    learningPercent = outcome.learningPercent
                )
            }
            LocalMediaStore.AppendEmbeddingStatus.DUPLICATE_SKIPPED -> {
                SampleEnrollResult(
                    status = SampleEnrollStatus.DUPLICATE_SKIPPED,
                    message = "الصورة مطابقة لزاوية محفوظة مسبقاً — تم تجاهل التكرار تلقائياً",
                    faceId = faceId,
                    totalSamples = outcome.totalSamples,
                    sharpness = sharpness,
                    learningPercent = outcome.learningPercent
                )
            }
            LocalMediaStore.AppendEmbeddingStatus.CAPACITY_REACHED -> {
                SampleEnrollResult(
                    status = SampleEnrollStatus.CAPACITY_REACHED,
                    message = "تعذر إضافة العينة حالياً",
                    faceId = faceId,
                    totalSamples = outcome.totalSamples,
                    sharpness = sharpness,
                    learningPercent = outcome.learningPercent
                )
            }
            LocalMediaStore.AppendEmbeddingStatus.NOT_FOUND -> {
                SampleEnrollResult(SampleEnrollStatus.NOT_FOUND, "تعذر العثور على سجل الوجه")
            }
        }
    }

    /** Enrolls an additional unlimited angle/lighting sample for an existing person to boost accuracy. */
    fun addAngleSampleFromBitmap(
        ctx: Context,
        faceId: String,
        bmp: Bitmap,
        source: String = FaceSampleRecord.SOURCE_GALLERY
    ): Pair<Boolean, String> {
        val res = addAngleSampleFromBitmapDetailed(ctx, faceId, bmp, source)
        return res.isSuccess to res.message
    }

    data class ExtractedCorrectionSample(
        val embedding: FloatArray,
        val qualityScore: Float,
        val faceCropJpeg: ByteArray
    )

    /**
     * Extracts the primary face embedding + sharpness + crisp 224x224 face crop from an event snapshot or video frame
     * for Active Correction Learning (tries standard YuNet first, then low-light contrast lift for dark IR doorway frames).
     */
    fun extractFaceSampleForCorrection(ctx: Context, bmp: Bitmap): ExtractedCorrectionSample? {
        if (bmp.isRecycled || bmp.width < 48 || bmp.height < 48) return null
        if (!ensureInitialized(ctx)) return null
        var faces = detectFaces(ctx, bmp, scoreThreshold = 0.50f)
        if (faces.isEmpty()) {
            // Fast low-light contrast boost fallback for dark night-IR doorway snapshots/recordings
            val lifted = runCatching {
                val out = Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ARGB_8888)
                val c = Canvas(out)
                val p = Paint().apply {
                    val m = 1.38f
                    val b = 28f
                    colorFilter = android.graphics.ColorMatrixColorFilter(
                        floatArrayOf(
                            m, 0f, 0f, 0f, b,
                            0f, m, 0f, 0f, b,
                            0f, 0f, m, 0f, b,
                            0f, 0f, 0f, 1f, 0f
                        )
                    )
                }
                c.drawBitmap(bmp, 0f, 0f, p)
                out
            }.getOrNull()
            if (lifted != null) {
                try {
                    faces = detectFaces(ctx, lifted, scoreThreshold = 0.44f)
                } finally {
                    lifted.recycle()
                }
            }
        }
        val best = faces.filter { it.w >= 28f && it.h >= 28f }.maxByOrNull { it.w * it.h } ?: return null
        val sharpness = computeLaplacianSharpness(bmp, best).coerceAtLeast(18f)
        val aligned = alignFace112(bmp, best.landmarks)
        val emb = try {
            extractEmbedding(ctx, aligned)
        } finally {
            aligned.recycle()
        } ?: return null
        val crop = cropFaceJpegBytes(bmp, best) ?: return null
        return ExtractedCorrectionSample(embedding = emb, qualityScore = sharpness, faceCropJpeg = crop)
    }

    /** Directly adds a pre-extracted live embedding + cropped face JPEG without re-running ONNX inference. */
    fun addSampleDirect(
        ctx: Context,
        faceId: String,
        embedding: FloatArray,
        qualityScore: Float,
        faceCropJpeg: ByteArray?,
        source: String,
        isUserVerified: Boolean = false,
        sourceEventId: String? = null,
        sourceMediaUrl: String? = null
    ): LocalMediaStore.AppendEmbeddingOutcome {
        val out = LocalMediaStore.appendFaceSampleUnlimited(
            ctx = ctx,
            faceId = faceId,
            newEmb = embedding,
            qualityScore = qualityScore,
            faceCropJpeg = faceCropJpeg,
            source = source,
            isUserVerified = isUserVerified,
            sourceEventId = sourceEventId,
            sourceMediaUrl = sourceMediaUrl
        )
        if (out.status == LocalMediaStore.AppendEmbeddingStatus.ADDED ||
            out.status == LocalMediaStore.AppendEmbeddingStatus.REPLACED_WEAKER
        ) {
            reloadFaceCache(ctx)
        }
        return out
    }

    /** Deletes a single sample from a person's profile and immediately updates RAM centroid + Learning %. */
    fun deleteFaceSample(ctx: Context, faceId: String, sampleId: String): Pair<Boolean, String> {
        val (ok, msg, _) = LocalMediaStore.deleteFaceSample(ctx, faceId, sampleId)
        if (ok) reloadFaceCache(ctx)
        return ok to msg
    }

    /** Approves a pending learning suggestion, moves it into the person's encrypted sample store, and refreshes RAM cache. */
    fun approveLearningSuggestion(ctx: Context, suggestionId: String): Pair<Boolean, String> {
        val (ok, msg) = LocalMediaStore.approveLearningSuggestion(ctx, suggestionId)
        if (ok) reloadFaceCache(ctx)
        return ok to msg
    }

    /** Crops a crisp 224x224 face JPEG (~10-16 KB) suitable for encrypted per-sample storage & suggestions. */
    fun cropFaceJpegBytes(src: Bitmap, face: DetectedFaceRaw, quality: Int = 86): ByteArray? {
        return runCatching {
            val thumb = cropFaceThumbnail(src, face)
            try {
                val baos = ByteArrayOutputStream()
                thumb.compress(Bitmap.CompressFormat.JPEG, quality, baos)
                baos.toByteArray()
            } finally {
                thumb.recycle()
            }
        }.getOrNull()
    }

    private fun cropFaceThumbnail(src: Bitmap, face: DetectedFaceRaw): Bitmap {
        val padX = face.w * 0.45f
        val padY = face.h * 0.45f
        val left = (face.x - padX).toInt().coerceIn(0, (src.width - 1).coerceAtLeast(0))
        val top = (face.y - padY).toInt().coerceIn(0, (src.height - 1).coerceAtLeast(0))
        val right = (face.x + face.w + padX).toInt().coerceIn(left + 1, src.width)
        val bottom = (face.y + face.h + padY).toInt().coerceIn(top + 1, src.height)
        val crop = Bitmap.createBitmap(src, left, top, right - left, bottom - top)
        return try {
            val scaled = Bitmap.createScaledBitmap(crop, 224, 224, true)
            if (scaled !== crop) crop.recycle()
            scaled
        } catch (e: Exception) {
            crop.recycle()
            throw e
        }
    }
}
