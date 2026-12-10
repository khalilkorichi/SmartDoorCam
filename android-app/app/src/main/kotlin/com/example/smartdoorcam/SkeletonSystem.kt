package com.example.smartdoorcam

import android.provider.Settings
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.togetherWith
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.LayoutAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * Pure unit-testable math for Strict Right-to-Left (RTL) Shimmer wave coordinates.
 * Android Canvas coordinates increase Left (0f) -> Right (width) regardless of LayoutDirection,
 * so startX strictly decreases from (refWidth + bandW) down to (-bandW) as progress advances 0f -> 1f.
 */
object RtlShimmerMath {
    const val CYCLE_DURATION_MS = 1250

    /** Zero-allocation primitive helpers used on every draw frame by `RtlShimmerNode`. */
    fun computeRtlBandWidth(refWidthPx: Float): Float =
        (refWidthPx.coerceAtLeast(180f) * 0.65f).coerceAtLeast(180f)

    fun computeRtlStartX(progress: Float, refWidthPx: Float, itemOffsetXPx: Float = 0f): Float {
        val p = progress.coerceIn(0f, 1f)
        val w = refWidthPx.coerceAtLeast(180f)
        val bandW = (w * 0.65f).coerceAtLeast(180f)
        val globalStartX = (w + bandW) - p * (w + 2f * bandW)
        return globalStartX - itemOffsetXPx
    }

    /**
     * Returns (localStartX, localEndX) for the shimmer gradient band moving strictly Right -> Left.
     * Subtracting [itemOffsetXPx] synchronizes disparate skeleton cards across the window into one unified sheen.
     */
    fun computeRtlBand(
        progress: Float,
        refWidthPx: Float,
        itemOffsetXPx: Float = 0f
    ): Pair<Float, Float> {
        val bandW = computeRtlBandWidth(refWidthPx)
        val localStartX = computeRtlStartX(progress, refWidthPx, itemOffsetXPx)
        return localStartX to (localStartX + bandW)
    }
}

@Immutable
data class AppLoadingState(
    val runtimeReady: Boolean = false,
    val initialLocalLoaded: Boolean = false,
    val initialHealthLoaded: Boolean = false,
    val isManualRefreshing: Boolean = false
)

@Immutable
data class SkeletonTone(
    val base: Color,
    val highlight: Color
)

fun skeletonToneFor(p: AppPalette, darkStage: Boolean = false): SkeletonTone = when {
    darkStage -> SkeletonTone(
        base = Color(0xFF141A24),
        highlight = Color(0xFF253144)
    )
    p.isDark -> SkeletonTone(
        base = Color(0xFF222831),
        highlight = Color(0xFF323C4B)
    )
    else -> SkeletonTone(
        base = Color(0xFFE7EAF0),
        highlight = Color(0xFFF7F9FC)
    )
}

/**
 * Lazy shared shimmer clock controller:
 * - Zero InfiniteTransition running when [activeCount] == 0 (0% idle CPU/battery).
 * - Automatically disables animation when system Reduced Motion (ANIMATOR_DURATION_SCALE == 0f) is active.
 * - Progress is read strictly inside DrawScope (zero per-frame recompositions!).
 */
@Stable
class ShimmerClockController(
    reducedMotion: Boolean,
    windowWidthPx: Float
) {
    var reducedMotion by mutableStateOf(reducedMotion)
    @Volatile
    var windowWidthPx: Float = windowWidthPx
    private var activeCount by mutableIntStateOf(0)
    // Snapshot-backed State holder so nodes attaching on 0 -> 1 automatically subscribe & redraw when clock starts!
    internal var progressState by mutableStateOf<State<Float>?>(null)

    val isRunning: Boolean
        get() = activeCount > 0 && !reducedMotion

    fun currentProgress(): Float = progressState?.value ?: 0f

    fun acquire() {
        activeCount++
    }

    fun release() {
        if (activeCount > 0) activeCount--
    }
}

val LocalShimmerClock = staticCompositionLocalOf<ShimmerClockController?> { null }

/**
 * Provides a non-recomposition-triggering lambda indicating whether the enclosing LazyList/LazyGrid
 * is currently scrolling/flinging, allowing MediaThumbnail to avoid starting disk/AES decodes for
 * items flying offscreen mid-fling.
 */
val LocalScrollBusyProvider = staticCompositionLocalOf<() -> Boolean> { { false } }

enum class LoadMoreSkeletonMode {
    GRID_MEDIA,
    EVENTS_LIST,
    FACES_LIST
}

@Composable
fun ShimmerClockHost(
    forceReducedMotion: Boolean = false,
    content: @Composable () -> Unit
) {
    val ctx = LocalContext.current
    val density = LocalDensity.current
    val cfg = LocalConfiguration.current
    val windowWidthPx = with(density) { cfg.screenWidthDp.dp.toPx() }.coerceAtLeast(360f)
    val systemReducedMotion = remember(ctx) {
        runCatching {
            Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        }.getOrDefault(false)
    }
    val userDisableAnims = forceReducedMotion || LocalAnimationsDisabled.current
    val reducedMotion = MotionPolicy.effectiveReducedMotion(userDisableAnims, systemReducedMotion)
    // Stable single controller instance so attached Modifier.Nodes always acquire/release 1:1 across config changes
    val controller = remember {
        ShimmerClockController(reducedMotion = reducedMotion, windowWidthPx = windowWidthPx)
    }
    SideEffect {
        controller.reducedMotion = reducedMotion
        controller.windowWidthPx = windowWidthPx
    }

    // derivedStateOf ensures mounting/unmounting 36 skeleton blocks only recomposes ShimmerClockHost once!
    val shouldRunClock by remember(controller) { derivedStateOf { controller.isRunning } }
    if (shouldRunClock) {
        val transition = rememberInfiniteTransition(label = "global_rtl_shimmer_clock")
        val animProgress = transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = RtlShimmerMath.CYCLE_DURATION_MS, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "rtl_shimmer_progress"
        )
        // Direct State<Float> handoff written in SideEffect and read inside DrawScope (0 recompositions/frame!)
        SideEffect { controller.progressState = animProgress }
    } else {
        SideEffect { controller.progressState = null }
    }

    CompositionLocalProvider(LocalShimmerClock provides controller) {
        content()
    }
}

/**
 * Reusable zero-allocation RTL Shimmer modifier implemented via `ModifierNodeElement`:
 * - Idle fast-path (`if (!enabled) return this`): 0 modifier nodes & 0 composition overhead.
 * - Uses `LayoutAwareModifierNode.onPlaced` (zero `onGloballyPositioned`) and caches its gradient `Brush`
 *   using canvas `translate(left = startX)` -> 0 `LinearGradient` / `Pair` / `List` allocations per frame!
 * - Strictly Right -> Left synchronized across the window, adapting automatically to Light/Dark & Reduced Motion.
 */
fun Modifier.rtlShimmer(
    enabled: Boolean = true,
    shape: Shape = RoundedCornerShape(10.dp),
    darkStage: Boolean = false
): Modifier {
    if (!enabled) return this
    return this.clip(shape).then(RtlShimmerElement(darkStage = darkStage, toneOverride = null))
}

internal fun Modifier.rtlShimmerWithTone(
    tone: SkeletonTone,
    shape: Shape = RoundedCornerShape(10.dp),
    darkStage: Boolean = false
): Modifier = this.clip(shape).then(RtlShimmerElement(darkStage = darkStage, toneOverride = tone))

private data class RtlShimmerElement(
    val darkStage: Boolean,
    val toneOverride: SkeletonTone?
) : ModifierNodeElement<RtlShimmerNode>() {
    override fun create(): RtlShimmerNode = RtlShimmerNode(darkStage, toneOverride)
    override fun update(node: RtlShimmerNode) {
        if (node.darkStage != darkStage || node.toneOverride != toneOverride) {
            node.darkStage = darkStage
            node.toneOverride = toneOverride
            node.invalidateDraw()
        }
    }
    override fun InspectorInfo.inspectableProperties() {
        name = "rtlShimmer"
        properties["darkStage"] = darkStage
    }
}

private class RtlShimmerNode(
    var darkStage: Boolean,
    var toneOverride: SkeletonTone?
) : Modifier.Node(), DrawModifierNode, LayoutAwareModifierNode, CompositionLocalConsumerModifierNode {
    private var clock: ShimmerClockController? = null
    private var offsetXPx: Float = 0f
    private var cachedBandW: Float = -1f
    private var cachedHeight: Float = -1f
    private var cachedHighlight: Color = Color.Unspecified
    private var cachedSweepBrush: Brush? = null

    override fun onAttach() {
        val c = currentValueOf(LocalShimmerClock)
        clock = c
        c?.acquire()
    }

    override fun onDetach() {
        clock?.release()
        clock = null
        cachedSweepBrush = null
    }

    override fun onPlaced(coordinates: LayoutCoordinates) {
        val x = coordinates.positionInWindow().x
        if (x.isFinite()) offsetXPx = x
    }

    override fun ContentDrawScope.draw() {
        val tone = toneOverride ?: skeletonToneFor(currentValueOf(LocalAppPalette), darkStage)
        drawRect(color = tone.base)

        val c = clock ?: currentValueOf(LocalShimmerClock)
        val userDisableAnims = currentValueOf(LocalAnimationsDisabled)
        if (c != null && !MotionPolicy.effectiveReducedMotion(userDisableAnims, c.reducedMotion)) {
            val progress = c.currentProgress()
            val offXVal = offsetXPx
            val useWindowSync = offXVal >= 0f && offXVal <= c.windowWidthPx
            val refW = if (useWindowSync) c.windowWidthPx else size.width.coerceAtLeast(180f)
            val offX = if (useWindowSync) offXVal else 0f
            val bandW = RtlShimmerMath.computeRtlBandWidth(refW)
            val startX = RtlShimmerMath.computeRtlStartX(progress, refW, offX)

            val brush = cachedSweepBrush?.takeIf {
                cachedBandW == bandW && cachedHeight == size.height && cachedHighlight == tone.highlight
            } ?: Brush.linearGradient(
                colors = listOf(Color.Transparent, tone.highlight, Color.Transparent),
                start = Offset.Zero,
                end = Offset(bandW, size.height * 0.25f)
            ).also {
                cachedBandW = bandW
                cachedHeight = size.height
                cachedHighlight = tone.highlight
                cachedSweepBrush = it
            }

            translate(left = startX) {
                drawRect(brush = brush, topLeft = Offset.Zero, size = Size(bandW, size.height))
            }
        }
        // Always draw child content on top (matches drawBehind semantics so wrapped composables remain visible!)
        drawContent()
    }
}

/**
 * Translucent Right -> Left highlight sweep overlay for ANY busy button, chip, or action banner!
 * - Zero-cost idle fast-path (`if (!busy) return this`): skips modifier chain & composition work on all idle buttons!
 * - Zero per-frame allocations when busy via cached gradient `Brush` + canvas `translate(left = startX)`.
 */
fun Modifier.rtlButtonShimmer(
    busy: Boolean,
    shape: Shape = RoundedCornerShape(12.dp),
    highlightAlpha: Float = 0.28f
): Modifier {
    if (!busy) return this
    return this.clip(shape).then(RtlButtonShimmerElement(highlightAlpha = highlightAlpha))
}

private data class RtlButtonShimmerElement(
    val highlightAlpha: Float
) : ModifierNodeElement<RtlButtonShimmerNode>() {
    override fun create(): RtlButtonShimmerNode = RtlButtonShimmerNode(highlightAlpha)
    override fun update(node: RtlButtonShimmerNode) {
        if (node.highlightAlpha != highlightAlpha) {
            node.highlightAlpha = highlightAlpha
            node.invalidateDraw()
        }
    }
    override fun InspectorInfo.inspectableProperties() {
        name = "rtlButtonShimmer"
        properties["highlightAlpha"] = highlightAlpha
    }
}

private class RtlButtonShimmerNode(
    var highlightAlpha: Float
) : Modifier.Node(), DrawModifierNode, CompositionLocalConsumerModifierNode {
    private var clock: ShimmerClockController? = null
    private var cachedBandW: Float = -1f
    private var cachedHeight: Float = -1f
    private var cachedAlpha: Float = -1f
    private var cachedSweepBrush: Brush? = null

    override fun onAttach() {
        val c = currentValueOf(LocalShimmerClock)
        clock = c
        c?.acquire()
    }

    override fun onDetach() {
        clock?.release()
        clock = null
        cachedSweepBrush = null
    }

    override fun ContentDrawScope.draw() {
        drawContent()
        val c = clock ?: currentValueOf(LocalShimmerClock)
        val userDisableAnims = currentValueOf(LocalAnimationsDisabled)
        if (c == null || MotionPolicy.effectiveReducedMotion(userDisableAnims, c.reducedMotion)) {
            drawRect(Color.White.copy(alpha = highlightAlpha * 0.35f))
            return
        }

        val progress = c.currentProgress()
        val refW = size.width.coerceAtLeast(140f)
        val bandW = RtlShimmerMath.computeRtlBandWidth(refW)
        val startX = RtlShimmerMath.computeRtlStartX(progress, refW, 0f)

        val brush = cachedSweepBrush?.takeIf {
            cachedBandW == bandW && cachedHeight == size.height && cachedAlpha == highlightAlpha
        } ?: Brush.linearGradient(
            colors = listOf(Color.Transparent, Color.White.copy(alpha = highlightAlpha), Color.Transparent),
            start = Offset.Zero,
            end = Offset(bandW, size.height * 0.3f)
        ).also {
            cachedBandW = bandW
            cachedHeight = size.height
            cachedAlpha = highlightAlpha
            cachedSweepBrush = it
        }

        translate(left = startX) {
            drawRect(brush = brush, topLeft = Offset.Zero, size = Size(bandW, size.height))
        }
    }
}

// ==================== REUSABLE SKELETON PRIMITIVES ====================

@Composable
fun SkeletonBox(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(10.dp),
    darkStage: Boolean = false
) {
    // Pass explicit tone so staticCompositionLocalOf Light/Dark switches ALWAYS trigger update() -> invalidateDraw()!
    val tone = skeletonToneFor(LocalAppPalette.current, darkStage)
    Box(
        modifier = modifier
            .clearAndSetSemantics {}
            .rtlShimmerWithTone(tone = tone, shape = shape, darkStage = darkStage)
    )
}

@Composable
fun SkeletonCircle(
    size: Dp,
    modifier: Modifier = Modifier,
    darkStage: Boolean = false
) {
    SkeletonBox(
        modifier = modifier.size(size),
        shape = CircleShape,
        darkStage = darkStage
    )
}

@Composable
fun SkeletonTextLine(
    widthFraction: Float = 1f,
    width: Dp? = null,
    height: Dp = 12.dp,
    cornerRadius: Dp = 6.dp,
    darkStage: Boolean = false,
    modifier: Modifier = Modifier
) {
    val sizeMod = if (width != null) modifier.width(width).height(height)
    else modifier.fillMaxWidth(widthFraction.coerceIn(0.05f, 1f)).height(height)
    SkeletonBox(
        modifier = sizeMod,
        shape = RoundedCornerShape(cornerRadius),
        darkStage = darkStage
    )
}

@Composable
fun SkeletonPill(
    width: Dp,
    height: Dp = 26.dp,
    darkStage: Boolean = false,
    modifier: Modifier = Modifier
) {
    SkeletonBox(
        modifier = modifier.width(width).height(height),
        shape = RoundedCornerShape(999.dp),
        darkStage = darkStage
    )
}

/** Accessible wrapper exposing one concise polite Arabic announcement for TalkBack. */
@Composable
fun SkeletonContainer(
    announcementAr: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    Box(
        modifier = modifier.semantics(mergeDescendants = true) {
            contentDescription = announcementAr
            liveRegion = LiveRegionMode.Polite
        }
    ) {
        content()
    }
}

/** Smooth effects-driven fade transition between Skeleton placeholder and loaded real content (zero layout snap). */
@Composable
fun SkeletonTransition(
    isLoading: Boolean,
    skeleton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val motionScheme = MaterialTheme.motionScheme
    AnimatedContent(
        targetState = isLoading,
        transitionSpec = {
            (AppMotion.fadeEnterFast(motionScheme) togetherWith AppMotion.fadeExitFast(motionScheme))
                .using(null)
        },
        modifier = modifier,
        label = "skeleton_transition"
    ) { loading ->
        if (loading) skeleton() else content()
    }
}

// ==================== 1:1 GEOMETRY-MATCHED SCREEN & MODAL SKELETONS ====================

@Composable
fun CameraStageSkeleton(modifier: Modifier = Modifier) {
    SkeletonContainer(
        announcementAr = "جاري تجهيز الكاميرا",
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xFF07090C))
    ) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                SkeletonCircle(size = 58.dp, darkStage = true)
                SkeletonPill(width = 148.dp, height = 40.dp, darkStage = true)
            }
        }
    }
}

@Composable
fun TimelineRowSkeleton(modifier: Modifier = Modifier) {
    val p = LocalAppPalette.current
    SkeletonContainer(announcementAr = "جاري تحميل الشريط الزمني للقطات", modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(0.dp)
        ) {
            repeat(3) {
                Column(
                    modifier = Modifier.width(140.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    SkeletonPill(width = 64.dp, height = 18.dp)
                    Box(
                        modifier = Modifier.fillMaxWidth().height(16.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(modifier = Modifier.fillMaxWidth().height(2.dp).background(p.border))
                        SkeletonCircle(size = 8.dp)
                    }
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 5.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        SkeletonBox(
                            modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9.5f),
                            shape = RoundedCornerShape(10.dp)
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            SkeletonTextLine(width = 76.dp, height = 10.dp)
                            SkeletonTextLine(width = 34.dp, height = 9.dp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun EventRowCardSkeleton(
    modifier: Modifier = Modifier,
    isFirstInDay: Boolean = false,
    isLastInDay: Boolean = false,
    compactAlert: Boolean = false
) {
    val p = LocalAppPalette.current
    val railLineColor = p.border.copy(alpha = if (p.isDark) 0.78f else 0.82f)
    val nodeDotColor = p.border
    val nodeHaloColor = p.border.copy(alpha = if (p.isDark) 0.28f else 0.35f)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .drawBehind {
                val railX = if (layoutDirection == LayoutDirection.Rtl) {
                    size.width - 51.dp.toPx()
                } else {
                    51.dp.toPx()
                }
                val nodeY = 25.dp.toPx().coerceAtMost(size.height * 0.5f)
                val haloR = 7.dp.toPx()
                val dotR = 4.dp.toPx()
                val strokeW = 1.8.dp.toPx()
                val lineGap = haloR + 1.5.dp.toPx()
                if (!isFirstInDay) {
                    val topEnd = (nodeY - lineGap).coerceAtLeast(0f)
                    if (topEnd > 0f) {
                        drawLine(
                            color = railLineColor,
                            start = Offset(railX, 0f),
                            end = Offset(railX, topEnd),
                            strokeWidth = strokeW,
                            cap = StrokeCap.Round
                        )
                    }
                }
                if (!isLastInDay) {
                    val botStart = (nodeY + lineGap).coerceAtMost(size.height)
                    if (size.height > botStart) {
                        drawLine(
                            color = railLineColor,
                            start = Offset(railX, botStart),
                            end = Offset(railX, size.height),
                            strokeWidth = strokeW,
                            cap = StrokeCap.Round
                        )
                    }
                }
                drawCircle(color = nodeHaloColor, radius = haloR, center = Offset(railX, nodeY))
                drawCircle(color = nodeDotColor, radius = dotR, center = Offset(railX, nodeY))
            }
            .padding(bottom = if (isLastInDay) 2.dp else 10.dp),
        verticalAlignment = Alignment.Top
    ) {
        // 1:1 mirror of RTL timeline clock column (42.dp + 18.dp track = 60.dp)
        Column(
            modifier = Modifier
                .width(42.dp)
                .padding(top = 13.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            SkeletonTextLine(width = 30.dp, height = 10.dp)
            SkeletonTextLine(width = 14.dp, height = 8.dp)
        }
        Spacer(modifier = Modifier.width(18.dp))

        // 1:1 mirror of EventRowCard (either Compact Alert Strip ~56.dp OR Full Photo Event Card ~105.dp)
        if (compactAlert) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = p.surface,
                border = BorderStroke(1.dp, p.border),
                shadowElevation = 0.dp,
                modifier = Modifier.weight(1f)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SkeletonBox(
                        modifier = Modifier.size(38.dp),
                        shape = RoundedCornerShape(11.dp)
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        SkeletonTextLine(widthFraction = 0.68f, height = 12.dp)
                        SkeletonTextLine(width = 56.dp, height = 9.dp)
                    }
                    SkeletonCircle(size = 18.dp)
                }
            }
        } else {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = p.surface,
                border = BorderStroke(1.dp, p.border),
                shadowElevation = 0.dp,
                modifier = Modifier.weight(1f)
            ) {
                Row(
                    modifier = Modifier.padding(10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    SkeletonBox(
                        modifier = Modifier.size(width = 98.dp, height = 84.dp),
                        shape = RoundedCornerShape(12.dp)
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(28.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            SkeletonTextLine(widthFraction = 0.72f, height = 12.5.dp)
                            SkeletonCircle(size = 18.dp)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            SkeletonBox(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(34.dp),
                                shape = RoundedCornerShape(10.dp)
                            )
                            SkeletonBox(
                                modifier = Modifier.size(34.dp),
                                shape = RoundedCornerShape(10.dp)
                            )
                        }
                        SkeletonTextLine(width = 62.dp, height = 9.5.dp)
                    }
                }
            }
        }
    }
}

@Composable
private fun EventDaySeparatorSkeleton(isFirstSection: Boolean) {
    val p = LocalAppPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = if (isFirstSection) 6.dp else 18.dp, bottom = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        SkeletonPill(width = 148.dp, height = 26.dp)
        Box(
            modifier = Modifier
                .weight(1f)
                .height(1.dp)
                .background(p.border.copy(alpha = 0.75f))
        )
    }
}

@Composable
fun EventsListSkeleton(modifier: Modifier = Modifier) {
    val p = LocalAppPalette.current
    SkeletonContainer(announcementAr = "جاري تحميل سجل الأحداث", modifier = modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(0.dp)) {
            // 1:1 mirror of scrollable EventsCompactTodaySummaryStrip (first item inside LazyColumn)
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = p.surface,
                border = BorderStroke(1.dp, p.border),
                shadowElevation = 0.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 6.dp, vertical = 5.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    repeat(4) {
                        SkeletonBox(
                            modifier = Modifier
                                .weight(1f)
                                .height(36.dp),
                            shape = RoundedCornerShape(10.dp)
                        )
                    }
                }
            }
            // Day 1 timeline group (mix of compact alerts + full photo cards)
            EventDaySeparatorSkeleton(isFirstSection = true)
            EventRowCardSkeleton(isFirstInDay = true, isLastInDay = false, compactAlert = true)
            EventRowCardSkeleton(isFirstInDay = false, isLastInDay = false, compactAlert = false)
            EventRowCardSkeleton(isFirstInDay = false, isLastInDay = true, compactAlert = true)
            // Day 2 distinct gap + separator + 2 connected cards
            EventDaySeparatorSkeleton(isFirstSection = false)
            EventRowCardSkeleton(isFirstInDay = true, isLastInDay = false, compactAlert = false)
            EventRowCardSkeleton(isFirstInDay = false, isLastInDay = true, compactAlert = true)
        }
    }
}

@Composable
fun RecordingGridCardSkeleton(modifier: Modifier = Modifier) {
    val p = LocalAppPalette.current
    Surface(
        shape = RoundedCornerShape(15.dp),
        color = p.surface,
        border = BorderStroke(1.dp, p.border),
        shadowElevation = 0.dp,
        modifier = modifier
    ) {
        Column {
            SkeletonBox(
                modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f),
                shape = RoundedCornerShape(topStart = 15.dp, topEnd = 15.dp)
            )
            Column(
                modifier = Modifier.padding(start = 8.dp, end = 6.dp, top = 6.dp, bottom = 7.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().height(32.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        SkeletonTextLine(widthFraction = 0.74f, height = 11.5.dp)
                    }
                    SkeletonBox(
                        modifier = Modifier.size(32.dp),
                        shape = RoundedCornerShape(9.dp)
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 3.dp, start = 1.dp, end = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SkeletonTextLine(width = 50.dp, height = 9.5.dp)
                    SkeletonTextLine(width = 36.dp, height = 9.5.dp)
                }
            }
        }
    }
}

@Composable
fun RecordingsGridSkeleton(modifier: Modifier = Modifier) {
    SkeletonContainer(announcementAr = "جاري تحميل مكتبة التسجيلات", modifier = modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 0.dp, bottom = 0.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                SkeletonTextLine(width = 128.dp, height = 12.dp)
                SkeletonPill(width = 30.dp, height = 18.dp)
            }
            repeat(4) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    RecordingGridCardSkeleton(modifier = Modifier.weight(1f))
                    RecordingGridCardSkeleton(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
fun FaceRowCardSkeleton(modifier: Modifier = Modifier) {
    val p = LocalAppPalette.current
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = p.surface,
        border = BorderStroke(1.dp, p.border),
        shadowElevation = 0.dp,
        modifier = modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SkeletonCircle(size = 50.dp)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    SkeletonTextLine(width = 104.dp, height = 13.dp)
                    SkeletonPill(width = 48.dp, height = 18.dp)
                }
                SkeletonTextLine(width = 138.dp, height = 10.dp)
            }
            SkeletonCircle(size = 28.dp)
        }
    }
}

@Composable
fun ScheduleFormSkeleton(modifier: Modifier = Modifier) {
    val p = LocalAppPalette.current
    SkeletonContainer(announcementAr = "جاري تحميل إعدادات الجدولة", modifier = modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = p.surface,
                border = BorderStroke(1.dp, p.border),
                shadowElevation = 0.dp
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SkeletonTextLine(width = 120.dp, height = 14.dp)
                    SkeletonBox(modifier = Modifier.fillMaxWidth().height(50.dp), shape = RoundedCornerShape(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SkeletonBox(modifier = Modifier.weight(1f).height(38.dp), shape = RoundedCornerShape(12.dp))
                        SkeletonBox(modifier = Modifier.weight(1f).height(38.dp), shape = RoundedCornerShape(12.dp))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SkeletonBox(modifier = Modifier.weight(1f).height(50.dp), shape = RoundedCornerShape(12.dp))
                        SkeletonBox(modifier = Modifier.weight(1f).height(50.dp), shape = RoundedCornerShape(12.dp))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        repeat(4) { SkeletonPill(width = 68.dp, height = 28.dp, modifier = Modifier.weight(1f)) }
                    }
                    SkeletonBox(modifier = Modifier.fillMaxWidth().height(44.dp), shape = RoundedCornerShape(12.dp))
                }
            }
            repeat(2) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = p.surface,
                    border = BorderStroke(1.dp, p.border),
                    shadowElevation = 0.dp
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            SkeletonTextLine(widthFraction = 0.55f, height = 13.dp)
                            SkeletonTextLine(widthFraction = 0.72f, height = 10.5.dp)
                            SkeletonTextLine(widthFraction = 0.64f, height = 9.5.dp)
                        }
                        SkeletonPill(width = 44.dp, height = 24.dp)
                    }
                }
            }
        }
    }
}

@Composable
fun SuspiciousRulesSkeleton(modifier: Modifier = Modifier) {
    val p = LocalAppPalette.current
    SkeletonContainer(announcementAr = "جاري تحميل قواعد السلوك المشبوه", modifier = modifier.fillMaxWidth()) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = p.surface,
            border = BorderStroke(1.dp, p.border),
            shadowElevation = 0.dp
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                repeat(2) { idx ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        SkeletonTextLine(width = if (idx == 0) 168.dp else 118.dp, height = 13.dp)
                        SkeletonPill(width = 46.dp, height = 26.dp)
                    }
                    HorizontalDivider(color = p.border)
                }
                repeat(4) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SkeletonBox(modifier = Modifier.weight(1f).height(52.dp), shape = RoundedCornerShape(12.dp))
                        SkeletonBox(modifier = Modifier.weight(1f).height(52.dp), shape = RoundedCornerShape(12.dp))
                    }
                }
                SkeletonBox(modifier = Modifier.fillMaxWidth().height(46.dp), shape = RoundedCornerShape(12.dp))
            }
        }
    }
}

@Composable
fun SettingsCardRowsSkeleton(rowCount: Int = 4, modifier: Modifier = Modifier) {
    val p = LocalAppPalette.current
    SkeletonContainer(announcementAr = "جاري تحميل الإعدادات", modifier = modifier.fillMaxWidth()) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = p.surface,
            border = BorderStroke(1.dp, p.border),
            shadowElevation = 0.dp
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    SkeletonBox(modifier = Modifier.size(34.dp), shape = RoundedCornerShape(10.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        SkeletonTextLine(width = 132.dp, height = 13.dp)
                        SkeletonTextLine(width = 186.dp, height = 10.dp)
                    }
                }
                repeat(rowCount) { idx ->
                    if (idx > 0) HorizontalDivider(color = p.border.copy(alpha = 0.5f))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            SkeletonTextLine(width = 148.dp, height = 12.dp)
                            SkeletonTextLine(width = 192.dp, height = 10.dp)
                        }
                        SkeletonPill(width = 44.dp, height = 24.dp)
                    }
                }
            }
        }
    }
}

@Composable
fun SettingsFcmStatusSkeleton(modifier: Modifier = Modifier) {
    val p = LocalAppPalette.current
    SkeletonContainer(announcementAr = "جاري فحص حالة التشفير العائلي", modifier = modifier.fillMaxWidth()) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = p.surface2,
            border = BorderStroke(1.dp, p.border),
            shadowElevation = 0.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                repeat(2) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        SkeletonTextLine(width = 118.dp, height = 14.dp)
                        SkeletonTextLine(width = 96.dp, height = 14.dp)
                    }
                }
            }
        }
    }
}

@Composable
fun SettingsFieldsSkeleton(fieldCount: Int = 5, modifier: Modifier = Modifier) {
    val p = LocalAppPalette.current
    SkeletonContainer(announcementAr = "جاري تحميل بيانات الربط", modifier = modifier.fillMaxWidth()) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = p.surface,
            border = BorderStroke(1.dp, p.border),
            shadowElevation = 0.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SkeletonTextLine(width = 136.dp, height = 13.5.dp)
                repeat(fieldCount) {
                    SkeletonBox(modifier = Modifier.fillMaxWidth().height(48.dp), shape = RoundedCornerShape(12.dp))
                }
                SkeletonBox(modifier = Modifier.fillMaxWidth().height(44.dp), shape = RoundedCornerShape(12.dp))
            }
        }
    }
}

@Composable
fun CalendarGridSkeleton(modifier: Modifier = Modifier) {
    SkeletonContainer(announcementAr = "جاري تحميل التقويم", modifier = modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            repeat(5) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    repeat(7) {
                        SkeletonBox(
                            modifier = Modifier.weight(1f).height(42.dp),
                            shape = RoundedCornerShape(11.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun VideoControlsBarSkeleton(darkStage: Boolean, modifier: Modifier = Modifier) {
    val p = LocalAppPalette.current
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (darkStage) Color(0xFF141920) else p.surface2,
        border = BorderStroke(1.dp, if (darkStage) Color.White.copy(alpha = 0.14f) else p.border),
        modifier = modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            SkeletonCircle(size = 26.dp, darkStage = darkStage)
            SkeletonTextLine(width = 34.dp, height = 10.dp, darkStage = darkStage)
            SkeletonBox(
                modifier = Modifier.weight(1f).height(8.dp),
                shape = RoundedCornerShape(999.dp),
                darkStage = darkStage
            )
            SkeletonTextLine(width = 34.dp, height = 10.dp, darkStage = darkStage)
            SkeletonCircle(size = 24.dp, darkStage = darkStage)
        }
    }
}

/** 1:1 RTL Shimmer skeleton for RecordingGridCard (video/photo card in RecordingsPage). */
@Composable
fun VideoCardSkeleton(modifier: Modifier = Modifier) {
    RecordingGridCardSkeleton(modifier = modifier)
}

/** 1:1 RTL Shimmer skeleton for EventRowCard (event item in EventsPage). */
@Composable
fun EventCardSkeleton(modifier: Modifier = Modifier) {
    EventRowCardSkeleton(modifier = modifier)
}

/** Full RTL Shimmer skeleton for FacesPage list hydration & refresh (mirrors headerless compact layout 1:1). */
@Composable
fun FacesListSkeleton(
    rowCount: Int = 5,
    modifier: Modifier = Modifier
) {
    SkeletonContainer(announcementAr = "جاري تحميل قائمة الوجوه", modifier = modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            repeat(rowCount.coerceIn(1, 8)) {
                FaceRowCardSkeleton()
            }
        }
    }
}

/**
 * Compact bottom RTL Shimmer placeholder rendered inside LazyVerticalGrid / LazyColumn
 * while loading the next incremental batch during infinite scroll.
 */
@Composable
fun LoadMoreSkeletonFooter(
    mode: LoadMoreSkeletonMode,
    modifier: Modifier = Modifier
) {
    SkeletonContainer(
        announcementAr = "جاري تحميل المزيد من العناصر",
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
    ) {
        when (mode) {
            LoadMoreSkeletonMode.GRID_MEDIA -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    VideoCardSkeleton(modifier = Modifier.weight(1f))
                    VideoCardSkeleton(modifier = Modifier.weight(1f))
                }
            }
            LoadMoreSkeletonMode.EVENTS_LIST -> {
                Column(verticalArrangement = Arrangement.spacedBy(0.dp)) {
                    EventRowCardSkeleton(isFirstInDay = false, isLastInDay = false)
                    EventRowCardSkeleton(isFirstInDay = false, isLastInDay = true)
                }
            }
            LoadMoreSkeletonMode.FACES_LIST -> {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FaceRowCardSkeleton()
                    FaceRowCardSkeleton()
                }
            }
        }
    }
}
