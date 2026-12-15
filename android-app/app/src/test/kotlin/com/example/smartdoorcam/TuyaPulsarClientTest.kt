package com.example.smartdoorcam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

class TuyaPulsarClientTest {

    @Test
    fun derivesOfficialRegionalPulsarHostAndValidatesConsumerPath() {
        assertEquals("mqe.tuyaeu.com", TuyaPulsarProtocol.derivePulsarHost("https://openapi.tuyaeu.com"))
        assertEquals("mqe.tuyaeu.com", TuyaPulsarProtocol.derivePulsarHost("https://openapi-weaz.tuyaeu.com"))
        assertEquals("mqe.tuyaus.com", TuyaPulsarProtocol.derivePulsarHost("https://openapi.tuyaus.com"))
        assertEquals("mqe.tuyaus.com", TuyaPulsarProtocol.derivePulsarHost("https://openapi-ueaz.tuyaus.com"))
        assertEquals("mqe.tuyacn.com", TuyaPulsarProtocol.derivePulsarHost("https://openapi.tuyacn.com"))
        assertEquals("mqe.tuyain.com", TuyaPulsarProtocol.derivePulsarHost("https://openapi.tuyain.com"))
        assertEquals("mqe.tuyaeu.com", TuyaPulsarProtocol.derivePulsarHost("https://unknown.example.com"))
        assertEquals("mqe.tuyaeu.com", TuyaPulsarProtocol.derivePulsarHost(""))

        val url = TuyaPulsarProtocol.buildWssUrl("https://openapi.tuyaeu.com", "abc123accessId")
        assertEquals(
            "wss://mqe.tuyaeu.com:8285/ws/v2/consumer/persistent/abc123accessId/out/event/abc123accessId-sub?subscriptionType=Failover&ackTimeoutMillis=30000",
            url
        )

        // Reject header/path injection in accessId or env
        assertNull(TuyaPulsarProtocol.buildConsumerPath("bad\r\nHeader: x"))
        assertNull(TuyaPulsarProtocol.buildConsumerPath("../evil"))
        assertNull(TuyaPulsarProtocol.buildConsumerPath("abc123accessId", "event?inject=1"))
    }

    @Test
    fun computesOfficialTuyaPulsarMd5AuthPasswordAndEscapesAckSafely() {
        val accessId = "testAccessId01"
        val accessSecret = "0123456789abcdef0123456789abcdef"
        val pwd = TuyaPulsarProtocol.computeAuthPassword(accessId, accessSecret)
        assertNotNull(pwd)
        assertEquals(16, pwd!!.length)
        // Independent golden MD5 computation verifying official md5(accessId + md5(accessSecret)).substring(8, 24)
        fun md5(s: String) = MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { String.format(Locale.US, "%02x", it.toInt() and 0xFF) }
        val golden = md5(accessId + md5(accessSecret)).substring(8, 24)
        assertEquals(golden, pwd)
        assertNull(TuyaPulsarProtocol.computeAuthPassword("", "secret"))

        // RFC 6455 known test vector from Section 1.3
        assertEquals(
            "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=",
            TuyaPulsarProtocol.computeWebSocketAcceptKey("dGhlIHNhbXBsZSBub25jZQ==")
        )

        // ACK JSON escapes quotes and backslashes cleanly
        assertEquals("""{"messageId":"id\"\\1"}""", TuyaPulsarProtocol.buildAckPayload("id\"\\1"))
    }

    @Test
    fun decryptsBothAesGcmAndAesEcbPulsarEnvelopesAndDecodesDoorbellFrame() {
        val accessSecret = "00112233abcdefgh1234567899887766" // substring(8, 24) = "abcdefgh12345678" (16 bytes)
        val keyBytes = accessSecret.substring(8, 24).toByteArray(Charsets.UTF_8)
        val plainBusiness = """{"devId":"dev_door_7","dataId":"d-77","status":[{"code":"ipc_doorbell","t":1765200000123,"value":true}]}"""

        // 1. AES-GCM round-trip
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val gcmCipher = Cipher.getInstance("AES/GCM/NoPadding")
        gcmCipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
        val gcmCt = gcmCipher.doFinal(plainBusiness.toByteArray(Charsets.UTF_8))
        val gcmCombined = ByteArray(iv.size + gcmCt.size)
        System.arraycopy(iv, 0, gcmCombined, 0, iv.size)
        System.arraycopy(gcmCt, 0, gcmCombined, iv.size, gcmCt.size)
        val gcmB64 = Base64.getEncoder().encodeToString(gcmCombined)

        assertEquals(plainBusiness, TuyaPulsarProtocol.decryptBusinessData(gcmB64, accessSecret, "aes_gcm"))
        assertEquals(plainBusiness, TuyaPulsarProtocol.decryptBusinessData(gcmB64, accessSecret, null))

        // 2. AES-ECB round-trip
        val ecbCipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        ecbCipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"))
        val ecbB64 = Base64.getEncoder().encodeToString(ecbCipher.doFinal(plainBusiness.toByteArray(Charsets.UTF_8)))

        assertEquals(plainBusiness, TuyaPulsarProtocol.decryptBusinessData(ecbB64, accessSecret, "aes_ecb"))
        assertEquals(plainBusiness, TuyaPulsarProtocol.decryptBusinessData(ecbB64, accessSecret, null))

        // 3. Full Pulsar outer frame decoding (including wrong-device ACK preservation)
        val innerEnvelope = """{"protocol":4,"pv":"2.0","t":1765200000123,"encryptType":"aes_gcm","data":"$gcmB64"}"""
        val outerPayloadB64 = Base64.getEncoder().encodeToString(innerEnvelope.toByteArray(Charsets.UTF_8))
        val outerFrame = """{"messageId":"CAEQ99==","payload":"$outerPayloadB64","properties":{"em":"aes_gcm"}}"""

        val decodedMatch = TuyaPulsarProtocol.decodePulsarFrame(outerFrame, accessSecret, "dev_door_7")
        assertNotNull(decodedMatch)
        assertEquals("CAEQ99==", decodedMatch!!.messageId)
        assertNotNull(decodedMatch.event)
        assertEquals(PulsarEventKind.DOORBELL, decodedMatch.event!!.kind)
        assertEquals("ipc_doorbell", decodedMatch.event.eventCode)
        assertEquals("d-77", decodedMatch.event.eventId)

        // Different deviceId -> event is null, but messageId is preserved so broker still receives ACK
        val decodedOther = TuyaPulsarProtocol.decodePulsarFrame(outerFrame, accessSecret, "dev_other_9")
        assertNotNull(decodedOther)
        assertEquals("CAEQ99==", decodedOther!!.messageId)
        assertNull(decodedOther.event)

        // Wrong secret fails closed without throwing
        assertNull(TuyaPulsarProtocol.decryptBusinessData(gcmB64, "zzzzzzzz999999998888888877777777", "aes_gcm"))
        assertNull(TuyaPulsarProtocol.decryptBusinessData(gcmB64, "too_short", "aes_gcm"))
    }

    @Test
    fun enforcesRfc6455HandshakeGuardsFallbackPollPolicyOversizedFrameAndMidFrameTimeout() {
        // Quota-safe fallback shadow-poll policy:
        // - CONNECTED Pulsar returns 0 even if configuredPoll > 0 (avoids burning 26k/mo Tuya trial quota!)
        // - OFFLINE & permanent SERVICE_UNAVAILABLE stay 0; RECONNECTING uses gentle 300s (5m)
        // - Legacy aggressive configuredPoll (e.g. 30s) is clamped to >= 180s when Pulsar is disconnected
        assertEquals(0, TuyaPulsarProtocol.effectiveFallbackPollSeconds(0, true, PulsarConnectionState.OFFLINE))
        assertEquals(0, TuyaPulsarProtocol.effectiveFallbackPollSeconds(30, true, PulsarConnectionState.OFFLINE))
        assertEquals(0, TuyaPulsarProtocol.effectiveFallbackPollSeconds(0, true, PulsarConnectionState.SERVICE_UNAVAILABLE))
        assertEquals(300, TuyaPulsarProtocol.effectiveFallbackPollSeconds(0, true, PulsarConnectionState.RECONNECTING))
        assertEquals(0, TuyaPulsarProtocol.effectiveFallbackPollSeconds(0, true, PulsarConnectionState.CONNECTED))
        assertEquals(0, TuyaPulsarProtocol.effectiveFallbackPollSeconds(30, true, PulsarConnectionState.CONNECTED))
        assertEquals(180, TuyaPulsarProtocol.effectiveFallbackPollSeconds(30, true, PulsarConnectionState.RECONNECTING))
        assertEquals(300, TuyaPulsarProtocol.effectiveFallbackPollSeconds(300, true, PulsarConnectionState.RECONNECTING))
        assertEquals(0, TuyaPulsarProtocol.effectiveFallbackPollSeconds(0, false, PulsarConnectionState.DISABLED))

        // HTTP 403 returns 403 cleanly (triggering service-unavailable 5m backoff & 15s shadow fallback)
        val resp403 = "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n"
        val status403 = TuyaPulsarProtocol.performHandshake(
            inp = BufferedInputStream(ByteArrayInputStream(resp403.toByteArray(Charsets.ISO_8859_1))),
            out = ByteArrayOutputStream(),
            hostHeader = "mqe.tuyaeu.com:8285",
            path = "/ws/v2/test",
            username = "id",
            password = "pw",
            wsKey = "dGhlIHNhbXBsZSBub25jZQ=="
        )
        assertEquals(403, status403)

        // Bad Sec-WebSocket-Accept header on 101 throws IOException
        val respBadAccept = "HTTP/1.1 101 Switching Protocols\r\nSec-WebSocket-Accept: invalid==\r\n\r\n"
        var badAcceptFailed = false
        try {
            TuyaPulsarProtocol.performHandshake(
                inp = BufferedInputStream(ByteArrayInputStream(respBadAccept.toByteArray(Charsets.ISO_8859_1))),
                out = ByteArrayOutputStream(),
                hostHeader = "mqe.tuyaeu.com:8285",
                path = "/ws/v2/test",
                username = "id",
                password = "pw",
                wsKey = "dGhlIHNhbXBsZSBub25jZQ=="
            )
        } catch (_: IOException) {
            badAcceptFailed = true
        }
        assertTrue("Invalid Sec-WebSocket-Accept must throw IOException", badAcceptFailed)

        // Oversized server frame rejected cleanly
        val hugeFrameHeader = byteArrayOf(0x81.toByte(), 126.toByte(), 0xFF.toByte(), 0xFF.toByte())
        var oversizedRejected = false
        try {
            TuyaPulsarProtocol.readServerFrame(ByteArrayInputStream(hugeFrameHeader), maxPayloadBytes = 1024)
        } catch (_: IOException) {
            oversizedRejected = true
        }
        assertTrue("Oversized frame must throw IOException", oversizedRejected)

        // Non-zero RSV bit rejected
        val rsvFrame = byteArrayOf(0xC1.toByte(), 0x00)
        var rsvRejected = false
        try {
            TuyaPulsarProtocol.readServerFrame(ByteArrayInputStream(rsvFrame))
        } catch (_: IOException) {
            rsvRejected = true
        }
        assertTrue("Non-zero RSV bits must be rejected", rsvRejected)

        // Mid-frame SocketTimeoutException (after b0 is read) converts to fatal IOException (NOT SocketTimeoutException!)
        val midFrameTimeoutStream = object : InputStream() {
            var count = 0
            override fun read(): Int {
                return if (count++ == 0) 0x81 else throw SocketTimeoutException("mid-frame stall")
            }
        }
        var midFrameFatal = false
        try {
            TuyaPulsarProtocol.readServerFrame(midFrameTimeoutStream)
        } catch (e: IOException) {
            midFrameFatal = e !is SocketTimeoutException
        }
        assertTrue("Mid-frame timeout must be fatal non-SocketTimeoutException IOException", midFrameFatal)
    }

    @Test
    fun backoffBoundsAndLoopbackWebSocketHandshakeDecryptAndAckWorkEndToEnd() {
        assertEquals(5_000L, TuyaPulsarProtocol.computeBackoffMs(0))
        assertEquals(10_000L, TuyaPulsarProtocol.computeBackoffMs(1))
        assertEquals(20_000L, TuyaPulsarProtocol.computeBackoffMs(2))
        assertEquals(300_000L, TuyaPulsarProtocol.computeBackoffMs(10))
        assertEquals(1_800_000L, TuyaPulsarProtocol.computeBackoffMs(0, serviceUnavailable = true))

        val accessId = "testAccess99"
        val accessSecret = "12345678secretKey16Bytes99999999"
        val expectedPass = TuyaPulsarProtocol.computeAuthPassword(accessId, accessSecret)!!
        val keyBytes = accessSecret.substring(8, 24).toByteArray(Charsets.UTF_8)
        val plainBusiness = """{"devId":"door_1","dataId":"ev_live_1","status":[{"code":"doorbell_pic","t":1765300000000,"value":"https://images.tuyaeu.com/snap.jpg"}]}"""

        val iv = ByteArray(12) { idx -> (idx + 7).toByte() }
        val gcm = Cipher.getInstance("AES/GCM/NoPadding")
        gcm.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
        val ct = gcm.doFinal(plainBusiness.toByteArray(Charsets.UTF_8))
        val combined = iv + ct
        val inner = """{"protocol":4,"encryptType":"aes_gcm","data":"${Base64.getEncoder().encodeToString(combined)}"}"""
        val frameJson = """{"messageId":"MSG_ACK_42","payload":"${Base64.getEncoder().encodeToString(inner.toByteArray(Charsets.UTF_8))}"}"""
        val frameBytes = frameJson.toByteArray(Charsets.UTF_8)

        val ackReceived = AtomicReference<String?>(null)
        val pongReceived = CountDownLatch(1)
        val authVerified = CountDownLatch(1)
        val eventReceived = AtomicReference<ParsedPulsarEvent?>(null)
        val eventLatch = CountDownLatch(1)

        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val serverThread = thread(isDaemon = true) {
            server.accept().use { s ->
                val inp = BufferedInputStream(s.getInputStream())
                val out = s.getOutputStream()
                val headers = LinkedHashMap<String, String>()
                val sb = StringBuilder()
                while (true) {
                    val b = inp.read()
                    if (b == -1) break
                    sb.append(b.toChar())
                    if (sb.endsWith("\r\n\r\n")) break
                }
                val lines = sb.toString().split("\r\n")
                for (l in lines.drop(1)) {
                    val idx = l.indexOf(':')
                    if (idx > 0) headers[l.substring(0, idx).trim().lowercase()] = l.substring(idx + 1).trim()
                }
                if (headers["username"] == accessId && headers["password"] == expectedPass) {
                    authVerified.countDown()
                }
                val accept = TuyaPulsarProtocol.computeWebSocketAcceptKey(headers["sec-websocket-key"]!!)
                val resp = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n"
                out.write(resp.toByteArray(Charsets.ISO_8859_1))
                out.flush()

                writeUnmaskedServerFrame(out, fin = true, opcode = 0x9, payload = "hb".toByteArray())
                val mid = frameBytes.size / 2
                writeUnmaskedServerFrame(out, fin = false, opcode = 0x1, payload = frameBytes.copyOfRange(0, mid))
                writeUnmaskedServerFrame(out, fin = true, opcode = 0x0, payload = frameBytes.copyOfRange(mid, frameBytes.size))

                repeat(2) {
                    val cf = TuyaPulsarProtocol.readServerFrame(inp)
                    if (cf?.opcode == 0xA) pongReceived.countDown()
                    if (cf?.opcode == 0x1) ackReceived.set(String(cf.payload, Charsets.UTF_8))
                }
                writeUnmaskedServerFrame(out, fin = true, opcode = 0x8, payload = ByteArray(0))
            }
        }

        try {
            Socket("127.0.0.1", server.localPort).use { clientSock ->
                clientSock.soTimeout = 5_000
                val inp = BufferedInputStream(clientSock.getInputStream())
                val out = clientSock.getOutputStream()
                val status = TuyaPulsarProtocol.performHandshake(
                    inp = inp,
                    out = out,
                    hostHeader = "127.0.0.1:${server.localPort}",
                    path = TuyaPulsarProtocol.buildConsumerPath(accessId)!!,
                    username = accessId,
                    password = expectedPass
                )
                assertEquals(101, status)
                TuyaPulsarClient.runConnectedSession(
                    inp = inp,
                    out = out,
                    accessSecret = accessSecret,
                    deviceId = "door_1",
                    shouldContinue = { true },
                    onEvent = { ev ->
                        eventReceived.set(ev)
                        eventLatch.countDown()
                    }
                )
            }
            assertTrue("Pulsar username/password headers verified", authVerified.await(3, TimeUnit.SECONDS))
            assertTrue("Client answered server Ping with Pong", pongReceived.await(3, TimeUnit.SECONDS))
            assertTrue("Client decoded fragmented encrypted doorbell push", eventLatch.await(3, TimeUnit.SECONDS))
            assertEquals(PulsarEventKind.DOORBELL, eventReceived.get()?.kind)
            assertEquals("doorbell_pic", eventReceived.get()?.eventCode)
            assertEquals("""{"messageId":"MSG_ACK_42"}""", ackReceived.get())
        } finally {
            runCatching { server.close() }
            serverThread.join(2_000)
        }
    }

    private fun writeUnmaskedServerFrame(out: java.io.OutputStream, fin: Boolean, opcode: Int, payload: ByteArray) {
        val header = ByteArrayOutputStream(10)
        header.write((if (fin) 0x80 else 0x00) or (opcode and 0x0F))
        when {
            payload.size <= 125 -> header.write(payload.size)
            payload.size <= 65535 -> {
                header.write(126)
                header.write((payload.size ushr 8) and 0xFF)
                header.write(payload.size and 0xFF)
            }
            else -> throw IllegalArgumentException("Payload too large for test helper")
        }
        out.write(header.toByteArray())
        out.write(payload)
        out.flush()
    }
}
