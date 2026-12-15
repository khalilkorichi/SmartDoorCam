package com.example.smartdoorcam

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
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
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Dedicated battery-friendly RTL dashboard shown when this phone is configured as `DeviceRole.CAMERA_NODE`
 * (e.g. Redmi 8A Dual placed in a room for 24/7 audio/motion monitoring & on-demand WebRTC streaming).
 */
@Composable
fun CameraNodeDashboardScreen(
    cfg: ServerConfig,
    onUpdateConfig: (ServerConfig) -> Unit,
    onOpenSettings: () -> Unit,
    onToast: (String) -> Unit
) {
    val p = LocalAppPalette.current
    val ctx = LocalContext.current
    val rt by CameraNodeService.state.collectAsState()
    var blackoutMode by remember { mutableStateOf(false) }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val camOk = results[Manifest.permission.CAMERA] == true ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val micOk = results[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (camOk && micOk) {
            CameraNodeService.startMonitoring(ctx)
        } else {
            onToast("يرجى منح إذن الكاميرا والميكروفون لتشغيل المراقبة")
        }
    }

    // Auto-prompt for CAMERA + RECORD_AUDIO immediately upon entering Camera Node mode if missing!
    LaunchedEffect(Unit) {
        val camOk = ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val micOk = ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!camOk || !micOk) {
            permLauncher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
        }
    }

    if (blackoutMode) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .clickable { blackoutMode = false },
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = if (rt.running) "وضع توفير الشاشة — المراقبة تعمل" else "المراقبة متوقفة",
                    color = Color(0xFF555555),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "المس الشاشة في أي مكان لإظهار الواجهة",
                    color = Color(0xFF3A3A3A),
                    fontSize = 11.sp
                )
            }
        }
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(p.bg)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header card
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = p.surface,
            border = BorderStroke(1.dp, p.border),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(
                            if (rt.running) p.accentEmerald.copy(alpha = 0.16f)
                            else p.surface2
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        AppIcons.Video,
                        contentDescription = null,
                        tint = if (rt.running) p.accentEmerald else p.textMuted,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = cfg.roomCameraName.ifBlank { "كاميرا الغرفة" },
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = p.textMain,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = rt.statusTextAr,
                        fontSize = 12.sp,
                        color = if (rt.running) p.accentEmerald else p.textMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (rt.batteryPct >= 0) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = if (rt.charging) p.accentEmerald.copy(alpha = 0.14f) else p.surface2,
                        border = BorderStroke(1.dp, p.border)
                    ) {
                        Text(
                            text = if (rt.charging) "شحن ${rt.batteryPct}%" else "${rt.batteryPct}%",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (rt.charging) p.accentEmerald else p.textMain,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                        )
                    }
                }
            }
        }

        // Primary Start/Stop & Blackout Actions
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Button(
                onClick = {
                    if (rt.running) {
                        CameraNodeService.stopMonitoring(ctx)
                    } else {
                        val camOk = ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                        val micOk = ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                        if (camOk && micOk) {
                            CameraNodeService.startMonitoring(ctx)
                        } else {
                            permLauncher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
                        }
                    }
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (rt.running) p.dangerRed else p.accentEmerald,
                    contentColor = Color.White
                ),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.weight(1f).height(48.dp)
            ) {
                Text(
                    text = if (rt.running) "إيقاف المراقبة" else "بدء المراقبة 24/7",
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            OutlinedButton(
                onClick = { blackoutMode = true },
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, p.border),
                modifier = Modifier.height(48.dp)
            ) {
                Text("تعتيم الشاشة", fontSize = 12.5.sp, fontWeight = FontWeight.Bold, color = p.textMain)
            }
        }

        // Live Audio & Motion Meters
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = p.surface,
            border = BorderStroke(1.dp, p.border),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("مؤشرات الرصد المباشر", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = p.textMain)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("مستوى الصوت", fontSize = 11.5.sp, color = p.textMuted)
                        Text("${(rt.audioLevel * 100).toInt()}%", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = p.accentBlue)
                    }
                    LinearProgressIndicator(
                        progress = { rt.audioLevel.coerceIn(0f, 1f) },
                        color = if (rt.audioLevel > 0.55f) p.dangerRed else p.accentBlue,
                        trackColor = p.surface2,
                        modifier = Modifier.fillMaxWidth().height(7.dp).clip(RoundedCornerShape(999.dp))
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("مستوى الحركة", fontSize = 11.5.sp, color = p.textMuted)
                        Text("${(rt.motionLevel * 100).toInt()}%", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = p.accentEmerald)
                    }
                    LinearProgressIndicator(
                        progress = { rt.motionLevel.coerceIn(0f, 1f) },
                        color = if (rt.motionLevel > 0.45f) p.warnAmber else p.accentEmerald,
                        trackColor = p.surface2,
                        modifier = Modifier.fillMaxWidth().height(7.dp).clip(RoundedCornerShape(999.dp))
                    )
                }
                if (rt.lastAlertLabel.isNotBlank()) {
                    Text(
                        text = "آخر تنبيه: ${rt.lastAlertLabel}",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = p.warnAmber
                    )
                }
            }
        }

        // Monitoring Toggles & Sensitivity
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = p.surface,
            border = BorderStroke(1.dp, p.border),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("إعدادات الرصد المحلي", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = p.textMain)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("رصد الحركة والحركة المفاجئة", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = p.textMain)
                        Text("تنبيه فوري عند الحركة المستمرة أو المفاجئة", fontSize = 11.sp, color = p.textMuted)
                    }
                    Switch(
                        checked = cfg.roomCameraMotionEnabled,
                        onCheckedChange = { onUpdateConfig(cfg.copy(roomCameraMotionEnabled = it)) }
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("رصد الصوت المرتفع والنداء", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = p.textMain)
                        Text("مراقبة صوتية مستمرة مع عزل ضوضاء الخلفية", fontSize = 11.sp, color = p.textMuted)
                    }
                    Switch(
                        checked = cfg.roomCameraAudioEnabled,
                        onCheckedChange = { onUpdateConfig(cfg.copy(roomCameraAudioEnabled = it)) }
                    )
                }
                Text("حساسية الصوت", fontSize = 11.5.sp, color = p.textMuted)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    CameraNodeSensitivity.entries.forEach { sens ->
                        val selected = CameraNodeSensitivity.fromWire(cfg.roomCameraAudioSensitivity) == sens
                        Surface(
                            onClick = { onUpdateConfig(cfg.copy(roomCameraAudioSensitivity = sens.wireValue)) },
                            shape = RoundedCornerShape(999.dp),
                            color = if (selected) p.activePill else p.surface2,
                            border = BorderStroke(1.dp, if (selected) Color.Transparent else p.border),
                            modifier = Modifier.weight(1f)
                        ) {
                            Box(
                                modifier = Modifier.padding(vertical = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = sens.labelAr,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (selected) p.activePillText else p.textMuted
                                )
                            }
                        }
                    }
                }
            }
        }

        // Settings & Key Sync shortcut
        OutlinedButton(
            onClick = onOpenSettings,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, p.border),
            modifier = Modifier.fillMaxWidth().height(44.dp)
        ) {
            Text("فتح الإعدادات ومزامنة المفتاح العائلي", fontSize = 12.5.sp, fontWeight = FontWeight.Bold, color = p.textMain)
        }
    }
}

enum class RoomVisualPreset(val labelAr: String) {
    NORMAL("طبيعي"),
    NIGHT_BOOST("سطوع ليلي"),
    HIGH_CONTRAST("تباين عالٍ");

    fun next(): RoomVisualPreset = entries[(ordinal + 1) % entries.size]
}

/**
 * Reusable native WebRTC video surface with pinch-to-zoom (1x..4x), pan, double-tap zoom,
 * smooth animated 90-degree rotation (0/90/180/270), and subtle visual enhancement overlay.
 * Binds cleanly to [RoomCameraSessionManager] and detaches ONLY the renderer on dispose
 * (NEVER kills the live WebRTC session when switching tabs or entering/exiting fullscreen!).
 */
@Composable
private fun RoomCameraVideoSurface(
    viewerState: RoomViewerState,
    rotationDeg: Int,
    visualPreset: RoomVisualPreset,
    zoomScale: Float,
    panOffset: Offset,
    onUpdateZoomPan: (Float, Offset) -> Unit,
    onSingleTap: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    var rendererRef by remember { mutableStateOf<RoomTextureVideoView?>(null) }
    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    val gestureScope = rememberCoroutineScope()
    val animRotation by animateFloatAsState(
        targetValue = rotationDeg.toFloat(),
        animationSpec = spring(dampingRatio = 0.85f, stiffness = 650f),
        label = "room_cam_rotation"
    )
    // Instant 1:1 Animatable for zero-lag pinch tracking + crisp fast spring on double-tap!
    val zoomAnim = remember { Animatable(zoomScale) }
    LaunchedEffect(zoomScale) {
        if (kotlin.math.abs(zoomAnim.value - zoomScale) > 0.001f && !zoomAnim.isRunning) {
            zoomAnim.snapTo(zoomScale)
        }
    }
    val latestZoom by rememberUpdatedState(zoomScale)
    val latestPan by rememberUpdatedState(panOffset)
    val latestBoxSize by rememberUpdatedState(boxSize)
    val latestOnUpdate by rememberUpdatedState(onUpdateZoomPan)
    val latestOnTap by rememberUpdatedState(onSingleTap)

    DisposableEffect(Unit) {
        onDispose {
            val r = rendererRef
            RoomCameraSessionManager.detachSink(r)
            runCatching { r?.releaseRenderer() }
            rendererRef = null
        }
    }

    LaunchedEffect(viewerState.hasVideo, viewerState.connected, rendererRef) {
        val r = rendererRef ?: return@LaunchedEffect
        if (!viewerState.idle) {
            RoomCameraSessionManager.getEglContext()?.let { egl ->
                runCatching { r.initRenderer(egl) }
            }
            RoomCameraSessionManager.attachSink(r)
        }
    }

    Box(
        modifier = modifier
            .clipToBounds()
            .onSizeChanged { boxSize = it }
            // Constant key Unit so two-finger pinch/pan NEVER cancels or drops frames!
            .pointerInput(Unit) {
                detectTransformGestures { _, pan, zoom, _ ->
                    val curScale = latestZoom
                    val curPan = latestPan
                    val sz = latestBoxSize
                    val nextScale = (curScale * zoom).coerceIn(1f, 5f)
                    val maxX = ((sz.width * (nextScale - 1f)) / 2f).coerceAtLeast(0f)
                    val maxY = ((sz.height * (nextScale - 1f)) / 2f).coerceAtLeast(0f)
                    val nextOffset = if (nextScale <= 1.01f) {
                        Offset.Zero
                    } else {
                        Offset(
                            x = (curPan.x + pan.x).coerceIn(-maxX, maxX),
                            y = (curPan.y + pan.y).coerceIn(-maxY, maxY)
                        )
                    }
                    gestureScope.launch { zoomAnim.snapTo(nextScale) }
                    latestOnUpdate(nextScale, nextOffset)
                }
            }
            .pointerInput(Unit) {
                detectTapGestures(
                    onDoubleTap = {
                        val target = if (latestZoom > 1.15f) 1f else 2.5f
                        gestureScope.launch {
                            zoomAnim.animateTo(
                                targetValue = target,
                                animationSpec = spring(
                                    dampingRatio = 0.86f,
                                    stiffness = Spring.StiffnessMedium
                                )
                            ) {
                                latestOnUpdate(value, if (target <= 1.01f) Offset.Zero else latestPan)
                            }
                            latestOnUpdate(target, if (target <= 1.01f) Offset.Zero else latestPan)
                        }
                    },
                    onTap = { latestOnTap() }
                )
            }
    ) {
        val density = LocalDensity.current
        val isQuarterTurn = (rotationDeg % 180) != 0
        val rawAspect = if (viewerState.frameWidth > 0 && viewerState.frameHeight > 0) {
            viewerState.frameWidth.toFloat() / viewerState.frameHeight.toFloat()
        } else {
            16f / 9f
        }
        // Compute exact unrotated TextureView dimensions matching rawAspect so EglRenderer (0f = zero crop!)
        // renders 100% of the camera FOV without over-zooming in card OR cropping top/bottom in fullscreen!
        val texModifier = if (boxSize.width > 0 && boxSize.height > 0) {
            val w = boxSize.width.toFloat()
            val h = boxSize.height.toFloat()
            val targetW: Float
            val targetH: Float
            if (isQuarterTurn) {
                val rotAspect = 1f / rawAspect
                val fitW: Float
                val fitH: Float
                if (rotAspect > w / h) {
                    fitW = w
                    fitH = w / rotAspect
                } else {
                    fitH = h
                    fitW = h * rotAspect
                }
                // Before 90°/270° rotation, width & height are swapped
                targetW = fitH
                targetH = fitW
            } else {
                if (rawAspect > w / h) {
                    targetW = w
                    targetH = w / rawAspect
                } else {
                    targetH = h
                    targetW = h * rawAspect
                }
            }
            with(density) {
                Modifier
                    .align(Alignment.Center)
                    .requiredSize(width = targetW.toDp(), height = targetH.toDp())
            }
        } else {
            Modifier.fillMaxSize()
        }

        AndroidView(
            factory = { c ->
                RoomTextureVideoView(c).also { r ->
                    rendererRef = r
                    RoomCameraSessionManager.getEglContext()?.let { egl ->
                        runCatching { r.initRenderer(egl) }
                    }
                    RoomCameraSessionManager.attachSink(r)
                }
            },
            modifier = texModifier.graphicsLayer {
                rotationZ = animRotation
                val sc = zoomAnim.value
                scaleX = sc
                scaleY = sc
                translationX = panOffset.x
                translationY = panOffset.y
            }
        )

        // Subtle visual grading overlay matching Door Camera presets
        when (visualPreset) {
            RoomVisualPreset.NIGHT_BOOST -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.White.copy(alpha = 0.09f))
                )
            }
            RoomVisualPreset.HIGH_CONTRAST -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                listOf(
                                    Color.Black.copy(alpha = 0.08f),
                                    Color.Transparent,
                                    Color.Black.copy(alpha = 0.10f)
                                )
                            )
                        )
                )
            }
            RoomVisualPreset.NORMAL -> {}
        }
    }
}

/**
 * Unified Hero Card for the secondary Android Camera Node (`كاميرا الغرفة`), designed with 1:1 visual parity
 * to the Door Camera Hero Card (`RoundedCornerShape(22.dp)`, `#07090C` 16:9 stage, Safe Standby, collapsible
 * control drawer, pinch-to-zoom, 90-degree rotation, visual grading, fullscreen mode, and persistent stream across tabs).
 */
@Composable
fun RoomCameraViewerCard(
    cfg: ServerConfig,
    rotationDeg: Int,
    onRotateCamera: () -> Unit,
    onEnterFullscreen: () -> Unit,
    onToast: (String) -> Unit,
    onSavedMedia: () -> Unit,
    modifier: Modifier = Modifier
) {
    val p = LocalAppPalette.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    val nodeStatus by RoomCameraSessionManager.nodeStatus.collectAsState()
    val viewerState by RoomCameraSessionManager.viewerState.collectAsState()
    val flushingNow by RoomCameraSessionManager.flushing.collectAsState()
    var showControlsDrawer by remember { mutableStateOf(true) }
    var zoomScale by remember { mutableFloatStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }
    var visualPreset by remember { mutableStateOf(RoomVisualPreset.NORMAL) }
    var shutterFlash by remember { mutableStateOf(false) }

    // Lifecycle-gated encrypted status poll while viewing Room Camera (pauses 100% when app is backgrounded!)
    val lifecycleOwner = ctx as? LifecycleOwner
    val latestConnected by rememberUpdatedState(viewerState.connected)
    LaunchedEffect(cfg.fcmRelayUrl, lifecycleOwner) {
        val pollLoop: suspend () -> Unit = {
            while (true) {
                val snap = withContext(Dispatchers.IO) { CameraNodeRelayClient.fetchEncryptedStatusSync(ctx, cfg) }
                RoomCameraSessionManager.updateNodeStatus(snap)
                delay(if (latestConnected) 60_000L else 30_000L)
            }
        }
        if (lifecycleOwner != null) {
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { pollLoop() }
        } else {
            pollLoop()
        }
    }

    fun triggerSnapshot() {
        shutterFlash = true
        scope.launch {
            delay(130L)
            shutterFlash = false
        }
        RoomCameraSessionManager.captureSnapshot(rotationDeg) { jpeg ->
            if (jpeg != null) {
                scope.launch(Dispatchers.IO) {
                    val (_, url) = LocalMediaStore.saveSnapshotBytes(ctx, jpeg, "camnode_live")
                    LocalMediaStore.pushEvent(
                        ctx = ctx,
                        kind = "room_snapshot",
                        severity = "info",
                        title = "لقطة من ${cfg.roomCameraName}",
                        details = "صورة من البث المباشر",
                        snapshotUrl = url
                    )
                    withContext(Dispatchers.Main) {
                        onToast("تم حفظ اللقطة بنجاح")
                        onSavedMedia()
                    }
                }
            } else {
                onToast("تعذر التقاط الصورة الآن")
            }
        }
    }

    // When the Camera Node tilts physically, combine with manual rotation cleanly:
    // Note: Camera2 native portrait stream has frameWidth < frameHeight; rotating 90°/270° makes it landscape!
    val autoRotDeg = when (viewerState.remoteOrientationDeg) {
        90 -> 270
        270 -> 90
        else -> viewerState.remoteOrientationDeg
    }
    val effectiveRotationDeg = ((autoRotDeg + rotationDeg) % 360 + 360) % 360
    val rawFrameAspect = if (viewerState.frameWidth > 0 && viewerState.frameHeight > 0) {
        viewerState.frameWidth.toFloat() / viewerState.frameHeight.toFloat()
    } else {
        16f / 9f
    }
    val effectiveAspect = if ((effectiveRotationDeg % 180) != 0) (1f / rawFrameAspect) else rawFrameAspect
    val targetStageAspect = if (!viewerState.idle && viewerState.hasVideo) {
        // Landscape -> full 16:9; Portrait -> compact 1.15f so the 5 control tiles NEVER collide with the bottom dock!
        if (effectiveAspect >= 1.1f) 16f / 9f else 1.15f
    } else {
        16f / 9f
    }
    val animStageAspect by animateFloatAsState(
        targetValue = targetStageAspect,
        label = "room_stage_aspect"
    )

    // ==================== UNIFIED HERO ROOM CAMERA CARD (1:1 PARITY WITH DOOR CAMERA) ====================
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .border(1.dp, p.border, RoundedCornerShape(22.dp))
            .background(p.surface)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // 1) VIDEO PLAYER STAGE (Auto-adapts smoothly between 16:9 Landscape & Portrait!)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(animStageAspect)
                    .clip(RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp))
                    .background(Color(0xFF07090C))
            ) {
                if (!viewerState.idle) {
                    RoomCameraVideoSurface(
                        viewerState = viewerState,
                        rotationDeg = effectiveRotationDeg,
                        visualPreset = visualPreset,
                        zoomScale = zoomScale,
                        panOffset = panOffset,
                        onUpdateZoomPan = { sc, off ->
                            zoomScale = sc
                            panOffset = off
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }

                if (shutterFlash) {
                    Box(modifier = Modifier.fillMaxSize().background(Color.White.copy(alpha = 0.35f)))
                }

                if (viewerState.idle) {
                    val isConnError = viewerState.statusTextAr.contains("تعذر") ||
                        viewerState.statusTextAr.contains("لم تستجب") ||
                        viewerState.statusTextAr.contains("انقطع")
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(horizontal = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(50.dp)
                                .clip(CircleShape)
                                .background(p.accentEmerald.copy(alpha = 0.16f))
                                .border(1.2.dp, p.accentEmerald.copy(alpha = 0.45f), CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(AppIcons.Video, contentDescription = null, tint = p.accentEmerald, modifier = Modifier.size(24.dp))
                        }
                        // Single horizontal row for Connect + Flush/Refresh (zero vertical overflow!)
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Button(
                                onClick = { RoomCameraSessionManager.startStream(ctx, cfg) },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = p.accentEmerald,
                                    contentColor = Color.White
                                ),
                                shape = RoundedCornerShape(999.dp),
                                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 9.dp)
                            ) {
                                Icon(AppIcons.Play, contentDescription = null, modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("تشغيل الكاميرا", fontSize = 12.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                            }
                            if (isConnError || !nodeStatus.online) {
                                Surface(
                                    onClick = {
                                        RoomCameraSessionManager.flushAndReconnect(ctx, cfg, autoReconnect = true) {
                                            scope.launch(Dispatchers.Main) {
                                                onToast("تم تحديث الاتصال وإعادة المحاولة")
                                            }
                                        }
                                    },
                                    shape = RoundedCornerShape(999.dp),
                                    color = p.warnAmber.copy(alpha = 0.18f),
                                    border = BorderStroke(1.dp, p.warnAmber.copy(alpha = 0.55f)),
                                    modifier = Modifier
                                        .heightIn(min = 38.dp)
                                        .rtlButtonShimmer(busy = flushingNow, shape = RoundedCornerShape(999.dp))
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        Icon(AppIcons.Refresh, contentDescription = null, tint = p.warnAmber, modifier = Modifier.size(13.dp))
                                        Text(
                                            text = if (flushingNow) "جاري التحديث..." else "تحديث الاتصال",
                                            color = p.warnAmber,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }
                        Text(
                            text = when {
                                isConnError -> "تعذر الاتصال بالكاميرا"
                                nodeStatus.online -> "الكاميرا جاهزة"
                                else -> "الكاميرا غير متصلة"
                            },
                            color = if (isConnError) p.warnAmber else Color(0xFF9AA4B2),
                            fontSize = 11.sp,
                            maxLines = 1,
                            textAlign = TextAlign.Center
                        )
                    }
                } else if (viewerState.connecting && !viewerState.hasVideo) {
                    CameraStageSkeleton(modifier = Modifier.fillMaxSize())
                    Column(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = Color.Black.copy(alpha = 0.62f)
                        ) {
                            Text(
                                text = viewerState.statusTextAr,
                                color = Color.White,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                            )
                        }
                        if (!flushingNow) {
                            Surface(
                                onClick = {
                                    RoomCameraSessionManager.flushAndReconnect(ctx, cfg, autoReconnect = true) {
                                        scope.launch(Dispatchers.Main) {
                                            onToast("تم تحديث اتصال الكاميرا")
                                        }
                                    }
                                },
                                shape = RoundedCornerShape(999.dp),
                                color = Color.White.copy(alpha = 0.14f),
                                border = BorderStroke(0.9.dp, Color.White.copy(alpha = 0.30f))
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    Icon(AppIcons.Refresh, contentDescription = null, tint = Color.White, modifier = Modifier.size(12.dp))
                                    Text(
                                        text = "تحديث الاتصال",
                                        color = Color.White,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                        }
                    }
                }

                // TOP HUD OVERLAY (Live/Online Pill + Battery + Quick Rotate + Fullscreen Expand)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Black.copy(alpha = 0.56f), Color.Transparent)
                            )
                        )
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = Color.Black.copy(alpha = 0.52f),
                            border = BorderStroke(
                                0.8.dp,
                                if (viewerState.connected || nodeStatus.online) p.accentEmerald.copy(alpha = 0.55f)
                                else Color.White.copy(alpha = 0.22f)
                            )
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
                                        .background(
                                            when {
                                                viewerState.connected -> p.accentEmerald
                                                viewerState.connecting -> p.warnAmber
                                                nodeStatus.online -> p.accentBlue
                                                else -> Color(0xFF8A93A2)
                                            }
                                        )
                                )
                                Text(
                                    text = when {
                                        viewerState.connected -> "مباشر"
                                        viewerState.connecting -> "جاري الاتصال"
                                        nodeStatus.online -> "جاهزة"
                                        else -> "غير متصلة"
                                    },
                                    color = Color.White,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                        if (nodeStatus.online && nodeStatus.batteryPct >= 0) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = Color.Black.copy(alpha = 0.52f)
                            ) {
                                Text(
                                    text = if (nodeStatus.charging) "شحن ${nodeStatus.batteryPct}%" else "${nodeStatus.batteryPct}%",
                                    color = if (nodeStatus.charging) p.accentEmerald else Color.White,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                        }
                        if (zoomScale > 1.05f && !viewerState.idle) {
                            Surface(
                                onClick = { zoomScale = 1f; panOffset = Offset.Zero },
                                shape = RoundedCornerShape(999.dp),
                                color = p.accentBlue.copy(alpha = 0.82f)
                            ) {
                                Text(
                                    text = String.format(Locale.US, "%.1fx", zoomScale),
                                    color = Color.White,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }

                    if (!viewerState.idle) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Surface(
                                onClick = onRotateCamera,
                                shape = CircleShape,
                                color = Color.Black.copy(alpha = 0.54f),
                                modifier = Modifier.size(30.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(AppIcons.Refresh, contentDescription = "تدوير", tint = Color.White, modifier = Modifier.size(15.dp))
                                }
                            }
                            Surface(
                                onClick = onEnterFullscreen,
                                shape = CircleShape,
                                color = Color.Black.copy(alpha = 0.54f),
                                modifier = Modifier.size(30.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(AppIcons.Maximize, contentDescription = "ملء الشاشة", tint = Color.White, modifier = Modifier.size(15.dp))
                                }
                            }
                        }
                    }
                }
            }

            // 2) INTEGRATED ACTION BAR (Toggle Controls + Close Camera + Quality + Visual Preset)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(p.surface)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Surface(
                    onClick = {
                        if (!viewerState.idle) {
                            RoomCameraSessionManager.sendCommand(
                                if (viewerState.hdQuality) "quality_sd" else "quality_hd"
                            )
                        }
                    },
                    shape = RoundedCornerShape(10.dp),
                    color = p.activePill,
                    modifier = Modifier.height(34.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(AppIcons.Wifi, contentDescription = null, tint = p.activePillText, modifier = Modifier.size(13.dp))
                        Text(
                            text = if (viewerState.hdQuality) "بث HD" else "بث SD",
                            color = p.activePillText,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                Surface(
                    onClick = { visualPreset = visualPreset.next() },
                    shape = RoundedCornerShape(10.dp),
                    color = if (visualPreset == RoomVisualPreset.NORMAL) p.surface2 else p.accentBlue.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, if (visualPreset == RoomVisualPreset.NORMAL) p.border else p.accentBlue.copy(alpha = 0.45f)),
                    modifier = Modifier.height(34.dp)
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 9.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = visualPreset.labelAr,
                            color = if (visualPreset == RoomVisualPreset.NORMAL) p.textMain else p.accentBlue,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1
                        )
                    }
                }

                Spacer(Modifier.weight(1f))

                if (!viewerState.idle) {
                    Surface(
                        onClick = {
                            RoomCameraSessionManager.stopStream()
                            zoomScale = 1f
                            panOffset = Offset.Zero
                        },
                        shape = RoundedCornerShape(10.dp),
                        color = p.dangerRed.copy(alpha = 0.12f),
                        border = BorderStroke(1.dp, p.dangerRed.copy(alpha = 0.42f)),
                        modifier = Modifier.height(34.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(AppIcons.Power, contentDescription = null, tint = p.dangerRed, modifier = Modifier.size(13.dp))
                            Text(
                                text = "إغلاق الكاميرا",
                                color = p.dangerRed,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                Surface(
                    onClick = { showControlsDrawer = !showControlsDrawer },
                    shape = RoundedCornerShape(10.dp),
                    color = p.surface2,
                    border = BorderStroke(1.dp, p.border),
                    modifier = Modifier.height(34.dp)
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (showControlsDrawer) "إخفاء التحكم" else "التحكم",
                            color = p.textMain,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            // 3) COLLAPSIBLE 5-TILE CONTROL DRAWER (1:1 parity with Door Camera 5-button row!)
            AnimatedVisibility(
                visible = showControlsDrawer,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 10.dp, end = 10.dp, bottom = 12.dp, top = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    RoomControlTile(
                        label = if (viewerState.muted) "صامت" else "الصوت",
                        icon = if (viewerState.muted) AppIcons.VolumeOff else AppIcons.VolumeOn,
                        active = !viewerState.idle && !viewerState.muted,
                        accent = p.accentBlue,
                        enabled = !viewerState.idle,
                        onClick = { RoomCameraSessionManager.setMuted(!viewerState.muted) },
                        modifier = Modifier.weight(1f)
                    )
                    RoomControlTile(
                        label = "الفلاش",
                        icon = AppIcons.Sun,
                        active = !viewerState.idle && viewerState.torchOn,
                        accent = p.warnAmber,
                        enabled = !viewerState.idle,
                        onClick = {
                            RoomCameraSessionManager.sendCommand("torch") { put("on", !viewerState.torchOn) }
                        },
                        modifier = Modifier.weight(1f)
                    )
                    RoomControlTile(
                        label = if (viewerState.frontCamera) "أمامية" else "خلفية",
                        icon = AppIcons.Video,
                        active = !viewerState.idle && viewerState.frontCamera,
                        accent = p.activePill,
                        enabled = !viewerState.idle,
                        onClick = { RoomCameraSessionManager.sendCommand("switch_cam") },
                        modifier = Modifier.weight(1f)
                    )
                    RoomControlTile(
                        label = if (rotationDeg == 0) "تدوير" else "${rotationDeg}°",
                        icon = AppIcons.Refresh,
                        active = rotationDeg != 0,
                        accent = p.activePill,
                        enabled = true,
                        onClick = onRotateCamera,
                        modifier = Modifier.weight(1f)
                    )
                    RoomControlTile(
                        label = "لقطة",
                        icon = AppIcons.Camera,
                        active = true,
                        accent = p.accentEmerald,
                        enabled = !viewerState.idle && viewerState.hasVideo,
                        onClick = { triggerSnapshot() },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

@Composable
private fun RoomControlTile(
    label: String,
    icon: ImageVector,
    active: Boolean,
    accent: Color,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val p = LocalAppPalette.current
    val bg = when {
        !enabled -> p.surface2.copy(alpha = 0.65f)
        active -> accent
        else -> p.surface2
    }
    val fg = when {
        !enabled -> p.textSubtle
        active && accent == p.activePill -> p.activePillText
        active -> Color.White
        else -> p.textMain
    }
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(13.dp),
        color = bg,
        border = BorderStroke(1.dp, if (active && enabled) Color.Transparent else p.border),
        modifier = modifier.height(58.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(horizontal = 4.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(18.dp))
            Spacer(Modifier.height(4.dp))
            Text(
                text = label,
                color = fg,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * Full-screen immersive player overlay for Room Camera designed 1:1 to match Door Camera's Fullscreen UI:
 * - True edge-to-edge pure black `#000000` canvas (zero top header gap).
 * - Top bar: Signal/Quality pill (`ممتاز` + battery) + 3 circular glass icons (Mute, Rotate Screen, Exit Fullscreen).
 * - Bottom bar: Exact 5 circular controls centered (Pause/Close, Flash, Large White Shutter, Rotate 90°, Sliders/Effects).
 * - Pinch-to-zoom (1x..4x), pan, double-tap zoom, live auto-orientation + manual 90° rotation, and tap-to-toggle HUD.
 */
@Composable
fun RoomCameraFullscreenOverlay(
    cfg: ServerConfig,
    rotationDeg: Int,
    isLandscapeFullscreen: Boolean,
    onToggleLandscape: () -> Unit,
    onRotateCamera: () -> Unit,
    onExitFullscreen: () -> Unit,
    onToast: (String) -> Unit,
    onSavedMedia: () -> Unit
) {
    val p = LocalAppPalette.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val viewerState by RoomCameraSessionManager.viewerState.collectAsState()
    val nodeStatus by RoomCameraSessionManager.nodeStatus.collectAsState()

    var showHud by remember { mutableStateOf(true) }
    var showEffectsPanel by remember { mutableStateOf(false) }
    var zoomScale by remember { mutableFloatStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }
    var visualPreset by remember { mutableStateOf(RoomVisualPreset.NORMAL) }
    var shutterFlash by remember { mutableStateOf(false) }

    val autoRotDeg = when (viewerState.remoteOrientationDeg) {
        90 -> 270
        270 -> 90
        else -> viewerState.remoteOrientationDeg
    }
    val effectiveRotationDeg = ((autoRotDeg + rotationDeg) % 360 + 360) % 360

    fun triggerFsSnapshot() {
        shutterFlash = true
        scope.launch { delay(130L); shutterFlash = false }
        RoomCameraSessionManager.captureSnapshot(effectiveRotationDeg) { jpeg ->
            if (jpeg != null) {
                scope.launch(Dispatchers.IO) {
                    val (_, url) = LocalMediaStore.saveSnapshotBytes(ctx, jpeg, "camnode_live")
                    LocalMediaStore.pushEvent(
                        ctx = ctx,
                        kind = "room_snapshot",
                        severity = "info",
                        title = "لقطة من ${cfg.roomCameraName}",
                        details = "صورة من البث المباشر",
                        snapshotUrl = url
                    )
                    withContext(Dispatchers.Main) {
                        onToast("تم حفظ اللقطة بنجاح")
                        onSavedMedia()
                    }
                }
            } else {
                onToast("تعذر التقاط الصورة الآن")
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(120f)
            .background(Color.Black)
    ) {
        RoomCameraVideoSurface(
            viewerState = viewerState,
            rotationDeg = effectiveRotationDeg,
            visualPreset = visualPreset,
            zoomScale = zoomScale,
            panOffset = panOffset,
            onUpdateZoomPan = { sc, off ->
                zoomScale = sc
                panOffset = off
            },
            onSingleTap = {
                if (showEffectsPanel) showEffectsPanel = false
                else showHud = !showHud
            },
            modifier = Modifier.fillMaxSize()
        )

        if (shutterFlash) {
            Box(modifier = Modifier.fillMaxSize().background(Color.White.copy(alpha = 0.35f)))
        }

        // TOP HUD BAR — 1:1 Door Camera Fullscreen Match!
        AnimatedVisibility(
            visible = showHud,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.72f), Color.Transparent))
                    )
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                // Start side (RTL right): Signal/Quality pill ("● ممتاز") + optional battery & zoom badge
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = Color.Black.copy(alpha = 0.56f),
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.22f))
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(if (viewerState.connected) p.accentEmerald else p.warnAmber)
                            )
                            Text(
                                text = if (viewerState.connected) "ممتاز" else "جاري الربط",
                                color = Color.White,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold
                            )
                            if (nodeStatus.batteryPct >= 0) {
                                Text(
                                    text = "• ${nodeStatus.batteryPct}%",
                                    color = if (nodeStatus.charging) p.accentEmerald else Color(0xFFB8C2D0),
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                    if (zoomScale > 1.05f) {
                        Surface(
                            onClick = { zoomScale = 1f; panOffset = Offset.Zero },
                            shape = RoundedCornerShape(999.dp),
                            color = p.accentBlue.copy(alpha = 0.85f)
                        ) {
                            Text(
                                text = String.format(Locale.US, "%.1fx", zoomScale),
                                color = Color.White,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            )
                        }
                    }
                }

                // End side (RTL left): 3 circular dark glass buttons (Mute, Landscape Rotate, Exit Fullscreen)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Surface(
                        onClick = { RoomCameraSessionManager.setMuted(!viewerState.muted) },
                        shape = CircleShape,
                        color = Color.Black.copy(alpha = 0.56f),
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.24f)),
                        modifier = Modifier.size(42.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = if (viewerState.muted) AppIcons.VolumeOff else AppIcons.VolumeOn,
                                contentDescription = if (viewerState.muted) "إلغاء الكتم" else "كتم",
                                tint = Color.White,
                                modifier = Modifier.size(19.dp)
                            )
                        }
                    }
                    Surface(
                        onClick = onToggleLandscape,
                        shape = CircleShape,
                        color = if (isLandscapeFullscreen) p.accentEmerald.copy(alpha = 0.88f) else Color.Black.copy(alpha = 0.56f),
                        border = BorderStroke(1.dp, Color.White.copy(alpha = if (isLandscapeFullscreen) 0.5f else 0.24f)),
                        modifier = Modifier.size(42.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = AppIcons.RotateScreen,
                                contentDescription = if (isLandscapeFullscreen) "عرض عمودي" else "عرض أفقي",
                                tint = Color.White,
                                modifier = Modifier.size(19.dp)
                            )
                        }
                    }
                    Surface(
                        onClick = onExitFullscreen,
                        shape = CircleShape,
                        color = Color.Black.copy(alpha = 0.56f),
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.24f)),
                        modifier = Modifier.size(42.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = AppIcons.Minimize,
                                contentDescription = "تصغير",
                                tint = Color.White,
                                modifier = Modifier.size(19.dp)
                            )
                        }
                    }
                }
            }
        }

        // BOTTOM HUD AREA — Optional Floating Visual/Tools Tray + Exact 5 Circular Controls Centered!
        AnimatedVisibility(
            visible = showHud,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.82f)))
                    )
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                AnimatedVisibility(visible = showEffectsPanel) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = Color(0xCC12161E),
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Surface(
                                onClick = { visualPreset = visualPreset.next() },
                                shape = RoundedCornerShape(10.dp),
                                color = if (visualPreset == RoomVisualPreset.NORMAL) Color.White.copy(alpha = 0.10f) else p.accentBlue,
                                modifier = Modifier.weight(1f).height(36.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(visualPreset.labelAr, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                            Surface(
                                onClick = {
                                    RoomCameraSessionManager.sendCommand(
                                        if (viewerState.hdQuality) "quality_sd" else "quality_hd"
                                    )
                                },
                                shape = RoundedCornerShape(10.dp),
                                color = Color.White.copy(alpha = 0.10f),
                                modifier = Modifier.weight(0.8f).height(36.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(if (viewerState.hdQuality) "HD" else "SD", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                            Surface(
                                onClick = { RoomCameraSessionManager.sendCommand("switch_cam") },
                                shape = RoundedCornerShape(10.dp),
                                color = Color.White.copy(alpha = 0.10f),
                                modifier = Modifier.weight(1f).height(36.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(if (viewerState.frontCamera) "أمامية" else "خلفية", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                            Surface(
                                onClick = {
                                    RoomCameraSessionManager.stopStream()
                                    onExitFullscreen()
                                },
                                shape = RoundedCornerShape(10.dp),
                                color = p.dangerRed.copy(alpha = 0.85f),
                                modifier = Modifier.weight(1f).height(36.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text("إغلاق الكاميرا", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }

                // Exact 5 Circular Controls Centered (1:1 match to Door Camera Fullscreen!)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(18.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // 1) Visual Effects / Quick Tools (Sliders)
                    Surface(
                        onClick = { showEffectsPanel = !showEffectsPanel },
                        shape = CircleShape,
                        color = if (showEffectsPanel) p.accentBlue.copy(alpha = 0.85f) else Color.Black.copy(alpha = 0.56f),
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.28f)),
                        modifier = Modifier.size(46.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(AppIcons.Sliders, contentDescription = "التأثيرات", tint = Color.White, modifier = Modifier.size(20.dp))
                        }
                    }

                    // 2) Rotate Camera 90°
                    Surface(
                        onClick = onRotateCamera,
                        shape = CircleShape,
                        color = if (rotationDeg != 0) p.accentBlue.copy(alpha = 0.80f) else Color.Black.copy(alpha = 0.56f),
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.28f)),
                        modifier = Modifier.size(46.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(AppIcons.Refresh, contentDescription = "تدوير 90°", tint = Color.White, modifier = Modifier.size(20.dp))
                        }
                    }

                    // 3) LARGE CENTER SHUTTER BUTTON (Exact Door Camera white ring + inner white circle + black Camera icon!)
                    Box(
                        modifier = Modifier
                            .size(68.dp)
                            .clip(CircleShape)
                            .border(2.5.dp, Color.White, CircleShape)
                            .padding(5.dp)
                            .clip(CircleShape)
                            .background(Color.White)
                            .clickable { triggerFsSnapshot() },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(AppIcons.Camera, contentDescription = "التقاط صورة", tint = Color(0xFF111318), modifier = Modifier.size(26.dp))
                    }

                    // 4) Torch / Flash Toggle
                    Surface(
                        onClick = {
                            RoomCameraSessionManager.sendCommand("torch") { put("on", !viewerState.torchOn) }
                        },
                        shape = CircleShape,
                        color = if (viewerState.torchOn) p.warnAmber.copy(alpha = 0.88f) else Color.Black.copy(alpha = 0.56f),
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.28f)),
                        modifier = Modifier.size(46.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(AppIcons.Sun, contentDescription = "الفلاش", tint = Color.White, modifier = Modifier.size(20.dp))
                        }
                    }

                    // 5) Pause / Close Camera cleanly
                    Surface(
                        onClick = {
                            RoomCameraSessionManager.stopStream()
                            onExitFullscreen()
                        },
                        shape = CircleShape,
                        color = Color.Black.copy(alpha = 0.56f),
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.28f)),
                        modifier = Modifier.size(46.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(AppIcons.Pause, contentDescription = "إيقاف الكاميرا", tint = Color.White, modifier = Modifier.size(20.dp))
                        }
                    }
                }
            }
        }
    }
}
