package com.example.smartdoorcam

/**
 * Pure math & domain rules for the live stream Volume + In-App Audio Boost bar (0%..200%).
 * - 0%: Muted
 * - 1%..100%: Normal stream volume (green/neutral segment)
 * - 101%..200%: In-app software boost above normal limit (red segment + subtle inline Boost indicator, zero dialogs)
 */
object StreamAudioControl {
    const val MIN_PERCENT = 0
    const val MAX_NORMAL_PERCENT = 100
    const val MAX_BOOST_PERCENT = 200

    /** Split point along the horizontal slider track where 100% sits (60% normal | 40% red boost zone). */
    const val NORMAL_TRACK_SPLIT = 0.60f

    fun clampPercent(pct: Int): Int = pct.coerceIn(MIN_PERCENT, MAX_BOOST_PERCENT)

    fun isMuted(pct: Int): Boolean = clampPercent(pct) <= 0

    fun isBoosted(pct: Int): Boolean = clampPercent(pct) > MAX_NORMAL_PERCENT

    /**
     * Maps 0..200% to Web Audio GainNode multiplier:
     * - 0..100%  -> linear 0.0 .. 1.0
     * - 101..200% -> 1.0 .. 3.2x (~+10.1 dB soft-limited via DynamicsCompressorNode)
     */
    fun computeWebAudioGain(pct: Int): Float {
        val c = clampPercent(pct)
        if (c <= 0) return 0f
        if (c <= MAX_NORMAL_PERCENT) return c / 100f
        val boostFrac = (c - MAX_NORMAL_PERCENT) / 100f
        return 1.0f + boostFrac * 2.2f
    }

    /** Converts a volume percentage (0..200) to visual track position (0f..1f) with 100% at NORMAL_TRACK_SPLIT. */
    fun percentToTrackFraction(pct: Int): Float {
        val c = clampPercent(pct)
        return if (c <= MAX_NORMAL_PERCENT) {
            (c / 100f) * NORMAL_TRACK_SPLIT
        } else {
            NORMAL_TRACK_SPLIT + ((c - MAX_NORMAL_PERCENT) / 100f) * (1f - NORMAL_TRACK_SPLIT)
        }
    }

    /** Converts a normalized horizontal drag position (0f..1f) back into integer percent (0..200). */
    fun trackFractionToPercent(fraction: Float): Int {
        val f = fraction.coerceIn(0f, 1f)
        return if (f <= NORMAL_TRACK_SPLIT) {
            ((f / NORMAL_TRACK_SPLIT) * 100f).toInt().coerceIn(0, MAX_NORMAL_PERCENT)
        } else {
            val boostF = (f - NORMAL_TRACK_SPLIT) / (1f - NORMAL_TRACK_SPLIT)
            (MAX_NORMAL_PERCENT + (boostF * 100f).toInt()).coerceIn(MAX_NORMAL_PERCENT, MAX_BOOST_PERCENT)
        }
    }
}
