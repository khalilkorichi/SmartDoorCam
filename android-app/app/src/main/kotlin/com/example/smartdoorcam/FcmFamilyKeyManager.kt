package com.example.smartdoorcam

import android.content.Context
import android.os.Build
import android.os.PowerManager
import androidx.compose.runtime.Immutable
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@Immutable
data class FcmKeyStatusSnapshot(
    val hydrated: Boolean = false,
    val fcmConfiguredInBuild: Boolean = BuildConfig.FCM_CONFIGURED,
    val firebaseReady: Boolean = false,
    val hasFamilyKey: Boolean = false,
    val hasRelayToken: Boolean = false,
    val keyFingerprint: String = "",
    val maskedToken: String = "",
    val lastSyncOk: Boolean? = null,
    val lastSyncMessage: String = ""
)

/**
 * Manages the 256-bit Family E2EE Key (Keystore-sealed), PIN-protected `SDCK1:` sharing across
 * family phones, masked FCM token persistence, and authenticated relay registration.
 *
 * Security invariants:
 * - ZERO logging of raw FCM tokens or raw E2EE key bytes (`Log.*` strictly forbidden for secrets).
 * - Wipes all temporary key byte arrays via `.fill(0)` immediately after Keystore/cipher handoff.
 * - Safe when `google-services.json` is absent: checks `FirebaseApp.getApps(ctx).isNotEmpty()` cleanly.
 */
object FcmFamilyKeyManager {
    private val _status = MutableStateFlow(FcmKeyStatusSnapshot())
    val status: StateFlow<FcmKeyStatusSnapshot> = _status.asStateFlow()

    private val fanoutExecutor: ThreadPoolExecutor by lazy {
        ThreadPoolExecutor(
            1,
            2,
            30L,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(8),
            { r -> Thread(r, "SmartDoorFcmFanout").apply { isDaemon = true } },
            ThreadPoolExecutor.DiscardOldestPolicy()
        ).apply { allowCoreThreadTimeOut(true) }
    }

    fun isFirebaseReady(context: Context): Boolean = runCatching {
        FirebaseApp.getApps(context.applicationContext).isNotEmpty()
    }.getOrDefault(false)

    /** Hydrates Keystore key fingerprint & masked token strictly off the Main Thread. */
    suspend fun refreshStatus(context: Context): FcmKeyStatusSnapshot = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val firebaseReady = isFirebaseReady(appCtx)
        val rawKey = SecureCredentialsStore.loadFcmE2eeSecret(appCtx)
        val hasKey = rawKey != null
        val fp = try {
            FcmPrivacyEngine.keyFingerprintShort(rawKey)
        } finally {
            rawKey?.fill(0)
        }
        val token = SecureCredentialsStore.loadFcmDeviceToken(appCtx)
        val hasRelayTok = SecureCredentialsStore.loadFcmRelayToken(appCtx).isNotBlank()
        val cur = _status.value
        val next = cur.copy(
            hydrated = true,
            fcmConfiguredInBuild = BuildConfig.FCM_CONFIGURED,
            firebaseReady = firebaseReady,
            hasFamilyKey = hasKey,
            hasRelayToken = hasRelayTok,
            keyFingerprint = fp,
            maskedToken = FcmPrivacyEngine.maskTokenForUi(token)
        )
        _status.value = next
        next
    }

    /** Saves or clears the standalone Cloudflare Worker / relay Bearer token inside Android Keystore. */
    suspend fun saveRelayToken(context: Context, token: String): FcmKeyStatusSnapshot = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        SecureCredentialsStore.saveFcmRelayToken(appCtx, token)
        refreshStatus(appCtx)
    }

    /** Generates a fresh 256-bit family E2EE secret key and seals it inside Android Keystore. */
    suspend fun generateNewFamilyKey(context: Context): FcmKeyStatusSnapshot = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val fresh = FcmPrivacyEngine.generateFamilySecretKey()
        try {
            SecureCredentialsStore.saveFcmE2eeSecret(appCtx, fresh)
        } finally {
            fresh.fill(0)
        }
        refreshStatus(appCtx)
    }

    /** Exports the stored Keystore family secret into a local PIN-protected `SDCK1:` transfer string. */
    suspend fun exportFamilyKeyWithPin(
        context: Context,
        pin: String,
        relayUrl: String = "",
        includeRelayToken: Boolean = false
    ): Result<String> = withContext(Dispatchers.Default) {
        runCatching {
            val appCtx = context.applicationContext
            val rawKey = SecureCredentialsStore.loadFcmE2eeSecret(appCtx)
                ?: error("لا يوجد مفتاح عائلي محفوظ بعد — أنشئ مفتاحاً أولاً")
            // Only embed standalone relay token when exporting the dedicated standalone relay URL (never leak across hosts!)
            val relayToken = if (includeRelayToken) SecureCredentialsStore.loadFcmRelayToken(appCtx) else ""
            try {
                FcmPrivacyEngine.exportFamilyKeyPinBundle(
                    secretKey32 = rawKey,
                    pin = pin,
                    relayUrl = relayUrl,
                    relayToken = relayToken
                )
            } finally {
                rawKey.fill(0)
            }
        }
    }

    /** Imports a PIN-protected `SDCK1:` family key bundle, seals key + optional relay token in Keystore, and returns optional relay URL. */
    suspend fun importFamilyKeyWithPin(
        context: Context,
        encodedBundle: String,
        pin: String
    ): Result<String> = withContext(Dispatchers.Default) {
        runCatching {
            val appCtx = context.applicationContext
            val decoded = FcmPrivacyEngine.importFamilyKeyPinBundle(encodedBundle, pin)
                ?: error("تعذر فك الحزمة — تحقق من رمز الحماية أو نص المفتاح")
            try {
                SecureCredentialsStore.saveFcmE2eeSecret(appCtx, decoded.keyBytes)
                if (decoded.relayToken.isNotBlank()) {
                    SecureCredentialsStore.saveFcmRelayToken(appCtx, decoded.relayToken)
                }
                val relay = decoded.relayUrl
                refreshStatus(appCtx)
                relay
            } finally {
                decoded.wipe()
            }
        }
    }

    /**
     * Encrypts and decrypts a genuine `SDCM1:` ring wake locally using the Keystore family key
     * (creates a key automatically if none exists yet) to verify E2EE round-trip without internet or camera!
     */
    suspend fun runLocalEncryptedSelfTest(context: Context): Result<FcmWakePayload> = withContext(Dispatchers.IO) {
        runCatching {
            val appCtx = context.applicationContext
            var key = SecureCredentialsStore.loadFcmE2eeSecret(appCtx)
            if (key == null) {
                val created = FcmPrivacyEngine.generateFamilySecretKey()
                try {
                    SecureCredentialsStore.saveFcmE2eeSecret(appCtx, created)
                    key = created.copyOf()
                } finally {
                    created.fill(0)
                }
            }
            try {
                val nowMs = System.currentTimeMillis()
                val outgoing = FcmWakePayload(
                    version = FcmPrivacyEngine.PROTOCOL_VERSION,
                    eventKind = FcmWakeEventKind.RING,
                    timestampMs = nowMs,
                    eventId = "selftest_$nowMs",
                    source = "test"
                )
                val wire = FcmPrivacyEngine.encryptWakePayload(outgoing, key)
                when (val result = FcmPrivacyEngine.decryptAndValidateWake(wire, key, nowMs = nowMs + 50L)) {
                    is FcmWakeValidationResult.Accepted -> {
                        refreshStatus(appCtx)
                        result.payload
                    }
                    is FcmWakeValidationResult.Rejected -> {
                        error("فشل التحقق من الإيقاظ المشفّر محلياً")
                    }
                }
            } finally {
                key.fill(0)
            }
        }
    }

    /** Synchronous token registration helper safe to call directly on Firebase's worker thread (`onNewToken`). */
    internal fun syncRegistrationBlocking(
        context: Context,
        cfg: ServerConfig,
        tokenOverride: String? = null,
        syncFamilyKeyIfPrimary: Boolean = false
    ): Pair<Boolean, String> {
        val appCtx = context.applicationContext
        val relayTok = SecureCredentialsStore.loadFcmRelayToken(appCtx)
        val (targetUrl, effectiveAuth) = DoorApiClient.resolveRelayTarget(cfg, relayTok)
        if (targetUrl.isBlank() || effectiveAuth.isBlank()) {
            val msg = if (cfg.usesDedicatedFcmRelay()) {
                "أضف رمز وصول الوسيط السحابي أولاً"
            } else {
                "أضف رابط الوسيط السحابي ورمز الوصول أولاً"
            }
            updateSyncStateSync(appCtx, ok = false, message = msg)
            return false to msg
        }
        if (ServerConfig.isLoopbackUrl(targetUrl)) {
            val msg = "أدخل رابط الوسيط السحابي (بدلاً من العنوان المحلي)"
            updateSyncStateSync(appCtx, ok = false, message = msg)
            return false to msg
        }
        var token = tokenOverride?.trim().orEmpty()
        if (token.isEmpty()) {
            token = SecureCredentialsStore.loadFcmDeviceToken(appCtx)
        }
        if (token.isEmpty() && isFirebaseReady(appCtx)) {
            token = fetchCurrentFirebaseTokenBlocking()
            if (token.isNotEmpty()) {
                SecureCredentialsStore.saveFcmDeviceToken(appCtx, token)
            }
        }
        if (token.isEmpty()) {
            val msg = if (!BuildConfig.FCM_CONFIGURED) {
                "بانتظار ملف التهيئة على هذا الإصدار"
            } else {
                "بانتظار جاهزية رمز الإشعارات على الجهاز"
            }
            updateSyncStateSync(appCtx, ok = false, message = msg)
            return false to msg
        }

        val role = cfg.resolvedDeviceRole()
        val label = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "Android" }
        val regRes = DoorApiClient.registerFcmTokenSync(
            cfg = cfg,
            token = token,
            role = role,
            label = label,
            relayTokenOverride = relayTok
        )
        var ok = regRes.ok
        var msg = regRes.message
        // When the PRIMARY phone explicitly syncs registration, automatically push the Keystore
        // family E2EE key over authenticated TLS so the relay/server shares the exact same key!
        if (ok && syncFamilyKeyIfPrimary && role == DeviceRole.PRIMARY) {
            val rawKey = SecureCredentialsStore.loadFcmE2eeSecret(appCtx)
            if (rawKey != null) {
                try {
                    val (keyOk, keyMsg) = DoorApiClient.uploadFcmFamilyKeySync(
                        cfg = cfg,
                        keyBytes32 = rawKey,
                        relayTokenOverride = relayTok
                    )
                    if (keyOk) {
                        msg = keyMsg
                    } else {
                        ok = false
                        msg = keyMsg
                    }
                } finally {
                    rawKey.fill(0)
                }
            } else {
                msg = "تم تسجيل الهاتف الرئيسي — أنشئ مفتاحاً عائلياً لإتمام التشفير"
            }
        } else if (ok) {
            // Detect silent E2EE key mismatch or one-sided missing key before test wakes fail with DECRYPT_FAILED!
            val rawKey = SecureCredentialsStore.loadFcmE2eeSecret(appCtx)
            val localFp = try {
                FcmPrivacyEngine.keyFingerprintShort(rawKey)
            } finally {
                rawKey?.fill(0)
            }
            val remoteFp = regRes.remoteKeyFingerprint
            if (remoteFp.isNotEmpty() && localFp.isEmpty()) {
                ok = false
                msg = "هذا الهاتف لا يملك المفتاح العائلي ($remoteFp) — استورده من الهاتف الرئيسي"
            } else if (remoteFp.isEmpty() && localFp.isNotEmpty()) {
                ok = false
                msg = "الوسيط السحابي لا يملك المفتاح العائلي بعد — اضغط «مزامنة التسجيل» من الهاتف الرئيسي"
            } else if (remoteFp.isNotEmpty() && localFp.isNotEmpty() && !remoteFp.equals(localFp, ignoreCase = true)) {
                ok = false
                msg = "بصمة مفتاح الوسيط ($remoteFp) تختلف عن مفتاح هذا الهاتف ($localFp) — زامن من الهاتف الرئيسي"
            } else if (regRes.primaryCount == 0 && !regRes.tuyaCronConfigured) {
                msg = "تم الربط — اجعل أحد الهواتف «هاتف رئيسي» لاستقبال تنبيهات الكاميرا"
            }
        }
        updateSyncStateSync(appCtx, ok = ok, message = msg)
        return ok to msg
    }

    /**
     * Compresses/downscales a doorway snapshot into a crisp bounded JPEG (`<= 68 KB`, max 854px)
     * suitable for fast `SDCP1:` AES-256-GCM ephemeral relay transfer to family phones.
     */
    internal fun prepareBoundedRelayJpeg(jpegBytes: ByteArray): ByteArray? {
        if (jpegBytes.size < 128) return null
        val isJpeg = (jpegBytes[0].toInt() and 0xFF) == 0xFF &&
            (jpegBytes[1].toInt() and 0xFF) == 0xD8 &&
            (jpegBytes[2].toInt() and 0xFF) == 0xFF
        if (isJpeg && jpegBytes.size <= 68 * 1024) {
            return jpegBytes
        }
        var decoded: android.graphics.Bitmap? = null
        var scaled: android.graphics.Bitmap? = null
        return try {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, bounds)
            val srcW = bounds.outWidth
            val srcH = bounds.outHeight
            if (srcW <= 0 || srcH <= 0) return null
            var sample = 1
            while (maxOf(srcW / sample, srcH / sample) > 1280) sample *= 2
            val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
            decoded = android.graphics.BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts) ?: return null
            val maxDim = 854
            val curMax = maxOf(decoded.width, decoded.height)
            val targetBmp = if (curMax > maxDim) {
                val ratio = maxDim.toFloat() / curMax.toFloat()
                val dstW = (decoded.width * ratio).toInt().coerceAtLeast(1)
                val dstH = (decoded.height * ratio).toInt().coerceAtLeast(1)
                scaled = android.graphics.Bitmap.createScaledBitmap(decoded, dstW, dstH, true)
                scaled
            } else {
                decoded
            }
            for (q in intArrayOf(78, 66, 54)) {
                val baos = java.io.ByteArrayOutputStream(40 * 1024)
                targetBmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, q, baos)
                val out = baos.toByteArray()
                if (out.size in 128..FcmPrivacyEngine.MAX_PHOTO_PLAIN_BYTES) return out
            }
            null
        } catch (_: Throwable) {
            null
        } finally {
            if (scaled != null && scaled !== decoded) runCatching { scaled.recycle() }
            runCatching { decoded?.recycle() }
        }
    }

    /** Uploads an E2EE `SDCP1:` doorway photo blob synchronously (for PRIMARY phone before wake or doorbell ring). */
    fun uploadEncryptedRelayPhotoSync(
        context: Context,
        cfg: ServerConfig,
        eventId: String,
        jpegBytes: ByteArray
    ): Boolean {
        if (!cfg.fcmEnabled || cfg.resolvedDeviceRole() != DeviceRole.PRIMARY) return false
        val targetUrl = cfg.effectiveFcmRelayUrl()
        if (targetUrl.isBlank() || ServerConfig.isLoopbackUrl(targetUrl)) return false
        val appCtx = context.applicationContext
        val bounded = prepareBoundedRelayJpeg(jpegBytes) ?: return false
        val safeId = eventId.trim().replace(Regex("[^A-Za-z0-9._-]"), "").take(64)
        if (safeId.length < 4) return false
        var rawKey: ByteArray? = null
        return try {
            val relayTok = SecureCredentialsStore.loadFcmRelayToken(appCtx)
            val (_, authTok) = DoorApiClient.resolveRelayTarget(cfg, relayTok)
            if (authTok.isBlank()) return false
            rawKey = SecureCredentialsStore.loadFcmE2eeSecret(appCtx) ?: return false
            val wireSdcp = FcmPrivacyEngine.encryptPhotoBlob(bounded, safeId, rawKey) ?: return false
            DoorApiClient.uploadEncryptedRelayPhotoSync(
                cfg = cfg,
                eventId = safeId,
                wireSdcp = wireSdcp,
                relayTokenOverride = relayTok
            )
        } catch (_: Throwable) {
            false
        } finally {
            rawKey?.fill(0)
        }
    }

    /** Async fire-and-forget E2EE photo upload (used when PRIMARY captures a doorbell visitor photo). */
    fun uploadEncryptedRelayPhotoAsync(
        context: Context,
        cfg: ServerConfig,
        eventId: String,
        jpegBytes: ByteArray
    ) {
        if (!cfg.fcmEnabled || cfg.resolvedDeviceRole() != DeviceRole.PRIMARY) return
        val appCtx = context.applicationContext
        val copy = jpegBytes.copyOf()
        runCatching {
            fanoutExecutor.execute {
                runCatching { uploadEncryptedRelayPhotoSync(appCtx, cfg, eventId, copy) }
            }
        }
    }

    /** Fetches and decrypts an opaque `SDCP1:` doorway photo from the standalone relay using the local Keystore Family Key. */
    fun fetchDecryptedRelayPhotoSync(
        context: Context,
        cfg: ServerConfig,
        eventId: String,
        allowLatestFallback: Boolean = false
    ): ByteArray? {
        if (!cfg.fcmEnabled) return null
        val targetUrl = cfg.effectiveFcmRelayUrl()
        if (targetUrl.isBlank() || ServerConfig.isLoopbackUrl(targetUrl)) return null
        val appCtx = context.applicationContext
        var rawKey: ByteArray? = null
        return try {
            val relayTok = SecureCredentialsStore.loadFcmRelayToken(appCtx)
            val (_, authTok) = DoorApiClient.resolveRelayTarget(cfg, relayTok)
            if (authTok.isBlank()) return null
            val fetched = DoorApiClient.fetchEncryptedRelayPhotoSync(
                cfg = cfg,
                eventId = eventId,
                allowLatestFallback = allowLatestFallback,
                relayTokenOverride = relayTok
            ) ?: return null
            rawKey = SecureCredentialsStore.loadFcmE2eeSecret(appCtx) ?: return null
            FcmPrivacyEngine.decryptPhotoBlob(
                wireSdcp = fetched.second,
                eventId = fetched.first,
                secretKey32 = rawKey
            )
        } catch (_: Throwable) {
            null
        } finally {
            rawKey?.fill(0)
        }
    }

    @Volatile
    private var lastPrimaryHeartbeatSentMs: Long = 0L

    @Volatile
    private var lastPrimaryHeartbeatState: Boolean? = null

    /**
     * Notifies the standalone Cloudflare Worker whether the PRIMARY phone's instant Pulsar WSS
     * connection is healthy so the Worker skips its fallback Tuya cron (0 Tuya API calls/day while online!).
     */
    fun sendPrimaryPulsarHeartbeatAsync(
        context: Context,
        cfg: ServerConfig,
        pulsarConnected: Boolean,
        force: Boolean = false
    ) {
        if (!cfg.fcmEnabled || cfg.resolvedDeviceRole() != DeviceRole.PRIMARY) return
        val targetUrl = cfg.effectiveFcmRelayUrl()
        if (targetUrl.isBlank() || ServerConfig.isLoopbackUrl(targetUrl)) return
        val nowMs = System.currentTimeMillis()
        if (!force &&
            lastPrimaryHeartbeatState == pulsarConnected &&
            pulsarConnected &&
            (nowMs - lastPrimaryHeartbeatSentMs) < TuyaQuotaEconomyPolicy.PRIMARY_PULSAR_HEARTBEAT_INTERVAL_MS
        ) {
            return
        }
        lastPrimaryHeartbeatState = pulsarConnected
        lastPrimaryHeartbeatSentMs = nowMs
        val appCtx = context.applicationContext
        runCatching {
            fanoutExecutor.execute {
                val relayTok = SecureCredentialsStore.loadFcmRelayToken(appCtx)
                val (_, authTok) = DoorApiClient.resolveRelayTarget(cfg, relayTok)
                if (authTok.isBlank()) return@execute
                val ok = DoorApiClient.sendPrimaryPulsarHeartbeatSync(
                    cfg = cfg,
                    pulsarConnected = pulsarConnected,
                    relayTokenOverride = relayTok
                )
                if (!ok) {
                    // Allow prompt retry on next cycle if network blipped
                    lastPrimaryHeartbeatSentMs = 0L
                }
            }
        }
    }

    /**
     * Fire-and-forget Zero-Knowledge wake broadcast initiated from the PRIMARY phone (or any viewer phone
     * when [allowAnyViewerRole] is true, e.g., dismissing sibling doorbell calls on remote Door Open):
     * - When [jpegBytes] is provided, first encrypts & uploads an opaque 120s-TTL `SDCP1:` blob to the
     *   standalone relay (`/api/fcm/photo`) so family phones immediately show the real doorway photo!
     * - Encrypts ONLY `{v,ev,ts,id,src}` locally inside Keystore into `SDCM1:...` (ZERO PII/names/photos/URLs in FCM!).
     * - Posts ONLY `{"sdcm":"SDCM1:...","exclude_token":"<self>"}` to the standalone Cloudflare Worker `/api/fcm/wake`.
     */
    fun broadcastZeroKnowledgeWakeAsync(
        context: Context,
        cfg: ServerConfig,
        eventKind: FcmWakeEventKind,
        eventId: String,
        timestampMs: Long,
        jpegBytes: ByteArray? = null,
        allowAnyViewerRole: Boolean = false
    ) {
        val role = cfg.resolvedDeviceRole()
        if (!cfg.fcmEnabled || role == DeviceRole.CAMERA_NODE) return
        if (!allowAnyViewerRole && role != DeviceRole.PRIMARY) return
        val targetUrl = cfg.effectiveFcmRelayUrl()
        if (targetUrl.isBlank() || ServerConfig.isLoopbackUrl(targetUrl)) return
        val appCtx = context.applicationContext
        val photoCopy = jpegBytes?.copyOf()
        val wakeLock = runCatching {
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SmartDoorCam:FcmFanout")?.apply {
                setReferenceCounted(false)
                acquire(12_000L)
            }
        }.getOrNull()
        try {
            fanoutExecutor.execute {
                var rawKey: ByteArray? = null
                try {
                    val relayTok = SecureCredentialsStore.loadFcmRelayToken(appCtx)
                    val (_, authTok) = DoorApiClient.resolveRelayTarget(cfg, relayTok)
                    if (authTok.isBlank()) return@execute
                    rawKey = SecureCredentialsStore.loadFcmE2eeSecret(appCtx) ?: return@execute
                    val nowMs = System.currentTimeMillis()
                    val safeTs = if (timestampMs > 0L && kotlin.math.abs(nowMs - timestampMs) < 60_000L) timestampMs else nowMs
                    val safeId = eventId.trim().replace(Regex("[^A-Za-z0-9._-]"), "").take(64)
                        .ifBlank { "p_${eventKind.wireValue}_$safeTs" }
                    if (photoCopy != null && safeId.length >= 4) {
                        val bounded = prepareBoundedRelayJpeg(photoCopy)
                        val wireSdcp = bounded?.let { FcmPrivacyEngine.encryptPhotoBlob(it, safeId, rawKey) }
                        if (wireSdcp != null) {
                            runCatching {
                                DoorApiClient.uploadEncryptedRelayPhotoSync(
                                    cfg = cfg,
                                    eventId = safeId,
                                    wireSdcp = wireSdcp,
                                    relayTokenOverride = relayTok
                                )
                            }
                        }
                    }
                    val wire = FcmPrivacyEngine.encryptWakePayload(
                        payload = FcmWakePayload(
                            version = FcmPrivacyEngine.PROTOCOL_VERSION,
                            eventKind = eventKind,
                            timestampMs = safeTs,
                            eventId = safeId,
                            source = "relay"
                        ),
                        secretKey32 = rawKey
                    )
                    val selfTok = SecureCredentialsStore.loadFcmDeviceToken(appCtx)
                    DoorApiClient.relayEncryptedWakeSync(
                        cfg = cfg,
                        wireSdcm = wire,
                        excludeToken = selfTok,
                        relayTokenOverride = relayTok,
                        targetRole = "viewers"
                    )
                } catch (_: Throwable) {
                    // Best-effort fan-out; never disrupt primary phone's own alert or ring
                } finally {
                    rawKey?.fill(0)
                    runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
                }
            }
        } catch (_: Throwable) {
            runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
        }
    }

    /** Requests the active Firebase token (when Firebase is configured) and registers it with the relay/home server. */
    suspend fun syncRegistrationWithServer(
        context: Context,
        cfg: ServerConfig,
        tokenOverride: String? = null,
        syncFamilyKeyIfPrimary: Boolean = false
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        syncRegistrationBlocking(context, cfg, tokenOverride, syncFamilyKeyIfPrimary)
    }

    /** Triggers a genuine encrypted E2EE wake broadcast from the standalone relay / server to all registered phones. */
    suspend fun sendRemoteServerTestWake(
        context: Context,
        cfg: ServerConfig
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val relayTok = SecureCredentialsStore.loadFcmRelayToken(appCtx)
        val res = DoorApiClient.triggerServerFcmTestWakeSync(cfg, relayTokenOverride = relayTok)
        updateSyncStateSync(appCtx, ok = res.first, message = res.second)
        res
    }

    /** Unregisters the stored FCM device token from the relay/server when user disables encrypted family push. */
    suspend fun unregisterFromServer(
        context: Context,
        cfg: ServerConfig
    ): Boolean = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val token = SecureCredentialsStore.loadFcmDeviceToken(appCtx)
        if (token.isBlank()) return@withContext false
        val relayTok = SecureCredentialsStore.loadFcmRelayToken(appCtx)
        val ok = DoorApiClient.unregisterFcmTokenSync(cfg, token, relayTokenOverride = relayTok)
        if (ok) {
            updateSyncStateSync(appCtx, ok = true, message = "تم إيقاف تسجيل الجهاز لدى الوسيط")
        }
        ok
    }

    fun persistNewTokenSync(context: Context, token: String) {
        val appCtx = context.applicationContext
        val clean = token.trim()
        if (clean.isEmpty()) return
        SecureCredentialsStore.saveFcmDeviceToken(appCtx, clean)
        _status.value = _status.value.copy(
            hydrated = true,
            firebaseReady = isFirebaseReady(appCtx),
            maskedToken = FcmPrivacyEngine.maskTokenForUi(clean)
        )
    }

    private fun fetchCurrentFirebaseTokenBlocking(): String {
        return try {
            val latch = java.util.concurrent.CountDownLatch(1)
            val resolvedRef = AtomicReference("")
            val directExecutor = Executor { r -> r.run() }
            FirebaseMessaging.getInstance().token.addOnCompleteListener(directExecutor) { task ->
                if (task.isSuccessful) {
                    resolvedRef.set(task.result?.trim().orEmpty())
                }
                latch.countDown()
            }
            latch.await(6, java.util.concurrent.TimeUnit.SECONDS)
            resolvedRef.get()
        } catch (_: Exception) {
            ""
        }
    }

    private fun updateSyncStateSync(context: Context, ok: Boolean, message: String) {
        val appCtx = context.applicationContext
        val rawKey = SecureCredentialsStore.loadFcmE2eeSecret(appCtx)
        val hasKey = rawKey != null
        val fp = try {
            FcmPrivacyEngine.keyFingerprintShort(rawKey)
        } finally {
            rawKey?.fill(0)
        }
        val token = SecureCredentialsStore.loadFcmDeviceToken(appCtx)
        val hasRelayTok = SecureCredentialsStore.loadFcmRelayToken(appCtx).isNotBlank()
        _status.value = FcmKeyStatusSnapshot(
            hydrated = true,
            fcmConfiguredInBuild = BuildConfig.FCM_CONFIGURED,
            firebaseReady = isFirebaseReady(appCtx),
            hasFamilyKey = hasKey,
            hasRelayToken = hasRelayTok,
            keyFingerprint = fp,
            maskedToken = FcmPrivacyEngine.maskTokenForUi(token),
            lastSyncOk = ok,
            lastSyncMessage = message
        )
    }
}
