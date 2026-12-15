package com.example.smartdoorcam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.graphics.YuvImage
import android.util.Log
import android.view.TextureView
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.EglRenderer
import org.webrtc.GlRectDrawer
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
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class RoomViewerState(
    val idle: Boolean = true,
    val connecting: Boolean = false,
    val connected: Boolean = false,
    val hasVideo: Boolean = false,
    val muted: Boolean = false,
    val hdQuality: Boolean = true,
    val torchOn: Boolean = false,
    val frontCamera: Boolean = false,
    val remoteOrientationDeg: Int = 0,
    val frameWidth: Int = 0,
    val frameHeight: Int = 0,
    val statusTextAr: String = "الكاميرا الإضافية متوقفة"
)

/**
 * Native Android WebRTC Viewer connecting on-demand to the Camera Node phone over E2EE signaling (`SDCSIG1:`).
 * Works identically over Home Wi-Fi and remote 4G/5G via STUN/ICE + Cloudflare E2EE relay + FCM `cam_stream` wake.
 */
class CameraNodeWebRtcViewer(
    context: Context,
    private val cfg: ServerConfig,
    private val onState: (RoomViewerState) -> Unit
) : Closeable {

    companion object {
        private const val TAG = "CamNodeViewer"
    }

    private val appCtx = context.applicationContext
    private val closed = AtomicBoolean(false)
    private val outSeq = AtomicInteger(1) // seq=0 is strictly reserved for the initial SDP offer!
    private val offerPosted = AtomicBoolean(false)
    private val remoteDescReady = AtomicBoolean(false)
    private val pendingLocalIce = mutableListOf<JSONObject>()
    private val pendingRemoteIce = mutableListOf<IceCandidate>()
    @Volatile private var lastCamSeq = -1
    @Volatile private var sessionId: String = "s_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CamNodeViewer").apply { isDaemon = true }
    }
    private val signalExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CamNodeViewerSig").apply { isDaemon = true }
    }
    @Volatile private var connectedAtMs = 0L

    private var eglBase: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var dataChannel: DataChannel? = null
    private var remoteVideoTrack: VideoTrack? = null
    private var attachedSink: VideoSink? = null
    private var audioDeviceModule: JavaAudioDeviceModule? = null

    @Volatile private var currentState = RoomViewerState()
    @Volatile private var pendingSnapshotCallback: ((ByteArray?) -> Unit)? = null

    private val snapshotSink = VideoSink { frame: VideoFrame ->
        val cb = pendingSnapshotCallback ?: return@VideoSink
        pendingSnapshotCallback = null
        val jpeg = frameToJpeg(frame)
        cb(jpeg)
    }

    private fun emit(block: RoomViewerState.() -> RoomViewerState) {
        currentState = currentState.block()
        onState(currentState)
    }

    fun getEglContext(): EglBase.Context? {
        if (eglBase == null) {
            CameraNodeWebRtcPublisher.ensureFactoryInit(appCtx)
            eglBase = EglBase.create()
        }
        return eglBase?.eglBaseContext
    }

    private fun attachRemoteVideoTrack(track: VideoTrack) {
        if (remoteVideoTrack === track) return
        remoteVideoTrack = track
        track.setEnabled(true)
        attachedSink?.let { runCatching { track.addSink(it) } }
        runCatching { track.addSink(snapshotSink) }
        Log.i(TAG, "Remote video track attached (sink=${attachedSink != null})")
        emit { copy(hasVideo = true, connecting = false, connected = true, statusTextAr = "متصل — بث مباشر") }
    }

    fun attachSink(sink: VideoSink?) {
        val prev = attachedSink
        val vt = remoteVideoTrack
        if (prev != null && prev !== sink && vt != null) {
            runCatching { vt.removeSink(prev) }
        }
        attachedSink = sink
        if (sink != null && vt != null) {
            runCatching { vt.addSink(sink) }
            Log.i(TAG, "Sink bound to remote video track")
        }
    }

    fun detachSink(sink: VideoSink?) {
        if (sink == null) return
        val vt = remoteVideoTrack
        if (vt != null) {
            runCatching { vt.removeSink(sink) }
        }
        if (attachedSink === sink) {
            attachedSink = null
        }
    }

    fun start() {
        executor.execute {
            if (closed.get()) return@execute
            try {
                emit { copy(idle = false, connecting = true, connected = false, hasVideo = false, statusTextAr = "جاري إيقاظ الكاميرا الإضافية...") }
                CameraNodeWebRtcPublisher.ensureFactoryInit(appCtx)
                val egl = eglBase ?: EglBase.create().also { eglBase = it }

                val adm = JavaAudioDeviceModule.builder(appCtx)
                    .setUseHardwareAcousticEchoCanceler(true)
                    .setUseHardwareNoiseSuppressor(true)
                    .createAudioDeviceModule()
                audioDeviceModule = adm
                adm.setSpeakerMute(currentState.muted)

                val pcf = PeerConnectionFactory.builder()
                    .setAudioDeviceModule(adm)
                    .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
                    .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
                    .createPeerConnectionFactory()
                factory = pcf

                val rtcCfg = PeerConnection.RTCConfiguration(CameraNodeWebRtcPublisher.defaultIceServers()).apply {
                    sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                    continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
                }

                val pc = pcf.createPeerConnection(rtcCfg, object : PeerConnection.Observer {
                    override fun onIceCandidate(cand: IceCandidate) {
                        if (closed.get()) return
                        val msg = JSONObject()
                            .put("type", "ice")
                            .put("sdpMid", cand.sdpMid ?: "")
                            .put("sdpMLineIndex", cand.sdpMLineIndex)
                            .put("candidate", cand.sdp)
                        if (!offerPosted.get()) {
                            synchronized(pendingLocalIce) { pendingLocalIce.add(msg) }
                            return
                        }
                        runCatching {
                            signalExecutor.execute {
                                if (closed.get()) return@execute
                                CameraNodeRelayClient.postEncryptedSignalSync(
                                    appCtx, cfg, sessionId, "viewer", outSeq.getAndIncrement(), msg
                                )
                            }
                        }
                    }

                    override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
                        when (newState) {
                            PeerConnection.PeerConnectionState.CONNECTED -> {
                                if (connectedAtMs == 0L) connectedAtMs = System.currentTimeMillis()
                                emit { copy(connecting = false, connected = true, statusTextAr = "متصل — بث مباشر") }
                            }
                            PeerConnection.PeerConnectionState.DISCONNECTED,
                            PeerConnection.PeerConnectionState.FAILED -> {
                                emit { copy(connecting = false, connected = false, statusTextAr = "انقطع الاتصال بالكاميرا الإضافية") }
                            }
                            else -> {}
                        }
                    }

                    override fun onTrack(transceiver: RtpTransceiver?) {
                        val track = transceiver?.receiver?.track()
                        if (track is VideoTrack) {
                            attachRemoteVideoTrack(track)
                        }
                    }

                    override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
                    override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                        Log.i(TAG, "Viewer ICE state=$s")
                        if (s == PeerConnection.IceConnectionState.CONNECTED || s == PeerConnection.IceConnectionState.COMPLETED) {
                            if (connectedAtMs == 0L) connectedAtMs = System.currentTimeMillis()
                            emit { copy(connecting = false, connected = true, statusTextAr = "متصل — بث مباشر") }
                        }
                    }
                    override fun onIceConnectionReceivingChange(b: Boolean) {}
                    override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
                    override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
                    override fun onAddStream(ms: MediaStream?) {}
                    override fun onRemoveStream(ms: MediaStream?) {}
                    override fun onDataChannel(dc: DataChannel?) {}
                    override fun onRenegotiationNeeded() {}
                    override fun onAddTrack(r: RtpReceiver?, streams: Array<out MediaStream>?) {
                        val track = r?.track()
                        if (track is VideoTrack) {
                            attachRemoteVideoTrack(track)
                        }
                    }
                }) ?: run {
                    emit { copy(idle = true, connecting = false, statusTextAr = "تعذر تهيئة الاتصال") }
                    return@execute
                }
                peerConnection = pc

                pc.addTransceiver(
                    MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
                    RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
                )
                pc.addTransceiver(
                    MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                    RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
                )

                val dc = pc.createDataChannel("camnode_ctrl", DataChannel.Init().apply { ordered = true })
                dc.registerObserver(object : DataChannel.Observer {
                    override fun onBufferedAmountChange(prev: Long) {}
                    override fun onStateChange() {}
                    override fun onMessage(buf: DataChannel.Buffer) {
                        if (closed.get() || buf.binary) return
                        val bytes = ByteArray(buf.data.remaining())
                        buf.data.get(bytes)
                        val j = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull() ?: return
                        if (j.optString("type") == "orient") {
                            val deg = ((j.optInt("deg", 0) % 360) + 360) % 360
                            emit { copy(remoteOrientationDeg = deg) }
                        }
                    }
                })
                dataChannel = dc

                val sdpConstraints = MediaConstraints().apply {
                    mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
                }

                pc.createOffer(object : SdpObserver {
                    override fun onCreateSuccess(offer: SessionDescription) {
                        pc.setLocalDescription(object : SdpObserver {
                            override fun onCreateSuccess(p0: SessionDescription?) {}
                            override fun onSetSuccess() {
                                executor.execute {
                                    val msg = JSONObject()
                                        .put("type", "offer")
                                        .put("sdp", offer.description)
                                    val posted = CameraNodeRelayClient.postEncryptedSignalSync(
                                        appCtx, cfg, sessionId, "viewer", 0, msg
                                    )
                                    Log.i(TAG, "Posted viewer offer sid=$sessionId ok=$posted")
                                    if (!posted) {
                                        emit { copy(idle = true, connecting = false, statusTextAr = "تعذر إرسال طلب البث عبر الوسيط") }
                                        return@execute
                                    }
                                    offerPosted.set(true)
                                    val queued = synchronized(pendingLocalIce) {
                                        val copy = pendingLocalIce.toList()
                                        pendingLocalIce.clear()
                                        copy
                                    }
                                    for (icMsg in queued) {
                                        CameraNodeRelayClient.postEncryptedSignalSync(
                                            appCtx, cfg, sessionId, "viewer", outSeq.getAndIncrement(), icMsg
                                        )
                                    }
                                    // Immediately wake the Camera Node phone via Zero-Knowledge FCM!
                                    CameraNodeRelayClient.sendZeroKnowledgeWakeSync(
                                        ctx = appCtx,
                                        cfg = cfg,
                                        eventKind = FcmWakeEventKind.CAM_STREAM,
                                        eventId = sessionId
                                    )
                                    emit { copy(statusTextAr = "في انتظار استجابة الكاميرا...") }
                                    startAnswerPollLoop()
                                }
                            }
                            override fun onCreateFailure(p0: String?) {}
                            override fun onSetFailure(p0: String?) {}
                        }, offer)
                    }
                    override fun onSetSuccess() {}
                    override fun onCreateFailure(err: String?) {
                        emit { copy(idle = true, connecting = false, statusTextAr = "تعذر إنشاء جلسة البث") }
                    }
                    override fun onSetFailure(p0: String?) {}
                }, sdpConstraints)
            } catch (e: Exception) {
                Log.w(TAG, "Viewer start failed: ${e.message}")
                emit { copy(idle = true, connecting = false, statusTextAr = "تعذر بدء البث") }
            }
        }
    }

    private fun startAnswerPollLoop() {
        val startAt = System.currentTimeMillis()
        Thread({
            while (!closed.get()) {
                val now = System.currentTimeMillis()
                val elapsed = now - startAt
                if (!currentState.connected && elapsed > 38_000L) {
                    emit { copy(idle = true, connecting = false, statusTextAr = "لم تستجب الكاميرا الإضافية — تأكد من تشغيلها") }
                    break
                }
                // Stop HTTP signaling polling once connected for > 20s (DataChannel + ICE handle live session)
                if (currentState.connected && connectedAtMs > 0L && (now - connectedAtMs) > 20_000L) {
                    break
                }
                val msgs = CameraNodeRelayClient.pollEncryptedSignalsSync(
                    appCtx, cfg, sessionId, "camera", lastCamSeq
                )
                for (m in msgs) {
                    if (m.seq > lastCamSeq) lastCamSeq = m.seq
                    val pc = peerConnection ?: break
                    when (m.json.optString("type")) {
                        "answer" -> {
                            val sdp = m.json.optString("sdp", "")
                            if (sdp.isNotBlank()) {
                                Log.i(TAG, "Received camera answer (${sdp.length} chars)")
                                pc.setRemoteDescription(object : SdpObserver {
                                    override fun onCreateSuccess(p0: SessionDescription?) {}
                                    override fun onSetSuccess() {
                                        remoteDescReady.set(true)
                                        synchronized(pendingRemoteIce) {
                                            for (c in pendingRemoteIce) pc.addIceCandidate(c)
                                            pendingRemoteIce.clear()
                                        }
                                    }
                                    override fun onCreateFailure(p0: String?) {}
                                    override fun onSetFailure(p0: String?) {}
                                }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
                            }
                        }
                        "ice" -> {
                            val cand = m.json.optString("candidate", "")
                            if (cand.isNotBlank()) {
                                val ic = IceCandidate(m.json.optString("sdpMid", ""), m.json.optInt("sdpMLineIndex", 0), cand)
                                if (remoteDescReady.get()) {
                                    pc.addIceCandidate(ic)
                                } else {
                                    synchronized(pendingRemoteIce) { pendingRemoteIce.add(ic) }
                                }
                            }
                        }
                    }
                }
                try {
                    Thread.sleep(if (currentState.connected) 2_500L else 450L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "CamNodeViewerPoll").apply { isDaemon = true; start() }
    }

    fun sendCommand(cmd: String, extra: (JSONObject.() -> Unit)? = null) {
        val obj = JSONObject().put("cmd", cmd)
        extra?.invoke(obj)
        val dc = dataChannel ?: return
        if (dc.state() != DataChannel.State.OPEN) return
        val bytes = obj.toString().toByteArray(Charsets.UTF_8)
        runCatching { dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false)) }
        when (cmd) {
            "torch" -> emit { copy(torchOn = obj.optBoolean("on", !torchOn)) }
            "switch_cam" -> emit { copy(frontCamera = !frontCamera, torchOn = false) }
            "quality_hd" -> emit { copy(hdQuality = true) }
            "quality_sd" -> emit { copy(hdQuality = false) }
        }
    }

    fun setMuted(mute: Boolean) {
        runCatching { audioDeviceModule?.setSpeakerMute(mute) }
        emit { copy(muted = mute) }
    }

    fun captureSnapshot(rotationDeg: Int = 0, onJpeg: (ByteArray?) -> Unit) {
        if (!currentState.hasVideo) {
            onJpeg(null)
            return
        }
        pendingSnapshotCallback = { rawJpeg ->
            if (rawJpeg == null || (rotationDeg % 360) == 0) {
                onJpeg(rawJpeg)
            } else {
                val rotated = runCatching {
                    val bmp = BitmapFactory.decodeByteArray(rawJpeg, 0, rawJpeg.size) ?: return@runCatching rawJpeg
                    val m = Matrix().apply { postRotate(rotationDeg.toFloat()) }
                    val outBmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                    val baos = ByteArrayOutputStream()
                    outBmp.compress(Bitmap.CompressFormat.JPEG, 88, baos)
                    if (outBmp !== bmp) outBmp.recycle()
                    bmp.recycle()
                    baos.toByteArray()
                }.getOrDefault(rawJpeg)
                onJpeg(rotated)
            }
        }
    }

    private fun frameToJpeg(frame: VideoFrame): ByteArray? = runCatching {
        val i420 = frame.buffer.toI420() ?: return null
        try {
            val w = i420.width
            val h = i420.height
            val nv21 = ByteArray(w * h * 3 / 2)
            val yBuf = i420.dataY
            val uBuf = i420.dataU
            val vBuf = i420.dataV
            var dst = 0
            for (r in 0 until h) {
                yBuf.position(r * i420.strideY)
                yBuf.get(nv21, dst, w)
                dst += w
            }
            val cw = w / 2
            val ch = h / 2
            for (r in 0 until ch) {
                val uRow = r * i420.strideU
                val vRow = r * i420.strideV
                for (c in 0 until cw) {
                    nv21[dst++] = vBuf.get(vRow + c)
                    nv21[dst++] = uBuf.get(uRow + c)
                }
            }
            val baos = ByteArrayOutputStream()
            YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), 85, baos)
            baos.toByteArray()
        } finally {
            i420.release()
        }
    }.getOrNull()

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { sendCommand("bye") }
        executor.execute {
            runCatching {
                CameraNodeRelayClient.postEncryptedSignalSync(
                    appCtx, cfg, sessionId, "viewer", outSeq.getAndIncrement(), JSONObject().put("type", "bye")
                )
            }
            runCatching { remoteVideoTrack?.removeSink(snapshotSink) }
            attachedSink?.let { s -> runCatching { remoteVideoTrack?.removeSink(s) } }
            runCatching { dataChannel?.close() }
            runCatching { peerConnection?.close() }
            runCatching { peerConnection?.dispose() }
            runCatching { factory?.dispose() }
            runCatching { audioDeviceModule?.release() }
            runCatching { eglBase?.release() }
            remoteVideoTrack = null
            dataChannel = null
            peerConnection = null
            factory = null
            audioDeviceModule = null
            eglBase = null
            emit { RoomViewerState(idle = true, statusTextAr = "الكاميرا الإضافية متوقفة") }
            signalExecutor.shutdownNow()
            executor.shutdown()
        }
    }
}

/**
 * Process-scoped Room Camera viewer session manager so switching tabs (`Events`, `Recordings`, `Settings`,
 * or `Door Camera` <-> `Room Camera`) NEVER disconnects an active Room Camera WebRTC stream!
 * Only an explicit user "إغلاق الكاميرا" / "إنهاء الجلسة" stops the stream cleanly.
 */
object RoomCameraSessionManager {
    private val lock = Any()
    private var activeViewer: CameraNodeWebRtcViewer? = null

    private val _viewerState = MutableStateFlow(RoomViewerState())
    val viewerState: StateFlow<RoomViewerState> = _viewerState.asStateFlow()

    private val _nodeStatus = MutableStateFlow(CameraNodeStatusSnapshot())
    val nodeStatus: StateFlow<CameraNodeStatusSnapshot> = _nodeStatus.asStateFlow()

    private val _flushing = MutableStateFlow(false)
    val flushing: StateFlow<Boolean> = _flushing.asStateFlow()

    fun updateFrameDimensions(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val cur = _viewerState.value
        if (cur.frameWidth != width || cur.frameHeight != height) {
            _viewerState.value = cur.copy(frameWidth = width, frameHeight = height)
        }
    }

    fun isStreamActive(): Boolean = !_viewerState.value.idle

    fun updateNodeStatus(snap: CameraNodeStatusSnapshot) {
        _nodeStatus.value = snap
    }

    fun startStream(ctx: Context, cfg: ServerConfig) {
        synchronized(lock) {
            activeViewer?.close()
            lateinit var v: CameraNodeWebRtcViewer
            v = CameraNodeWebRtcViewer(ctx.applicationContext, cfg) { st ->
                // Guard against an old viewer's asynchronous close() clobbering the newly started viewer's state!
                val isCurrent = synchronized(lock) { activeViewer === v }
                if (isCurrent) _viewerState.value = st
            }
            activeViewer = v
            v.start()
        }
    }

    fun stopStream() {
        val toClose = synchronized(lock) {
            val v = activeViewer
            activeViewer = null
            v
        }
        toClose?.close()
        _viewerState.value = RoomViewerState(idle = true, statusTextAr = "الكاميرا الإضافية متوقفة")
    }

    /**
     * Flushes any stuck signaling/camera sessions on both the relay and the Camera Node phone,
     * then optionally starts a clean fresh WebRTC stream automatically.
     */
    fun flushAndReconnect(
        ctx: Context,
        cfg: ServerConfig,
        autoReconnect: Boolean = true,
        onDone: ((Boolean) -> Unit)? = null
    ) {
        if (_flushing.value) return
        _flushing.value = true
        val appCtx = ctx.applicationContext
        stopStream()
        _viewerState.value = RoomViewerState(
            idle = false,
            connecting = true,
            statusTextAr = "جاري تحديث اتصال الكاميرا..."
        )
        Thread({
            val ok = try {
                val flushed = CameraNodeRelayClient.flushStuckSessionsSync(appCtx, cfg)
                Thread.sleep(1_100L)
                flushed
            } catch (_: Exception) {
                false
            } finally {
                _flushing.value = false
            }
            if (autoReconnect) {
                startStream(appCtx, cfg)
            } else {
                _viewerState.value = RoomViewerState(idle = true, statusTextAr = "تم تحديث الاتصال بنجاح")
            }
            onDone?.invoke(ok)
        }, "RoomCamFlush").apply { isDaemon = true; start() }
    }

    fun getEglContext(): EglBase.Context? = synchronized(lock) { activeViewer?.getEglContext() }

    fun attachSink(sink: VideoSink?) {
        synchronized(lock) { activeViewer?.attachSink(sink) }
    }

    fun detachSink(sink: VideoSink?) {
        synchronized(lock) { activeViewer?.detachSink(sink) }
    }

    fun sendCommand(cmd: String, extra: (JSONObject.() -> Unit)? = null) {
        synchronized(lock) { activeViewer?.sendCommand(cmd, extra) }
    }

    fun setMuted(mute: Boolean) {
        synchronized(lock) { activeViewer?.setMuted(mute) }
    }

    fun captureSnapshot(rotationDeg: Int = 0, onJpeg: (ByteArray?) -> Unit) {
        val v = synchronized(lock) { activeViewer }
        if (v == null) {
            onJpeg(null)
            return
        }
        v.captureSnapshot(rotationDeg, onJpeg)
    }
}

/**
 * Hardware-accelerated `TextureView` WebRTC video renderer backed by `org.webrtc.EglRenderer`.
 * Unlike `SurfaceViewRenderer`, a `TextureView` participates 100% natively in Jetpack Compose's
 * view hierarchy — supporting rounded-corner clipping, `graphicsLayer` 90-degree rotation,
 * pinch-to-zoom, pan, and fullscreen transitions with ZERO SurfaceView bleed!
 */
class RoomTextureVideoView(context: Context) : TextureView(context), TextureView.SurfaceTextureListener, VideoSink {
    private val eglRenderer = EglRenderer("RoomTexView")
    private var initialized = false

    init {
        surfaceTextureListener = this
        isOpaque = false
    }

    fun initRenderer(sharedContext: EglBase.Context) {
        if (initialized) return
        initialized = true
        eglRenderer.init(sharedContext, EglBase.CONFIG_PLAIN, GlRectDrawer())
        // 0f disables EglRenderer center-cropping so 100% of the wide-angle camera FOV is always preserved!
        eglRenderer.setLayoutAspectRatio(0f)
        if (isAvailable && surfaceTexture != null) {
            eglRenderer.createEglSurface(surfaceTexture)
        }
    }

    fun releaseRenderer() {
        if (!initialized) return
        initialized = false
        runCatching { eglRenderer.release() }
    }

    override fun onFrame(frame: VideoFrame) {
        if (initialized) {
            val rw = frame.rotatedWidth
            val rh = frame.rotatedHeight
            if (rw > 0 && rh > 0) {
                RoomCameraSessionManager.updateFrameDimensions(rw, rh)
            }
            eglRenderer.onFrame(frame)
        }
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, w: Int, h: Int) {
        if (initialized) {
            eglRenderer.createEglSurface(surface)
            eglRenderer.setLayoutAspectRatio(0f)
        }
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) {
        if (initialized) {
            eglRenderer.setLayoutAspectRatio(0f)
        }
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        if (initialized) {
            runCatching {
                val latch = java.util.concurrent.CountDownLatch(1)
                eglRenderer.releaseEglSurface { latch.countDown() }
                latch.await(300, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
        }
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
}
