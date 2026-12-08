package com.example.smartdoorcam

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

private data class VisitorPhotoRenderState(
    val loading: Boolean,
    val photoVersion: Long,
    val imageBitmap: ImageBitmap?
)

/**
 * Full-Screen Incoming Doorbell Call Activity (registered `android:exported="false"`,
 * `showWhenLocked="true"`, `turnScreenOn="true"`, `excludeFromRecents="true"`, `taskAffinity=""`):
 * - 100% Frame-0 RTL, exact `WindowsLightPalette` / `ObsidianDarkPalette`, `MaterialExpressiveTheme`
 *   (`spatial` + `effects` + automatic `InstantMotionScheme` + system Reduced Motion), zero emojis, zero raw spinners.
 * - Concentric pulsing ring waves drawn exclusively in `drawBehind` (0 recompositions/frame).
 * - Frame-0 `SkeletonBox(darkStage = true)` with TalkBack polite live region transitioning cleanly to live visitor photo.
 * - Strict Keyguard unlock handoff (never finishes prematurely or launches camera behind lockscreen).
 * - Strict `DoorSecurityGate` + `AppLockManager` enforcement on Door Open (never bypasses lockscreen).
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
                        onToggleMute = { callId ->
                            DoorbellCallCoordinator.toggleMute(applicationContext, callId)
                        },
                        onRequestOpenDoor = { callId, onResult ->
                            DoorbellCallCoordinator.requestDoorOpenFromCall(this, callId, onResult)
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

    private fun handleAnswerClick(callId: String, onUnlockAborted: (String?) -> Unit) {
        val openLive = Intent(this, MainActivity::class.java).apply {
            action = IntentSecurityPolicy.ACTION_ANSWER_DOORBELL_CALL
            putExtra(NotificationChannelIds.EXTRA_DOORBELL_CALL_ID, callId)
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

@Composable
private fun DoorbellCallTimerPill(ringing: DoorbellCallState.Ringing) {
    val p = LocalAppPalette.current
    var elapsedSec by remember(ringing.callId) {
        mutableIntStateOf(DoorbellCallEngine.elapsedSeconds(ringing, System.currentTimeMillis()))
    }
    var remainingSec by remember(ringing.callId) {
        mutableIntStateOf(DoorbellCallEngine.remainingSeconds(ringing, System.currentTimeMillis()))
    }
    LaunchedEffect(ringing.callId, ringing.startedAtMs, ringing.timeoutSeconds) {
        while (true) {
            val now = System.currentTimeMillis()
            elapsedSec = DoorbellCallEngine.elapsedSeconds(ringing, now)
            remainingSec = DoorbellCallEngine.remainingSeconds(ringing, now)
            delay(1_000L)
        }
    }
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = p.surface,
        border = BorderStroke(1.dp, p.border)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                imageVector = AppIcons.Clock,
                contentDescription = null,
                tint = p.textMuted,
                modifier = Modifier.size(14.dp)
            )
            Text(
                text = "${DoorbellCallEngine.formatCallTimer(elapsedSec)} • متبقي ${remainingSec}ث",
                color = p.textMuted,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

@Composable
private fun DoorbellCallScreen(
    expectedCallId: String,
    onAnswer: (String, onUnlockAborted: (String?) -> Unit) -> Unit,
    onDecline: (String) -> Unit,
    onToggleMute: (String) -> Unit,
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
            onToggleMute(ringing.callId)
        }
    }

    var answeringBusy by remember(ringing.callId) { mutableStateOf(false) }
    var doorOpenBusy by remember(ringing.callId) { mutableStateOf(false) }

    val ringColor = when {
        ringing.isKnown -> p.accentEmerald
        ringing.muted -> p.textMuted
        else -> p.warnAmber
    }

    // Concentric pulsing ring wave progress (0 recompositions/frame because read strictly inside drawBehind!)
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
    val photoRenderState = remember(ringing.photoLoading, ringing.photoVersion, previewImageBitmap) {
        VisitorPhotoRenderState(ringing.photoLoading, ringing.photoVersion, previewImageBitmap)
    }

    val bgBrush = remember(p.isDark) {
        if (p.isDark) {
            Brush.verticalGradient(listOf(Color(0xFF0B0E14), Color(0xFF101724), Color(0xFF0B0E14)))
        } else {
            Brush.verticalGradient(listOf(Color(0xFFF4F5F7), Color(0xFFEAF2F0), Color(0xFFF4F5F7)))
        }
    }

    val compactHeight = LocalConfiguration.current.screenHeightDp < 680
    val contentColModifier = if (compactHeight) {
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 18.dp)
    } else {
        Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 18.dp)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(bgBrush)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Column(
            modifier = contentColModifier,
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = if (compactHeight) Arrangement.spacedBy(18.dp) else Arrangement.SpaceBetween
        ) {
            // ==================== TOP STATUS HEADER ====================
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (ringing.muted) p.surface2 else ringColor.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, if (ringing.muted) p.border else ringColor.copy(alpha = 0.35f))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = if (ringing.muted) AppIcons.VolumeOff else AppIcons.Bell,
                            contentDescription = null,
                            tint = if (ringing.muted) p.textMuted else ringColor,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = if (ringing.muted) "جرس الباب يرن (مكتوم)" else "جرس الباب يرن الآن",
                            color = if (ringing.muted) p.textMuted else ringColor,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = p.surface,
                        border = BorderStroke(1.dp, p.border)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = if (ringing.source == DoorbellTriggerSource.PULSAR_INSTANT) AppIcons.Zap else AppIcons.Wifi,
                                contentDescription = null,
                                tint = p.accentBlue,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = DoorbellCallEngine.sourceArabicLabel(ringing.source),
                                color = p.textMuted,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }

                    DoorbellCallTimerPill(ringing = ringing)
                }
            }

            // ==================== CENTER LIVE VISITOR CARD ====================
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(18.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(276.dp)
                        .drawBehind {
                            val cx = size.width / 2f
                            val cy = size.height / 2f
                            val innerR = 108.dp.toPx()
                            val maxSpread = 30.dp.toPx()
                            if (effectiveReducedMotion || ringing.muted) {
                                drawCircle(
                                    color = ringColor.copy(alpha = 0.22f),
                                    radius = innerR + 10.dp.toPx(),
                                    center = androidx.compose.ui.geometry.Offset(cx, cy),
                                    style = Stroke(width = 2.dp.toPx())
                                )
                                drawCircle(
                                    color = ringColor.copy(alpha = 0.11f),
                                    radius = innerR + 22.dp.toPx(),
                                    center = androidx.compose.ui.geometry.Offset(cx, cy),
                                    style = Stroke(width = 1.5.dp.toPx())
                                )
                            } else {
                                val phase = waveProgressState.value
                                for (idx in 0..2) {
                                    val pWave = (phase + idx / 3f) % 1f
                                    val r = innerR + (pWave * maxSpread)
                                    val alpha = ((1f - pWave) * 0.42f).coerceIn(0f, 0.42f)
                                    drawCircle(
                                        color = ringColor.copy(alpha = alpha),
                                        radius = r,
                                        center = androidx.compose.ui.geometry.Offset(cx, cy),
                                        style = Stroke(width = 2.5.dp.toPx())
                                    )
                                }
                            }
                        }
                ) {
                    Surface(
                        shape = CircleShape,
                        color = Color(0xFF0E131D),
                        border = BorderStroke(3.dp, ringColor.copy(alpha = 0.85f)),
                        shadowElevation = if (p.isDark) 0.dp else 6.dp,
                        modifier = Modifier.size(216.dp)
                    ) {
                        val effectsIn = AppMotion.defaultEffects<Float>()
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
                                        modifier = Modifier.fillMaxSize().background(Color(0xFF141B29))
                                    ) {
                                        Icon(
                                            imageVector = AppIcons.FaceScan,
                                            contentDescription = "معاينة الزائر",
                                            tint = Color(0xFF94A3B8),
                                            modifier = Modifier.size(64.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Visitor Name & Relationship Role Badge
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = DoorbellCallEngine.visitorDisplayName(ringing),
                        color = p.textMain,
                        fontSize = 26.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )

                    val roleColor = if (ringing.isKnown) p.accentEmerald else p.warnAmber
                    val roleLabel = buildString {
                        append(DoorbellCallEngine.visitorRoleBadge(ringing))
                        if (ringing.isKnown && ringing.matchConfidencePct != null && ringing.matchConfidencePct > 0) {
                            append(" • تطابق ${ringing.matchConfidencePct}%")
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = roleColor.copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, roleColor.copy(alpha = 0.35f))
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = if (ringing.isKnown) AppIcons.ShieldCheck else AppIcons.ShieldAlert,
                                contentDescription = null,
                                tint = roleColor,
                                modifier = Modifier.size(16.dp)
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

                    if (ringing.isSimulated) {
                        Text(
                            text = "معاينة محلية آمنة — الكاميرا الحقيقية متوقفة بأمان",
                            color = p.textMuted,
                            fontSize = 12.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }

            // ==================== BOTTOM CONTROLS (>= 56.dp TOUCH TARGETS) ====================
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    OutlinedButton(
                        onClick = { onToggleMute(ringing.callId) },
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, if (ringing.muted) p.accentBlue else p.borderStrong),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = if (ringing.muted) p.accentBlue.copy(alpha = 0.12f) else p.surface,
                            contentColor = if (ringing.muted) p.accentBlue else p.textMain
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .height(56.dp)
                    ) {
                        Icon(
                            imageVector = if (ringing.muted) AppIcons.VolumeOn else AppIcons.VolumeOff,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (ringing.muted) "إلغاء الكتم" else "كتم الرنين",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    OutlinedButton(
                        onClick = {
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
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, p.warnAmber.copy(alpha = 0.55f)),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = p.surface,
                            contentColor = p.warnAmber
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .height(56.dp)
                            .rtlButtonShimmer(doorOpenBusy, shape = RoundedCornerShape(16.dp))
                    ) {
                        Icon(
                            imageVector = AppIcons.LockOpen,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "فتح الباب",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Button(
                        onClick = {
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
                        },
                        shape = RoundedCornerShape(18.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = p.accentEmerald,
                            contentColor = Color.White
                        ),
                        modifier = Modifier
                            .weight(1.25f)
                            .height(60.dp)
                            .rtlButtonShimmer(answeringBusy, shape = RoundedCornerShape(18.dp))
                    ) {
                        Icon(
                            imageVector = AppIcons.Video,
                            contentDescription = null,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "الرد والتحدث",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Button(
                        onClick = { onDecline(ringing.callId) },
                        shape = RoundedCornerShape(18.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = p.dangerRed,
                            contentColor = Color.White
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .height(60.dp)
                    ) {
                        Icon(
                            imageVector = AppIcons.Close,
                            contentDescription = null,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "رفض",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 148.dp, start = 16.dp, end = 16.dp)
        )
    }
}
