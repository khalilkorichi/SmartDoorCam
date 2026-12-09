package com.example.smartdoorcam

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale

@Immutable
data class BackgroundHealthStatus(
    val isBatteryUnrestricted: Boolean = false,
    val hasNotificationPermission: Boolean = true,
    val promptDismissedInSession: Boolean = false,
    val lastDismissedAtMs: Long = 0L,
    val oemHintArabic: String? = null
)

/**
 * Manages Android Unrestricted Battery optimization exemption (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`)
 * and Notification permission visibility so background monitoring (`AlertMonitorService`), recording,
 * and instant photo alerts survive Android Doze Mode & OEM task killers.
 */
object BatteryOptimizationHelper {
    private const val PREF = "smart_door_cam_battery_prefs"
    private const val KEY_LAST_DISMISSED_MS = "battery_prompt_dismissed_ms"
    private const val REPROMPT_COOLDOWN_MS = 12L * 60L * 60L * 1000L // 12 hours if explicitly skipped

    private val _status = MutableStateFlow(BackgroundHealthStatus(oemHintArabic = detectOemBatteryHint()))
    val status: StateFlow<BackgroundHealthStatus> = _status.asStateFlow()

    @Volatile
    private var dismissedThisSession = false

    fun isIgnoringBatteryOptimizations(ctx: Context): Boolean {
        val pm = ctx.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return runCatching { pm.isIgnoringBatteryOptimizations(ctx.packageName) }.getOrDefault(false)
    }

    fun refresh(ctx: Context): BackgroundHealthStatus {
        val appCtx = ctx.applicationContext
        val unrestricted = isIgnoringBatteryOptimizations(appCtx)
        val notifOk = SmartNotificationCenter.hasNotificationPermission(appCtx)
        val sp = appCtx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val lastDismiss = sp.getLong(KEY_LAST_DISMISSED_MS, 0L)
        val next = BackgroundHealthStatus(
            isBatteryUnrestricted = unrestricted,
            hasNotificationPermission = notifOk,
            promptDismissedInSession = dismissedThisSession,
            lastDismissedAtMs = lastDismiss,
            oemHintArabic = detectOemBatteryHint()
        )
        _status.value = next
        return next
    }

    fun markDismissedThisSession(ctx: Context, nowMs: Long = System.currentTimeMillis()) {
        dismissedThisSession = true
        ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_DISMISSED_MS, nowMs)
            .apply()
        _status.update {
            it.copy(
                promptDismissedInSession = true,
                lastDismissedAtMs = nowMs
            )
        }
    }

    /**
     * Pure JVM-testable policy deciding whether to automatically present the Unrestricted Battery prompt.
     * - Always triggers on fresh install (`lastDismissedAtMs == 0L`) when battery is restricted.
     * - Never overlaps `AppLockOverlay` and never repeats in the same session after explicit dismissal.
     */
    fun shouldPromptOnLaunch(
        status: BackgroundHealthStatus,
        appLocked: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (appLocked || status.isBatteryUnrestricted || status.promptDismissedInSession) return false
        if (status.lastDismissedAtMs <= 0L) return true
        return (nowMs - status.lastDismissedAtMs) >= REPROMPT_COOLDOWN_MS
    }

    /**
     * Launches the direct system "Ignore Battery Optimizations (Unrestricted)" dialog for this package,
     * with automatic OEM fallbacks for Samsung OneUI / Xiaomi MIUI / HyperOS / Huawei devices.
     */
    @SuppressLint("BatteryLife")
    fun requestUnrestrictedBattery(ctx: Context): Boolean {
        val pkgUri = Uri.parse("package:${ctx.packageName}")
        val candidates = listOf(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri),
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
        )
        for (intent in candidates) {
            if (ctx !is Activity) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val launched = runCatching {
                ctx.startActivity(intent)
                true
            }.getOrDefault(false)
            if (launched) return true
        }
        return false
    }

    /** Opens app battery/details settings directly for inspecting or manually switching to Unrestricted. */
    fun openBatterySettingsDirect(ctx: Context): Boolean {
        val pkgUri = Uri.parse("package:${ctx.packageName}")
        val candidates = listOf(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri),
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        )
        for (intent in candidates) {
            if (ctx !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { ctx.startActivity(intent); true }.getOrDefault(false)) return true
        }
        return false
    }

    /** Opens system notification settings for SmartDoorCam. */
    fun openNotificationSettings(ctx: Context): Boolean {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
            if (ctx !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { ctx.startActivity(intent); true }.getOrDefault(false)
    }

    fun detectOemBatteryHint(manufacturerRaw: String = Build.MANUFACTURER.orEmpty()): String? {
        val m = manufacturerRaw.lowercase(Locale.ROOT)
        return when {
            m.contains("samsung") -> "في أجهزة سامسونج: اختر «البطارية» ثم «غير مقيّد (Unrestricted)»."
            m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") ->
                "في أجهزة شاومي: اختر «توفير البطارية» ثم «بلا قيود» وفعّل التشغيل التلقائي."
            m.contains("huawei") || m.contains("honor") ->
                "في أجهزة هواوي/هونر: عطّل الإدارة التلقائية للبطارية وفعّل التشغيل في الخلفية."
            m.contains("oppo") || m.contains("realme") || m.contains("oneplus") || m.contains("vivo") ->
                "فعّل «السماح بالنشاط في الخلفية» و«التشغيل التلقائي» لضمان وصول التنبيهات فوراً."
            else -> null
        }
    }
}

/**
 * First-run & restricted-battery onboarding dialog built on SmartActionDialog:
 * - Frame-0 RTL, exact WindowsLightPalette / ObsidianDarkPalette, 12.dp spaced buttons, zero emojis.
 * - Explains clearly why Unrestricted battery mode & Notifications are required for live alerts.
 */
@Composable
fun BatteryUnrestrictedPromptDialog(
    status: BackgroundHealthStatus,
    onRequestNotifications: () -> Unit,
    onDismiss: () -> Unit
) {
    val p = LocalAppPalette.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var launchingSettings by remember { mutableStateOf(false) }

    SmartActionDialog(
        title = "تشغيل المراقبة دون قيود البطارية",
        icon = AppIcons.Zap,
        iconTint = p.accentEmerald,
        confirmColor = p.accentEmerald,
        confirmContentColor = Color.White,
        confirmBusy = launchingSettings,
        confirmLabel = if (launchingSettings) "جاري الفتح..." else "تفعيل غير مقيّد",
        dismissLabel = "لاحقاً",
        bodyText = "لضمان بقاء المراقبة حية في الخلفية، وتسجيل الحركة والأشخاص، ووصول الإشعارات الفورية بالصور دون تأخير من نظام أندرويد، يُرجى منح التطبيق وضع البطارية «غير مقيّد (Unrestricted)».",
        onDismiss = {
            if (!launchingSettings) {
                BatteryOptimizationHelper.markDismissedThisSession(ctx)
                onDismiss()
            }
        },
        onConfirm = {
            if (launchingSettings) return@SmartActionDialog
            launchingSettings = true
            scope.launch {
                try {
                    BatteryOptimizationHelper.requestUnrestrictedBattery(ctx)
                    delay(420L)
                } finally {
                    launchingSettings = false
                }
            }
        }
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // Compact status summary strip (Battery + Notifications)
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = p.surface2,
                border = BorderStroke(1.dp, p.border),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(if (status.isBatteryUnrestricted) p.accentEmerald else p.warnAmber)
                            )
                            Text("حالة البطارية", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = p.textMain)
                        }
                        Text(
                            text = if (status.isBatteryUnrestricted) "غير مقيّد" else "مقيّد (يحتاج تفعيل)",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (status.isBatteryUnrestricted) p.accentEmerald else p.warnAmber
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(if (status.hasNotificationPermission) p.accentEmerald else p.warnAmber)
                            )
                            Text("صلاحية الإشعارات", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = p.textMain)
                        }
                        if (status.hasNotificationPermission) {
                            Text("مفعّلة", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = p.accentEmerald)
                        } else {
                            Surface(
                                onClick = onRequestNotifications,
                                shape = RoundedCornerShape(999.dp),
                                color = p.warnAmber.copy(alpha = 0.16f),
                                border = BorderStroke(1.dp, p.warnAmber.copy(alpha = 0.45f))
                            ) {
                                Text(
                                    text = "تفعيل الإشعارات",
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = p.warnAmber,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                        }
                    }
                }
            }

            if (!status.oemHintArabic.isNullOrBlank()) {
                Text(
                    text = status.oemHintArabic,
                    fontSize = 11.sp,
                    color = p.textMuted,
                    lineHeight = 16.sp
                )
            }
        }
    }
}

/**
 * Permanent interactive Battery & Background Survival status card rendered inside Settings -> الطاقة.
 * Live-updates automatically via ON_RESUME when user returns from Android system battery/notification settings.
 */
@Composable
fun BatteryBackgroundStatusCard(
    onToast: (String) -> Unit
) {
    val p = LocalAppPalette.current
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val status by BatteryOptimizationHelper.status.collectAsState()
    var openingBattery by remember { mutableStateOf(false) }
    var openingNotif by remember { mutableStateOf(false) }

    DisposableEffect(lifecycleOwner, ctx) {
        scope.launch(Dispatchers.IO) { BatteryOptimizationHelper.refresh(ctx) }
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                scope.launch(Dispatchers.IO) { BatteryOptimizationHelper.refresh(ctx) }
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    val unrestricted = status.isBatteryUnrestricted
    val notifOk = status.hasNotificationPermission
    val badgeAccent = if (unrestricted) p.accentEmerald else p.warnAmber

    SettingsSectionCard(
        icon = if (unrestricted && notifOk) AppIcons.ShieldCheck else AppIcons.ShieldAlert,
        title = "البقاء الحي في الخلفية والبطارية",
        subtitle = "ضمان استمرار المراقبة والإشعارات الفورية دون إيقاف النظام",
        badge = {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = badgeAccent.copy(alpha = 0.14f)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(badgeAccent)
                    )
                    Text(
                        text = if (unrestricted) "غير مقيّد" else "مقيّد",
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = badgeAccent
                    )
                }
            }
        }
    ) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = badgeAccent.copy(alpha = if (p.isDark) 0.14f else 0.09f),
            border = BorderStroke(1.dp, badgeAccent.copy(alpha = 0.35f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = if (unrestricted) {
                    "غير مقيّد — يعمل التطبيق في الخلفية بأمان وتصل تنبيهات الحركة والأشخاص فوراً."
                } else {
                    "مقيّد — قد يوقف أندرويد خدمة المراقبة أو يؤخّر الإشعارات الفورية أثناء سكون الهاتف."
                },
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (unrestricted) p.accentEmerald else p.warnAmber,
                lineHeight = 17.sp,
                modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp)
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("وضع بطارية التطبيق", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = p.textMain)
            Text(
                text = if (unrestricted) "غير مقيّد (Unrestricted)" else "محسّن / مقيّد",
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Bold,
                color = if (unrestricted) p.accentEmerald else p.warnAmber
            )
        }

        HorizontalDivider(color = p.border.copy(alpha = 0.45f))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("صلاحية الإشعارات الفورية", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = p.textMain)
            Text(
                text = if (notifOk) "مفعّلة" else "غير مفعّلة",
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Bold,
                color = if (notifOk) p.accentEmerald else p.dangerRed
            )
        }

        if (!unrestricted && !status.oemHintArabic.isNullOrBlank()) {
            Text(
                text = status.oemHintArabic!!,
                fontSize = 11.sp,
                color = p.textMuted,
                lineHeight = 16.sp
            )
        }

        if (!unrestricted) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = {
                        if (openingBattery) return@Button
                        openingBattery = true
                        scope.launch {
                            try {
                                val ok = BatteryOptimizationHelper.requestUnrestrictedBattery(ctx)
                                if (!ok) onToast("تعذر فتح إعدادات البطارية تلقائياً")
                                delay(380L)
                            } finally {
                                openingBattery = false
                            }
                        }
                    },
                    enabled = !openingBattery,
                    colors = ButtonDefaults.buttonColors(containerColor = p.accentEmerald, contentColor = Color.White),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                    modifier = Modifier
                        .weight(1.25f)
                        .height(42.dp)
                        .rtlButtonShimmer(busy = openingBattery, shape = RoundedCornerShape(12.dp))
                ) {
                    Icon(AppIcons.Zap, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = if (openingBattery) "جاري الفتح..." else "تفعيل غير مقيّد",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                OutlinedButton(
                    onClick = {
                        if (openingBattery) return@OutlinedButton
                        openingBattery = true
                        scope.launch {
                            try {
                                val ok = BatteryOptimizationHelper.openBatterySettingsDirect(ctx)
                                if (!ok) onToast("تعذر فتح تفاصيل التطبيق")
                                delay(320L)
                            } finally {
                                openingBattery = false
                            }
                        }
                    },
                    enabled = !openingBattery,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, p.borderStrong),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(42.dp)
                        .rtlButtonShimmer(busy = openingBattery, shape = RoundedCornerShape(12.dp))
                ) {
                    Text(
                        text = "إعدادات البطارية",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = p.textMain,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        } else {
            OutlinedButton(
                onClick = {
                    if (openingBattery) return@OutlinedButton
                    openingBattery = true
                    scope.launch {
                        try {
                            BatteryOptimizationHelper.openBatterySettingsDirect(ctx)
                            delay(300L)
                        } finally {
                            openingBattery = false
                        }
                    }
                },
                enabled = !openingBattery,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, p.border),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(40.dp)
                    .rtlButtonShimmer(busy = openingBattery, shape = RoundedCornerShape(12.dp))
            ) {
                Icon(AppIcons.Settings, contentDescription = null, tint = p.textMain, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(6.dp))
                Text("مراجعة إعدادات بطارية التطبيق", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = p.textMain)
            }
        }

        if (!notifOk) {
            Button(
                onClick = {
                    if (openingNotif) return@Button
                    openingNotif = true
                    scope.launch {
                        try {
                            val ok = BatteryOptimizationHelper.openNotificationSettings(ctx)
                            if (!ok) onToast("تعذر فتح إعدادات الإشعارات")
                            delay(340L)
                        } finally {
                            openingNotif = false
                        }
                    }
                },
                enabled = !openingNotif,
                colors = ButtonDefaults.buttonColors(containerColor = p.warnAmber, contentColor = Color.White),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(42.dp)
                    .rtlButtonShimmer(busy = openingNotif, shape = RoundedCornerShape(12.dp))
            ) {
                Icon(AppIcons.Bell, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (openingNotif) "جاري الفتح..." else "تفعيل صلاحية الإشعارات الفورية", fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}
