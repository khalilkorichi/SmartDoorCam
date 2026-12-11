package com.example.smartdoorcam

import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Distinct tactile vibration profiles inspired by iPhone Taptic Engine micro-pulses:
 * short, crisp, amplitude-sculpted pulses with rhythmic spacing so each doorway event
 * is instantly recognizable by feel alone without noisy motor rattling.
 */
enum class HapticProfile {
    NONE,
    MOTION,
    FACE_KNOWN,
    FACE_UNKNOWN,
    CRITICAL_SECURITY,
    DOORBELL_CALL,
    ACTIVITY_SUBTLE
}

data class HapticWaveformSpec(
    val profile: HapticProfile,
    val timingsMs: LongArray,
    val amplitudes: IntArray,
    val repeatIndex: Int = -1
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HapticWaveformSpec) return false
        return profile == other.profile &&
            repeatIndex == other.repeatIndex &&
            timingsMs.contentEquals(other.timingsMs) &&
            amplitudes.contentEquals(other.amplitudes)
    }

    override fun hashCode(): Int {
        var result = profile.hashCode()
        result = 31 * result + timingsMs.contentHashCode()
        result = 31 * result + amplitudes.contentHashCode()
        result = 31 * result + repeatIndex
        return result
    }
}

/**
 * Pure-Kotlin, zero-Android-dependency haptic signature & transient service-notification policy
 * (100% JVM unit-testable).
 */
object HapticSignaturePolicy {
    // Matches android.media.AudioManager constants without importing Android framework into pure logic
    const val RINGER_MODE_SILENT = 0
    const val RINGER_MODE_VIBRATE = 1
    const val RINGER_MODE_NORMAL = 2

    // Matches android.app.NotificationManager interruption filter constants
    const val INTERRUPTION_FILTER_ALL = 1
    const val INTERRUPTION_FILTER_PRIORITY = 2
    const val INTERRUPTION_FILTER_NONE = 3
    const val INTERRUPTION_FILTER_ALARMS = 4

    /** Brief display window (5s) for the startup background-service confirmation banner before auto-hiding cleanly. */
    const val SERVICE_BANNER_AUTO_HIDE_MS = 5_000L

    /** Auto-failsafe cap (50s) so doorbell call haptics can NEVER remain stuck vibrating. */
    const val MAX_CALL_RING_HAPTIC_MS = 50_000L

    fun profileForEvent(kindRaw: String, severityRaw: String = "info"): HapticProfile {
        val k = kindRaw.trim().lowercase(Locale.ROOT)
        val sev = severityRaw.trim().lowercase(Locale.ROOT)
        return when {
            k == "doorbell_ring" || k == "doorbell" -> HapticProfile.DOORBELL_CALL
            k.startsWith("suspicious") || sev == "critical" -> HapticProfile.CRITICAL_SECURITY
            k == "face_unknown" || k == "person_detected" -> HapticProfile.FACE_UNKNOWN
            k == "face_known" || k == "test_preview" -> HapticProfile.FACE_KNOWN
            k == "motion" -> HapticProfile.MOTION
            k == "vehicle" || k == "door_open" || k == "door_close" ||
                k == "night_watch_start" || k == "night_watch_end" ||
                k == "scheduled_photo" || k == "scheduled_video" -> HapticProfile.ACTIVITY_SUBTLE
            else -> HapticProfile.MOTION
        }
    }

    /**
     * Sculpted multi-amplitude waveforms (API 26+ `VibrationEffect.createWaveform`):
     * - Every waveform starts at `delay = 0ms`, `amplitude = 0` for clean Android parity.
     * - Micro-pulses (`20–92ms`) with sculpted intensities (`110..255`) deliver crisp Taptic feel.
     */
    fun waveformFor(profile: HapticProfile): HapticWaveformSpec = when (profile) {
        HapticProfile.NONE -> HapticWaveformSpec(
            profile = HapticProfile.NONE,
            timingsMs = longArrayOf(),
            amplitudes = intArrayOf(),
            repeatIndex = -1
        )

        // Motion: Crisp iPhone-style double micro-tap with subtle rising emphasis (~128ms total)
        HapticProfile.MOTION -> HapticWaveformSpec(
            profile = HapticProfile.MOTION,
            timingsMs = longArrayOf(0L, 26L, 60L, 42L),
            amplitudes = intArrayOf(0, 160, 0, 228),
            repeatIndex = -1
        )

        // Known Person: Warm ascending 3-tap Taptic chime (instantly distinguishes family/known arrivals)
        HapticProfile.FACE_KNOWN -> HapticWaveformSpec(
            profile = HapticProfile.FACE_KNOWN,
            timingsMs = longArrayOf(0L, 22L, 52L, 28L, 52L, 46L),
            amplitudes = intArrayOf(0, 120, 0, 178, 0, 240),
            repeatIndex = -1
        )

        // Unknown Person / Pedestrian: Crisp firm double-heartbeat attention cadence
        HapticProfile.FACE_UNKNOWN -> HapticWaveformSpec(
            profile = HapticProfile.FACE_UNKNOWN,
            timingsMs = longArrayOf(0L, 42L, 62L, 42L, 145L, 50L, 62L, 50L),
            amplitudes = intArrayOf(0, 205, 0, 235, 0, 215, 0, 255),
            repeatIndex = -1
        )

        // Critical Security (Night intrusion / Tamper / Loitering / Repeated): Urgent escalating Taptic triad
        HapticProfile.CRITICAL_SECURITY -> HapticWaveformSpec(
            profile = HapticProfile.CRITICAL_SECURITY,
            timingsMs = longArrayOf(0L, 52L, 62L, 52L, 62L, 92L, 155L, 52L, 62L, 52L, 62L, 92L),
            amplitudes = intArrayOf(0, 215, 0, 238, 0, 255, 0, 215, 0, 238, 0, 255),
            repeatIndex = -1
        )

        // Incoming Doorbell Call: Repeating iPhone-inspired "Reflection" rhythmic call pulse loop
        HapticProfile.DOORBELL_CALL -> HapticWaveformSpec(
            profile = HapticProfile.DOORBELL_CALL,
            timingsMs = longArrayOf(0L, 48L, 72L, 48L, 72L, 85L, 220L, 48L, 72L, 85L, 920L),
            amplitudes = intArrayOf(0, 180, 0, 225, 0, 255, 0, 190, 0, 245, 0),
            repeatIndex = 0
        )

        // Quiet Activity (Door open/close, Vehicle, Night Watch, Scheduled capture): Soft precision double tick
        HapticProfile.ACTIVITY_SUBTLE -> HapticWaveformSpec(
            profile = HapticProfile.ACTIVITY_SUBTLE,
            timingsMs = longArrayOf(0L, 24L, 48L, 20L),
            amplitudes = intArrayOf(0, 135, 0, 110),
            repeatIndex = -1
        )
    }

    /** Evaluates whether haptics should play while strictly respecting user setting, ringer mode, DND, and OS channel config. */
    fun shouldVibrate(
        hapticsEnabled: Boolean,
        silentUpdate: Boolean,
        ringerMode: Int,
        interruptionFilter: Int,
        channelAllowsVibration: Boolean,
        isCriticalOrCall: Boolean
    ): Boolean {
        if (!hapticsEnabled || silentUpdate || !channelAllowsVibration) return false
        if (ringerMode == RINGER_MODE_SILENT) return false
        if (interruptionFilter == INTERRUPTION_FILTER_NONE) return false
        if (interruptionFilter == INTERRUPTION_FILTER_ALARMS && !isCriticalOrCall) return false
        return true
    }

    /** Validates waveform invariants required by Android `VibrationEffect.createWaveform`. */
    fun isValidWaveform(spec: HapticWaveformSpec): Boolean {
        if (spec.profile == HapticProfile.NONE) return spec.timingsMs.isEmpty() && spec.amplitudes.isEmpty()
        if (spec.timingsMs.size < 2 || spec.timingsMs.size != spec.amplitudes.size) return false
        if (spec.repeatIndex != -1 && spec.repeatIndex !in spec.timingsMs.indices) return false
        var hasActivePulse = false
        for (i in spec.timingsMs.indices) {
            val t = spec.timingsMs[i]
            val a = spec.amplitudes[i]
            if (t < 0L || a !in 0..255) return false
            if (i % 2 == 0) {
                // Even indices are off-pauses / initial delay
                if (a != 0) return false
            } else {
                // Odd indices are active vibration pulses
                if (t <= 0L || a <= 0) return false
                hasActivePulse = true
            }
        }
        return hasActivePulse
    }

    /**
     * Policy verifying that background service status banners NEVER stay pinned permanently,
     * while doorway motion/security/face photo notifications ALWAYS remain visible in the shade
     * until the user taps or clears them.
     */
    fun shouldAutoHideServiceBanner(isForegroundServiceBanner: Boolean): Boolean = isForegroundServiceBanner

    fun shouldAlertNotificationAutoExpire(kindRaw: String, hasPhoto: Boolean): Boolean {
        // Motion with photo, face recognition, security alerts, and all user alerts MUST stay in the shade!
        val k = kindRaw.trim().lowercase(Locale.ROOT)
        if (hasPhoto) return false
        if (k == "motion" || k == "face_known" || k == "face_unknown" ||
            k == "person_detected" || k == "vehicle" || k.startsWith("suspicious") ||
            k == "doorbell_ring" || k == "test_preview"
        ) {
            return false
        }
        return false
    }
}

/**
 * Android API 26–36 multi-amplitude Taptic vibration executor.
 * - Uses `VibratorManager` on Android 12+ (API 31+) and `Vibrator` fallback on API 26–30.
 * - Uses `VibrationAttributes` on API 33+ and `AudioAttributes` on API 26–32.
 * - Safely degrades to crisp binary waveforms when hardware lacks amplitude control.
 * - Guarantees doorbell ringing haptics auto-stop on mute/answer/decline/dismiss/timeout or 50s failsafe.
 */
object HapticVibrationEngine {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val callHapticActive = AtomicBoolean(false)
    private val callHapticGen = AtomicLong(0L)
    private val CALL_STOP_TOKEN = Any()

    private fun resolveVibrator(ctx: Context): Vibrator? = runCatching {
        val appCtx = ctx.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = appCtx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            appCtx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }.getOrNull()

    fun buildChannelVibrationEffect(profile: HapticProfile): VibrationEffect? {
        val spec = HapticSignaturePolicy.waveformFor(profile)
        if (spec.profile == HapticProfile.NONE || !HapticSignaturePolicy.isValidWaveform(spec)) return null
        return runCatching {
            VibrationEffect.createWaveform(spec.timingsMs, spec.amplitudes, -1)
        }.getOrNull()
    }

    fun playForEvent(
        ctx: Context,
        kind: String,
        severity: String = "info",
        channelId: String? = null,
        hapticsEnabled: Boolean = true,
        silentUpdate: Boolean = false
    ): Boolean {
        val profile = HapticSignaturePolicy.profileForEvent(kind, severity)
        if (profile == HapticProfile.NONE) return false
        // Doorbell call ringing uses its own repeating lifecycle-managed haptic loop
        val effectiveProfile = if (profile == HapticProfile.DOORBELL_CALL) HapticProfile.CRITICAL_SECURITY else profile
        val isCritical = effectiveProfile == HapticProfile.CRITICAL_SECURITY
        val isSubtleActivity = effectiveProfile == HapticProfile.ACTIVITY_SUBTLE

        val appCtx = ctx.applicationContext
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val ringerMode = am?.ringerMode ?: HapticSignaturePolicy.RINGER_MODE_NORMAL
        val interruptionFilter = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            nm?.currentInterruptionFilter ?: HapticSignaturePolicy.INTERRUPTION_FILTER_ALL
        } else {
            HapticSignaturePolicy.INTERRUPTION_FILTER_ALL
        }

        val channelAllows = resolveChannelVibrationAllowance(nm, channelId, isSubtleActivity)
        if (!HapticSignaturePolicy.shouldVibrate(
                hapticsEnabled = hapticsEnabled,
                silentUpdate = silentUpdate,
                ringerMode = ringerMode,
                interruptionFilter = interruptionFilter,
                channelAllowsVibration = channelAllows,
                isCriticalOrCall = isCritical
            )
        ) {
            return false
        }

        val spec = HapticSignaturePolicy.waveformFor(effectiveProfile)
        return vibrateSpec(appCtx, spec, isCallRingtone = false)
    }

    fun startDoorbellCallRinging(ctx: Context, hapticsEnabled: Boolean = true): Boolean {
        val appCtx = ctx.applicationContext
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val ringerMode = am?.ringerMode ?: HapticSignaturePolicy.RINGER_MODE_NORMAL
        val interruptionFilter = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            nm?.currentInterruptionFilter ?: HapticSignaturePolicy.INTERRUPTION_FILTER_ALL
        } else {
            HapticSignaturePolicy.INTERRUPTION_FILTER_ALL
        }
        val channelAllows = resolveChannelVibrationAllowance(
            nm = nm,
            channelId = NotificationChannelIds.CH_DOORBELL_CALL,
            isSubtleActivity = false
        )
        if (!HapticSignaturePolicy.shouldVibrate(
                hapticsEnabled = hapticsEnabled,
                silentUpdate = false,
                ringerMode = ringerMode,
                interruptionFilter = interruptionFilter,
                channelAllowsVibration = channelAllows,
                isCriticalOrCall = true
            )
        ) {
            return false
        }

        val spec = HapticSignaturePolicy.waveformFor(HapticProfile.DOORBELL_CALL)
        val gen = callHapticGen.incrementAndGet()
        callHapticActive.set(true)
        val started = vibrateSpec(appCtx, spec, isCallRingtone = true)
        if (started) {
            mainHandler.removeCallbacksAndMessages(CALL_STOP_TOKEN)
            mainHandler.postAtTime({
                if (callHapticGen.get() == gen) {
                    stopDoorbellCallRinging(appCtx)
                }
            }, CALL_STOP_TOKEN, SystemClock.uptimeMillis() + HapticSignaturePolicy.MAX_CALL_RING_HAPTIC_MS)
        } else {
            callHapticActive.set(false)
        }
        return started
    }

    fun stopDoorbellCallRinging(ctx: Context) {
        callHapticGen.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(CALL_STOP_TOKEN)
        if (callHapticActive.getAndSet(false)) {
            runCatching { resolveVibrator(ctx)?.cancel() }
        }
    }

    private fun resolveChannelVibrationAllowance(
        nm: NotificationManager?,
        channelId: String?,
        isSubtleActivity: Boolean
    ): Boolean {
        if (nm == null) return true
        if (!nm.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || channelId.isNullOrBlank()) return true
        val ch = runCatching { nm.getNotificationChannel(channelId) }.getOrNull() ?: return true
        if (ch.importance == NotificationManager.IMPORTANCE_NONE) return false
        return if (isSubtleActivity) true else ch.shouldVibrate()
    }

    private fun vibrateSpec(ctx: Context, spec: HapticWaveformSpec, isCallRingtone: Boolean): Boolean {
        if (!HapticSignaturePolicy.isValidWaveform(spec)) return false
        val vibrator = resolveVibrator(ctx) ?: return false
        if (!runCatching { vibrator.hasVibrator() }.getOrDefault(false)) return false

        val effect = runCatching {
            if (vibrator.hasAmplitudeControl()) {
                VibrationEffect.createWaveform(spec.timingsMs, spec.amplitudes, spec.repeatIndex)
            } else {
                VibrationEffect.createWaveform(spec.timingsMs, spec.repeatIndex)
            }
        }.getOrNull() ?: return false

        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val usage = if (isCallRingtone) {
                    VibrationAttributes.USAGE_RINGTONE
                } else {
                    VibrationAttributes.USAGE_NOTIFICATION
                }
                vibrator.vibrate(effect, VibrationAttributes.Builder().setUsage(usage).build())
            } else {
                @Suppress("DEPRECATION")
                val attrs = AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .setUsage(
                        if (isCallRingtone) AudioAttributes.USAGE_NOTIFICATION_RINGTONE
                        else AudioAttributes.USAGE_NOTIFICATION
                    )
                    .build()
                @Suppress("DEPRECATION")
                vibrator.vibrate(effect, attrs)
            }
            true
        }.getOrDefault(false)
    }
}
