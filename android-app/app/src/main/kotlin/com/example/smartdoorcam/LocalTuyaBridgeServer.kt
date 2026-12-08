package com.example.smartdoorcam

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Embedded Loopback-Only (127.0.0.1) Mini HTTP Bridge running inside the Android app process.
 * Serves mobile_player.html and MediaPreviewDialog identically to the Windows server when in
 * Standalone Direct Cloud mode — ZERO PC dependency, full 206 Range playback, secured with per-boot token!
 */
object LocalTuyaBridgeServer {
    private val lock = Any()
    private val workerSeq = AtomicInteger(1)
    private val visionFrameBusy = AtomicBoolean(false)
    private val pool = ThreadPoolExecutor(
        4,
        24,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(64),
        ThreadFactory { r ->
            Thread(r, "LocalBridgeWorker-${workerSeq.getAndIncrement()}").apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy()
    ).apply { allowCoreThreadTimeOut(true) }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var appCtx: Context? = null

    @Volatile
    var port: Int = 0
        private set

    val sessionToken: String = run {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        bytes.joinToString("") { "%02x".format(it) }
    }

    fun baseUrl(): String = if (port > 0) "http://127.0.0.1:$port" else "http://127.0.0.1:8787"

    fun ensureStarted(context: Context): String {
        appCtx = context.applicationContext
        if (serverSocket != null && port > 0 && serverSocket?.isClosed == false) {
            return baseUrl()
        }
        synchronized(lock) {
            if (serverSocket != null && port > 0 && serverSocket?.isClosed == false) {
                return baseUrl()
            }
            val ss = ServerSocket(0, 32, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
            serverSocket = ss
            port = ss.localPort
            if (BuildConfig.DEBUG) {
                android.util.Log.i("LocalTuyaBridge", "Listening on http://127.0.0.1:$port")
            }
            thread(isDaemon = true, name = "LocalTuyaBridgeAccept") {
                while (!ss.isClosed) {
                    try {
                        val client = ss.accept()
                        try {
                            pool.execute { handleClient(client) }
                        } catch (_: RejectedExecutionException) {
                            // Never block the accept loop (CallerRuns deadlock); fast-reject with 503 so /api/webrtc/stop stays responsive!
                            runCatching {
                                client.soTimeout = 1000
                                client.outputStream.write(
                                    "HTTP/1.1 503 Service Unavailable\r\nContent-Type: application/json\r\nContent-Length: 29\r\nConnection: close\r\n\r\n{\"ok\":false,\"error\":\"busy\"}"
                                        .toByteArray(Charsets.ISO_8859_1)
                                )
                                client.outputStream.flush()
                            }
                            runCatching { client.close() }
                        }
                    } catch (e: Exception) {
                        if (ss.isClosed) break
                        android.util.Log.w("LocalTuyaBridge", "accept err: ${LogRedactionPolicy.redact(e.message)}")
                    }
                }
            }
            return baseUrl()
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            try {
                sock.soTimeout = 15_000
                val inp = BufferedInputStream(sock.inputStream)
                val out = sock.outputStream

                // Read HTTP request headers up to \r\n\r\n
                val headerBuf = ByteArrayOutputStream()
                var matched = 0
                val target = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
                while (headerBuf.size() < 65536) {
                    val b = inp.read()
                    if (b == -1) return
                    headerBuf.write(b)
                    if (b.toByte() == target[matched]) {
                        matched++
                        if (matched == 4) break
                    } else {
                        matched = if (b.toByte() == target[0]) 1 else 0
                    }
                }
                if (matched != 4) return

                val headerText = String(headerBuf.toByteArray(), Charsets.ISO_8859_1)
                val lines = headerText.split("\r\n")
                val reqParts = lines.firstOrNull()?.split(" ") ?: return
                if (reqParts.size < 2) return
                val method = reqParts[0].uppercase()
                val rawTarget = reqParts[1]
                val qIdx = rawTarget.indexOf('?')
                val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
                val query = if (qIdx >= 0) rawTarget.substring(qIdx + 1) else ""

                val headers = HashMap<String, String>()
                for (i in 1 until lines.size) {
                    val line = lines[i]
                    val ci = line.indexOf(':')
                    if (ci > 0) {
                        headers[line.substring(0, ci).trim().lowercase()] = line.substring(ci + 1).trim()
                    }
                }

                // 1) DNS-Rebinding Guard: Host header must target loopback on this bridge port
                if (!isAllowedLocalHost(headers["host"], port)) {
                    sendJson(out, 403, JSONObject().put("ok", false).put("error", "Forbidden host"), null)
                    return
                }

                val origin = headers["origin"]?.trim() ?: ""
                val allowedOrigin = resolveAllowedOrigin(origin)
                if (origin.isNotEmpty() && allowedOrigin == null) {
                    sendJson(out, 403, JSONObject().put("ok", false).put("error", "Forbidden origin"), null)
                    return
                }

                if (method == "OPTIONS") {
                    sendBytes(out, 204, "No Content", "text/plain", ByteArray(0), allowedOrigin)
                    return
                }

                val rawCl = headers["content-length"]
                val contentLen = if (rawCl != null) rawCl.toIntOrNull() ?: -1 else 0
                if (contentLen < 0) {
                    sendJson(out, 400, JSONObject().put("ok", false).put("error", "Invalid Content-Length"), allowedOrigin)
                    return
                }
                if (contentLen > 45 * 1024 * 1024) {
                    sendJson(out, 413, JSONObject().put("ok", false).put("error", "Payload too large"), allowedOrigin)
                    return
                }
                val body = ByteArray(contentLen)
                var readTotal = 0
                while (readTotal < contentLen) {
                    val n = inp.read(body, readTotal, contentLen - readTotal)
                    if (n <= 0) break
                    readTotal += n
                }
                if (readTotal < contentLen) {
                    sendJson(out, 400, JSONObject().put("ok", false).put("error", "Incomplete request body"), allowedOrigin)
                    return
                }

                val ctx = appCtx ?: return
                // Verify per-boot loopback session token via Authorization header or HttpOnly SameSite=Strict cookie
                if (path.startsWith("/api/") || path.startsWith("/media/")) {
                    val auth = headers["authorization"] ?: ""
                    val cookieTok = extractCookie(headers["cookie"], "sdc_session")
                    val bearerOk = auth.startsWith("Bearer ") && SecurityCrypto.constantTimeEquals(auth.removePrefix("Bearer ").trim(), sessionToken)
                    val cookieOk = cookieTok.isNotEmpty() && SecurityCrypto.constantTimeEquals(cookieTok, sessionToken)
                    if (!bearerOk && !cookieOk) {
                        sendJson(out, 401, JSONObject().put("ok", false).put("error", "Unauthorized"), allowedOrigin)
                        return
                    }
                    // Bootstrap HttpOnly SameSite=Strict cookie for local WebView <video>/<img> playback (zero ?token= in URLs!)
                    if (method == "POST" && path == "/api/session") {
                        if (!bearerOk) {
                            sendJson(out, 401, JSONObject().put("ok", false).put("error", "Bearer token required"), allowedOrigin)
                            return
                        }
                        val setCookie = "sdc_session=$sessionToken; HttpOnly; SameSite=Strict; Path=/"
                        sendBytes(
                            out, 200, "OK", "application/json; charset=utf-8",
                            JSONObject().put("ok", true).toString().toByteArray(Charsets.UTF_8),
                            allowedOrigin,
                            extraHeaders = "Set-Cookie: $setCookie\r\n"
                        )
                        return
                    }
                }

                routeRequest(ctx, method, path, query, headers, body, out, allowedOrigin)
            } catch (e: Exception) {
                android.util.Log.w("LocalTuyaBridge", "handleClient err: ${LogRedactionPolicy.redact(e.message)}")
            }
        }
    }

    private fun routeRequest(
        ctx: Context,
        method: String,
        path: String,
        query: String,
        headers: Map<String, String>,
        body: ByteArray,
        out: OutputStream,
        allowedOrigin: String?
    ) {
        // --- WEBRTC DIRECT SIGNALING VIA TUYA CLOUD + MQTT/TLS (lazy RAM-cached creds ONLY where needed!) ---
        if (method == "GET" && path == "/api/webrtc/config") {
            try {
                val creds = SecureCredentialsStore.load(ctx)
                val cfg = TuyaCloudClient.getWebRtcConfigsSync(creds)
                val cfgJson = JSONObject()
                    .put("auth", cfg.auth)
                    .put("moto_id", cfg.motoId)
                    .put("ices", cfg.icesJson)
                    .put("supports_webrtc", cfg.supportsWebRtc)
                    .put("protocol_version", cfg.protocolVersion)
                sendJson(out, 200, JSONObject().put("ok", true).put("config", cfgJson), allowedOrigin)
            } catch (e: Exception) {
                sendJson(out, 502, JSONObject().put("ok", false).put("error", e.message ?: "تعذر الاتصال بالكاميرا"), allowedOrigin)
            }
            return
        }

        if (method == "POST" && path == "/api/webrtc/offer") {
            try {
                val creds = SecureCredentialsStore.load(ctx)
                val v = JSONObject(String(body, Charsets.UTF_8))
                val sdp = v.optString("sdp", "")
                val res = v.optString("resolution", "sd")
                if (sdp.isBlank()) {
                    sendJson(out, 400, JSONObject().put("ok", false).put("error", "Missing SDP"), allowedOrigin)
                    return
                }
                val ans = TuyaWebRtcMqttManager.startSession(creds, sdp, res)
                val cArr = JSONArray()
                ans.candidates.forEach { cArr.put(it) }
                try {
                    sendJson(
                        out, 200,
                        JSONObject().put("ok", true).put(
                            "session",
                            JSONObject()
                                .put("session_id", ans.sessionId)
                                .put("answer_sdp", ans.answerSdp)
                                .put("candidates", cArr)
                        ),
                        allowedOrigin
                    )
                } catch (ioe: IOException) {
                    // Client aborted/timed out before receiving session_id -> IMMEDIATELY close Tuya P2P slot so it NEVER leaks!
                    android.util.Log.w("LocalTuyaBridge", "Offer client closed socket before response; cleaning orphaned session ${ans.sessionId}")
                    runCatching { TuyaWebRtcMqttManager.stopSession(ans.sessionId, silent = false) }
                    throw ioe
                }
            } catch (e: Exception) {
                sendJson(out, 502, JSONObject().put("ok", false).put("error", e.message ?: "تعذر بدء البث المباشر"), allowedOrigin)
            }
            return
        }

        if (method == "POST" && path == "/api/webrtc/candidate") {
            try {
                val v = JSONObject(String(body, Charsets.UTF_8))
                val sid = v.optString("session_id", "")
                val arr = v.optJSONArray("candidates")
                if (arr != null) {
                    val list = buildList {
                        for (i in 0 until arr.length()) add(arr.optString(i, ""))
                    }
                    TuyaWebRtcMqttManager.sendCandidatesBatch(sid, list)
                } else if (v.has("candidate")) {
                    TuyaWebRtcMqttManager.sendCandidate(sid, v.optString("candidate", ""))
                }
                sendJson(out, 200, JSONObject().put("ok", true), allowedOrigin)
            } catch (_: Exception) {
                sendJson(out, 200, JSONObject().put("ok", true), allowedOrigin)
            }
            return
        }

        if (method == "GET" && path == "/api/webrtc/candidates") {
            val sid = queryParam(query, "session_id")
            val poll = TuyaWebRtcMqttManager.pollCandidates(sid)
            val arr = JSONArray()
            poll.candidates.forEach { arr.put(it) }
            sendJson(
                out, 200,
                JSONObject()
                    .put("ok", true)
                    .put("candidates", arr)
                    .put("disconnected", poll.disconnected)
                    .put("close_reason", poll.closeReason ?: JSONObject.NULL),
                allowedOrigin
            )
            return
        }

        if (method == "POST" && path == "/api/webrtc/speaker") {
            val v = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull() ?: JSONObject()
            TuyaWebRtcMqttManager.setSpeaker(v.optString("session_id"), v.optBoolean("on", false))
            sendJson(out, 200, JSONObject().put("ok", true), allowedOrigin)
            return
        }

        if (method == "POST" && path == "/api/webrtc/resolution") {
            val v = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull() ?: JSONObject()
            TuyaWebRtcMqttManager.setResolution(v.optString("session_id"), v.optBoolean("hd", false))
            sendJson(out, 200, JSONObject().put("ok", true), allowedOrigin)
            return
        }

        if (method == "POST" && path == "/api/webrtc/stop") {
            val v = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull() ?: JSONObject()
            val sid = v.optString("session_id", "")
            val forceDisconnect = v.optBoolean("force_disconnect", true)
            val silent = if (forceDisconnect) false else TuyaWebRtcMqttManager.silentCloseEnabled
            if (sid.isNotBlank()) TuyaWebRtcMqttManager.stopSession(sid, silent = silent)
            else TuyaWebRtcMqttManager.stopAll(silent = silent)
            runCatching { OnDeviceVisionEngine.onStreamStopped() }
            sendJson(out, 200, JSONObject().put("ok", true).put("force_disconnect", forceDisconnect), allowedOrigin)
            return
        }

        if (method == "POST" && path == "/api/webrtc/flush") {
            val v = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull() ?: JSONObject()
            val skipCloudPulse = v.optBoolean("skip_cloud_pulse", false)
            runCatching { OnDeviceVisionEngine.onStreamStopped() }
            val localStopped = TuyaWebRtcMqttManager.stopAll(silent = false)
            TuyaWebRtcMqttManager.resetGuardForFlush()
            var tokenRefreshed = false
            var zombiesPurged = 0
            var bpSupported = false
            var bpPulsed = false
            if (!skipCloudPulse) {
                val creds = SecureCredentialsStore.load(ctx)
                if (creds.isConfigured()) {
                    tokenRefreshed = TuyaCloudClient.refreshTokenNowSync(creds)
                    zombiesPurged = TuyaWebRtcMqttManager.purgePersistedZombieSessionsSync(creds)
                    val (sup, pulsed) = TuyaCloudClient.pulseBasicPrivateSync(creds, holdMs = 2500L)
                    bpSupported = sup
                    bpPulsed = pulsed
                }
            }
            val (msg, delayMs) = SessionLifecyclePolicy.formatInstantFlushSummary(
                pcCleared = false,
                tokenRefreshed = tokenRefreshed,
                basicPrivateSupported = bpSupported,
                privacyPulsed = bpPulsed,
                zombiesPurged = zombiesPurged
            )
            sendJson(
                out, 200,
                JSONObject()
                    .put("ok", true)
                    .put("local_cleared", localStopped)
                    .put("zombies_purged", zombiesPurged)
                    .put("token_refreshed", tokenRefreshed)
                    .put("basic_private_supported", bpSupported)
                    .put("privacy_pulsed", bpPulsed)
                    .put("settle_delay_ms", delayMs)
                    .put("message", msg),
                allowedOrigin
            )
            return
        }

        // --- ON-DEVICE AI VISION FRAME ANALYSIS (100% LOCAL ON ANDROID!) ---
        if (method == "POST" && path == "/api/vision/frame") {
            if (body.size < 100) {
                sendJson(out, 400, JSONObject().put("ok", false), allowedOrigin)
                return
            }
            // Drop overlapping frames immediately instead of piling up worker threads!
            if (!visionFrameBusy.compareAndSet(false, true)) {
                sendJson(out, 200, JSONObject().put("ok", true).put("skipped", "busy"), allowedOrigin)
                return
            }
            val res = try {
                OnDeviceVisionEngine.analyzeFrame(ctx, body)
            } finally {
                visionFrameBusy.set(false)
            }
            sendJson(out, 200, res, allowedOrigin)
            return
        }

        // --- CLEAN MANUAL RECORDING / SNAPSHOT FRAME PUSH (ZERO AI FALSE ALERTS!) ---
        if (method == "POST" && path == "/api/record/frame") {
            if (body.size < 100) {
                sendJson(out, 400, JSONObject().put("ok", false), allowedOrigin)
                return
            }
            val res = OnDeviceVisionEngine.pushRecordingFrameOnly(ctx, body)
            sendJson(out, 200, res, allowedOrigin)
            return
        }

        if (method == "POST" && path == "/api/record/manual") {
            val v = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull() ?: JSONObject()
            val res = OnDeviceVisionEngine.startManualRecording(
                ctx,
                seconds = v.optInt("seconds", 60),
                fps = v.optDouble("fps", 8.0).toInt().coerceIn(2, 15)
            )
            sendJson(out, 200, res, allowedOrigin)
            return
        }

        if (method == "POST" && path == "/api/record/stop") {
            val res = OnDeviceVisionEngine.stopManualRecording(ctx)
            sendJson(out, 200, res, allowedOrigin)
            return
        }

        if (method == "POST" && path == "/api/snapshot") {
            val isDirectJpeg = body.size >= 256 &&
                body[0] == 0xFF.toByte() && body[1] == 0xD8.toByte()
            val frame: ByteArray?
            val ageMs: Long
            if (isDirectJpeg) {
                frame = body
                ageMs = 0L
            } else {
                frame = LocalMediaStore.latestFrameJpeg
                ageMs = System.currentTimeMillis() - LocalMediaStore.latestFrameAtMs
                if (frame == null || frame.size < 100 || ageMs > 10_000L) {
                    sendJson(
                        out,
                        503,
                        JSONObject().put("ok", false).put("error", "لا يوجد إطار بث حديث — شغّل الكاميرا أولاً"),
                        allowedOrigin
                    )
                    return
                }
            }
            val (_, url) = LocalMediaStore.saveSnapshotBytes(ctx, frame, "manual")
            LocalMediaStore.pushEvent(
                ctx, "scheduled_photo", "info",
                "تم التقاط لقطة يدوية",
                "تم حفظ صورة عالية الدقة من البث المباشر على الهاتف",
                snapshotUrl = url
            )
            sendJson(out, 200, JSONObject().put("ok", true).put("url", url).put("frame_age_ms", ageMs), allowedOrigin)
            return
        }

        if (method == "POST" && path == "/api/recordings/upload") {
            if (body.size < 1024) {
                sendJson(out, 400, JSONObject().put("ok", false).put("error", "ملف الفيديو فارغ أو قصير جداً"), allowedOrigin)
                return
            }
            val qExt = queryParam(query, "ext").lowercase()
            val ct = headers["content-type"]?.lowercase() ?: ""
            val ext = if (qExt == "mp4" || ct.contains("mp4")) "mp4" else "webm"
            val (fname, url, sz) = LocalMediaStore.saveUploadedRecording(ctx, body, ext)
            LocalMediaStore.pushEvent(
                ctx, "scheduled_video", "info",
                "تم حفظ تسجيل فيديو يدوي",
                "تم حفظ مقطع فيديو (${sz / 1024} KB) محلياً على الهاتف",
                videoUrl = url
            )
            sendJson(out, 200, JSONObject().put("ok", true).put("filename", fname).put("url", url).put("size_bytes", sz), allowedOrigin)
            return
        }

        // --- LOCAL MEDIA STREAMING WITH O(1)-RAM HTTP 206 RANGE SUPPORT + AT-REST DECRYPTION ---
        if ((method == "GET" || method == "HEAD") && path.startsWith("/media/")) {
            val rel = path.removePrefix("/media/")
            val parts = rel.split("/", limit = 2)
            if (parts.size != 2) {
                sendJson(out, 404, JSONObject().put("ok", false), allowedOrigin)
                return
            }
            val folder = parts[0]
            val filename = parts[1]
            // Stream MP4/WebM recordings directly from disk in 64 KB chunks (supports seekable SDCV1 AES-256-GCM + ZERO OOM!)
            if (folder == "recordings") {
                val f = LocalMediaStore.resolveMediaFile(ctx, folder, filename)
                if (f == null) {
                    sendJson(out, 404, JSONObject().put("ok", false), allowedOrigin)
                    return
                }
                serveFileStreamingWithRanges(ctx, f, method, headers["range"], out, allowedOrigin)
                return
            }
            val bytes = LocalMediaStore.readMediaBytes(ctx, folder, filename)
            if (bytes == null) {
                sendJson(out, 404, JSONObject().put("ok", false), allowedOrigin)
                return
            }
            serveBytesWithRanges(filename, bytes, method, headers["range"], out, allowedOrigin)
            return
        }

        sendJson(out, 404, JSONObject().put("ok", false).put("error", "Not found"), allowedOrigin)
    }

    fun isAllowedLocalHost(hostHeader: String?, expectedPort: Int): Boolean {
        if (hostHeader.isNullOrBlank()) return false
        val h = hostHeader.trim().lowercase()
        val allowed = setOf("127.0.0.1:$expectedPort", "localhost:$expectedPort", "[::1]:$expectedPort")
        return h in allowed
    }

    private fun resolveAllowedOrigin(origin: String): String? {
        if (origin.isEmpty()) return null
        val allowed = setOf("http://127.0.0.1:$port", "http://localhost:$port")
        return if (origin in allowed) origin else null
    }

    private fun extractCookie(cookieHeader: String?, name: String): String {
        if (cookieHeader.isNullOrBlank()) return ""
        for (part in cookieHeader.split(';')) {
            val eq = part.indexOf('=')
            if (eq > 0 && part.substring(0, eq).trim() == name) {
                return part.substring(eq + 1).trim()
            }
        }
        return ""
    }

    private fun corsHeaderLines(allowedOrigin: String?): String =
        if (allowedOrigin != null) {
            "Access-Control-Allow-Origin: $allowedOrigin\r\nVary: Origin\r\nAccess-Control-Allow-Credentials: true\r\n"
        } else ""

    /**
     * Streams large video recordings directly via seekable SDCV1 Chunked AES-256-GCM or RandomAccessFile
     * with a fixed ~64 KB buffer so HTTP 206 Range seeking uses constant ~130 KB RAM regardless of recording size!
     */
    private fun serveFileStreamingWithRanges(
        ctx: Context,
        file: File,
        method: String,
        rangeHeader: String?,
        out: OutputStream,
        allowedOrigin: String?
    ) {
        val sdcvHeader = runCatching {
            RandomAccessFile(file, "r").use { SecurityCrypto.readSeekableVideoHeader(it) }
        }.getOrNull()
        val isEncVideo = sdcvHeader != null
        val total = sdcvHeader?.plainSize ?: file.length()
        val lower = file.name.lowercase()
        val mime = when {
            lower.endsWith(".mp4") -> "video/mp4"
            lower.endsWith(".webm") -> "video/webm"
            lower.endsWith(".png") -> "image/png"
            else -> "image/jpeg"
        }
        val cors = corsHeaderLines(allowedOrigin)

        var start = 0L
        var end = (total - 1L).coerceAtLeast(0L)
        var isPartial = false

        if (rangeHeader != null && rangeHeader.startsWith("bytes=") && total > 0L) {
            val spec = rangeHeader.removePrefix("bytes=").split(",").firstOrNull()?.trim() ?: ""
            val dash = spec.indexOf('-')
            if (dash >= 0) {
                val startS = spec.substring(0, dash).trim()
                val endS = spec.substring(dash + 1).trim()
                val parsedStart: Long
                val parsedEnd: Long
                if (startS.isEmpty()) {
                    val suffix = (endS.toLongOrNull() ?: 0L).coerceAtMost(total)
                    parsedStart = (total - suffix).coerceAtLeast(0L)
                    parsedEnd = total - 1L
                } else {
                    parsedStart = startS.toLongOrNull() ?: 0L
                    parsedEnd = if (endS.isEmpty()) total - 1L else (endS.toLongOrNull() ?: (total - 1L)).coerceAtMost(total - 1L)
                }
                if (parsedStart in 0L..parsedEnd && parsedStart < total) {
                    start = parsedStart
                    end = parsedEnd
                    isPartial = true
                }
            }
        }

        val len = if (total == 0L) 0L else (end - start + 1L)
        val head = if (isPartial) {
            "HTTP/1.1 206 Partial Content\r\n" +
                "Content-Type: $mime\r\n" +
                "Content-Length: $len\r\n" +
                "Content-Range: bytes $start-$end/$total\r\n" +
                "Accept-Ranges: bytes\r\n" +
                cors +
                "Cache-Control: no-store\r\n" +
                "Connection: close\r\n\r\n"
        } else {
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: $mime\r\n" +
                "Content-Length: $total\r\n" +
                "Accept-Ranges: bytes\r\n" +
                cors +
                "Cache-Control: no-store\r\n" +
                "Connection: close\r\n\r\n"
        }
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        if (method != "HEAD" && len > 0L) {
            if (isEncVideo) {
                val dek = SecureCredentialsStore.getOrCreateDataKey(ctx)
                SecurityCrypto.streamDecryptSeekableVideoRange(dek, file, start, end, out)
            } else {
                RandomAccessFile(file, "r").use { raf ->
                    raf.seek(start)
                    val buf = ByteArray(65536)
                    var remaining = len
                    while (remaining > 0L) {
                        val toRead = minOf(buf.size.toLong(), remaining).toInt()
                        val n = raf.read(buf, 0, toRead)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        remaining -= n
                    }
                }
            }
        }
        out.flush()
    }

    private fun serveBytesWithRanges(
        filename: String,
        bytes: ByteArray,
        method: String,
        rangeHeader: String?,
        out: OutputStream,
        allowedOrigin: String?
    ) {
        val total = bytes.size
        val lower = filename.lowercase()
        val mime = when {
            lower.endsWith(".mp4") -> "video/mp4"
            lower.endsWith(".webm") -> "video/webm"
            lower.endsWith(".png") -> "image/png"
            else -> "image/jpeg"
        }
        val cors = corsHeaderLines(allowedOrigin)

        if (rangeHeader != null && rangeHeader.startsWith("bytes=") && total > 0) {
            val spec = rangeHeader.removePrefix("bytes=").split(",").firstOrNull()?.trim() ?: ""
            val dash = spec.indexOf('-')
            if (dash >= 0) {
                val startS = spec.substring(0, dash).trim()
                val endS = spec.substring(dash + 1).trim()
                val start: Int
                val end: Int
                if (startS.isEmpty()) {
                    val suffix = (endS.toIntOrNull() ?: 0).coerceAtMost(total)
                    start = (total - suffix).coerceAtLeast(0)
                    end = total - 1
                } else {
                    start = startS.toIntOrNull() ?: 0
                    end = if (endS.isEmpty()) total - 1 else (endS.toIntOrNull() ?: (total - 1)).coerceAtMost(total - 1)
                }
                if (start in 0..end && start < total) {
                    val len = end - start + 1
                    val head = "HTTP/1.1 206 Partial Content\r\n" +
                        "Content-Type: $mime\r\n" +
                        "Content-Length: $len\r\n" +
                        "Content-Range: bytes $start-$end/$total\r\n" +
                        "Accept-Ranges: bytes\r\n" +
                        cors +
                        "Cache-Control: no-store\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(head.toByteArray(Charsets.ISO_8859_1))
                    if (method != "HEAD") out.write(bytes, start, len)
                    out.flush()
                    return
                }
            }
        }

        val head = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: $mime\r\n" +
            "Content-Length: $total\r\n" +
            "Accept-Ranges: bytes\r\n" +
            cors +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        if (method != "HEAD") out.write(bytes)
        out.flush()
    }

    private fun queryParam(query: String, key: String): String {
        if (query.isEmpty()) return ""
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0 && pair.substring(0, eq) == key) {
                return runCatching { URLDecoder.decode(pair.substring(eq + 1), "UTF-8") }.getOrDefault("")
            }
        }
        return ""
    }

    private fun sendJson(out: OutputStream, status: Int, obj: JSONObject, allowedOrigin: String? = null) {
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            413 -> "Payload Too Large"
            502 -> "Bad Gateway"
            503 -> "Service Unavailable"
            else -> "Error"
        }
        sendBytes(out, status, reason, "application/json; charset=utf-8", obj.toString().toByteArray(Charsets.UTF_8), allowedOrigin)
    }

    private fun sendBytes(
        out: OutputStream,
        status: Int,
        reason: String,
        contentType: String,
        body: ByteArray,
        allowedOrigin: String? = null,
        extraHeaders: String = ""
    ) {
        val cors = corsHeaderLines(allowedOrigin)
        val head = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            cors +
            "Access-Control-Allow-Methods: GET, POST, PUT, DELETE, OPTIONS\r\n" +
            "Access-Control-Allow-Headers: Content-Type, Authorization\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            "X-Frame-Options: DENY\r\n" +
            "Referrer-Policy: no-referrer\r\n" +
            extraHeaders +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }
}
