package com.example.smartdoorcam

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Bundle
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

enum class WidgetHoldGate {
    LOCKED_KEYGUARD,
    REQUIRE_APP_LOCK,
    READY_FOR_HOLD
}

/**
 * Pure-Kotlin, zero-Android-framework policy & fill-geometry math for the Home Screen Widget
 * 2-second hold-to-open confirmation overlay (100% JVM-testable).
 *
 * - Always requires a full `2000 ms` continuous press on both Wi-Fi and 4G/5G to prevent accidental unlocks.
 * - Adapts fill sweep direction dynamically to the OS system language:
 *   - System RTL (Arabic, Hebrew, Persian, Urdu, ...): fills Right -> Left (`width*(1-p) .. width`).
 *   - System LTR (English, French, Spanish, ...): fills Left -> Right (`0 .. width*p`).
 * - Keeps all visible user-facing labels cleanly in Arabic.
 */
object WidgetHoldPolicy {
    const val HOLD_DURATION_MS: Long = 2_000L
    const val EARLY_RELEASE_RESET_MS: Int = 240
    const val SUCCESS_AUTO_DISMISS_MS: Long = 1_150L

    private val RTL_LANG_CODES = setOf(
        "ar", "fa", "he", "iw", "ur", "ps", "sd", "ug", "yi", "dv", "syr", "nqo"
    )

    fun isSystemLocaleRtl(locale: Locale?): Boolean {
        if (locale == null) return true
        val lang = locale.language.trim().lowercase(Locale.US)
        if (lang in RTL_LANG_CODES) return true
        val script = locale.script.trim().lowercase(Locale.US)
        if (script == "arab" || script == "hebr" || script == "syrc" || script == "thaa") return true
        val sample = locale.getDisplayName(locale)
        for (ch in sample) {
            if (Character.isLetter(ch)) {
                val dir = Character.getDirectionality(ch)
                return dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT ||
                    dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC
            }
        }
        return false
    }

    /**
     * Computes `(leftX, rightX)` horizontal fill bounds inside `[0f..widthPx]` for progress `[0f..1f]`.
     * - `fillRightToLeft = true`: sweeps Right -> Left (`width*(1-p)` to `width`).
     * - `fillRightToLeft = false`: sweeps Left -> Right (`0` to `width*p`).
     */
    fun computeFillRect(widthPx: Float, progress: Float, fillRightToLeft: Boolean): Pair<Float, Float> {
        val w = widthPx.coerceAtLeast(0f)
        val p = progress.coerceIn(0f, 1f)
        val span = w * p
        return if (fillRightToLeft) {
            (w - span) to w
        } else {
            0f to span
        }
    }

    /** Returns the x-coordinate of the advancing glowing leading edge line. */
    fun computeLeadingEdgeX(widthPx: Float, progress: Float, fillRightToLeft: Boolean): Float {
        val (left, right) = computeFillRect(widthPx, progress, fillRightToLeft)
        return if (fillRightToLeft) left else right
    }

    fun formatRemainingArabic(progress: Float): String {
        val remSec = ((1f - progress.coerceIn(0f, 1f)) * (HOLD_DURATION_MS / 1000f)).coerceAtLeast(0f)
        return String.format(Locale.US, "%.1fث", remSec)
    }

    /**
     * Security gate for Home Widget Hold-to-Open:
     * - Blocks silent unlock while phone screen is locked (`LOCKED_KEYGUARD`).
     * - Enforces App Lock door auth when enabled (`REQUIRE_APP_LOCK`).
     * - Permits `READY_FOR_HOLD` on BOTH Wi-Fi and 4G/5G because the 2-second continuous hold IS the confirmation.
     */
    fun evaluateGate(
        deviceLocked: Boolean,
        appLockRequiresDoorAuth: Boolean,
        appCurrentlyLocked: Boolean
    ): WidgetHoldGate = when {
        deviceLocked -> WidgetHoldGate.LOCKED_KEYGUARD
        appLockRequiresDoorAuth || appCurrentlyLocked -> WidgetHoldGate.REQUIRE_APP_LOCK
        else -> WidgetHoldGate.READY_FOR_HOLD
    }
}

/**
 * Non-exported translucent floating overlay launched directly from `DoorOpenWidget`.
 * Provides a smooth 60/120fps 2-second hold-to-fill confirmation button right over the Home Screen
 * with zero camera/WebView wakeup and zero accidental taps on Wi-Fi or 4G/5G.
 */
class DoorWidgetHoldActivity : ComponentActivity() {

    private var systemLocaleRtl: Boolean = true

    override fun attachBaseContext(newBase: Context) {
        // Capture TRUE OS system language direction BEFORE locking Arabic RTL layout for text rendering!
        val sysLocale = runCatching {
            val sysLocs = Resources.getSystem().configuration.locales
            if (!sysLocs.isEmpty) sysLocs[0] else Locale.getDefault()
        }.getOrElse { Locale.getDefault() }
        systemLocaleRtl = WidgetHoldPolicy.isSystemLocaleRtl(sysLocale)

        val cfg = Configuration(newBase.resources.configuration)
        cfg.setLayoutDirection(Locale.forLanguageTag("ar"))
        super.attachBaseContext(newBase.createConfigurationContext(cfg))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL
        if (!IntentSecurityPolicy.validateWidgetHoldPayload(intent?.action, intent?.flags ?: 0)) {
            finish()
            return
        }

        val fastCfg = AppPrefs.loadFastUiOnly(this)
        AppLockManager.init(applicationContext)
        NetworkStateMonitor.start(applicationContext)
        if (AppLockManager.settings.value.privacyScreenSecure) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        val insetsCtrl = WindowCompat.getInsetsController(window, window.decorView)
        insetsCtrl.isAppearanceLightStatusBars = !fastCfg.darkMode
        insetsCtrl.isAppearanceLightNavigationBars = !fastCfg.darkMode

        // If phone is locked, prompt native keyguard unlock first (never unlock door while screen is locked!)
        if (DoorSecurityGate.isDeviceLocked(this)) {
            val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            if (km != null) {
                km.requestDismissKeyguard(
                    this,
                    object : KeyguardManager.KeyguardDismissCallback() {
                        override fun onDismissCancelled() {
                            finishSafely()
                        }
                        override fun onDismissError() {
                            finishSafely()
                        }
                    }
                )
            } else {
                finishSafely()
                return
            }
        }

        val initialGate = evaluateCurrentGate()
        val isCellular = NetworkStateMonitor.isCellular(applicationContext)
        val hasNetwork = NetworkStateMonitor.currentKind(applicationContext) != NetworkKind.NONE

        setContent {
            SmartDoorCamTheme(
                darkMode = fastCfg.darkMode,
                disableAnimations = fastCfg.disableAnimations
            ) {
                ShimmerClockHost(forceReducedMotion = fastCfg.disableAnimations) {
                    DoorWidgetHoldOverlayScreen(
                        fillRightToLeft = systemLocaleRtl,
                        isCellular = isCellular,
                        hasNetwork = hasNetwork,
                        requireReAuthInitially = initialGate == WidgetHoldGate.REQUIRE_APP_LOCK,
                        onOpenDoor = { executeDoorOpenFromWidget() },
                        onDismiss = { finishSafely() }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!IntentSecurityPolicy.validateWidgetHoldPayload(intent.action, intent.flags)) {
            finishSafely()
        }
    }

    private fun evaluateCurrentGate(): WidgetHoldGate {
        val lockCfg = AppLockManager.settings.value
        return WidgetHoldPolicy.evaluateGate(
            deviceLocked = DoorSecurityGate.isDeviceLocked(this),
            appLockRequiresDoorAuth = lockCfg.enabled && lockCfg.requireAuthForDoorOpen,
            appCurrentlyLocked = lockCfg.enabled && AppLockManager.isLocked.value
        )
    }

    private suspend fun executeDoorOpenFromWidget(): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val appCtx = applicationContext
        if (DoorSecurityGate.isDeviceLocked(appCtx)) {
            return@withContext false to "افتح قفل الهاتف أولاً لفتح الباب"
        }
        if (!DoorSecurityGate.tryAcquireDoorCommand()) {
            return@withContext false to "جاري تنفيذ أمر فتح الباب بالفعل..."
        }
        try {
            val cfg = AppPrefs.load(appCtx)
            val (ok, msg) = DoorRepository.openDoorSync(appCtx, cfg)
            if (ok) {
                SmartNotificationCenter.dispatch(
                    ctx = appCtx,
                    payload = NotificationEventPayload(
                        kind = "door_open",
                        severity = "info",
                        title = "تم فتح الباب",
                        details = msg
                    ),
                    cfgOverride = cfg
                )
            }
            ok to msg
        } finally {
            DoorSecurityGate.releaseDoorCommand()
        }
    }

    private fun finishSafely() {
        runCatching { finish() }
        @Suppress("DEPRECATION")
        runCatching { overridePendingTransition(0, 0) }
    }
}

private enum class WidgetHoldUiPhase {
    IDLE,
    HOLDING,
    SENDING,
    SUCCESS,
    ERROR
}

@Composable
private fun DoorWidgetHoldOverlayScreen(
    fillRightToLeft: Boolean,
    isCellular: Boolean,
    hasNetwork: Boolean,
    requireReAuthInitially: Boolean,
    onOpenDoor: suspend () -> Pair<Boolean, String>,
    onDismiss: () -> Unit
) {
    val p = LocalAppPalette.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current

    var unlockedAuth by remember { mutableStateOf(!requireReAuthInitially) }
    var phase by remember { mutableStateOf(WidgetHoldUiPhase.IDLE) }
    var statusHint by remember { mutableStateOf("") }
    var remainingLabel by remember { mutableStateOf("2.0ث") }
    var fillPastCenter by remember { mutableStateOf(false) }
    val fillAnim = remember { Animatable(0f) }

    val latestPhase by rememberUpdatedState(phase)
    val latestAuth by rememberUpdatedState(unlockedAuth)

    BackHandler(enabled = phase != WidgetHoldUiPhase.SENDING) {
        onDismiss()
    }

    fun triggerDoorCommand() {
        if (phase == WidgetHoldUiPhase.SENDING || phase == WidgetHoldUiPhase.SUCCESS) return
        phase = WidgetHoldUiPhase.SENDING
        statusHint = ""
        runCatching { view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) }
        scope.launch {
            val (ok, msg) = onOpenDoor()
            if (ok) {
                phase = WidgetHoldUiPhase.SUCCESS
                statusHint = msg.ifBlank { "تم فتح الباب بنجاح" }
                runCatching { view.performHapticFeedback(HapticFeedbackConstants.CONFIRM) }
                delay(WidgetHoldPolicy.SUCCESS_AUTO_DISMISS_MS)
                onDismiss()
            } else {
                phase = WidgetHoldUiPhase.ERROR
                statusHint = msg.ifBlank { "تعذر فتح الباب — أعد المحاولة" }
                fillAnim.animateTo(0f, tween(WidgetHoldPolicy.EARLY_RELEASE_RESET_MS))
            }
        }
    }

    // Update countdown label at gentle 10Hz ONLY while actively holding (zero churn when idle!)
    LaunchedEffect(phase) {
        if (phase != WidgetHoldUiPhase.HOLDING) {
            remainingLabel = "2.0ث"
            fillPastCenter = phase == WidgetHoldUiPhase.SENDING || phase == WidgetHoldUiPhase.SUCCESS
            return@LaunchedEffect
        }
        var midpointBuzzSent = false
        while (phase == WidgetHoldUiPhase.HOLDING) {
            val prog = fillAnim.value
            remainingLabel = WidgetHoldPolicy.formatRemainingArabic(prog)
            val past = prog >= 0.42f
            if (past != fillPastCenter) fillPastCenter = past
            if (!midpointBuzzSent && prog >= 0.50f) {
                midpointBuzzSent = true
                runCatching { view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
            }
            delay(90L)
        }
    }

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .pointerInput(Unit) {
                    detectTapGestures(onTap = {
                        if (latestPhase != WidgetHoldUiPhase.SENDING) onDismiss()
                    })
                },
            contentAlignment = Alignment.Center
        ) {
            if (!unlockedAuth) {
                ReAuthGateDialog(
                    title = "تأكيد الهوية لفتح الباب",
                    subtitle = "تحقق بالبصمة أو رمز الحماية قبل استخدام اختصار فتح الباب",
                    onDismiss = onDismiss,
                    onVerified = { unlockedAuth = true }
                )
            } else {
                val netColor = when {
                    !hasNetwork -> p.dangerRed
                    isCellular -> p.warnAmber
                    else -> p.accentEmerald
                }
                val netLabel = when {
                    !hasNetwork -> "غير متصل"
                    isCellular -> "4G/5G"
                    else -> "Wi-Fi"
                }

                // Concentric 26/12/18 Floating Hold-to-Open Card right over Home Screen
                Surface(
                    shape = RoundedCornerShape(26.dp),
                    color = p.surface,
                    border = BorderStroke(1.dp, p.borderStrong),
                    shadowElevation = if (p.isDark) 0.dp else 12.dp,
                    modifier = Modifier
                        .padding(horizontal = 22.dp)
                        .widthIn(max = 390.dp)
                        .fillMaxWidth()
                        .pointerInput(Unit) { detectTapGestures {} }
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        // Header Row: Lock Icon + Title + Network Pill + Close Button
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Surface(
                                shape = CircleShape,
                                color = p.accentEmerald.copy(alpha = 0.15f),
                                border = BorderStroke(1.dp, p.accentEmerald.copy(alpha = 0.35f)),
                                modifier = Modifier.size(42.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = if (phase == WidgetHoldUiPhase.SUCCESS) AppIcons.Check else AppIcons.LockOpen,
                                        contentDescription = null,
                                        tint = p.accentEmerald,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = "فتح باب المنزل",
                                        fontSize = 15.5.sp,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = p.textMain,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Surface(
                                        shape = RoundedCornerShape(999.dp),
                                        color = netColor.copy(alpha = 0.14f)
                                    ) {
                                        Text(
                                            text = netLabel,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = netColor,
                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                                Text(
                                    text = when {
                                        !hasNetwork -> "لا يوجد اتصال بالإنترنت حالياً"
                                        isCellular -> "بيانات الجوال • استمر بالضغط ثانيتين للتأكيد"
                                        else -> "استمر بالضغط لمدة ثانيتين لمنع الفتح بالخطأ"
                                    },
                                    fontSize = 11.sp,
                                    color = p.textMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Surface(
                                onClick = { if (phase != WidgetHoldUiPhase.SENDING) onDismiss() },
                                shape = CircleShape,
                                color = p.surface2,
                                border = BorderStroke(1.dp, p.border),
                                modifier = Modifier.size(36.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = AppIcons.Close,
                                        contentDescription = "إغلاق",
                                        tint = p.textMuted,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }

                        // HERO 2-SECOND HOLD-TO-FILL BUTTON (0 Recompositions/Frame in drawBehind!)
                        val fillTrackColor = if (p.isDark) Color(0xFF1A232E) else Color(0xFFECFDF5)
                        val fillBorderColor = when (phase) {
                            WidgetHoldUiPhase.SUCCESS -> p.accentEmerald
                            WidgetHoldUiPhase.ERROR -> p.dangerRed.copy(alpha = 0.7f)
                            WidgetHoldUiPhase.HOLDING, WidgetHoldUiPhase.SENDING -> p.accentEmerald
                            WidgetHoldUiPhase.IDLE -> p.accentEmerald.copy(alpha = 0.45f)
                        }
                        val fillStartCol = if (fillRightToLeft) Color(0xFF10B981) else Color(0xFF059669)
                        val fillEndCol = if (fillRightToLeft) Color(0xFF059669) else Color(0xFF10B981)
                        val edgeGlowCol = Color(0xFFA7F3D0)
                        val slipSlackPx = with(density) { 28.dp.toPx() }
                        val buttonShape = RoundedCornerShape(18.dp)

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(66.dp)
                                .clip(buttonShape)
                                .background(fillTrackColor)
                                .drawBehind {
                                    val prog = when (phase) {
                                        WidgetHoldUiPhase.SENDING, WidgetHoldUiPhase.SUCCESS -> 1f
                                        else -> fillAnim.value.coerceIn(0f, 1f)
                                    }
                                    // Subtle bottom guide track (always visible so fill sweep reads immediately)
                                    val barH = 4.dp.toPx()
                                    drawRoundRect(
                                        color = Color(0xFF10B981).copy(alpha = 0.16f),
                                        topLeft = Offset(0f, size.height - barH),
                                        size = Size(size.width, barH),
                                        cornerRadius = CornerRadius(barH, barH)
                                    )
                                    if (prog > 0.002f) {
                                        val (leftX, rightX) = WidgetHoldPolicy.computeFillRect(
                                            widthPx = size.width,
                                            progress = prog,
                                            fillRightToLeft = fillRightToLeft
                                        )
                                        val fillW = (rightX - leftX).coerceAtLeast(0f)
                                        // Full button sweep fill (Right->Left in RTL system locale, Left->Right in LTR!)
                                        drawRect(
                                            brush = Brush.horizontalGradient(
                                                colors = listOf(fillStartCol, fillEndCol),
                                                startX = leftX,
                                                endX = rightX.coerceAtLeast(leftX + 1f)
                                            ),
                                            topLeft = Offset(leftX, 0f),
                                            size = Size(fillW, size.height)
                                        )
                                        // Bright bottom progress sweep line
                                        drawRect(
                                            color = edgeGlowCol,
                                            topLeft = Offset(leftX, size.height - barH),
                                            size = Size(fillW, barH)
                                        )
                                        // Crisp glowing vertical leading-edge line while sweeping
                                        if (prog < 0.995f) {
                                            val edgeX = WidgetHoldPolicy.computeLeadingEdgeX(
                                                widthPx = size.width,
                                                progress = prog,
                                                fillRightToLeft = fillRightToLeft
                                            )
                                            val lineW = 3.dp.toPx()
                                            drawRect(
                                                color = Color.White.copy(alpha = 0.85f),
                                                topLeft = Offset((edgeX - lineW / 2f).coerceIn(0f, size.width - lineW), 0f),
                                                size = Size(lineW, size.height)
                                            )
                                        }
                                    }
                                }
                                .rtlButtonShimmer(
                                    busy = phase == WidgetHoldUiPhase.SENDING,
                                    shape = buttonShape,
                                    highlightAlpha = 0.28f
                                )
                                .semantics {
                                    contentDescription = "اضغط مطوّلاً لمدة ثانيتين لفتح الباب"
                                    onLongClick(label = "فتح الباب") {
                                        if (latestAuth && hasNetwork &&
                                            latestPhase != WidgetHoldUiPhase.SENDING &&
                                            latestPhase != WidgetHoldUiPhase.SUCCESS
                                        ) {
                                            triggerDoorCommand()
                                            true
                                        } else {
                                            false
                                        }
                                    }
                                }
                                .pointerInput(hasNetwork, unlockedAuth) {
                                    if (!hasNetwork || !unlockedAuth) return@pointerInput
                                    awaitEachGesture {
                                        val down = awaitFirstDown(requireUnconsumed = false)
                                        if (latestPhase == WidgetHoldUiPhase.SENDING ||
                                            latestPhase == WidgetHoldUiPhase.SUCCESS
                                        ) {
                                            return@awaitEachGesture
                                        }
                                        phase = WidgetHoldUiPhase.HOLDING
                                        statusHint = ""
                                        runCatching { view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) }

                                        var completed = false
                                        val fillJob: Job = scope.launch {
                                            try {
                                                // VSYNC-driven wall-clock 2000ms hold so OS animation scale (0x/0.5x)
                                                // can NEVER shorten the safety hold into an accidental instant unlock!
                                                val startMonoMs = SystemClock.elapsedRealtime()
                                                fillAnim.snapTo(0f)
                                                while (true) {
                                                    withFrameNanos { }
                                                    val elapsed = SystemClock.elapsedRealtime() - startMonoMs
                                                    val frac = (elapsed.toFloat() / WidgetHoldPolicy.HOLD_DURATION_MS.toFloat())
                                                        .coerceIn(0f, 1f)
                                                    fillAnim.snapTo(frac)
                                                    if (elapsed >= WidgetHoldPolicy.HOLD_DURATION_MS) break
                                                }
                                                completed = true
                                                triggerDoorCommand()
                                            } catch (_: CancellationException) {
                                                // Released before 2.0s
                                            }
                                        }

                                        // Track finger until lifted, canceled, or dragged outside generous slack bounds
                                        while (true) {
                                            val event = awaitPointerEvent()
                                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                            val pos = change.position
                                            val outOfBounds = pos.x < -slipSlackPx ||
                                                pos.x > size.width + slipSlackPx ||
                                                pos.y < -slipSlackPx ||
                                                pos.y > size.height + slipSlackPx
                                            if (change.changedToUpIgnoreConsumed() || !change.pressed || outOfBounds) {
                                                break
                                            }
                                        }

                                        if (!completed && latestPhase == WidgetHoldUiPhase.HOLDING) {
                                            fillJob.cancel()
                                            phase = WidgetHoldUiPhase.IDLE
                                            statusHint = "أكمل الضغط لمدة ثانيتين لفتح الباب"
                                            scope.launch {
                                                fillAnim.animateTo(
                                                    0f,
                                                    tween(WidgetHoldPolicy.EARLY_RELEASE_RESET_MS)
                                                )
                                            }
                                        }
                                    }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            // Border overlay drawn cleanly above fill
                            Surface(
                                shape = buttonShape,
                                color = Color.Transparent,
                                border = BorderStroke(1.5.dp, fillBorderColor),
                                modifier = Modifier.fillMaxSize()
                            ) {}

                            val activeFillText = phase == WidgetHoldUiPhase.HOLDING ||
                                phase == WidgetHoldUiPhase.SENDING ||
                                phase == WidgetHoldUiPhase.SUCCESS
                            val primaryTextColor = when {
                                phase == WidgetHoldUiPhase.SENDING || phase == WidgetHoldUiPhase.SUCCESS || fillPastCenter -> Color.White
                                phase == WidgetHoldUiPhase.HOLDING -> if (p.isDark) Color.White else Color(0xFF064E3B)
                                else -> if (p.isDark) Color(0xFF6EE7B7) else Color(0xFF047857)
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                Icon(
                                    imageVector = when (phase) {
                                        WidgetHoldUiPhase.SUCCESS -> AppIcons.Check
                                        WidgetHoldUiPhase.ERROR -> AppIcons.ShieldAlert
                                        else -> AppIcons.LockOpen
                                    },
                                    contentDescription = null,
                                    tint = primaryTextColor,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(Modifier.width(9.dp))
                                Text(
                                    text = when (phase) {
                                        WidgetHoldUiPhase.IDLE -> "اضغط مطوّلاً لفتح الباب"
                                        WidgetHoldUiPhase.HOLDING -> "استمر بالضغط للتأكيد..."
                                        WidgetHoldUiPhase.SENDING -> "جاري فتح الباب..."
                                        WidgetHoldUiPhase.SUCCESS -> "تم فتح الباب بنجاح"
                                        WidgetHoldUiPhase.ERROR -> "اضغط مطوّلاً لإعادة المحاولة"
                                    },
                                    fontSize = 14.5.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = primaryTextColor,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (phase == WidgetHoldUiPhase.HOLDING || phase == WidgetHoldUiPhase.IDLE) {
                                    Spacer(Modifier.width(8.dp))
                                    Surface(
                                        shape = RoundedCornerShape(999.dp),
                                        color = if (activeFillText) {
                                            Color.Black.copy(alpha = 0.22f)
                                        } else {
                                            p.accentEmerald.copy(alpha = 0.16f)
                                        }
                                    ) {
                                        Text(
                                            text = if (phase == WidgetHoldUiPhase.HOLDING) remainingLabel else "2ث",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = if (activeFillText) Color.White else p.accentEmerald,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.5.dp)
                                        )
                                    }
                                }
                            }
                        }

                        if (statusHint.isNotBlank()) {
                            Text(
                                text = statusHint,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = when (phase) {
                                    WidgetHoldUiPhase.SUCCESS -> p.accentEmerald
                                    WidgetHoldUiPhase.ERROR -> p.dangerRed
                                    else -> p.warnAmber
                                },
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.align(Alignment.CenterHorizontally)
                            )
                        }
                    }
                }
            }
        }
    }
}
