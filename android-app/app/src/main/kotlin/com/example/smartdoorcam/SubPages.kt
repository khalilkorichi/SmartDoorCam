package com.example.smartdoorcam

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import android.provider.Settings
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.zIndex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.hypot

@Immutable
data class MediaPreviewRequest(
    val title: String,
    val url: String,
    val kind: String, // "photo" or "video"
    val fallbackUrl: String? = null
)

/**
 * Copies sensitive encrypted bundles/tokens with Android 13+ EXTRA_IS_SENSITIVE flag so the OS
 * hides clipboard previews on screen and suppresses keyboard/suggestion logging.
 * Safely catches TransactionTooLargeException on huge bundles and returns false when oversized.
 */
fun copySensitiveToClipboard(ctx: Context, label: String, secretText: String): Boolean {
    return try {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        val clip = ClipData.newPlainText(label, secretText)
        clip.description.extras = PersistableBundle().apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            } else {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
        }
        cm.setPrimaryClip(clip)
        true
    } catch (_: Throwable) {
        false
    }
}

/** Reads plain text directly from Android ClipboardManager (bypasses keyboard paste length truncation!). */
fun readTextFromClipboard(ctx: Context): String? {
    return try {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
        val clip = cm.primaryClip ?: return null
        if (clip.itemCount <= 0) return null
        clip.getItemAt(0)?.coerceToText(ctx)?.toString()
    } catch (_: Throwable) {
        null
    }
}

fun arabicLabelForRecording(filename: String, kind: String): String =
    RecordingsEngine.defaultArabicLabel(filename, kind)

fun launchMediaShareSheet(ctx: Context, uris: List<Uri>, allVideos: Boolean, allPhotos: Boolean): Boolean {
    if (uris.isEmpty()) return false
    val mime = when {
        allVideos -> "video/*"
        allPhotos -> "image/*"
        else -> "*/*"
    }
    val intent = if (uris.size == 1) {
        Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uris.first())
            clipData = ClipData.newUri(ctx.contentResolver, "SmartDoorCam Media", uris.first())
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    } else {
        Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = mime
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            clipData = ClipData.newUri(ctx.contentResolver, "SmartDoorCam Media", uris.first()).apply {
                for (i in 1 until uris.size) addItem(ClipData.Item(uris[i]))
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
    val chooser = Intent.createChooser(intent, "مشاركة التسجيلات").apply {
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (ctx !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return runCatching { ctx.startActivity(chooser); true }.getOrDefault(false)
}

@Composable
fun PageHeader(
    icon: ImageVector,
    title: String,
    subtitle: String,
    action: (@Composable () -> Unit)? = null
) {
    val p = LocalAppPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.weight(1f)
        ) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = p.surface,
                border = BorderStroke(1.dp, p.border),
                modifier = Modifier.size(40.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(icon, contentDescription = null, tint = p.textMain, modifier = Modifier.size(20.dp))
                }
            }
            Column {
                Text(title, fontWeight = FontWeight.Bold, fontSize = 16.sp, color = p.textMain)
                Text(subtitle, fontSize = 11.5.sp, color = p.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        action?.invoke()
    }
}

/** Process-scoped IO executor for non-blocking native MediaPlayer / MediaDataSource teardown. */
private val mediaReleaseScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/** Gates offscreen HorizontalPager thumbnails so neighbor pages never fire eager disk/network fetches on launch. */
val LocalPageVisible = compositionLocalOf { true }

@Composable
fun MediaThumbnail(
    cfg: ServerConfig,
    url: String?,
    isVideo: Boolean = false,
    fallbackUrl: String? = null,
    fallbackIsVideo: Boolean = false,
    rejectBlankFrame: Boolean = false,
    showVideoPlayOverlay: Boolean = true,
    blurEffect: Boolean = false,
    shape: Shape = RoundedCornerShape(10.dp),
    emptyContent: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val p = LocalAppPalette.current
    val ctx = LocalContext.current
    val isScrollBusy = LocalScrollBusyProvider.current
    val pageVisible = LocalPageVisible.current
    val normPrimary = remember(url) { url?.substringBefore('?')?.trim()?.takeIf { it.isNotBlank() } }
    val normFallback = remember(fallbackUrl, normPrimary) {
        fallbackUrl?.substringBefore('?')?.trim()?.takeIf { it.isNotBlank() && it != normPrimary }
    }
    val primaryKey = remember(normPrimary, cfg.operationMode, cfg.serverUrl) {
        normPrimary?.let { DoorRepository.thumbnailCacheKey(cfg, it) }
    }
    val fallbackKey = remember(normFallback, cfg.operationMode, cfg.serverUrl) {
        normFallback?.let { DoorRepository.thumbnailCacheKey(cfg, it) }
    }
    val primaryKnownBlank = remember(primaryKey, rejectBlankFrame) {
        rejectBlankFrame && primaryKey != null && LocalMediaStore.isCachedThumbBlank(primaryKey)
    }
    val fallbackKnownBlank = remember(fallbackKey, rejectBlankFrame) {
        rejectBlankFrame && fallbackKey != null && LocalMediaStore.isCachedThumbBlank(fallbackKey)
    }
    val hasSource = (normPrimary != null && !primaryKnownBlank) || (normFallback != null && !fallbackKnownBlank)
    val initialCached = remember(primaryKey, fallbackKey, isVideo, rejectBlankFrame) {
        // O(1) RAM cache lookup — blank-frame flag is precomputed off-main-thread inside putCachedThumb (ZERO main-thread getPixel!)
        primaryKey?.let { k ->
            LocalMediaStore.getCachedThumb(k)?.takeIf { !rejectBlankFrame || !LocalMediaStore.isCachedThumbBlank(k) }
        } ?: fallbackKey?.let { k ->
            LocalMediaStore.getCachedThumb(k)?.takeIf { !rejectBlankFrame || !LocalMediaStore.isCachedThumbBlank(k) }
        }
    }
    var bmp by remember(primaryKey, fallbackKey, isVideo, rejectBlankFrame) {
        mutableStateOf(initialCached)
    }
    var loadDone by remember(primaryKey, fallbackKey, isVideo, rejectBlankFrame) {
        mutableStateOf(!hasSource || initialCached != null)
    }
    var wasInstantCacheHit by remember(primaryKey, fallbackKey, isVideo, rejectBlankFrame) {
        mutableStateOf(initialCached != null)
    }
    // Track viewport disposal explicitly so fast-scrolled offscreen cards abort cleanly before mutating state
    val inViewport = remember(primaryKey, fallbackKey) { java.util.concurrent.atomic.AtomicBoolean(true) }
    DisposableEffect(primaryKey, fallbackKey) {
        inViewport.set(true)
        onDispose { inViewport.set(false) }
    }
    LaunchedEffect(pageVisible, primaryKey, fallbackKey, isVideo, fallbackIsVideo, rejectBlankFrame) {
        if (bmp != null || !hasSource) {
            loadDone = true
            return@LaunchedEffect
        }
        // Never fetch thumbnails on offscreen beyondViewportPageCount neighbor tabs until visible!
        if (!pageVisible) return@LaunchedEffect
        // Fling-bypass settle guard: if user is fast-scrolling past this card, wait briefly without recomposing;
        // cards that leave the viewport cancel this coroutine BEFORE touching disk or AES decryption!
        var waitedMs = 0L
        while (isScrollBusy() && waitedMs < 140L) {
            delay(28L)
            waitedMs += 28L
        }
        if (!inViewport.get()) return@LaunchedEffect

        var loaded: Bitmap? = null
        var darkCandidate: Bitmap? = null
        if (normPrimary != null && !primaryKnownBlank) {
            val primaryBmp = DoorRepository.fetchThumbnail(ctx, cfg, normPrimary, isVideo)
            if (!inViewport.get()) return@LaunchedEffect
            if (primaryBmp != null) {
                val isBlank = rejectBlankFrame && (
                    (primaryKey != null && LocalMediaStore.isCachedThumbBlank(primaryKey)) ||
                    withContext(Dispatchers.Default) { LocalMediaStore.isBlankBlackBitmap(primaryBmp) }
                )
                if (!isBlank) {
                    loaded = primaryBmp
                } else {
                    darkCandidate = primaryBmp
                }
            }
        }
        if (loaded == null && normFallback != null && !fallbackKnownBlank && inViewport.get()) {
            val fbBmp = DoorRepository.fetchThumbnail(ctx, cfg, normFallback, fallbackIsVideo)
            if (!inViewport.get()) return@LaunchedEffect
            if (fbBmp != null) {
                val isBlank = rejectBlankFrame && (
                    (fallbackKey != null && LocalMediaStore.isCachedThumbBlank(fallbackKey)) ||
                    withContext(Dispatchers.Default) { LocalMediaStore.isBlankBlackBitmap(fbBmp) }
                )
                if (!isBlank) {
                    loaded = fbBmp
                } else if (darkCandidate == null) {
                    darkCandidate = fbBmp
                }
            }
        }
        if (inViewport.get()) {
            wasInstantCacheHit = false
            bmp = loaded ?: if (!rejectBlankFrame) darkCandidate else null
            loadDone = true
        }
    }
    // Software bilinear blur fallback for Android 8–11 (API 26–30) computed off Main Thread + properly recycled
    var displayBmp by remember(bmp, blurEffect) { mutableStateOf(bmp) }
    LaunchedEffect(bmp, blurEffect) {
        val raw = bmp
        if (raw == null || !blurEffect || Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            displayBmp = raw
        } else {
            val blurred = withContext(Dispatchers.Default) {
                runCatching { Bitmap.createScaledBitmap(raw, 20, 12, true) }.getOrDefault(raw)
            }
            displayBmp = blurred
        }
    }
    DisposableEffect(displayBmp, bmp) {
        val b = displayBmp
        val orig = bmp
        onDispose {
            if (b != null && b !== orig && !b.isRecycled) runCatching { b.recycle() }
        }
    }
    val displayImageBitmap = remember(displayBmp) {
        displayBmp?.takeIf { !it.isRecycled }?.asImageBitmap()
    }
    // Zero Animatable allocation & zero graphicsLayer alpha pass when served instantly from RAM LRU cache!
    val animatedAlpha: State<Float>? = if (!wasInstantCacheHit) {
        animateFloatAsState(
            targetValue = if (displayImageBitmap != null) 1f else 0f,
            animationSpec = AppMotion.fastEffects(),
            label = "thumb_fade"
        )
    } else null
    Box(
        modifier = modifier
            .clip(shape)
            .background(if (displayImageBitmap != null) Color(0xFF10151F) else p.surface2),
        contentAlignment = Alignment.Center
    ) {
        if (displayImageBitmap != null) {
            Image(
                bitmap = displayImageBitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .then(
                        if (animatedAlpha != null) Modifier.graphicsLayer { alpha = animatedAlpha.value }
                        else Modifier
                    )
                    .then(
                        if (blurEffect && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Modifier.blur(12.dp)
                        else Modifier
                    )
            )
            if (isVideo && showVideoPlayOverlay) {
                Surface(
                    shape = CircleShape,
                    color = Color.Black.copy(alpha = 0.56f),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.72f)),
                    modifier = Modifier.size(30.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            AppIcons.Play,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
            }
        } else if (!loadDone) {
            if (pageVisible) {
                SkeletonBox(
                    modifier = Modifier.fillMaxSize(),
                    shape = shape
                )
            } else {
                // Offscreen HorizontalPager tab: static calm placeholder (0 ShimmerClock acquisitions, 0% idle GPU!)
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(skeletonToneFor(p).base)
                )
            }
        } else if (emptyContent != null) {
            emptyContent()
        } else {
            Surface(
                shape = CircleShape,
                color = if (isVideo) p.accentEmerald.copy(alpha = 0.18f) else p.border.copy(alpha = 0.75f),
                modifier = Modifier.size(30.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        if (isVideo) AppIcons.Video else AppIcons.Image,
                        contentDescription = null,
                        tint = if (isVideo) p.accentEmerald else p.textMuted,
                        modifier = Modifier.size(15.dp)
                    )
                }
            }
        }
    }
}

private fun applyTextureFitMatrix(tv: TextureView, viewW: Int, viewH: Int, videoW: Int, videoH: Int) {
    if (viewW <= 0 || viewH <= 0 || videoW <= 0 || videoH <= 0) return
    val viewAspect = viewW.toFloat() / viewH.toFloat()
    val videoAspect = videoW.toFloat() / videoH.toFloat()
    val scaleX = if (videoAspect > viewAspect) 1f else (videoAspect / viewAspect)
    val scaleY = if (videoAspect > viewAspect) (viewAspect / videoAspect) else 1f
    val m = Matrix()
    m.setScale(scaleX, scaleY, viewW * 0.5f, viewH * 0.5f)
    tv.setTransform(m)
}

private class MediaPreviewNativeRefs {
    var stageSize: IntSize = IntSize.Zero
    var contentAspect: Float = 16f / 9f
    var mediaPlayer: MediaPlayer? = null
    var mediaDataSource: MediaDataSource? = null
    var videoSurface: Surface? = null
    var textureView: TextureView? = null
    var videoPrepJob: Job? = null
    var vidWidthPx: Int = 0
    var vidHeightPx: Int = 0
}

@Composable
fun MediaPreviewDialog(
    cfg: ServerConfig,
    req: MediaPreviewRequest,
    onDismiss: () -> Unit,
    onToast: (String) -> Unit = {},
    onDeleted: () -> Unit = {},
    onRenamed: () -> Unit = {}
) {
    val p = LocalAppPalette.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val canDeleteMedia = req.url.startsWith("/media/recordings/") || req.url.startsWith("/media/snapshots/")
    var confirmDeleteDialog by remember(req.url) { mutableStateOf(false) }
    var showRenameDialog by remember(req.url) { mutableStateOf(false) }
    var renameDraft by remember(req.url) {
        // Non-blocking O(1) RAM peek — never reads encrypted titles JSON on main thread during Dialog open!
        val cachedTitle = LocalMediaStore.peekCachedMediaTitles()?.get(req.url)
        mutableStateOf(cachedTitle ?: req.title.substringBefore(" — "))
    }
    LaunchedEffect(req.url) {
        if (LocalMediaStore.peekCachedMediaTitles() == null) {
            val saved = withContext(Dispatchers.IO) { LocalMediaStore.getMediaTitles(ctx)[req.url] }
            if (!saved.isNullOrBlank()) renameDraft = saved
        }
    }
    var displayTitle by remember(req.url) { mutableStateOf(req.title) }
    var mediaRetryTick by remember(req.url) { mutableStateOf(0) }
    var savingGallery by remember(req.url) { mutableStateOf(false) }
    var sharingBusy by remember(req.url) { mutableStateOf(false) }

    // Interactive Zoom State (identical physics to Live Fullscreen: 2-finger pinch 1x-5x, 1-finger pan, double-tap 2.6x!)
    var expandedFullscreen by remember(req.url) { mutableStateOf(false) }
    val zoomAnim = remember(req.url) { Animatable(1f).apply { updateBounds(lowerBound = 1f) } }
    val panXAnim = remember(req.url) { Animatable(0f) }
    val panYAnim = remember(req.url) { Animatable(0f) }

    // Non-Snapshot imperative holder for native video/view handles & stage bounds -> ZERO Frame-1 dialog recompositions!
    val refs = remember(req.url) { MediaPreviewNativeRefs() }
    val videoDisposedFlag = remember(req.url, mediaRetryTick) { AtomicBoolean(false) }
    var vidReady by remember(req.url, mediaRetryTick) { mutableStateOf(false) }
    var vidFirstFrame by remember(req.url, mediaRetryTick) { mutableStateOf(false) }
    var vidError by remember(req.url, mediaRetryTick) { mutableStateOf(false) }
    var vidPlaying by remember(req.url, mediaRetryTick) { mutableStateOf(false) }
    var vidMuted by remember(req.url) { mutableStateOf(false) }
    var vidDurationSec by remember(req.url, mediaRetryTick) { mutableStateOf(0f) }

    fun releaseNativeVideo() {
        videoDisposedFlag.set(true)
        val prepJob = refs.videoPrepJob
        val mp = refs.mediaPlayer
        val ds = refs.mediaDataSource
        val surf = refs.videoSurface
        refs.videoPrepJob = null
        refs.mediaPlayer = null
        refs.mediaDataSource = null
        refs.videoSurface = null
        // Clear listeners & cancel prepJob synchronously on Main (0ms), then trigger non-blocking IO abort!
        runCatching {
            mp?.setOnPreparedListener(null)
            mp?.setOnVideoSizeChangedListener(null)
            mp?.setOnInfoListener(null)
            mp?.setOnErrorListener(null)
        }
        prepJob?.cancel()
        (ds as? AbortableMediaDataSource)?.abortActiveIo()
        if (prepJob != null || mp != null || ds != null || surf != null) {
            mediaReleaseScope.launch {
                // Wait for any in-flight setDataSource() on Dispatchers.IO to unwind before releasing mp/ds!
                runCatching { prepJob?.cancelAndJoin() }
                runCatching { mp?.stop() }
                runCatching { mp?.release() }
                runCatching { ds?.close() }
                runCatching { surf?.release() }
            }
        }
    }

    fun toggleNativeVideoPlay() {
        val mp = refs.mediaPlayer ?: return
        if (!vidReady) return
        runCatching {
            if (mp.isPlaying) {
                mp.pause()
                vidPlaying = false
            } else {
                mp.start()
                vidPlaying = true
            }
        }
    }

    fun toggleNativeVideoMute() {
        val next = !vidMuted
        vidMuted = next
        val vol = if (next) 0f else 1f
        runCatching { refs.mediaPlayer?.setVolume(vol, vol) }
    }

    fun seekNativeVideo(sec: Float) {
        val mp = refs.mediaPlayer ?: return
        if (!vidReady) return
        val ms = (sec * 1000f).toInt().coerceAtLeast(0)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                mp.seekTo(ms.toLong(), MediaPlayer.SEEK_PREVIOUS_SYNC)
            } else {
                mp.seekTo(ms)
            }
        }
    }

    // Re-apply aspect-ratio transform cleanly when fullscreen toggles
    LaunchedEffect(expandedFullscreen) {
        val tv = refs.textureView ?: return@LaunchedEffect
        if (refs.vidWidthPx > 0 && refs.vidHeightPx > 0 && tv.width > 0 && tv.height > 0) {
            applyTextureFitMatrix(tv, tv.width, tv.height, refs.vidWidthPx, refs.vidHeightPx)
        }
    }

    val latestMotionScheme by rememberUpdatedState(MaterialTheme.motionScheme)

    fun resetPreviewZoom(animate: Boolean = true) {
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

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = !expandedFullscreen
        )
    ) {
        val dlgView = LocalView.current
        SideEffect {
            if (dlgView.layoutDirection != View.LAYOUT_DIRECTION_RTL) {
                dlgView.layoutDirection = View.LAYOUT_DIRECTION_RTL
            }
        }
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        Surface(
            modifier = if (expandedFullscreen) {
                Modifier.fillMaxSize()
            } else {
                Modifier
                    .fillMaxWidth(0.95f)
                    .clip(RoundedCornerShape(20.dp))
            },
            color = if (expandedFullscreen) Color.Black else p.surface,
            border = if (expandedFullscreen) null else BorderStroke(1.dp, p.border)
        ) {
            Column(
                modifier = if (expandedFullscreen) {
                    Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(10.dp)
                } else {
                    Modifier.padding(14.dp)
                },
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Header: Title + Expand Fullscreen Toggle + Close
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = if (req.kind == "video") AppIcons.Video else AppIcons.Image,
                            contentDescription = if (req.kind == "video") "فيديو" else "صورة",
                            tint = if (req.kind == "video") p.accentEmerald else p.accentBlue,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = displayTitle,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.5.sp,
                            color = if (expandedFullscreen) Color.White else p.textMain,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = {
                                resetPreviewZoom(animate = false)
                                expandedFullscreen = !expandedFullscreen
                            },
                            modifier = Modifier.size(34.dp)
                        ) {
                            Icon(
                                if (expandedFullscreen) AppIcons.Minimize else AppIcons.Maximize,
                                contentDescription = if (expandedFullscreen) "تصغير" else "ملء الشاشة",
                                tint = if (expandedFullscreen) Color.White else p.textMuted,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        IconButton(onClick = onDismiss, modifier = Modifier.size(34.dp)) {
                            Icon(
                                AppIcons.Close,
                                contentDescription = "إغلاق",
                                tint = if (expandedFullscreen) Color.White else p.textMuted,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }

                // Interactive Zoomable Viewport (works identically for BOTH Photos AND Videos!)
                val stageModifier = if (expandedFullscreen) {
                    Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.Black)
                } else {
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(16f / 10f)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.Black)
                }

                Box(
                    modifier = stageModifier
                        .clipToBounds()
                        .onSizeChanged { sz ->
                            refs.stageSize = sz
                            val tv = refs.textureView
                            if (tv != null && refs.vidWidthPx > 0 && refs.vidHeightPx > 0 && sz.width > 0 && sz.height > 0) {
                                applyTextureFitMatrix(tv, sz.width, sz.height, refs.vidWidthPx, refs.vidHeightPx)
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    // Zoomable Media Layer (Photo OR Native Hardware TextureView Video)
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                val z = zoomAnim.value.coerceAtLeast(1f)
                                scaleX = z
                                scaleY = z
                                translationX = panXAnim.value
                                translationY = panYAnim.value
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        if (req.kind == "video") {
                            var videoPoster by remember(req.url, cfg.operationMode, cfg.serverUrl) {
                                mutableStateOf<Bitmap?>(
                                    LocalMediaStore.getCachedThumb(DoorRepository.thumbnailCacheKey(cfg, req.url))
                                        ?: req.fallbackUrl?.takeIf { it.isNotBlank() }?.let {
                                            LocalMediaStore.getCachedThumb(DoorRepository.thumbnailCacheKey(cfg, it))
                                        }
                                )
                            }
                            // Only fetch lightweight JPEG fallbackUrl as poster; NEVER double-open video via MediaMetadataRetriever in parallel!
                            LaunchedEffect(req.url, req.fallbackUrl, cfg.operationMode, cfg.serverUrl) {
                                if (videoPoster == null && !req.fallbackUrl.isNullOrBlank()) {
                                    videoPoster = DoorRepository.fetchThumbnail(ctx, cfg, req.fallbackUrl, isVideo = false)
                                }
                            }
                            DisposableEffect(req.url, mediaRetryTick) {
                                onDispose { releaseNativeVideo() }
                            }
                            key(req.url, mediaRetryTick) {
                                AndroidView(
                                    factory = { tvCtx ->
                                        TextureView(tvCtx).apply {
                                            refs.textureView = this
                                            layoutParams = ViewGroup.LayoutParams(
                                                ViewGroup.LayoutParams.MATCH_PARENT,
                                                ViewGroup.LayoutParams.MATCH_PARENT
                                            )
                                            isOpaque = false
                                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                                    // Release any prior surface/player cleanly before binding a recreated SurfaceTexture
                                                    releaseNativeVideo()
                                                    videoDisposedFlag.set(false)
                                                    val surface = Surface(st)
                                                    refs.videoSurface = surface
                                                    refs.videoPrepJob = scope.launch {
                                                        val src = DoorRepository.openVideoPlaybackSource(ctx, cfg, req.url)
                                                        // Race guard: if dialog closed or surface replaced during IO, close source on IO!
                                                        if (videoDisposedFlag.get() || !isActive || refs.videoSurface !== surface) {
                                                            val dsToClose = (src as? DoorRepository.VideoPlaybackSource.StreamSource)?.dataSource
                                                            if (dsToClose != null) {
                                                                (dsToClose as? AbortableMediaDataSource)?.abortActiveIo()
                                                                mediaReleaseScope.launch { runCatching { dsToClose.close() } }
                                                            }
                                                            return@launch
                                                        }
                                                        if (src == null) {
                                                            vidError = true
                                                            return@launch
                                                        }
                                                        val mp = MediaPlayer()
                                                        // Register refs BEFORE setDataSource so releaseNativeVideo() exclusively owns cleanup on dismiss!
                                                        refs.mediaPlayer = mp
                                                        if (src is DoorRepository.VideoPlaybackSource.StreamSource) {
                                                            refs.mediaDataSource = src.dataSource
                                                        }
                                                        try {
                                                            mp.isLooping = true
                                                            mp.setSurface(surface)
                                                            mp.setOnVideoSizeChangedListener { sizeMp, vw, vh ->
                                                                if (!videoDisposedFlag.get() && refs.mediaPlayer === sizeMp && vw > 0 && vh > 0) {
                                                                    refs.vidWidthPx = vw
                                                                    refs.vidHeightPx = vh
                                                                    refs.contentAspect = vw.toFloat() / vh.toFloat()
                                                                    applyTextureFitMatrix(this@apply, width, height, vw, vh)
                                                                }
                                                            }
                                                            mp.setOnInfoListener { infoMp, what, _ ->
                                                                if (!videoDisposedFlag.get() && refs.mediaPlayer === infoMp && what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                                                                    vidFirstFrame = true
                                                                }
                                                                false
                                                            }
                                                            mp.setOnPreparedListener { readyMp ->
                                                                if (videoDisposedFlag.get() || refs.mediaPlayer !== readyMp) {
                                                                    // releaseNativeVideo() exclusively owns MediaPlayer.release() -> zero double-release!
                                                                    return@setOnPreparedListener
                                                                }
                                                                val durMs = readyMp.duration
                                                                if (durMs > 0) vidDurationSec = durMs / 1000f
                                                                val vw = readyMp.videoWidth
                                                                val vh = readyMp.videoHeight
                                                                if (vw > 0 && vh > 0) {
                                                                    refs.vidWidthPx = vw
                                                                    refs.vidHeightPx = vh
                                                                    refs.contentAspect = vw.toFloat() / vh.toFloat()
                                                                    applyTextureFitMatrix(this@apply, width, height, vw, vh)
                                                                }
                                                                val vol = if (vidMuted) 0f else 1f
                                                                readyMp.setVolume(vol, vol)
                                                                readyMp.start()
                                                                vidReady = true
                                                                vidPlaying = true
                                                                vidFirstFrame = true
                                                            }
                                                            mp.setOnErrorListener { errMp, _, _ ->
                                                                if (videoDisposedFlag.get() || refs.mediaPlayer !== errMp) return@setOnErrorListener true
                                                                vidError = true
                                                                vidPlaying = false
                                                                true
                                                            }
                                                            // Offload native setDataSource (calls dataSource.getSize() synchronously!) off Main Thread
                                                            withContext(Dispatchers.IO) {
                                                                when (src) {
                                                                    is DoorRepository.VideoPlaybackSource.LocalFile ->
                                                                        mp.setDataSource(src.file.absolutePath)
                                                                    is DoorRepository.VideoPlaybackSource.StreamSource ->
                                                                        mp.setDataSource(src.dataSource)
                                                                }
                                                            }
                                                            if (videoDisposedFlag.get() || !isActive || refs.videoSurface !== surface || refs.mediaPlayer !== mp) {
                                                                // If releaseNativeVideo() didn't already claim ownership, clean up cleanly on IO
                                                                if (refs.mediaPlayer === mp) {
                                                                    val dsToClose = (src as? DoorRepository.VideoPlaybackSource.StreamSource)?.dataSource
                                                                    refs.mediaPlayer = null
                                                                    if (refs.mediaDataSource === dsToClose) refs.mediaDataSource = null
                                                                    (dsToClose as? AbortableMediaDataSource)?.abortActiveIo()
                                                                    mediaReleaseScope.launch {
                                                                        runCatching { mp.release() }
                                                                        runCatching { dsToClose?.close() }
                                                                    }
                                                                }
                                                                return@launch
                                                            }
                                                            mp.prepareAsync()
                                                        } catch (ce: kotlinx.coroutines.CancellationException) {
                                                            if (refs.mediaPlayer === mp) {
                                                                val dsToClose = (src as? DoorRepository.VideoPlaybackSource.StreamSource)?.dataSource
                                                                refs.mediaPlayer = null
                                                                if (refs.mediaDataSource === dsToClose) refs.mediaDataSource = null
                                                                (dsToClose as? AbortableMediaDataSource)?.abortActiveIo()
                                                                mediaReleaseScope.launch {
                                                                    runCatching { mp.release() }
                                                                    runCatching { dsToClose?.close() }
                                                                }
                                                            }
                                                            throw ce
                                                        } catch (_: Exception) {
                                                            if (refs.mediaPlayer === mp) {
                                                                val dsToClose = (src as? DoorRepository.VideoPlaybackSource.StreamSource)?.dataSource
                                                                refs.mediaPlayer = null
                                                                if (refs.mediaDataSource === dsToClose) refs.mediaDataSource = null
                                                                (dsToClose as? AbortableMediaDataSource)?.abortActiveIo()
                                                                mediaReleaseScope.launch {
                                                                    runCatching { mp.release() }
                                                                    runCatching { dsToClose?.close() }
                                                                }
                                                                vidError = true
                                                            }
                                                        }
                                                    }
                                                }

                                                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                                                    if (refs.vidWidthPx > 0 && refs.vidHeightPx > 0) {
                                                        applyTextureFitMatrix(this@apply, w, h, refs.vidWidthPx, refs.vidHeightPx)
                                                    }
                                                }

                                                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                                    releaseNativeVideo()
                                                    return true
                                                }

                                                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                                                    if (!vidFirstFrame) vidFirstFrame = true
                                                }
                                            }
                                        }
                                    },
                                    modifier = Modifier.fillMaxSize()
                                )
                            }

                            // Crisp poster while MediaPlayer prepares its very first frame (zero black flash!)
                            val posterImageBmp = remember(videoPoster) {
                                videoPoster?.takeIf { !it.isRecycled }?.asImageBitmap()
                            }
                            if (!vidFirstFrame && !vidError && posterImageBmp != null) {
                                Image(
                                    bitmap = posterImageBmp,
                                    contentDescription = req.title,
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                            if (!vidReady && !vidError) {
                                if (posterImageBmp != null) {
                                    // RTL translucent shimmer sweep over poster while decoder prepares (zero spinner!)
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .rtlButtonShimmer(
                                                busy = true,
                                                shape = RoundedCornerShape(14.dp),
                                                highlightAlpha = 0.24f
                                            )
                                    )
                                } else {
                                    SkeletonBox(
                                        modifier = Modifier.fillMaxSize(),
                                        shape = RoundedCornerShape(14.dp),
                                        darkStage = true
                                    )
                                }
                            }
                            if (vidError) {
                                // If video file is unavailable/deleted, gracefully show fallback snapshot if present
                                if (posterImageBmp != null) {
                                    Image(
                                        bitmap = posterImageBmp,
                                        contentDescription = req.title,
                                        contentScale = ContentScale.Fit,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                }
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier
                                        .background(Color.Black.copy(alpha = 0.76f), RoundedCornerShape(12.dp))
                                        .padding(16.dp)
                                ) {
                                    Icon(AppIcons.Video, contentDescription = null, tint = Color(0xFFFCA5A5), modifier = Modifier.size(28.dp))
                                    Text(
                                        "تعذر تشغيل المقطع — ربما لم يكتمل الحفظ أو تم حذفه",
                                        color = Color(0xFFFCA5A5),
                                        fontSize = 12.sp,
                                        textAlign = TextAlign.Center
                                    )
                                    Button(
                                        onClick = { mediaRetryTick++ },
                                        colors = ButtonDefaults.buttonColors(containerColor = p.accentEmerald, contentColor = Color.White),
                                        shape = RoundedCornerShape(999.dp),
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                                    ) {
                                        Icon(AppIcons.Refresh, contentDescription = null, modifier = Modifier.size(14.dp))
                                        Spacer(Modifier.width(5.dp))
                                        Text("إعادة المحاولة", fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        } else {
                            // Instant Frame-1 preview from already-cached thumbnail while full-res bitmap loads on Dispatchers.IO!
                            val thumbKey = remember(req.url, cfg.operationMode, cfg.serverUrl) {
                                DoorRepository.thumbnailCacheKey(cfg, req.url)
                            }
                            var bmp by remember(thumbKey, mediaRetryTick) {
                                mutableStateOf(LocalMediaStore.getCachedThumb(thumbKey))
                            }
                            var bmpLoadDone by remember(req.url, cfg.operationMode, mediaRetryTick) { mutableStateOf(false) }
                            var isDarkFrame by remember(req.url, cfg.operationMode, mediaRetryTick) { mutableStateOf(false) }
                            LaunchedEffect(req.url, req.fallbackUrl, cfg.operationMode, mediaRetryTick) {
                                bmpLoadDone = false
                                var loaded = DoorRepository.fetchBitmap(ctx, cfg, req.url)
                                if (loaded == null && !req.fallbackUrl.isNullOrBlank()) {
                                    loaded = DoorRepository.fetchBitmap(ctx, cfg, req.fallbackUrl)
                                }
                                val darkFlag = if (loaded != null) {
                                    withContext(Dispatchers.Default) { LocalMediaStore.isBlankBlackBitmap(loaded) }
                                } else false
                                bmp = loaded
                                isDarkFrame = darkFlag
                                bmpLoadDone = true
                                if (loaded != null && loaded.width > 0 && loaded.height > 0) {
                                    refs.contentAspect = loaded.width.toFloat() / loaded.height.toFloat()
                                }
                            }
                            val photoImageBmp = remember(bmp) {
                                bmp?.takeIf { !it.isRecycled }?.asImageBitmap()
                            }
                            if (photoImageBmp != null) {
                                Image(
                                    bitmap = photoImageBmp,
                                    contentDescription = req.title,
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.fillMaxSize()
                                )
                                if (isDarkFrame) {
                                    Surface(
                                        shape = RoundedCornerShape(999.dp),
                                        color = Color.Black.copy(alpha = 0.72f),
                                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.28f)),
                                        modifier = Modifier.align(Alignment.TopStart).padding(10.dp)
                                    ) {
                                        Text(
                                            "صورة مظلمة من الكاميرا",
                                            color = Color(0xFFFDE68A),
                                            fontSize = 10.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                        )
                                    }
                                }
                            } else if (bmpLoadDone) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.padding(16.dp)
                                ) {
                                    Icon(AppIcons.Image, contentDescription = null, tint = Color(0xFFFCA5A5), modifier = Modifier.size(30.dp))
                                    Text(
                                        "الصورة غير متوفرة — ربما تم حذفها من التسجيلات",
                                        color = Color(0xFFFCA5A5),
                                        fontSize = 12.sp,
                                        textAlign = TextAlign.Center
                                    )
                                    Button(
                                        onClick = { mediaRetryTick++ },
                                        colors = ButtonDefaults.buttonColors(containerColor = p.accentEmerald, contentColor = Color.White),
                                        shape = RoundedCornerShape(999.dp),
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                                    ) {
                                        Icon(AppIcons.Refresh, contentDescription = null, modifier = Modifier.size(14.dp))
                                        Spacer(Modifier.width(5.dp))
                                        Text("إعادة المحاولة", fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                            } else {
                                SkeletonBox(
                                    modifier = Modifier.fillMaxSize(),
                                    shape = RoundedCornerShape(14.dp),
                                    darkStage = true
                                )
                            }
                        }
                    }

                    // Interactive Gesture Overlay: 2-Finger Pinch-to-Zoom (1x-5x) + 1-Finger Pan + Double-Tap Zoom (2.6x)
                    // Reads refs.stageSize/contentAspect directly (zero Snapshot state -> zero Frame-1 recompositions!)
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(req.url) {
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
                                                val (newScale, cx, cy) = MediaZoomMath.computePinchZoom(
                                                    oldScale = zoomAnim.value,
                                                    zoomChange = zoomChange,
                                                    panX = panXAnim.value,
                                                    panY = panYAnim.value,
                                                    panChangeX = panChange.x,
                                                    panChangeY = panChange.y,
                                                    centroidX = centroid.x,
                                                    centroidY = centroid.y,
                                                    boxW = refs.stageSize.width.toFloat(),
                                                    boxH = refs.stageSize.height.toFloat(),
                                                    contentAspect = refs.contentAspect
                                                )
                                                scope.launch {
                                                    zoomAnim.snapTo(newScale)
                                                    panXAnim.snapTo(cx)
                                                    panYAnim.snapTo(cy)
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
                                                val (cx, cy) = MediaZoomMath.clampPan(
                                                    px = panXAnim.value + panChange.x,
                                                    py = panYAnim.value + panChange.y,
                                                    scale = zoomAnim.value,
                                                    boxW = refs.stageSize.width.toFloat(),
                                                    boxH = refs.stageSize.height.toFloat(),
                                                    contentAspect = refs.contentAspect
                                                )
                                                scope.launch {
                                                    panXAnim.snapTo(cx)
                                                    panYAnim.snapTo(cy)
                                                }
                                                event.changes.forEach { it.consume() }
                                            }
                                        }
                                    } while (event.changes.any { it.pressed })
                                }
                            }
                            .pointerInput(req.url) {
                                detectTapGestures(
                                    onTap = {
                                        if (req.kind == "video") {
                                            toggleNativeVideoPlay()
                                        }
                                    },
                                    onDoubleTap = { tapOffset ->
                                        val (targetScale, cx, cy) = MediaZoomMath.computeDoubleTapZoom(
                                            oldScale = zoomAnim.value,
                                            tapX = tapOffset.x,
                                            tapY = tapOffset.y,
                                            boxW = refs.stageSize.width.toFloat(),
                                            boxH = refs.stageSize.height.toFloat(),
                                            contentAspect = refs.contentAspect
                                        )
                                        scope.launch {
                                            val spec = AppMotion.defaultSpatial<Float>(latestMotionScheme)
                                            launch { zoomAnim.animateTo(targetScale, spec) }
                                            launch { panXAnim.animateTo(cx, spec) }
                                            launch { panYAnim.animateTo(cy, spec) }
                                        }
                                    }
                                )
                            }
                    )

                    // Isolated Zoom Level Pill + Hint (ZERO root dialog recomposition during 60/120fps pinch/zoom!)
                    MediaPreviewZoomOverlay(
                        zoomAnim = zoomAnim,
                        onReset = { resetPreviewZoom(animate = true) }
                    )
                }

                // Isolated Native Video Playback Controls Strip (7fps ticks NEVER recompose TextureView or Dialog!)
                if (req.kind == "video") {
                    if (!vidReady && !vidError) {
                        VideoControlsBarSkeleton(darkStage = expandedFullscreen)
                    } else {
                        MediaPreviewVideoControlsBar(
                            mediaPlayerProvider = { refs.mediaPlayer },
                            vidReady = vidReady,
                            vidPlaying = vidPlaying,
                            vidMuted = vidMuted,
                            vidDurationSec = vidDurationSec,
                            expandedFullscreen = expandedFullscreen,
                            onPlayingSynced = { vidPlaying = it },
                            onTogglePlay = { toggleNativeVideoPlay() },
                            onSeek = { seekNativeVideo(it) },
                            onToggleMute = { toggleNativeVideoMute() }
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            if (savingGallery) return@Button
                            savingGallery = true
                            scope.launch {
                                try {
                                    val (_, msg) = DoorRepository.exportMediaToGallery(ctx, cfg, req.url, req.kind == "video")
                                    onToast(msg)
                                } finally {
                                    savingGallery = false
                                }
                            }
                        },
                        enabled = !savingGallery,
                        colors = ButtonDefaults.buttonColors(containerColor = p.activePill, contentColor = p.activePillText),
                        shape = RoundedCornerShape(11.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(40.dp)
                            .rtlButtonShimmer(busy = savingGallery, shape = RoundedCornerShape(11.dp))
                    ) {
                        Icon(AppIcons.Save, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (savingGallery) "جاري الحفظ..." else "حفظ بالمعرض", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    }
                    if (canDeleteMedia) {
                        OutlinedButton(
                            onClick = { showRenameDialog = true },
                            shape = RoundedCornerShape(11.dp),
                            border = BorderStroke(1.dp, p.borderStrong),
                            contentPadding = PaddingValues(horizontal = 10.dp),
                            modifier = Modifier.height(40.dp)
                        ) {
                            Icon(AppIcons.Edit, contentDescription = "إعادة تسمية", tint = if (expandedFullscreen) Color.White else p.textMain, modifier = Modifier.size(16.dp))
                        }
                        OutlinedButton(
                            onClick = {
                                if (sharingBusy) return@OutlinedButton
                                sharingBusy = true
                                scope.launch {
                                    try {
                                        val fname = req.url.substringAfterLast('/')
                                        val folder = if (req.kind == "video") "recordings" else "snapshots"
                                        val item = RecordingItem(fname, folder, req.kind, req.url, 0L, "", 0L)
                                        val uris = DoorRepository.prepareShareUris(ctx, cfg, listOf(item))
                                        if (!launchMediaShareSheet(ctx, uris, req.kind == "video", req.kind != "video")) {
                                            onToast("تعذر تجهيز الملف للمشاركة")
                                        }
                                    } finally {
                                        sharingBusy = false
                                    }
                                }
                            },
                            enabled = !sharingBusy,
                            shape = RoundedCornerShape(11.dp),
                            border = BorderStroke(1.dp, p.borderStrong),
                            contentPadding = PaddingValues(horizontal = 10.dp),
                            modifier = Modifier
                                .height(40.dp)
                                .rtlButtonShimmer(busy = sharingBusy, shape = RoundedCornerShape(11.dp))
                        ) {
                            Icon(AppIcons.Share, contentDescription = "مشاركة", tint = if (expandedFullscreen) Color.White else p.textMain, modifier = Modifier.size(16.dp))
                        }
                        OutlinedButton(
                            onClick = { confirmDeleteDialog = true },
                            shape = RoundedCornerShape(11.dp),
                            border = BorderStroke(1.dp, p.dangerRed.copy(alpha = 0.5f)),
                            contentPadding = PaddingValues(horizontal = 10.dp),
                            modifier = Modifier.height(40.dp)
                        ) {
                            Icon(AppIcons.Trash, contentDescription = "حذف", tint = p.dangerRed, modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }
        }
        }
    }

    if (showRenameDialog) {
        var renamingNow by remember { mutableStateOf(false) }
        SmartActionDialog(
            title = "إعادة تسمية اللقطة",
            icon = AppIcons.Edit,
            iconTint = p.accentBlue,
            confirmBusy = renamingNow,
            onDismiss = { if (!renamingNow) showRenameDialog = false },
            confirmLabel = if (renamingNow) "جاري الحفظ..." else "حفظ الاسم",
            onConfirm = {
                if (renamingNow) return@SmartActionDialog
                renamingNow = true
                val draftNow = renameDraft
                scope.launch {
                    try {
                        val (ok, msg) = DoorRepository.renameMedia(ctx, req.url, draftNow)
                        onToast(msg)
                        if (ok) {
                            val clean = RecordingsEngine.sanitizeCustomTitle(draftNow)
                            val suffix = displayTitle.substringAfter(" — ", "")
                            val baseTitle = clean.ifBlank {
                                RecordingsEngine.defaultArabicLabel(req.url.substringAfterLast('/'), req.kind)
                            }
                            displayTitle = if (suffix.isNotEmpty()) "$baseTitle — $suffix" else baseTitle
                            onRenamed()
                        }
                        showRenameDialog = false
                    } finally {
                        renamingNow = false
                    }
                }
            }
        ) {
            OutlinedTextField(
                value = renameDraft,
                onValueChange = { if (it.length <= 80) renameDraft = it },
                label = { Text("الاسم الجديد") },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                text = "${renameDraft.length}/80 • اتركه فارغاً لاستعادة الاسم الافتراضي",
                fontSize = 11.sp,
                color = p.textMuted
            )
        }
    }

    if (confirmDeleteDialog) {
        var deletingMediaNow by remember { mutableStateOf(false) }
        SmartActionDialog(
            title = "تأكيد الحذف",
            icon = AppIcons.ShieldAlert,
            isDanger = true,
            confirmBusy = deletingMediaNow,
            bodyText = "هل أنت متأكد من حذف هذا الملف نهائياً؟",
            onDismiss = { if (!deletingMediaNow) confirmDeleteDialog = false },
            confirmLabel = if (deletingMediaNow) "جاري الحذف..." else "حذف",
            onConfirm = {
                if (deletingMediaNow) return@SmartActionDialog
                deletingMediaNow = true
                scope.launch {
                    try {
                        val ok = DoorRepository.deleteMedia(ctx, cfg, req.url)
                        if (ok) {
                            confirmDeleteDialog = false
                            onToast("تم حذف الملف بنجاح")
                            onDeleted()
                            onDismiss()
                        } else {
                            confirmDeleteDialog = false
                            onToast("تعذر حذف الملف")
                        }
                    } finally {
                        deletingMediaNow = false
                    }
                }
            }
        )
    }
}

// ==================== SHARED BOTTOM FLOATING MULTI-SELECT BAR ====================
@Composable
private fun FloatingSelectionDock(
    visible: Boolean,
    selectedCount: Int,
    totalCount: Int,
    allSelected: Boolean,
    bottomClearance: Dp,
    onToggleSelectAll: () -> Unit,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit
) {
    val p = LocalAppPalette.current
    AnimatedVisibility(
        visible = visible,
        enter = AppMotion.bottomSheetEnter(extraTravelPx = 32),
        exit = AppMotion.bottomSheetExit(extraTravelPx = 32),
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, bottom = bottomClearance)
    ) {
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = p.surface,
            border = BorderStroke(1.2.dp, p.accentEmerald.copy(alpha = 0.65f)),
            shadowElevation = if (p.isDark) 4.dp else 10.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Surface(
                            onClick = onExit,
                            shape = CircleShape,
                            color = p.surface2,
                            border = BorderStroke(1.dp, p.border),
                            modifier = Modifier.size(30.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(AppIcons.Close, contentDescription = "إلغاء التحديد", tint = p.textMain, modifier = Modifier.size(15.dp))
                            }
                        }
                        Text(
                            text = "المحدد: $selectedCount من $totalCount",
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.5.sp,
                            color = p.textMain
                        )
                    }
                    Surface(
                        onClick = onToggleSelectAll,
                        shape = RoundedCornerShape(999.dp),
                        color = if (allSelected) p.activePill else p.surface2,
                        border = BorderStroke(1.dp, if (allSelected) Color.Transparent else p.border)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                AppIcons.CheckSquare,
                                contentDescription = null,
                                tint = if (allSelected) p.activePillText else p.textMain,
                                modifier = Modifier.size(13.dp)
                            )
                            Text(
                                text = if (allSelected) "إلغاء الكل" else "تحديد الكل",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (allSelected) p.activePillText else p.textMain
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    content = actions
                )
            }
        }
    }
}

// ==================== SHARED COMPACT SEARCH, TOOLS & EXPANDABLE CONCENTRIC FILTER TRAY ====================
private val EVENTS_SORT_OPTIONS: List<Pair<EventsSort, String>> = EventsSort.entries.map { it to it.label }
private val RECORDINGS_SORT_OPTIONS: List<Pair<RecordingsSort, String>> = RecordingsSort.entries.map { it to it.label }

@Composable
private fun LibraryCompactToolbar(
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String,
    filtersExpandedProvider: () -> Boolean,
    advancedFilterCount: Int,
    onToggleFilters: () -> Unit,
    calendarActive: Boolean,
    calendarBadge: String,
    onOpenCalendar: () -> Unit,
    showSelectionToggle: Boolean,
    selectionMode: Boolean,
    onToggleSelection: () -> Unit
) {
    val p = LocalAppPalette.current
    val focusManager = LocalFocusManager.current
    var searchFocused by remember { mutableStateOf(false) }
    val searchBorderColor by animateColorAsState(
        targetValue = if (searchFocused || query.isNotBlank()) p.accentEmerald else p.border,
        animationSpec = AppMotion.fastEffects(),
        label = "searchBorderColor"
    )
    val calendarBgColor by animateColorAsState(
        targetValue = if (calendarActive) p.accentEmerald else p.surface,
        animationSpec = AppMotion.fastEffects(),
        label = "calendarBtnBg"
    )
    val selectBgColor by animateColorAsState(
        targetValue = if (selectionMode) p.accentEmerald else p.surface,
        animationSpec = AppMotion.fastEffects(),
        label = "selectBtnBg"
    )

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // 1) Full-surface 48.dp BasicTextField with decorationBox (entire 48dp box focuses keyboard + IME Search action!)
        BasicTextField(
            value = query,
            onValueChange = onQueryChange,
            singleLine = true,
            textStyle = LocalTextStyle.current.copy(
                fontSize = 12.5.sp,
                color = p.textMain
            ),
            cursorBrush = SolidColor(p.accentEmerald),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
            modifier = Modifier
                .weight(1f)
                .height(48.dp)
                .onFocusChanged { searchFocused = it.isFocused }
                .semantics { contentDescription = placeholder },
            decorationBox = { innerTextField ->
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = p.surface,
                    border = BorderStroke(if (searchFocused) 1.25.dp else 1.dp, searchBorderColor),
                    modifier = Modifier.fillMaxSize()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = AppIcons.Search,
                            contentDescription = null,
                            tint = if (searchFocused) p.accentEmerald else p.textMuted,
                            modifier = Modifier.size(16.dp)
                        )
                        Box(
                            modifier = Modifier.weight(1f),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            if (query.isEmpty()) {
                                Text(
                                    text = placeholder,
                                    fontSize = 12.sp,
                                    color = p.textSubtle,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            innerTextField()
                        }
                        if (query.isNotEmpty()) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .clickable(role = Role.Button, onClick = { onQueryChange("") }),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = AppIcons.Close,
                                    contentDescription = "مسح البحث",
                                    tint = p.textMuted,
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        }
                    }
                }
            }
        )

        // 2) Advanced Filters & Sort button (isolated in DialogOverlayScope so tapping NEVER recomposes toolbar/page!)
        DialogOverlayScope {
            val filterActive = filtersExpandedProvider() || advancedFilterCount > 0
            val filterBgColor by animateColorAsState(
                targetValue = if (filterActive) p.accentEmerald.copy(alpha = if (p.isDark) 0.20f else 0.13f) else p.surface,
                animationSpec = AppMotion.fastEffects(),
                label = "filterBtnBg"
            )
            val filterBorderColor by animateColorAsState(
                targetValue = if (filterActive) p.accentEmerald.copy(alpha = 0.65f) else p.border,
                animationSpec = AppMotion.fastEffects(),
                label = "filterBtnBorder"
            )
            val filterDesc = if (advancedFilterCount > 0) {
                "الفلاتر المتقدمة والترتيب ($advancedFilterCount نشط)"
            } else {
                "الفلاتر المتقدمة والترتيب"
            }
            Box(modifier = Modifier.size(48.dp)) {
                Surface(
                    onClick = onToggleFilters,
                    shape = RoundedCornerShape(14.dp),
                    color = filterBgColor,
                    border = BorderStroke(1.dp, filterBorderColor),
                    modifier = Modifier
                        .fillMaxSize()
                        .semantics { contentDescription = filterDesc }
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = AppIcons.Sliders,
                            contentDescription = null,
                            tint = if (filterActive) p.accentEmerald else p.textMain,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
                if (advancedFilterCount > 0) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .offset(x = 3.dp, y = (-3).dp)
                            .size(18.dp)
                            .clip(CircleShape)
                            .background(p.accentEmerald)
                            .border(1.5.dp, p.bg, CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "$advancedFilterCount",
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color.White,
                            maxLines = 1
                        )
                    }
                }
            }
        }

        // 3) Compact Calendar button (48x48 touch target + active indicator dot when a specific day is picked)
        val calDesc = if (calendarActive) "التقويم: $calendarBadge" else "التقويم"
        Box(modifier = Modifier.size(48.dp)) {
            Surface(
                onClick = onOpenCalendar,
                shape = RoundedCornerShape(14.dp),
                color = calendarBgColor,
                border = BorderStroke(1.dp, if (calendarActive) Color.Transparent else p.border),
                modifier = Modifier
                    .fillMaxSize()
                    .semantics { contentDescription = calDesc }
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = AppIcons.Calendar,
                        contentDescription = null,
                        tint = if (calendarActive) Color.White else p.textMain,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            if (calendarActive) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .offset(x = 2.dp, y = (-2).dp)
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(p.warnAmber)
                        .border(1.5.dp, p.bg, CircleShape)
                )
            }
        }

        // 4) Unified Multi-Select Toggle inside the same compact row (eliminates duplicate page header action!)
        if (showSelectionToggle) {
            Surface(
                onClick = onToggleSelection,
                shape = RoundedCornerShape(14.dp),
                color = selectBgColor,
                border = BorderStroke(1.dp, if (selectionMode) Color.Transparent else p.border),
                modifier = Modifier.height(48.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = if (selectionMode) AppIcons.Check else AppIcons.CheckSquare,
                        contentDescription = null,
                        tint = if (selectionMode) Color.White else p.textMain,
                        modifier = Modifier.size(15.dp)
                    )
                    Text(
                        text = if (selectionMode) "إنهاء" else "تحديد",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (selectionMode) Color.White else p.textMain,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun LibraryActiveSecondaryChip(
    chip: ActiveSecondaryFilterChip,
    onDismiss: () -> Unit
) {
    val p = LocalAppPalette.current
    val accent = when (chip.kind) {
        SecondaryFilterKind.TIME_OF_DAY -> p.accentBlue
        SecondaryFilterKind.FLAT_LIST -> p.textMain
        else -> p.accentEmerald
    }
    Surface(
        onClick = onDismiss,
        shape = RoundedCornerShape(999.dp),
        color = accent.copy(alpha = if (p.isDark) 0.18f else 0.12f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.45f)),
        modifier = Modifier.heightIn(min = 32.dp)
    ) {
        Row(
            modifier = Modifier.padding(start = 9.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = chip.label,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.Bold,
                color = accent,
                maxLines = 1
            )
            Icon(
                imageVector = AppIcons.Close,
                contentDescription = "إزالة فلتر ${chip.label}",
                tint = accent,
                modifier = Modifier.size(12.dp)
            )
        }
    }
}

@Composable
private fun <S> LibraryAdvancedFilterTray(
    expandedProvider: () -> Boolean,
    sortOptions: List<Pair<S, String>>,
    selectedSort: S,
    onSelectSort: (S) -> Unit,
    dateRange: DateRangeFilter,
    onSelectDateRange: (DateRangeFilter) -> Unit,
    timeOfDay: TimeOfDayFilter,
    onSelectTimeOfDay: (TimeOfDayFilter) -> Unit,
    groupByDay: Boolean,
    onToggleGroupByDay: (Boolean) -> Unit,
    hasAnyActiveFilter: Boolean,
    onResetAll: () -> Unit,
    onDismiss: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val p = LocalAppPalette.current
    val motionScheme = MaterialTheme.motionScheme
    val expanded = expandedProvider()
    // Overlay tap-to-dismiss scrim + GPU-only slide/fade tray -> ZERO feed LazyList/LazyGrid height re-measures!
    AnimatedVisibility(
        visible = expanded,
        enter = fadeIn(animationSpec = AppMotion.fastEffects(motionScheme)),
        exit = fadeOut(animationSpec = AppMotion.fastEffects(motionScheme)),
        modifier = modifier.fillMaxSize()
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = if (p.isDark) 0.34f else 0.16f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss
                )
        )
    }
    AnimatedVisibility(
        visible = expanded,
        enter = slideInVertically(animationSpec = AppMotion.defaultSpatial(motionScheme)) { -it / 3 } +
            fadeIn(animationSpec = AppMotion.fastEffects(motionScheme)),
        exit = slideOutVertically(animationSpec = AppMotion.fastSpatial(motionScheme)) { -it / 3 } +
            fadeOut(animationSpec = AppMotion.fastEffects(motionScheme)),
        modifier = modifier.fillMaxWidth()
    ) {
        // Concentric 20/8/12 overlay card (outer 20.dp, inset 8.dp, inner controls 12.dp; 0.dp shadow avoids RenderThread stall)
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = p.surface,
            border = BorderStroke(1.dp, p.borderStrong),
            shadowElevation = 0.dp,
            modifier = Modifier
                .fillMaxWidth()
                .pointerInput(Unit) {
                    // Absorb blank-space taps inside tray without adding a clickable TalkBack node or interfering with scroll
                    detectTapGestures { }
                }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Row 1: Sort options
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "الترتيب",
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = p.textMuted,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        sortOptions.forEach { (opt, lbl) ->
                            val selected = selectedSort == opt
                            Surface(
                                onClick = { onSelectSort(opt) },
                                shape = RoundedCornerShape(12.dp),
                                color = if (selected) p.activePill else p.surface2,
                                border = BorderStroke(1.dp, if (selected) Color.Transparent else p.border),
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 38.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 6.dp, vertical = 7.dp)) {
                                    Text(
                                        text = lbl,
                                        fontSize = 11.5.sp,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                        color = if (selected) p.activePillText else p.textMain,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }

                // Row 2: Date Range
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "الفترة الزمنية",
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = p.textMuted,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf(
                            DateRangeFilter.ALL to "الكل",
                            DateRangeFilter.TODAY to "اليوم",
                            DateRangeFilter.YESTERDAY to "أمس",
                            DateRangeFilter.LAST_7_DAYS to "آخر 7 أيام"
                        ).forEach { (range, lbl) ->
                            val selected = dateRange == range
                            Surface(
                                onClick = { onSelectDateRange(range) },
                                shape = RoundedCornerShape(12.dp),
                                color = if (selected) p.accentEmerald.copy(alpha = if (p.isDark) 0.22f else 0.14f) else p.surface2,
                                border = BorderStroke(1.dp, if (selected) p.accentEmerald.copy(alpha = 0.65f) else p.border),
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 38.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 4.dp, vertical = 7.dp)) {
                                    Text(
                                        text = lbl,
                                        fontSize = 11.sp,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                        color = if (selected) p.accentEmerald else p.textMain,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }

                // Row 3: Time of Day & Day Grouping Display Mode
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "الوقت وطريقة العرض",
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = p.textMuted,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        listOf(
                            Triple(TimeOfDayFilter.ALL, "الكل", AppIcons.Clock),
                            Triple(TimeOfDayFilter.DAY, "نهاراً", AppIcons.Sun),
                            Triple(TimeOfDayFilter.NIGHT, "ليلاً", AppIcons.Moon)
                        ).forEach { (tod, lbl, ic) ->
                            val selected = timeOfDay == tod
                            Surface(
                                onClick = { onSelectTimeOfDay(tod) },
                                shape = RoundedCornerShape(12.dp),
                                color = if (selected) p.accentBlue.copy(alpha = if (p.isDark) 0.22f else 0.14f) else p.surface2,
                                border = BorderStroke(1.dp, if (selected) p.accentBlue.copy(alpha = 0.6f) else p.border),
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 38.dp)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally)
                                ) {
                                    Icon(
                                        imageVector = ic,
                                        contentDescription = null,
                                        tint = if (selected) p.accentBlue else p.textMuted,
                                        modifier = Modifier.size(13.dp)
                                    )
                                    Text(
                                        text = lbl,
                                        fontSize = 11.sp,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                        color = if (selected) p.accentBlue else p.textMain,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }

                        Surface(
                            onClick = { onToggleGroupByDay(!groupByDay) },
                            shape = RoundedCornerShape(12.dp),
                            color = if (groupByDay) p.surface2 else p.accentEmerald.copy(alpha = if (p.isDark) 0.18f else 0.12f),
                            border = BorderStroke(1.dp, if (groupByDay) p.borderStrong else p.accentEmerald.copy(alpha = 0.55f)),
                            modifier = Modifier
                                .weight(1.25f)
                                .heightIn(min = 38.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 6.dp, vertical = 7.dp)) {
                                Text(
                                    text = if (groupByDay) "بالأيام" else "قائمة متصلة",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (groupByDay) p.textMain else p.accentEmerald,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }

                // Optional Reset All Filters Button (only when any filter/sort/grouping is non-default)
                if (hasAnyActiveFilter) {
                    Surface(
                        onClick = onResetAll,
                        shape = RoundedCornerShape(12.dp),
                        color = p.dangerRed.copy(alpha = if (p.isDark) 0.16f else 0.09f),
                        border = BorderStroke(1.dp, p.dangerRed.copy(alpha = 0.38f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 38.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)
                        ) {
                            Icon(
                                imageVector = AppIcons.RotateCcw,
                                contentDescription = null,
                                tint = p.dangerRed,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = "إعادة ضبط الفلاتر",
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = p.dangerRed
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EventsCompactTodaySummaryStrip(
    todaySus: Int,
    todayUnk: Int,
    todayKnw: Int,
    todayDoor: Int,
    todayMissed: Int = 0,
    categoryFilter: String,
    dateRange: DateRangeFilter,
    onToggleMetric: (String) -> Unit
) {
    val p = LocalAppPalette.current
    val missedAccent = if (p.isDark) Color(0xFFFB7185) else Color(0xFFE11D48)
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = p.surface,
        border = BorderStroke(1.dp, p.border),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 5.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val metrics = listOf(
                    Triple("suspicious", "مشبوه اليوم", todaySus to p.dangerRed),
                    Triple("face_unknown", "مجهول اليوم", todayUnk to p.warnAmber),
                    Triple("face_known", "معروف اليوم", todayKnw to p.accentEmerald),
                    Triple("door", "الباب اليوم", todayDoor to p.accentBlue)
                )
                metrics.forEach { (catKey, label, countAndColor) ->
                    val (cnt, accent) = countAndColor
                    val isSelectedToday = dateRange == DateRangeFilter.TODAY && categoryFilter == catKey
                    val tint = if (cnt > 0 || isSelectedToday) accent else p.textMuted
                    Surface(
                        onClick = { onToggleMetric(catKey) },
                        shape = RoundedCornerShape(10.dp),
                        color = if (isSelectedToday) accent.copy(alpha = 0.14f) else p.surface2,
                        border = BorderStroke(1.dp, if (isSelectedToday) accent.copy(alpha = 0.45f) else Color.Transparent),
                        modifier = Modifier.weight(1f)
                    ) {
                        Column(
                            modifier = Modifier.padding(vertical = 4.dp, horizontal = 3.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                text = "$cnt",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = tint,
                                maxLines = 1
                            )
                            Text(
                                text = label,
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (isSelectedToday) tint else p.textMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
            if (todayMissed > 0) {
                val isMissedToday = dateRange == DateRangeFilter.TODAY && categoryFilter == "missed"
                Surface(
                    onClick = { onToggleMetric("missed") },
                    shape = RoundedCornerShape(10.dp),
                    color = if (isMissedToday) missedAccent.copy(alpha = 0.16f) else missedAccent.copy(alpha = if (p.isDark) 0.10f else 0.07f),
                    border = BorderStroke(1.dp, missedAccent.copy(alpha = if (isMissedToday) 0.55f else 0.28f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp)
                    ) {
                        Icon(
                            imageVector = AppIcons.PhoneMissed,
                            contentDescription = null,
                            tint = missedAccent,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = if (todayMissed == 1) "رنة جرس فائتة اليوم" else "$todayMissed رنات جرس فائتة اليوم",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = missedAccent,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = if (isMissedToday) "عرض الكل" else "عرض",
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = missedAccent,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}

// ==================== PAGE 2: PROFESSIONAL EVENTS LOG ====================
private data class EventsViewSnapshot(
    val ready: Boolean = false,
    val isFiltering: Boolean = false,
    val lastFilterKey: String = "",
    val filteredEvents: List<DoorEventItem> = emptyList(),
    val pageWindow: EventsPageWindow = EventsPageWindow(emptyList(), 0, 0, 0, false),
    val timelineEntries: List<EventTimelineEntry> = emptyList(),
    val dayItemIds: Map<String, List<String>> = emptyMap()
)

private val TABULAR_NUM_STYLE = TextStyle(fontFeatureSettings = "tnum")

private data class EventsSummarySnapshot(
    val dayCounts: Map<String, Int> = emptyMap(),
    val todaySus: Int = 0,
    val todayUnk: Int = 0,
    val todayKnw: Int = 0,
    val todayDoor: Int = 0,
    val todayMissed: Int = 0,
    val missedRingCount: Int = 0,
    val suspiciousCount: Int = 0,
    val unknownFaceCount: Int = 0,
    val knownFaceCount: Int = 0,
    val doorCount: Int = 0,
    val mediaCount: Int = 0
)

/**
 * Lightweight RAM cache holding the latest computed Events/Recordings view snapshots so returning to
 * a disposed HorizontalPager tab renders real items on Frame 0 (0ms skeleton flash, 0 dual-tree crossfade!).
 */
private object TabViewSnapshotCache {
    @Volatile var eventsSig: Long = 0L
    @Volatile var eventsFilterKey: String = ""
    @Volatile var eventsView: EventsViewSnapshot? = null
    @Volatile var eventsSummarySig: Long = 0L
    @Volatile var eventsSummaryDay: String = ""
    @Volatile var eventsSummary: EventsSummarySnapshot? = null

    @Volatile var recSig: Long = 0L
    @Volatile var recFilterKey: String = ""
    @Volatile var recView: RecordingsViewSnapshot? = null
    @Volatile var recDayCountsSig: Long = 0L
    @Volatile var recDayCounts: Map<String, Int>? = null

    fun eventsSignature(list: List<DoorEventItem>): Long {
        var h = 1125899906842597L xor (LocalMediaStore.dataVersion.get() * 1099511628211L) xor (list.size.toLong() shl 32)
        for (i in list.indices) {
            val ev = list[i]
            h = h * 31L + ev.id.hashCode()
            h = h * 31L + ev.kind.hashCode()
            h = h * 31L + ev.severity.hashCode()
            h = h * 31L + ev.title.hashCode()
            h = h * 31L + ev.details.hashCode()
            h = h * 31L + (ev.personName?.hashCode() ?: 0)
            h = h * 31L + (ev.personRole?.hashCode() ?: 0)
            h = h * 31L + (ev.faceId?.hashCode() ?: 0)
            h = h * 31L + ev.timestamp.hashCode()
            h = h * 31L + (ev.snapshotUrl?.hashCode() ?: 0)
            h = h * 31L + (ev.videoUrl?.hashCode() ?: 0)
            h = h * 31L + (ev.suggestionId?.hashCode() ?: 0)
        }
        return h
    }

    fun recSignature(list: List<RecordingItem>): Long {
        var h = -3750763034362895579L xor (LocalMediaStore.dataVersion.get() * 1099511628211L) xor (list.size.toLong() shl 32)
        for (i in list.indices) {
            val r = list[i]
            h = h * 31L + r.url.hashCode()
            h = h * 31L + r.kind.hashCode()
            h = h * 31L + (r.customTitle?.hashCode() ?: 0)
            h = h * 31L + (r.personName?.hashCode() ?: 0)
            h = h * 31L + (r.personRole?.hashCode() ?: 0)
            h = h * 31L + (r.faceId?.hashCode() ?: 0)
            h = h * 31L + r.modifiedUnix
            h = h * 31L + r.sizeBytes
        }
        return h
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun EventsPage(
    cfg: ServerConfig,
    events: List<DoorEventItem>,
    faces: List<FaceItem> = emptyList(),
    nowEpochSec: Long = System.currentTimeMillis() / 1000L,
    topPad: Dp,
    bottomPad: Dp,
    dockPromptClearance: Dp = 88.dp,
    navOnTop: Boolean = false,
    loadingState: AppLoadingState = AppLoadingState(true, true, true, false),
    requestedCategoryFilter: String? = null,
    onConsumeRequestedCategoryFilter: () -> Unit = {},
    onRefresh: () -> Unit,
    onPreview: (MediaPreviewRequest) -> Unit,
    onOpenPersonProfile: (String) -> Unit = {},
    onToast: (String) -> Unit
) {
    val p = LocalAppPalette.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    var categoryFilter by remember { mutableStateOf("all") }
    var dateRange by remember { mutableStateOf(DateRangeFilter.ALL) }
    var selectedDayKey by remember { mutableStateOf<String?>(null) }
    var timeOfDay by remember { mutableStateOf(TimeOfDayFilter.ALL) }
    var sortMode by remember { mutableStateOf(EventsSort.NEWEST) }
    var groupByDay by remember { mutableStateOf(true) }
    var searchQuery by remember { mutableStateOf("") }

    LaunchedEffect(requestedCategoryFilter) {
        val req = requestedCategoryFilter?.trim().orEmpty()
        if (req.isNotEmpty()) {
            categoryFilter = req
            dateRange = DateRangeFilter.ALL
            selectedDayKey = null
            timeOfDay = TimeOfDayFilter.ALL
            searchQuery = ""
            onConsumeRequestedCategoryFilter()
        }
    }
    val showCalendarDialogState = remember { mutableStateOf(false) }
    val filtersExpandedState = remember { mutableStateOf(false) }

    // True incremental Lazy Loading: loads 12 events at a time and auto-expands with bottom RTL Shimmer!
    var visibleLimit by remember { mutableIntStateOf(EventsEngine.DEFAULT_PAGE_SIZE) }

    // Multi-selection & batch actions state (dialog holders never read .value in EventsPage -> 0 feed recompositions!)
    var selectionMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var busyActionText by remember { mutableStateOf<String?>(null) }
    val pendingDeleteEventsState = remember { mutableStateOf<List<DoorEventItem>>(emptyList()) }
    val promoteUnknownEventState = remember { mutableStateOf<DoorEventItem?>(null) }
    val mergeUnknownEventState = remember { mutableStateOf<DoorEventItem?>(null) }
    val correctPersonEventState = remember { mutableStateOf<DoorEventItem?>(null) }
    var pendingSuggestionsMap by remember { mutableStateOf<Map<String, FaceLearningSuggestion>>(emptyMap()) }
    var busySuggestionId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(events, faces) {
        val list = DoorRepository.getLearningSuggestions(ctx, cfg)
        pendingSuggestionsMap = list.associateBy { it.id }
    }

    // Prune removed event IDs when list refreshes
    LaunchedEffect(events) {
        val valid = events.map { it.id }.toHashSet()
        val pruned = selectedIds.filter { it in valid }.toSet()
        if (pruned.size != selectedIds.size) selectedIds = pruned
    }

    // Reset lazy page window whenever filter/sort/search changes
    LaunchedEffect(categoryFilter, dateRange, selectedDayKey, timeOfDay, searchQuery, sortMode) {
        visibleLimit = EventsEngine.DEFAULT_PAGE_SIZE
    }

    var debouncedQuery by remember { mutableStateOf(searchQuery) }
    LaunchedEffect(searchQuery) {
        if (searchQuery.isBlank()) {
            debouncedQuery = ""
        } else {
            delay(180L)
            debouncedQuery = searchQuery
        }
    }
    val filterTimeKey = remember(nowEpochSec, dateRange) {
        if (dateRange == DateRangeFilter.ALL) 0L else (nowEpochSec / 3600L) * 3600L
    }

    val todayDayKey = remember(nowEpochSec / 3600L) { RecordingsEngine.offsetDayKey(nowEpochSec, 0) }
    val initialEventsSig = remember { TabViewSnapshotCache.eventsSignature(events) }
    var summarySnap by remember {
        val cached = if (TabViewSnapshotCache.eventsSummarySig == initialEventsSig &&
            TabViewSnapshotCache.eventsSummaryDay == todayDayKey
        ) TabViewSnapshotCache.eventsSummary else null
        mutableStateOf(cached ?: EventsSummarySnapshot())
    }
    LaunchedEffect(events, todayDayKey) {
        val sig = TabViewSnapshotCache.eventsSignature(events)
        if (TabViewSnapshotCache.eventsSummarySig == sig &&
            TabViewSnapshotCache.eventsSummaryDay == todayDayKey &&
            TabViewSnapshotCache.eventsSummary != null
        ) {
            summarySnap = TabViewSnapshotCache.eventsSummary!!
            return@LaunchedEffect
        }
        val computedSummary = withContext(Dispatchers.Default) {
            val dCounts = EventsEngine.countByDay(events)
            var tSus = 0; var tUnk = 0; var tKnw = 0; var tDr = 0; var tMis = 0
            var cSus = 0; var cUnk = 0; var cKnw = 0; var cDr = 0; var cMed = 0; var cMis = 0
            for (ev in events) {
                val isSus = EventsEngine.matchesCategory(ev, "suspicious")
                val isUnk = EventsEngine.matchesCategory(ev, "face_unknown")
                val isKnw = EventsEngine.matchesCategory(ev, "face_known")
                val isDr = EventsEngine.matchesCategory(ev, "door")
                val isMis = EventsEngine.isMissedDoorbellEvent(ev)
                if (isSus) cSus++
                if (isUnk) cUnk++
                if (isKnw) cKnw++
                if (isDr) cDr++
                if (isMis) cMis++
                if (EventsEngine.hasMedia(ev)) cMed++
                if (RecordingsEngine.dayKeyFor(0L, ev.timestamp) == todayDayKey) {
                    if (isSus) tSus++
                    if (isUnk) tUnk++
                    if (isKnw) tKnw++
                    if (isDr) tDr++
                    if (isMis) tMis++
                }
            }
            EventsSummarySnapshot(
                dayCounts = dCounts,
                todaySus = tSus,
                todayUnk = tUnk,
                todayKnw = tKnw,
                todayDoor = tDr,
                todayMissed = tMis,
                missedRingCount = cMis,
                suspiciousCount = cSus,
                unknownFaceCount = cUnk,
                knownFaceCount = cKnw,
                doorCount = cDr,
                mediaCount = cMed
            )
        }
        TabViewSnapshotCache.eventsSummarySig = sig
        TabViewSnapshotCache.eventsSummaryDay = todayDayKey
        TabViewSnapshotCache.eventsSummary = computedSummary
        summarySnap = computedSummary
    }
    val dayCounts = summarySnap.dayCounts
    val missedRingCount = summarySnap.missedRingCount
    val suspiciousCount = summarySnap.suspiciousCount
    val unknownFaceCount = summarySnap.unknownFaceCount
    val knownFaceCount = summarySnap.knownFaceCount
    val doorCount = summarySnap.doorCount
    val mediaCount = summarySnap.mediaCount

    // Seed Frame-0 snapshot synchronously when local data is already hydrated (eliminates 50-node skeleton flash on tab re-entry!)
    val initialEventsView = remember {
        val defaultKey = "all|الكل|${DateRangeFilter.ALL}|null|${TimeOfDayFilter.ALL}||${EventsSort.NEWEST}|0"
        val cached = if (TabViewSnapshotCache.eventsSig == initialEventsSig &&
            TabViewSnapshotCache.eventsFilterKey == defaultKey
        ) TabViewSnapshotCache.eventsView else null
        when {
            cached != null -> cached
            loadingState.initialLocalLoaded -> {
                val win = EventsEngine.paginate(events, EventsEngine.DEFAULT_PAGE_SIZE, EventsEngine.DEFAULT_PAGE_SIZE)
                val secs = EventsEngine.groupByDay(win.visibleItems, nowEpochSec)
                val fullCounts = summarySnap.dayCounts.ifEmpty { EventsEngine.countByDay(events) }
                val tl = EventsEngine.buildTimelineEntries(secs.flatMap { it.items }, nowEpochSec, fullCounts)
                val idsByDay = secs.associate { s -> s.dayKey to s.items.map { it.id } }
                EventsViewSnapshot(
                    ready = true,
                    isFiltering = false,
                    lastFilterKey = defaultKey,
                    filteredEvents = events,
                    pageWindow = win,
                    timelineEntries = tl,
                    dayItemIds = idsByDay
                )
            }
            else -> EventsViewSnapshot()
        }
    }

    // 1) Off-thread Filter + Sort ONLY when source/filters change (NEVER re-sorts during infinite scroll!)
    var eventsFilterReady by remember { mutableStateOf(initialEventsView.ready) }
    var eventsIsFiltering by remember { mutableStateOf(false) }
    var eventsLastFilterKey by remember { mutableStateOf(initialEventsView.lastFilterKey) }
    var filteredEvents by remember { mutableStateOf(initialEventsView.filteredEvents) }
    // Category & Role Filter Chips (all off-main-thread!)
    var knownRoleFilter by remember { mutableStateOf("الكل") }
    val eventRoleOptions = remember(events) { FaceRoles.collectEventRoleFilters(events) }
    LaunchedEffect(categoryFilter) {
        if (categoryFilter != "face_known") knownRoleFilter = "الكل"
    }
    LaunchedEffect(events, loadingState.initialLocalLoaded, categoryFilter, knownRoleFilter, dateRange, selectedDayKey, timeOfDay, debouncedQuery, sortMode, filterTimeKey) {
        if (events.isEmpty() && !loadingState.initialLocalLoaded) {
            eventsIsFiltering = false
            return@LaunchedEffect
        }
        val nextKey = "$categoryFilter|$knownRoleFilter|$dateRange|$selectedDayKey|$timeOfDay|$debouncedQuery|$sortMode|$filterTimeKey"
        val curSig = TabViewSnapshotCache.eventsSignature(events)
        if (TabViewSnapshotCache.eventsSig == curSig &&
            TabViewSnapshotCache.eventsFilterKey == nextKey &&
            TabViewSnapshotCache.eventsView != null
        ) {
            filteredEvents = TabViewSnapshotCache.eventsView!!.filteredEvents
            eventsLastFilterKey = nextKey
            eventsIsFiltering = false
            eventsFilterReady = true
            return@LaunchedEffect
        }
        if (eventsFilterReady && eventsLastFilterKey != nextKey && events.size > 24) {
            eventsIsFiltering = true
        }
        try {
            val snapNow = if (filterTimeKey == 0L) nowEpochSec else filterTimeKey
            val filtered = withContext(Dispatchers.Default) {
                val base = EventsEngine.filterAndSort(
                    events, categoryFilter, dateRange, selectedDayKey, timeOfDay, debouncedQuery, sortMode, snapNow
                )
                if (categoryFilter == "face_known" && knownRoleFilter != "الكل") {
                    base.filter { FaceRoles.extractRoleFromKnownEvent(it) == knownRoleFilter }
                } else {
                    base
                }
            }
            filteredEvents = filtered
            eventsLastFilterKey = nextKey
            eventsFilterReady = true
        } finally {
            eventsIsFiltering = false
        }
    }

    // 2) Fast O(k) Off-thread Pagination + Day Grouping slice when visibleLimit or groupByDay changes
    var eventsViewState by remember { mutableStateOf(initialEventsView) }
    LaunchedEffect(events, filteredEvents, visibleLimit, groupByDay, eventsFilterReady, eventsLastFilterKey, todayDayKey, loadingState.initialLocalLoaded) {
        if (!eventsFilterReady) return@LaunchedEffect
        if (events.isEmpty() && !loadingState.initialLocalLoaded) return@LaunchedEffect
        val curSig = TabViewSnapshotCache.eventsSignature(events)
        if (groupByDay && visibleLimit == EventsEngine.DEFAULT_PAGE_SIZE &&
            TabViewSnapshotCache.eventsSig == curSig &&
            TabViewSnapshotCache.eventsFilterKey == eventsLastFilterKey &&
            TabViewSnapshotCache.eventsView != null
        ) {
            eventsViewState = TabViewSnapshotCache.eventsView!!
            return@LaunchedEffect
        }
        val snapNow = if (filterTimeKey == 0L) nowEpochSec else filterTimeKey
        val computed = withContext(Dispatchers.Default) {
            val win = EventsEngine.paginate(filteredEvents, visibleLimit, EventsEngine.DEFAULT_PAGE_SIZE)
            val sections = if (groupByDay) EventsEngine.groupByDay(win.visibleItems, snapNow) else emptyList()
            val timelineSource = if (groupByDay) sections.flatMap { it.items } else win.visibleItems
            val fullCounts = EventsEngine.countByDay(filteredEvents)
            val tl = EventsEngine.buildTimelineEntries(timelineSource, snapNow, fullCounts)
            val idsByDay = if (groupByDay) sections.associate { s -> s.dayKey to s.items.map { it.id } } else emptyMap()
            EventsViewSnapshot(
                ready = true,
                isFiltering = false,
                lastFilterKey = eventsLastFilterKey,
                filteredEvents = filteredEvents,
                pageWindow = win,
                timelineEntries = tl,
                dayItemIds = idsByDay
            )
        }
        if (loadingState.initialLocalLoaded && groupByDay && visibleLimit == EventsEngine.DEFAULT_PAGE_SIZE) {
            TabViewSnapshotCache.eventsSig = curSig
            TabViewSnapshotCache.eventsFilterKey = eventsLastFilterKey
            TabViewSnapshotCache.eventsView = computed
        }
        eventsViewState = computed
    }

    val pageWindow = eventsViewState.pageWindow
    val timelineEntries = eventsViewState.timelineEntries
    val dayItemIds = eventsViewState.dayItemIds

    // Automatic incremental infinite-scroll load-more with bottom RTL Shimmer placeholders (+12 per batch, cancellation-safe!)
    val shouldLoadMoreEvents by remember(pageWindow.hasMore, visibleLimit, eventsViewState.ready) {
        derivedStateOf {
            val totalLoaded = listState.layoutInfo.totalItemsCount
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            eventsViewState.ready && pageWindow.hasMore && totalLoaded > 0 && lastVisible >= totalLoaded - 4
        }
    }
    LaunchedEffect(shouldLoadMoreEvents, visibleLimit, filteredEvents.size) {
        if (!shouldLoadMoreEvents) return@LaunchedEffect
        delay(85L)
        val next = (visibleLimit + EventsEngine.DEFAULT_PAGE_SIZE).coerceAtMost(filteredEvents.size)
        if (next > visibleLimit) visibleLimit = next
    }

    val showJumpTop by remember { derivedStateOf { listState.firstVisibleItemIndex >= 4 } }
    val advancedFilterCount = LibraryFilterPolicy.countEventsAdvancedFilters(
        dateRange = dateRange,
        timeOfDay = timeOfDay,
        sortMode = sortMode,
        groupByDay = groupByDay
    )
    val hasActiveFilters = LibraryFilterPolicy.hasAnyEventsFilter(
        categoryFilter = categoryFilter,
        knownRoleFilter = knownRoleFilter,
        dateRange = dateRange,
        selectedDayKey = selectedDayKey,
        timeOfDay = timeOfDay,
        searchQuery = searchQuery,
        sortMode = sortMode,
        groupByDay = groupByDay
    )
    val activeSecondaryChips = remember(dateRange, selectedDayKey, timeOfDay, sortMode, groupByDay, filterTimeKey) {
        LibraryFilterPolicy.buildEventsActiveSecondaryChips(
            dateRange = dateRange,
            selectedDayKey = selectedDayKey,
            timeOfDay = timeOfDay,
            sortMode = sortMode,
            groupByDay = groupByDay,
            nowEpochSec = if (filterTimeKey == 0L) nowEpochSec else filterTimeKey
        )
    }

    fun resetAllEventsFilters() {
        categoryFilter = "all"
        knownRoleFilter = "الكل"
        dateRange = DateRangeFilter.ALL
        selectedDayKey = null
        timeOfDay = TimeOfDayFilter.ALL
        searchQuery = ""
        sortMode = EventsSort.NEWEST
        groupByDay = true
    }

    val selectedEventsList = remember(events, selectedIds) {
        if (selectedIds.isEmpty()) emptyList()
        else {
            val byId = events.associateBy { it.id }
            selectedIds.mapNotNull { byId[it] }
        }
    }
    val selectedMediaRecordings = remember(selectedEventsList) {
        if (selectedEventsList.isEmpty()) emptyList()
        else selectedEventsList.mapNotNull { ev ->
            val u = EventsEngine.primaryMediaUrl(ev) ?: return@mapNotNull null
            val k = EventsEngine.primaryMediaKind(ev)
            val fname = u.substringBefore('?').substringAfterLast('/')
            val folder = if (k == "video") "recordings" else "snapshots"
            RecordingItem(fname, folder, k, u, 0L, ev.timestamp, 0L, customTitle = ev.title)
        }.distinctBy { it.url }
    }
    val allFilteredSelected = remember(filteredEvents, selectedIds) {
        selectedIds.isNotEmpty() && filteredEvents.isNotEmpty() && filteredEvents.all { it.id in selectedIds }
    }

    val selectionDockBottom = if (navOnTop) 14.dp else dockPromptClearance
    val effectiveListBottomPad = if (selectionMode) (selectionDockBottom + 144.dp).coerceAtLeast(bottomPad) else bottomPad

    fun toggleSelectId(id: String) {
        selectedIds = if (id in selectedIds) selectedIds - id else selectedIds + id
    }

    fun exitSelectionMode() {
        selectionMode = false
        selectedIds = emptySet()
    }

    fun runExportSelectedMedia() {
        val mediaItems = selectedMediaRecordings
        if (mediaItems.isEmpty() || busyActionText != null) return
        busyActionText = "جاري حفظ ${mediaItems.size} في المعرض..."
        scope.launch {
            try {
                if (mediaItems.size == 1) {
                    val item = mediaItems.first()
                    val (_, msg) = DoorRepository.exportMediaToGallery(ctx, cfg, item.url, item.kind == "video")
                    onToast(msg)
                } else {
                    val (okCount, failCount) = DoorRepository.exportMediaBatchToGallery(ctx, cfg, mediaItems)
                    onToast(
                        if (failCount == 0) "تم حفظ $okCount عنصر في المعرض بنجاح"
                        else "تم حفظ $okCount عنصر وتعذر $failCount"
                    )
                }
            } finally {
                busyActionText = null
            }
        }
    }

    fun runShareSelectedMedia() {
        val mediaItems = selectedMediaRecordings
        if (mediaItems.isEmpty() || busyActionText != null) return
        busyActionText = "جاري تجهيز المشاركة..."
        scope.launch {
            try {
                val uris = DoorRepository.prepareShareUris(ctx, cfg, mediaItems)
                val allVids = mediaItems.all { it.kind == "video" }
                val allPhotos = mediaItems.all { it.kind != "video" }
                if (!launchMediaShareSheet(ctx, uris, allVids, allPhotos)) {
                    onToast("تعذر تجهيز الملفات للمشاركة")
                }
            } finally {
                busyActionText = null
            }
        }
    }

    fun openEventPreview(e: DoorEventItem) {
        val u = EventsEngine.primaryMediaUrl(e) ?: return
        val k = EventsEngine.primaryMediaKind(e)
        val ep = TimeFormatters.resolveEpochSec(0L, e.timestamp)
        val full12 = TimeFormatters.format12HourFull(e.timestamp, ep)
        val fb = if (k == "video") e.snapshotUrl?.takeIf { it.isNotBlank() && it != u } else null
        onPreview(MediaPreviewRequest("${e.title} — $full12", u, k, fallbackUrl = fb))
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 14.dp, end = 14.dp, top = (topPad - 2.dp).coerceAtLeast(4.dp)),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val hasPendingTimelineSync = filteredEvents.isNotEmpty() && timelineEntries.isEmpty()
            val showEventsSkeleton = !eventsViewState.ready || eventsIsFiltering || hasPendingTimelineSync || ((!loadingState.initialLocalLoaded || loadingState.isManualRefreshing) && events.isEmpty())

            // Busy progress banner (batch export / share / delete — RTL shimmer sweep, zero spinner)
            if (busyActionText != null) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = p.accentEmerald.copy(alpha = 0.12f),
                    border = BorderStroke(1.dp, p.accentEmerald.copy(alpha = 0.4f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .rtlButtonShimmer(busy = true, shape = RoundedCornerShape(10.dp), highlightAlpha = 0.24f)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(AppIcons.Activity, contentDescription = null, tint = p.accentEmerald, modifier = Modifier.size(14.dp))
                        Text(busyActionText!!, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = p.accentEmerald)
                    }
                }
            }

            // 1) UNIFIED COMPACT SEARCH + ADVANCED FILTERS + CALENDAR + MULTI-SELECT BAR (48.dp single row)
            val calendarActive = dateRange == DateRangeFilter.SPECIFIC_DAY && !selectedDayKey.isNullOrBlank()
            LibraryCompactToolbar(
                query = searchQuery,
                onQueryChange = { searchQuery = it },
                placeholder = "بحث في الأحداث...",
                filtersExpandedProvider = remember { { filtersExpandedState.value } },
                advancedFilterCount = advancedFilterCount,
                onToggleFilters = { filtersExpandedState.value = !filtersExpandedState.value },
                calendarActive = calendarActive,
                calendarBadge = if (calendarActive) RecordingsEngine.formatShortDayBadge(selectedDayKey!!, nowEpochSec) else "التقويم",
                onOpenCalendar = { showCalendarDialogState.value = true },
                showSelectionToggle = filteredEvents.isNotEmpty() || selectionMode,
                selectionMode = selectionMode,
                onToggleSelection = {
                    if (selectionMode) exitSelectionMode() else selectionMode = true
                }
            )

            // 2) SINGLE PRIMARY QUICK FILTER ROW (+ inline dismissible badges surfaced first when active — zero 2nd row!)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Active secondary filter indicators surfaced first so they are immediately visible & 1-tap dismissible!
                activeSecondaryChips.forEach { chip ->
                    LibraryActiveSecondaryChip(
                        chip = chip,
                        onDismiss = {
                            when (chip.kind) {
                                SecondaryFilterKind.SPECIFIC_DAY -> {
                                    selectedDayKey = null
                                    dateRange = DateRangeFilter.ALL
                                }
                                SecondaryFilterKind.DATE_RANGE -> {
                                    dateRange = DateRangeFilter.ALL
                                    selectedDayKey = null
                                }
                                SecondaryFilterKind.TIME_OF_DAY -> timeOfDay = TimeOfDayFilter.ALL
                                SecondaryFilterKind.SORT -> sortMode = EventsSort.NEWEST
                                SecondaryFilterKind.FLAT_LIST -> groupByDay = true
                            }
                        }
                    )
                }

                listOf(
                    Triple("all", "الكل (${events.size})", null),
                    Triple("missed", "فائتة ($missedRingCount)", AppIcons.PhoneMissed),
                    Triple("suspicious", "مشبوه ($suspiciousCount)", AppIcons.ShieldAlert),
                    Triple("face_unknown", "مجهولون ($unknownFaceCount)", AppIcons.FaceScan),
                    Triple("face_known", "معروفون ($knownFaceCount)", AppIcons.Check),
                    Triple("door", "الباب ($doorCount)", AppIcons.LockOpen),
                    Triple("media", "بوسائط ($mediaCount)", AppIcons.Film)
                ).forEach { (key, lbl, ic) ->
                    val active = categoryFilter == key
                    Surface(
                        onClick = { categoryFilter = key },
                        shape = RoundedCornerShape(999.dp),
                        color = if (active) p.activePill else p.surface,
                        border = BorderStroke(1.dp, if (active) Color.Transparent else p.border),
                        modifier = Modifier.heightIn(min = 32.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            if (ic != null) {
                                Icon(
                                    imageVector = ic,
                                    contentDescription = null,
                                    tint = if (active) p.activePillText else when (key) {
                                        "missed" -> if (p.isDark) Color(0xFFFB7185) else Color(0xFFE11D48)
                                        "suspicious" -> p.dangerRed
                                        "face_unknown" -> p.warnAmber
                                        "face_known" -> p.accentBlue
                                        "door" -> p.accentEmerald
                                        else -> p.textMuted
                                    },
                                    modifier = Modifier.size(13.dp)
                                )
                            }
                            Text(
                                text = lbl,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (active) p.activePillText else p.textMuted,
                                maxLines = 1
                            )
                        }
                    }
                }
            }

            if (categoryFilter == "face_known" && eventRoleOptions.size > 1) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    eventRoleOptions.forEach { roleOpt ->
                        val activeRole = knownRoleFilter == roleOpt
                        Surface(
                            onClick = { knownRoleFilter = roleOpt },
                            shape = RoundedCornerShape(999.dp),
                            color = if (activeRole) p.accentBlue else p.surface,
                            border = BorderStroke(1.dp, if (activeRole) Color.Transparent else p.border)
                        ) {
                            Text(
                                text = roleOpt,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (activeRole) Color.White else p.textMuted,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                    }
                }
            }

            // 3+4) FIXED-HEIGHT EVENTS FEED + GPU-OVERLAY CONCENTRIC FILTER TRAY (0 list re-measures on tray open/close!)
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            SkeletonTransition(
                isLoading = showEventsSkeleton,
                modifier = Modifier.fillMaxSize(),
                skeleton = {
                    EventsListSkeleton(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(top = 2.dp, bottom = effectiveListBottomPad)
                    )
                }
            ) {
                val onToggleTodayMetric: (String) -> Unit = { catKey ->
                    val isSelectedToday = dateRange == DateRangeFilter.TODAY && categoryFilter == catKey
                    if (isSelectedToday) {
                        categoryFilter = "all"
                        dateRange = DateRangeFilter.ALL
                    } else {
                        categoryFilter = catKey
                        dateRange = DateRangeFilter.TODAY
                        selectedDayKey = null
                    }
                }
                if (filteredEvents.isEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(top = 2.dp, bottom = effectiveListBottomPad)
                    ) {
                        if (events.isNotEmpty()) {
                            EventsCompactTodaySummaryStrip(
                                todaySus = summarySnap.todaySus,
                                todayUnk = summarySnap.todayUnk,
                                todayKnw = summarySnap.todayKnw,
                                todayDoor = summarySnap.todayDoor,
                                todayMissed = summarySnap.todayMissed,
                                categoryFilter = categoryFilter,
                                dateRange = dateRange,
                                onToggleMetric = onToggleTodayMetric
                            )
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(AppIcons.Bell, contentDescription = null, tint = p.textSubtle, modifier = Modifier.size(34.dp))
                                Text(
                                    text = if (hasActiveFilters) "لا توجد أحداث مطابقة لخيارات البحث أو التصفية" else "لا توجد أحداث مسجلة بعد",
                                    color = p.textMuted,
                                    fontSize = 13.sp,
                                    textAlign = TextAlign.Center
                                )
                                if (hasActiveFilters) {
                                    OutlinedButton(
                                        onClick = ::resetAllEventsFilters,
                                        shape = RoundedCornerShape(999.dp)
                                    ) {
                                        Text("عرض كل الأحداث", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = p.textMain)
                                    }
                                }
                            }
                        }
                    }
                } else {
                    val eventsScrollBusyProvider = remember(listState) { { listState.isScrollInProgress } }
                    CompositionLocalProvider(LocalScrollBusyProvider provides eventsScrollBusyProvider) {
                        LazyColumn(
                            state = listState,
                            contentPadding = PaddingValues(top = 2.dp, bottom = effectiveListBottomPad),
                            verticalArrangement = Arrangement.spacedBy(0.dp),
                            modifier = Modifier.fillMaxSize().imePadding()
                        ) {
                            if (events.isNotEmpty()) {
                                item(key = "ev_today_summary", contentType = "ev_summary_strip") {
                                    Box(modifier = Modifier.padding(bottom = 8.dp)) {
                                        EventsCompactTodaySummaryStrip(
                                            todaySus = summarySnap.todaySus,
                                            todayUnk = summarySnap.todayUnk,
                                            todayKnw = summarySnap.todayKnw,
                                            todayDoor = summarySnap.todayDoor,
                                            todayMissed = summarySnap.todayMissed,
                                            categoryFilter = categoryFilter,
                                            dateRange = dateRange,
                                            onToggleMetric = onToggleTodayMetric
                                        )
                                    }
                                }
                            }
                            timelineEntries.forEachIndexed { idx, entry ->
                                if (entry.showDaySeparatorBefore) {
                                    val idsForDay = dayItemIds[entry.dayKey].orEmpty()
                                    item(
                                        key = "ev_day_${idx}_${entry.dayKey}",
                                        contentType = "ev_day_separator"
                                    ) {
                                        val allInDaySelected = selectionMode &&
                                            groupByDay &&
                                            selectedIds.isNotEmpty() &&
                                            idsForDay.isNotEmpty() &&
                                            idsForDay.all { it in selectedIds }
                                        EventTimelineDaySeparator(
                                            arabicTitle = entry.dayHeaderArabic,
                                            itemCount = entry.dayItemCount,
                                            isFirstSection = entry.isFirstDaySection,
                                            showCountBadge = groupByDay,
                                            showSelectDayAction = selectionMode && groupByDay && idsForDay.isNotEmpty(),
                                            allInDaySelected = allInDaySelected,
                                            onToggleSelectDay = {
                                                val idSet = idsForDay.toSet()
                                                selectedIds = if (allInDaySelected) selectedIds - idSet else selectedIds + idSet
                                            }
                                        )
                                    }
                                }
                                val e = entry.event
                                item(
                                    key = e.id,
                                    contentType = if (EventsEngine.hasMedia(e)) "ev_timeline_media_card" else "ev_timeline_text_card"
                                ) {
                                    val resolvedFace = remember(e.id, e.faceId, e.personName, e.title, faces) {
                                        PersonAnalyticsEngine.resolveFaceForEvent(e, faces)
                                    }
                                    val eventSug = e.suggestionId?.let { pendingSuggestionsMap[it] }
                                    EventTimelineRow(
                                        entry = entry,
                                        cfg = cfg,
                                        matchedFace = resolvedFace,
                                        pendingSuggestion = eventSug,
                                        suggestionBusy = eventSug != null && busySuggestionId == eventSug.id,
                                        nowEpochSec = nowEpochSec,
                                        selectionMode = selectionMode,
                                        selected = e.id in selectedIds,
                                        onTap = {
                                            if (selectionMode) toggleSelectId(e.id)
                                            else if (EventsEngine.hasMedia(e)) openEventPreview(e)
                                        },
                                        onLongPress = {
                                            if (!selectionMode) selectionMode = true
                                            toggleSelectId(e.id)
                                        },
                                        onOpenPersonProfile = resolvedFace?.let { f -> { onOpenPersonProfile(f.id) } },
                                        onApproveSuggestion = eventSug?.let { sug ->
                                            {
                                                if (busySuggestionId == null) {
                                                    busySuggestionId = sug.id
                                                    scope.launch {
                                                        try {
                                                            val (_, msg) = DoorRepository.approveLearningSuggestion(ctx, cfg, sug.id)
                                                            onToast(msg)
                                                            pendingSuggestionsMap = pendingSuggestionsMap - sug.id
                                                            onRefresh()
                                                        } finally {
                                                            busySuggestionId = null
                                                        }
                                                    }
                                                }
                                            }
                                        },
                                        onDismissSuggestion = eventSug?.let { sug ->
                                            {
                                                if (busySuggestionId == null) {
                                                    busySuggestionId = sug.id
                                                    scope.launch {
                                                        try {
                                                            DoorRepository.dismissLearningSuggestion(ctx, cfg, sug.id)
                                                            pendingSuggestionsMap = pendingSuggestionsMap - sug.id
                                                            onRefresh()
                                                        } finally {
                                                            busySuggestionId = null
                                                        }
                                                    }
                                                }
                                            }
                                        },
                                        onPromoteUnknown = if (e.kind == "face_unknown" && !e.snapshotUrl.isNullOrBlank()) {
                                            { promoteUnknownEventState.value = e }
                                        } else null,
                                        onMergeUnknown = if (e.kind == "face_unknown" && !e.snapshotUrl.isNullOrBlank() && faces.isNotEmpty() && DoorRepository.usesDirectCloud(cfg)) {
                                            { mergeUnknownEventState.value = e }
                                        } else null,
                                        onCorrectPerson = if (
                                            DoorRepository.usesDirectCloud(cfg) &&
                                            EventsEngine.hasMedia(e) &&
                                            (e.kind == "face_known" || e.kind == "face_unknown" || e.kind == "person_detected" || resolvedFace != null)
                                        ) {
                                            { correctPersonEventState.value = e }
                                        } else null,
                                        onDelete = { pendingDeleteEventsState.value = listOf(e) }
                                    )
                                }
                            }

                            // Incremental scroll bottom RTL Shimmer placeholders (auto-loads next +12 events!)
                            if (pageWindow.hasMore) {
                                item(key = "events_load_more_shimmer", contentType = "ev_load_more_shimmer") {
                                    LoadMoreSkeletonFooter(mode = LoadMoreSkeletonMode.EVENTS_LIST)
                                }
                            }
                        }
                    }
                }
            }
            LibraryAdvancedFilterTray(
                expandedProvider = remember { { filtersExpandedState.value } },
                sortOptions = EVENTS_SORT_OPTIONS,
                selectedSort = sortMode,
                onSelectSort = { sortMode = it },
                dateRange = dateRange,
                onSelectDateRange = { range ->
                    dateRange = range
                    selectedDayKey = null
                },
                timeOfDay = timeOfDay,
                onSelectTimeOfDay = { timeOfDay = it },
                groupByDay = groupByDay,
                onToggleGroupByDay = { groupByDay = it },
                hasAnyActiveFilter = hasActiveFilters,
                onResetAll = ::resetAllEventsFilters,
                onDismiss = { filtersExpandedState.value = false },
                modifier = Modifier.zIndex(4f)
            )
            }
        }

        // Quick Jump-to-Top Button anchored at BottomEnd (left in RTL) so it NEVER covers the right-side timeline rail!
        if (showJumpTop) {
            val motionScheme = MaterialTheme.motionScheme
            val fabBottom = if (selectionMode) selectionDockBottom + 138.dp else bottomPad + 6.dp
            Surface(
                onClick = { scope.launch { AppMotion.scrollToIndex(listState, 0, motionScheme) } },
                shape = CircleShape,
                color = p.activePill,
                shadowElevation = 6.dp,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 16.dp, bottom = fabBottom)
                    .size(40.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(AppIcons.ArrowUp, contentDescription = "العودة للأعلى", tint = p.activePillText, modifier = Modifier.size(18.dp))
                }
            }
        }

        // Bottom Floating Multi-Select Action Bar directly above FloatingNavDock!
        FloatingSelectionDock(
            visible = selectionMode,
            selectedCount = selectedEventsList.size,
            totalCount = filteredEvents.size,
            allSelected = allFilteredSelected,
            bottomClearance = selectionDockBottom,
            onToggleSelectAll = {
                selectedIds = if (allFilteredSelected) emptySet()
                else filteredEvents.map { it.id }.toSet()
            },
            onExit = { exitSelectionMode() },
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            val isBusyAction = busyActionText != null
            val hasSel = selectedEventsList.isNotEmpty() && !isBusyAction
            val hasMediaSel = selectedMediaRecordings.isNotEmpty() && !isBusyAction
            SelectionActionChip(
                icon = AppIcons.Save,
                label = "للمعرض",
                enabled = hasMediaSel,
                busy = isBusyAction && busyActionText?.contains("المعرض") == true,
                tint = p.accentEmerald,
                onClick = { runExportSelectedMedia() },
                modifier = Modifier.weight(1f)
            )
            SelectionActionChip(
                icon = AppIcons.Share,
                label = "مشاركة",
                enabled = hasMediaSel,
                busy = isBusyAction && busyActionText?.contains("المشاركة") == true,
                tint = p.accentBlue,
                onClick = { runShareSelectedMedia() },
                modifier = Modifier.weight(1f)
            )
            SelectionActionChip(
                icon = AppIcons.Trash,
                label = "حذف (${selectedEventsList.size})",
                enabled = hasSel,
                busy = isBusyAction && busyActionText?.contains("حذف") == true,
                tint = p.dangerRed,
                danger = true,
                onClick = { pendingDeleteEventsState.value = selectedEventsList },
                modifier = Modifier.weight(1.15f)
            )
        }
    }

    // Isolated DialogOverlayScope: opening/closing Calendar, Promote, Merge, Correct, or Delete NEVER recomposes EventsPage!
    DialogOverlayScope {
    // Arabic Monthly Calendar Dialog
    if (showCalendarDialogState.value) {
        ArabicMonthCalendarDialog(
            dayCounts = dayCounts,
            selectedDayKey = selectedDayKey,
            nowEpochSec = nowEpochSec,
            itemNoun = "حدث",
            isLoading = !loadingState.initialLocalLoaded && events.isEmpty(),
            onSelectDay = { key ->
                selectedDayKey = key
                dateRange = DateRangeFilter.SPECIFIC_DAY
                showCalendarDialogState.value = false
            },
            onClearDay = {
                selectedDayKey = null
                dateRange = DateRangeFilter.ALL
                showCalendarDialogState.value = false
            },
            onDismiss = { showCalendarDialogState.value = false }
        )
    }

    // 1-Tap Promote Unknown Visitor -> Known Face Dialog
    promoteUnknownEventState.value?.let { targetEv ->
        val snapUrl = targetEv.snapshotUrl
        var enrollName by remember(targetEv.id) { mutableStateOf("") }
        var enrollRole by remember(targetEv.id) { mutableStateOf("عائلة") }
        var enrollingNow by remember(targetEv.id) { mutableStateOf(false) }
        SmartActionDialog(
            title = "حفظ الزائر كوجه معروف",
            icon = AppIcons.FaceScan,
            iconTint = p.accentEmerald,
            confirmColor = p.accentEmerald,
            confirmContentColor = Color.White,
            confirmEnabled = enrollName.isNotBlank() && enrollRole.trim().isNotBlank(),
            confirmBusy = enrollingNow,
            confirmLabel = if (enrollingNow) "جاري الحفظ..." else "حفظ الوجه",
            onDismiss = { if (!enrollingNow) promoteUnknownEventState.value = null },
            onConfirm = {
                if (enrollingNow || snapUrl.isNullOrBlank()) return@SmartActionDialog
                enrollingNow = true
                scope.launch {
                    try {
                        val (ok, msg) = DoorRepository.enrollFaceFromMediaUrl(
                            ctx = ctx,
                            cfg = cfg,
                            mediaUrl = snapUrl,
                            name = enrollName.trim(),
                            role = FaceRoles.sanitizeRole(enrollRole)
                        )
                        onToast(msg)
                        if (ok) {
                            promoteUnknownEventState.value = null
                            onRefresh()
                        }
                    } finally {
                        enrollingNow = false
                    }
                }
            }
        ) {
            if (!snapUrl.isNullOrBlank()) {
                MediaThumbnail(
                    cfg = cfg,
                    url = snapUrl,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().height(110.dp)
                )
            }
            OutlinedTextField(
                value = enrollName,
                onValueChange = { if (it.length <= 40) enrollName = it },
                label = { Text("اسم الشخص") },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            )
            FaceRoleSelector(
                selectedRole = enrollRole,
                onRoleChanged = { enrollRole = it },
                enabled = !enrollingNow
            )
        }
    }

    // 1-Tap Merge Unknown Visitor Snapshot -> Existing Person Profile Dialog
    mergeUnknownEventState.value?.let { targetEv ->
        val snapUrl = targetEv.snapshotUrl
        var selectedTargetId by remember(targetEv.id) { mutableStateOf<String?>(faces.firstOrNull()?.id) }
        var mergingNow by remember(targetEv.id) { mutableStateOf(false) }
        SmartActionDialog(
            title = "دمج اللقطة مع شخص موجود",
            icon = AppIcons.FaceScan,
            iconTint = p.accentBlue,
            confirmColor = p.accentBlue,
            confirmContentColor = Color.White,
            confirmEnabled = !selectedTargetId.isNullOrBlank(),
            confirmBusy = mergingNow,
            confirmLabel = if (mergingNow) "جاري الدمج..." else "دمج وإضافة",
            onDismiss = { if (!mergingNow) mergeUnknownEventState.value = null },
            onConfirm = {
                val fid = selectedTargetId
                if (mergingNow || snapUrl.isNullOrBlank() || fid.isNullOrBlank()) return@SmartActionDialog
                mergingNow = true
                scope.launch {
                    try {
                        val (ok, msg) = DoorRepository.mergeMediaUrlIntoFace(
                            ctx = ctx,
                            cfg = cfg,
                            mediaUrl = snapUrl,
                            targetFaceId = fid
                        )
                        onToast(msg)
                        if (ok) {
                            mergeUnknownEventState.value = null
                            onRefresh()
                        }
                    } finally {
                        mergingNow = false
                    }
                }
            }
        ) {
            if (!snapUrl.isNullOrBlank()) {
                MediaThumbnail(
                    cfg = cfg,
                    url = snapUrl,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().height(92.dp)
                )
            }
            Text("اختر الشخص المراد إضافة اللقطة لملفه:", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = p.textMuted)
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 220.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(items = faces, key = { it.id }, contentType = { "face_pick_row" }) { f ->
                    val isSel = selectedTargetId == f.id
                    Surface(
                        onClick = { if (!mergingNow) selectedTargetId = f.id },
                        shape = RoundedCornerShape(12.dp),
                        color = if (isSel) p.accentBlue.copy(alpha = 0.14f) else p.surface2,
                        border = BorderStroke(if (isSel) 1.5.dp else 1.dp, if (isSel) p.accentBlue else p.border),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            MediaThumbnail(
                                cfg = cfg,
                                url = f.imageUrl,
                                shape = CircleShape,
                                modifier = Modifier.size(34.dp)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(f.name, fontWeight = FontWeight.Bold, fontSize = 12.5.sp, color = p.textMain, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${f.role} • ${f.sampleCount} عينة", fontSize = 10.sp, color = p.textSubtle, maxLines = 1)
                            }
                            if (isSel) {
                                Icon(AppIcons.Check, contentDescription = null, tint = p.accentBlue, modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }
            }
        }
    }

    // Unified Active Correction Learning Dialog from EventsPage
    correctPersonEventState.value?.let { targetEv ->
        val curFace = remember(targetEv.id, targetEv.faceId, targetEv.personName, targetEv.title, faces) {
            PersonAnalyticsEngine.resolveFaceForEvent(targetEv, faces)
        }
        val previewUrl = targetEv.snapshotUrl ?: targetEv.videoUrl
        val previewIsVideo = targetEv.snapshotUrl.isNullOrBlank() && !targetEv.videoUrl.isNullOrBlank()
        CorrectPersonAttributionDialog(
            cfg = cfg,
            faces = faces,
            previewUrl = previewUrl,
            previewIsVideo = previewIsVideo,
            currentFaceId = curFace?.id ?: targetEv.faceId,
            currentPersonName = curFace?.name ?: targetEv.personName ?: PersonAnalyticsEngine.extractPersonNameFromEvent(targetEv),
            currentAvatarUrl = curFace?.imageUrl,
            eventId = targetEv.id,
            snapshotUrl = targetEv.snapshotUrl,
            videoUrl = targetEv.videoUrl,
            onDismiss = { correctPersonEventState.value = null },
            onCorrected = { res ->
                correctPersonEventState.value = null
                onToast(res.message)
                onRefresh()
            },
            onError = { msg -> onToast(msg) }
        )
    }

    // Safety Confirmation Dialog (Single OR Batch Event Delete — guaranteed 12.dp spaced buttons + busy shimmer!)
    val pendingDelEv = pendingDeleteEventsState.value
    if (pendingDelEv.isNotEmpty()) {
        val targets = pendingDelEv
        val isBatch = targets.size > 1
        var deletingEvNow by remember(targets) { mutableStateOf(false) }
        SmartActionDialog(
            title = if (isBatch) "تأكيد حذف ${targets.size} أحداث" else "تأكيد حذف الحدث",
            icon = AppIcons.ShieldAlert,
            isDanger = true,
            confirmBusy = deletingEvNow,
            bodyText = if (isBatch) "هل تريد حذف ${targets.size} أحداث محددة من السجل؟\nلا يمكن التراجع عن هذا الإجراء."
            else "هل تريد حذف «${targets.first().title}» من سجل الأحداث؟",
            onDismiss = { if (!deletingEvNow) pendingDeleteEventsState.value = emptyList() },
            confirmLabel = if (deletingEvNow) "جاري الحذف..." else if (isBatch) "نعم، احذف الكل" else "حذف",
            onConfirm = {
                if (deletingEvNow) return@SmartActionDialog
                deletingEvNow = true
                busyActionText = if (isBatch) "جاري حذف ${targets.size} أحداث..." else null
                scope.launch {
                    try {
                        val (okCnt, failCnt) = DoorRepository.deleteEventsBatch(ctx, cfg, targets.map { it.id })
                        if (selectionMode) {
                            selectedIds = selectedIds - targets.map { it.id }.toSet()
                            if (selectedIds.isEmpty()) selectionMode = false
                        }
                        onToast(
                            when {
                                failCnt == 0 && okCnt == 1 -> "تم حذف الحدث"
                                failCnt == 0 -> "تم حذف $okCnt أحداث بنجاح"
                                okCnt > 0 -> "تم حذف $okCnt وتعذر حذف $failCnt"
                                else -> "تعذر حذف الحدث"
                            }
                        )
                        pendingDeleteEventsState.value = emptyList()
                        onRefresh()
                    } finally {
                        deletingEvNow = false
                        busyActionText = null
                    }
                }
            }
        )
    }
    }
}

/**
 * Unified Frame-0 RTL Active Correction Learning Dialog (`SmartActionDialog`) shared by BOTH
 * `EventsPage` (`EventRowCard`) and `RecordingsPage` (`RecordingGridCard` `DropdownMenu`).
 * Supports selecting an existing Person Profile OR creating a brand-new Person Profile directly,
 * unlearning any misattributed auto-learned sample from the wrong profile and boosting the verified target!
 */
@Composable
internal fun CorrectPersonAttributionDialog(
    cfg: ServerConfig,
    faces: List<FaceItem>,
    previewUrl: String?,
    previewIsVideo: Boolean = false,
    currentFaceId: String? = null,
    currentPersonName: String? = null,
    currentAvatarUrl: String? = null,
    eventId: String? = null,
    snapshotUrl: String? = null,
    videoUrl: String? = null,
    onDismiss: () -> Unit,
    onCorrected: (FaceAttributionCorrectionResult) -> Unit,
    onError: (String) -> Unit
) {
    val p = LocalAppPalette.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    val candidateFaces = remember(faces, currentFaceId) {
        faces.filter { it.id != currentFaceId }
    }
    var createNewMode by remember(eventId, snapshotUrl, videoUrl) { mutableStateOf(candidateFaces.isEmpty()) }
    var searchFilter by remember(eventId, snapshotUrl, videoUrl) { mutableStateOf("") }
    var selectedTargetId by remember(eventId, snapshotUrl, videoUrl, candidateFaces) {
        mutableStateOf(candidateFaces.firstOrNull()?.id)
    }
    var newName by remember(eventId, snapshotUrl, videoUrl) { mutableStateOf("") }
    var newRole by remember(eventId, snapshotUrl, videoUrl) { mutableStateOf("عائلة") }
    var busySaving by remember(eventId, snapshotUrl, videoUrl) { mutableStateOf(false) }

    val filteredFaces = remember(faces, searchFilter) {
        val q = searchFilter.trim().lowercase()
        if (q.isEmpty()) faces
        else faces.filter {
            it.name.lowercase().contains(q) || it.role.lowercase().contains(q)
        }
    }

    val canConfirm = if (createNewMode) {
        newName.trim().isNotBlank() && newRole.trim().isNotBlank()
    } else {
        !selectedTargetId.isNullOrBlank() && selectedTargetId != currentFaceId
    }

    SmartActionDialog(
        title = "تصحيح الشخص والتعلم النشط",
        icon = AppIcons.FaceScan,
        iconTint = p.accentEmerald,
        confirmColor = p.accentEmerald,
        confirmContentColor = Color.White,
        confirmEnabled = canConfirm,
        confirmBusy = busySaving,
        confirmLabel = if (busySaving) "جاري التصحيح..." else "تأكيد التصحيح",
        onDismiss = { if (!busySaving) onDismiss() },
        onConfirm = {
            if (busySaving || !canConfirm) return@SmartActionDialog
            busySaving = true
            scope.launch {
                try {
                    val res = DoorRepository.correctFaceAttribution(
                        ctx = ctx,
                        cfg = cfg,
                        eventId = eventId,
                        snapshotUrl = snapshotUrl,
                        videoUrl = videoUrl,
                        wrongFaceId = currentFaceId,
                        targetFaceId = if (createNewMode) null else selectedTargetId,
                        createNewName = if (createNewMode) newName.trim() else null,
                        createNewRole = FaceRoles.sanitizeRole(newRole)
                    )
                    if (res.ok) {
                        onCorrected(res)
                    } else {
                        onError(res.message)
                    }
                } finally {
                    busySaving = false
                }
            }
        }
    ) {
        // 1) Media preview + currently attributed identity pill
        if (!previewUrl.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(98.dp)
                    .clip(RoundedCornerShape(12.dp))
            ) {
                MediaThumbnail(
                    cfg = cfg,
                    url = previewUrl,
                    isVideo = previewIsVideo,
                    showVideoPlayOverlay = previewIsVideo,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxSize()
                )
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = Color.Black.copy(alpha = 0.76f),
                    border = BorderStroke(
                        0.9.dp,
                        if (!currentPersonName.isNullOrBlank()) p.warnAmber.copy(alpha = 0.72f) else p.borderStrong
                    ),
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(6.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        if (!currentAvatarUrl.isNullOrBlank()) {
                            MediaThumbnail(
                                cfg = cfg,
                                url = currentAvatarUrl,
                                shape = CircleShape,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                        Text(
                            text = if (!currentPersonName.isNullOrBlank()) "الحالي: $currentPersonName" else "الحالي: غير محدد / مجهول",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        // 2) Concentric 2-Mode Selector (Existing Profile vs Create New Person) — exact 18/6/12 geometry
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = p.surface2,
            border = BorderStroke(1.dp, p.border),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(5.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                listOf(false to "شخص مسجل", true to "تسجيل كشخص جديد").forEach { (isNew, lbl) ->
                    val sel = createNewMode == isNew
                    Surface(
                        onClick = { if (!busySaving) createNewMode = isNew },
                        shape = RoundedCornerShape(11.dp),
                        color = if (sel) p.activePill else Color.Transparent,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = lbl,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (sel) p.activePillText else p.textMuted,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            modifier = Modifier.padding(vertical = 7.dp, horizontal = 4.dp)
                        )
                    }
                }
            }
        }

        if (!createNewMode) {
            if (faces.size >= 6) {
                OutlinedTextField(
                    value = searchFilter,
                    onValueChange = { if (it.length <= 32) searchFilter = it },
                    placeholder = { Text("ابحث بالاسم أو الصفة...", fontSize = 11.5.sp) },
                    leadingIcon = { Icon(AppIcons.Search, contentDescription = null, modifier = Modifier.size(15.dp)) },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            if (filteredFaces.isEmpty()) {
                Text(
                    text = if (faces.isEmpty()) "لا توجد ملفات شخصية بعد — اختر «تسجيل كشخص جديد»" else "لا توجد نتائج مطابقة للبحث",
                    fontSize = 11.5.sp,
                    color = p.textMuted,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp)
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 215.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(items = filteredFaces, key = { it.id }, contentType = { "face_pick_row" }) { f ->
                        val isCurrent = f.id == currentFaceId
                        val isSel = !isCurrent && selectedTargetId == f.id
                        Surface(
                            onClick = { if (!busySaving && !isCurrent) selectedTargetId = f.id },
                            shape = RoundedCornerShape(12.dp),
                            color = when {
                                isCurrent -> p.surface2.copy(alpha = 0.55f)
                                isSel -> p.accentEmerald.copy(alpha = 0.14f)
                                else -> p.surface2
                            },
                            border = BorderStroke(
                                if (isSel) 1.5.dp else 1.dp,
                                when {
                                    isCurrent -> p.border.copy(alpha = 0.5f)
                                    isSel -> p.accentEmerald
                                    else -> p.border
                                }
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                MediaThumbnail(
                                    cfg = cfg,
                                    url = f.imageUrl,
                                    shape = CircleShape,
                                    modifier = Modifier.size(34.dp)
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = f.name,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 12.5.sp,
                                        color = if (isCurrent) p.textSubtle else p.textMain,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "${f.role} • ${f.sampleCount} عينة • تعلّم ${f.learningPercent}%",
                                        fontSize = 10.sp,
                                        color = p.textSubtle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (isCurrent) {
                                    Surface(
                                        shape = RoundedCornerShape(999.dp),
                                        color = p.warnAmber.copy(alpha = 0.14f)
                                    ) {
                                        Text(
                                            text = "الحالي",
                                            fontSize = 9.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = p.warnAmber,
                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                        )
                                    }
                                } else if (isSel) {
                                    Icon(AppIcons.Check, contentDescription = null, tint = p.accentEmerald, modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                }
            }
        } else {
            OutlinedTextField(
                value = newName,
                onValueChange = { if (it.length <= 40) newName = it },
                label = { Text("اسم الشخص الجديد") },
                singleLine = true,
                enabled = !busySaving,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            )
            FaceRoleSelector(
                selectedRole = newRole,
                onRoleChanged = { newRole = it },
                enabled = !busySaving
            )
        }
        Text(
            text = "سيتم نقل اللقطة للشخص المختار وتحسين دقة التعرف.",
            fontSize = 10.sp,
            color = p.textSubtle,
            lineHeight = 14.sp
        )
    }
}

/**
 * Distinct calendar-day separator rendered between consecutive days in EventsPage (both grouped and flat modes).
 * Adds generous 18.dp breathing space + hairline divider + Arabic date capsule so day boundaries are unmistakable.
 */
@Composable
private fun EventTimelineDaySeparator(
    arabicTitle: String,
    itemCount: Int,
    isFirstSection: Boolean,
    showCountBadge: Boolean,
    showSelectDayAction: Boolean,
    allInDaySelected: Boolean,
    onToggleSelectDay: () -> Unit
) {
    val p = LocalAppPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                top = if (isFirstSection) 6.dp else 18.dp,
                bottom = 9.dp
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(999.dp),
            color = p.surface2,
            border = BorderStroke(1.dp, p.border),
            shadowElevation = 0.dp
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = AppIcons.Calendar,
                    contentDescription = null,
                    tint = p.accentEmerald,
                    modifier = Modifier.size(13.dp)
                )
                Text(
                    text = arabicTitle,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = p.textMain,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (showCountBadge && itemCount > 0) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(p.accentEmerald.copy(alpha = if (p.isDark) 0.22f else 0.12f))
                            .padding(horizontal = 6.dp, vertical = 1.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "$itemCount",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = p.accentEmerald
                        )
                    }
                }
            }
        }
        Box(
            modifier = Modifier
                .weight(1f)
                .height(1.dp)
                .background(p.border.copy(alpha = if (p.isDark) 0.72f else 0.85f))
        )
        if (showSelectDayAction) {
            Surface(
                onClick = onToggleSelectDay,
                shape = RoundedCornerShape(999.dp),
                color = if (allInDaySelected) p.accentEmerald.copy(alpha = 0.16f) else p.surface,
                border = BorderStroke(1.dp, if (allInDaySelected) p.accentEmerald else p.border),
                shadowElevation = 0.dp
            ) {
                Text(
                    text = if (allInDaySelected) "إلغاء اليوم" else "تحديد اليوم",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (allInDaySelected) p.accentEmerald else p.textMuted,
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                )
            }
        }
    }
}

/**
 * Full-height RTL Timeline Row drawing the continuous vertical connector line & semantically colored node
 * strictly inside `Modifier.drawBehind` (0 recompositions during fast scroll, 0 IntrinsicSize double-measure!).
 */
private fun resolveEventToneColor(tone: TimelineNodeTone, p: AppPalette): Color = when (tone) {
    TimelineNodeTone.SUSPICIOUS -> p.dangerRed
    TimelineNodeTone.DOORBELL -> p.warnAmber
    TimelineNodeTone.DOORBELL_MISSED -> if (p.isDark) Color(0xFFFB7185) else Color(0xFFE11D48)
    TimelineNodeTone.UNKNOWN_OR_ALERT -> if (p.isDark) Color(0xFFFB923C) else Color(0xFFEA580C)
    TimelineNodeTone.KNOWN_OR_DOOR -> p.accentEmerald
    TimelineNodeTone.DOOR_ACTION -> if (p.isDark) Color(0xFF2DD4BF) else Color(0xFF0D9488)
    TimelineNodeTone.MEDIA_CAPTURE -> if (p.isDark) Color(0xFFA78BFA) else Color(0xFF7C3AED)
    TimelineNodeTone.NIGHT_WATCH_START -> if (p.isDark) Color(0xFF818CF8) else Color(0xFF4F46E5)
    TimelineNodeTone.NIGHT_WATCH_END -> if (p.isDark) Color(0xFF38BDF8) else Color(0xFF0284C7)
    TimelineNodeTone.CAMERA_SYSTEM -> p.accentBlue
    TimelineNodeTone.INFO_ACCENT -> if (p.isDark) Color(0xFF22D3EE) else Color(0xFF0891B2)
    TimelineNodeTone.NEUTRAL -> p.textMuted
}

@Composable
private fun EventTimelineRow(
    entry: EventTimelineEntry,
    cfg: ServerConfig,
    matchedFace: FaceItem? = null,
    pendingSuggestion: FaceLearningSuggestion? = null,
    suggestionBusy: Boolean = false,
    nowEpochSec: Long,
    selectionMode: Boolean,
    selected: Boolean,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
    onOpenPersonProfile: (() -> Unit)? = null,
    onApproveSuggestion: (() -> Unit)? = null,
    onDismissSuggestion: (() -> Unit)? = null,
    onPromoteUnknown: (() -> Unit)? = null,
    onMergeUnknown: (() -> Unit)? = null,
    onCorrectPerson: (() -> Unit)? = null,
    onDelete: () -> Unit
) {
    val p = LocalAppPalette.current
    val nodeColor = resolveEventToneColor(entry.nodeTone, p)
    val haloColor = nodeColor.copy(alpha = if (p.isDark) 0.24f else 0.16f)
    val railLineColor = p.border.copy(alpha = if (p.isDark) 0.92f else 0.90f)
    val isFirstInDay = entry.isFirstInDay
    val isLastInDay = entry.isLastInDay

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .drawBehind {
                val railX = if (layoutDirection == LayoutDirection.Rtl) {
                    size.width - 51.dp.toPx()
                } else {
                    51.dp.toPx()
                }
                val nodeY = 25.dp.toPx().coerceAtMost(size.height * 0.5f)
                val haloR = 7.dp.toPx()
                val dotR = 4.dp.toPx()
                val strokeW = 1.8.dp.toPx()
                val lineGap = haloR + 1.5.dp.toPx()

                if (!isFirstInDay) {
                    val topEnd = (nodeY - lineGap).coerceAtLeast(0f)
                    if (topEnd > 0f) {
                        drawLine(
                            color = railLineColor,
                            start = Offset(railX, 0f),
                            end = Offset(railX, topEnd),
                            strokeWidth = strokeW,
                            cap = StrokeCap.Round
                        )
                    }
                }
                if (!isLastInDay) {
                    val botStart = (nodeY + lineGap).coerceAtMost(size.height)
                    if (size.height > botStart) {
                        drawLine(
                            color = railLineColor,
                            start = Offset(railX, botStart),
                            end = Offset(railX, size.height),
                            strokeWidth = strokeW,
                            cap = StrokeCap.Round
                        )
                    }
                }
                drawCircle(color = haloColor, radius = haloR, center = Offset(railX, nodeY))
                drawCircle(color = nodeColor, radius = dotR, center = Offset(railX, nodeY))
            }
            .padding(bottom = if (isLastInDay) 2.dp else 10.dp),
        verticalAlignment = Alignment.Top
    ) {
        // Right-side (Start in RTL) tabular clock column (42.dp wide to prevent clipping at large font scales)
        Column(
            modifier = Modifier
                .width(42.dp)
                .padding(top = 13.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(0.dp)
        ) {
            Text(
                text = entry.timeClockPart,
                fontSize = 11.5.sp,
                lineHeight = 13.sp,
                fontWeight = FontWeight.Bold,
                color = p.textMain,
                style = TABULAR_NUM_STYLE,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
            if (entry.timePeriodPart.isNotEmpty()) {
                Text(
                    text = entry.timePeriodPart,
                    fontSize = 9.5.sp,
                    lineHeight = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = p.textSubtle,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
        // Reserved 18.dp track for the drawBehind line + node halo (zero overlap with time text or card!)
        Spacer(modifier = Modifier.width(18.dp))

        EventRowCard(
            cfg = cfg,
            event = entry.event,
            matchedFace = matchedFace,
            pendingSuggestion = pendingSuggestion,
            suggestionBusy = suggestionBusy,
            nowEpochSec = nowEpochSec,
            selectionMode = selectionMode,
            selected = selected,
            onTap = onTap,
            onLongPress = onLongPress,
            onOpenPersonProfile = onOpenPersonProfile,
            onApproveSuggestion = onApproveSuggestion,
            onDismissSuggestion = onDismissSuggestion,
            onPromoteUnknown = onPromoteUnknown,
            onMergeUnknown = onMergeUnknown,
            onCorrectPerson = onCorrectPerson,
            onDelete = onDelete,
            modifier = Modifier.weight(1f)
        )
    }
}

/**
 * Compact text-only Person Identity Chip (NO avatar photo) rendered beside the icon-only correction button
 * on a single row inside `EventRowCard`:
 * - Displays Person Name + Role + Match `%` cleanly with zero truncation or vertical bloat.
 * - Tapping navigates directly to `PersonProfileScreen`.
 */
@Composable
private fun EventPersonIdentityChip(
    personName: String,
    personRole: String?,
    matchConfidencePct: Int?,
    clickable: Boolean,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    val p = LocalAppPalette.current
    val chipShape = RoundedCornerShape(10.dp)
    val chipBg = p.accentEmerald.copy(alpha = if (p.isDark) 0.14f else 0.08f)
    val chipBorder = BorderStroke(1.dp, p.accentEmerald.copy(alpha = if (p.isDark) 0.36f else 0.26f))
    val metaLine = remember(personRole, matchConfidencePct) {
        buildString {
            val roleLabel = personRole?.trim()?.takeIf { it.isNotEmpty() }
            if (!roleLabel.isNullOrEmpty()) append(roleLabel)
            if (matchConfidencePct != null) {
                if (isNotEmpty()) append(" • ")
                append("تطابق ")
                append(matchConfidencePct)
                append('%')
            }
        }
    }

    val innerContent: @Composable () -> Unit = {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(1.dp)
            ) {
                Text(
                    text = personName,
                    fontSize = 11.5.sp,
                    lineHeight = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = p.textMain,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (metaLine.isNotEmpty()) {
                    Text(
                        text = metaLine,
                        fontSize = 10.sp,
                        lineHeight = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = p.accentEmerald,
                        style = TABULAR_NUM_STYLE,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (clickable) {
                Icon(
                    imageVector = AppIcons.ChevronLeft,
                    contentDescription = "فتح الملف الشخصي",
                    tint = p.accentEmerald,
                    modifier = Modifier.size(13.dp)
                )
            }
        }
    }

    if (clickable && onClick != null) {
        Surface(
            onClick = onClick,
            shape = chipShape,
            color = chipBg,
            border = chipBorder,
            shadowElevation = 0.dp,
            modifier = modifier
                .heightIn(min = 34.dp)
                .semantics { contentDescription = "فتح الملف الشخصي لـ $personName" }
        ) {
            innerContent()
        }
    } else {
        Surface(
            shape = chipShape,
            color = chipBg,
            border = chipBorder,
            shadowElevation = 0.dp,
            modifier = modifier.heightIn(min = 34.dp)
        ) {
            innerContent()
        }
    }
}

@Composable
private fun CompactCorrectPersonIconButton(
    onClick: () -> Unit,
    buttonSize: androidx.compose.ui.unit.Dp = 34.dp,
    modifier: Modifier = Modifier
) {
    val p = LocalAppPalette.current
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = p.warnAmber.copy(alpha = if (p.isDark) 0.16f else 0.10f),
        border = BorderStroke(0.9.dp, p.warnAmber.copy(alpha = 0.42f)),
        shadowElevation = 0.dp,
        modifier = modifier
            .size(buttonSize)
            .semantics { contentDescription = "تصحيح الشخص" }
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = AppIcons.Edit,
                contentDescription = null,
                tint = p.warnAmber,
                modifier = Modifier.size(if (buttonSize >= 32.dp) 15.dp else 13.dp)
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun EventRowCard(
    cfg: ServerConfig,
    event: DoorEventItem,
    matchedFace: FaceItem? = null,
    pendingSuggestion: FaceLearningSuggestion? = null,
    suggestionBusy: Boolean = false,
    nowEpochSec: Long,
    selectionMode: Boolean,
    selected: Boolean,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
    onOpenPersonProfile: (() -> Unit)? = null,
    onApproveSuggestion: (() -> Unit)? = null,
    onDismissSuggestion: (() -> Unit)? = null,
    onPromoteUnknown: (() -> Unit)? = null,
    onMergeUnknown: (() -> Unit)? = null,
    onCorrectPerson: (() -> Unit)? = null,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier
) {
    val p = LocalAppPalette.current
    val hasMedia = EventsEngine.hasMedia(event)
    val isVideo = EventsEngine.hasVideo(event)
    val epochSec = remember(event.id, event.timestamp) { TimeFormatters.resolveEpochSec(0L, event.timestamp) }
    val relBucket = nowEpochSec / 60L
    val relAr = remember(epochSec, relBucket) { TimeFormatters.formatArabicRelativeTime(epochSec, nowEpochSec) }

    val accentColor = resolveEventToneColor(EventsEngine.classifyTimelineNodeTone(event), p)
    val semanticIcon = when {
        EventsEngine.isMissedDoorbellEvent(event) -> AppIcons.PhoneMissed
        event.kind == "doorbell_ring" -> AppIcons.Bell
        EventsEngine.isSuspiciousEvent(event) -> AppIcons.ShieldAlert
        event.kind == "night_watch_start" -> AppIcons.Moon
        event.kind == "night_watch_end" -> AppIcons.Sun
        event.kind.startsWith("face") || event.kind == "person_detected" -> AppIcons.FaceScan
        event.kind == "door_open" -> AppIcons.LockOpen
        event.kind == "door_close" -> AppIcons.Lock
        event.kind == "device_restart" -> AppIcons.Power
        event.kind == "session_flush" -> AppIcons.Refresh
        event.kind == "scheduled_video" -> AppIcons.Video
        event.kind == "scheduled_photo" -> AppIcons.Camera
        event.kind == "motion" || event.kind == "vehicle" -> AppIcons.Activity
        isVideo -> AppIcons.Video
        hasMedia -> AppIcons.Image
        else -> AppIcons.Bell
    }
    val categoryLabel = EventsEngine.categoryArabicLabel(event.kind, event.severity)

    val knownRoleTag = remember(event.id, event.kind, event.title, event.details, event.personRole, matchedFace?.role) {
        matchedFace?.role?.takeIf { it.isNotBlank() }
            ?: event.personRole?.takeIf { it.isNotBlank() }
            ?: FaceRoles.extractRoleFromKnownEvent(event)
    }
    val resolvedPersonName = remember(event.id, event.personName, matchedFace?.name) {
        matchedFace?.name?.takeIf { it.isNotBlank() } ?: event.personName?.takeIf { it.isNotBlank() }
    }
    val hasIdentityChip = !resolvedPersonName.isNullOrBlank() &&
        (matchedFace != null || event.kind == "face_known" || event.kind == "door_open" || event.kind == "door_close" || event.kind == "doorbell_ring" || event.kind == "doorbell_missed")
    val matchPct = remember(event.id, event.title, event.details, hasIdentityChip) {
        if (hasIdentityChip) EventsEngine.extractMatchConfidencePct(event) else null
    }
    val displayTitle = remember(event.id, event.kind, event.title, hasIdentityChip) {
        EventsEngine.formatCleanEventTitle(event, hasIdentityChip)
    }
    val displayDetails = remember(event.id, event.kind, event.details, hasIdentityChip) {
        EventsEngine.formatCleanEventDetails(event, hasIdentityChip)
    }

    val isCompactAlert = EventsEngine.isCompactAlertCard(event, hasIdentityChip)

    val borderColor = when {
        selected -> p.accentEmerald
        EventsEngine.isSuspiciousEvent(event) -> p.dangerRed.copy(alpha = 0.48f)
        isCompactAlert -> accentColor.copy(alpha = if (p.isDark) 0.34f else 0.28f)
        event.kind == "doorbell_ring" || event.kind == "doorbell_missed" || event.severity == "warning" -> accentColor.copy(alpha = 0.44f)
        else -> p.border
    }

    if (isCompactAlert) {
        // Sleek, shorter Compact Alert Strip Card (same full width, ~56.dp height):
        // Expressive colored icon badge (zero label below!) + title + relative time ONLY (zero description).
        val compactBg = if (selected) {
            if (p.isDark) Color(0xFF13261F) else Color(0xFFECFDF5)
        } else {
            p.surface
        }
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = compactBg,
            border = BorderStroke(if (selected) 1.6.dp else 1.dp, borderColor),
            shadowElevation = 0.dp,
            modifier = modifier
                .fillMaxWidth()
                .combinedClickable(
                    onClick = onTap,
                    onLongClick = onLongPress
                )
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(accentColor.copy(alpha = if (selected) 0f else if (p.isDark) 0.08f else 0.045f))
                    .padding(start = 10.dp, end = 6.dp, top = 9.dp, bottom = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Colored semantic icon badge — icon ONLY, zero text underneath!
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(11.dp))
                        .background(accentColor.copy(alpha = if (p.isDark) 0.20f else 0.13f))
                        .border(1.dp, accentColor.copy(alpha = if (p.isDark) 0.38f else 0.26f), RoundedCornerShape(11.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    if (selectionMode && selected) {
                        Icon(
                            imageVector = AppIcons.Check,
                            contentDescription = "محدد",
                            tint = p.accentEmerald,
                            modifier = Modifier.size(18.dp)
                        )
                    } else {
                        Icon(
                            imageVector = semanticIcon,
                            contentDescription = categoryLabel,
                            tint = accentColor,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }

                // Title + relative time ONLY (zero subtitle description!)
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = displayTitle,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                        lineHeight = 16.5.sp,
                        color = p.textMain,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = relAr,
                            fontSize = 10.5.sp,
                            color = p.textSubtle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (!selectionMode && onCorrectPerson != null) {
                            CompactCorrectPersonIconButton(
                                onClick = onCorrectPerson,
                                buttonSize = 24.dp
                            )
                        }
                    }
                }

                // Inline Delete button or Multi-select indicator
                if (!selectionMode) {
                    IconButton(
                        onClick = onDelete,
                        modifier = Modifier.size(40.dp)
                    ) {
                        Icon(
                            imageVector = AppIcons.Trash,
                            contentDescription = "حذف الحدث",
                            tint = p.textSubtle,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                } else {
                    Surface(
                        shape = CircleShape,
                        color = if (selected) p.accentEmerald else Color.Transparent,
                        border = BorderStroke(1.5.dp, if (selected) p.accentEmerald else p.borderStrong),
                        modifier = Modifier
                            .padding(end = 6.dp)
                            .size(20.dp)
                    ) {
                        if (selected) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(AppIcons.Check, contentDescription = "محدد", tint = Color.White, modifier = Modifier.size(12.dp))
                            }
                        }
                    }
                }
            }
        }
        return
    }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = if (selected) (if (p.isDark) Color(0xFF13261F) else Color(0xFFECFDF5)) else p.surface,
        border = BorderStroke(if (selected) 1.6.dp else 1.dp, borderColor),
        shadowElevation = 0.dp,
        modifier = modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = onTap,
                onLongClick = onLongPress
            )
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 10.dp, end = 10.dp, top = 11.dp, bottom = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top
            ) {
                // Enlarged 100% clean event snapshot / video thumbnail (uniform ~84.dp height matches all card bodies!)
                Box(
                    modifier = Modifier
                        .size(width = 98.dp, height = 84.dp)
                        .clip(RoundedCornerShape(12.dp))
                ) {
                    if (hasMedia) {
                        val hasSnap = !event.snapshotUrl.isNullOrBlank()
                        val primaryUrl = if (hasSnap) event.snapshotUrl else event.videoUrl
                        val primaryIsVideo = !hasSnap && isVideo
                        val fallbackUrl = if (hasSnap) event.videoUrl else event.snapshotUrl
                        val fallbackIsVideo = hasSnap && isVideo
                        MediaThumbnail(
                            cfg = cfg,
                            url = primaryUrl,
                            isVideo = primaryIsVideo,
                            fallbackUrl = fallbackUrl,
                            fallbackIsVideo = fallbackIsVideo,
                            rejectBlankFrame = true,
                            showVideoPlayOverlay = isVideo,
                            emptyContent = {
                                EventSemanticThumbPlaceholder(icon = semanticIcon, label = categoryLabel, accent = accentColor)
                            },
                            modifier = Modifier.fillMaxSize()
                        )
                        // Subtle translucent Photo / Video media badge only
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(4.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (isVideo) p.accentEmerald.copy(alpha = 0.86f) else Color.Black.copy(alpha = 0.56f))
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (isVideo) AppIcons.Video else AppIcons.Image,
                                contentDescription = if (isVideo) "فيديو" else "صورة",
                                tint = Color.White,
                                modifier = Modifier.size(10.dp)
                            )
                        }
                    } else {
                        EventSemanticThumbPlaceholder(icon = semanticIcon, label = categoryLabel, accent = accentColor)
                    }

                    // Multi-select checkbox overlay
                    if (selectionMode) {
                        Surface(
                            shape = CircleShape,
                            color = if (selected) p.accentEmerald else Color.Black.copy(alpha = 0.55f),
                            border = BorderStroke(1.5.dp, Color.White),
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(4.dp)
                                .size(21.dp)
                        ) {
                            if (selected) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(AppIcons.Check, contentDescription = "محدد", tint = Color.White, modifier = Modifier.size(12.dp))
                                }
                            }
                        }
                    }
                }

                // Spacious Event Body — uniform compact height across recognized-person and standard cards
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    // Title slot guarantees >= 32.dp height (y=10..42.dp + 4.dp gap = 46.dp) so top-end delete
                    // hitbox stays cleanly separated from the merged person chip + edit icon row below.
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = if (!selectionMode) 32.dp else 0.dp)
                            .padding(end = if (!selectionMode) 34.dp else 0.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        Text(
                            text = displayTitle,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.5.sp,
                            lineHeight = 17.5.sp,
                            color = p.textMain,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    // Merged single row: slim text-only Person Identity Chip (no avatar) + icon-only Correct Person button!
                    val identityName = if (hasIdentityChip) resolvedPersonName else null
                    val correctMergedIntoIdentityRow = identityName != null && !selectionMode && onCorrectPerson != null
                    if (identityName != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            EventPersonIdentityChip(
                                personName = identityName,
                                personRole = knownRoleTag,
                                matchConfidencePct = matchPct,
                                clickable = !selectionMode && onOpenPersonProfile != null,
                                onClick = onOpenPersonProfile,
                                modifier = Modifier.weight(1f)
                            )
                            if (!selectionMode && onCorrectPerson != null) {
                                CompactCorrectPersonIconButton(onClick = onCorrectPerson)
                            }
                        }
                    }

                    // Suppress redundant generic "رصد أمام الباب" subtitle when Person Identity Chip is shown
                    // so recognized-person cards match the exact compact height of non-person event cards!
                    val showDetailsLine = displayDetails.isNotBlank() && !(
                        identityName != null &&
                            (event.kind == "face_known" || displayDetails == "رصد أمام الباب")
                        )
                    if (showDetailsLine) {
                        Text(
                            text = displayDetails,
                            fontSize = 11.5.sp,
                            color = p.textMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            lineHeight = 16.sp
                        )
                    }

                    // Compact bottom row: relative time (+ icon-only edit / unknown actions)
                    val hasUnknownActionPills = !selectionMode && (onPromoteUnknown != null || onMergeUnknown != null)
                    if (hasUnknownActionPills) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (!hasIdentityChip && !knownRoleTag.isNullOrBlank()) {
                                FaceRoleBadge(role = knownRoleTag)
                            }
                            Text(
                                text = relAr,
                                fontSize = 10.5.sp,
                                color = p.textSubtle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (onCorrectPerson != null && !correctMergedIntoIdentityRow) {
                                CompactCorrectPersonIconButton(
                                    onClick = onCorrectPerson,
                                    buttonSize = 28.dp
                                )
                            }
                            if (onPromoteUnknown != null) {
                                Surface(
                                    onClick = onPromoteUnknown,
                                    shape = RoundedCornerShape(999.dp),
                                    color = p.accentEmerald.copy(alpha = if (p.isDark) 0.16f else 0.10f),
                                    border = BorderStroke(0.85.dp, p.accentEmerald.copy(alpha = 0.40f)),
                                    shadowElevation = 0.dp,
                                    modifier = Modifier.heightIn(min = 28.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Icon(AppIcons.Plus, contentDescription = null, tint = p.accentEmerald, modifier = Modifier.size(11.dp))
                                        Text(
                                            text = "شخص جديد",
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = p.accentEmerald,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                            if (onMergeUnknown != null) {
                                Surface(
                                    onClick = onMergeUnknown,
                                    shape = RoundedCornerShape(999.dp),
                                    color = p.accentBlue.copy(alpha = if (p.isDark) 0.16f else 0.10f),
                                    border = BorderStroke(0.85.dp, p.accentBlue.copy(alpha = 0.40f)),
                                    shadowElevation = 0.dp,
                                    modifier = Modifier.heightIn(min = 28.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Icon(AppIcons.FaceScan, contentDescription = null, tint = p.accentBlue, modifier = Modifier.size(11.dp))
                                        Text(
                                            text = "دمج",
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = p.accentBlue,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            itemVerticalAlignment = Alignment.CenterVertically
                        ) {
                            if (!hasIdentityChip && !knownRoleTag.isNullOrBlank()) {
                                FaceRoleBadge(role = knownRoleTag)
                            }
                            Text(
                                text = relAr,
                                fontSize = 10.5.sp,
                                color = p.textSubtle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (!selectionMode && onCorrectPerson != null && !correctMergedIntoIdentityRow) {
                                CompactCorrectPersonIconButton(
                                    onClick = onCorrectPerson,
                                    buttonSize = 28.dp
                                )
                            }
                        }
                    }

                    if (pendingSuggestion != null && onApproveSuggestion != null && onDismissSuggestion != null && !selectionMode) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = p.accentBlue.copy(alpha = if (p.isDark) 0.16f else 0.08f),
                            border = BorderStroke(0.9.dp, p.accentBlue.copy(alpha = 0.42f)),
                            shadowElevation = 0.dp,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 2.dp)
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                Text(
                                    text = "تم رصد لقطة جديدة — هل تود إضافتها لتعزيز دقة التعرف؟",
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = p.textMain,
                                    lineHeight = 14.sp
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Surface(
                                        onClick = { if (!suggestionBusy) onApproveSuggestion() },
                                        shape = RoundedCornerShape(8.dp),
                                        color = p.accentEmerald,
                                        modifier = Modifier.rtlButtonShimmer(busy = suggestionBusy, shape = RoundedCornerShape(8.dp))
                                    ) {
                                        Text(
                                            text = if (suggestionBusy) "جاري الإضافة..." else "إضافة للتعلم",
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = Color.White,
                                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                                        )
                                    }
                                    Surface(
                                        onClick = { if (!suggestionBusy) onDismissSuggestion() },
                                        shape = RoundedCornerShape(8.dp),
                                        color = p.surface2,
                                        border = BorderStroke(1.dp, p.border)
                                    ) {
                                        Text(
                                            text = "تجاهل",
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = p.textMuted,
                                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Accessible 48.dp delete target anchored cleanly to top-end (top-left in RTL) corner
            if (!selectionMode) {
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(48.dp)
                ) {
                    Icon(
                        imageVector = AppIcons.Trash,
                        contentDescription = "حذف الحدث",
                        tint = p.textSubtle,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun EventSemanticThumbPlaceholder(
    icon: ImageVector,
    label: String,
    accent: Color
) {
    val p = LocalAppPalette.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(accent.copy(alpha = if (p.isDark) 0.16f else 0.10f))
            .border(1.dp, accent.copy(alpha = 0.25f), RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, contentDescription = label, tint = accent, modifier = Modifier.size(24.dp))
    }
}

// ==================== PAGE 3: PROFESSIONAL RECORDINGS LIBRARY ====================
private data class RecordingsViewSnapshot(
    val ready: Boolean = false,
    val isFiltering: Boolean = false,
    val lastFilterKey: String = "",
    val filteredItems: List<RecordingItem> = emptyList(),
    val pagedItems: List<RecordingItem> = emptyList(),
    val daySections: List<DayRecordingSection> = emptyList()
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun RecordingsPage(
    cfg: ServerConfig,
    recordings: List<RecordingItem>,
    faces: List<FaceItem> = emptyList(),
    nowEpochSec: Long = System.currentTimeMillis() / 1000L,
    topPad: Dp,
    bottomPad: Dp,
    dockPromptClearance: Dp = 88.dp,
    navOnTop: Boolean = false,
    initialFilter: String? = null,
    onConsumeInitialFilter: () -> Unit = {},
    loadingState: AppLoadingState = AppLoadingState(true, true, true, false),
    requestedCategoryFilter: String? = null,
    onConsumeRequestedCategoryFilter: () -> Unit = {},
    onRefresh: () -> Unit,
    onPreview: (MediaPreviewRequest) -> Unit,
    onOpenPersonProfile: (String) -> Unit = {},
    onToast: (String) -> Unit = {}
) {
    val p = LocalAppPalette.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val gridState = rememberLazyGridState()
    val facesById = remember(faces) { faces.associateBy { it.id } }

    var kindFilter by remember { mutableStateOf(initialFilter ?: "all") }
    var dateRange by remember { mutableStateOf(DateRangeFilter.ALL) }
    var selectedDayKey by remember { mutableStateOf<String?>(null) }
    var timeOfDay by remember { mutableStateOf(TimeOfDayFilter.ALL) }
    var sortMode by remember { mutableStateOf(RecordingsSort.NEWEST) }
    var groupByDay by remember { mutableStateOf(true) }
    var searchQuery by remember { mutableStateOf("") }
    val showCalendarDialogState = remember { mutableStateOf(false) }
    val filtersExpandedState = remember { mutableStateOf(false) }

    // Progressive lazy window: renders 12 items initially (6 rows) and loads +12 seamlessly with bottom Shimmer
    var visibleLimit by remember { mutableIntStateOf(12) }

    // Multi-selection & single/batch action state (dialog holders never read .value in RecordingsPage -> 0 grid recompositions!)
    var selectionMode by remember { mutableStateOf(false) }
    var selectedUrls by remember { mutableStateOf<Set<String>>(emptySet()) }
    var busyActionText by remember { mutableStateOf<String?>(null) }
    val pendingDeleteItemsState = remember { mutableStateOf<List<RecordingItem>>(emptyList()) }
    val renamingItemState = remember { mutableStateOf<RecordingItem?>(null) }
    val detailsItemState = remember { mutableStateOf<RecordingItem?>(null) }
    val correctPersonRecState = remember { mutableStateOf<RecordingItem?>(null) }

    LaunchedEffect(initialFilter) {
        if (initialFilter != null) {
            kindFilter = initialFilter
            onConsumeInitialFilter()
        }
    }

    // Prune stale URLs from selection whenever recordings refresh
    LaunchedEffect(recordings) {
        val valid = recordings.map { it.url }.toHashSet()
        val pruned = selectedUrls.filter { it in valid }.toSet()
        if (pruned.size != selectedUrls.size) selectedUrls = pruned
    }

    // Reset lazy pagination window when filters/sort change
    LaunchedEffect(kindFilter, dateRange, selectedDayKey, timeOfDay, searchQuery, sortMode) {
        visibleLimit = 12
    }

    var debouncedQuery by remember { mutableStateOf(searchQuery) }
    LaunchedEffect(searchQuery) {
        if (searchQuery.isBlank()) {
            debouncedQuery = ""
        } else {
            delay(180L)
            debouncedQuery = searchQuery
        }
    }
    val filterTimeKey = remember(nowEpochSec, dateRange) {
        if (dateRange == DateRangeFilter.ALL) 0L else (nowEpochSec / 3600L) * 3600L
    }

    val totalPhotos = remember(recordings) { recordings.count { it.kind != "video" } }
    val totalVideos = remember(recordings) { recordings.count { it.kind == "video" } }
    val initialRecSig = remember { TabViewSnapshotCache.recSignature(recordings) }
    var dayCounts by remember {
        val cached = if (TabViewSnapshotCache.recDayCountsSig == initialRecSig) TabViewSnapshotCache.recDayCounts else null
        mutableStateOf(cached ?: emptyMap())
    }
    LaunchedEffect(recordings) {
        val sig = TabViewSnapshotCache.recSignature(recordings)
        if (TabViewSnapshotCache.recDayCountsSig == sig && TabViewSnapshotCache.recDayCounts != null) {
            dayCounts = TabViewSnapshotCache.recDayCounts!!
            return@LaunchedEffect
        }
        val computedCounts = withContext(Dispatchers.Default) { RecordingsEngine.countByDay(recordings) }
        TabViewSnapshotCache.recDayCountsSig = sig
        TabViewSnapshotCache.recDayCounts = computedCounts
        dayCounts = computedCounts
    }

    // Seed Frame-0 snapshot synchronously when local data is already hydrated (eliminates 50-node skeleton flash on tab re-entry!)
    val initialRecView = remember {
        val initFilter = initialFilter ?: "all"
        val defaultKey = "$initFilter|${DateRangeFilter.ALL}|null|${TimeOfDayFilter.ALL}||${RecordingsSort.NEWEST}|0"
        val cached = if (TabViewSnapshotCache.recSig == initialRecSig &&
            TabViewSnapshotCache.recFilterKey == defaultKey
        ) TabViewSnapshotCache.recView else null
        when {
            cached != null -> cached
            loadingState.initialLocalLoaded && initFilter == "all" -> {
                val paged = recordings.take(12)
                val secs = RecordingsEngine.groupByDay(paged, nowEpochSec)
                RecordingsViewSnapshot(
                    ready = true,
                    isFiltering = false,
                    lastFilterKey = defaultKey,
                    filteredItems = recordings,
                    pagedItems = paged,
                    daySections = secs
                )
            }
            else -> RecordingsViewSnapshot()
        }
    }

    // 1) Off-thread Filter + Sort + Stats ONLY when source/filters change (ZERO re-sorting on scroll pagination!)
    var recFilterReady by remember { mutableStateOf(initialRecView.ready) }
    var recIsFiltering by remember { mutableStateOf(false) }
    var recLastFilterKey by remember { mutableStateOf(initialRecView.lastFilterKey) }
    var recFilteredBundle by remember { mutableStateOf(initialRecView) }
    LaunchedEffect(recordings, kindFilter, dateRange, selectedDayKey, timeOfDay, debouncedQuery, sortMode, filterTimeKey) {
        val nextKey = "$kindFilter|$dateRange|$selectedDayKey|$timeOfDay|$debouncedQuery|$sortMode|$filterTimeKey"
        val curSig = TabViewSnapshotCache.recSignature(recordings)
        if (TabViewSnapshotCache.recSig == curSig &&
            TabViewSnapshotCache.recFilterKey == nextKey &&
            TabViewSnapshotCache.recView != null
        ) {
            recFilteredBundle = TabViewSnapshotCache.recView!!
            recLastFilterKey = nextKey
            recIsFiltering = false
            recFilterReady = true
            return@LaunchedEffect
        }
        if (recFilterReady && recLastFilterKey != nextKey && recordings.size > 24) {
            recIsFiltering = true
        }
        val snapNow = if (filterTimeKey == 0L) nowEpochSec else filterTimeKey
        val bundle = withContext(Dispatchers.Default) {
            val filtered = RecordingsEngine.filterAndSort(
                recordings, kindFilter, dateRange, selectedDayKey, timeOfDay, debouncedQuery, sortMode, snapNow
            )
            RecordingsViewSnapshot(
                ready = true,
                isFiltering = false,
                lastFilterKey = nextKey,
                filteredItems = filtered
            )
        }
        recFilteredBundle = bundle
        recLastFilterKey = nextKey
        recIsFiltering = false
        recFilterReady = true
    }

    // 2) Fast O(k) Off-thread Pagination + Day Grouping slice when visibleLimit or groupByDay changes
    var recViewState by remember { mutableStateOf(initialRecView) }
    LaunchedEffect(recFilteredBundle, visibleLimit, groupByDay, recFilterReady) {
        if (!recFilterReady) return@LaunchedEffect
        val curSig = TabViewSnapshotCache.recSignature(recordings)
        if (groupByDay && visibleLimit == 12 &&
            TabViewSnapshotCache.recSig == curSig &&
            TabViewSnapshotCache.recFilterKey == recLastFilterKey &&
            TabViewSnapshotCache.recView != null
        ) {
            recViewState = TabViewSnapshotCache.recView!!
            return@LaunchedEffect
        }
        val snapNow = if (filterTimeKey == 0L) nowEpochSec else filterTimeKey
        val computed = withContext(Dispatchers.Default) {
            val paged = recFilteredBundle.filteredItems.take(visibleLimit)
            val sections = if (groupByDay) RecordingsEngine.groupByDay(paged, snapNow) else emptyList()
            recFilteredBundle.copy(
                ready = true,
                isFiltering = false,
                pagedItems = paged,
                daySections = sections
            )
        }
        if (groupByDay && visibleLimit == 12) {
            TabViewSnapshotCache.recSig = curSig
            TabViewSnapshotCache.recFilterKey = recLastFilterKey
            TabViewSnapshotCache.recView = computed
        }
        recViewState = computed
    }

    val filteredItems = recViewState.filteredItems
    val pagedItems = recViewState.pagedItems
    val daySections = recViewState.daySections

    // Automatic incremental infinite-scroll load-more with bottom RTL Shimmer placeholders (+12 per batch, cancellation-safe!)
    val shouldLoadMore by remember(filteredItems.size, visibleLimit, recViewState.ready) {
        derivedStateOf {
            val totalLoaded = gridState.layoutInfo.totalItemsCount
            val lastVisible = gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            recViewState.ready && filteredItems.size > visibleLimit && totalLoaded > 0 && lastVisible >= totalLoaded - 4
        }
    }
    LaunchedEffect(shouldLoadMore, visibleLimit, filteredItems.size) {
        if (!shouldLoadMore) return@LaunchedEffect
        delay(85L) // Gives bottom LoadMoreSkeletonFooter 1 smooth shimmer beat before inserting next 12 cards
        val next = (visibleLimit + 12).coerceAtMost(filteredItems.size)
        if (next > visibleLimit) visibleLimit = next
    }

    val showJumpTop by remember {
        derivedStateOf { gridState.firstVisibleItemIndex >= 4 }
    }

    val selectedItemsList = remember(filteredItems, recordings, selectedUrls) {
        if (selectedUrls.isEmpty()) emptyList()
        else {
            val byUrl = recordings.associateBy { it.url }
            selectedUrls.mapNotNull { byUrl[it] }
        }
    }
    val allFilteredSelected = remember(filteredItems, selectedUrls) {
        selectedUrls.isNotEmpty() && filteredItems.isNotEmpty() && filteredItems.all { it.url in selectedUrls }
    }
    val advancedFilterCount = LibraryFilterPolicy.countRecordingsAdvancedFilters(
        dateRange = dateRange,
        timeOfDay = timeOfDay,
        sortMode = sortMode,
        groupByDay = groupByDay
    )
    val hasActiveFilters = LibraryFilterPolicy.hasAnyRecordingsFilter(
        kindFilter = kindFilter,
        dateRange = dateRange,
        selectedDayKey = selectedDayKey,
        timeOfDay = timeOfDay,
        searchQuery = searchQuery,
        sortMode = sortMode,
        groupByDay = groupByDay
    )
    val activeSecondaryChips = remember(dateRange, selectedDayKey, timeOfDay, sortMode, groupByDay, filterTimeKey) {
        LibraryFilterPolicy.buildRecordingsActiveSecondaryChips(
            dateRange = dateRange,
            selectedDayKey = selectedDayKey,
            timeOfDay = timeOfDay,
            sortMode = sortMode,
            groupByDay = groupByDay,
            nowEpochSec = if (filterTimeKey == 0L) nowEpochSec else filterTimeKey
        )
    }

    fun resetAllRecordingsFilters() {
        kindFilter = "all"
        dateRange = DateRangeFilter.ALL
        selectedDayKey = null
        timeOfDay = TimeOfDayFilter.ALL
        searchQuery = ""
        sortMode = RecordingsSort.NEWEST
        groupByDay = true
    }

    fun toggleSelectUrl(url: String) {
        selectedUrls = if (url in selectedUrls) selectedUrls - url else selectedUrls + url
    }

    fun exitSelectionMode() {
        selectionMode = false
        selectedUrls = emptySet()
    }

    fun startRename(item: RecordingItem) {
        renamingItemState.value = item
    }

    fun runExport(items: List<RecordingItem>) {
        if (items.isEmpty() || busyActionText != null) return
        busyActionText = "جاري حفظ ${items.size} في المعرض..."
        scope.launch {
            try {
                if (items.size == 1) {
                    val item = items.first()
                    val (_, msg) = DoorRepository.exportMediaToGallery(ctx, cfg, item.url, item.kind == "video")
                    onToast(msg)
                } else {
                    val (okCount, failCount) = DoorRepository.exportMediaBatchToGallery(ctx, cfg, items)
                    onToast(
                        if (failCount == 0) "تم حفظ $okCount عنصر في معرض الهاتف بنجاح"
                        else "تم حفظ $okCount عنصر وتعذر $failCount"
                    )
                }
            } finally {
                busyActionText = null
            }
        }
    }

    fun runShare(items: List<RecordingItem>) {
        if (items.isEmpty() || busyActionText != null) return
        busyActionText = "جاري تجهيز المشاركة..."
        scope.launch {
            try {
                val uris = DoorRepository.prepareShareUris(ctx, cfg, items)
                val allVids = items.all { it.kind == "video" }
                val allPhotos = items.all { it.kind != "video" }
                if (!launchMediaShareSheet(ctx, uris, allVids, allPhotos)) {
                    onToast("تعذر تجهيز الملفات للمشاركة")
                }
            } finally {
                busyActionText = null
            }
        }
    }

    val selectionDockBottom = if (navOnTop) 14.dp else dockPromptClearance
    val effectiveGridBottomPad = if (selectionMode) (selectionDockBottom + 144.dp).coerceAtLeast(bottomPad) else bottomPad

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 14.dp, end = 14.dp, top = (topPad - 2.dp).coerceAtLeast(4.dp)),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val showRecSkeleton = !recViewState.ready || recIsFiltering || ((!loadingState.initialLocalLoaded || loadingState.isManualRefreshing) && recordings.isEmpty())

            // Busy progress banner (for batch export / share / delete — RTL shimmer sweep, zero spinner)
            if (busyActionText != null) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = p.accentEmerald.copy(alpha = 0.12f),
                    border = BorderStroke(1.dp, p.accentEmerald.copy(alpha = 0.4f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .rtlButtonShimmer(busy = true, shape = RoundedCornerShape(10.dp), highlightAlpha = 0.24f)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(AppIcons.Activity, contentDescription = null, tint = p.accentEmerald, modifier = Modifier.size(14.dp))
                        Text(busyActionText!!, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = p.accentEmerald)
                    }
                }
            }

            // 1) UNIFIED COMPACT SEARCH + ADVANCED FILTERS + CALENDAR + MULTI-SELECT BAR (identical architecture to EventsPage!)
            val calendarActive = dateRange == DateRangeFilter.SPECIFIC_DAY && !selectedDayKey.isNullOrBlank()
            LibraryCompactToolbar(
                query = searchQuery,
                onQueryChange = { searchQuery = it },
                placeholder = "بحث في التسجيلات...",
                filtersExpandedProvider = remember { { filtersExpandedState.value } },
                advancedFilterCount = advancedFilterCount,
                onToggleFilters = { filtersExpandedState.value = !filtersExpandedState.value },
                calendarActive = calendarActive,
                calendarBadge = if (calendarActive) RecordingsEngine.formatShortDayBadge(selectedDayKey!!, nowEpochSec) else "التقويم",
                onOpenCalendar = { showCalendarDialogState.value = true },
                showSelectionToggle = filteredItems.isNotEmpty() || selectionMode,
                selectionMode = selectionMode,
                onToggleSelection = {
                    if (selectionMode) exitSelectionMode() else selectionMode = true
                }
            )

            // 2) SINGLE PRIMARY QUICK FILTER ROW (+ inline dismissible badges surfaced first when active — zero 2nd row!)
            // Clamp Material3 minimum interactive size on this compact filter strip to eliminate ~14dp dead vertical whitespace above the grid.
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 34.dp) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Active secondary filter indicators surfaced first so they are immediately visible & 1-tap dismissible!
                activeSecondaryChips.forEach { chip ->
                    LibraryActiveSecondaryChip(
                        chip = chip,
                        onDismiss = {
                            when (chip.kind) {
                                SecondaryFilterKind.SPECIFIC_DAY -> {
                                    selectedDayKey = null
                                    dateRange = DateRangeFilter.ALL
                                }
                                SecondaryFilterKind.DATE_RANGE -> {
                                    dateRange = DateRangeFilter.ALL
                                    selectedDayKey = null
                                }
                                SecondaryFilterKind.TIME_OF_DAY -> timeOfDay = TimeOfDayFilter.ALL
                                SecondaryFilterKind.SORT -> sortMode = RecordingsSort.NEWEST
                                SecondaryFilterKind.FLAT_LIST -> groupByDay = true
                            }
                        }
                    )
                }

                listOf(
                    Triple("all", "الكل (${recordings.size})", null),
                    Triple("video", "فيديو ($totalVideos)", AppIcons.Video),
                    Triple("photo", "صور ($totalPhotos)", AppIcons.Image)
                ).forEach { (k, lbl, ic) ->
                    val active = kindFilter == k
                    Surface(
                        onClick = { kindFilter = k },
                        shape = RoundedCornerShape(999.dp),
                        color = if (active) p.activePill else p.surface,
                        border = BorderStroke(1.dp, if (active) Color.Transparent else p.border),
                        modifier = Modifier.heightIn(min = 34.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            if (ic != null) {
                                Icon(
                                    imageVector = ic,
                                    contentDescription = null,
                                    tint = if (active) p.activePillText else if (k == "video") p.accentEmerald else p.accentBlue,
                                    modifier = Modifier.size(13.dp)
                                )
                            }
                            Text(
                                text = lbl,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (active) p.activePillText else p.textMuted,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
            }

            // 3+4) FIXED-HEIGHT RECORDINGS GRID + GPU-OVERLAY CONCENTRIC FILTER TRAY (0 grid re-measures on tray open/close!)
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            SkeletonTransition(
                isLoading = showRecSkeleton,
                modifier = Modifier.fillMaxSize(),
                skeleton = {
                    RecordingsGridSkeleton(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(top = 0.dp, bottom = effectiveGridBottomPad)
                    )
                }
            ) {
                if (filteredItems.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxSize().padding(bottom = effectiveGridBottomPad),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(AppIcons.Film, contentDescription = null, tint = p.textSubtle, modifier = Modifier.size(34.dp))
                            Text(
                                text = if (hasActiveFilters) "لا توجد لقطات مطابقة لخيارات البحث أو التاريخ" else "لا توجد تسجيلات أو لقطات محفوظة بعد",
                                color = p.textMuted,
                                fontSize = 13.sp,
                                textAlign = TextAlign.Center
                            )
                            if (hasActiveFilters) {
                                OutlinedButton(
                                    onClick = ::resetAllRecordingsFilters,
                                    shape = RoundedCornerShape(999.dp)
                                ) {
                                    Text("إعادة ضبط الفلاتر", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = p.textMain)
                                }
                            }
                        }
                    }
                } else {
                    val recScrollBusyProvider = remember(gridState) { { gridState.isScrollInProgress } }
                    CompositionLocalProvider(LocalScrollBusyProvider provides recScrollBusyProvider) {
                        LazyVerticalGrid(
                            state = gridState,
                            columns = GridCells.Fixed(2),
                            contentPadding = PaddingValues(top = 0.dp, bottom = effectiveGridBottomPad),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(9.dp),
                            modifier = Modifier.fillMaxSize().imePadding()
                        ) {
                            if (groupByDay) {
                                daySections.forEachIndexed { secIdx, section ->
                                    item(
                                        key = "day_hdr_${section.dayKey}",
                                        span = { GridItemSpan(maxLineSpan) },
                                        contentType = "rec_day_header"
                                    ) {
                                        val allInDaySelected = selectionMode && selectedUrls.isNotEmpty() && section.items.isNotEmpty() && section.items.all { it.url in selectedUrls }
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(top = if (secIdx == 0) 0.dp else 6.dp, bottom = 0.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                                            ) {
                                                Icon(AppIcons.Calendar, contentDescription = null, tint = p.accentEmerald, modifier = Modifier.size(14.dp))
                                                Text(
                                                    text = section.arabicTitle,
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = p.textMain
                                                )
                                                Surface(
                                                    shape = RoundedCornerShape(999.dp),
                                                    color = p.surface2,
                                                    border = BorderStroke(1.dp, p.border)
                                                ) {
                                                    Text(
                                                        text = "${section.items.size}",
                                                        fontSize = 10.sp,
                                                        fontWeight = FontWeight.Bold,
                                                        color = p.textMuted,
                                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 1.dp)
                                                    )
                                                }
                                            }
                                            if (selectionMode) {
                                                Surface(
                                                    onClick = {
                                                        val urls = section.items.map { it.url }.toSet()
                                                        selectedUrls = if (allInDaySelected) selectedUrls - urls else selectedUrls + urls
                                                    },
                                                    shape = RoundedCornerShape(999.dp),
                                                    color = if (allInDaySelected) p.accentEmerald.copy(alpha = 0.16f) else p.surface,
                                                    border = BorderStroke(1.dp, if (allInDaySelected) p.accentEmerald else p.border)
                                                ) {
                                                    Text(
                                                        text = if (allInDaySelected) "إلغاء اليوم" else "تحديد اليوم",
                                                        fontSize = 10.sp,
                                                        fontWeight = FontWeight.Bold,
                                                        color = if (allInDaySelected) p.accentEmerald else p.textMuted,
                                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                                    )
                                                }
                                            }
                                        }
                                    }

                                    items(
                                        items = section.items,
                                        key = { it.url },
                                        contentType = { if (it.kind == "video") "rec_video_card" else "rec_photo_card" }
                                    ) { rec ->
                                        val linkedFace = rec.faceId?.let { facesById[it] }
                                        RecordingGridCard(
                                            cfg = cfg,
                                            rec = rec,
                                            linkedFace = linkedFace,
                                            nowEpochSec = nowEpochSec,
                                            selectionMode = selectionMode,
                                            selected = rec.url in selectedUrls,
                                            onTap = {
                                                if (selectionMode) {
                                                    toggleSelectUrl(rec.url)
                                                } else {
                                                    val lbl = RecordingsEngine.displayTitleFor(rec, linkedFace?.name)
                                                    val ep = TimeFormatters.resolveEpochSec(rec.modifiedUnix, rec.modifiedAt)
                                                    val full12 = TimeFormatters.format12HourFull(rec.modifiedAt, ep)
                                                    onPreview(MediaPreviewRequest("$lbl — $full12", rec.url, rec.kind))
                                                }
                                            },
                                            onLongPress = {
                                                if (!selectionMode) selectionMode = true
                                                toggleSelectUrl(rec.url)
                                            },
                                            onOpenPersonProfile = (linkedFace?.id ?: rec.faceId)?.takeIf { it.isNotBlank() }?.let { fid ->
                                                { onOpenPersonProfile(fid) }
                                            },
                                            onCorrectPerson = if (DoorRepository.usesDirectCloud(cfg)) {
                                                { correctPersonRecState.value = rec }
                                            } else null,
                                            onRename = { startRename(rec) },
                                            onExport = { runExport(listOf(rec)) },
                                            onShare = { runShare(listOf(rec)) },
                                            onDetails = { detailsItemState.value = rec },
                                            onDelete = { pendingDeleteItemsState.value = listOf(rec) }
                                        )
                                    }
                                }
                            } else {
                                items(
                                    items = pagedItems,
                                    key = { it.url },
                                    contentType = { if (it.kind == "video") "rec_video_card" else "rec_photo_card" }
                                ) { rec ->
                                    val linkedFace = rec.faceId?.let { facesById[it] }
                                    RecordingGridCard(
                                        cfg = cfg,
                                        rec = rec,
                                        linkedFace = linkedFace,
                                        nowEpochSec = nowEpochSec,
                                        selectionMode = selectionMode,
                                        selected = rec.url in selectedUrls,
                                        onTap = {
                                            if (selectionMode) {
                                                toggleSelectUrl(rec.url)
                                            } else {
                                                val lbl = RecordingsEngine.displayTitleFor(rec, linkedFace?.name)
                                                val ep = TimeFormatters.resolveEpochSec(rec.modifiedUnix, rec.modifiedAt)
                                                val full12 = TimeFormatters.format12HourFull(rec.modifiedAt, ep)
                                                onPreview(MediaPreviewRequest("$lbl — $full12", rec.url, rec.kind))
                                            }
                                        },
                                        onLongPress = {
                                            if (!selectionMode) selectionMode = true
                                            toggleSelectUrl(rec.url)
                                        },
                                        onOpenPersonProfile = (linkedFace?.id ?: rec.faceId)?.takeIf { it.isNotBlank() }?.let { fid ->
                                            { onOpenPersonProfile(fid) }
                                        },
                                        onCorrectPerson = if (DoorRepository.usesDirectCloud(cfg)) {
                                            { correctPersonRecState.value = rec }
                                        } else null,
                                        onRename = { startRename(rec) },
                                        onExport = { runExport(listOf(rec)) },
                                        onShare = { runShare(listOf(rec)) },
                                        onDetails = { detailsItemState.value = rec },
                                        onDelete = { pendingDeleteItemsState.value = listOf(rec) }
                                    )
                                }
                            }

                            // Incremental scroll bottom RTL Shimmer placeholder (auto-loads next +12 batch on scroll!)
                            if (filteredItems.size > visibleLimit) {
                                item(
                                    key = "rec_load_more_shimmer",
                                    span = { GridItemSpan(maxLineSpan) },
                                    contentType = "rec_load_more_shimmer"
                                ) {
                                    LoadMoreSkeletonFooter(mode = LoadMoreSkeletonMode.GRID_MEDIA)
                                }
                            }
                        }
                    }
                }
            }
            LibraryAdvancedFilterTray(
                expandedProvider = remember { { filtersExpandedState.value } },
                sortOptions = RECORDINGS_SORT_OPTIONS,
                selectedSort = sortMode,
                onSelectSort = { sortMode = it },
                dateRange = dateRange,
                onSelectDateRange = { range ->
                    dateRange = range
                    selectedDayKey = null
                },
                timeOfDay = timeOfDay,
                onSelectTimeOfDay = { timeOfDay = it },
                groupByDay = groupByDay,
                onToggleGroupByDay = { groupByDay = it },
                hasAnyActiveFilter = hasActiveFilters,
                onResetAll = ::resetAllRecordingsFilters,
                onDismiss = { filtersExpandedState.value = false },
                modifier = Modifier.zIndex(4f)
            )
            }
        }

        // Quick Jump-to-Top Floating Button when scrolled down (automatically clears above FloatingSelectionDock!)
        if (showJumpTop) {
            val motionScheme = MaterialTheme.motionScheme
            val fabBottom = if (selectionMode) selectionDockBottom + 138.dp else bottomPad + 6.dp
            Surface(
                onClick = { scope.launch { AppMotion.scrollToIndex(gridState, 0, motionScheme) } },
                shape = CircleShape,
                color = p.activePill,
                shadowElevation = 6.dp,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 16.dp, bottom = fabBottom)
                    .size(40.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(AppIcons.ArrowUp, contentDescription = "العودة للأعلى", tint = p.activePillText, modifier = Modifier.size(18.dp))
                }
            }
        }

        // Bottom Floating Multi-Select Action Bar directly above FloatingNavDock!
        FloatingSelectionDock(
            visible = selectionMode,
            selectedCount = selectedUrls.size,
            totalCount = filteredItems.size,
            allSelected = allFilteredSelected,
            bottomClearance = selectionDockBottom,
            onToggleSelectAll = {
                selectedUrls = if (allFilteredSelected) emptySet()
                else filteredItems.map { it.url }.toSet()
            },
            onExit = { exitSelectionMode() },
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            val isRecBusy = busyActionText != null
            val canRename = selectedItemsList.size == 1 && !isRecBusy
            val hasSel = selectedItemsList.isNotEmpty() && !isRecBusy
            SelectionActionChip(
                icon = AppIcons.Edit,
                label = "تسمية",
                enabled = canRename,
                tint = p.textMain,
                onClick = { selectedItemsList.firstOrNull()?.let { startRename(it) } },
                modifier = Modifier.weight(1f)
            )
            SelectionActionChip(
                icon = AppIcons.Save,
                label = "للمعرض",
                enabled = hasSel,
                busy = isRecBusy && busyActionText?.contains("المعرض") == true,
                tint = p.accentEmerald,
                onClick = { runExport(selectedItemsList) },
                modifier = Modifier.weight(1f)
            )
            SelectionActionChip(
                icon = AppIcons.Share,
                label = "مشاركة",
                enabled = hasSel,
                busy = isRecBusy && busyActionText?.contains("المشاركة") == true,
                tint = p.accentBlue,
                onClick = { runShare(selectedItemsList) },
                modifier = Modifier.weight(1f)
            )
            SelectionActionChip(
                icon = AppIcons.Trash,
                label = "حذف (${selectedItemsList.size})",
                enabled = hasSel,
                busy = isRecBusy && busyActionText?.contains("حذف") == true,
                tint = p.dangerRed,
                danger = true,
                onClick = { pendingDeleteItemsState.value = selectedItemsList },
                modifier = Modifier.weight(1.15f)
            )
        }
    }

    // Isolated DialogOverlayScope: opening/closing Calendar, Rename, Delete, Details, or Correct NEVER recomposes RecordingsPage!
    DialogOverlayScope {
    // ==================== ARABIC MONTHLY CALENDAR DIALOG ====================
    if (showCalendarDialogState.value) {
        ArabicMonthCalendarDialog(
            dayCounts = dayCounts,
            selectedDayKey = selectedDayKey,
            nowEpochSec = nowEpochSec,
            isLoading = !loadingState.initialLocalLoaded && recordings.isEmpty(),
            onSelectDay = { key ->
                selectedDayKey = key
                dateRange = DateRangeFilter.SPECIFIC_DAY
                showCalendarDialogState.value = false
            },
            onClearDay = {
                selectedDayKey = null
                dateRange = DateRangeFilter.ALL
                showCalendarDialogState.value = false
            },
            onDismiss = { showCalendarDialogState.value = false }
        )
    }

    // ==================== ISOLATED RENAME DIALOG (0 grid recompositions while typing!) ====================
    renamingItemState.value?.let { target ->
        RecordingRenameDialog(
            target = target,
            linkedPersonName = target.faceId?.let { facesById[it]?.name },
            onDismiss = { renamingItemState.value = null },
            onToast = onToast,
            onRenamed = {
                renamingItemState.value = null
                onRefresh()
            }
        )
    }

    // ==================== SAFETY CONFIRMATION DIALOG BEFORE DELETE ====================
    val pendingDelRecs = pendingDeleteItemsState.value
    if (pendingDelRecs.isNotEmpty()) {
        val targets = pendingDelRecs
        val isBatch = targets.size > 1
        val vCount = targets.count { it.kind == "video" }
        val pCount = targets.size - vCount
        val bodyMsg = if (isBatch) {
            "هل أنت متأكد من حذف ${targets.size} عناصر نهائياً ($vCount فيديو و $pCount صورة)؟\nلا يمكن التراجع عن هذا الإجراء بعد التنفيذ."
        } else {
            val firstTarget = targets.first()
            val lbl = RecordingsEngine.displayTitleFor(firstTarget, firstTarget.faceId?.let { facesById[it]?.name })
            "هل أنت متأكد من حذف «$lbl» نهائياً؟\nلا يمكن التراجع عن هذا الإجراء بعد التنفيذ."
        }
        var deletingRecNow by remember(targets) { mutableStateOf(false) }
        SmartActionDialog(
            title = if (isBatch) "تأكيد حذف ${targets.size} عناصر" else "تأكيد الحذف النهائي",
            icon = AppIcons.ShieldAlert,
            isDanger = true,
            confirmBusy = deletingRecNow,
            bodyText = bodyMsg,
            onDismiss = { if (!deletingRecNow) pendingDeleteItemsState.value = emptyList() },
            confirmLabel = if (deletingRecNow) "جاري الحذف..." else if (isBatch) "نعم، احذف الكل" else "نعم، احذف",
            onConfirm = {
                if (deletingRecNow) return@SmartActionDialog
                deletingRecNow = true
                busyActionText = "جاري حذف ${targets.size}..."
                scope.launch {
                    try {
                        val (okCnt, failCnt) = DoorRepository.deleteMediaBatch(ctx, cfg, targets.map { it.url })
                        if (selectionMode) {
                            selectedUrls = selectedUrls - targets.map { it.url }.toSet()
                            if (selectedUrls.isEmpty()) selectionMode = false
                        }
                        onToast(
                            when {
                                failCnt == 0 && okCnt == 1 -> "تم حذف الملف بنجاح"
                                failCnt == 0 -> "تم حذف $okCnt عنصر بنجاح"
                                else -> "تم حذف $okCnt وتعذر حذف $failCnt"
                            }
                        )
                        pendingDeleteItemsState.value = emptyList()
                        onRefresh()
                    } finally {
                        deletingRecNow = false
                        busyActionText = null
                    }
                }
            }
        )
    }

    // ==================== FILE DETAILS DIALOG ====================
    detailsItemState.value?.let { item ->
        val ep = TimeFormatters.resolveEpochSec(item.modifiedUnix, item.modifiedAt)
        val full12 = TimeFormatters.format12HourFull(item.modifiedAt, ep)
        val relAr = TimeFormatters.formatArabicRelativeTime(ep, nowEpochSec)
        val isVid = item.kind == "video"
        SmartActionDialog(
            title = "تفاصيل اللقطة",
            icon = if (isVid) AppIcons.Video else AppIcons.Image,
            iconTint = if (isVid) p.accentEmerald else p.accentBlue,
            onDismiss = { detailsItemState.value = null },
            confirmLabel = "إغلاق",
            dismissLabel = null,
            onConfirm = { detailsItemState.value = null }
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                DetailKvRow("الاسم:", RecordingsEngine.displayTitleFor(item, item.faceId?.let { facesById[it]?.name }))
                DetailKvRow("النوع:", if (isVid) "مقطع فيديو" else "لقطة صورة")
                DetailKvRow("التوقيت:", full12)
                DetailKvRow("منذ:", relAr)
                DetailKvRow("الحجم:", RecordingsEngine.formatSize(item.sizeBytes))
                DetailKvRow("اسم الملف:", item.filename)
                DetailKvRow("مكان الحفظ:", if (DoorRepository.usesDirectCloud(cfg)) "على الهاتف" else "على الكمبيوتر")
            }
        }
    }

    // Unified Active Correction Learning Dialog from RecordingsPage DropdownMenu
    correctPersonRecState.value?.let { targetRec ->
        val curFace = targetRec.faceId?.let { facesById[it] }
        val isVid = targetRec.kind == "video"
        CorrectPersonAttributionDialog(
            cfg = cfg,
            faces = faces,
            previewUrl = targetRec.url,
            previewIsVideo = isVid,
            currentFaceId = curFace?.id ?: targetRec.faceId,
            currentPersonName = curFace?.name ?: targetRec.personName,
            currentAvatarUrl = curFace?.imageUrl?.takeIf { it.isNotBlank() } ?: targetRec.faceImageUrl,
            eventId = null,
            snapshotUrl = if (!isVid) targetRec.url else null,
            videoUrl = if (isVid) targetRec.url else null,
            onDismiss = { correctPersonRecState.value = null },
            onCorrected = { res ->
                correctPersonRecState.value = null
                onToast(res.message)
                onRefresh()
            },
            onError = { msg -> onToast(msg) }
        )
    }
    }
}

@Composable
private fun DetailKvRow(label: String, value: String) {
    val p = LocalAppPalette.current
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = p.textMuted)
        Spacer(Modifier.width(8.dp))
        Text(value, fontSize = 11.5.sp, color = p.textMain, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.End)
    }
}

@Composable
private fun SelectionActionChip(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    tint: Color,
    danger: Boolean = false,
    busy: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val p = LocalAppPalette.current
    val effTint = if (enabled || busy) tint else p.textSubtle.copy(alpha = 0.45f)
    Surface(
        onClick = { if (enabled && !busy) onClick() },
        shape = RoundedCornerShape(10.dp),
        color = when {
            !enabled && !busy -> p.surface2.copy(alpha = 0.55f)
            danger -> p.dangerRed.copy(alpha = 0.12f)
            else -> p.surface2
        },
        border = BorderStroke(
            1.dp,
            when {
                !enabled && !busy -> p.border.copy(alpha = 0.45f)
                danger -> p.dangerRed.copy(alpha = 0.45f)
                else -> p.border
            }
        ),
        modifier = modifier.rtlButtonShimmer(busy = busy, shape = RoundedCornerShape(10.dp))
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Icon(icon, contentDescription = label, tint = effTint, modifier = Modifier.size(15.dp))
            Text(label, fontSize = 10.sp, fontWeight = FontWeight.Bold, color = effTint, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RecordingGridCard(
    cfg: ServerConfig,
    rec: RecordingItem,
    linkedFace: FaceItem? = null,
    nowEpochSec: Long,
    selectionMode: Boolean,
    selected: Boolean,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
    onOpenPersonProfile: (() -> Unit)? = null,
    onCorrectPerson: (() -> Unit)? = null,
    onRename: () -> Unit,
    onExport: () -> Unit,
    onShare: () -> Unit,
    onDetails: () -> Unit,
    onDelete: () -> Unit
) {
    val p = LocalAppPalette.current
    val isVid = rec.kind == "video"
    val linkedName = linkedFace?.name
    val titleSpec = remember(rec.url, rec.customTitle, rec.filename, rec.kind, rec.personName, linkedName) {
        RecordingsEngine.resolveCardTitle(rec, linkedName)
    }
    val epochSec = remember(rec.modifiedUnix, rec.modifiedAt) { TimeFormatters.resolveEpochSec(rec.modifiedUnix, rec.modifiedAt) }
    val timePart = remember(rec.modifiedAt, epochSec) { TimeFormatters.format12HourShort(rec.modifiedAt, epochSec) }
    val relBucket = nowEpochSec / 60L
    val metaParts = remember(epochSec, relBucket, rec.sizeBytes) {
        RecordingsEngine.resolveCardMetaParts(
            relativeTimeAr = TimeFormatters.formatArabicRelativeTime(epochSec, nowEpochSec),
            sizeBytes = rec.sizeBytes
        )
    }
    val profileLinkAction = if (titleSpec.isPersonLink && !selectionMode) onOpenPersonProfile else null

    Surface(
        shape = RoundedCornerShape(15.dp),
        color = if (selected) (if (p.isDark) Color(0xFF13261F) else Color(0xFFECFDF5)) else p.surface,
        border = BorderStroke(
            width = if (selected) 2.dp else 1.dp,
            color = if (selected) p.accentEmerald else p.border
        ),
        shadowElevation = 0.dp,
        modifier = Modifier.combinedClickable(
            onClick = onTap,
            onLongClick = onLongPress
        )
    ) {
        Column {
            Box(modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
                MediaThumbnail(
                    cfg = cfg,
                    url = rec.url,
                    isVideo = isVid,
                    showVideoPlayOverlay = !selectionMode,
                    modifier = Modifier.fillMaxSize()
                )

                // Top-Start: Selection Checkbox (in select mode) OR Video badge ONLY for videos (photos stay 100% clean!)
                if (selectionMode) {
                    Surface(
                        shape = CircleShape,
                        color = if (selected) p.accentEmerald else Color.Black.copy(alpha = 0.55f),
                        border = BorderStroke(1.5.dp, if (selected) Color.White else Color.White.copy(alpha = 0.8f)),
                        modifier = Modifier.align(Alignment.TopStart).padding(6.dp).size(22.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            if (selected) {
                                Icon(AppIcons.Check, contentDescription = "محدد", tint = Color.White, modifier = Modifier.size(13.dp))
                            }
                        }
                    }
                } else if (isVid) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(6.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(p.accentEmerald.copy(alpha = 0.90f))
                            .padding(horizontal = 5.5.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(
                            imageVector = AppIcons.Video,
                            contentDescription = "فيديو",
                            tint = Color.White,
                            modifier = Modifier.size(11.dp)
                        )
                        Text(
                            text = "فيديو",
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                    }
                }

                // Top-End: Single lightweight 12-hour clock badge (bottom of thumbnail stays 100% unobstructed!)
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color.Black.copy(alpha = 0.64f))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = timePart,
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        style = TABULAR_NUM_STYLE
                    )
                }
            }

            Column(modifier = Modifier.padding(start = 8.dp, end = 6.dp, top = 6.dp, bottom = 7.dp)) {
                // Constant-height 32.dp title row so both grid columns stay 100% uniform across person/photo/video cards
                Row(
                    modifier = Modifier.fillMaxWidth().height(32.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    if (profileLinkAction != null) {
                        val chipShape = RoundedCornerShape(8.dp)
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .height(30.dp)
                                .clip(chipShape)
                                .background(p.accentEmerald.copy(alpha = if (p.isDark) 0.14f else 0.09f))
                                .border(0.8.dp, p.accentEmerald.copy(alpha = if (p.isDark) 0.32f else 0.24f), chipShape)
                                .clickable(
                                    role = Role.Button,
                                    onClickLabel = "فتح الملف الشخصي",
                                    onClick = profileLinkAction
                                )
                                .padding(horizontal = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = AppIcons.FaceScan,
                                contentDescription = null,
                                tint = p.accentEmerald,
                                modifier = Modifier.size(12.5.dp)
                            )
                            Text(
                                text = titleSpec.title,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.5.sp,
                                color = p.accentEmerald,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Icon(
                                imageVector = AppIcons.ChevronLeft,
                                contentDescription = null,
                                tint = p.accentEmerald.copy(alpha = 0.80f),
                                modifier = Modifier.size(11.5.dp)
                            )
                        }
                    } else {
                        val leadingIcon: Pair<ImageVector, Color>? = when {
                            titleSpec.isPersonLink -> AppIcons.FaceScan to p.accentEmerald
                            isVid -> AppIcons.Video to p.accentEmerald
                            titleSpec.title == "فتح الباب" -> AppIcons.LockOpen to p.accentBlue
                            titleSpec.title == "غلق الباب" -> AppIcons.Lock to p.accentBlue
                            titleSpec.title == "سلوك مشبوه" -> AppIcons.ShieldAlert to p.dangerRed
                            titleSpec.title == "شخص مجهول" -> AppIcons.FaceScan to p.warnAmber
                            else -> null
                        }
                        Row(
                            modifier = Modifier.weight(1f).height(30.dp).padding(start = 1.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            if (leadingIcon != null) {
                                Icon(
                                    imageVector = leadingIcon.first,
                                    contentDescription = null,
                                    tint = leadingIcon.second,
                                    modifier = Modifier.size(13.dp)
                                )
                            }
                            Text(
                                text = titleSpec.title,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.5.sp,
                                color = if (titleSpec.isPersonLink) p.accentEmerald else p.textMain,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    if (!selectionMode) {
                        RecordingCardOverflowMenu(
                            personName = linkedName?.takeIf { it.isNotBlank() } ?: rec.personName?.takeIf { it.isNotBlank() },
                            onOpenPersonProfile = onOpenPersonProfile,
                            onCorrectPerson = onCorrectPerson,
                            onRename = onRename,
                            onExport = onExport,
                            onShare = onShare,
                            onDetails = onDetails,
                            onDelete = onDelete
                        )
                    }
                }

                // Clean single-line bottom metadata: relative time + file size ("منذ ساعة • 34 KB") — zero repeated "صورة"
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 3.dp, start = 1.dp, end = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (metaParts.relativeTime.isNotEmpty()) {
                        Text(
                            text = metaParts.relativeTime,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                            color = p.textMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Text(
                            text = "•",
                            fontSize = 10.sp,
                            color = p.textSubtle
                        )
                    }
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Text(
                            text = metaParts.sizeLabel,
                            fontSize = 10.sp,
                            fontWeight = if (isVid) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (isVid) p.accentEmerald else p.textSubtle,
                            style = TABULAR_NUM_STYLE,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}

/** Narrow-scope overflow menu isolating `menuExpanded` so opening DropdownMenu NEVER recomposes RecordingGridCard or MediaThumbnail! */
@Composable
private fun RecordingCardOverflowMenu(
    personName: String?,
    onOpenPersonProfile: (() -> Unit)?,
    onCorrectPerson: (() -> Unit)?,
    onRename: () -> Unit,
    onExport: () -> Unit,
    onShare: () -> Unit,
    onDetails: () -> Unit,
    onDelete: () -> Unit
) {
    val p = LocalAppPalette.current
    var menuExpanded by remember { mutableStateOf(false) }
    val btnShape = RoundedCornerShape(9.dp)
    Box {
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(btnShape)
                .background(p.surface2.copy(alpha = if (p.isDark) 0.92f else 0.85f))
                .border(0.8.dp, p.border, btnShape)
                .clickable(
                    role = Role.Button,
                    onClickLabel = "خيارات",
                    onClick = { menuExpanded = true }
                )
                .semantics { contentDescription = "خيارات التسجيل" },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = AppIcons.MoreVertical,
                contentDescription = null,
                tint = p.textMain.copy(alpha = 0.85f),
                modifier = Modifier.size(16.dp)
            )
        }
        if (menuExpanded) {
            DropdownMenu(
                expanded = true,
                onDismissRequest = { menuExpanded = false },
                containerColor = p.surface
            ) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    Column {
                        if (onOpenPersonProfile != null && personName != null) {
                            DropdownMenuItem(
                                text = { Text("الملف الشخصي ($personName)", fontSize = 12.5.sp, fontWeight = FontWeight.Bold, color = p.accentEmerald) },
                                leadingIcon = { Icon(AppIcons.FaceScan, contentDescription = null, tint = p.accentEmerald, modifier = Modifier.size(16.dp)) },
                                onClick = { menuExpanded = false; onOpenPersonProfile() }
                            )
                        }
                        if (onCorrectPerson != null) {
                            DropdownMenuItem(
                                text = { Text("تصحيح الشخص", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = p.warnAmber) },
                                leadingIcon = { Icon(AppIcons.FaceScan, contentDescription = null, tint = p.warnAmber, modifier = Modifier.size(16.dp)) },
                                onClick = { menuExpanded = false; onCorrectPerson() }
                            )
                        }
                        if ((onOpenPersonProfile != null && personName != null) || onCorrectPerson != null) {
                            HorizontalDivider(color = p.border)
                        }
                        DropdownMenuItem(
                            text = { Text("إعادة تسمية", fontSize = 12.5.sp, color = p.textMain) },
                            leadingIcon = { Icon(AppIcons.Edit, contentDescription = null, tint = p.textMain, modifier = Modifier.size(16.dp)) },
                            onClick = { menuExpanded = false; onRename() }
                        )
                        DropdownMenuItem(
                            text = { Text("حفظ في المعرض", fontSize = 12.5.sp, color = p.textMain) },
                            leadingIcon = { Icon(AppIcons.Save, contentDescription = null, tint = p.accentEmerald, modifier = Modifier.size(16.dp)) },
                            onClick = { menuExpanded = false; onExport() }
                        )
                        DropdownMenuItem(
                            text = { Text("مشاركة", fontSize = 12.5.sp, color = p.textMain) },
                            leadingIcon = { Icon(AppIcons.Share, contentDescription = null, tint = p.accentBlue, modifier = Modifier.size(16.dp)) },
                            onClick = { menuExpanded = false; onShare() }
                        )
                        DropdownMenuItem(
                            text = { Text("تفاصيل الملف", fontSize = 12.5.sp, color = p.textMain) },
                            leadingIcon = { Icon(AppIcons.Info, contentDescription = null, tint = p.textMuted, modifier = Modifier.size(16.dp)) },
                            onClick = { menuExpanded = false; onDetails() }
                        )
                        HorizontalDivider(color = p.border)
                        DropdownMenuItem(
                            text = { Text("حذف", fontSize = 12.5.sp, fontWeight = FontWeight.Bold, color = p.dangerRed) },
                            leadingIcon = { Icon(AppIcons.Trash, contentDescription = null, tint = p.dangerRed, modifier = Modifier.size(16.dp)) },
                            onClick = { menuExpanded = false; onDelete() }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ArabicMonthCalendarDialog(
    dayCounts: Map<String, Int>,
    selectedDayKey: String?,
    nowEpochSec: Long,
    itemNoun: String = "لقطة",
    isLoading: Boolean = false,
    onSelectDay: (String) -> Unit,
    onClearDay: () -> Unit,
    onDismiss: () -> Unit
) {
    val p = LocalAppPalette.current
    val emptyPluralNoun = if (itemNoun == "حدث") "أحداث" else "لقطات"
    val initialCal = remember(selectedDayKey, nowEpochSec) {
        Calendar.getInstance().apply {
            if (selectedDayKey != null && selectedDayKey.length == 10) {
                val y = selectedDayKey.substring(0, 4).toIntOrNull()
                val m = selectedDayKey.substring(5, 7).toIntOrNull()
                if (y != null && m != null) {
                    set(Calendar.YEAR, y)
                    set(Calendar.MONTH, (m - 1).coerceIn(0, 11))
                    set(Calendar.DAY_OF_MONTH, 1)
                }
            } else {
                timeInMillis = nowEpochSec * 1000L
            }
        }
    }
    var viewYear by remember { mutableStateOf(initialCal.get(Calendar.YEAR)) }
    var viewMonth by remember { mutableStateOf(initialCal.get(Calendar.MONTH) + 1) } // 1..12

    val cells = remember(viewYear, viewMonth, dayCounts, nowEpochSec) {
        RecordingsEngine.buildCalendarMonth(viewYear, viewMonth, dayCounts, nowEpochSec)
    }
    val activeDaysInMonth = remember(cells) { cells.count { it.itemCount > 0 } }
    val totalInMonth = remember(cells) { cells.sumOf { it.itemCount } }

    fun shiftMonth(delta: Int) {
        var m = viewMonth + delta
        var y = viewYear
        while (m < 1) { m += 12; y -= 1 }
        while (m > 12) { m -= 12; y += 1 }
        viewYear = y
        viewMonth = m
    }

    Dialog(onDismissRequest = onDismiss) {
        // Triple-layer RTL guard (Theme + Activity attachBaseContext + Dialog View + CompositionLocal) -> ZERO Frame-0 LTR flash!
        val dlgView = LocalView.current
        SideEffect {
            if (dlgView.layoutDirection != View.LAYOUT_DIRECTION_RTL) {
                dlgView.layoutDirection = View.LAYOUT_DIRECTION_RTL
            }
        }
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = p.surface,
                border = BorderStroke(1.dp, p.borderStrong),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // Month navigation header
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            onClick = { shiftMonth(-1) },
                            shape = CircleShape,
                            color = p.surface2,
                            border = BorderStroke(1.dp, p.border),
                            modifier = Modifier.size(34.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(AppIcons.ChevronRight, contentDescription = "الشهر السابق", tint = p.textMain, modifier = Modifier.size(16.dp))
                            }
                        }
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = RecordingsEngine.arabicMonthYearTitle(viewYear, viewMonth),
                                fontWeight = FontWeight.Bold,
                                fontSize = 15.sp,
                                color = p.textMain
                            )
                            if (isLoading) {
                                SkeletonTextLine(width = 112.dp, height = 11.dp)
                            } else {
                                Text(
                                    text = if (totalInMonth > 0) "$totalInMonth $itemNoun في $activeDaysInMonth يوم" else "لا توجد $emptyPluralNoun في هذا الشهر",
                                    fontSize = 11.sp,
                                    color = if (totalInMonth > 0) p.accentEmerald else p.textMuted
                                )
                            }
                        }
                        Surface(
                            onClick = { shiftMonth(1) },
                            shape = CircleShape,
                            color = p.surface2,
                            border = BorderStroke(1.dp, p.border),
                            modifier = Modifier.size(34.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(AppIcons.ChevronLeft, contentDescription = "الشهر التالي", tint = p.textMain, modifier = Modifier.size(16.dp))
                            }
                        }
                    }

                    // Weekday headers (Saturday -> Friday)
                    Row(modifier = Modifier.fillMaxWidth()) {
                        RecordingsEngine.calendarWeekdayHeaders.forEach { dayName ->
                            Text(
                                text = dayName,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = p.textSubtle,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    // Month grid rows (or RTL skeleton grid while data initializes)
                    if (isLoading) {
                        CalendarGridSkeleton()
                    } else {
                        val rows = cells.chunked(7)
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            rows.forEach { week ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    week.forEach { cell ->
                                        if (cell.dayOfMonth == 0) {
                                            Spacer(modifier = Modifier.weight(1f).height(42.dp))
                                        } else {
                                            val isSelected = selectedDayKey == cell.dayKey
                                            val hasItems = cell.itemCount > 0
                                            val cellShape = RoundedCornerShape(11.dp)
                                            val cellBg = when {
                                                isSelected -> p.activePill
                                                hasItems -> p.accentEmerald.copy(alpha = 0.12f)
                                                else -> Color.Transparent
                                            }
                                            val cellBorder = when {
                                                isSelected -> null
                                                cell.isToday -> BorderStroke(1.4.dp, p.accentEmerald)
                                                hasItems -> BorderStroke(1.dp, p.accentEmerald.copy(alpha = 0.35f))
                                                else -> null
                                            }
                                            // Lightweight Box instead of 42 M3 Surface nodes -> <12ms dialog open!
                                            Box(
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .height(42.dp)
                                                    .clip(cellShape)
                                                    .background(cellBg)
                                                    .then(if (cellBorder != null) Modifier.border(cellBorder, cellShape) else Modifier)
                                                    .clickable(role = Role.Button) { onSelectDay(cell.dayKey) },
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Column(
                                                    horizontalAlignment = Alignment.CenterHorizontally,
                                                    verticalArrangement = Arrangement.Center
                                                ) {
                                                    Text(
                                                        text = "${cell.dayOfMonth}",
                                                        fontSize = 12.sp,
                                                        fontWeight = if (isSelected || cell.isToday || hasItems) FontWeight.Bold else FontWeight.Medium,
                                                        color = when {
                                                            isSelected -> p.activePillText
                                                            hasItems -> p.textMain
                                                            else -> p.textMuted
                                                        }
                                                    )
                                                    if (hasItems) {
                                                        Text(
                                                            text = "${cell.itemCount}",
                                                            fontSize = 8.5.sp,
                                                            fontWeight = FontWeight.Bold,
                                                            color = if (isSelected) p.activePillText.copy(alpha = 0.85f) else p.accentEmerald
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

                    // Footer quick actions (uniform 10.dp spacing & balanced 40.dp height)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = { onSelectDay(RecordingsEngine.offsetDayKey(nowEpochSec, 0)) },
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, p.borderStrong),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            modifier = Modifier.weight(1f).height(40.dp)
                        ) {
                            Text("اليوم", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = p.accentEmerald, maxLines = 1)
                        }
                        OutlinedButton(
                            onClick = onClearDay,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, p.borderStrong),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            modifier = Modifier.weight(1f).height(40.dp)
                        ) {
                            Text("كل الأيام", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = p.textMain, maxLines = 1)
                        }
                        Button(
                            onClick = onDismiss,
                            colors = ButtonDefaults.buttonColors(containerColor = p.activePill, contentColor = p.activePillText),
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                            modifier = Modifier.height(40.dp)
                        ) {
                            Text("إغلاق", fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RecordingRenameDialog(
    target: RecordingItem,
    linkedPersonName: String? = null,
    onDismiss: () -> Unit,
    onToast: (String) -> Unit,
    onRenamed: () -> Unit
) {
    val p = LocalAppPalette.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var renameInput by remember(target.url, target.customTitle, target.personName, linkedPersonName) {
        mutableStateOf(RecordingsEngine.displayTitleFor(target, linkedPersonName))
    }
    var renamingRecNow by remember(target.url) { mutableStateOf(false) }

    SmartActionDialog(
        title = "إعادة تسمية اللقطة",
        icon = AppIcons.Edit,
        iconTint = p.accentBlue,
        confirmBusy = renamingRecNow,
        onDismiss = { if (!renamingRecNow) onDismiss() },
        confirmLabel = if (renamingRecNow) "جاري الحفظ..." else "حفظ الاسم",
        onConfirm = {
            if (renamingRecNow) return@SmartActionDialog
            renamingRecNow = true
            val draft = renameInput
            scope.launch {
                try {
                    val (ok, msg) = DoorRepository.renameMedia(ctx, target.url, draft)
                    onToast(msg)
                    if (ok) onRenamed() else onDismiss()
                } finally {
                    renamingRecNow = false
                }
            }
        }
    ) {
        OutlinedTextField(
            value = renameInput,
            onValueChange = { if (it.length <= 80) renameInput = it },
            label = { Text("الاسم الجديد") },
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        )
        Text(
            text = "${renameInput.length}/80 • اترك الحقل فارغاً لاستعادة الاسم الافتراضي",
            fontSize = 11.sp,
            color = p.textMuted
        )
        if (!target.customTitle.isNullOrBlank()) {
            TextButton(
                onClick = { renameInput = "" },
                contentPadding = PaddingValues(0.dp)
            ) {
                Text("استعادة الاسم الافتراضي", fontSize = 11.5.sp, color = p.accentBlue)
            }
        }
    }
}

// ==================== PAGE 4: UNIFIED SECURITY HUB (Faces + Schedules + Suspicious) ====================
enum class SecurityHubTab(val label: String, val icon: ImageVector) {
    FACES("الوجوه", AppIcons.FaceScan),
    SCHEDULES("الجدولة", AppIcons.CalendarClock),
    SUSPICIOUS("المشبوه", AppIcons.ShieldAlert)
}

@Composable
internal fun SecurityHubPage(
    cfg: ServerConfig,
    faces: List<FaceItem>,
    fullConfig: JSONObject?,
    schedules: List<ScheduleItem>,
    suspiciousActive: Boolean,
    activeTab: SecurityHubTab,
    onSelectTab: (SecurityHubTab) -> Unit,
    topPad: Dp,
    bottomPad: Dp,
    loadingState: AppLoadingState = AppLoadingState(true, true, true, false),
    onPushLiveFrame: () -> Unit,
    onOpenPersonProfile: (String) -> Unit = {},
    onSaveConfig: (ServerConfig) -> Unit = {},
    onToast: (String) -> Unit,
    onRefresh: () -> Unit
) {
    val p = LocalAppPalette.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(top = (topPad - 2.dp).coerceAtLeast(4.dp))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Pinned 3-Tab Segmented Switcher: الوجوه | الجدولة | المشبوه (exact concentric 20/8/12)
            // Duplicate PageHeader & Refresh button removed — handled by unified contextual TopAppHeaderCard!
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = p.surface,
                border = BorderStroke(1.dp, p.border),
                shadowElevation = if (p.isDark) 0.dp else 2.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    SecurityHubTab.entries.forEach { tab ->
                        val selected = activeTab == tab
                        Surface(
                            onClick = { onSelectTab(tab) },
                            shape = RoundedCornerShape(12.dp),
                            color = if (selected) p.activePill else Color.Transparent,
                            modifier = Modifier.weight(1f)
                        ) {
                            Row(
                                modifier = Modifier.padding(vertical = 9.dp, horizontal = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box {
                                    Icon(
                                        imageVector = tab.icon,
                                        contentDescription = tab.label,
                                        tint = if (selected) p.activePillText else p.textMuted,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    if (tab == SecurityHubTab.SUSPICIOUS && suspiciousActive && !selected) {
                                        Box(
                                            modifier = Modifier
                                                .size(6.dp)
                                                .align(Alignment.TopEnd)
                                                .clip(CircleShape)
                                                .background(p.dangerRed)
                                        )
                                    }
                                }
                                Text(
                                    text = tab.label,
                                    fontSize = 12.sp,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                                    color = if (selected) p.activePillText else p.textMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        // Direct sub-tab switch (zero dual-FBO Crossfade stutter!)
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (activeTab) {
                SecurityHubTab.FACES -> FacesPage(
                    cfg = cfg,
                    faces = faces,
                    topPad = 2.dp,
                    bottomPad = bottomPad,
                    loadingState = loadingState,
                    onPushLiveFrame = onPushLiveFrame,
                    onOpenPersonProfile = onOpenPersonProfile,
                    onSaveConfig = onSaveConfig,
                    onToast = onToast,
                    onRefresh = onRefresh,
                    showHeader = false
                )

                SecurityHubTab.SCHEDULES -> SchedulesPage(
                    cfg = cfg,
                    fullConfig = fullConfig,
                    schedules = schedules,
                    topPad = 2.dp,
                    bottomPad = bottomPad,
                    loadingState = loadingState,
                    onToast = onToast,
                    onRefresh = onRefresh,
                    showHeader = false
                )

                SecurityHubTab.SUSPICIOUS -> SecurityPage(
                    cfg = cfg,
                    fullConfig = fullConfig,
                    topPad = 2.dp,
                    bottomPad = bottomPad,
                    loadingState = loadingState,
                    onToast = onToast,
                    onRefresh = onRefresh,
                    showHeader = false
                )
            }
        }
    }
}

@Composable
internal fun FaceRoleBadge(
    role: String,
    modifier: Modifier = Modifier
) {
    val p = LocalAppPalette.current
    val clean = role.trim().ifBlank { "عائلة" }
    val (bg, fg, borderCol) = when (clean) {
        "عائلة" -> Triple(p.accentEmerald.copy(alpha = 0.14f), p.accentEmerald, Color.Transparent)
        "موثوق" -> Triple(p.accentBlue.copy(alpha = 0.14f), p.accentBlue, Color.Transparent)
        "ضيف" -> Triple(p.warnAmber.copy(alpha = 0.15f), p.warnAmber, Color.Transparent)
        "جار" -> Triple(p.accentEmerald.copy(alpha = 0.10f), p.accentEmerald, p.accentEmerald.copy(alpha = 0.28f))
        "توصيل / خدمات" -> Triple(p.accentBlue.copy(alpha = 0.10f), p.accentBlue, p.accentBlue.copy(alpha = 0.28f))
        else -> Triple(p.surface2, p.textMain, p.borderStrong)
    }
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = bg,
        border = if (borderCol != Color.Transparent) BorderStroke(0.8.dp, borderCol) else null,
        modifier = modifier
    ) {
        Text(
            text = clean,
            fontSize = 10.sp,
            color = fg,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
        )
    }
}

@Composable
internal fun FaceRoleSelector(
    selectedRole: String,
    onRoleChanged: (String) -> Unit,
    enabled: Boolean = true,
    modifier: Modifier = Modifier
) {
    val p = LocalAppPalette.current
    var customMode by remember { mutableStateOf(selectedRole.isNotBlank() && !FaceRoles.isBuiltIn(selectedRole)) }
    var customText by remember { mutableStateOf(if (customMode) selectedRole else "") }

    // Keep state synchronized when caller resets selectedRole back to a built-in default (e.g. after save)
    LaunchedEffect(selectedRole) {
        if (FaceRoles.isBuiltIn(selectedRole)) {
            customMode = false
        } else if (selectedRole.isNotBlank()) {
            customMode = true
            customText = selectedRole
        }
    }

    val row1 = listOf("عائلة", "موثوق", "ضيف")
    val row2 = listOf("جار", "توصيل / خدمات", FaceRoles.CUSTOM_ROLE_OPTION)

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(row1, row2).forEach { rowItems ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                rowItems.forEach { opt ->
                    val isCustomBtn = opt == FaceRoles.CUSTOM_ROLE_OPTION
                    val active = if (isCustomBtn) customMode else (!customMode && selectedRole == opt)
                    Surface(
                        onClick = {
                            if (!enabled) return@Surface
                            if (isCustomBtn) {
                                customMode = true
                                onRoleChanged(customText.trim())
                            } else {
                                customMode = false
                                onRoleChanged(opt)
                            }
                        },
                        shape = RoundedCornerShape(999.dp),
                        color = if (active) p.activePill else p.surface2,
                        border = BorderStroke(1.dp, if (active) Color.Transparent else p.border),
                        modifier = Modifier
                            .weight(1f)
                            .height(34.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 4.dp)) {
                            Text(
                                text = opt,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (active) p.activePillText else p.textMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
        if (customMode) {
            OutlinedTextField(
                value = customText,
                onValueChange = { raw ->
                    val limited = raw.take(FaceRoles.MAX_ROLE_LENGTH)
                    customText = limited
                    onRoleChanged(limited.trim())
                },
                label = { Text("اكتب اسم العلاقة (مثلاً: سائق، طبيب، حارس)") },
                singleLine = true,
                enabled = enabled,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
internal fun FaceBatchProgressCard(
    progress: FaceBatchImportProgress,
    modifier: Modifier = Modifier
) {
    val p = LocalAppPalette.current
    val fraction = if (progress.total > 0) {
        (progress.processed.toFloat() / progress.total.toFloat()).coerceIn(0f, 1f)
    } else 0f
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = p.surface2,
        border = BorderStroke(1.dp, p.accentEmerald.copy(alpha = 0.35f)),
        modifier = modifier
            .fillMaxWidth()
            .rtlButtonShimmer(busy = progress.active, shape = RoundedCornerShape(14.dp), highlightAlpha = 0.14f)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (progress.active) {
                        "جاري تحليل ${progress.processed} من ${progress.total} صورة..."
                    } else {
                        "اكتمل تحليل ${progress.total} صورة"
                    },
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = p.textMain
                )
                Text(
                    text = "${(fraction * 100f).toInt()}%",
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = p.accentEmerald
                )
            }
            LinearProgressIndicator(
                progress = { fraction },
                color = p.accentEmerald,
                trackColor = p.border,
                gapSize = 0.dp,
                drawStopIndicator = {},
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(999.dp))
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = p.accentEmerald.copy(alpha = 0.14f),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = "مقبولة: ${progress.accepted}",
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = p.accentEmerald,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(vertical = 4.dp, horizontal = 6.dp)
                    )
                }
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = p.accentBlue.copy(alpha = 0.14f),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = "مكررة: ${progress.duplicateSkipped}",
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = p.accentBlue,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(vertical = 4.dp, horizontal = 6.dp)
                    )
                }
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = p.warnAmber.copy(alpha = 0.14f),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = "مستبعدة: ${progress.rejected}",
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = p.warnAmber,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(vertical = 4.dp, horizontal = 6.dp)
                    )
                }
            }
        }
    }
}

// ==================== SUB-TAB 4A: FACES ====================
@Composable
fun FacesPage(
    cfg: ServerConfig,
    faces: List<FaceItem>,
    topPad: Dp,
    bottomPad: Dp,
    loadingState: AppLoadingState = AppLoadingState(true, true, true, false),
    onPushLiveFrame: () -> Unit,
    onOpenPersonProfile: (String) -> Unit = {},
    onSaveConfig: (ServerConfig) -> Unit = {},
    onToast: (String) -> Unit,
    onRefresh: () -> Unit,
    showHeader: Boolean = true
) {
    val p = LocalAppPalette.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val syncStatus by FaceSyncManager.status.collectAsState()
    // Collect ONLY boolean aiReady so 5-10fps AI bounding-box ticks NEVER recompose FacesPage!
    val liveAiReady by remember {
        OnDeviceVisionEngine.overlayState.map { it.aiReady }.distinctUntilChanged()
    }.collectAsState(initial = OnDeviceVisionEngine.overlayState.value.aiReady)
    var showAddFaceDialog by remember { mutableStateOf(false) }
    var showTransferDialog by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf("") }
    var newRole by remember { mutableStateOf("عائلة") }
    var saving by remember { mutableStateOf(false) }
    var pendingFacesExportReAuth by remember { mutableStateOf<(() -> Unit)?>(null) }
    var pendingDeleteFace by remember { mutableStateOf<FaceItem?>(null) }
    var editingFace by remember { mutableStateOf<FaceItem?>(null) }
    var avatarEditFace by remember { mutableStateOf<FaceItem?>(null) }
    var angleTargetFaceId by remember { mutableStateOf<String?>(null) }
    var batchProgress by remember { mutableStateOf(FaceBatchImportProgress()) }
    var batchActiveTargetId by remember { mutableStateOf<String?>(null) }
    var roleFilter by remember { mutableStateOf("الكل") }
    val filterRoleOptions = remember(faces) { FaceRoles.collectFilterRoles(faces) }
    val totalSamplesCount = remember(faces) { faces.sumOf { it.sampleCount } }
    val avgLearningPercent = remember(faces) {
        if (faces.isEmpty()) 0 else faces.map { it.learningPercent }.average().toInt().coerceIn(0, 100)
    }
    var visibleFaceLimit by remember { mutableIntStateOf(12) }
    var facesListReady by remember { mutableStateOf(loadingState.initialLocalLoaded) }
    var filteredFaces by remember { mutableStateOf(if (loadingState.initialLocalLoaded) faces else emptyList()) }

    LaunchedEffect(roleFilter) {
        visibleFaceLimit = 12
    }
    LaunchedEffect(faces, roleFilter) {
        filteredFaces = withContext(Dispatchers.Default) {
            if (roleFilter == "الكل") faces else faces.filter { it.role == roleFilter }
        }
        facesListReady = true
    }
    val pagedFaces = remember(filteredFaces, visibleFaceLimit) { filteredFaces.take(visibleFaceLimit) }
    val hasMoreFaces = filteredFaces.size > visibleFaceLimit
    val shouldLoadMoreFaces by remember(hasMoreFaces, visibleFaceLimit, facesListReady) {
        derivedStateOf {
            val totalLoaded = listState.layoutInfo.totalItemsCount
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            facesListReady && hasMoreFaces && totalLoaded > 0 && lastVisible >= totalLoaded - 3
        }
    }
    LaunchedEffect(shouldLoadMoreFaces, visibleFaceLimit, filteredFaces.size) {
        if (!shouldLoadMoreFaces) return@LaunchedEffect
        delay(85L)
        val next = (visibleFaceLimit + 12).coerceAtMost(filteredFaces.size)
        if (next > visibleFaceLimit) visibleFaceLimit = next
    }

    fun runBatchAnglesImport(fid: String, uris: List<Uri>) {
        if (uris.isEmpty() || fid.isBlank()) return
        saving = true
        batchActiveTargetId = fid
        batchProgress = FaceBatchImportProgress(active = true, processed = 0, total = uris.size)
        scope.launch {
            try {
                val summary = DoorRepository.importFaceBatchFromUris(
                    ctx = ctx,
                    cfg = cfg,
                    uris = uris,
                    targetFaceId = fid,
                    onProgress = { prog -> batchProgress = prog }
                )
                onToast(summary.message)
                if (summary.ok) {
                    onRefresh()
                    editingFace?.let { cur ->
                        if (cur.id == fid && summary.finalSampleCount > 0) {
                            editingFace = cur.copy(
                                sampleCount = summary.finalSampleCount,
                                learningPercent = summary.learningPercent.takeIf { it > 0 } ?: cur.learningPercent
                            )
                        }
                    }
                }
            } finally {
                saving = false
                batchProgress = batchProgress.copy(active = false)
                batchActiveTargetId = null
            }
        }
    }

    fun runBatchNewFaceImport(uris: List<Uri>) {
        if (uris.isEmpty()) return
        if (newName.isBlank()) {
            onToast("أدخل الاسم أولاً قبل اختيار الصور")
            return
        }
        saving = true
        batchActiveTargetId = "__new__"
        batchProgress = FaceBatchImportProgress(active = true, processed = 0, total = uris.size)
        scope.launch {
            try {
                val summary = DoorRepository.importFaceBatchFromUris(
                    ctx = ctx,
                    cfg = cfg,
                    uris = uris,
                    targetFaceId = null,
                    newFaceName = newName.trim(),
                    newFaceRole = newRole,
                    onProgress = { prog -> batchProgress = prog }
                )
                onToast(summary.message)
                if (summary.ok) {
                    newName = ""
                    newRole = "عائلة"
                    showAddFaceDialog = false
                    onRefresh()
                }
            } finally {
                saving = false
                batchProgress = batchProgress.copy(active = false)
                batchActiveTargetId = null
            }
        }
    }

    val addAngleMultiPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(100)
    ) { uris: List<Uri> ->
        val fid = angleTargetFaceId
        angleTargetFaceId = null
        if (uris.isEmpty() || fid.isNullOrBlank()) return@rememberLauncherForActivityResult
        runBatchAnglesImport(fid, uris)
    }

    val addAngleDocFallbackPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        val fid = angleTargetFaceId
        angleTargetFaceId = null
        if (uris.isEmpty() || fid.isNullOrBlank()) return@rememberLauncherForActivityResult
        runBatchAnglesImport(fid, uris)
    }

    val galleryMultiPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(100)
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        runBatchNewFaceImport(uris)
    }

    val galleryDocFallbackPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        runBatchNewFaceImport(uris)
    }

    fun launchMultiPhotoGallery(forFaceId: String?) {
        if (forFaceId != null) {
            angleTargetFaceId = forFaceId
            runCatching {
                addAngleMultiPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }.onFailure {
                runCatching { addAngleDocFallbackPicker.launch(arrayOf("image/*")) }
                    .onFailure { onToast("تعذر فتح معرض الصور") }
            }
        } else {
            runCatching {
                galleryMultiPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }.onFailure {
                runCatching { galleryDocFallbackPicker.launch(arrayOf("image/*")) }
                    .onFailure { onToast("تعذر فتح معرض الصور") }
            }
        }
    }

    val facesScrollBusyProvider = remember(listState) { { listState.isScrollInProgress } }
    CompositionLocalProvider(LocalScrollBusyProvider provides facesScrollBusyProvider) {
    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .padding(start = 14.dp, end = 14.dp, top = topPad),
        contentPadding = PaddingValues(bottom = bottomPad),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (showHeader) {
            item(key = "faces_header", contentType = "faces_header") {
                PageHeader(
                    icon = AppIcons.FaceScan,
                    title = "الوجوه المحفوظة",
                    subtitle = "التعرف على أفراد العائلة والضيوف",
                    action = {
                        IconButton(
                            onClick = {
                                scope.launch {
                                    val (_, msg) = FaceSyncManager.syncWithPcOnLan(ctx, cfg, manual = true)
                                    if (msg.isNotBlank()) onToast(msg)
                                    onRefresh()
                                }
                            },
                            enabled = !syncStatus.syncing,
                            modifier = Modifier.rtlButtonShimmer(busy = syncStatus.syncing, shape = CircleShape)
                        ) {
                            Icon(AppIcons.Refresh, contentDescription = "مزامنة مع البيسي", tint = p.textMain, modifier = Modifier.size(19.dp))
                        }
                    }
                )
            }
        }

        // 1) Sleek Top Side-by-Side Action Row (20/8/12 concentric geometry): "إضافة وجه جديد" + "نقل الوجوه"
        item(key = "faces_top_actions", contentType = "faces_actions") {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = p.surface,
                border = BorderStroke(1.dp, p.border)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = { showAddFaceDialog = true },
                        enabled = !saving,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = p.activePill,
                            contentColor = p.activePillText
                        ),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(46.dp)
                            .rtlButtonShimmer(busy = saving, shape = RoundedCornerShape(12.dp))
                    ) {
                        Icon(AppIcons.Plus, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "إضافة وجه جديد",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    OutlinedButton(
                        onClick = { showTransferDialog = true },
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, p.borderStrong),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = p.surface2,
                            contentColor = p.textMain
                        ),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(46.dp)
                    ) {
                        Icon(AppIcons.Share, contentDescription = null, tint = p.textMain, modifier = Modifier.size(15.5.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "نقل ومزامنة",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = p.textMain,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        // 2) Compact Live Face Learning Status Card (Engine readiness, enrolled count, samples, DB strength)
        item(key = "faces_learning_status", contentType = "faces_learning") {
            val isDirect = DoorRepository.usesDirectCloud(cfg)
            val engineActive = !isDirect || (cfg.onDeviceAiEnabled && (FaceAiEngine.isReady() || liveAiReady))
            val engineStatusLabel = when {
                !isDirect -> "عبر الكمبيوتر"
                !cfg.onDeviceAiEnabled -> "متوقف"
                engineActive -> "المحرك نشط"
                else -> "جاهز محلياً"
            }
            val engineStatusTint = when {
                isDirect && !cfg.onDeviceAiEnabled -> p.warnAmber
                engineActive -> p.accentEmerald
                else -> p.accentBlue
            }
            val strengthTierLabel = when {
                faces.isEmpty() -> "بانتظار التسجيل"
                avgLearningPercent >= 85 -> "قوة ممتازة"
                avgLearningPercent >= 65 -> "قوة جيدة جداً"
                avgLearningPercent >= 40 -> "قوة متوسطة"
                else -> "أضف زوايا أكثر"
            }
            val strengthBarColor = when {
                avgLearningPercent >= 85 -> p.accentEmerald
                avgLearningPercent >= 55 -> p.accentBlue
                else -> p.warnAmber
            }
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = p.surface,
                border = BorderStroke(1.dp, p.border),
                modifier = Modifier.rtlButtonShimmer(
                    busy = syncStatus.syncing,
                    shape = RoundedCornerShape(20.dp),
                    highlightAlpha = 0.14f
                )
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 11.dp),
                    verticalArrangement = Arrangement.spacedBy(9.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                AppIcons.Sparkles,
                                contentDescription = null,
                                tint = engineStatusTint,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = "حالة التعلم الحي للوجوه",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                color = p.textMain,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = engineStatusTint.copy(alpha = 0.14f),
                                border = BorderStroke(0.8.dp, engineStatusTint.copy(alpha = 0.35f))
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(6.dp)
                                            .clip(CircleShape)
                                            .background(engineStatusTint)
                                    )
                                    Text(
                                        text = engineStatusLabel,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = engineStatusTint
                                    )
                                }
                            }
                            Surface(
                                onClick = {
                                    if (!syncStatus.syncing) {
                                        scope.launch {
                                            val (_, msg) = FaceSyncManager.syncWithPcOnLan(ctx, cfg, manual = true)
                                            if (msg.isNotBlank()) onToast(msg)
                                            onRefresh()
                                        }
                                    }
                                },
                                shape = CircleShape,
                                color = p.surface2,
                                border = BorderStroke(1.dp, p.border),
                                modifier = Modifier
                                    .size(28.dp)
                                    .rtlButtonShimmer(busy = syncStatus.syncing, shape = CircleShape)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        AppIcons.Refresh,
                                        contentDescription = "مزامنة مع الكمبيوتر",
                                        tint = p.textMuted,
                                        modifier = Modifier.size(14.dp)
                                    )
                                }
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(
                            Triple("الأشخاص", "${faces.size}", p.textMain),
                            Triple("العينات المتعلمة", "$totalSamplesCount", p.accentBlue),
                            Triple("قوة القاعدة", if (faces.isEmpty()) "0%" else "$avgLearningPercent%", strengthBarColor)
                        ).forEach { (lbl, valueTxt, valCol) ->
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = p.surface2,
                                border = BorderStroke(1.dp, p.border),
                                modifier = Modifier.weight(1f)
                            ) {
                                Column(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(
                                        text = valueTxt,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = valCol,
                                        maxLines = 1
                                    )
                                    Text(
                                        text = lbl,
                                        fontSize = 10.sp,
                                        color = p.textSubtle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (syncStatus.syncing) "جاري المزامنة..." else syncStatus.lastSyncedLabel,
                                fontSize = 10.5.sp,
                                color = p.textSubtle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                text = strengthTierLabel,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = strengthBarColor
                            )
                        }
                        LinearProgressIndicator(
                            progress = { (avgLearningPercent / 100f).coerceIn(0f, 1f) },
                            color = strengthBarColor,
                            trackColor = p.surface2,
                            gapSize = 0.dp,
                            drawStopIndicator = {},
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(5.dp)
                                .clip(RoundedCornerShape(999.dp))
                        )
                    }
                }
            }
        }

        val showFacesSkeleton = !facesListReady || ((!loadingState.initialLocalLoaded || loadingState.isManualRefreshing || syncStatus.syncing) && faces.isEmpty())
        if (showFacesSkeleton) {
            item(key = "faces_skel_list", contentType = "faces_skel") {
                FacesListSkeleton(rowCount = 5)
            }
        } else {
            if (!cfg.onDeviceAiEnabled && DoorRepository.usesDirectCloud(cfg)) {
                item(key = "faces_ai_disabled_warn", contentType = "faces_warn") {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = p.warnAmber.copy(alpha = if (p.isDark) 0.16f else 0.10f),
                        border = BorderStroke(1.dp, p.warnAmber.copy(alpha = 0.42f))
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(AppIcons.ShieldAlert, contentDescription = null, tint = p.warnAmber, modifier = Modifier.size(18.dp))
                            Text(
                                text = "التعرف الذكي على الوجوه متوقف في الإعدادات — فعّله للرصد التلقائي أثناء البث",
                                fontSize = 11.5.sp,
                                color = p.textMain,
                                lineHeight = 16.sp
                            )
                        }
                    }
                }
            }
            if (faces.isNotEmpty()) {
                item(key = "faces_role_filter", contentType = "faces_filter") {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        filterRoleOptions.forEach { roleOpt ->
                            val cnt = if (roleOpt == "الكل") faces.size else faces.count { it.role == roleOpt }
                            val sel = roleFilter == roleOpt
                            Surface(
                                onClick = { roleFilter = roleOpt },
                                shape = RoundedCornerShape(999.dp),
                                color = if (sel) p.activePill else p.surface,
                                border = BorderStroke(1.dp, if (sel) Color.Transparent else p.border)
                            ) {
                                Text(
                                    text = "$roleOpt ($cnt)",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (sel) p.activePillText else p.textMuted,
                                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }
                }
            }
            if (filteredFaces.isEmpty()) {
                item(key = "faces_empty", contentType = "faces_empty") {
                    Box(Modifier.fillMaxWidth().padding(vertical = 24.dp), contentAlignment = Alignment.Center) {
                        Text(
                            if (faces.isEmpty()) "لا توجد وجوه مسجلة بعد" else "لا توجد وجوه في تصنيف «$roleFilter»",
                            color = p.textMuted,
                            fontSize = 13.sp
                        )
                    }
                }
            } else {
                items(pagedFaces, key = { it.id }, contentType = { "face_row" }) { f ->
                    val epochSec = remember(f.id, f.createdAt) { TimeFormatters.resolveEpochSec(0L, f.createdAt) }
                    val time12 = remember(f.id, f.createdAt, epochSec) { TimeFormatters.format12HourFull(f.createdAt, epochSec) }
                    val relAr = remember(f.id, epochSec) { TimeFormatters.formatArabicRelativeTime(epochSec) }
                    val learnPct = f.learningPercent.coerceIn(0, 100)
                    val learnColor = when {
                        learnPct >= 85 -> p.accentEmerald
                        learnPct >= 55 -> p.accentBlue
                        else -> p.warnAmber
                    }
                    val learnHint = when {
                        learnPct < 70 -> "أضف زوايا أكثر لرفع الدقة"
                        learnPct < 90 -> "دقة جيدة جداً"
                        else -> "تعلم ممتاز"
                    }
                    Surface(
                        onClick = { onOpenPersonProfile(f.id) },
                        shape = RoundedCornerShape(16.dp),
                        color = p.surface,
                        border = BorderStroke(1.dp, p.border)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 11.dp),
                            verticalArrangement = Arrangement.spacedBy(9.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Box(modifier = Modifier.size(52.dp)) {
                                    MediaThumbnail(
                                        cfg = cfg,
                                        url = f.imageUrl,
                                        shape = CircleShape,
                                        modifier = Modifier
                                            .size(50.dp)
                                            .align(Alignment.Center)
                                            .then(
                                                if (DoorRepository.usesDirectCloud(cfg)) {
                                                    Modifier.clickable { avatarEditFace = f }
                                                } else {
                                                    Modifier
                                                }
                                            )
                                    )
                                    if (DoorRepository.usesDirectCloud(cfg)) {
                                        Surface(
                                            onClick = { avatarEditFace = f },
                                            shape = CircleShape,
                                            color = p.activePill,
                                            border = BorderStroke(1.5.dp, p.surface),
                                            modifier = Modifier
                                                .size(20.dp)
                                                .align(Alignment.BottomEnd)
                                        ) {
                                            Box(contentAlignment = Alignment.Center) {
                                                Icon(
                                                    imageVector = AppIcons.Camera,
                                                    contentDescription = "تغيير صورة البروفايل",
                                                    tint = p.activePillText,
                                                    modifier = Modifier.size(10.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(
                                            f.name,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 14.sp,
                                            color = p.textMain,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false)
                                        )
                                        FaceRoleBadge(role = f.role)
                                        Surface(shape = RoundedCornerShape(999.dp), color = p.accentBlue.copy(alpha = 0.13f)) {
                                            Text(
                                                text = if (f.sampleCount == 1) "عينة 1" else "${f.sampleCount} عينة",
                                                fontSize = 10.sp,
                                                color = p.accentBlue,
                                                fontWeight = FontWeight.Bold,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                        }
                                        if (f.pendingSuggestionsCount > 0) {
                                            Surface(shape = RoundedCornerShape(999.dp), color = p.accentEmerald.copy(alpha = 0.16f)) {
                                                Text(
                                                    text = "اقتراح ${f.pendingSuggestionsCount}",
                                                    fontSize = 9.5.sp,
                                                    color = p.accentEmerald,
                                                    fontWeight = FontWeight.Bold,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                )
                                            }
                                        }
                                    }
                                    Text("$time12 • $relAr", fontSize = 10.5.sp, color = p.textSubtle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                if (DoorRepository.usesDirectCloud(cfg)) {
                                    IconButton(
                                        onClick = { editingFace = f },
                                        modifier = Modifier.size(34.dp)
                                    ) {
                                        Icon(AppIcons.Edit, contentDescription = "تعديل الوجه", tint = p.textMuted, modifier = Modifier.size(17.dp))
                                    }
                                }
                                IconButton(
                                    onClick = { pendingDeleteFace = f },
                                    modifier = Modifier.size(34.dp)
                                ) {
                                    Icon(AppIcons.Trash, contentDescription = "حذف", tint = p.dangerRed, modifier = Modifier.size(17.dp))
                                }
                            }

                            // Per-Face Learning Progress Strip (`نسبة التعلم: X%` + contextual tip)
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "نسبة التعلم: $learnPct%",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = learnColor
                                    )
                                    Text(
                                        text = learnHint,
                                        fontSize = 10.5.sp,
                                        fontWeight = if (learnPct < 70) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (learnPct < 70 && DoorRepository.usesDirectCloud(cfg)) p.accentBlue else p.textSubtle,
                                        modifier = if (learnPct < 70 && DoorRepository.usesDirectCloud(cfg)) {
                                            Modifier.clickable { editingFace = f }
                                        } else {
                                            Modifier
                                        }
                                    )
                                }
                                LinearProgressIndicator(
                                    progress = { learnPct / 100f },
                                    color = learnColor,
                                    trackColor = p.surface2,
                                    gapSize = 0.dp,
                                    drawStopIndicator = {},
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(5.dp)
                                        .clip(RoundedCornerShape(999.dp))
                                )
                            }
                        }
                    }
                }
                if (hasMoreFaces) {
                    item(key = "faces_load_more_shimmer", contentType = "faces_load_more") {
                        LoadMoreSkeletonFooter(mode = LoadMoreSkeletonMode.FACES_LIST)
                    }
                }
            }
        }
    }
    }

    // Step-up Re-Auth Gate for exporting sensitive encrypted face database
    pendingFacesExportReAuth?.let { onOk ->
        ReAuthGateDialog(
            title = "تأكيد نقل قاعدة الوجوه",
            subtitle = "تحقق من هويتك قبل تصدير قاعدة الوجوه المشفّرة",
            onDismiss = { pendingFacesExportReAuth = null },
            onVerified = {
                pendingFacesExportReAuth = null
                onOk()
            }
        )
    }

    // Add New Face SmartActionDialog (Multi-Select up to 30 Photos + Live Camera + Expanded/Custom Roles)
    if (showAddFaceDialog) {
        val isBatchNew = batchProgress.active && batchActiveTargetId == "__new__"
        val addBusy = saving || isBatchNew
        val canSubmitNew = newName.trim().isNotBlank() && newRole.trim().isNotBlank()
        SmartActionDialog(
            title = "إضافة وجه جديد",
            icon = AppIcons.FaceScan,
            iconTint = p.accentEmerald,
            confirmColor = p.activePill,
            confirmContentColor = p.activePillText,
            confirmEnabled = canSubmitNew,
            confirmBusy = addBusy,
            confirmLabel = if (addBusy) "جاري المعالجة..." else "اختيار صور للتعلم",
            dismissLabel = "إغلاق",
            onDismiss = { if (!addBusy) showAddFaceDialog = false },
            onConfirm = {
                if (addBusy) return@SmartActionDialog
                if (!canSubmitNew) {
                    onToast("أدخل الاسم والعلاقة أولاً")
                    return@SmartActionDialog
                }
                launchMultiPhotoGallery(forFaceId = null)
            }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { if (it.length <= 40) newName = it },
                    label = { Text("الاسم (مثلاً: خليل)") },
                    singleLine = true,
                    enabled = !addBusy,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                Text("تصنيف العلاقة", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = p.textMuted)
                FaceRoleSelector(
                    selectedRole = newRole,
                    onRoleChanged = { newRole = it },
                    enabled = !addBusy
                )
                Text(
                    text = "اختر صورة أو عدة صور بزوايا مختلفة لرفع دقة التعرف.",
                    fontSize = 11.sp,
                    color = p.textSubtle,
                    lineHeight = 16.sp
                )
                OutlinedButton(
                    onClick = {
                        if (newName.isBlank()) {
                            onToast("أدخل الاسم أولاً")
                            return@OutlinedButton
                        }
                        saving = true
                        onPushLiveFrame()
                        scope.launch {
                            try {
                                delay(450)
                                val (ok, msg) = DoorRepository.enrollLiveFace(
                                    ctx, cfg, newName.trim(), FaceRoles.sanitizeRole(newRole)
                                )
                                onToast(msg)
                                if (ok) {
                                    newName = ""
                                    newRole = "عائلة"
                                    showAddFaceDialog = false
                                    onRefresh()
                                }
                            } finally {
                                saving = false
                            }
                        }
                    },
                    enabled = !addBusy && canSubmitNew,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, p.borderStrong),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(42.dp)
                        .rtlButtonShimmer(busy = saving && !isBatchNew, shape = RoundedCornerShape(12.dp))
                ) {
                    Icon(AppIcons.Camera, contentDescription = null, tint = p.textMain, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("التقاط مباشر من الكاميرا", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = p.textMain)
                }
                if (isBatchNew) {
                    FaceBatchProgressCard(progress = batchProgress)
                }
            }
        }
    }

    // Self-contained Zero-Knowledge Cloud Sync + PIN Face Transfer SmartActionDialog (0 FacesPage recompositions!)
    if (showTransferDialog) {
        FacesTransferAndSyncDialog(
            cfg = cfg,
            facesCount = faces.size,
            lanSyncing = syncStatus.syncing,
            onSaveConfig = onSaveConfig,
            onRequestProtectedExport = { action ->
                val lockCfg = AppLockManager.settings.value
                if (lockCfg.enabled && lockCfg.requireAuthForSecrets) {
                    pendingFacesExportReAuth = action
                } else {
                    action()
                }
            },
            onToast = onToast,
            onRefresh = onRefresh,
            onDismiss = { showTransferDialog = false }
        )
    }

    // Edit Face Metadata & Multi-Angle Batch Sample Dialog
    editingFace?.let { targetFace ->
        val liveTarget = faces.firstOrNull { it.id == targetFace.id } ?: targetFace
        var editName by remember(targetFace.id) { mutableStateOf(targetFace.name) }
        var editRole by remember(targetFace.id) { mutableStateOf(targetFace.role) }
        var updatingFace by remember(targetFace.id) { mutableStateOf(false) }
        val isBatchImportingThis = batchProgress.active && batchActiveTargetId == targetFace.id
        val dialogBusy = updatingFace || isBatchImportingThis
        SmartActionDialog(
            title = "تعديل بيانات الوجه",
            icon = AppIcons.Edit,
            iconTint = p.accentEmerald,
            confirmColor = p.activePill,
            confirmContentColor = p.activePillText,
            confirmEnabled = editName.isNotBlank() && editRole.trim().isNotBlank() && !isBatchImportingThis,
            confirmBusy = dialogBusy,
            confirmLabel = when {
                isBatchImportingThis -> "جاري استيراد الصور..."
                updatingFace -> "جاري الحفظ..."
                else -> "حفظ التعديلات"
            },
            onDismiss = { if (!dialogBusy) editingFace = null },
            onConfirm = {
                if (dialogBusy) return@SmartActionDialog
                updatingFace = true
                scope.launch {
                    try {
                        val (ok, msg) = DoorRepository.updateFaceMetadata(
                            ctx, cfg, targetFace.id, editName.trim(), FaceRoles.sanitizeRole(editRole)
                        )
                        onToast(msg)
                        if (ok) {
                            editingFace = null
                            onRefresh()
                        }
                    } finally {
                        updatingFace = false
                    }
                }
            }
        ) {
            Surface(
                onClick = {
                    if (!dialogBusy) {
                        editingFace = null
                        avatarEditFace = liveTarget
                    }
                },
                shape = RoundedCornerShape(14.dp),
                color = p.surface2,
                border = BorderStroke(1.dp, p.border),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    MediaThumbnail(
                        cfg = cfg,
                        url = liveTarget.imageUrl,
                        shape = CircleShape,
                        modifier = Modifier.size(44.dp)
                    )
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "تغيير صورة البروفايل",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = p.textMain
                        )
                        Text(
                            text = "من معرض الصور أو عينات الشخص المحفوظة",
                            fontSize = 10.5.sp,
                            color = p.textMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Icon(
                        imageVector = AppIcons.Camera,
                        contentDescription = null,
                        tint = p.accentEmerald,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            OutlinedTextField(
                value = editName,
                onValueChange = { if (it.length <= 40) editName = it },
                label = { Text("الاسم") },
                singleLine = true,
                enabled = !dialogBusy,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            )
            FaceRoleSelector(
                selectedRole = editRole,
                onRoleChanged = { editRole = it },
                enabled = !dialogBusy
            )
            OutlinedButton(
                onClick = { launchMultiPhotoGallery(forFaceId = targetFace.id) },
                enabled = !dialogBusy,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, p.accentBlue.copy(alpha = 0.5f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(42.dp)
                    .rtlButtonShimmer(busy = isBatchImportingThis, shape = RoundedCornerShape(12.dp))
            ) {
                Icon(AppIcons.Image, contentDescription = null, tint = p.accentBlue, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "استيراد صور وزوايا إضافية (${liveTarget.sampleCount} عينة حالياً)",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = p.accentBlue
                )
            }
            if (isBatchImportingThis) {
                FaceBatchProgressCard(progress = batchProgress)
            }
        }
    }

    avatarEditFace?.let { targetFace ->
        val liveTarget = faces.firstOrNull { it.id == targetFace.id } ?: targetFace
        FaceAvatarEditDialog(
            cfg = cfg,
            face = liveTarget,
            preloadedSamples = null,
            onDismiss = { avatarEditFace = null },
            onUpdated = {
                avatarEditFace = null
                onRefresh()
            },
            onToast = onToast
        )
    }

    pendingDeleteFace?.let { targetFace ->
        var deletingFaceNow by remember(targetFace.id) { mutableStateOf(false) }
        SmartActionDialog(
            title = "تأكيد حذف الوجه",
            icon = AppIcons.ShieldAlert,
            isDanger = true,
            confirmBusy = deletingFaceNow,
            bodyText = "هل تريد حذف وجه «${targetFace.name}» من قاعدة التعرف المحلي؟",
            onDismiss = { if (!deletingFaceNow) pendingDeleteFace = null },
            confirmLabel = if (deletingFaceNow) "جاري الحذف..." else "حذف",
            onConfirm = {
                if (deletingFaceNow) return@SmartActionDialog
                deletingFaceNow = true
                scope.launch {
                    try {
                        DoorRepository.deleteFace(ctx, cfg, targetFace.id)
                        pendingDeleteFace = null
                        onRefresh()
                        onToast("تم حذف الوجه")
                    } finally {
                        deletingFaceNow = false
                    }
                }
            }
        )
    }

}

// ==================== PAGE 5: SCHEDULES ====================
@Composable
fun SchedulesPage(
    cfg: ServerConfig,
    fullConfig: JSONObject?,
    schedules: List<ScheduleItem>,
    topPad: Dp,
    bottomPad: Dp,
    loadingState: AppLoadingState = AppLoadingState(true, true, true, false),
    onToast: (String) -> Unit,
    onRefresh: () -> Unit,
    showHeader: Boolean = true
) {
    val p = LocalAppPalette.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var newName by remember { mutableStateOf("") }
    var mode by remember { mutableStateOf("video") }
    var startTime by remember { mutableStateOf("22:00") }
    var endTime by remember { mutableStateOf("06:00") }
    var intervalSec by remember { mutableStateOf("30") }
    var retDays by remember { mutableStateOf("14") }
    var selectedDays by remember { mutableStateOf(setOf(0, 1, 2, 3, 4, 5, 6)) }
    var togglingScheduleId by remember { mutableStateOf<String?>(null) }
    var savingSchedule by remember { mutableStateOf(false) }
    var pendingDeleteSchedule by remember { mutableStateOf<ScheduleItem?>(null) }

    val dayChips = listOf(
        0 to "الإثنين", 1 to "الثلاثاء", 2 to "الأربعاء", 3 to "الخميس",
        4 to "الجمعة", 5 to "السبت", 6 to "الأحد"
    )

    val listState = rememberLazyListState()
    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .padding(start = 14.dp, end = 14.dp, top = topPad),
        contentPadding = PaddingValues(bottom = bottomPad),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (showHeader) {
            item(key = "sch_header", contentType = "sch_header") {
                PageHeader(
                    icon = AppIcons.CalendarClock,
                    title = "جدولة التسجيل",
                    subtitle = "تسجيل تلقائي حسب الأوقات والأيام"
                )
            }
        }

        if (fullConfig == null || (!loadingState.initialLocalLoaded && schedules.isEmpty())) {
            item(key = "sch_skeleton", contentType = "sch_skel") {
                ScheduleFormSkeleton()
            }
        } else {
            item(key = "sch_form", contentType = "sch_form") {
                Surface(shape = RoundedCornerShape(18.dp), color = p.surface, border = BorderStroke(1.dp, p.border)) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("إضافة جدول جديد", fontWeight = FontWeight.Bold, fontSize = 14.sp, color = p.textMain)
                        OutlinedTextField(
                            value = newName,
                            onValueChange = { newName = it },
                            label = { Text("اسم الجدول") },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("video" to "فيديو", "photo" to "صور").forEach { (k, lbl) ->
                                val active = mode == k
                                Surface(
                                    onClick = { mode = k },
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (active) p.activePill else p.surface2,
                                    border = BorderStroke(1.dp, if (active) Color.Transparent else p.border),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(vertical = 9.dp),
                                        horizontalArrangement = Arrangement.Center,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(if (k == "video") AppIcons.Video else AppIcons.Image, contentDescription = null, tint = if (active) p.activePillText else p.textMuted, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text(lbl, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = if (active) p.activePillText else p.textMuted)
                                    }
                                }
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = startTime, onValueChange = { startTime = it },
                                label = { Text("وقت البداية") },
                                singleLine = true, shape = RoundedCornerShape(12.dp), modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = endTime, onValueChange = { endTime = it },
                                label = { Text("وقت النهاية") },
                                singleLine = true, shape = RoundedCornerShape(12.dp), modifier = Modifier.weight(1f)
                            )
                        }
                        Text("أيام الأسبوع النشطة", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = p.textMuted)
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(dayChips.take(4), dayChips.drop(4)).forEach { rowDays ->
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                                    rowDays.forEach { (dayIdx, dayLbl) ->
                                        val active = dayIdx in selectedDays
                                        Surface(
                                            onClick = {
                                                selectedDays = if (active) selectedDays - dayIdx else selectedDays + dayIdx
                                            },
                                            shape = RoundedCornerShape(999.dp),
                                            color = if (active) p.activePill else p.surface2,
                                            border = BorderStroke(1.dp, if (active) Color.Transparent else p.border),
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text(
                                                text = dayLbl,
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = if (active) p.activePillText else p.textMuted,
                                                textAlign = TextAlign.Center,
                                                maxLines = 1,
                                                modifier = Modifier.padding(vertical = 6.dp, horizontal = 4.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = intervalSec, onValueChange = { intervalSec = it },
                                label = { Text("الفاصل / المدة (ث)") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                singleLine = true, shape = RoundedCornerShape(12.dp), modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = retDays, onValueChange = { retDays = it },
                                label = { Text("الحفظ (أيام)") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                singleLine = true, shape = RoundedCornerShape(12.dp), modifier = Modifier.weight(1f)
                            )
                        }
                        Button(
                            onClick = {
                                if (savingSchedule) return@Button
                                val fc = fullConfig
                                if (!TimeFormatters.isValidHhMm(startTime) || !TimeFormatters.isValidHhMm(endTime)) {
                                    onToast("أدخل الوقت بصيغة صحيحة مثل 22:00")
                                    return@Button
                                }
                                if (selectedDays.isEmpty()) {
                                    onToast("اختر يوماً واحداً على الأقل")
                                    return@Button
                                }
                                val iv = intervalSec.trim().toIntOrNull()?.coerceIn(5, 600) ?: 30
                                val rd = retDays.trim().toIntOrNull()?.coerceIn(1, 180) ?: 14
                                val daysSorted = selectedDays.sorted()
                                val scheduleName = newName.trim().ifBlank { "جدول تسجيل ذكي" }
                                val modeNow = mode
                                val startNow = startTime.trim()
                                val endNow = endTime.trim()
                                savingSchedule = true
                                scope.launch {
                                    try {
                                        val clone = withContext(Dispatchers.Default) {
                                            val c = JSONObject(fc.toString())
                                            val arr = c.optJSONArray("schedules") ?: JSONArray()
                                            arr.put(
                                                JSONObject()
                                                    .put("id", "sch-${System.currentTimeMillis()}")
                                                    .put("name", scheduleName)
                                                    .put("enabled", true)
                                                    .put("mode", modeNow)
                                                    .put("start_time", startNow)
                                                    .put("end_time", endNow)
                                                    .put("days", JSONArray(daysSorted))
                                                    .put("interval_seconds", iv)
                                                    .put("clip_duration_seconds", iv.coerceAtLeast(15))
                                                    .put("retention_days", rd)
                                            )
                                            c.put("schedules", arr)
                                            c
                                        }
                                        if (DoorRepository.saveFullConfig(ctx, cfg, clone)) {
                                            newName = ""
                                            onRefresh()
                                            onToast("تمت إضافة الجدول بنجاح")
                                        } else {
                                            onToast("تعذر حفظ الجدول — تحقق من الاتصال")
                                        }
                                    } finally {
                                        savingSchedule = false
                                    }
                                }
                            },
                            enabled = !savingSchedule,
                            colors = ButtonDefaults.buttonColors(containerColor = p.activePill, contentColor = p.activePillText),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(44.dp)
                                .rtlButtonShimmer(busy = savingSchedule, shape = RoundedCornerShape(12.dp))
                        ) {
                            Icon(AppIcons.Plus, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (savingSchedule) "جاري الحفظ..." else "حفظ الجدول", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }

            if (schedules.isEmpty()) {
                item(key = "sch_empty", contentType = "sch_empty") {
                    Box(Modifier.fillMaxWidth().padding(vertical = 24.dp), contentAlignment = Alignment.Center) {
                        Text("لا توجد جداول تسجيل حالياً", color = p.textMuted, fontSize = 13.sp)
                    }
                }
            } else {
            items(schedules, key = { it.id }, contentType = { "sch_row" }) { s ->
                val start12 = remember(s.id, s.startTime) { TimeFormatters.format12HourHm(s.startTime) }
                val end12 = remember(s.id, s.endTime) { TimeFormatters.format12HourHm(s.endTime) }
                val daysAr = remember(s.id, s.days) { TimeFormatters.formatDaysArabic(s.days) }
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = p.surface,
                    border = BorderStroke(1.dp, p.border),
                    modifier = Modifier.rtlButtonShimmer(
                        busy = togglingScheduleId == s.id,
                        shape = RoundedCornerShape(14.dp),
                        highlightAlpha = 0.16f
                    )
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(s.name, fontWeight = FontWeight.Bold, fontSize = 13.5.sp, color = p.textMain)
                            Text(
                                "${if (s.mode == "video") "فيديو" else "صور"} • $start12 – $end12",
                                fontSize = 11.5.sp, color = p.textMuted
                            )
                            Text(
                                "$daysAr • كل ${s.intervalSeconds}ث • حفظ ${s.retentionDays} يوم",
                                fontSize = 10.5.sp, color = p.textSubtle
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Switch(
                                checked = s.enabled,
                                enabled = togglingScheduleId != s.id,
                                onCheckedChange = { checked ->
                                    if (togglingScheduleId != null) return@Switch
                                    val fc = fullConfig
                                    togglingScheduleId = s.id
                                    scope.launch {
                                        try {
                                            val clone = withContext(Dispatchers.Default) {
                                                val c = JSONObject(fc.toString())
                                                val arr = c.optJSONArray("schedules") ?: return@withContext null
                                                for (i in 0 until arr.length()) {
                                                    val o = arr.optJSONObject(i) ?: continue
                                                    if (o.optString("id") == s.id) o.put("enabled", checked)
                                                }
                                                c
                                            } ?: return@launch
                                            if (DoorRepository.saveFullConfig(ctx, cfg, clone)) onRefresh()
                                            else onToast("تعذر تحديث حالة الجدول")
                                        } finally {
                                            togglingScheduleId = null
                                        }
                                    }
                                }
                            )
                            IconButton(
                                onClick = { pendingDeleteSchedule = s },
                                modifier = Modifier.size(34.dp)
                            ) {
                                Icon(AppIcons.Trash, contentDescription = "حذف", tint = p.dangerRed, modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }
            }
        }
        }
    }

    pendingDeleteSchedule?.let { targetSch ->
        var deletingSchNow by remember(targetSch.id) { mutableStateOf(false) }
        SmartActionDialog(
            title = "تأكيد حذف الجدول",
            icon = AppIcons.ShieldAlert,
            isDanger = true,
            confirmBusy = deletingSchNow,
            bodyText = "هل تريد حذف جدول «${targetSch.name}»؟",
            onDismiss = { if (!deletingSchNow) pendingDeleteSchedule = null },
            confirmLabel = if (deletingSchNow) "جاري الحذف..." else "حذف",
            onConfirm = {
                if (deletingSchNow) return@SmartActionDialog
                val fc = fullConfig ?: run {
                    pendingDeleteSchedule = null
                    return@SmartActionDialog
                }
                deletingSchNow = true
                scope.launch {
                    try {
                        val clone = withContext(Dispatchers.Default) {
                            val c = JSONObject(fc.toString())
                            val arr = c.optJSONArray("schedules") ?: return@withContext null
                            val nextArr = JSONArray()
                            for (i in 0 until arr.length()) {
                                val o = arr.optJSONObject(i) ?: continue
                                if (o.optString("id") != targetSch.id) nextArr.put(o)
                            }
                            c.put("schedules", nextArr)
                            c
                        } ?: return@launch
                        if (DoorRepository.saveFullConfig(ctx, cfg, clone)) {
                            pendingDeleteSchedule = null
                            onRefresh()
                            onToast("تم حذف الجدول")
                        } else {
                            pendingDeleteSchedule = null
                            onToast("تعذر حذف الجدول")
                        }
                    } finally {
                        deletingSchNow = false
                    }
                }
            }
        )
    }

}

// ==================== PAGE 6: SUSPICIOUS BEHAVIOR ====================
@Composable
fun SecurityPage(
    cfg: ServerConfig,
    fullConfig: JSONObject?,
    topPad: Dp,
    bottomPad: Dp,
    loadingState: AppLoadingState = AppLoadingState(true, true, true, false),
    onToast: (String) -> Unit,
    onRefresh: () -> Unit,
    showHeader: Boolean = true
) {
    val p = LocalAppPalette.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val rules = remember(fullConfig) { fullConfig?.optJSONObject("suspicious_rules") }
    var savingRules by remember { mutableStateOf(false) }
    var rulesDirty by remember { mutableStateOf(false) }
    var enabled by remember { mutableStateOf(rules?.optBoolean("enabled", true) ?: true) }
    var nightWatchEnabled by remember { mutableStateOf(rules?.optBoolean("night_watch_enabled", true) ?: true) }
    var repeatWinMin by remember { mutableStateOf((rules?.optInt("repeated_window_minutes", 60) ?: 60).toString()) }
    var loiterSec by remember { mutableStateOf((rules?.optInt("loiter_seconds", 15) ?: 15).toString()) }
    var autoRecSec by remember { mutableStateOf((rules?.optInt("auto_record_seconds", 20) ?: 20).toString()) }
    var preBufSec by remember { mutableStateOf((rules?.optInt("pre_buffer_seconds", 12) ?: 12).toString()) }
    var repLimit by remember { mutableStateOf((rules?.optInt("repeated_visits_limit", 3) ?: 3).toString()) }
    var nightStart by remember { mutableStateOf(rules?.optString("night_start", "00:00") ?: "00:00") }
    var nightEnd by remember { mutableStateOf(rules?.optString("night_end", "05:30") ?: "05:30") }
    var faceThreshVal by remember { mutableStateOf((rules?.optDouble("face_match_threshold", 0.36) ?: 0.36).toFloat()) }
    var tamperThreshVal by remember { mutableStateOf(rules?.optInt("tamper_dark_threshold", 16) ?: 16) }

    // Hydrate from server/local config ONLY when user doesn't have unsaved draft edits (prevents 60s poll wipes!)
    LaunchedEffect(rules) {
        if (rules != null && !rulesDirty) {
            enabled = rules.optBoolean("enabled", true)
            nightWatchEnabled = rules.optBoolean("night_watch_enabled", true)
            repeatWinMin = rules.optInt("repeated_window_minutes", 60).toString()
            loiterSec = rules.optInt("loiter_seconds", 15).toString()
            autoRecSec = rules.optInt("auto_record_seconds", 20).toString()
            preBufSec = rules.optInt("pre_buffer_seconds", 12).toString()
            repLimit = rules.optInt("repeated_visits_limit", 3).toString()
            nightStart = rules.optString("night_start", "00:00")
            nightEnd = rules.optString("night_end", "05:30")
            faceThreshVal = rules.optDouble("face_match_threshold", 0.36).toFloat()
            tamperThreshVal = rules.optInt("tamper_dark_threshold", 16)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(start = 14.dp, end = 14.dp, top = topPad, bottom = bottomPad),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (showHeader) {
            PageHeader(
                icon = AppIcons.ShieldAlert,
                title = "قواعد السلوك المشبوه",
                subtitle = "تنبيه وتسجيل تلقائي عند أي نشاط مريب"
            )
        }

        SkeletonTransition(
            isLoading = fullConfig == null || !loadingState.initialLocalLoaded,
            skeleton = { SuspiciousRulesSkeleton() }
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // Quick Alert Snooze Card (mutes non-critical motion/known-face alerts for 15m/1h; critical alerts stay active!)
            var snoozeRemMin by remember { mutableStateOf(0) }
            LaunchedEffect(ctx) {
                snoozeRemMin = withContext(Dispatchers.IO) { AlertSnoozeManager.remainingMinutes(ctx) }
            }
            Surface(shape = RoundedCornerShape(18.dp), color = p.surface, border = BorderStroke(1.dp, if (snoozeRemMin > 0) p.warnAmber.copy(alpha = 0.5f) else p.border)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("كتم التنبيهات غير الحرجة مؤقتاً", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = p.textMain)
                            Text(
                                text = if (snoozeRemMin > 0) "التنبيهات الاعتيادية مكتومة (متبقي $snoozeRemMin دقيقة)" else "لا يؤثر على تنبيهات الجرس أو السلوك المشبوه الحرج",
                                fontSize = 11.sp,
                                color = if (snoozeRemMin > 0) p.warnAmber else p.textMuted
                            )
                        }
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Surface(
                            onClick = {
                                AlertSnoozeManager.snoozeForMinutes(ctx, 15)
                                snoozeRemMin = AlertSnoozeManager.remainingMinutes(ctx)
                                onToast("تم كتم التنبيهات غير الحرجة لمدة 15 دقيقة")
                            },
                            shape = RoundedCornerShape(10.dp),
                            color = p.surface2,
                            border = BorderStroke(1.dp, p.border),
                            modifier = Modifier.weight(1f).height(34.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text("15 دقيقة", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = p.textMain)
                            }
                        }
                        Surface(
                            onClick = {
                                AlertSnoozeManager.snoozeForMinutes(ctx, 60)
                                snoozeRemMin = AlertSnoozeManager.remainingMinutes(ctx)
                                onToast("تم كتم التنبيهات غير الحرجة لمدة ساعة")
                            },
                            shape = RoundedCornerShape(10.dp),
                            color = p.surface2,
                            border = BorderStroke(1.dp, p.border),
                            modifier = Modifier.weight(1f).height(34.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text("ساعة واحدة", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = p.textMain)
                            }
                        }
                        if (snoozeRemMin > 0) {
                            Surface(
                                onClick = {
                                    AlertSnoozeManager.cancelSnooze(ctx)
                                    snoozeRemMin = 0
                                    onToast("تم استئناف جميع التنبيهات")
                                },
                                shape = RoundedCornerShape(10.dp),
                                color = p.accentEmerald.copy(alpha = 0.14f),
                                border = BorderStroke(1.dp, p.accentEmerald.copy(alpha = 0.45f)),
                                modifier = Modifier.weight(1f).height(34.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text("إلغاء الكتم", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = p.accentEmerald)
                                }
                            }
                        }
                    }
                }
            }

            Surface(shape = RoundedCornerShape(18.dp), color = p.surface, border = BorderStroke(1.dp, p.border)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("التسجيل التلقائي عند الاشتباه", fontWeight = FontWeight.Bold, fontSize = 13.5.sp, color = p.textMain)
                        Switch(checked = enabled, onCheckedChange = { enabled = it; rulesDirty = true })
                    }
                    HorizontalDivider(color = p.border)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("المراقبة الليلية", fontWeight = FontWeight.Medium, fontSize = 13.sp, color = p.textMain)
                        Switch(checked = nightWatchEnabled, onCheckedChange = { nightWatchEnabled = it; rulesDirty = true })
                    }
                    HorizontalDivider(color = p.border)

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = loiterSec, onValueChange = { loiterSec = it; rulesDirty = true },
                            label = { Text("مدة الوقوف (ثانية)") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true, shape = RoundedCornerShape(12.dp), modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = autoRecSec, onValueChange = { autoRecSec = it; rulesDirty = true },
                            label = { Text("مدة التسجيل (ثانية)") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true, shape = RoundedCornerShape(12.dp), modifier = Modifier.weight(1f)
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = preBufSec, onValueChange = { preBufSec = it; rulesDirty = true },
                            label = { Text("التسجيل المسبق (ثانية)") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true, shape = RoundedCornerShape(12.dp), modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = repLimit, onValueChange = { repLimit = it; rulesDirty = true },
                            label = { Text("مرات التكرار") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true, shape = RoundedCornerShape(12.dp), modifier = Modifier.weight(1f)
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = repeatWinMin, onValueChange = { repeatWinMin = it; rulesDirty = true },
                            label = { Text("نافذة التكرار (دقيقة)") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true, shape = RoundedCornerShape(12.dp), modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(value = nightStart, onValueChange = { nightStart = it; rulesDirty = true }, label = { Text("بداية الليل") }, singleLine = true, shape = RoundedCornerShape(12.dp), modifier = Modifier.weight(1f))
                        OutlinedTextField(value = nightEnd, onValueChange = { nightEnd = it; rulesDirty = true }, label = { Text("نهاية الليل") }, singleLine = true, shape = RoundedCornerShape(12.dp), modifier = Modifier.weight(1f))
                    }

                    // Intuitive Arabic Presets for Face Recognition Strictness (replaces raw technical float!)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("دقة التعرف على الوجوه", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = p.textMain)
                            Text("${(faceThreshVal * 100).toInt()}%", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = p.accentEmerald)
                        }
                        val facePresets = remember { listOf("مرنة" to 0.32f, "متوازنة" to 0.36f, "صارمة" to 0.42f) }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            facePresets.forEach { (lbl, presetVal) ->
                                val selected = kotlin.math.abs(faceThreshVal - presetVal) < 0.025f
                                Surface(
                                    onClick = { faceThreshVal = presetVal; rulesDirty = true },
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (selected) p.activePill else p.surface2,
                                    border = BorderStroke(1.dp, if (selected) Color.Transparent else p.border),
                                    modifier = Modifier.weight(1f).height(36.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            text = lbl,
                                            fontSize = 12.sp,
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                            color = if (selected) p.activePillText else p.textMuted
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Intuitive Arabic Presets for Lens Tamper Sensitivity (replaces raw integer!)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("حساسية رصد تغطية العدسة", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = p.textMain)
                        val tamperPresets = remember { listOf("منخفضة" to 10, "متوسطة" to 16, "عالية" to 24) }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            tamperPresets.forEach { (lbl, presetVal) ->
                                val selected = when (presetVal) {
                                    10 -> tamperThreshVal <= 12
                                    24 -> tamperThreshVal >= 21
                                    else -> tamperThreshVal in 13..20
                                }
                                Surface(
                                    onClick = { tamperThreshVal = presetVal; rulesDirty = true },
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (selected) p.activePill else p.surface2,
                                    border = BorderStroke(1.dp, if (selected) Color.Transparent else p.border),
                                    modifier = Modifier.weight(1f).height(36.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            text = lbl,
                                            fontSize = 12.sp,
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                            color = if (selected) p.activePillText else p.textMuted
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Button(
                        onClick = {
                            if (savingRules) return@Button
                            val fc = fullConfig
                            if (!TimeFormatters.isValidHhMm(nightStart) || !TimeFormatters.isValidHhMm(nightEnd)) {
                                onToast("أدخل وقت الليل بصيغة صحيحة مثل 00:00")
                                return@Button
                            }
                            val safeLoiter = (loiterSec.trim().toIntOrNull() ?: 15).coerceIn(5, 180)
                            val safeAutoRec = (autoRecSec.trim().toIntOrNull() ?: 20).coerceIn(5, 120)
                            val safePreBuf = (preBufSec.trim().toIntOrNull() ?: 12).coerceIn(3, 30)
                            val safeRepLimit = (repLimit.trim().toIntOrNull() ?: 3).coerceIn(2, 20)
                            val safeRepWin = (repeatWinMin.trim().toIntOrNull() ?: 60).coerceIn(10, 360)
                            val safeTamper = tamperThreshVal.coerceIn(5, 50)
                            val safeFace = faceThreshVal.toDouble().coerceIn(0.20, 0.80)

                            val enNow = enabled
                            val nwNow = nightWatchEnabled
                            val nsNow = nightStart.trim()
                            val neNow = nightEnd.trim()
                            savingRules = true
                            scope.launch {
                                try {
                                    val clone = withContext(Dispatchers.Default) {
                                        val c = JSONObject(fc.toString())
                                        val nextRules = JSONObject()
                                            .put("enabled", enNow)
                                            .put("loiter_seconds", safeLoiter)
                                            .put("night_watch_enabled", nwNow)
                                            .put("night_start", nsNow)
                                            .put("night_end", neNow)
                                            .put("repeated_visits_limit", safeRepLimit)
                                            .put("repeated_window_minutes", safeRepWin)
                                            .put("tamper_dark_threshold", safeTamper)
                                            .put("auto_record_seconds", safeAutoRec)
                                            .put("pre_buffer_seconds", safePreBuf)
                                            .put("face_match_threshold", safeFace)
                                        c.put("suspicious_rules", nextRules)
                                        c
                                    }
                                    if (DoorRepository.saveFullConfig(ctx, cfg, clone)) {
                                        rulesDirty = false
                                        onRefresh()
                                        onToast("تم حفظ قواعد السلوك المشبوه")
                                    } else {
                                        onToast("تعذر حفظ القواعد")
                                    }
                                } finally {
                                    savingRules = false
                                }
                            }
                        },
                        enabled = !savingRules,
                        colors = ButtonDefaults.buttonColors(containerColor = p.activePill, contentColor = p.activePillText),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(46.dp)
                            .rtlButtonShimmer(busy = savingRules, shape = RoundedCornerShape(12.dp))
                    ) {
                        Icon(AppIcons.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(if (savingRules) "جاري الحفظ..." else "حفظ قواعد الأمان", fontWeight = FontWeight.Bold)
                    }
                }
            }
            }
        }
    }

}

// ==================== PAGE 7: TABBED STANDALONE CLOUD, APPEARANCE, LAN SYNC & DOOR SETTINGS ====================
enum class SettingsTab(val label: String, val icon: ImageVector) {
    CONNECTION("الاتصال", AppIcons.Wifi),
    CLOUD("الربط", AppIcons.ShieldAlert),
    DOOR("الباب", AppIcons.Lock),
    POWER("الطاقة", AppIcons.Power),
    APPEARANCE("المظهر", AppIcons.Sun),
    UPDATES("التحديثات", AppIcons.Download)
}

@Composable
internal fun SettingsSectionCard(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    badge: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val p = LocalAppPalette.current
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = p.surface,
        border = BorderStroke(1.dp, p.border),
        shadowElevation = if (p.isDark) 0.dp else 1.5.dp
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = p.surface2,
                        border = BorderStroke(1.dp, p.border),
                        modifier = Modifier.size(34.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(icon, contentDescription = null, tint = p.accentEmerald, modifier = Modifier.size(17.dp))
                        }
                    }
                    Column {
                        Text(title, fontWeight = FontWeight.Bold, fontSize = 14.sp, color = p.textMain)
                        if (!subtitle.isNullOrBlank()) {
                            Text(subtitle, fontSize = 11.sp, color = p.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                badge?.invoke()
            }
            HorizontalDivider(color = p.border.copy(alpha = 0.7f))
            content()
        }
    }
}

@Composable
internal fun SettingSwitchRow(
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    enabled: Boolean = true,
    busy: Boolean = false,
    onCheckedChange: (Boolean) -> Unit
) {
    val p = LocalAppPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .rtlButtonShimmer(busy = busy, shape = RoundedCornerShape(10.dp), highlightAlpha = 0.16f),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
            Text(title, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = p.textMain)
            if (!subtitle.isNullOrBlank()) {
                Text(subtitle, fontSize = 11.sp, color = p.textMuted, lineHeight = 15.sp)
            }
        }
        Switch(checked = checked, enabled = enabled, onCheckedChange = onCheckedChange)
    }
}

@Composable
internal fun SettingsPage(
    cfg: ServerConfig,
    fullConfig: JSONObject?,
    health: HealthStatus?,
    topPad: Dp,
    bottomPad: Dp,
    initialTab: SettingsTab? = null,
    loadingState: AppLoadingState = AppLoadingState(true, true, true, false),
    onConsumeInitialTab: () -> Unit = {},
    onSaveLocal: (ServerConfig, Boolean) -> Unit,
    onSaveServerConfig: (JSONObject) -> Unit,
    onPauseStream: () -> Unit = {},
    onRefresh: () -> Unit = {},
    onToast: (String) -> Unit = {}
) {
    val p = LocalAppPalette.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val netKind by NetworkStateMonitor.networkKind.collectAsState()

    var activeTab by remember { mutableStateOf(initialTab ?: SettingsTab.CONNECTION) }
    LaunchedEffect(initialTab) {
        if (initialTab != null) {
            activeTab = initialTab
            onConsumeInitialTab()
        }
    }
    var confirmRebootDialog by remember { mutableStateOf(false) }
    var togglingDp by remember { mutableStateOf<String?>(null) }
    var discoveringLan by remember { mutableStateOf(false) }
    var tlsPinTick by remember { mutableStateOf(0) }

    var opMode by remember(cfg.operationMode) { mutableStateOf(cfg.operationMode) }
    var url by remember(cfg.serverUrl) { mutableStateOf(cfg.serverUrl) }
    var token by remember(cfg.apiToken) { mutableStateOf(cfg.apiToken) }
    var showApiToken by remember { mutableStateOf(false) }
    var holdSafe by remember(cfg.safeHoldToOpen) { mutableStateOf(cfg.safeHoldToOpen) }
    var confirmCell by remember(cfg.confirmOnCellular) { mutableStateOf(cfg.confirmOnCellular) }
    var alertsOn by remember(cfg.alertsEnabled) { mutableStateOf(cfg.alertsEnabled) }
    var notifyPeople by remember(cfg.notifyPeopleFaces) { mutableStateOf(cfg.notifyPeopleFaces) }
    var notifySecurity by remember(cfg.notifyMotionAndSecurity) { mutableStateOf(cfg.notifyMotionAndSecurity) }
    var notifyNight by remember(cfg.notifyNightWatch) { mutableStateOf(cfg.notifyNightWatch) }
    var notifyScheduled by remember(cfg.notifyScheduledCaptures) { mutableStateOf(cfg.notifyScheduledCaptures) }
    var notifyPhotos by remember(cfg.notifyShowPhotos) { mutableStateOf(cfg.notifyShowPhotos) }
    var notifyHaptics by remember(cfg.notifyDistinctHaptics) { mutableStateOf(cfg.notifyDistinctHaptics) }
    var powerSave by remember(cfg.powerSaveMode) { mutableStateOf(cfg.powerSaveMode) }
    var autoDisconnectMin by remember(cfg.autoDisconnectMinutes) { mutableStateOf(cfg.autoDisconnectMinutes) }
    var preferRelay by remember(cfg.preferTurnRelay) { mutableStateOf(cfg.preferTurnRelay) }
    var testingNotif by remember { mutableStateOf(false) }
    var onDevAi by remember(cfg.onDeviceAiEnabled) { mutableStateOf(cfg.onDeviceAiEnabled) }
    var cloudPoll by remember(cfg.cloudPollSeconds) { mutableStateOf(cfg.cloudPollSeconds) }
    var bgHeadlessAi by remember(cfg.backgroundHeadlessAiEnabled) { mutableStateOf(cfg.backgroundHeadlessAiEnabled) }
    var bgHeadlessCell by remember(cfg.backgroundHeadlessAllowCellular) { mutableStateOf(cfg.backgroundHeadlessAllowCellular) }
    var bgHeadlessPvOnly by remember(cfg.backgroundHeadlessPeopleVehiclesOnly) { mutableStateOf(cfg.backgroundHeadlessPeopleVehiclesOnly) }
    var saveSilentShadows by remember(cfg.saveSilentShadowEvents) { mutableStateOf(cfg.saveSilentShadowEvents) }
    var bgHeadlessMinBat by remember(cfg.backgroundHeadlessMinBatteryPct) { mutableStateOf(cfg.backgroundHeadlessMinBatteryPct) }
    var testingBgBurst by remember { mutableStateOf(false) }
    var lastManualTestMsg by remember { mutableStateOf<String?>(null) }
    var exactAlarmGranted by remember { mutableStateOf(true) }
    LaunchedEffect(ctx) {
        exactAlarmGranted = withContext(Dispatchers.IO) {
            android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S ||
                (ctx.getSystemService(Context.ALARM_SERVICE) as? android.app.AlarmManager)?.canScheduleExactAlarms() == true
        }
    }
    val settingsLifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(settingsLifecycleOwner, ctx) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                scope.launch {
                    exactAlarmGranted = withContext(Dispatchers.IO) {
                        android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S ||
                            (ctx.getSystemService(Context.ALARM_SERVICE) as? android.app.AlarmManager)?.canScheduleExactAlarms() == true
                    }
                }
            }
        }
        settingsLifecycleOwner.lifecycle.addObserver(obs)
        onDispose { settingsLifecycleOwner.lifecycle.removeObserver(obs) }
    }
    val burstStatus by HeadlessBurstCoordinator.status.collectAsState()
    var silentClose by remember(cfg.silentCloseEnabled) { mutableStateOf(cfg.silentCloseEnabled) }
    var connMode by remember(cfg.connectionMode) { mutableStateOf(cfg.connectionMode) }
    var darkMode by remember(cfg.darkMode) { mutableStateOf(cfg.darkMode) }
    var navPos by remember(cfg.navBarPosition) { mutableStateOf(cfg.navBarPosition) }
    var disableAnimations by remember(cfg.disableAnimations) { mutableStateOf(cfg.disableAnimations) }
    var autoCheckUpdates by remember(cfg.autoCheckUpdates) { mutableStateOf(cfg.autoCheckUpdates) }
    var pulsarInstant by remember(cfg.pulsarInstantEnabled) { mutableStateOf(cfg.pulsarInstantEnabled) }
    var doorbellFullScreen by remember(cfg.doorbellFullScreenEnabled) { mutableStateOf(cfg.doorbellFullScreenEnabled) }
    var doorbellTimeoutSec by remember(cfg.doorbellRingTimeoutSec) { mutableStateOf(cfg.doorbellRingTimeoutSec) }
    var deviceRole by remember(cfg.deviceRole) { mutableStateOf(cfg.resolvedDeviceRole()) }
    var fcmEnabled by remember(cfg.fcmEnabled) { mutableStateOf(cfg.fcmEnabled) }
    var fcmRelayUrl by remember(cfg.fcmRelayUrl) { mutableStateOf(cfg.fcmRelayUrl) }

    // Hardware-encrypted Tuya Direct Cloud credentials (loaded via O(1) RAM cache or off main thread!)
    var credsLoaded by remember { mutableStateOf(SecureCredentialsStore.peekCachedCredentials() != null) }
    var loadedCreds by remember { mutableStateOf(SecureCredentialsStore.peekCachedCredentials() ?: TuyaCredentials()) }
    var tEndpoint by remember { mutableStateOf(loadedCreds.endpoint) }
    var tAccessId by remember { mutableStateOf(loadedCreds.accessId) }
    var tAccessSecret by remember { mutableStateOf(loadedCreds.accessSecret) }
    var tUid by remember { mutableStateOf(loadedCreds.uid) }
    var tDeviceId by remember { mutableStateOf(loadedCreds.deviceId) }
    var tOpenScene by remember { mutableStateOf(loadedCreds.openSceneId) }
    var showTuyaFields by remember { mutableStateOf(!loadedCreds.isConfigured()) }
    var savingTuya by remember { mutableStateOf(false) }
    var savingDoorClose by remember { mutableStateOf(false) }
    var provPin by remember { mutableStateOf("") }
    var showProvPin by remember { mutableStateOf(false) }
    var provPinBusy by remember { mutableStateOf(false) }
    var importCredsText by remember { mutableStateOf("") }
    var pendingSecretsReAuth by remember { mutableStateOf<Triple<String, String, () -> Unit>?>(null) }

    fun runWithSecretsReAuth(title: String, subtitle: String, action: () -> Unit) {
        val lockCfg = AppLockManager.settings.value
        if (lockCfg.enabled && lockCfg.requireAuthForSecrets) {
            pendingSecretsReAuth = Triple(title, subtitle, action)
        } else {
            action()
        }
    }

    if (pendingSecretsReAuth != null) {
        val (reTitle, reSub, reAction) = pendingSecretsReAuth!!
        ReAuthGateDialog(
            title = reTitle,
            subtitle = reSub,
            onDismiss = { pendingSecretsReAuth = null },
            onVerified = {
                pendingSecretsReAuth = null
                reAction()
            }
        )
    }

    LaunchedEffect(Unit) {
        if (SecureCredentialsStore.peekCachedCredentials() == null) {
            val loaded = withContext(Dispatchers.IO) { SecureCredentialsStore.load(ctx) }
            loadedCreds = loaded
            tEndpoint = loaded.endpoint
            tAccessId = loaded.accessId
            tAccessSecret = loaded.accessSecret
            tUid = loaded.uid
            tDeviceId = loaded.deviceId
            tOpenScene = loaded.openSceneId
            showTuyaFields = !loaded.isConfigured()
            credsLoaded = true
        }
    }

    var pinnedTlsHex by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(url, tlsPinTick) {
        pinnedTlsHex = withContext(Dispatchers.IO) { LanTlsTrust.getLanTlsPin(ctx, url) }
    }

    val dc = remember(fullConfig) { fullConfig?.optJSONObject("door_close") }
    var doorCloseDirty by remember { mutableStateOf(false) }
    var closeEnabled by remember { mutableStateOf(dc?.optBoolean("enabled", loadedCreds.doorCloseEnabled) ?: loadedCreds.doorCloseEnabled) }
    var closeDevId by remember { mutableStateOf(dc?.optString("device_id", tDeviceId) ?: tDeviceId) }
    var closeDpCode by remember { mutableStateOf(dc?.optString("dp_code", "accessory_lock2") ?: "accessory_lock2") }
    LaunchedEffect(dc) {
        if (dc != null && !doorCloseDirty) {
            closeEnabled = dc.optBoolean("enabled", loadedCreds.doorCloseEnabled)
            closeDevId = dc.optString("device_id", tDeviceId)
            closeDpCode = dc.optString("dp_code", "accessory_lock2")
        }
    }

    fun buildCurrentCfg(): ServerConfig = ServerConfig(
        serverUrl = url,
        apiToken = token,
        safeHoldToOpen = holdSafe,
        alertsEnabled = alertsOn,
        connectionMode = connMode,
        darkMode = darkMode,
        navBarPosition = navPos,
        operationMode = opMode,
        confirmOnCellular = confirmCell,
        onDeviceAiEnabled = onDevAi,
        cloudPollSeconds = cloudPoll,
        silentCloseEnabled = silentClose,
        notifyPeopleFaces = notifyPeople,
        notifyMotionAndSecurity = notifySecurity,
        notifyNightWatch = notifyNight,
        notifyScheduledCaptures = notifyScheduled,
        notifyShowPhotos = notifyPhotos,
        notifyDistinctHaptics = notifyHaptics,
        powerSaveMode = powerSave,
        autoDisconnectMinutes = autoDisconnectMin,
        preferTurnRelay = preferRelay,
        backgroundHeadlessAiEnabled = bgHeadlessAi,
        backgroundHeadlessAllowCellular = bgHeadlessCell,
        backgroundHeadlessPeopleVehiclesOnly = bgHeadlessPvOnly,
        saveSilentShadowEvents = saveSilentShadows,
        backgroundHeadlessMinBatteryPct = bgHeadlessMinBat,
        disableAnimations = disableAnimations,
        autoCheckUpdates = autoCheckUpdates,
        pulsarInstantEnabled = pulsarInstant,
        doorbellFullScreenEnabled = doorbellFullScreen,
        doorbellRingTimeoutSec = doorbellTimeoutSec,
        deviceRole = deviceRole.wireValue,
        fcmEnabled = fcmEnabled,
        fcmRelayUrl = fcmRelayUrl
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(start = 14.dp, end = 14.dp, top = (topPad - 2.dp).coerceAtLeast(4.dp))
    ) {
        // Pinned 6-Tab Concentric Segmented Bar (20/8/12) — duplicate PageHeader removed (handled by TopAppHeaderCard!)

        val showUpdatesDot by remember {
            AppUpdateDownloader.state.map { it.hasAvailableUpdate }.distinctUntilChanged()
        }.collectAsState(initial = AppUpdateDownloader.state.value.hasAvailableUpdate)

        Surface(
            shape = RoundedCornerShape(20.dp),
            color = p.surface,
            border = BorderStroke(1.dp, p.border),
            shadowElevation = if (p.isDark) 0.dp else 2.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                SettingsTab.entries.forEach { tab ->
                    val selected = activeTab == tab
                    Surface(
                        onClick = { activeTab = tab },
                        shape = RoundedCornerShape(12.dp),
                        color = if (selected) p.activePill else Color.Transparent,
                        modifier = Modifier.weight(1f)
                    ) {
                        Column(
                            modifier = Modifier.padding(vertical = 8.dp, horizontal = 1.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Box {
                                Icon(
                                    imageVector = if (tab == SettingsTab.APPEARANCE && darkMode) AppIcons.Moon else tab.icon,
                                    contentDescription = tab.label,
                                    tint = if (selected) p.activePillText else p.textMuted,
                                    modifier = Modifier.size(15.dp)
                                )
                                if (tab == SettingsTab.UPDATES && showUpdatesDot && !selected) {
                                    Box(
                                        modifier = Modifier
                                            .size(6.dp)
                                            .align(Alignment.TopEnd)
                                            .clip(CircleShape)
                                            .background(p.accentEmerald)
                                    )
                                }
                            }
                            Text(
                                text = tab.label,
                                fontSize = 9.5.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                                color = if (selected) p.activePillText else p.textMuted,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        // True LazyColumn sub-tab rendering: inflates ONLY visible cards on entry & during HorizontalPager neighbor swipes!
        val settingsListState = rememberLazyListState()
        LaunchedEffect(activeTab) { settingsListState.scrollToItem(0) }
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                state = settingsListState,
                modifier = Modifier
                    .fillMaxSize()
                    .imePadding(),
                contentPadding = PaddingValues(bottom = bottomPad),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                when (activeTab) {
                    // ==================== TAB 1: CONNECTION, MODE & PC SYNC ====================
                    SettingsTab.CONNECTION -> {
                        item(key = "set_conn_banner", contentType = "banner") {
                        // Live Connection Banner (calm RTL skeleton while first health probe completes)
                        if (health == null && !loadingState.initialHealthLoaded) {
                            SkeletonBox(
                                modifier = Modifier.fillMaxWidth().height(44.dp),
                                shape = RoundedCornerShape(14.dp)
                            )
                        } else {
                            val isOk = health?.ok == true
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = (if (isOk) p.accentEmerald else p.dangerRed).copy(alpha = 0.10f),
                                border = BorderStroke(1.dp, (if (isOk) p.accentEmerald else p.dangerRed).copy(alpha = 0.35f))
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(9.dp)
                                                .clip(CircleShape)
                                                .background(if (isOk) p.accentEmerald else p.dangerRed)
                                        )
                                        Text(
                                            text = when {
                                                isOk && opMode != "pc_server" -> "متصل بالكاميرا مباشرة"
                                                isOk -> "متصل عبر الكمبيوتر"
                                                else -> health?.error ?: "غير متصل — تحقق من الإنترنت"
                                            },
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (isOk) p.accentEmerald else p.dangerRed
                                        )
                                    }
                                    Surface(
                                        shape = RoundedCornerShape(999.dp),
                                        color = if (netKind == NetworkKind.CELLULAR) p.accentBlue.copy(alpha = 0.16f) else p.accentEmerald.copy(alpha = 0.16f)
                                    ) {
                                        Text(
                                            text = netKind.arabicLabel,
                                            fontSize = 10.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = if (netKind == NetworkKind.CELLULAR) p.accentBlue else p.accentEmerald,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                        )
                                    }
                                }
                            }
                        }
                        }

                        // Operating Mode Card
                        item(key = "set_conn_mode", contentType = "card") {
                        SettingsSectionCard(
                            icon = AppIcons.Wifi,
                            title = "طريقة الاتصال",
                            subtitle = "اختر طريقة الاتصال بالكاميرا والباب"
                        ) {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(
                                    "direct_cloud" to "مباشر",
                                    "hybrid" to "مباشر + كمبيوتر",
                                    "pc_server" to "عبر الكمبيوتر"
                                ).forEach { (k, lbl) ->
                                    val active = opMode == k
                                    Surface(
                                        onClick = {
                                            opMode = k
                                            onSaveLocal(buildCurrentCfg().copy(operationMode = k), true)
                                        },
                                        shape = RoundedCornerShape(12.dp),
                                        color = if (active) p.activePill else p.surface2,
                                        border = BorderStroke(1.dp, if (active) Color.Transparent else p.border),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text(
                                            lbl,
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = if (active) p.activePillText else p.textMuted,
                                            modifier = Modifier.padding(vertical = 10.dp, horizontal = 4.dp),
                                            textAlign = TextAlign.Center,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                            Text(
                                text = when (opMode) {
                                    "direct_cloud" -> "يعمل التطبيق مباشرة مع الكاميرا من أي مكان دون الحاجة للكمبيوتر."
                                    "hybrid" -> "اتصال مباشر بالكاميرا مع إمكانية التبديل لبث الكمبيوتر داخل المنزل."
                                    else -> "يعرض البث ويتحكم بالباب عبر برنامج الكمبيوتر في المنزل."
                                },
                                fontSize = 11.5.sp,
                                color = p.textMuted,
                                lineHeight = 17.sp
                            )
                        }
                        }

                        // Instant Incoming Doorbell Call Card (Full-Screen + Floating CallStyle + Tuya Pulsar + Local Simulator)
                        item(key = "set_conn_doorbell", contentType = "card") {
                        SettingsDoorbellCallCard(
                            cfg = buildCurrentCfg(),
                            opMode = opMode,
                            doorbellFullScreenEnabled = doorbellFullScreen,
                            pulsarInstantEnabled = pulsarInstant,
                            doorbellRingTimeoutSec = doorbellTimeoutSec,
                            onToggleFullScreen = { enabled ->
                                doorbellFullScreen = enabled
                                onSaveLocal(buildCurrentCfg().copy(doorbellFullScreenEnabled = enabled), true)
                            },
                            onTogglePulsarInstant = { enabled ->
                                pulsarInstant = enabled
                                val nextAlerts = if (enabled) true else alertsOn
                                alertsOn = nextAlerts
                                onSaveLocal(
                                    buildCurrentCfg().copy(
                                        pulsarInstantEnabled = enabled,
                                        alertsEnabled = nextAlerts
                                    ),
                                    true
                                )
                            },
                            onSelectRingTimeout = { sec ->
                                val clamped = DoorbellCallEngine.clampTimeoutSeconds(sec)
                                doorbellTimeoutSec = clamped
                                onSaveLocal(buildCurrentCfg().copy(doorbellRingTimeoutSec = clamped), true)
                            },
                            onToast = onToast
                        )
                        }

                        // Zero-Knowledge Encrypted Family Push & Multi-Device Role Policy Card
                        item(key = "set_conn_fcm_family", contentType = "card") {
                        SettingsFcmFamilyCard(
                            cfg = buildCurrentCfg(),
                            deviceRole = deviceRole,
                            fcmEnabled = fcmEnabled,
                            fcmRelayUrl = fcmRelayUrl,
                            onSelectDeviceRole = { role ->
                                deviceRole = role
                                val nextCfg = buildCurrentCfg().copy(deviceRole = role.wireValue)
                                onSaveLocal(nextCfg, true)
                                val hasAuth = if (nextCfg.usesDedicatedFcmRelay()) {
                                    FcmFamilyKeyManager.status.value.hasRelayToken
                                } else {
                                    nextCfg.apiToken.isNotBlank()
                                }
                                if (nextCfg.fcmEnabled && hasAuth && nextCfg.effectiveFcmRelayUrl().isNotBlank() && !ServerConfig.isLoopbackUrl(nextCfg.effectiveFcmRelayUrl())) {
                                    scope.launch {
                                        FcmFamilyKeyManager.syncRegistrationWithServer(
                                            context = ctx,
                                            cfg = nextCfg,
                                            syncFamilyKeyIfPrimary = (role == DeviceRole.PRIMARY)
                                        )
                                    }
                                }
                            },
                            onToggleFcmEnabled = { enabled ->
                                fcmEnabled = enabled
                                val nextCfg = buildCurrentCfg().copy(fcmEnabled = enabled)
                                onSaveLocal(nextCfg, true)
                                val hasAuth = if (nextCfg.usesDedicatedFcmRelay()) {
                                    FcmFamilyKeyManager.status.value.hasRelayToken
                                } else {
                                    nextCfg.apiToken.isNotBlank()
                                }
                                if (hasAuth && nextCfg.effectiveFcmRelayUrl().isNotBlank() && !ServerConfig.isLoopbackUrl(nextCfg.effectiveFcmRelayUrl())) {
                                    scope.launch {
                                        if (enabled) {
                                            FcmFamilyKeyManager.syncRegistrationWithServer(
                                                context = ctx,
                                                cfg = nextCfg,
                                                syncFamilyKeyIfPrimary = (nextCfg.resolvedDeviceRole() == DeviceRole.PRIMARY)
                                            )
                                        } else {
                                            FcmFamilyKeyManager.unregisterFromServer(ctx, nextCfg)
                                        }
                                    }
                                }
                            },
                            onSaveRelayUrl = { relay ->
                                fcmRelayUrl = relay
                                onSaveLocal(buildCurrentCfg().copy(fcmRelayUrl = relay), false)
                            },
                            onToast = onToast
                        )
                        }

                        // Notifications Card — Rich Status-Bar Photo Notifications & Granular Controls
                        item(key = "set_conn_alerts", contentType = "card") {
                        SettingsSectionCard(
                            icon = AppIcons.Bell,
                            title = "التنبيهات والمراقبة",
                            subtitle = "إشعارات مصوّرة حسب نوع الحدث"
                        ) {
                            SettingSwitchRow(
                                title = "تفعيل الإشعارات الذكية",
                                subtitle = "تنبيهات فورية للأشخاص والأمان والجرس",
                                checked = alertsOn,
                                onCheckedChange = { alertsOn = it; onSaveLocal(buildCurrentCfg().copy(alertsEnabled = it), true) }
                            )
                            if (alertsOn) {
                                HorizontalDivider(color = p.border.copy(alpha = 0.5f))
                                SettingSwitchRow(
                                    title = "عرض الصور داخل الإشعار",
                                    subtitle = "إرفاق صورة الحدث داخل الإشعار",
                                    checked = notifyPhotos,
                                    onCheckedChange = { notifyPhotos = it; onSaveLocal(buildCurrentCfg().copy(notifyShowPhotos = it), true) }
                                )
                                HorizontalDivider(color = p.border.copy(alpha = 0.35f))
                                SettingSwitchRow(
                                    title = "اهتزاز مميز للتنبيهات والمكالمات",
                                    subtitle = "نمط اهتزاز خاص لكل تنبيه ولرنين الجرس",
                                    checked = notifyHaptics,
                                    onCheckedChange = { notifyHaptics = it; onSaveLocal(buildCurrentCfg().copy(notifyDistinctHaptics = it), true) }
                                )
                                HorizontalDivider(color = p.border.copy(alpha = 0.35f))
                                SettingSwitchRow(
                                    title = "التعرف على الأشخاص والوجوه",
                                    subtitle = "إظهار اسم المعروف أو وسم «مجهول»",
                                    checked = notifyPeople,
                                    onCheckedChange = { notifyPeople = it; onSaveLocal(buildCurrentCfg().copy(notifyPeopleFaces = it), true) }
                                )
                                HorizontalDivider(color = p.border.copy(alpha = 0.35f))
                                SettingSwitchRow(
                                    title = "الحركة والتلاعب والوقوف المشبوه",
                                    subtitle = "تنبيهات الحركة والتلاعب والإنذار الليلي",
                                    checked = notifySecurity,
                                    onCheckedChange = { notifySecurity = it; onSaveLocal(buildCurrentCfg().copy(notifyMotionAndSecurity = it), true) }
                                )
                                HorizontalDivider(color = p.border.copy(alpha = 0.35f))
                                SettingSwitchRow(
                                    title = "بداية ونهاية المراقبة الليلية",
                                    subtitle = "إشعار هادئ عند بدء وانتهاء الحماية الليلية",
                                    checked = notifyNight,
                                    onCheckedChange = { notifyNight = it; onSaveLocal(buildCurrentCfg().copy(notifyNightWatch = it), true) }
                                )
                                HorizontalDivider(color = p.border.copy(alpha = 0.35f))
                                SettingSwitchRow(
                                    title = "الصور والفيديوهات المجدولة",
                                    subtitle = "إشعار عند حفظ لقطة أو فيديو مجدول",
                                    checked = notifyScheduled,
                                    onCheckedChange = { notifyScheduled = it; onSaveLocal(buildCurrentCfg().copy(notifyScheduledCaptures = it), true) }
                                )
                            }
                            if (opMode != "pc_server") {
                                HorizontalDivider(color = p.border.copy(alpha = 0.5f))
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(7.dp)
                                    ) {
                                        Icon(AppIcons.Sparkles, contentDescription = null, tint = p.accentEmerald, modifier = Modifier.size(16.dp))
                                        Text(
                                            text = "التعرف الذكي في الخلفية",
                                            fontSize = 12.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = p.textMain
                                        )
                                    }

                                    // Live background engine status strip (zero jargon, zero emojis)
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = p.surface2,
                                        border = BorderStroke(1.dp, if (burstStatus.active) p.accentEmerald.copy(alpha = 0.5f) else p.border),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 10.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(8.dp)
                                                    .clip(CircleShape)
                                                    .background(
                                                        when {
                                                            burstStatus.active -> p.accentEmerald
                                                            bgHeadlessAi && cloudPoll > 0 -> p.accentBlue
                                                            else -> p.textSubtle
                                                        }
                                                    )
                                            )
                                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                                Text(
                                                    text = if (bgHeadlessAi && cloudPoll > 0) burstStatus.lastOutcomeLabel else "متوقف — الكاميرا في وضع الخمول",
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = p.textMain,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Text(
                                                    text = if (bgHeadlessAi && cloudPoll > 0) {
                                                        if (burstStatus.lastPollSummary.isNotBlank()) {
                                                            "${burstStatus.lastPollSummary} • فحص اليوم: ${burstStatus.totalBurstsToday}"
                                                        } else {
                                                            "فحص اليوم: ${burstStatus.totalBurstsToday}"
                                                        }
                                                    } else {
                                                        "يفحص عند الحركة أو الجرس ويغلق الكاميرا فوراً"
                                                    },
                                                    fontSize = 10.sp,
                                                    color = p.textSubtle,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                    }

                                    SettingSwitchRow(
                                        title = "تفعيل التعرف التلقائي بالخلفية",
                                        subtitle = "فحص سريع عند الجرس أو الحركة ثم إغلاق الكاميرا تلقائياً",
                                        checked = bgHeadlessAi,
                                        onCheckedChange = { enabled ->
                                            bgHeadlessAi = enabled
                                            // Keep cloudPollSeconds unchanged (0 = instant Pulsar WSS, 0 API quota burn!)
                                            // Never force 15s HTTP polling which exhausts the monthly cloud quota in days.
                                            val nextAlerts = if (enabled) true else alertsOn
                                            val nextAi = if (enabled) true else onDevAi
                                            alertsOn = nextAlerts
                                            onDevAi = nextAi
                                            onSaveLocal(
                                                buildCurrentCfg().copy(
                                                    backgroundHeadlessAiEnabled = enabled,
                                                    alertsEnabled = nextAlerts,
                                                    onDeviceAiEnabled = nextAi
                                                ),
                                                true
                                            )
                                        }
                                    )

                                    if (bgHeadlessAi) {
                                        HorizontalDivider(color = p.border.copy(alpha = 0.35f))
                                        SettingSwitchRow(
                                            title = "إشعارات الأشخاص والمركبات فقط",
                                            subtitle = "تنبيه للأشخاص والمركبات فقط مع كتم الظلال",
                                            checked = bgHeadlessPvOnly,
                                            onCheckedChange = {
                                                bgHeadlessPvOnly = it
                                                onSaveLocal(buildCurrentCfg().copy(backgroundHeadlessPeopleVehiclesOnly = it), true)
                                            }
                                        )
                                        if (bgHeadlessPvOnly) {
                                            HorizontalDivider(color = p.border.copy(alpha = 0.35f))
                                            SettingSwitchRow(
                                                title = "حفظ أحداث الحركة الخفيفة في السجل",
                                                subtitle = "معطّل افتراضياً لتوفير المساحة ومنع التكرار",
                                                checked = saveSilentShadows,
                                                onCheckedChange = {
                                                    saveSilentShadows = it
                                                    onSaveLocal(buildCurrentCfg().copy(saveSilentShadowEvents = it), true)
                                                }
                                            )
                                        }
                                        HorizontalDivider(color = p.border.copy(alpha = 0.35f))
                                        SettingSwitchRow(
                                            title = "العمل على Wi-Fi وبيانات الجوال",
                                            subtitle = "يعمل خارج المنزل عبر بيانات الهاتف",
                                            checked = bgHeadlessCell,
                                            onCheckedChange = {
                                                bgHeadlessCell = it
                                                onSaveLocal(buildCurrentCfg().copy(backgroundHeadlessAllowCellular = it), true)
                                            }
                                        )
                                        HorizontalDivider(color = p.border.copy(alpha = 0.35f))
                                        Text("حماية البطارية (إيقاف الفحص الخلفي أقل من)", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = p.textMain)
                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                                            listOf(10 to "10%", 15 to "15%", 25 to "25%").forEach { (pct, lbl) ->
                                                val act = bgHeadlessMinBat == pct
                                                Surface(
                                                    onClick = {
                                                        bgHeadlessMinBat = pct
                                                        onSaveLocal(buildCurrentCfg().copy(backgroundHeadlessMinBatteryPct = pct), true)
                                                    },
                                                    shape = RoundedCornerShape(10.dp),
                                                    color = if (act) p.activePill else p.surface2,
                                                    border = BorderStroke(1.dp, if (act) Color.Transparent else p.border),
                                                    modifier = Modifier.weight(1f)
                                                ) {
                                                    Text(
                                                        lbl, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                                                        color = if (act) p.activePillText else p.textMuted,
                                                        modifier = Modifier.padding(vertical = 7.dp),
                                                        textAlign = TextAlign.Center
                                                    )
                                                }
                                            }
                                        }
                                        HorizontalDivider(color = p.border.copy(alpha = 0.35f))
                                        // Standalone Exact Alarm status & 1-tap opt-in (100% independent, works without Tuya app!)
                                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                                            Surface(
                                                shape = RoundedCornerShape(12.dp),
                                                color = if (exactAlarmGranted) p.surface2 else p.warnAmber.copy(alpha = 0.10f),
                                                border = BorderStroke(
                                                    1.dp,
                                                    if (exactAlarmGranted) p.accentEmerald.copy(alpha = 0.4f) else p.warnAmber.copy(alpha = 0.35f)
                                                ),
                                                modifier = Modifier.fillMaxWidth()
                                            ) {
                                                Row(
                                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                                ) {
                                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                                        Text(
                                                            "المنبه الدقيق للشاشة المغلقة",
                                                            fontSize = 11.sp,
                                                            fontWeight = FontWeight.Bold,
                                                            color = p.textMain
                                                        )
                                                        Text(
                                                            if (exactAlarmGranted) {
                                                                "مفعّل — يضمن وصول التنبيهات بدقة عند قفل الشاشة"
                                                            } else {
                                                                "مطلوب لوصول التنبيهات بدقة عند قفل الشاشة"
                                                            },
                                                            fontSize = 10.sp,
                                                            color = p.textMuted,
                                                            lineHeight = 14.sp
                                                        )
                                                    }
                                                    Surface(
                                                        onClick = {
                                                            runCatching {
                                                                ctx.startActivity(
                                                                    Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                                                                        data = android.net.Uri.parse("package:${ctx.packageName}")
                                                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                                    }
                                                                )
                                                            }.onFailure {
                                                                onToast("افتح إعدادات التطبيق ثم فعّل التنبيهات والتذكيرات")
                                                            }
                                                        },
                                                        shape = RoundedCornerShape(999.dp),
                                                        color = if (exactAlarmGranted) p.accentEmerald.copy(alpha = 0.16f) else p.warnAmber
                                                    ) {
                                                        Text(
                                                            if (exactAlarmGranted) "مفعّل" else "سماح",
                                                            fontSize = 10.5.sp,
                                                            fontWeight = FontWeight.Bold,
                                                            color = if (exactAlarmGranted) p.accentEmerald else Color.White,
                                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                                        )
                                                    }
                                                }
                                            }
                                        }

                                        HorizontalDivider(color = p.border.copy(alpha = 0.35f))
                                        OutlinedButton(
                                            onClick = {
                                                if (testingBgBurst || burstStatus.active) return@OutlinedButton
                                                testingBgBurst = true
                                                lastManualTestMsg = "جاري الاتصال الصامت بالكاميرا (6ث)..."
                                                scope.launch {
                                                    try {
                                                        val outcome = withContext(Dispatchers.IO) {
                                                            val creds = SecureCredentialsStore.load(ctx)
                                                            if (!creds.isConfigured()) {
                                                                HeadlessBurstCoordinator.BurstOutcome(
                                                                    executed = false,
                                                                    summaryLabel = "بيانات ربط الكاميرا غير مكتملة"
                                                                )
                                                            } else {
                                                                HeadlessBurstCoordinator.runBurstSync(
                                                                    ctx = ctx,
                                                                    cfg = buildCurrentCfg(),
                                                                    creds = creds,
                                                                    trigger = BurstTriggerKind.MOTION,
                                                                    manualTest = true
                                                                )
                                                            }
                                                        }
                                                        val msg = outcome.summaryLabel.ifBlank {
                                                            if (outcome.executed) "اكتمل الفحص الصامت (${outcome.framesDecoded} إطار)"
                                                            else "تعذر بدء الفحص الصامت"
                                                        }
                                                        lastManualTestMsg = msg
                                                        onToast(msg)
                                                    } finally {
                                                        testingBgBurst = false
                                                    }
                                                }
                                            },
                                            enabled = !testingBgBurst && !burstStatus.active,
                                            shape = RoundedCornerShape(10.dp),
                                            border = BorderStroke(1.dp, p.accentBlue.copy(alpha = 0.45f)),
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(38.dp)
                                                .rtlButtonShimmer(busy = testingBgBurst || burstStatus.active, shape = RoundedCornerShape(10.dp))
                                        ) {
                                            Icon(AppIcons.Sparkles, null, tint = p.accentBlue, modifier = Modifier.size(14.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text(
                                                text = if (testingBgBurst || burstStatus.active) "جاري الفحص الخلفي الصامت..." else "تجربة فحص خلفي صامت الآن (6ث)",
                                                fontSize = 11.5.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = p.accentBlue,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        if (!lastManualTestMsg.isNullOrBlank()) {
                                            Text(
                                                text = "نتيجة آخر تجربة: $lastManualTestMsg",
                                                fontSize = 10.5.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = p.accentBlue,
                                                lineHeight = 15.sp
                                            )
                                        }
                                    }

                                    Text("فاصل التحقق الاحتياطي عند انقطاع الاتصال الفوري", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = p.textMain)
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                                        listOf(0 to "تلقائي", 180 to "كل 3د", 300 to "كل 5د", 600 to "كل 10د").forEach { (sec, lbl) ->
                                            val act = cloudPoll == sec
                                            Surface(
                                                onClick = {
                                                    cloudPoll = sec
                                                    onSaveLocal(
                                                        buildCurrentCfg().copy(cloudPollSeconds = sec),
                                                        true
                                                    )
                                                },
                                                shape = RoundedCornerShape(10.dp),
                                                color = if (act) p.activePill else p.surface2,
                                                border = BorderStroke(1.dp, if (act) Color.Transparent else p.border),
                                                modifier = Modifier.weight(1f)
                                            ) {
                                                Text(
                                                    lbl, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                                                    color = if (act) p.activePillText else p.textMuted,
                                                    modifier = Modifier.padding(vertical = 8.dp),
                                                    textAlign = TextAlign.Center
                                                )
                                            }
                                        }
                                    }
                                    QuotaEconomyStatusCard()
                                }
                            }
                            HorizontalDivider(color = p.border.copy(alpha = 0.5f))
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Button(
                                    onClick = {
                                        if (testingNotif) return@Button
                                        if (!SmartNotificationCenter.hasNotificationPermission(ctx)) {
                                            onToast("فعّل صلاحية الإشعارات أولاً من إعدادات النظام")
                                            return@Button
                                        }
                                        testingNotif = true
                                        scope.launch {
                                            try {
                                                SmartNotificationCenter.sendRichTestNotification(ctx, buildCurrentCfg())
                                                kotlinx.coroutines.delay(450)
                                                onToast("تم إرسال إشعار مصوّر تجريبي في شريط الحالة")
                                            } finally {
                                                testingNotif = false
                                            }
                                        }
                                    },
                                    enabled = !testingNotif,
                                    shape = RoundedCornerShape(10.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = p.accentEmerald, contentColor = Color.White),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(38.dp)
                                        .rtlButtonShimmer(busy = testingNotif, shape = RoundedCornerShape(10.dp))
                                ) {
                                    Icon(AppIcons.Bell, null, modifier = Modifier.size(14.dp))
                                    Spacer(Modifier.width(5.dp))
                                    Text("تجربة إشعار مصوّر", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                OutlinedButton(
                                    onClick = {
                                        runCatching {
                                            val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                                                putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            }
                                            ctx.startActivity(intent)
                                        }.onFailure {
                                            onToast("تعذر فتح إعدادات إشعارات النظام")
                                        }
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    border = BorderStroke(1.dp, p.border),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(38.dp)
                                ) {
                                    Icon(AppIcons.Settings, null, modifier = Modifier.size(14.dp), tint = p.textMain)
                                    Spacer(Modifier.width(5.dp))
                                    Text("قنوات النظام", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = p.textMain, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                        }

                        // PC Connection Card (clean, everyday labels — no Server URL / API Token / SHA-256 hex clutter!)
                        item(key = "set_conn_pc_sync", contentType = "card") {
                        SettingsSectionCard(
                            icon = AppIcons.Monitor,
                            title = "الربط مع الكمبيوتر",
                            subtitle = "اختياري — لمشاركة البث ومزامنة الوجوه"
                        ) {
                            OutlinedTextField(
                                value = url, onValueChange = { url = it },
                                label = { Text("عنوان الكمبيوتر") },
                                singleLine = true, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedButton(
                                onClick = {
                                    if (discoveringLan) return@OutlinedButton
                                    discoveringLan = true
                                    scope.launch {
                                        try {
                                            val found = DoorApiClient.discoverWorkingServerUrl(url)
                                            if (found != null) {
                                                url = found
                                                tlsPinTick++
                                                onToast("تم العثور على الكمبيوتر")
                                            } else {
                                                onToast("لم يتم العثور على الكمبيوتر في الشبكة")
                                            }
                                        } finally {
                                            discoveringLan = false
                                        }
                                    }
                                },
                                enabled = !discoveringLan,
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(38.dp)
                                    .rtlButtonShimmer(busy = discoveringLan, shape = RoundedCornerShape(10.dp))
                            ) {
                                Icon(AppIcons.Wifi, contentDescription = null, modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(if (discoveringLan) "جاري البحث..." else "بحث تلقائي عن الكمبيوتر", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                            }
                            OutlinedTextField(
                                value = token, onValueChange = { token = it },
                                label = { Text("رمز الربط مع الكمبيوتر") },
                                visualTransformation = if (showApiToken) VisualTransformation.None else PasswordVisualTransformation(),
                                trailingIcon = {
                                    TextButton(
                                        onClick = {
                                            if (showApiToken) {
                                                showApiToken = false
                                            } else {
                                                runWithSecretsReAuth(
                                                    title = "إظهار رمز الربط",
                                                    subtitle = "تحقق من هويتك قبل عرض رمز الربط مع الكمبيوتر"
                                                ) { showApiToken = true }
                                            }
                                        }
                                    ) {
                                        Text(if (showApiToken) "إخفاء" else "إظهار", fontSize = 11.sp)
                                    }
                                },
                                singleLine = true, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()
                            )
                            if (!pinnedTlsHex.isNullOrBlank()) {
                                var resettingPin by remember { mutableStateOf(false) }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("توثيق الاتصال بالكمبيوتر مفعّل", fontSize = 11.5.sp, color = p.accentEmerald, fontWeight = FontWeight.Medium)
                                    TextButton(
                                        onClick = {
                                            if (resettingPin) return@TextButton
                                            resettingPin = true
                                            scope.launch {
                                                try {
                                                    withContext(Dispatchers.IO) { LanTlsTrust.resetLanTlsPin(ctx, url) }
                                                    tlsPinTick++
                                                    onToast("تمت إعادة ضبط التوثيق")
                                                } finally {
                                                    resettingPin = false
                                                }
                                            }
                                        },
                                        enabled = !resettingPin,
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                        modifier = Modifier.rtlButtonShimmer(busy = resettingPin, shape = RoundedCornerShape(8.dp))
                                    ) {
                                        Text(if (resettingPin) "جاري الضبط..." else "إعادة ضبط", fontSize = 11.sp, color = p.dangerRed, fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                            var savingConn by remember { mutableStateOf(false) }
                            Button(
                                onClick = {
                                    if (savingConn) return@Button
                                    savingConn = true
                                    scope.launch {
                                        try {
                                            onSaveLocal(buildCurrentCfg(), true)
                                            delay(260L)
                                        } finally {
                                            savingConn = false
                                        }
                                    }
                                },
                                enabled = !savingConn,
                                colors = ButtonDefaults.buttonColors(containerColor = p.activePill, contentColor = p.activePillText),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(44.dp)
                                    .rtlButtonShimmer(busy = savingConn, shape = RoundedCornerShape(12.dp))
                            ) {
                                Icon(AppIcons.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(if (savingConn) "جاري الحفظ..." else "حفظ إعدادات الاتصال", fontWeight = FontWeight.Bold)
                            }
                        }
                        }
                    }

                    // ==================== TAB 2: CAMERA PAIRING & FAMILY TRANSFER ====================
                    SettingsTab.CLOUD -> {
                        item(key = "set_cloud_creds", contentType = "card") {
                        SkeletonTransition(
                            isLoading = !credsLoaded,
                            skeleton = { SettingsFieldsSkeleton(fieldCount = 5) }
                        ) {
                            val hasKeys = tAccessId.isNotBlank() && tAccessSecret.isNotBlank()
                            SettingsSectionCard(
                                icon = AppIcons.ShieldAlert,
                                title = "بيانات ربط الكاميرا",
                                subtitle = if (hasKeys) "محفوظة بأمان على الهاتف" else "أدخل البيانات لتشغيل الكاميرا",
                                badge = {
                                    Surface(
                                        onClick = {
                                            if (showTuyaFields) {
                                                showTuyaFields = false
                                            } else {
                                                runWithSecretsReAuth(
                                                    title = "تعديل بيانات ربط الكاميرا",
                                                    subtitle = "تحقق من هويتك قبل عرض أو تعديل مفاتيح الكاميرا السرية"
                                                ) { showTuyaFields = true }
                                            }
                                        },
                                        shape = RoundedCornerShape(999.dp),
                                        color = p.surface2,
                                        border = BorderStroke(1.dp, p.border)
                                    ) {
                                        Text(
                                            if (showTuyaFields) "إخفاء" else "تعديل",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = p.textMain,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                        )
                                    }
                                }
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(if (hasKeys) p.accentEmerald else p.warnAmber)
                                    )
                                    Text(
                                        text = if (hasKeys) "الكاميرا مربوطة وجاهزة" else "لم يتم ربط الكاميرا بعد",
                                        fontSize = 12.sp,
                                        color = if (hasKeys) p.accentEmerald else p.warnAmber,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }

                                if (showTuyaFields) {
                                    OutlinedTextField(value = tEndpoint, onValueChange = { tEndpoint = it }, label = { Text("عنوان الخادم") }, singleLine = true, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth())
                                    OutlinedTextField(value = tAccessId, onValueChange = { tAccessId = it }, label = { Text("معرّف الحساب") }, singleLine = true, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth())
                                    OutlinedTextField(
                                        value = tAccessSecret, onValueChange = { tAccessSecret = it },
                                        label = { Text("المفتاح السري") },
                                        visualTransformation = PasswordVisualTransformation(),
                                        singleLine = true, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()
                                    )
                                    OutlinedTextField(value = tUid, onValueChange = { tUid = it }, label = { Text("معرّف المستخدم") }, singleLine = true, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth())
                                    OutlinedTextField(value = tDeviceId, onValueChange = { tDeviceId = it }, label = { Text("معرّف الكاميرا") }, singleLine = true, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth())
                                    OutlinedTextField(value = tOpenScene, onValueChange = { tOpenScene = it }, label = { Text("معرّف الفتح البديل (اختياري)") }, singleLine = true, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth())

                                    Button(
                                        onClick = {
                                            if (savingTuya) return@Button
                                            val normalizedEndpoint = tEndpoint.trim().ifBlank { "https://openapi.tuyaeu.com" }
                                            if (!normalizedEndpoint.startsWith("https://", ignoreCase = true) || normalizedEndpoint.length <= 10) {
                                                onToast("يجب أن يبدأ عنوان الخادم بـ https:// لحماية البيانات")
                                                return@Button
                                            }
                                            val nextCreds = TuyaCredentials(
                                                endpoint = normalizedEndpoint,
                                                accessId = tAccessId.trim(),
                                                accessSecret = tAccessSecret.trim(),
                                                uid = tUid.trim(),
                                                deviceId = tDeviceId.trim(),
                                                openSceneId = tOpenScene.trim(),
                                                doorCloseEnabled = closeEnabled,
                                                doorCloseDeviceId = closeDevId.trim().ifBlank { tDeviceId.trim() },
                                                doorCloseDpCode = closeDpCode.trim().ifBlank { "accessory_lock2" }
                                            )
                                            savingTuya = true
                                            scope.launch {
                                                try {
                                                    withContext(Dispatchers.IO) { SecureCredentialsStore.save(ctx, nextCreds) }
                                                    TuyaCloudClient.invalidateToken()
                                                    DoorRepository.clearTransientCaches()
                                                    onSaveLocal(buildCurrentCfg(), false)
                                                    onRefresh()
                                                    onToast("تم حفظ بيانات ربط الكاميرا")
                                                } finally {
                                                    savingTuya = false
                                                }
                                            }
                                        },
                                        enabled = !savingTuya,
                                        colors = ButtonDefaults.buttonColors(containerColor = p.activePill, contentColor = p.activePillText),
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(44.dp)
                                            .rtlButtonShimmer(busy = savingTuya, shape = RoundedCornerShape(12.dp))
                                    ) {
                                        Icon(AppIcons.Save, contentDescription = null, modifier = Modifier.size(17.dp))
                                        Spacer(Modifier.width(7.dp))
                                        Text(if (savingTuya) "جاري الحفظ..." else "حفظ بيانات الربط", fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        }
                        }

                        // Family Phone Transfer Card
                        item(key = "set_cloud_transfer", contentType = "card") {
                        SettingsSectionCard(
                            icon = AppIcons.Zap,
                            title = "نقل الإعدادات لهاتف آخر",
                            subtitle = "مشاركة سريعة وآمنة برمز حماية"
                        ) {
                            OutlinedTextField(
                                value = provPin, onValueChange = { provPin = it },
                                label = { Text("رمز الحماية (6 خانات على الأقل)") },
                                visualTransformation = if (showProvPin) VisualTransformation.None else PasswordVisualTransformation(),
                                trailingIcon = {
                                    TextButton(onClick = { showProvPin = !showProvPin }) {
                                        Text(if (showProvPin) "إخفاء" else "إظهار", fontSize = 11.sp)
                                    }
                                },
                                singleLine = true, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = importCredsText, onValueChange = { importCredsText = it },
                                label = { Text("الصق رمز الإعدادات هنا") },
                                singleLine = true, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                OutlinedButton(
                                    onClick = {
                                        val pinClean = provPin.trim()
                                        if (pinClean.length < SecurityCrypto.MIN_PIN_LENGTH) {
                                            onToast("أدخل رمز حماية من ${SecurityCrypto.MIN_PIN_LENGTH} خانات على الأقل")
                                            return@OutlinedButton
                                        }
                                        runWithSecretsReAuth(
                                            title = "تأكيد نقل الإعدادات",
                                            subtitle = "تحقق من هويتك قبل نسخ حزمة بيانات الكاميرا المشفّرة"
                                        ) {
                                            provPinBusy = true
                                            scope.launch {
                                                try {
                                                    // Off-main-thread Keystore load + PIN encryption (ZERO Binder IPC on UI thread!)
                                                    val cur = withContext(Dispatchers.IO) { SecureCredentialsStore.load(ctx) }
                                                    if (!cur.isConfigured()) {
                                                        onToast("لا توجد بيانات محفوظة للنقل")
                                                        return@launch
                                                    }
                                                    val code = withContext(Dispatchers.Default) {
                                                        SecureCredentialsStore.exportWithPin(cur, pinClean)
                                                    }
                                                    copySensitiveToClipboard(ctx, "SmartDoorCam Encrypted Credentials", code)
                                                    onToast("تم نسخ رمز النقل — الصقه في الهاتف الآخر")
                                                } finally {
                                                    provPinBusy = false
                                                }
                                            }
                                        }
                                    },
                                    enabled = !provPinBusy,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(42.dp)
                                        .rtlButtonShimmer(busy = provPinBusy, shape = RoundedCornerShape(12.dp))
                                ) { Text(if (provPinBusy) "جاري التجهيز..." else "نسخ رمز النقل", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                                Button(
                                    onClick = {
                                        if (importCredsText.isBlank()) {
                                            onToast("الصق رمز الإعدادات أولاً")
                                            return@Button
                                        }
                                        val pinClean = provPin.trim()
                                        if (pinClean.isEmpty()) {
                                            onToast("أدخل رمز الحماية أولاً")
                                            return@Button
                                        }
                                        provPinBusy = true
                                        scope.launch {
                                            try {
                                                val dec = withContext(Dispatchers.Default) {
                                                    SecureCredentialsStore.importWithPin(importCredsText, pinClean)
                                                }
                                                if (dec != null && dec.isConfigured()) {
                                                    withContext(Dispatchers.IO) { SecureCredentialsStore.save(ctx, dec) }
                                                    tEndpoint = dec.endpoint; tAccessId = dec.accessId; tAccessSecret = dec.accessSecret
                                                    tUid = dec.uid; tDeviceId = dec.deviceId; tOpenScene = dec.openSceneId
                                                    TuyaCloudClient.invalidateToken()
                                                    DoorRepository.clearTransientCaches()
                                                    importCredsText = ""
                                                    provPin = ""
                                                    onSaveLocal(buildCurrentCfg(), false)
                                                    onRefresh()
                                                    onToast("تم استيراد الإعدادات بنجاح")
                                                } else {
                                                    onToast("الرمز غير صحيح — تحقق من رمز الحماية")
                                                }
                                            } finally {
                                                provPinBusy = false
                                            }
                                        }
                                    },
                                    enabled = !provPinBusy,
                                    colors = ButtonDefaults.buttonColors(containerColor = p.activePill, contentColor = p.activePillText),
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(42.dp)
                                        .rtlButtonShimmer(busy = provPinBusy, shape = RoundedCornerShape(12.dp))
                                ) { Text("استيراد وتفعيل", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                            }
                        }
                        }
                    }

                    // ==================== TAB 3: DOOR SAFETY & SMART DETECTION ====================
                    SettingsTab.DOOR -> {
                        item(key = "set_door_applock", contentType = "card") {
                            AppLockSettingsCard(onToast = onToast)
                        }

                        item(key = "set_door_safety", contentType = "card") {
                        SettingsSectionCard(
                            icon = AppIcons.LockOpen,
                            title = "أمان الباب والذكاء",
                            subtitle = "حماية الفتح عن بُعد والتعرف على الوجوه"
                        ) {
                            SettingSwitchRow(
                                title = "تأكيد الفتح عبر بيانات الجوال",
                                subtitle = "يمنع فتح الباب بالخطأ خارج المنزل",
                                checked = confirmCell,
                                onCheckedChange = { confirmCell = it; onSaveLocal(buildCurrentCfg().copy(confirmOnCellular = it), true) }
                            )
                            HorizontalDivider(color = p.border.copy(alpha = 0.5f))
                            SettingSwitchRow(
                                title = "الضغط المطوّل لفتح الباب",
                                subtitle = "لتجنب الضغط غير المقصود",
                                checked = holdSafe,
                                onCheckedChange = { holdSafe = it; onSaveLocal(buildCurrentCfg().copy(safeHoldToOpen = it), true) }
                            )
                            HorizontalDivider(color = p.border.copy(alpha = 0.5f))
                            SettingSwitchRow(
                                title = "التعرف الذكي على الوجوه والحركة",
                                subtitle = "تفعيل تنبيهات الوجوه والسلوك المريب",
                                checked = onDevAi,
                                onCheckedChange = { onDevAi = it; onSaveLocal(buildCurrentCfg().copy(onDeviceAiEnabled = it), true) }
                            )
                        }
                        }

                        item(key = "set_door_close", contentType = "card") {
                        val saveDoorCloseNow: (Boolean) -> Unit = { enabledVal ->
                            val devIdTrim = closeDevId.trim()
                            val dpCodeTrim = closeDpCode.trim()
                            savingDoorClose = true
                            scope.launch {
                                try {
                                    val clone = withContext(Dispatchers.IO) {
                                        val baseCfg = fullConfig ?: LocalMediaStore.loadSettings(ctx)
                                        val c = JSONObject(baseCfg.toString())
                                        val closeObj = c.optJSONObject("door_close") ?: JSONObject()
                                        closeObj.put("enabled", enabledVal)
                                        closeObj.put("device_id", devIdTrim)
                                        closeObj.put("dp_code", dpCodeTrim)
                                        c.put("door_close", closeObj)
                                        c
                                    }
                                    onSaveServerConfig(clone)
                                    doorCloseDirty = false
                                } finally {
                                    savingDoorClose = false
                                }
                            }
                        }

                        if (fullConfig == null && !loadingState.initialLocalLoaded) {
                            SettingsCardRowsSkeleton(rowCount = 2)
                        } else {
                            SettingsSectionCard(
                                icon = AppIcons.Lock,
                                title = "زر غلق الباب",
                                subtitle = "لربط قفل إضافي للغلق"
                            ) {
                                SettingSwitchRow(
                                    title = "تفعيل زر غلق الباب",
                                    subtitle = "يظهر بجانب زر فتح الباب",
                                    checked = closeEnabled,
                                    busy = savingDoorClose,
                                    onCheckedChange = {
                                        closeEnabled = it
                                        saveDoorCloseNow(it)
                                    }
                                )
                                if (closeEnabled) {
                                    OutlinedTextField(
                                        value = closeDevId, onValueChange = { closeDevId = it; doorCloseDirty = true },
                                        label = { Text("معرّف قفل الغلق") },
                                        singleLine = true, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()
                                    )
                                    OutlinedTextField(
                                        value = closeDpCode, onValueChange = { closeDpCode = it; doorCloseDirty = true },
                                        label = { Text("رمز أمر الغلق") },
                                        singleLine = true, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()
                                    )
                                    Button(
                                        onClick = { saveDoorCloseNow(closeEnabled) },
                                        enabled = !savingDoorClose,
                                        colors = ButtonDefaults.buttonColors(containerColor = p.activePill, contentColor = p.activePillText),
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(44.dp)
                                            .rtlButtonShimmer(busy = savingDoorClose, shape = RoundedCornerShape(12.dp))
                                    ) {
                                        Icon(AppIcons.Save, contentDescription = null, modifier = Modifier.size(17.dp))
                                        Spacer(Modifier.width(8.dp))
                                        Text(if (savingDoorClose) "جاري الحفظ..." else "حفظ إعدادات الغلق", fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        }
                        }
                    }

                    // ==================== TAB 4: CAMERA POWER & HARDWARE CONTROLS ====================
                    SettingsTab.POWER -> {
                        item(key = "set_power_battery", contentType = "card") {
                            BatteryBackgroundStatusCard(onToast = onToast)
                        }

                        item(key = "set_power_controls", contentType = "card") {
                        SkeletonTransition(
                            isLoading = health == null && !loadingState.initialHealthLoaded,
                            skeleton = {
                                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    SettingsCardRowsSkeleton(rowCount = 2)
                                    SettingsCardRowsSkeleton(rowCount = 4)
                                }
                            }
                        ) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        val camOnline = health?.deviceOnline == true
                        val sdTotal = health?.sdTotalGb ?: 0.0
                        val sdFree = health?.sdFreeGb ?: 0.0
                        val sdUsed = (sdTotal - sdFree).coerceAtLeast(0.0)
                        val sdUsedRatio = if (sdTotal > 0.01) (sdUsed / sdTotal).toFloat().coerceIn(0f, 1f) else 0f

                        SettingsSectionCard(
                            icon = AppIcons.Activity,
                            title = "حالة الكاميرا والذاكرة",
                            badge = {
                                Surface(
                                    shape = RoundedCornerShape(999.dp),
                                    color = (if (camOnline) p.accentEmerald else p.dangerRed).copy(alpha = 0.14f)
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
                                                .background(if (camOnline) p.accentEmerald else p.dangerRed)
                                        )
                                        Text(
                                            if (camOnline) "متصلة" else "غير متصلة",
                                            fontSize = 10.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = if (camOnline) p.accentEmerald else p.dangerRed
                                        )
                                    }
                                }
                            }
                        ) {
                            Text(
                                text = if (camOnline) {
                                    "الكاميرا متصلة ويمكن التحكم بها عن بُعد."
                                } else {
                                    "الكاميرا غير متصلة حالياً — تأكد من الكهرباء والإنترنت."
                                },
                                fontSize = 11.5.sp,
                                color = if (camOnline) p.textMuted else p.dangerRed,
                                lineHeight = 17.sp
                            )

                            if (sdTotal > 0.0) {
                                HorizontalDivider(color = p.border.copy(alpha = 0.5f))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("بطاقة الذاكرة", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = p.textMain)
                                    Text(
                                        text = String.format(java.util.Locale.US, "متاح %.1f GB من %.1f GB", sdFree, sdTotal),
                                        fontSize = 11.sp,
                                        color = p.textMuted
                                    )
                                }
                                LinearProgressIndicator(
                                    progress = { sdUsedRatio },
                                    color = if (sdUsedRatio > 0.85f) p.warnAmber else p.accentEmerald,
                                    trackColor = p.surface2,
                                    modifier = Modifier.fillMaxWidth().height(7.dp).clip(RoundedCornerShape(999.dp))
                                )
                            }
                        }

                        SettingsSectionCard(
                            icon = AppIcons.Zap,
                            title = "توفير الطاقة والشبكة",
                            subtitle = "حماية الكاميرا من الحرارة وتحسين ثبات البث"
                        ) {
                            SettingSwitchRow(
                                title = "وضع توفير البطارية والطاقة",
                                subtitle = "يقلل الفحص أثناء السكون لحماية البطارية والحرارة",
                                checked = powerSave,
                                onCheckedChange = {
                                    powerSave = it
                                    onSaveLocal(buildCurrentCfg().copy(powerSaveMode = it), true)
                                }
                            )
                            HorizontalDivider(color = p.border.copy(alpha = 0.5f))
                            SettingSwitchRow(
                                title = "تحسين الاتصال على بيانات الجوال",
                                subtitle = "مسار بديل لثبات البث عند ضعف شبكة الجوال",
                                checked = preferRelay,
                                onCheckedChange = {
                                    preferRelay = it
                                    onSaveLocal(buildCurrentCfg().copy(preferTurnRelay = it), true)
                                }
                            )
                            HorizontalDivider(color = p.border.copy(alpha = 0.5f))
                            Text(
                                "إيقاف البث التلقائي عند تركه مفتوحاً",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = p.textMain
                            )
                            Text(
                                "يغلق البث تلقائياً لحماية الكاميرا والبطارية",
                                fontSize = 11.sp,
                                color = p.textMuted,
                                lineHeight = 16.sp
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                listOf(0 to "معطّل", 5 to "5 د", 10 to "10 د", 15 to "15 د").forEach { (mins, lbl) ->
                                    val act = autoDisconnectMin == mins
                                    Surface(
                                        onClick = {
                                            autoDisconnectMin = mins
                                            onSaveLocal(buildCurrentCfg().copy(autoDisconnectMinutes = mins), true)
                                        },
                                        shape = RoundedCornerShape(10.dp),
                                        color = if (act) p.activePill else p.surface2,
                                        border = BorderStroke(1.dp, if (act) Color.Transparent else p.border),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text(
                                            text = lbl,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = if (act) p.activePillText else p.textMuted,
                                            textAlign = TextAlign.Center,
                                            modifier = Modifier.padding(vertical = 8.dp),
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }

                        SettingsPowerRebootCard(
                            onRequestConfirmReboot = { confirmRebootDialog = true }
                        )

                        SettingsSectionCard(
                            icon = AppIcons.Video,
                            title = "إعدادات الكاميرا"
                        ) {
                            val toggleCamDp: (String, Boolean, String) -> Unit = { code, nextVal, titleAr ->
                                if (togglingDp == null) {
                                    togglingDp = code
                                    scope.launch {
                                        val ok = DoorRepository.toggleProperty(ctx, buildCurrentCfg(), code, nextVal)
                                        togglingDp = null
                                        if (ok) {
                                            onToast("تم ${if (nextVal) "تفعيل" else "إيقاف"} $titleAr")
                                            onRefresh()
                                        } else {
                                            onToast("تعذر تحديث $titleAr")
                                        }
                                    }
                                }
                            }

                            SettingSwitchRow(
                                title = "التسجيل على بطاقة الذاكرة",
                                subtitle = "الحفظ داخل ذاكرة الكاميرا",
                                checked = health?.recordSwitch == true,
                                enabled = togglingDp == null,
                                busy = togglingDp == "record_switch",
                                onCheckedChange = { toggleCamDp("record_switch", it, "التسجيل على الذاكرة") }
                            )
                            HorizontalDivider(color = p.border.copy(alpha = 0.5f))
                            SettingSwitchRow(
                                title = "كشف الحركة",
                                subtitle = "رصد الحركة أمام الباب",
                                checked = health?.motionSwitch == true,
                                enabled = togglingDp == null,
                                busy = togglingDp == "motion_switch",
                                onCheckedChange = { toggleCamDp("motion_switch", it, "كشف الحركة") }
                            )
                            HorizontalDivider(color = p.border.copy(alpha = 0.5f))
                            SettingSwitchRow(
                                title = "قلب الصورة",
                                subtitle = "تدوير الصورة عند التركيب المقلوب",
                                checked = health?.basicFlip == true,
                                enabled = togglingDp == null,
                                busy = togglingDp == "basic_flip",
                                onCheckedChange = { toggleCamDp("basic_flip", it, "قلب الصورة") }
                            )
                            HorizontalDivider(color = p.border.copy(alpha = 0.5f))
                            SettingSwitchRow(
                                title = "إظهار الوقت والتاريخ",
                                subtitle = "عرض الساعة والتاريخ على الفيديو",
                                checked = health?.basicOsd == true,
                                enabled = togglingDp == null,
                                busy = togglingDp == "basic_osd",
                                onCheckedChange = { toggleCamDp("basic_osd", it, "علامة الوقت") }
                            )
                        }
                        }
                        }
                        }
                    }

                    // ==================== TAB 5: APPEARANCE & FLOATING DOCK ====================
                    SettingsTab.APPEARANCE -> {
                        item(key = "set_app_theme", contentType = "card") {
                        SettingsSectionCard(
                            icon = if (darkMode) AppIcons.Moon else AppIcons.Sun,
                            title = "مظهر التطبيق"
                        ) {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                listOf(
                                    false to Triple("الوضع النهاري", "تصميم فاتح واضح", AppIcons.Sun),
                                    true to Triple("الوضع الليلي", "تصميم داكن مريح للعين", AppIcons.Moon)
                                ).forEach { (isDarkChoice, meta) ->
                                    val active = darkMode == isDarkChoice
                                    Surface(
                                        onClick = {
                                            darkMode = isDarkChoice
                                            onSaveLocal(buildCurrentCfg().copy(darkMode = isDarkChoice), true)
                                        },
                                        shape = RoundedCornerShape(14.dp),
                                        color = if (active) p.activePill else p.surface2,
                                        border = BorderStroke(1.dp, if (active) Color.Transparent else p.border),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(vertical = 14.dp, horizontal = 10.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Icon(
                                                meta.third,
                                                contentDescription = null,
                                                tint = if (active) p.activePillText else p.textMain,
                                                modifier = Modifier.size(22.dp)
                                            )
                                            Text(
                                                meta.first,
                                                fontSize = 12.5.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = if (active) p.activePillText else p.textMain
                                            )
                                            Text(
                                                meta.second,
                                                fontSize = 10.5.sp,
                                                color = if (active) p.activePillText.copy(alpha = 0.8f) else p.textMuted,
                                                textAlign = TextAlign.Center
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        }

                        item(key = "set_app_dock", contentType = "card") {
                        SettingsSectionCard(
                            icon = if (navPos == "top") AppIcons.DockTop else AppIcons.DockBottom,
                            title = "موقع الشريط العائم"
                        ) {
                            Text(
                                "اسحب الشريط العائم للأعلى أو الأسفل مباشرة لتبديل مكانه تلقائياً",
                                fontSize = 11.5.sp,
                                color = p.textMuted
                            )
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                listOf(
                                    "bottom" to Triple("في الأسفل", "الافتراضي", AppIcons.DockBottom),
                                    "top" to Triple("في الأعلى", "تحت العنوان", AppIcons.DockTop)
                                ).forEach { (pos, meta) ->
                                    val active = navPos == pos
                                    Surface(
                                        onClick = {
                                            navPos = pos
                                            onSaveLocal(buildCurrentCfg().copy(navBarPosition = pos), true)
                                        },
                                        shape = RoundedCornerShape(14.dp),
                                        color = if (active) p.activePill else p.surface2,
                                        border = BorderStroke(1.dp, if (active) Color.Transparent else p.border),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(vertical = 14.dp, horizontal = 10.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Icon(
                                                meta.third,
                                                contentDescription = null,
                                                tint = if (active) p.activePillText else p.textMain,
                                                modifier = Modifier.size(22.dp)
                                            )
                                            Text(
                                                meta.first,
                                                fontSize = 12.5.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = if (active) p.activePillText else p.textMain
                                            )
                                            Text(
                                                meta.second,
                                                fontSize = 10.5.sp,
                                                color = if (active) p.activePillText.copy(alpha = 0.8f) else p.textMuted,
                                                textAlign = TextAlign.Center
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        }

                        item(key = "set_app_motion", contentType = "card") {
                        SettingsSectionCard(
                            icon = AppIcons.Zap,
                            title = "الحركة والأنيميشن",
                            subtitle = "التحكم في سرعة وتأثيرات الانتقال"
                        ) {
                            SettingSwitchRow(
                                title = "إيقاف الأنيميشن",
                                subtitle = "حركة فورية بدون تأثيرات لتسريع الاستجابة",
                                checked = disableAnimations,
                                onCheckedChange = {
                                    disableAnimations = it
                                    onSaveLocal(buildCurrentCfg().copy(disableAnimations = it), true)
                                }
                            )
                        }
                        }
                    }

                    // ==================== TAB 6: APP UPDATES (GITHUB RELEASES) ====================
                    SettingsTab.UPDATES -> {
                        item(key = "set_updates", contentType = "card") {
                        SettingsUpdatesTabContent(
                            autoCheckUpdates = autoCheckUpdates,
                            onToggleAutoCheck = { enabled ->
                                autoCheckUpdates = enabled
                                onSaveLocal(buildCurrentCfg().copy(autoCheckUpdates = enabled), true)
                            },
                            onToast = onToast
                        )
                        }
                    }
                }
            }
        }
    }

    // Reboot Confirmation Dialog (clean everyday wording — guaranteed 12.dp spaced buttons!)
    if (confirmRebootDialog) {
        SmartActionDialog(
            title = "إعادة تشغيل الكاميرا",
            icon = AppIcons.Power,
            isDanger = true,
            bodyText = "ستُعاد تشغيل الكاميرا وتعود للعمل خلال 25 ثانية تقريباً دون حذف أي إعدادات أو تسجيلات.",
            onDismiss = { confirmRebootDialog = false },
            confirmLabel = "نعم، أعد التشغيل",
            onConfirm = {
                confirmRebootDialog = false
                onPauseStream()
                CameraRebootController.startReboot(
                    context = ctx,
                    cfg = buildCurrentCfg(),
                    autoReconnectOnFinish = false,
                    onFeedback = onToast
                )
            }
        ) {
            if (health?.deviceOnline == false) {
                Text(
                    "تنبيه: الكاميرا غير متصلة بالإنترنت حالياً؛ إذا لم تستجب افصل الكهرباء وأعد توصيلها.",
                    color = p.dangerRed,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    lineHeight = 17.sp
                )
            }
        }
    }
}

/** Isolated zoom indicator so 60/120fps pinch/zoom never recomposes the root MediaPreviewDialog or TextureView. */
@Composable
private fun BoxScope.MediaPreviewZoomOverlay(
    zoomAnim: Animatable<Float, AnimationVector1D>,
    onReset: () -> Unit
) {
    val p = LocalAppPalette.current
    val isZoomed by remember(zoomAnim) { derivedStateOf { zoomAnim.value > 1.05f } }
    if (isZoomed) {
        Surface(
            onClick = onReset,
            shape = RoundedCornerShape(999.dp),
            color = p.accentEmerald.copy(alpha = 0.88f),
            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.4f)),
            modifier = Modifier.align(Alignment.TopEnd).padding(8.dp)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(AppIcons.ZoomIn, contentDescription = null, tint = Color.White, modifier = Modifier.size(13.dp))
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Text(
                        text = String.format(java.util.Locale.US, "%.1fx", zoomAnim.value),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                }
                Text("• ضبط", fontSize = 10.5.sp, fontWeight = FontWeight.Bold, color = Color.White)
            }
        }
    } else {
        Surface(
            shape = RoundedCornerShape(999.dp),
            color = Color.Black.copy(alpha = 0.52f),
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp)
        ) {
            Text(
                text = "انقر مرتين أو بإصبعين للتقريب وإصبع واحد للتنقل",
                color = Color.White.copy(alpha = 0.82f),
                fontSize = 10.sp,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp)
            )
        }
    }
}

/** Isolated video controls bar so 7fps currentPosition ticks ONLY recompose this tiny strip (zero TextureView churn!). */
@Composable
private fun MediaPreviewVideoControlsBar(
    mediaPlayerProvider: () -> MediaPlayer?,
    vidReady: Boolean,
    vidPlaying: Boolean,
    vidMuted: Boolean,
    vidDurationSec: Float,
    expandedFullscreen: Boolean,
    onPlayingSynced: (Boolean) -> Unit,
    onTogglePlay: () -> Unit,
    onSeek: (Float) -> Unit,
    onToggleMute: () -> Unit
) {
    val p = LocalAppPalette.current
    var vidCurrentSec by remember { mutableFloatStateOf(0f) }
    var userScrubbing by remember { mutableStateOf(false) }
    var scrubSec by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(vidReady, vidPlaying) {
        if (!vidReady) return@LaunchedEffect
        while (vidReady) {
            val mp = mediaPlayerProvider()
            if (mp != null && !userScrubbing) {
                runCatching {
                    vidCurrentSec = (mp.currentPosition / 1000f).coerceAtLeast(0f)
                    val playingNow = mp.isPlaying
                    if (playingNow != vidPlaying) onPlayingSynced(playingNow)
                }
            }
            delay(if (vidPlaying) 140L else 400L)
        }
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (expandedFullscreen) Color(0xFF141920) else p.surface2,
        border = BorderStroke(1.dp, if (expandedFullscreen) Color.White.copy(alpha = 0.14f) else p.border),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            IconButton(
                onClick = onTogglePlay,
                modifier = Modifier.size(34.dp)
            ) {
                Icon(
                    if (vidPlaying) AppIcons.Pause else AppIcons.Play,
                    contentDescription = if (vidPlaying) "إيقاف مؤقت" else "تشغيل",
                    tint = p.accentEmerald,
                    modifier = Modifier.size(18.dp)
                )
            }
            val maxDur = vidDurationSec.coerceAtLeast(0.1f)
            val shownSec = if (userScrubbing) scrubSec else vidCurrentSec.coerceIn(0f, maxDur)
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = TimeFormatters.formatMediaDuration(shownSec),
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (expandedFullscreen) Color.White else p.textMain
                    )
                    val scrubSliderState = remember(maxDur) {
                        SliderState(value = shownSec.coerceIn(0f, maxDur), trackRange = 0f..maxDur)
                    }
                    if (!userScrubbing) {
                        scrubSliderState.value = shownSec.coerceIn(0f, maxDur)
                    }
                    Slider(
                        state = scrubSliderState,
                        onValueChange = {
                            scrubSliderState.value = it
                            userScrubbing = true
                            scrubSec = it
                        },
                        onValueChangeFinished = {
                            val targetSec = (if (userScrubbing) scrubSec else scrubSliderState.value).coerceIn(0f, maxDur)
                            userScrubbing = false
                            scrubSec = targetSec
                            vidCurrentSec = targetSec
                            onSeek(targetSec)
                        },
                        colors = SliderDefaults.colors(
                            thumbColor = p.accentEmerald,
                            activeTrackColor = p.accentEmerald,
                            inactiveTrackColor = p.borderStrong
                        ),
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = TimeFormatters.formatMediaDuration(vidDurationSec),
                        fontSize = 10.5.sp,
                        color = if (expandedFullscreen) Color(0xFFB4BDCB) else p.textMuted
                    )
                }
            }
            IconButton(
                onClick = onToggleMute,
                modifier = Modifier.size(34.dp)
            ) {
                Icon(
                    if (vidMuted) AppIcons.VolumeOff else AppIcons.VolumeOn,
                    contentDescription = if (vidMuted) "تشغيل الصوت" else "كتم الصوت",
                    tint = if (expandedFullscreen) Color.White else p.textMuted,
                    modifier = Modifier.size(17.dp)
                )
            }
        }
    }
}

/** Isolated Reboot Card collecting CameraRebootController.state locally (0 full SettingsPage recompositions!). */
@Composable
private fun SettingsPowerRebootCard(
    onRequestConfirmReboot: () -> Unit
) {
    val p = LocalAppPalette.current
    val rebootState by CameraRebootController.state.collectAsState()
    val rebootSending = rebootState.sending
    val rebootCountdownSec = if (rebootState.countdownActive) rebootState.remainingSec else 0

    SettingsSectionCard(
        icon = AppIcons.Power,
        title = "إعادة تشغيل الكاميرا",
        subtitle = "تنشيط الكاميرا دون حذف أي إعدادات أو تسجيلات"
    ) {
        if (rebootState.isRebooting) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = p.warnAmber.copy(alpha = 0.12f),
                border = BorderStroke(1.dp, p.warnAmber.copy(alpha = 0.45f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .rtlButtonShimmer(busy = rebootSending, shape = RoundedCornerShape(14.dp), highlightAlpha = 0.16f)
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
                            if (rebootSending) "جاري إرسال أمر إعادة التشغيل..." else "جاري إعادة تشغيل الكاميرا...",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = p.warnAmber
                        )
                        Text(
                            if (rebootSending) "..." else "${rebootCountdownSec}ث",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = p.warnAmber
                        )
                    }
                    LinearProgressIndicator(
                        progress = { if (rebootSending) 0.08f else rebootState.progress.coerceIn(0f, 1f) },
                        color = p.warnAmber,
                        trackColor = p.surface,
                        modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(999.dp))
                    )
                }
            }
        }

        Button(
            onClick = onRequestConfirmReboot,
            enabled = !rebootState.isRebooting,
            colors = ButtonDefaults.buttonColors(
                containerColor = p.dangerRed,
                contentColor = Color.White
            ),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(46.dp)
                .rtlButtonShimmer(busy = rebootSending, shape = RoundedCornerShape(12.dp))
        ) {
            Icon(AppIcons.Power, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                text = when {
                    rebootSending -> "جاري الإرسال..."
                    rebootCountdownSec > 0 -> "انتظر عودة الكاميرا (${rebootCountdownSec}ث)"
                    else -> "إعادة تشغيل الكاميرا الآن"
                },
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp
            )
        }
    }
}

private enum class FaceTransferTab(val label: String) {
    CLOUD_SYNC("مزامنة سحابية"),
    EXPORT("تصدير"),
    IMPORT("استيراد")
}

/**
 * Self-contained dialog for «نقل ومزامنة الوجوه» with 3 concentric tabs:
 * 1. «مزامنة سحابية» — Zero-Knowledge E2EE family cloud sync (local PBKDF2+HKDF passphrase + ~15-25KB thumbnails),
 *    with Automatic/Manual toggle on PRIMARY and instant pull/auto-receive on Family devices.
 * 2. «تصدير» — PIN-encrypted clipboard/file export & Wi-Fi PC sync.
 * 3. «استيراد» — PIN-encrypted clipboard/file import & merge.
 * Keeps all text inputs and `cloudStatus` collection scoped inside this dialog (0 FacesPage recompositions).
 */
@Composable
private fun FacesTransferAndSyncDialog(
    cfg: ServerConfig,
    facesCount: Int,
    lanSyncing: Boolean,
    onSaveConfig: (ServerConfig) -> Unit,
    onRequestProtectedExport: (() -> Unit) -> Unit,
    onToast: (String) -> Unit,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit
) {
    val p = LocalAppPalette.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val cloudStatus by FaceSyncManager.cloudStatus.collectAsState()
    val isPrimary = remember(cfg.deviceRole) { cfg.resolvedDeviceRole() == DeviceRole.PRIMARY }

    var activeTab by remember { mutableStateOf(FaceTransferTab.CLOUD_SYNC) }
    var sharePin by remember { mutableStateOf("") }
    var showSharePin by remember { mutableStateOf(false) }
    var facePinBusy by remember { mutableStateOf(false) }
    var importBlob by remember { mutableStateOf("") }

    var syncPassInput by remember { mutableStateOf("") }
    var showSyncPass by remember { mutableStateOf(false) }
    var savingPass by remember { mutableStateOf(false) }
    var confirmClearVault by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        FaceSyncManager.refreshCloudSyncStatus(ctx)
    }

    val importBundleFilePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        facePinBusy = true
        scope.launch {
            try {
                val pinClean = sharePin.trim()
                if (pinClean.isNotEmpty()) {
                    val (ok, msg) = withContext(Dispatchers.Default) {
                        FaceSyncManager.importEncryptedBundleFromUri(ctx, uri, pinClean)
                    }
                    onToast(msg)
                    if (ok) {
                        importBlob = ""
                        sharePin = ""
                        onDismiss()
                        onRefresh()
                        FaceSyncManager.notifyFacesMutated(ctx, cfg)
                    }
                } else {
                    val txt = withContext(Dispatchers.IO) {
                        runCatching {
                            ctx.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                        }.getOrNull()
                    }
                    if (!txt.isNullOrBlank()) {
                        importBlob = txt.trim()
                        onToast("تم تحميل الملف — أدخل رمز الحماية ثم اضغط «استيراد ودمج»")
                    } else {
                        onToast("تعذر قراءة ملف نقل الوجوه")
                    }
                }
            } finally {
                facePinBusy = false
            }
        }
    }

    val detectedValidBundle = remember(importBlob) {
        SecurityCrypto.sanitizeBundleToken(
            importBlob,
            listOf(
                FaceTransferEngine.BUNDLE_PREFIX_V3,
                FaceTransferEngine.BUNDLE_PREFIX_V2,
                FaceTransferEngine.BUNDLE_PREFIX_V1
            )
        ) != null
    }
    val anyBusy = facePinBusy || cloudStatus.busy || savingPass
    val typedSyncPassValid = remember(syncPassInput) { CloudFaceSyncEngine.isValidPassphrase(syncPassInput) }
    val hasUsableCloudPass = cloudStatus.hasPassphrase || typedSyncPassValid

    SmartActionDialog(
        title = "نقل ومزامنة الوجوه",
        icon = if (activeTab == FaceTransferTab.CLOUD_SYNC) AppIcons.ShieldCheck else AppIcons.Share,
        iconTint = if (activeTab == FaceTransferTab.CLOUD_SYNC) p.accentEmerald else p.accentBlue,
        confirmColor = if (activeTab == FaceTransferTab.CLOUD_SYNC && isPrimary) p.accentEmerald else p.activePill,
        confirmContentColor = if (activeTab == FaceTransferTab.CLOUD_SYNC && isPrimary) Color.White else p.activePillText,
        confirmEnabled = when (activeTab) {
            FaceTransferTab.CLOUD_SYNC -> if (isPrimary) {
                !anyBusy && facesCount > 0 && hasUsableCloudPass
            } else {
                !anyBusy && hasUsableCloudPass
            }
            FaceTransferTab.EXPORT -> !anyBusy && facesCount > 0 && SecurityCrypto.normalizePinDigits(sharePin).length >= SecurityCrypto.MIN_PIN_LENGTH
            FaceTransferTab.IMPORT -> !anyBusy && importBlob.isNotBlank() && sharePin.trim().isNotEmpty()
        },
        confirmBusy = when (activeTab) {
            FaceTransferTab.CLOUD_SYNC -> cloudStatus.busy || savingPass
            else -> facePinBusy
        },
        confirmLabel = when (activeTab) {
            FaceTransferTab.CLOUD_SYNC -> when {
                cloudStatus.busy && isPrimary -> "جاري الرفع..."
                cloudStatus.busy -> "جاري التحديث..."
                isPrimary -> "رفع ومزامنة الآن"
                else -> "سحب وتحديث الوجوه"
            }
            FaceTransferTab.EXPORT -> if (facePinBusy) "جاري التشفير..." else "نسخ رمز النقل"
            FaceTransferTab.IMPORT -> if (facePinBusy) "جاري الدمج..." else "استيراد ودمج الوجوه"
        },
        dismissLabel = "إغلاق",
        onDismiss = { if (!anyBusy) onDismiss() },
        onConfirm = {
            if (anyBusy) return@SmartActionDialog
            when (activeTab) {
                FaceTransferTab.CLOUD_SYNC -> {
                    scope.launch {
                        if (syncPassInput.isNotBlank()) {
                            savingPass = true
                            val (savedOk, savedMsg) = try {
                                FaceSyncManager.saveCloudSyncPassphrase(ctx, syncPassInput)
                            } finally {
                                savingPass = false
                            }
                            if (!savedOk) {
                                onToast(savedMsg)
                                return@launch
                            }
                            syncPassInput = ""
                        }
                        val effectiveCfg = if (!cfg.cloudFaceSyncEnabled) {
                            cfg.copy(cloudFaceSyncEnabled = true).also { onSaveConfig(it) }
                        } else {
                            cfg
                        }
                        val (ok, msg) = if (isPrimary) {
                            FaceSyncManager.pushFacesToCloud(ctx, effectiveCfg, manual = true)
                        } else {
                            FaceSyncManager.pullFacesFromCloud(ctx, effectiveCfg, manual = true)
                        }
                        if (msg.isNotBlank()) onToast(msg)
                        if (ok && !isPrimary) onRefresh()
                    }
                }
                FaceTransferTab.EXPORT -> {
                    val pinNorm = SecurityCrypto.normalizePinDigits(sharePin)
                    if (pinNorm.length < SecurityCrypto.MIN_PIN_LENGTH) {
                        onToast("أدخل رمز حماية من ${SecurityCrypto.MIN_PIN_LENGTH} خانات على الأقل")
                        return@SmartActionDialog
                    }
                    onRequestProtectedExport {
                        facePinBusy = true
                        scope.launch {
                            try {
                                val (ok, codeOrErr) = withContext(Dispatchers.Default) {
                                    FaceSyncManager.exportEncryptedBundleResult(ctx, pinNorm)
                                }
                                if (!ok) {
                                    onToast(codeOrErr)
                                } else {
                                    val copied = copySensitiveToClipboard(ctx, "SmartDoorCam Encrypted Faces", codeOrErr)
                                    if (copied) {
                                        onToast("تم نسخ رمز نقل الوجوه المضغوط ($facesCount وجه) — الصقه في الهاتف الآخر")
                                    } else {
                                        onToast("الحزمة كبيرة للحافظة — اضغط «مشاركة كملف مشفّر»")
                                    }
                                }
                            } finally {
                                facePinBusy = false
                            }
                        }
                    }
                }
                FaceTransferTab.IMPORT -> {
                    if (importBlob.isBlank()) {
                        onToast("الصق رمز النقل أو اختر ملف الحزمة أولاً")
                        return@SmartActionDialog
                    }
                    if (sharePin.trim().isEmpty()) {
                        onToast("أدخل رمز الحماية أولاً")
                        return@SmartActionDialog
                    }
                    facePinBusy = true
                    scope.launch {
                        try {
                            val (ok, msg) = withContext(Dispatchers.Default) {
                                FaceSyncManager.importEncryptedBundle(ctx, importBlob, sharePin.trim())
                            }
                            onToast(msg)
                            if (ok) {
                                importBlob = ""
                                sharePin = ""
                                onDismiss()
                                onRefresh()
                                FaceSyncManager.notifyFacesMutated(ctx, cfg)
                            }
                        } finally {
                            facePinBusy = false
                        }
                    }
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
            // Concentric 16/5/11 3-Tab Segmented Switcher: مزامنة سحابية | تصدير | استيراد
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = p.surface2,
                border = BorderStroke(1.dp, p.border)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(5.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    FaceTransferTab.entries.forEach { tab ->
                        val sel = activeTab == tab
                        Surface(
                            onClick = { if (!anyBusy) activeTab = tab },
                            shape = RoundedCornerShape(11.dp),
                            color = if (sel) p.activePill else Color.Transparent,
                            modifier = Modifier
                                .weight(if (tab == FaceTransferTab.CLOUD_SYNC) 1.35f else 0.9f)
                                .height(36.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 4.dp)) {
                                Text(
                                    text = tab.label,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (sel) p.activePillText else p.textMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            when (activeTab) {
                FaceTransferTab.CLOUD_SYNC -> {
                    // Zero-Knowledge E2EE Security Banner
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = p.accentEmerald.copy(alpha = 0.10f),
                        border = BorderStroke(1.dp, p.accentEmerald.copy(alpha = 0.30f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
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
                                        AppIcons.ShieldCheck,
                                        contentDescription = null,
                                        tint = p.accentEmerald,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "تشفير طرفي برمز عائلي محلي",
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = p.accentEmerald,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Surface(
                                        shape = RoundedCornerShape(999.dp),
                                        color = (if (isPrimary) p.accentEmerald else p.accentBlue).copy(alpha = 0.15f)
                                    ) {
                                        Text(
                                            text = if (isPrimary) "هاتف رئيسي" else "فرد عائلة",
                                            fontSize = 9.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = if (isPrimary) p.accentEmerald else p.accentBlue,
                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                                Text(
                                    text = "تُشفَّر الوجوه وصورها المصغّرة محلياً ولا يغادر الرمز أجهزتكم.",
                                    fontSize = 10.5.sp,
                                    color = p.textMuted,
                                    lineHeight = 14.5.sp
                                )
                            }
                        }
                    }

                    // Master Enable Toggle
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = p.surface2,
                        border = BorderStroke(1.dp, p.border),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp),
                            verticalArrangement = Arrangement.spacedBy(9.dp)
                        ) {
                            SettingSwitchRow(
                                title = if (isPrimary) "تفعيل المزامنة السحابية للوجوه" else "استقبال المزامنة السحابية",
                                subtitle = if (isPrimary) {
                                    "مشاركة شيفرات الوجوه وصورها مع أجهزة العائلة"
                                } else {
                                    "تحديث الوجوه والصور تلقائياً من الهاتف الرئيسي"
                                },
                                checked = cfg.cloudFaceSyncEnabled,
                                onCheckedChange = { enabled ->
                                    onSaveConfig(cfg.copy(cloudFaceSyncEnabled = enabled))
                                    onToast(if (enabled) "تم تفعيل المزامنة السحابية للوجوه" else "تم إيقاف المزامنة السحابية للوجوه")
                                }
                            )

                            // PRIMARY-Only Automatic vs Manual Sync Mode Selector
                            if (isPrimary) {
                                HorizontalDivider(color = p.border.copy(alpha = 0.55f))
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        text = "نمط المزامنة من الهاتف الرئيسي",
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (cfg.cloudFaceSyncEnabled) p.textMain else p.textMuted
                                    )
                                    Surface(
                                        shape = RoundedCornerShape(14.dp),
                                        color = p.surface,
                                        border = BorderStroke(1.dp, p.border),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(4.dp),
                                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                                        ) {
                                            listOf(
                                                true to ("تلقائية" to "عند كل إضافة أو تعديل"),
                                                false to ("يدوية" to "عند الضغط يدوياً فقط")
                                            ).forEach { (isAuto, pair) ->
                                                val (modeTitle, modeHint) = pair
                                                val sel = cfg.cloudFaceSyncAutoPush == isAuto
                                                Surface(
                                                    onClick = {
                                                        if (!anyBusy) {
                                                            onSaveConfig(
                                                                cfg.copy(
                                                                    cloudFaceSyncEnabled = true,
                                                                    cloudFaceSyncAutoPush = isAuto
                                                                )
                                                            )
                                                            onToast(
                                                                if (isAuto) "المزامنة التلقائية مفعّلة عند كل إضافة أو تعديل"
                                                                else "تم التحويل إلى المزامنة اليدوية فقط"
                                                            )
                                                        }
                                                    },
                                                    shape = RoundedCornerShape(10.dp),
                                                    color = when {
                                                        sel && cfg.cloudFaceSyncEnabled -> p.activePill
                                                        sel -> p.activePill.copy(alpha = 0.45f)
                                                        else -> Color.Transparent
                                                    },
                                                    modifier = Modifier.weight(1f)
                                                ) {
                                                    Column(
                                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp),
                                                        horizontalAlignment = Alignment.CenterHorizontally,
                                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                                    ) {
                                                        Text(
                                                            text = modeTitle,
                                                            fontSize = 11.5.sp,
                                                            fontWeight = FontWeight.Bold,
                                                            color = if (sel) p.activePillText else p.textMain,
                                                            maxLines = 1
                                                        )
                                                        Text(
                                                            text = modeHint,
                                                            fontSize = 9.5.sp,
                                                            color = if (sel) p.activePillText.copy(alpha = 0.82f) else p.textSubtle,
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

                    // Local-Only Family Sync Passphrase Field (NEVER stored on Cloudflare!)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(
                            value = syncPassInput,
                            onValueChange = { if (it.length <= CloudFaceSyncEngine.MAX_PASSPHRASE_LENGTH) syncPassInput = it },
                            label = {
                                Text(
                                    text = "رمز المزامنة العائلية (6+ خانات)",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            placeholder = {
                                Text(
                                    text = if (cloudStatus.hasPassphrase) "محفوظ محلياً — اكتب رمزاً جديداً للتغيير"
                                    else if (isPrimary) "اختر رمزاً سرياً مشتركاً للعائلة"
                                    else "نفس الرمز المحفوظ في الهاتف الرئيسي",
                                    fontSize = 11.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            visualTransformation = if (showSyncPass) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                TextButton(onClick = { showSyncPass = !showSyncPass }) {
                                    Text(if (showSyncPass) "إخفاء" else "إظهار", fontSize = 11.sp)
                                }
                            },
                            singleLine = true,
                            enabled = !anyBusy,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(
                                    imageVector = if (cloudStatus.hasPassphrase) AppIcons.Check else AppIcons.Lock,
                                    contentDescription = null,
                                    tint = if (cloudStatus.hasPassphrase) p.accentEmerald else p.warnAmber,
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    text = if (cloudStatus.hasPassphrase) {
                                        "الرمز محفوظ محلياً • بصمة ${cloudStatus.passphraseTag}"
                                    } else {
                                        "أدخل رمزاً مشتركاً (6+ خانات) ثم احفظه"
                                    },
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (cloudStatus.hasPassphrase) p.accentEmerald else p.warnAmber,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (syncPassInput.isNotBlank()) {
                                Surface(
                                    onClick = {
                                        if (!anyBusy && typedSyncPassValid) {
                                            savingPass = true
                                            scope.launch {
                                                val (ok, msg) = try {
                                                    FaceSyncManager.saveCloudSyncPassphrase(ctx, syncPassInput)
                                                } finally {
                                                    savingPass = false
                                                }
                                                onToast(msg)
                                                if (ok) syncPassInput = ""
                                            }
                                        }
                                    },
                                    shape = RoundedCornerShape(999.dp),
                                    color = if (typedSyncPassValid) p.accentEmerald else p.surface2,
                                    border = BorderStroke(1.dp, if (typedSyncPassValid) Color.Transparent else p.border),
                                    modifier = Modifier.rtlButtonShimmer(busy = savingPass, shape = RoundedCornerShape(999.dp))
                                ) {
                                    Text(
                                        text = if (savingPass) "حفظ..." else "حفظ الرمز",
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (typedSyncPassValid) Color.White else p.textSubtle,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                    )
                                }
                            }
                        }
                    }

                    // Live Cloud Sync Status & Optional Vault Clear on PRIMARY
                    if (cloudStatus.busy || cloudStatus.hasPassphrase || cloudStatus.vaultReady || cloudStatus.lastError.isNotBlank()) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = p.surface2,
                            border = BorderStroke(1.dp, p.border),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = if (cloudStatus.busy) "جاري تنفيذ المزامنة المشفّرة..." else cloudStatus.lastActionLabel,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = p.textMain,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    if (cloudStatus.vaultReady) {
                                        Surface(
                                            shape = RoundedCornerShape(999.dp),
                                            color = p.accentEmerald.copy(alpha = 0.14f)
                                        ) {
                                            Text(
                                                text = "نسخة جاهزة",
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = p.accentEmerald,
                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                }
                                if (cloudStatus.lastError.isNotBlank()) {
                                    Text(
                                        text = cloudStatus.lastError,
                                        fontSize = 10.5.sp,
                                        color = p.dangerRed,
                                        lineHeight = 14.5.sp
                                    )
                                }
                            }
                        }
                    }

                    if (isPrimary && cloudStatus.vaultReady) {
                        OutlinedButton(
                            onClick = { confirmClearVault = true },
                            enabled = !anyBusy,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, p.dangerRed.copy(alpha = 0.45f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(38.dp)
                        ) {
                            Icon(AppIcons.Trash, contentDescription = null, tint = p.dangerRed, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "مسح النسخة السحابية المشفّرة",
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = p.dangerRed
                            )
                        }
                    }
                }

                FaceTransferTab.EXPORT -> {
                    OutlinedTextField(
                        value = sharePin,
                        onValueChange = { if (it.length <= 32) sharePin = it },
                        label = { Text("رمز الحماية (6+ خانات)", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        visualTransformation = if (showSharePin) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            TextButton(onClick = { showSharePin = !showSharePin }) {
                                Text(if (showSharePin) "إخفاء" else "إظهار", fontSize = 11.sp)
                            }
                        },
                        singleLine = true,
                        enabled = !anyBusy,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = "يتم حفظ الوجوه ($facesCount) مشفّرة برمز الحماية قبل النقل.",
                        fontSize = 11.sp,
                        color = p.textSubtle,
                        lineHeight = 16.sp
                    )
                    OutlinedButton(
                        onClick = {
                            val pinNorm = SecurityCrypto.normalizePinDigits(sharePin)
                            if (pinNorm.length < SecurityCrypto.MIN_PIN_LENGTH) {
                                onToast("أدخل رمز حماية من ${SecurityCrypto.MIN_PIN_LENGTH} خانات على الأقل")
                                return@OutlinedButton
                            }
                            onRequestProtectedExport {
                                facePinBusy = true
                                scope.launch {
                                    try {
                                        val (file, msg) = withContext(Dispatchers.Default) {
                                            FaceSyncManager.exportEncryptedBundleToShareFile(ctx, pinNorm)
                                        }
                                        if (file == null) {
                                            onToast(msg)
                                        } else {
                                            val uri = androidx.core.content.FileProvider.getUriForFile(
                                                ctx,
                                                "${ctx.packageName}.fileprovider",
                                                file
                                            )
                                            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                                type = "application/octet-stream"
                                                putExtra(Intent.EXTRA_STREAM, uri)
                                                putExtra(Intent.EXTRA_SUBJECT, "SmartDoorCam Encrypted Faces")
                                                clipData = ClipData.newUri(ctx.contentResolver, "SmartDoorCam Faces", uri)
                                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                            }
                                            runCatching {
                                                ctx.startActivity(
                                                    Intent.createChooser(shareIntent, "مشاركة ملف الوجوه المشفّر").apply {
                                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                    }
                                                )
                                            }.onFailure {
                                                onToast("تعذر فتح نافذة المشاركة")
                                            }
                                        }
                                    } finally {
                                        facePinBusy = false
                                    }
                                }
                            }
                        },
                        enabled = !anyBusy && facesCount > 0,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, p.accentBlue.copy(alpha = 0.45f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(40.dp)
                            .rtlButtonShimmer(busy = facePinBusy, shape = RoundedCornerShape(12.dp))
                    ) {
                        Icon(AppIcons.Share, contentDescription = null, tint = p.accentBlue, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("مشاركة كملف مشفّر", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = p.accentBlue)
                    }
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                val (_, msg) = FaceSyncManager.syncWithPcOnLan(ctx, cfg, manual = true)
                                if (msg.isNotBlank()) onToast(msg)
                                onRefresh()
                            }
                        },
                        enabled = !lanSyncing && !anyBusy,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, p.borderStrong),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(40.dp)
                            .rtlButtonShimmer(busy = lanSyncing, shape = RoundedCornerShape(12.dp))
                    ) {
                        Icon(AppIcons.Refresh, contentDescription = null, tint = p.textMain, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = if (lanSyncing) "جاري المزامنة مع الكمبيوتر..." else "مزامنة فورية مع الكمبيوتر",
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = p.textMain
                        )
                    }
                }

                FaceTransferTab.IMPORT -> {
                    OutlinedTextField(
                        value = sharePin,
                        onValueChange = { if (it.length <= 32) sharePin = it },
                        label = { Text("رمز الحماية (6+ خانات)", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        visualTransformation = if (showSharePin) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            TextButton(onClick = { showSharePin = !showSharePin }) {
                                Text(if (showSharePin) "إخفاء" else "إظهار", fontSize = 11.sp)
                            }
                        },
                        singleLine = true,
                        enabled = !anyBusy,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                val clip = readTextFromClipboard(ctx)
                                if (clip.isNullOrBlank()) {
                                    onToast("الحافظة فارغة — انسخ رمز النقل أولاً")
                                } else {
                                    importBlob = clip
                                    onToast("تم لصق رمز النقل من الحافظة")
                                }
                            },
                            enabled = !anyBusy,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, p.accentEmerald.copy(alpha = 0.5f)),
                            contentPadding = PaddingValues(horizontal = 8.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(40.dp)
                        ) {
                            Text("لصق من الحافظة", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = p.accentEmerald)
                        }
                        OutlinedButton(
                            onClick = {
                                runCatching {
                                    importBundleFilePicker.launch(arrayOf("*/*"))
                                }.onFailure {
                                    onToast("تعذر فتح مستعرض الملفات")
                                }
                            },
                            enabled = !anyBusy,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, p.accentBlue.copy(alpha = 0.5f)),
                            contentPadding = PaddingValues(horizontal = 8.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(40.dp)
                        ) {
                            Text("استيراد ملف", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = p.accentBlue)
                        }
                    }
                    OutlinedTextField(
                        value = importBlob,
                        onValueChange = { importBlob = it },
                        label = { Text("رمز النقل المشفّر") },
                        maxLines = 3,
                        enabled = !anyBusy,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (importBlob.isNotBlank()) {
                        Text(
                            text = if (detectedValidBundle) {
                                "تم التعرف على حزمة نقل وجوه صالحة — جاهزة للدمج"
                            } else {
                                "تأكد من لصق رمز النقل كاملاً بدون اقتطاع"
                            },
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (detectedValidBundle) p.accentEmerald else p.warnAmber
                        )
                    }
                }
            }
        }
    }

    if (confirmClearVault) {
        SmartActionDialog(
            title = "مسح النسخة السحابية",
            icon = AppIcons.Trash,
            isDanger = true,
            bodyText = "سيتم حذف النسخة المشفّرة من السحابة فقط دون مسح الوجوه المحفوظة على هاتفك.",
            confirmLabel = if (cloudStatus.busy) "جاري المسح..." else "مسح النسخة",
            confirmBusy = cloudStatus.busy,
            dismissLabel = "إلغاء",
            onDismiss = { if (!cloudStatus.busy) confirmClearVault = false },
            onConfirm = {
                scope.launch {
                    val (_, msg) = FaceSyncManager.deleteCloudFacesVault(ctx, cfg)
                    if (msg.isNotBlank()) onToast(msg)
                    confirmClearVault = false
                }
            }
        )
    }
}

/**
 * Isolated leaf card reading [TuyaQuotaTracker.usage] directly so SettingsPage never recomposes
 * when local usage counters tick. Uses concise, jargon-free Arabic and a determinate monthly meter.
 */
@Composable
private fun QuotaEconomyStatusCard() {
    val p = LocalAppPalette.current
    val usage by TuyaQuotaTracker.usage.collectAsState()
    val tierTint = when (usage.tier) {
        QuotaEconomyTier.NORMAL -> p.accentEmerald
        QuotaEconomyTier.SAVER -> p.warnAmber
        QuotaEconomyTier.STRICT_RESERVE -> p.dangerRed
    }
    val progressRatio = (usage.monthCount.toFloat() / usage.monthlySoftBudget.coerceAtLeast(1).toFloat())
        .coerceIn(0f, 1f)

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (usage.tier == QuotaEconomyTier.NORMAL) p.surface2 else tierTint.copy(alpha = 0.08f),
        border = BorderStroke(1.dp, tierTint.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 11.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = AppIcons.Zap,
                    contentDescription = null,
                    tint = tierTint,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = "حماية الحصة الشهرية للكاميرا",
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = p.textMain,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = tierTint.copy(alpha = 0.16f)
                ) {
                    Text(
                        text = usage.tier.labelAr,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = tierTint,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }
            Text(
                text = usage.tier.summaryAr,
                fontSize = 10.5.sp,
                color = p.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            LinearProgressIndicator(
                progress = { progressRatio },
                color = tierTint,
                trackColor = p.border.copy(alpha = 0.4f),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(999.dp))
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "اليوم: ${usage.todayCount} / ${usage.dailySoftBudget}",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = p.textMuted,
                    maxLines = 1
                )
                Text(
                    text = "هذا الشهر: ${usage.monthPercent}% (${usage.monthCount} / ${usage.monthlySoftBudget})",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = tierTint,
                    maxLines = 1
                )
            }
        }
    }
}
