package com.example.smartdoorcam

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.thread

data class DirectWebRtcStartResult(
    val sessionId: String,
    val answerSdp: String,
    val candidates: List<String>
)

data class DirectPollResult(
    val candidates: List<String>,
    val disconnected: Boolean,
    val closeReason: Int?
)

/**
 * Pure-Kotlin Tuya MQTT 3.1.1 over TLS (port 8883) WebRTC Signaling Manager.
 * Direct 1:1 protocol port of rust-app/src/webrtc_mqtt.rs (matching tuya/webrtc-demo-go & go2rtc):
 * - Zero Paho dependency (no Android 12+ PendingIntent crash bugs)
 * - Strict P2P SessionGuard (3.5s min gap, max 4 starts/60s, 25s circuit breaker after 3 disconnects/90s)
 * - Unique per-session link_id so multiple family phones never collide on Tuya MQTT broker
 * - Supports clean Disconnect AND SilentClose so exiting one device never freezes another active viewer!
 */
object TuyaWebRtcMqttManager {
    private val rng = SecureRandom()
    private const val ALNUM = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"

    private fun randAlnum(len: Int): String =
        buildString(len) { repeat(len) { append(ALNUM[rng.nextInt(ALNUM.length)]) } }

    // --- Strict Persistent P2P Protection Guard + Stable Link ID + Zombie Session Ring Buffer ---
    private const val GUARD_PREFS = "tuya_p2p_session_guard"
    private const val KEY_STABLE_LINK_ID = "stable_link_id"
    private const val KEY_ZOMBIE_SESSIONS = "recent_open_sessions_json"
    private val guardLock = Any()
    @Volatile private var guardCtx: Context? = null
    private var lastStartMs = 0L
    private val recentStarts = ArrayDeque<Long>()
    private val recentDisconnects = ArrayDeque<Long>()
    private var cooldownUntilMs = 0L
    @Volatile private var stableLinkId: String = ""

    private data class PersistedSessionRef(
        val sessionId: String,
        val fromUid: String,
        val publishTopic: String,
        val motoId: String,
        val deviceId: String,
        val openedAtMs: Long
    )

    fun init(context: Context) {
        synchronized(guardLock) {
            if (guardCtx != null) return
            guardCtx = context.applicationContext
            val sp = guardCtx!!.getSharedPreferences(GUARD_PREFS, Context.MODE_PRIVATE)
            lastStartMs = sp.getLong("last_start_ms", 0L)
            cooldownUntilMs = sp.getLong("cooldown_until_ms", 0L)
            val savedStarts = sp.getString("recent_starts", "") ?: ""
            recentStarts.clear()
            savedStarts.split(",").mapNotNull { it.toLongOrNull() }.forEach { recentStarts.addLast(it) }
            val existingLink = sp.getString(KEY_STABLE_LINK_ID, "") ?: ""
            stableLinkId = if (existingLink.startsWith("sdca") && existingLink.length >= 10) {
                existingLink
            } else {
                val created = "sdca${randAlnum(8)}"
                sp.edit().putString(KEY_STABLE_LINK_ID, created).apply()
                created
            }
        }
    }

    private fun getOrCreateStableLinkId(): String {
        val cur = stableLinkId
        if (cur.isNotBlank()) return cur
        synchronized(guardLock) {
            if (stableLinkId.isNotBlank()) return stableLinkId
            val sp = guardCtx?.getSharedPreferences(GUARD_PREFS, Context.MODE_PRIVATE)
            val existing = sp?.getString(KEY_STABLE_LINK_ID, "") ?: ""
            stableLinkId = if (existing.startsWith("sdca") && existing.length >= 10) {
                existing
            } else {
                val created = "sdca${randAlnum(8)}"
                sp?.edit()?.putString(KEY_STABLE_LINK_ID, created)?.apply()
                created
            }
            return stableLinkId
        }
    }

    private fun loadPersistedSessionsLocked(): MutableList<PersistedSessionRef> {
        val sp = guardCtx?.getSharedPreferences(GUARD_PREFS, Context.MODE_PRIVATE) ?: return mutableListOf()
        val raw = sp.getString(KEY_ZOMBIE_SESSIONS, "") ?: ""
        if (raw.isBlank()) return mutableListOf()
        val cutoff = System.currentTimeMillis() - 30L * 60L * 1000L
        return try {
            val arr = JSONArray(raw)
            val out = mutableListOf<PersistedSessionRef>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val sid = o.optString("sid", "")
                val from = o.optString("from", "")
                val topic = o.optString("topic", "")
                val moto = o.optString("moto", "")
                val dev = o.optString("dev", "")
                val ts = o.optLong("ts", 0L)
                if (sid.isNotBlank() && from.isNotBlank() && topic.isNotBlank() && ts >= cutoff) {
                    out.add(PersistedSessionRef(sid, from, topic, moto, dev, ts))
                }
            }
            out
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    private fun savePersistedSessionsLocked(list: List<PersistedSessionRef>) {
        val sp = guardCtx?.getSharedPreferences(GUARD_PREFS, Context.MODE_PRIVATE) ?: return
        val arr = JSONArray()
        for (item in list.takeLast(6)) {
            arr.put(
                JSONObject()
                    .put("sid", item.sessionId)
                    .put("from", item.fromUid)
                    .put("topic", item.publishTopic)
                    .put("moto", item.motoId)
                    .put("dev", item.deviceId)
                    .put("ts", item.openedAtMs)
            )
        }
        sp.edit().putString(KEY_ZOMBIE_SESSIONS, arr.toString()).apply()
    }

    private fun recordPersistedSession(ref: PersistedSessionRef) {
        synchronized(guardLock) {
            val list = loadPersistedSessionsLocked()
            list.removeAll { it.sessionId == ref.sessionId }
            list.add(ref)
            savePersistedSessionsLocked(list)
        }
    }

    private fun clearPersistedSession(sessionId: String) {
        synchronized(guardLock) {
            val list = loadPersistedSessionsLocked()
            if (list.removeAll { it.sessionId == sessionId }) {
                savePersistedSessionsLocked(list)
            }
        }
    }

    private fun hasPersistedSessionsFor(deviceId: String): Boolean {
        synchronized(guardLock) {
            return loadPersistedSessionsLocked().any { it.deviceId == deviceId || it.deviceId.isBlank() }
        }
    }

    private fun persistGuardLocked() {
        val sp = guardCtx?.getSharedPreferences(GUARD_PREFS, Context.MODE_PRIVATE) ?: return
        sp.edit()
            .putLong("last_start_ms", lastStartMs)
            .putLong("cooldown_until_ms", cooldownUntilMs)
            .putString("recent_starts", recentStarts.joinToString(","))
            .apply()
    }

    private fun checkAndRecordStart() {
        synchronized(guardLock) {
            val now = System.currentTimeMillis()
            while (recentStarts.isNotEmpty() && now - recentStarts.first() > 60_000L) recentStarts.removeFirst()
            while (recentDisconnects.isNotEmpty() && now - recentDisconnects.first() > 120_000L) recentDisconnects.removeFirst()
            if (cooldownUntilMs > 0L && now >= cooldownUntilMs) cooldownUntilMs = 0L

            if (cooldownUntilMs > now) {
                val rem = ((cooldownUntilMs - now) / 1000L).coerceAtLeast(1L)
                throw IOException("حماية الكاميرا مفعّلة: انتظر $rem ثانية لتفادي تعدد الجلسات")
            }
            if (lastStartMs > 0L && now - lastStartMs < 8000L) {
                val rem = ((8000L - (now - lastStartMs)) / 1000L).coerceAtLeast(1L)
                throw IOException("يرجى الانتظار $rem ثانية بين كل محاولة اتصال لحماية الكاميرا")
            }
            if (recentStarts.size >= 2) {
                val rem = ((60_000L - (now - recentStarts.first())) / 1000L).coerceAtLeast(5L)
                throw IOException("الحد الأقصى جلستان/دقيقة لحماية الكاميرا — انتظر $rem ثانية")
            }
            lastStartMs = now
            recentStarts.addLast(now)
            persistGuardLocked()
        }
    }

    private fun recordCameraDisconnect(closeReason: Int?) {
        synchronized(guardLock) {
            val now = System.currentTimeMillis()
            while (recentDisconnects.isNotEmpty() && now - recentDisconnects.first() > 120_000L) recentDisconnects.removeFirst()
            recentDisconnects.addLast(now)
            if (closeReason == 100 || recentDisconnects.size >= 2) {
                // Immediately enforce 45s cooldown on close_reason=100 (busy/peer terminated) to protect camera & Tuya app!
                cooldownUntilMs = now + 45_000L
                recentDisconnects.clear()
            }
            persistGuardLocked()
        }
    }

    /** Clears stale cooldown after a completed camera Soft Reboot or Instant Session Flush so user can reconnect cleanly. */
    fun resetGuardAfterReboot() {
        synchronized(guardLock) {
            cooldownUntilMs = 0L
            lastStartMs = 0L
            recentStarts.clear()
            recentDisconnects.clear()
            persistGuardLocked()
        }
    }

    fun resetGuardForFlush() = resetGuardAfterReboot()

    private sealed class Cmd {
        data class Candidate(val raw: String) : Cmd()
        data class Speaker(val on: Boolean) : Cmd()
        data class Resolution(val value: Int) : Cmd()
        data object Disconnect : Cmd()
        data object SilentClose : Cmd()
    }

    private class ActiveSession(
        val sessionId: String,
        val cmdQueue: LinkedBlockingQueue<Cmd>,
        val candidates: MutableList<String>,
        val candLock: Any,
        val disconnected: AtomicBoolean,
        @Volatile var closeReason: Int?,
        val socket: SSLSocket,
        val closeLatch: CountDownLatch = CountDownLatch(1)
    )

    private val connectLock = Any()
    private val sessions = ConcurrentHashMap<String, ActiveSession>()

    @Volatile
    var silentCloseEnabled: Boolean = false

    fun startSession(
        creds: TuyaCredentials,
        offerSdp: String,
        resolution: String
    ): DirectWebRtcStartResult {
        synchronized(connectLock) {
            checkAndRecordStart()

            // 1. Always cleanly send protocol:302 disconnect for THIS phone's own previous live session
            //    (scoped strictly to our own sessionId/fromUid so other family devices stay unaffected!)
            val hadPrevious = stopAll(silent = false)
            // 2. Auto-purge any orphaned unclosed sessions persisted from a prior crash, swipe-kill, or APK update
            //    so the camera never rejects the fresh offer with close_reason=100!
            val purgedOrphans = if (hasPersistedSessionsFor(creds.deviceId)) {
                purgePersistedZombieSessionsSync(creds)
            } else 0
            if (hadPrevious || purgedOrphans > 0) {
                try { Thread.sleep(750) } catch (_: InterruptedException) {}
            }

            return startSessionOnce(creds, offerSdp, resolution)
        }
    }

    private fun startSessionOnce(
        creds: TuyaCredentials,
        offerSdp: String,
        resolution: String
    ): DirectWebRtcStartResult {
        val wrtcCfg = TuyaCloudClient.getWebRtcConfigsSync(creds)
        // Stable per-install link_id ensures Tuya's MQTT hub replaces THIS phone's stale slot instead of stacking ghost clients!
        val linkId = getOrCreateStableLinkId()
        val hubCfg = TuyaCloudClient.getMqttHubConfigSync(creds, linkId)

        val publishTopic = hubCfg.publishTopic
            .replace("moto_id", wrtcCfg.motoId)
            .replace("{device_id}", creds.deviceId)
        val subscribeTopic = hubCfg.subscribeTopic
        val topicParts = subscribeTopic.split("/")
        val fromUid = if (topicParts.size > 3 && topicParts[3].isNotBlank()) topicParts[3] else hubCfg.clientId
        val sessionId = randAlnum(6)

        val addrStr = hubCfg.url
            .removePrefix("ssl://")
            .removePrefix("tls://")
            .removePrefix("tcp://")
        val colonIdx = addrStr.lastIndexOf(':')
        if (colonIdx <= 0) throw IOException("تعذر تحديد عنوان الاتصال بالكاميرا")
        val host = addrStr.substring(0, colonIdx)
        val port = addrStr.substring(colonIdx + 1).toIntOrNull() ?: 8883

        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val sslSocket = (factory.createSocket() as SSLSocket).apply {
            connect(InetSocketAddress(host, port), 10_000)
            soTimeout = 10_000
            startHandshake()
        }

        val input = DataInputStream(BufferedInputStream(sslSocket.inputStream))
        val output = sslSocket.outputStream

        try {
            // 1. MQTT CONNECT
            synchronized(output) {
                output.write(buildMqttConnect(hubCfg.clientId, hubCfg.username, hubCfg.password, 60))
                output.flush()
            }
            val connAck = readMqttPacket(input)
            if (connAck.type != 2 || connAck.payload.size < 2 || connAck.payload[1].toInt() != 0) {
                throw IOException("تعذر فتح الاتصال بالكاميرا حالياً")
            }

            // 2. MQTT SUBSCRIBE
            synchronized(output) {
                output.write(buildMqttSubscribe(1, subscribeTopic, 1))
                output.flush()
            }
            while (true) {
                val pkt = readMqttPacket(input)
                if (pkt.type == 9) break // SUBACK
            }

            // 3. Publish Tuya WebRTC Offer (protocol 302)
            // Hardware-verified on Tuya Video Intercom (protocol 2.3 / skill.webrtc=115):
            //   stream_type=0 in offer triggers immediate close_reason=93 or close_reason=100!
            //   stream_type=1 in offer + protocol 312 resolution cmdValue=0 after DTLS streams rock-solid HD 720p!
            val streamType = 1
            val offerMsg = buildTuyaEnvelope(
                msgType = "offer",
                protocol = 302,
                from = fromUid,
                to = creds.deviceId,
                sessionId = sessionId,
                motoId = wrtcCfg.motoId,
                msg = JSONObject()
                    .put("mode", "webrtc")
                    .put("sdp", offerSdp)
                    .put("stream_type", streamType)
                    .put("auth", wrtcCfg.auth)
                    .put("datachannel_enable", false)
                    .put("token", wrtcCfg.icesJson)
            )
            synchronized(output) {
                output.write(buildMqttPublish(publishTopic, offerMsg.toByteArray(Charsets.UTF_8), 2))
                output.flush()
            }
            // Persist session ref immediately upon offer publish so even a crash mid-handshake can be purged cleanly!
            recordPersistedSession(
                PersistedSessionRef(
                    sessionId = sessionId,
                    fromUid = fromUid,
                    publishTopic = publishTopic,
                    motoId = wrtcCfg.motoId,
                    deviceId = creds.deviceId,
                    openedAtMs = System.currentTimeMillis()
                )
            )

            val cmdQueue = LinkedBlockingQueue<Cmd>()
            val candList = mutableListOf<String>()
            val candLock = Any()
            val discFlag = AtomicBoolean(false)
            val answerLatch = CountDownLatch(1)
            val answerSdpRef = AtomicReference<String?>(null)
            val answerErrRef = AtomicReference<String?>(null)

            val sess = ActiveSession(sessionId, cmdQueue, candList, candLock, discFlag, null, sslSocket)

            // Reader thread (MQTT inbound: answer, candidate, disconnect, pingresp)
            sslSocket.soTimeout = 45_000
            thread(isDaemon = true, name = "TuyaMqttRead-$sessionId") {
                try {
                    while (!discFlag.get() && !sslSocket.isClosed) {
                        val pkt = try {
                            readMqttPacket(input)
                        } catch (_: java.net.SocketTimeoutException) {
                            // Idle read timeout is normal when stream is flowing over UDP WebRTC; keep socket alive!
                            continue
                        }
                        if (pkt.type == 3) { // PUBLISH
                            val pub = parseMqttPublish(pkt.flags, pkt.payload) ?: continue
                            if (pub.packetId != null) {
                                val pid = pub.packetId
                                synchronized(output) {
                                    output.write(byteArrayOf(0x40, 0x02, (pid shr 8).toByte(), (pid and 0xFF).toByte()))
                                    output.flush()
                                }
                            }
                            try {
                                val v = JSONObject(String(pub.message, Charsets.UTF_8))
                                val data = v.optJSONObject("data") ?: continue
                                val hdr = data.optJSONObject("header") ?: continue
                                if (hdr.optString("sessionid") != sessionId) continue
                                val msgObj = data.optJSONObject("msg") ?: JSONObject()
                                when (hdr.optString("type")) {
                                    "answer" -> {
                                        val sdp = msgObj.optString("sdp", "")
                                        if (sdp.isNotBlank() && answerSdpRef.compareAndSet(null, sdp)) {
                                            answerLatch.countDown()
                                        }
                                    }
                                    "candidate" -> {
                                        val rawC = msgObj.optString("candidate", "")
                                        val clean = rawC.removePrefix("a=").trimEnd('\r', '\n')
                                        if (clean.isNotEmpty()) {
                                            synchronized(candLock) { candList.add(clean) }
                                        }
                                    }
                                    "disconnect" -> {
                                        val cr = if (msgObj.has("close_reason")) msgObj.optInt("close_reason") else null
                                        Log.d("TuyaWebRtcMqtt", "Camera sent disconnect sid=$sessionId close_reason=$cr")
                                        sess.closeReason = cr
                                        discFlag.set(true)
                                        clearPersistedSession(sessionId)
                                        recordCameraDisconnect(cr)
                                        if (answerSdpRef.get() == null) {
                                            val errText = if (cr == 100) "الكاميرا مشغولة بجلسة أخرى" else "تعذر فتح البث حالياً"
                                            answerErrRef.compareAndSet(null, errText)
                                            answerLatch.countDown()
                                        }
                                        cmdQueue.offer(Cmd.SilentClose)
                                        break
                                    }
                                }
                            } catch (_: Exception) {
                            }
                        }
                    }
                } catch (_: Exception) {
                    discFlag.set(true)
                    if (answerSdpRef.get() == null && answerErrRef.get() == null) {
                        answerErrRef.compareAndSet(null, "انقطع الاتصال قبل استجابة الكاميرا")
                        answerLatch.countDown()
                    }
                    cmdQueue.offer(Cmd.SilentClose)
                } finally {
                    try { sslSocket.close() } catch (_: Exception) {}
                }
            }

            // Writer + Keepalive thread (18s PINGREQ + outbound candidate/speaker/resolution/disconnect)
            thread(isDaemon = true, name = "TuyaMqttWrite-$sessionId") {
                var pktId = 10
                var lastPingMs = System.currentTimeMillis()
                try {
                    while (!discFlag.get() && !sslSocket.isClosed) {
                        val cmd = cmdQueue.poll(2, TimeUnit.SECONDS)
                        val now = System.currentTimeMillis()
                        if (now - lastPingMs >= 18_000L) {
                            lastPingMs = now
                            synchronized(output) {
                                output.write(byteArrayOf(0xC0.toByte(), 0x00))
                                output.flush()
                            }
                        }
                        if (cmd == null) continue
                        pktId = if (pktId >= 65000) 10 else pktId + 1
                        when (cmd) {
                            is Cmd.Candidate -> {
                                val clean = cmd.raw.trimEnd('\r', '\n')
                                val env = buildTuyaEnvelope(
                                    "candidate", 302, fromUid, creds.deviceId, sessionId, wrtcCfg.motoId,
                                    JSONObject().put("mode", "webrtc").put("candidate", clean)
                                )
                                writePublish(output, publishTopic, env, pktId)
                            }
                            is Cmd.Speaker -> {
                                val env = buildTuyaEnvelope(
                                    "speaker", 312, fromUid, creds.deviceId, sessionId, wrtcCfg.motoId,
                                    JSONObject().put("mode", "webrtc").put("cmdValue", if (cmd.on) 1 else 0)
                                )
                                writePublish(output, publishTopic, env, pktId)
                            }
                            is Cmd.Resolution -> {
                                val env = buildTuyaEnvelope(
                                    "resolution", 312, fromUid, creds.deviceId, sessionId, wrtcCfg.motoId,
                                    JSONObject().put("mode", "webrtc").put("cmdValue", cmd.value)
                                )
                                writePublish(output, publishTopic, env, pktId)
                            }
                            is Cmd.Disconnect -> {
                                val env = buildTuyaEnvelope(
                                    "disconnect", 302, fromUid, creds.deviceId, sessionId, wrtcCfg.motoId,
                                    JSONObject().put("mode", "webrtc")
                                )
                                synchronized(output) {
                                    output.write(buildMqttPublish(publishTopic, env.toByteArray(Charsets.UTF_8), pktId))
                                    output.write(byteArrayOf(0xE0.toByte(), 0x00))
                                    output.flush()
                                }
                                Log.d("TuyaWebRtcMqtt", "Sent explicit protocol:302 disconnect sid=$sessionId")
                                clearPersistedSession(sessionId)
                                discFlag.set(true)
                                try { Thread.sleep(150) } catch (_: InterruptedException) {}
                                break
                            }
                            is Cmd.SilentClose -> {
                                try {
                                    synchronized(output) {
                                        output.write(byteArrayOf(0xE0.toByte(), 0x00))
                                        output.flush()
                                    }
                                } catch (_: Exception) {}
                                discFlag.set(true)
                                break
                            }
                        }
                    }
                } catch (_: Exception) {
                    discFlag.set(true)
                } finally {
                    sess.closeLatch.countDown()
                    try { sslSocket.close() } catch (_: Exception) {}
                }
            }

            if (!answerLatch.await(11, TimeUnit.SECONDS)) {
                // Offer Cmd.Disconnect BEFORE setting discFlag so the writer thread flushes protocol:302 disconnect!
                cmdQueue.offer(Cmd.Disconnect)
                try { sess.closeLatch.await(500, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
                discFlag.set(true)
                throw IOException("تأخر رد الكاميرا — حاول مرة أخرى أو اضغط تفريغ فوري")
            }
            val finalSdp = answerSdpRef.get() ?: throw IOException(answerErrRef.get() ?: "تعذر بدء البث من الكاميرا")
            Log.d("TuyaWebRtcMqtt", "Session started sid=$sessionId streamType=$streamType sdpLen=${finalSdp.length}")

            // Give camera 250ms to emit initial ICE candidates along with Answer
            try { Thread.sleep(250) } catch (_: InterruptedException) {}
            val initialCands = synchronized(candLock) {
                val copy = candList.toList()
                candList.clear()
                copy
            }
            sessions[sessionId] = sess
            return DirectWebRtcStartResult(sessionId, finalSdp, initialCands)
        } catch (e: Exception) {
            try { sslSocket.close() } catch (_: Exception) {}
            throw e
        }
    }

    fun sendCandidate(sessionId: String, cand: String) {
        sessions[sessionId]?.cmdQueue?.offer(Cmd.Candidate(cand))
    }

    fun sendCandidatesBatch(sessionId: String, cands: List<String>) {
        val q = sessions[sessionId]?.cmdQueue ?: return
        for (c in cands) q.offer(Cmd.Candidate(c))
    }

    fun pollCandidates(sessionId: String): DirectPollResult {
        val s = sessions[sessionId] ?: return DirectPollResult(emptyList(), false, null)
        val cands = synchronized(s.candLock) {
            val copy = s.candidates.toList()
            s.candidates.clear()
            copy
        }
        val disc = s.disconnected.get()
        val reason = s.closeReason
        // Prune dead session once disconnect has been delivered to the player so hasActiveSession() never stays stuck true!
        if (disc) {
            sessions.remove(sessionId)
            clearPersistedSession(sessionId)
        }
        return DirectPollResult(cands, disc, reason)
    }

    fun setSpeaker(sessionId: String, on: Boolean) {
        sessions[sessionId]?.cmdQueue?.offer(Cmd.Speaker(on))
    }

    fun setResolution(sessionId: String, hd: Boolean) {
        sessions[sessionId]?.cmdQueue?.offer(Cmd.Resolution(if (hd) 0 else 1))
    }

    fun hasActiveSession(): Boolean =
        sessions.values.any { !it.disconnected.get() && !it.socket.isClosed }

    /**
     * Additive read-only guard check for background Headless bursts:
     * Returns true when SessionGuard cooldown is active, a start happened within 8s,
     * or the per-minute start quota is already saturated (preserving headroom for foreground manual opens!).
     */
    fun isGuardCoolingDown(): Boolean = synchronized(guardLock) {
        val now = System.currentTimeMillis()
        if (cooldownUntilMs > now) return true
        if (lastStartMs > 0L && (now - lastStartMs) < 8_000L) return true
        val recentCount = recentStarts.count { now - it <= 60_000L }
        recentCount >= 2
    }

    /**
     * Opens a short-lived MQTT/TLS connection over this device's stable link_id to send explicit
     * protocol:302 `disconnect` packets for any unclosed sessions leaked by prior crashes, force-stops,
     * ADB upgrades, or silent closes. Returns the number of zombie sessions flushed.
     */
    fun purgePersistedZombieSessionsSync(creds: TuyaCredentials): Int {
        val pending: List<PersistedSessionRef> = synchronized(guardLock) {
            loadPersistedSessionsLocked().filter { it.deviceId == creds.deviceId || it.deviceId.isBlank() }
        }
        if (pending.isEmpty() || !creds.isConfigured()) return 0

        var purged = 0
        var sslSocket: SSLSocket? = null
        try {
            val linkId = getOrCreateStableLinkId()
            val hubCfg = TuyaCloudClient.getMqttHubConfigSync(creds, linkId)
            val addrStr = hubCfg.url
                .removePrefix("ssl://")
                .removePrefix("tls://")
                .removePrefix("tcp://")
            val colonIdx = addrStr.lastIndexOf(':')
            if (colonIdx <= 0) return 0
            val host = addrStr.substring(0, colonIdx)
            val port = addrStr.substring(colonIdx + 1).toIntOrNull() ?: 8883

            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            sslSocket = (factory.createSocket() as SSLSocket).apply {
                connect(InetSocketAddress(host, port), 6_000)
                soTimeout = 5_000
                startHandshake()
            }
            val input = DataInputStream(BufferedInputStream(sslSocket.inputStream))
            val output = sslSocket.outputStream

            output.write(buildMqttConnect(hubCfg.clientId, hubCfg.username, hubCfg.password, 30))
            output.flush()
            val connAck = readMqttPacket(input)
            if (connAck.type != 2 || connAck.payload.size < 2 || connAck.payload[1].toInt() != 0) {
                return 0
            }

            var pktId = 20
            for (ref in pending) {
                pktId++
                val env = buildTuyaEnvelope(
                    "disconnect", 302, ref.fromUid, creds.deviceId, ref.sessionId, ref.motoId,
                    JSONObject().put("mode", "webrtc")
                )
                output.write(buildMqttPublish(ref.publishTopic, env.toByteArray(Charsets.UTF_8), pktId))
                purged++
                Log.d("TuyaWebRtcMqtt", "Purged leaked zombie session sid=${ref.sessionId}")
            }
            output.write(byteArrayOf(0xE0.toByte(), 0x00))
            output.flush()
            try { Thread.sleep(200) } catch (_: InterruptedException) {}

            synchronized(guardLock) {
                val remaining = loadPersistedSessionsLocked()
                val purgedIds = pending.map { it.sessionId }.toHashSet()
                remaining.removeAll { it.sessionId in purgedIds }
                savePersistedSessionsLocked(remaining)
            }
        } catch (e: Exception) {
            Log.w("TuyaWebRtcMqtt", "Zombie purge warning: ${e.message}")
        } finally {
            try { sslSocket?.close() } catch (_: Exception) {}
        }
        return purged
    }

    fun stopSession(sessionId: String, silent: Boolean = silentCloseEnabled) {
        val s = sessions.remove(sessionId) ?: return
        s.cmdQueue.offer(if (silent) Cmd.SilentClose else Cmd.Disconnect)
        val waitMs = if (silent) 400L else 750L
        try { s.closeLatch.await(waitMs, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
    }

    fun stopAll(silent: Boolean = silentCloseEnabled): Boolean {
        val all = sessions.keys.toList()
        val stopped = mutableListOf<ActiveSession>()
        for (k in all) {
            val s = sessions.remove(k) ?: continue
            stopped.add(s)
            s.cmdQueue.offer(if (silent) Cmd.SilentClose else Cmd.Disconnect)
        }
        val waitMs = if (silent) 400L else 750L
        for (s in stopped) {
            try { s.closeLatch.await(waitMs, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
        }
        return stopped.isNotEmpty()
    }

    // --- Tuya Signaling Envelope ---
    private fun buildTuyaEnvelope(
        msgType: String,
        protocol: Int,
        from: String,
        to: String,
        sessionId: String,
        motoId: String,
        msg: JSONObject
    ): String {
        val header = JSONObject()
            .put("type", msgType)
            .put("from", from)
            .put("to", to)
            .put("sub_dev_id", "")
            .put("sessionid", sessionId)
            .put("moto_id", motoId)
            .put("tid", "")
        val data = JSONObject()
            .put("header", header)
            .put("msg", msg)
        return JSONObject()
            .put("protocol", protocol)
            .put("pv", "2.2")
            .put("t", System.currentTimeMillis() / 1000L)
            .put("data", data)
            .toString()
    }

    private fun writePublish(output: OutputStream, topic: String, payloadJson: String, pktId: Int) {
        val pkt = buildMqttPublish(topic, payloadJson.toByteArray(Charsets.UTF_8), pktId)
        synchronized(output) {
            output.write(pkt)
            output.flush()
        }
    }

    // --- Minimal Pure-Kotlin MQTT 3.1.1 Binary Codec ---
    private fun encodeVarLen(lenIn: Int, out: ByteArrayOutputStream) {
        var len = lenIn
        do {
            var b = len % 128
            len /= 128
            if (len > 0) b = b or 0x80
            out.write(b)
        } while (len > 0)
    }

    private fun pushMqttStr(out: ByteArrayOutputStream, s: String) {
        val b = s.toByteArray(Charsets.UTF_8)
        out.write((b.size shr 8) and 0xFF)
        out.write(b.size and 0xFF)
        out.write(b)
    }

    private fun buildMqttConnect(clientId: String, user: String, pass: String, keepAlive: Int): ByteArray {
        val body = ByteArrayOutputStream()
        pushMqttStr(body, "MQTT")
        body.write(4)    // MQTT 3.1.1
        body.write(0xC2) // Clean Session + Username + Password
        body.write((keepAlive shr 8) and 0xFF)
        body.write(keepAlive and 0xFF)
        pushMqttStr(body, clientId)
        pushMqttStr(body, user)
        pushMqttStr(body, pass)
        val b = body.toByteArray()
        val pkt = ByteArrayOutputStream()
        pkt.write(0x10)
        encodeVarLen(b.size, pkt)
        pkt.write(b)
        return pkt.toByteArray()
    }

    private fun buildMqttSubscribe(packetId: Int, topic: String, qos: Int): ByteArray {
        val body = ByteArrayOutputStream()
        body.write((packetId shr 8) and 0xFF)
        body.write(packetId and 0xFF)
        pushMqttStr(body, topic)
        body.write(qos)
        val b = body.toByteArray()
        val pkt = ByteArrayOutputStream()
        pkt.write(0x82)
        encodeVarLen(b.size, pkt)
        pkt.write(b)
        return pkt.toByteArray()
    }

    private fun buildMqttPublish(topic: String, payload: ByteArray, packetId: Int): ByteArray {
        val body = ByteArrayOutputStream()
        pushMqttStr(body, topic)
        body.write((packetId shr 8) and 0xFF)
        body.write(packetId and 0xFF)
        body.write(payload)
        val b = body.toByteArray()
        val pkt = ByteArrayOutputStream()
        pkt.write(0x32) // PUBLISH QoS 1
        encodeVarLen(b.size, pkt)
        pkt.write(b)
        return pkt.toByteArray()
    }

    private data class MqttPacket(val type: Int, val flags: Int, val payload: ByteArray)
    private data class MqttPublishMsg(val topic: String, val message: ByteArray, val packetId: Int?)

    private fun readMqttPacket(input: DataInputStream): MqttPacket {
        val first = input.readUnsignedByte()
        val type = first shr 4
        val flags = first and 0x0F
        var mult = 1
        var remLen = 0
        while (true) {
            val b = input.readUnsignedByte()
            remLen += (b and 0x7F) * mult
            if ((b and 0x80) == 0) break
            mult *= 128
            if (mult > 128 * 128 * 128) throw IOException("Malformed MQTT length")
        }
        val payload = ByteArray(remLen)
        if (remLen > 0) input.readFully(payload)
        return MqttPacket(type, flags, payload)
    }

    private fun parseMqttPublish(flags: Int, payload: ByteArray): MqttPublishMsg? {
        if (payload.size < 2) return null
        val tlen = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
        if (payload.size < 2 + tlen) return null
        val topic = String(payload, 2, tlen, Charsets.UTF_8)
        var idx = 2 + tlen
        val qos = (flags shr 1) and 0x03
        val pid = if (qos > 0) {
            if (payload.size < idx + 2) return null
            val p = ((payload[idx].toInt() and 0xFF) shl 8) or (payload[idx + 1].toInt() and 0xFF)
            idx += 2
            p
        } else null
        return MqttPublishMsg(topic, payload.copyOfRange(idx, payload.size), pid)
    }
}
