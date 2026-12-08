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
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Pure unit-testable math for Strict Right-to-Left (RTL) Shimmer wave coordinates.
 * Android Canvas coordinates increase Left (0f) -> Right (width) regardless of LayoutDirection,
 * so startX strictly decreases from (refWidth + bandW) down to (-bandW) as progress advances 0f -> 1f.
 */
object RtlShimmerMath {
    const val CYCLE_DURATION_MS = 1250

    /**
     * Returns (localStartX, localEndX) for the shimmer gradient band moving strictly Right -> Left.
     * Subtracting [itemOffsetXPx] synchronizes disparate skeleton cards across the window into one unified sheen.
     */
    fun computeRtlBand(
        progress: Float,
        refWidthPx: Float,
        itemOffsetXPx: Float = 0f
    ): Pair<Float, Float> {
        val p = progress.coerceIn(0f, 1f)
        val w = refWidthPx.coerceAtLeast(180f)
        val bandW = (w * 0.65f).coerceAtLeast(180f)
        val globalStartX = (w + bandW) - p * (w + 2f * bandW)
        val localStartX = globalStartX - itemOffsetXPx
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
    val reducedMotion: Boolean,
    val windowWidthPx: Float
) {
    private var activeCount by mutableIntStateOf(0)
    internal var progressState: State<Float>? = null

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

/** Zero-recomposition draw-time float holder (avoids Snapshot writes during HorizontalPager swipes). */
private class ShimmerFloatRef(var value: Float = 0f)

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
    val controller = remember(reducedMotion, windowWidthPx) {
        ShimmerClockController(reducedMotion = reducedMotion, windowWidthPx = windowWidthPx)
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
        // Direct State<Float> handoff read strictly inside DrawScope (ZERO snapshotFlow coroutine wake-ups/frame!)
        controller.progressState = animProgress
    } else {
        controller.progressState = null
    }

    CompositionLocalProvider(LocalShimmerClock provides controller) {
        content()
    }
}

/**
 * Reusable high-performance RTL Shimmer modifier:
 * - Draws directly in drawBehind (zero per-frame Compose recomposition, zero FBO saveLayer!).
 * - Moves strictly Right -> Left synchronized across the screen (with automatic local fallback inside Dialogs).
 * - Adapts automatically to Light / Dark / Dark Media Stage palettes and Reduced Motion.
 */
fun Modifier.rtlShimmer(
    enabled: Boolean = true,
    shape: Shape = RoundedCornerShape(10.dp),
    darkStage: Boolean = false
): Modifier = composed {
    if (!enabled) return@composed this
    val p = LocalAppPalette.current
    val tone = skeletonToneFor(p, darkStage)
    val gradientColors = remember(tone) { listOf(tone.base, tone.highlight, tone.base) }
    val clock = LocalShimmerClock.current
    val ctx = LocalContext.current
    val userDisableAnims = LocalAnimationsDisabled.current
    val effectiveReducedMotion = remember(clock, ctx, userDisableAnims) {
        val sysReduced = clock?.reducedMotion ?: runCatching {
            Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        }.getOrDefault(false)
        MotionPolicy.effectiveReducedMotion(userDisableAnims, sysReduced)
    }
    val offsetXRef = remember { ShimmerFloatRef(0f) }

    // Support standalone usage inside Dialog windows even if clock isn't mounted (fallback local transition)
    DisposableEffect(clock, enabled) {
        clock?.acquire()
        onDispose { clock?.release() }
    }

    val fallbackProgress: State<Float>? = if (clock == null && !effectiveReducedMotion) {
        val tr = rememberInfiniteTransition(label = "dialog_rtl_shimmer")
        tr.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = RtlShimmerMath.CYCLE_DURATION_MS, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "dialog_rtl_progress"
        )
    } else null

    this
        .clip(shape)
        .onGloballyPositioned { coords ->
            val x = coords.positionInWindow().x
            if (x.isFinite()) offsetXRef.value = x
        }
        .drawBehind {
            if (effectiveReducedMotion) {
                drawRect(color = tone.base)
                return@drawBehind
            }
            val progress = clock?.currentProgress() ?: fallbackProgress?.value ?: 0f
            val offXVal = offsetXRef.value
            val useWindowSync = clock != null && offXVal >= 0f && offXVal <= clock.windowWidthPx
            val refW = if (useWindowSync) clock.windowWidthPx else size.width.coerceAtLeast(180f)
            val offX = if (useWindowSync) offXVal else 0f
            val (startX, endX) = RtlShimmerMath.computeRtlBand(progress, refW, offX)
            val brush = Brush.linearGradient(
                colors = gradientColors,
                start = Offset(startX, 0f),
                end = Offset(endX, size.height * 0.25f)
            )
            drawRect(brush = brush)
        }
}

/**
 * Translucent Right -> Left highlight sweep overlay for ANY busy button, chip, or action banner!
 * Keeps button background color & label intact while communicating live activity smoothly at 60fps.
 */
fun Modifier.rtlButtonShimmer(
    busy: Boolean,
    shape: Shape = RoundedCornerShape(12.dp),
    highlightAlpha: Float = 0.28f
): Modifier = composed {
    if (!busy) return@composed this
    val clock = LocalShimmerClock.current
    val ctx = LocalContext.current
    val userDisableAnims = LocalAnimationsDisabled.current
    val effectiveReducedMotion = remember(clock, ctx, userDisableAnims) {
        val sysReduced = clock?.reducedMotion ?: runCatching {
            Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        }.getOrDefault(false)
        MotionPolicy.effectiveReducedMotion(userDisableAnims, sysReduced)
    }
    val sweepColors = remember(highlightAlpha) {
        listOf(
            Color.Transparent,
            Color.White.copy(alpha = highlightAlpha),
            Color.Transparent
        )
    }
    DisposableEffect(clock, busy) {
        clock?.acquire()
        onDispose { clock?.release() }
    }
    val fallbackProgress: State<Float>? = if (clock == null && !effectiveReducedMotion) {
        val tr = rememberInfiniteTransition(label = "btn_rtl_shimmer")
        tr.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = RtlShimmerMath.CYCLE_DURATION_MS, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "btn_rtl_progress"
        )
    } else null

    this
        .clip(shape)
        .drawWithContent {
            drawContent()
            if (effectiveReducedMotion) {
                drawRect(Color.White.copy(alpha = highlightAlpha * 0.35f))
                return@drawWithContent
            }
            val progress = clock?.currentProgress() ?: fallbackProgress?.value ?: 0f
            val (startX, endX) = RtlShimmerMath.computeRtlBand(progress, size.width.coerceAtLeast(140f), 0f)
            val sweep = Brush.linearGradient(
                colors = sweepColors,
                start = Offset(startX, 0f),
                end = Offset(endX, size.height * 0.3f)
            )
            drawRect(brush = sweep)
        }
}

// ==================== REUSABLE SKELETON PRIMITIVES ====================

@Composable
fun SkeletonBox(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(10.dp),
    darkStage: Boolean = false
) {
    Box(
        modifier = modifier
            .clearAndSetSemantics {}
            .rtlShimmer(enabled = true, shape = shape, darkStage = darkStage)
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
fun EventRowCardSkeleton(modifier: Modifier = Modifier) {
    val p = LocalAppPalette.current
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = p.surface,
        border = BorderStroke(1.dp, p.border),
        shadowElevation = 0.dp,
        modifier = modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(10.dp),
            horizontalArrangement = Arrangement.spacedBy(11.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SkeletonBox(
                modifier = Modifier.size(width = 84.dp, height = 60.dp),
                shape = RoundedCornerShape(12.dp)
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SkeletonTextLine(widthFraction = 0.62f, height = 12.dp)
                    SkeletonTextLine(width = 44.dp, height = 10.dp)
                }
                SkeletonTextLine(widthFraction = 0.90f, height = 10.5.dp)
                SkeletonTextLine(widthFraction = 0.46f, height = 9.5.dp)
            }
            SkeletonCircle(size = 28.dp)
        }
    }
}

@Composable
fun EventsListSkeleton(modifier: Modifier = Modifier) {
    val p = LocalAppPalette.current
    SkeletonContainer(announcementAr = "جاري تحميل سجل الأحداث", modifier = modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // 1:1 mirror of scrollable EventsCompactTodaySummaryStrip (first item inside LazyColumn)
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = p.surface,
                border = BorderStroke(1.dp, p.border),
                shadowElevation = 0.dp,
                modifier = Modifier.fillMaxWidth()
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
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                SkeletonTextLine(width = 126.dp, height = 12.dp)
                SkeletonPill(width = 28.dp, height = 18.dp)
            }
            repeat(6) {
                EventRowCardSkeleton()
            }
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
                modifier = Modifier.padding(start = 9.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                SkeletonTextLine(widthFraction = 0.76f, height = 11.dp)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SkeletonTextLine(width = 40.dp, height = 9.5.dp)
                    SkeletonTextLine(width = 38.dp, height = 9.5.dp)
                }
            }
        }
    }
}

@Composable
fun RecordingsGridSkeleton(modifier: Modifier = Modifier) {
    SkeletonContainer(announcementAr = "جاري تحميل مكتبة التسجيلات", modifier = modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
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
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    EventCardSkeleton()
                    EventCardSkeleton()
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
