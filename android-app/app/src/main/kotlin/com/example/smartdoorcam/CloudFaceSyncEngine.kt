package com.example.smartdoorcam

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

data class DecryptedCloudFacesResult(
    val ok: Boolean,
    val payloads: List<IncomingFacePayload> = emptyList(),
    val errorMessage: String = ""
)

/**
 * Pure-Kotlin, zero-Android-framework Zero-Knowledge Cloud Face Sync cryptographic engine (`SDCFS1:`).
 *
 * Security invariants:
 * - Two-factor local key derivation:
 *   1) `pwKey32 = PBKDF2-HMAC-SHA256(normalizedPassphrase, randomSalt16, 210_000 iterations, 256-bit)`
 *   2) `aesKey32 = HKDF-SHA256(salt = randomSalt16, ikm = pwKey32 || familyKey32, info = "SDCFS1:faces:v1:<mode>")`
 * - The local Family Sync Passphrase NEVER leaves the user's phones (never sent to Cloudflare or Firebase),
 *   so even full admin access to the Cloudflare Worker + `FCM_KV` + `FAMILY_E2EE_KEY_B64` CANNOT decrypt a single byte.
 * - Compresses JSON (embeddings + ~15–25 KB face thumbnails + deletion tombstones) via GZIP, then seals with
 *   AES-256-GCM (`128`-bit tag, random 12-byte IV, AAD bound to protocol version & key mode).
 * - Enforces bounded GZIP inflation (`<= 16 MB`) to block zip-bomb DoS payloads.
 * - Wipes all intermediate key material via `.fill(0)` in `finally`.
 */
object CloudFaceSyncEngine {
    const val WIRE_PREFIX = "SDCFS1:"
    const val KEY_MODE_PBKDF2_HKDF_FAMILY: Byte = 0x01
    const val KEY_MODE_PBKDF2_HKDF_PASS_ONLY: Byte = 0x02
    const val PBKDF2_ITERATIONS = 210_000
    const val SALT_BYTES_LEN = 16
    const val IV_BYTES_LEN = 12
    const val GCM_TAG_BITS = 128
    const val GCM_TAG_BYTES_LEN = 16
    const val MIN_PASSPHRASE_LENGTH = 6
    const val MAX_PASSPHRASE_LENGTH = 64
    const val MAX_WIRE_BYTES = 6 * 1024 * 1024
    const val MAX_DECOMPRESSED_BYTES = 16 * 1024 * 1024

    private val rng = SecureRandom()

    /** Trims and normalizes Arabic-Indic (`٠-٩`) & Persian (`۰-۹`) digits into ASCII `0-9` while preserving letters/symbols. */
    fun normalizePassphrase(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        val sb = StringBuilder(trimmed.length)
        for (ch in trimmed) {
            when (ch) {
                in '\u0660'..'\u0669' -> sb.append(('0'.code + (ch.code - '\u0660'.code)).toChar())
                in '\u06F0'..'\u06F9' -> sb.append(('0'.code + (ch.code - '\u06F0'.code)).toChar())
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun isValidPassphrase(raw: String?): Boolean {
        val norm = normalizePassphrase(raw)
        return norm.length in MIN_PASSPHRASE_LENGTH..MAX_PASSPHRASE_LENGTH
    }

    /** Short non-reversible 6-hex check fingerprint so family devices can confirm matching local passphrases safely. */
    fun passphraseCheckTag(raw: String?): String {
        val norm = normalizePassphrase(raw)
        if (norm.length < MIN_PASSPHRASE_LENGTH) return ""
        val md = MessageDigest.getInstance("SHA-256")
        md.update("SDCFS1:pass_tag:v1:".toByteArray(Charsets.UTF_8))
        md.update(norm.toByteArray(Charsets.UTF_8))
        val d = md.digest()
        return buildString(6) {
            for (i in 0 until 3) append(String.format("%02X", d[i].toInt() and 0xFF))
        }
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun deriveAes256Key(
        normalizedPassphrase: String,
        salt16: ByteArray,
        familyKey32: ByteArray?,
        keyMode: Byte
    ): ByteArray? {
        if (salt16.size != SALT_BYTES_LEN || normalizedPassphrase.length < MIN_PASSPHRASE_LENGTH) return null
        if (keyMode == KEY_MODE_PBKDF2_HKDF_FAMILY && (familyKey32 == null || familyKey32.size != FcmPrivacyEngine.KEY_BYTES_LEN)) {
            return null
        }
        val chars = normalizedPassphrase.toCharArray()
        var pwKey: ByteArray? = null
        var ikm: ByteArray? = null
        var prk: ByteArray? = null
        return try {
            val spec = PBEKeySpec(chars, salt16, PBKDF2_ITERATIONS, 256)
            pwKey = try {
                SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            } finally {
                spec.clearPassword()
            }
            ikm = if (keyMode == KEY_MODE_PBKDF2_HKDF_FAMILY && familyKey32 != null) {
                ByteArray(pwKey.size + familyKey32.size).also { buf ->
                    System.arraycopy(pwKey, 0, buf, 0, pwKey.size)
                    System.arraycopy(familyKey32, 0, buf, pwKey.size, familyKey32.size)
                }
            } else {
                pwKey.copyOf()
            }
            // RFC 5869 HKDF-Extract + single-block HKDF-Expand (32 bytes)
            prk = hmacSha256(salt16, ikm)
            val info = "SDCFS1:faces:v1:${keyMode.toInt() and 0xFF}".toByteArray(Charsets.UTF_8)
            val expandInput = ByteArray(info.size + 1)
            System.arraycopy(info, 0, expandInput, 0, info.size)
            expandInput[info.size] = 0x01
            hmacSha256(prk, expandInput)
        } catch (_: Exception) {
            null
        } finally {
            chars.fill('\u0000')
            pwKey?.fill(0)
            ikm?.fill(0)
            prk?.fill(0)
        }
    }

    private fun gzipCompress(plain: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream(plain.size / 2 + 64)
        GZIPOutputStream(baos).use { it.write(plain) }
        return baos.toByteArray()
    }

    private fun gzipDecompressBounded(compressed: ByteArray): ByteArray? {
        return try {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            GZIPInputStream(ByteArrayInputStream(compressed)).use { gis ->
                while (true) {
                    val n = gis.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_DECOMPRESSED_BYTES) return null
                    out.write(buf, 0, n)
                }
            }
            out.toByteArray()
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Encrypts local face records (embeddings + compressed ~15–25 KB thumbnails + deletion tombstones)
     * into an opaque `SDCFS1:` Zero-Knowledge ciphertext envelope.
     */
    fun encryptFacesVaultPure(
        records: List<LocalFaceRecord>,
        passphrase: String,
        familyKey32: ByteArray? = null,
        imageB64Provider: (LocalFaceRecord) -> String? = { null }
    ): Pair<Boolean, String> {
        val normPass = normalizePassphrase(passphrase)
        if (normPass.length < MIN_PASSPHRASE_LENGTH || normPass.length > MAX_PASSPHRASE_LENGTH) {
            return false to "أدخل رمز مزامنة عائلي من $MIN_PASSPHRASE_LENGTH خانات على الأقل"
        }
        val activeOrTombstone = records.filter { it.deleted || it.name.isNotBlank() }
        if (activeOrTombstone.isEmpty()) {
            return false to "لا توجد وجوه مسجلة لرفعها بعد"
        }

        val keyMode = if (familyKey32 != null && familyKey32.size == FcmPrivacyEngine.KEY_BYTES_LEN) {
            KEY_MODE_PBKDF2_HKDF_FAMILY
        } else {
            KEY_MODE_PBKDF2_HKDF_PASS_ONLY
        }
        val salt = ByteArray(SALT_BYTES_LEN).also { rng.nextBytes(it) }
        val iv = ByteArray(IV_BYTES_LEN).also { rng.nextBytes(it) }
        val aesKey = deriveAes256Key(normPass, salt, familyKey32, keyMode)
            ?: return false to "تعذر اشتقاق مفتاح التشفير المحلي"

        return try {
            val jsonBytes = FaceTransferEngine.encodeBundleJson(
                records = activeOrTombstone,
                imageB64Provider = imageB64Provider,
                includeTombstones = true
            ).toByteArray(Charsets.UTF_8)
            val compressed = gzipCompress(jsonBytes)
            val aad = "SDCFS1:cloud_faces:v1:${keyMode.toInt() and 0xFF}".toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(aad)
            val ctAndTag = cipher.doFinal(compressed)

            val packed = ByteArray(1 + SALT_BYTES_LEN + IV_BYTES_LEN + ctAndTag.size)
            packed[0] = keyMode
            System.arraycopy(salt, 0, packed, 1, SALT_BYTES_LEN)
            System.arraycopy(iv, 0, packed, 1 + SALT_BYTES_LEN, IV_BYTES_LEN)
            System.arraycopy(ctAndTag, 0, packed, 1 + SALT_BYTES_LEN + IV_BYTES_LEN, ctAndTag.size)

            val wire = WIRE_PREFIX + Base64.getEncoder().encodeToString(packed)
            if (wire.toByteArray(Charsets.UTF_8).size > MAX_WIRE_BYTES) {
                false to "حجم حزمة الوجوه يتجاوز الحد السحابي المسموح (6 MB)"
            } else {
                true to wire
            }
        } catch (_: Exception) {
            false to "تعذر تشفير حزمة الوجوه للمزامنة السحابية"
        } finally {
            aesKey.fill(0)
        }
    }

    /**
     * Decrypts an opaque `SDCFS1:` cloud face vault using the local Family Sync Passphrase (+ Keystore Family Key)
     * and returns all active faces + deletion tombstones for clean multi-angle merging.
     */
    fun decryptFacesVaultPure(
        wireSdcfs: String?,
        passphrase: String?,
        familyKey32: ByteArray? = null
    ): DecryptedCloudFacesResult {
        val trimmed = wireSdcfs?.trim().orEmpty()
        if (!trimmed.startsWith(WIRE_PREFIX) || trimmed.length > MAX_WIRE_BYTES) {
            return DecryptedCloudFacesResult(false, errorMessage = "صيغة حزمة الوجوه السحابية غير صالحة")
        }
        val normPass = normalizePassphrase(passphrase)
        if (normPass.length < MIN_PASSPHRASE_LENGTH) {
            return DecryptedCloudFacesResult(false, errorMessage = "أدخل رمز المزامنة العائلية أولاً")
        }
        val b64 = trimmed.substring(WIRE_PREFIX.length)
        val raw = try {
            Base64.getDecoder().decode(b64)
        } catch (_: Exception) {
            return DecryptedCloudFacesResult(false, errorMessage = "تعذر قراءة بيانات الحزمة السحابية")
        }
        val minLen = 1 + SALT_BYTES_LEN + IV_BYTES_LEN + GCM_TAG_BYTES_LEN + 2
        if (raw.size < minLen) {
            return DecryptedCloudFacesResult(false, errorMessage = "حزمة الوجوه السحابية غير مكتملة")
        }

        val keyMode = raw[0]
        if (keyMode != KEY_MODE_PBKDF2_HKDF_FAMILY && keyMode != KEY_MODE_PBKDF2_HKDF_PASS_ONLY) {
            return DecryptedCloudFacesResult(false, errorMessage = "إصدار تشفير الحزمة السحابية غير مدعوم")
        }
        if (keyMode == KEY_MODE_PBKDF2_HKDF_FAMILY && (familyKey32 == null || familyKey32.size != FcmPrivacyEngine.KEY_BYTES_LEN)) {
            return DecryptedCloudFacesResult(false, errorMessage = "استورد المفتاح العائلي من إعدادات الاتصال أولاً")
        }

        val salt = raw.copyOfRange(1, 1 + SALT_BYTES_LEN)
        val iv = raw.copyOfRange(1 + SALT_BYTES_LEN, 1 + SALT_BYTES_LEN + IV_BYTES_LEN)
        val ctAndTag = raw.copyOfRange(1 + SALT_BYTES_LEN + IV_BYTES_LEN, raw.size)
        val aesKey = deriveAes256Key(normPass, salt, familyKey32, keyMode)
            ?: return DecryptedCloudFacesResult(false, errorMessage = "تعذر اشتقاق مفتاح فك التشفير المحلي")

        return try {
            val aad = "SDCFS1:cloud_faces:v1:${keyMode.toInt() and 0xFF}".toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(aad)
            val compressed = cipher.doFinal(ctAndTag)
            val plain = gzipDecompressBounded(compressed)
                ?: return DecryptedCloudFacesResult(false, errorMessage = "تعذر فك ضغط بيانات الوجوه")
            val jsonText = String(plain, Charsets.UTF_8)
            val payloads = FaceTransferEngine.decodeBundleJson(jsonText)
                ?: return DecryptedCloudFacesResult(false, errorMessage = "تنسيق بيانات الوجوه داخل النسخة السحابية غير صالح")
            DecryptedCloudFacesResult(true, payloads = payloads)
        } catch (_: Exception) {
            DecryptedCloudFacesResult(false, errorMessage = "رمز المزامنة العائلية غير مطابق أو المفتاح العائلي مختلف")
        } finally {
            aesKey.fill(0)
        }
    }
}
