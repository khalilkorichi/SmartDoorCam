package com.example.smartdoorcam

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Isolated leaf Settings card for Encrypted Family Push Wake & Multi-Device Role Policy:
 * - Collects [FcmFamilyKeyManager.status] locally (ZERO parent SettingsPage recompositions).
 * - Uses concentric 20/8/12 geometry for the 3-role selector and AppMotion (spatial/effects/InstantMotionScheme).
 * - Gates family key sharing behind [ReAuthGateDialog] whenever App Lock is active.
 * - Uses [SmartActionDialog], [SkeletonTransition], and `.rtlButtonShimmer(busy)` everywhere.
 */
@Composable
internal fun SettingsFcmFamilyCard(
    cfg: ServerConfig,
    deviceRole: DeviceRole,
    fcmEnabled: Boolean,
    fcmRelayUrl: String,
    onSelectDeviceRole: (DeviceRole) -> Unit,
    onToggleFcmEnabled: (Boolean) -> Unit,
    onSaveRelayUrl: (String) -> Unit,
    onToast: (String) -> Unit
) {
    val p = LocalAppPalette.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    val fcmStatus by FcmFamilyKeyManager.status.collectAsState()

    var genBusy by remember { mutableStateOf(false) }
    var syncBusy by remember { mutableStateOf(false) }
    var selfTestBusy by remember { mutableStateOf(false) }
    var remoteTestBusy by remember { mutableStateOf(false) }
    var relaySaveBusy by remember { mutableStateOf(false) }
    var relaySectionExpanded by remember { mutableStateOf(false) }

    // Isolated dialog state holders read ONLY inside DialogOverlayScope (0 card recompositions on dialog open/close!)
    val showRegenerateConfirmState = remember { mutableStateOf(false) }
    val showShareDialogState = remember { mutableStateOf(false) }
    val showImportDialogState = remember { mutableStateOf(false) }
    val pendingShareReAuthState = remember { mutableStateOf(false) }

    LaunchedEffect(ctx) {
        FcmFamilyKeyManager.refreshStatus(ctx)
    }

    val targetBadgeColor = when {
        !fcmEnabled -> p.textSubtle
        fcmStatus.fcmConfiguredInBuild && fcmStatus.firebaseReady && fcmStatus.hasFamilyKey -> p.accentEmerald
        else -> p.warnAmber
    }
    val badgeColor by animateColorAsState(
        targetValue = targetBadgeColor,
        animationSpec = AppMotion.fastEffects(),
        label = "fcmBadgeColor"
    )
    val badgeLabel = when {
        !fcmEnabled -> "معطّل"
        !fcmStatus.fcmConfiguredInBuild || !fcmStatus.firebaseReady -> "بانتظار ملف التهيئة"
        !fcmStatus.hasFamilyKey -> "ينقص المفتاح"
        else -> "مفعّل ومشفّر"
    }

    SettingsSectionCard(
        icon = AppIcons.Lock,
        title = "الإشعارات العائلية المشفّرة ودور الجهاز",
        subtitle = "إيقاظ فوري لـ 4 هواتف معاً بدون تعارض مع الكاميرا",
        badge = {
            if (!fcmStatus.hydrated && fcmEnabled) {
                SkeletonPill(width = 76.dp, height = 22.dp)
            } else {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = badgeColor.copy(alpha = 0.14f)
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
                                .background(badgeColor)
                        )
                        Text(
                            text = badgeLabel,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = badgeColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    ) {
        // 1. Multi-Device Role Selector (Concentric 20/8/12 geometry)
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text(
                text = "دور هذا الهاتف في العائلة",
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = p.textMain
            )
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = p.surface2,
                border = BorderStroke(1.dp, p.border),
                shadowElevation = 0.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        DeviceRoleOption(
                            role = DeviceRole.PRIMARY,
                            label = "هاتف رئيسي",
                            icon = AppIcons.ShieldCheck,
                            selected = deviceRole == DeviceRole.PRIMARY,
                            onClick = { onSelectDeviceRole(DeviceRole.PRIMARY) },
                            modifier = Modifier.weight(1f)
                        )
                        DeviceRoleOption(
                            role = DeviceRole.FAMILY_MEMBER,
                            label = "فرد عائلة",
                            icon = AppIcons.Bell,
                            selected = deviceRole == DeviceRole.FAMILY_MEMBER,
                            onClick = { onSelectDeviceRole(DeviceRole.FAMILY_MEMBER) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        DeviceRoleOption(
                            role = DeviceRole.HOME_SERVER_CLIENT,
                            label = "خادم المنزل",
                            icon = AppIcons.Monitor,
                            selected = deviceRole == DeviceRole.HOME_SERVER_CLIENT,
                            onClick = { onSelectDeviceRole(DeviceRole.HOME_SERVER_CLIENT) },
                            modifier = Modifier.weight(1f)
                        )
                        DeviceRoleOption(
                            role = DeviceRole.CAMERA_NODE,
                            label = "جهاز كاميرا",
                            icon = AppIcons.Video,
                            selected = deviceRole == DeviceRole.CAMERA_NODE,
                            onClick = { onSelectDeviceRole(DeviceRole.CAMERA_NODE) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
            val roleFadeSpec = AppMotion.fastEffects<Float>()
            AnimatedContent(
                targetState = deviceRole,
                transitionSpec = {
                    (fadeIn(roleFadeSpec) togetherWith fadeOut(roleFadeSpec)).using(null)
                },
                label = "deviceRoleDescription"
            ) { activeRole ->
                Text(
                    text = when (activeRole) {
                        DeviceRole.PRIMARY -> "يتولى الاتصال المباشر بالكاميرا والفحص الذكي الخلفي."
                        DeviceRole.FAMILY_MEMBER -> "يستقبل الرنين والإشعارات المشفّرة فوراً دون سحب جلسة الكاميرا."
                        DeviceRole.HOME_SERVER_CLIENT -> "يتصل عبر خادم المنزل لمزامنة فورية وبدون تعارض مع الكاميرا."
                        DeviceRole.CAMERA_NODE -> "يحوّل هذا الهاتف إلى كاميرا مراقبة دائمة بالصوت والحركة مع بث مشفّر عند الطلب."
                    },
                    fontSize = 11.5.sp,
                    color = p.textMuted,
                    lineHeight = 16.5.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        // 2. Zero-Knowledge Privacy Assurance Strip
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = p.accentEmerald.copy(alpha = 0.09f),
            border = BorderStroke(1.dp, p.accentEmerald.copy(alpha = 0.30f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 11.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                Surface(
                    shape = CircleShape,
                    color = p.accentEmerald.copy(alpha = 0.16f),
                    modifier = Modifier.size(30.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = AppIcons.ShieldCheck,
                            contentDescription = null,
                            tint = p.accentEmerald,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = "تشفير طرفي • صفر صور أو أسماء عبر السحابة",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = p.accentEmerald,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "تُرسل إشارة إيقاظ مشفّرة فقط، بينما تبقى الصور والوجوه على أجهزتك.",
                        fontSize = 10.5.sp,
                        color = p.textMuted,
                        lineHeight = 15.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        HorizontalDivider(color = p.border.copy(alpha = 0.5f))

        // 3. Enable Toggle
        SettingSwitchRow(
            title = "استقبال الإشعارات العائلية الفورية",
            subtitle = "يوقظ الهاتف فوراً حتى مع إطفاء الشاشة",
            checked = fcmEnabled,
            onCheckedChange = onToggleFcmEnabled
        )

        // 4. Keystore Fingerprint & Registration Status Box (Zero Layout Shift via SkeletonTransition)
        SkeletonTransition(
            isLoading = !fcmStatus.hydrated,
            skeleton = { SettingsFcmStatusSkeleton() }
        ) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = p.surface2,
                border = BorderStroke(1.dp, p.border),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "المفتاح العائلي المشترك",
                            fontSize = 11.5.sp,
                            color = p.textMuted,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = if (fcmStatus.hasFamilyKey) {
                                "جاهز • ${fcmStatus.keyFingerprint}"
                            } else {
                                "غير مُنشأ بعد"
                            },
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (fcmStatus.hasFamilyKey) p.accentEmerald else p.warnAmber,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "معرّف الإيقاظ على الهاتف",
                            fontSize = 11.5.sp,
                            color = p.textMuted,
                            fontWeight = FontWeight.Medium
                        )
                        if (fcmStatus.maskedToken.isNotBlank()) {
                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                Text(
                                    text = fcmStatus.maskedToken,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = p.textMain,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        } else {
                            Text(
                                text = if (!fcmStatus.fcmConfiguredInBuild || !fcmStatus.firebaseReady) {
                                    "بانتظار ملف التهيئة"
                                } else {
                                    "بانتظار التسجيل"
                                },
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = p.warnAmber,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    if (fcmStatus.lastSyncMessage.isNotBlank()) {
                        HorizontalDivider(color = p.border.copy(alpha = 0.45f))
                        Text(
                            text = fcmStatus.lastSyncMessage,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (fcmStatus.lastSyncOk == true) p.accentEmerald else p.warnAmber,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        // 5. Family Key & Registration Actions (Balanced 2x2 Grid, 48.dp touch targets, stable RTL Busy Shimmer)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = {
                    if (genBusy) return@OutlinedButton
                    if (fcmStatus.hasFamilyKey) {
                        showRegenerateConfirmState.value = true
                    } else {
                        genBusy = true
                        scope.launch {
                            try {
                                val next = FcmFamilyKeyManager.generateNewFamilyKey(ctx)
                                if (cfg.resolvedDeviceRole() == DeviceRole.PRIMARY &&
                                    cfg.fcmEnabled &&
                                    cfg.effectiveFcmRelayUrl().isNotBlank() &&
                                    !ServerConfig.isLoopbackUrl(cfg.effectiveFcmRelayUrl())
                                ) {
                                    val (_, syncMsg) = FcmFamilyKeyManager.syncRegistrationWithServer(
                                        context = ctx,
                                        cfg = cfg,
                                        syncFamilyKeyIfPrimary = true
                                    )
                                    onToast("تم إنشاء المفتاح (${next.keyFingerprint}) • $syncMsg")
                                } else {
                                    onToast("تم إنشاء المفتاح العائلي بنجاح (${next.keyFingerprint})")
                                }
                            } catch (_: Exception) {
                                onToast("تعذر إنشاء المفتاح العائلي")
                            } finally {
                                genBusy = false
                            }
                        }
                    }
                },
                enabled = !genBusy,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, p.borderStrong),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = p.surface2,
                    contentColor = p.textMain,
                    disabledContainerColor = p.surface2,
                    disabledContentColor = p.textMain
                ),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .rtlButtonShimmer(busy = genBusy, shape = RoundedCornerShape(12.dp))
            ) {
                Icon(AppIcons.Sparkles, contentDescription = null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(5.dp))
                Text(
                    text = if (genBusy) "جاري الإنشاء..." else "توليد مفتاح عائلي",
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            OutlinedButton(
                onClick = {
                    if (!fcmStatus.hasFamilyKey) {
                        onToast("أنشئ مفتاحاً عائلياً أولاً قبل المشاركة")
                        return@OutlinedButton
                    }
                    if (AppLockManager.settings.value.enabled) {
                        pendingShareReAuthState.value = true
                    } else {
                        showShareDialogState.value = true
                    }
                },
                enabled = fcmStatus.hasFamilyKey,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, if (fcmStatus.hasFamilyKey) p.accentEmerald.copy(alpha = 0.55f) else p.border),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = if (fcmStatus.hasFamilyKey) p.accentEmerald.copy(alpha = 0.08f) else p.surface2,
                    contentColor = if (fcmStatus.hasFamilyKey) p.accentEmerald else p.textSubtle
                ),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
            ) {
                Icon(AppIcons.Share, contentDescription = null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(5.dp))
                Text(
                    text = "مشاركة برمز حماية",
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = { showImportDialogState.value = true },
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, p.borderStrong),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = p.surface2,
                    contentColor = p.textMain
                ),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
            ) {
                Icon(AppIcons.Download, contentDescription = null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(5.dp))
                Text(
                    text = "استيراد مفتاح",
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            OutlinedButton(
                onClick = {
                    if (syncBusy) return@OutlinedButton
                    syncBusy = true
                    scope.launch {
                        try {
                            val (_, msg) = FcmFamilyKeyManager.syncRegistrationWithServer(
                                context = ctx,
                                cfg = cfg,
                                syncFamilyKeyIfPrimary = true
                            )
                            onToast(msg)
                        } finally {
                            syncBusy = false
                        }
                    }
                },
                enabled = !syncBusy,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, p.borderStrong),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = p.surface2,
                    contentColor = p.textMain,
                    disabledContainerColor = p.surface2,
                    disabledContentColor = p.textMain
                ),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .rtlButtonShimmer(busy = syncBusy, shape = RoundedCornerShape(12.dp))
            ) {
                Icon(AppIcons.Refresh, contentDescription = null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(5.dp))
                Text(
                    text = if (syncBusy) "جاري المزامنة..." else "مزامنة التسجيل",
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        // 6. Optional Relay Server URL Collapsible Strip (Zero clutter unless expanded)
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = p.surface2,
            border = BorderStroke(1.dp, p.border),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .clickable { relaySectionExpanded = !relaySectionExpanded }
                        .padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (fcmRelayUrl.isBlank()) {
                            "الوسيط السحابي المستقل للإشعارات"
                        } else if (fcmStatus.hasRelayToken) {
                            "الوسيط السحابي المستقل • الرابط والرمز مضبوطان"
                        } else {
                            "الوسيط السحابي المستقل • الرابط مضبوط"
                        },
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = p.textMain,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Icon(
                        imageVector = if (relaySectionExpanded) AppIcons.ChevronUp else AppIcons.ChevronDown,
                        contentDescription = if (relaySectionExpanded) "طي" else "توسيع",
                        tint = p.textMuted,
                        modifier = Modifier.size(17.dp)
                    )
                }

                AnimatedVisibility(
                    visible = relaySectionExpanded,
                    enter = fadeIn(AppMotion.fastEffects()) + expandVertically(AppMotion.fastSpatial()),
                    exit = fadeOut(AppMotion.fastEffects()) + shrinkVertically(AppMotion.fastSpatial())
                ) {
                    RelayUrlEditorInner(
                        currentRelayUrl = fcmRelayUrl,
                        hasSavedRelayToken = fcmStatus.hasRelayToken,
                        busy = relaySaveBusy,
                        onSave = { cleanedUrl, newTokenOpt, clearToken ->
                            if (relaySaveBusy) return@RelayUrlEditorInner
                            relaySaveBusy = true
                            scope.launch {
                                try {
                                    onSaveRelayUrl(cleanedUrl)
                                    if (clearToken || newTokenOpt.isNotEmpty()) {
                                        FcmFamilyKeyManager.saveRelayToken(ctx, if (clearToken) "" else newTokenOpt)
                                    }
                                    if (cleanedUrl.isEmpty() && clearToken) {
                                        onToast("تم مسح إعدادات الوسيط السحابي")
                                    } else if (cleanedUrl.isNotEmpty() && fcmEnabled) {
                                        val syncedCfg = cfg.copy(fcmRelayUrl = cleanedUrl)
                                        val (_, syncMsg) = FcmFamilyKeyManager.syncRegistrationWithServer(
                                            context = ctx,
                                            cfg = syncedCfg,
                                            syncFamilyKeyIfPrimary = true
                                        )
                                        onToast(syncMsg)
                                    } else {
                                        onToast("تم حفظ إعدادات الوسيط السحابي بأمان")
                                    }
                                } catch (_: Exception) {
                                    onToast("تعذر حفظ إعدادات الوسيط السحابي")
                                } finally {
                                    relaySaveBusy = false
                                }
                            }
                        },
                        onToast = onToast
                    )
                }
            }
        }

        HorizontalDivider(color = p.border.copy(alpha = 0.5f))

        // 7. Safe Camera-Free Local Encrypted Wake Self-Test Button (>= 48.dp touch target + RTL shimmer)
        Button(
            onClick = {
                if (selfTestBusy) return@Button
                selfTestBusy = true
                scope.launch {
                    try {
                        val res = FcmFamilyKeyManager.runLocalEncryptedSelfTest(ctx)
                        res.onSuccess {
                            onToast("نجح التشفير وفك التشفير المحلي — فتح معاينة الرنين")
                            val opened = DoorbellCallCoordinator.startSimulatedCall(ctx, cfg)
                            if (!opened) {
                                onToast("توجد مكالمة جرس نشطة حالياً")
                            } else {
                                delay(700L)
                            }
                        }.onFailure { err ->
                            val cleanErr = err.message?.takeIf { it.any { ch -> ch in '\u0600'..'\u06FF' } }
                                ?: "تعذر إكمال اختبار التشفير المحلي"
                            onToast(cleanErr)
                        }
                    } finally {
                        selfTestBusy = false
                    }
                }
            },
            enabled = !selfTestBusy,
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = p.activePill,
                contentColor = p.activePillText,
                disabledContainerColor = p.activePill,
                disabledContentColor = p.activePillText
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .rtlButtonShimmer(busy = selfTestBusy, shape = RoundedCornerShape(14.dp))
        ) {
            Icon(AppIcons.Bell, contentDescription = null, modifier = Modifier.size(17.dp))
            Spacer(Modifier.width(7.dp))
            Text(
                text = if (selfTestBusy) "جاري فحص التشفير المحلي..." else "تجربة إيقاظ مشفّر محلياً",
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Text(
            text = "يتحقق من تشفير الإيقاظ ويفتح معاينة الرنين محلياً دون تشغيل الكاميرا",
            fontSize = 10.5.sp,
            color = p.textSubtle,
            lineHeight = 15.sp
        )

        // 8. Real End-to-End Encrypted Wake Test Across All Registered Family Phones via Home Server / Relay
        OutlinedButton(
            onClick = {
                if (remoteTestBusy) return@OutlinedButton
                remoteTestBusy = true
                scope.launch {
                    try {
                        val (_, msg) = FcmFamilyKeyManager.sendRemoteServerTestWake(ctx, cfg)
                        onToast(msg)
                    } finally {
                        remoteTestBusy = false
                    }
                }
            },
            enabled = !remoteTestBusy,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, p.accentEmerald.copy(alpha = 0.55f)),
            colors = ButtonDefaults.outlinedButtonColors(
                containerColor = p.accentEmerald.copy(alpha = 0.08f),
                contentColor = p.accentEmerald,
                disabledContainerColor = p.accentEmerald.copy(alpha = 0.08f),
                disabledContentColor = p.accentEmerald
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .rtlButtonShimmer(busy = remoteTestBusy, shape = RoundedCornerShape(14.dp))
        ) {
            Icon(AppIcons.Zap, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(7.dp))
            Text(
                text = if (remoteTestBusy) "جاري إرسال الإيقاظ لجميع الهواتف..." else "اختبار إيقاظ حقيقي لجميع هواتف العائلة",
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }

    // ==================== ISOLATED DIALOGS (DialogOverlayScope — 0 Card Recompositions!) ====================

    DialogOverlayScope {
        if (showRegenerateConfirmState.value) {
            SmartActionDialog(
                title = "توليد مفتاح عائلي جديد؟",
                icon = AppIcons.ShieldAlert,
                iconTint = p.warnAmber,
                bodyText = "سيؤدي إنشاء مفتاح جديد إلى استبدال المفتاح الحالي؛ ستحتاج إلى مشاركته مجدداً مع بقية هواتف العائلة.",
                confirmLabel = "توليد مفتاح جديد",
                dismissLabel = "إلغاء",
                isDanger = false,
                confirmColor = p.warnAmber,
                confirmContentColor = Color.White,
                confirmBusy = genBusy,
                onDismiss = { showRegenerateConfirmState.value = false },
                onConfirm = {
                    if (genBusy) return@SmartActionDialog
                    genBusy = true
                    scope.launch {
                        try {
                            val next = FcmFamilyKeyManager.generateNewFamilyKey(ctx)
                            showRegenerateConfirmState.value = false
                            if (cfg.resolvedDeviceRole() == DeviceRole.PRIMARY &&
                                cfg.fcmEnabled &&
                                cfg.effectiveFcmRelayUrl().isNotBlank() &&
                                !ServerConfig.isLoopbackUrl(cfg.effectiveFcmRelayUrl())
                            ) {
                                val (_, syncMsg) = FcmFamilyKeyManager.syncRegistrationWithServer(
                                    context = ctx,
                                    cfg = cfg,
                                    syncFamilyKeyIfPrimary = true
                                )
                                onToast("تم تحديث المفتاح (${next.keyFingerprint}) • $syncMsg")
                            } else {
                                onToast("تم تحديث المفتاح العائلي (${next.keyFingerprint})")
                            }
                        } catch (_: Exception) {
                            onToast("تعذر إنشاء المفتاح العائلي")
                        } finally {
                            genBusy = false
                        }
                    }
                }
            )
        }

        if (pendingShareReAuthState.value) {
            ReAuthGateDialog(
                title = "تأكيد مشاركة المفتاح العائلي",
                subtitle = "تحقق من هويتك قبل تجهيز حزمة المفتاح العائلي المحمية برمز",
                onDismiss = { pendingShareReAuthState.value = false },
                onVerified = {
                    pendingShareReAuthState.value = false
                    showShareDialogState.value = true
                }
            )
        }

        if (showShareDialogState.value) {
            val exportRelay = cfg.effectiveFcmRelayUrl()
                .takeIf { it.isNotBlank() && !ServerConfig.isLoopbackUrl(it) }
                .orEmpty()
            FcmShareFamilyKeyDialog(
                relayUrl = exportRelay,
                includeRelayToken = cfg.usesDedicatedFcmRelay(),
                onDismiss = { showShareDialogState.value = false },
                onToast = onToast
            )
        }

        if (showImportDialogState.value) {
            FcmImportFamilyKeyDialog(
                onDismiss = { showImportDialogState.value = false },
                onImported = { importedRelay ->
                    val normalized = importedRelay.trim().trimEnd('/')
                    val effectiveRelay = if (normalized.isNotBlank() &&
                        !ServerConfig.isLoopbackUrl(normalized) &&
                        SecurityCrypto.isAllowedServerUrl(normalized)
                    ) {
                        if (normalized != fcmRelayUrl) onSaveRelayUrl(normalized)
                        normalized
                    } else {
                        fcmRelayUrl
                    }
                    if (fcmEnabled && effectiveRelay.isNotBlank() && !ServerConfig.isLoopbackUrl(effectiveRelay) && !syncBusy) {
                        syncBusy = true
                        scope.launch {
                            try {
                                val syncedCfg = cfg.copy(fcmRelayUrl = effectiveRelay)
                                val (_, syncMsg) = FcmFamilyKeyManager.syncRegistrationWithServer(
                                    context = ctx,
                                    cfg = syncedCfg,
                                    syncFamilyKeyIfPrimary = true
                                )
                                onToast("تم استيراد المفتاح • $syncMsg")
                            } finally {
                                syncBusy = false
                            }
                        }
                    } else {
                        onToast("تم استيراد المفتاح العائلي وحفظه بأمان")
                    }
                }
            )
        }
    }
}

@Composable
private fun DeviceRoleOption(
    role: DeviceRole,
    label: String,
    icon: ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val p = LocalAppPalette.current
    val bgColor by animateColorAsState(
        targetValue = if (selected) p.activePill else Color.Transparent,
        animationSpec = AppMotion.fastEffects(),
        label = "roleBg_${role.wireValue}"
    )
    val fgColor by animateColorAsState(
        targetValue = if (selected) p.activePillText else p.textMuted,
        animationSpec = AppMotion.fastEffects(),
        label = "roleFg_${role.wireValue}"
    )
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = bgColor,
        modifier = modifier.height(56.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 7.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = fgColor,
                modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = label,
                fontSize = 11.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                color = fgColor,
                textAlign = TextAlign.Center,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun RelayUrlEditorInner(
    currentRelayUrl: String,
    hasSavedRelayToken: Boolean,
    busy: Boolean,
    onSave: (cleanedUrl: String, newToken: String, clearToken: Boolean) -> Unit,
    onToast: (String) -> Unit
) {
    val p = LocalAppPalette.current
    var draftUrl by remember(currentRelayUrl) { mutableStateOf(currentRelayUrl) }
    var draftToken by remember { mutableStateOf("") }
    var showToken by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        HorizontalDivider(color = p.border.copy(alpha = 0.5f))
        OutlinedTextField(
            value = draftUrl,
            onValueChange = { draftUrl = it },
            label = { Text("رابط الوسيط السحابي الآمن", fontSize = 12.sp) },
            placeholder = { Text("https://smartdoorcam-fcm-relay.<account>.workers.dev", fontSize = 11.sp) },
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = draftToken,
            onValueChange = { draftToken = it },
            label = {
                Text(
                    if (hasSavedRelayToken) "رمز الوصول (محفوظ ومشفّر — اتركه فارغاً للإبقاء)" else "رمز وصول الوسيط السحابي",
                    fontSize = 11.5.sp
                )
            },
            visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                TextButton(onClick = { showToken = !showToken }) {
                    Text(if (showToken) "إخفاء" else "إظهار", fontSize = 11.sp)
                }
            },
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = {
                    val trimmedUrl = draftUrl.trim().trimEnd('/')
                    if (trimmedUrl.isNotEmpty() && ServerConfig.isLoopbackUrl(trimmedUrl)) {
                        onToast("لا يمكن استخدام العنوان المحلي على الهاتف — أدخل رابط الوسيط السحابي أو اتركه فارغاً")
                        return@Button
                    }
                    if (trimmedUrl.isNotEmpty() && !SecurityCrypto.isAllowedServerUrl(trimmedUrl)) {
                        onToast("أدخل رابطاً آمناً صالحاً يبدأ بـ https، أو اتركه فارغاً")
                        return@Button
                    }
                    val rawTok = draftToken.trim()
                        .replace(Regex("^(?i)(authorization\\s*:\\s*)?(bearer\\s+)?"), "")
                        .replace(Regex("^(?i)relay_api_token\\s*=\\s*"), "")
                        .trim().trim('"', '\'')
                        .replace(Regex("\\s+"), "")
                    if (rawTok.isNotEmpty() && rawTok.length < 16) {
                        onToast("رمز الوصول قصير جداً (يجب أن لا يقل عن 16 خانة)")
                        return@Button
                    }
                    draftToken = ""
                    onSave(trimmedUrl, rawTok, false)
                },
                enabled = !busy,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = p.activePill,
                    contentColor = p.activePillText,
                    disabledContainerColor = p.activePill,
                    disabledContentColor = p.activePillText
                ),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .rtlButtonShimmer(busy = busy, shape = RoundedCornerShape(12.dp))
            ) {
                Text(if (busy) "جاري الحفظ..." else "حفظ إعدادات الوسيط", fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
            if (draftUrl.isNotBlank() || currentRelayUrl.isNotBlank() || hasSavedRelayToken) {
                OutlinedButton(
                    onClick = {
                        draftUrl = ""
                        draftToken = ""
                        onSave("", "", true)
                    },
                    enabled = !busy,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, p.borderStrong),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = p.surface2,
                        contentColor = p.textMain,
                        disabledContainerColor = p.surface2,
                        disabledContentColor = p.textMain
                    ),
                    modifier = Modifier.height(48.dp)
                ) {
                    Text("مسح", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = p.textMain)
                }
            }
        }
    }
}

/** Self-contained SmartActionDialog for exporting a PIN-protected family E2EE key bundle. */
@Composable
private fun FcmShareFamilyKeyDialog(
    relayUrl: String,
    includeRelayToken: Boolean,
    onDismiss: () -> Unit,
    onToast: (String) -> Unit
) {
    val p = LocalAppPalette.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var pin by remember { mutableStateOf("") }
    var showPin by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    SmartActionDialog(
        title = "مشاركة المفتاح العائلي",
        icon = AppIcons.Share,
        iconTint = p.accentEmerald,
        bodyText = "اختر رمز حماية من ${SecurityCrypto.MIN_PIN_LENGTH} خانات على الأقل لنسخ حزمة المفتاح العائلي ونقلها بأمان لهواتف العائلة.",
        confirmLabel = if (busy) "جاري التجهيز..." else "نسخ الحزمة المشفّرة",
        dismissLabel = "إغلاق",
        confirmEnabled = pin.trim().length >= SecurityCrypto.MIN_PIN_LENGTH,
        confirmBusy = busy,
        onDismiss = onDismiss,
        onConfirm = {
            val cleanPin = pin.trim()
            if (cleanPin.length < SecurityCrypto.MIN_PIN_LENGTH) {
                errorMsg = "أدخل رمز حماية من ${SecurityCrypto.MIN_PIN_LENGTH} خانات على الأقل"
                return@SmartActionDialog
            }
            errorMsg = null
            busy = true
            scope.launch {
                try {
                    val res = FcmFamilyKeyManager.exportFamilyKeyWithPin(
                        context = ctx,
                        pin = cleanPin,
                        relayUrl = relayUrl,
                        includeRelayToken = includeRelayToken
                    )
                    res.onSuccess { encoded ->
                        val copied = copySensitiveToClipboard(ctx, "SmartDoorCam Family Key", encoded)
                        if (copied) {
                            pin = ""
                            onDismiss()
                            onToast("تم نسخ حزمة المفتاح المشفّرة — الصقها في الهاتف الآخر")
                        } else {
                            errorMsg = "تعذر النسخ إلى الحافظة — حاول مجدداً"
                        }
                    }.onFailure { err ->
                        errorMsg = err.message?.takeIf { it.any { ch -> ch in '\u0600'..'\u06FF' } }
                            ?: "تعذر تجهيز حزمة المفتاح"
                    }
                } finally {
                    busy = false
                }
            }
        }
    ) {
        OutlinedTextField(
            value = pin,
            onValueChange = { pin = it; errorMsg = null },
            label = { Text("رمز الحماية (${SecurityCrypto.MIN_PIN_LENGTH}+ خانات)", fontSize = 12.sp) },
            visualTransformation = if (showPin) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                TextButton(onClick = { showPin = !showPin }) {
                    Text(if (showPin) "إخفاء" else "إظهار", fontSize = 11.sp)
                }
            },
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        )
        if (!errorMsg.isNullOrBlank()) {
            Text(
                text = errorMsg!!,
                fontSize = 11.5.sp,
                color = p.dangerRed,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

/** Self-contained SmartActionDialog for importing a PIN-protected family E2EE key bundle. */
@Composable
private fun FcmImportFamilyKeyDialog(
    onDismiss: () -> Unit,
    onImported: (String) -> Unit
) {
    val p = LocalAppPalette.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var bundleText by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf("") }
    var showPin by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    SmartActionDialog(
        title = "استيراد المفتاح العائلي",
        icon = AppIcons.Download,
        iconTint = p.accentEmerald,
        bodyText = "الصق حزمة المفتاح المنسوخة من الهاتف الرئيسي وأدخل رمز الحماية المشترك.",
        confirmLabel = if (busy) "جاري الاستيراد..." else "استيراد وحفظ",
        dismissLabel = "إلغاء",
        confirmEnabled = bundleText.isNotBlank() && pin.trim().length >= SecurityCrypto.MIN_PIN_LENGTH,
        confirmBusy = busy,
        onDismiss = onDismiss,
        onConfirm = {
            val cleanBundle = bundleText.trim()
            val cleanPin = pin.trim()
            if (cleanBundle.isEmpty() || cleanPin.length < SecurityCrypto.MIN_PIN_LENGTH) {
                errorMsg = "أدخل حزمة المفتاح ورمز الحماية بالكامل"
                return@SmartActionDialog
            }
            errorMsg = null
            busy = true
            scope.launch {
                try {
                    val res = FcmFamilyKeyManager.importFamilyKeyWithPin(
                        context = ctx,
                        encodedBundle = cleanBundle,
                        pin = cleanPin
                    )
                    res.onSuccess { importedRelay ->
                        bundleText = ""
                        pin = ""
                        onDismiss()
                        onImported(importedRelay)
                    }.onFailure { err ->
                        errorMsg = err.message?.takeIf { it.any { ch -> ch in '\u0600'..'\u06FF' } }
                            ?: "تعذر فك الحزمة — تحقق من رمز الحماية"
                    }
                } finally {
                    busy = false
                }
            }
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedTextField(
                value = bundleText,
                onValueChange = { bundleText = it; errorMsg = null },
                label = { Text("حزمة المفتاح المشفّرة", fontSize = 12.sp) },
                trailingIcon = {
                    TextButton(onClick = {
                        val pasted = readTextFromClipboard(ctx)?.trim().orEmpty()
                        if (pasted.isNotEmpty()) {
                            bundleText = pasted
                            errorMsg = null
                        } else {
                            errorMsg = "الحافظة فارغة — انسخ الحزمة من الهاتف الرئيسي أولاً"
                        }
                    }) {
                        Text("لصق", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = pin,
                onValueChange = { pin = it; errorMsg = null },
                label = { Text("رمز الحماية", fontSize = 12.sp) },
                visualTransformation = if (showPin) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton(onClick = { showPin = !showPin }) {
                        Text(if (showPin) "إخفاء" else "إظهار", fontSize = 11.sp)
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            )
            if (!errorMsg.isNullOrBlank()) {
                Text(
                    text = errorMsg!!,
                    fontSize = 11.5.sp,
                    color = p.dangerRed,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}
