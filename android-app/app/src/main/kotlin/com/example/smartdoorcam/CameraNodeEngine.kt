package com.example.smartdoorcam

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Sensitivity levels for Camera Node local motion & audio detection.
 */
enum class CameraNodeSensitivity(val wireValue: String, val labelAr: String) {
    LOW("low", "منخفضة"),
    MEDIUM("medium", "متوسطة"),
    HIGH("high", "عالية");

    companion object {
        fun fromWire(raw: String?): CameraNodeSensitivity = when (raw?.trim()?.lowercase()) {
            "low" -> LOW
            "high" -> HIGH
            else -> MEDIUM
        }
    }
}

/**
 * Neutral alert categories emitted by the Camera Node local detector.
 */
enum class CameraNodeAlertKind(
    val wireValue: String,
    val severity: String,
    val titleAr: String,
    val detailsAr: String
) {
    MOTION(
        wireValue = "room_motion",
        severity = "warn",
        titleAr = "حركة في الكاميرا الإضافية",
        detailsAr = "تم رصد حركة في الغرفة"
    ),
    INTENSE_MOTION(
        wireValue = "room_intense_motion",
        severity = "critical",
        titleAr = "حركة مفاجئة ومتواصلة",
        detailsAr = "تم رصد حركة قوية ومستمرة في الغرفة"
    ),
    LOUD_SOUND(
        wireValue = "room_sound",
        severity = "critical",
        titleAr = "رصد صوت مرتفع",
        detailsAr = "تم رصد صوت مرتفع أو نداء في الغرفة"
    ),
    COMBINED_URGENT(
        wireValue = "room_urgent",
        severity = "critical",
        titleAr = "تنبيه فوري — صوت وحركة",
        detailsAr = "تم رصد صوت مرتفع وحركة مفاجئة معًا"
    )
}

/**
 * Live status snapshot published (encrypted via `SDCSIG1:`) by the Camera Node to family viewers.
 */
data class CameraNodeStatusSnapshot(
    val online: Boolean = false,
    val monitoring: Boolean = false,
    val streaming: Boolean = false,
    val cameraName: String = "كاميرا الغرفة",
    val batteryPct: Int = -1,
    val charging: Boolean = false,
    val torchOn: Boolean = false,
    val frontCamera: Boolean = false,
    val hdQuality: Boolean = true,
    val motionEnabled: Boolean = true,
    val audioEnabled: Boolean = true,
    val updatedAtMs: Long = 0L
)

/**
 * Pure-Kotlin Zero-Knowledge E2EE codec (`SDCSIG1:`) for WebRTC signaling, commands, and status heartbeats.
 * Reuses the exact 32-byte Family E2EE Key (`SecureCredentialsStore.loadFcmE2eeSecret`) with dedicated AAD.
 */
object CameraNodeCrypto {
    const val WIRE_PREFIX = "SDCSIG1:"
    const val MAX_WIRE_BYTES = 36 * 1024
    private const val IV_LEN = 12
    private const val TAG_LEN = 16
    private const val TAG_BITS = 128
    private val AAD_BYTES = "SDCSIG1:webrtc:v1".toByteArray(Charsets.UTF_8)
    private val rng = SecureRandom()

    fun encryptJson(plaintextJson: String, key32: ByteArray): String? {
        if (key32.size != FcmPrivacyEngine.KEY_BYTES_LEN) return null
        val plain = plaintextJson.toByteArray(Charsets.UTF_8)
        if (plain.isEmpty() || plain.size > 26 * 1024) return null
        return try {
            val iv = ByteArray(IV_LEN).also { rng.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key32, "AES"), GCMParameterSpec(TAG_BITS, iv))
            cipher.updateAAD(AAD_BYTES)
            val ctAndTag = cipher.doFinal(plain)
            val combined = ByteArray(IV_LEN + ctAndTag.size)
            System.arraycopy(iv, 0, combined, 0, IV_LEN)
            System.arraycopy(ctAndTag, 0, combined, IV_LEN, ctAndTag.size)
            val wire = WIRE_PREFIX + Base64.getEncoder().encodeToString(combined)
            if (wire.toByteArray(Charsets.UTF_8).size <= MAX_WIRE_BYTES) wire else null
        } catch (_: Exception) {
            null
        }
    }

    fun decryptJson(wire: String?, key32: ByteArray?): String? {
        val trimmed = wire?.trim().orEmpty()
        if (key32 == null || key32.size != FcmPrivacyEngine.KEY_BYTES_LEN) return null
        if (!trimmed.startsWith(WIRE_PREFIX)) return null
        if (trimmed.toByteArray(Charsets.UTF_8).size > MAX_WIRE_BYTES) return null
        val raw = try {
            Base64.getDecoder().decode(trimmed.substring(WIRE_PREFIX.length))
        } catch (_: Exception) {
            return null
        }
        if (raw.size < IV_LEN + TAG_LEN + 2) return null
        return try {
            val iv = raw.copyOfRange(0, IV_LEN)
            val ctAndTag = raw.copyOfRange(IV_LEN, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key32, "AES"), GCMParameterSpec(TAG_BITS, iv))
            cipher.updateAAD(AAD_BYTES)
            val plain = cipher.doFinal(ctAndTag)
            String(plain, Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Result of analyzing one downsampled luma frame on the Camera Node.
 */
data class MotionAnalysisResult(
    val motionDetected: Boolean,
    val intenseSustainedMotion: Boolean,
    val changedRatio: Float,
    val globalMeanShift: Float,
    val intenseStreak: Int
)

/**
 * Pure-Kotlin low-CPU local visual motion + sudden/sustained movement detector.
 * Rejects whole-frame exposure/light jumps (`|globalMeanShift| > 30`) while catching
 * both normal motion and sustained high-energy movement streaks.
 */
class CameraNodeMotionDetector {
    private var prevLuma: ByteArray? = null
    private var prevMean: Float = 0f
    private var intenseStreak: Int = 0
    private var normalStreak: Int = 0

    fun reset() {
        prevLuma = null
        prevMean = 0f
        intenseStreak = 0
        normalStreak = 0
    }

    fun analyzeFrame(
        luma: ByteArray,
        sensitivity: CameraNodeSensitivity
    ): MotionAnalysisResult {
        if (luma.isEmpty()) {
            return MotionAnalysisResult(false, false, 0f, 0f, 0)
        }
        var sum = 0L
        for (b in luma) sum += (b.toInt() and 0xFF)
        val curMean = sum.toFloat() / luma.size.toFloat()

        val prev = prevLuma
        if (prev == null || prev.size != luma.size) {
            prevLuma = luma.copyOf()
            prevMean = curMean
            return MotionAnalysisResult(false, false, 0f, 0f, 0)
        }

        val meanShift = abs(curMean - prevMean)
        val pixelThreshold = when (sensitivity) {
            CameraNodeSensitivity.HIGH -> 18
            CameraNodeSensitivity.MEDIUM -> 24
            CameraNodeSensitivity.LOW -> 32
        }
        val minNormalRatio = when (sensitivity) {
            CameraNodeSensitivity.HIGH -> 0.025f
            CameraNodeSensitivity.MEDIUM -> 0.050f
            CameraNodeSensitivity.LOW -> 0.080f
        }
        val minIntenseRatio = when (sensitivity) {
            CameraNodeSensitivity.HIGH -> 0.065f
            CameraNodeSensitivity.MEDIUM -> 0.095f
            CameraNodeSensitivity.LOW -> 0.135f
        }

        var changed = 0
        for (i in luma.indices) {
            val d = abs((luma[i].toInt() and 0xFF) - (prev[i].toInt() and 0xFF))
            if (d >= pixelThreshold) changed++
        }
        val ratio = changed.toFloat() / luma.size.toFloat()

        // Update reference frame cleanly
        System.arraycopy(luma, 0, prev, 0, luma.size)
        prevMean = curMean

        // Reject whole-frame AGC / room light switch jumps
        if (meanShift > 30f || ratio > 0.72f) {
            intenseStreak = 0
            normalStreak = 0
            return MotionAnalysisResult(false, false, ratio, meanShift, 0)
        }

        if (ratio >= minNormalRatio) {
            normalStreak++
        } else {
            normalStreak = 0
        }

        if (ratio >= minIntenseRatio) {
            intenseStreak++
        } else if (intenseStreak > 0) {
            intenseStreak--
        }

        val motionHit = normalStreak >= 3
        val intenseHit = intenseStreak >= 4
        return MotionAnalysisResult(
            motionDetected = motionHit,
            intenseSustainedMotion = intenseHit,
            changedRatio = ratio,
            globalMeanShift = meanShift,
            intenseStreak = intenseStreak
        )
    }

    companion object {
        /** Battery-aware visual polling cadence so unplugged Redmi 8A runs for many hours. */
        fun resolveAnalysisIntervalMs(batteryPct: Int, isCharging: Boolean): Long = when {
            isCharging -> 260L          // ~3.8 FPS when plugged in
            batteryPct in 0..20 -> 900L // ~1.1 FPS low-battery saver
            else -> 450L                // ~2.2 FPS normal battery mode
        }
    }
}

/**
 * Result of analyzing one PCM16 audio chunk (~250ms @ 16kHz).
 */
data class AudioAnalysisResult(
    val loudSoundDetected: Boolean,
    val sharpVocalBurst: Boolean,
    val rmsNorm: Float,
    val peakNorm: Float,
    val noiseFloor: Float,
    val zeroCrossingRate: Float
)

/**
 * Pure-Kotlin continuous local audio & loud-voice/distress-sound detector with adaptive noise floor.
 * Filters out steady ambient fan/AC hum while triggering within ~0.5s on loud shouts or sudden noise bursts.
 */
class CameraNodeAudioDetector {
    private var ambientFloor: Float = 0.015f
    private var initialized: Boolean = false
    private var loudStreak: Int = 0
    private var sharpStreak: Int = 0

    fun reset() {
        ambientFloor = 0.015f
        initialized = false
        loudStreak = 0
        sharpStreak = 0
    }

    fun analyzePcm16(
        samples: ShortArray,
        length: Int = samples.size,
        sensitivity: CameraNodeSensitivity
    ): AudioAnalysisResult {
        val count = length.coerceAtMost(samples.size)
        if (count <= 1) {
            return AudioAnalysisResult(false, false, 0f, 0f, ambientFloor, 0f)
        }

        var sumSq = 0.0
        var maxAbs = 0
        var zeroCrossings = 0
        var prevSign = samples[0] >= 0

        for (i in 0 until count) {
            val s = samples[i].toInt()
            val a = abs(s)
            if (a > maxAbs) maxAbs = a
            val norm = s / 32768.0
            sumSq += norm * norm
            val curSign = s >= 0
            if (i > 0 && curSign != prevSign) {
                zeroCrossings++
            }
            prevSign = curSign
        }

        val rms = sqrt(sumSq / count.toDouble()).toFloat()
        val peak = (maxAbs / 32768.0).toFloat()
        val zcr = zeroCrossings.toFloat() / count.toFloat()

        if (!initialized) {
            ambientFloor = rms.coerceIn(0.008f, 0.08f)
            initialized = true
        }

        val minRmsThreshold = when (sensitivity) {
            CameraNodeSensitivity.HIGH -> 0.085f
            CameraNodeSensitivity.MEDIUM -> 0.145f
            CameraNodeSensitivity.LOW -> 0.210f
        }
        val minSnrMultiplier = when (sensitivity) {
            CameraNodeSensitivity.HIGH -> 3.0f
            CameraNodeSensitivity.MEDIUM -> 3.8f
            CameraNodeSensitivity.LOW -> 4.6f
        }
        val effectiveThreshold = maxOf(minRmsThreshold, ambientFloor * minSnrMultiplier)
        val isLoudNow = rms >= effectiveThreshold || peak >= (effectiveThreshold * 3.2f).coerceAtMost(0.92f)
        // Vocal / sharp distress bursts typically exhibit mid-to-high ZCR (0.05..0.38) + high energy
        val isSharpNow = isLoudNow && zcr in 0.045f..0.42f && rms >= effectiveThreshold * 1.15f

        if (isLoudNow) {
            loudStreak++
        } else {
            loudStreak = 0
            // Gently adapt ambient floor only on non-alert frames (prevents alarm self-masking!)
            ambientFloor = (ambientFloor * 0.94f + rms * 0.06f).coerceIn(0.008f, 0.10f)
        }

        if (isSharpNow) {
            sharpStreak++
        } else if (sharpStreak > 0) {
            sharpStreak--
        }

        val loudConfirmed = loudStreak >= 2
        val sharpConfirmed = sharpStreak >= 2
        return AudioAnalysisResult(
            loudSoundDetected = loudConfirmed,
            sharpVocalBurst = sharpConfirmed,
            rmsNorm = rms,
            peakNorm = peak,
            noiseFloor = ambientFloor,
            zeroCrossingRate = zcr
        )
    }
}

/**
 * Thread-safe pure-Kotlin alert fusion & cooldown policy combining local motion + audio detectors.
 * Called concurrently from both `CamNodeCamera2` and `CamNodeAudio` threads.
 */
class CameraNodeAlertPolicy(
    private val normalCooldownMs: Long = 60_000L,
    private val criticalCooldownMs: Long = 30_000L,
    private val fusionWindowMs: Long = 6_000L
) {
    private var lastMotionAtMs: Long = 0L
    private var lastSoundAtMs: Long = 0L
    private var lastAlertAtMs: Long = 0L
    private var lastAlertWasCritical: Boolean = false

    @Synchronized
    fun reset() {
        lastMotionAtMs = 0L
        lastSoundAtMs = 0L
        lastAlertAtMs = 0L
        lastAlertWasCritical = false
    }

    @Synchronized
    fun evaluate(
        nowMs: Long,
        motionEnabled: Boolean,
        audioEnabled: Boolean,
        motion: MotionAnalysisResult?,
        audio: AudioAnalysisResult?
    ): CameraNodeAlertKind? {
        val mHit = motionEnabled && (motion?.motionDetected == true)
        val mIntense = motionEnabled && (motion?.intenseSustainedMotion == true)
        val aHit = audioEnabled && (audio?.loudSoundDetected == true || audio?.sharpVocalBurst == true)

        if (mHit || mIntense) lastMotionAtMs = nowMs
        if (aHit) lastSoundAtMs = nowMs

        val recentMotion = motionEnabled && lastMotionAtMs > 0L && (nowMs - lastMotionAtMs) <= fusionWindowMs
        val recentSound = audioEnabled && lastSoundAtMs > 0L && (nowMs - lastSoundAtMs) <= fusionWindowMs

        val candidate: CameraNodeAlertKind = when {
            (aHit && recentMotion) || ((mHit || mIntense) && recentSound) -> CameraNodeAlertKind.COMBINED_URGENT
            mIntense -> CameraNodeAlertKind.INTENSE_MOTION
            aHit -> CameraNodeAlertKind.LOUD_SOUND
            mHit -> CameraNodeAlertKind.MOTION
            else -> return null
        }

        val isCritical = candidate != CameraNodeAlertKind.MOTION
        val elapsed = nowMs - lastAlertAtMs
        val allowed = when {
            lastAlertAtMs == 0L -> true
            isCritical && !lastAlertWasCritical -> true // Immediate escalation from normal motion to urgent!
            isCritical -> elapsed >= criticalCooldownMs
            else -> elapsed >= normalCooldownMs
        }
        if (!allowed) return null

        lastAlertAtMs = nowMs
        lastAlertWasCritical = isCritical
        return candidate
    }
}
