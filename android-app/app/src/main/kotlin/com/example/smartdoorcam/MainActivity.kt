package com.example.smartdoorcam

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.net.http.SslError
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.PagerSnapDistance
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.EnumMap
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

// Unified 5-tab Floating Dock: Camera, Events, Recordings, Security Hub (Faces + Schedules + Suspicious), Settings!
enum class AppPage(val label: String, val icon: ImageVector) {
    LIVE("الكاميرا", AppIcons.Video),
    EVENTS("الأحداث", AppIcons.Bell),
    RECORDINGS("التسجيلات", AppIcons.Film),
    SECURITY_HUB("الأمان", AppIcons.ShieldCheck),
    SETTINGS("الإعدادات", AppIcons.Settings)
}

@Immutable
data class MobilePlayerState(
    val mode: String = "webrtc",
    val idle: Boolean = true,
    val connectStage: Int = 0,
    val connected: Boolean = false,
    val connecting: Boolean = false,
    val paused: Boolean = true,
    val hasVideo: Boolean = false,
    val statusText: String = "الكاميرا متوقفة",
    val subText: String = "",
    val level: String = "warn",
    val width: Int = 640,
    val height: Int = 360,
    val kbps: Int = 0,
    val rttMs: Int = -1,
    val fps: Int = 0,
    val qualityRank: Int = 0,
    val qualityLabel: String = "متوقفة",
    val muted: Boolean = true,
    val volumePct: Int = 0,
    val talking: Boolean = false,
    val isHd: Boolean = true,
    val elapsedSec: Int = 0,
    val recording: Boolean = false,
    val recSec: Int = 0,
    val closeReason: Int = 0
)

class MainActivity : ComponentActivity() {
    private val externalConfirmDoorReason = MutableStateFlow<String?>(null)
    private val externalNavTarget = MutableStateFlow<Triple<AppPage, SecurityHubTab?, SettingsTab?>?>(null)
    private val externalEventsCategory = MutableStateFlow<String?>(null)
    private val externalAnswerCallId = MutableStateFlow<String?>(null)
    @Volatile
    private var latestServerCfgForDestroy: ServerConfig? = null
    @Volatile
    private var cameraMountedForDestroy: Boolean = false
    private val prefsSaveExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "PrefsSaveWorker").apply { isDaemon = true }
    }
    private val initialPermissionsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            val appCtx = applicationContext
            prefsSaveExecutor.execute { runCatching { BatteryOptimizationHelper.refresh(appCtx) } }
        }
    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val appCtx = applicationContext
            prefsSaveExecutor.execute { runCatching { BatteryOptimizationHelper.refresh(appCtx) } }
            if (!granted &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
            ) {
                BatteryOptimizationHelper.openNotificationSettings(this)
            }
        }

    override fun attachBaseContext(newBase: Context) {
        // Lock native Android Window/Dialog/Popup layoutDirection to RTL from Frame 0 (zero LTR->RTL flash!)
        val cfg = Configuration(newBase.resources.configuration)
        cfg.setLayoutDirection(Locale.forLanguageTag("ar"))
        super.attachBaseContext(newBase.createConfigurationContext(cfg))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL
        consumeConfirmDoorIntent(intent)
        consumeNotificationNavIntent(intent)
        consumeDoorbellAnswerIntent(intent)

        // themes.xml / values-night already set pre-create windowBackground; sync saved in-app dark/light mode right after super.onCreate.
        val fastUiCfg = AppPrefs.loadFastUiOnly(this)
        AppLockManager.init(applicationContext)
        val startupAppCtx = applicationContext
        prefsSaveExecutor.execute {
            runCatching { TuyaQuotaTracker.init(startupAppCtx) }
            runCatching { BatteryOptimizationHelper.refresh(startupAppCtx) }
        }
        latestServerCfgForDestroy = fastUiCfg
        window.setBackgroundDrawable(
            ColorDrawable(if (fastUiCfg.darkMode) 0xFF0B0E14.toInt() else 0xFFF4F5F7.toInt())
        )
        updateSystemBars(fastUiCfg.darkMode)
        // Defer permission check until after Frame 1 renders
        window.decorView.post { requestNeededPermissions() }

        setContent {
            var serverCfg by remember { mutableStateOf(fastUiCfg) }
            var runtimeReady by remember { mutableStateOf(false) }
            var playerTemplate by remember { mutableStateOf<String?>(null) }
            val extConfirmReason by externalConfirmDoorReason.collectAsState()
            val extNavTarget by externalNavTarget.collectAsState()
            val extEventsCategory by externalEventsCategory.collectAsState()
            val extAnswerCallId by externalAnswerCallId.collectAsState()
            val appLockCfg by AppLockManager.settings.collectAsState()
            val appIsLocked by AppLockManager.isLocked.collectAsState()
            val bgHealth by BatteryOptimizationHelper.status.collectAsState()
            var batteryPromptReady by remember { mutableStateOf(false) }
            var showFsiPromptDialog by remember { mutableStateOf(false) }

            // Wait briefly after runtimeReady so standby UI renders cleanly before showing first-run Unrestricted prompt
            LaunchedEffect(runtimeReady, appIsLocked, extAnswerCallId) {
                if (runtimeReady && !appIsLocked && extAnswerCallId == null) {
                    delay(650L)
                    val shouldShowFsi = withContext(Dispatchers.IO) {
                        BatteryOptimizationHelper.refresh(applicationContext)
                        !BatteryOptimizationHelper.shouldPromptOnLaunch(BatteryOptimizationHelper.status.value, appLocked = false) &&
                            FullScreenCallPermissionHelper.shouldShowOneTimePrompt(applicationContext, serverCfg.doorbellFullScreenEnabled)
                    }
                    batteryPromptReady = true
                    if (shouldShowFsi) {
                        showFsiPromptDialog = true
                    }
                }
            }

            // Apply/clear Android FLAG_SECURE reactively for Recents & screen-capture privacy
            LaunchedEffect(appLockCfg.privacyScreenSecure) {
                if (appLockCfg.privacyScreenSecure) {
                    window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                } else {
                    window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                }
            }

            // Minimal critical-path bootstrap so Frame 1 & standby UI unlock immediately;
            // non-critical background services (AI engine, Network monitor, migration, title pre-warm) run asynchronously!
            LaunchedEffect(Unit) {
                val appCtx = applicationContext
                launch(Dispatchers.IO) { SmartNotificationCenter.ensureChannels(appCtx) }
                launch(Dispatchers.IO) { DoorOpenWidget.updateAllWidgets(appCtx) }
                launch(Dispatchers.IO) { NetworkStateMonitor.start(appCtx) }
                launch(Dispatchers.IO) { TuyaAlarmSnapshotClient.init(appCtx) }
                // Defer FaceAiEngine face-cache decryption past initial UI hydration so it never contends for LocalMediaStore.ioLock on cold start!
                launch(Dispatchers.IO) {
                    delay(1_200L)
                    OnDeviceVisionEngine.init(appCtx)
                }
                launch(Dispatchers.IO) { LocalMediaStore.migrateLegacyPlaintextToEncrypted(appCtx) }
                launch(Dispatchers.IO) { LocalMediaStore.getMediaTitles(appCtx) }

                val (fullCfg, htmlTpl) = withContext(Dispatchers.IO) {
                    coroutineScope {
                        val bridgeJob = async { LocalTuyaBridgeServer.ensureStarted(appCtx) }
                        val credsJob = async { SecureCredentialsStore.load(appCtx) }
                        val cfgJob = async { AppPrefs.load(appCtx) }
                        val mqttJob = async { TuyaWebRtcMqttManager.init(appCtx) }
                        val tplJob = async {
                            appCtx.assets.open("mobile_player.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
                        }

                        bridgeJob.await()
                        credsJob.await()
                        val loadedCfg = cfgJob.await()
                        mqttJob.await()
                        TuyaWebRtcMqttManager.silentCloseEnabled = loadedCfg.silentCloseEnabled
                        loadedCfg to tplJob.await()
                    }
                }
                serverCfg = fullCfg
                latestServerCfgForDestroy = fullCfg
                playerTemplate = htmlTpl
                runtimeReady = true
                // Offload WorkManager Room DB enqueue, FGS start, and update check strictly to Dispatchers.IO (0 Main-Thread IPC!)
                launch(Dispatchers.IO) {
                    val isCameraNode = fullCfg.resolvedDeviceRole() == DeviceRole.CAMERA_NODE
                    if (fullCfg.alertsEnabled) {
                        MonitorWatchdogWorker.schedule(appCtx)
                        if (isCameraNode) {
                            AlertMonitorService.stopIfRunning(appCtx)
                        } else {
                            AlertMonitorService.ensureRunning(appCtx)
                        }
                    } else {
                        MonitorWatchdogWorker.cancel(appCtx)
                        AlertMonitorService.stopIfRunning(appCtx)
                        if (isCameraNode) CameraNodeService.stopMonitoring(appCtx)
                    }
                    AppUpdateDownloader.hydrateSavedMeta(appCtx)
                    if (fullCfg.autoCheckUpdates) {
                        UpdateCheckWorker.schedule(appCtx)
                        if (AppUpdateDownloader.shouldRunSilentLaunchCheck(appCtx)) {
                            val found = AppUpdateDownloader.checkForUpdates(appCtx, silent = true)
                            if (found != null) {
                                SmartNotificationCenter.notifyAppUpdateAvailable(appCtx, found)
                            }
                        }
                    } else {
                        UpdateCheckWorker.cancel(appCtx)
                    }
                }
            }

            LaunchedEffect(serverCfg.darkMode) {
                window.setBackgroundDrawable(
                    ColorDrawable(if (serverCfg.darkMode) 0xFF0B0E14.toInt() else 0xFFF4F5F7.toInt())
                )
                updateSystemBars(serverCfg.darkMode)
            }

            SmartDoorCamTheme(
                darkMode = serverCfg.darkMode,
                disableAnimations = serverCfg.disableAnimations
            ) {
                ShimmerClockHost(forceReducedMotion = serverCfg.disableAnimations) {
                    Box(modifier = Modifier.fillMaxSize()) {
                            SmartDoorCamRoot(
                                serverCfg = serverCfg,
                                runtimeReady = runtimeReady,
                                mobilePlayerTemplate = playerTemplate,
                                externalConfirmDoorReason = extConfirmReason,
                                onClearExternalConfirmDoor = { externalConfirmDoorReason.value = null },
                                externalNavTarget = extNavTarget,
                                onClearExternalNavTarget = { externalNavTarget.value = null },
                                externalEventsCategory = extEventsCategory,
                                onClearExternalEventsCategory = { externalEventsCategory.value = null },
                                externalAnswerCallId = extAnswerCallId,
                                onClearExternalAnswerCallId = { externalAnswerCallId.value = null },
                                appIsLocked = appIsLocked,
                                onCameraMountedChanged = { cameraMountedForDestroy = it },
                                onUpdateConfig = { next ->
                                    val prevAutoUpdates = serverCfg.autoCheckUpdates
                                    val prevRole = serverCfg.resolvedDeviceRole()
                                    val nextRole = next.resolvedDeviceRole()
                                    serverCfg = next
                                    latestServerCfgForDestroy = next
                                    TuyaWebRtcMqttManager.silentCloseEnabled = next.silentCloseEnabled
                                    // Serialized off-main-thread persistence (prevents out-of-order writes on rapid taps!)
                                    prefsSaveExecutor.execute {
                                        AppPrefs.save(applicationContext, next)
                                        if (prevRole != nextRole) {
                                            if (nextRole == DeviceRole.CAMERA_NODE) {
                                                AlertMonitorService.stopIfRunning(applicationContext)
                                            } else if (prevRole == DeviceRole.CAMERA_NODE) {
                                                CameraNodeService.stopMonitoring(applicationContext)
                                            }
                                            if (next.fcmEnabled) {
                                                runCatching {
                                                    FcmFamilyKeyManager.syncRegistrationBlocking(
                                                        context = applicationContext,
                                                        cfg = next,
                                                        syncFamilyKeyIfPrimary = (nextRole == DeviceRole.PRIMARY)
                                                    )
                                                }
                                            }
                                        }
                                        if (prevAutoUpdates != next.autoCheckUpdates) {
                                            if (next.autoCheckUpdates) {
                                                UpdateCheckWorker.schedule(applicationContext)
                                            } else {
                                                UpdateCheckWorker.cancel(applicationContext)
                                            }
                                        }
                                    }
                                },
                                onToggleAlertsService = { enabled ->
                                    // Queue on prefsSaveExecutor so AppPrefs.save(next) ALWAYS completes strictly
                                    // BEFORE AlertMonitorService reads config & wakes its cloud polling loop!
                                    prefsSaveExecutor.execute {
                                        val isCamNode = latestServerCfgForDestroy?.resolvedDeviceRole() == DeviceRole.CAMERA_NODE
                                        if (enabled && !isCamNode) {
                                            MonitorWatchdogWorker.schedule(applicationContext)
                                            AlertMonitorService.ensureRunning(applicationContext, wakeImmediate = true)
                                        } else {
                                            if (!enabled) MonitorWatchdogWorker.cancel(applicationContext)
                                            AlertMonitorService.stopIfRunning(applicationContext)
                                        }
                                    }
                                }
                            )
                            if (appIsLocked) {
                                AppLockOverlay(onUnlocked = {})
                            } else if (batteryPromptReady && BatteryOptimizationHelper.shouldPromptOnLaunch(bgHealth, appLocked = false)) {
                                BatteryUnrestrictedPromptDialog(
                                    status = bgHealth,
                                    onRequestNotifications = {
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                            !SmartNotificationCenter.hasNotificationPermission(this@MainActivity)
                                        ) {
                                            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                        } else {
                                            BatteryOptimizationHelper.openNotificationSettings(this@MainActivity)
                                        }
                                    },
                                    onDismiss = {
                                        batteryPromptReady = false
                                        if (FullScreenCallPermissionHelper.shouldShowOneTimePrompt(applicationContext, serverCfg.doorbellFullScreenEnabled)) {
                                            showFsiPromptDialog = true
                                        }
                                    }
                                )
                            } else if (showFsiPromptDialog) {
                                FullScreenCallPermissionDialog(
                                    onDismiss = { showFsiPromptDialog = false },
                                    onPermissionResult = { showFsiPromptDialog = false }
                                )
                            }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeConfirmDoorIntent(intent)
        consumeNotificationNavIntent(intent)
        consumeDoorbellAnswerIntent(intent)
    }

    private fun consumeDoorbellAnswerIntent(intent: Intent?) {
        if (intent == null) return
        val rawCallId = runCatching {
            intent.getStringExtra(NotificationChannelIds.EXTRA_DOORBELL_CALL_ID)
        }.getOrNull()
        val rawStartMicMuted = runCatching {
            if (intent.hasExtra(NotificationChannelIds.EXTRA_START_MIC_MUTED)) {
                intent.getBooleanExtra(NotificationChannelIds.EXTRA_START_MIC_MUTED, DoorbellCallEngine.ANSWER_STARTS_MIC_MUTED)
            } else null
        }.getOrNull()
        val validated = IntentSecurityPolicy.validateDoorbellAnswerWithMicPolicy(
            action = intent.action,
            callId = rawCallId,
            flags = intent.flags,
            startMicMutedExtra = rawStartMicMuted
        )
        runCatching {
            intent.removeExtra(NotificationChannelIds.EXTRA_DOORBELL_CALL_ID)
            intent.removeExtra(NotificationChannelIds.EXTRA_START_MIC_MUTED)
        }
        if (validated != null) {
            externalAnswerCallId.value = validated.callId
        }
    }

    private fun consumeConfirmDoorIntent(intent: Intent?) {
        if (intent == null) return
        val rawReason = runCatching {
            intent.getStringExtra(DoorSecurityGate.EXTRA_CONFIRM_DOOR_REASON)
        }.getOrNull()
        val validReason = IntentSecurityPolicy.validateConfirmDoorPayload(
            action = intent.action,
            reason = rawReason,
            flags = intent.flags
        )
        runCatching { intent.removeExtra(DoorSecurityGate.EXTRA_CONFIRM_DOOR_REASON) }
        if (validReason != null) {
            externalConfirmDoorReason.value = validReason
        }
    }

    private fun consumeNotificationNavIntent(intent: Intent?) {
        if (intent == null) return
        val rawPage = runCatching {
            intent.getStringExtra(NotificationChannelIds.EXTRA_NAV_PAGE)
        }.getOrNull()
        val rawSecTab = runCatching {
            intent.getStringExtra(NotificationChannelIds.EXTRA_NAV_SECURITY_TAB)
        }.getOrNull()
        val rawSetTab = runCatching {
            intent.getStringExtra(NotificationChannelIds.EXTRA_NAV_SETTINGS_TAB)
        }.getOrNull()
        val rawEvCat = runCatching {
            intent.getStringExtra(NotificationChannelIds.EXTRA_NAV_EVENTS_CATEGORY)
        }.getOrNull()
        val validated = IntentSecurityPolicy.validateNotificationNavPayload(
            action = intent.action,
            page = rawPage,
            securityTab = rawSecTab,
            flags = intent.flags,
            settingsTab = rawSetTab
        )
        runCatching {
            intent.removeExtra(NotificationChannelIds.EXTRA_NAV_PAGE)
            intent.removeExtra(NotificationChannelIds.EXTRA_NAV_SECURITY_TAB)
            intent.removeExtra(NotificationChannelIds.EXTRA_NAV_SETTINGS_TAB)
            intent.removeExtra(NotificationChannelIds.EXTRA_NAV_EVENTS_CATEGORY)
        }
        if (validated != null) {
            val targetPage = AppPage.entries.firstOrNull { it.name == validated.first } ?: return
            val secTab = validated.second?.let { n -> SecurityHubTab.entries.firstOrNull { it.name == n } }
            val setTab = validated.third?.let { n -> SettingsTab.entries.firstOrNull { it.name == n } }
            val evCat = IntentSecurityPolicy.sanitizeNotificationEventsCategory(rawEvCat)
            if (evCat != null && targetPage == AppPage.EVENTS) {
                externalEventsCategory.value = evCat
            }
            externalNavTarget.value = Triple(targetPage, secTab, setTab)
        }
    }

    private fun updateSystemBars(isDark: Boolean) {
        if (isDark) {
            enableEdgeToEdge(
                statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
                navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
            )
        } else {
            enableEdgeToEdge(
                statusBarStyle = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
                navigationBarStyle = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
    }

    private fun requestNeededPermissions() {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            initialPermissionsLauncher.launch(missing.toTypedArray())
        }
    }

    override fun onStart() {
        super.onStart()
        AppLockManager.onAppForegrounded(applicationContext)
    }

    override fun onResume() {
        super.onResume()
        val appCtx = applicationContext
        prefsSaveExecutor.execute { runCatching { BatteryOptimizationHelper.refresh(appCtx) } }
    }

    override fun onStop() {
        if (AppLockManager.isLocked.value) {
            externalAnswerCallId.value = null
        }
        AppLockManager.onAppBackgrounded()
        super.onStop()
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        LocalMediaStore.trimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        ) {
            // Reclaim ~15-30 MB of native ONNX sessions & buffers off the Main Thread (zero FaceAiEngine.lock ANR risk!)
            if (!cameraMountedForDestroy) {
                prefsSaveExecutor.execute { runCatching { FaceAiEngine.release() } }
            }
        }
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) {
            val appCtx = applicationContext
            prefsSaveExecutor.execute {
                runCatching { LocalMediaStore.cleanupOldShareTempFiles(appCtx, maxAgeMs = 0L) }
                runCatching { OnDeviceVisionEngine.onStreamStopped() }
            }
            val cfgNow = latestServerCfgForDestroy
            val needsRemoteTerminate = cameraMountedForDestroy && cfgNow != null && !DoorRepository.usesLocalBridgeForPlayer(cfgNow)
            // Zero-delay exit when camera is idle; only wait briefly if an active WebRTC/MQTT session needs immediate release!
            if (TuyaWebRtcMqttManager.hasActiveSession() || needsRemoteTerminate) {
                Thread {
                    if (cfgNow != null) {
                        DoorRepository.terminateActiveSessionSync(cfgNow, forceDisconnect = true)
                    } else {
                        TuyaWebRtcMqttManager.stopAll(silent = false)
                    }
                }.apply {
                    start()
                    try { join(850) } catch (_: InterruptedException) {}
                }
            }
        }
        super.onDestroy()
    }
}

private sealed class PendingSessionAction {
    data class SwitchTab(
        val targetPage: AppPage,
        val targetSettingsTab: SettingsTab? = null,
        val targetRecordingsFilter: String? = null
    ) : PendingSessionAction()

    data object ExitApp : PendingSessionAction()
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SmartDoorCamRoot(
    serverCfg: ServerConfig,
    runtimeReady: Boolean = true,
    mobilePlayerTemplate: String? = null,
    externalConfirmDoorReason: String? = null,
    onClearExternalConfirmDoor: () -> Unit = {},
    externalNavTarget: Triple<AppPage, SecurityHubTab?, SettingsTab?>? = null,
    onClearExternalNavTarget: () -> Unit = {},
    externalEventsCategory: String? = null,
    onClearExternalEventsCategory: () -> Unit = {},
    externalAnswerCallId: String? = null,
    onClearExternalAnswerCallId: () -> Unit = {},
    appIsLocked: Boolean = false,
    onCameraMountedChanged: (Boolean) -> Unit = {},
    onUpdateConfig: (ServerConfig) -> Unit,
    onToggleAlertsService: (Boolean) -> Unit
) {
    val p = LocalAppPalette.current
    val context = LocalContext.current
    val lifecycleOwner = context as LifecycleOwner
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    val pagerState = rememberPagerState(initialPage = AppPage.LIVE.ordinal) { AppPage.entries.size }
    val restoredInitialPage = remember { AppPage.entries.getOrElse(pagerState.currentPage) { AppPage.LIVE } }
    var activePage by remember { mutableStateOf(restoredInitialPage) }
    val visitedPages = remember {
        mutableStateMapOf(AppPage.LIVE to true).apply {
            this[restoredInitialPage] = true
        }
    }
    val activePageProvider = remember { { activePage } }
    var programmaticTargetPage by remember { mutableStateOf<Int?>(null) }
    val programmaticTargetProvider = remember { { programmaticTargetPage } }
    var lastLocalRefreshAtMs by remember { mutableStateOf(0L) }
    var lastSeenLocalDataVersion by remember { mutableStateOf(0L) }
    var activeSecurityTab by remember { mutableStateOf(SecurityHubTab.FACES) }
    var requestedSettingsTab by remember { mutableStateOf<SettingsTab?>(null) }
    var requestedEventsCategory by remember { mutableStateOf<String?>(null) }
    var requestedRecordingsFilter by remember { mutableStateOf<String?>(null) }
    var keepSessionAlive by remember { mutableStateOf(false) }
    var sessionTerminatedByUser by remember { mutableStateOf(false) }
    var pendingSessionPrompt by remember { mutableStateOf<PendingSessionAction?>(null) }
    var renderedSessionPrompt by remember { mutableStateOf<PendingSessionAction?>(null) }
    var terminatingSession by remember { mutableStateOf(false) }
    var flushingSession by remember { mutableStateOf(false) }
    var flushStepText by remember { mutableStateOf("") }
    var lastFlushCompletedAtMs by remember { mutableStateOf(0L) }
    var lastFlushBasicPrivateSupported by remember { mutableStateOf(false) }
    var confirmOverlayRebootDialog by remember { mutableStateOf(false) }
    // Collect only boolean/tick transitions at root so 5fps reboot countdowns NEVER recompose SmartDoorCamRoot!
    val rebootSummary by remember {
        CameraRebootController.state
            .map { Triple(it.isRebooting, it.completionTick, it.autoReconnectOnFinish) }
            .distinctUntilChanged()
    }.collectAsState(
        initial = CameraRebootController.state.value.let { Triple(it.isRebooting, it.completionTick, it.autoReconnectOnFinish) }
    )
    val isCameraRebooting = rebootSummary.first
    val rebootCompletionTick = rebootSummary.second
    val rebootAutoReconnect = rebootSummary.third
    var handledRebootCompletionTick by remember { mutableStateOf(CameraRebootController.state.value.completionTick) }
    LaunchedEffect(pendingSessionPrompt) {
        if (pendingSessionPrompt != null) renderedSessionPrompt = pendingSessionPrompt
    }
    var isFullscreen by remember { mutableStateOf(false) }
    var selectedCameraIsRoom by remember { mutableStateOf(false) }
    var roomCameraFullscreen by remember { mutableStateOf(false) }
    var showControlsDrawer by remember { mutableStateOf(true) }
    var initialLocalLoaded by remember { mutableStateOf(false) }
    var initialHealthLoaded by remember { mutableStateOf(false) }
    var isManualRefreshing by remember { mutableStateOf(false) }
    var headerRefreshRunning by remember { mutableStateOf(false) }
    val loadingState = AppLoadingState(
        runtimeReady = runtimeReady,
        initialLocalLoaded = initialLocalLoaded,
        initialHealthLoaded = initialHealthLoaded,
        isManualRefreshing = isManualRefreshing
    )
    var health by remember { mutableStateOf<HealthStatus?>(null) }
    var everConnected by remember { mutableStateOf(false) }
    var events by remember { mutableStateOf<List<DoorEventItem>>(emptyList()) }
    var faces by remember { mutableStateOf<List<FaceItem>>(emptyList()) }
    var recordings by remember { mutableStateOf<List<RecordingItem>>(emptyList()) }
    var fullConfigJson by remember { mutableStateOf<JSONObject?>(null) }
    var schedules by remember { mutableStateOf<List<ScheduleItem>>(emptyList()) }
    var playerState by remember { mutableStateOf(MobilePlayerState()) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var cameraMountRequested by remember { mutableStateOf(false) }
    var doorbellAnsweredSession by remember { mutableStateOf(false) }
    LaunchedEffect(cameraMountRequested) {
        onCameraMountedChanged(cameraMountRequested)
        HeadlessBurstCoordinator.setForegroundLiveActive(cameraMountRequested)
    }
    DisposableEffect(Unit) {
        onDispose { HeadlessBurstCoordinator.setForegroundLiveActive(false) }
    }
    // Isolated modal holders (never read .value in SmartDoorCamRoot -> opening MediaPreviewDialog/PersonProfileScreen triggers 0 root recompositions!)
    val mediaPreviewState = remember { mutableStateOf<MediaPreviewRequest?>(null) }
    val selectedProfileFaceIdState = remember { mutableStateOf<String?>(null) }

    // Single shared relative-time clock across Timeline, EventsPage, and RecordingsPage (eliminates 3 duplicate loops!)
    var sharedNowEpochSec by remember { mutableStateOf(System.currentTimeMillis() / 1000L) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(60_000L)
            sharedNowEpochSec = System.currentTimeMillis() / 1000L
        }
    }
    LaunchedEffect(recordings.size, events.size) {
        sharedNowEpochSec = System.currentTimeMillis() / 1000L
    }

    var openingDoor by remember { mutableStateOf(false) }
    var closingDoor by remember { mutableStateOf(false) }
    var quickPropBusy by remember { mutableStateOf<String?>(null) }
    var confirmCellularOpenDialog by remember { mutableStateOf(false) }
    var pendingDoorReAuth by remember { mutableStateOf(false) }
    var roiEditing by remember { mutableStateOf(false) }
    var roiDraft by remember { mutableStateOf<List<Pair<Float, Float>>>(emptyList()) }
    var timelineFilter by remember { mutableStateOf("all") }

    val netKind by NetworkStateMonitor.networkKind.collectAsState()
    // Collect ONLY low-frequency summary flags at root so 5-10fps AI bounding-box ticks NEVER recompose SmartDoorCamRoot!
    val aiSummary by remember {
        OnDeviceVisionEngine.overlayState
            .map { Triple(it.suspiciousActive, it.suspiciousReason, it.recordingActive) }
            .distinctUntilChanged()
    }.collectAsState(
        initial = OnDeviceVisionEngine.overlayState.value.let { Triple(it.suspiciousActive, it.suspiciousReason, it.recordingActive) }
    )
    val aiSuspiciousActive = aiSummary.first
    val aiSuspiciousReason = aiSummary.second
    val aiRecordingActive = aiSummary.third
    val isStandalone = DoorRepository.usesDirectCloud(serverCfg)

    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val latestMotionScheme by rememberUpdatedState(MaterialTheme.motionScheme)
    val navOnTop = serverCfg.navBarPosition == "top"
    var navDockHeightPx by remember { mutableStateOf(0) }
    var contentAreaHeightPx by remember { mutableStateOf(0) }
    var contentAreaWidthPx by remember { mutableStateOf(0) }
    val dockMeasuredDp = if (navDockHeightPx > 0) with(density) { navDockHeightPx.toDp().value } else 74f
    val dockGeometry = SessionLifecyclePolicy.computeFloatingDockClearances(dockMeasuredDp, navOnTop)
    val topClearanceAnim = remember { Animatable(dockGeometry.pageTopClearanceDp.dp, Dp.VectorConverter) }
    val bottomClearanceAnim = remember { Animatable(dockGeometry.pageBottomClearanceDp.dp, Dp.VectorConverter) }
    var clearanceLastNavOnTop by remember { mutableStateOf(navOnTop) }
    LaunchedEffect(navOnTop, dockGeometry.pageTopClearanceDp, dockGeometry.pageBottomClearanceDp) {
        val targetTop = dockGeometry.pageTopClearanceDp.dp
        val targetBottom = dockGeometry.pageBottomClearanceDp.dp
        if (clearanceLastNavOnTop != navOnTop) {
            clearanceLastNavOnTop = navOnTop
            val spec = AppMotion.defaultSpatial<Dp>(latestMotionScheme)
            launch { topClearanceAnim.animateTo(targetTop, spec) }
            launch { bottomClearanceAnim.animateTo(targetBottom, spec) }
        } else {
            // Snap cleanly on initial measure so launch has ZERO padding-animation frames across tabs!
            topClearanceAnim.snapTo(targetTop)
            bottomClearanceAnim.snapTo(targetBottom)
        }
    }
    val pageTopClearance = topClearanceAnim.value
    val pageBottomClearance = bottomClearanceAnim.value
    val sessionPromptClearance = dockGeometry.promptOffsetDp.dp

    // Smooth draggable magnetic-snap state for FloatingNavDock (drag vertically anywhere on dock -> auto-snaps Top/Bottom!)
    val dockMarginPx = with(density) { 10.dp.toPx() }
    val dockMeasuredReady = contentAreaHeightPx > 0 && navDockHeightPx > 0
    val dockTopAnchorY = dockMarginPx
    val dockBottomAnchorY = if (dockMeasuredReady) {
        (contentAreaHeightPx - navDockHeightPx - dockMarginPx).coerceAtLeast(dockTopAnchorY)
    } else dockTopAnchorY
    val dockOffsetY = remember { Animatable(0f) }
    var dockOffsetInitialized by remember { mutableStateOf(false) }
    var isDraggingDock by remember { mutableStateOf(false) }
    var liveDockDragY by remember { mutableStateOf<Float?>(null) }
    var dockSnapPreviewTop by remember { mutableStateOf(navOnTop) }

    LaunchedEffect(dockMeasuredReady, dockTopAnchorY, dockBottomAnchorY, navOnTop) {
        if (!dockMeasuredReady || isDraggingDock) return@LaunchedEffect
        val targetY = if (navOnTop) dockTopAnchorY else dockBottomAnchorY
        if (!dockOffsetInitialized) {
            dockOffsetY.snapTo(targetY)
            dockOffsetInitialized = true
        } else {
            dockOffsetY.animateTo(targetY, AppMotion.defaultSpatial(latestMotionScheme))
        }
    }

    var isLandscapeFullscreen by remember { mutableStateOf(false) }
    var showFullscreenHud by remember { mutableStateOf(true) }
    var imageGrade by remember { mutableStateOf(CameraImageGrading.DEFAULT) }
    var showGradePanel by remember { mutableStateOf(false) }
    var streamVolumePct by remember { mutableStateOf(0) }
    var lastNonZeroVolumePct by remember { mutableStateOf(100) }
    var showVolumeBar by remember { mutableStateOf(false) }
    var manualStopSuppressRecUntilMs by remember { mutableStateOf(0L) }
    var gradePanelTab by remember { mutableStateOf(0) } // 0 = Filters, 1 = Adjust sliders
    var selectedGradeParam by remember { mutableStateOf(CameraGradeParam.EXPOSURE) }
    var shutterFlashActive by remember { mutableStateOf(false) }
    val zoomAnim = remember { Animatable(1f).apply { updateBounds(lowerBound = 1f) } }
    val panXAnim = remember { Animatable(0f) }
    val panYAnim = remember { Animatable(0f) }

    fun resetFullscreenZoom(animate: Boolean = true) {
        scope.launch {
            if (animate) {
                val spec = AppMotion.defaultSpatial<Float>(latestMotionScheme)
                launch { zoomAnim.animateTo(1f, spec) }
                launch { panXAnim.animateTo(0f, spec) }
                launch { panYAnim.animateTo(0f, spec) }
            } else {
                zoomAnim.snapTo(1f)
                panXAnim.snapTo(0f)
                panYAnim.snapTo(0f)
            }
        }
    }

    fun exitFullscreen() {
        showGradePanel = false
        showVolumeBar = false
        isLandscapeFullscreen = false
        showFullscreenHud = true
        resetFullscreenZoom(animate = true)
        isFullscreen = false
    }

    // Plain non-Snapshot callback ref holder (zero Snapshot writes in SideEffect!)
    val backNavRefs = remember { RootBackNavRefs() }
    BackHandler(enabled = true) {
        when {
            roomCameraFullscreen -> roomCameraFullscreen = false
            pendingSessionPrompt != null -> pendingSessionPrompt = null
            selectedProfileFaceIdState.value != null -> selectedProfileFaceIdState.value = null
            isFullscreen && showGradePanel -> showGradePanel = false
            showVolumeBar -> showVolumeBar = false
            isFullscreen -> exitFullscreen()
            activePage != AppPage.LIVE -> backNavRefs.navigateToLive?.invoke() ?: run { activePage = AppPage.LIVE }
            else -> backNavRefs.requestAppExit?.invoke() ?: (context as? ComponentActivity)?.finish()
        }
    }

    fun toast(msg: String) {
        if (msg.isBlank()) return
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(msg, duration = SnackbarDuration.Short)
        }
    }

    fun evalJs(js: String) {
        webViewRef?.evaluateJavascript(js, null)
    }

    fun applyStreamVolume(rawPct: Int) {
        val clamped = StreamAudioControl.clampPercent(rawPct)
        streamVolumePct = clamped
        if (clamped > 0) lastNonZeroVolumePct = clamped
        playerState = playerState.copy(muted = clamped <= 0, volumePct = clamped)
        evalJs("window.__setStreamVolume && window.__setStreamVolume($clamped);")
    }

    fun toggleVolumeBarOrUnmute() {
        if (streamVolumePct <= 0) {
            applyStreamVolume(lastNonZeroVolumePct.coerceIn(20, StreamAudioControl.MAX_BOOST_PERCENT))
            showGradePanel = false
            showVolumeBar = true
        } else {
            val nextOpen = !showVolumeBar
            if (nextOpen) showGradePanel = false
            showVolumeBar = nextOpen
        }
    }

    fun toggleMuteQuick() {
        if (streamVolumePct > 0) {
            applyStreamVolume(0)
        } else {
            applyStreamVolume(lastNonZeroVolumePct.coerceIn(20, StreamAudioControl.MAX_BOOST_PERCENT))
        }
    }

    fun triggerCameraSnap() {
        shutterFlashActive = true
        evalJs("window.__captureSnapshot && window.__captureSnapshot();")
        scope.launch {
            delay(130)
            shutterFlashActive = false
        }
    }

    LaunchedEffect(imageGrade, webViewRef, playerState.connected) {
        val wv = webViewRef ?: return@LaunchedEffect
        wv.evaluateJavascript("window.__setImageGrade && window.__setImageGrade(${imageGrade.toJsJson()});", null)
    }

    // Re-sync chosen stream volume/boost cleanly whenever stream connects (zero extra prompts)
    LaunchedEffect(webViewRef, playerState.connected) {
        val wv = webViewRef ?: return@LaunchedEffect
        if (playerState.connected && streamVolumePct > 0) {
            wv.evaluateJavascript("window.__setStreamVolume && window.__setStreamVolume($streamVolumePct);", null)
        }
    }

    /**
     * Zero-waste tab-switch refresh:
     * - `direct_cloud`: 0 KB network & O(1) skip whenever `LocalMediaStore.dataVersion` is unchanged.
     * - `pc_server`: 0 KB network on rapid tab switches (throttled to >= 60s unless `force = true`).
     */
    suspend fun refreshLocalOnly(force: Boolean = true) = coroutineScope {
        val now = System.currentTimeMillis()
        val currentCfg = serverCfg
        val isDirect = DoorRepository.usesDirectCloud(currentCfg)
        val currentLocalVer = LocalMediaStore.dataVersion.get()
        if (!force && !DataBudgetDecisions.shouldRefreshOnTabSwitch(
                isDirectCloud = isDirect,
                alreadyLoaded = initialLocalLoaded,
                nowMs = now,
                lastRefreshMs = lastLocalRefreshAtMs,
                localDataVersion = currentLocalVer,
                lastSeenLocalVersion = lastSeenLocalDataVersion
            )
        ) {
            return@coroutineScope
        }
        lastLocalRefreshAtMs = now
        val eventsDef = async { DoorRepository.getEvents(context, currentCfg) }
        val facesDef = async { DoorRepository.getFaces(context, currentCfg) }
        val recsDef = async { DoorRepository.getRecordings(context, currentCfg) }
        val cfgDef = async { DoorRepository.getFullConfig(context, currentCfg) }
        val fetchedEvents = eventsDef.await()
        if (isDirect || fetchedEvents.isNotEmpty() || health?.ok == true || !initialLocalLoaded) {
            events = fetchedEvents
        }
        faces = facesDef.await()
        recordings = recsDef.await()
        val fc = cfgDef.await()
        fullConfigJson = fc
        schedules = DoorApiClient.parseSchedules(fc)
        if (isDirect) lastSeenLocalDataVersion = LocalMediaStore.dataVersion.get()
        initialLocalLoaded = true
    }

    // Plain non-Snapshot guard so marking initial cloud backfill complete causes 0 root recompositions!
    val didInitialCloudBackfill = remember { java.util.concurrent.atomic.AtomicBoolean(false) }

    suspend fun refreshAll(manual: Boolean = false) = coroutineScope {
        if (manual) {
            isManualRefreshing = true
            DoorRepository.clearTransientCaches()
            LocalMediaStore.invalidateRecordingsCache()
        }
        try {
            var currentCfg = serverCfg
            val nowMs = System.currentTimeMillis()
            if (DoorRepository.usesDirectCloud(currentCfg)) {
                val isCamNode = currentCfg.resolvedDeviceRole() == DeviceRole.CAMERA_NODE
                // ZERO Network Waterfall: load ALL local data immediately in parallel WITH remote Tuya Cloud health!
                val eventsDef = async { DoorRepository.getEvents(context, currentCfg) }
                val facesDef = async { DoorRepository.getFaces(context, currentCfg) }
                val recsDef = async { DoorRepository.getRecordings(context, currentCfg) }
                val cfgDef = async { DoorRepository.getFullConfig(context, currentCfg) }
                val healthDef = if (isCamNode) null else async { DoorRepository.getHealth(context, currentCfg, forceRefresh = manual) }

                events = eventsDef.await()
                faces = facesDef.await()
                recordings = recsDef.await()
                val fc = cfgDef.await()
                fullConfigJson = fc
                schedules = DoorApiClient.parseSchedules(fc)
                lastLocalRefreshAtMs = nowMs
                lastSeenLocalDataVersion = LocalMediaStore.dataVersion.get()
                initialLocalLoaded = true

                if (healthDef == null) {
                    initialHealthLoaded = true
                } else {
                val h = healthDef.await()
                health = h
                initialHealthLoaded = true
                if (h.ok) everConnected = true
                // Sync any missed doorway events from Tuya report-logs on manual refresh (await)
                // or asynchronously on first launch hydration (skipped on HOME_SERVER_CLIENT & CAMERA_NODE)
                val curRole = currentCfg.resolvedDeviceRole()
                val allowCloudBackfill = h.ok && curRole != DeviceRole.HOME_SERVER_CLIENT && curRole != DeviceRole.CAMERA_NODE
                if (allowCloudBackfill && manual) {
                    val syncedAdded = withContext(Dispatchers.IO) {
                        runCatching {
                            val creds = SecureCredentialsStore.load(context)
                            if (creds.isConfigured()) {
                                TuyaAlarmSnapshotClient.syncMissedCloudEventsSync(
                                    ctx = context,
                                    creds = creds,
                                    cfg = currentCfg,
                                    lookbackHours = 24,
                                    force = true
                                )
                            } else 0
                        }.getOrDefault(0)
                    }
                    if (syncedAdded > 0) {
                        events = DoorRepository.getEvents(context, currentCfg)
                        recordings = DoorRepository.getRecordings(context, currentCfg)
                        lastSeenLocalDataVersion = LocalMediaStore.dataVersion.get()
                    }
                } else if (allowCloudBackfill && didInitialCloudBackfill.compareAndSet(false, true)) {
                    scope.launch {
                        // Economy Mode: skip blind cold-start cloud log call on PRIMARY while Pulsar is already live
                        // (missed rings on offline->online reconnect are caught automatically by NetworkStateMonitor!)
                        val shouldCatchUpOnLaunch = !(curRole == DeviceRole.PRIMARY && TuyaPulsarClient.isConnected()) &&
                            TuyaQuotaEconomyPolicy.shouldAllowApiCall(TuyaApiCategory.LOGS, TuyaQuotaTracker.currentTier())
                        val syncedAdded = if (shouldCatchUpOnLaunch) {
                            withContext(Dispatchers.IO) {
                                runCatching {
                                    val creds = SecureCredentialsStore.load(context)
                                    if (creds.isConfigured()) {
                                        TuyaAlarmSnapshotClient.syncMissedCloudEventsSync(
                                            ctx = context,
                                            creds = creds,
                                            cfg = currentCfg,
                                            lookbackHours = 24,
                                            force = false
                                        )
                                    } else 0
                                }.getOrDefault(0)
                            }
                        } else 0
                        if (syncedAdded > 0) {
                            events = DoorRepository.getEvents(context, currentCfg)
                            recordings = DoorRepository.getRecordings(context, currentCfg)
                            lastSeenLocalDataVersion = LocalMediaStore.dataVersion.get()
                        }
                        // Lightweight 140-byte delta catch-up for Zero-Knowledge Cloud Face Sync on family devices
                        if (currentCfg.cloudFaceSyncEnabled && currentCfg.resolvedDeviceRole() != DeviceRole.PRIMARY) {
                            val (pulledOk, _) = FaceSyncManager.pullFacesFromCloud(context, currentCfg, manual = false)
                            if (pulledOk) {
                                faces = DoorRepository.getFaces(context, currentCfg)
                                lastSeenLocalDataVersion = LocalMediaStore.dataVersion.get()
                            }
                        }
                    }
                }
                }
            } else {
                var h = DoorRepository.getHealth(context, currentCfg, forceRefresh = manual)
                // Only run 254-host LAN subnet scan on explicit manual refresh — NEVER auto-scan on cold launch!
                if (!h.ok && manual) {
                    val found = DoorApiClient.discoverWorkingServerUrl(currentCfg.serverUrl)
                    if (found != null && found != currentCfg.serverUrl) {
                        currentCfg = currentCfg.copy(serverUrl = found)
                        onUpdateConfig(currentCfg)
                        h = DoorRepository.getHealth(context, currentCfg, forceRefresh = true)
                    }
                }
                health = h
                initialHealthLoaded = true
                if (h.ok) {
                    everConnected = true
                    val eventsDef = async { DoorRepository.getEvents(context, currentCfg) }
                    val facesDef = async { DoorRepository.getFaces(context, currentCfg) }
                    val recsDef = async { DoorRepository.getRecordings(context, currentCfg) }
                    val cfgDef = async { DoorRepository.getFullConfig(context, currentCfg) }
                    val fetchedEvents = eventsDef.await()
                    if (fetchedEvents.isNotEmpty() || !initialLocalLoaded) {
                        events = fetchedEvents
                    }
                    faces = facesDef.await()
                    recordings = recsDef.await()
                    val fc = cfgDef.await()
                    fullConfigJson = fc
                    schedules = DoorApiClient.parseSchedules(fc)
                    lastLocalRefreshAtMs = nowMs
                }
                initialLocalLoaded = true
            }
        } finally {
            if (manual) isManualRefreshing = false
        }
    }

    val latestCameraSessionActiveForPoll by rememberUpdatedState(
        cameraMountRequested && !playerState.idle && !sessionTerminatedByUser && !playerState.paused &&
            (playerState.connected || playerState.connecting || playerState.hasVideo)
    )
    val latestRoleForPoll by rememberUpdatedState(serverCfg.resolvedDeviceRole())
    val latestViewingRoomForPoll by rememberUpdatedState(selectedCameraIsRoom)

    // Wait for fast IO bootstrap before firing network/sync tasks; pause foreground polling strictly on ON_STOP!
    LaunchedEffect(runtimeReady, serverCfg.operationMode, serverCfg.serverUrl, serverCfg.apiToken) {
        if (!runtimeReady) return@LaunchedEffect
        NetworkStateMonitor.setListeners(
            onWifiConnected = {
                if (DoorRepository.usesDirectCloud(serverCfg)) {
                    scope.launch {
                        val (ok, _) = FaceSyncManager.syncWithPcOnLan(context, serverCfg, manual = false)
                        if (ok) faces = DoorRepository.getFaces(context, serverCfg)
                    }
                }
            },
            onNetworkChanged = { nextKind ->
                // Inform smoothly during an active stream on Wi-Fi <-> 4G handoff; NEVER auto-start when Standby!
                val activeNow = cameraMountRequested && !playerState.idle && !playerState.paused &&
                    (playerState.connected || playerState.connecting || playerState.hasVideo)
                if (activeNow && (nextKind == NetworkKind.WIFI || nextKind == NetworkKind.CELLULAR)) {
                    scope.launch {
                        toast("تغيّرت الشبكة إلى ${nextKind.arabicLabel} — جاري المحافظة على استقرار البث")
                    }
                }
            }
        )
        launch {
            if (DoorRepository.usesDirectCloud(serverCfg) && NetworkStateMonitor.isWifi(context)) {
                val (ok, _) = FaceSyncManager.syncWithPcOnLan(context, serverCfg, manual = false)
                if (ok) faces = DoorRepository.getFaces(context, serverCfg)
            }
        }
        refreshAll()
        var failStreak = 0
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val intervalMs = DataBudgetDecisions.resolveForegroundHealthPollIntervalMs(
                    isDirectCloud = DoorRepository.usesDirectCloud(serverCfg),
                    isLiveTab = activePage == AppPage.LIVE,
                    isStreamActive = latestCameraSessionActiveForPoll,
                    isForegroundStarted = true
                ) ?: break
                delay(intervalMs)
                if (latestRoleForPoll == DeviceRole.CAMERA_NODE || latestViewingRoomForPoll) continue
                val next = DoorRepository.getHealth(context, serverCfg, forceRefresh = false)
                if (next.ok) {
                    failStreak = 0
                    everConnected = true
                    health = next
                } else {
                    failStreak++
                    if (failStreak >= 2 || TuyaCloudClient.isQuotaExhaustedNow()) health = next
                }
            }
        }
    }

    // Periodic lightweight Night Watch start/end transition watcher — paused automatically when app is backgrounded!
    LaunchedEffect(runtimeReady, serverCfg.alertsEnabled, serverCfg.notifyNightWatch) {
        if (!runtimeReady || !serverCfg.alertsEnabled || !serverCfg.notifyNightWatch) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                withContext(Dispatchers.IO) {
                    NightWatchTransitionTracker.checkAndNotify(
                        context,
                        fullConfigJson?.optJSONObject("suspicious_rules")
                    )
                }
                delay(60_000L)
            }
        }
    }

    // Open full-screen DoorbellCallActivity cleanly whenever a ring arrives while MainActivity is RESUMED
    // (100% BAL-safe since app is actively foregrounded; uses FLAG_ACTIVITY_NEW_TASK so DoorbellCallActivity's
    // finishAndRemoveTask() NEVER closes MainActivity's task, and single-launch claims prevent races!)
    val latestDoorbellFullScreenEnabled by rememberUpdatedState(serverCfg.doorbellFullScreenEnabled)
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            DoorbellCallCoordinator.state.collect { st ->
                if (st is DoorbellCallState.Ringing &&
                    st.callId.isNotBlank() &&
                    (latestDoorbellFullScreenEnabled || st.isSimulated) &&
                    DoorbellCallCoordinator.claimCallActivityLaunch(st.callId)
                ) {
                    val callIntent = Intent(context, DoorbellCallActivity::class.java).apply {
                        action = IntentSecurityPolicy.ACTION_SHOW_DOORBELL_CALL
                        putExtra(NotificationChannelIds.EXTRA_DOORBELL_CALL_ID, st.callId)
                        addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                Intent.FLAG_ACTIVITY_NO_USER_ACTION
                        )
                    }
                    runCatching { context.startActivity(callIntent) }
                }
            }
        }
    }

    // Reconnect catch-up while app is open: after >= 45s offline, fetch any missed doorbell rings & visitors once!
    val latestServerCfg by rememberUpdatedState(serverCfg)
    DisposableEffect(runtimeReady) {
        if (!runtimeReady) {
            onDispose {}
        } else {
            val listener: (Long, NetworkKind) -> Unit = { offlineMs, _ ->
                if (offlineMs >= TuyaQuotaEconomyPolicy.OFFLINE_RECONNECT_MIN_GAP_MS) {
                    val cfgNow = latestServerCfg
                    val r = cfgNow.resolvedDeviceRole()
                    if (DoorRepository.usesDirectCloud(cfgNow) && r != DeviceRole.CAMERA_NODE && r != DeviceRole.HOME_SERVER_CLIENT) {
                        scope.launch {
                            val synced = withContext(Dispatchers.IO) {
                                runCatching {
                                    val creds = SecureCredentialsStore.load(context)
                                    if (creds.isConfigured() && !TuyaCloudClient.isQuotaExhaustedNow(creds)) {
                                        TuyaAlarmSnapshotClient.syncMissedCloudEventsSync(
                                            ctx = context,
                                            creds = creds,
                                            cfg = cfgNow,
                                            lookbackHours = 12,
                                            force = false
                                        )
                                    } else 0
                                }.getOrDefault(0)
                            }
                            if (synced > 0) {
                                refreshLocalOnly(force = true)
                            }
                        }
                    }
                }
            }
            NetworkStateMonitor.addReconnectListener(listener)
            onDispose { NetworkStateMonitor.removeReconnectListener(listener) }
        }
    }

    // Consume notification deep-link target (opens exact tab + security/settings sub-tab cleanly)
    LaunchedEffect(externalNavTarget, externalEventsCategory, runtimeReady) {
        if (!runtimeReady) return@LaunchedEffect
        val pendingEvCat = externalEventsCategory
        if (pendingEvCat != null) {
            requestedEventsCategory = pendingEvCat
            onClearExternalEventsCategory()
        }
        val (targetPage, secTab, setTab) = externalNavTarget ?: return@LaunchedEffect
        if (secTab != null) activeSecurityTab = secTab
        if (setTab != null) requestedSettingsTab = setTab
        if (targetPage != activePage) {
            visitedPages[targetPage] = true
            programmaticTargetPage = targetPage.ordinal
            activePage = targetPage
            scope.launch {
                pagerState.scrollToPage(targetPage.ordinal)
                programmaticTargetPage = null
            }
        }
        if (targetPage != AppPage.LIVE) {
            scope.launch { refreshLocalOnly(force = true) }
        }
        onClearExternalNavTarget()
    }

    // Pause on-device AI frame tapping whenever user is off the Live page, viewing a Person Profile, or viewing a media preview
    // Uses snapshotFlow so activePage changes NEVER recompose SmartDoorCamRoot!
    LaunchedEffect(webViewRef) {
        snapshotFlow {
            (activePage != AppPage.LIVE) || (mediaPreviewState.value != null) || (selectedProfileFaceIdState.value != null)
        }.distinctUntilChanged().collect { shouldPauseAi ->
            webViewRef?.evaluateJavascript(
                "window.__setAiTapPaused && window.__setAiTapPaused($shouldPauseAi);",
                null
            )
        }
    }

    // Pause live WebRTC video decode cleanly if user lingers off Live tab > 30s (ONLY if camera was genuinely active!)
    var pausedByOffTab by remember { mutableStateOf(false) }
    val latestWebViewRef by rememberUpdatedState(webViewRef)
    var credsCheckTick by remember { mutableStateOf(0) }
    var webViewRecoveryTick by remember { mutableStateOf(0) }
    var webViewWarmupReady by remember { mutableStateOf(false) }
    var webViewUnavailableReason by remember { mutableStateOf<String?>(null) }
    var lastRendererCrashAtMs by remember { mutableStateOf(0L) }
    var recentRendererCrashCount by remember { mutableStateOf(0) }
    val recoveringWebViewRef = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    var pausedByLifecycle by remember { mutableStateOf(false) }
    var suppressLifecyclePauseUntilMs by remember { mutableStateOf(0L) }

    val micPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        suppressLifecyclePauseUntilMs = 0L
        if (granted) {
            evalJs("window.__toggleTalk && window.__toggleTalk();")
        } else {
            toast("يلزم منح صلاحية المايكروفون للتحدث عبر الكاميرا")
        }
    }

    fun triggerTalkSafely() {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            evalJs("window.__toggleTalk && window.__toggleTalk();")
        } else {
            // Prevent manufacturer ROMs from pausing the live stream while OS permission popup is shown
            suppressLifecyclePauseUntilMs = System.currentTimeMillis() + 8000L
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    // Live authoritative recording state (uses real-time aiRecordingActive in standalone mode — NEVER stale 60s health!)
    val isLiveRecordingActive = playerState.recording || (if (isStandalone) aiRecordingActive else health?.recordingActive == true)

    // Unified, race-free manual video record toggle with direct native stop safety net so timer NEVER sticks & file ALWAYS saves!
    fun triggerManualRecordToggle() {
        val currentlyRec = playerState.recording || (if (isStandalone) aiRecordingActive else health?.recordingActive == true)
        if (currentlyRec) {
            manualStopSuppressRecUntilMs = System.currentTimeMillis() + 1500L
            evalJs("window.__stopManualRecord && window.__stopManualRecord();")
            playerState = playerState.copy(recording = false, recSec = 0)
            health?.let { h -> if (h.recordingActive) health = h.copy(recordingActive = false) }
            if (DoorRepository.usesLocalBridgeForPlayer(latestServerCfg)) {
                scope.launch {
                    delay(700L)
                    if (OnDeviceVisionEngine.isRecordingActive()) {
                        val res = withContext(Dispatchers.IO) { OnDeviceVisionEngine.stopManualRecording(context) }
                        playerState = playerState.copy(recording = false, recSec = 0)
                        val fname = res.optString("filename", "")
                        val szKb = (res.optLong("size_bytes", 0L) / 1024L).coerceAtLeast(1L)
                        if (res.optBoolean("ok", false) && fname.isNotBlank() && fname != "null") {
                            toast("تم حفظ الفيديو بنجاح ($szKb KB)")
                        } else {
                            toast(res.optString("error", "").ifBlank { "تم إيقاف التسجيل" })
                        }
                        if (timelineFilter == "photo") timelineFilter = "all"
                        val cfgNow = latestServerCfg
                        recordings = DoorRepository.getRecordings(context, cfgNow)
                        events = DoorRepository.getEvents(context, cfgNow)
                    }
                }
            }
        } else {
            manualStopSuppressRecUntilMs = 0L
            evalJs("window.__startManualRecord && window.__startManualRecord();")
        }
    }

    var rootOrigin by remember { mutableStateOf(Offset.Zero) }
    var rootSize by remember { mutableStateOf(IntSize.Zero) }
    var videoSlotRect by remember { mutableStateOf<IntRect?>(null) }

    val fsProgressState = animateFloatAsState(
        targetValue = if (isFullscreen) 1f else 0f,
        animationSpec = AppMotion.defaultSpatial(),
        label = "fullscreen_glide"
    )
    val fsOverlayAlphaState = animateFloatAsState(
        targetValue = if (isFullscreen) 1f else 0f,
        animationSpec = AppMotion.defaultEffects(),
        label = "fullscreen_overlay_alpha"
    )
    val inFullscreenSurface by remember {
        derivedStateOf {
            isFullscreen || fsProgressState.value > 0.001f || fsOverlayAlphaState.value > 0.001f
        }
    }

    // Real landscape orientation toggle in fullscreen WITHOUT Activity recreation or camera reconnect!
    val hostActivity = context as? ComponentActivity
    LaunchedEffect(isFullscreen, roomCameraFullscreen, isLandscapeFullscreen) {
        val act = hostActivity ?: return@LaunchedEffect
        val anyFs = isFullscreen || roomCameraFullscreen
        val targetOrientation = if (anyFs && isLandscapeFullscreen) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        if (act.requestedOrientation != targetOrientation) {
            act.requestedOrientation = targetOrientation
        }
        val ctrl = WindowInsetsControllerCompat(act.window, act.window.decorView)
        if (anyFs) {
            ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            ctrl.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            ctrl.show(WindowInsetsCompat.Type.systemBars())
        }
        if (!anyFs) {
            isLandscapeFullscreen = false
            resetFullscreenZoom(animate = true)
        }
    }
    DisposableEffect(hostActivity) {
        onDispose {
            hostActivity?.let { act ->
                act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                WindowInsetsControllerCompat(act.window, act.window.decorView).show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    fun clampFsPan(px: Float, py: Float, scale: Float, w: Float, h: Float): Offset {
        if (scale <= 1.005f || w <= 1f || h <= 1f) return Offset.Zero
        val videoAspect = 16f / 9f
        val renderedW = min(w, h * videoAspect)
        val renderedH = renderedW / videoAspect
        val maxX = ((renderedW * scale - min(w, renderedW)).coerceAtLeast(0f)) / 2f
        val maxY = ((renderedH * scale - min(h, renderedH)).coerceAtLeast(0f)) / 2f
        return Offset(px.coerceIn(-maxX, maxX), py.coerceIn(-maxY, maxY))
    }

    val isSharedPcMode = serverCfg.operationMode != "direct_cloud" && serverCfg.connectionMode == "shared_pc"
    val playerModeParam = if (isSharedPcMode) "mjpeg" else "webrtc"
    val (playerBaseUrl, playerToken) = remember(
        runtimeReady, serverCfg.operationMode, serverCfg.connectionMode, serverCfg.serverUrl, serverCfg.apiToken
    ) {
        if (!runtimeReady) "" to ""
        else DoorRepository.playerEndpointAndToken(context, serverCfg)
    }
    val useLocalAiTap = DoorRepository.usesLocalBridgeForPlayer(serverCfg) && serverCfg.onDeviceAiEnabled
    val playerKey = "$playerBaseUrl|$playerModeParam|$playerToken|$useLocalAiTap|$webViewRecoveryTick"

    // Uses O(1) RAM-cached credentials — NEVER triggers Keystore Binder IPC during Compose composition!
    val credsConfigured = remember(runtimeReady, credsCheckTick, serverCfg.operationMode, health?.ok) {
        if (!runtimeReady) false
        else SecureCredentialsStore.peekCachedCredentials()?.isConfigured() == true
    }
    val canConfigurePlayer = runtimeReady && !mobilePlayerTemplate.isNullOrEmpty() && playerBaseUrl.isNotBlank() && if (DoorRepository.usesLocalBridgeForPlayer(serverCfg)) {
        credsConfigured
    } else {
        everConnected || health?.ok == true
    }
    // Lazy Chromium WebView mount: 0 WebViews allocated on cold start until user explicitly taps "تشغيل الكاميرا"!
    val canStartPlayer = cameraMountRequested && canConfigurePlayer && videoSlotRect != null

    // Off-main-thread WebView provider gate (webview-startup-off-the-main-thread):
    // Keeps cold start 100% free of android.webkit calls and catches broken/missing WebView providers
    // before AndroidView ever constructs WebView(ctx) on the Main Thread.
    LaunchedEffect(canStartPlayer, webViewRecoveryTick) {
        if (!canStartPlayer) {
            webViewUnavailableReason = null
            recentRendererCrashCount = 0
            lastRendererCrashAtMs = 0L
            return@LaunchedEffect
        }
        if (webViewUnavailableReason != null) return@LaunchedEffect
        if (webViewWarmupReady) return@LaunchedEffect
        val appCtx = context.applicationContext
        val warmupErr = withContext(Dispatchers.IO) {
            try {
                val pkg = WebView.getCurrentWebViewPackage()
                if (pkg == null) {
                    "محرك عرض الفيديو (WebView) غير متوفر أو قيد التحديث على هذا الجهاز"
                } else {
                    // Warm provider metadata off Main Thread; guarded so broken providers never crash a worker thread
                    WebSettings.getDefaultUserAgent(appCtx)
                    null
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (_: Throwable) {
                "تعذر تهيئة مشغل الفيديو على هذا الجهاز — يرجى تحديث Android System WebView"
            }
        }
        if (warmupErr != null) {
            isFullscreen = false
            playerState = MobilePlayerState(idle = true, statusText = "مشغل الفيديو غير متوفر")
            webViewUnavailableReason = warmupErr
        } else {
            webViewWarmupReady = true
        }
    }

    fun guardIfCameraRebooting(): Boolean {
        val st = CameraRebootController.state.value
        if (!st.isRebooting) return false
        CameraRebootController.notifyUserTriedConnect()
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        toast(CameraRebootMath.formatBlockingConnectMessage(st.sending, st.remainingSec))
        return true
    }

    LaunchedEffect(rebootCompletionTick) {
        if (rebootCompletionTick > handledRebootCompletionTick) {
            handledRebootCompletionTick = rebootCompletionTick
            lastFlushCompletedAtMs = 0L
            if (rebootAutoReconnect) {
                evalJs("window.__reconnectAfterFlush && window.__reconnectAfterFlush();")
            }
            refreshAll()
            toast("عادت الكاميرا للعمل — يمكنك تشغيل البث الآن")
        }
    }

    fun startCameraNow() {
        if (guardIfCameraRebooting()) return
        sessionTerminatedByUser = false
        val proceed: () -> Unit = {
            if (!cameraMountRequested) {
                cameraMountRequested = true
                playerState = playerState.copy(
                    idle = false,
                    connecting = true,
                    paused = false,
                    connectStage = 1,
                    statusText = "تجهيز الاتصال...",
                    subText = "بدء مشغل الكاميرا"
                )
            } else {
                evalJs("window.__startCameraNow && window.__startCameraNow();")
            }
        }
        val cooldownGapMs = HeadlessBurstCoordinator.remainingPostBurstCooldownMs(750L)
        if (HeadlessBurstCoordinator.isBurstActive() || cooldownGapMs > 0L) {
            HeadlessBurstCoordinator.setForegroundLiveActive(true)
            playerState = playerState.copy(
                idle = false,
                connecting = true,
                paused = false,
                connectStage = 1,
                statusText = "تحرير جلسة الفحص الخلفي...",
                subText = "تسليم الكاميرا للبث المباشر"
            )
            scope.launch {
                withContext(Dispatchers.IO) {
                    if (HeadlessBurstCoordinator.isBurstActive()) {
                        HeadlessBurstCoordinator.preemptForForegroundSync(1_500L)
                    }
                    val postGap = HeadlessBurstCoordinator.remainingPostBurstCooldownMs(750L)
                    if (postGap > 0L) delay(postGap)
                }
                proceed()
            }
        } else {
            proceed()
        }
    }

    // Consume verified incoming doorbell call "Answer" handoff strictly AFTER App Lock is unlocked!
    LaunchedEffect(externalAnswerCallId, runtimeReady, appIsLocked) {
        val answeredId = externalAnswerCallId ?: return@LaunchedEffect
        if (appIsLocked) {
            // Stop ringing & preempt burst right away, but NEVER open Live Camera behind AppLockOverlay!
            DoorbellCallCoordinator.silencePendingUnlock(context.applicationContext, answeredId)
            return@LaunchedEffect
        }
        if (!runtimeReady) return@LaunchedEffect
        val resolution = DoorbellCallCoordinator.consumeAnsweredLiveStart(context.applicationContext, answeredId)
        onClearExternalAnswerCallId()
        when (resolution) {
            DoorbellAnswerResolution.START_LIVE_CAMERA -> {
                if (activePage != AppPage.LIVE) {
                    programmaticTargetPage = AppPage.LIVE.ordinal
                    activePage = AppPage.LIVE
                    scope.launch {
                        pagerState.scrollToPage(AppPage.LIVE.ordinal)
                        programmaticTargetPage = null
                    }
                }
                // Privacy-by-default: guarantee two-way microphone is strictly OFF upon answering!
                if (playerState.talking) {
                    evalJs("if (typeof talking !== 'undefined' && talking && window.__toggleTalk) window.__toggleTalk();")
                }
                playerState = playerState.copy(talking = false)
                doorbellAnsweredSession = true
                startCameraNow()
                toast("تم الرد على الجرس — المايك مغلق افتراضياً")
            }
            DoorbellAnswerResolution.SIMULATED_STANDBY_ONLY -> {
                if (activePage != AppPage.LIVE) {
                    programmaticTargetPage = AppPage.LIVE.ordinal
                    activePage = AppPage.LIVE
                    scope.launch {
                        pagerState.scrollToPage(AppPage.LIVE.ordinal)
                        programmaticTargetPage = null
                    }
                }
                playerState = playerState.copy(talking = false)
                doorbellAnsweredSession = false
                toast("تم الرد (معاينة) — المايك مغلق والكاميرا متوقفة بأمان")
            }
            DoorbellAnswerResolution.IGNORED_UNKNOWN_CALL -> Unit
        }
    }

    val isCameraSessionActive = canStartPlayer && !playerState.idle && !sessionTerminatedByUser && !playerState.paused && (
        playerState.connected ||
        playerState.connecting ||
        playerState.hasVideo ||
        TuyaWebRtcMqttManager.hasActiveSession()
    )

    // Automatically clear user-terminated flag if user manually reconnects/plays the camera again
    LaunchedEffect(playerState.connected, playerState.connecting, playerState.hasVideo) {
        if ((playerState.connected || playerState.connecting || playerState.hasVideo) && !playerState.paused) {
            sessionTerminatedByUser = false
        }
    }

    LaunchedEffect(isCameraSessionActive) {
        if (!isCameraSessionActive && doorbellAnsweredSession) {
            doorbellAnsweredSession = false
        }
    }

    fun executeTabNavigation(
        page: AppPage,
        settingsTab: SettingsTab? = null,
        recordingsFilter: String? = null
    ) {
        if (settingsTab != null) requestedSettingsTab = settingsTab
        if (recordingsFilter != null) requestedRecordingsFilter = recordingsFilter
        if (visitedPages[page] != true) visitedPages[page] = true
        activePage = page
        if (page != AppPage.LIVE) scope.launch { refreshLocalOnly(force = false) }
        val targetIdx = page.ordinal
        val curIdx = pagerState.currentPage
        if (curIdx != targetIdx || pagerState.isScrollInProgress) {
            programmaticTargetPage = targetIdx
            val smoothNeighbor = SessionLifecyclePolicy.shouldAnimateTabJump(curIdx, targetIdx)
            scope.launch {
                try {
                    if (smoothNeighbor) {
                        pagerState.animateScrollToPage(
                            page = targetIdx,
                            animationSpec = AppMotion.defaultSpatial(latestMotionScheme)
                        )
                    } else {
                        // Direct jump for non-adjacent tabs avoids composing heavy intermediate pages!
                        pagerState.scrollToPage(targetIdx)
                    }
                } finally {
                    if (programmaticTargetPage == targetIdx) programmaticTargetPage = null
                }
            }
        }
    }

    // Lazy-once tab hydration when user begins swiping toward an unvisited neighbor tab
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.targetPage }.collect { targetIdx ->
            AppPage.entries.getOrNull(targetIdx)?.let { target ->
                if (visitedPages[target] != true) visitedPages[target] = true
            }
        }
    }

    // Keep activePage synced when user swipes horizontally between tabs via HorizontalPager
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }.collect { settled ->
            if (programmaticTargetPage != null) return@collect
            val target = AppPage.entries.getOrNull(settled) ?: return@collect
            if (visitedPages[target] != true) visitedPages[target] = true
            if (target != activePage) {
                activePage = target
                if (target != AppPage.LIVE) scope.launch { refreshLocalOnly(force = false) }
            }
        }
    }

    fun requestNavigateToPage(
        page: AppPage,
        settingsTab: SettingsTab? = null,
        recordingsFilter: String? = null
    ) {
        if (page == activePage && settingsTab == null && recordingsFilter == null) return
        val decision = SessionLifecyclePolicy.decideTabSwitch(
            fromIsLive = activePage == AppPage.LIVE,
            targetIsLive = page == AppPage.LIVE,
            isSessionActive = isCameraSessionActive,
            keepSessionAlive = keepSessionAlive
        )
        if (decision == SessionTransitionDecision.SHOW_FLOATING_PROMPT) {
            pendingSessionPrompt = PendingSessionAction.SwitchTab(page, settingsTab, recordingsFilter)
        } else {
            executeTabNavigation(page, settingsTab, recordingsFilter)
        }
    }

    fun requestAppExit() {
        val decision = SessionLifecyclePolicy.decideAppExit(isSessionActive = isCameraSessionActive)
        if (decision == SessionTransitionDecision.SHOW_FLOATING_PROMPT) {
            pendingSessionPrompt = PendingSessionAction.ExitApp
        } else {
            hostActivity?.finish()
        }
    }
    SideEffect {
        backNavRefs.requestAppExit = ::requestAppExit
        backNavRefs.navigateToLive = { executeTabNavigation(AppPage.LIVE) }
    }

    fun terminateSessionImmediately(onFinished: (() -> Unit)? = null) {
        if (terminatingSession) return
        terminatingSession = true
        pausedByOffTab = false
        pausedByLifecycle = false
        keepSessionAlive = false
        sessionTerminatedByUser = true
        doorbellAnsweredSession = false
        pendingSessionPrompt = null
        isFullscreen = false
        evalJs("window.__terminateSessionNow && window.__terminateSessionNow(true);")
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    runCatching { OnDeviceVisionEngine.onStreamStopped() }
                }
                DoorRepository.terminateActiveSession(context, latestServerCfg, forceDisconnect = true)
            } finally {
                // Fully unmount WebView and restore Standby state (including mic muted = false!) to guarantee 0 background usage!
                cameraMountRequested = false
                playerState = MobilePlayerState(
                    idle = true,
                    paused = true,
                    talking = false,
                    statusText = "الكاميرا متوقفة بأمان",
                    qualityLabel = "متوقفة"
                )
                terminatingSession = false
            }
            onFinished?.invoke()
        }
    }

    fun triggerInstantFlush() {
        if (guardIfCameraRebooting()) return
        if (flushingSession) return
        flushingSession = true
        keepSessionAlive = false
        sessionTerminatedByUser = false
        flushStepText = "جاري تجهيز اتصال جديد..."
        evalJs("window.__prepareForFlush && window.__prepareForFlush();")
        scope.launch {
            try {
                val res = DoorRepository.instantFlushSessions(context, latestServerCfg) { stepMsg ->
                    mainHandler.post { flushStepText = stepMsg }
                }
                flushStepText = res.message
                lastFlushCompletedAtMs = System.currentTimeMillis()
                lastFlushBasicPrivateSupported = res.basicPrivateSupported
                scope.launch {
                    snackbarHostState.currentSnackbarData?.dismiss()
                    snackbarHostState.showSnackbar(res.message, duration = SnackbarDuration.Short)
                }
                if (res.ok && res.settleDelayMs > 0L) {
                    delay(res.settleDelayMs)
                    evalJs("window.__reconnectAfterFlush && window.__reconnectAfterFlush();")
                    refreshLocalOnly()
                }
            } finally {
                flushingSession = false
                flushStepText = ""
            }
        }
    }

    fun confirmSessionTerminate() {
        val action = pendingSessionPrompt ?: return
        pendingSessionPrompt = null
        terminateSessionImmediately {
            when (action) {
                is PendingSessionAction.SwitchTab -> {
                    toast("تم إنهاء جلسة الكاميرا فوراً")
                    executeTabNavigation(action.targetPage, action.targetSettingsTab, action.targetRecordingsFilter)
                }
                is PendingSessionAction.ExitApp -> {
                    scope.launch {
                        delay(180)
                        hostActivity?.finishAndRemoveTask() ?: hostActivity?.finish()
                    }
                }
            }
        }
    }

    fun confirmSessionKeepAlive() {
        val action = pendingSessionPrompt ?: return
        pendingSessionPrompt = null
        keepSessionAlive = true
        sessionTerminatedByUser = false
        when (action) {
            is PendingSessionAction.SwitchTab -> {
                toast("تم إبقاء جلسة الكاميرا مفتوحة")
                executeTabNavigation(action.targetPage, action.targetSettingsTab, action.targetRecordingsFilter)
            }
            is PendingSessionAction.ExitApp -> {
                toast("تم إبقاء الكاميرا مفتوحة في الخلفية")
                scope.launch {
                    delay(180)
                    hostActivity?.moveTaskToBack(true)
                }
            }
        }
    }

    val latestKeepSessionAlive by rememberUpdatedState(keepSessionAlive)
    val latestSessionTerminatedByUser by rememberUpdatedState(sessionTerminatedByUser)
    val latestCameraSessionActive by rememberUpdatedState(isCameraSessionActive)

    // Keep On-Device AI & WebView player synced with Power-Saving Mode & TURN Relay preferences
    LaunchedEffect(serverCfg.powerSaveMode, serverCfg.preferTurnRelay) {
        OnDeviceVisionEngine.setPowerSaveMode(serverCfg.powerSaveMode)
        evalJs("window.__setPowerSave && window.__setPowerSave(${serverCfg.powerSaveMode});")
        evalJs("window.__setPreferRelay && window.__setPreferRelay(${serverCfg.preferTurnRelay});")
    }

    // Unattended Live Session Auto-Disconnect (hardware thermal & battery protection when user leaves stream open)
    LaunchedEffect(isCameraSessionActive, serverCfg.autoDisconnectMinutes) {
        val mins = serverCfg.autoDisconnectMinutes
        if (!isCameraSessionActive || mins <= 0) return@LaunchedEffect
        val totalMs = mins.toLong() * 60_000L
        val warnLeadMs = 30_000L
        if (totalMs > warnLeadMs) {
            delay(totalMs - warnLeadMs)
            toast("سيتم إيقاف البث تلقائياً بعد 30 ثانية لحماية الكاميرا")
            delay(warnLeadMs)
        } else {
            delay(totalMs)
        }
        if (latestCameraSessionActive) {
            terminateSessionImmediately {
                toast("تم إيقاف جلسة الكاميرا تلقائياً لحماية الجهاز والبطارية")
            }
        }
    }
    val latestPlayerPaused by rememberUpdatedState(playerState.paused)

    // Strict off-tab guard: NEVER marks pausedByOffTab or auto-resumes unless camera was genuinely active!
    // Uses snapshotFlow + collectLatest so activePage changes NEVER recompose SmartDoorCamRoot!
    LaunchedEffect(webViewRef) {
        val wv = webViewRef ?: return@LaunchedEffect
        snapshotFlow { activePage == AppPage.LIVE }.distinctUntilChanged().collectLatest { isLive ->
            if (isLive) {
                if (pausedByOffTab) {
                    pausedByOffTab = false
                    if (!latestSessionTerminatedByUser && cameraMountRequested && !CameraRebootController.isRebootingNow()) {
                        wv.evaluateJavascript("window.__resumeStream && window.__resumeStream();", null)
                    }
                }
            } else {
                delay(30_000L)
                if (latestCameraSessionActive &&
                    !latestSessionTerminatedByUser &&
                    !latestPlayerPaused &&
                    !playerState.recording &&
                    !OnDeviceVisionEngine.isRecordingActive()
                ) {
                    pausedByOffTab = true
                    wv.evaluateJavascript("window.__pauseStream && window.__pauseStream();", null)
                }
            }
        }
    }

    // Lifecycle sync: respects user's Keep Session Alive choice on ON_STOP; otherwise frees camera hardware immediately
    // and returns cleanly to Safe Standby so returning to the app NEVER silently wakes the camera!
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    val mode = SessionLifecyclePolicy.decideBackgroundStop(
                        isSessionActive = latestCameraSessionActive,
                        keepSessionAlive = latestKeepSessionAlive,
                        suppressUntilMs = suppressLifecyclePauseUntilMs,
                        nowMs = System.currentTimeMillis()
                    )
                    if (mode == SessionCloseMode.IMMEDIATE_DISCONNECT) {
                        pausedByLifecycle = false
                        pausedByOffTab = false
                        sessionTerminatedByUser = true
                        latestWebViewRef?.evaluateJavascript("window.__pauseStream && window.__pauseStream(true);", null)
                        cameraMountRequested = false
                        playerState = MobilePlayerState(
                            idle = true,
                            paused = true,
                            statusText = "الكاميرا متوقفة بأمان",
                            qualityLabel = "متوقفة"
                        )
                        val cfgSnap = latestServerCfg
                        scope.launch {
                            withContext(Dispatchers.IO) { runCatching { OnDeviceVisionEngine.onStreamStopped() } }
                            DoorRepository.terminateActiveSession(context, cfgSnap, forceDisconnect = true)
                        }
                    }
                }
                Lifecycle.Event.ON_START -> {
                    pausedByLifecycle = false
                    if (!CameraRebootController.isRebootingNow() && latestKeepSessionAlive && cameraMountRequested) {
                        latestWebViewRef?.evaluateJavascript("window.__ensurePlaying && window.__ensurePlaying();", null)
                    }
                    if (runtimeReady && (activePage != AppPage.LIVE || events.isEmpty())) {
                        scope.launch { refreshLocalOnly(force = events.isEmpty()) }
                    }
                }
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        containerColor = p.bg
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clipToBounds()
                .background(p.bg)
                .onGloballyPositioned {
                    rootOrigin = it.positionInRoot()
                    if (it.size.width > 0 && it.size.height > 0) rootSize = it.size
                }
        ) {
            // Strict geometric visibility of Page 0 (LIVE) derived with ZERO per-frame root recomposition!
            val isRtlLayout = LocalLayoutDirection.current == LayoutDirection.Rtl
            val livePageOnScreen by remember {
                derivedStateOf {
                    SessionLifecyclePolicy.isLivePageOnScreen(
                        currentPage = pagerState.currentPage,
                        currentPageOffsetFraction = pagerState.currentPageOffsetFraction
                    )
                }
            }
            val hasLiveSlot = livePageOnScreen && videoSlotRect != null && canStartPlayer &&
                !selectedCameraIsRoom && serverCfg.resolvedDeviceRole() != DeviceRole.CAMERA_NODE
            if (hasLiveSlot) {
                val r = videoSlotRect!!
                val relX = (r.left - rootOrigin.x).roundToInt()
                val relY = (r.top - rootOrigin.y).roundToInt()
                val wDp = with(density) { r.width.toDp() }
                val hDp = with(density) { r.height.toDp() }
                Box(
                    modifier = Modifier
                        .align(AbsoluteAlignment.TopLeft)
                        .absoluteOffset { IntOffset(relX, relY) }
                        .size(wDp, hDp)
                        .graphicsLayer {
                            val pw = contentAreaWidthPx.toFloat().coerceAtLeast(rootSize.width.toFloat())
                            translationX = SessionLifecyclePolicy.computeLivePageSwipeShiftPx(
                                currentPage = pagerState.currentPage,
                                currentPageOffsetFraction = pagerState.currentPageOffsetFraction,
                                pagerWidthPx = pw,
                                isRtl = isRtlLayout
                            )
                        }
                        .clip(RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp))
                        .background(Color(0xFF07090C))
                        .zIndex(0.5f)
                )
            }

            // Smooth animated black backdrop scrim during fullscreen enter/exit (ZERO flicker, draw-phase effects-damped!)
            if (inFullscreenSurface) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .drawBehind {
                            drawRect(Color.Black.copy(alpha = fsOverlayAlphaState.value.coerceIn(0f, 1f)))
                        }
                        .zIndex(9f)
                )
            }

            // ==================== LAYER 1: SINGLE PERMANENT ZERO-RESIZE ROOT WEBVIEW ====================
            // Mounted ONCE at exact 16:9 card bounds with ONE unified Modifier chain — NEVER reparented,
            // NEVER detached, NEVER resized across fullscreen enter/exit, landscape rotation, zoom, or tab switching!
            // Eliminates Chromium viewport reallocation & opaque letterbox black flash on minimize completely.
            val slot = videoSlotRect
            val wvRelX = if (slot != null) (slot.left - rootOrigin.x).roundToInt() else 0
            val wvRelY = if (slot != null) (slot.top - rootOrigin.y).roundToInt() else 0
            val wvW = if (slot != null) with(density) { slot.width.toDp() } else 320.dp
            val wvH = if (slot != null) with(density) { slot.height.toDp() } else 180.dp

            val rw = rootSize.width.toFloat().coerceAtLeast(1f)
            val rh = rootSize.height.toFloat().coerceAtLeast(1f)
            val slotW = (slot?.width ?: 320).toFloat().coerceAtLeast(1f)
            val slotH = (slot?.height ?: 180).toFloat().coerceAtLeast(1f)
            val slotCenterX = if (slot != null) slot.left + slotW / 2f else rootOrigin.x + rw / 2f
            val slotCenterY = if (slot != null) slot.top + slotH / 2f else rootOrigin.y + rh / 2f
            val screenCenterX = rootOrigin.x + rw / 2f
            val screenCenterY = rootOrigin.y + rh / 2f

            val fullScale = min(rw / slotW, rh / slotH).coerceIn(0.5f, 4f)
            val targetZ = when {
                inFullscreenSurface -> 10f
                hasLiveSlot -> 1f
                else -> 0f
            }

            val webViewLayerMod = Modifier
                .align(AbsoluteAlignment.TopLeft)
                .absoluteOffset { IntOffset(wvRelX, wvRelY) }
                .size(wvW, wvH)
                .graphicsLayer {
                    val fp = fsProgressState.value.coerceIn(0f, 1f)
                    val z = zoomAnim.value.coerceAtLeast(1f)
                    val curScale = if (inFullscreenSurface) {
                        (1f + (fullScale - 1f) * fp) * z
                    } else 1f
                    scaleX = curScale
                    scaleY = curScale
                    val pw = contentAreaWidthPx.toFloat().coerceAtLeast(rootSize.width.toFloat())
                    val swipeShiftX = if (!inFullscreenSurface) {
                        SessionLifecyclePolicy.computeLivePageSwipeShiftPx(
                            currentPage = pagerState.currentPage,
                            currentPageOffsetFraction = pagerState.currentPageOffsetFraction,
                            pagerWidthPx = pw,
                            isRtl = isRtlLayout
                        )
                    } else 0f
                    translationX = if (inFullscreenSurface) {
                        (screenCenterX - slotCenterX) * fp + panXAnim.value * fp
                    } else swipeShiftX
                    translationY = if (inFullscreenSurface) {
                        (screenCenterY - slotCenterY) * fp + panYAnim.value * fp
                    } else 0f
                    clip = !inFullscreenSurface
                }
                .zIndex(targetZ)

            Box(modifier = webViewLayerMod, contentAlignment = Alignment.Center) {
                if (canStartPlayer && webViewUnavailableReason == null && webViewWarmupReady) {
                    key(playerKey) {
                        AndroidView(
                            factory = { ctx ->
                                createSafeWebViewOrFallback(
                                    ctx = ctx,
                                    onFailed = { errMsg ->
                                        mainHandler.post {
                                            webViewRef = null
                                            isFullscreen = false
                                            playerState = MobilePlayerState(idle = true, statusText = "مشغل الفيديو غير متوفر")
                                            webViewUnavailableReason = errMsg
                                        }
                                    }
                                ) {
                                    layoutParams = ViewGroup.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.MATCH_PARENT
                                    )
                                    keepScreenOn = true
                                    isFocusable = false
                                    isFocusableInTouchMode = false
                                    isVerticalScrollBarEnabled = false
                                    isHorizontalScrollBarEnabled = false
                                    // Opaque dark hardware surface prevents Chromium 126+ transparent-FBO blackouts on real Android phones!
                                    setBackgroundColor(android.graphics.Color.parseColor("#07090C"))
                                    settings.javaScriptEnabled = true
                                    settings.mediaPlaybackRequiresUserGesture = false
                                    settings.domStorageEnabled = false
                                    settings.allowFileAccess = false
                                    settings.allowContentAccess = false
                                    @Suppress("DEPRECATION")
                                    settings.allowFileAccessFromFileURLs = false
                                    @Suppress("DEPRECATION")
                                    settings.allowUniversalAccessFromFileURLs = false
                                    @Suppress("DEPRECATION")
                                    settings.setGeolocationEnabled(false)
                                    settings.setSupportMultipleWindows(false)
                                    settings.javaScriptCanOpenWindowsAutomatically = false
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                        settings.safeBrowsingEnabled = true
                                    }
                                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                    settings.cacheMode = WebSettings.LOAD_NO_CACHE
                                    val expectedOriginBase = playerBaseUrl
                                    val trustedOrigin = WebViewBridgeSecurityPolicy.extractTrustedOrigin(expectedOriginBase)
                                        ?: throw SecurityException("Untrusted WebView bridge origin blocked")
                                    val shouldAutoStartMount = !sessionTerminatedByUser &&
                                        !playerState.paused &&
                                        activePage == AppPage.LIVE &&
                                        cameraMountRequested
                                    val cfgJson = JSONObject()
                                        .put("mode", playerModeParam)
                                        .put("token", playerToken)
                                        .put("aiTap", useLocalAiTap)
                                        .put("autoStart", shouldAutoStartMount)
                                        .put("preferRelay", serverCfg.preferTurnRelay)
                                        .put("powerSave", serverCfg.powerSaveMode)
                                        .toString()
                                    val safeCfgJson = WebViewBridgeSecurityPolicy.escapeInlineScriptJson(cfgJson)
                                    val injected = mobilePlayerTemplate.replaceFirst(
                                        "<script>",
                                        "<script>window.__SDC_CONFIG__=$safeCfgJson;\n"
                                    )
                                    val injectedHtmlBytes = injected.toByteArray(Charsets.UTF_8)
                                    val playerDocNonce = SecurityCrypto.randomBytes(16).joinToString("") { "%02x".format(it) }
                                    val playerDocumentUrl = WebViewBridgeSecurityPolicy.buildVirtualPlayerDocumentUrl(
                                        expectedOriginBase,
                                        playerDocNonce
                                    ) ?: throw SecurityException("Untrusted WebView player document origin blocked")
                                    val bridgeOwnerWebView = this
                                    addJavascriptInterface(object {
                                        @JavascriptInterface
                                        fun onState(jsonStr: String) {
                                            if (!WebViewBridgeSecurityPolicy.isWithinStateJsonLimit(jsonStr)) return
                                            try {
                                                val j = JSONObject(jsonStr)
                                                val next = MobilePlayerState(
                                                    mode = WebViewBridgeSecurityPolicy.sanitizeMode(j.optString("mode", playerModeParam), playerModeParam),
                                                    idle = j.optBoolean("idle", false),
                                                    connectStage = j.optInt("connectStage", 0).coerceIn(0, 5),
                                                    connected = j.optBoolean("connected", false),
                                                    connecting = j.optBoolean("connecting", false),
                                                    paused = j.optBoolean("paused", false),
                                                    hasVideo = j.optBoolean("hasVideo", false),
                                                    statusText = WebViewBridgeSecurityPolicy.sanitizeShortText(j.optString("statusText", "")),
                                                    subText = WebViewBridgeSecurityPolicy.sanitizeShortText(j.optString("subText", "")),
                                                    level = WebViewBridgeSecurityPolicy.sanitizeLevel(j.optString("level", "warn")),
                                                    width = j.optInt("width", 1280).coerceIn(0, 7680),
                                                    height = j.optInt("height", 720).coerceIn(0, 4320),
                                                    kbps = j.optInt("kbps", 0).coerceIn(0, 100_000),
                                                    rttMs = j.optInt("rttMs", -1).coerceIn(-1, 60_000),
                                                    fps = j.optInt("fps", 0).coerceIn(0, 240),
                                                    qualityRank = j.optInt("qualityRank", 0).coerceIn(0, 5),
                                                    qualityLabel = WebViewBridgeSecurityPolicy.sanitizeShortText(j.optString("qualityLabel", ""), 48),
                                                    muted = j.optBoolean("muted", true),
                                                    volumePct = j.optInt("volumePct", if (j.optBoolean("muted", true)) 0 else 100).coerceIn(0, 200),
                                                    talking = j.optBoolean("talking", false),
                                                    isHd = j.optBoolean("isHd", true),
                                                    elapsedSec = j.optInt("elapsedSec", 0).coerceIn(0, 864_000),
                                                    recording = j.optBoolean("recording", false),
                                                    recSec = j.optInt("recSec", 0).coerceIn(0, 86_400),
                                                    closeReason = j.optInt("closeReason", 0).coerceIn(0, 9999)
                                                )
                                                mainHandler.post {
                                                    if (webViewRef !== bridgeOwnerWebView) return@post
                                                    if (!WebViewBridgeSecurityPolicy.isAllowedVirtualDocumentUrl(
                                                            docUrl = bridgeOwnerWebView.url,
                                                            expectedDocumentUrl = playerDocumentUrl,
                                                            expectedBaseUrl = expectedOriginBase
                                                        )
                                                    ) {
                                                        return@post
                                                    }
                                                    val suppressRec = System.currentTimeMillis() < manualStopSuppressRecUntilMs
                                                    playerState = if (suppressRec && next.recording) {
                                                        next.copy(recording = false, recSec = 0)
                                                    } else next
                                                }
                                            } catch (_: Exception) {
                                            }
                                        }

                                        @JavascriptInterface
                                        fun onActionResult(kind: String, message: String) {
                                            val safeKind = WebViewBridgeSecurityPolicy.sanitizeActionKind(kind) ?: return
                                            val safeMessage = WebViewBridgeSecurityPolicy.sanitizeActionMessage(message)
                                            if (safeMessage.isEmpty()) return
                                            mainHandler.post {
                                                if (webViewRef !== bridgeOwnerWebView) return@post
                                                if (!WebViewBridgeSecurityPolicy.isAllowedVirtualDocumentUrl(
                                                        docUrl = bridgeOwnerWebView.url,
                                                        expectedDocumentUrl = playerDocumentUrl,
                                                        expectedBaseUrl = expectedOriginBase
                                                    )
                                                ) {
                                                    return@post
                                                }
                                                toast(safeMessage)
                                                if (safeKind == "snapshot_ok" || safeKind == "record_saved" || safeKind == "record_ok") {
                                                    // Ensure the newly captured item is immediately visible in the timeline
                                                    if (safeKind == "snapshot_ok" && timelineFilter == "video") timelineFilter = "all"
                                                    if (safeKind == "record_saved" || safeKind == "record_ok") {
                                                        if (timelineFilter == "photo") timelineFilter = "all"
                                                        health?.let { h -> if (h.recordingActive) health = h.copy(recordingActive = false) }
                                                    }
                                                    scope.launch {
                                                        delay(350)
                                                        val cfgNow = latestServerCfg
                                                        recordings = DoorRepository.getRecordings(context, cfgNow)
                                                        events = DoorRepository.getEvents(context, cfgNow)
                                                    }
                                                }
                                            }
                                        }
                                    }, "AndroidBridge")
                                    webViewClient = object : WebViewClient() {
                                        override fun shouldOverrideUrlLoading(
                                            view: WebView?,
                                            request: WebResourceRequest?
                                        ): Boolean {
                                            // Single-page player WebView never performs web-initiated top-level navigations.
                                            return true
                                        }

                                        override fun shouldInterceptRequest(
                                            view: WebView?,
                                            request: WebResourceRequest?
                                        ): WebResourceResponse? {
                                            return when (
                                                WebViewBridgeSecurityPolicy.evaluateInterceptRequest(
                                                    requestUrl = request?.url?.toString(),
                                                    expectedBaseUrl = expectedOriginBase,
                                                    virtualPlayerDocumentUrl = playerDocumentUrl,
                                                    isForMainFrame = request?.isForMainFrame == true,
                                                    hasGesture = request?.hasGesture() == true,
                                                    method = request?.method,
                                                    isRedirect = request?.isRedirect == true
                                                )
                                            ) {
                                                WebViewInterceptDecision.SERVE_VIRTUAL_PLAYER_HTML ->
                                                    WebResourceResponse(
                                                        "text/html",
                                                        "UTF-8",
                                                        200,
                                                        "OK",
                                                        mapOf(
                                                            "Cache-Control" to "no-store",
                                                            "X-Content-Type-Options" to "nosniff",
                                                            "Referrer-Policy" to "no-referrer",
                                                            "Content-Security-Policy" to "frame-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none'"
                                                        ),
                                                        java.io.ByteArrayInputStream(injectedHtmlBytes)
                                                    )
                                                WebViewInterceptDecision.EMPTY_204 ->
                                                    WebResourceResponse(
                                                        "text/plain",
                                                        "utf-8",
                                                        204,
                                                        "No Content",
                                                        mapOf("Cache-Control" to "no-store"),
                                                        java.io.ByteArrayInputStream(ByteArray(0))
                                                    )
                                                WebViewInterceptDecision.PASS_THROUGH_TRUSTED_ORIGIN -> null
                                                WebViewInterceptDecision.BLOCK_403 ->
                                                    WebResourceResponse(
                                                        "text/plain",
                                                        "utf-8",
                                                        403,
                                                        "Forbidden",
                                                        mapOf("Cache-Control" to "no-store"),
                                                        java.io.ByteArrayInputStream(ByteArray(0))
                                                    )
                                            }
                                        }

                                        override fun onReceivedSslError(
                                            view: WebView?,
                                            handler: SslErrorHandler?,
                                            error: SslError?
                                        ) {
                                            if (handler == null) return
                                            LanTlsTrust.handleWebViewSslError(ctx, view?.url, error, handler)
                                        }

                                        override fun onRenderProcessGone(
                                            view: WebView?,
                                            detail: RenderProcessGoneDetail?
                                        ): Boolean {
                                            val crashed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) detail?.didCrash() == true else true
                                            android.util.Log.e("SmartDoorWebView", "WebView renderer gone (crashed=$crashed) — replacing instance safely")
                                            mainHandler.post {
                                                if (webViewRef === view) webViewRef = null
                                                runCatching { (view?.parent as? ViewGroup)?.removeView(view) }
                                                val now = System.currentTimeMillis()
                                                val (autoRecover, nextCrashCount) = WebViewRecoveryPolicy.evaluateRendererGone(
                                                    didCrash = crashed,
                                                    nowMs = now,
                                                    lastCrashAtMs = lastRendererCrashAtMs,
                                                    recentCrashCount = recentRendererCrashCount
                                                )
                                                if (crashed) lastRendererCrashAtMs = now
                                                recentRendererCrashCount = nextCrashCount
                                                if (autoRecover) {
                                                    toast("تمت استعادة مشغل الفيديو تلقائياً")
                                                    playerState = playerState.copy(
                                                        connected = false,
                                                        connecting = true,
                                                        hasVideo = false,
                                                        connectStage = 1,
                                                        statusText = "إعادة تشغيل مشغل الفيديو..."
                                                    )
                                                    // Synchronize teardown BEFORE mounting replacement WebView so onRelease never races the new session!
                                                    if (recoveringWebViewRef.compareAndSet(false, true)) {
                                                        val cfgSnap = latestServerCfg
                                                        scope.launch {
                                                            try {
                                                                if (TuyaWebRtcMqttManager.hasActiveSession() || latestCameraSessionActive) {
                                                                    withContext(Dispatchers.IO) { runCatching { OnDeviceVisionEngine.onStreamStopped() } }
                                                                    DoorRepository.terminateActiveSession(context, cfgSnap, forceDisconnect = true)
                                                                }
                                                                webViewRecoveryTick++
                                                            } finally {
                                                                recoveringWebViewRef.set(false)
                                                            }
                                                        }
                                                    }
                                                } else {
                                                    isFullscreen = false
                                                    playerState = MobilePlayerState(idle = true, statusText = "مشغل الفيديو متوقف")
                                                    webViewUnavailableReason = "توقف مشغل الفيديو بشكل متكرر — اضغط إعادة التشغيل لبناء جلسة جديدة"
                                                }
                                            }
                                            return true
                                        }
                                    }
                                    webChromeClient = object : WebChromeClient() {
                                        override fun getDefaultVideoPoster(): Bitmap =
                                            Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)

                                        override fun onPermissionRequest(request: PermissionRequest?) {
                                            val req = request ?: return
                                            mainHandler.post {
                                                if (WebViewBridgeSecurityPolicy.extractNormalizedOrigin(req.origin?.toString()) != trustedOrigin) {
                                                    req.deny()
                                                    return@post
                                                }
                                                val allowed = req.resources.filter {
                                                    it == PermissionRequest.RESOURCE_AUDIO_CAPTURE
                                                }.toTypedArray()
                                                if (allowed.isNotEmpty()) req.grant(allowed)
                                                else req.deny()
                                            }
                                        }

                                        override fun onConsoleMessage(cm: ConsoleMessage?): Boolean {
                                            if (BuildConfig.DEBUG) {
                                                val safeMsg = LogRedactionPolicy.redact(cm?.message())
                                                android.util.Log.d("SmartDoorWebView", "$safeMsg @${cm?.lineNumber()}")
                                            }
                                            return true
                                        }
                                    }
                                    loadUrl(playerDocumentUrl)
                                    // Assign webViewRef strictly last, after full setup & virtual same-origin player load succeed
                                    webViewRef = this
                                }
                            },
                            onRelease = { view ->
                                val wv = view as? WebView ?: return@AndroidView
                                // Clear webViewRef FIRST so queued AndroidBridge callbacks never call getUrl() on a destroyed WebView!
                                if (webViewRef === wv) webViewRef = null
                                val cfgSnap = latestServerCfg
                                if (!recoveringWebViewRef.get() && (TuyaWebRtcMqttManager.hasActiveSession() || latestCameraSessionActive)) {
                                    scope.launch {
                                        withContext(Dispatchers.IO) { runCatching { OnDeviceVisionEngine.onStreamStopped() } }
                                        DoorRepository.terminateActiveSession(context, cfgSnap, forceDisconnect = true)
                                    }
                                }
                                runCatching { (wv.parent as? ViewGroup)?.removeView(wv) }
                                runCatching { wv.stopLoading() }
                                runCatching { wv.removeJavascriptInterface("AndroidBridge") }
                                runCatching { wv.loadUrl("about:blank") }
                                runCatching { wv.onPause() }
                                runCatching { wv.destroy() }
                            },
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
            }

            if (inFullscreenSurface) {
                // ==================== LAYER 3: FULLSCREEN INTERACTIVE ZOOM + ROTATE + HUD ====================
                var fsBoxSize by remember { mutableStateOf(IntSize.Zero) }
                val isWide = fsBoxSize.width > fsBoxSize.height

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .onSizeChanged { fsBoxSize = it }
                        .graphicsLayer { alpha = fsOverlayAlphaState.value.coerceIn(0f, 1f) }
                        .zIndex(11f)
                ) {
                    // Full-area interactive gesture layer (2-finger Pinch-to-Zoom, 1-finger Pan when zoomed,
                    // Double-Tap to zoom at exact tapped point, Single-Tap to toggle HUD controls!)
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(isFullscreen, fsBoxSize) {
                                awaitEachGesture {
                                    awaitFirstDown(requireUnconsumed = false)
                                    var pastSlop = false
                                    var totalPan = Offset.Zero
                                    val touchSlop = viewConfiguration.touchSlop
                                    do {
                                        val event = awaitPointerEvent()
                                        val pressedCount = event.changes.count { it.pressed }
                                        if (pressedCount >= 2) {
                                            val zoomChange = event.calculateZoom()
                                            val panChange = event.calculatePan()
                                            val centroid = event.calculateCentroid(useCurrent = false)
                                            if (zoomChange != 1f || panChange != Offset.Zero) {
                                                val oldScale = zoomAnim.value
                                                val newScale = (oldScale * zoomChange).coerceIn(1f, 5f)
                                                val ratio = if (oldScale > 0.001f) newScale / oldScale else 1f
                                                val dx = centroid.x - fsBoxSize.width / 2f
                                                val dy = centroid.y - fsBoxSize.height / 2f
                                                val nextTx = dx - ratio * (dx - panXAnim.value) + panChange.x
                                                val nextTy = dy - ratio * (dy - panYAnim.value) + panChange.y
                                                val clamped = clampFsPan(
                                                    nextTx, nextTy, newScale,
                                                    fsBoxSize.width.toFloat(), fsBoxSize.height.toFloat()
                                                )
                                                scope.launch {
                                                    zoomAnim.snapTo(newScale)
                                                    panXAnim.snapTo(clamped.x)
                                                    panYAnim.snapTo(clamped.y)
                                                }
                                                event.changes.forEach { it.consume() }
                                            }
                                        } else if (pressedCount == 1 && zoomAnim.value > 1.02f) {
                                            val panChange = event.calculatePan()
                                            totalPan += panChange
                                            if (!pastSlop && hypot(totalPan.x, totalPan.y) > touchSlop) {
                                                pastSlop = true
                                            }
                                            if (pastSlop && panChange != Offset.Zero) {
                                                val clamped = clampFsPan(
                                                    panXAnim.value + panChange.x,
                                                    panYAnim.value + panChange.y,
                                                    zoomAnim.value,
                                                    fsBoxSize.width.toFloat(),
                                                    fsBoxSize.height.toFloat()
                                                )
                                                scope.launch {
                                                    panXAnim.snapTo(clamped.x)
                                                    panYAnim.snapTo(clamped.y)
                                                }
                                                event.changes.forEach { it.consume() }
                                            }
                                        }
                                    } while (event.changes.any { it.pressed })
                                }
                            }
                            .pointerInput(isFullscreen, fsBoxSize) {
                                detectTapGestures(
                                    onTap = {
                                        if (isFullscreen) showFullscreenHud = !showFullscreenHud
                                    },
                                    onDoubleTap = { tapOffset ->
                                        if (!isFullscreen) return@detectTapGestures
                                        val w = fsBoxSize.width.toFloat()
                                        val h = fsBoxSize.height.toFloat()
                                        if (w <= 1f || h <= 1f) return@detectTapGestures
                                        if (zoomAnim.value <= 1.08f) {
                                            val targetScale = 2.6f
                                            val dx = tapOffset.x - w / 2f
                                            val dy = tapOffset.y - h / 2f
                                            val rawTx = dx - dx * targetScale
                                            val rawTy = dy - dy * targetScale
                                            val clamped = clampFsPan(rawTx, rawTy, targetScale, w, h)
                                            scope.launch {
                                                val spec = AppMotion.defaultSpatial<Float>(latestMotionScheme)
                                                launch { zoomAnim.animateTo(targetScale, spec) }
                                                launch { panXAnim.animateTo(clamped.x, spec) }
                                                launch { panYAnim.animateTo(clamped.y, spec) }
                                            }
                                        } else {
                                            resetFullscreenZoom(animate = true)
                                        }
                                    }
                                )
                            }
                    )

                    // Subtle native camera shutter flash feedback on photo snap
                    AnimatedVisibility(
                        visible = shutterFlashActive,
                        enter = AppMotion.fadeEnterFast(),
                        exit = AppMotion.fadeExitFast(),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        Box(modifier = Modifier.fillMaxSize().background(Color.White.copy(alpha = 0.42f)))
                    }

                    // ==================== FULLSCREEN TOP CAMERA BAR (MINIMAL, ZERO CLUTTER) ====================
                    AnimatedVisibility(
                        visible = isFullscreen && showFullscreenHud,
                        enter = AppMotion.fadeEnterFast(),
                        exit = AppMotion.fadeExitFast(),
                        modifier = Modifier.align(Alignment.TopCenter)
                    ) {
                        val isRecNow = isLiveRecordingActive
                        val rMm = (playerState.recSec / 60).toString().padStart(2, '0')
                        val rSs = (playerState.recSec % 60).toString().padStart(2, '0')
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.70f), Color.Transparent)))
                                .statusBarsPadding()
                                .padding(horizontal = if (isWide) 20.dp else 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f)
                            ) {
                                ConnectionQualityPill(playerState)
                                if (isRecNow) {
                                    Surface(
                                        onClick = { triggerManualRecordToggle() },
                                        shape = RoundedCornerShape(999.dp),
                                        color = p.dangerRed,
                                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.45f))
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                                        ) {
                                            Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(Color.White))
                                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                                Text("REC $rMm:$rSs", color = Color.White, fontSize = 10.5.sp, fontWeight = FontWeight.Bold)
                                            }
                                        }
                                    }
                                }
                                if (zoomAnim.value > 1.05f) {
                                    Surface(
                                        onClick = { resetFullscreenZoom(animate = true) },
                                        shape = RoundedCornerShape(999.dp),
                                        color = p.accentEmerald.copy(alpha = 0.85f),
                                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.35f))
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                                Text(
                                                    text = String.format(java.util.Locale.US, "%.1fx", zoomAnim.value),
                                                    fontSize = 10.5.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = Color.White
                                                )
                                            }
                                            Text("ضبط", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Color.White)
                                        }
                                    }
                                }
                            }

                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (!isSharedPcMode) {
                                    val fsAudioBoosted = StreamAudioControl.isBoosted(streamVolumePct)
                                    val fsAudioOn = streamVolumePct > 0
                                    Box {
                                        Surface(
                                            onClick = { toggleVolumeBarOrUnmute() },
                                            shape = CircleShape,
                                            color = when {
                                                fsAudioBoosted -> p.dangerRed.copy(alpha = 0.88f)
                                                fsAudioOn -> p.accentEmerald.copy(alpha = 0.85f)
                                                else -> Color.Black.copy(alpha = 0.56f)
                                            },
                                            border = BorderStroke(
                                                1.dp,
                                                if (showVolumeBar || fsAudioBoosted) Color.White.copy(alpha = 0.65f) else Color.White.copy(alpha = 0.25f)
                                            ),
                                            modifier = Modifier.size(38.dp)
                                        ) {
                                            Box(contentAlignment = Alignment.Center) {
                                                Icon(
                                                    if (!fsAudioOn) AppIcons.VolumeOff else AppIcons.VolumeOn,
                                                    contentDescription = "مستوى الصوت",
                                                    tint = Color.White,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            }
                                        }
                                        if (fsAudioBoosted) {
                                            Box(
                                                modifier = Modifier
                                                    .size(9.dp)
                                                    .align(Alignment.TopEnd)
                                                    .clip(CircleShape)
                                                    .background(p.dangerRed)
                                                    .border(1.5.dp, Color.White, CircleShape)
                                            )
                                        }
                                    }
                                }
                                Surface(
                                    onClick = {
                                        resetFullscreenZoom(animate = false)
                                        isLandscapeFullscreen = !isLandscapeFullscreen
                                    },
                                    shape = CircleShape,
                                    color = if (isLandscapeFullscreen) p.accentEmerald.copy(alpha = 0.88f) else Color.Black.copy(alpha = 0.56f),
                                    border = BorderStroke(1.dp, Color.White.copy(alpha = if (isLandscapeFullscreen) 0.5f else 0.25f)),
                                    modifier = Modifier.size(38.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            AppIcons.RotateScreen,
                                            contentDescription = if (isLandscapeFullscreen) "عرض عمودي" else "عرض أفقي",
                                            tint = Color.White,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                                Surface(
                                    onClick = { exitFullscreen() },
                                    shape = CircleShape,
                                    color = Color.Black.copy(alpha = 0.56f),
                                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.25f)),
                                    modifier = Modifier.size(38.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(AppIcons.Minimize, contentDescription = "خروج من ملء الشاشة", tint = Color.White, modifier = Modifier.size(18.dp))
                                    }
                                }
                            }
                        }
                    }

                    // ==================== FULLSCREEN SMARTPHONE-CAMERA SHUTTER + LIVE FILTER/COLOR STUDIO ====================
                    AnimatedVisibility(
                        visible = isFullscreen && showFullscreenHud,
                        enter = AppMotion.fadeEnterFast(),
                        exit = AppMotion.fadeExitFast(),
                        modifier = Modifier.align(Alignment.BottomCenter)
                    ) {
                        val isRecNow = isLiveRecordingActive
                        val hasCustomGrade = !imageGrade.isDefault()
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.78f))))
                                .navigationBarsPadding()
                                .padding(horizontal = if (isWide) 24.dp else 14.dp, vertical = if (isWide) 10.dp else 16.dp)
                        ) {
                            // Stream Volume & Red Boost Zone Bar (zero warning popups — subtle red Boost tag only!)
                            AnimatedVisibility(
                                visible = showVolumeBar && !isSharedPcMode,
                                enter = slideInVertically(
                                    initialOffsetY = { it / 2 },
                                    animationSpec = AppMotion.fastSpatial()
                                ) + AppMotion.fadeEnterFast(),
                                exit = slideOutVertically(
                                    targetOffsetY = { it / 2 },
                                    animationSpec = AppMotion.fastSpatial()
                                ) + AppMotion.fadeExitFast()
                            ) {
                                StreamVolumeBoostBar(
                                    volumePct = streamVolumePct,
                                    onVolumeChange = { applyStreamVolume(it) },
                                    onToggleMute = { toggleMuteQuick() },
                                    onClose = { showVolumeBar = false },
                                    modifier = Modifier.fillMaxWidth().widthIn(max = 460.dp)
                                )
                            }

                            // Expandable Live Color / Lighting / Filters Studio Panel (directly above shutter dock)
                            AnimatedVisibility(
                                visible = showGradePanel,
                                enter = slideInVertically(
                                    initialOffsetY = { it / 2 },
                                    animationSpec = AppMotion.fastSpatial()
                                ) + AppMotion.fadeEnterFast(),
                                exit = slideOutVertically(
                                    targetOffsetY = { it / 2 },
                                    animationSpec = AppMotion.fastSpatial()
                                ) + AppMotion.fadeExitFast()
                            ) {
                                CameraEnhancementPanel(
                                    grade = imageGrade,
                                    activeTab = gradePanelTab,
                                    selectedParam = selectedGradeParam,
                                    onSelectTab = { gradePanelTab = it },
                                    onSelectParam = { selectedGradeParam = it },
                                    onSelectPreset = { preset -> imageGrade = preset.state },
                                    onChangeParam = { param, value -> imageGrade = imageGrade.withParam(param, value) },
                                    onReset = {
                                        imageGrade = CameraImageGrading.DEFAULT
                                        toast("تمت إعادة الصورة للوضع الأصلي")
                                    }
                                )
                            }

                            // Ergonomic Smartphone-Camera Shutter Dock: [Filters] [Record] (SHUTTER) [Mic] [Play/Pause]
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(if (isWide) 18.dp else 14.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                // 1. Live Filters & Color/Light Studio Toggle
                                Box {
                                    Surface(
                                        onClick = {
                                            val next = !showGradePanel
                                            if (next) showVolumeBar = false
                                            showGradePanel = next
                                        },
                                        shape = CircleShape,
                                        color = if (showGradePanel || hasCustomGrade) p.accentEmerald.copy(alpha = 0.88f) else Color.Black.copy(alpha = 0.60f),
                                        border = BorderStroke(1.dp, Color.White.copy(alpha = if (showGradePanel || hasCustomGrade) 0.55f else 0.25f)),
                                        modifier = Modifier.size(46.dp)
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(AppIcons.Sliders, contentDescription = "تعديل الصورة والفلاتر", tint = Color.White, modifier = Modifier.size(20.dp))
                                        }
                                    }
                                    if (hasCustomGrade && !showGradePanel) {
                                        Box(
                                            modifier = Modifier
                                                .size(9.dp)
                                                .align(Alignment.TopEnd)
                                                .clip(CircleShape)
                                                .background(p.accentEmerald)
                                                .border(1.5.dp, Color.Black, CircleShape)
                                        )
                                    }
                                }

                                // 2. Dedicated Smartphone Video Record Button (red dot -> red stop square)
                                Surface(
                                    onClick = { triggerManualRecordToggle() },
                                    shape = CircleShape,
                                    color = if (isRecNow) p.dangerRed.copy(alpha = 0.28f) else Color.Black.copy(alpha = 0.60f),
                                    border = BorderStroke(1.8.dp, if (isRecNow) p.dangerRed else Color.White.copy(alpha = 0.45f)),
                                    modifier = Modifier.size(48.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        if (isRecNow) {
                                            Box(
                                                modifier = Modifier
                                                    .size(16.dp)
                                                    .clip(RoundedCornerShape(4.dp))
                                                    .background(p.dangerRed)
                                            )
                                        } else {
                                            Box(
                                                modifier = Modifier
                                                    .size(18.dp)
                                                    .clip(CircleShape)
                                                    .background(p.dangerRed)
                                            )
                                        }
                                    }
                                }

                                // 3. Iconic Central Phone-Camera Photo Shutter Button
                                Surface(
                                    onClick = { triggerCameraSnap() },
                                    shape = CircleShape,
                                    color = Color.Transparent,
                                    border = BorderStroke(3.dp, Color.White),
                                    modifier = Modifier.size(if (isWide) 60.dp else 66.dp)
                                ) {
                                    Box(
                                        modifier = Modifier.fillMaxSize().padding(5.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .clip(CircleShape)
                                                .background(Color.White)
                                        ) {
                                            Icon(
                                                AppIcons.Camera,
                                                contentDescription = "التقاط صورة",
                                                tint = Color(0xFF10151C),
                                                modifier = Modifier.size(22.dp).align(Alignment.Center)
                                            )
                                        }
                                    }
                                }

                                // 4. Microphone (Intercom Talk) or Refresh in Shared PC mode
                                if (!isSharedPcMode) {
                                    Surface(
                                        onClick = { triggerTalkSafely() },
                                        shape = CircleShape,
                                        color = if (playerState.talking) p.dangerRed else Color.Black.copy(alpha = 0.60f),
                                        border = BorderStroke(1.dp, Color.White.copy(alpha = if (playerState.talking) 0.55f else 0.25f)),
                                        modifier = Modifier.size(48.dp)
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(
                                                imageVector = if (playerState.talking) AppIcons.Mic else AppIcons.MicOff,
                                                contentDescription = if (playerState.talking) "المايك نشط — اضغط للإيقاف" else "المايك مغلق — اضغط للتحدث",
                                                tint = Color.White,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                    }
                                } else {
                                    Surface(
                                        onClick = {
                                            if (guardIfCameraRebooting()) return@Surface
                                            evalJs("window.__manualRestart && window.__manualRestart();")
                                        },
                                        shape = CircleShape,
                                        color = Color.Black.copy(alpha = 0.60f),
                                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.25f)),
                                        modifier = Modifier.size(48.dp)
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(AppIcons.Refresh, contentDescription = "تحديث", tint = Color.White, modifier = Modifier.size(20.dp))
                                        }
                                    }
                                }

                                // 5. Pause / Play Stream
                                Surface(
                                    onClick = {
                                        if (playerState.paused && guardIfCameraRebooting()) return@Surface
                                        evalJs("window.__togglePlay && window.__togglePlay();")
                                    },
                                    shape = CircleShape,
                                    color = if (playerState.paused) p.accentEmerald else Color.Black.copy(alpha = 0.60f),
                                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.25f)),
                                    modifier = Modifier.size(46.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            if (playerState.paused) AppIcons.Play else AppIcons.Pause,
                                            contentDescription = "تشغيل/إيقاف",
                                            tint = Color.White,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // ==================== LAYER 2: NORMAL APP SHELL (ALWAYS MOUNTED FOR ZERO-FLICKER MINIMIZE!) ====================
            // Opaque status-bar & nav-bar inset guards matched seamlessly to p.bg around the floating rounded top card
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(innerPadding.calculateTopPadding())
                    .background(p.bg)
                    .align(Alignment.TopCenter)
                    .zIndex(3f)
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(innerPadding.calculateBottomPadding())
                    .background(p.bg)
                    .align(Alignment.BottomCenter)
                    .zIndex(3f)
            )

            // Paint opaque `p.bg` across the entire zIndex(2f) shell (including display-cutout insets) around the
            // exact 16:9 video slot using 4 non-overlapping rects (ZERO saveLayer / FBO!) so Chromium WebView's
            // hardware video surface punch-through at zIndex(1f) NEVER turns the app background black!
            val shellOriginRef = remember { FloatArray(2) }
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .zIndex(2f)
                    .onPlaced { coords ->
                        val pos = coords.positionInRoot()
                        shellOriginRef[0] = pos.x
                        shellOriginRef[1] = pos.y
                    }
                    .drawBehind {
                        val slotNow = videoSlotRect
                        val curPageNow = pagerState.currentPage
                        val curOffNow = pagerState.currentPageOffsetFraction
                        val liveVisibleNow = SessionLifecyclePolicy.isLivePageOnScreen(curPageNow, curOffNow)
                        if (!liveVisibleNow || slotNow == null || !canStartPlayer) {
                            drawRect(color = p.bg)
                        } else {
                            val pw = contentAreaWidthPx.toFloat().coerceAtLeast(size.width)
                            val shiftX = SessionLifecyclePolicy.computeLivePageSwipeShiftPx(
                                currentPage = curPageNow,
                                currentPageOffsetFraction = curOffNow,
                                pagerWidthPx = pw,
                                isRtl = isRtlLayout
                            )
                            val ox = shellOriginRef[0]
                            val oy = shellOriginRef[1]
                            val holeL = ceil((slotNow.left + shiftX - ox).toDouble()).toFloat().coerceIn(0f, size.width)
                            val holeT = ceil((slotNow.top - oy).toDouble()).toFloat().coerceIn(0f, size.height)
                            val holeR = floor((slotNow.right + shiftX - ox).toDouble()).toFloat().coerceIn(holeL, size.width)
                            val holeB = floor((slotNow.bottom - oy).toDouble()).toFloat().coerceIn(holeT, size.height)

                            if (holeR <= holeL || holeB <= holeT) {
                                drawRect(color = p.bg)
                            } else {
                                if (holeT > 0f) {
                                    drawRect(color = p.bg, topLeft = Offset.Zero, size = Size(size.width, holeT))
                                }
                                if (holeB < size.height) {
                                    drawRect(color = p.bg, topLeft = Offset(0f, holeB), size = Size(size.width, size.height - holeB))
                                }
                                if (holeL > 0f) {
                                    drawRect(color = p.bg, topLeft = Offset(0f, holeT), size = Size(holeL, holeB - holeT))
                                }
                                if (holeR < size.width) {
                                    drawRect(color = p.bg, topLeft = Offset(holeR, holeT), size = Size(size.width - holeR, holeB - holeT))
                                }
                            }
                        }
                    }
                    .padding(innerPadding)
                    .consumeWindowInsets(innerPadding)
            ) {
                    // Contextual unified top header isolated in narrow TopHeaderHost so pagerState.currentPage,
                    // FaceSyncManager.status, and AppUpdateDownloader.state NEVER recompose SmartDoorCamRoot!
                    if (!roomCameraFullscreen) {
                    TopHeaderHost(
                        pagerState = pagerState,
                        activePageProvider = activePageProvider,
                        events = events,
                        recordings = recordings,
                        faces = faces,
                        schedules = schedules,
                        activeSecurityTab = activeSecurityTab,
                        health = health,
                        aiSuspiciousActive = aiSuspiciousActive,
                        aiSuspiciousReason = aiSuspiciousReason,
                        netKind = netKind,
                        darkMode = serverCfg.darkMode,
                        isStandalone = isStandalone,
                        loadingState = loadingState,
                        isCameraSessionActive = isCameraSessionActive,
                        isTerminatingSession = terminatingSession,
                        headerRefreshRunning = headerRefreshRunning,
                        onTerminateSession = {
                            val roomWasActive = RoomCameraSessionManager.isStreamActive()
                            if (roomWasActive) {
                                roomCameraFullscreen = false
                                RoomCameraSessionManager.stopStream()
                            }
                            val wasActive = roomWasActive || isCameraSessionActive || cameraMountRequested || TuyaWebRtcMqttManager.hasActiveSession()
                            terminateSessionImmediately {
                                toast(
                                    if (wasActive) "تم إنهاء جلسة الكاميرا وتحرير الاتصال بأمان"
                                    else "الكاميرا متوقفة بأمان — لا توجد جلسة نشطة"
                                )
                            }
                        },
                        onToggleDarkMode = {
                            onUpdateConfig(serverCfg.copy(darkMode = !serverCfg.darkMode))
                        },
                        onRefreshForPage = { syncFacesNow ->
                            if (headerRefreshRunning) return@TopHeaderHost
                            headerRefreshRunning = true
                            scope.launch {
                                try {
                                    if (syncFacesNow) {
                                        val (_, msg) = FaceSyncManager.syncWithPcOnLan(context, serverCfg, manual = true)
                                        refreshAll(manual = true)
                                        toast(msg.ifBlank { "تم تحديث بيانات الوجوه" })
                                    } else {
                                        refreshAll(manual = true)
                                        toast("تم تحديث البيانات")
                                    }
                                } finally {
                                    headerRefreshRunning = false
                                }
                            }
                        }
                    )
                    } // end if (!roomCameraFullscreen)

                    // Main Content Area + Native Android HorizontalPager (ZERO overscroll white edge, ZERO offscreen FBO lag!)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .onSizeChanged {
                                if (it.height > 0 && abs(it.height - contentAreaHeightPx) > 2) contentAreaHeightPx = it.height
                                if (it.width > 0 && abs(it.width - contentAreaWidthPx) > 2) contentAreaWidthPx = it.width
                            }
                    ) {
                        // Short-circuit via derivedStateOf so Safe Standby tab switches NEVER recompose SmartDoorCamRoot (even entering/leaving LIVE!)
                        val blockLiveSwipeForSessionGuard by remember(isCameraSessionActive, keepSessionAlive) {
                            derivedStateOf { isCameraSessionActive && !keepSessionAlive && activePage == AppPage.LIVE }
                        }
                        val pagerUserScrollEnabled = !blockLiveSwipeForSessionGuard &&
                            !roiEditing && !isDraggingDock && !inFullscreenSurface && pendingSessionPrompt == null
                        val pagerFling = PagerDefaults.flingBehavior(
                            state = pagerState,
                            pagerSnapDistance = PagerSnapDistance.atMost(1),
                            snapPositionalThreshold = 0.28f,
                            snapAnimationSpec = AppMotion.defaultSpatial()
                        )
                        val latestIsRtl by rememberUpdatedState(isRtlLayout)
                        val swipeGuardPx = with(density) { 56.dp.toPx() }

                        // Lazy-once + keep-alive retention (beyondViewportPageCount = 4):
                        // Cold start mounts ONLY LIVE (0ms offscreen overhead); once a tab is visited it stays warm
                        // so revisiting ANY of the 5 tabs has ZERO page creation/disposal jank!
                        HorizontalPager(
                            state = pagerState,
                            userScrollEnabled = pagerUserScrollEnabled,
                            flingBehavior = pagerFling,
                            overscrollEffect = null,
                            beyondViewportPageCount = 4,
                            key = { AppPage.entries[it].name },
                            modifier = Modifier.fillMaxSize()
                        ) { pageIdx ->
                            val page = AppPage.entries[pageIdx]
                            val pageContainerMod = if (page == AppPage.LIVE) {
                                Modifier
                                    .fillMaxSize()
                                    .then(
                                        if (blockLiveSwipeForSessionGuard && !roiEditing) {
                                            Modifier.pointerInput(Unit) {
                                                awaitEachGesture {
                                                    val down = awaitFirstDown(requireUnconsumed = false)
                                                    val pointerId = down.id
                                                    var totalDx = 0f
                                                    var totalDy = 0f
                                                    var prompted = false
                                                    while (true) {
                                                        val ev = awaitPointerEvent()
                                                        val ch = ev.changes.firstOrNull { it.id == pointerId } ?: break
                                                        if (!ch.pressed) break
                                                        val d = ch.positionChange()
                                                        totalDx += d.x
                                                        totalDy += d.y
                                                        if (!prompted && abs(totalDx) > swipeGuardPx && abs(totalDx) > abs(totalDy) * 1.4f) {
                                                            val nextIdx = SessionLifecyclePolicy.resolveSwipeTabIndex(
                                                                currentIndex = 0,
                                                                pageCount = AppPage.entries.size,
                                                                deltaXPx = totalDx,
                                                                minSwipePx = swipeGuardPx,
                                                                isRtl = latestIsRtl
                                                            )
                                                            if (nextIdx != null) {
                                                                prompted = true
                                                                requestNavigateToPage(AppPage.entries[nextIdx])
                                                                ch.consume()
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        } else Modifier
                                    )
                            } else {
                                // Solid opaque p.bg physically seals Layer 1 WebView behind every non-LIVE tab (ZERO black bleed & ZERO FBO lag!)
                                Modifier
                                    .fillMaxSize()
                                    .background(p.bg)
                            }

                            Box(modifier = pageContainerMod) {
                                LazyKeepAlivePageHost(
                                    page = page,
                                    visitedPages = visitedPages,
                                    activePageProvider = activePageProvider,
                                    bgColor = p.bg
                                ) {
                                when (page) {
                                    AppPage.LIVE -> {
                                if (serverCfg.resolvedDeviceRole() == DeviceRole.CAMERA_NODE) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .padding(top = pageTopClearance, bottom = pageBottomClearance)
                                    ) {
                                        CameraNodeDashboardScreen(
                                            cfg = serverCfg,
                                            onUpdateConfig = onUpdateConfig,
                                            onOpenSettings = { requestNavigateToPage(AppPage.SETTINGS, settingsTab = SettingsTab.CLOUD) },
                                            onToast = ::toast
                                        )
                                    }
                                } else {
                                val executeActualOpen = {
                                    val lockCfg = AppLockManager.settings.value
                                    if (lockCfg.enabled && lockCfg.requireAuthForDoorOpen) {
                                        pendingDoorReAuth = true
                                    } else if (!openingDoor && DoorSecurityGate.tryAcquireDoorCommand()) {
                                        openingDoor = true
                                        val wasDoorbellCall = doorbellAnsweredSession
                                        scope.launch {
                                            try {
                                                val (ok, msg) = DoorRepository.openDoor(context, serverCfg)
                                                if (ok && wasDoorbellCall) {
                                                    terminateSessionImmediately()
                                                    toast("تم فتح الباب وإنهاء المكالمة")
                                                } else {
                                                    toast(msg)
                                                }
                                                delay(400)
                                                refreshLocalOnly(force = true)
                                            } finally {
                                                openingDoor = false
                                                DoorSecurityGate.releaseDoorCommand()
                                            }
                                        }
                                    }
                                }
                                val triggerOpen = {
                                    if (serverCfg.confirmOnCellular && netKind == NetworkKind.CELLULAR) {
                                        confirmCellularOpenDialog = true
                                    } else {
                                        executeActualOpen()
                                    }
                                }
                                val closeEnabled = health?.doorCloseEnabled == true

                                Column(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .verticalScroll(rememberScrollState())
                                        .padding(
                                            start = 14.dp,
                                            end = 14.dp,
                                            top = pageTopClearance,
                                            bottom = pageBottomClearance
                                        ),
                                    verticalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    // Suspicious alert banner if active
                                    val liveSusActive = aiSuspiciousActive || health?.suspiciousActive == true
                                    val liveSusReason = aiSuspiciousReason.ifBlank { health?.suspiciousReason ?: "" }
                                    if (liveSusActive) {
                                        Surface(
                                            shape = RoundedCornerShape(14.dp),
                                            color = p.dangerRed.copy(alpha = 0.12f),
                                            border = BorderStroke(1.dp, p.dangerRed.copy(alpha = 0.5f))
                                        ) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth().padding(11.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                                            ) {
                                                Icon(AppIcons.ShieldAlert, contentDescription = null, tint = p.dangerRed, modifier = Modifier.size(18.dp))
                                                Text(
                                                    "تنبيه سلوك مشبوه: $liveSusReason",
                                                    color = p.dangerRed,
                                                    fontWeight = FontWeight.Bold,
                                                    fontSize = 12.5.sp
                                                )
                                            }
                                        }
                                    }

                                    // Multi-camera concentric pill switcher (Door Camera <-> Room Camera Node)
                                    if (serverCfg.fcmEnabled) {
                                        Surface(
                                            shape = RoundedCornerShape(18.dp),
                                            color = p.surface,
                                            border = BorderStroke(1.dp, p.border),
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(8.dp),
                                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                                            ) {
                                                Surface(
                                                    onClick = { selectedCameraIsRoom = false },
                                                    shape = RoundedCornerShape(10.dp),
                                                    color = if (!selectedCameraIsRoom) p.activePill else Color.Transparent,
                                                    modifier = Modifier.weight(1f).height(36.dp)
                                                ) {
                                                    Box(contentAlignment = Alignment.Center) {
                                                        Text(
                                                            text = "كاميرا الباب",
                                                            fontSize = 12.sp,
                                                            fontWeight = FontWeight.Bold,
                                                            color = if (!selectedCameraIsRoom) p.activePillText else p.textMuted
                                                        )
                                                    }
                                                }
                                                Surface(
                                                    onClick = { selectedCameraIsRoom = true },
                                                    shape = RoundedCornerShape(10.dp),
                                                    color = if (selectedCameraIsRoom) p.activePill else Color.Transparent,
                                                    modifier = Modifier.weight(1f).height(36.dp)
                                                ) {
                                                    Box(contentAlignment = Alignment.Center) {
                                                        Text(
                                                            text = serverCfg.roomCameraName.ifBlank { "كاميرا الغرفة" },
                                                            fontSize = 12.sp,
                                                            fontWeight = FontWeight.Bold,
                                                            color = if (selectedCameraIsRoom) p.activePillText else p.textMuted,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    if (selectedCameraIsRoom && !roomCameraFullscreen) {
                                        RoomCameraViewerCard(
                                            cfg = serverCfg,
                                            rotationDeg = serverCfg.roomCameraRotationDeg,
                                            onRotateCamera = {
                                                val nextRot = (serverCfg.roomCameraRotationDeg + 90) % 360
                                                onUpdateConfig(serverCfg.copy(roomCameraRotationDeg = nextRot))
                                            },
                                            onEnterFullscreen = { roomCameraFullscreen = true },
                                            onToast = ::toast,
                                            onSavedMedia = { scope.launch { refreshLocalOnly(force = true) } }
                                        )
                                    }

                                    // ==================== UNIFIED HERO CAMERA CARD ====================
                                    // Contains: 1) Transparent Video Stage over permanent root WebView + HUD,
                                    // 2) Integrated Connection Source Switcher, 3) Collapsible 5-Control Drawer!
                                    if (!selectedCameraIsRoom) {
                                    Box(modifier = Modifier.fillMaxWidth()) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(22.dp))
                                                .border(1.dp, p.border, RoundedCornerShape(22.dp))
                                        ) {
                                            Column(modifier = Modifier.fillMaxWidth()) {
                                            // 1) VIDEO PLAYER STAGE (Exact 16:9 transparent viewport matching object-fit:contain with ZERO snap!)
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .aspectRatio(16f / 9f)
                                                    .clip(RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp))
                                                    .background(if (canStartPlayer) Color.Transparent else Color(0xFF07090C))
                                                    .onGloballyPositioned { coords ->
                                                        // Record exact unshifted resting portrait bounds only when Page 0 is settled (ZERO mid-swipe drift!)
                                                        if (!inFullscreenSurface && pagerState.currentPage == 0 && abs(pagerState.currentPageOffsetFraction) < 0.001f) {
                                                            val pos = coords.positionInRoot()
                                                            val sz = coords.size
                                                            if (sz.width > 0 && sz.height > 0) {
                                                                val next = IntRect(
                                                                    left = pos.x.roundToInt(),
                                                                    top = pos.y.roundToInt(),
                                                                    right = pos.x.roundToInt() + sz.width,
                                                                    bottom = pos.y.roundToInt() + sz.height
                                                                )
                                                                if (videoSlotRect != next) videoSlotRect = next
                                                            }
                                                        }
                                                    }
                                            ) {
                                                val isInitialIdleStandby = (!cameraMountRequested || playerState.idle) && !flushingSession
                                                // Live On-Device Face Boxes + Door ROI Polygon (hidden cleanly on Standby unless editing ROI!)
                                                if (isStandalone && (roiEditing || (!isInitialIdleStandby && serverCfg.onDeviceAiEnabled))) {
                                                    val savedRoi = remember(fullConfigJson) {
                                                        val arr = fullConfigJson?.optJSONArray("roi_polygon")
                                                        if (arr != null && arr.length() >= 3) {
                                                            buildList {
                                                                for (i in 0 until arr.length()) {
                                                                    val pt = arr.optJSONArray(i) ?: continue
                                                                    if (pt.length() >= 2) add(pt.optDouble(0).toFloat() to pt.optDouble(1).toFloat())
                                                                }
                                                            }
                                                        } else listOf(0.08f to 0.08f, 0.92f to 0.08f, 0.92f to 0.92f, 0.08f to 0.92f)
                                                    }
                                                    val activePoly = if (roiEditing && roiDraft.isNotEmpty()) roiDraft else savedRoi
                                                    val roiMod = if (roiEditing) {
                                                        Modifier.fillMaxSize().pointerInput(roiEditing, fullConfigJson) {
                                                            detectTapGestures { offset ->
                                                                val nx = (offset.x / size.width.toFloat()).coerceIn(0f, 1f)
                                                                val ny = (offset.y / size.height.toFloat()).coerceIn(0f, 1f)
                                                                val nextPts = roiDraft + (nx to ny)
                                                                roiDraft = nextPts
                                                                if (nextPts.size >= 4) {
                                                                    roiEditing = false
                                                                    val cachedCfg = fullConfigJson
                                                                    scope.launch {
                                                                        val baseCfg = cachedCfg ?: withContext(Dispatchers.IO) { LocalMediaStore.loadSettings(context) }
                                                                        val clone = JSONObject(baseCfg.toString())
                                                                        val arr = JSONArray()
                                                                        nextPts.forEach { (px, py) ->
                                                                            arr.put(JSONArray().put(px.toDouble()).put(py.toDouble()))
                                                                        }
                                                                        clone.put("roi_polygon", arr)
                                                                        if (DoorRepository.saveFullConfig(context, serverCfg, clone)) {
                                                                            refreshLocalOnly()
                                                                            toast("تم حفظ نطاق المراقبة")
                                                                        } else {
                                                                            toast("تعذر حفظ منطقة مراقبة الباب")
                                                                        }
                                                                    }
                                                                }
                                                            }
                                                        }
                                                    } else Modifier.fillMaxSize()

                                                    LiveAiOverlayCanvas(
                                                        activePoly = activePoly,
                                                        roiEditing = roiEditing,
                                                        modifier = roiMod
                                                    )
                                                }

                                                // Subtle shutter flash inside compact card too when snapping a photo
                                                if (shutterFlashActive && !isFullscreen) {
                                                    Box(modifier = Modifier.fillMaxSize().background(Color.White.copy(alpha = 0.35f)))
                                                }

                                                if (!runtimeReady) {
                                                    // Smooth dark-stage RTL skeleton matching the exact standby button geometry (ZERO overlapping icons!)
                                                    CameraStageSkeleton(modifier = Modifier.fillMaxSize())
                                                } else if (!canConfigurePlayer) {
                                                    Column(
                                                        horizontalAlignment = Alignment.CenterHorizontally,
                                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                                        modifier = Modifier.align(Alignment.Center).padding(16.dp)
                                                    ) {
                                                        Icon(AppIcons.Video, contentDescription = null, tint = Color(0xFF939DAC), modifier = Modifier.size(34.dp))
                                                        Text(
                                                            when {
                                                                isStandalone && !credsConfigured -> "أكمل ربط الكاميرا في الإعدادات لبدء البث"
                                                                else -> "جاري الاتصال بخادم الويندوز (${serverCfg.serverUrl})..."
                                                            },
                                                            color = Color(0xFF939DAC), fontSize = 12.5.sp, textAlign = TextAlign.Center
                                                        )
                                                        if (isStandalone && !credsConfigured) {
                                                            Button(
                                                                onClick = {
                                                                    requestNavigateToPage(AppPage.SETTINGS, settingsTab = SettingsTab.CLOUD)
                                                                },
                                                                colors = ButtonDefaults.buttonColors(containerColor = p.accentEmerald, contentColor = Color.White),
                                                                shape = RoundedCornerShape(999.dp),
                                                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)
                                                            ) {
                                                                Icon(AppIcons.Settings, contentDescription = null, modifier = Modifier.size(15.dp))
                                                                Spacer(Modifier.width(6.dp))
                                                                Text("إعداد مفاتيح السحابة", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                                            }
                                                        }
                                                    }
                                                } else if (isInitialIdleStandby) {
                                                    // ==================== INITIAL MANUAL-START STANDBY (WITH LIVE REBOOT NOTICE) ====================
                                                    // Zero WebViews allocated until user explicitly taps "تشغيل الكاميرا"!
                                                    Column(
                                                        modifier = Modifier.align(Alignment.Center).padding(horizontal = 20.dp),
                                                        horizontalAlignment = Alignment.CenterHorizontally,
                                                        verticalArrangement = Arrangement.spacedBy(10.dp)
                                                    ) {
                                                        if (isCameraRebooting) {
                                                            Surface(
                                                                shape = RoundedCornerShape(999.dp),
                                                                color = p.warnAmber.copy(alpha = 0.16f),
                                                                border = BorderStroke(1.dp, p.warnAmber.copy(alpha = 0.55f))
                                                            ) {
                                                                Row(
                                                                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 4.dp),
                                                                    verticalAlignment = Alignment.CenterVertically,
                                                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                                                ) {
                                                                    Icon(AppIcons.Power, contentDescription = null, tint = p.warnAmber, modifier = Modifier.size(13.dp))
                                                                    CameraRebootStatusText(
                                                                        format = { sending, rem ->
                                                                            if (sending) "جاري إعادة تشغيل الكاميرا..."
                                                                            else "الكاميرا قيد إعادة التشغيل (${rem}ث)"
                                                                        },
                                                                        color = Color(0xFFFDE68A),
                                                                        fontSize = 11.sp,
                                                                        fontWeight = FontWeight.Bold
                                                                    )
                                                                }
                                                            }
                                                        }
                                                        val standbyAccent = if (isCameraRebooting) p.warnAmber else p.accentEmerald
                                                        Surface(
                                                            onClick = { startCameraNow() },
                                                            shape = CircleShape,
                                                            color = standbyAccent.copy(alpha = 0.16f),
                                                            border = BorderStroke(1.5.dp, standbyAccent.copy(alpha = 0.65f)),
                                                            modifier = Modifier.size(58.dp)
                                                        ) {
                                                            Box(contentAlignment = Alignment.Center) {
                                                                Icon(
                                                                    if (isCameraRebooting) AppIcons.Power else AppIcons.Video,
                                                                    contentDescription = "تشغيل الكاميرا",
                                                                    tint = standbyAccent,
                                                                    modifier = Modifier.size(26.dp)
                                                                )
                                                            }
                                                        }
                                                        Button(
                                                            onClick = { startCameraNow() },
                                                            colors = ButtonDefaults.buttonColors(
                                                                containerColor = if (isCameraRebooting) Color(0xFF2B2418) else p.accentEmerald,
                                                                contentColor = if (isCameraRebooting) Color(0xFFFDE68A) else Color.White
                                                            ),
                                                            border = if (isCameraRebooting) BorderStroke(1.dp, p.warnAmber.copy(alpha = 0.65f)) else null,
                                                            shape = RoundedCornerShape(999.dp),
                                                            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 0.dp),
                                                            modifier = Modifier
                                                                .height(40.dp)
                                                                .rtlButtonShimmer(busy = isCameraRebooting, shape = RoundedCornerShape(999.dp), highlightAlpha = 0.18f)
                                                        ) {
                                                            Icon(
                                                                if (isCameraRebooting) AppIcons.Power else AppIcons.Play,
                                                                contentDescription = null,
                                                                modifier = Modifier.size(15.dp)
                                                            )
                                                            Spacer(Modifier.width(7.dp))
                                                            Text(
                                                                text = if (isCameraRebooting) "جاري إعادة التشغيل..." else "تشغيل الكاميرا",
                                                                fontSize = 13.sp,
                                                                fontWeight = FontWeight.Bold
                                                            )
                                                        }
                                                        Text(
                                                            text = if (isCameraRebooting) "يرجى الانتظار حتى تكتمل إعادة التشغيل"
                                                            else "وضع الاستعداد الآمن — البث متوقف لحماية الكاميرا",
                                                            color = Color(0xFF939DAC),
                                                            fontSize = 11.sp,
                                                            textAlign = TextAlign.Center,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis
                                                        )
                                                    }
                                                } else if (webViewUnavailableReason != null) {
                                                    // Mutually exclusive Layer-2 WebView unavailable / crash-loop recovery stage (ZERO HUD overlap!)
                                                    Column(
                                                        modifier = Modifier
                                                            .fillMaxSize()
                                                            .background(Color(0xFF07090C))
                                                            .padding(16.dp),
                                                        horizontalAlignment = Alignment.CenterHorizontally,
                                                        verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically)
                                                    ) {
                                                        Icon(
                                                            AppIcons.ShieldAlert,
                                                            contentDescription = null,
                                                            tint = p.warnAmber,
                                                            modifier = Modifier.size(28.dp)
                                                        )
                                                        Text(
                                                            text = webViewUnavailableReason ?: "",
                                                            color = Color.White,
                                                            fontSize = 12.5.sp,
                                                            fontWeight = FontWeight.SemiBold,
                                                            textAlign = TextAlign.Center
                                                        )
                                                        Button(
                                                            onClick = {
                                                                webViewUnavailableReason = null
                                                                webViewWarmupReady = false
                                                                recentRendererCrashCount = 0
                                                                lastRendererCrashAtMs = 0L
                                                                playerState = MobilePlayerState(
                                                                    idle = false,
                                                                    connecting = true,
                                                                    connectStage = 1,
                                                                    statusText = "تجهيز الاتصال..."
                                                                )
                                                                webViewRecoveryTick++
                                                            },
                                                            colors = ButtonDefaults.buttonColors(
                                                                containerColor = p.accentEmerald,
                                                                contentColor = Color.White
                                                            ),
                                                            shape = RoundedCornerShape(999.dp)
                                                        ) {
                                                            Icon(AppIcons.Refresh, contentDescription = null, modifier = Modifier.size(15.dp))
                                                            Spacer(Modifier.width(6.dp))
                                                            Text("إعادة تشغيل المشغل", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                                        }
                                                    }
                                                } else {
                                                    // Active/Connecting/Stopped camera HUD (revealed once user starts the camera)
                                                    Box(
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .height(60.dp)
                                                            .align(Alignment.TopCenter)
                                                            .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.62f), Color.Transparent)))
                                                    )
                                                    Box(
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .height(74.dp)
                                                            .align(Alignment.BottomCenter)
                                                            .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.80f))))
                                                    )

                                                    // Top Overlay: Live Connection Status Pill + REC badge + HD + Fullscreen
                                                    val isRecLive = isLiveRecordingActive
                                                    Row(
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .align(Alignment.TopCenter)
                                                            .padding(horizontal = 10.dp, vertical = 10.dp),
                                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                        verticalAlignment = Alignment.CenterVertically
                                                    ) {
                                                        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                                                            ConnectionQualityPill(playerState)
                                                        }

                                                        Row(
                                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                            verticalAlignment = Alignment.CenterVertically
                                                        ) {
                                                            if (isRecLive) {
                                                                val rMm = (playerState.recSec / 60).toString().padStart(2, '0')
                                                                val rSs = (playerState.recSec % 60).toString().padStart(2, '0')
                                                                Surface(
                                                                    onClick = { triggerManualRecordToggle() },
                                                                    shape = RoundedCornerShape(999.dp),
                                                                    color = p.dangerRed,
                                                                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.45f))
                                                                ) {
                                                                    Row(
                                                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                                                        verticalAlignment = Alignment.CenterVertically,
                                                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                                                    ) {
                                                                        Box(
                                                                            modifier = Modifier
                                                                                .size(6.dp)
                                                                                .clip(CircleShape)
                                                                                .background(Color.White)
                                                                        )
                                                                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                                                            Text(
                                                                                text = "REC $rMm:$rSs",
                                                                                color = Color.White,
                                                                                fontSize = 10.sp,
                                                                                fontWeight = FontWeight.Bold
                                                                            )
                                                                        }
                                                                    }
                                                                }
                                                            }
                                                            if (!isSharedPcMode) {
                                                                Surface(
                                                                    onClick = { evalJs("window.__toggleQuality && window.__toggleQuality();") },
                                                                    shape = RoundedCornerShape(8.dp),
                                                                    color = Color.Black.copy(alpha = 0.55f),
                                                                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.22f))
                                                                ) {
                                                                    Text(
                                                                        text = if (playerState.isHd) "HD" else "SD",
                                                                        color = Color.White,
                                                                        fontSize = 10.5.sp,
                                                                        fontWeight = FontWeight.Bold,
                                                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                                                                    )
                                                                }
                                                            }
                                                            VideoSmallCtrlBtn(
                                                                icon = AppIcons.Maximize,
                                                                onClick = { isFullscreen = true }
                                                            )
                                                        }
                                                    }

                                                    // Center Status Overlay: Real-Time Connection Stages OR Reconnect/Flush actions
                                                    if (!playerState.hasVideo || flushingSession || isCameraRebooting) {
                                                        val suggestRebootAfterFlush = !flushingSession && !isCameraRebooting && !playerState.connecting &&
                                                            SessionLifecyclePolicy.shouldSuggestSoftRebootFallback(
                                                                closeReason = playerState.closeReason,
                                                                flushCompletedAtMs = lastFlushCompletedAtMs,
                                                                nowMs = System.currentTimeMillis(),
                                                                basicPrivateSupported = lastFlushBasicPrivateSupported
                                                            )
                                                        Column(
                                                            modifier = Modifier
                                                                .align(Alignment.Center)
                                                                .padding(horizontal = 14.dp, vertical = 48.dp),
                                                            horizontalAlignment = Alignment.CenterHorizontally,
                                                            verticalArrangement = Arrangement.spacedBy(6.dp)
                                                        ) {
                                                            if (playerState.connecting || flushingSession || isCameraRebooting) {
                                                                SkeletonPill(
                                                                    width = 110.dp,
                                                                    height = 7.dp,
                                                                    darkStage = true
                                                                )
                                                            }
                                                            val centerTitle = when {
                                                                isCameraRebooting -> "الكاميرا قيد إعادة التشغيل حالياً"
                                                                flushingSession -> "جاري تفريغ الجلسات..."
                                                                suggestRebootAfterFlush -> "الكاميرا مشغولة بجهاز آخر"
                                                                else -> playerState.statusText
                                                            }
                                                            val centerSub = when {
                                                                isCameraRebooting -> null
                                                                flushingSession && flushStepText.isNotBlank() -> flushStepText
                                                                suggestRebootAfterFlush -> "أغلق الكاميرا من الجهاز الآخر أو أعد تشغيلها"
                                                                else -> playerState.subText
                                                            }
                                                            Text(
                                                                text = centerTitle,
                                                                color = if (isCameraRebooting) Color(0xFFFDE68A) else Color.White,
                                                                fontWeight = FontWeight.Bold,
                                                                fontSize = 12.sp,
                                                                maxLines = 1,
                                                                overflow = TextOverflow.Ellipsis,
                                                                textAlign = TextAlign.Center
                                                            )
                                                            // Real-time 4-step live connection stage indicator while connecting
                                                            if (playerState.connecting && !flushingSession && !isCameraRebooting && playerState.connectStage in 1..4) {
                                                                LiveConnectionStageStrip(currentStage = playerState.connectStage)
                                                            } else if (isCameraRebooting) {
                                                                CameraRebootStatusText(
                                                                    format = { sending, rem ->
                                                                        if (sending) "جاري إرسال أمر إعادة التشغيل..."
                                                                        else "تعود للعمل تلقائياً خلال ${rem}ث"
                                                                    },
                                                                    color = Color(0xFFB4BDCB),
                                                                    fontSize = 10.sp,
                                                                    fontWeight = FontWeight.Normal,
                                                                    textAlign = TextAlign.Center
                                                                )
                                                            } else if (!centerSub.isNullOrBlank()) {
                                                                Text(
                                                                    text = centerSub,
                                                                    color = Color(0xFFB4BDCB),
                                                                    fontSize = 10.sp,
                                                                    lineHeight = 14.sp,
                                                                    textAlign = TextAlign.Center,
                                                                    maxLines = 1,
                                                                    overflow = TextOverflow.Ellipsis
                                                                )
                                                            }
                                                            if (!playerState.connecting && !flushingSession && !isCameraRebooting) {
                                                                Row(
                                                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                                    verticalAlignment = Alignment.CenterVertically
                                                                ) {
                                                                    Button(
                                                                        onClick = {
                                                                            if (guardIfCameraRebooting()) return@Button
                                                                            evalJs("window.__manualRestart && window.__manualRestart();")
                                                                        },
                                                                        colors = ButtonDefaults.buttonColors(containerColor = p.accentEmerald, contentColor = Color.White),
                                                                        shape = RoundedCornerShape(999.dp),
                                                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                                                        modifier = Modifier.height(32.dp)
                                                                    ) {
                                                                        Icon(AppIcons.Refresh, contentDescription = null, modifier = Modifier.size(13.dp))
                                                                        Spacer(Modifier.width(4.dp))
                                                                        Text(if (isSharedPcMode) "تحديث البث" else "إعادة الاتصال", fontSize = 10.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                                                                    }
                                                                    Button(
                                                                        onClick = { triggerInstantFlush() },
                                                                        colors = ButtonDefaults.buttonColors(
                                                                            containerColor = p.warnAmber,
                                                                            contentColor = Color.White
                                                                        ),
                                                                        shape = RoundedCornerShape(999.dp),
                                                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                                                        modifier = Modifier.height(32.dp)
                                                                    ) {
                                                                        Icon(AppIcons.Zap, contentDescription = null, modifier = Modifier.size(13.dp))
                                                                        Spacer(Modifier.width(4.dp))
                                                                        Text("تفريغ فوري", fontSize = 10.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                                                                    }
                                                                    if (suggestRebootAfterFlush) {
                                                                        OutlinedButton(
                                                                            onClick = { confirmOverlayRebootDialog = true },
                                                                            shape = RoundedCornerShape(999.dp),
                                                                            border = BorderStroke(1.dp, p.dangerRed.copy(alpha = 0.78f)),
                                                                            colors = ButtonDefaults.outlinedButtonColors(
                                                                                containerColor = p.dangerRed.copy(alpha = 0.22f),
                                                                                contentColor = Color.White
                                                                            ),
                                                                            contentPadding = PaddingValues(horizontal = 9.dp, vertical = 0.dp),
                                                                            modifier = Modifier.height(32.dp)
                                                                        ) {
                                                                            Icon(AppIcons.Power, contentDescription = null, tint = Color(0xFFFCA5A5), modifier = Modifier.size(12.dp))
                                                                            Spacer(Modifier.width(3.dp))
                                                                            Text("إعادة تشغيل", fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                                                                        }
                                                                    }
                                                                }
                                                            }
                                                        }
                                                    }

                                                    // Compact Floating Volume + Red Boost Bar (docked neatly above compact bottom controls)
                                                    androidx.compose.animation.AnimatedVisibility(
                                                        visible = showVolumeBar && !isSharedPcMode && !isFullscreen,
                                                        enter = AppMotion.fadeEnterFast(),
                                                        exit = AppMotion.fadeExitFast(),
                                                        modifier = Modifier
                                                            .align(Alignment.BottomCenter)
                                                            .fillMaxWidth()
                                                            .padding(start = 10.dp, end = 10.dp, bottom = 46.dp)
                                                    ) {
                                                        StreamVolumeBoostBar(
                                                            volumePct = streamVolumePct,
                                                            onVolumeChange = { applyStreamVolume(it) },
                                                            onToggleMute = { toggleMuteQuick() },
                                                            onClose = { showVolumeBar = false },
                                                            modifier = Modifier.fillMaxWidth()
                                                        )
                                                    }

                                                    // Bottom Ergonomic Control Bar: Thumb-reachable Capture Cluster (Camera / Record / Mic) + Playback
                                                    Row(
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .align(Alignment.BottomCenter)
                                                            .padding(horizontal = 10.dp, vertical = 8.dp),
                                                        horizontalArrangement = Arrangement.SpaceBetween,
                                                        verticalAlignment = Alignment.CenterVertically
                                                    ) {
                                                        // Playback & elapsed clock
                                                        Row(
                                                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                                                            verticalAlignment = Alignment.CenterVertically
                                                        ) {
                                                            VideoSmallCtrlBtn(
                                                                icon = if (playerState.paused) AppIcons.Play else AppIcons.Pause,
                                                                onClick = {
                                                                    if (playerState.paused && guardIfCameraRebooting()) return@VideoSmallCtrlBtn
                                                                    evalJs("window.__togglePlay && window.__togglePlay();")
                                                                }
                                                            )
                                                            if (!isSharedPcMode) {
                                                                val compactBoosted = StreamAudioControl.isBoosted(streamVolumePct)
                                                                val compactAudioOn = streamVolumePct > 0
                                                                Box {
                                                                    Surface(
                                                                        onClick = { toggleVolumeBarOrUnmute() },
                                                                        shape = RoundedCornerShape(8.dp),
                                                                        color = when {
                                                                            compactBoosted -> p.dangerRed.copy(alpha = 0.85f)
                                                                            compactAudioOn -> p.accentEmerald.copy(alpha = 0.82f)
                                                                            else -> Color.Black.copy(alpha = 0.50f)
                                                                        },
                                                                        border = BorderStroke(
                                                                            1.dp,
                                                                            if (showVolumeBar || compactBoosted) Color.White.copy(alpha = 0.55f) else Color.White.copy(alpha = 0.16f)
                                                                        ),
                                                                        modifier = Modifier.size(30.dp)
                                                                    ) {
                                                                        Box(contentAlignment = Alignment.Center) {
                                                                            Icon(
                                                                                if (!compactAudioOn) AppIcons.VolumeOff else AppIcons.VolumeOn,
                                                                                contentDescription = "مستوى الصوت",
                                                                                tint = Color.White,
                                                                                modifier = Modifier.size(15.dp)
                                                                            )
                                                                        }
                                                                    }
                                                                    if (compactBoosted) {
                                                                        Box(
                                                                            modifier = Modifier
                                                                                .size(7.dp)
                                                                                .align(Alignment.TopEnd)
                                                                                .clip(CircleShape)
                                                                                .background(p.dangerRed)
                                                                                .border(1.dp, Color.White, CircleShape)
                                                                        )
                                                                    }
                                                                }
                                                            }
                                                            VideoSmallCtrlBtn(
                                                                icon = AppIcons.Refresh,
                                                                onClick = {
                                                                    if (guardIfCameraRebooting()) return@VideoSmallCtrlBtn
                                                                    evalJs("window.__manualRestart && window.__manualRestart();")
                                                                }
                                                            )
                                                            val mm = (playerState.elapsedSec / 60).toString().padStart(2, '0')
                                                            val ss = (playerState.elapsedSec % 60).toString().padStart(2, '0')
                                                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                                                Text(
                                                                    text = "$mm:$ss",
                                                                    color = Color.White.copy(alpha = 0.88f),
                                                                    fontSize = 11.sp,
                                                                    fontWeight = FontWeight.Medium,
                                                                    modifier = Modifier.padding(horizontal = 3.dp)
                                                                )
                                                            }
                                                        }

                                                        // Thumb-reachable Camera Capture Cluster: Mic + Record Video + Snapshot!
                                                        Row(
                                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                            verticalAlignment = Alignment.CenterVertically
                                                        ) {
                                                            if (!isSharedPcMode) {
                                                                VideoCircleBtn(
                                                                    icon = if (playerState.talking) AppIcons.Mic else AppIcons.MicOff,
                                                                    active = playerState.talking,
                                                                    activeColor = p.dangerRed,
                                                                    onClick = { triggerTalkSafely() }
                                                                )
                                                            }
                                                            VideoCircleBtn(
                                                                icon = AppIcons.Video,
                                                                active = isRecLive,
                                                                activeColor = p.dangerRed,
                                                                onClick = { triggerManualRecordToggle() }
                                                            )
                                                            VideoCircleBtn(
                                                                icon = AppIcons.Camera,
                                                                active = false,
                                                                activeColor = p.accentEmerald,
                                                                onClick = { triggerCameraSnap() }
                                                            )
                                                        }
                                                    }
                                                }
                                            }

                                            // 1.5) PROMINENT LIVE MICROPHONE CONTROL BAR (Always muted by default; 1-tap manual talkback)
                                            AnimatedVisibility(
                                                visible = isCameraSessionActive && !isSharedPcMode,
                                                enter = expandVertically(animationSpec = AppMotion.defaultSpatial()) + AppMotion.fadeEnterFast(),
                                                exit = shrinkVertically(animationSpec = AppMotion.fastSpatial()) + AppMotion.fadeExitFast()
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .background(p.surface2)
                                                        .padding(start = 10.dp, end = 10.dp, top = 8.dp)
                                                ) {
                                                    LiveMicControlStrip(
                                                        talking = playerState.talking,
                                                        answeredFromDoorbell = doorbellAnsweredSession,
                                                        onToggleTalk = { triggerTalkSafely() },
                                                        modifier = Modifier.fillMaxWidth()
                                                    )
                                                }
                                            }

                                            // 2) INTEGRATED CONNECTION SOURCE BAR + COLLAPSE/EXPAND CONTROLS TOGGLE INSIDE VIDEO CARD!
                                            val switchMode: (String) -> Unit = { target ->
                                                if (serverCfg.connectionMode != target) {
                                                    evalJs("window.__pauseStream && window.__pauseStream(true);")
                                                    onUpdateConfig(serverCfg.copy(connectionMode = target))
                                                    toast(
                                                        if (target == "shared_pc") "تم التحويل للبث عبر الكمبيوتر"
                                                        else "تم التحويل للاتصال المباشر"
                                                    )
                                                }
                                            }

                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .background(p.surface2)
                                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                // Compact Segmented Connection Source Switcher + ROI Edit (Standalone)
                                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                                    if (serverCfg.operationMode == "direct_cloud") {
                                                        Surface(
                                                            shape = RoundedCornerShape(10.dp),
                                                            color = p.activePill
                                                        ) {
                                                            Row(
                                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                                                verticalAlignment = Alignment.CenterVertically,
                                                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                                                            ) {
                                                                Icon(AppIcons.Wifi, contentDescription = null, tint = p.activePillText, modifier = Modifier.size(13.5.dp))
                                                                Text("اتصال مباشر", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = p.activePillText)
                                                            }
                                                        }
                                                        Surface(
                                                            onClick = {
                                                                roiEditing = !roiEditing
                                                                roiDraft = emptyList()
                                                                if (roiEditing) toast("انقر 4 نقاط على الصورة لتحديد نطاق المراقبة")
                                                            },
                                                            shape = RoundedCornerShape(10.dp),
                                                            color = if (roiEditing) p.warnAmber else p.surface,
                                                            border = BorderStroke(1.dp, if (roiEditing) Color.Transparent else p.border)
                                                        ) {
                                                            Text(
                                                                text = if (roiEditing) "انقر 4 نقاط (${roiDraft.size}/4)" else "نطاق المراقبة",
                                                                fontSize = 11.sp,
                                                                fontWeight = FontWeight.SemiBold,
                                                                color = if (roiEditing) Color.White else p.textMuted,
                                                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp)
                                                            )
                                                        }
                                                    } else {
                                                        Surface(
                                                            shape = RoundedCornerShape(11.dp),
                                                            color = p.surface,
                                                            border = BorderStroke(1.dp, p.border)
                                                        ) {
                                                            Row(
                                                                modifier = Modifier.padding(3.dp),
                                                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                                                                verticalAlignment = Alignment.CenterVertically
                                                            ) {
                                                                CompactSourcePill(
                                                                    icon = AppIcons.Wifi,
                                                                    label = "مباشر",
                                                                    selected = !isSharedPcMode,
                                                                    showLiveDot = false,
                                                                    onClick = { switchMode("webrtc") }
                                                                )
                                                                CompactSourcePill(
                                                                    icon = AppIcons.Monitor,
                                                                    label = "الكمبيوتر",
                                                                    selected = isSharedPcMode,
                                                                    showLiveDot = health?.liveFramesFresh == true,
                                                                    onClick = { switchMode("shared_pc") }
                                                                )
                                                            }
                                                        }
                                                    }
                                                }

                                                // Show / Hide Quick Controls Drawer Toggle Button
                                                Surface(
                                                    onClick = { showControlsDrawer = !showControlsDrawer },
                                                    shape = RoundedCornerShape(10.dp),
                                                    color = p.surface,
                                                    border = BorderStroke(1.dp, p.border)
                                                ) {
                                                    Row(
                                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                                    ) {
                                                        Text(
                                                            text = if (showControlsDrawer) "إخفاء التحكم" else "أدوات التحكم",
                                                            fontSize = 11.sp,
                                                            fontWeight = FontWeight.SemiBold,
                                                            color = p.textMuted
                                                        )
                                                        Icon(
                                                            imageVector = if (showControlsDrawer) AppIcons.ChevronUp else AppIcons.ChevronDown,
                                                            contentDescription = null,
                                                            tint = p.textMuted,
                                                            modifier = Modifier.size(14.dp)
                                                        )
                                                    }
                                                }
                                            }

                                            // 3) COLLAPSIBLE COMPACT 5-CONTROL TRAY AT BOTTOM OF VIDEO CARD
                                            // Exact uniform compact size (5 equal tiles, 52.dp height) for:
                                            // Open Door, Close Door, Motion, Flip, Timestamp!
                                            AnimatedVisibility(
                                                visible = showControlsDrawer,
                                                enter = expandVertically(animationSpec = AppMotion.defaultSpatial()) + AppMotion.fadeEnterDefault(),
                                                exit = shrinkVertically(animationSpec = AppMotion.defaultSpatial()) + AppMotion.fadeExitFast()
                                            ) {
                                                Row(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .background(p.surface)
                                                        .padding(horizontal = 8.dp, vertical = 9.dp),
                                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    // 1. Open Door (uniform compact tile with RTL shimmer while busy!)
                                                    Box(
                                                        modifier = Modifier
                                                            .weight(1f)
                                                            .height(52.dp)
                                                            .clip(RoundedCornerShape(11.dp))
                                                            .background(Brush.verticalGradient(listOf(p.accentEmerald, p.accentEmeraldDark)))
                                                            .rtlButtonShimmer(openingDoor, shape = RoundedCornerShape(11.dp))
                                                            .combinedClickable(
                                                                onClick = {
                                                                    if (serverCfg.safeHoldToOpen) toast("وضع الأمان مفعّل: اضغط مطولاً لفتح الباب")
                                                                    else triggerOpen()
                                                                },
                                                                onLongClick = { triggerOpen() }
                                                            )
                                                            .padding(horizontal = 2.dp),
                                                        contentAlignment = Alignment.Center
                                                    ) {
                                                        Column(
                                                            horizontalAlignment = Alignment.CenterHorizontally,
                                                            verticalArrangement = Arrangement.spacedBy(4.dp)
                                                        ) {
                                                            Icon(AppIcons.LockOpen, contentDescription = "فتح الباب", tint = Color.White, modifier = Modifier.size(16.dp))
                                                            Text(
                                                                text = if (openingDoor) "جاري..." else "فتح الباب",
                                                                color = Color.White,
                                                                fontWeight = FontWeight.Bold,
                                                                fontSize = 9.5.sp,
                                                                maxLines = 1,
                                                                overflow = TextOverflow.Ellipsis,
                                                                textAlign = TextAlign.Center
                                                            )
                                                        }
                                                    }

                                                    // 2. Close Door (exact same uniform compact tile with RTL shimmer!)
                                                    Surface(
                                                        onClick = {
                                                            if (!closeEnabled) {
                                                                toast("فعّل زر غلق الباب أولاً من الإعدادات")
                                                                requestNavigateToPage(AppPage.SETTINGS, settingsTab = SettingsTab.DOOR)
                                                            } else if (!closingDoor) {
                                                                closingDoor = true
                                                                scope.launch {
                                                                    val (_, msg) = DoorRepository.closeDoor(context, serverCfg)
                                                                    toast(msg)
                                                                    delay(1000)
                                                                    closingDoor = false
                                                                    refreshAll()
                                                                }
                                                            }
                                                        },
                                                        shape = RoundedCornerShape(11.dp),
                                                        color = if (closeEnabled) p.accentBlue else p.surface2,
                                                        border = BorderStroke(1.dp, if (closeEnabled) Color.Transparent else p.border),
                                                        modifier = Modifier
                                                            .weight(1f)
                                                            .height(52.dp)
                                                            .rtlButtonShimmer(closingDoor, shape = RoundedCornerShape(11.dp))
                                                    ) {
                                                        Column(
                                                            modifier = Modifier.fillMaxSize().padding(horizontal = 2.dp),
                                                            horizontalAlignment = Alignment.CenterHorizontally,
                                                            verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)
                                                        ) {
                                                            Icon(
                                                                AppIcons.Lock,
                                                                contentDescription = "غلق الباب",
                                                                tint = if (closeEnabled) Color.White else p.textMuted,
                                                                modifier = Modifier.size(16.dp)
                                                            )
                                                            Text(
                                                                text = if (closingDoor) "جاري..." else "غلق الباب",
                                                                color = if (closeEnabled) Color.White else p.textMuted,
                                                                fontWeight = FontWeight.Bold,
                                                                fontSize = 9.5.sp,
                                                                maxLines = 1,
                                                                overflow = TextOverflow.Ellipsis,
                                                                textAlign = TextAlign.Center
                                                            )
                                                        }
                                                    }

                                                    val toggleQuickProp: (String, Boolean, String) -> Unit = { dpCode, nextVal, labelAr ->
                                                        if (quickPropBusy == null) {
                                                            quickPropBusy = dpCode
                                                            scope.launch {
                                                                val ok = DoorRepository.toggleProperty(context, serverCfg, dpCode, nextVal)
                                                                quickPropBusy = null
                                                                if (ok) {
                                                                    toast("تم ${if (nextVal) "تفعيل" else "إيقاف"} $labelAr")
                                                                    refreshAll()
                                                                } else {
                                                                    toast("تعذر تحديث $labelAr — تحقق من اتصال الكاميرا")
                                                                }
                                                            }
                                                        }
                                                    }

                                                    // 3. Motion Detection (exact same uniform compact tile!)
                                                    CompactControlPill(
                                                        icon = AppIcons.Activity,
                                                        label = "كشف الحركة",
                                                        active = health?.motionSwitch == true,
                                                        busy = quickPropBusy == "motion_switch",
                                                        onClick = { toggleQuickProp("motion_switch", !(health?.motionSwitch ?: true), "كشف الحركة") },
                                                        modifier = Modifier.weight(1f)
                                                    )

                                                    // 4. Image Flip (exact same uniform compact tile!)
                                                    CompactControlPill(
                                                        icon = AppIcons.Flip,
                                                        label = "قلب الصورة",
                                                        active = health?.basicFlip == true,
                                                        busy = quickPropBusy == "basic_flip",
                                                        onClick = { toggleQuickProp("basic_flip", !(health?.basicFlip ?: false), "قلب الصورة") },
                                                        modifier = Modifier.weight(1f)
                                                    )

                                                    // 5. Timestamp OSD (exact same uniform compact tile!)
                                                    CompactControlPill(
                                                        icon = AppIcons.Clock,
                                                        label = "علامة الوقت",
                                                        active = health?.basicOsd == true,
                                                        busy = quickPropBusy == "basic_osd",
                                                        onClick = { toggleQuickProp("basic_osd", !(health?.basicOsd ?: false), "علامة الوقت") },
                                                        modifier = Modifier.weight(1f)
                                                    )
                                                }
                                            }
                                        }
                                        }
                                        // Crisp 22dp top-corner mask in p.bg over the unclipped WebView (0 FBO saveLayer on AndroidView!)
                                        Canvas(modifier = Modifier.matchParentSize()) {
                                            val r = 22.dp.toPx()
                                            val tl = Path().apply {
                                                moveTo(0f, 0f)
                                                lineTo(r, 0f)
                                                arcTo(androidx.compose.ui.geometry.Rect(0f, 0f, 2 * r, 2 * r), 270f, -90f, false)
                                                close()
                                            }
                                            val tr = Path().apply {
                                                moveTo(size.width, 0f)
                                                lineTo(size.width - r, 0f)
                                                arcTo(androidx.compose.ui.geometry.Rect(size.width - 2 * r, 0f, size.width, 2 * r), 270f, 90f, false)
                                                close()
                                            }
                                            drawPath(tl, color = p.bg)
                                            drawPath(tr, color = p.bg)
                                        }
                                    }

                                    // ==================== BOTTOM CHRONOLOGICAL CAPTURES TIMELINE ====================
                                    val timelineItems = remember(recordings, timelineFilter) {
                                        recordings.filter { timelineFilter == "all" || it.kind == timelineFilter }
                                    }
                                    val timelineListState = rememberLazyListState()
                                    val nowEpochSec = sharedNowEpochSec
                                    val newestTimelineUrl = timelineItems.firstOrNull()?.url
                                    LaunchedEffect(newestTimelineUrl, timelineItems.size, timelineFilter) {
                                        sharedNowEpochSec = System.currentTimeMillis() / 1000L
                                        if (timelineItems.isNotEmpty()) {
                                            AppMotion.scrollToIndex(timelineListState, 0, latestMotionScheme)
                                        }
                                    }
                                    Surface(
                                        shape = RoundedCornerShape(18.dp),
                                        color = p.surface,
                                        border = BorderStroke(1.dp, p.border),
                                        shadowElevation = if (p.isDark) 0.dp else 2.dp,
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
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                                ) {
                                                    Icon(AppIcons.Clock, contentDescription = null, tint = p.accentEmerald, modifier = Modifier.size(16.dp))
                                                    Text("اللقطات المرتبة زمنياً", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = p.textMain)
                                                    if (!loadingState.initialLocalLoaded && timelineItems.isEmpty()) {
                                                        SkeletonPill(width = 28.dp, height = 18.dp)
                                                    } else {
                                                        Surface(shape = RoundedCornerShape(999.dp), color = p.surface2, border = BorderStroke(1.dp, p.border)) {
                                                            Text(
                                                                "${timelineItems.size}",
                                                                fontSize = 10.5.sp,
                                                                fontWeight = FontWeight.Bold,
                                                                color = p.textMuted,
                                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                                            )
                                                        }
                                                    }
                                                }

                                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                                    listOf("all" to "الكل", "photo" to "صور", "video" to "فيديو").forEach { (k, lbl) ->
                                                        val active = timelineFilter == k
                                                        Surface(
                                                            onClick = { timelineFilter = k },
                                                            shape = RoundedCornerShape(8.dp),
                                                            color = if (active) p.activePill else p.surface2,
                                                            border = BorderStroke(1.dp, if (active) Color.Transparent else p.border)
                                                        ) {
                                                            Text(
                                                                lbl,
                                                                fontSize = 11.sp,
                                                                fontWeight = FontWeight.SemiBold,
                                                                color = if (active) p.activePillText else p.textMuted,
                                                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                                                            )
                                                        }
                                                    }
                                                }
                                            }

                                            val showTimelineSkeleton = (!loadingState.initialLocalLoaded || loadingState.isManualRefreshing) && timelineItems.isEmpty()
                                            if (showTimelineSkeleton) {
                                                TimelineRowSkeleton()
                                            } else if (timelineItems.isEmpty()) {
                                                Box(
                                                    modifier = Modifier.fillMaxWidth().height(16.dp),
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    Box(modifier = Modifier.fillMaxWidth().height(2.dp).background(p.border))
                                                }
                                                Text(
                                                    "لا توجد لقطات بعد — اضغط أيقونة الكاميرا أعلى الفيديو لالتقاط صورة فورية",
                                                    fontSize = 11.5.sp,
                                                    color = p.textMuted,
                                                    textAlign = TextAlign.Center,
                                                    modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp)
                                                )
                                            } else {
                                                // True lazy-loading timeline capped strictly at the latest 15 captures;
                                                // scrolling past #15 reveals a matching-size blurred preview of item #16 acting as "Show More Recordings".
                                                val visibleTimeline = remember(timelineItems) { timelineItems.take(15) }
                                                val sixteenthItem = remember(timelineItems) { timelineItems.getOrNull(15) }
                                                val remainingOlderCount = (timelineItems.size - 15).coerceAtLeast(0)
                                                LazyRow(
                                                    state = timelineListState,
                                                    horizontalArrangement = Arrangement.spacedBy(0.dp)
                                                ) {
                                                    itemsIndexed(
                                                        items = visibleTimeline,
                                                        key = { _, it -> it.url },
                                                        contentType = { _, it -> if (it.kind == "video") "timeline_video" else "timeline_photo" }
                                                    ) { idx, rec ->
                                                        val isNewest = idx == 0
                                                        val isVid = rec.kind == "video"
                                                        val lbl = remember(rec.url, rec.customTitle, rec.filename, rec.kind, rec.personName) {
                                                            RecordingsEngine.displayTitleFor(rec)
                                                        }
                                                        val epochSec = remember(rec.url, rec.modifiedUnix, rec.modifiedAt) {
                                                            TimeFormatters.resolveEpochSec(rec.modifiedUnix, rec.modifiedAt)
                                                        }
                                                        val relativeLabel = remember(epochSec, nowEpochSec) {
                                                            TimeFormatters.formatArabicRelativeTime(epochSec, nowEpochSec)
                                                        }
                                                        val time12 = remember(rec.modifiedAt, epochSec) {
                                                            TimeFormatters.format12HourShort(rec.modifiedAt, epochSec)
                                                        }
                                                        val fullTitle12 = remember(rec.modifiedAt, epochSec) {
                                                            TimeFormatters.format12HourFull(rec.modifiedAt, epochSec)
                                                        }
                                                        val sizeText = remember(rec.sizeBytes) {
                                                            RecordingsEngine.formatSize(rec.sizeBytes)
                                                        }
                                                        Column(
                                                            modifier = Modifier
                                                                .width(140.dp)
                                                                .clickable {
                                                                    mediaPreviewState.value = MediaPreviewRequest("$lbl — $fullTitle12", rec.url, rec.kind)
                                                                },
                                                            horizontalAlignment = Alignment.CenterHorizontally
                                                        ) {
                                                            // Relative-time badge positioned right on the timeline track above each capture
                                                            Surface(
                                                                shape = RoundedCornerShape(999.dp),
                                                                color = if (isNewest) p.accentEmerald.copy(alpha = 0.16f) else p.surface2,
                                                                border = BorderStroke(
                                                                    1.dp,
                                                                    if (isNewest) p.accentEmerald.copy(alpha = 0.65f) else p.border
                                                                )
                                                            ) {
                                                                Text(
                                                                    text = relativeLabel,
                                                                    fontSize = 9.5.sp,
                                                                    fontWeight = if (isNewest) FontWeight.Bold else FontWeight.SemiBold,
                                                                    color = if (isNewest) p.accentEmerald else p.textMuted,
                                                                    maxLines = 1,
                                                                    overflow = TextOverflow.Ellipsis,
                                                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                                                )
                                                            }

                                                            // Continuous connected timeline track + node marker directly over the capture
                                                            Box(
                                                                modifier = Modifier.fillMaxWidth().height(16.dp),
                                                                contentAlignment = Alignment.Center
                                                            ) {
                                                                Box(
                                                                    modifier = Modifier
                                                                        .fillMaxWidth()
                                                                        .height(2.dp)
                                                                        .background(p.border)
                                                                )
                                                                Box(
                                                                    modifier = Modifier
                                                                        .width(1.5.dp)
                                                                        .height(8.dp)
                                                                        .align(Alignment.BottomCenter)
                                                                        .background(if (isNewest) p.accentEmerald else p.borderStrong)
                                                                )
                                                                Box(
                                                                    modifier = Modifier
                                                                        .size(if (isNewest) 9.dp else 7.dp)
                                                                        .clip(CircleShape)
                                                                        .background(if (isNewest) p.accentEmerald else p.textSubtle)
                                                                        .border(1.5.dp, p.surface, CircleShape)
                                                                )
                                                            }

                                                            Column(
                                                                modifier = Modifier
                                                                    .fillMaxWidth()
                                                                    .padding(horizontal = 5.dp),
                                                                verticalArrangement = Arrangement.spacedBy(4.dp)
                                                            ) {
                                                                Box(
                                                                    modifier = Modifier
                                                                        .fillMaxWidth()
                                                                        .aspectRatio(16f / 9.5f)
                                                                        .clip(RoundedCornerShape(10.dp))
                                                                        .then(
                                                                            if (isNewest) Modifier.border(
                                                                                1.5.dp,
                                                                                p.accentEmerald.copy(alpha = 0.75f),
                                                                                RoundedCornerShape(10.dp)
                                                                            ) else Modifier
                                                                        )
                                                                ) {
                                                                    MediaThumbnail(
                                                                        cfg = serverCfg,
                                                                        url = rec.url,
                                                                        isVideo = isVid,
                                                                        modifier = Modifier.fillMaxSize()
                                                                    )
                                                                    // Crisp photo/video type indicator badge
                                                                    Surface(
                                                                        shape = RoundedCornerShape(6.dp),
                                                                        color = if (isVid) p.accentEmerald.copy(alpha = 0.88f) else Color.Black.copy(alpha = 0.70f),
                                                                        modifier = Modifier.align(Alignment.TopStart).padding(4.dp)
                                                                    ) {
                                                                        Box(
                                                                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                                                                            contentAlignment = Alignment.Center
                                                                        ) {
                                                                            Icon(
                                                                                imageVector = if (isVid) AppIcons.Video else AppIcons.Image,
                                                                                contentDescription = if (isVid) "فيديو" else "صورة",
                                                                                tint = Color.White,
                                                                                modifier = Modifier.size(11.dp)
                                                                            )
                                                                        }
                                                                    }
                                                                    Surface(
                                                                        shape = RoundedCornerShape(6.dp),
                                                                        color = Color.Black.copy(alpha = 0.74f),
                                                                        modifier = Modifier.align(Alignment.TopEnd).padding(4.dp)
                                                                    ) {
                                                                        Text(
                                                                            text = time12,
                                                                            fontSize = 9.5.sp,
                                                                            fontWeight = FontWeight.Bold,
                                                                            color = Color.White,
                                                                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                                                        )
                                                                    }
                                                                }
                                                                Row(
                                                                    modifier = Modifier.fillMaxWidth(),
                                                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                                                    verticalAlignment = Alignment.CenterVertically
                                                                ) {
                                                                    Icon(
                                                                        imageVector = if (isVid) AppIcons.Video else AppIcons.Image,
                                                                        contentDescription = null,
                                                                        tint = if (isVid) p.accentEmerald else p.accentBlue,
                                                                        modifier = Modifier.size(12.dp)
                                                                    )
                                                                    Text(
                                                                        lbl,
                                                                        fontSize = 11.sp,
                                                                        fontWeight = FontWeight.SemiBold,
                                                                        color = p.textMain,
                                                                        maxLines = 1,
                                                                        overflow = TextOverflow.Ellipsis,
                                                                        modifier = Modifier.weight(1f)
                                                                    )
                                                                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                                                        Text(sizeText, fontSize = 9.5.sp, color = p.textSubtle)
                                                                    }
                                                                }
                                                            }
                                                        }
                                                    }

                                                    // Item #16 blurred preview card acting as "Show More Recordings" CTA
                                                    if (sixteenthItem != null) {
                                                        item(
                                                            key = "timeline_show_more_${sixteenthItem.url}",
                                                            contentType = "timeline_show_more"
                                                        ) {
                                                            Column(
                                                                modifier = Modifier
                                                                    .width(140.dp)
                                                                    .clickable {
                                                                        requestNavigateToPage(AppPage.RECORDINGS, recordingsFilter = timelineFilter)
                                                                    },
                                                                horizontalAlignment = Alignment.CenterHorizontally
                                                            ) {
                                                                Surface(
                                                                    shape = RoundedCornerShape(999.dp),
                                                                    color = p.accentEmerald.copy(alpha = 0.14f),
                                                                    border = BorderStroke(1.dp, p.accentEmerald.copy(alpha = 0.55f))
                                                                ) {
                                                                    Text(
                                                                        text = "+$remainingOlderCount أقدم",
                                                                        fontSize = 9.5.sp,
                                                                        fontWeight = FontWeight.Bold,
                                                                        color = p.accentEmerald,
                                                                        maxLines = 1,
                                                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                                                    )
                                                                }

                                                                Box(
                                                                    modifier = Modifier.fillMaxWidth().height(16.dp),
                                                                    contentAlignment = Alignment.Center
                                                                ) {
                                                                    Box(
                                                                        modifier = Modifier
                                                                            .fillMaxWidth()
                                                                            .height(2.dp)
                                                                            .background(p.border)
                                                                    )
                                                                    Box(
                                                                        modifier = Modifier
                                                                            .width(1.5.dp)
                                                                            .height(8.dp)
                                                                            .align(Alignment.BottomCenter)
                                                                            .background(p.accentEmerald)
                                                                    )
                                                                    Box(
                                                                        modifier = Modifier
                                                                            .size(8.dp)
                                                                            .clip(CircleShape)
                                                                            .background(p.accentEmerald)
                                                                            .border(1.5.dp, p.surface, CircleShape)
                                                                    )
                                                                }

                                                                Column(
                                                                    modifier = Modifier
                                                                        .fillMaxWidth()
                                                                        .padding(horizontal = 5.dp),
                                                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                                                ) {
                                                                    Box(
                                                                        modifier = Modifier
                                                                            .fillMaxWidth()
                                                                            .aspectRatio(16f / 9.5f)
                                                                            .clip(RoundedCornerShape(10.dp))
                                                                            .border(
                                                                                1.2.dp,
                                                                                p.accentEmerald.copy(alpha = 0.72f),
                                                                                RoundedCornerShape(10.dp)
                                                                            ),
                                                                        contentAlignment = Alignment.Center
                                                                    ) {
                                                                        MediaThumbnail(
                                                                            cfg = serverCfg,
                                                                            url = sixteenthItem.url,
                                                                            isVideo = sixteenthItem.kind == "video",
                                                                            showVideoPlayOverlay = false,
                                                                            blurEffect = true,
                                                                            modifier = Modifier.fillMaxSize()
                                                                        )
                                                                        Box(
                                                                            modifier = Modifier
                                                                                .fillMaxSize()
                                                                                .background(Color.Black.copy(alpha = 0.52f)),
                                                                            contentAlignment = Alignment.Center
                                                                        ) {
                                                                            Column(
                                                                                horizontalAlignment = Alignment.CenterHorizontally,
                                                                                verticalArrangement = Arrangement.spacedBy(3.dp),
                                                                                modifier = Modifier.padding(horizontal = 6.dp)
                                                                            ) {
                                                                                Surface(
                                                                                    shape = CircleShape,
                                                                                    color = p.accentEmerald.copy(alpha = 0.92f),
                                                                                    modifier = Modifier.size(26.dp)
                                                                                ) {
                                                                                    Box(contentAlignment = Alignment.Center) {
                                                                                        Icon(
                                                                                            AppIcons.Film,
                                                                                            contentDescription = "عرض المزيد من التسجيلات",
                                                                                            tint = Color.White,
                                                                                            modifier = Modifier.size(13.dp)
                                                                                        )
                                                                                    }
                                                                                }
                                                                                Text(
                                                                                    text = "عرض المزيد",
                                                                                    color = Color.White,
                                                                                    fontWeight = FontWeight.Bold,
                                                                                    fontSize = 11.sp,
                                                                                    maxLines = 1
                                                                                )
                                                                            }
                                                                        }
                                                                    }
                                                                    Row(
                                                                        modifier = Modifier.fillMaxWidth(),
                                                                        horizontalArrangement = Arrangement.Center,
                                                                        verticalAlignment = Alignment.CenterVertically
                                                                    ) {
                                                                        Text(
                                                                            text = "عرض كل التسجيلات",
                                                                            fontSize = 10.5.sp,
                                                                            fontWeight = FontWeight.Bold,
                                                                            color = p.accentEmerald,
                                                                            maxLines = 1,
                                                                            overflow = TextOverflow.Ellipsis
                                                                        )
                                                                    }
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    } // end if (!selectedCameraIsRoom)
                                }
                                } // end else (non-CAMERA_NODE)
                            }

                            AppPage.EVENTS -> EventsPage(
                                cfg = serverCfg,
                                events = events,
                                faces = faces,
                                loadingState = loadingState,
                                nowEpochSec = sharedNowEpochSec,
                                topPad = pageTopClearance,
                                bottomPad = pageBottomClearance,
                                dockPromptClearance = sessionPromptClearance,
                                navOnTop = navOnTop,
                                requestedCategoryFilter = requestedEventsCategory,
                                onConsumeRequestedCategoryFilter = { requestedEventsCategory = null },
                                onRefresh = { scope.launch { refreshLocalOnly(force = true) } },
                                onPreview = { mediaPreviewState.value = it },
                                onOpenPersonProfile = { fid -> selectedProfileFaceIdState.value = fid },
                                onToast = ::toast
                            )

                            AppPage.RECORDINGS -> RecordingsPage(
                                cfg = serverCfg,
                                recordings = recordings,
                                faces = faces,
                                loadingState = loadingState,
                                nowEpochSec = sharedNowEpochSec,
                                topPad = pageTopClearance,
                                bottomPad = pageBottomClearance,
                                dockPromptClearance = sessionPromptClearance,
                                navOnTop = navOnTop,
                                initialFilter = requestedRecordingsFilter,
                                onConsumeInitialFilter = { requestedRecordingsFilter = null },
                                onRefresh = { scope.launch { refreshLocalOnly(force = true) } },
                                onPreview = { mediaPreviewState.value = it },
                                onOpenPersonProfile = { fid -> selectedProfileFaceIdState.value = fid },
                                onToast = ::toast
                            )

                            AppPage.SECURITY_HUB -> SecurityHubPage(
                                cfg = serverCfg,
                                faces = faces,
                                fullConfig = fullConfigJson,
                                schedules = schedules,
                                loadingState = loadingState,
                                suspiciousActive = aiSuspiciousActive || health?.suspiciousActive == true,
                                activeTab = activeSecurityTab,
                                onSelectTab = { activeSecurityTab = it },
                                topPad = pageTopClearance,
                                bottomPad = pageBottomClearance,
                                onPushLiveFrame = { evalJs("window.__pushLiveFrameNow && window.__pushLiveFrameNow();") },
                                onOpenPersonProfile = { fid -> selectedProfileFaceIdState.value = fid },
                                onSaveConfig = onUpdateConfig,
                                onToast = ::toast,
                                onRefresh = { scope.launch { refreshLocalOnly(force = true) } }
                            )

                            AppPage.SETTINGS -> SettingsPage(
                                cfg = serverCfg,
                                fullConfig = fullConfigJson,
                                health = health,
                                loadingState = loadingState,
                                topPad = pageTopClearance,
                                bottomPad = pageBottomClearance,
                                initialTab = requestedSettingsTab,
                                onConsumeInitialTab = { requestedSettingsTab = null },
                                onSaveLocal = { newCfg, showSavedToast ->
                                    val prevCfg = serverCfg
                                    val onlyLocalUiOrUpdatePrefChanged =
                                        newCfg.copy(
                                            darkMode = prevCfg.darkMode,
                                            navBarPosition = prevCfg.navBarPosition,
                                            disableAnimations = prevCfg.disableAnimations,
                                            autoCheckUpdates = prevCfg.autoCheckUpdates,
                                            doorbellFullScreenEnabled = prevCfg.doorbellFullScreenEnabled,
                                            doorbellRingTimeoutSec = prevCfg.doorbellRingTimeoutSec
                                        ) == prevCfg
                                    val endpointKeysChanged =
                                        newCfg.operationMode != prevCfg.operationMode ||
                                            newCfg.serverUrl != prevCfg.serverUrl ||
                                            newCfg.apiToken != prevCfg.apiToken
                                    if (endpointKeysChanged) {
                                        DoorRepository.clearTransientCaches()
                                    }
                                    onUpdateConfig(newCfg)
                                    if (!onlyLocalUiOrUpdatePrefChanged) {
                                        credsCheckTick++
                                        val shouldRunSvc = newCfg.alertsEnabled &&
                                            newCfg.resolvedDeviceRole() != DeviceRole.CAMERA_NODE &&
                                            (newCfg.operationMode == "pc_server" || newCfg.resolvedDeviceRole() == DeviceRole.HOME_SERVER_CLIENT || newCfg.cloudPollSeconds > 0 || newCfg.backgroundHeadlessAiEnabled || newCfg.pulsarInstantEnabled)
                                        onToggleAlertsService(shouldRunSvc)
                                        // Avoid double refreshAll(): endpointKeysChanged already re-triggers the LaunchedEffect!
                                        if (!endpointKeysChanged) {
                                            scope.launch { refreshLocalOnly(force = true) }
                                        }
                                    }
                                    if (showSavedToast) toast("تم حفظ الإعدادات")
                                },
                                onSaveServerConfig = { updatedJson ->
                                    scope.launch {
                                        if (DoorRepository.saveFullConfig(context, serverCfg, updatedJson)) {
                                            refreshLocalOnly(force = true)
                                            toast("تم حفظ إعدادات زر الغلق")
                                        } else {
                                            toast("تعذر حفظ الإعدادات")
                                        }
                                    }
                                },
                                onPauseStream = {
                                    keepSessionAlive = false
                                    sessionTerminatedByUser = true
                                    evalJs("window.__terminateSessionNow && window.__terminateSessionNow(true);")
                                    scope.launch { DoorRepository.terminateActiveSession(context, serverCfg, forceDisconnect = true) }
                                },
                                onRefresh = { scope.launch { refreshAll(manual = true) } },
                                onToast = ::toast
                            )
                                }
                                }
                            }
                        }

                        // ==================== MAGNETIC LANDING ZONE GUIDE (VISIBLE WHILE DRAGGING DOCK) ====================
                        androidx.compose.animation.AnimatedVisibility(
                            visible = isDraggingDock,
                            enter = AppMotion.fadeEnterFast(),
                            exit = AppMotion.fadeExitFast(),
                            modifier = Modifier
                                .align(if (dockSnapPreviewTop) Alignment.TopCenter else Alignment.BottomCenter)
                                .padding(horizontal = 12.dp, vertical = 10.dp)
                                .zIndex(11f)
                        ) {
                            Surface(
                                shape = RoundedCornerShape(22.dp),
                                color = p.accentEmerald.copy(alpha = if (p.isDark) 0.16f else 0.12f),
                                border = BorderStroke(1.5.dp, p.accentEmerald.copy(alpha = 0.72f)),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(with(density) { navDockHeightPx.toDp() }.coerceAtLeast(62.dp))
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxSize(),
                                    horizontalArrangement = Arrangement.Center,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = if (dockSnapPreviewTop) AppIcons.ChevronUp else AppIcons.ChevronDown,
                                        contentDescription = null,
                                        tint = p.accentEmerald,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = if (dockSnapPreviewTop) "إفلات للتثبيت في الأعلى" else "إفلات للتثبيت في الأسفل",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = p.accentEmerald
                                    )
                                }
                            }
                        }

                        // ==================== DRAGGABLE MAGNETIC-SNAP FLOATING TAB BAR DOCK ====================
                        val latestNavOnTop by rememberUpdatedState(navOnTop)
                        val latestDockTopY by rememberUpdatedState(dockTopAnchorY)
                        val latestDockBottomY by rememberUpdatedState(dockBottomAnchorY)
                        val latestDockReady by rememberUpdatedState(dockMeasuredReady)
                        val dockScale by animateFloatAsState(
                            targetValue = if (isDraggingDock) 1.025f else 1f,
                            animationSpec = AppMotion.fastSpatial(),
                            label = "dockDragScale"
                        )
                        val dockPositionMod = if (dockMeasuredReady && dockOffsetInitialized) {
                            Modifier
                                .align(Alignment.TopCenter)
                                .padding(horizontal = 12.dp)
                                .offset {
                                    val curY = liveDockDragY ?: dockOffsetY.value
                                    IntOffset(0, curY.roundToInt())
                                }
                        } else {
                            Modifier
                                .align(if (navOnTop) Alignment.TopCenter else Alignment.BottomCenter)
                                .padding(horizontal = 12.dp, vertical = 10.dp)
                        }

                        val dockHorizSwipeMinPx = with(density) { 44.dp.toPx() }
                        val hasCriticalAlert = remember(events) { events.any { EventsEngine.isSuspiciousEvent(it) } }
                        val imeInsets = WindowInsets.ime
                        val isImeVisible by remember(imeInsets, density) {
                            derivedStateOf { imeInsets.getBottom(density) > 0 }
                        }
                        if (!roomCameraFullscreen && (navOnTop || !isImeVisible)) {
                        FloatingDockHost(
                            pagerState = pagerState,
                            activePageProvider = activePageProvider,
                            programmaticTargetProvider = programmaticTargetProvider,
                            hasCriticalAlert = hasCriticalAlert,
                            hasSuspiciousAlert = aiSuspiciousActive || health?.suspiciousActive == true,
                            navOnTop = navOnTop,
                            isDragging = isDraggingDock,
                            onSelect = { page -> requestNavigateToPage(page) },
                            modifier = dockPositionMod
                                .zIndex(12f)
                                .graphicsLayer {
                                    scaleX = dockScale
                                    scaleY = dockScale
                                }
                                .onSizeChanged { if (it.height > 0 && abs(it.height - navDockHeightPx) > 4) navDockHeightPx = it.height }
                                .pointerInput(Unit) {
                                    awaitEachGesture {
                                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                        if (!latestDockReady) return@awaitEachGesture
                                        val pointerId = down.id
                                        val touchSlop = viewConfiguration.touchSlop
                                        var totalDx = 0f
                                        var totalDy = 0f
                                        var dragging = false
                                        var swipingHoriz = false
                                        val startOnTop = latestNavOnTop
                                        var curY = if (startOnTop) latestDockTopY else latestDockBottomY
                                        var prevTimeMs = down.uptimeMillis
                                        var velocityY = 0f
                                        var lastPreviewTop = startOnTop
                                        var releasedCleanly = false

                                        while (true) {
                                            val event = awaitPointerEvent(pass = PointerEventPass.Initial)
                                            val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                                            if (!change.pressed) {
                                                releasedCleanly = true
                                                if (dragging) {
                                                    change.consume()
                                                    val minY = latestDockTopY
                                                    val maxY = latestDockBottomY
                                                    val snapToTop = SessionLifecyclePolicy.decideDockSnapToTop(
                                                        currentY = curY,
                                                        minY = minY,
                                                        maxY = maxY,
                                                        startedOnTop = startOnTop,
                                                        velocityYPxPerSec = velocityY
                                                    )
                                                    val targetY = if (snapToTop) minY else maxY
                                                    val releaseY = curY
                                                    if (snapToTop != startOnTop) {
                                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                        val nextPos = if (snapToTop) "top" else "bottom"
                                                        onUpdateConfig(latestServerCfg.copy(navBarPosition = nextPos))
                                                    }
                                                    scope.launch {
                                                        dockOffsetY.snapTo(releaseY)
                                                        liveDockDragY = null
                                                        isDraggingDock = false
                                                        dockOffsetY.animateTo(
                                                            targetValue = targetY,
                                                            animationSpec = AppMotion.defaultSpatial(latestMotionScheme)
                                                        )
                                                    }
                                                } else if (swipingHoriz) {
                                                    change.consume()
                                                    val nextIdx = SessionLifecyclePolicy.resolveSwipeTabIndex(
                                                        currentIndex = activePageProvider().ordinal,
                                                        pageCount = AppPage.entries.size,
                                                        deltaXPx = totalDx,
                                                        minSwipePx = dockHorizSwipeMinPx,
                                                        isRtl = latestIsRtl
                                                    )
                                                    if (nextIdx != null) {
                                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                        requestNavigateToPage(AppPage.entries[nextIdx])
                                                    }
                                                }
                                                break
                                            }

                                            val delta = change.positionChange()
                                            val nowMs = change.uptimeMillis
                                            val dtMs = (nowMs - prevTimeMs).coerceAtLeast(1L)
                                            prevTimeMs = nowMs

                                            if (!dragging && !swipingHoriz) {
                                                totalDx += delta.x
                                                totalDy += delta.y
                                                if (abs(totalDy) > touchSlop && abs(totalDy) > abs(totalDx) * 1.15f) {
                                                    dragging = true
                                                    isDraggingDock = true
                                                    val minY = latestDockTopY
                                                    val maxY = latestDockBottomY
                                                    curY = (dockOffsetY.value + totalDy).coerceIn(minY, maxY)
                                                    liveDockDragY = curY
                                                    lastPreviewTop = SessionLifecyclePolicy.decideDockSnapToTop(
                                                        currentY = curY,
                                                        minY = minY,
                                                        maxY = maxY,
                                                        startedOnTop = startOnTop,
                                                        velocityYPxPerSec = 0f
                                                    )
                                                    dockSnapPreviewTop = lastPreviewTop
                                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                    change.consume()
                                                } else if (abs(totalDx) > touchSlop * 1.3f && abs(totalDx) > abs(totalDy) * 1.35f) {
                                                    swipingHoriz = true
                                                    change.consume()
                                                }
                                            } else if (swipingHoriz) {
                                                totalDx += delta.x
                                                change.consume()
                                            } else {
                                                val minY = latestDockTopY
                                                val maxY = latestDockBottomY
                                                val dy = delta.y
                                                if (dy != 0f) {
                                                    val instVel = dy * 1000f / dtMs.toFloat()
                                                    velocityY = velocityY * 0.45f + instVel * 0.55f
                                                    curY = (curY + dy).coerceIn(minY, maxY)
                                                    liveDockDragY = curY
                                                    val nextPreview = SessionLifecyclePolicy.decideDockSnapToTop(
                                                        currentY = curY,
                                                        minY = minY,
                                                        maxY = maxY,
                                                        startedOnTop = startOnTop,
                                                        velocityYPxPerSec = 0f
                                                    )
                                                    if (nextPreview != lastPreviewTop) {
                                                        lastPreviewTop = nextPreview
                                                        dockSnapPreviewTop = nextPreview
                                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                    }
                                                }
                                                change.consume()
                                            }
                                        }
                                        // Safety cleanup if gesture was cancelled unexpectedly (e.g., incoming call/dialog)
                                        if (dragging && !releasedCleanly) {
                                            val cancelY = curY
                                            val fallbackY = if (latestNavOnTop) latestDockTopY else latestDockBottomY
                                            scope.launch {
                                                dockOffsetY.snapTo(cancelY)
                                                liveDockDragY = null
                                                isDraggingDock = false
                                                dockOffsetY.animateTo(fallbackY, AppMotion.defaultSpatial(latestMotionScheme))
                                            }
                                        }
                                    }
                                }
                        )
                        }

                        // ==================== FLOATING SIDE CAMERA REBOOT PROGRESS BOX (ABOVE FLOATING DOCK) ====================
                        // Scoped host collects 5fps countdown ticks locally — 0 recompositions of SmartDoorCamRoot!
                        CameraRebootOverlayHost(
                            visible = isCameraRebooting && pendingSessionPrompt == null,
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(
                                    end = 14.dp,
                                    start = 14.dp,
                                    bottom = if (navOnTop) 72.dp else sessionPromptClearance
                                )
                                .zIndex(13f),
                            onToast = ::toast
                        )

                        // Soft tap-to-dismiss backdrop behind the floating session confirmation box
                        androidx.compose.animation.AnimatedVisibility(
                            visible = pendingSessionPrompt != null,
                            enter = AppMotion.fadeEnterDefault(),
                            exit = AppMotion.fadeExitDefault(),
                            modifier = Modifier.fillMaxSize().zIndex(14f)
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(Color.Black.copy(alpha = 0.24f))
                                    .clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = null
                                    ) { pendingSessionPrompt = null }
                            )
                        }

                        // ==================== FLOATING SESSION EXIT / KEEP-ALIVE PROMPT BOX ====================
                        // Logical directional motion: Bottom dock enters UP from bottom (+Y -> 0) & exits DOWN (0 -> +Y);
                        // Top dock mirrors cleanly (-Y -> 0 enter, 0 -> -Y exit).
                        androidx.compose.animation.AnimatedVisibility(
                            visible = pendingSessionPrompt != null,
                            enter = AppMotion.edgeFloatingEnter(navOnTop),
                            exit = AppMotion.edgeFloatingExit(navOnTop),
                            modifier = Modifier
                                .align(if (navOnTop) Alignment.TopCenter else Alignment.BottomCenter)
                                .padding(
                                    start = 12.dp,
                                    end = 12.dp,
                                    top = if (navOnTop) sessionPromptClearance else 0.dp,
                                    bottom = if (navOnTop) 0.dp else sessionPromptClearance
                                )
                                .zIndex(15f)
                        ) {
                            renderedSessionPrompt?.let { promptAction ->
                                SessionExitFloatingBox(
                                    action = promptAction,
                                    busy = terminatingSession,
                                    onConfirmTerminate = { confirmSessionTerminate() },
                                    onKeepSession = { confirmSessionKeepAlive() },
                                    onDismiss = { pendingSessionPrompt = null }
                                )
                            }
                        }
                    }
                }

            // Zero-overlap Smart Floating Toast Pill: docks on the OPPOSITE edge from FloatingNavDock & SessionExitFloatingBox!
            val toastPlacement = SessionLifecyclePolicy.decideToastPlacement(isFullscreen = isFullscreen, navOnTop = navOnTop)
            val toastAlignment = if (toastPlacement == ToastPlacement.BOTTOM_OVERLAY) Alignment.BottomCenter else Alignment.TopCenter
            val toastModifier = when (toastPlacement) {
                ToastPlacement.TOP_OVERLAY -> Modifier
                    .align(toastAlignment)
                    .statusBarsPadding()
                    .padding(top = 76.dp, start = 16.dp, end = 16.dp)
                ToastPlacement.TOP_FULLSCREEN_SAFE -> Modifier
                    .align(toastAlignment)
                    .statusBarsPadding()
                    .padding(top = if (showFullscreenHud) 68.dp else 18.dp, start = 20.dp, end = 20.dp)
                ToastPlacement.BOTTOM_OVERLAY -> Modifier
                    .align(toastAlignment)
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(bottom = 14.dp, start = 16.dp, end = 16.dp)
            }
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = toastModifier.zIndex(30f)
            ) { data ->
                Surface(
                    onClick = { data.dismiss() },
                    shape = RoundedCornerShape(16.dp),
                    color = if (p.isDark) Color(0xF0222831) else Color(0xF2151B23),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.14f)),
                    shadowElevation = 8.dp,
                    modifier = Modifier.widthIn(max = 360.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(p.accentEmerald)
                        )
                        Text(
                            text = data.visuals.message,
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            lineHeight = 16.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                    }
                }
            }

            if (roomCameraFullscreen) {
                RoomCameraFullscreenOverlay(
                    cfg = serverCfg,
                    rotationDeg = serverCfg.roomCameraRotationDeg,
                    isLandscapeFullscreen = isLandscapeFullscreen,
                    onToggleLandscape = { isLandscapeFullscreen = !isLandscapeFullscreen },
                    onRotateCamera = {
                        val nextRot = (serverCfg.roomCameraRotationDeg + 90) % 360
                        onUpdateConfig(serverCfg.copy(roomCameraRotationDeg = nextRot))
                    },
                    onExitFullscreen = {
                        isLandscapeFullscreen = false
                        roomCameraFullscreen = false
                    },
                    onToast = ::toast,
                    onSavedMedia = { scope.launch { refreshLocalOnly(force = true) } }
                )
            }
        }
    }

    // Isolated modal host: opening PersonProfileScreen or MediaPreviewDialog triggers ZERO SmartDoorCamRoot recompositions!
    DialogOverlayScope {
        selectedProfileFaceIdState.value?.let { activeFid ->
            PersonProfileScreen(
                cfg = serverCfg,
                faceId = activeFid,
                cachedFaces = faces,
                allEvents = events,
                nowEpochSec = sharedNowEpochSec,
                onBack = { selectedProfileFaceIdState.value = null },
                onPreview = { mediaPreviewState.value = it },
                onRefreshGlobal = { scope.launch { refreshLocalOnly(force = true) } },
                onToast = ::toast
            )
        }

        mediaPreviewState.value?.let { req ->
            MediaPreviewDialog(
                cfg = serverCfg,
                req = req,
                onDismiss = { mediaPreviewState.value = null },
                onToast = ::toast,
                onDeleted = { scope.launch { refreshLocalOnly(force = true) } },
                onRenamed = { scope.launch { refreshLocalOnly(force = true) } }
            )
        }
    }

    if (confirmOverlayRebootDialog) {
        SmartActionDialog(
            title = "إعادة تشغيل الكاميرا",
            icon = AppIcons.Power,
            isDanger = true,
            bodyText = "ستُعاد تشغيل الكاميرا عن بُعد وتعود للعمل خلال 25 ثانية دون حذف أي إعدادات أو تسجيلات.",
            onDismiss = { confirmOverlayRebootDialog = false },
            confirmLabel = "نعم، أعد التشغيل",
            onConfirm = {
                confirmOverlayRebootDialog = false
                keepSessionAlive = false
                evalJs("window.__prepareForFlush && window.__prepareForFlush();")
                CameraRebootController.startReboot(
                    context = context,
                    cfg = latestServerCfg,
                    autoReconnectOnFinish = true,
                    onFeedback = ::toast
                )
            }
        )
    }

    // Unified Physical Door Safety Confirmation Dialog (strictly hidden behind AppLockOverlay until unlocked!)
    val activeConfirmReason: String? = if (appIsLocked) {
        null
    } else {
        externalConfirmDoorReason ?: if (confirmCellularOpenDialog) DoorSecurityGate.REASON_CELLULAR else null
    }
    if (activeConfirmReason != null) {
        val (dlgTitle, dlgBody) = when (activeConfirmReason) {
            DoorSecurityGate.REASON_LOCKED ->
                "تأكيد فتح الباب" to "هل تريد فتح باب المنزل الآن؟"
            DoorSecurityGate.REASON_APP_LOCK ->
                "تأكيد فتح الباب" to "حماية الباب مفعّلة. اضغط متابعة للتحقق من الهوية وفتح الباب."
            DoorSecurityGate.REASON_SAFE_MODE ->
                "تأكيد فتح الباب" to "وضع الأمان مفعّل. هل تريد فتح باب المنزل الآن؟"
            else ->
                "تأكيد فتح الباب" to "أنت تستخدم بيانات الجوال حالياً. هل تريد فتح باب المنزل الآن؟"
        }
        val dismissConfirm = {
            confirmCellularOpenDialog = false
            onClearExternalConfirmDoor()
        }
        SmartActionDialog(
            title = dlgTitle,
            icon = AppIcons.LockOpen,
            iconTint = p.accentEmerald,
            confirmColor = p.accentEmerald,
            confirmContentColor = Color.White,
            bodyText = dlgBody,
            onDismiss = dismissConfirm,
            confirmLabel = "نعم، افتح الباب",
            onConfirm = {
                dismissConfirm()
                val lockCfg = AppLockManager.settings.value
                if (lockCfg.enabled && lockCfg.requireAuthForDoorOpen) {
                    pendingDoorReAuth = true
                } else if (!openingDoor && DoorSecurityGate.tryAcquireDoorCommand()) {
                    openingDoor = true
                    val wasDoorbellCall = doorbellAnsweredSession
                    scope.launch {
                        try {
                            val (ok, msg) = DoorRepository.openDoor(context, serverCfg)
                            if (ok && wasDoorbellCall) {
                                terminateSessionImmediately()
                                toast("تم فتح الباب وإنهاء المكالمة")
                            } else {
                                toast(msg)
                            }
                            delay(400)
                            refreshLocalOnly(force = true)
                        } finally {
                            openingDoor = false
                            DoorSecurityGate.releaseDoorCommand()
                        }
                    }
                }
            }
        )
    }

    if (pendingDoorReAuth) {
        ReAuthGateDialog(
            title = "تأكيد فتح الباب",
            subtitle = "تحقق من هويتك بالبصمة أو رمز PIN قبل فتح باب المنزل",
            onDismiss = { pendingDoorReAuth = false },
            onVerified = {
                pendingDoorReAuth = false
                if (!openingDoor && DoorSecurityGate.tryAcquireDoorCommand()) {
                    openingDoor = true
                    val wasDoorbellCall = doorbellAnsweredSession
                    scope.launch {
                        try {
                            val (ok, msg) = DoorRepository.openDoor(context, serverCfg)
                            if (ok && wasDoorbellCall) {
                                terminateSessionImmediately()
                                toast("تم فتح الباب وإنهاء المكالمة")
                            } else {
                                toast(msg)
                            }
                            delay(400)
                            refreshLocalOnly(force = true)
                        } finally {
                            openingDoor = false
                            DoorSecurityGate.releaseDoorCommand()
                        }
                    }
                }
            }
        )
    }
}

// ==================== TOP HEADER CARD, FLOATING NAVIGATION DOCK & COMPACT UI HELPERS ====================

private class RootBackNavRefs {
    var requestAppExit: (() -> Unit)? = null
    var navigateToLive: (() -> Unit)? = null
}

@Composable
private fun LiveAiOverlayCanvas(
    activePoly: List<Pair<Float, Float>>,
    roiEditing: Boolean,
    modifier: Modifier = Modifier
) {
    // Scoped collector so 5-10fps AI bounding-box ticks ONLY redraw this Canvas (ZERO SmartDoorCamRoot recompositions!)
    val aiOverlay by OnDeviceVisionEngine.overlayState.collectAsState()
    val roiDashEffect = remember { PathEffect.dashPathEffect(floatArrayOf(12f, 10f)) }
    val faceTextPaint = remember {
        android.graphics.Paint().apply {
            color = android.graphics.Color.WHITE
            textSize = 28f
            isAntiAlias = true
            isFakeBoldText = true
        }
    }
    val faceBgPaint = remember {
        android.graphics.Paint().apply { isAntiAlias = true }
    }
    val roiPath = remember { Path() }

    Canvas(modifier = modifier) {
        if (activePoly.size >= 2) {
            roiPath.reset()
            roiPath.moveTo(activePoly[0].first * size.width, activePoly[0].second * size.height)
            for (i in 1 until activePoly.size) {
                roiPath.lineTo(activePoly[i].first * size.width, activePoly[i].second * size.height)
            }
            if (activePoly.size >= 3) roiPath.close()
            val strokeColor = when {
                roiEditing -> Color(0xFFF59E0B)
                aiOverlay.suspiciousActive -> Color(0xFFEF4444)
                else -> Color(0x883B82F6)
            }
            drawPath(
                path = roiPath,
                color = strokeColor,
                style = Stroke(
                    width = if (roiEditing) 5f else 2.5f,
                    pathEffect = roiDashEffect
                )
            )
            if (roiEditing) {
                activePoly.forEach { (px, py) ->
                    drawCircle(Color(0xFFF59E0B), radius = 10f, center = Offset(px * size.width, py * size.height))
                }
            }
        }

        for (f in aiOverlay.faces) {
            val fx = f.bboxNorm[0] * size.width
            val fy = f.bboxNorm[1] * size.height
            val fw = f.bboxNorm[2] * size.width
            val fh = f.bboxNorm[3] * size.height
            val boxColor = when {
                f.known -> Color(0xFF10B981)
                aiOverlay.suspiciousActive -> Color(0xFFEF4444)
                else -> Color(0xFFF59E0B)
            }
            drawRect(
                color = boxColor,
                topLeft = Offset(fx, fy),
                size = Size(fw, fh),
                style = Stroke(width = 4f)
            )
            val lbl = if (f.known) "${f.name} ${(f.score * 100).toInt()}%" else "مجهول"
            val tw = faceTextPaint.measureText(lbl) + 18f
            faceBgPaint.color = when {
                f.known -> android.graphics.Color.parseColor("#CC059669")
                aiOverlay.suspiciousActive -> android.graphics.Color.parseColor("#CCDC2626")
                else -> android.graphics.Color.parseColor("#CCD97706")
            }
            val topTag = (fy - 36f).coerceAtLeast(4f)
            drawContext.canvas.nativeCanvas.drawRoundRect(
                fx, topTag, fx + tw, topTag + 34f, 8f, 8f, faceBgPaint
            )
            drawContext.canvas.nativeCanvas.drawText(lbl, fx + 9f, topTag + 25f, faceTextPaint)
        }
    }
}

@Composable
private fun CameraRebootStatusText(
    format: (sending: Boolean, remainingSec: Int) -> String,
    color: Color,
    fontSize: androidx.compose.ui.unit.TextUnit,
    fontWeight: FontWeight,
    textAlign: TextAlign? = null
) {
    val st by CameraRebootController.state.collectAsState()
    Text(
        text = format(st.sending, st.remainingSec),
        color = color,
        fontSize = fontSize,
        fontWeight = fontWeight,
        textAlign = textAlign,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
    )
}

@Composable
private fun CameraRebootOverlayHost(
    visible: Boolean,
    modifier: Modifier,
    onToast: (String) -> Unit
) {
    androidx.compose.animation.AnimatedVisibility(
        visible = visible,
        enter = AppMotion.bottomSheetEnter(extraTravelPx = 32),
        exit = AppMotion.bottomSheetExit(extraTravelPx = 32),
        modifier = modifier
    ) {
        val rebootState by CameraRebootController.state.collectAsState()
        CameraRebootFloatingBox(
            state = rebootState,
            onTap = {
                onToast(CameraRebootMath.formatBlockingConnectMessage(rebootState.sending, rebootState.remainingSec))
            }
        )
    }
}

/**
 * Lazy-once + keep-alive tab wrapper for HorizontalPager(beyondViewportPageCount = 4):
 * - Unvisited tabs render a 1-node opaque placeholder (0ms cold-start cost, 0 offscreen decodes/shimmers).
 * - Visited tabs stay warm in memory and isolate `LocalPageVisible` via `derivedStateOf` so non-participating
 *   tabs undergo ZERO recompositions on tab switches!
 */
@Composable
private fun LazyKeepAlivePageHost(
    page: AppPage,
    visitedPages: Map<AppPage, Boolean>,
    activePageProvider: () -> AppPage,
    bgColor: Color,
    content: @Composable () -> Unit
) {
    val mounted by remember(page) { derivedStateOf { visitedPages[page] == true || activePageProvider() == page } }
    if (!mounted) {
        Box(modifier = Modifier.fillMaxSize().background(bgColor))
    } else {
        val isVisible by remember(page) { derivedStateOf { activePageProvider() == page } }
        CompositionLocalProvider(LocalPageVisible provides isVisible) {
            content()
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FloatingDockHost(
    pagerState: PagerState,
    activePageProvider: () -> AppPage,
    programmaticTargetProvider: () -> Int?,
    hasCriticalAlert: Boolean,
    hasSuspiciousAlert: Boolean,
    navOnTop: Boolean,
    isDragging: Boolean,
    onSelect: (AppPage) -> Unit,
    modifier: Modifier = Modifier
) {
    val dockDisplayPage by remember(pagerState) {
        derivedStateOf {
            val active = activePageProvider()
            if (programmaticTargetProvider() != null) active
            else AppPage.entries.getOrElse(pagerState.currentPage) { active }
        }
    }
    FloatingNavDock(
        activePage = dockDisplayPage,
        hasCriticalAlert = hasCriticalAlert,
        hasSuspiciousAlert = hasSuspiciousAlert,
        navOnTop = navOnTop,
        isDragging = isDragging,
        onSelect = onSelect,
        modifier = modifier
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TopHeaderHost(
    pagerState: PagerState,
    activePageProvider: () -> AppPage,
    events: List<DoorEventItem>,
    recordings: List<RecordingItem>,
    faces: List<FaceItem>,
    schedules: List<ScheduleItem>,
    activeSecurityTab: SecurityHubTab,
    health: HealthStatus?,
    aiSuspiciousActive: Boolean,
    aiSuspiciousReason: String,
    netKind: NetworkKind,
    darkMode: Boolean,
    isStandalone: Boolean,
    loadingState: AppLoadingState,
    isCameraSessionActive: Boolean,
    isTerminatingSession: Boolean,
    headerRefreshRunning: Boolean,
    onTerminateSession: () -> Unit,
    onToggleDarkMode: () -> Unit,
    onRefreshForPage: (syncFacesNow: Boolean) -> Unit
) {
    val p = LocalAppPalette.current
    val headerActivePage by remember(pagerState) {
        derivedStateOf { AppPage.entries.getOrElse(pagerState.currentPage) { activePageProvider() } }
    }
    val faceSyncing by remember {
        FaceSyncManager.status.map { it.syncing }.distinctUntilChanged()
    }.collectAsState(initial = FaceSyncManager.status.value.syncing)
    val updateHeaderMeta by remember {
        AppUpdateDownloader.state
            .map { it.hasAvailableUpdate to it.release?.tagName }
            .distinctUntilChanged()
    }.collectAsState(
        initial = AppUpdateDownloader.state.value.hasAvailableUpdate to AppUpdateDownloader.state.value.release?.tagName
    )
    val eventsHeaderStats = remember(events) {
        var media = 0
        var sus = 0
        var missed = 0
        for (ev in events) {
            if (EventsEngine.hasMedia(ev)) media++
            if (EventsEngine.matchesCategory(ev, "suspicious")) sus++
            if (EventsEngine.isMissedDoorbellEvent(ev)) missed++
        }
        intArrayOf(events.size, media, sus, missed)
    }
    val recordingsHeaderStats = remember(recordings) {
        var photos = 0
        var videos = 0
        var bytes = 0L
        for (rec in recordings) {
            if (rec.kind == "video") videos++ else photos++
            bytes += rec.sizeBytes.coerceAtLeast(0L)
        }
        Triple(photos, videos, bytes)
    }

    val susNowHeader = aiSuspiciousActive || health?.suspiciousActive == true
    val isLiveLoadingHeader = health == null && !loadingState.initialHealthLoaded
    val liveStatusAccent = when {
        susNowHeader -> p.dangerRed
        isCameraSessionActive -> p.accentEmerald
        isLiveLoadingHeader -> p.accentEmerald
        health?.deviceOnline == true -> p.accentEmerald
        else -> p.dangerRed
    }
    val topHeaderContext = when (headerActivePage) {
        AppPage.LIVE -> TopHeaderContext(
            page = AppPage.LIVE,
            title = "كاميرا الباب الذكية",
            subtitle = "",
            icon = if (susNowHeader) AppIcons.ShieldAlert else AppIcons.Video,
            accent = liveStatusAccent,
            showLiveCameraMeta = true,
            showAlertDot = susNowHeader,
            isLoading = isLiveLoadingHeader,
            refreshContentDesc = "تحديث"
        )
        AppPage.EVENTS -> {
            val evLoading = !loadingState.initialLocalLoaded && events.isEmpty()
            TopHeaderContext(
                page = AppPage.EVENTS,
                title = "الأحداث والتنبيهات",
                subtitle = HeaderContextPolicy.buildEventsSubtitle(
                    totalCount = eventsHeaderStats[0],
                    mediaCount = eventsHeaderStats[1],
                    suspiciousCount = eventsHeaderStats[2],
                    isLoading = evLoading,
                    missedCount = eventsHeaderStats[3]
                ),
                icon = AppIcons.Bell,
                accent = if (susNowHeader) p.dangerRed else p.accentEmerald,
                showLiveCameraMeta = false,
                showAlertDot = susNowHeader,
                isLoading = evLoading,
                refreshContentDesc = "تحديث الأحداث"
            )
        }
        AppPage.RECORDINGS -> {
            val recLoading = !loadingState.initialLocalLoaded && recordings.isEmpty()
            TopHeaderContext(
                page = AppPage.RECORDINGS,
                title = "مكتبة التسجيلات",
                subtitle = HeaderContextPolicy.buildRecordingsSubtitle(
                    totalCount = recordings.size,
                    photoCount = recordingsHeaderStats.first,
                    videoCount = recordingsHeaderStats.second,
                    totalBytes = recordingsHeaderStats.third,
                    isLoading = recLoading
                ),
                icon = AppIcons.Film,
                accent = p.accentBlue,
                showLiveCameraMeta = false,
                showAlertDot = false,
                isLoading = recLoading,
                refreshContentDesc = "تحديث التسجيلات"
            )
        }
        AppPage.SECURITY_HUB -> {
            val secLoading = !loadingState.initialLocalLoaded && faces.isEmpty() && schedules.isEmpty()
            TopHeaderContext(
                page = AppPage.SECURITY_HUB,
                title = "مركز الأمان",
                subtitle = HeaderContextPolicy.buildSecuritySubtitle(
                    tabKey = activeSecurityTab.name,
                    facesCount = faces.size,
                    schedulesCount = schedules.size,
                    suspiciousActive = susNowHeader,
                    isLoading = secLoading
                ),
                icon = if (susNowHeader) AppIcons.ShieldAlert else AppIcons.ShieldCheck,
                accent = if (susNowHeader) p.dangerRed else p.accentEmerald,
                showLiveCameraMeta = false,
                showAlertDot = susNowHeader && activeSecurityTab == SecurityHubTab.SUSPICIOUS,
                isLoading = secLoading,
                refreshContentDesc = if (activeSecurityTab == SecurityHubTab.FACES) "مزامنة الوجوه والتحديث" else "تحديث الأمان"
            )
        }
        AppPage.SETTINGS -> TopHeaderContext(
            page = AppPage.SETTINGS,
            title = "الإعدادات",
            subtitle = HeaderContextPolicy.buildSettingsSubtitle(
                versionName = BuildConfig.VERSION_NAME,
                hasAvailableUpdate = updateHeaderMeta.first,
                latestTag = updateHeaderMeta.second,
                isConnected = health?.ok == true,
                isDirectCloud = isStandalone
            ),
            icon = AppIcons.Settings,
            accent = if (updateHeaderMeta.first) p.accentEmerald else p.textMain,
            showLiveCameraMeta = false,
            showAlertDot = updateHeaderMeta.first,
            isLoading = false,
            refreshContentDesc = "تحديث البيانات"
        )
    }
    val headerRefreshing = loadingState.isManualRefreshing ||
        headerRefreshRunning ||
        (headerActivePage == AppPage.SECURITY_HUB && activeSecurityTab == SecurityHubTab.FACES && faceSyncing)

    TopAppHeaderCard(
        headerContext = topHeaderContext,
        health = health,
        aiSuspiciousActive = aiSuspiciousActive,
        aiSuspiciousReason = aiSuspiciousReason,
        netKind = netKind,
        darkMode = darkMode,
        isHealthLoading = isLiveLoadingHeader,
        isRefreshing = headerRefreshing,
        isSessionActive = isCameraSessionActive,
        isTerminatingSession = isTerminatingSession,
        onTerminateSession = onTerminateSession,
        onToggleDarkMode = onToggleDarkMode,
        onRefreshAll = {
            onRefreshForPage(headerActivePage == AppPage.SECURITY_HUB && activeSecurityTab == SecurityHubTab.FACES)
        }
    )
}

@Immutable
private data class TopHeaderContext(
    val page: AppPage,
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
    val accent: Color,
    val showLiveCameraMeta: Boolean = false,
    val showAlertDot: Boolean = false,
    val isLoading: Boolean = false,
    val refreshContentDesc: String = "تحديث"
)

@Composable
private fun TopAppHeaderCard(
    headerContext: TopHeaderContext,
    health: HealthStatus?,
    aiSuspiciousActive: Boolean,
    aiSuspiciousReason: String,
    netKind: NetworkKind,
    darkMode: Boolean,
    isHealthLoading: Boolean = false,
    isRefreshing: Boolean = false,
    isSessionActive: Boolean = false,
    isTerminatingSession: Boolean = false,
    onTerminateSession: () -> Unit,
    onToggleDarkMode: () -> Unit,
    onRefreshAll: () -> Unit
) {
    val p = LocalAppPalette.current
    val isOnline = health?.deviceOnline == true
    val susNow = aiSuspiciousActive || health?.suspiciousActive == true
    val susMsg = aiSuspiciousReason.ifBlank { health?.suspiciousReason ?: "سلوك مشبوه" }
    val netColor = if (netKind == NetworkKind.CELLULAR) p.accentBlue else p.accentEmerald
    val cardBorderColor by animateColorAsState(
        targetValue = when {
            susNow -> p.dangerRed.copy(alpha = 0.55f)
            isSessionActive -> p.accentEmerald.copy(alpha = 0.48f)
            else -> p.border
        },
        animationSpec = AppMotion.fastEffects(),
        label = "headerBorderColor"
    )
    val motionScheme = MaterialTheme.motionScheme

    // Strictly uniform geometry across ALL 5 tabs (0px height delta -> 0 Box(weight(1f)) resize -> 0 tab-switch jank!)
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = p.surface,
        border = BorderStroke(
            width = if (susNow || isSessionActive) 1.2.dp else 1.dp,
            color = cardBorderColor
        ),
        shadowElevation = if (p.isDark) 2.dp else 3.5.dp,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 5.dp, bottom = 2.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            // Row 1: Contextual Page Identity (LIVE camera header OR active tab identity/stats) + Theme & Unified Refresh
            val headerSnapshots = remember { EnumMap<AppPage, TopHeaderContext>(AppPage::class.java) }
            headerSnapshots[headerContext.page] = headerContext
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Keyed strictly on AppPage with SizeTransform disabled (.using(null)) so tab switches NEVER animate header height!
                AnimatedContent(
                    targetState = headerContext.page,
                    transitionSpec = {
                        (fadeIn(animationSpec = AppMotion.fastEffects(motionScheme)) +
                            slideInVertically(animationSpec = AppMotion.fastSpatial(motionScheme)) { it / 5 })
                            .togetherWith(fadeOut(animationSpec = AppMotion.fastEffects(motionScheme)))
                            .using(null)
                    },
                    modifier = Modifier.weight(1f),
                    label = "topHeaderIdentity"
                ) { targetPage ->
                    val ctxState = if (targetPage == headerContext.page) {
                        headerContext
                    } else {
                        headerSnapshots[targetPage] ?: headerContext
                    }
                    val accentColor = ctxState.accent
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(modifier = Modifier.size(36.dp)) {
                            if (ctxState.showLiveCameraMeta && isHealthLoading && !susNow) {
                                SkeletonBox(modifier = Modifier.fillMaxSize(), shape = RoundedCornerShape(12.dp))
                            } else {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = accentColor.copy(alpha = if (p.isDark) 0.16f else 0.11f),
                                    border = BorderStroke(1.dp, accentColor.copy(alpha = 0.26f)),
                                    modifier = Modifier.fillMaxSize()
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            imageVector = ctxState.icon,
                                            contentDescription = null,
                                            tint = accentColor,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                                if (ctxState.showLiveCameraMeta || ctxState.showAlertDot) {
                                    Box(
                                        modifier = Modifier
                                            .size(9.dp)
                                            .align(Alignment.BottomEnd)
                                            .clip(CircleShape)
                                            .background(accentColor)
                                            .border(1.5.dp, p.surface, CircleShape)
                                    )
                                }
                            }
                        }

                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(1.5.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = ctxState.title,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.5.sp,
                                    color = p.textMain,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                if (ctxState.showLiveCameraMeta) {
                                    Surface(
                                        shape = RoundedCornerShape(999.dp),
                                        color = netColor.copy(alpha = if (p.isDark) 0.16f else 0.12f),
                                        border = BorderStroke(0.75.dp, netColor.copy(alpha = 0.26f))
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                                        ) {
                                            Icon(
                                                imageVector = AppIcons.Wifi,
                                                contentDescription = null,
                                                tint = netColor,
                                                modifier = Modifier.size(10.5.dp)
                                            )
                                            Text(
                                                text = netKind.arabicLabel,
                                                fontSize = 9.5.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = netColor,
                                                maxLines = 1
                                            )
                                        }
                                    }
                                }
                            }

                            if (ctxState.showLiveCameraMeta) {
                                // LIVE page: cloud connectivity & storage subtitle (calm skeleton while loading)
                                when {
                                    susNow -> {
                                        Text(
                                            text = susMsg,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = p.dangerRed,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    health == null -> {
                                        SkeletonContainer(announcementAr = "جاري فحص حالة الكاميرا") {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                modifier = Modifier.padding(vertical = 2.dp)
                                            ) {
                                                SkeletonPill(width = 44.dp, height = 10.dp)
                                                SkeletonTextLine(width = 88.dp, height = 10.dp)
                                            }
                                        }
                                    }
                                    health.ok != true -> {
                                        Text(
                                            text = health.error ?: "تحقق من الإنترنت أو الإعدادات",
                                            fontSize = 11.sp,
                                            color = p.textMuted,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    else -> {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                                        ) {
                                            Text(
                                                text = if (isOnline) "الكاميرا جاهزة" else "غير متصلة",
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = if (isOnline) p.accentEmerald else p.dangerRed,
                                                maxLines = 1
                                            )
                                            Text("•", fontSize = 11.sp, color = p.borderStrong)
                                            Text(
                                                text = "الذاكرة ${health.sdFreeGb} GB",
                                                fontSize = 10.5.sp,
                                                color = p.textMuted,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                            } else if (ctxState.isLoading) {
                                // Zero raw loading text per AGENTS.md §1 — calm RTL shimmer placeholder until hydrated
                                SkeletonContainer(announcementAr = ctxState.subtitle) {
                                    Box(modifier = Modifier.padding(vertical = 2.dp)) {
                                        SkeletonTextLine(width = 136.dp, height = 10.dp)
                                    }
                                }
                            } else {
                                // Contextual page stats subtitle (Events / Recordings / Security / Settings)
                                Text(
                                    text = ctxState.subtitle,
                                    fontSize = 11.sp,
                                    fontWeight = if (ctxState.showAlertDot) FontWeight.SemiBold else FontWeight.Medium,
                                    color = when {
                                        ctxState.showAlertDot && ctxState.page == AppPage.SETTINGS -> p.accentEmerald
                                        ctxState.showAlertDot -> p.dangerRed
                                        else -> p.textMuted
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }

                // Unified Theme + Refresh capsule (always available, zero duplicate refresh icons inside pages)
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = p.surface2,
                    border = BorderStroke(1.dp, p.border)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 2.dp, vertical = 2.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .clickable(role = Role.Button, onClick = onToggleDarkMode),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (darkMode) AppIcons.Sun else AppIcons.Moon,
                                contentDescription = "تبديل الوضع النهاري / الليلي",
                                tint = p.textMain,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .height(16.dp)
                                .background(p.border)
                        )
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .rtlButtonShimmer(isRefreshing, shape = CircleShape)
                                .clickable(enabled = !isRefreshing, role = Role.Button, onClick = onRefreshAll),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = AppIcons.Refresh,
                                contentDescription = headerContext.refreshContentDesc,
                                tint = p.textMain,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }

            // Row 2: Dedicated Camera Hardware Safety Bar (Always visible across all tabs for immediate hardware safety)
            HorizontalDivider(thickness = 0.6.dp, color = p.border.copy(alpha = 0.7f))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                val sessionChipColor = if (isSessionActive) p.accentEmerald else p.textMuted
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (isSessionActive) {
                        p.accentEmerald.copy(alpha = if (p.isDark) 0.18f else 0.12f)
                    } else {
                        p.surface2
                    },
                    border = BorderStroke(
                        1.dp,
                        if (isSessionActive) p.accentEmerald.copy(alpha = 0.45f) else p.border
                    )
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.5.dp)
                                .clip(CircleShape)
                                .background(if (isSessionActive) p.accentEmerald else p.textSubtle)
                        )
                        Text(
                            text = if (isSessionActive) "جلسة الكاميرا نشطة" else "الكاميرا متوقفة بأمان",
                            fontSize = 11.sp,
                            fontWeight = if (isSessionActive) FontWeight.Bold else FontWeight.SemiBold,
                            color = sessionChipColor,
                            maxLines = 1
                        )
                    }
                }

                // Prominent, accessible Top Bar End Session safety switch (fixed 36dp height, clear Arabic label)
                Surface(
                    onClick = onTerminateSession,
                    enabled = !isTerminatingSession,
                    shape = RoundedCornerShape(999.dp),
                    color = if (isSessionActive) {
                        p.dangerRed
                    } else {
                        p.dangerRed.copy(alpha = if (p.isDark) 0.14f else 0.08f)
                    },
                    border = BorderStroke(
                        width = if (isSessionActive) 0.dp else 1.dp,
                        color = if (isSessionActive) Color.Transparent else p.dangerRed.copy(alpha = 0.35f)
                    ),
                    modifier = Modifier
                        .height(36.dp)
                        .rtlButtonShimmer(
                            busy = isTerminatingSession,
                            shape = RoundedCornerShape(999.dp),
                            highlightAlpha = 0.28f
                        )
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Icon(
                            imageVector = AppIcons.Power,
                            contentDescription = "إنهاء جلسة الكاميرا",
                            tint = if (isSessionActive) Color.White else p.dangerRed,
                            modifier = Modifier.size(13.5.dp)
                        )
                        Text(
                            text = if (isTerminatingSession) "جاري الإنهاء..." else "إنهاء الجلسة",
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (isSessionActive) Color.White else p.dangerRed,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SessionExitFloatingBox(
    action: PendingSessionAction,
    busy: Boolean,
    onConfirmTerminate: () -> Unit,
    onKeepSession: () -> Unit,
    onDismiss: () -> Unit
) {
    val p = LocalAppPalette.current
    val isExit = action is PendingSessionAction.ExitApp
    val titleText = when (action) {
        is PendingSessionAction.ExitApp -> "إنهاء جلسة الاتصال قبل الإغلاق؟"
        is PendingSessionAction.SwitchTab -> "إنهاء جلسة الكاميرا قبل الانتقال لـ ${action.targetPage.label}؟"
    }
    val terminateBtnLabel = if (isExit) "تأكيد الإغلاق وإنهاء الجلسة" else "إنهاء الجلسة والانتقال"
    val keepBtnLabel = if (isExit) "إبقاء الجلسة مفتوحة" else "إبقاء الجلسة"

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = p.surface,
        border = BorderStroke(1.dp, p.borderStrong),
        shadowElevation = if (p.isDark) 10.dp else 12.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Surface(
                    shape = CircleShape,
                    color = p.dangerRed.copy(alpha = 0.13f),
                    border = BorderStroke(1.dp, p.dangerRed.copy(alpha = 0.35f)),
                    modifier = Modifier.size(32.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            AppIcons.Power,
                            contentDescription = null,
                            tint = p.dangerRed,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        text = titleText,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = p.textMain,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "يمنع تعارض الاتصال مع الأجهزة الأخرى",
                        fontSize = 10.5.sp,
                        color = p.textMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Surface(
                    onClick = onDismiss,
                    shape = CircleShape,
                    color = p.surface2,
                    border = BorderStroke(1.dp, p.border),
                    modifier = Modifier.size(28.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(AppIcons.Close, contentDescription = "إلغاء", tint = p.textMuted, modifier = Modifier.size(14.dp))
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = onConfirmTerminate,
                    enabled = !busy,
                    colors = ButtonDefaults.buttonColors(containerColor = p.dangerRed, contentColor = Color.White),
                    shape = RoundedCornerShape(14.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    modifier = Modifier
                        .weight(1.15f)
                        .height(38.dp)
                        .rtlButtonShimmer(busy, shape = RoundedCornerShape(14.dp))
                ) {
                    Icon(AppIcons.Power, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = if (busy) "جاري الإنهاء..." else terminateBtnLabel,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                OutlinedButton(
                    onClick = onKeepSession,
                    enabled = !busy,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, p.accentEmerald.copy(alpha = 0.65f)),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = p.accentEmerald.copy(alpha = 0.10f),
                        contentColor = p.accentEmerald
                    ),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    modifier = Modifier.weight(1f).height(38.dp)
                ) {
                    Icon(AppIcons.Video, contentDescription = null, tint = p.accentEmerald, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = keepBtnLabel,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun FloatingNavDock(
    activePage: AppPage,
    hasCriticalAlert: Boolean,
    hasSuspiciousAlert: Boolean,
    navOnTop: Boolean = false,
    isDragging: Boolean = false,
    onSelect: (AppPage) -> Unit,
    modifier: Modifier = Modifier
) {
    val p = LocalAppPalette.current
    // Exact concentric corner geometry: R_outer = 26.dp, uniform inset P = 8.dp -> R_inner = 18.dp
    // Guarantees the active pill NEVER touches or pinches against the floating dock border on any side!
    val outerRadius = UiGeometryMath.DOCK_OUTER_RADIUS_DP.dp
    val edgeInset = UiGeometryMath.DOCK_INSET_PADDING_DP.dp
    val innerRadius = UiGeometryMath.concentricInnerRadiusDp(
        UiGeometryMath.DOCK_OUTER_RADIUS_DP,
        UiGeometryMath.DOCK_INSET_PADDING_DP
    ).dp

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(outerRadius),
        color = p.surface,
        border = BorderStroke(
            width = if (isDragging) 1.6.dp else 1.dp,
            color = if (isDragging) p.accentEmerald else p.borderStrong
        ),
        shadowElevation = if (isDragging) 18.dp else if (p.isDark) 8.dp else 10.dp
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Subtle tactile drag handle pill on the inward edge (top when docked at bottom)
            if (!navOnTop) {
                Box(
                    modifier = Modifier
                        .padding(top = 6.dp, bottom = 4.dp)
                        .width(34.dp)
                        .height(3.5.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (isDragging) p.accentEmerald else p.borderStrong)
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = edgeInset,
                        end = edgeInset,
                        top = if (navOnTop) edgeInset else 2.dp,
                        bottom = if (navOnTop) 2.dp else edgeInset
                    ),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val hasAppUpdate by remember {
                    AppUpdateDownloader.state.map { it.hasAvailableUpdate }.distinctUntilChanged()
                }.collectAsState(initial = AppUpdateDownloader.state.value.hasAvailableUpdate)
                AppPage.entries.forEach { page ->
                    val selected = activePage == page
                    val showAlertDot = !selected && (
                        (page == AppPage.EVENTS && hasCriticalAlert) ||
                        (page == AppPage.SECURITY_HUB && hasSuspiciousAlert)
                    )
                    val showUpdateDot = !selected && page == AppPage.SETTINGS && hasAppUpdate
                    Surface(
                        onClick = { onSelect(page) },
                        shape = RoundedCornerShape(innerRadius),
                        color = if (selected) p.activePill else Color.Transparent,
                        modifier = Modifier.weight(1f)
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 7.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Box {
                                Icon(
                                    imageVector = page.icon,
                                    contentDescription = page.label,
                                    tint = if (selected) p.activePillText else p.textMuted,
                                    modifier = Modifier.size(18.dp)
                                )
                                if (showAlertDot || showUpdateDot) {
                                    Box(
                                        modifier = Modifier
                                            .size(6.dp)
                                            .align(Alignment.TopEnd)
                                            .clip(CircleShape)
                                            .background(if (showAlertDot) p.dangerRed else p.accentEmerald)
                                    )
                                }
                            }
                            Text(
                                text = page.label,
                                fontSize = 10.5.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                                color = if (selected) p.activePillText else p.textMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
            // Subtle tactile drag handle pill on the inward edge (bottom when docked at top)
            if (navOnTop) {
                Box(
                    modifier = Modifier
                        .padding(top = 4.dp, bottom = 6.dp)
                        .width(34.dp)
                        .height(3.5.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (isDragging) p.accentEmerald else p.borderStrong)
                )
            }
        }
    }
}

/**
 * Defensive WebView factory splitting construction from setup (`webview-in-androidview-lifecycle`):
 * - Guards missing/broken WebView providers without crashing Compose `AndroidView`.
 * - Explicitly destroys half-configured WebView instances when setup throws so no native instance leaks.
 */
private fun createSafeWebViewOrFallback(
    ctx: Context,
    onFailed: (String) -> Unit,
    setup: WebView.() -> Unit
): android.view.View {
    val wv = runCatching { WebView(ctx) }.getOrElse {
        onFailed("تعذر تشغيل محرك الفيديو (WebView) على هذا الجهاز")
        return android.view.View(ctx).apply {
            setBackgroundColor(android.graphics.Color.parseColor("#07090C"))
        }
    }
    return runCatching { wv.apply(setup) }.getOrElse {
        runCatching { wv.stopLoading() }
        runCatching { wv.destroy() }
        onFailed("تعذر إعداد مشغل الفيديو — اضغط إعادة التشغيل للمحاولة مجدداً")
        android.view.View(ctx).apply {
            setBackgroundColor(android.graphics.Color.parseColor("#07090C"))
        }
    }
}

@Composable
private fun CompactSourcePill(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    showLiveDot: Boolean,
    onClick: () -> Unit
) {
    val p = LocalAppPalette.current
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(8.dp),
        color = if (selected) p.activePill else Color.Transparent
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Icon(
                icon,
                contentDescription = null,
                tint = if (selected) p.activePillText else p.textMuted,
                modifier = Modifier.size(13.5.dp)
            )
            Text(
                text = label,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = if (selected) p.activePillText else p.textMuted
            )
            if (showLiveDot) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(p.accentEmerald)
                )
            }
        }
    }
}

@Composable
private fun CompactControlPill(
    icon: ImageVector,
    label: String,
    active: Boolean,
    busy: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val p = LocalAppPalette.current
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(11.dp),
        color = if (active) p.activePill else p.surface2,
        border = BorderStroke(1.dp, if (active) Color.Transparent else p.border),
        modifier = modifier
            .height(52.dp)
            .rtlButtonShimmer(busy, shape = RoundedCornerShape(11.dp))
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(horizontal = 2.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)
        ) {
            Icon(
                icon,
                contentDescription = label,
                tint = if (active) p.activePillText else p.textMuted,
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = label,
                fontSize = 9.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (active) p.activePillText else p.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun ConnectionQualityPill(state: MobilePlayerState) {
    val p = LocalAppPalette.current
    val dotColor = when (state.level) {
        "ok" -> Color(0xFF10B981)
        "err" -> p.dangerRed
        else -> p.warnAmber
    }
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = Color.Black.copy(alpha = 0.62f),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(dotColor))
            Row(
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.Bottom,
                modifier = Modifier.height(11.dp)
            ) {
                val heights = listOf(4.dp, 6.dp, 8.5.dp, 11.dp)
                heights.forEachIndexed { idx, h ->
                    val lit = idx < state.qualityRank
                    val barColor = when {
                        !lit -> Color.White.copy(alpha = 0.25f)
                        state.qualityRank >= 3 -> Color(0xFF34D399)
                        state.qualityRank == 2 -> Color(0xFFFBBF24)
                        else -> Color(0xFFF87171)
                    }
                    Box(
                        modifier = Modifier
                            .width(2.5.dp)
                            .height(h)
                            .clip(RoundedCornerShape(1.dp))
                            .background(barColor)
                    )
                }
            }
            Text(
                text = when {
                    state.connected -> state.qualityLabel.ifBlank { "مباشر" }
                    state.connecting -> "جاري الاتصال..."
                    state.qualityLabel.isNotBlank() -> state.qualityLabel
                    else -> state.statusText.take(16)
                },
                color = Color.White,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun VideoCircleBtn(
    icon: ImageVector,
    active: Boolean,
    activeColor: Color,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = if (active) activeColor else Color.Black.copy(alpha = 0.56f),
        border = BorderStroke(1.dp, if (active) Color.White.copy(alpha = 0.45f) else Color.White.copy(alpha = 0.20f)),
        modifier = Modifier.size(34.dp)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
        }
    }
}

@Composable
private fun VideoSmallCtrlBtn(
    icon: ImageVector,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(8.dp),
        color = Color.Black.copy(alpha = 0.50f),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f)),
        modifier = Modifier.size(30.dp)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(15.dp))
        }
    }
}

@Composable
private fun LiveConnectionStageStrip(currentStage: Int) {
    val p = LocalAppPalette.current
    val stages = listOf(1 to "تجهيز", 2 to "اتصال", 3 to "تأمين", 4 to "صورة")
    Row(
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        stages.forEach { (step, lbl) ->
            val done = currentStage > step
            val active = currentStage == step
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = when {
                    done -> p.accentEmerald.copy(alpha = 0.26f)
                    active -> p.accentEmerald.copy(alpha = 0.85f)
                    else -> Color.White.copy(alpha = 0.10f)
                },
                border = BorderStroke(
                    0.8.dp,
                    when {
                        done || active -> p.accentEmerald
                        else -> Color.White.copy(alpha = 0.18f)
                    }
                )
            ) {
                Text(
                    text = lbl,
                    color = if (done || active) Color.White else Color(0xFF94A3B8),
                    fontSize = 9.5.sp,
                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                )
            }
        }
    }
}

@Composable
private fun CameraEnhancementPanel(
    grade: CameraEnhancementState,
    activeTab: Int,
    selectedParam: CameraGradeParam,
    onSelectTab: (Int) -> Unit,
    onSelectParam: (CameraGradeParam) -> Unit,
    onSelectPreset: (CameraFilterPreset) -> Unit,
    onChangeParam: (CameraGradeParam, Int) -> Unit,
    onReset: () -> Unit
) {
    val p = LocalAppPalette.current
    val isModified = !grade.isDefault()
    val paramVal = grade.valueOf(selectedParam)

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = Color(0xDC0F141B),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f)),
        modifier = Modifier.fillMaxWidth().widthIn(max = 520.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Header: Mode switcher (فلاتر | تعديل) + Live Value + Reset
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    listOf(0 to Pair("فلاتر", AppIcons.Sparkles), 1 to Pair("تعديل", AppIcons.Sliders)).forEach { (idx, meta) ->
                        val sel = activeTab == idx
                        Surface(
                            onClick = { onSelectTab(idx) },
                            shape = RoundedCornerShape(999.dp),
                            color = if (sel) p.accentEmerald else Color.White.copy(alpha = 0.10f)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                Icon(meta.second, contentDescription = null, tint = Color.White, modifier = Modifier.size(13.dp))
                                Text(meta.first, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (activeTab == 1) {
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            val sign = if (paramVal > 0) "+" else ""
                            Text(
                                text = "$sign$paramVal",
                                color = if (paramVal != 0) p.accentEmerald else Color.White.copy(alpha = 0.72f),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    if (isModified) {
                        Surface(
                            onClick = onReset,
                            shape = RoundedCornerShape(999.dp),
                            color = Color.White.copy(alpha = 0.12f),
                            border = BorderStroke(0.8.dp, Color.White.copy(alpha = 0.22f))
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(AppIcons.RotateCcw, contentDescription = "إعادة ضبط", tint = Color.White, modifier = Modifier.size(12.dp))
                                Text("أصلي", color = Color.White, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }

            if (activeTab == 0) {
                // Curated Camera Quality-Enhancement Filters Strip
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    CameraImageGrading.PRESETS.forEach { preset ->
                        val active = grade.presetId == preset.id
                        Surface(
                            onClick = { onSelectPreset(preset) },
                            shape = RoundedCornerShape(12.dp),
                            color = if (active) p.accentEmerald.copy(alpha = 0.26f) else Color.White.copy(alpha = 0.08f),
                            border = BorderStroke(1.dp, if (active) p.accentEmerald else Color.White.copy(alpha = 0.16f))
                        ) {
                            Text(
                                text = preset.labelAr,
                                color = if (active) Color.White else Color(0xFFCBD5E1),
                                fontSize = 11.5.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                            )
                        }
                    }
                }
            } else {
                // 7 Precision Adjustment Chips: الإضاءة، السطوع، الأبيض، الأسود، الظلال، الألوان، تحسين الألوان
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    CameraGradeParam.entries.forEach { param ->
                        val active = selectedParam == param
                        val pVal = grade.valueOf(param)
                        Surface(
                            onClick = { onSelectParam(param) },
                            shape = RoundedCornerShape(10.dp),
                            color = if (active) Color.White else Color.White.copy(alpha = 0.09f),
                            border = BorderStroke(
                                1.dp,
                                when {
                                    active -> Color.White
                                    pVal != 0 -> p.accentEmerald.copy(alpha = 0.75f)
                                    else -> Color.White.copy(alpha = 0.14f)
                                }
                            )
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                if (pVal != 0) {
                                    Box(
                                        modifier = Modifier
                                            .size(5.dp)
                                            .clip(CircleShape)
                                            .background(if (active) p.accentEmeraldDark else p.accentEmerald)
                                    )
                                }
                                Text(
                                    text = param.labelAr,
                                    color = if (active) Color(0xFF0F141B) else Color.White,
                                    fontSize = 11.sp,
                                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium
                                )
                            }
                        }
                    }
                }

                // Precision Live Slider (-100 .. +100) using Material 3 1.5.0 SliderState API
                val paramSliderState = remember(selectedParam) {
                    SliderState(value = paramVal.toFloat().coerceIn(-100f, 100f), trackRange = -100f..100f)
                }
                if (!paramSliderState.isDragging) {
                    val target = paramVal.toFloat().coerceIn(-100f, 100f)
                    if (paramSliderState.value.roundToInt() != paramVal) {
                        paramSliderState.value = target
                    }
                }
                Slider(
                    state = paramSliderState,
                    onValueChange = {
                        paramSliderState.value = it
                        onChangeParam(selectedParam, it.roundToInt())
                    },
                    colors = SliderDefaults.colors(
                        thumbColor = Color.White,
                        activeTrackColor = p.accentEmerald,
                        inactiveTrackColor = Color.White.copy(alpha = 0.24f)
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

@Composable
private fun StreamVolumeBoostBar(
    volumePct: Int,
    onVolumeChange: (Int) -> Unit,
    onToggleMute: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val p = LocalAppPalette.current
    val clamped = StreamAudioControl.clampPercent(volumePct)
    val boosted = StreamAudioControl.isBoosted(clamped)
    val muted = StreamAudioControl.isMuted(clamped)
    val thumbFrac = StreamAudioControl.percentToTrackFraction(clamped)
    val normalSplit = StreamAudioControl.NORMAL_TRACK_SPLIT
    val latestOnChange by rememberUpdatedState(onVolumeChange)

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = Color(0xE20E131B),
        border = BorderStroke(
            1.dp,
            if (boosted) p.dangerRed.copy(alpha = 0.65f) else Color.White.copy(alpha = 0.18f)
        ),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Quick Mute / Unmute speaker button
            Surface(
                onClick = onToggleMute,
                shape = CircleShape,
                color = when {
                    boosted -> p.dangerRed.copy(alpha = 0.24f)
                    !muted -> p.accentEmerald.copy(alpha = 0.22f)
                    else -> Color.White.copy(alpha = 0.10f)
                },
                border = BorderStroke(
                    1.dp,
                    when {
                        boosted -> p.dangerRed.copy(alpha = 0.72f)
                        !muted -> p.accentEmerald.copy(alpha = 0.55f)
                        else -> Color.White.copy(alpha = 0.18f)
                    }
                ),
                modifier = Modifier.size(30.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (muted) AppIcons.VolumeOff else AppIcons.VolumeOn,
                        contentDescription = if (muted) "تشغيل الصوت" else "كتم الصوت",
                        tint = if (boosted) Color(0xFFFCA5A5) else Color.White,
                        modifier = Modifier.size(15.dp)
                    )
                }
            }

            // Dual-Zone Interactive Volume Slider: [0..100% Normal Emerald] | [101..200% Red Boost Zone]
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(30.dp)
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                val w = size.width.toFloat().coerceAtLeast(1f)
                                fun emitAt(xPx: Float) {
                                    val pad = 8.dp.toPx()
                                    val usable = (w - pad * 2f).coerceAtLeast(1f)
                                    val frac = ((xPx - pad) / usable).coerceIn(0f, 1f)
                                    latestOnChange(StreamAudioControl.trackFractionToPercent(frac))
                                }
                                emitAt(down.position.x)
                                down.consume()
                                while (true) {
                                    val ev = awaitPointerEvent()
                                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                    if (!ch.pressed) break
                                    emitAt(ch.position.x)
                                    ch.consume()
                                }
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val pad = 8.dp.toPx()
                        val trackW = (size.width - pad * 2f).coerceAtLeast(1f)
                        val cy = size.height / 2f
                        val trackH = 5.dp.toPx()
                        val splitX = pad + trackW * normalSplit
                        val endX = pad + trackW
                        val thumbX = pad + trackW * thumbFrac

                        // 1. Normal zone background (0%..100%)
                        drawLine(
                            color = Color.White.copy(alpha = 0.22f),
                            start = Offset(pad, cy),
                            end = Offset(splitX, cy),
                            strokeWidth = trackH,
                            cap = androidx.compose.ui.graphics.StrokeCap.Round
                        )
                        // 2. Boost zone background (100%..200% — clearly tinted red inside the bar!)
                        drawLine(
                            color = p.dangerRed.copy(alpha = 0.34f),
                            start = Offset(splitX, cy),
                            end = Offset(endX, cy),
                            strokeWidth = trackH,
                            cap = androidx.compose.ui.graphics.StrokeCap.Round
                        )
                        // 3. Active normal fill (0%..min(vol, 100)%)
                        if (thumbX > pad) {
                            val normalFillEnd = min(thumbX, splitX)
                            drawLine(
                                color = p.accentEmerald,
                                start = Offset(pad, cy),
                                end = Offset(normalFillEnd, cy),
                                strokeWidth = trackH,
                                cap = androidx.compose.ui.graphics.StrokeCap.Round
                            )
                        }
                        // 4. Active boost fill (100%..vol% in vivid red!)
                        if (thumbX > splitX) {
                            drawLine(
                                color = p.dangerRed,
                                start = Offset(splitX, cy),
                                end = Offset(thumbX, cy),
                                strokeWidth = trackH,
                                cap = androidx.compose.ui.graphics.StrokeCap.Round
                            )
                        }
                        // 5. Crisp 100% normal-limit divider notch
                        drawLine(
                            color = Color.White.copy(alpha = 0.85f),
                            start = Offset(splitX, cy - 5.5.dp.toPx()),
                            end = Offset(splitX, cy + 5.5.dp.toPx()),
                            strokeWidth = 1.6.dp.toPx(),
                            cap = androidx.compose.ui.graphics.StrokeCap.Round
                        )
                        // 6. Tactile circular thumb (red ring in boost zone, emerald ring in normal zone)
                        val thumbR = 7.5.dp.toPx()
                        if (boosted) {
                            drawCircle(
                                color = p.dangerRed.copy(alpha = 0.32f),
                                radius = thumbR + 4.dp.toPx(),
                                center = Offset(thumbX, cy)
                            )
                        }
                        drawCircle(
                            color = Color.White,
                            radius = thumbR,
                            center = Offset(thumbX, cy)
                        )
                        drawCircle(
                            color = when {
                                boosted -> p.dangerRed
                                !muted -> p.accentEmerald
                                else -> Color(0xFF94A3B8)
                            },
                            radius = thumbR,
                            center = Offset(thumbX, cy),
                            style = Stroke(width = 2.dp.toPx())
                        )
                    }
                }
            }

            // Inline Level / Subtle Red Boost Badge — fixed width prevents track jitter when crossing 100% -> 101%!
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = if (boosted) p.dangerRed.copy(alpha = 0.26f) else Color.White.copy(alpha = 0.10f),
                border = BorderStroke(
                    0.8.dp,
                    if (boosted) p.dangerRed.copy(alpha = 0.82f) else Color.White.copy(alpha = 0.16f)
                ),
                modifier = Modifier.width(80.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 3.5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterHorizontally)
                ) {
                    if (boosted) {
                        Box(
                            modifier = Modifier
                                .size(5.dp)
                                .clip(CircleShape)
                                .background(p.dangerRed)
                        )
                        Text(
                            text = "Boost",
                            color = Color(0xFFFCA5A5),
                            fontSize = 9.sp,
                            fontWeight = FontWeight.ExtraBold,
                            maxLines = 1
                        )
                    }
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Text(
                            text = if (muted) "0%" else "$clamped%",
                            color = if (boosted) Color.White else if (muted) Color(0xFF94A3B8) else Color.White,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1
                        )
                    }
                }
            }

            // Compact dismiss button
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onClose),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    AppIcons.Close,
                    contentDescription = "إغلاق شريط الصوت",
                    tint = Color.White.copy(alpha = 0.72f),
                    modifier = Modifier.size(13.dp)
                )
            }
        }
    }
}

@Composable
private fun FullscreenGlassTile(
    icon: ImageVector,
    label: String,
    active: Boolean,
    activeColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = if (active) activeColor.copy(alpha = 0.82f) else Color(0xFF1A1F24).copy(alpha = 0.72f),
        border = BorderStroke(1.dp, Color.White.copy(alpha = if (active) 0.4f else 0.18f)),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(vertical = 10.dp, horizontal = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Icon(icon, contentDescription = label, tint = Color.White, modifier = Modifier.size(19.dp))
            Text(label, color = Color.White, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/**
 * Compact side-docked floating progress widget pinned cleanly above FloatingNavDock across ALL pages
 * while the camera is performing a Soft Reboot. Pulses smoothly when the user taps Connect during reboot.
 */
@Composable
private fun CameraRebootFloatingBox(
    state: CameraRebootState,
    onTap: () -> Unit,
    modifier: Modifier = Modifier
) {
    val p = LocalAppPalette.current
    val latestMotionScheme by rememberUpdatedState(MaterialTheme.motionScheme)
    val pulseScale = remember { Animatable(1f) }
    var attentionHighlight by remember { mutableStateOf(false) }

    LaunchedEffect(state.attentionPulseTick) {
        if (state.attentionPulseTick > 0) {
            attentionHighlight = true
            pulseScale.snapTo(1f)
            pulseScale.animateTo(1.045f, AppMotion.fastSpatial(latestMotionScheme))
            pulseScale.animateTo(1f, AppMotion.defaultSpatial(latestMotionScheme))
            delay(480L)
            attentionHighlight = false
        }
    }

    val smoothProgress by animateFloatAsState(
        targetValue = state.progress.coerceIn(0f, 1f),
        animationSpec = AppMotion.fastEffects(),
        label = "cameraRebootFloatingProgress"
    )

    val a11ySummary = if (state.sending) {
        "جاري إرسال أمر إعادة تشغيل الكاميرا"
    } else {
        "الكاميرا قيد إعادة التشغيل حالياً، المتبقي ${state.remainingSec} ثانية"
    }

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        Surface(
            onClick = onTap,
            shape = RoundedCornerShape(16.dp),
            color = if (p.isDark) Color(0xF51A2029) else Color(0xFAFFFFFF),
            border = BorderStroke(
                width = if (attentionHighlight) 1.8.dp else 1.2.dp,
                color = if (attentionHighlight) p.warnAmber else p.warnAmber.copy(alpha = 0.58f)
            ),
            shadowElevation = if (p.isDark) 8.dp else 10.dp,
            modifier = modifier
                .width(238.dp)
                .graphicsLayer {
                    scaleX = pulseScale.value
                    scaleY = pulseScale.value
                }
                .rtlButtonShimmer(
                    busy = state.sending,
                    shape = RoundedCornerShape(16.dp),
                    highlightAlpha = 0.16f
                )
                .semantics(mergeDescendants = true) {
                    contentDescription = a11ySummary
                    liveRegion = LiveRegionMode.Polite
                }
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Surface(
                        shape = CircleShape,
                        color = p.warnAmber.copy(alpha = if (attentionHighlight) 0.26f else 0.15f),
                        border = BorderStroke(1.dp, p.warnAmber.copy(alpha = 0.45f)),
                        modifier = Modifier.size(30.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                AppIcons.Power,
                                contentDescription = null,
                                tint = p.warnAmber,
                                modifier = Modifier.size(15.dp)
                            )
                        }
                    }

                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(1.dp)
                    ) {
                        Text(
                            text = "إعادة تشغيل الكاميرا",
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = p.textMain,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = if (state.sending) "جاري إرسال الأمر..." else "قيد الإقلاع حالياً...",
                            fontSize = 10.sp,
                            color = if (attentionHighlight) p.warnAmber else p.textMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = p.warnAmber.copy(alpha = 0.16f),
                        border = BorderStroke(1.dp, p.warnAmber.copy(alpha = 0.42f))
                    ) {
                        Text(
                            text = if (state.sending) "..." else "${state.remainingSec}ث",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = p.warnAmber,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                }

                LinearProgressIndicator(
                    progress = { if (state.sending) 0.08f else smoothProgress },
                    color = p.warnAmber,
                    trackColor = p.warnAmber.copy(alpha = if (p.isDark) 0.20f else 0.16f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(999.dp))
                )
            }
        }
    }
}

/**
 * Prominent manual microphone status & toggle bar shown directly below the live viewport whenever
 * a live camera session is active (especially after answering an incoming doorbell call):
 * - Default state: muted (`المايك مغلق — اضغط للتحدث`) with `AppIcons.MicOff`.
 * - Active state (ONLY after explicit manual tap): `المايك نشط — جارٍ التحدث` with `AppIcons.Mic` + 1-tap off.
 */
@Composable
private fun LiveMicControlStrip(
    talking: Boolean,
    answeredFromDoorbell: Boolean,
    onToggleTalk: () -> Unit,
    modifier: Modifier = Modifier
) {
    val p = LocalAppPalette.current
    val activeBg = p.dangerRed.copy(alpha = if (p.isDark) 0.20f else 0.11f)
    val idleBg = p.surface
    val borderColor = when {
        talking -> p.dangerRed.copy(alpha = 0.50f)
        answeredFromDoorbell -> p.accentEmerald.copy(alpha = 0.45f)
        else -> p.border
    }

    Surface(
        onClick = onToggleTalk,
        shape = RoundedCornerShape(12.dp),
        color = if (talking) activeBg else idleBg,
        border = BorderStroke(1.dp, borderColor),
        modifier = modifier.height(48.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(if (talking) p.dangerRed else p.surface2)
            ) {
                Icon(
                    imageVector = if (talking) AppIcons.Mic else AppIcons.MicOff,
                    contentDescription = null,
                    tint = if (talking) Color.White else p.textMuted,
                    modifier = Modifier.size(16.dp)
                )
            }

            Text(
                text = if (talking) "المايك نشط — جارٍ التحدث" else "المايك مغلق — اضغط للتحدث",
                color = if (talking) p.dangerRed else p.textMain,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )

            Surface(
                shape = RoundedCornerShape(999.dp),
                color = if (talking) p.dangerRed else p.accentEmerald.copy(alpha = 0.14f)
            ) {
                Text(
                    text = if (talking) "إيقاف" else "تحدث",
                    color = if (talking) Color.White else p.accentEmerald,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }
        }
    }
}
