package com.example.smartdoorcam

import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection

@Immutable
data class AppPalette(
    val isDark: Boolean,
    val bg: Color,
    val surface: Color,
    val surface2: Color,
    val border: Color,
    val borderStrong: Color,
    val textMain: Color,
    val textMuted: Color,
    val textSubtle: Color,
    val activePill: Color,
    val activePillText: Color,
    val accentEmerald: Color,
    val accentEmeraldDark: Color,
    val accentBlue: Color,
    val dangerRed: Color,
    val warnAmber: Color
)

/**
 * Default Theme: Matches the Windows Rust UI palette exactly (#F4F5F7, #FFFFFF, #111318, #059669, #2563EB).
 */
val WindowsLightPalette = AppPalette(
    isDark = false,
    bg = Color(0xFFF4F5F7),
    surface = Color(0xFFFFFFFF),
    surface2 = Color(0xFFF8F9FB),
    border = Color(0xFFE5E7EE),
    borderStrong = Color(0xFFD4D8E2),
    textMain = Color(0xFF111318),
    textMuted = Color(0xFF4B5565),
    textSubtle = Color(0xFF7C8598),
    activePill = Color(0xFF111318),
    activePillText = Color(0xFFFFFFFF),
    accentEmerald = Color(0xFF059669),
    accentEmeraldDark = Color(0xFF047857),
    accentBlue = Color(0xFF2563EB),
    dangerRed = Color(0xFFDC2626),
    warnAmber = Color(0xFFD97706)
)

/**
 * Night Mode Theme: Preserves the sleek Matte Obsidian Android dark palette (#0D0F12, #161A1F, #4D7C3E, #10B981).
 */
val ObsidianDarkPalette = AppPalette(
    isDark = true,
    bg = Color(0xFF0D0F12),
    surface = Color(0xFF161A1F),
    surface2 = Color(0xFF1E232A),
    border = Color(0xFF282F38),
    borderStrong = Color(0xFF36404D),
    textMain = Color(0xFFF3F6FA),
    textMuted = Color(0xFF939DAC),
    textSubtle = Color(0xFF6B7686),
    activePill = Color(0xFF4D7C3E),
    activePillText = Color(0xFFFFFFFF),
    accentEmerald = Color(0xFF10B981),
    accentEmeraldDark = Color(0xFF047857),
    accentBlue = Color(0xFF3B82F6),
    dangerRed = Color(0xFFEF4444),
    warnAmber = Color(0xFFF59E0B)
)

val LocalAppPalette = staticCompositionLocalOf { WindowsLightPalette }

fun materialColorSchemeFor(p: AppPalette) = if (p.isDark) {
    darkColorScheme(
        primary = p.accentEmerald,
        onPrimary = Color.White,
        secondary = p.activePill,
        onSecondary = Color.White,
        error = p.dangerRed,
        background = p.bg,
        onBackground = p.textMain,
        surface = p.surface,
        onSurface = p.textMain,
        surfaceVariant = p.surface2,
        onSurfaceVariant = p.textMuted,
        outline = p.border
    )
} else {
    lightColorScheme(
        primary = p.activePill,
        onPrimary = Color.White,
        secondary = p.accentEmerald,
        onSecondary = Color.White,
        error = p.dangerRed,
        background = p.bg,
        onBackground = p.textMain,
        surface = p.surface,
        onSurface = p.textMain,
        surfaceVariant = p.surface2,
        onSurfaceVariant = p.textMuted,
        outline = p.border
    )
}

private val WindowsLightColorScheme = materialColorSchemeFor(WindowsLightPalette)
private val ObsidianDarkColorScheme = materialColorSchemeFor(ObsidianDarkPalette)

/**
 * Root SmartDoorCam theme built on Material 3 [MaterialExpressiveTheme]:
 * - Preserves 100% of [WindowsLightPalette] and [ObsidianDarkPalette] (ZERO Dynamic Color override).
 * - Caches [ColorScheme] singletons so root state updates never invalidate `_localMaterialTheme`.
 * - Locks native RTL direction from Frame 0.
 * - Swaps the root [androidx.compose.material3.MotionScheme] between `MotionScheme.expressive()`
 *   and [InstantMotionScheme] whenever [disableAnimations] is toggled.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SmartDoorCamTheme(
    darkMode: Boolean,
    disableAnimations: Boolean = false,
    content: @Composable () -> Unit
) {
    val palette = if (darkMode) ObsidianDarkPalette else WindowsLightPalette
    val colorScheme = if (darkMode) ObsidianDarkColorScheme else WindowsLightColorScheme
    val activeMotionScheme = MotionPolicy.resolveMotionScheme(disableAnimations)
    CompositionLocalProvider(
        LocalLayoutDirection provides LayoutDirection.Rtl,
        LocalAppPalette provides palette,
        LocalAnimationsDisabled provides disableAnimations
    ) {
        MaterialExpressiveTheme(
            colorScheme = colorScheme,
            motionScheme = activeMotionScheme,
            content = content
        )
    }
}
