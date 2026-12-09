package com.example.smartdoorcam

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.URI
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure JVM + Android (API 26+) cryptographic primitives:
 * - OWASP 2025 PBKDF2-HMAC-SHA256 (600,000 iterations) + AES-256-GCM for PIN transfer bundles
 *   (with backward-compatible legacy 65,536-iteration decode for SDC1:/SDCF1:).
 * - Hardware-accelerated AES-256-GCM envelope encryption (`SDCE1` magic) for local biometric/media files at rest.
 * - Authenticated AES-256-GCM + timestamp AAD anti-replay encryption for LAN Face Sync payloads.
 * - Constant-time byte/string comparison and strict HTTPS / private-LAN URL enforcement.
 */
object SecurityCrypto {
    const val PBKDF2_ITERATIONS_V2 = 600_000
    const val PBKDF2_ITERATIONS_LEGACY = 65_536
    const val MIN_PIN_LENGTH = 6
    const val LAN_SYNC_MAX_SKEW_MS = 300_000L // 5 minutes anti-replay window

    private val MAGIC_SDCE1 = byteArrayOf('S'.code.toByte(), 'D'.code.toByte(), 'C'.code.toByte(), 'E'.code.toByte(), '1'.code.toByte())
    private val MAGIC_SDCV1 = byteArrayOf('S'.code.toByte(), 'D'.code.toByte(), 'C'.code.toByte(), 'V'.code.toByte(), '1'.code.toByte())
    const val SDCV1_HEADER_SIZE = 32
    const val SDCV1_CHUNK_SIZE = 65536
    const val SDCV1_TAG_SIZE = 16
    private val rng = SecureRandom()

    fun randomBytes(size: Int): ByteArray = ByteArray(size).also { rng.nextBytes(it) }

    fun constantTimeEquals(a: String, b: String): Boolean {
        val ba = a.toByteArray(Charsets.UTF_8)
        val bb = b.toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(ba, bb)
    }

    /**
     * Normalizes user-entered PIN strings by trimming whitespace and converting Arabic-Indic
     * (`٠-٩`) and Extended Arabic-Indic (`۰-۹`) digits to ASCII `0-9` so cross-keyboard PINs always match.
     */
    fun normalizePinDigits(pin: String): String {
        val trimmed = pin.trim()
        val sb = StringBuilder(trimmed.length)
        for (ch in trimmed) {
            when (ch) {
                in '\u0660'..'\u0669' -> sb.append(('0'.code + (ch.code - 0x0660)).toChar())
                in '\u06F0'..'\u06F9' -> sb.append(('0'.code + (ch.code - 0x06F0)).toChar())
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    /** GZIP-compresses payload bytes (shrinks multi-angle face bundles by 70-90%). */
    fun gzipBytes(data: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream(data.size / 2 + 64)
        GZIPOutputStream(baos).use { it.write(data) }
        return baos.toByteArray()
    }

    /** Safely decompresses GZIP bytes with zip-bomb cap (`maxBytes`, default 25 MB). */
    fun gunzipBytes(data: ByteArray, maxBytes: Int = 25 * 1024 * 1024): ByteArray? {
        return try {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            GZIPInputStream(ByteArrayInputStream(data)).use { gis ->
                var total = 0
                while (true) {
                    val n = gis.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > maxBytes) return null
                    out.write(buf, 0, n)
                }
            }
            out.toByteArray()
        } catch (_: Exception) {
            null
        }
    }

    fun isGzipBytes(data: ByteArray): Boolean =
        data.size >= 2 && data[0] == 0x1F.toByte() && data[1] == 0x8B.toByte()

    /**
     * Extracts and cleans a prefixed Base64 bundle token even when pasted with WhatsApp/Telegram line wraps,
     * spaces, Arabic surrounding text, invisible RTL/LTR bidi marks, or URL-safe Base64 variants.
     */
    fun sanitizeBundleToken(encoded: String, prefixes: List<String>): Pair<String, String>? {
        if (encoded.isBlank() || prefixes.isEmpty()) return null
        // Strip invisible bidi/format characters first while preserving text order
        val cleaned = buildString(encoded.length) {
            for (ch in encoded) {
                val t = Character.getType(ch)
                if (t == Character.FORMAT.toInt() || t == Character.CONTROL.toInt()) continue
                if (ch.isWhitespace()) continue
                append(ch)
            }
        }
        if (cleaned.isEmpty()) return null

        var matchedPrefix: String? = null
        var matchedIndex = -1
        for (pfx in prefixes) {
            val idx = cleaned.indexOf(pfx)
            if (idx >= 0 && (matchedIndex < 0 || idx < matchedIndex)) {
                matchedIndex = idx
                matchedPrefix = pfx
            }
        }
        val prefix = matchedPrefix ?: return null
        val start = matchedIndex + prefix.length
        if (start >= cleaned.length) return null

        val b64 = StringBuilder(cleaned.length - start)
        for (i in start until cleaned.length) {
            val ch = cleaned[i]
            when {
                ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '+' || ch == '/' || ch == '=' -> b64.append(ch)
                ch == '-' -> b64.append('+')
                ch == '_' -> b64.append('/')
                else -> break // Stop cleanly if trailing human text was pasted after the bundle
            }
        }
        if (b64.length < 16) return null
        while (b64.length % 4 != 0) b64.append('=')
        return prefix to b64.toString()
    }

    /** Derives a 256-bit AES key from a user PIN via PBKDF2-HMAC-SHA256. */
    fun derivePinKey(pin: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val chars = pin.toCharArray()
        return try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            val spec = PBEKeySpec(chars, salt, iterations, 256)
            val encoded = factory.generateSecret(spec).encoded
            spec.clearPassword()
            SecretKeySpec(encoded, "AES")
        } finally {
            chars.fill('\u0000')
        }
    }

    /** Encrypts UTF-8 payload with PBKDF2 (600,000 iterations) + AES-256-GCM. Returns "<v2Prefix><base64>". */
    fun encryptPinBundle(plainBytes: ByteArray, pin: String, v2Prefix: String): String {
        val normPin = normalizePinDigits(pin)
        require(normPin.length >= MIN_PIN_LENGTH) { "PIN must be at least $MIN_PIN_LENGTH characters" }
        val salt = randomBytes(16)
        val iv = randomBytes(12)
        val key = derivePinKey(normPin, salt, PBKDF2_ITERATIONS_V2)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        cipher.updateAAD(v2Prefix.toByteArray(Charsets.UTF_8))
        val ct = cipher.doFinal(plainBytes)
        val out = ByteArray(salt.size + iv.size + ct.size)
        System.arraycopy(salt, 0, out, 0, salt.size)
        System.arraycopy(iv, 0, out, salt.size, iv.size)
        System.arraycopy(ct, 0, out, salt.size + iv.size, ct.size)
        return v2Prefix + Base64.getEncoder().encodeToString(out)
    }

    /**
     * GZIP-compresses then encrypts payload with PBKDF2 (600,000 iterations) + AES-256-GCM.
     * Used for compact multi-angle Face Transfer bundles (`SDCF3:`).
     */
    fun encryptPinBundleCompressed(plainBytes: ByteArray, pin: String, v3Prefix: String): String {
        val compressed = gzipBytes(plainBytes)
        return encryptPinBundle(compressed, pin, v3Prefix)
    }

    /**
     * Decrypts a PIN bundle supporting V3 compressed (`v3CompressedPrefix`), V2 (600k + AAD),
     * and legacy V1 (65,536 iterations). Tolerates whitespace/line-wraps/bidi marks and Arabic digits.
     */
    fun decryptPinBundle(
        encoded: String,
        pin: String,
        v2Prefix: String,
        legacyPrefix: String,
        v3CompressedPrefix: String? = null
    ): ByteArray? {
        return try {
            val validPrefixes = buildList {
                if (!v3CompressedPrefix.isNullOrEmpty()) add(v3CompressedPrefix)
                add(v2Prefix)
                add(legacyPrefix)
            }
            val (prefix, b64) = sanitizeBundleToken(encoded, validPrefixes) ?: return null
            val (iterations, aad, expectGzip) = when (prefix) {
                v3CompressedPrefix -> Triple(PBKDF2_ITERATIONS_V2, prefix.toByteArray(Charsets.UTF_8), true)
                v2Prefix -> Triple(PBKDF2_ITERATIONS_V2, prefix.toByteArray(Charsets.UTF_8), false)
                legacyPrefix -> Triple(PBKDF2_ITERATIONS_LEGACY, null, false)
                else -> return null
            }
            val raw = Base64.getDecoder().decode(b64)
            if (raw.size < 44) return null
            val salt = raw.copyOfRange(0, 16)
            val iv = raw.copyOfRange(16, 28)
            val ct = raw.copyOfRange(28, raw.size)

            val candidatePins = buildList {
                val norm = normalizePinDigits(pin)
                if (norm.isNotEmpty()) add(norm)
                val trimmed = pin.trim()
                if (trimmed.isNotEmpty() && trimmed != norm) add(trimmed)
            }
            if (candidatePins.isEmpty()) return null

            var decrypted: ByteArray? = null
            for (candPin in candidatePins) {
                decrypted = try {
                    val key = derivePinKey(candPin, salt, iterations)
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                    if (aad != null) cipher.updateAAD(aad)
                    cipher.doFinal(ct)
                } catch (_: Exception) {
                    null
                }
                if (decrypted != null) break
            }
            val plain = decrypted ?: return null
            if (expectGzip || isGzipBytes(plain)) {
                gunzipBytes(plain)
            } else {
                plain
            }
        } catch (_: Exception) {
            null
        }
    }

    fun isEncryptedEnvelope(data: ByteArray): Boolean {
        if (data.size < MAGIC_SDCE1.size + 12 + 16) return false
        for (i in MAGIC_SDCE1.indices) {
            if (data[i] != MAGIC_SDCE1[i]) return false
        }
        return true
    }

    /** Fast hardware-accelerated AES-256-GCM envelope encryption for local files (`SDCE1` + 12B IV + CT + 16B Tag). */
    fun encryptEnvelopeBytes(dek: SecretKeySpec, plaintext: ByteArray): ByteArray {
        val iv = randomBytes(12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, dek, GCMParameterSpec(128, iv))
        cipher.updateAAD(MAGIC_SDCE1)
        val ct = cipher.doFinal(plaintext)
        val out = ByteArray(MAGIC_SDCE1.size + iv.size + ct.size)
        System.arraycopy(MAGIC_SDCE1, 0, out, 0, MAGIC_SDCE1.size)
        System.arraycopy(iv, 0, out, MAGIC_SDCE1.size, iv.size)
        System.arraycopy(ct, 0, out, MAGIC_SDCE1.size + iv.size, ct.size)
        return out
    }

    /**
     * Decrypts an `SDCE1` envelope. Returns null if the data starts with `SDCE1` but fails authentication!
     * For legacy pre-encryption plaintext files that do NOT have the `SDCE1` header, returns the original bytes.
     */
    fun decryptEnvelopeBytes(dek: SecretKeySpec, raw: ByteArray): ByteArray? {
        if (!isEncryptedEnvelope(raw)) return raw
        return try {
            val ivStart = MAGIC_SDCE1.size
            val ctStart = ivStart + 12
            val iv = raw.copyOfRange(ivStart, ctStart)
            val ct = raw.copyOfRange(ctStart, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, dek, GCMParameterSpec(128, iv))
            cipher.updateAAD(MAGIC_SDCE1)
            cipher.doFinal(ct)
        } catch (_: Exception) {
            null
        }
    }

    // ==================== SEEKABLE CHUNKED AES-256-GCM VIDEO ENCRYPTION (`SDCV1`) ====================
    // Header (32B): "SDCV1"(5) | chunkSize(4B BE) | plainSize(8B BE) | noncePrefix(12B) | reserved(3B)
    // Each chunk k: AES-256-GCM(chunk_k, iv = noncePrefix XOR k, aad = "SDCV1:" || k || plainSize) + 16B tag
    // Enables O(1) HTTP 206 Range seek & Android MediaDataSource seeking with constant ~130 KB RAM!

    data class SeekableVideoHeader(
        val chunkSize: Int,
        val plainSize: Long,
        val noncePrefix: ByteArray
    )

    private fun deriveChunkIv(noncePrefix: ByteArray, chunkIndex: Long): ByteArray {
        val iv = noncePrefix.copyOf()
        for (i in 0 until 8) {
            val shift = (7 - i) * 8
            iv[4 + i] = (iv[4 + i].toInt() xor ((chunkIndex ushr shift).toInt() and 0xFF)).toByte()
        }
        return iv
    }

    private fun buildChunkAad(chunkIndex: Long, plainSize: Long): ByteArray {
        val buf = ByteBuffer.allocate(22)
        buf.put(MAGIC_SDCV1)
        buf.put(':'.code.toByte())
        buf.putLong(chunkIndex)
        buf.putLong(plainSize)
        return buf.array()
    }

    fun readSeekableVideoHeader(file: File): SeekableVideoHeader? {
        if (!file.exists() || !file.isFile || file.length() < SDCV1_HEADER_SIZE) return null
        return runCatching {
            RandomAccessFile(file, "r").use { raf -> readSeekableVideoHeader(raf) }
        }.getOrNull()
    }

    fun readSeekableVideoHeader(raf: RandomAccessFile): SeekableVideoHeader? {
        if (raf.length() < SDCV1_HEADER_SIZE) return null
        val hdr = ByteArray(SDCV1_HEADER_SIZE)
        raf.seek(0L)
        raf.readFully(hdr)
        for (i in MAGIC_SDCV1.indices) {
            if (hdr[i] != MAGIC_SDCV1[i]) return null
        }
        val bb = ByteBuffer.wrap(hdr, 5, 12)
        val chunkSize = bb.int
        val plainSize = bb.long
        if (chunkSize < 4096 || chunkSize > 1024 * 1024 || plainSize < 0L) return null
        val noncePrefix = hdr.copyOfRange(17, 29)
        return SeekableVideoHeader(chunkSize, plainSize, noncePrefix)
    }

    fun isSeekableEncryptedVideo(file: File): Boolean = readSeekableVideoHeader(file) != null

    fun readSeekableVideoPlainLength(file: File): Long {
        val hdr = readSeekableVideoHeader(file)
        return hdr?.plainSize ?: file.length()
    }

    /** Encrypts a plaintext MP4/WebM file into seekable `SDCV1` format using O(1) ~130 KB RAM. */
    fun encryptSeekableVideoFile(
        dek: SecretKeySpec,
        srcPlain: File,
        dstEnc: File,
        chunkSize: Int = SDCV1_CHUNK_SIZE
    ): Long {
        val plainSize = srcPlain.length()
        val noncePrefix = randomBytes(12)
        val hdr = ByteBuffer.allocate(SDCV1_HEADER_SIZE).apply {
            put(MAGIC_SDCV1)
            putInt(chunkSize)
            putLong(plainSize)
            put(noncePrefix)
            put(byteArrayOf(0, 0, 0))
        }.array()

        FileInputStream(srcPlain).use { inp ->
            FileOutputStream(dstEnc).use { out ->
                out.write(hdr)
                val inBuf = ByteArray(chunkSize)
                var chunkIdx = 0L
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                while (true) {
                    var filled = 0
                    while (filled < chunkSize) {
                        val n = inp.read(inBuf, filled, chunkSize - filled)
                        if (n <= 0) break
                        filled += n
                    }
                    if (filled <= 0) break
                    val iv = deriveChunkIv(noncePrefix, chunkIdx)
                    cipher.init(Cipher.ENCRYPT_MODE, dek, GCMParameterSpec(128, iv))
                    cipher.updateAAD(buildChunkAad(chunkIdx, plainSize))
                    val ct = cipher.doFinal(inBuf, 0, filled)
                    out.write(ct)
                    chunkIdx++
                }
                out.flush()
            }
        }
        return plainSize
    }

    internal fun decryptSeekableVideoChunk(
        dek: SecretKeySpec,
        hdr: SeekableVideoHeader,
        raf: RandomAccessFile,
        chunkIdx: Long,
        cipher: Cipher = Cipher.getInstance("AES/GCM/NoPadding"),
        encScratch: ByteArray? = null
    ): ByteArray {
        val plainOffset = chunkIdx * hdr.chunkSize.toLong()
        val expectedPlainLen = minOf(hdr.chunkSize.toLong(), hdr.plainSize - plainOffset).toInt()
        val encLen = expectedPlainLen + SDCV1_TAG_SIZE
        val diskOffset = SDCV1_HEADER_SIZE.toLong() + chunkIdx * (hdr.chunkSize.toLong() + SDCV1_TAG_SIZE.toLong())
        val encBuf = if (encScratch != null && encScratch.size >= encLen) encScratch else ByteArray(encLen)
        raf.seek(diskOffset)
        raf.readFully(encBuf, 0, encLen)
        val iv = deriveChunkIv(hdr.noncePrefix, chunkIdx)
        cipher.init(Cipher.DECRYPT_MODE, dek, GCMParameterSpec(128, iv))
        cipher.updateAAD(buildChunkAad(chunkIdx, hdr.plainSize))
        return cipher.doFinal(encBuf, 0, encLen)
    }

    /** O(1) random-access decrypted read used by Android `MediaDataSource` for in-memory thumbnail extraction. */
    fun readSeekableVideoAt(
        dek: SecretKeySpec,
        hdr: SeekableVideoHeader,
        raf: RandomAccessFile,
        position: Long,
        dst: ByteArray,
        dstOffset: Int,
        size: Int
    ): Int {
        if (position < 0L || position >= hdr.plainSize || size <= 0) return -1
        val toCopyTotal = minOf(size.toLong(), hdr.plainSize - position).toInt()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        var copied = 0
        var curPos = position
        while (copied < toCopyTotal) {
            val chunkIdx = curPos / hdr.chunkSize.toLong()
            val inChunkOff = (curPos % hdr.chunkSize.toLong()).toInt()
            val plainChunk = decryptSeekableVideoChunk(dek, hdr, raf, chunkIdx, cipher)
            val avail = plainChunk.size - inChunkOff
            val step = minOf(avail, toCopyTotal - copied)
            System.arraycopy(plainChunk, inChunkOff, dst, dstOffset + copied, step)
            copied += step
            curPos += step.toLong()
        }
        return copied
    }

    /** O(1) RAM streaming range decryptor for HTTP 206 Partial Content / 200 OK video playback. */
    fun streamDecryptSeekableVideoRange(
        dek: SecretKeySpec,
        file: File,
        start: Long,
        endInclusive: Long,
        out: OutputStream
    ) {
        RandomAccessFile(file, "r").use { raf ->
            val hdr = readSeekableVideoHeader(raf) ?: throw IllegalStateException("Invalid SDCV1 header")
            if (hdr.plainSize == 0L || start > endInclusive || start >= hdr.plainSize) return
            val clampedEnd = minOf(endInclusive, hdr.plainSize - 1L)
            val firstChunk = start / hdr.chunkSize.toLong()
            val lastChunk = clampedEnd / hdr.chunkSize.toLong()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            for (chunkIdx in firstChunk..lastChunk) {
                val plainChunk = decryptSeekableVideoChunk(dek, hdr, raf, chunkIdx, cipher)
                val chunkStartPos = chunkIdx * hdr.chunkSize.toLong()
                val sliceStart = if (chunkIdx == firstChunk) (start - chunkStartPos).toInt() else 0
                val sliceEndExcl = if (chunkIdx == lastChunk) (clampedEnd - chunkStartPos + 1L).toInt() else plainChunk.size
                val len = (sliceEndExcl - sliceStart).coerceAtLeast(0)
                if (len > 0) {
                    out.write(plainChunk, sliceStart, len)
                }
            }
            out.flush()
        }
    }

    fun decryptSeekableVideoToStream(dek: SecretKeySpec, file: File, out: OutputStream) {
        val hdr = readSeekableVideoHeader(file) ?: throw IllegalStateException("Invalid SDCV1 header")
        if (hdr.plainSize > 0L) {
            streamDecryptSeekableVideoRange(dek, file, 0L, hdr.plainSize - 1L, out)
        }
    }

    // ==================== ENCRYPTED LAN FACE-SYNC PROTOCOL (AES-256-GCM + ANTI-REPLAY) ====================

    private fun deriveLanSyncKey(apiToken: String): SecretKeySpec {
        val md = MessageDigest.getInstance("SHA-256")
        md.update("SmartDoorCam-LAN-FaceSync-v1:".toByteArray(Charsets.UTF_8))
        md.update(apiToken.trim().toByteArray(Charsets.UTF_8))
        return SecretKeySpec(md.digest(), "AES")
    }

    data class LanEncryptedEnvelope(
        val ts: Long,
        val ivB64: String,
        val ctB64: String
    )

    fun encryptLanSyncPayload(
        apiToken: String,
        plainUtf8: ByteArray,
        nowMs: Long = System.currentTimeMillis()
    ): LanEncryptedEnvelope {
        require(apiToken.isNotBlank()) { "API token required for encrypted LAN sync" }
        val key = deriveLanSyncKey(apiToken)
        val iv = randomBytes(12)
        val aad = "sdc-faces-sync-v1:$nowMs".toByteArray(Charsets.UTF_8)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        val ct = cipher.doFinal(plainUtf8)
        return LanEncryptedEnvelope(
            ts = nowMs,
            ivB64 = Base64.getEncoder().encodeToString(iv),
            ctB64 = Base64.getEncoder().encodeToString(ct)
        )
    }

    fun decryptLanSyncPayload(
        apiToken: String,
        ts: Long,
        ivB64: String,
        ctB64: String,
        nowMs: Long = System.currentTimeMillis()
    ): ByteArray? {
        if (apiToken.isBlank()) return null
        if (kotlin.math.abs(nowMs - ts) > LAN_SYNC_MAX_SKEW_MS) return null
        return try {
            val iv = Base64.getDecoder().decode(ivB64)
            val ct = Base64.getDecoder().decode(ctB64)
            if (iv.size != 12 || ct.size < 16) return null
            val key = deriveLanSyncKey(apiToken)
            val aad = "sdc-faces-sync-v1:$ts".toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.updateAAD(aad)
            cipher.doFinal(ct)
        } catch (_: Exception) {
            null
        }
    }

    /** Returns true ONLY for loopback (`127.0.0.1`/`localhost`) or RFC-1918 private LAN IPs (`10/8`, `172.16/12`, `192.168/16`). */
    fun isLoopbackOrPrivateLanHost(host: String): Boolean {
        val h = host.trim().lowercase()
        if (h.isEmpty()) return false
        if (h == "localhost" || h == "127.0.0.1" || h == "::1") return true
        val parts = h.split('.')
        if (parts.size == 4) {
            val a = parts[0].toIntOrNull() ?: return false
            val b = parts[1].toIntOrNull() ?: return false
            val c = parts[2].toIntOrNull() ?: return false
            val d = parts[3].toIntOrNull() ?: return false
            if (a !in 0..255 || b !in 0..255 || c !in 0..255 || d !in 0..255) return false
            return a == 127 || a == 10 || (a == 192 && b == 168) || (a == 172 && b in 16..31)
        }
        return runCatching {
            val addr = InetAddress.getByName(h)
            addr.isLoopbackAddress || addr.isSiteLocalAddress
        }.getOrDefault(false)
    }

    /** Rejects plaintext `http://` to any public internet host (only HTTPS allowed over internet). */
    fun isAllowedServerUrl(rawUrl: String): Boolean {
        return try {
            val uri = URI(rawUrl.trim())
            val scheme = uri.scheme?.lowercase() ?: return false
            val host = uri.host ?: return false
            when (scheme) {
                "https" -> host.isNotBlank()
                "http" -> isLoopbackOrPrivateLanHost(host)
                else -> false
            }
        } catch (_: Exception) {
            false
        }
    }
}
