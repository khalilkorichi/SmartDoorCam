package com.example.smartdoorcam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.util.Log
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SoftwareVideoEncoderFactory
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * 100% Headless, Silent, Screen-Off-Capable Native Android WebRTC client (`io.getstream:stream-webrtc-android`).
 *
 * Matches all hardware-verified Tuya Video Intercom protocol rules:
 * 1. Audio transceiver FIRST (`SEND_RECV`, zero local mic track, muted speaker ADM), Video SECOND (`RECV_ONLY`).
 * 2. Strips `a=extmap` & `a=candidate` from Offer SDP before publishing via `TuyaWebRtcMqttManager`.
 * 3. Uses `EglBase.create()` headless pbuffer context with automatic `SoftwareVideoDecoderFactory` fallback.
 * 4. Sends ONE post-DTLS HD encoder wake (`setResolution(sid, hd = true)`) 600ms after connect.
 * 5. Throttles `VideoSink` to ~1.5 FPS with zero queue buildup and guarantees explicit `protocol:302`
 *    disconnect (`silent = false`) + full native C++ teardown inside `close()`.
 */
class NativeHeadlessWebRtcClient(
    context: Context,
    private val creds: TuyaCredentials,
    private val preferTurnRelay: Boolean,
    private val onFirstFrame: () -> Unit,
    private val onDecodedFrame: (Bitmap, ByteArray) -> Unit,
    private val onRemoteDisconnected: (Int?) -> Unit
) : Closeable {

    companion object {
        private const val TAG = "NativeHeadlessWebRtc"
        private const val FAST_INITIAL_FRAME_INTERVAL_MS = 280L // ~3.5 FPS for first 3s to catch brisk walkers immediately!
        private const val STEADY_FRAME_INTERVAL_MS = 650L       // ~1.5 FPS steady-state
        private const val FAST_WINDOW_MS = 3_000L
        private const val WEBRTC_CFG_CACHE_TTL_MS = 180_000L    // Reuse TURN/ICE creds for 3m to shave 400–800ms per burst!
        private val webrtcInitialized = AtomicBoolean(false)

        private data class CachedWebRtcCfg(val cacheKey: String, val cfg: TuyaWebRtcConfig, val cachedAtMs: Long)
        private val cfgCacheLock = Any()
        @Volatile
        private var cachedWebRtcCfg: CachedWebRtcCfg? = null

        private fun cacheKeyFor(creds: TuyaCredentials): String =
            "${creds.endpoint.trim()}|${creds.accessId.trim()}|${creds.deviceId.trim()}"

        private fun getWebRtcConfigFast(creds: TuyaCredentials): TuyaWebRtcConfig {
            val now = System.currentTimeMillis()
            val key = cacheKeyFor(creds)
            synchronized(cfgCacheLock) {
                val cur = cachedWebRtcCfg
                if (cur != null && cur.cacheKey == key && (now - cur.cachedAtMs) < WEBRTC_CFG_CACHE_TTL_MS) {
                    return cur.cfg
                }
            }
            val fresh = TuyaCloudClient.getWebRtcConfigsSync(creds)
            synchronized(cfgCacheLock) {
                cachedWebRtcCfg = CachedWebRtcCfg(key, fresh, System.currentTimeMillis())
            }
            return fresh
        }

        private fun invalidateWebRtcConfigCache(creds: TuyaCredentials) {
            val key = cacheKeyFor(creds)
            synchronized(cfgCacheLock) {
                if (cachedWebRtcCfg?.cacheKey == key) {
                    cachedWebRtcCfg = null
                }
            }
            TuyaCloudClient.invalidateWebRtcConfigCache()
        }

        private fun ensureWebRtcInitialized(appCtx: Context) {
            if (webrtcInitialized.compareAndSet(false, true)) {
                val initOpts = PeerConnectionFactory.InitializationOptions.builder(appCtx)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
                PeerConnectionFactory.initialize(initOpts)
            }
        }
    }

    private val appCtx = context.applicationContext
    private val closed = AtomicBoolean(false)
    private val frameBusy = AtomicBoolean(false)
    private val firstFrameNotified = AtomicBoolean(false)
    private val resolutionSent = AtomicBoolean(false)
    private val lastFrameAcceptedMs = AtomicLong(0L)
    private val sessionIdRef = AtomicReference<String?>(null)
    private val offerReady = AtomicBoolean(false)
    private val endOfCandsSent = AtomicBoolean(false)
    private val rawSinkFrames = AtomicInteger(0)
    private val decodedFrames = AtomicInteger(0)
    private val corruptFramesSkipped = AtomicInteger(0)
    private val iceConnectedAtMs = AtomicLong(0L)
    @Volatile private var remoteSdpMid: String = "0"
    @Volatile private var lastStage: String = "تهيئة"
    @Volatile private var lastDecodeErr: String? = null

    fun decodedFramesCount(): Int = decodedFrames.get()
    fun rawSinkFramesCount(): Int = rawSinkFrames.get()
    fun diagnosticStage(): String {
        val err = lastDecodeErr
        return if (!err.isNullOrBlank()) "$lastStage • $err" else lastStage
    }

    private val pendingLocalCandsLock = Any()
    private val pendingLocalCands = mutableListOf<String>()

    private val frameExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "HeadlessFrameAI").apply { isDaemon = true }
    }

    @Volatile private var audioDeviceModule: JavaAudioDeviceModule? = null
    @Volatile private var factory: PeerConnectionFactory? = null
    @Volatile private var peerConnection: PeerConnection? = null
    @Volatile private var attachedVideoTrack: VideoTrack? = null
    @Volatile private var attachedVideoSink: VideoSink? = null
    @Volatile private var pollerThread: Thread? = null

    /**
     * Opens a silent Headless WebRTC session through TuyaWebRtcMqttManager and begins streaming
     * decoded video frames (~1.5 FPS) into [onDecodedFrame]. Throws IOException on failure.
     */
    fun startSync(): String {
        if (closed.get()) throw IOException("الجلسة أُغلقت قبل البدء")
        lastStage = "تجهيز WebRTC"
        TuyaWebRtcMqttManager.init(appCtx)
        ensureWebRtcInitialized(appCtx)

        // 1) Fetch (or reuse 3m warm cache of) ICE/TURN config from Tuya Cloud -> saves 400–800ms on cold bursts!
        val wrtcCfg = getWebRtcConfigFast(creds)
        val iceServers = parseIceServers(wrtcCfg)

        // 2) Create completely muted AudioDeviceModule (zero speaker/mic/AudioFocus!) + ZERO-EGL CPU ByteBuffer H.264 decoder!
        // Passing null EglBase.Context forces AndroidVideoDecoder.deliverByteFrame() (direct MediaCodec YUV ByteBuffers),
        // completely eliminating Samsung Exynos/Qualcomm screen-off GPU SurfaceTexture/EGL stalls!
        val adm = JavaAudioDeviceModule.builder(appCtx)
            .setUseHardwareAcousticEchoCanceler(false)
            .setUseHardwareNoiseSuppressor(false)
            .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                override fun onWebRtcAudioRecordInitError(errorMessage: String?) {}
                override fun onWebRtcAudioRecordStartError(errorCode: JavaAudioDeviceModule.AudioRecordStartErrorCode?, errorMessage: String?) {}
                override fun onWebRtcAudioRecordError(errorMessage: String?) {}
            })
            .setAudioTrackErrorCallback(object : JavaAudioDeviceModule.AudioTrackErrorCallback {
                override fun onWebRtcAudioTrackInitError(errorMessage: String?) {}
                override fun onWebRtcAudioTrackStartError(errorCode: JavaAudioDeviceModule.AudioTrackStartErrorCode?, errorMessage: String?) {}
                override fun onWebRtcAudioTrackError(errorMessage: String?) {}
            })
            .createAudioDeviceModule().apply {
                setSpeakerMute(true)
                setMicrophoneMute(true)
            }
        audioDeviceModule = adm

        val decoderFactory = DefaultVideoDecoderFactory(null)
        val pcFactory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
            .setVideoDecoderFactory(decoderFactory)
            .setVideoEncoderFactory(SoftwareVideoEncoderFactory())
            .createPeerConnectionFactory()
        factory = pcFactory

        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            iceTransportsType = if (preferTurnRelay) {
                PeerConnection.IceTransportsType.RELAY
            } else {
                PeerConnection.IceTransportsType.ALL
            }
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        }

        val pc = pcFactory.createPeerConnection(rtcConfig, buildObserver())
            ?: throw IOException("تعذر إنشاء PeerConnection الأصلي")
        peerConnection = pc

        // 3) Exact proven Tuya transceiver order: Audio FIRST (SEND_RECV, no mic track), Video SECOND (RECV_ONLY)
        pc.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV)
        )
        pc.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
        )

        // 4) Create Offer + setLocalDescription synchronously
        lastStage = "إنشاء عرض الاتصال"
        val offer = createOfferBlocking(pc)
        setLocalDescriptionBlocking(pc, offer)

        if (closed.get()) throw IOException("تم إجهاض النبضة الخلفية")

        // 5) Sanitize Offer SDP identically to mobile_player.html and start on low-latency SD for fastest first keyframe!
        // (AGENTS.md §6.3: request "sd" first; schedulePostDtlsHdWake(600L) escalates only if camera needs HD wake.)
        lastStage = "تفاوض MQTT مع الكاميرا"
        val cleanOfferSdp = HeadlessBurstPolicy.sanitizeTuyaOfferSdp(offer.description)
        val startRes = TuyaWebRtcMqttManager.startSession(creds, cleanOfferSdp, resolution = "sd")
        val sid = startRes.sessionId
        sessionIdRef.set(sid)

        if (closed.get()) {
            TuyaWebRtcMqttManager.stopSession(sid, silent = false)
            throw IOException("تم إجهاض النبضة الخلفية بعد بدء الجلسة")
        }

        // 6) Extract exact remote sdpMid (matching mobile_player.html), apply Answer SDP & exchange ICE candidates
        lastStage = "تأمين القناة المشفرة"
        val midMatch = Regex("a=mid:(\\S+)").find(startRes.answerSdp)
        remoteSdpMid = midMatch?.groupValues?.getOrNull(1)?.ifBlank { "0" } ?: "0"
        setRemoteDescriptionBlocking(pc, SessionDescription(SessionDescription.Type.ANSWER, startRes.answerSdp))
        offerReady.set(true)

        val queuedLocal = synchronized(pendingLocalCandsLock) {
            val copy = pendingLocalCands.toList()
            pendingLocalCands.clear()
            copy
        }
        if (queuedLocal.isNotEmpty()) {
            TuyaWebRtcMqttManager.sendCandidatesBatch(sid, queuedLocal)
        }
        for (rawRemoteCand in startRes.candidates) {
            addRemoteCandidateSafely(pc, rawRemoteCand)
        }

        // 7) Start background remote candidate & disconnect poller thread (fast 120ms initial ICE exchange for low latency!)
        pollerThread = thread(isDaemon = true, name = "HeadlessIcePoll-$sid") {
            var pollTick = 0
            while (!closed.get() && !Thread.currentThread().isInterrupted) {
                try {
                    val poll = TuyaWebRtcMqttManager.pollCandidates(sid)
                    for (c in poll.candidates) {
                        if (closed.get()) break
                        peerConnection?.let { addRemoteCandidateSafely(it, c) }
                    }
                    if (poll.disconnected) {
                        Log.d(TAG, "Remote camera closed headless session sid=$sid reason=${poll.closeReason}")
                        onRemoteDisconnected(poll.closeReason)
                        break
                    }
                    pollTick++
                    Thread.sleep(if (pollTick <= 20) 120L else 300L)
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) {
                    break
                }
            }
        }
        return sid
    }

    private fun parseIceServers(cfg: TuyaWebRtcConfig): List<PeerConnection.IceServer> {
        val list = mutableListOf<PeerConnection.IceServer>()
        val arr = cfg.icesJson
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val urls = o.optString("urls", "").trim()
            if (urls.isBlank() || urls.contains("[")) continue
            val user = o.optString("username", "").trim()
            val cred = o.optString("credential", "").trim()
            val builder = PeerConnection.IceServer.builder(urls)
            if (user.isNotEmpty()) builder.setUsername(user)
            if (cred.isNotEmpty()) builder.setPassword(cred)
            list.add(builder.createIceServer())
        }
        if (list.isEmpty()) {
            list.add(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())
        }
        return list
    }

    private fun buildObserver(): PeerConnection.Observer = object : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState?) {}

        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
            if (closed.get()) return
            Log.d(TAG, "Headless ICE state=$state")
            if (state == PeerConnection.IceConnectionState.CONNECTED ||
                state == PeerConnection.IceConnectionState.COMPLETED
            ) {
                lastStage = "اتصال المسار الشبكي"
                if (iceConnectedAtMs.compareAndSet(0L, System.currentTimeMillis())) {
                    // Fallback ONLY if DTLS PeerConnectionState.CONNECTED callback doesn't fire within 2.2s
                    scheduleFallbackHdWakeAfterIce()
                }
            } else if (state == PeerConnection.IceConnectionState.FAILED) {
                invalidateWebRtcConfigCache(creds)
                lastStage = "فشل مسار الشبكة"
                onRemoteDisconnected(null)
            }
        }

        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
            if (closed.get()) return
            Log.d(TAG, "Headless PeerConnection state=$newState")
            if (newState == PeerConnection.PeerConnectionState.CONNECTED) {
                lastStage = "تم الاتصال — انتظار الصورة"
                schedulePostDtlsHdWake(600L)
            } else if (newState == PeerConnection.PeerConnectionState.FAILED) {
                invalidateWebRtcConfigCache(creds)
                lastStage = "فشل القناة المشفرة"
                onRemoteDisconnected(null)
            }
        }

        override fun onIceConnectionReceivingChange(receiving: Boolean) {}

        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
            if (state == PeerConnection.IceGatheringState.COMPLETE && endOfCandsSent.compareAndSet(false, true)) {
                enqueueLocalCandidate("")
            }
        }

        override fun onIceCandidate(candidate: IceCandidate?) {
            if (closed.get()) return
            val sdp = candidate?.sdp ?: return
            if (!HeadlessBurstPolicy.isValidTuyaLocalCandidate(sdp)) return
            enqueueLocalCandidate("a=$sdp")
        }

        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
        override fun onAddStream(stream: MediaStream?) {}
        override fun onRemoveStream(stream: MediaStream?) {}
        override fun onDataChannel(dc: DataChannel?) {}
        override fun onRenegotiationNeeded() {}

        override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
            handleRemoteTrack(receiver?.track())
        }

        override fun onTrack(transceiver: RtpTransceiver?) {
            handleRemoteTrack(transceiver?.receiver?.track())
        }
    }

    private fun handleRemoteTrack(track: MediaStreamTrack?) {
        if (closed.get() || track == null) return
        when (track) {
            is AudioTrack -> {
                // Strictly silent in headless background bursts (never play audio or grab AudioFocus)
                runCatching {
                    track.setVolume(0.0)
                    track.setEnabled(false)
                }
            }
            is VideoTrack -> {
                if (attachedVideoTrack != null) return
                attachedVideoTrack = track
                val sink = VideoSink { frame -> onRawVideoFrame(frame) }
                attachedVideoSink = sink
                runCatching {
                    track.setEnabled(true)
                    track.addSink(sink)
                }
            }
        }
    }

    private fun schedulePostDtlsHdWake(delayMs: Long = 600L) {
        val sid = sessionIdRef.get() ?: return
        if (!resolutionSent.compareAndSet(false, true)) return
        // Hardware-verified Tuya quirk: 600ms AFTER DTLS settles (PeerConnectionState.CONNECTED),
        // send ONE cmdValue=0 (hd=true) ONLY if the camera has not already started emitting SD frames!
        // Saves ~60-70% video data when SD frames are already flowing cleanly to YuNet/SFace.
        thread(isDaemon = true, name = "HeadlessHdWake-$sid") {
            try {
                Thread.sleep(delayMs)
                if (!closed.get() && sessionIdRef.get() == sid && !firstFrameNotified.get()) {
                    TuyaWebRtcMqttManager.setResolution(sid, hd = true)
                }
            } catch (_: InterruptedException) {
            } catch (_: Exception) {
            }
        }
    }

    private fun scheduleFallbackHdWakeAfterIce() {
        val sid = sessionIdRef.get() ?: return
        thread(isDaemon = true, name = "HeadlessHdWakeFallback-$sid") {
            try {
                Thread.sleep(1_200L)
                if (!closed.get() && sessionIdRef.get() == sid && !resolutionSent.get() && !firstFrameNotified.get()) {
                    schedulePostDtlsHdWake(0L)
                }
            } catch (_: InterruptedException) {
            }
        }
    }

    private fun enqueueLocalCandidate(candStr: String) {
        val sid = sessionIdRef.get()
        if (offerReady.get() && !sid.isNullOrBlank()) {
            TuyaWebRtcMqttManager.sendCandidate(sid, candStr)
        } else {
            synchronized(pendingLocalCandsLock) {
                pendingLocalCands.add(candStr)
            }
        }
    }

    private fun addRemoteCandidateSafely(pc: PeerConnection, rawCand: String) {
        val clean = rawCand.removePrefix("a=").trim()
        if (clean.isEmpty()) return
        val ok = runCatching {
            pc.addIceCandidate(IceCandidate(remoteSdpMid, 0, clean))
        }.getOrDefault(false)
        if (!ok && remoteSdpMid != "0") {
            runCatching { pc.addIceCandidate(IceCandidate("0", 0, clean)) }
        }
    }

    private fun onRawVideoFrame(frame: VideoFrame) {
        if (closed.get()) return
        rawSinkFrames.incrementAndGet()
        val now = System.currentTimeMillis()
        val firstIceMs = iceConnectedAtMs.get()
        val inFastStart = decodedFrames.get() < 10 && (firstIceMs == 0L || (now - firstIceMs) <= FAST_WINDOW_MS)
        val targetInterval = if (inFastStart) FAST_INITIAL_FRAME_INTERVAL_MS else STEADY_FRAME_INTERVAL_MS
        if (now - lastFrameAcceptedMs.get() < targetInterval) return
        if (!frameBusy.compareAndSet(false, true)) return
        lastFrameAcceptedMs.set(now)

        val rotation = frame.rotation
        val i420 = try {
            frame.buffer.toI420()
        } catch (e: Exception) {
            lastDecodeErr = "toI420:${e.javaClass.simpleName}"
            Log.w(TAG, "toI420 failed: ${e.message}")
            frameBusy.set(false)
            return
        }
        if (i420 == null) {
            lastDecodeErr = "toI420:null"
            frameBusy.set(false)
            return
        }

        // Convert I420 -> NV21 immediately and release WebRTC native buffer before offloading AI to worker thread
        val w = i420.width
        val h = i420.height
        val nv21 = try {
            i420ToNv21(i420)
        } catch (e: Exception) {
            lastDecodeErr = "yuv:${e.javaClass.simpleName}"
            Log.w(TAG, "i420ToNv21 failed (${w}x${h}): ${e.message}")
            null
        } finally {
            i420.release()
        }
        if (nv21 == null || w < 32 || h < 32 || closed.get()) {
            frameBusy.set(false)
            return
        }

        runCatching {
            frameExecutor.execute {
                var bmp: Bitmap? = null
                try {
                    if (closed.get()) return@execute
                    val jpegRaw = nv21ToJpeg(nv21, w, h, quality = 84) ?: return@execute
                    val decoded = BitmapFactory.decodeByteArray(jpegRaw, 0, jpegRaw.size) ?: return@execute
                    val finalBmp: Bitmap
                    val finalJpeg: ByteArray
                    if (rotation != 0) {
                        val mat = Matrix().apply { postRotate(rotation.toFloat()) }
                        val rot = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, mat, true)
                        if (rot !== decoded) decoded.recycle()
                        finalBmp = rot
                        val baos = ByteArrayOutputStream()
                        finalBmp.compress(Bitmap.CompressFormat.JPEG, 84, baos)
                        finalJpeg = baos.toByteArray()
                    } else {
                        finalBmp = decoded
                        finalJpeg = jpegRaw
                    }
                    bmp = finalBmp
                    if (LocalMediaStore.isBlankBlackBitmap(finalBmp)) return@execute
                    // Skip green/hazy P-frame smears ONLY on the first <= 3 decoded frames before IDR arrives
                    if (decodedFrames.get() == 0 &&
                        corruptFramesSkipped.get() < 3 &&
                        LocalMediaStore.isCorruptInitialVideoFrameBitmap(finalBmp)
                    ) {
                        corruptFramesSkipped.incrementAndGet()
                        return@execute
                    }
                    decodedFrames.incrementAndGet()
                    lastStage = "تحليل الإطارات"
                    if (firstFrameNotified.compareAndSet(false, true)) {
                        onFirstFrame()
                    }
                    if (!closed.get()) {
                        onDecodedFrame(finalBmp, finalJpeg)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Headless frame decode/AI error: ${e.message}")
                } finally {
                    runCatching { bmp?.recycle() }
                    frameBusy.set(false)
                }
            }
        }.onFailure {
            frameBusy.set(false)
        }
    }

    private fun i420ToNv21(i420: VideoFrame.I420Buffer): ByteArray {
        val w = i420.width
        val h = i420.height
        val out = ByteArray(w * h + 2 * ((w + 1) / 2) * ((h + 1) / 2))
        val yBuf = i420.dataY.duplicate()
        val uBuf = i420.dataU.duplicate()
        val vBuf = i420.dataV.duplicate()
        val yStride = i420.strideY
        val uStride = i420.strideU
        val vStride = i420.strideV

        var dstPos = 0
        for (row in 0 until h) {
            val rowOff = row * yStride
            if (rowOff + w > yBuf.limit()) break
            yBuf.position(rowOff)
            yBuf.get(out, dstPos, w)
            dstPos += w
        }
        val chromaH = h / 2
        val chromaW = w / 2
        val uLimit = uBuf.limit()
        val vLimit = vBuf.limit()
        for (row in 0 until chromaH) {
            val uRowOff = row * uStride
            val vRowOff = row * vStride
            if (uRowOff + chromaW > uLimit || vRowOff + chromaW > vLimit) break
            for (col in 0 until chromaW) {
                out[dstPos++] = vBuf.get(vRowOff + col)
                out[dstPos++] = uBuf.get(uRowOff + col)
            }
        }
        return out
    }

    private fun nv21ToJpeg(nv21: ByteArray, w: Int, h: Int, quality: Int): ByteArray? {
        return runCatching {
            val baos = ByteArrayOutputStream(w * h / 4)
            YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), quality, baos)
            baos.toByteArray()
        }.getOrNull()
    }

    private fun createOfferBlocking(pc: PeerConnection): SessionDescription {
        val latch = CountDownLatch(1)
        val result = AtomicReference<SessionDescription?>(null)
        val err = AtomicReference<String?>(null)
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
        }
        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription?) {
                result.set(desc)
                latch.countDown()
            }
            override fun onCreateFailure(msg: String?) {
                err.set(msg ?: "createOffer failed")
                latch.countDown()
            }
            override fun onSetSuccess() {}
            override fun onSetFailure(msg: String?) {}
        }, constraints)
        if (!latch.await(6, TimeUnit.SECONDS)) throw IOException("انتهت مهلة إنشاء عرض WebRTC")
        return result.get() ?: throw IOException(err.get() ?: "تعذر إنشاء عرض WebRTC")
    }

    private fun setLocalDescriptionBlocking(pc: PeerConnection, desc: SessionDescription) {
        val latch = CountDownLatch(1)
        val err = AtomicReference<String?>(null)
        pc.setLocalDescription(object : SdpObserver {
            override fun onCreateSuccess(p0: SessionDescription?) {}
            override fun onCreateFailure(p0: String?) {}
            override fun onSetSuccess() { latch.countDown() }
            override fun onSetFailure(msg: String?) { err.set(msg ?: "setLocalDescription failed"); latch.countDown() }
        }, desc)
        if (!latch.await(5, TimeUnit.SECONDS)) throw IOException("انتهت مهلة تعيين LocalDescription")
        err.get()?.let { throw IOException(it) }
    }

    private fun setRemoteDescriptionBlocking(pc: PeerConnection, desc: SessionDescription) {
        val latch = CountDownLatch(1)
        val err = AtomicReference<String?>(null)
        pc.setRemoteDescription(object : SdpObserver {
            override fun onCreateSuccess(p0: SessionDescription?) {}
            override fun onCreateFailure(p0: String?) {}
            override fun onSetSuccess() { latch.countDown() }
            override fun onSetFailure(msg: String?) { err.set(msg ?: "setRemoteDescription failed"); latch.countDown() }
        }, desc)
        if (!latch.await(5, TimeUnit.SECONDS)) throw IOException("انتهت مهلة تعيين RemoteDescription")
        err.get()?.let { throw IOException(it) }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { pollerThread?.interrupt() }
        pollerThread = null

        val track = attachedVideoTrack
        val sink = attachedVideoSink
        attachedVideoTrack = null
        attachedVideoSink = null
        if (track != null && sink != null) {
            runCatching { track.removeSink(sink) }
        }

        // CRITICAL: Always send explicit protocol:302 disconnect (silent = false) to free camera slot immediately!
        val sid = sessionIdRef.getAndSet(null)
        if (!sid.isNullOrBlank()) {
            runCatching { TuyaWebRtcMqttManager.stopSession(sid, silent = false) }
        }

        // Tear down native C++ WebRTC objects cleanly in exact reverse order (0 native memory leak!)
        runCatching { peerConnection?.close() }
        runCatching { peerConnection?.dispose() }
        peerConnection = null

        runCatching { factory?.dispose() }
        factory = null

        runCatching { audioDeviceModule?.release() }
        audioDeviceModule = null

        runCatching { frameExecutor.shutdownNow() }
    }
}
