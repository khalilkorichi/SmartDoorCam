package com.example.smartdoorcam

import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Explicit multi-device role preventing Tuya Pulsar Failover subscription stealing
 * and simultaneous camera P2P session collisions (`close_reason=100`) across up to 4 family phones.
 */
enum class DeviceRole(val wireValue: String, val labelAr: String) {
    PRIMARY("primary", "هاتف رئيسي"),
    FAMILY_MEMBER("family_member", "فرد عائلة"),
    HOME_SERVER_CLIENT("home_server_client", "خادم المنزل"),
    CAMERA_NODE("camera_node", "جهاز كاميرا");

    companion object {
        fun fromWire(raw: String?): DeviceRole = when (raw?.trim()?.lowercase(Locale.US)) {
            "family_member", "family" -> FAMILY_MEMBER
            "home_server_client", "home_server", "server_client" -> HOME_SERVER_CLIENT
            "camera_node", "camera", "cam_node" -> CAMERA_NODE
            else -> PRIMARY
        }
    }
}

/** Strict allowlist of wake event types permitted inside Zero-Knowledge `SDCM1:` FCM payloads. */
enum class FcmWakeEventKind(val wireValue: String) {
    RING("ring"),
    MISSED_RING("missed_ring"),
    MOTION("motion"),
    DOOR("door"),
    ALERT("alert"),
    SYNC_FACES("sync_faces"),
    CAM_STREAM("cam_stream"),
    CAM_ALERT("cam_alert"),
    CAM_RESET("cam_reset");

    companion object {
        fun fromWire(raw: String?): FcmWakeEventKind? = when (raw?.trim()?.lowercase(Locale.US)) {
            "ring" -> RING
            "missed_ring" -> MISSED_RING
            "motion" -> MOTION
            "door" -> DOOR
            "alert" -> ALERT
            "sync_faces" -> SYNC_FACES
            "cam_stream" -> CAM_STREAM
            "cam_alert" -> CAM_ALERT
            "cam_reset" -> CAM_RESET
            else -> null
        }
    }
}

/** Validated, zero-PII wake signal decrypted from a `SDCM1:` FCM data-only message. */
data class FcmWakePayload(
    val version: Int = FcmPrivacyEngine.PROTOCOL_VERSION,
    val eventKind: FcmWakeEventKind,
    val timestampMs: Long,
    val eventId: String,
    val source: String = "relay"
)

enum class FcmRejectReason {
    EMPTY_OR_BAD_PREFIX,
    EXCEEDS_MAX_SIZE,
    INVALID_KEY_LENGTH,
    DECRYPT_FAILED,
    INVALID_JSON,
    INVALID_VERSION,
    FORBIDDEN_PII_FIELD,
    FORBIDDEN_CONTENT,
    INVALID_EVENT_KIND,
    INVALID_EVENT_ID,
    INVALID_SOURCE,
    REPLAY_EXPIRED,
    FUTURE_TIMESTAMP_SKEW,
    DUPLICATE_EVENT_ID
}

sealed class FcmWakeValidationResult {
    data class Accepted(val payload: FcmWakePayload) : FcmWakeValidationResult()
    data class Rejected(val reason: FcmRejectReason, val detail: String = "") : FcmWakeValidationResult()
}

/** Decoded contents of a local PIN-protected `SDCK1:` family key transfer bundle. */
data class DecodedFamilyKeyBundle(
    val keyBytes: ByteArray,
    val relayUrl: String = "",
    val relayToken: String = ""
) {
    fun wipe() {
        keyBytes.fill(0)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DecodedFamilyKeyBundle) return false
        return keyBytes.contentEquals(other.keyBytes) &&
            relayUrl == other.relayUrl &&
            relayToken == other.relayToken
    }

    override fun hashCode(): Int {
        var result = keyBytes.contentHashCode()
        result = 31 * result + relayUrl.hashCode()
        result = 31 * result + relayToken.hashCode()
        return result
    }
}

/** Effective per-device capabilities enforced by [MultiDeviceRolePolicy]. */
data class DeviceRoleCapabilities(
    val role: DeviceRole,
    val allowTuyaPulsar: Boolean,
    val allowBackgroundHeadlessBurst: Boolean,
    val allowDoorbellBackgroundBurst: Boolean,
    val allowFallbackCloudPoll: Boolean,
    val allowFcmWake: Boolean,
    val allowLanSse: Boolean,
    val fetchVisitorFromHomeServer: Boolean,
    val allowManualLiveAndDoor: Boolean
)

/**
 * Pure-Kotlin, zero-Android-framework Zero-Knowledge E2EE engine for Firebase Cloud Messaging (`SDCM1:`).
 *
 * Security invariants:
 * - Wire format: `"SDCM1:" + Base64(IV[12] || AES-256-GCM Ciphertext || Tag[16])` with AAD `"SDCM1:wake:v1"`.
 * - Strictly byte-compatible with `rust-app/src/fcm.rs`.
 * - Strict key allowlist `{"v","ev","ts","id","src"}` + explicit PII field & URL denylist.
 * - Anti-replay window (`<= 90s` old, `<= 30s` future skew) + thread-safe cross-channel event deduplicator.
 * - PIN-protected local family key transfer (`SDCK1:`) via PBKDF2-HMAC-SHA256 (600,000 iters) + AES-256-GCM.
 */
object FcmPrivacyEngine {
    const val PROTOCOL_VERSION = 1
    const val WIRE_PREFIX = "SDCM1:"
    const val PHOTO_WIRE_PREFIX = "SDCP1:"
    const val KEY_BUNDLE_PREFIX = "SDCK1:"
    const val KEY_BYTES_LEN = 32
    const val IV_BYTES_LEN = 12
    const val GCM_TAG_BYTES_LEN = 16
    const val GCM_TAG_BITS = 128
    const val MAX_WIRE_BYTES = 2048
    const val MAX_PLAINTEXT_BYTES = 1024
    const val MAX_PHOTO_PLAIN_BYTES = 96 * 1024
    const val MAX_PHOTO_WIRE_BYTES = 144 * 1024
    const val MAX_WAKE_AGE_MS = 90_000L
    const val MAX_FUTURE_SKEW_MS = 30_000L

    private val AAD_BYTES: ByteArray = "SDCM1:wake:v1".toByteArray(Charsets.UTF_8)

    fun aadBytesCopy(): ByteArray = AAD_BYTES.copyOf()

    private val ALLOWED_WAKE_KEYS = setOf("v", "ev", "ts", "id", "src")
    private val FORBIDDEN_PII_KEYS = setOf(
        "name", "person", "person_name", "personname",
        "face", "face_id", "faceid", "image", "photo",
        "snapshot", "snapshot_url", "snapshoturl",
        "video", "video_url", "videourl", "url",
        "role", "person_role", "personrole",
        "title", "details", "body", "avatar", "embedding",
        "notification", "pic", "thumbnail", "img"
    )
    private val ALLOWED_SOURCES = setOf("relay", "home_server", "test", "camnode")
    private val SAFE_EVENT_ID_RE = Regex("^[A-Za-z0-9_.:-]{1,96}$")
    private val SAFE_PHOTO_ID_RE = Regex("^[A-Za-z0-9._-]{4,64}$")
    private val rng = SecureRandom()

    private fun isValidPhotoMagic(bytes: ByteArray): Boolean {
        if (bytes.size < 12) return false
        val isJpeg = (bytes[0].toInt() and 0xFF) == 0xFF &&
            (bytes[1].toInt() and 0xFF) == 0xD8 &&
            (bytes[2].toInt() and 0xFF) == 0xFF
        val isPng = (bytes[0].toInt() and 0xFF) == 0x89 &&
            bytes[1].toInt() == 0x50 &&
            bytes[2].toInt() == 0x4E &&
            bytes[3].toInt() == 0x47
        return isJpeg || isPng
    }

    /**
     * Encrypts a bounded JPEG/PNG doorway snapshot into an opaque `SDCP1:` AES-256-GCM envelope
     * bound cryptographically to [eventId] via AAD (`SDCP1:photo:v1:<eventId>`).
     * Never sent through Google FCM — used exclusively for 120s ephemeral E2EE relay transfer to family phones.
     */
    fun encryptPhotoBlob(
        imageBytes: ByteArray,
        eventId: String,
        secretKey32: ByteArray
    ): String? {
        val cleanId = eventId.trim()
        if (secretKey32.size != KEY_BYTES_LEN) return null
        if (!SAFE_PHOTO_ID_RE.matches(cleanId)) return null
        if (imageBytes.size !in 128..MAX_PHOTO_PLAIN_BYTES) return null
        if (!isValidPhotoMagic(imageBytes)) return null
        return try {
            val iv = ByteArray(IV_BYTES_LEN).also { rng.nextBytes(it) }
            val aad = "SDCP1:photo:v1:$cleanId".toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(secretKey32, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(aad)
            val ctAndTag = cipher.doFinal(imageBytes)
            val combined = ByteArray(IV_BYTES_LEN + ctAndTag.size)
            System.arraycopy(iv, 0, combined, 0, IV_BYTES_LEN)
            System.arraycopy(ctAndTag, 0, combined, IV_BYTES_LEN, ctAndTag.size)
            val wire = PHOTO_WIRE_PREFIX + Base64.getEncoder().encodeToString(combined)
            if (wire.length <= MAX_PHOTO_WIRE_BYTES) wire else null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Decrypts an opaque `SDCP1:` AES-256-GCM photo blob using the 32-byte Keystore Family Key
     * and verifies AAD (`eventId`), size cap, and real JPEG/PNG magic bytes.
     */
    fun decryptPhotoBlob(
        wireSdcp: String?,
        eventId: String,
        secretKey32: ByteArray?
    ): ByteArray? {
        val cleanId = eventId.trim()
        val trimmed = wireSdcp?.trim().orEmpty()
        if (secretKey32 == null || secretKey32.size != KEY_BYTES_LEN) return null
        if (!SAFE_PHOTO_ID_RE.matches(cleanId)) return null
        if (!trimmed.startsWith(PHOTO_WIRE_PREFIX) || trimmed.length > MAX_PHOTO_WIRE_BYTES) return null
        val b64 = trimmed.substring(PHOTO_WIRE_PREFIX.length)
        val raw = try {
            Base64.getDecoder().decode(b64)
        } catch (_: Exception) {
            return null
        }
        if (raw.size < IV_BYTES_LEN + GCM_TAG_BYTES_LEN + 12) return null
        return try {
            val iv = raw.copyOfRange(0, IV_BYTES_LEN)
            val ctAndTag = raw.copyOfRange(IV_BYTES_LEN, raw.size)
            val aad = "SDCP1:photo:v1:$cleanId".toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(secretKey32, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(aad)
            val plain = cipher.doFinal(ctAndTag)
            if (plain.size in 128..MAX_PHOTO_PLAIN_BYTES && isValidPhotoMagic(plain)) {
                plain
            } else {
                plain.fill(0)
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun generateFamilySecretKey(): ByteArray = ByteArray(KEY_BYTES_LEN).also { rng.nextBytes(it) }

    fun encodeKeyBase64(key32: ByteArray): String {
        require(key32.size == KEY_BYTES_LEN) { "Family E2EE key must be exactly $KEY_BYTES_LEN bytes" }
        return Base64.getEncoder().encodeToString(key32)
    }

    fun decodeKeyBase64(encoded: String?): ByteArray? {
        val clean = encoded?.trim().orEmpty()
        if (clean.isEmpty()) return null
        return try {
            val normalized = clean.replace('-', '+').replace('_', '/')
            val pad = (4 - (normalized.length % 4)) % 4
            val bytes = Base64.getDecoder().decode(normalized + "=".repeat(pad))
            if (bytes.size == KEY_BYTES_LEN) bytes else {
                bytes.fill(0)
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Masks an FCM registration token for safe display (e.g. `eK9x...8a2Q`); never logs raw tokens. */
    fun maskTokenForUi(token: String?): String {
        val clean = token?.trim().orEmpty()
        if (clean.isEmpty()) return ""
        if (clean.length <= 10) return "••••"
        return "${clean.take(4)}...${clean.takeLast(4)}"
    }

    /** Computes a short non-reversible fingerprint (first 8 hex chars of SHA-256) so family phones can verify key match. */
    fun keyFingerprintShort(key32: ByteArray?): String {
        if (key32 == null || key32.size != KEY_BYTES_LEN) return ""
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(key32)
        return buildString(8) {
            for (i in 0 until 4) {
                append(String.format(Locale.US, "%02X", digest[i].toInt() and 0xFF))
            }
        }
    }

    /** Serializes a validated wake payload into canonical zero-whitespace JSON matching Rust byte-for-byte. */
    fun serializeCanonicalWakeJson(payload: FcmWakePayload): String {
        val cleanId = payload.eventId.trim()
        val cleanSrc = payload.source.trim().lowercase(Locale.US)
        require(payload.version == PROTOCOL_VERSION) { "Unsupported version: ${payload.version}" }
        require(SAFE_EVENT_ID_RE.matches(cleanId)) { "Invalid eventId" }
        require(cleanSrc in ALLOWED_SOURCES) { "Invalid source: $cleanSrc" }
        require(payload.timestampMs > 0L) { "Timestamp must be positive" }
        val json = """{"v":${payload.version},"ev":"${payload.eventKind.wireValue}","ts":${payload.timestampMs},"id":"$cleanId","src":"$cleanSrc"}"""
        require(json.toByteArray(Charsets.UTF_8).size <= MAX_PLAINTEXT_BYTES) { "Payload exceeds max size" }
        return json
    }

    /**
     * Encrypts a Zero-Knowledge wake payload into `SDCM1:<base64>` using AES-256-GCM and a fresh 12-byte IV.
     * Refuses to encrypt any invalid or PII-tainted payload.
     */
    fun encryptWakePayload(payload: FcmWakePayload, secretKey32: ByteArray): String {
        val iv = ByteArray(IV_BYTES_LEN).also { rng.nextBytes(it) }
        return encryptWakePayloadWithIv(payload, secretKey32, iv)
    }

    /** Deterministic IV overload strictly for cross-platform Kotlin <-> Rust test vector verification. */
    internal fun encryptWakePayloadWithIv(
        payload: FcmWakePayload,
        secretKey32: ByteArray,
        iv12: ByteArray
    ): String {
        require(secretKey32.size == KEY_BYTES_LEN) { "Secret key must be $KEY_BYTES_LEN bytes" }
        require(iv12.size == IV_BYTES_LEN) { "IV must be $IV_BYTES_LEN bytes" }
        val json = serializeCanonicalWakeJson(payload)
        // Self-check through privacy gate before encryption so no caller can accidentally emit PII
        val gate = sanitizeAndValidateWakePayload(json, nowMs = payload.timestampMs, enforceFreshness = false)
        require(gate is FcmWakeValidationResult.Accepted) {
            "Privacy gate rejected outgoing wake payload: ${(gate as? FcmWakeValidationResult.Rejected)?.reason}"
        }
        val plainBytes = json.toByteArray(Charsets.UTF_8)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(secretKey32, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv12))
        cipher.updateAAD(AAD_BYTES)
        val ctAndTag = cipher.doFinal(plainBytes)
        val combined = ByteArray(IV_BYTES_LEN + ctAndTag.size)
        System.arraycopy(iv12, 0, combined, 0, IV_BYTES_LEN)
        System.arraycopy(ctAndTag, 0, combined, IV_BYTES_LEN, ctAndTag.size)
        val wire = WIRE_PREFIX + Base64.getEncoder().encodeToString(combined)
        require(wire.toByteArray(Charsets.UTF_8).size < MAX_WIRE_BYTES) { "Wire message exceeds $MAX_WIRE_BYTES bytes" }
        return wire
    }

    /**
     * Decrypts a `SDCM1:` FCM data-only string and validates schema, PII exclusion, and anti-replay freshness.
     */
    fun decryptAndValidateWake(
        wirePayload: String?,
        secretKey32: ByteArray?,
        nowMs: Long = System.currentTimeMillis(),
        enforceFreshness: Boolean = true
    ): FcmWakeValidationResult {
        if (secretKey32 == null || secretKey32.size != KEY_BYTES_LEN) {
            return FcmWakeValidationResult.Rejected(FcmRejectReason.INVALID_KEY_LENGTH, "missing or invalid 32B key")
        }
        val trimmed = wirePayload?.trim().orEmpty()
        if (trimmed.isEmpty() || !trimmed.startsWith(WIRE_PREFIX)) {
            return FcmWakeValidationResult.Rejected(FcmRejectReason.EMPTY_OR_BAD_PREFIX)
        }
        if (trimmed.toByteArray(Charsets.UTF_8).size >= MAX_WIRE_BYTES) {
            return FcmWakeValidationResult.Rejected(FcmRejectReason.EXCEEDS_MAX_SIZE)
        }
        val b64Raw = trimmed.substring(WIRE_PREFIX.length)
        val raw = try {
            val norm = b64Raw.replace('-', '+').replace('_', '/')
            val pad = (4 - (norm.length % 4)) % 4
            Base64.getDecoder().decode(norm + "=".repeat(pad))
        } catch (_: Exception) {
            return FcmWakeValidationResult.Rejected(FcmRejectReason.DECRYPT_FAILED, "bad base64")
        }
        if (raw.size < IV_BYTES_LEN + GCM_TAG_BYTES_LEN + 2) {
            return FcmWakeValidationResult.Rejected(FcmRejectReason.DECRYPT_FAILED, "truncated envelope")
        }
        val iv = raw.copyOfRange(0, IV_BYTES_LEN)
        val ctAndTag = raw.copyOfRange(IV_BYTES_LEN, raw.size)
        val plainBytes = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(secretKey32, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(AAD_BYTES)
            cipher.doFinal(ctAndTag)
        } catch (_: Exception) {
            return FcmWakeValidationResult.Rejected(FcmRejectReason.DECRYPT_FAILED, "gcm auth failed")
        }
        if (plainBytes.size > MAX_PLAINTEXT_BYTES) {
            plainBytes.fill(0)
            return FcmWakeValidationResult.Rejected(FcmRejectReason.EXCEEDS_MAX_SIZE)
        }
        val json = String(plainBytes, Charsets.UTF_8)
        plainBytes.fill(0)
        return sanitizeAndValidateWakePayload(json, nowMs = nowMs, enforceFreshness = enforceFreshness)
    }

    /**
     * Strict Zero-Knowledge Privacy Gate:
     * - Parses flat JSON without Android framework (`org.json`) dependencies.
     * - Rejects ANY forbidden PII field (name, person, face, image, photo, snapshot, url, role, etc.) or unknown key.
     * - Rejects ANY embedded URL or media path (`http://`, `https://`, `/media/`, `data:image`).
     * - Enforces anti-replay timestamp bounds (`<= 90s` old, `<= 30s` future skew).
     */
    fun sanitizeAndValidateWakePayload(
        rawJson: String,
        nowMs: Long = System.currentTimeMillis(),
        enforceFreshness: Boolean = true
    ): FcmWakeValidationResult {
        if (rawJson.toByteArray(Charsets.UTF_8).size > MAX_PLAINTEXT_BYTES) {
            return FcmWakeValidationResult.Rejected(FcmRejectReason.EXCEEDS_MAX_SIZE)
        }
        val parsed = parseFlatJsonObject(rawJson)
            ?: return FcmWakeValidationResult.Rejected(FcmRejectReason.INVALID_JSON)

        for ((rawKey, value) in parsed) {
            val lowerKey = rawKey.lowercase(Locale.US)
            if (lowerKey in FORBIDDEN_PII_KEYS || rawKey !in ALLOWED_WAKE_KEYS) {
                return FcmWakeValidationResult.Rejected(FcmRejectReason.FORBIDDEN_PII_FIELD, rawKey)
            }
            if (value is FlatJsonValue.Str) {
                val lv = value.value.lowercase(Locale.US)
                if (lv.contains("http://") || lv.contains("https://") || lv.contains("/media/") || lv.contains("data:image")) {
                    return FcmWakeValidationResult.Rejected(FcmRejectReason.FORBIDDEN_CONTENT, rawKey)
                }
            }
        }
        if (parsed.size != ALLOWED_WAKE_KEYS.size) {
            return FcmWakeValidationResult.Rejected(FcmRejectReason.INVALID_JSON, "incomplete wake fields")
        }

        val version = (parsed["v"] as? FlatJsonValue.Num)?.value?.toInt()
            ?: return FcmWakeValidationResult.Rejected(FcmRejectReason.INVALID_VERSION)
        if (version != PROTOCOL_VERSION) {
            return FcmWakeValidationResult.Rejected(FcmRejectReason.INVALID_VERSION)
        }

        val evRaw = (parsed["ev"] as? FlatJsonValue.Str)?.value
            ?: return FcmWakeValidationResult.Rejected(FcmRejectReason.INVALID_EVENT_KIND)
        val evKind = FcmWakeEventKind.fromWire(evRaw)
            ?: return FcmWakeValidationResult.Rejected(FcmRejectReason.INVALID_EVENT_KIND, evRaw)

        val tsMs = (parsed["ts"] as? FlatJsonValue.Num)?.value
            ?: return FcmWakeValidationResult.Rejected(FcmRejectReason.REPLAY_EXPIRED, "missing ts")
        if (tsMs <= 0L) {
            return FcmWakeValidationResult.Rejected(FcmRejectReason.REPLAY_EXPIRED, "non-positive ts")
        }

        val eventId = (parsed["id"] as? FlatJsonValue.Str)?.value?.trim().orEmpty()
        if (!SAFE_EVENT_ID_RE.matches(eventId)) {
            return FcmWakeValidationResult.Rejected(FcmRejectReason.INVALID_EVENT_ID)
        }

        val src = (parsed["src"] as? FlatJsonValue.Str)?.value?.trim()?.lowercase(Locale.US).orEmpty()
        if (src !in ALLOWED_SOURCES) {
            return FcmWakeValidationResult.Rejected(FcmRejectReason.INVALID_SOURCE, src)
        }

        if (enforceFreshness) {
            val ageMs = nowMs - tsMs
            if (ageMs > MAX_WAKE_AGE_MS) {
                return FcmWakeValidationResult.Rejected(FcmRejectReason.REPLAY_EXPIRED, "age=${ageMs}ms")
            }
            if (tsMs - nowMs > MAX_FUTURE_SKEW_MS) {
                return FcmWakeValidationResult.Rejected(FcmRejectReason.FUTURE_TIMESTAMP_SKEW)
            }
        }

        return FcmWakeValidationResult.Accepted(
            FcmWakePayload(
                version = version,
                eventKind = evKind,
                timestampMs = tsMs,
                eventId = eventId,
                source = src
            )
        )
    }

    /**
     * Exports the 32-byte family E2EE key (plus optional relay URL) as a local PIN-protected `SDCK1:` bundle
     * using OWASP 600,000-iteration PBKDF2-HMAC-SHA256 + AES-256-GCM from [SecurityCrypto].
     */
    fun exportFamilyKeyPinBundle(
        secretKey32: ByteArray,
        pin: String,
        relayUrl: String = "",
        relayToken: String = ""
    ): String {
        require(secretKey32.size == KEY_BYTES_LEN) { "Family key must be $KEY_BYTES_LEN bytes" }
        val keyB64 = encodeKeyBase64(secretKey32)
        val cleanRelay = escapeJsonString(relayUrl.trim().take(240))
        val cleanToken = escapeJsonString(relayToken.trim().take(256))
        val json = if (cleanToken.isNotEmpty()) {
            """{"v":1,"k":"$keyB64","r":"$cleanRelay","t":"$cleanToken"}"""
        } else {
            """{"v":1,"k":"$keyB64","r":"$cleanRelay"}"""
        }
        val bytes = json.toByteArray(Charsets.UTF_8)
        return try {
            SecurityCrypto.encryptPinBundle(bytes, pin, KEY_BUNDLE_PREFIX)
        } finally {
            bytes.fill(0)
        }
    }

    /**
     * Imports a local PIN-protected `SDCK1:` family key bundle (tolerates WhatsApp/Telegram line wraps,
     * spaces, bidi marks, and Arabic/Persian PIN digits via [SecurityCrypto]).
     */
    fun importFamilyKeyPinBundle(encoded: String, pin: String): DecodedFamilyKeyBundle? {
        val plain = SecurityCrypto.decryptPinBundle(
            encoded = encoded,
            pin = pin,
            v2Prefix = KEY_BUNDLE_PREFIX,
            legacyPrefix = KEY_BUNDLE_PREFIX
        ) ?: return null
        return try {
            val json = String(plain, Charsets.UTF_8)
            val obj = parseFlatJsonObject(json) ?: return null
            val ver = (obj["v"] as? FlatJsonValue.Num)?.value?.toInt() ?: return null
            if (ver != 1) return null
            val keyB64 = (obj["k"] as? FlatJsonValue.Str)?.value ?: return null
            val keyBytes = decodeKeyBase64(keyB64) ?: return null
            val relay = (obj["r"] as? FlatJsonValue.Str)?.value?.trim().orEmpty()
            val relayTok = (obj["t"] as? FlatJsonValue.Str)?.value?.trim().orEmpty()
            DecodedFamilyKeyBundle(keyBytes = keyBytes, relayUrl = relay, relayToken = relayTok)
        } catch (_: Exception) {
            null
        } finally {
            plain.fill(0)
        }
    }

    private sealed class FlatJsonValue {
        data class Str(val value: String) : FlatJsonValue()
        data class Num(val value: Long) : FlatJsonValue()
        data class Bool(val value: Boolean) : FlatJsonValue()
    }

    private fun escapeJsonString(s: String): String = buildString(s.length) {
        for (ch in s) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code >= 32) append(ch)
            }
        }
    }

    /**
     * Minimal, strict flat JSON object parser rejecting nested objects/arrays, duplicate keys,
     * trailing tokens, and malformed escapes so it runs identically on pure JVM and Android.
     */
    private fun parseFlatJsonObject(input: String): Map<String, FlatJsonValue>? {
        val s = input.trim()
        if (s.length < 2 || s.first() != '{' || s.last() != '}') return null
        var i = 1
        val n = s.length
        val out = LinkedHashMap<String, FlatJsonValue>()

        fun skipWs() {
            while (i < n && s[i].isWhitespace()) i++
        }

        fun readString(): String? {
            if (i >= n || s[i] != '"') return null
            i++
            val sb = StringBuilder()
            while (i < n) {
                val ch = s[i++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= n) return null
                        when (val esc = s[i++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 > n) return null
                                val code = s.substring(i, i + 4).toIntOrNull(16) ?: return null
                                sb.append(code.toChar())
                                i += 4
                            }
                            else -> return null
                        }
                    }
                    else -> {
                        if (ch.code < 0x20) return null
                        sb.append(ch)
                    }
                }
            }
            return null
        }

        skipWs()
        if (i < n && s[i] == '}') {
            i++
            skipWs()
            return if (i == n) out else null
        }

        while (i < n) {
            skipWs()
            val key = readString() ?: return null
            if (key in out) return null // Reject duplicate keys
            skipWs()
            if (i >= n || s[i] != ':') return null
            i++
            skipWs()
            if (i >= n) return null
            val valObj: FlatJsonValue = when (val c = s[i]) {
                '"' -> FlatJsonValue.Str(readString() ?: return null)
                '-', in '0'..'9' -> {
                    val start = i
                    if (s[i] == '-') i++
                    while (i < n && s[i] in '0'..'9') i++
                    val numStr = s.substring(start, i)
                    val parsedNum = numStr.toLongOrNull() ?: return null
                    FlatJsonValue.Num(parsedNum)
                }
                't' -> {
                    if (!s.startsWith("true", i)) return null
                    i += 4
                    FlatJsonValue.Bool(true)
                }
                'f' -> {
                    if (!s.startsWith("false", i)) return null
                    i += 5
                    FlatJsonValue.Bool(false)
                }
                else -> return null // Reject nested '{', '[', 'null', or invalid tokens
            }
            out[key] = valObj
            skipWs()
            if (i >= n) return null
            when (s[i]) {
                ',' -> i++
                '}' -> {
                    i++
                    skipWs()
                    return if (i == n) out else null
                }
                else -> return null
            }
        }
        return null
    }
}

/**
 * Thread-safe bounded anti-duplicate cache shared across FCM, Tuya Pulsar, Shadow Polling, and LAN SSE
 * so the same doorway event never double-notifies or double-rings.
 */
class FcmWakeDeduplicator(
    private val maxEntries: Int = 64,
    private val ttlMs: Long = 120_000L
) {
    private val lock = Any()
    private val seen = LinkedHashMap<String, Long>(maxEntries, 0.75f, false)

    fun checkAndRecord(eventId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val clean = eventId.trim()
        if (clean.isEmpty()) return false
        synchronized(lock) {
            pruneExpiredLocked(nowMs)
            val prev = seen[clean]
            if (prev != null && kotlin.math.abs(nowMs - prev) <= ttlMs) {
                return false
            }
            seen[clean] = nowMs
            while (seen.size > maxEntries) {
                val oldestKey = seen.entries.firstOrNull()?.key ?: break
                seen.remove(oldestKey)
            }
            return true
        }
    }

    fun clear() = synchronized(lock) { seen.clear() }

    private fun pruneExpiredLocked(nowMs: Long) {
        val it = seen.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (nowMs - e.value > ttlMs || e.value - nowMs > ttlMs) {
                it.remove()
            }
        }
    }
}

/** Process-wide deduplicator coordinating FCM + Pulsar + Cloud Poll + SSE triggers. */
object FcmWakeDedupRegistry {
    private val dedup = FcmWakeDeduplicator(maxEntries = 96, ttlMs = 120_000L)

    fun recordIfFresh(eventId: String, nowMs: Long = System.currentTimeMillis()): Boolean =
        dedup.checkAndRecord(eventId, nowMs)

    fun clearForTests() = dedup.clear()
}

/**
 * Pure Multi-Device Role Policy solving 4-phone Tuya Pulsar Failover subscription stealing
 * and concurrent camera `close_reason=100` collisions.
 */
object MultiDeviceRolePolicy {

    fun capabilitiesFor(
        role: DeviceRole,
        operationMode: String = "direct_cloud",
        fcmEnabled: Boolean = true
    ): DeviceRoleCapabilities {
        val isPcOnly = operationMode == "pc_server"
        val isHybrid = operationMode == "hybrid"
        val isDirectCloud = !isPcOnly
        return when (role) {
            DeviceRole.PRIMARY -> DeviceRoleCapabilities(
                role = DeviceRole.PRIMARY,
                allowTuyaPulsar = isDirectCloud,
                allowBackgroundHeadlessBurst = isDirectCloud,
                allowDoorbellBackgroundBurst = isDirectCloud,
                allowFallbackCloudPoll = isDirectCloud,
                allowFcmWake = fcmEnabled,
                allowLanSse = isPcOnly || isHybrid,
                fetchVisitorFromHomeServer = isPcOnly,
                allowManualLiveAndDoor = true
            )

            DeviceRole.FAMILY_MEMBER -> DeviceRoleCapabilities(
                role = DeviceRole.FAMILY_MEMBER,
                allowTuyaPulsar = false, // NEVER steal Tuya Pulsar Failover consumer from Primary/Relay!
                allowBackgroundHeadlessBurst = false, // NEVER open competing background WebRTC bursts!
                allowDoorbellBackgroundBurst = false, // Rings cleanly; live stream opens ONLY if user drags Answer!
                allowFallbackCloudPoll = isDirectCloud && !fcmEnabled,
                allowFcmWake = fcmEnabled,
                allowLanSse = isPcOnly || isHybrid,
                fetchVisitorFromHomeServer = isPcOnly,
                allowManualLiveAndDoor = true
            )

            DeviceRole.HOME_SERVER_CLIENT -> DeviceRoleCapabilities(
                role = DeviceRole.HOME_SERVER_CLIENT,
                allowTuyaPulsar = false, // Home server / rust-app owns Tuya triggers
                allowBackgroundHeadlessBurst = false, // Home server / rust-app owns camera AI
                allowDoorbellBackgroundBurst = false, // Fetches visitor snapshot locally from rust-app instead!
                allowFallbackCloudPoll = false,
                allowFcmWake = fcmEnabled,
                allowLanSse = true,
                fetchVisitorFromHomeServer = true,
                allowManualLiveAndDoor = true
            )

            DeviceRole.CAMERA_NODE -> DeviceRoleCapabilities(
                role = DeviceRole.CAMERA_NODE,
                allowTuyaPulsar = false,
                allowBackgroundHeadlessBurst = false,
                allowDoorbellBackgroundBurst = false,
                allowFallbackCloudPoll = false,
                allowFcmWake = fcmEnabled, // Receives cam_stream wake signals on demand!
                allowLanSse = false,
                fetchVisitorFromHomeServer = false,
                allowManualLiveAndDoor = false
            )
        }
    }

    fun shouldRunTuyaPulsar(
        role: DeviceRole,
        operationMode: String,
        alertsEnabled: Boolean,
        pulsarInstantEnabled: Boolean
    ): Boolean =
        alertsEnabled && pulsarInstantEnabled && capabilitiesFor(role, operationMode).allowTuyaPulsar

    fun shouldRunBackgroundHeadlessBurst(
        role: DeviceRole,
        operationMode: String
    ): Boolean =
        capabilitiesFor(role, operationMode).allowBackgroundHeadlessBurst

    fun shouldRunDoorbellBackgroundBurst(
        role: DeviceRole,
        operationMode: String
    ): Boolean =
        capabilitiesFor(role, operationMode).allowDoorbellBackgroundBurst

    fun shouldFetchDoorbellVisitorFromServer(
        role: DeviceRole,
        operationMode: String
    ): Boolean =
        capabilitiesFor(role, operationMode).fetchVisitorFromHomeServer
}
