package com.example.smartdoorcam

import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Dedicated Settings card for the Instant Incoming Doorbell Call experience:
 * - Full-screen over lockscreen + floating `CallStyle` toggle
 * - Android 14/15+ live `NotificationManager.canUseFullScreenIntent()` status & 1-tap settings button (never cached!)
 * - Tuya Message Service (Pulsar WSS) instant 1–2s push toggle + live status strip + free setup guidance
 * - Ring auto-timeout selector (35 / 40 / 45s)
 * - Camera-free local simulator button ("تجربة شاشة رنين الجرس الآن") with `.rtlButtonShimmer(busy)`
 */
@Composable
internal fun SettingsDoorbellCallCard(
    cfg: ServerConfig,
    opMode: String,
    doorbellFullScreenEnabled: Boolean,
    pulsarInstantEnabled: Boolean,
    doorbellRingTimeoutSec: Int,
    onToggleFullScreen: (Boolean) -> Unit,
    onTogglePulsarInstant: (Boolean) -> Unit,
    onSelectRingTimeout: (Int) -> Unit,
    onToast: (String) -> Unit
) {
    val p = LocalAppPalette.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    val pulsarStatus by TuyaPulsarClient.status.collectAsState()
    var canUseFsi by remember { mutableStateOf(true) }
    var fsiBtnBusy by remember { mutableStateOf(false) }
    var simCallBusy by remember { mutableStateOf(false) }

    LaunchedEffect(ctx) {
        canUseFsi = withContext(Dispatchers.IO) { FullScreenCallPermissionHelper.canUseFullScreenIntentLive(ctx) }
    }

    // Always re-query live OS Full-Screen Intent grant on ON_RESUME off Main Thread (never rely on cached state!)
    DisposableEffect(lifecycleOwner, ctx) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                fsiBtnBusy = false
                scope.launch {
                    canUseFsi = withContext(Dispatchers.IO) { FullScreenCallPermissionHelper.canUseFullScreenIntentLive(ctx) }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val pulsarDotColor = when (pulsarStatus.state) {
        PulsarConnectionState.CONNECTED -> p.accentEmerald
        PulsarConnectionState.CONNECTING, PulsarConnectionState.RECONNECTING -> p.accentBlue
        PulsarConnectionState.SERVICE_UNAVAILABLE, PulsarConnectionState.OFFLINE -> p.warnAmber
        PulsarConnectionState.DISABLED -> p.textSubtle
    }
    val pulsarBadgeLabel = when (pulsarStatus.state) {
        PulsarConnectionState.CONNECTED -> "فوري 1–2ث"
        PulsarConnectionState.CONNECTING -> "جاري الاتصال"
        PulsarConnectionState.RECONNECTING -> "احتياطي نشط"
        PulsarConnectionState.SERVICE_UNAVAILABLE -> "فحص احتياطي"
        PulsarConnectionState.OFFLINE -> "غير متصل"
        PulsarConnectionState.DISABLED -> "متوقف"
    }

    SettingsSectionCard(
        icon = AppIcons.Bell,
        title = "مكالمة الجرس الفورية",
        subtitle = "شاشة مكالمة كاملة فوق القفل وإشعار عائم وصورة الزائر حياً",
        badge = {
            if (opMode != "pc_server") {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = pulsarDotColor.copy(alpha = 0.14f)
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
                                .background(pulsarDotColor)
                        )
                        Text(
                            text = pulsarBadgeLabel,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = pulsarDotColor
                        )
                    }
                }
            }
        }
    ) {
        SettingSwitchRow(
            title = "شاشة المكالمة الكاملة فوق القفل",
            subtitle = "تفتح تلقائياً عند قفل الهاتف وتظهر كإشعار مكالمة عائم أثناء استخدام التطبيقات",
            checked = doorbellFullScreenEnabled,
            onCheckedChange = onToggleFullScreen
        )

        // Android 14/15+ Live Full-Screen Intent permission status strip + 1-tap settings opener
        if (FullScreenCallPolicy.requiresSpecialRuntimeGrant(Build.VERSION.SDK_INT)) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (canUseFsi) p.surface2 else p.warnAmber.copy(alpha = 0.10f),
                border = BorderStroke(
                    1.dp,
                    if (canUseFsi) p.accentEmerald.copy(alpha = 0.40f) else p.warnAmber.copy(alpha = 0.35f)
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(if (canUseFsi) p.accentEmerald else p.warnAmber)
                        )
                        Text(
                            text = FullScreenCallPolicy.statusArabicLabel(Build.VERSION.SDK_INT, canUseFsi),
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (canUseFsi) p.textMain else p.warnAmber,
                            lineHeight = 16.sp,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    if (!canUseFsi) {
                        OutlinedButton(
                            onClick = {
                                if (!fsiBtnBusy) {
                                    fsiBtnBusy = true
                                    val opened = FullScreenCallPermissionHelper.openManageFullScreenIntentSettings(ctx)
                                    if (!opened) {
                                        fsiBtnBusy = false
                                        onToast("افتح إعدادات التطبيق ثم الإشعارات لتفعيل الشاشة الكاملة")
                                    } else {
                                        scope.launch {
                                            delay(1_500L)
                                            fsiBtnBusy = false
                                        }
                                    }
                                }
                            },
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, p.warnAmber.copy(alpha = 0.55f)),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = p.warnAmber),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .rtlButtonShimmer(fsiBtnBusy, shape = RoundedCornerShape(12.dp))
                        ) {
                            Icon(AppIcons.ShieldCheck, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "فتح إعدادات إذن الشاشة الكاملة",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        if (opMode != "pc_server") {
            HorizontalDivider(color = p.border.copy(alpha = 0.5f))
            SettingSwitchRow(
                title = "الاستقبال الفوري للجرس (1–2 ثانية)",
                subtitle = "يتصل بخدمة الرسائل الفورية السحابية ويعود تلقائياً للفحص الدوري الاحتياطي عند عدم تفعيلها",
                checked = pulsarInstantEnabled,
                onCheckedChange = onTogglePulsarInstant
            )

            Surface(
                shape = RoundedCornerShape(12.dp),
                color = p.surface2,
                border = BorderStroke(1.dp, pulsarDotColor.copy(alpha = 0.35f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp)
                    ) {
                        Icon(AppIcons.Zap, contentDescription = null, tint = pulsarDotColor, modifier = Modifier.size(15.dp))
                        Text(
                            text = if (!cfg.alertsEnabled && pulsarInstantEnabled) {
                                "فعّل الإشعارات الذكية بالأسفل لتشغيل الاستقبال الفوري"
                            } else {
                                pulsarStatus.lastMessageAr
                            },
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = p.textMain,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Text(
                        text = if (cfg.alertsEnabled && pulsarStatus.state == PulsarConnectionState.CONNECTED) {
                            "خدمة الرسائل الفورية مفعّلة وتستقبل رنين الجرس وتنبيهات الحركة مباشرة فور حدوثها."
                        } else {
                            "لتفعيل الاستجابة خلال 1–2 ثانية: فعّل خدمة Message Service المجانية داخل مشروعك في لوحة Tuya IoT Platform (وفي حال عدم تفعيلها يستمر الفحص الاحتياطي تلقائياً)."
                        },
                        fontSize = 10.5.sp,
                        color = p.textSubtle,
                        lineHeight = 16.sp
                    )
                }
            }
        }

        HorizontalDivider(color = p.border.copy(alpha = 0.5f))

        // Ring Auto-Timeout Selector (35 / 40 / 45 seconds)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "مدة رنين مكالمة الجرس قبل الإغلاق التلقائي",
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = p.textMain
            )
            Text(
                text = "تُنهي الرنين تلقائياً لحماية البطارية مع حفظ إشعار المكالمة الفائتة",
                fontSize = 11.sp,
                color = p.textMuted
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(35 to "35 ثانية", 40 to "40 ثانية", 45 to "45 ثانية").forEach { (sec, label) ->
                    val selected = DoorbellCallEngine.clampTimeoutSeconds(doorbellRingTimeoutSec) == sec
                    Surface(
                        onClick = { onSelectRingTimeout(sec) },
                        shape = RoundedCornerShape(12.dp),
                        color = if (selected) p.activePill else p.surface2,
                        border = BorderStroke(1.dp, if (selected) Color.Transparent else p.border),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = label,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (selected) p.activePillText else p.textMuted,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        HorizontalDivider(color = p.border.copy(alpha = 0.5f))

        // Camera-Free Local Incoming Call Simulator Button (>= 48.dp target + RTL busy shimmer)
        Button(
            onClick = {
                if (!simCallBusy) {
                    simCallBusy = true
                    val started = DoorbellCallCoordinator.startSimulatedCall(ctx, cfg)
                    if (!started) {
                        simCallBusy = false
                        onToast("توجد مكالمة جرس نشطة حالياً")
                    } else {
                        scope.launch {
                            delay(900L)
                            simCallBusy = false
                        }
                    }
                }
            },
            enabled = !simCallBusy,
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = p.accentEmerald,
                contentColor = Color.White,
                disabledContainerColor = p.accentEmerald,
                disabledContentColor = Color.White
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .rtlButtonShimmer(simCallBusy, shape = RoundedCornerShape(14.dp))
        ) {
            Icon(AppIcons.Bell, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                text = if (simCallBusy) "جاري فتح معاينة الرنين..." else "تجربة شاشة رنين الجرس الآن",
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Text(
            text = "محاكاة محلية 100% لاختبار شاشة الرنين والإشعار العائم بدون تشغيل الكاميرا الحقيقية",
            fontSize = 10.5.sp,
            color = p.textSubtle,
            lineHeight = 15.sp
        )
    }
}
