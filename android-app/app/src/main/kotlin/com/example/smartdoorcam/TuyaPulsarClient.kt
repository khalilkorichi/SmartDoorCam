package com.example.smartdoorcam

import android.util.Log
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.thread

enum class PulsarConnectionState {
    DISABLED,
    OFFLINE,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    SERVICE_UNAVAILABLE
}

@Immutable
data class PulsarConnectionStatus(
    val state: PulsarConnectionState = PulsarConnectionState.DISABLED,
    val endpointHost: String = "mqe.tuyaeu.com",
    val connectedSinceMs: Long = 0L,
    val lastEventAtMs: Long = 0L,
    val lastMessageAr: String = "الاستقبال الفوري متوقف حالياً",
    val reconnectAttempt: Int = 0
)

data class DecodedPulsarMessage(
    val messageId: String,
    val event: ParsedPulsarEvent?
)

data class WsFrame(
    val fin: Boolean,
    val opcode: Int,
    val payload: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WsFrame) return false
        return fin == other.fin && opcode == other.opcode && payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = fin.hashCode()
        result = 31 * result + opcode
        result = 31 * result + payload.contentHashCode()
        return result
    }
}

/**
 * Pure-Kotlin, zero-Android-dependency Tuya Message Service (Pulsar WebSocket v2) protocol helpers
 * and strict RFC 6455 WebSocket frame codec. 100% JVM-testable over local loopback sockets.
 */
object TuyaPulsarProtocol {
    const val PULSAR_PORT = 8285
    const val DEFAULT_ENV = "event"
    const val HEARTBEAT_INTERVAL_MS = 30_000L
    const val READ_TIMEOUT_MS = 35_000
    const val CONNECT_TIMEOUT_MS = 12_000
    const val DEAD_LINK_TIMEOUT_MS = 75_000L
    const val MAX_WS_MESSAGE_BYTES = 512 * 1024
    const val MAX_CLIENT_PAYLOAD_BYTES = 64 * 1024

    private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    private val ACCESS_ID_RE = Regex("^[A-Za-z0-9_-]{6,128}$")
    private val ENV_RE = Regex("^[A-Za-z0-9_-]{1,32}$")
    private val rng = SecureRandom()

    val ALLOWED_PULSAR_HOSTS: Set<String> = setOf(
        "mqe.tuyaeu.com",
        "mqe.tuyaus.com",
        "mqe.tuyacn.com",
        "mqe.tuyain.com"
    )

    /**
     * Automatically derives the official Tuya Pulsar WebSocket broker host from the user's
     * configured Tuya OpenAPI endpoint (EU / US / CN / IN), defaulting safely to EU.
     */
    fun derivePulsarHost(openapiEndpoint: String?): String {
        val raw = openapiEndpoint?.trim().orEmpty()
        val host = try {
            val normalized = if (raw.contains("://")) raw else "https://$raw"
            URI(normalized).host?.lowercase(Locale.ROOT).orEmpty()
        } catch (_: Exception) {
            raw.lowercase(Locale.ROOT)
        }
        return when {
            host == "tuyacn.com" || host.endsWith(".tuyacn.com") -> "mqe.tuyacn.com"
            host == "tuyaus.com" || host.endsWith(".tuyaus.com") -> "mqe.tuyaus.com"
            host == "tuyain.com" || host.endsWith(".tuyain.com") -> "mqe.tuyain.com"
            host == "tuyaeu.com" || host.endsWith(".tuyaeu.com") -> "mqe.tuyaeu.com"
            else -> "mqe.tuyaeu.com"
        }
    }

    /**
     * Builds the strictly validated Tuya Pulsar WebSocket v2 consumer path, rejecting any characters
     * capable of path or HTTP header injection.
     */
    fun buildConsumerPath(accessId: String, env: String = DEFAULT_ENV): String? {
        val cleanId = accessId.trim()
        val cleanEnv = env.trim().ifEmpty { DEFAULT_ENV }
        if (!ACCESS_ID_RE.matches(cleanId) || !ENV_RE.matches(cleanEnv)) return null
        return "/ws/v2/consumer/persistent/$cleanId/out/$cleanEnv/$cleanId-sub?subscriptionType=Failover&ackTimeoutMillis=30000"
    }

    fun buildWssUrl(openapiEndpoint: String?, accessId: String, env: String = DEFAULT_ENV): String? {
        val host = derivePulsarHost(openapiEndpoint)
        if (host !in ALLOWED_PULSAR_HOSTS) return null
        val path = buildConsumerPath(accessId, env) ?: return null
        return "wss://$host:$PULSAR_PORT$path"
    }

    /**
     * Official Tuya Message Service Pulsar authentication password:
     * `md5(accessId + md5(accessSecret).lowercase()).lowercase().substring(8, 24)`
     */
    fun computeAuthPassword(accessId: String, accessSecret: String): String? {
        val id = accessId.trim()
        val secret = accessSecret.trim()
        if (id.isEmpty() || secret.isEmpty()) return null
        val secretMd5 = md5LowerHex(secret)
        val combined = md5LowerHex(id + secretMd5)
        return combined.substring(8, 24)
    }

    fun computeWebSocketAcceptKey(secWebSocketKey: String): String {
        val digest = MessageDigest.getInstance("SHA-1")
            .digest((secWebSocketKey.trim() + WS_GUID).toByteArray(Charsets.ISO_8859_1))
        return Base64.getEncoder().encodeToString(digest)
    }

    fun generateWebSocketKey(): String {
        val bytes = ByteArray(16)
        rng.nextBytes(bytes)
        return Base64.getEncoder().encodeToString(bytes)
    }

    fun buildAckPayload(messageId: String): String {
        val escaped = StringBuilder(messageId.length + 8)
        for (ch in messageId) {
            when (ch) {
                '\\' -> escaped.append("\\\\")
                '"' -> escaped.append("\\\"")
                '\n' -> escaped.append("\\n")
                '\r' -> escaped.append("\\r")
                '\t' -> escaped.append("\\t")
                else -> if (ch.code >= 0x20) escaped.append(ch)
            }
        }
        return "{\"messageId\":\"$escaped\"}"
    }

    /**
     * Decrypts a Tuya Message Service `data` payload using the middle 16 characters of `accessSecret`
     * (`accessSecret.substring(8, 24)`). Supports BOTH modern `aes_gcm` (12-byte IV prefix + 128-bit tag)
     * and legacy `aes_ecb` (`AES/ECB/PKCS5Padding`), with safe auto-detection when `encryptType` is omitted.
     */
    fun decryptBusinessData(
        encryptedBase64: String,
        accessSecret: String,
        encryptType: String? = null
    ): String? {
        val cleanSecret = accessSecret.trim()
        if (cleanSecret.length < 24 || encryptedBase64.isBlank()) return null
        val keyBytes = cleanSecret.substring(8, 24).toByteArray(Charsets.UTF_8)
        if (keyBytes.size != 16) return null
        val raw = try {
            Base64.getDecoder().decode(encryptedBase64.trim())
        } catch (_: Exception) {
            return null
        }
        if (raw.isEmpty()) return null

        val mode = encryptType?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return when {
            mode.contains("gcm") -> decryptAesGcm(raw, keyBytes)
            mode.contains("ecb") -> decryptAesEcb(raw, keyBytes)
            else -> decryptAesGcm(raw, keyBytes) ?: decryptAesEcb(raw, keyBytes)
        }
    }

    private fun decryptAesGcm(raw: ByteArray, keyBytes: ByteArray): String? {
        if (raw.size < 29) return null
        return try {
            val iv = raw.copyOfRange(0, 12)
            val cipherText = raw.copyOfRange(12, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
            val plain = String(cipher.doFinal(cipherText), Charsets.UTF_8).trim()
            plain.takeIf { it.startsWith("{") && it.endsWith("}") }
        } catch (_: Exception) {
            null
        }
    }

    private fun decryptAesEcb(raw: ByteArray, keyBytes: ByteArray): String? {
        if (raw.size % 16 != 0) return null
        return try {
            val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"))
            val plain = String(cipher.doFinal(raw), Charsets.UTF_8).trim()
            plain.takeIf { it.startsWith("{") && it.endsWith("}") }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Decodes a complete incoming Tuya Pulsar WebSocket text frame:
     * 1. Extracts `messageId` (always returned so the caller ACKs even non-matching device messages).
     * 2. Base64-decodes `payload` into the Tuya envelope (`data`, `encryptType` / `properties.em`).
     * 3. Decrypts `data` (AES-GCM or AES-ECB) and classifies it via [DoorbellCallEngine.parsePulsarBusinessPayload].
     */
    fun decodePulsarFrame(
        frameJson: String,
        accessSecret: String,
        targetDeviceId: String
    ): DecodedPulsarMessage? {
        val outer = DoorbellCallEngine.PureJsonParser.parseObject(frameJson) ?: return null
        val messageId = (outer["messageId"] as? String)?.trim().orEmpty()
        if (messageId.isEmpty()) return null

        val payloadB64 = (outer["payload"] as? String)?.trim().orEmpty()
        if (payloadB64.isEmpty()) {
            return DecodedPulsarMessage(messageId = messageId, event = null)
        }

        val props = outer["properties"] as? Map<*, *>
        val propsEnc = (props?.get("em") as? String)
            ?: (props?.get("encryptModel") as? String)
            ?: (props?.get("encryptType") as? String)

        val payloadText = try {
            String(Base64.getDecoder().decode(payloadB64), Charsets.UTF_8).trim()
        } catch (_: Exception) {
            return DecodedPulsarMessage(messageId = messageId, event = null)
        }

        val envelope = DoorbellCallEngine.PureJsonParser.parseObject(payloadText)
            ?: return DecodedPulsarMessage(messageId = messageId, event = null)

        val encryptType = (envelope["encryptType"] as? String)
            ?: (envelope["encryptModel"] as? String)
            ?: propsEnc

        val dataField = envelope["data"]
        val decryptedJson = when (dataField) {
            is String -> {
                val trimmed = dataField.trim()
                if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                    trimmed
                } else {
                    decryptBusinessData(trimmed, accessSecret, encryptType)
                }
            }
            else -> null
        }

        val parsedEvent = if (decryptedJson != null) {
            DoorbellCallEngine.parsePulsarBusinessPayload(
                decryptedJson = decryptedJson,
                targetDeviceId = targetDeviceId,
                fallbackEventId = messageId
            )
        } else {
            DoorbellCallEngine.parsePulsarBusinessPayload(
                decryptedJson = payloadText,
                targetDeviceId = targetDeviceId,
                fallbackEventId = messageId
            )
        }

        return DecodedPulsarMessage(messageId = messageId, event = parsedEvent)
    }

    /**
     * Exponential reconnect backoff capped at 5 minutes for transient errors, and 30 minutes
     * when Tuya returns permanent HTTP 401/403/404 (`serviceUnavailable`) to eliminate wasted
     * TLS/HTTP handshake traffic and battery drain.
     */
    fun computeBackoffMs(attempt: Int, serviceUnavailable: Boolean = false): Long {
        if (serviceUnavailable) return 1_800_000L
        val clamped = attempt.coerceIn(0, 6)
        val raw = 5_000L shl clamped
        return raw.coerceAtMost(300_000L)
    }

    /**
     * Computes effective fallback shadow-poll interval when Pulsar instant push is unavailable:
     * - Returns `0` while Pulsar instant push is `CONNECTED` (prevents redundant HTTP polling from
     *   burning Tuya IoT Core's 26,000 calls/month trial quota!).
     * - Never activates background polling when `OFFLINE` (0 bytes, 0 WakeLock wakeups).
     * - Honors explicit user `configuredPollSeconds > 0` (clamped to >= 180s when Pulsar is enabled)
     *   strictly while Pulsar is not connected.
     * - Uses a quota-safe 300s (5m) transient fallback while `RECONNECTING`.
     */
    fun effectiveFallbackPollSeconds(
        configuredPollSeconds: Int,
        pulsarInstantEnabled: Boolean,
        pulsarState: PulsarConnectionState
    ): Int {
        if (pulsarState == PulsarConnectionState.OFFLINE) return 0
        if (pulsarInstantEnabled && pulsarState == PulsarConnectionState.CONNECTED) return 0
        if (configuredPollSeconds > 0) {
            return configuredPollSeconds.coerceAtLeast(180)
        }
        if (!pulsarInstantEnabled) return 0
        return when (pulsarState) {
            PulsarConnectionState.RECONNECTING -> 300
            else -> 0
        }
    }

    /** Writes a single coalesced masked RFC 6455 client-to-server WebSocket frame. */
    fun writeClientFrame(
        out: OutputStream,
        opcode: Int,
        payload: ByteArray,
        maskKey: ByteArray? = null
    ) {
        if (payload.size > MAX_CLIENT_PAYLOAD_BYTES) {
            throw IOException("Client WebSocket payload exceeds limit")
        }
        val mask = maskKey?.takeIf { it.size == 4 } ?: ByteArray(4).also { rng.nextBytes(it) }
        val len = payload.size
        val headerSize = if (len <= 125) 6 else 8
        val frame = ByteArray(headerSize + len)
        var pos = 0
        frame[pos++] = (0x80 or (opcode and 0x0F)).toByte()
        if (len <= 125) {
            frame[pos++] = (0x80 or len).toByte()
        } else {
            frame[pos++] = (0x80 or 126).toByte()
            frame[pos++] = ((len ushr 8) and 0xFF).toByte()
            frame[pos++] = (len and 0xFF).toByte()
        }
        System.arraycopy(mask, 0, frame, pos, 4)
        pos += 4
        for (i in 0 until len) {
            frame[pos + i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
        }
        out.write(frame)
        out.flush()
    }

    /**
     * Reads one strict RFC 6455 server-to-client WebSocket frame:
     * - Idle `SocketTimeoutException` on the first header byte `b0` propagates cleanly for heartbeat handling.
     * - Any `SocketTimeoutException` mid-frame (after `b0` is consumed) is wrapped as a fatal `IOException`
     *   so frame boundaries can NEVER desynchronize on the stream.
     * - Enforces RFC 6455 §5.2 (zero RSV1-3 bits) and §5.5 (control frames unfragmented & <= 125 bytes).
     */
    fun readServerFrame(inp: InputStream, maxPayloadBytes: Int = MAX_WS_MESSAGE_BYTES): WsFrame? {
        val b0 = inp.read()
        if (b0 == -1) return null

        try {
            val b1 = inp.read()
            if (b1 == -1) throw EOFException("Truncated WebSocket frame header")

            if ((b0 and 0x70) != 0) {
                throw IOException("Non-zero WebSocket RSV bits rejected")
            }
            val fin = (b0 and 0x80) != 0
            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            var payloadLen = (b1 and 0x7F).toLong()

            if (opcode >= 0x8 && (!fin || payloadLen > 125L)) {
                throw IOException("Invalid RFC 6455 control frame (fin=$fin, len=$payloadLen)")
            }

            val dis = DataInputStream(inp)
            if (payloadLen == 126L) {
                payloadLen = dis.readUnsignedShort().toLong()
            } else if (payloadLen == 127L) {
                payloadLen = dis.readLong()
                if (payloadLen < 0L) throw IOException("Negative 64-bit WebSocket payload length")
            }
            if (payloadLen > maxPayloadBytes.toLong()) {
                throw IOException("WebSocket frame exceeds max limit ($payloadLen bytes)")
            }

            val mask = if (masked) ByteArray(4).also { dis.readFully(it) } else null
            val data = ByteArray(payloadLen.toInt())
            if (data.isNotEmpty()) {
                dis.readFully(data)
                if (mask != null) {
                    for (i in data.indices) {
                        data[i] = (data[i].toInt() xor mask[i and 3].toInt()).toByte()
                    }
                }
            }
            return WsFrame(fin = fin, opcode = opcode, payload = data)
        } catch (ste: SocketTimeoutException) {
            throw IOException("Mid-frame WebSocket read timeout", ste)
        }
    }

    /** Performs an RFC 6455 HTTP/1.1 Upgrade handshake and verifies `101` + `Sec-WebSocket-Accept`. */
    internal fun performHandshake(
        inp: BufferedInputStream,
        out: OutputStream,
        hostHeader: String,
        path: String,
        username: String,
        password: String,
        wsKey: String = generateWebSocketKey()
    ): Int {
        val req = buildString {
            append("GET ").append(path).append(" HTTP/1.1\r\n")
            append("Host: ").append(hostHeader).append("\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Version: 13\r\n")
            append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n")
            append("username: ").append(username).append("\r\n")
            append("password: ").append(password).append("\r\n")
            append("\r\n")
        }
        out.write(req.toByteArray(Charsets.ISO_8859_1))
        out.flush()

        val statusLine = readAsciiLine(inp) ?: throw EOFException("Empty HTTP Upgrade response")
        val statusParts = statusLine.split(' ')
        val statusCode = statusParts.getOrNull(1)?.toIntOrNull()
            ?: throw IOException("Invalid HTTP Upgrade status line")

        var acceptHeader: String? = null
        var headerCount = 0
        while (true) {
            val line = readAsciiLine(inp) ?: throw EOFException("Truncated HTTP Upgrade headers")
            if (line.isEmpty()) break
            if (++headerCount > 64) throw IOException("Excessive HTTP Upgrade headers")
            val sep = line.indexOf(':')
            if (sep > 0) {
                val name = line.substring(0, sep).trim()
                if (name.equals("Sec-WebSocket-Accept", ignoreCase = true)) {
                    acceptHeader = line.substring(sep + 1).trim()
                }
            }
        }

        if (statusCode == 101) {
            val expectedAccept = computeWebSocketAcceptKey(wsKey)
            if (acceptHeader != expectedAccept) {
                throw IOException("Invalid Sec-WebSocket-Accept handshake verification")
            }
        }
        return statusCode
    }

    private fun readAsciiLine(inp: InputStream, maxLen: Int = 4096): String? {
        val buf = ByteArrayOutputStream(128)
        var prevCr = false
        while (true) {
            val b = inp.read()
            if (b == -1) {
                return if (buf.size() == 0) null else buf.toString("ISO-8859-1")
            }
            if (b == '\n'.code) {
                val raw = buf.toByteArray()
                val end = if (prevCr && raw.isNotEmpty()) raw.size - 1 else raw.size
                return String(raw, 0, end, Charsets.ISO_8859_1)
            }
            prevCr = (b == '\r'.code)
            buf.write(b)
            if (buf.size() > maxLen) throw IOException("HTTP Upgrade header line too long")
        }
    }

    private fun md5LowerHex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(32)
        for (b in digest) {
            sb.append(String.format(Locale.US, "%02x", b.toInt() and 0xFF))
        }
        return sb.toString()
    }
}

/**
 * Isolated Tuya Message Service (Pulsar WSS) background consumer delivering 1–2s instant doorbell
 * push events without modifying `TuyaCloudClient.kt` or `TuyaWebRtcMqttManager.kt`.
 *
 * - Strict TLS + SNI + HostnameVerifier (zero cleartext, zero trust-all).
 * - Monotonic `sessionId` isolation preventing cross-worker socket/status clobbering on restart.
 * - Strictly non-blocking `stop()` (offloads socket close onto a daemon closer thread; zero Main-Thread I/O).
 * - Immediate Pulsar ACK for every message (even non-matching devices) + monotonic RFC 6455 Ping/Pong keepalive.
 * - Battery-safe exponential backoff (5s..5m) and graceful fallback signaling to `AlertMonitorService`.
 */
object TuyaPulsarClient {
    private const val TAG = "TuyaPulsarClient"

    private data class SessionSpec(
        val sessionId: Long,
        val host: String,
        val path: String,
        val accessId: String,
        val accessSecret: String,
        val password: String,
        val deviceId: String
    ) {
        fun sameConfigAs(other: SessionSpec): Boolean =
            host == other.host &&
                path == other.path &&
                accessId == other.accessId &&
                accessSecret == other.accessSecret &&
                password == other.password &&
                deviceId == other.deviceId
    }

    private val lifecycleLock = Any()
    private val nextSessionId = AtomicLong(0L)
    private val running = AtomicBoolean(false)
    private val activeSpec = AtomicReference<SessionSpec?>(null)
    private val activeSocket = AtomicReference<Socket?>(null)
    private val workerThread = AtomicReference<Thread?>(null)

    private val _status = MutableStateFlow(PulsarConnectionStatus())
    val status: StateFlow<PulsarConnectionStatus> = _status.asStateFlow()

    fun isConnected(): Boolean = _status.value.state == PulsarConnectionState.CONNECTED

    private fun isSessionActive(sessionId: Long): Boolean =
        running.get() && activeSpec.get()?.sessionId == sessionId

    /**
     * Starts or updates the background Pulsar WSS listener idempotently.
     * Safe to invoke from any thread (never blocks caller on socket I/O).
     */
    fun startOrUpdate(
        creds: TuyaCredentials,
        enabled: Boolean,
        isOnline: () -> Boolean,
        onStateFallbackNeeded: () -> Unit = {},
        onEvent: (ParsedPulsarEvent) -> Unit
    ) {
        val host = TuyaPulsarProtocol.derivePulsarHost(creds.endpoint)
        if (!enabled || !creds.isConfigured()) {
            stop(
                reasonAr = if (!enabled) "الاستقبال الفوري معطّل من الإعدادات" else "بيانات ربط الكاميرا غير مكتملة",
                host = host
            )
            return
        }

        val path = TuyaPulsarProtocol.buildConsumerPath(creds.accessId)
        val password = TuyaPulsarProtocol.computeAuthPassword(creds.accessId, creds.accessSecret)
        if (path == null || password == null) {
            stop(reasonAr = "تعذر تجهيز مصادقة خدمة التنبيه الفوري", host = host)
            return
        }

        val candidate = SessionSpec(
            sessionId = 0L,
            host = host,
            path = path,
            accessId = creds.accessId.trim(),
            accessSecret = creds.accessSecret.trim(),
            password = password,
            deviceId = creds.deviceId.trim()
        )

        val socketToClose: Socket?
        synchronized(lifecycleLock) {
            val prev = activeSpec.get()
            if (running.get() && prev != null && prev.sameConfigAs(candidate) && workerThread.get()?.isAlive == true) {
                return
            }
            socketToClose = detachSessionLocked()
            val newSpec = candidate.copy(sessionId = nextSessionId.incrementAndGet())
            activeSpec.set(newSpec)
            running.set(true)
            _status.update {
                it.copy(
                    state = PulsarConnectionState.CONNECTING,
                    endpointHost = newSpec.host,
                    lastMessageAr = "جاري الاتصال بخدمة التنبيه الفوري..."
                )
            }
            val worker = thread(isDaemon = true, name = "TuyaPulsarWss-${newSpec.sessionId}") {
                runConsumerLoop(newSpec, isOnline, onStateFallbackNeeded, onEvent)
            }
            workerThread.set(worker)
        }
        closeSocketAsync(socketToClose)
    }

    /**
     * Immediately detaches the active session without performing any synchronous network I/O on the caller
     * thread (100% safe to invoke from Service `onDestroy()` / `onTimeout()` on the Main Thread).
     */
    fun stop(
        reasonAr: String = "الاستقبال الفوري متوقف حالياً",
        host: String = _status.value.endpointHost
    ) {
        val socketToClose: Socket?
        synchronized(lifecycleLock) {
            socketToClose = detachSessionLocked()
            _status.update {
                it.copy(
                    state = PulsarConnectionState.DISABLED,
                    endpointHost = host,
                    connectedSinceMs = 0L,
                    reconnectAttempt = 0,
                    lastMessageAr = reasonAr
                )
            }
        }
        closeSocketAsync(socketToClose)
    }

    private fun detachSessionLocked(): Socket? {
        running.set(false)
        activeSpec.set(null)
        val sock = activeSocket.getAndSet(null)
        workerThread.getAndSet(null)?.interrupt()
        return sock
    }

    private fun closeSocketAsync(sock: Socket?) {
        if (sock == null) return
        thread(isDaemon = true, name = "TuyaPulsarClose") {
            runCatching { sock.close() }
        }
    }

    private fun updateStatusIfActive(sessionId: Long, transform: (PulsarConnectionStatus) -> PulsarConnectionStatus) {
        if (isSessionActive(sessionId)) {
            _status.update { cur -> if (isSessionActive(sessionId)) transform(cur) else cur }
        }
    }

    private fun runConsumerLoop(
        spec: SessionSpec,
        isOnline: () -> Boolean,
        onStateFallbackNeeded: () -> Unit,
        onEvent: (ParsedPulsarEvent) -> Unit
    ) {
        var attempt = 0
        while (isSessionActive(spec.sessionId) && !Thread.currentThread().isInterrupted) {
            if (!isOnline()) {
                updateStatusIfActive(spec.sessionId) {
                    it.copy(
                        state = PulsarConnectionState.OFFLINE,
                        endpointHost = spec.host,
                        connectedSinceMs = 0L,
                        lastMessageAr = "بانتظار عودة الاتصال بالإنترنت..."
                    )
                }
                if (!sleepInterruptibly(10_000L)) break
                continue
            }

            var serviceUnavailable = false
            var socket: Socket? = null
            try {
                updateStatusIfActive(spec.sessionId) {
                    it.copy(
                        state = if (attempt == 0) PulsarConnectionState.CONNECTING else PulsarConnectionState.RECONNECTING,
                        endpointHost = spec.host,
                        reconnectAttempt = attempt,
                        lastMessageAr = if (attempt == 0) {
                            "جاري الاتصال بخدمة التنبيه الفوري..."
                        } else {
                            "إعادة الاتصال بخدمة التنبيه الفوري (محاولة $attempt)..."
                        }
                    )
                }

                socket = openVerifiedTlsSocket(spec.host, TuyaPulsarProtocol.PULSAR_PORT) { created ->
                    // Register socket BEFORE connect() so stop() can abort a stalled connect/handshake immediately!
                    val registered = synchronized(lifecycleLock) {
                        if (isSessionActive(spec.sessionId)) {
                            activeSocket.set(created)
                            true
                        } else {
                            false
                        }
                    }
                    if (!registered) {
                        runCatching { created.close() }
                        throw InterruptedException("Pulsar session cancelled before connect")
                    }
                }

                if (!isSessionActive(spec.sessionId)) break

                val inp = BufferedInputStream(socket.getInputStream(), 16 * 1024)
                val out = socket.getOutputStream()

                val statusCode = TuyaPulsarProtocol.performHandshake(
                    inp = inp,
                    out = out,
                    hostHeader = "${spec.host}:${TuyaPulsarProtocol.PULSAR_PORT}",
                    path = spec.path,
                    username = spec.accessId,
                    password = spec.password
                )

                if (statusCode != 101) {
                    serviceUnavailable = (statusCode == 401 || statusCode == 403 || statusCode == 404)
                    updateStatusIfActive(spec.sessionId) {
                        it.copy(
                            state = if (serviceUnavailable) PulsarConnectionState.SERVICE_UNAVAILABLE else PulsarConnectionState.RECONNECTING,
                            endpointHost = spec.host,
                            connectedSinceMs = 0L,
                            reconnectAttempt = attempt + 1,
                            lastMessageAr = if (serviceUnavailable) {
                                "الاستقبال الفوري غير مفعّل — يعمل الفحص الاحتياطي"
                            } else {
                                "تعذر الاتصال الفوري — يعمل الفحص الاحتياطي"
                            }
                        )
                    }
                    runCatching { onStateFallbackNeeded() }
                    throw IOException("Pulsar WebSocket upgrade rejected with HTTP $statusCode")
                }

                attempt = 0
                val nowConnected = System.currentTimeMillis()
                updateStatusIfActive(spec.sessionId) {
                    it.copy(
                        state = PulsarConnectionState.CONNECTED,
                        endpointHost = spec.host,
                        connectedSinceMs = nowConnected,
                        reconnectAttempt = 0,
                        lastMessageAr = "متصل فورياً • استجابة خلال ثانيتين"
                    )
                }

                runConnectedSession(
                    inp = inp,
                    out = out,
                    accessSecret = spec.accessSecret,
                    deviceId = spec.deviceId,
                    shouldContinue = { isSessionActive(spec.sessionId) && !Thread.currentThread().isInterrupted },
                    onEvent = { parsed ->
                        val kindLabel = when (parsed.kind) {
                            PulsarEventKind.DOORBELL -> "رنين جرس"
                            PulsarEventKind.MOTION -> "حركة أمام الباب"
                            PulsarEventKind.OTHER -> "تنبيه"
                        }
                        updateStatusIfActive(spec.sessionId) { cur ->
                            cur.copy(
                                lastEventAtMs = System.currentTimeMillis(),
                                lastMessageAr = "متصل فورياً • آخر حدث فوري: $kindLabel"
                            )
                        }
                        runCatching { onEvent(parsed) }.onFailure { err ->
                            Log.w(TAG, "Pulsar onEvent callback warning: ${LogRedactionPolicy.redact(err.message, 120)}")
                        }
                    }
                )
            } catch (_: InterruptedException) {
                break
            } catch (e: Exception) {
                val safeMsg = LogRedactionPolicy.redact(e.message, maxLen = 120)
                Log.w(TAG, "Pulsar WSS cycle ended: $safeMsg")
                if (!serviceUnavailable && isSessionActive(spec.sessionId)) {
                    updateStatusIfActive(spec.sessionId) {
                        it.copy(
                            state = PulsarConnectionState.RECONNECTING,
                            endpointHost = spec.host,
                            connectedSinceMs = 0L,
                            reconnectAttempt = attempt + 1,
                            lastMessageAr = "انقطع الاتصال الفوري — الفحص التلقائي الاحتياطي نشط"
                        )
                    }
                    runCatching { onStateFallbackNeeded() }
                }
            } finally {
                // Only clear OUR own socket reference — never clobber a newer worker's socket!
                if (socket != null) {
                    activeSocket.compareAndSet(socket, null)
                    runCatching { socket.close() }
                }
            }

            if (!isSessionActive(spec.sessionId)) break
            val backoffMs = TuyaPulsarProtocol.computeBackoffMs(attempt, serviceUnavailable)
            attempt = (attempt + 1).coerceAtMost(20)
            if (!sleepInterruptibly(backoffMs)) break
        }
    }

    /**
     * Reusable connected WebSocket read/ACK/heartbeat loop — extracted `internal` so pure JVM tests
     * can verify real socket framing, fragmented text reassembly, AES decryption, ACK emission, and Ping/Pong!
     * Uses monotonic `System.nanoTime()` so backward NTP clock jumps never stall keepalive detection.
     */
    internal fun runConnectedSession(
        inp: InputStream,
        out: OutputStream,
        accessSecret: String,
        deviceId: String,
        shouldContinue: () -> Boolean,
        onEvent: (ParsedPulsarEvent) -> Unit
    ) {
        var lastActivityNs = System.nanoTime()
        var lastPingSentNs = lastActivityNs
        val heartbeatNs = TuyaPulsarProtocol.HEARTBEAT_INTERVAL_MS * 1_000_000L
        val deadLinkNs = TuyaPulsarProtocol.DEAD_LINK_TIMEOUT_MS * 1_000_000L
        val fragmentBuf = ByteArrayOutputStream()
        var accumulatingText = false

        while (shouldContinue()) {
            try {
                val frame = TuyaPulsarProtocol.readServerFrame(inp, TuyaPulsarProtocol.MAX_WS_MESSAGE_BYTES)
                    ?: break
                lastActivityNs = System.nanoTime()

                when (frame.opcode) {
                    0x1 -> { // Text frame
                        if (frame.fin) {
                            accumulatingText = false
                            fragmentBuf.reset()
                            val text = String(frame.payload, Charsets.UTF_8)
                            handleTextFrame(text, out, accessSecret, deviceId, onEvent)
                        } else {
                            accumulatingText = true
                            fragmentBuf.reset()
                            fragmentBuf.write(frame.payload)
                        }
                    }
                    0x2 -> { // Binary frame (unused by Pulsar text JSON; reset any partial text buffer cleanly)
                        accumulatingText = false
                        fragmentBuf.reset()
                    }
                    0x0 -> { // Continuation frame
                        if (accumulatingText) {
                            if (fragmentBuf.size() + frame.payload.size > TuyaPulsarProtocol.MAX_WS_MESSAGE_BYTES) {
                                throw IOException("Fragmented WebSocket message exceeded max limit")
                            }
                            fragmentBuf.write(frame.payload)
                            if (frame.fin) {
                                val text = fragmentBuf.toString("UTF-8")
                                fragmentBuf.reset()
                                accumulatingText = false
                                handleTextFrame(text, out, accessSecret, deviceId, onEvent)
                            }
                        }
                    }
                    0x9 -> { // Ping -> immediate Pong echo per RFC 6455
                        TuyaPulsarProtocol.writeClientFrame(out, 0xA, frame.payload)
                    }
                    0xA -> { // Pong -> activity timestamp already updated
                    }
                    0x8 -> { // Close -> echo close & exit cleanly
                        runCatching { TuyaPulsarProtocol.writeClientFrame(out, 0x8, ByteArray(0)) }
                        break
                    }
                }
            } catch (_: SocketTimeoutException) {
                val nowNs = System.nanoTime()
                if ((nowNs - lastActivityNs) >= deadLinkNs) {
                    throw IOException("Pulsar WebSocket heartbeat timeout")
                }
                if ((nowNs - lastPingSentNs) >= heartbeatNs) {
                    lastPingSentNs = nowNs
                    TuyaPulsarProtocol.writeClientFrame(out, 0x9, "ping".toByteArray(Charsets.UTF_8))
                }
            }
        }
    }

    private fun handleTextFrame(
        text: String,
        out: OutputStream,
        accessSecret: String,
        deviceId: String,
        onEvent: (ParsedPulsarEvent) -> Unit
    ) {
        val decoded = TuyaPulsarProtocol.decodePulsarFrame(
            frameJson = text,
            accessSecret = accessSecret,
            targetDeviceId = deviceId
        ) ?: return

        // Always ACK immediately on the session's dedicated thread so broker never loops redeliveries
        val ackBytes = TuyaPulsarProtocol.buildAckPayload(decoded.messageId).toByteArray(Charsets.UTF_8)
        TuyaPulsarProtocol.writeClientFrame(out, 0x1, ackBytes)

        decoded.event?.let { parsed ->
            runCatching { onEvent(parsed) }.onFailure { err ->
                Log.w(TAG, "Pulsar event dispatch warning: ${LogRedactionPolicy.redact(err.message, 120)}")
            }
        }
    }

    private fun openVerifiedTlsSocket(
        host: String,
        port: Int,
        onSocketCreated: (SSLSocket) -> Unit
    ): SSLSocket {
        if (host !in TuyaPulsarProtocol.ALLOWED_PULSAR_HOSTS) {
            throw SecurityException("Disallowed Pulsar host: $host")
        }
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val sslSocket = factory.createSocket() as SSLSocket
        onSocketCreated(sslSocket)
        try {
            sslSocket.connect(InetSocketAddress(host, port), TuyaPulsarProtocol.CONNECT_TIMEOUT_MS)
            sslSocket.soTimeout = TuyaPulsarProtocol.READ_TIMEOUT_MS
            val params = sslSocket.sslParameters
            params.serverNames = listOf(SNIHostName(host))
            params.endpointIdentificationAlgorithm = "HTTPS"
            sslSocket.sslParameters = params
            sslSocket.startHandshake()
            val verified = HttpsURLConnection.getDefaultHostnameVerifier().verify(host, sslSocket.session)
            if (!verified) {
                throw SecurityException("TLS hostname verification failed for $host")
            }
            return sslSocket
        } catch (e: Exception) {
            runCatching { sslSocket.close() }
            throw e
        }
    }

    private fun sleepInterruptibly(ms: Long): Boolean {
        return try {
            Thread.sleep(ms)
            true
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }
}
