package com.example.smartdoorcam

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

private data class VisitorPhotoRenderState(
    val loading: Boolean,
    val imageBitmap: ImageBitmap?
)

private enum class CallDragSide {
    NONE,
    ANSWER,
    DECLINE
}

private class HoldJobRef {
    var resetJob: Job? = null
}

private class DragJobRefs {
    var snapBackJob: Job? = null
    var ringAnimJob: Job? = null
}

private class ActiveDragOwnershipRef {
    var owner: CallDragSide = CallDragSide.NONE
}

/**
 * Full-Screen Incoming Doorbell Call Activity (Samsung One UI incoming-call choreography,
 * registered `android:exported="false"`, `showWhenLocked="true"`, `turnScreenOn="true"`,
 * `excludeFromRecents="true"`, `taskAffinity=""`):
 * - 100% Frame-0 RTL across the screen with ONLY the bottom Answer/Decline row locked to physical LTR
 *   (Green Answer on Physical Left, Red Decline on Physical Right).
 * - Exact `WindowsLightPalette` / `ObsidianDarkPalette`, `MaterialExpressiveTheme` (`spatial` + `effects` +
 *   automatic `InstantMotionScheme`), zero emojis, zero raw spinners, zero heavy `Modifier.blur`.
 * - Zero-recomposition-per-frame drag rings, pulsing waves, and hold-to-open progress fill strictly inside
 *   `Modifier.graphicsLayer {}` and `Modifier.drawBehind {}`.
 * - Hardware Volume Up / Volume Down instant mute without altering OS volume or dismissing the screen.
 * - Strict Keyguard unlock handoff & `DoorSecurityGate` + `AppLockManager` enforcement on Door Open.
 * - Privacy-by-default post-answer muted microphone handoff (`EXTRA_START_MIC_MUTED = true`).
 */
class DoorbellCallActivity : ComponentActivity() {

    private var activeCallId by mutableStateOf("")

    override fun attachBaseContext(newBase: Context) {
        val arLocale = Locale.forLanguageTag("ar")
        Locale.setDefault(arLocale)
        val cfg = Configuration(newBase.resources.configuration)
        cfg.setLocale(arLocale)
        cfg.setLayoutDirection(arLocale)
        super.attachBaseContext(newBase.createConfigurationContext(cfg))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val validatedId = validateIncomingCallIntent(intent)
        if (validatedId == null) {
            finish()
            return
        }
        activeCallId = validatedId

        val fastCfg = AppPrefs.loadFastUiOnly(this)
        AppLockManager.init(applicationContext)
        if (AppLockManager.settings.value.privacyScreenSecure) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        window.setBackgroundDrawable(
            ColorDrawable(if (fastCfg.darkMode) 0xFF0B0E14.toInt() else 0xFFF4F5F7.toInt())
        )
        val insetsCtrl = WindowCompat.getInsetsController(window, window.decorView)
        insetsCtrl.isAppearanceLightStatusBars = !fastCfg.darkMode
        insetsCtrl.isAppearanceLightNavigationBars = !fastCfg.darkMode

        setContent {
            SmartDoorCamTheme(
                darkMode = fastCfg.darkMode,
                disableAnimations = fastCfg.disableAnimations
            ) {
                ShimmerClockHost(forceReducedMotion = fastCfg.disableAnimations) {
                    DoorbellCallScreen(
                        expectedCallId = activeCallId,
                        onAnswer = { callId, onUnlockAborted ->
                            handleAnswerClick(callId, onUnlockAborted)
                        },
                        onDecline = { callId ->
                            DoorbellCallCoordinator.declineCall(applicationContext, callId)
                            finishAndRemoveTaskSafely()
                        },
                        onMuteSilently = { callId ->
                            DoorbellCallCoordinator.muteIfRinging(applicationContext, callId)
                        },
                        onRequestOpenDoor = { callId, onResult ->
                            DoorbellCallCoordinator.requestDoorOpenFromCall(this, callId) { ok, msg ->
                                if (ok) {
                                    runOnUiThread {
                                        Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
                                    }
                                    finishAndRemoveTaskSafely()
                                }
                                onResult(ok, msg)
                            }
                        },
                        onFinished = { finishAndRemoveTaskSafely() }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val validatedId = validateIncomingCallIntent(intent)
        if (validatedId != null) {
            activeCallId = validatedId
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (DoorbellCallEngine.shouldInterceptVolumeKey(DoorbellCallCoordinator.state.value)) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    DoorbellCallCoordinator.muteByVolumeKey(applicationContext, activeCallId)
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun handleAnswerClick(callId: String, onUnlockAborted: (String?) -> Unit) {
        val openLive = Intent(this, MainActivity::class.java).apply {
            action = IntentSecurityPolicy.ACTION_ANSWER_DOORBELL_CALL
            putExtra(NotificationChannelIds.EXTRA_DOORBELL_CALL_ID, callId)
            putExtra(NotificationChannelIds.EXTRA_START_MIC_MUTED, DoorbellCallEngine.ANSWER_STARTS_MIC_MUTED)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
        }
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && km?.isKeyguardLocked == true) {
            // Keep Activity alive while OS keyguard unlock prompt is shown; mute ringing only until unlock succeeds!
            DoorbellCallCoordinator.muteIfRinging(applicationContext, callId)
            km.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() {
                    DoorbellCallCoordinator.answerCall(applicationContext, callId)
                    runCatching { startActivity(openLive) }
                    finishAndRemoveTaskSafely()
                }

                override fun onDismissCancelled() {
                    onUnlockAborted(null)
                }

                override fun onDismissError() {
                    onUnlockAborted("افتح قفل الهاتف أولاً لفتح البث المباشر")
                }
            })
        } else {
            DoorbellCallCoordinator.answerCall(applicationContext, callId)
            runCatching { startActivity(openLive) }
            finishAndRemoveTaskSafely()
        }
    }

    private fun finishAndRemoveTaskSafely() {
        runCatching { finishAndRemoveTask() }.onFailure { finish() }
    }

    private fun validateIncomingCallIntent(incoming: Intent?): String? {
        if (incoming == null) return null
        val callIdExtra = runCatching {
            incoming.getStringExtra(NotificationChannelIds.EXTRA_DOORBELL_CALL_ID)
        }.getOrNull()
        return IntentSecurityPolicy.validateDoorbellShowPayload(
            action = incoming.action,
            callId = callIdExtra,
            flags = incoming.flags
        )
    }
}

/**
 * Isolated 1-second leaf countdown text so ticking every second NEVER recomposes the photo,
 * concentric rings, or Samsung drag controls.
 */
@Composable
private fun DoorbellRemainingCountdownText(ringing: DoorbellCallState.Ringing) {
    val p = LocalAppPalette.current
    var remainingSec by remember(ringing.callId) {
        mutableIntStateOf(DoorbellCallEngine.remainingSeconds(ringing, System.currentTimeMillis()))
    }
    LaunchedEffect(ringing.callId, ringing.startedAtMs, ringing.timeoutSeconds) {
        while (true) {
            remainingSec = DoorbellCallEngine.remainingSeconds(ringing, System.currentTimeMillis())
            delay(1_000L)
        }
    }
    Text(
        text = "متبقي ${remainingSec}ث",
        color = p.textMuted,
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1
    )
}

@Composable
private fun DoorbellCompactStatusHeader(
    ringing: DoorbellCallState.Ringing,
    ringColor: Color
) {
    val p = LocalAppPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (ringing.muted) AppIcons.VolumeOff else AppIcons.Bell,
            contentDescription = null,
            tint = if (ringing.muted) p.textMuted else ringColor,
            modifier = Modifier.size(16.dp)
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = "جرس الباب يرن الآن",
            color = if (ringing.muted) p.textMuted else p.textMain,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1
        )
        Text(
            text = " • ",
            color = p.textSubtle,
            fontSize = 13.sp
        )
        DoorbellRemainingCountdownText(ringing = ringing)
        if (ringing.isSimulated) {
            Spacer(Modifier.width(8.dp))
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = p.surface.copy(alpha = 0.85f),
                border = BorderStroke(1.dp, p.border)
            ) {
                Text(
                    text = "معاينة",
                    color = p.textMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                )
            }
        }
    }
}

/**
 * Pocket-safe central "فتح الباب" pill positioned in Samsung One UI's quick-action thumb triangle
 * above the midpoint between the Answer and Decline drag circles.
 * - Requires a deliberate 650ms hold (`DOOR_OPEN_HOLD_MS`) with RTL progress fill drawn exclusively
 *   in `drawBehind` (0 recompositions/frame) to prevent accidental pocket activation.
 * - Always delegates through `DoorSecurityGate` and `AppLockManager.requireAuthForDoorOpen`.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun HoldToOpenDoorPill(
    callId: String,
    busy: Boolean,
    enabled: Boolean,
    onTriggerOpenDoor: () -> Unit,
    onShortTapHint: () -> Unit,
    modifier: Modifier = Modifier
) {
    val p = LocalAppPalette.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val latestMotionScheme by rememberUpdatedState(MaterialTheme.motionScheme)
    val latestBusy by rememberUpdatedState(busy)
    val latestEnabled by rememberUpdatedState(enabled)
    val latestOnTrigger by rememberUpdatedState(onTriggerOpenDoor)
    val latestOnShortHint by rememberUpdatedState(onShortTapHint)

    val holdProgress = remember(callId) { mutableFloatStateOf(0f) }
    val jobRef = remember(callId) { HoldJobRef() }

    val pillShape = RoundedCornerShape(999.dp)
    val fillTint = p.accentEmerald.copy(alpha = if (p.isDark) 0.32f else 0.22f)
    val containerColor = when {
        busy -> p.accentEmerald.copy(alpha = if (p.isDark) 0.24f else 0.14f)
        p.isDark -> p.surface.copy(alpha = 0.92f)
        else -> p.surface.copy(alpha = 0.96f)
    }

    Surface(
        shape = pillShape,
        color = containerColor,
        border = BorderStroke(1.dp, p.accentEmerald.copy(alpha = if (busy) 0.72f else 0.45f)),
        shadowElevation = if (p.isDark) 0.dp else 2.dp,
        modifier = modifier
            .height(48.dp)
            .clip(pillShape)
            .rtlButtonShimmer(busy, shape = pillShape)
            .semantics(mergeDescendants = true) {
                contentDescription = "فتح الباب، اضغط مطوّلاً للتأكيد"
                onClick(label = "فتح الباب") {
                    if (!latestBusy && latestEnabled) latestOnTrigger()
                    true
                }
            }
            .pointerInput(callId) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (latestBusy || !latestEnabled) return@awaitEachGesture
                    down.consume()
                    jobRef.resetJob?.cancel()
                    holdProgress.floatValue = 0f
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    var completed = false
                    var abortedBySlideOrDisable = false
                    val fillJob = scope.launch {
                        val startMs = SystemClock.uptimeMillis()
                        val durationMs = DoorbellCallEngine.DOOR_OPEN_HOLD_MS
                        while (true) {
                            if (latestBusy || !latestEnabled || abortedBySlideOrDisable) {
                                holdProgress.floatValue = 0f
                                return@launch
                            }
                            val elapsed = SystemClock.uptimeMillis() - startMs
                            val frac = (elapsed.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                            holdProgress.floatValue = frac
                            if (frac >= 1f) {
                                if (latestBusy || !latestEnabled || abortedBySlideOrDisable) {
                                    holdProgress.floatValue = 0f
                                    return@launch
                                }
                                completed = true
                                val confirmCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                    HapticFeedbackConstants.CONFIRM
                                } else {
                                    HapticFeedbackConstants.LONG_PRESS
                                }
                                view.performHapticFeedback(confirmCode)
                                holdProgress.floatValue = 0f
                                latestOnTrigger()
                                break
                            }
                            delay(16L)
                        }
                    }
                    var fingerLifted = false
                    val slop = viewConfiguration.touchSlop
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (latestBusy || !latestEnabled) {
                                abortedBySlideOrDisable = true
                                break
                            }
                            val pos = change.position
                            val outOfBounds = pos.x < -slop || pos.x > size.width + slop ||
                                pos.y < -slop || pos.y > size.height + slop
                            if (outOfBounds) {
                                abortedBySlideOrDisable = true
                                break
                            }
                            if (!change.pressed || change.changedToUpIgnoreConsumed()) {
                                change.consume()
                                fingerLifted = true
                                break
                            }
                        }
                    } finally {
                        fillJob.cancel()
                        if (!completed) {
                            val from = holdProgress.floatValue
                            if (fingerLifted && !abortedBySlideOrDisable) {
                                latestOnShortHint()
                            }
                            if (from > 0f) {
                                jobRef.resetJob = scope.launch {
                                    animate(
                                        initialValue = from,
                                        targetValue = 0f,
                                        animationSpec = AppMotion.fastEffects(latestMotionScheme)
                                    ) { v, _ -> holdProgress.floatValue = v }
                                }
                            }
                        }
                    }
                }
            }
    ) {
        Row(
            modifier = Modifier
                .drawBehind {
                    val frac = holdProgress.floatValue
                    if (frac > 0.001f) {
                        val fillW = size.width * frac
                        val startX = if (layoutDirection == LayoutDirection.Rtl) size.width - fillW else 0f
                        drawRect(
                            color = fillTint,
                            topLeft = Offset(startX, 0f),
                            size = Size(fillW, size.height)
                        )
                    }
                }
                .padding(horizontal = 22.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = AppIcons.LockOpen,
                contentDescription = null,
                tint = p.accentEmerald,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = if (busy) "جاري فتح الباب..." else "فتح الباب",
                color = p.textMain,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * Samsung One UI 360-degree circular drag-to-answer / drag-to-decline control:
 * - Compact `96.dp` layout box (fits comfortably on narrow phones inside the one-handed thumb arc)
 *   while drawing the expanding `160.dp` target ring unclipped in `Modifier.drawBehind` and moving
 *   the `66.dp` circular button strictly inside `Modifier.graphicsLayer` (**0 recompositions/frame**).
 * - Triggers ONLY when dragged `>= 82%` of outer radius (`DoorbellCallEngine.evaluateCircularDrag`).
 * - Releases below `82%` spring smoothly back to center via `MaterialTheme.motionScheme.defaultSpatialSpec()`.
 * - Exposes full TalkBack `semantics { onClick(...) }` fallback.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SamsungCircularDragButton(
    callId: String,
    accentColor: Color,
    icon: ImageVector,
    contentDesc: String,
    actionLabel: String,
    busy: Boolean,
    dimmed: Boolean,
    pulseProgressState: State<Float>,
    reducedMotion: Boolean,
    onTryClaimDrag: () -> Boolean,
    isDragOwner: () -> Boolean,
    onReleaseDrag: () -> Unit,
    onTriggered: () -> Unit
) {
    val view = LocalView.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val latestMotionScheme by rememberUpdatedState(MaterialTheme.motionScheme)
    val latestBusy by rememberUpdatedState(busy)
    val latestDimmed by rememberUpdatedState(dimmed)
    val latestOnTryClaim by rememberUpdatedState(onTryClaimDrag)
    val latestIsDragOwner by rememberUpdatedState(isDragOwner)
    val latestOnRelease by rememberUpdatedState(onReleaseDrag)
    val latestOnTriggered by rememberUpdatedState(onTriggered)

    val outerAlphaState = animateFloatAsState(
        targetValue = if (dimmed) 0.14f else 1f,
        animationSpec = AppMotion.fastEffects(),
        label = "samsung_ring_opposing_alpha"
    )

    val dragDx = remember(callId) { mutableFloatStateOf(0f) }
    val dragDy = remember(callId) { mutableFloatStateOf(0f) }
    val dragProgress = remember(callId) { mutableFloatStateOf(0f) }
    val ringExpand = remember(callId) { Animatable(0f) }
    val jobRefs = remember(callId) { DragJobRefs() }

    val maxRadiusPx = remember(density) { with(density) { 80.dp.toPx() } }

    fun startSnapBack() {
        val startX = dragDx.floatValue
        val startY = dragDy.floatValue
        val startP = dragProgress.floatValue
        jobRefs.ringAnimJob?.cancel()
        jobRefs.snapBackJob?.cancel()
        jobRefs.snapBackJob = scope.launch {
            launch {
                animate(
                    initialValue = startX,
                    targetValue = 0f,
                    animationSpec = AppMotion.defaultSpatial(latestMotionScheme)
                ) { v, _ -> dragDx.floatValue = v }
            }
            launch {
                animate(
                    initialValue = startY,
                    targetValue = 0f,
                    animationSpec = AppMotion.defaultSpatial(latestMotionScheme)
                ) { v, _ -> dragDy.floatValue = v }
            }
            launch {
                animate(
                    initialValue = startP,
                    targetValue = 0f,
                    animationSpec = AppMotion.fastEffects(latestMotionScheme)
                ) { v, _ -> dragProgress.floatValue = v }
            }
            launch {
                ringExpand.animateTo(0f, AppMotion.defaultSpatial(latestMotionScheme))
            }
        }
    }

    // Reset button smoothly to center if an unlock handoff was cancelled and busy clears
    LaunchedEffect(busy) {
        if (!busy && (dragDx.floatValue != 0f || dragDy.floatValue != 0f || ringExpand.value != 0f)) {
            latestOnRelease()
            startSnapBack()
        }
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(96.dp)
            .graphicsLayer { alpha = outerAlphaState.value }
            .drawBehind {
                val center = Offset(size.width / 2f, size.height / 2f)
                val expand = ringExpand.value.coerceIn(0f, 1.15f)
                val prog = dragProgress.floatValue
                val restHaloR = 44.dp.toPx()
                val targetOuterR = 80.dp.toPx()

                if (expand <= 0.02f) {
                    // Calm Samsung resting halo (gently pulsing when motion enabled)
                    val pulse = if (reducedMotion) 0.5f else {
                        val phase = pulseProgressState.value
                        kotlin.math.sin(phase * Math.PI).toFloat().coerceIn(0f, 1f)
                    }
                    drawCircle(
                        color = accentColor.copy(alpha = 0.14f + 0.08f * pulse),
                        radius = restHaloR + (3.5.dp.toPx() * pulse),
                        center = center
                    )
                } else {
                    // Expanding Samsung circular target ring (160.dp diameter at full expand)
                    val currentR = restHaloR + ((targetOuterR - restHaloR) * expand)
                    drawCircle(
                        color = accentColor.copy(alpha = (0.10f + 0.08f * prog) * expand.coerceAtMost(1f)),
                        radius = currentR,
                        center = center
                    )
                    drawCircle(
                        color = accentColor.copy(alpha = (0.42f + 0.48f * prog).coerceIn(0f, 0.92f)),
                        radius = currentR,
                        center = center,
                        style = Stroke(width = (2.dp + 1.2.dp * prog).toPx())
                    )
                }
            }
            .semantics(mergeDescendants = true) {
                contentDescription = contentDesc
                onClick(label = actionLabel) {
                    if (!latestBusy && !latestDimmed) latestOnTriggered()
                    true
                }
            }
            .pointerInput(callId, maxRadiusPx) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (latestBusy || latestDimmed) return@awaitEachGesture
                    // Synchronous main-thread atomic claim eliminates same-frame two-thumb race!
                    if (!latestOnTryClaim()) return@awaitEachGesture
                    val pointerId = down.id
                    val origin = down.position
                    var triggered = false

                    jobRefs.snapBackJob?.cancel()
                    jobRefs.ringAnimJob?.cancel()
                    dragDx.floatValue = 0f
                    dragDy.floatValue = 0f
                    dragProgress.floatValue = 0f

                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    jobRefs.ringAnimJob = scope.launch {
                        ringExpand.animateTo(1f, AppMotion.defaultSpatial(latestMotionScheme))
                    }

                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                            if (!latestIsDragOwner() || latestBusy) break
                            if (!change.pressed || change.changedToUpIgnoreConsumed()) {
                                change.consume()
                                break
                            }
                            val dx = change.position.x - origin.x
                            val dy = change.position.y - origin.y
                            val eval = DoorbellCallEngine.evaluateCircularDrag(dx, dy, maxRadiusPx)
                            change.consume()
                            dragDx.floatValue = eval.clampedDx
                            dragDy.floatValue = eval.clampedDy
                            dragProgress.floatValue = eval.progress

                            if (eval.thresholdReached && !triggered) {
                                triggered = true
                                val confirmCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                    HapticFeedbackConstants.CONFIRM
                                } else {
                                    HapticFeedbackConstants.LONG_PRESS
                                }
                                view.performHapticFeedback(confirmCode)
                                latestOnTriggered()
                                break
                            }
                        }
                    } finally {
                        if (!triggered) {
                            latestOnRelease()
                            startSnapBack()
                        }
                    }
                }
            }
    ) {
        Surface(
            shape = CircleShape,
            color = accentColor,
            shadowElevation = 4.dp,
            modifier = Modifier
                .size(66.dp)
                .graphicsLayer {
                    translationX = dragDx.floatValue
                    translationY = dragDy.floatValue
                    val s = 1f + (0.06f * ringExpand.value.coerceIn(0f, 1f))
                    scaleX = s
                    scaleY = s
                }
                .rtlButtonShimmer(busy, shape = CircleShape)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(28.dp)
                )
            }
        }
    }
}

@Composable
private fun DoorbellCallScreen(
    expectedCallId: String,
    onAnswer: (String, onUnlockAborted: (String?) -> Unit) -> Unit,
    onDecline: (String) -> Unit,
    onMuteSilently: (String) -> Unit,
    onRequestOpenDoor: (String, (Boolean, String) -> Unit) -> Unit,
    onFinished: () -> Unit
) {
    val p = LocalAppPalette.current
    val animationsDisabled = LocalAnimationsDisabled.current
    val effectiveReducedMotion = LocalShimmerClock.current?.reducedMotion ?: animationsDisabled
    val callState by DoorbellCallCoordinator.state.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val ringing = callState as? DoorbellCallState.Ringing
    LaunchedEffect(callState, expectedCallId) {
        val currentRinging = callState as? DoorbellCallState.Ringing
        if (currentRinging == null || (expectedCallId.isNotEmpty() && currentRinging.callId != expectedCallId)) {
            onFinished()
        }
    }

    if (ringing == null) {
        Box(modifier = Modifier.fillMaxSize().background(p.bg))
        return
    }

    BackHandler {
        if (!ringing.muted) {
            onMuteSilently(ringing.callId)
        }
    }

    var answeringBusy by remember(ringing.callId) { mutableStateOf(false) }
    var doorOpenBusy by remember(ringing.callId) { mutableStateOf(false) }
    var activeDragSide by remember(ringing.callId) { mutableStateOf(CallDragSide.NONE) }
    var lastActiveHintSide by remember(ringing.callId) { mutableStateOf(CallDragSide.ANSWER) }
    val dragOwnerRef = remember(ringing.callId) { ActiveDragOwnershipRef() }

    val ringColor = when {
        ringing.isKnown -> p.accentEmerald
        ringing.muted -> p.textMuted
        else -> p.warnAmber
    }

    // Shared concentric pulsing wave progress (0 recompositions/frame — read strictly in drawBehind!)
    val waveProgressState = if (!effectiveReducedMotion && !ringing.muted) {
        val transition = rememberInfiniteTransition(label = "doorbell_ring_waves")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 2_200, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "doorbell_wave_phase"
        )
    } else {
        remember { mutableStateOf(0.25f) }
    }

    val previewBitmap = remember(ringing.callId, ringing.photoVersion) {
        DoorbellCallCoordinator.currentPreviewBitmap(ringing.callId)
    }
    val previewImageBitmap = remember(previewBitmap) {
        previewBitmap?.takeIf { !it.isRecycled }?.asImageBitmap()
    }
    val photoRenderState = remember(ringing.photoLoading, previewImageBitmap) {
        VisitorPhotoRenderState(ringing.photoLoading, previewImageBitmap)
    }

    // Soft AppPalette-derived vertical backdrop (zero heavy Modifier.blur!)
    val bgBrush = remember(p.isDark) {
        if (p.isDark) {
            Brush.verticalGradient(listOf(Color(0xFF0B0E14), Color(0xFF101926), Color(0xFF0B0E14)))
        } else {
            Brush.verticalGradient(listOf(Color(0xFFF6F7F9), Color(0xFFECF4F1), Color(0xFFF4F5F7)))
        }
    }

    val compactHeight = LocalConfiguration.current.screenHeightDp < 660
    val contentColModifier = if (compactHeight) {
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp)
    } else {
        Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 12.dp)
    }

    val doorPillAlphaState = animateFloatAsState(
        targetValue = if (activeDragSide == CallDragSide.NONE) 1f else 0f,
        animationSpec = AppMotion.fastEffects(),
        label = "door_pill_fade"
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(bgBrush)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Column(
            modifier = contentColModifier,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // ==================== 1. COMPACT SINGLE-LINE TOP STATUS HEADER ====================
            DoorbellCompactStatusHeader(ringing = ringing, ringColor = ringColor)

            Spacer(Modifier.height(if (compactHeight) 14.dp else 22.dp))

            // ==================== 2. UPPER-THIRD VISITOR IDENTITY (ABOVE PHOTO) ====================
            Text(
                text = DoorbellCallEngine.visitorDisplayName(ringing),
                color = p.textMain,
                fontSize = 31.sp,
                lineHeight = 38.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)
            )

            Spacer(Modifier.height(8.dp))

            val roleColor = if (ringing.isKnown) p.accentEmerald else p.warnAmber
            val roleLabel = remember(ringing.isKnown, ringing.visitorRole, ringing.photoLoading, ringing.matchConfidencePct) {
                buildString {
                    append(DoorbellCallEngine.visitorRoleBadge(ringing))
                    if (ringing.isKnown && ringing.matchConfidencePct != null && ringing.matchConfidencePct > 0) {
                        append(" • تطابق ${ringing.matchConfidencePct}%")
                    }
                }
            }
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = roleColor.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, roleColor.copy(alpha = 0.34f))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = if (ringing.isKnown) AppIcons.ShieldCheck else AppIcons.ShieldAlert,
                        contentDescription = null,
                        tint = roleColor,
                        modifier = Modifier.size(15.dp)
                    )
                    Text(
                        text = roleLabel,
                        color = roleColor,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(Modifier.height(if (compactHeight) 14.dp else 20.dp))

            // ==================== 3. ELEVATED CIRCULAR VISITOR PHOTO ====================
            val photoOuterSize = if (compactHeight) 204.dp else 232.dp
            val photoInnerSize = if (compactHeight) 168.dp else 192.dp
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(photoOuterSize)
                    .drawBehind {
                        val cx = size.width / 2f
                        val cy = size.height / 2f
                        val innerR = (photoInnerSize / 2f).toPx()
                        val maxSpread = 24.dp.toPx()
                        if (effectiveReducedMotion || ringing.muted) {
                            drawCircle(
                                color = ringColor.copy(alpha = 0.20f),
                                radius = innerR + 9.dp.toPx(),
                                center = Offset(cx, cy),
                                style = Stroke(width = 2.dp.toPx())
                            )
                            drawCircle(
                                color = ringColor.copy(alpha = 0.10f),
                                radius = innerR + 18.dp.toPx(),
                                center = Offset(cx, cy),
                                style = Stroke(width = 1.5.dp.toPx())
                            )
                        } else {
                            val phase = waveProgressState.value
                            for (idx in 0..2) {
                                val pWave = (phase + idx / 3f) % 1f
                                val r = innerR + (pWave * maxSpread)
                                val alpha = ((1f - pWave) * 0.38f).coerceIn(0f, 0.38f)
                                drawCircle(
                                    color = ringColor.copy(alpha = alpha),
                                    radius = r,
                                    center = Offset(cx, cy),
                                    style = Stroke(width = 2.2.dp.toPx())
                                )
                            }
                        }
                    }
            ) {
                Surface(
                    shape = CircleShape,
                    color = if (p.isDark) Color(0xFF111824) else Color(0xFF17202D),
                    border = BorderStroke(3.dp, ringColor.copy(alpha = 0.85f)),
                    shadowElevation = if (p.isDark || ringing.photoLoading) 0.dp else 6.dp,
                    modifier = Modifier.size(photoInnerSize)
                ) {
                    val effectsIn = AppMotion.fastEffects<Float>()
                    val effectsOut = AppMotion.fastEffects<Float>()
                    AnimatedContent(
                        targetState = photoRenderState,
                        transitionSpec = {
                            (fadeIn(animationSpec = effectsIn) togetherWith fadeOut(animationSpec = effectsOut))
                                .using(null)
                        },
                        label = "visitor_photo_reveal",
                        modifier = Modifier.fillMaxSize()
                    ) { render ->
                        when {
                            render.loading -> {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .semantics {
                                            liveRegion = LiveRegionMode.Polite
                                            contentDescription = "جاري التقاط صورة الزائر أمام الباب"
                                        }
                                ) {
                                    SkeletonBox(
                                        modifier = Modifier.fillMaxSize(),
                                        shape = CircleShape,
                                        darkStage = true
                                    )
                                }
                            }
                            render.imageBitmap != null -> {
                                Image(
                                    bitmap = render.imageBitmap,
                                    contentDescription = "صورة الزائر أمام الباب",
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize().clip(CircleShape)
                                )
                            }
                            else -> {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(if (p.isDark) Color(0xFF151E2E) else Color(0xFFE5EAF0))
                                ) {
                                    Icon(
                                        imageVector = AppIcons.FaceScan,
                                        contentDescription = "معاينة الزائر",
                                        tint = if (p.isDark) Color(0xFF94A3B8) else p.textMuted,
                                        modifier = Modifier.size(58.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Quiet volume-key muted status chip directly below photo
            AnimatedVisibility(
                visible = ringing.muted,
                enter = AppMotion.fadeEnterFast(),
                exit = AppMotion.fadeExitFast()
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = p.surface,
                    border = BorderStroke(1.dp, p.border),
                    modifier = Modifier.padding(top = 12.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 13.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = AppIcons.VolumeOff,
                            contentDescription = null,
                            tint = p.textMuted,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = if (ringing.mutedByVolumeKey) "تم كتم الرنين • أزرار الصوت" else "تم كتم الرنين",
                            color = p.textMuted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                }
            }

            if (ringing.isSimulated && !ringing.muted) {
                Text(
                    text = "معاينة محلية — الكاميرا متوقفة بأمان",
                    color = p.textSubtle,
                    fontSize = 11.5.sp,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    modifier = Modifier.padding(top = 10.dp)
                )
            }

            // Generous Samsung One UI breathing space separating identity from one-handed thumb zone
            if (compactHeight) {
                Spacer(Modifier.height(22.dp))
            } else {
                Spacer(Modifier.weight(1f))
            }

            // ==================== 4. CENTER GUARDED DOOR-OPEN PILL / DRAG HINT SLOT ====================
            key(ringing.callId) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp),
                    contentAlignment = Alignment.Center
                ) {
                    HoldToOpenDoorPill(
                        callId = ringing.callId,
                        busy = doorOpenBusy,
                        enabled = activeDragSide == CallDragSide.NONE,
                        onTriggerOpenDoor = {
                            if (!doorOpenBusy) {
                                doorOpenBusy = true
                                onRequestOpenDoor(ringing.callId) { _, msg ->
                                    scope.launch {
                                        doorOpenBusy = false
                                        snackbarHostState.currentSnackbarData?.dismiss()
                                        snackbarHostState.showSnackbar(msg)
                                    }
                                }
                            }
                        },
                        onShortTapHint = {
                            scope.launch {
                                snackbarHostState.currentSnackbarData?.dismiss()
                                snackbarHostState.showSnackbar("اضغط مطوّلاً على فتح الباب للتأكيد")
                            }
                        },
                        modifier = Modifier.graphicsLayer { alpha = doorPillAlphaState.value }
                    )

                    androidx.compose.animation.AnimatedVisibility(
                        visible = activeDragSide != CallDragSide.NONE,
                        enter = AppMotion.fadeEnterFast(),
                        exit = AppMotion.fadeExitFast()
                    ) {
                        val isAnswerHint = lastActiveHintSide == CallDragSide.ANSWER
                        val hintColor = if (isAnswerHint) p.accentEmerald else p.dangerRed
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = hintColor.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, hintColor.copy(alpha = 0.35f))
                        ) {
                            Text(
                                text = if (isAnswerHint) "اسحب للخارج للرد" else "اسحب للخارج للرفض",
                                color = hintColor,
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 7.dp)
                            )
                        }
                    }
                }

                Spacer(Modifier.height(if (compactHeight) 18.dp else 24.dp))

                // ==================== 5. PHYSICAL LTR SAMSUNG CIRCULAR DRAG RING ROW ====================
                // Wrapped in LayoutDirection.Ltr strictly here so Green Answer ALWAYS stays on Physical Left
                // and Red Decline ALWAYS stays on Physical Right even in Arabic RTL UI!
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .padding(bottom = if (compactHeight) 24.dp else 26.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Physical Left: Green Answer Circle
                        SamsungCircularDragButton(
                            callId = ringing.callId,
                            accentColor = p.accentEmerald,
                            icon = AppIcons.Phone,
                            contentDesc = "اسحب للخارج للرد على الجرس",
                            actionLabel = "الرد على الجرس",
                            busy = answeringBusy,
                            dimmed = activeDragSide == CallDragSide.DECLINE,
                            pulseProgressState = waveProgressState,
                            reducedMotion = effectiveReducedMotion || ringing.muted,
                            onTryClaimDrag = {
                                if (dragOwnerRef.owner != CallDragSide.NONE) {
                                    false
                                } else {
                                    dragOwnerRef.owner = CallDragSide.ANSWER
                                    lastActiveHintSide = CallDragSide.ANSWER
                                    activeDragSide = CallDragSide.ANSWER
                                    true
                                }
                            },
                            isDragOwner = { dragOwnerRef.owner == CallDragSide.ANSWER },
                            onReleaseDrag = {
                                if (dragOwnerRef.owner == CallDragSide.ANSWER) {
                                    dragOwnerRef.owner = CallDragSide.NONE
                                    activeDragSide = CallDragSide.NONE
                                }
                            },
                            onTriggered = {
                                if (!answeringBusy) {
                                    answeringBusy = true
                                    onAnswer(ringing.callId) { errMsg ->
                                        scope.launch {
                                            answeringBusy = false
                                            if (!errMsg.isNullOrBlank()) {
                                                snackbarHostState.currentSnackbarData?.dismiss()
                                                snackbarHostState.showSnackbar(errMsg)
                                            }
                                        }
                                    }
                                }
                            }
                        )

                        // Physical Right: Red Decline Circle
                        SamsungCircularDragButton(
                            callId = ringing.callId,
                            accentColor = p.dangerRed,
                            icon = AppIcons.PhoneOff,
                            contentDesc = "اسحب للخارج لرفض مكالمة الجرس",
                            actionLabel = "رفض المكالمة",
                            busy = false,
                            dimmed = activeDragSide == CallDragSide.ANSWER,
                            pulseProgressState = waveProgressState,
                            reducedMotion = effectiveReducedMotion || ringing.muted,
                            onTryClaimDrag = {
                                if (dragOwnerRef.owner != CallDragSide.NONE) {
                                    false
                                } else {
                                    dragOwnerRef.owner = CallDragSide.DECLINE
                                    lastActiveHintSide = CallDragSide.DECLINE
                                    activeDragSide = CallDragSide.DECLINE
                                    true
                                }
                            },
                            isDragOwner = { dragOwnerRef.owner == CallDragSide.DECLINE },
                            onReleaseDrag = {
                                if (dragOwnerRef.owner == CallDragSide.DECLINE) {
                                    dragOwnerRef.owner = CallDragSide.NONE
                                    activeDragSide = CallDragSide.NONE
                                }
                            },
                            onTriggered = { onDecline(ringing.callId) }
                        )
                    }
                }
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 228.dp, start = 16.dp, end = 16.dp)
        )
    }
}
