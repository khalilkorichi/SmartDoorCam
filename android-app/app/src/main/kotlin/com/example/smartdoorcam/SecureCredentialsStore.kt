package com.example.smartdoorcam

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class TuyaCredentials(
    val endpoint: String = "https://openapi.tuyaeu.com",
    val accessId: String = "",
    val accessSecret: String = "",
    val uid: String = "",
    val deviceId: String = "",
    val openSceneId: String = "",
    val doorCloseEnabled: Boolean = false,
    val doorCloseDeviceId: String = "",
    val doorCloseDpCode: String = "accessory_lock2"
) {
    fun isConfigured(): Boolean =
        accessId.isNotBlank() && accessSecret.isNotBlank() && deviceId.isNotBlank()

    fun toJson(): JSONObject = JSONObject()
        .put("endpoint", endpoint.trim().ifBlank { "https://openapi.tuyaeu.com" })
        .put("access_id", accessId.trim())
        .put("access_secret", accessSecret.trim())
        .put("uid", uid.trim())
        .put("device_id", deviceId.trim())
        .put("open_scene_id", openSceneId.trim())
        .put("door_close_enabled", doorCloseEnabled)
        .put("door_close_device_id", doorCloseDeviceId.trim().ifBlank { deviceId.trim() })
        .put("door_close_dp_code", doorCloseDpCode.trim().ifBlank { "accessory_lock2" })

    companion object {
        fun fromJson(j: JSONObject): TuyaCredentials {
            val dev = j.optString("device_id", "")
            return TuyaCredentials(
                endpoint = j.optString("endpoint", "https://openapi.tuyaeu.com").ifBlank { "https://openapi.tuyaeu.com" },
                accessId = j.optString("access_id", ""),
                accessSecret = j.optString("access_secret", ""),
                uid = j.optString("uid", ""),
                deviceId = dev,
                openSceneId = j.optString("open_scene_id", ""),
                doorCloseEnabled = j.optBoolean("door_close_enabled", false),
                doorCloseDeviceId = j.optString("door_close_device_id", dev).ifBlank { dev },
                doorCloseDpCode = j.optString("door_close_dp_code", "accessory_lock2").ifBlank { "accessory_lock2" }
            )
        }
    }
}

/**
 * Hardware-backed Android Keystore AES-256-GCM vault:
 * - Zero hardcoded secrets anywhere in BuildConfig or APK.
 * - Stores Tuya credentials AND Windows PC API Token sealed via Android Keystore.
 * - Provides an ultra-fast RAM-cached, Keystore-wrapped 256-bit Data Encryption Key (DEK)
 *   for <0.3ms hardware-accelerated AES-256-GCM encryption of local biometrics, faces, events, and snapshots.
 * - Uses 600,000-iteration PBKDF2-HMAC-SHA256 (`SDC2:`) for family transfer bundles (backward-compatible with `SDC1:`).
 */
object SecureCredentialsStore {
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "smartdoorcam_tuya_master_aes_v1"
    private const val PREF_NAME = "smart_door_cam_secure_vault"
    private const val KEY_BLOB = "enc_tuya_creds_v1"
    private const val KEY_API_TOKEN = "enc_pc_api_token_v1"
    private const val KEY_WRAPPED_DEK = "enc_local_data_dek_v1"
    private const val KEY_LAN_TLS_PINS = "enc_lan_tls_pins_v1"
    private const val KEY_FCM_E2EE_SECRET = "enc_fcm_e2ee_secret_v1"
    private const val KEY_FCM_DEVICE_TOKEN = "enc_fcm_device_token_v1"
    private const val KEY_FCM_RELAY_TOKEN = "enc_fcm_relay_token_v1"
    private const val KEY_FACE_SYNC_PASSPHRASE = "enc_cloud_face_sync_pass_v1"

    private const val PREFIX_V2 = "SDC2:"
    private const val PREFIX_V1 = "SDC1:"

    private val masterKeyLock = Any()
    private val dekLock = Any()
    private val credsLock = Any()
    private val tokenLock = Any()
    private val pinsLock = Any()
    private val fcmKeyLock = Any()
    private val fcmTokenLock = Any()

    @Volatile
    private var cachedDek: SecretKeySpec? = null

    @Volatile
    private var cachedApiToken: String? = null

    @Volatile
    private var cachedCreds: TuyaCredentials? = null

    @Volatile
    private var cachedLanPins: Map<String, String>? = null

    @Volatile
    private var cachedFcmKey: ByteArray? = null

    @Volatile
    private var cachedFcmToken: String? = null
    @Volatile
    private var cachedFcmRelayToken: String? = null

    @Volatile
    private var cachedFaceSyncPassphrase: String? = null

    fun peekCachedCredentials(): TuyaCredentials? = cachedCreds

    private fun getOrCreateMasterKey(): SecretKey = synchronized(masterKeyLock) {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return@synchronized existing

        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        kg.init(spec)
        kg.generateKey()
    }

    private fun encryptBytesWithKeystore(plain: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateMasterKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(plain)
        val combined = ByteArray(1 + iv.size + ct.size)
        combined[0] = iv.size.toByte()
        System.arraycopy(iv, 0, combined, 1, iv.size)
        System.arraycopy(ct, 0, combined, 1 + iv.size, ct.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    private fun decryptBytesWithKeystore(b64: String): ByteArray? {
        return try {
            val combined = Base64.decode(b64, Base64.NO_WRAP)
            if (combined.size < 14) return null
            val ivLen = combined[0].toInt() and 0xFF
            if (combined.size <= 1 + ivLen) return null
            val iv = combined.copyOfRange(1, 1 + ivLen)
            val ct = combined.copyOfRange(1 + ivLen, combined.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateMasterKey(), GCMParameterSpec(128, iv))
            cipher.doFinal(ct)
        } catch (_: Exception) {
            null
        }
    }

    private fun encryptWithKeystore(plainUtf8: String): String =
        encryptBytesWithKeystore(plainUtf8.toByteArray(Charsets.UTF_8))

    private fun decryptWithKeystore(b64: String): String? =
        decryptBytesWithKeystore(b64)?.let { String(it, Charsets.UTF_8) }

    /**
     * Returns the 256-bit local Data Encryption Key (DEK), unwrapped once from Android Keystore and cached in RAM.
     * Eliminates Binder IPC overhead on file I/O while keeping the DEK sealed by hardware Keystore on disk.
     */
    fun getOrCreateDataKey(context: Context): SecretKeySpec {
        cachedDek?.let { return it }
        synchronized(dekLock) {
            cachedDek?.let { return it }
            val appCtx = context.applicationContext
            val sp = appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            val wrapped = sp.getString(KEY_WRAPPED_DEK, null)
            if (!wrapped.isNullOrBlank()) {
                // Retry once on transient Android Keystore Binder hiccup; NEVER silently overwrite
                // an existing wrapped DEK (which would permanently brick encrypted media & faces!).
                val raw = decryptBytesWithKeystore(wrapped) ?: run {
                    runCatching { Thread.sleep(60L) }
                    decryptBytesWithKeystore(wrapped)
                }
                if (raw != null && raw.size == 32) {
                    val spec = SecretKeySpec(raw, "AES")
                    raw.fill(0)
                    return spec.also { cachedDek = it }
                }
                raw?.fill(0)
                throw IllegalStateException("Android Keystore failed to unwrap existing local encryption key")
            }
            val freshKey = SecurityCrypto.randomBytes(32)
            val sealed = encryptBytesWithKeystore(freshKey)
            val spec = SecretKeySpec(freshKey, "AES")
            freshKey.fill(0)
            sp.edit().putString(KEY_WRAPPED_DEK, sealed).apply()
            return spec.also { cachedDek = it }
        }
    }

    fun encryptLocalBytes(context: Context, plaintext: ByteArray): ByteArray =
        SecurityCrypto.encryptEnvelopeBytes(getOrCreateDataKey(context), plaintext)

    fun decryptLocalBytes(context: Context, raw: ByteArray): ByteArray? =
        SecurityCrypto.decryptEnvelopeBytes(getOrCreateDataKey(context), raw)

    fun saveApiToken(context: Context, token: String) {
        synchronized(tokenLock) {
            val clean = token.trim()
            cachedApiToken = clean
            val sp = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            if (clean.isEmpty()) {
                sp.edit().remove(KEY_API_TOKEN).apply()
            } else {
                val enc = encryptWithKeystore(clean)
                sp.edit().putString(KEY_API_TOKEN, enc).apply()
            }
        }
    }

    fun loadApiToken(context: Context): String {
        cachedApiToken?.let { return it }
        synchronized(tokenLock) {
            cachedApiToken?.let { return it }
            val sp = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            val enc = sp.getString(KEY_API_TOKEN, null)
            val dec = if (!enc.isNullOrBlank()) decryptWithKeystore(enc).orEmpty() else ""
            cachedApiToken = dec
            return dec
        }
    }

    private fun loadLanPinsMap(context: Context): Map<String, String> {
        cachedLanPins?.let { return it }
        synchronized(pinsLock) {
            cachedLanPins?.let { return it }
            val sp = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            val enc = sp.getString(KEY_LAN_TLS_PINS, null)
            val map = mutableMapOf<String, String>()
            if (!enc.isNullOrBlank()) {
                val dec = decryptWithKeystore(enc)
                if (!dec.isNullOrBlank()) {
                    runCatching {
                        val j = JSONObject(dec)
                        val keys = j.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            map[k] = j.optString(k, "")
                        }
                    }
                }
            }
            return map.also { cachedLanPins = it }
        }
    }

    fun loadLanTlsPin(context: Context, host: String): String? =
        loadLanPinsMap(context)[host.trim().lowercase()]?.takeIf { it.isNotBlank() }

    fun saveLanTlsPin(context: Context, host: String, sha256Hex: String) {
        synchronized(pinsLock) {
            val next = loadLanPinsMap(context).toMutableMap()
            next[host.trim().lowercase()] = sha256Hex.trim().lowercase()
            cachedLanPins = next
            val j = JSONObject()
            for ((k, v) in next) j.put(k, v)
            val enc = encryptWithKeystore(j.toString())
            context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LAN_TLS_PINS, enc)
                .apply()
        }
    }

    fun clearLanTlsPin(context: Context, host: String) {
        synchronized(pinsLock) {
            val key = host.trim().lowercase()
            val next = loadLanPinsMap(context).toMutableMap()
            if (next.remove(key) == null) return
            cachedLanPins = next
            val sp = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            if (next.isEmpty()) {
                sp.edit().remove(KEY_LAN_TLS_PINS).apply()
            } else {
                val j = JSONObject()
                for ((k, v) in next) j.put(k, v)
                sp.edit().putString(KEY_LAN_TLS_PINS, encryptWithKeystore(j.toString())).apply()
            }
        }
    }

    fun clearAllLanTlsPins(context: Context) {
        synchronized(pinsLock) {
            cachedLanPins = emptyMap()
            context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_LAN_TLS_PINS)
                .apply()
        }
    }

    fun saveFcmE2eeSecret(context: Context, rawKey32: ByteArray) {
        require(rawKey32.size == FcmPrivacyEngine.KEY_BYTES_LEN) { "FCM family secret must be 32 bytes" }
        synchronized(fcmKeyLock) {
            val copy = rawKey32.copyOf()
            val enc = try {
                encryptBytesWithKeystore(copy)
            } catch (e: Throwable) {
                copy.fill(0)
                throw e
            }
            val old = cachedFcmKey
            cachedFcmKey = copy
            old?.fill(0)
            context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_FCM_E2EE_SECRET, enc)
                .apply()
        }
    }

    /** Returns a defensive copy of the 32-byte FCM family E2EE secret (caller should call `.fill(0)` after use). */
    fun loadFcmE2eeSecret(context: Context): ByteArray? = synchronized(fcmKeyLock) {
        cachedFcmKey?.let { cached ->
            if (cached.size == FcmPrivacyEngine.KEY_BYTES_LEN) return@synchronized cached.copyOf()
        }
        val sp = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val enc = sp.getString(KEY_FCM_E2EE_SECRET, null)
        if (enc.isNullOrBlank()) return@synchronized null
        val dec = decryptBytesWithKeystore(enc) ?: return@synchronized null
        if (dec.size != FcmPrivacyEngine.KEY_BYTES_LEN) {
            dec.fill(0)
            return@synchronized null
        }
        cachedFcmKey = dec.copyOf()
        dec
    }

    fun hasFcmE2eeSecret(context: Context): Boolean = synchronized(fcmKeyLock) {
        cachedFcmKey?.let { if (it.size == FcmPrivacyEngine.KEY_BYTES_LEN) return@synchronized true }
        val sp = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        !sp.getString(KEY_FCM_E2EE_SECRET, null).isNullOrBlank()
    }

    fun clearFcmE2eeSecret(context: Context) {
        synchronized(fcmKeyLock) {
            val old = cachedFcmKey
            cachedFcmKey = null
            old?.fill(0)
            context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_FCM_E2EE_SECRET)
                .apply()
        }
    }

    fun saveFcmDeviceToken(context: Context, token: String) {
        synchronized(fcmTokenLock) {
            val clean = token.trim()
            val sp = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            if (clean.isEmpty()) {
                cachedFcmToken = ""
                sp.edit().remove(KEY_FCM_DEVICE_TOKEN).apply()
            } else {
                val enc = encryptWithKeystore(clean)
                cachedFcmToken = clean
                sp.edit().putString(KEY_FCM_DEVICE_TOKEN, enc).apply()
            }
        }
    }

    fun loadFcmDeviceToken(context: Context): String {
        cachedFcmToken?.let { return it }
        synchronized(fcmTokenLock) {
            cachedFcmToken?.let { return it }
            val sp = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            val enc = sp.getString(KEY_FCM_DEVICE_TOKEN, null)
            val dec = if (!enc.isNullOrBlank()) decryptWithKeystore(enc).orEmpty() else ""
            cachedFcmToken = dec
            return dec
        }
    }

    /** Hardware-backed Keystore storage for the standalone Cloudflare Worker / relay Bearer token (independent of Rust). */
    fun saveFcmRelayToken(context: Context, token: String) {
        synchronized(fcmTokenLock) {
            val clean = token.trim()
            val sp = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            if (clean.isEmpty()) {
                cachedFcmRelayToken = ""
                sp.edit().remove(KEY_FCM_RELAY_TOKEN).apply()
            } else {
                val enc = encryptWithKeystore(clean)
                cachedFcmRelayToken = clean
                sp.edit().putString(KEY_FCM_RELAY_TOKEN, enc).apply()
            }
        }
    }

    fun loadFcmRelayToken(context: Context): String {
        cachedFcmRelayToken?.let { return it }
        synchronized(fcmTokenLock) {
            cachedFcmRelayToken?.let { return it }
            val sp = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            val enc = sp.getString(KEY_FCM_RELAY_TOKEN, null)
            if (enc.isNullOrBlank()) {
                cachedFcmRelayToken = ""
                return ""
            }
            val dec = decryptWithKeystore(enc) ?: return ""
            cachedFcmRelayToken = dec
            return dec
        }
    }

    /**
     * Hardware-backed Keystore storage for the local Cloud Face Sync Passphrase.
     * NEVER uploaded to Cloudflare or Firebase — stays strictly on the user's family phones!
     */
    fun saveFaceSyncPassphrase(context: Context, passphrase: String) {
        synchronized(fcmTokenLock) {
            val clean = CloudFaceSyncEngine.normalizePassphrase(passphrase)
            val sp = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            if (clean.isEmpty()) {
                cachedFaceSyncPassphrase = ""
                sp.edit().remove(KEY_FACE_SYNC_PASSPHRASE).apply()
            } else {
                val enc = encryptWithKeystore(clean)
                cachedFaceSyncPassphrase = clean
                sp.edit().putString(KEY_FACE_SYNC_PASSPHRASE, enc).apply()
            }
        }
    }

    fun loadFaceSyncPassphrase(context: Context): String {
        cachedFaceSyncPassphrase?.let { return it }
        synchronized(fcmTokenLock) {
            cachedFaceSyncPassphrase?.let { return it }
            val sp = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            val enc = sp.getString(KEY_FACE_SYNC_PASSPHRASE, null)
            if (enc.isNullOrBlank()) {
                cachedFaceSyncPassphrase = ""
                return ""
            }
            val dec = decryptWithKeystore(enc) ?: return ""
            cachedFaceSyncPassphrase = dec
            return dec
        }
    }

    fun hasFaceSyncPassphrase(context: Context): Boolean =
        CloudFaceSyncEngine.isValidPassphrase(loadFaceSyncPassphrase(context))

    fun clearFaceSyncPassphrase(context: Context) {
        saveFaceSyncPassphrase(context, "")
    }

    fun save(context: Context, creds: TuyaCredentials) {
        synchronized(credsLock) {
            cachedCreds = creds
            TuyaAlarmSnapshotClient.clearCapabilityCache()
            val enc = encryptWithKeystore(creds.toJson().toString())
            context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_BLOB, enc)
                .apply()
        }
    }

    /**
     * Loads Tuya credentials with an O(1) volatile RAM cache:
     * Android Keystore Binder IPC + AES-256-GCM decrypt runs ONCE per process instead of
     * on every 500ms/750ms local bridge request!
     */
    fun load(context: Context): TuyaCredentials {
        cachedCreds?.let { return it }
        synchronized(credsLock) {
            cachedCreds?.let { return it }
            val sp = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            val raw = sp.getString(KEY_BLOB, null)
            if (!raw.isNullOrBlank()) {
                val dec = decryptWithKeystore(raw)
                if (!dec.isNullOrBlank()) {
                    try {
                        val parsed = TuyaCredentials.fromJson(JSONObject(dec))
                        if (parsed.isConfigured()) {
                            cachedCreds = parsed
                            return parsed
                        }
                    } catch (_: Exception) {
                    }
                }
            }
            // Zero hardcoded fallback credentials! Fresh installs configure keys cleanly in Settings -> السحابة.
            return TuyaCredentials().also { cachedCreds = it }
        }
    }

    /**
     * Encrypts credentials with a family PIN (600,000-iteration PBKDF2-HMAC-SHA256 + AES-256-GCM -> SDC2:...).
     * Always call off the main thread (Dispatchers.Default).
     */
    fun exportWithPin(creds: TuyaCredentials, pin: String): String {
        return SecurityCrypto.encryptPinBundle(
            plainBytes = creds.toJson().toString().toByteArray(Charsets.UTF_8),
            pin = pin,
            v2Prefix = PREFIX_V2
        )
    }

    /**
     * Decrypts a PIN-protected credentials bundle (supports both modern SDC2: 600k and legacy SDC1: 65k).
     * Always call off the main thread (Dispatchers.Default).
     */
    fun importWithPin(encoded: String, pin: String): TuyaCredentials? {
        return try {
            val plain = SecurityCrypto.decryptPinBundle(
                encoded = encoded,
                pin = pin,
                v2Prefix = PREFIX_V2,
                legacyPrefix = PREFIX_V1
            ) ?: return null
            TuyaCredentials.fromJson(JSONObject(String(plain, Charsets.UTF_8)))
        } catch (_: Exception) {
            null
        }
    }
}
