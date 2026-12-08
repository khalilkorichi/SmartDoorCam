package com.example.smartdoorcam

import androidx.compose.runtime.Immutable
import kotlin.math.max
import kotlin.math.pow

enum class CameraGradeParam(val key: String, val labelAr: String) {
    EXPOSURE("exposure", "الإضاءة"),
    BRIGHTNESS("brightness", "السطوع"),
    WHITES("whites", "الأبيض"),
    BLACKS("blacks", "الأسود"),
    SHADOWS("shadows", "الظلال"),
    SATURATION("saturation", "الألوان"),
    COLOR_ENHANCE("colorEnhance", "تحسين الألوان")
}

@Immutable
data class CameraFilterPreset(
    val id: String,
    val labelAr: String,
    val state: CameraEnhancementState
)

/**
 * Pure-JVM testable live camera color/lighting/filter grading state.
 * Mirrors the exact GPU SVG `<feComponentTransfer>` + `<feColorMatrix>` pipeline in `mobile_player.html`.
 */
@Immutable
data class CameraEnhancementState(
    val presetId: String = "original",
    val exposure: Int = 0,
    val brightness: Int = 0,
    val whites: Int = 0,
    val blacks: Int = 0,
    val shadows: Int = 0,
    val saturation: Int = 0,
    val colorEnhance: Int = 0,
    val warmth: Int = 0
) {
    fun valueOf(param: CameraGradeParam): Int = when (param) {
        CameraGradeParam.EXPOSURE -> exposure
        CameraGradeParam.BRIGHTNESS -> brightness
        CameraGradeParam.WHITES -> whites
        CameraGradeParam.BLACKS -> blacks
        CameraGradeParam.SHADOWS -> shadows
        CameraGradeParam.SATURATION -> saturation
        CameraGradeParam.COLOR_ENHANCE -> colorEnhance
    }

    fun withParam(param: CameraGradeParam, rawValue: Int): CameraEnhancementState {
        val v = rawValue.coerceIn(-100, 100)
        val base = copy(presetId = "custom")
        return when (param) {
            CameraGradeParam.EXPOSURE -> base.copy(exposure = v)
            CameraGradeParam.BRIGHTNESS -> base.copy(brightness = v)
            CameraGradeParam.WHITES -> base.copy(whites = v)
            CameraGradeParam.BLACKS -> base.copy(blacks = v)
            CameraGradeParam.SHADOWS -> base.copy(shadows = v)
            CameraGradeParam.SATURATION -> base.copy(saturation = v)
            CameraGradeParam.COLOR_ENHANCE -> base.copy(colorEnhance = v)
        }
    }

    fun isDefault(): Boolean =
        exposure == 0 && brightness == 0 && whites == 0 && blacks == 0 &&
            shadows == 0 && saturation == 0 && colorEnhance == 0 && warmth == 0

    fun activeAdjustmentCount(): Int =
        listOf(exposure, brightness, whites, blacks, shadows, saturation, colorEnhance, warmth).count { it != 0 }

    fun toJsJson(): String =
        """{"presetId":"$presetId","exposure":$exposure,"brightness":$brightness,"whites":$whites,"blacks":$blacks,"shadows":$shadows,"saturation":$saturation,"colorEnhance":$colorEnhance,"warmth":$warmth}"""
}

object CameraImageGrading {

    val DEFAULT = CameraEnhancementState()

    val PRESETS: List<CameraFilterPreset> = listOf(
        CameraFilterPreset("original", "أصلي", DEFAULT),
        CameraFilterPreset(
            "night_clear", "ليلي واضح",
            CameraEnhancementState(
                presetId = "night_clear",
                exposure = 22, brightness = 8, whites = -6, blacks = -14,
                shadows = 42, saturation = 6, colorEnhance = 24
            )
        ),
        CameraFilterPreset(
            "anti_glare", "مضاد للوهج",
            CameraEnhancementState(
                presetId = "anti_glare",
                exposure = -4, brightness = 4, whites = -42, blacks = -10,
                shadows = 30, saturation = 8, colorEnhance = 20
            )
        ),
        CameraFilterPreset(
            "ultra_crisp", "وضوح فائق",
            CameraEnhancementState(
                presetId = "ultra_crisp",
                exposure = 6, brightness = 0, whites = 16, blacks = -20,
                shadows = 18, saturation = 16, colorEnhance = 34
            )
        ),
        CameraFilterPreset(
            "vivid_natural", "ألوان زاهية",
            CameraEnhancementState(
                presetId = "vivid_natural",
                exposure = 8, brightness = 6, whites = 4, blacks = -6,
                shadows = 14, saturation = 36, colorEnhance = 24
            )
        ),
        CameraFilterPreset(
            "warm_tone", "دافئ نقي",
            CameraEnhancementState(
                presetId = "warm_tone",
                exposure = 8, brightness = 4, whites = 0, blacks = -8,
                shadows = 16, saturation = 18, colorEnhance = 16, warmth = 24
            )
        ),
        CameraFilterPreset(
            "cool_sharp", "بارد حاد",
            CameraEnhancementState(
                presetId = "cool_sharp",
                exposure = 4, brightness = 0, whites = 10, blacks = -12,
                shadows = 12, saturation = 10, colorEnhance = 26, warmth = -22
            )
        ),
        CameraFilterPreset(
            "mono_sharp", "أبيض وأسود",
            CameraEnhancementState(
                presetId = "mono_sharp",
                exposure = 4, brightness = 0, whites = 18, blacks = -18,
                shadows = 22, saturation = -100, colorEnhance = 32
            )
        )
    )

    private fun smoothstep(edge0: Double, edge1: Double, x: Double): Double {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    /** Evaluates the tonal transfer curve at normalized luminance x in [0, 1]. */
    fun evalTone(xIn: Double, st: CameraEnhancementState): Double {
        var v = xIn.coerceIn(0.0, 1.0)
        if (st.exposure != 0) {
            v *= 2.0.pow((st.exposure / 100.0) * 0.85)
        }
        if (st.brightness != 0) {
            v += (st.brightness / 100.0) * 0.25
        }
        val vc = v.coerceIn(0.0, 1.0)
        if (st.shadows != 0) {
            val wShadow = (1.0 - vc) * (1.0 - vc) * (1.0 - smoothstep(0.40, 0.78, vc))
            v += (st.shadows / 100.0) * 0.34 * wShadow
        }
        if (st.blacks != 0) {
            val inv = 1.0 - vc
            val wBlack = inv * inv * inv
            v += (st.blacks / 100.0) * 0.22 * wBlack
        }
        if (st.whites != 0) {
            val wWhite = vc * vc
            v += (st.whites / 100.0) * 0.26 * wWhite
        }
        if (st.colorEnhance != 0) {
            val contrast = 1.0 + (st.colorEnhance / 100.0) * 0.45
            v = (v - 0.5) * contrast + 0.5
        }
        return v.coerceIn(0.0, 1.0)
    }

    /** Effective saturation multiplier combining explicit Color Saturation and Color Enhance vibrance. */
    fun effectiveSaturation(st: CameraEnhancementState): Double {
        val satDelta = st.saturation / 100.0
        val enhVibrance = if (st.saturation <= -95) 0.0 else max(0.0, st.colorEnhance / 100.0) * 0.28
        return (1.0 + satDelta + enhVibrance).coerceIn(0.0, 2.2)
    }

    /** Generates a 64-entry LUT in [0, 1] matching mobile_player.html's SVG feComponentTransfer table. */
    fun buildToneLut(st: CameraEnhancementState, steps: Int = 64): DoubleArray {
        val n = steps.coerceAtLeast(2)
        return DoubleArray(n) { i ->
            evalTone(i.toDouble() / (n - 1).toDouble(), st)
        }
    }
}
