package com.example.smartdoorcam

import android.net.Uri
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Full-screen professional Person Profile view (Cycles 2 & 3):
 * - Header: Prominent HD avatar frame, person name, relationship role badge, learning strength bar, edit & delete actions.
 * - Smart Learning Suggestions banner: Approve/Dismiss high-confidence novel frames when learning >= 85%.
 * - Visit Analytics Card: Total visits, last/first visit, weekly/daily rate, 7-day Arabic weekday bars, peak period.
 * - Unlimited Encrypted Training Gallery: Progressive paginated 3-column grid with RTL Shimmer, individual sample
 *   delete/exclude (with instant centroid & Learning % recalculation), and unlimited multi-photo gallery addition.
 * - Recent Visits Timeline: Tap any visit event to preview its encrypted snapshot or video.
 */
@Composable
fun PersonProfileScreen(
    cfg: ServerConfig,
    faceId: String,
    cachedFaces: List<FaceItem>,
    allEvents: List<DoorEventItem>,
    nowEpochSec: Long,
    onBack: () -> Unit,
    onPreview: (MediaPreviewRequest) -> Unit,
    onRefreshGlobal: () -> Unit,
    onToast: (String) -> Unit
) {
    val p = LocalAppPalette.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    // Lock native Frame-0 RTL on root view
    val hostView = LocalView.current
    SideEffect {
        if (hostView.layoutDirection != View.LAYOUT_DIRECTION_RTL) {
            hostView.layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
    }

    BackHandler(enabled = true) { onBack() }

    // Frame-0 instant header seed from already-loaded cachedFaces + allEvents (eliminates full-screen skeleton flash!)
    val initialProfileSeed = remember(faceId) {
        cachedFaces.firstOrNull { it.id == faceId }?.let { seedFace ->
            PersonProfileData(
                face = seedFace,
                samples = emptyList(),
                suggestions = emptyList(),
                stats = PersonAnalyticsEngine.computeVisitStats(
                    faceId = seedFace.id,
                    personName = seedFace.name,
                    events = allEvents,
                    nowEpochSec = nowEpochSec
                )
            )
        }
    }
    var profileData by remember(faceId) { mutableStateOf(initialProfileSeed) }
    var loadingInitial by remember(faceId) { mutableStateOf(initialProfileSeed == null) }
    var samplesHydrated by remember(faceId) { mutableStateOf(false) }
    var reloadTick by remember(faceId) { mutableIntStateOf(0) }

    // Pagination for unlimited training samples (+24 per scroll step -> 0 OOM even with 500+ samples!)
    var visibleSamplesLimit by remember(faceId) { mutableIntStateOf(24) }

    // Async action states
    var batchProgress by remember(faceId) { mutableStateOf(FaceBatchImportProgress()) }
    var busySuggestionId by remember(faceId) { mutableStateOf<String?>(null) }
    var pendingDeleteSample by remember(faceId) { mutableStateOf<FaceSampleRecord?>(null) }
    var deletingSampleBusy by remember(faceId) { mutableStateOf(false) }
    var showEditDialog by remember(faceId) { mutableStateOf(false) }
    var showAvatarDialog by remember(faceId) { mutableStateOf(false) }
    var showDeleteProfileDialog by remember(faceId) { mutableStateOf(false) }
    var deletingProfileBusy by remember(faceId) { mutableStateOf(false) }
    var showAllVisits by remember(faceId) { mutableStateOf(false) }

    val canModifyLocal = remember(cfg.operationMode) { DoorRepository.usesDirectCloud(cfg) }

    LaunchedEffect(faceId, reloadTick, cachedFaces, allEvents) {
        val loaded = DoorRepository.loadPersonProfileData(
            ctx = ctx,
            cfg = cfg,
            faceId = faceId,
            cachedFaces = cachedFaces,
            allEvents = allEvents,
            nowEpochSec = nowEpochSec
        )
        profileData = loaded
        loadingInitial = false
        samplesHydrated = true
        if (loaded == null) {
            onToast("لم يعد هذا الملف الشخصي موجوداً")
            onBack()
        }
    }

    fun runUnlimitedSamplesImport(uris: List<Uri>) {
        if (uris.isEmpty() || batchProgress.active) return
        batchProgress = FaceBatchImportProgress(active = true, processed = 0, total = uris.size)
        scope.launch {
            try {
                val summary = DoorRepository.importFaceBatchFromUris(
                    ctx = ctx,
                    cfg = cfg,
                    uris = uris,
                    targetFaceId = faceId,
                    onProgress = { prog -> batchProgress = prog }
                )
                onToast(summary.message)
                if (summary.ok) {
                    reloadTick++
                    onRefreshGlobal()
                }
            } finally {
                batchProgress = batchProgress.copy(active = false)
            }
        }
    }

    val multiVisualPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(100)
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) runUnlimitedSamplesImport(uris)
    }

    val multiDocFallbackPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) runUnlimitedSamplesImport(uris)
    }

    fun launchAddSamplesPicker() {
        runCatching {
            multiVisualPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }.onFailure {
            runCatching {
                multiDocFallbackPicker.launch(arrayOf("image/*"))
            }.onFailure {
                onToast("تعذر فتح معرض الصور")
            }
        }
    }

    val samples = profileData?.samples.orEmpty()
    val visibleSamples = remember(samples, visibleSamplesLimit) { samples.take(visibleSamplesLimit) }
    val sampleRows = remember(visibleSamples) { visibleSamples.chunked(3) }
    val hasMoreSamples = samples.size > visibleSamplesLimit

    val shouldLoadMoreSamples by remember(hasMoreSamples, visibleSamplesLimit) {
        derivedStateOf {
            val total = listState.layoutInfo.totalItemsCount
            val lastVis = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            hasMoreSamples && total > 0 && lastVis >= total - 3
        }
    }
    LaunchedEffect(shouldLoadMoreSamples, visibleSamplesLimit, samples.size) {
        if (!shouldLoadMoreSamples) return@LaunchedEffect
        delay(80L)
        val next = (visibleSamplesLimit + 24).coerceAtMost(samples.size)
        if (next > visibleSamplesLimit) visibleSamplesLimit = next
    }

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(p.bg)
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // ==================== TOP PROFILE APP BAR ====================
                Surface(
                    color = p.surface,
                    border = BorderStroke(1.dp, p.border),
                    shadowElevation = if (p.isDark) 0.dp else 2.dp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    shape = RoundedCornerShape(18.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Surface(
                            onClick = onBack,
                            shape = RoundedCornerShape(12.dp),
                            color = p.surface2,
                            border = BorderStroke(1.dp, p.border),
                            modifier = Modifier.size(38.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = AppIcons.ChevronRight,
                                    contentDescription = "رجوع",
                                    tint = p.textMain,
                                    modifier = Modifier.size(19.dp)
                                )
                            }
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = profileData?.face?.name ?: "الملف الشخصي",
                                fontWeight = FontWeight.Bold,
                                fontSize = 15.5.sp,
                                color = p.textMain,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = profileData?.let {
                                    val count = maxOf(it.samples.size, it.face.sampleCount)
                                    "${it.face.role} • $count عينة تدريب"
                                } ?: "جاري تحميل الملف الشخصي...",
                                fontSize = 11.sp,
                                color = p.textMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (canModifyLocal && profileData != null) {
                            Surface(
                                onClick = { showEditDialog = true },
                                shape = RoundedCornerShape(11.dp),
                                color = p.surface2,
                                border = BorderStroke(1.dp, p.border),
                                modifier = Modifier.size(36.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(AppIcons.Edit, contentDescription = "تعديل البيانات", tint = p.textMain, modifier = Modifier.size(16.dp))
                                }
                            }
                            Surface(
                                onClick = { showDeleteProfileDialog = true },
                                shape = RoundedCornerShape(11.dp),
                                color = p.dangerRed.copy(alpha = 0.12f),
                                border = BorderStroke(1.dp, p.dangerRed.copy(alpha = 0.35f)),
                                modifier = Modifier.size(36.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(AppIcons.Trash, contentDescription = "حذف الملف", tint = p.dangerRed, modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                }

                // ==================== PROFILE BODY (RTL SHIMMER SKELETON -> CONTENT) ====================
                SkeletonTransition(
                    isLoading = loadingInitial || profileData == null,
                    modifier = Modifier.weight(1f),
                    skeleton = { PersonProfileSkeleton() }
                ) {
                    val data = profileData ?: return@SkeletonTransition
                    val face = data.face
                    val stats = data.stats
                    val suggestions = data.suggestions
                    val learnPct = face.learningPercent.coerceIn(0, 100)
                    val learnColor = when {
                        learnPct >= 85 -> p.accentEmerald
                        learnPct >= 55 -> p.accentBlue
                        else -> p.warnAmber
                    }
                    val learnModeNote = if (learnPct < SmartAdaptiveLearningPolicy.WELL_LEARNED_THRESHOLD_PCT) {
                        "التعلم التلقائي نشط لرفع الدقة حتى 85%"
                    } else {
                        "دقة عالية — ستُعرض اللقطات الجديدة كاقتراحات اختيارية"
                    }

                    val profileScrollBusyProvider = remember(listState) { { listState.isScrollInProgress } }
                    CompositionLocalProvider(LocalScrollBusyProvider provides profileScrollBusyProvider) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 14.dp),
                            contentPadding = PaddingValues(top = 2.dp, bottom = 28.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            // 1) PROMINENT PROFILE HEADER CARD (Concentric 20/12)
                            item(key = "profile_header", contentType = "profile_header") {
                                Surface(
                                    shape = RoundedCornerShape(20.dp),
                                    color = p.surface,
                                    border = BorderStroke(1.dp, p.border),
                                    shadowElevation = if (p.isDark) 0.dp else 2.dp,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(
                                        modifier = Modifier.padding(16.dp),
                                        verticalArrangement = Arrangement.spacedBy(14.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(14.dp)
                                        ) {
                                            // Styled HD Avatar Frame + Quick Camera Edit Badge
                                            Box(modifier = Modifier.size(88.dp)) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(84.dp)
                                                        .align(Alignment.Center)
                                                        .clip(CircleShape)
                                                        .background(
                                                            Brush.linearGradient(
                                                                listOf(
                                                                    learnColor.copy(alpha = 0.85f),
                                                                    p.accentBlue.copy(alpha = 0.65f)
                                                                )
                                                            )
                                                        )
                                                        .padding(3.dp)
                                                        .clip(CircleShape)
                                                        .background(p.surface)
                                                        .padding(2.dp)
                                                        .clickable(enabled = face.imageUrl.isNotBlank()) {
                                                            onPreview(
                                                                MediaPreviewRequest(
                                                                    title = "${face.name} (${face.role})",
                                                                    url = face.imageUrl,
                                                                    kind = "photo"
                                                                )
                                                            )
                                                        }
                                                ) {
                                                    MediaThumbnail(
                                                        cfg = cfg,
                                                        url = face.imageUrl,
                                                        shape = CircleShape,
                                                        modifier = Modifier.fillMaxSize()
                                                    )
                                                }
                                                if (canModifyLocal) {
                                                    Surface(
                                                        onClick = { showAvatarDialog = true },
                                                        shape = CircleShape,
                                                        color = p.activePill,
                                                        border = BorderStroke(2.dp, p.surface),
                                                        shadowElevation = if (p.isDark) 0.dp else 2.dp,
                                                        modifier = Modifier
                                                            .size(30.dp)
                                                            .align(Alignment.BottomEnd)
                                                    ) {
                                                        Box(contentAlignment = Alignment.Center) {
                                                            Icon(
                                                                imageVector = AppIcons.Camera,
                                                                contentDescription = "تغيير صورة البروفايل",
                                                                tint = p.activePillText,
                                                                modifier = Modifier.size(14.dp)
                                                            )
                                                        }
                                                    }
                                                }
                                            }

                                            Column(
                                                modifier = Modifier.weight(1f),
                                                verticalArrangement = Arrangement.spacedBy(6.dp)
                                            ) {
                                                Text(
                                                    text = face.name,
                                                    fontSize = 19.sp,
                                                    fontWeight = FontWeight.ExtraBold,
                                                    color = p.textMain,
                                                    maxLines = 2,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                                ) {
                                                    FaceRoleBadge(role = face.role)
                                                    Surface(
                                                        shape = RoundedCornerShape(999.dp),
                                                        color = learnColor.copy(alpha = 0.14f)
                                                    ) {
                                                        Text(
                                                            text = "التعلم $learnPct%",
                                                            fontSize = 10.5.sp,
                                                            fontWeight = FontWeight.Bold,
                                                            color = learnColor,
                                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.5.dp)
                                                        )
                                                    }
                                                }
                                                val createdEpoch = remember(face.createdAt) {
                                                    TimeFormatters.resolveEpochSec(0L, face.createdAt)
                                                }
                                                val createdLabel = remember(face.createdAt, createdEpoch) {
                                                    if (face.createdAt.isBlank()) "محفوظ محلياً"
                                                    else "أُضيف ${TimeFormatters.formatArabicRelativeTime(createdEpoch, nowEpochSec)}"
                                                }
                                                Text(
                                                    text = "$createdLabel • ${data.samples.size} عينة تدريب",
                                                    fontSize = 11.sp,
                                                    color = p.textSubtle,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }

                                        // Learning Progress & Smart Mode Strip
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
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                                    ) {
                                                        Icon(AppIcons.Sparkles, contentDescription = null, tint = learnColor, modifier = Modifier.size(14.dp))
                                                        Text(
                                                            text = "قوة التعرف على الوجه",
                                                            fontSize = 12.sp,
                                                            fontWeight = FontWeight.Bold,
                                                            color = p.textMain
                                                        )
                                                    }
                                                    Text(
                                                        text = "$learnPct% (${data.samples.size} عينة)",
                                                        fontSize = 12.sp,
                                                        fontWeight = FontWeight.ExtraBold,
                                                        color = learnColor
                                                    )
                                                }
                                                LinearProgressIndicator(
                                                    progress = { learnPct / 100f },
                                                    color = learnColor,
                                                    trackColor = p.surface,
                                                    gapSize = 0.dp,
                                                    drawStopIndicator = {},
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .height(6.dp)
                                                        .clip(RoundedCornerShape(999.dp))
                                                )
                                                Text(
                                                    text = learnModeNote,
                                                    fontSize = 10.5.sp,
                                                    color = p.textMuted,
                                                    lineHeight = 15.sp
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            // 2) PENDING SMART LEARNING SUGGESTIONS (when learning >= 85% detected novel frames)
                            if (suggestions.isNotEmpty() && canModifyLocal) {
                                item(key = "profile_suggestions", contentType = "profile_suggestions") {
                                    Surface(
                                        shape = RoundedCornerShape(20.dp),
                                        color = p.accentBlue.copy(alpha = if (p.isDark) 0.14f else 0.07f),
                                        border = BorderStroke(1.dp, p.accentBlue.copy(alpha = 0.42f)),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(14.dp),
                                            verticalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                                            ) {
                                                Icon(AppIcons.Sparkles, contentDescription = null, tint = p.accentBlue, modifier = Modifier.size(18.dp))
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(
                                                        text = "اقتراحات تعلم ذكي جديدة (${suggestions.size})",
                                                        fontWeight = FontWeight.Bold,
                                                        fontSize = 13.5.sp,
                                                        color = p.textMain
                                                    )
                                                    Text(
                                                        text = "تم رصد لقطات واضحة جديدة — هل تود إضافتها لتعزيز دقة التعرف؟",
                                                        fontSize = 11.sp,
                                                        color = p.textMuted,
                                                        lineHeight = 15.sp
                                                    )
                                                }
                                            }
                                            suggestions.take(4).forEach { sug ->
                                                val isBusy = busySuggestionId == sug.id
                                                val sugEp = remember(sug.id, sug.createdAt) {
                                                    TimeFormatters.resolveEpochSec(0L, sug.createdAt)
                                                }
                                                val sugRel = remember(sugEp, nowEpochSec) {
                                                    TimeFormatters.formatArabicRelativeTime(sugEp, nowEpochSec)
                                                }
                                                Surface(
                                                    shape = RoundedCornerShape(14.dp),
                                                    color = p.surface,
                                                    border = BorderStroke(1.dp, p.border),
                                                    modifier = Modifier.fillMaxWidth()
                                                ) {
                                                    Row(
                                                        modifier = Modifier.padding(10.dp),
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                                    ) {
                                                        MediaThumbnail(
                                                            cfg = cfg,
                                                            url = sug.imageUrl,
                                                            shape = RoundedCornerShape(10.dp),
                                                            modifier = Modifier
                                                                .size(54.dp)
                                                                .clickable {
                                                                    onPreview(
                                                                        MediaPreviewRequest(
                                                                            title = "لقطة مقترحة — ${face.name}",
                                                                            url = sug.imageUrl,
                                                                            kind = "photo"
                                                                        )
                                                                    )
                                                                }
                                                        )
                                                        Column(
                                                            modifier = Modifier.weight(1f),
                                                            verticalArrangement = Arrangement.spacedBy(4.dp)
                                                        ) {
                                                            Text(
                                                                text = "تطابق ${(sug.matchScore * 100f).toInt()}% • وضوح ${sug.qualityScore.toInt()}",
                                                                fontSize = 11.5.sp,
                                                                fontWeight = FontWeight.Bold,
                                                                color = p.textMain
                                                            )
                                                            Text(
                                                                text = sugRel,
                                                                fontSize = 10.5.sp,
                                                                color = p.textSubtle
                                                            )
                                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                                Button(
                                                                    onClick = {
                                                                        if (busySuggestionId != null) return@Button
                                                                        busySuggestionId = sug.id
                                                                        scope.launch {
                                                                            try {
                                                                                val (_, msg) = DoorRepository.approveLearningSuggestion(ctx, cfg, sug.id)
                                                                                onToast(msg)
                                                                                reloadTick++
                                                                                onRefreshGlobal()
                                                                            } finally {
                                                                                busySuggestionId = null
                                                                            }
                                                                        }
                                                                    },
                                                                    enabled = busySuggestionId == null,
                                                                    colors = ButtonDefaults.buttonColors(
                                                                        containerColor = p.accentEmerald,
                                                                        contentColor = Color.White
                                                                    ),
                                                                    shape = RoundedCornerShape(10.dp),
                                                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                                                    modifier = Modifier
                                                                        .height(34.dp)
                                                                        .rtlButtonShimmer(busy = isBusy, shape = RoundedCornerShape(10.dp))
                                                                ) {
                                                                    Text(
                                                                        text = if (isBusy) "جاري الإضافة..." else "إضافة للتعلم",
                                                                        fontSize = 11.sp,
                                                                        fontWeight = FontWeight.Bold
                                                                    )
                                                                }
                                                                OutlinedButton(
                                                                    onClick = {
                                                                        if (busySuggestionId != null) return@OutlinedButton
                                                                        busySuggestionId = sug.id
                                                                        scope.launch {
                                                                            try {
                                                                                DoorRepository.dismissLearningSuggestion(ctx, cfg, sug.id)
                                                                                reloadTick++
                                                                                onRefreshGlobal()
                                                                            } finally {
                                                                                busySuggestionId = null
                                                                            }
                                                                        }
                                                                    },
                                                                    enabled = busySuggestionId == null,
                                                                    shape = RoundedCornerShape(10.dp),
                                                                    border = BorderStroke(1.dp, p.borderStrong),
                                                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                                                    modifier = Modifier.height(34.dp)
                                                                ) {
                                                                    Text("تجاهل", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = p.textMuted)
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            // 3) VISIT ANALYTICS & STATISTICS CARD (Cycle 2)
                            item(key = "profile_visit_analytics", contentType = "profile_analytics") {
                                PersonVisitAnalyticsCard(stats = stats)
                            }

                            // 4) UNLIMITED TRAINING GALLERY HEADER + ADD SAMPLES BUTTON (Cycle 3)
                            item(key = "profile_gallery_header", contentType = "profile_gallery_hdr") {
                                Surface(
                                    shape = RoundedCornerShape(20.dp),
                                    color = p.surface,
                                    border = BorderStroke(1.dp, p.border),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(
                                        modifier = Modifier.padding(14.dp),
                                        verticalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                modifier = Modifier.weight(1f)
                                            ) {
                                                Icon(AppIcons.Image, contentDescription = null, tint = p.accentBlue, modifier = Modifier.size(18.dp))
                                                Column {
                                                    Text(
                                                        text = "معرض عينات التدريب (${maxOf(data.samples.size, face.sampleCount)})",
                                                        fontWeight = FontWeight.Bold,
                                                        fontSize = 14.sp,
                                                        color = p.textMain
                                                    )
                                                    Text(
                                                        text = "عدد غير محدود • مشفّرة محلياً • اضغط للحذف أو المعاينة",
                                                        fontSize = 10.5.sp,
                                                        color = p.textMuted
                                                    )
                                                }
                                            }
                                            if (canModifyLocal) {
                                                Button(
                                                    onClick = { launchAddSamplesPicker() },
                                                    enabled = !batchProgress.active,
                                                    colors = ButtonDefaults.buttonColors(
                                                        containerColor = p.activePill,
                                                        contentColor = p.activePillText
                                                    ),
                                                    shape = RoundedCornerShape(12.dp),
                                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                                                    modifier = Modifier
                                                        .height(36.dp)
                                                        .rtlButtonShimmer(busy = batchProgress.active, shape = RoundedCornerShape(12.dp))
                                                ) {
                                                    Icon(AppIcons.Plus, contentDescription = null, modifier = Modifier.size(15.dp))
                                                    Spacer(Modifier.width(4.dp))
                                                    Text(
                                                        text = if (batchProgress.active) "جاري الإضافة..." else "إضافة صور",
                                                        fontSize = 11.5.sp,
                                                        fontWeight = FontWeight.Bold
                                                    )
                                                }
                                            }
                                        }
                                        if (batchProgress.active) {
                                            FaceBatchProgressCard(progress = batchProgress)
                                        }
                                    }
                                }
                            }

                            // 5) UNLIMITED 3-COLUMN ENCRYPTED TRAINING GALLERY ROWS (Progressive Pagination!)
                            if (!samplesHydrated && sampleRows.isEmpty()) {
                                item(key = "profile_samples_skeleton", contentType = "samples_skeleton") {
                                    SkeletonContainer(
                                        announcementAr = "جاري تحميل معرض عينات التدريب",
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            repeat(3) {
                                                SkeletonBox(
                                                    modifier = Modifier
                                                        .weight(1f)
                                                        .aspectRatio(0.92f),
                                                    shape = RoundedCornerShape(14.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            } else if (sampleRows.isEmpty()) {
                                item(key = "profile_samples_empty", contentType = "samples_empty") {
                                    Surface(
                                        shape = RoundedCornerShape(16.dp),
                                        color = p.surface,
                                        border = BorderStroke(1.dp, p.border),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 24.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = "لا توجد صور عينات متاحة بعد — أضف صوراً لتقوية التعرف",
                                                fontSize = 12.sp,
                                                color = p.textMuted
                                            )
                                        }
                                    }
                                }
                            } else {
                                items(
                                    items = sampleRows,
                                    key = { row -> "srow_" + row.first().sampleId },
                                    contentType = { "sample_grid_row" }
                                ) { rowItems ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        rowItems.forEach { sample ->
                                            TrainingSampleTile(
                                                cfg = cfg,
                                                sample = sample,
                                                fallbackAvatarUrl = face.imageUrl,
                                                canDelete = canModifyLocal && data.samples.size > 1,
                                                onPreviewClick = {
                                                    val previewUrl = sample.imageUrl ?: face.imageUrl
                                                    if (previewUrl.isNotBlank()) {
                                                        onPreview(
                                                            MediaPreviewRequest(
                                                                title = "${face.name} — ${FaceSampleRecord.arabicSourceLabel(sample.source)}",
                                                                url = previewUrl,
                                                                kind = "photo"
                                                            )
                                                        )
                                                    }
                                                },
                                                onDeleteClick = { pendingDeleteSample = sample },
                                                modifier = Modifier.weight(1f)
                                            )
                                        }
                                        repeat(3 - rowItems.size) {
                                            Spacer(Modifier.weight(1f))
                                        }
                                    }
                                }

                                if (hasMoreSamples) {
                                    item(key = "samples_load_more", contentType = "samples_load_more") {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            repeat(3) {
                                                SkeletonBox(
                                                    modifier = Modifier
                                                        .weight(1f)
                                                        .aspectRatio(1f),
                                                    shape = RoundedCornerShape(14.dp),
                                                    darkStage = true
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            // 6) RECENT RELATED VISITS TIMELINE
                            if (stats.relatedEvents.isNotEmpty()) {
                                item(key = "profile_visits_hdr", contentType = "visits_hdr") {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(top = 4.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Icon(AppIcons.Clock, contentDescription = null, tint = p.accentEmerald, modifier = Modifier.size(16.dp))
                                            Text(
                                                text = "سجل الزيارات الأخيرة (${stats.relatedEvents.size})",
                                                fontWeight = FontWeight.Bold,
                                                fontSize = 13.5.sp,
                                                color = p.textMain
                                            )
                                        }
                                        if (stats.relatedEvents.size > 5) {
                                            TextButton(
                                                onClick = { showAllVisits = !showAllVisits },
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                            ) {
                                                Text(
                                                    text = if (showAllVisits) "عرض أقل" else "عرض الكل",
                                                    fontSize = 11.5.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = p.accentBlue
                                                )
                                            }
                                        }
                                    }
                                }

                                val shownVisits = if (showAllVisits) stats.relatedEvents.take(30) else stats.relatedEvents.take(5)
                                items(
                                    items = shownVisits,
                                    key = { ev -> "pvisit_${ev.id}" },
                                    contentType = { "profile_visit_row" }
                                ) { ev ->
                                    val evEpoch = remember(ev.id, ev.timestamp) { TimeFormatters.resolveEpochSec(0L, ev.timestamp) }
                                    val ev12 = remember(ev.id, ev.timestamp, evEpoch) { TimeFormatters.format12HourFull(ev.timestamp, evEpoch) }
                                    val evRel = remember(evEpoch, nowEpochSec) { TimeFormatters.formatArabicRelativeTime(evEpoch, nowEpochSec) }
                                    val hasMedia = EventsEngine.hasMedia(ev)
                                    val isVid = EventsEngine.hasVideo(ev)
                                    Surface(
                                        shape = RoundedCornerShape(14.dp),
                                        color = p.surface,
                                        border = BorderStroke(1.dp, p.border),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable(enabled = hasMedia) {
                                                val u = EventsEngine.primaryMediaUrl(ev) ?: return@clickable
                                                val k = EventsEngine.primaryMediaKind(ev)
                                                val fb = if (k == "video") ev.snapshotUrl?.takeIf { it.isNotBlank() && it != u } else null
                                                onPreview(MediaPreviewRequest("${ev.title} — $ev12", u, k, fallbackUrl = fb))
                                            }
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            if (hasMedia) {
                                                MediaThumbnail(
                                                    cfg = cfg,
                                                    url = if (isVid) ev.videoUrl else ev.snapshotUrl,
                                                    isVideo = isVid,
                                                    fallbackUrl = if (isVid) ev.snapshotUrl else ev.videoUrl,
                                                    fallbackIsVideo = !isVid,
                                                    shape = RoundedCornerShape(10.dp),
                                                    modifier = Modifier.size(width = 64.dp, height = 46.dp)
                                                )
                                            } else {
                                                Box(
                                                    modifier = Modifier
                                                        .size(42.dp)
                                                        .clip(RoundedCornerShape(10.dp))
                                                        .background(p.accentEmerald.copy(alpha = 0.12f)),
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    Icon(AppIcons.FaceScan, contentDescription = null, tint = p.accentEmerald, modifier = Modifier.size(18.dp))
                                                }
                                            }
                                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                                Text(
                                                    text = ev12,
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = p.textMain,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Text(
                                                    text = ev.details,
                                                    fontSize = 11.sp,
                                                    color = p.textMuted,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                            Text(
                                                text = evRel,
                                                fontSize = 10.sp,
                                                color = p.textSubtle,
                                                maxLines = 1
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
    }

    // ==================== EDIT NAME / ROLE DIALOG (`SmartActionDialog`) ====================
    if (showEditDialog && profileData != null) {
        val currentFace = profileData!!.face
        var draftName by remember(currentFace.id, showEditDialog) { mutableStateOf(currentFace.name) }
        var draftRole by remember(currentFace.id, showEditDialog) { mutableStateOf(currentFace.role) }
        var savingMeta by remember(currentFace.id, showEditDialog) { mutableStateOf(false) }

        SmartActionDialog(
            title = "تعديل بيانات الشخص",
            icon = AppIcons.Edit,
            iconTint = p.accentBlue,
            confirmColor = p.activePill,
            confirmContentColor = p.activePillText,
            confirmEnabled = draftName.trim().isNotBlank() && draftRole.trim().isNotBlank(),
            confirmBusy = savingMeta,
            confirmLabel = if (savingMeta) "جاري الحفظ..." else "حفظ التغييرات",
            dismissLabel = "إلغاء",
            onDismiss = { if (!savingMeta) showEditDialog = false },
            onConfirm = {
                if (savingMeta) return@SmartActionDialog
                savingMeta = true
                scope.launch {
                    try {
                        val (ok, msg) = DoorRepository.updateFaceMetadata(
                            ctx = ctx,
                            cfg = cfg,
                            id = currentFace.id,
                            newName = draftName.trim(),
                            newRole = FaceRoles.sanitizeRole(draftRole)
                        )
                        onToast(msg)
                        if (ok) {
                            showEditDialog = false
                            reloadTick++
                            onRefreshGlobal()
                        }
                    } finally {
                        savingMeta = false
                    }
                }
            }
        ) {
            Surface(
                onClick = {
                    if (!savingMeta) {
                        showEditDialog = false
                        showAvatarDialog = true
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
                        url = currentFace.imageUrl,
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
                value = draftName,
                onValueChange = { if (it.length <= 40) draftName = it },
                label = { Text("الاسم") },
                singleLine = true,
                enabled = !savingMeta,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            )
            Text("تصنيف العلاقة", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = p.textMuted)
            FaceRoleSelector(
                selectedRole = draftRole,
                onRoleChanged = { draftRole = it },
                enabled = !savingMeta
            )
        }
    }

    // ==================== EDIT PROFILE AVATAR DIALOG (`SmartActionDialog`) ====================
    if (showAvatarDialog && profileData != null) {
        val currentFace = profileData!!.face
        FaceAvatarEditDialog(
            cfg = cfg,
            face = currentFace,
            preloadedSamples = profileData!!.samples,
            onDismiss = { showAvatarDialog = false },
            onUpdated = {
                showAvatarDialog = false
                reloadTick++
                onRefreshGlobal()
            },
            onToast = onToast
        )
    }

    // ==================== DELETE SINGLE SAMPLE CONFIRMATION (`SmartActionDialog`) ====================
    pendingDeleteSample?.let { targetSample ->
        SmartActionDialog(
            title = "استبعاد عينة التدريب",
            icon = AppIcons.Trash,
            isDanger = true,
            confirmBusy = deletingSampleBusy,
            confirmLabel = if (deletingSampleBusy) "جاري الاستبعاد..." else "استبعاد",
            dismissLabel = "إلغاء",
            bodyText = "سيتم حذف هذه العينة نهائياً وإعادة حساب البصمة المتوسطة ونسبة التعرف للشخص فوراً.",
            onDismiss = { if (!deletingSampleBusy) pendingDeleteSample = null },
            onConfirm = {
                if (deletingSampleBusy) return@SmartActionDialog
                deletingSampleBusy = true
                scope.launch {
                    try {
                        val (ok, msg) = DoorRepository.deleteFaceSample(ctx, cfg, faceId, targetSample.sampleId)
                        onToast(msg)
                        pendingDeleteSample = null
                        if (ok) {
                            reloadTick++
                            onRefreshGlobal()
                        }
                    } finally {
                        deletingSampleBusy = false
                    }
                }
            }
        )
    }

    // ==================== DELETE ENTIRE PROFILE CONFIRMATION (`SmartActionDialog`) ====================
    if (showDeleteProfileDialog && profileData != null) {
        val targetFace = profileData!!.face
        SmartActionDialog(
            title = "تأكيد حذف الملف الشخصي",
            icon = AppIcons.ShieldAlert,
            isDanger = true,
            confirmBusy = deletingProfileBusy,
            confirmLabel = if (deletingProfileBusy) "جاري الحذف..." else "حذف",
            dismissLabel = "إلغاء",
            bodyText = "هل تريد حذف «${targetFace.name}» وجميع عينات التدريب المرتبطة به (${profileData!!.samples.size} عينة) نهائياً؟",
            onDismiss = { if (!deletingProfileBusy) showDeleteProfileDialog = false },
            onConfirm = {
                if (deletingProfileBusy) return@SmartActionDialog
                deletingProfileBusy = true
                scope.launch {
                    try {
                        val ok = DoorRepository.deleteFace(ctx, cfg, targetFace.id)
                        if (ok) {
                            onToast("تم حذف ملف «${targetFace.name}» بنجاح")
                            showDeleteProfileDialog = false
                            onRefreshGlobal()
                            onBack()
                        } else {
                            onToast("تعذر حذف الملف الشخصي")
                        }
                    } finally {
                        deletingProfileBusy = false
                    }
                }
            }
        )
    }
}

@Composable
private fun PersonVisitAnalyticsCard(stats: PersonVisitStats) {
    val p = LocalAppPalette.current
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = p.surface,
        border = BorderStroke(1.dp, p.border),
        shadowElevation = if (p.isDark) 0.dp else 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(AppIcons.Activity, contentDescription = null, tint = p.accentEmerald, modifier = Modifier.size(18.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "إحصائيات الزيارات والنشاط",
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                        color = p.textMain
                    )
                    Text(
                        text = "تحليل تلقائي محلي من سجل الأحداث",
                        fontSize = 10.5.sp,
                        color = p.textMuted
                    )
                }
            }

            // KPI Metric Tiles Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(
                    Triple("إجمالي الزيارات", "${stats.totalVisits}", p.accentEmerald),
                    Triple("معدل التردد", if (stats.totalVisits == 0) "—" else stats.visitRateLabel, p.accentBlue),
                    Triple("أكثر فترة", stats.peakPeriod.arabicLabel, p.warnAmber)
                ).forEach { (label, value, tint) ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = p.surface2,
                        border = BorderStroke(1.dp, p.border),
                        modifier = Modifier.weight(1f)
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 9.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Text(
                                text = value,
                                fontSize = if (value.length > 10) 11.sp else 14.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = tint,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center
                            )
                            Text(
                                text = label,
                                fontSize = 10.sp,
                                color = p.textMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            // Last Visit & First Recorded Visit details
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = p.surface2,
                border = BorderStroke(1.dp, p.border),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("آخر زيارة", fontSize = 11.5.sp, color = p.textMuted, fontWeight = FontWeight.SemiBold)
                        Text(
                            text = if (stats.totalVisits > 0) "${stats.lastVisitRelative} • ${stats.lastVisitFormatted12h}" else "لا توجد زيارات مسجلة",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = p.textMain,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    HorizontalDivider(color = p.border)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("أول زيارة مسجلة", fontSize = 11.5.sp, color = p.textMuted, fontWeight = FontWeight.SemiBold)
                        Text(
                            text = stats.firstVisitFormatted12h,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = p.textSubtle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    HorizontalDivider(color = p.border)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("أكثر أيام الزيارة", fontSize = 11.5.sp, color = p.textMuted, fontWeight = FontWeight.SemiBold)
                        Text(
                            text = stats.topWeekdaysLabel,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = p.accentEmerald,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            // 7-Day Arabic Weekday Distribution Bar Chart (Saturday -> Friday)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "توزيع الزيارات حسب أيام الأسبوع",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = p.textMain
                    )
                    if (stats.peakPeriod != PeakTimePeriod.NONE) {
                        Text(
                            text = "الذروة: ${stats.peakPeriod.arabicLabel} (${stats.peakPeriod.rangeHint})",
                            fontSize = 10.sp,
                            color = p.textSubtle
                        )
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(82.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(p.surface2)
                        .border(1.dp, p.border, RoundedCornerShape(12.dp))
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.Bottom
                ) {
                    stats.weekdayBreakdown.forEach { day ->
                        val isPeakDay = day.count > 0 && day.fractionOfMax >= 0.99f
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Bottom
                        ) {
                            Text(
                                text = if (day.count > 0) "${day.count}" else "",
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (isPeakDay) p.accentEmerald else p.textMuted,
                                maxLines = 1
                            )
                            Spacer(Modifier.height(2.dp))
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(0.58f)
                                    .weight(1f),
                                contentAlignment = Alignment.BottomCenter
                            ) {
                                val barFraction = if (day.count == 0) 0.08f else (0.18f + 0.82f * day.fractionOfMax)
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .fillMaxHeight(barFraction)
                                        .clip(RoundedCornerShape(topStart = 5.dp, topEnd = 5.dp, bottomStart = 2.dp, bottomEnd = 2.dp))
                                        .background(
                                            when {
                                                isPeakDay -> p.accentEmerald
                                                day.count > 0 -> p.accentBlue.copy(alpha = 0.72f)
                                                else -> p.borderStrong.copy(alpha = 0.45f)
                                            }
                                        )
                                )
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = day.shortLabel,
                                fontSize = 9.5.sp,
                                fontWeight = if (isPeakDay) FontWeight.Bold else FontWeight.Medium,
                                color = if (isPeakDay) p.textMain else p.textSubtle,
                                maxLines = 1
                            )
                        }
                    }
                }
            }

            // Time-of-Day Breakdown Pills (Morning / Afternoon / Evening / Night)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf(
                    PeakTimePeriod.MORNING to AppIcons.Sun,
                    PeakTimePeriod.AFTERNOON to AppIcons.Sun,
                    PeakTimePeriod.EVENING to AppIcons.Clock,
                    PeakTimePeriod.NIGHT to AppIcons.Moon
                ).forEach { (period, ic) ->
                    val cnt = stats.periodCounts[period] ?: 0
                    val isPeak = stats.peakPeriod == period && cnt > 0
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (isPeak) p.accentEmerald.copy(alpha = 0.14f) else p.surface2,
                        border = BorderStroke(1.dp, if (isPeak) p.accentEmerald.copy(alpha = 0.48f) else p.border),
                        modifier = Modifier.weight(1f)
                    ) {
                        Column(
                            modifier = Modifier.padding(vertical = 6.dp, horizontal = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Icon(
                                imageVector = ic,
                                contentDescription = null,
                                tint = if (isPeak) p.accentEmerald else p.textSubtle,
                                modifier = Modifier.size(13.dp)
                            )
                            Text(
                                text = period.arabicLabel,
                                fontSize = 9.5.sp,
                                fontWeight = if (isPeak) FontWeight.Bold else FontWeight.Medium,
                                color = if (isPeak) p.accentEmerald else p.textMuted,
                                maxLines = 1
                            )
                            Text(
                                text = "$cnt",
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = if (cnt > 0) p.textMain else p.textSubtle
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TrainingSampleTile(
    cfg: ServerConfig,
    sample: FaceSampleRecord,
    fallbackAvatarUrl: String,
    canDelete: Boolean,
    onPreviewClick: () -> Unit,
    onDeleteClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val p = LocalAppPalette.current
    val hasOwnImage = !sample.imageUrl.isNullOrBlank()
    val srcLabel = remember(sample.source) { FaceSampleRecord.arabicSourceLabel(sample.source) }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = p.surface,
        border = BorderStroke(1.dp, p.border),
        modifier = modifier
            .aspectRatio(0.92f)
            .clickable(onClick = onPreviewClick)
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            if (hasOwnImage) {
                MediaThumbnail(
                    cfg = cfg,
                    url = sample.imageUrl,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                // Imported vector-only sample (e.g. from compact SDCF3 bundle): show crisp themed vector badge + avatar tint
                Box(modifier = Modifier.fillMaxSize()) {
                    if (fallbackAvatarUrl.isNotBlank()) {
                        MediaThumbnail(
                            cfg = cfg,
                            url = fallbackAvatarUrl,
                            blurEffect = false,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = 0.56f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                            modifier = Modifier.padding(6.dp)
                        ) {
                            Icon(AppIcons.FaceScan, contentDescription = null, tint = Color.White, modifier = Modifier.size(22.dp))
                            Text(
                                text = "بصمة زاوية",
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White,
                                maxLines = 1
                            )
                        }
                    }
                }
            }

            // Bottom gradient + Source & Arabic clarity badge (zero raw technical jargon!)
            val clarityLabel = remember(sample.qualityScore) {
                when {
                    sample.qualityScore >= 80f -> "واضحة جداً"
                    sample.qualityScore >= 40f -> "واضحة"
                    else -> "مقبولة"
                }
            }
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            listOf(Color.Transparent, Color.Black.copy(alpha = 0.78f))
                        )
                    )
                    .padding(horizontal = 6.dp, vertical = 5.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = srcLabel,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = clarityLabel,
                        fontSize = 8.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White.copy(alpha = 0.88f),
                        maxLines = 1
                    )
                }
            }

            // Top-Start Verified Badge for user-confirmed Active Correction samples
            if (sample.isUserVerified) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = p.accentEmerald.copy(alpha = 0.92f),
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(5.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Icon(
                            imageVector = AppIcons.Check,
                            contentDescription = "عينة مؤكدة",
                            tint = Color.White,
                            modifier = Modifier.size(9.5.dp)
                        )
                        Text(
                            text = "مؤكدة",
                            fontSize = 8.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                            maxLines = 1
                        )
                    }
                }
            }

            // Top-End individual Delete / Exclude button
            if (canDelete) {
                Surface(
                    onClick = onDeleteClick,
                    shape = CircleShape,
                    color = Color.Black.copy(alpha = 0.68f),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.25f)),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(5.dp)
                        .size(26.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = AppIcons.Trash,
                            contentDescription = "استبعاد العينة",
                            tint = Color.White,
                            modifier = Modifier.size(13.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PersonProfileSkeleton() {
    val p = LocalAppPalette.current
    SkeletonContainer(
        announcementAr = "جاري تحميل الملف الشخصي وإحصائيات الزيارات...",
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 14.dp, vertical = 4.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // Header skeleton
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = p.surface,
                border = BorderStroke(1.dp, p.border),
                shadowElevation = 0.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        SkeletonCircle(size = 84.dp)
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SkeletonTextLine(width = 140.dp, height = 18.dp)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                SkeletonPill(width = 58.dp, height = 20.dp)
                                SkeletonPill(width = 76.dp, height = 20.dp)
                            }
                            SkeletonTextLine(width = 160.dp, height = 11.dp)
                        }
                    }
                    SkeletonBox(modifier = Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(12.dp))
                }
            }

            // Visit analytics skeleton
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = p.surface,
                border = BorderStroke(1.dp, p.border),
                shadowElevation = 0.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SkeletonTextLine(width = 150.dp, height = 14.dp)
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        repeat(3) {
                            SkeletonBox(modifier = Modifier.weight(1f).height(52.dp), shape = RoundedCornerShape(12.dp))
                        }
                    }
                    SkeletonBox(modifier = Modifier.fillMaxWidth().height(82.dp), shape = RoundedCornerShape(12.dp))
                }
            }

            // Training gallery skeleton (3x2 grid)
            repeat(2) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    repeat(3) {
                        SkeletonBox(
                            modifier = Modifier.weight(1f).aspectRatio(0.92f),
                            shape = RoundedCornerShape(14.dp),
                            darkStage = true
                        )
                    }
                }
            }
        }
    }
}

/**
 * Shared self-contained `SmartActionDialog` for changing a person's profile avatar photo from either
 * the phone gallery or any of their already-captured camera/training samples.
 * Keeps all photo-picker launchers and busy state scoped inside this dialog (0 parent list recompositions).
 */
@Composable
internal fun FaceAvatarEditDialog(
    cfg: ServerConfig,
    face: FaceItem,
    preloadedSamples: List<FaceSampleRecord>? = null,
    onDismiss: () -> Unit,
    onUpdated: () -> Unit,
    onToast: (String) -> Unit
) {
    val p = LocalAppPalette.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var busy by remember(face.id) { mutableStateOf(false) }
    var busySampleId by remember(face.id) { mutableStateOf<String?>(null) }
    var samplesWithPhotos by remember(face.id, preloadedSamples) {
        mutableStateOf(
            preloadedSamples?.filter { !it.imageUrl.isNullOrBlank() }?.take(16).orEmpty()
        )
    }
    var samplesLoaded by remember(face.id) { mutableStateOf(preloadedSamples != null) }

    LaunchedEffect(face.id, preloadedSamples) {
        if (preloadedSamples == null) {
            samplesWithPhotos = DoorRepository.listPersonAvatarSamples(ctx, cfg, face.id)
            samplesLoaded = true
        }
    }

    fun applySelectedUri(uri: Uri) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val (ok, msg) = DoorRepository.updateFaceAvatarFromUri(ctx, cfg, face.id, uri)
                onToast(msg)
                if (ok) onUpdated()
            } finally {
                busy = false
            }
        }
    }

    val singlePhotoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri: Uri? ->
        if (uri != null) applySelectedUri(uri)
    }

    val docFallbackPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) applySelectedUri(uri)
    }

    fun launchGalleryPicker() {
        runCatching {
            singlePhotoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }.onFailure {
            runCatching {
                docFallbackPicker.launch(arrayOf("image/*"))
            }.onFailure {
                onToast("تعذر فتح معرض الصور")
            }
        }
    }

    SmartActionDialog(
        title = "تغيير صورة البروفايل",
        icon = AppIcons.Camera,
        iconTint = p.accentEmerald,
        confirmColor = p.activePill,
        confirmContentColor = p.activePillText,
        confirmEnabled = !busy,
        confirmBusy = busy,
        confirmLabel = if (busy) "جاري الحفظ..." else "اختيار من المعرض",
        dismissLabel = "إغلاق",
        onDismiss = { if (!busy) onDismiss() },
        onConfirm = { if (!busy) launchGalleryPicker() }
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Current Profile Avatar Preview
            Box(
                modifier = Modifier
                    .size(86.dp)
                    .clip(CircleShape)
                    .background(p.accentEmerald.copy(alpha = 0.14f))
                    .border(2.dp, p.accentEmerald.copy(alpha = 0.55f), CircleShape)
                    .padding(3.dp)
                    .rtlButtonShimmer(busy = busy, shape = CircleShape)
            ) {
                MediaThumbnail(
                    cfg = cfg,
                    url = face.imageUrl,
                    shape = CircleShape,
                    modifier = Modifier.fillMaxSize()
                )
            }
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Text(
                    text = face.name,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    color = p.textMain,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "يُحدّث صورة البروفايل فقط دون التأثير على بصمات التعرف.",
                    fontSize = 11.sp,
                    color = p.textMuted,
                    textAlign = TextAlign.Center,
                    lineHeight = 16.sp
                )
            }

            if (!samplesLoaded) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    repeat(4) {
                        SkeletonBox(
                            modifier = Modifier.size(60.dp),
                            shape = RoundedCornerShape(12.dp)
                        )
                    }
                }
            } else if (samplesWithPhotos.isNotEmpty()) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "أو اختر من صور الشخص المحفوظة",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = p.textMuted
                    )
                    LazyRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(
                            items = samplesWithPhotos,
                            key = { it.sampleId },
                            contentType = { "avatar_sample_choice" }
                        ) { sample ->
                            val url = sample.imageUrl ?: return@items
                            val isSampleBusy = busySampleId == sample.sampleId
                            Surface(
                                onClick = {
                                    if (busy) return@Surface
                                    busy = true
                                    busySampleId = sample.sampleId
                                    scope.launch {
                                        try {
                                            val (ok, msg) = DoorRepository.updateFaceAvatarFromMediaUrl(
                                                ctx = ctx,
                                                cfg = cfg,
                                                faceId = face.id,
                                                mediaUrl = url
                                            )
                                            onToast(msg)
                                            if (ok) onUpdated()
                                        } finally {
                                            busy = false
                                            busySampleId = null
                                        }
                                    }
                                },
                                shape = RoundedCornerShape(12.dp),
                                border = BorderStroke(1.dp, p.borderStrong),
                                modifier = Modifier
                                    .size(62.dp)
                                    .rtlButtonShimmer(busy = isSampleBusy, shape = RoundedCornerShape(12.dp))
                            ) {
                                MediaThumbnail(
                                    cfg = cfg,
                                    url = url,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
