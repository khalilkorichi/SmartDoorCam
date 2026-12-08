package com.example.smartdoorcam

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.IntOffset

/**
 * Root-level CompositionLocal indicating whether the user enabled "Disable Animations" in Settings.
 * Used strictly by non-MotionScheme primitives such as `ShimmerClockHost` / `rtlShimmer` so
 * feature screens NEVER need scattered `if (animationsEnabled)` checks.
 */
val LocalAnimationsDisabled = staticCompositionLocalOf { false }

/**
 * Custom zero-duration Material 3 [MotionScheme] returning `snap()` for every spatial and effects spec.
 * Swapping `MaterialExpressiveTheme(motionScheme = InstantMotionScheme)` at the root immediately makes
 * every MotionScheme-driven spring/fade transition instant without branching inside composables.
 */
@Immutable
object InstantMotionScheme : MotionScheme {
    override fun <T> defaultSpatialSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> fastSpatialSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> slowSpatialSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> defaultEffectsSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> fastEffectsSpec(): FiniteAnimationSpec<T> = snap()
    override fun <T> slowEffectsSpec(): FiniteAnimationSpec<T> = snap()
}

/**
 * Pure JVM-testable motion resolution policy backing SmartDoorCam's root `MaterialExpressiveTheme`
 * and `SkeletonSystem` reduced-motion fallback.
 */
object MotionPolicy {
    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    fun resolveMotionScheme(disableAnimations: Boolean): MotionScheme =
        if (disableAnimations) InstantMotionScheme else MotionScheme.expressive()

    fun isInstant(scheme: MotionScheme): Boolean = scheme === InstantMotionScheme

    fun effectiveReducedMotion(
        userDisableAnimations: Boolean,
        systemAnimatorScaleZero: Boolean
    ): Boolean = userDisableAnimations || systemAnimatorScaleZero
}

/**
 * Strict separation of Material 3 Expressive Motion specifications derived directly from
 * `MaterialTheme.motionScheme`:
 *
 * - **Spatial specs (`*Spatial`)**: EXCLUSIVELY for position, size, scale, shape, slide, expand/shrink,
 *   and zoom/pan choreography (allows expressive physical spring bounce).
 * - **Effects specs (`*Effects`)**: EXCLUSIVELY for opacity/alpha, colors, crossfades, and skeleton
 *   fades (critically damped — ZERO visual overshoot on colors or alpha).
 */
object AppMotion {

    // ==================== SPATIAL SPECS (Position / Size / Scale / Shape) ====================

    @Composable
    fun <T> defaultSpatial(): FiniteAnimationSpec<T> = MaterialTheme.motionScheme.defaultSpatialSpec()

    @Composable
    fun <T> fastSpatial(): FiniteAnimationSpec<T> = MaterialTheme.motionScheme.fastSpatialSpec()

    @Composable
    fun <T> slowSpatial(): FiniteAnimationSpec<T> = MaterialTheme.motionScheme.slowSpatialSpec()

    fun <T> defaultSpatial(scheme: MotionScheme): FiniteAnimationSpec<T> = scheme.defaultSpatialSpec()

    fun <T> fastSpatial(scheme: MotionScheme): FiniteAnimationSpec<T> = scheme.fastSpatialSpec()

    fun <T> slowSpatial(scheme: MotionScheme): FiniteAnimationSpec<T> = scheme.slowSpatialSpec()

    // ==================== EFFECTS SPECS (Alpha / Opacity / Color / Crossfade) ====================

    @Composable
    fun <T> defaultEffects(): FiniteAnimationSpec<T> = MaterialTheme.motionScheme.defaultEffectsSpec()

    @Composable
    fun <T> fastEffects(): FiniteAnimationSpec<T> = MaterialTheme.motionScheme.fastEffectsSpec()

    @Composable
    fun <T> slowEffects(): FiniteAnimationSpec<T> = MaterialTheme.motionScheme.slowEffectsSpec()

    fun <T> defaultEffects(scheme: MotionScheme): FiniteAnimationSpec<T> = scheme.defaultEffectsSpec()

    fun <T> fastEffects(scheme: MotionScheme): FiniteAnimationSpec<T> = scheme.fastEffectsSpec()

    fun <T> slowEffects(scheme: MotionScheme): FiniteAnimationSpec<T> = scheme.slowEffectsSpec()

    // ==================== LOGICAL EDGE-ANCHORED & FADE TRANSITION BUILDERS ====================

    /**
     * Logical edge-anchored enter transition preserving AGENTS.md §4:
     * - Bottom-anchored (`!navOnTop`): slides UP from bottom (`+Y -> 0`).
     * - Top-anchored (`navOnTop`): slides DOWN from top (`-Y -> 0`).
     */
    @Composable
    fun edgeFloatingEnter(navOnTop: Boolean, extraTravelPx: Int = 56): EnterTransition =
        slideInVertically(
            initialOffsetY = { h -> UiGeometryMath.sessionPromptSlideOffsetPx(h, navOnTop, extraTravelPx) },
            animationSpec = defaultSpatial<IntOffset>()
        ) + fadeIn(animationSpec = defaultEffects<Float>())

    /**
     * Logical edge-anchored exit transition preserving AGENTS.md §4:
     * - Bottom-anchored (`!navOnTop`): slides DOWN to bottom (`0 -> +Y`).
     * - Top-anchored (`navOnTop`): slides UP to top (`0 -> -Y`).
     */
    @Composable
    fun edgeFloatingExit(navOnTop: Boolean, extraTravelPx: Int = 56): ExitTransition =
        slideOutVertically(
            targetOffsetY = { h -> UiGeometryMath.sessionPromptSlideOffsetPx(h, navOnTop, extraTravelPx) },
            animationSpec = fastSpatial<IntOffset>()
        ) + fadeOut(animationSpec = fastEffects<Float>())

    @Composable
    fun bottomSheetEnter(extraTravelPx: Int = 32): EnterTransition =
        edgeFloatingEnter(navOnTop = false, extraTravelPx = extraTravelPx)

    @Composable
    fun bottomSheetExit(extraTravelPx: Int = 32): ExitTransition =
        edgeFloatingExit(navOnTop = false, extraTravelPx = extraTravelPx)

    @Composable
    fun fadeEnterFast(): EnterTransition = fadeIn(animationSpec = fastEffects<Float>())

    @Composable
    fun fadeExitFast(): ExitTransition = fadeOut(animationSpec = fastEffects<Float>())

    fun fadeEnterFast(scheme: MotionScheme): EnterTransition = fadeIn(animationSpec = fastEffects<Float>(scheme))

    fun fadeExitFast(scheme: MotionScheme): ExitTransition = fadeOut(animationSpec = fastEffects<Float>(scheme))

    @Composable
    fun fadeEnterDefault(): EnterTransition = fadeIn(animationSpec = defaultEffects<Float>())

    @Composable
    fun fadeExitDefault(): ExitTransition = fadeOut(animationSpec = defaultEffects<Float>())

    suspend fun scrollToIndex(state: LazyListState, index: Int, scheme: MotionScheme) {
        if (MotionPolicy.isInstant(scheme)) state.scrollToItem(index) else state.animateScrollToItem(index)
    }

    suspend fun scrollToIndex(state: LazyGridState, index: Int, scheme: MotionScheme) {
        if (MotionPolicy.isInstant(scheme)) state.scrollToItem(index) else state.animateScrollToItem(index)
    }
}
