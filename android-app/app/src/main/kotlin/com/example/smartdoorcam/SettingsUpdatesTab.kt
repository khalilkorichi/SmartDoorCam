package com.example.smartdoorcam

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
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
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Professional GitHub Releases Updates tab (`SettingsTab.UPDATES`):
 * - 100% RTL, exact `WindowsLightPalette` / `ObsidianDarkPalette`, `MaterialExpressiveTheme`
 *   (`*Spatial` for layout expansion, `*Effects` for determinate progress & fades), zero emojis.
 * - Automatic `InstantMotionScheme` compatibility with zero scattered animation branches.
 * - Full download lifecycle control: Check, Download, Pause, Resume, Cancel (`SmartActionDialog`),
 *   SHA-256 verification status, and live stateless `canRequestPackageInstalls()` check on `ON_RESUME`.
 */
@Composable
internal fun SettingsUpdatesTabContent(
    autoCheckUpdates: Boolean,
    onToggleAutoCheck: (Boolean) -> Unit,
    onToast: (String) -> Unit
) {
    val p = LocalAppPalette.current
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val state by AppUpdateDownloader.state.collectAsState()
    val latestOnToast by rememberUpdatedState(onToast)

    var confirmCancelDialog by remember { mutableStateOf(false) }
    var installPermissionDialog by remember { mutableStateOf(false) }
    var pendingInstallAfterPermission by rememberSaveable { mutableStateOf(false) }

    // Hydrate saved last-check metadata off Main Thread (0 SharedPreferences/File disk I/O on tab switch!)
    LaunchedEffect(ctx) {
        withContext(Dispatchers.IO) { AppUpdateDownloader.hydrateSavedMeta(ctx) }
    }
    // Re-check install permission live on ON_RESUME (never cached!)
    DisposableEffect(lifecycleOwner, ctx) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && pendingInstallAfterPermission) {
                pendingInstallAfterPermission = false
                if (AppUpdateDownloader.canInstallPackagesLive(ctx)) {
                    val (_, msg) = AppUpdateDownloader.launchApkInstaller(ctx)
                    latestOnToast(msg)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    val isChecking = state.phase == UpdatePhase.CHECKING
    val isDownloading = state.phase == UpdatePhase.DOWNLOADING
    val isPaused = state.phase == UpdatePhase.PAUSED
    val isVerifying = state.phase == UpdatePhase.VERIFYING
    val isReady = state.phase == UpdatePhase.READY_TO_INSTALL
    val release = state.release

    val lastCheckedLabel = remember(state.lastCheckedAtMs) {
        if (state.lastCheckedAtMs <= 0L) {
            "لم يتم الفحص بعد"
        } else {
            val fmt = SimpleDateFormat("yyyy-MM-dd • hh:mm a", Locale.forLanguageTag("ar"))
            fmt.format(Date(state.lastCheckedAtMs))
        }
    }

    // 1) CURRENT INSTALLED VERSION & MANUAL CHECK CARD
    SettingsSectionCard(
        icon = AppIcons.Download,
        title = "تحديثات التطبيق",
        subtitle = "مصدر التحديثات الرسمي عبر GitHub Releases",
        badge = {
            val badgeAccent = when {
                state.hasAvailableUpdate -> p.accentEmerald
                state.phase == UpdatePhase.ERROR -> p.warnAmber
                else -> p.accentBlue
            }
            val badgeText = when {
                isReady -> "جاهز للتثبيت"
                isDownloading -> "جاري التحميل"
                state.hasAvailableUpdate -> "تحديث متاح"
                state.phase == UpdatePhase.UP_TO_DATE -> "محدّث"
                else -> "v${BuildConfig.VERSION_NAME}"
            }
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
                        text = badgeText,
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
            color = p.surface2,
            border = BorderStroke(1.dp, p.border),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("الإصدار المثبّت حالياً", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = p.textMain)
                    Text(
                        text = "v${BuildConfig.VERSION_NAME} • بناء ${BuildConfig.VERSION_CODE}",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = p.accentEmerald
                    )
                }
                HorizontalDivider(color = p.border.copy(alpha = 0.45f))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("المستودع الرسمي", fontSize = 11.5.sp, color = p.textMuted)
                    Surface(
                        onClick = {
                            val url = BuildConfig.GITHUB_REPO_URL
                            if (AppUpdateEngine.isAllowedGitHubDownloadUrl(url)) {
                                runCatching {
                                    ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                                }.onFailure { onToast("تعذر فتح صفحة المستودع") }
                            }
                        },
                        shape = RoundedCornerShape(8.dp),
                        color = p.surface,
                        border = BorderStroke(1.dp, p.border)
                    ) {
                        Text(
                            text = BuildConfig.GITHUB_UPDATE_REPO,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = p.accentBlue,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("آخر فحص", fontSize = 11.5.sp, color = p.textMuted)
                    Text(
                        text = lastCheckedLabel,
                        fontSize = 11.sp,
                        color = p.textMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        Button(
            onClick = {
                if (isChecking || isDownloading || isVerifying) return@Button
                AppUpdateDownloader.checkForUpdatesAsync(ctx, silent = false) { found, finalPhase ->
                    if (found != null) {
                        latestOnToast("يتوفر إصدار جديد ${AppUpdateEngine.normalizeVersionLabel(found.tagName)}")
                    } else if (finalPhase == UpdatePhase.UP_TO_DATE) {
                        latestOnToast("تطبيقك محدث إلى أحدث إصدار")
                    }
                }
            },
            enabled = !isChecking && !isDownloading && !isVerifying,
            colors = ButtonDefaults.buttonColors(containerColor = p.activePill, contentColor = p.activePillText),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .rtlButtonShimmer(busy = isChecking, shape = RoundedCornerShape(12.dp))
        ) {
            Icon(AppIcons.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(7.dp))
            Text(
                text = if (isChecking) "جاري التحقق من التحديثات..." else "التحقق من التحديثات",
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold
            )
        }
    }

    // 2) SKELETON -> LIVE UPDATE DETAILS & DOWNLOAD CONTROL PANEL
    SkeletonTransition(
        isLoading = isChecking && release == null,
        skeleton = {
            SettingsCardRowsSkeleton(rowCount = 4)
        }
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // Available / Downloading / Paused / Verifying / Ready Release Card
            AnimatedVisibility(
                visible = release != null && state.hasAvailableUpdate,
                enter = expandVertically(animationSpec = AppMotion.defaultSpatial()) + AppMotion.fadeEnterDefault(),
                exit = shrinkVertically(animationSpec = AppMotion.defaultSpatial()) + AppMotion.fadeExitFast()
            ) {
                if (release != null) {
                    val asset = release.selectedAsset
                    val verLabel = AppUpdateEngine.normalizeVersionLabel(release.tagName)
                    val pubDate = AppUpdateEngine.formatPublishedDate(release.publishedAtIso)

                    SettingsSectionCard(
                        icon = AppIcons.Sparkles,
                        title = release.releaseName.ifBlank { "الإصدار الجديد $verLabel" },
                        subtitle = buildString {
                            append("الإصدار $verLabel")
                            if (pubDate.isNotEmpty()) append(" • $pubDate")
                            if (asset != null && asset.sizeBytes > 0L) append(" • ${AppUpdateEngine.formatBytes(asset.sizeBytes)}")
                        },
                        badge = {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = p.accentEmerald.copy(alpha = 0.14f)
                            ) {
                                Text(
                                    text = verLabel,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = p.accentEmerald,
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                                )
                            }
                        }
                    ) {
                        // Release Metadata & SHA-256 Badge Strip
                        if (asset != null) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = p.surface2,
                                    border = BorderStroke(1.dp, p.border),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(
                                        text = asset.name,
                                        fontSize = 10.5.sp,
                                        color = p.textMuted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                                    )
                                }
                                if (!release.expectedSha256.isNullOrBlank()) {
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = p.accentEmerald.copy(alpha = 0.12f),
                                        border = BorderStroke(1.dp, p.accentEmerald.copy(alpha = 0.35f))
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Icon(
                                                AppIcons.ShieldCheck,
                                                contentDescription = null,
                                                tint = p.accentEmerald,
                                                modifier = Modifier.size(12.dp)
                                            )
                                            Text(
                                                text = if (state.verifiedSha256) "SHA-256 مؤكد" else "تحقق SHA-256",
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = p.accentEmerald
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // Structured Changelog List
                        if (release.changelogItems.isNotEmpty()) {
                            HorizontalDivider(color = p.border.copy(alpha = 0.5f))
                            Text(
                                text = "المزايا والتحسينات في هذا الإصدار",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = p.textMain
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                release.changelogItems.forEachIndexed { idx, bullet ->
                                    key(idx to bullet) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalAlignment = Alignment.Top
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .padding(top = 6.dp)
                                                    .size(6.dp)
                                                    .clip(CircleShape)
                                                    .background(p.accentEmerald)
                                            )
                                            Text(
                                                text = bullet,
                                                fontSize = 11.5.sp,
                                                color = p.textMain,
                                                lineHeight = 17.sp,
                                                modifier = Modifier.weight(1f)
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // Download Progress & Telemetry Panel (Expressive critically-damped effects progress bar!)
                        val showProgressPanel = isDownloading || isPaused || isVerifying || isReady
                        AnimatedVisibility(
                            visible = showProgressPanel,
                            enter = expandVertically(animationSpec = AppMotion.defaultSpatial()) + AppMotion.fadeEnterDefault(),
                            exit = shrinkVertically(animationSpec = AppMotion.defaultSpatial()) + AppMotion.fadeExitFast()
                        ) {
                            val smoothProgress by animateFloatAsState(
                                targetValue = state.progressFraction.coerceIn(0f, 1f),
                                animationSpec = AppMotion.fastEffects(),
                                label = "updateDownloadProgress"
                            )
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = p.surface2,
                                border = BorderStroke(
                                    1.dp,
                                    if (isReady) p.accentEmerald.copy(alpha = 0.45f) else p.border
                                ),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = state.statusMessage.ifBlank { "جاري التحديث" },
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = if (isReady) p.accentEmerald else p.textMain,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            text = "${state.progressPercent}%",
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.ExtraBold,
                                            color = if (isPaused) p.warnAmber else p.accentEmerald
                                        )
                                    }

                                    LinearProgressIndicator(
                                        progress = { smoothProgress.coerceIn(0f, 1f) },
                                        color = if (isPaused) p.warnAmber else p.accentEmerald,
                                        trackColor = p.surface,
                                        drawStopIndicator = {},
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(8.dp)
                                            .clip(RoundedCornerShape(999.dp))
                                            .rtlButtonShimmer(busy = isVerifying, shape = RoundedCornerShape(999.dp))
                                    )

                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        val totalStr = if (state.totalBytes > 0L) AppUpdateEngine.formatBytes(state.totalBytes) else "—"
                                        Text(
                                            text = "${AppUpdateEngine.formatBytes(state.downloadedBytes)} / $totalStr",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = p.textMuted
                                        )
                                        val rightMeta = when {
                                            isDownloading && state.speedBytesPerSec > 0.0 ->
                                                "${AppUpdateEngine.formatSpeedArabic(state.speedBytesPerSec)} • ${state.etaText}"
                                            state.etaText.isNotBlank() -> state.etaText
                                            else -> ""
                                        }
                                        if (rightMeta.isNotBlank()) {
                                            Text(
                                                text = rightMeta,
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = if (isDownloading) p.accentBlue else p.textMuted
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // Action Controls Row (all >= 48.dp touch target, RTL shimmer on async actions)
                        when {
                            isReady -> {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Button(
                                        onClick = {
                                            if (!AppUpdateDownloader.canInstallPackagesLive(ctx)) {
                                                installPermissionDialog = true
                                            } else {
                                                val (_, msg) = AppUpdateDownloader.launchApkInstaller(ctx)
                                                onToast(msg)
                                            }
                                        },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = p.accentEmerald,
                                            contentColor = Color.White
                                        ),
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.weight(1.4f).heightIn(min = 48.dp)
                                    ) {
                                        Icon(AppIcons.Check, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("تثبيت التحديث الآن", fontSize = 12.5.sp, fontWeight = FontWeight.Bold)
                                    }
                                    OutlinedButton(
                                        onClick = { confirmCancelDialog = true },
                                        shape = RoundedCornerShape(12.dp),
                                        border = BorderStroke(1.dp, p.dangerRed.copy(alpha = 0.55f)),
                                        modifier = Modifier.weight(0.7f).heightIn(min = 48.dp)
                                    ) {
                                        Text("حذف", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = p.dangerRed)
                                    }
                                }
                            }
                            isDownloading -> {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Button(
                                        onClick = { AppUpdateDownloader.pauseDownload() },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = p.warnAmber,
                                            contentColor = Color.White
                                        ),
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                                    ) {
                                        Icon(AppIcons.Pause, contentDescription = null, modifier = Modifier.size(15.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("إيقاف مؤقت", fontSize = 12.5.sp, fontWeight = FontWeight.Bold)
                                    }
                                    OutlinedButton(
                                        onClick = { confirmCancelDialog = true },
                                        shape = RoundedCornerShape(12.dp),
                                        border = BorderStroke(1.dp, p.dangerRed.copy(alpha = 0.55f)),
                                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                                    ) {
                                        Icon(AppIcons.Close, contentDescription = null, tint = p.dangerRed, modifier = Modifier.size(15.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("إلغاء", fontSize = 12.5.sp, fontWeight = FontWeight.Bold, color = p.dangerRed)
                                    }
                                }
                            }
                            isPaused -> {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Button(
                                        onClick = { AppUpdateDownloader.startOrResumeDownload(ctx) },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = p.accentEmerald,
                                            contentColor = Color.White
                                        ),
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.weight(1.2f).heightIn(min = 48.dp)
                                    ) {
                                        Icon(AppIcons.Play, contentDescription = null, modifier = Modifier.size(15.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("استئناف التحميل", fontSize = 12.5.sp, fontWeight = FontWeight.Bold)
                                    }
                                    OutlinedButton(
                                        onClick = { confirmCancelDialog = true },
                                        shape = RoundedCornerShape(12.dp),
                                        border = BorderStroke(1.dp, p.dangerRed.copy(alpha = 0.55f)),
                                        modifier = Modifier.weight(0.8f).heightIn(min = 48.dp)
                                    ) {
                                        Text("إلغاء", fontSize = 12.5.sp, fontWeight = FontWeight.Bold, color = p.dangerRed)
                                    }
                                }
                            }
                            isVerifying -> {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = p.accentEmerald.copy(alpha = 0.12f),
                                    border = BorderStroke(1.dp, p.accentEmerald.copy(alpha = 0.35f)),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .rtlButtonShimmer(busy = true, shape = RoundedCornerShape(12.dp))
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                                        horizontalArrangement = Arrangement.Center,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(AppIcons.ShieldCheck, contentDescription = null, tint = p.accentEmerald, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            text = "جاري التحقق الأمني من الملف...",
                                            fontSize = 12.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = p.accentEmerald
                                        )
                                    }
                                }
                            }
                            else -> {
                                Button(
                                    onClick = { AppUpdateDownloader.startOrResumeDownload(ctx) },
                                    enabled = asset != null,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = p.accentEmerald,
                                        contentColor = Color.White
                                    ),
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                ) {
                                    Icon(AppIcons.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(7.dp))
                                    Text(
                                        text = if (asset != null) {
                                            "تحميل التحديث (${AppUpdateEngine.formatBytes(asset.sizeBytes)})"
                                        } else {
                                            "لا تتوفر حزمة متوافقة لهذا الجهاز"
                                        },
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Up-To-Date Calm Banner
            if (state.phase == UpdatePhase.UP_TO_DATE) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = p.accentEmerald.copy(alpha = if (p.isDark) 0.14f else 0.09f),
                    border = BorderStroke(1.dp, p.accentEmerald.copy(alpha = 0.35f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(AppIcons.ShieldCheck, contentDescription = null, tint = p.accentEmerald, modifier = Modifier.size(20.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "تطبيقك محدث بالكامل",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = p.accentEmerald
                            )
                            Text(
                                text = state.statusMessage.ifBlank { "أنت تستخدم أحدث إصدار من SmartDoorCam (v${BuildConfig.VERSION_NAME})" },
                                fontSize = 11.5.sp,
                                color = p.textMuted,
                                lineHeight = 16.sp
                            )
                        }
                    }
                }
            }

            // Error Feedback Banner
            if (!state.errorMessage.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = p.dangerRed.copy(alpha = if (p.isDark) 0.14f else 0.09f),
                    border = BorderStroke(1.dp, p.dangerRed.copy(alpha = 0.35f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(AppIcons.ShieldAlert, contentDescription = null, tint = p.dangerRed, modifier = Modifier.size(20.dp))
                        Text(
                            text = state.errorMessage!!,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = p.dangerRed,
                            lineHeight = 17.sp,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }
    }

    // 3) AUTOMATIC BACKGROUND CHECK & NOTIFICATION TOGGLE
    SettingsSectionCard(
        icon = AppIcons.Bell,
        title = "الفحص التلقائي والإشعارات",
        subtitle = "تنبيه فوري مرة واحدة عند صدور نسخة جديدة على GitHub"
    ) {
        SettingSwitchRow(
            title = "الفحص التلقائي وإشعارات التحديثات",
            subtitle = "يفحص الإصدارات الرسمية تلقائياً كل 24 ساعة عند توفر الإنترنت ويرسل إشعاراً دون استهلاك للبطارية",
            checked = autoCheckUpdates,
            onCheckedChange = onToggleAutoCheck
        )
    }

    // Cancel / Delete Download Confirmation (`SmartActionDialog` — 12.dp spaced buttons, Frame-0 RTL)
    if (confirmCancelDialog) {
        SmartActionDialog(
            title = if (isReady) "حذف ملف التحديث المحمّل" else "إلغاء تحميل التحديث",
            icon = AppIcons.Trash,
            isDanger = true,
            bodyText = if (isReady) {
                "سيتم حذف ملف التحديث المؤقت من ذاكرة التخزين المؤقت، ويمكنك إعادة تحميله لاحقاً في أي وقت."
            } else {
                "سيتم إيقاف التحميل فوراً وحذف الجزء المحمّل حالياً. هل تريد المتابعة؟"
            },
            confirmLabel = if (isReady) "نعم، احذف الملف" else "نعم، ألغِ التحميل",
            dismissLabel = "تراجع",
            onDismiss = { confirmCancelDialog = false },
            onConfirm = {
                confirmCancelDialog = false
                AppUpdateDownloader.cancelDownload(ctx)
                onToast(if (isReady) "تم حذف ملف التحديث المؤقت" else "تم إلغاء تحميل التحديث")
            }
        )
    }

    // Unknown Sources Install Permission Guidance (`SmartActionDialog`)
    if (installPermissionDialog) {
        SmartActionDialog(
            title = "تفعيل إذن تثبيت التحديثات",
            icon = AppIcons.ShieldCheck,
            iconTint = p.accentEmerald,
            confirmColor = p.accentEmerald,
            confirmContentColor = Color.White,
            bodyText = "لتثبيت التحديثات الرسمية مباشرة من داخل التطبيق، يرجى تفعيل خيار «السماح من هذا المصدر» لتطبيق كاميرا الباب الذكية في إعدادات أندرويد ثم العودة تلقائياً.",
            confirmLabel = "فتح الإعدادات",
            dismissLabel = "لاحقاً",
            onDismiss = { installPermissionDialog = false },
            onConfirm = {
                installPermissionDialog = false
                pendingInstallAfterPermission = true
                runCatching {
                    ctx.startActivity(AppUpdateDownloader.buildUnknownSourcesSettingsIntent(ctx))
                }.onFailure {
                    pendingInstallAfterPermission = false
                    onToast("تعذر فتح إعدادات تثبيت التطبيقات")
                }
            }
        )
    }
}
