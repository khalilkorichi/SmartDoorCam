package com.example.smartdoorcam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject

@Immutable
data class FaceBatchImportProgress(
    val active: Boolean = false,
    val processed: Int = 0,
    val total: Int = 0,
    val accepted: Int = 0,
    val duplicateSkipped: Int = 0,
    val rejected: Int = 0,
    val lastLearningPercent: Int = 0
)

data class FaceBatchImportSummary(
    val ok: Boolean,
    val faceId: String? = null,
    val totalSelected: Int = 0,
    val accepted: Int = 0,
    val duplicateSkipped: Int = 0,
    val rejectedNoFaceOrSmall: Int = 0,
    val rejectedBlurry: Int = 0,
    val capacitySkipped: Int = 0,
    val finalSampleCount: Int = 0,
    val learningPercent: Int = 0,
    val message: String
)

/**
 * Unified Data & Control Router supporting:
 *   - "direct_cloud": 100% Standalone Android (Tuya Cloud HTTPS + MQTT/TLS + On-Device ONNX AI + Local Storage + LAN Face Auto-Sync)
 *   - "hybrid": Direct Tuya Cloud for Door Open/Close & WebRTC (never breaks if PC is off!) + Local AI/Storage + LAN Auto-Sync
 *   - "pc_server": Classic Windows PC Server (:8787) + Shared PC MJPEG Stream
 */
object DoorRepository {

    private val healthCache = TtlValueCache<String, HealthStatus>(defaultTtlMs = 25_000L, maxEntries = 8)
    private val healthCoalescer = InFlightCoalescer<String, HealthStatus>()
    private val thumbCoalescer = InFlightCoalescer<String, Bitmap?>()
    private val thumbNegativeCache = NegativeResultCache<String>(ttlMs = 5L * 60L * 1_000L, maxEntries = 512)
    private val videoAbortScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var videoDiskCacheRef: SparseDiskVideoCache? = null

    private fun remoteVideoCache(ctx: Context): SparseDiskVideoCache {
        return videoDiskCacheRef ?: synchronized(this) {
            videoDiskCacheRef ?: SparseDiskVideoCache(
                rootDir = java.io.File(ctx.applicationContext.cacheDir, "video_cache")
            ).also { videoDiskCacheRef = it }
        }
    }

    private fun remoteVideoCacheKey(cfg: ServerConfig, relativeUrl: String): String =
        "${cfg.serverUrl.trim()}|${relativeUrl.substringBefore('?').trim()}"

    /** Scopes RAM/disk thumbnail keys by server URL in `pc_server` mode so local and remote URLs never collide. */
    fun thumbnailCacheKey(cfg: ServerConfig, relativeUrl: String): String {
        val normUrl = relativeUrl.substringBefore('?').trim()
        return if (usesDirectCloud(cfg)) normUrl else "r:${cfg.serverUrl.trim()}:$normUrl"
    }

    /** Clears transient TTL & negative caches on explicit user manual refresh. */
    fun clearTransientCaches() {
        healthCache.clear()
        thumbNegativeCache.clear()
    }

    fun invalidateThumbnailNegativeCache(relativeUrl: String, cfg: ServerConfig? = null) {
        val normUrl = relativeUrl.substringBefore('?').trim()
        if (normUrl.isNotBlank()) {
            thumbNegativeCache.clearKey("d:p:$normUrl")
            thumbNegativeCache.clearKey("d:v:$normUrl")
            if (cfg != null && !usesDirectCloud(cfg)) {
                val hostPrefix = "r:${cfg.serverUrl.trim()}"
                thumbNegativeCache.clearKey("$hostPrefix:p:$normUrl")
                thumbNegativeCache.clearKey("$hostPrefix:v:$normUrl")
            }
        }
    }

    fun usesDirectCloud(cfg: ServerConfig): Boolean = cfg.operationMode != "pc_server"

    fun usesLocalBridgeForPlayer(cfg: ServerConfig): Boolean =
        cfg.operationMode == "direct_cloud" || (cfg.operationMode == "hybrid" && cfg.connectionMode != "shared_pc")

    fun playerEndpointAndToken(ctx: Context, cfg: ServerConfig): Pair<String, String> {
        return if (usesLocalBridgeForPlayer(cfg)) {
            LocalTuyaBridgeServer.ensureStarted(ctx) to LocalTuyaBridgeServer.sessionToken
        } else {
            LanTlsTrust.normalizeLanServerUrl(cfg.serverUrl) to cfg.apiToken
        }
    }

    fun mediaEndpointAndToken(ctx: Context, cfg: ServerConfig): Pair<String, String> {
        return if (usesDirectCloud(cfg)) {
            LocalTuyaBridgeServer.ensureStarted(ctx) to LocalTuyaBridgeServer.sessionToken
        } else {
            LanTlsTrust.normalizeLanServerUrl(cfg.serverUrl) to cfg.apiToken
        }
    }

    suspend fun getHealth(
        ctx: Context,
        cfg: ServerConfig,
        forceRefresh: Boolean = false
    ): HealthStatus = withContext(Dispatchers.IO) {
        val direct = usesDirectCloud(cfg)
        val creds = if (direct) SecureCredentialsStore.load(ctx) else null
        val cacheKey = if (direct) {
            val c = creds!!
            "direct:${c.endpoint.trim()}|${c.accessId.trim()}|${c.deviceId.trim()}"
        } else {
            "pc:${cfg.serverUrl.trim()}"
        }
        if (!forceRefresh) {
            healthCache.get(cacheKey)?.let { cached ->
                if (!direct) return@withContext cached
                val ov = OnDeviceVisionEngine.overlayState.value
                return@withContext cached.copy(
                    aiOnline = ov.aiReady || FaceAiEngine.isReady(),
                    suspiciousActive = ov.suspiciousActive,
                    suspiciousReason = ov.suspiciousReason,
                    recordingActive = ov.recordingActive || OnDeviceVisionEngine.isRecordingActive()
                )
            }
        }
        suspend fun fetchFreshHealth(): HealthStatus {
            val fresh = if (!direct) {
                DoorApiClient.getHealth(cfg)
            } else {
                val c = creds!!
                if (!c.isConfigured()) {
                    return HealthStatus(
                        ok = false, deviceOnline = false, sdFreeGb = 0.0, sdTotalGb = 0.0,
                        motionSwitch = true, basicFlip = false, basicOsd = false, doorCloseEnabled = false,
                        aiOnline = FaceAiEngine.isReady(), liveFramesFresh = false, suspiciousActive = false,
                        suspiciousReason = "", recordingActive = OnDeviceVisionEngine.isRecordingActive(),
                        error = "أكمل بيانات ربط الكاميرا في الإعدادات"
                    )
                }
                val ov = OnDeviceVisionEngine.overlayState.value
                TuyaQuotaTracker.init(ctx)
                if (forceRefresh) {
                    TuyaCloudClient.clearQuotaBackoff()
                } else if (TuyaCloudClient.isQuotaExhaustedNow(c)) {
                    return HealthStatus(
                        ok = false, deviceOnline = false, sdFreeGb = 0.0, sdTotalGb = 0.0,
                        motionSwitch = true, basicFlip = false, basicOsd = false, doorCloseEnabled = c.doorCloseEnabled,
                        aiOnline = ov.aiReady || FaceAiEngine.isReady(), liveFramesFresh = false,
                        suspiciousActive = ov.suspiciousActive, suspiciousReason = ov.suspiciousReason,
                        recordingActive = ov.recordingActive || OnDeviceVisionEngine.isRecordingActive(),
                        error = TuyaCloudClient.QUOTA_EXHAUSTED_MSG_AR
                    )
                } else if (!TuyaQuotaEconomyPolicy.shouldAllowApiCall(
                        category = TuyaApiCategory.HEALTH,
                        tier = TuyaQuotaTracker.currentTier(),
                        isUserInitiated = false
                    ) && TuyaPulsarClient.isConnected()
                ) {
                    // Quota Economy Mode (SAVER / STRICT_RESERVE): reuse live Pulsar health without spending 2 REST calls!
                    return HealthStatus(
                        ok = true, deviceOnline = true, sdFreeGb = 0.0, sdTotalGb = 0.0,
                        motionSwitch = true, basicFlip = false, basicOsd = false, doorCloseEnabled = c.doorCloseEnabled,
                        aiOnline = ov.aiReady || FaceAiEngine.isReady(), liveFramesFresh = false,
                        suspiciousActive = ov.suspiciousActive, suspiciousReason = ov.suspiciousReason,
                        recordingActive = ov.recordingActive || OnDeviceVisionEngine.isRecordingActive()
                    )
                }
                try {
                    val summary = TuyaCloudClient.getDeviceSummarySync(c)
                    HealthStatus(
                        ok = true,
                        deviceOnline = summary.online,
                        sdFreeGb = summary.sdFreeGb,
                        sdTotalGb = summary.sdTotalGb,
                        motionSwitch = summary.motionSwitch,
                        recordSwitch = summary.recordSwitch,
                        basicFlip = summary.basicFlip,
                        basicOsd = summary.basicOsd,
                        doorCloseEnabled = c.doorCloseEnabled,
                        aiOnline = ov.aiReady || FaceAiEngine.isReady(),
                        liveFramesFresh = false,
                        suspiciousActive = ov.suspiciousActive,
                        suspiciousReason = ov.suspiciousReason,
                        recordingActive = ov.recordingActive || OnDeviceVisionEngine.isRecordingActive()
                    )
                } catch (e: Exception) {
                    HealthStatus(
                        ok = false, deviceOnline = false, sdFreeGb = 0.0, sdTotalGb = 0.0,
                        motionSwitch = true, basicFlip = false, basicOsd = false, doorCloseEnabled = c.doorCloseEnabled,
                        aiOnline = ov.aiReady, liveFramesFresh = false, suspiciousActive = ov.suspiciousActive,
                        suspiciousReason = ov.suspiciousReason, recordingActive = ov.recordingActive,
                        error = e.message ?: "تعذر الاتصال بالكاميرا"
                    )
                }
            }
            if (fresh.ok) {
                healthCache.put(cacheKey, fresh, ttlMs = if (direct) TuyaQuotaEconomyPolicy.DIRECT_HEALTH_CACHE_TTL_MS else 10_000L)
            }
            return fresh
        }
        // Manual / post-credential forceRefresh bypasses in-flight coalescing so it never joins a stale request.
        if (forceRefresh) {
            fetchFreshHealth()
        } else {
            healthCoalescer.coalesce(cacheKey) { fetchFreshHealth() }
        }
    }

    /** Synchronous Door Open/Close used by Widget, Quick Settings Tile, and Notification Receiver (works over Wi-Fi AND 4G/5G!). */
    fun openDoorSync(ctx: Context, cfg: ServerConfig): Pair<Boolean, String> {
        val (ok, msg) = if (usesDirectCloud(cfg)) {
            val creds = SecureCredentialsStore.load(ctx)
            val (tuyaOk, _, tuyaMsg) = TuyaCloudClient.executeDoorActionSync(ctx, creds, isClose = false)
            if (tuyaOk) {
                LocalMediaStore.pushDoorActionEventAtomic(
                    ctx = ctx,
                    kind = "door_open",
                    title = "تم فتح الباب",
                    details = tuyaMsg,
                    fallbackFrameJpeg = LocalMediaStore.latestFrameJpeg
                )
            }
            tuyaOk to tuyaMsg
        } else {
            val res = DoorApiClient.requestJsonSync(cfg, "/api/door/open", "POST")
            val pcOk = res.optBoolean("ok", false)
            val pcMsg = if (pcOk) "تم فتح الباب بنجاح"
            else res.optString("error", "تعذر فتح الباب")
            pcOk to pcMsg
        }
        if (ok) {
            // Immediately end any active doorbell call (full-screen Activity + CallStyle + ringtone/vibration)
            val closedActiveCall = DoorbellCallCoordinator.dismissActiveCallOnDoorOpened(ctx)
            if (cfg.fcmEnabled && closedActiveCall) {
                val nowMs = System.currentTimeMillis()
                FcmFamilyKeyManager.broadcastZeroKnowledgeWakeAsync(
                    context = ctx,
                    cfg = cfg,
                    eventKind = FcmWakeEventKind.DOOR,
                    eventId = "door_open_$nowMs",
                    timestampMs = nowMs,
                    allowAnyViewerRole = true
                )
            }
        }
        return ok to msg
    }

    suspend fun openDoor(ctx: Context, cfg: ServerConfig): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        openDoorSync(ctx, cfg)
    }

    suspend fun closeDoor(ctx: Context, cfg: ServerConfig): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (usesDirectCloud(cfg)) {
            val creds = SecureCredentialsStore.load(ctx)
            val (ok, _, msg) = TuyaCloudClient.executeDoorActionSync(ctx, creds, isClose = true)
            if (ok) {
                LocalMediaStore.pushDoorActionEventAtomic(
                    ctx = ctx,
                    kind = "door_close",
                    title = "تم غلق الباب",
                    details = msg,
                    fallbackFrameJpeg = LocalMediaStore.latestFrameJpeg
                )
            }
            ok to msg
        } else {
            DoorApiClient.closeDoor(cfg)
        }
    }

    suspend fun toggleProperty(ctx: Context, cfg: ServerConfig, code: String, value: Boolean): Boolean = withContext(Dispatchers.IO) {
        if (usesDirectCloud(cfg)) {
            val creds = SecureCredentialsStore.load(ctx)
            TuyaCloudClient.setDevicePropertySync(creds, code, value)
        } else {
            DoorApiClient.toggleProperty(cfg, code, value)
        }
    }

    suspend fun restartCamera(ctx: Context, cfg: ServerConfig): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (usesDirectCloud(cfg)) {
            val creds = SecureCredentialsStore.load(ctx)
            val (ok, _, msg) = TuyaCloudClient.restartDeviceSync(ctx, creds)
            if (ok) {
                LocalMediaStore.pushEvent(
                    ctx,
                    "device_restart",
                    "info",
                    "إعادة تشغيل الكاميرا",
                    msg
                )
            }
            ok to msg
        } else {
            DoorApiClient.restartCamera(cfg)
        }
    }

    /** Immediately tears down active camera WebRTC/MQTT session across Direct Cloud, Hybrid, and PC Server modes. */
    suspend fun terminateActiveSession(
        ctx: Context,
        cfg: ServerConfig,
        forceDisconnect: Boolean = true
    ): Boolean = withContext(Dispatchers.IO) {
        terminateActiveSessionSync(cfg, forceDisconnect)
    }

    fun terminateActiveSessionSync(
        cfg: ServerConfig,
        forceDisconnect: Boolean = true
    ): Boolean {
        val localStopped = TuyaWebRtcMqttManager.stopAll(silent = !forceDisconnect)
        val remoteStopped = if (!usesLocalBridgeForPlayer(cfg)) {
            DoorApiClient.stopWebRtcSessionSync(cfg, clientId = "android", forceDisconnect = forceDisconnect)
        } else {
            false
        }
        return localStopped || remoteStopped
    }

    data class InstantFlushResult(
        val ok: Boolean,
        val localCleared: Boolean,
        val pcCleared: Boolean,
        val tokenRefreshed: Boolean,
        val basicPrivateSupported: Boolean,
        val privacyPulsed: Boolean,
        val zombiesPurged: Int = 0,
        val settleDelayMs: Long,
        val message: String
    )

    private val flushInProgress = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Hardware-safe 3-step Instant Session Flush (avoids Soft Reboot & flash wear):
     * 1) Immediately sends protocol 302 disconnect (force_disconnect=true, all=true) locally AND to PC server (if reachable),
     *    clears the 45s P2P cooldown guard, and refreshes Tuya OAuth token.
     * 2) Auto-checks shadow/properties for basic_private (DP 105); if supported, pulses it ON for 2.5s then guarantees OFF
     *    to drop sessions on all external devices without rebooting; if unsupported, skips cleanly and reports transparently.
     * 3) Returns settleDelayMs (~1.8s–2.6s) so UI triggers a clean WebRTC reconnect automatically.
     */
    suspend fun instantFlushSessions(
        ctx: Context,
        cfg: ServerConfig,
        onStepUpdate: ((String) -> Unit)? = null
    ): InstantFlushResult = withContext(Dispatchers.IO) {
        if (!flushInProgress.compareAndSet(false, true)) {
            return@withContext InstantFlushResult(
                ok = false, localCleared = false, pcCleared = false, tokenRefreshed = false,
                basicPrivateSupported = false, privacyPulsed = false, settleDelayMs = 0L,
                message = "جاري تنفيذ التفريغ الفوري حالياً..."
            )
        }
        try {
            val appCtx = ctx.applicationContext
            // Step 1A: Always force-close any local MQTT/WebRTC sessions & reset local guard immediately (< 1s)
            onStepUpdate?.invoke("قطع الجلسات النشطة وتصفير مؤقّت الحماية...")
            val localStopped = TuyaWebRtcMqttManager.stopAll(silent = false)
            TuyaWebRtcMqttManager.resetGuardForFlush()

            if (!usesDirectCloud(cfg)) {
                // PC Server mode: delegate full flush (PC MQTT disconnect + guard reset + Tuya token + basic_private check)
                onStepUpdate?.invoke("جاري تحديث اتصال خادم الكمبيوتر...")
                val resp = DoorApiClient.flushWebRtcSessionsSync(cfg, skipCloudPulse = false, timeoutMs = 15_000)
                val ok = resp.optBoolean("ok", false)
                val tokRef = resp.optBoolean("token_refreshed", false)
                val bpSup = resp.optBoolean("basic_private_supported", false)
                val bpPulsed = resp.optBoolean("privacy_pulsed", false)
                val (fallbackMsg, fallbackDelay) = SessionLifecyclePolicy.formatInstantFlushSummary(
                    pcCleared = ok,
                    tokenRefreshed = tokRef,
                    basicPrivateSupported = bpSup,
                    privacyPulsed = bpPulsed
                )
                val msg = resp.optString("message", "").ifBlank {
                    if (ok) fallbackMsg else resp.optString("error", "تعذر التفريغ الفوري عبر خادم الكمبيوتر")
                }
                val delayMs = resp.optLong("settle_delay_ms", fallbackDelay).coerceIn(1000L, 4000L)
                return@withContext InstantFlushResult(
                    ok = ok || localStopped,
                    localCleared = localStopped,
                    pcCleared = ok,
                    tokenRefreshed = tokRef,
                    basicPrivateSupported = bpSup,
                    privacyPulsed = bpPulsed,
                    settleDelayMs = delayMs,
                    message = msg
                )
            }

            // Direct Cloud / Hybrid mode:
            val netKind = NetworkStateMonitor.currentKind(appCtx)
            if (netKind == NetworkKind.NONE) {
                return@withContext InstantFlushResult(
                    ok = false, localCleared = true, pcCleared = false, tokenRefreshed = false,
                    basicPrivateSupported = false, privacyPulsed = false, settleDelayMs = 0L,
                    message = "تم قطع الجلسات المحلية — تحقق من اتصال الإنترنت"
                )
            }

            // Step 1B: If a LAN Windows PC server is also configured & Wi-Fi is active, quickly flush its stuck sessions too (1.8s cap)
            var pcCleared = false
            if (NetworkStateMonitor.isWifi(appCtx) && cfg.serverUrl.isNotBlank() && cfg.apiToken.isNotBlank()) {
                val pcResp = DoorApiClient.flushWebRtcSessionsSync(cfg, skipCloudPulse = true, timeoutMs = 1800)
                pcCleared = pcResp.optBoolean("ok", false)
            }

            // Step 1C: Refresh Tuya OAuth token & actively purge any leaked/persisted zombie MQTT sessions from prior runs
            val creds = SecureCredentialsStore.load(appCtx)
            val tokenRefreshed = if (creds.isConfigured()) {
                onStepUpdate?.invoke("جاري تحديث اتصال الكاميرا...")
                TuyaCloudClient.refreshTokenNowSync(creds)
            } else false
            val zombiesPurged = if (creds.isConfigured()) {
                TuyaWebRtcMqttManager.purgePersistedZombieSessionsSync(creds)
            } else 0

            // Step 2: Check basic_private (DP 105) support from shadow/properties and pulse 2.5s ONLY if supported
            var basicPrivateSupported = false
            var privacyPulsed = false
            if (creds.isConfigured()) {
                onStepUpdate?.invoke("جاري فحص حالة الكاميرا...")
                val supported = TuyaCloudClient.checkBasicPrivateSupportSync(creds, forceRefresh = false)
                basicPrivateSupported = supported
                if (supported) {
                    onStepUpdate?.invoke("جاري إنهاء الاتصالات العالقة...")
                    val (sup, pulsed) = TuyaCloudClient.pulseBasicPrivateSync(creds, holdMs = 2500L)
                    basicPrivateSupported = sup
                    privacyPulsed = pulsed
                }
            }

            val (summaryMsg, settleDelayMs) = SessionLifecyclePolicy.formatInstantFlushSummary(
                pcCleared = pcCleared,
                tokenRefreshed = tokenRefreshed,
                basicPrivateSupported = basicPrivateSupported,
                privacyPulsed = privacyPulsed,
                zombiesPurged = zombiesPurged
            )

            LocalMediaStore.pushEvent(
                appCtx,
                "session_flush",
                "info",
                "تحديث اتصال الكاميرا",
                "تم تحديث الاتصال بالكاميرا"
            )

            InstantFlushResult(
                ok = true,
                localCleared = true,
                pcCleared = pcCleared,
                tokenRefreshed = tokenRefreshed,
                basicPrivateSupported = basicPrivateSupported,
                privacyPulsed = privacyPulsed,
                zombiesPurged = zombiesPurged,
                settleDelayMs = settleDelayMs,
                message = summaryMsg
            )
        } finally {
            flushInProgress.set(false)
        }
    }

    suspend fun getEvents(ctx: Context, cfg: ServerConfig): List<DoorEventItem> = withContext(Dispatchers.IO) {
        if (usesDirectCloud(cfg)) LocalMediaStore.getEvents(ctx)
        else DoorApiClient.getEvents(cfg)
    }

    suspend fun deleteEvent(ctx: Context, cfg: ServerConfig, id: String): Boolean = withContext(Dispatchers.IO) {
        if (usesDirectCloud(cfg)) LocalMediaStore.deleteEvent(ctx, id)
        else DoorApiClient.deleteEvent(cfg, id)
    }

    suspend fun deleteEventsBatch(ctx: Context, cfg: ServerConfig, ids: Collection<String>): Pair<Int, Int> = withContext(Dispatchers.IO) {
        if (ids.isEmpty()) return@withContext 0 to 0
        if (usesDirectCloud(cfg)) {
            val ok = LocalMediaStore.deleteEventsBatch(ctx, ids)
            ok to (ids.size - ok).coerceAtLeast(0)
        } else {
            var okCount = 0
            var failCount = 0
            for (id in ids) {
                if (DoorApiClient.deleteEvent(cfg, id)) okCount++ else failCount++
            }
            okCount to failCount
        }
    }

    suspend fun getRecordings(ctx: Context, cfg: ServerConfig): List<RecordingItem> = withContext(Dispatchers.IO) {
        if (usesDirectCloud(cfg)) {
            LocalMediaStore.listRecordings(ctx)
        } else {
            val titles = LocalMediaStore.getMediaTitles(ctx)
            DoorApiClient.getRecordings(cfg).map { rec ->
                val t = titles[rec.url]
                if (t != null) rec.copy(customTitle = t) else rec
            }
        }
    }

    suspend fun getFaces(ctx: Context, cfg: ServerConfig): List<FaceItem> = withContext(Dispatchers.IO) {
        if (usesDirectCloud(cfg)) LocalMediaStore.getActiveFaces(ctx)
        else DoorApiClient.getFaces(cfg)
    }

    suspend fun enrollLiveFace(ctx: Context, cfg: ServerConfig, name: String, role: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (usesDirectCloud(cfg)) {
            val raw = LocalMediaStore.latestFrameJpeg
                ?: return@withContext false to "شغّل البث المباشر أولاً أو اختر صورة من معرض الهاتف"
            val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size)
                ?: return@withContext false to "تعذر قراءة إطار البث الحالي"
            val res = try {
                FaceAiEngine.enrollFromBitmap(ctx, name, role, bmp, source = FaceSampleRecord.SOURCE_LIVE)
            } finally {
                bmp.recycle()
            }
            if (res.first) {
                FaceSyncManager.notifyFacesMutated(ctx, cfg)
            }
            res
        } else {
            DoorApiClient.enrollLiveFace(cfg, name, role)
        }
    }

    suspend fun enrollFaceFromBitmap(ctx: Context, cfg: ServerConfig, name: String, role: String, bmp: Bitmap): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (usesDirectCloud(cfg)) {
            val res = FaceAiEngine.enrollFromBitmap(ctx, name, role, bmp)
            if (res.first) {
                FaceSyncManager.notifyFacesMutated(ctx, cfg)
            }
            res
        } else {
            // In PC server mode, upload base64 JPEG to PC /api/faces
            val baos = java.io.ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 88, baos)
            val b64 = android.util.Base64.encodeToString(baos.toByteArray(), android.util.Base64.NO_WRAP)
            val j = DoorApiClient.requestJsonSync(
                cfg, "/api/faces", "POST",
                JSONObject().put("name", name).put("role", role).put("image_b64", b64)
            )
            if (j.optBoolean("ok", false)) true to "تم حفظ الوجه ($name) بنجاح"
            else false to j.optString("error", "تعذر تسجيل الوجه")
        }
    }

    suspend fun deleteFace(ctx: Context, cfg: ServerConfig, id: String): Boolean = withContext(Dispatchers.IO) {
        if (usesDirectCloud(cfg)) {
            val ok = LocalMediaStore.markFaceDeleted(ctx, id)
            FaceAiEngine.reloadFaceCache(ctx)
            if (ok) {
                FaceSyncManager.notifyFacesMutated(ctx, cfg)
            }
            ok
        } else {
            DoorApiClient.deleteFace(cfg, id)
        }
    }

    suspend fun updateFaceMetadata(ctx: Context, cfg: ServerConfig, id: String, newName: String, newRole: String): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            if (!usesDirectCloud(cfg)) {
                return@withContext false to "تعديل بيانات الوجه متاح في الوضع المستقل على الهاتف"
            }
            val ok = LocalMediaStore.updateFaceMetadata(ctx, id, newName, newRole)
            if (ok) {
                FaceAiEngine.reloadFaceCache(ctx)
                FaceSyncManager.notifyFacesMutated(ctx, cfg)
                true to "تم تحديث بيانات الوجه بنجاح"
            } else {
                false to "تعذر تحديث بيانات الوجه"
            }
        }

    /**
     * Pure square portrait crop geometry helper (JVM-testable):
     * - When a face bounding box is detected, frames a generous `2.15×` square portrait centered slightly above
     *   the face center so hair and shoulders sit naturally inside a circular avatar.
     * - Otherwise falls back cleanly to a centered square crop so ANY user-selected photo always succeeds.
     * Returns `(left, top, size)` clamped strictly inside `[0..srcW, 0..srcH]`.
     */
    internal fun computeSmartSquarePortraitCrop(
        srcW: Int,
        srcH: Int,
        faceX: Float? = null,
        faceY: Float? = null,
        faceW: Float? = null,
        faceH: Float? = null
    ): Triple<Int, Int, Int> {
        val w = srcW.coerceAtLeast(1)
        val h = srcH.coerceAtLeast(1)
        val maxSide = minOf(w, h)
        if (faceX != null && faceY != null && faceW != null && faceH != null && faceW > 8f && faceH > 8f) {
            val side = (maxOf(faceW, faceH) * 2.15f).toInt().coerceIn(32.coerceAtMost(maxSide), maxSide)
            val cx = faceX + faceW * 0.5f
            val cy = faceY + faceH * 0.42f // slight upward bias for natural circular headroom
            val left = (cx - side * 0.5f).toInt().coerceIn(0, (w - side).coerceAtLeast(0))
            val top = (cy - side * 0.5f).toInt().coerceIn(0, (h - side).coerceAtLeast(0))
            return Triple(left, top, side)
        }
        val left = ((w - maxSide) / 2).coerceAtLeast(0)
        val top = ((h - maxSide) / 2).coerceAtLeast(0)
        return Triple(left, top, maxSide)
    }

    private fun prepareProfileAvatarJpeg(ctx: Context, src: Bitmap): ByteArray? {
        if (src.width < 16 || src.height < 16) return null
        val det = runCatching {
            FaceAiEngine.detectFaces(ctx, src, 0.45f).maxByOrNull { it.w * it.h }
        }.getOrNull()
        val (left, top, side) = computeSmartSquarePortraitCrop(
            srcW = src.width,
            srcH = src.height,
            faceX = det?.x,
            faceY = det?.y,
            faceW = det?.w,
            faceH = det?.h
        )
        val cropped = runCatching { Bitmap.createBitmap(src, left, top, side, side) }.getOrNull() ?: return null
        val targetDim = side.coerceAtMost(512)
        val scaled = if (cropped.width != targetDim || cropped.height != targetDim) {
            try {
                Bitmap.createScaledBitmap(cropped, targetDim, targetDim, true)
            } finally {
                if (cropped !== src) cropped.recycle()
            }
        } else {
            cropped
        }
        return try {
            val baos = java.io.ByteArrayOutputStream(48 * 1024)
            scaled.compress(Bitmap.CompressFormat.JPEG, 88, baos)
            var bytes = baos.toByteArray()
            if (bytes.size > 240_000) {
                baos.reset()
                scaled.compress(Bitmap.CompressFormat.JPEG, 78, baos)
                bytes = baos.toByteArray()
            }
            bytes.takeIf { it.size in 200..900_000 }
        } finally {
            if (scaled !== src) scaled.recycle()
        }
    }

    /** Updates a person's profile avatar from a user-selected gallery image URI (preserving all embeddings). */
    suspend fun updateFaceAvatarFromUri(
        ctx: Context,
        cfg: ServerConfig,
        faceId: String,
        uri: Uri
    ): Pair<Boolean, String> = withContext(Dispatchers.Default) {
        if (!usesDirectCloud(cfg)) {
            return@withContext false to "تعديل صورة البروفايل متاح في الوضع المستقل على الهاتف"
        }
        val bmp = withContext(Dispatchers.IO) {
            FaceAiEngine.decodeBitmapWithExif(ctx, uri, maxDim = 1280)
        } ?: return@withContext false to "تعذر قراءة الصورة المختارة"
        val jpeg = try {
            prepareProfileAvatarJpeg(ctx, bmp)
        } finally {
            bmp.recycle()
        } ?: return@withContext false to "تعذر تجهيز صورة البروفايل"
        withContext(Dispatchers.IO) {
            val (ok, urlOrErr) = LocalMediaStore.updateFaceAvatar(ctx, faceId, jpeg)
            if (!ok) return@withContext false to urlOrErr
            invalidateThumbnailNegativeCache(urlOrErr, cfg)
            FaceAiEngine.reloadFaceCache(ctx)
            FaceSyncManager.notifyFacesMutated(ctx, cfg)
            true to "تم تحديث صورة البروفايل بنجاح"
        }
    }

    /** Sets an existing captured sample/snapshot media URL as the person's profile avatar (preserving all embeddings). */
    suspend fun updateFaceAvatarFromMediaUrl(
        ctx: Context,
        cfg: ServerConfig,
        faceId: String,
        mediaUrl: String
    ): Pair<Boolean, String> = withContext(Dispatchers.Default) {
        if (!usesDirectCloud(cfg)) {
            return@withContext false to "تعديل صورة البروفايل متاح في الوضع المستقل على الهاتف"
        }
        val rel = mediaUrl.trim().removePrefix("/media/").trim('/')
        val parts = rel.split('/', limit = 2)
        if (parts.size != 2) return@withContext false to "تعذر قراءة الصورة المختارة"
        val rawBytes = withContext(Dispatchers.IO) {
            LocalMediaStore.readMediaBytes(ctx, parts[0], parts[1])
        } ?: return@withContext false to "تعذر قراءة الصورة المحفوظة"
        val bmp = LocalMediaStore.decodeSampledBitmap(rawBytes, maxDimension = 1024)
            ?: return@withContext false to "تعذر فك الصورة المختارة"
        val jpeg = try {
            prepareProfileAvatarJpeg(ctx, bmp)
        } finally {
            bmp.recycle()
        } ?: return@withContext false to "تعذر تجهيز صورة البروفايل"
        withContext(Dispatchers.IO) {
            val (ok, urlOrErr) = LocalMediaStore.updateFaceAvatar(ctx, faceId, jpeg)
            if (!ok) return@withContext false to urlOrErr
            invalidateThumbnailNegativeCache(urlOrErr, cfg)
            FaceAiEngine.reloadFaceCache(ctx)
            FaceSyncManager.notifyFacesMutated(ctx, cfg)
            true to "تم تحديث صورة البروفايل بنجاح"
        }
    }

    /** Loads up to 16 local sample thumbnails for the reusable profile avatar picker dialog. */
    suspend fun listPersonAvatarSamples(ctx: Context, cfg: ServerConfig, faceId: String): List<FaceSampleRecord> =
        withContext(Dispatchers.IO) {
            if (!usesDirectCloud(cfg)) emptyList()
            else LocalMediaStore.listFaceSamples(ctx, faceId).filter { !it.imageUrl.isNullOrBlank() }.take(16)
        }

    suspend fun addFaceAngleSample(ctx: Context, cfg: ServerConfig, faceId: String, bmp: Bitmap): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            if (!usesDirectCloud(cfg)) {
                return@withContext false to "إضافة زوايا متعددة متاحة في الوضع المستقل على الهاتف"
            }
            val res = FaceAiEngine.addAngleSampleFromBitmap(ctx, faceId, bmp)
            if (res.first) {
                FaceSyncManager.notifyFacesMutated(ctx, cfg)
            }
            res
        }

    /**
     * Unlimited multi-photo batch face enrollment / angle-append (O(1) peak RAM — zero 30-photo ceiling!).
     * Decodes and analyzes one photo at a time on Dispatchers.Default, immediately recycles bitmaps,
     * filters duplicates (>0.96 cosine) and blurry/empty shots, and emits live progress updates.
     */
    suspend fun importFaceBatchFromUris(
        ctx: Context,
        cfg: ServerConfig,
        uris: List<Uri>,
        targetFaceId: String? = null,
        newFaceName: String = "",
        newFaceRole: String = "عائلة",
        onProgress: (FaceBatchImportProgress) -> Unit = {}
    ): FaceBatchImportSummary = withContext(Dispatchers.Default) {
        val cappedUris = uris
        if (cappedUris.isEmpty()) {
            return@withContext FaceBatchImportSummary(ok = false, message = "لم يتم اختيار أي صور")
        }
        val cleanName = stripEmojis(newFaceName).trim()
        val cleanRole = stripEmojis(newFaceRole).trim().ifBlank { "عائلة" }
        if (targetFaceId.isNullOrBlank() && cleanName.isBlank()) {
            return@withContext FaceBatchImportSummary(ok = false, message = "أدخل الاسم أولاً قبل اختيار الصور")
        }

        // PC-Server fallback mode: enroll first valid photo via /api/faces
        if (!usesDirectCloud(cfg)) {
            if (!targetFaceId.isNullOrBlank()) {
                return@withContext FaceBatchImportSummary(
                    ok = false,
                    message = "إضافة زوايا متعددة متاحة في الوضع المستقل على الهاتف"
                )
            }
            onProgress(FaceBatchImportProgress(active = true, processed = 0, total = 1))
            val bmp = withContext(Dispatchers.IO) {
                FaceAiEngine.decodeBitmapWithExif(ctx, cappedUris.first(), maxDim = 1280)
            } ?: return@withContext FaceBatchImportSummary(ok = false, message = "تعذر قراءة الصورة المختارة")
            val (ok, msg) = try {
                enrollFaceFromBitmap(ctx, cfg, cleanName, cleanRole, bmp)
            } finally {
                bmp.recycle()
            }
            onProgress(FaceBatchImportProgress(active = false, processed = 1, total = 1, accepted = if (ok) 1 else 0))
            return@withContext FaceBatchImportSummary(
                ok = ok,
                totalSelected = 1,
                accepted = if (ok) 1 else 0,
                finalSampleCount = if (ok) 1 else 0,
                learningPercent = if (ok) 30 else 0,
                message = msg
            )
        }

        val total = cappedUris.size
        var activeFaceId = targetFaceId?.takeIf { it.isNotBlank() }
        var processed = 0
        var accepted = 0
        var duplicateSkipped = 0
        var rejectedNoFaceOrSmall = 0
        var rejectedBlurry = 0
        var capacitySkipped = 0
        var finalSamples = 0
        var lastPct = 0
        var lastErrorMsg = ""

        onProgress(FaceBatchImportProgress(active = true, processed = 0, total = total))

        for (uri in cappedUris) {
            kotlin.coroutines.coroutineContext.ensureActive()
            val bmp = withContext(Dispatchers.IO) {
                FaceAiEngine.decodeBitmapWithExif(ctx, uri, maxDim = 1280)
            }
            if (bmp == null) {
                rejectedNoFaceOrSmall++
                processed++
                onProgress(
                    FaceBatchImportProgress(
                        active = true,
                        processed = processed,
                        total = total,
                        accepted = accepted,
                        duplicateSkipped = duplicateSkipped,
                        rejected = rejectedNoFaceOrSmall + rejectedBlurry + capacitySkipped,
                        lastLearningPercent = lastPct
                    )
                )
                continue
            }

            val res = try {
                if (activeFaceId == null) {
                    FaceAiEngine.enrollFromBitmapDetailed(ctx, cleanName, cleanRole, bmp)
                } else {
                    FaceAiEngine.addAngleSampleFromBitmapDetailed(ctx, activeFaceId, bmp)
                }
            } finally {
                bmp.recycle()
            }

            when (res.status) {
                SampleEnrollStatus.ADDED -> {
                    if (activeFaceId == null && !res.faceId.isNullOrBlank()) {
                        activeFaceId = res.faceId
                    }
                    accepted++
                    finalSamples = res.totalSamples
                    lastPct = res.learningPercent
                }
                SampleEnrollStatus.DUPLICATE_SKIPPED -> {
                    duplicateSkipped++
                    if (res.totalSamples > 0) finalSamples = res.totalSamples
                    if (res.learningPercent > 0) lastPct = res.learningPercent
                }
                SampleEnrollStatus.BLURRY_REJECTED -> {
                    rejectedBlurry++
                    lastErrorMsg = res.message
                }
                SampleEnrollStatus.NO_FACE, SampleEnrollStatus.FACE_TOO_SMALL -> {
                    rejectedNoFaceOrSmall++
                    lastErrorMsg = res.message
                }
                SampleEnrollStatus.CAPACITY_REACHED -> {
                    capacitySkipped++
                    if (res.totalSamples > 0) finalSamples = res.totalSamples
                    if (res.learningPercent > 0) lastPct = res.learningPercent
                }
                else -> {
                    rejectedNoFaceOrSmall++
                    lastErrorMsg = res.message
                }
            }

            processed++
            onProgress(
                FaceBatchImportProgress(
                    active = true,
                    processed = processed,
                    total = total,
                    accepted = accepted,
                    duplicateSkipped = duplicateSkipped,
                    rejected = rejectedNoFaceOrSmall + rejectedBlurry + capacitySkipped,
                    lastLearningPercent = lastPct
                )
            )
        }

        if (accepted > 0) {
            withContext(Dispatchers.IO) {
                FaceSyncManager.notifyFacesMutated(ctx, cfg)
            }
        }

        val totalRejected = rejectedNoFaceOrSmall + rejectedBlurry
        val ok = accepted > 0
        val summaryMsg = when {
            accepted > 0 && targetFaceId.isNullOrBlank() -> {
                val extras = buildList {
                    if (duplicateSkipped > 0) add("تجاهل $duplicateSkipped مكررة")
                    if (totalRejected > 0) add("استبعاد $totalRejected غير واضحة")
                }.joinToString(" • ")
                val suffix = if (extras.isNotEmpty()) " ($extras)" else ""
                "تم حفظ «$cleanName» بـ $accepted عينة$suffix • التعلم $lastPct%"
            }
            accepted > 0 -> {
                val extras = buildList {
                    if (duplicateSkipped > 0) add("تجاهل $duplicateSkipped مكررة")
                    if (totalRejected > 0) add("استبعاد $totalRejected غير واضحة")
                }.joinToString(" • ")
                val suffix = if (extras.isNotEmpty()) " ($extras)" else ""
                "تمت إضافة $accepted زاوية جديدة$suffix • الإجمالي $finalSamples عينة • التعلم $lastPct%"
            }
            duplicateSkipped > 0 && totalRejected == 0 -> {
                "جميع الصور المختارة ($duplicateSkipped) مطابقة لزوايا محفوظة مسبقاً"
            }
            capacitySkipped > 0 -> {
                "تعذر إضافة الصور المختارة حالياً"
            }
            else -> {
                lastErrorMsg.ifBlank { "لم يتم العثور على وجوه واضحة في الصور المختارة ($total)" }
            }
        }

        onProgress(
            FaceBatchImportProgress(
                active = false,
                processed = processed,
                total = total,
                accepted = accepted,
                duplicateSkipped = duplicateSkipped,
                rejected = totalRejected + capacitySkipped,
                lastLearningPercent = lastPct
            )
        )

        FaceBatchImportSummary(
            ok = ok,
            faceId = activeFaceId,
            totalSelected = total,
            accepted = accepted,
            duplicateSkipped = duplicateSkipped,
            rejectedNoFaceOrSmall = rejectedNoFaceOrSmall,
            rejectedBlurry = rejectedBlurry,
            capacitySkipped = capacitySkipped,
            finalSampleCount = finalSamples,
            learningPercent = lastPct,
            message = summaryMsg
        )
    }

    /** 1-tap enrollment directly from an unknown visitor event snapshot URL. */
    suspend fun enrollFaceFromMediaUrl(
        ctx: Context,
        cfg: ServerConfig,
        mediaUrl: String,
        name: String,
        role: String
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val bmp = fetchBitmap(ctx, cfg, mediaUrl)
            ?: return@withContext false to "تعذر تحميل لقطة الزائر للتسجيل"
        if (usesDirectCloud(cfg)) {
            val res = FaceAiEngine.enrollFromBitmap(ctx, name, role, bmp, source = FaceSampleRecord.SOURCE_EVENT)
            if (res.first) {
                FaceSyncManager.notifyFacesMutated(ctx, cfg)
            }
            res
        } else {
            enrollFaceFromBitmap(ctx, cfg, name, role, bmp)
        }
    }

    /** 1-tap merge of an unknown visitor snapshot into an EXISTING Person Profile's unlimited sample store. */
    suspend fun mergeMediaUrlIntoFace(
        ctx: Context,
        cfg: ServerConfig,
        mediaUrl: String,
        targetFaceId: String
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!usesDirectCloud(cfg)) {
            return@withContext false to "دمج اللقطات متاح في الوضع المستقل على الهاتف"
        }
        val bmp = fetchBitmap(ctx, cfg, mediaUrl)
            ?: return@withContext false to "تعذر تحميل لقطة الزائر للدمج"
        val res = FaceAiEngine.addAngleSampleFromBitmap(ctx, targetFaceId, bmp, source = FaceSampleRecord.SOURCE_EVENT)
        if (res.first) {
            FaceSyncManager.notifyFacesMutated(ctx, cfg)
        }
        res
    }

    /**
     * Unified Active Face Attribution Correction entry point (called from both EventsPage and RecordingsPage):
     * - Loads snapshot photo OR extracts a clean frame from encrypted/plain MP4 video
     * - Extracts aligned 128-D SFace embedding + cropped face JPEG via ONNX Runtime
     * - Executes atomic `LocalMediaStore.correctFaceAttribution(...)` (unlearn wrong profile + contrastive negative
     *   + enroll/upgrade high-priority user-verified sample + re-attribute events & recording badges)
     * - Immediately reloads FaceAiEngine RAM models & centroids and syncs over Home Wi-Fi if connected
     */
    suspend fun correctFaceAttribution(
        ctx: Context,
        cfg: ServerConfig,
        eventId: String? = null,
        snapshotUrl: String? = null,
        videoUrl: String? = null,
        wrongFaceId: String? = null,
        targetFaceId: String? = null,
        createNewName: String? = null,
        createNewRole: String = "عائلة"
    ): FaceAttributionCorrectionResult = withContext(Dispatchers.IO) {
        if (!usesDirectCloud(cfg)) {
            return@withContext FaceAttributionCorrectionResult(
                ok = false,
                message = "تصحيح التعرف والتعلم النشط متاح في الوضع المستقل على الهاتف"
            )
        }
        // Load best visual frame (prefer snapshot JPEG first, then encrypted/plain video frame)
        val snapBmp = snapshotUrl?.takeIf { it.isNotBlank() }?.let { fetchBitmap(ctx, cfg, it) }
        val vidBmp = if (snapBmp == null && !videoUrl.isNullOrBlank()) {
            LocalMediaStore.extractVideoFrameForFaceAi(ctx, videoUrl)
        } else null
        val frameBmp = snapBmp ?: vidBmp

        val extracted = if (frameBmp != null) {
            try {
                FaceAiEngine.extractFaceSampleForCorrection(ctx, frameBmp)
            } finally {
                // Only recycle bitmaps we allocated directly from video extraction (LocalMediaStore previewCache owns snapBmp!)
                if (vidBmp != null && frameBmp === vidBmp) {
                    runCatching { vidBmp.recycle() }
                }
            }
        } else null

        val result = LocalMediaStore.correctFaceAttribution(
            ctx = ctx,
            eventId = eventId,
            snapshotUrl = snapshotUrl,
            videoUrl = videoUrl,
            wrongFaceId = wrongFaceId,
            targetFaceId = targetFaceId,
            createNewName = createNewName,
            createNewRole = createNewRole,
            extractedEmbedding = extracted?.embedding,
            qualityScore = extracted?.qualityScore ?: FaceTransferEngine.DEFAULT_SAMPLE_QUALITY,
            faceCropJpeg = extracted?.faceCropJpeg
        )
        if (result.ok) {
            FaceAiEngine.reloadFaceCache(ctx)
            FaceSyncManager.notifyFacesMutated(ctx, cfg)
        }
        result
    }

    /** Loads complete Person Profile (face metadata + unlimited encrypted samples + suggestions + visit analytics) in parallel off-main-thread. */
    suspend fun loadPersonProfileData(
        ctx: Context,
        cfg: ServerConfig,
        faceId: String,
        cachedFaces: List<FaceItem>,
        allEvents: List<DoorEventItem>,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L
    ): PersonProfileData? = coroutineScope {
        val direct = usesDirectCloud(cfg)
        val cachedFallback = cachedFaces.firstOrNull { it.id == faceId }
        val faceDef = async(Dispatchers.IO) {
            if (direct) LocalMediaStore.getActiveFaces(ctx).firstOrNull { it.id == faceId } ?: cachedFallback
            else cachedFallback
        }
        val samplesDef = async(Dispatchers.IO) {
            if (direct) LocalMediaStore.listFaceSamples(ctx, faceId) else emptyList()
        }
        val suggestionsDef = async(Dispatchers.IO) {
            if (direct) LocalMediaStore.listLearningSuggestions(ctx, faceId) else emptyList()
        }

        val freshFace = faceDef.await() ?: return@coroutineScope null
        val statsDef = async(Dispatchers.Default) {
            PersonAnalyticsEngine.computeVisitStats(
                faceId = freshFace.id,
                personName = freshFace.name,
                events = allEvents,
                nowEpochSec = nowEpochSec
            )
        }
        val samples = samplesDef.await()
        val suggestions = suggestionsDef.await()
        val stats = statsDef.await()
        PersonProfileData(
            face = freshFace.copy(
                sampleCount = maxOf(freshFace.sampleCount, samples.size),
                pendingSuggestionsCount = suggestions.size
            ),
            samples = samples,
            suggestions = suggestions,
            stats = stats
        )
    }

    suspend fun deleteFaceSample(ctx: Context, cfg: ServerConfig, faceId: String, sampleId: String): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            if (!usesDirectCloud(cfg)) {
                return@withContext false to "إدارة العينات متاحة في الوضع المستقل على الهاتف"
            }
            val res = FaceAiEngine.deleteFaceSample(ctx, faceId, sampleId)
            if (res.first) {
                FaceSyncManager.notifyFacesMutated(ctx, cfg)
            }
            res
        }

    suspend fun getLearningSuggestions(ctx: Context, cfg: ServerConfig, faceId: String? = null): List<FaceLearningSuggestion> =
        withContext(Dispatchers.IO) {
            if (!usesDirectCloud(cfg)) emptyList()
            else LocalMediaStore.listLearningSuggestions(ctx, faceId)
        }

    suspend fun approveLearningSuggestion(ctx: Context, cfg: ServerConfig, suggestionId: String): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            if (!usesDirectCloud(cfg)) return@withContext false to "غير متاح في هذا الوضع"
            val res = FaceAiEngine.approveLearningSuggestion(ctx, suggestionId)
            if (res.first) {
                FaceSyncManager.notifyFacesMutated(ctx, cfg)
            }
            res
        }

    suspend fun dismissLearningSuggestion(ctx: Context, cfg: ServerConfig, suggestionId: String): Boolean =
        withContext(Dispatchers.IO) {
            if (!usesDirectCloud(cfg)) false
            else LocalMediaStore.dismissLearningSuggestion(ctx, suggestionId)
        }

    suspend fun getFullConfig(ctx: Context, cfg: ServerConfig): JSONObject? = withContext(Dispatchers.IO) {
        if (usesDirectCloud(cfg)) LocalMediaStore.loadSettings(ctx)
        else DoorApiClient.getFullConfig(cfg)
    }

    suspend fun saveFullConfig(ctx: Context, cfg: ServerConfig, fullConfig: JSONObject): Boolean = withContext(Dispatchers.IO) {
        if (usesDirectCloud(cfg)) {
            LocalMediaStore.saveSettings(ctx, fullConfig)
            OnDeviceVisionEngine.reloadSettings(ctx)
            true
        } else {
            DoorApiClient.saveFullConfig(cfg, fullConfig)
        }
    }

    suspend fun fetchBitmap(ctx: Context, cfg: ServerConfig, relativeUrl: String): Bitmap? = withContext(Dispatchers.IO) {
        if (usesDirectCloud(cfg)) {
            LocalMediaStore.loadLocalBitmap(ctx, relativeUrl)
        } else {
            val normUrl = relativeUrl.substringBefore('?').trim()
            if (normUrl.isBlank()) return@withContext null
            val key = "pc:${cfg.serverUrl.trim()}:$normUrl@1440"
            LocalMediaStore.getCachedPreview(key)?.let { return@withContext it }
            val bmp = DoorApiClient.fetchBitmap(cfg, normUrl)
            if (bmp != null) LocalMediaStore.putCachedPreview(key, bmp)
            bmp
        }
    }

    suspend fun deleteMedia(ctx: Context, cfg: ServerConfig, relativeUrl: String): Boolean = withContext(Dispatchers.IO) {
        val ok = if (usesDirectCloud(cfg)) LocalMediaStore.deleteMedia(ctx, relativeUrl)
        else DoorApiClient.deleteRecording(cfg, relativeUrl)
        if (ok) {
            LocalMediaStore.removeMediaTitle(ctx, relativeUrl)
            if (!usesDirectCloud(cfg)) {
                remoteVideoCache(ctx).invalidate(remoteVideoCacheKey(cfg, relativeUrl))
                LocalMediaStore.invalidateThumb(thumbnailCacheKey(cfg, relativeUrl), ctx)
                invalidateThumbnailNegativeCache(relativeUrl, cfg)
            }
        }
        ok
    }

    suspend fun deleteMediaBatch(ctx: Context, cfg: ServerConfig, urls: Collection<String>): Pair<Int, Int> = withContext(Dispatchers.IO) {
        var okCount = 0
        var failCount = 0
        val direct = usesDirectCloud(cfg)
        for (u in urls) {
            val ok = if (direct) LocalMediaStore.deleteMedia(ctx, u)
            else DoorApiClient.deleteRecording(cfg, u)
            if (ok) {
                LocalMediaStore.removeMediaTitle(ctx, u)
                if (!direct) {
                    remoteVideoCache(ctx).invalidate(remoteVideoCacheKey(cfg, u))
                    LocalMediaStore.invalidateThumb(thumbnailCacheKey(cfg, u), ctx)
                    invalidateThumbnailNegativeCache(u, cfg)
                }
                okCount++
            } else {
                failCount++
            }
        }
        okCount to failCount
    }

    suspend fun renameMedia(ctx: Context, relativeUrl: String, newTitle: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        LocalMediaStore.renameMediaTitle(ctx, relativeUrl, newTitle)
    }

    suspend fun exportMediaBatchToGallery(
        ctx: Context,
        cfg: ServerConfig,
        items: List<RecordingItem>
    ): Pair<Int, Int> = withContext(Dispatchers.IO) {
        var okCount = 0
        var failCount = 0
        for (it in items) {
            val (ok, _) = exportMediaToGallery(ctx, cfg, it.url, it.kind == "video")
            if (ok) okCount++ else failCount++
        }
        okCount to failCount
    }

    /** Prepares transient decrypted share files via FileProvider for Android Share Sheet (supports 1 or multiple items). */
    suspend fun prepareShareUris(
        ctx: Context,
        cfg: ServerConfig,
        items: List<RecordingItem>
    ): List<android.net.Uri> = withContext(Dispatchers.IO) {
        val appCtx = ctx.applicationContext
        val sDir = LocalMediaStore.shareTempDir(appCtx)
        sDir.listFiles()?.forEach { runCatching { it.delete() } }
        val authority = "${appCtx.packageName}.fileprovider"
        val uris = mutableListOf<android.net.Uri>()
        for (item in items.take(20)) {
            val isVid = item.kind == "video"
            val file: java.io.File? = if (usesDirectCloud(cfg)) {
                LocalMediaStore.prepareShareTempFile(appCtx, item.url, isVid)
            } else {
                val pinnedCached = if (isVid) {
                    remoteVideoCache(appCtx).openCompleteFilePinned(remoteVideoCacheKey(cfg, item.url))
                } else null
                if (pinnedCached != null) {
                    pinnedCached.use { pinned ->
                        val ext = item.filename.substringAfterLast('.', "mp4")
                        val outFile = java.io.File(sDir, "share_${System.currentTimeMillis()}_${uris.size}.$ext")
                        runCatching { pinned.file.copyTo(outFile, overwrite = true); outFile }.getOrNull()
                    }
                } else try {
                    val conn = DoorApiClient.openMediaStreamConn(cfg, item.url, "GET", timeoutMs = 15_000)
                    try {
                        if (conn.responseCode !in 200..299) null
                        else {
                            val ext = item.filename.substringAfterLast('.', if (isVid) "mp4" else "jpg")
                            val outFile = java.io.File(sDir, "share_${System.currentTimeMillis()}_${uris.size}.$ext")
                            outFile.outputStream().use { out -> conn.inputStream.use { inp -> inp.copyTo(out, 65536) } }
                            outFile
                        }
                    } finally {
                        conn.disconnect()
                    }
                } catch (_: Exception) {
                    null
                }
            }
            if (file != null && file.exists()) {
                runCatching {
                    uris.add(androidx.core.content.FileProvider.getUriForFile(appCtx, authority, file))
                }
            }
        }
        uris
    }

    suspend fun exportMediaToGallery(
        ctx: Context,
        cfg: ServerConfig,
        relativeUrl: String,
        isVideo: Boolean
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (usesDirectCloud(cfg)) {
            return@withContext LocalMediaStore.exportToGallery(ctx, relativeUrl, isVideo)
        }
        val cleanName = relativeUrl.substringAfterLast('/').substringBefore('?')
            .ifBlank { if (isVideo) "video_${System.currentTimeMillis()}.mp4" else "snap_${System.currentTimeMillis()}.jpg" }
        val mime = when {
            cleanName.endsWith(".mp4", ignoreCase = true) -> "video/mp4"
            cleanName.endsWith(".webm", ignoreCase = true) -> "video/webm"
            cleanName.endsWith(".png", ignoreCase = true) -> "image/png"
            isVideo -> "video/mp4"
            else -> "image/jpeg"
        }
        try {
            val pinnedVideo = if (isVideo) {
                remoteVideoCache(ctx).openCompleteFilePinned(remoteVideoCacheKey(cfg, relativeUrl))
            } else null
            val conn = if (pinnedVideo == null) {
                DoorApiClient.openMediaStreamConn(cfg, relativeUrl, "GET", timeoutMs = 15_000)
            } else null
            try {
                if (conn != null && conn.responseCode !in 200..299) {
                    return@withContext false to "تعذر تنزيل الملف من الخادم (${conn.responseCode})"
                }
                val resolver = ctx.applicationContext.contentResolver
                val collection = if (isVideo) {
                    android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                } else {
                    android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                }
                val relDir = if (isVideo) {
                    android.os.Environment.DIRECTORY_MOVIES + "/SmartDoorCam"
                } else {
                    android.os.Environment.DIRECTORY_PICTURES + "/SmartDoorCam"
                }
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, cleanName)
                    put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mime)
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                        put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, relDir)
                        put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                }
                val itemUri = resolver.insert(collection, values)
                    ?: return@withContext false to "تعذر إنشاء الملف في معرض الهاتف"
                try {
                    resolver.openOutputStream(itemUri)?.use { out ->
                        if (pinnedVideo != null) {
                            pinnedVideo.file.inputStream().use { inp -> inp.copyTo(out, 65536) }
                        } else {
                            conn!!.inputStream.use { inp -> inp.copyTo(out, 65536) }
                        }
                    } ?: throw IllegalStateException("تعذر فتح ملف المعرض للكتابة")
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                        val done = android.content.ContentValues().apply {
                            put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0)
                        }
                        resolver.update(itemUri, done, null, null)
                    }
                    true to "تم الحفظ في معرض الهاتف بنجاح"
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    runCatching { resolver.delete(itemUri, null, null) }
                    throw ce
                } catch (e: Exception) {
                    runCatching { resolver.delete(itemUri, null, null) }
                    false to (e.message ?: "تعذر حفظ الملف في المعرض")
                }
            } finally {
                runCatching { pinnedVideo?.close() }
                conn?.disconnect()
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            false to (e.message ?: "تعذر الاتصال بالخادم")
        }
    }

    /**
     * Sparse disk-cached `MediaDataSource` for self-signed TOFU-pinned LAN HTTPS (`pc_server` mode).
     * - Persists aligned 256 KB chunks into `cacheDir/video_cache/` (80 MB LRU) so looping, scrubbing,
     *   reopening, exporting, and sharing consume 0 extra KB!
     * - Never buffers unbounded `200 OK` responses into RAM (streams directly to disk with 64 MB cap).
     * - Implements `AbortableMediaDataSource` so dismissing the player aborts any blocked socket in <5ms!
     */
    private class RemoteLanVideoMediaDataSource(
        private val diskCache: SparseDiskVideoCache,
        private val cacheKey: String,
        private val cfg: ServerConfig,
        private val relativeUrl: String
    ) : android.media.MediaDataSource(), AbortableMediaDataSource {
        private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
        private val activeConns = mutableSetOf<java.net.HttpURLConnection>()
        private val stateLock = Any()
        private val networkLock = Any()

        @Volatile
        private var cachedTotalSize: Long = -2L
        @Volatile
        private var diskHandle: SparseDiskVideoCache.EntryHandle? = null

        private val chunkSize = SparseDiskVideoCache.DEFAULT_CHUNK_SIZE
        // Small 1-chunk RAM mirror for hot sequential reads without extra syscalls
        private var ramChunkIdx: Int = -1
        private var ramChunkBytes: ByteArray? = null

        /** Non-blocking Main-Thread-safe abort: flips closed flag synchronously and disconnects sockets on Dispatchers.IO. */
        override fun abortActiveIo() {
            closed.set(true)
            val snapshot = synchronized(activeConns) {
                if (activeConns.isEmpty()) emptyList()
                else activeConns.toList().also { activeConns.clear() }
            }
            if (snapshot.isNotEmpty()) {
                videoAbortScope.launch {
                    snapshot.forEach { conn -> runCatching { conn.disconnect() } }
                }
            }
        }

        private fun registerActiveConn(conn: java.net.HttpURLConnection): Boolean {
            synchronized(activeConns) {
                if (closed.get()) return false
                activeConns.add(conn)
                return true
            }
        }

        private fun unregisterActiveConn(conn: java.net.HttpURLConnection) {
            synchronized(activeConns) {
                activeConns.remove(conn)
            }
        }

        private fun ensureSizeAndHandle(): Long {
            if (closed.get()) return -1L
            val existing = cachedTotalSize
            if (existing != -2L) return existing
            // Fast path: pin complete cached file so LRU eviction cannot delete it before EntryHandle is acquired (0 HEAD!)
            diskCache.openCompleteFilePinned(cacheKey)?.use { pinned ->
                val sz = pinned.file.length()
                if (sz > 0L) {
                    synchronized(stateLock) {
                        if (!closed.get()) {
                            cachedTotalSize = sz
                            if (diskHandle == null) diskHandle = diskCache.openOrCreate(cacheKey, sz)
                        }
                    }
                    return if (closed.get()) -1L else sz
                }
            }
            val probedSize = synchronized(networkLock) {
                if (closed.get()) return -1L
                val again = cachedTotalSize
                if (again != -2L) return again
                try {
                    val conn = DoorApiClient.openMediaStreamConn(cfg, relativeUrl, "HEAD", timeoutMs = 5_000)
                    if (!registerActiveConn(conn)) {
                        runCatching { conn.disconnect() }
                        return -1L
                    }
                    try {
                        if (closed.get()) return -1L
                        if (conn.responseCode in 200..299) {
                            conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
                        } else -1L
                    } finally {
                        unregisterActiveConn(conn)
                        runCatching { conn.disconnect() }
                    }
                } catch (_: Exception) {
                    -1L
                }
            }
            synchronized(stateLock) {
                if (closed.get()) return -1L
                cachedTotalSize = probedSize
                if (probedSize > 0L && diskHandle == null) {
                    diskHandle = diskCache.openOrCreate(cacheKey, probedSize)
                }
            }
            return probedSize
        }

        override fun getSize(): Long = ensureSizeAndHandle()

        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (closed.get() || size <= 0 || position < 0L) return -1
            val total = ensureSizeAndHandle()
            if (total <= 0L || position >= total) return -1

            val chunkIdx = (position / chunkSize.toLong()).toInt()
            val inChunkOff = (position % chunkSize.toLong()).toInt()
            val chunkStart = chunkIdx.toLong() * chunkSize.toLong()
            val expectedChunkLen = minOf(chunkSize.toLong(), total - chunkStart).toInt()
            val toCopyMax = minOf(size, expectedChunkLen - inChunkOff)

            // 1) Hot 1-chunk RAM mirror check
            synchronized(stateLock) {
                if (closed.get()) return -1
                if (ramChunkIdx == chunkIdx) {
                    val ram = ramChunkBytes
                    if (ram != null && inChunkOff < ram.size) {
                        val n = minOf(toCopyMax, ram.size - inChunkOff)
                        System.arraycopy(ram, inChunkOff, buffer, offset, n)
                        return n
                    }
                }
            }

            // 2) Persistent sparse disk cache check (0 KB network on loops, scrubs, reopens!)
            val handle = diskHandle
            if (handle != null && handle.isChunkPresent(chunkIdx)) {
                val n = handle.readCachedChunkSlice(chunkIdx, inChunkOff, buffer, offset, toCopyMax)
                if (n > 0) return n
            }

            if (closed.get()) return -1

            // 3) Aligned 256 KB Range GET serialized under networkLock (never holds stateLock; abortActiveIo never locks networkLock!)
            val endInclusive = (chunkStart + expectedChunkLen.toLong() - 1L).coerceAtLeast(chunkStart)
            return synchronized(networkLock) {
                if (closed.get()) return -1
                // Re-check disk cache in case a sibling reader fetched this chunk while waiting on networkLock
                if (handle != null && handle.isChunkPresent(chunkIdx)) {
                    val n = handle.readCachedChunkSlice(chunkIdx, inChunkOff, buffer, offset, toCopyMax)
                    if (n > 0) return n
                }
                try {
                    val conn = DoorApiClient.openMediaStreamConn(
                        cfg = cfg,
                        relativeUrl = relativeUrl,
                        method = "GET",
                        rangeHeader = "bytes=$chunkStart-$endInclusive",
                        timeoutMs = 6_000
                    )
                    if (!registerActiveConn(conn)) {
                        runCatching { conn.disconnect() }
                        return -1
                    }
                    try {
                        if (closed.get()) return -1
                        val code = conn.responseCode
                        if (code == 206) {
                            val chunkBytes = readBoundedBytes(conn.inputStream, expectedChunkLen) { closed.get() }
                            if (chunkBytes == null || chunkBytes.isEmpty() || closed.get()) return -1
                            if (chunkBytes.size == expectedChunkLen) {
                                handle?.writeChunk(chunkIdx, chunkBytes, chunkBytes.size)
                            }
                            synchronized(stateLock) {
                                if (closed.get()) return -1
                                ramChunkIdx = chunkIdx
                                ramChunkBytes = chunkBytes
                            }
                            if (inChunkOff >= chunkBytes.size) return -1
                            val n = minOf(toCopyMax, chunkBytes.size - inChunkOff)
                            System.arraycopy(chunkBytes, inChunkOff, buffer, offset, n)
                            n
                        } else if (code == 200) {
                            // Server ignored Range: stream directly to disk (bounded 64 MB cap, ZERO full-video RAM buffer!)
                            if (handle == null) return -1
                            conn.inputStream.use { inp ->
                                handle.writeFullStreamBounded(inp, isAborted = { closed.get() })
                            }
                            if (closed.get()) return -1
                            handle.readCachedChunkSlice(chunkIdx, inChunkOff, buffer, offset, toCopyMax)
                        } else {
                            -1
                        }
                    } finally {
                        unregisterActiveConn(conn)
                        runCatching { conn.disconnect() }
                    }
                } catch (_: Exception) {
                    -1
                }
            }
        }

        private fun readBoundedBytes(inp: java.io.InputStream, maxBytes: Int, isAborted: () -> Boolean): ByteArray? {
            val out = java.io.ByteArrayOutputStream(minOf(maxBytes, 65_536))
            val tmp = ByteArray(16 * 1024)
            var total = 0
            inp.use { stream ->
                while (!isAborted() && total < maxBytes) {
                    val toRead = minOf(tmp.size, maxBytes - total)
                    val n = stream.read(tmp, 0, toRead)
                    if (n <= 0) break
                    out.write(tmp, 0, n)
                    total += n
                }
            }
            return if (isAborted()) null else out.toByteArray()
        }

        override fun close() {
            abortActiveIo()
            synchronized(stateLock) {
                ramChunkBytes = null
                ramChunkIdx = -1
                runCatching { diskHandle?.close() }
                diskHandle = null
            }
        }
    }

    sealed class VideoPlaybackSource {
        data class LocalFile(val file: java.io.File) : VideoPlaybackSource()
        data class StreamSource(val dataSource: android.media.MediaDataSource) : VideoPlaybackSource()
    }

    /** Opens a video source for direct native TextureView + MediaPlayer playback (Standalone SDCV1 & PC LAN HTTPS). */
    suspend fun openVideoPlaybackSource(ctx: Context, cfg: ServerConfig, relativeUrl: String): VideoPlaybackSource? =
        withContext(Dispatchers.IO) {
            val normUrl = relativeUrl.substringBefore('?').trim()
            if (normUrl.isBlank()) return@withContext null
            if (usesDirectCloud(cfg)) {
                val (ds, file) = LocalMediaStore.openVideoMediaSource(ctx, normUrl)
                if (!kotlin.coroutines.coroutineContext.isActive) {
                    runCatching { ds?.close() }
                    return@withContext null
                }
                when {
                    ds != null -> VideoPlaybackSource.StreamSource(ds)
                    file != null -> VideoPlaybackSource.LocalFile(file)
                    else -> null
                }
            } else {
                val cache = remoteVideoCache(ctx)
                val cacheKey = remoteVideoCacheKey(cfg, normUrl)
                // Always serve via RemoteLanVideoMediaDataSource so SparseDiskVideoCache pins the entry via EntryHandle
                // across playback; when 100% cached on disk, getSize()/readAt() consume 0 network bytes!
                val ds = RemoteLanVideoMediaDataSource(cache, cacheKey, cfg, normUrl)
                val sz = ds.size
                if (sz > 0L && kotlin.coroutines.coroutineContext.isActive) VideoPlaybackSource.StreamSource(ds)
                else {
                    runCatching { ds.close() }
                    null
                }
            }
        }

    /**
     * Fast multi-tier cached thumbnail loader (RAM LRU -> encrypted disk LRU -> in-flight coalescing -> negative cache)
     * for BOTH photos and MP4/WebM videos in Standalone & TOFU-pinned PC Server modes.
     */
    suspend fun fetchThumbnail(ctx: Context, cfg: ServerConfig, relativeUrl: String, isVideo: Boolean): Bitmap? {
        val normUrl = relativeUrl.substringBefore('?').trim()
        if (normUrl.isBlank()) return null
        val direct = usesDirectCloud(cfg)
        val thumbKey = thumbnailCacheKey(cfg, normUrl)
        LocalMediaStore.getCachedThumb(thumbKey)?.let { return it }

        val reqKey = "${if (direct) "d" else "r:${cfg.serverUrl.trim()}"}:${if (isVideo) "v" else "p"}:$normUrl"
        if (thumbNegativeCache.isNegative(reqKey)) return null

        val appCtx = ctx.applicationContext
        return thumbCoalescer.coalesce(reqKey) {
            LocalMediaStore.getCachedThumb(thumbKey)?.let { return@coalesce it }
            // Tier 2: Encrypted persistent disk thumbnail cache (0 KB network, 0 MediaMetadataRetriever!)
            withContext(Dispatchers.IO) {
                LocalMediaStore.readDiskThumb(appCtx, thumbKey)
            }?.let { return@coalesce it }

            val decoded = if (direct) {
                if (isVideo) LocalMediaStore.loadVideoThumbnailAsync(appCtx, normUrl)
                else LocalMediaStore.loadPhotoThumbnailAsync(appCtx, normUrl)
            } else {
                val sem = if (isVideo) LocalMediaStore.videoDecodeSemaphore else LocalMediaStore.photoDecodeSemaphore
                sem.withPermit {
                    kotlin.coroutines.coroutineContext.ensureActive()
                    LocalMediaStore.getCachedThumb(thumbKey)?.let { return@withPermit it }
                    withContext(Dispatchers.IO) {
                        kotlin.coroutines.coroutineContext.ensureActive()
                        if (!isVideo) {
                            val bmp = DoorApiClient.fetchBitmap(cfg, normUrl, maxDimension = 420)
                            if (bmp != null) LocalMediaStore.putCachedThumb(thumbKey, bmp)
                            bmp
                        } else {
                            val retriever = android.media.MediaMetadataRetriever()
                            val ds = RemoteLanVideoMediaDataSource(
                                diskCache = remoteVideoCache(appCtx),
                                cacheKey = remoteVideoCacheKey(cfg, normUrl),
                                cfg = cfg,
                                relativeUrl = normUrl
                            )
                            try {
                                retriever.setDataSource(ds)
                                val raw = LocalMediaStore.extractBestVideoFrame(retriever)
                                    ?: return@withContext null
                                val maxW = 360
                                val thumb = if (raw.width > maxW && raw.width > 0) {
                                    val h = ((raw.height.toFloat() / raw.width.toFloat()) * maxW).toInt().coerceAtLeast(1)
                                    val sc = Bitmap.createScaledBitmap(raw, maxW, h, true)
                                    if (sc !== raw) raw.recycle()
                                    sc
                                } else raw
                                LocalMediaStore.putCachedThumb(thumbKey, thumb)
                                thumb
                            } catch (ce: kotlinx.coroutines.CancellationException) {
                                throw ce
                            } catch (_: Exception) {
                                null
                            } finally {
                                runCatching { retriever.release() }
                                runCatching { ds.close() }
                            }
                        }
                    }
                }
            }

            if (decoded != null) {
                // Persist non-null thumbnails to encrypted disk cache (especially huge win for videos & PC LAN!)
                if (isVideo || !direct) {
                    withContext(Dispatchers.IO) { LocalMediaStore.writeDiskThumb(appCtx, thumbKey, decoded) }
                }
                thumbNegativeCache.clearKey(reqKey)
            } else {
                thumbNegativeCache.markNegative(reqKey)
            }
            decoded
        }
    }
}
