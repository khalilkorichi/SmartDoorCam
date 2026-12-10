package com.example.smartdoorcam

import android.content.Context
import android.os.Build
import androidx.compose.runtime.Immutable
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference

@Immutable
data class FcmKeyStatusSnapshot(
    val hydrated: Boolean = false,
    val fcmConfiguredInBuild: Boolean = BuildConfig.FCM_CONFIGURED,
    val firebaseReady: Boolean = false,
    val hasFamilyKey: Boolean = false,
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

    fun isFirebaseReady(context: Context): Boolean = runCatching {
        FirebaseApp.getApps(context.applicationContext).isNotEmpty()
    }.getOrDefault(false)

    /** Hydrates Keystore key fingerprint & masked token strictly off the Main Thread. */
    suspend fun refreshStatus(context: Context): FcmKeyStatusSnapshot = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val firebaseReady = isFirebaseReady(appCtx)
        val rawKey = SecureCredentialsStore.loadFcmE2eeSecret(appCtx)
        val hasKey = rawKey != null
        val fp = FcmPrivacyEngine.keyFingerprintShort(rawKey)
        rawKey?.fill(0)
        val token = SecureCredentialsStore.loadFcmDeviceToken(appCtx)
        val cur = _status.value
        val next = cur.copy(
            hydrated = true,
            fcmConfiguredInBuild = BuildConfig.FCM_CONFIGURED,
            firebaseReady = firebaseReady,
            hasFamilyKey = hasKey,
            keyFingerprint = fp,
            maskedToken = FcmPrivacyEngine.maskTokenForUi(token)
        )
        _status.value = next
        next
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
        relayUrl: String = ""
    ): Result<String> = withContext(Dispatchers.Default) {
        runCatching {
            val appCtx = context.applicationContext
            val rawKey = SecureCredentialsStore.loadFcmE2eeSecret(appCtx)
                ?: error("لا يوجد مفتاح عائلي محفوظ بعد — أنشئ مفتاحاً أولاً")
            try {
                FcmPrivacyEngine.exportFamilyKeyPinBundle(
                    secretKey32 = rawKey,
                    pin = pin,
                    relayUrl = relayUrl
                )
            } finally {
                rawKey.fill(0)
            }
        }
    }

    /** Imports a PIN-protected `SDCK1:` family key bundle, seals it in Keystore, and returns optional relay URL. */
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
        val targetUrl = cfg.effectiveFcmRelayUrl()
        if (targetUrl.isBlank() || cfg.apiToken.isBlank()) {
            val msg = "أضف عنوان خادم المنزل ورمز الوصول في تبويب «الربط» أولاً"
            updateSyncStateSync(appCtx, ok = false, message = msg)
            return false to msg
        }
        if (ServerConfig.isLoopbackUrl(targetUrl)) {
            val msg = "أدخل عنوان خادم المنزل على الشبكة في تبويب «الربط» (بدلاً من 127.0.0.1)"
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
        var (ok, msg) = DoorApiClient.registerFcmTokenSync(
            cfg = cfg,
            token = token,
            role = role,
            label = label
        )
        // When the PRIMARY phone explicitly syncs registration, automatically push the Keystore
        // family E2EE key over authenticated TLS so the home server/relay shares the exact same key!
        if (ok && syncFamilyKeyIfPrimary && role == DeviceRole.PRIMARY) {
            val rawKey = SecureCredentialsStore.loadFcmE2eeSecret(appCtx)
            if (rawKey != null) {
                try {
                    val (keyOk, keyMsg) = DoorApiClient.uploadFcmFamilyKeySync(cfg, rawKey)
                    if (keyOk) {
                        msg = keyMsg
                    } else {
                        ok = false
                        msg = keyMsg
                    }
                } finally {
                    rawKey.fill(0)
                }
            }
        }
        updateSyncStateSync(appCtx, ok = ok, message = msg)
        return ok to msg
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

    /** Triggers a genuine encrypted E2EE wake broadcast from the home server / relay to all registered phones. */
    suspend fun sendRemoteServerTestWake(
        context: Context,
        cfg: ServerConfig
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val res = DoorApiClient.triggerServerFcmTestWakeSync(cfg)
        updateSyncStateSync(context.applicationContext, ok = res.first, message = res.second)
        res
    }

    /** Unregisters the stored FCM device token from the relay/home server when user disables encrypted family push. */
    suspend fun unregisterFromServer(
        context: Context,
        cfg: ServerConfig
    ): Boolean = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val token = SecureCredentialsStore.loadFcmDeviceToken(appCtx)
        if (token.isBlank()) return@withContext false
        val ok = DoorApiClient.unregisterFcmTokenSync(cfg, token)
        if (ok) {
            updateSyncStateSync(appCtx, ok = true, message = "تم إيقاف تسجيل الجهاز على الخادم")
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
        val fp = FcmPrivacyEngine.keyFingerprintShort(rawKey)
        rawKey?.fill(0)
        val token = SecureCredentialsStore.loadFcmDeviceToken(appCtx)
        _status.value = FcmKeyStatusSnapshot(
            hydrated = true,
            fcmConfiguredInBuild = BuildConfig.FCM_CONFIGURED,
            firebaseReady = isFirebaseReady(appCtx),
            hasFamilyKey = hasKey,
            keyFingerprint = fp,
            maskedToken = FcmPrivacyEngine.maskTokenForUi(token),
            lastSyncOk = ok,
            lastSyncMessage = message
        )
    }
}
