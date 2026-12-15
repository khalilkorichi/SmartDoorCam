package com.example.smartdoorcam

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Log
import android.view.OrientationEventListener
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera1Enumerator
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Native Android WebRTC Publisher running on the Camera Node phone (e.g. Redmi 8A Dual).
 * Streams live hardware-encoded video + live microphone audio directly to the viewer over DTLS-SRTP,
 * and accepts encrypted DataChannel commands (`torch`, `switch_cam`, `quality_hd`, `quality_sd`, `bye`).
 */
class CameraNodeWebRtcPublisher(
    context: Context,
    private val cfg: ServerConfig,
    private val sessionId: String,
    initialFrontCamera: Boolean = false,
    initialHd: Boolean = true,
    private val onStateChanged: (connected: Boolean, frontCam: Boolean, torchOn: Boolean, hd: Boolean) -> Unit,
    private val onClosed: () -> Unit
) : Closeable {

    companion object {
        private const val TAG = "CamNodePublisher"
        private val initDone = AtomicBoolean(false)

        internal fun ensureFactoryInit(appCtx: Context) {
            if (initDone.compareAndSet(false, true)) {
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(appCtx)
                        .setEnableInternalTracer(false)
                        .createInitializationOptions()
                )
            }
        }

        internal fun defaultIceServers(): List<PeerConnection.IceServer> = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer()
        )
    }

    private val appCtx = context.applicationContext
    private val closed = AtomicBoolean(false)
    private val outSeq = AtomicInteger(0)
    private val remoteDescReady = AtomicBoolean(false)
    private val pendingRemoteIce = mutableListOf<IceCandidate>()
    @Volatile private var lastViewerSeq = -1
    @Volatile private var frontCamera = initialFrontCamera
    @Volatile private var hdMode = initialHd
    @Volatile private var torchEnabled = false
    @Volatile private var isConnected = false
    @Volatile private var connectedAtMs = 0L
    @Volatile private var disconnectedAtMs = 0L

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CamNodeWebRtcPub").apply { isDaemon = true }
    }
    private val signalExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CamNodePubSig").apply { isDaemon = true }
    }

    private var eglBase: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var videoCapturer: CameraVideoCapturer? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var dataChannel: DataChannel? = null
    private var orientationListener: OrientationEventListener? = null
    @Volatile private var currentDeviceOrientDeg: Int = 0

    fun start() {
        executor.execute {
            if (closed.get()) return@execute
            try {
                ensureFactoryInit(appCtx)
                val egl = EglBase.create()
                eglBase = egl

                val adm = JavaAudioDeviceModule.builder(appCtx)
                    .setUseHardwareAcousticEchoCanceler(true)
                    .setUseHardwareNoiseSuppressor(true)
                    .createAudioDeviceModule()

                val encoderFactory = DefaultVideoEncoderFactory(egl.eglBaseContext, true, true)
                val decoderFactory = DefaultVideoDecoderFactory(egl.eglBaseContext)

                val pcf = PeerConnectionFactory.builder()
                    .setAudioDeviceModule(adm)
                    .setVideoEncoderFactory(encoderFactory)
                    .setVideoDecoderFactory(decoderFactory)
                    .createPeerConnectionFactory()
                factory = pcf
                adm.release()

                val rtcConfig = PeerConnection.RTCConfiguration(defaultIceServers()).apply {
                    sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                    continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
                }

                val pc = pcf.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
                    override fun onIceCandidate(cand: IceCandidate) {
                        if (closed.get()) return
                        val msg = JSONObject()
                            .put("type", "ice")
                            .put("sdpMid", cand.sdpMid ?: "")
                            .put("sdpMLineIndex", cand.sdpMLineIndex)
                            .put("candidate", cand.sdp)
                        runCatching {
                            signalExecutor.execute {
                                if (closed.get()) return@execute
                                CameraNodeRelayClient.postEncryptedSignalSync(
                                    appCtx, cfg, sessionId, "camera", outSeq.getAndIncrement(), msg
                                )
                            }
                        }
                    }

                    override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
                        when (newState) {
                            PeerConnection.PeerConnectionState.CONNECTED -> {
                                isConnected = true
                                disconnectedAtMs = 0L
                                if (connectedAtMs == 0L) connectedAtMs = System.currentTimeMillis()
                                onStateChanged(true, frontCamera, torchEnabled, hdMode)
                            }
                            PeerConnection.PeerConnectionState.DISCONNECTED -> {
                                // Allow a 6s ICE recovery grace window for brief Wi-Fi micro-drops before tearing down
                                if (disconnectedAtMs == 0L) {
                                    disconnectedAtMs = System.currentTimeMillis()
                                    val stamp = disconnectedAtMs
                                    Thread({
                                        try { Thread.sleep(6_000L) } catch (_: InterruptedException) { return@Thread }
                                        if (!closed.get() && disconnectedAtMs == stamp) {
                                            close()
                                        }
                                    }, "CamNodeDiscGrace").apply { isDaemon = true; start() }
                                }
                            }
                            PeerConnection.PeerConnectionState.FAILED,
                            PeerConnection.PeerConnectionState.CLOSED -> {
                                close()
                            }
                            else -> {}
                        }
                    }

                    override fun onDataChannel(dc: DataChannel) {
                        attachDataChannel(dc)
                    }

                    override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
                    override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                        Log.i(TAG, "ICE state=$s")
                        if (s == PeerConnection.IceConnectionState.CONNECTED || s == PeerConnection.IceConnectionState.COMPLETED) {
                            isConnected = true
                            disconnectedAtMs = 0L
                            if (connectedAtMs == 0L) connectedAtMs = System.currentTimeMillis()
                            onStateChanged(true, frontCamera, torchEnabled, hdMode)
                        }
                    }
                    override fun onIceConnectionReceivingChange(b: Boolean) {}
                    override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
                    override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
                    override fun onAddStream(ms: MediaStream?) {}
                    override fun onRemoveStream(ms: MediaStream?) {}
                    override fun onRenegotiationNeeded() {}
                    override fun onAddTrack(r: RtpReceiver?, streams: Array<out MediaStream>?) {}
                }) ?: run {
                    close()
                    return@execute
                }
                peerConnection = pc

                // Local Camera Video Track
                val enumerator = if (Camera2Enumerator.isSupported(appCtx)) {
                    Camera2Enumerator(appCtx)
                } else {
                    Camera1Enumerator(true)
                }
                val camName = enumerator.deviceNames.firstOrNull {
                    if (frontCamera) enumerator.isFrontFacing(it) else enumerator.isBackFacing(it)
                } ?: enumerator.deviceNames.firstOrNull()

                if (camName != null) {
                    val capturer = enumerator.createCapturer(camName, null)
                    if (capturer != null) {
                        videoCapturer = capturer
                        val sth = SurfaceTextureHelper.create("CamNodeCapture", egl.eglBaseContext)
                        surfaceTextureHelper = sth
                        val vs = pcf.createVideoSource(capturer.isScreencast)
                        videoSource = vs
                        capturer.initialize(sth, appCtx, vs.capturerObserver)
                        val (w, h, fps) = if (hdMode) Triple(1280, 720, 20) else Triple(640, 360, 15)
                        capturer.startCapture(w, h, fps)
                        val vt = pcf.createVideoTrack("camnode_v0", vs)
                        vt.setEnabled(true)
                        videoTrack = vt
                    }
                }

                // Local Microphone Audio Track
                val audioConstraints = MediaConstraints().apply {
                    mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
                }
                val asrc = pcf.createAudioSource(audioConstraints)
                audioSource = asrc
                val at = pcf.createAudioTrack("camnode_a0", asrc)
                at.setEnabled(true)
                audioTrack = at

                // Real-time physical orientation sensor (works even with screen locked/off!)
                startOrientationMonitor()

                // Poll viewer Offer + ICE candidates cleanly via E2EE relay
                startSignalingPollLoop()
            } catch (e: Exception) {
                Log.w(TAG, "Publisher start error: ${e.message}")
                close()
            }
        }
    }

    private fun startOrientationMonitor() {
        runCatching {
            val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
            mainHandler.post {
                if (closed.get()) return@post
                val listener = object : OrientationEventListener(appCtx) {
                    override fun onOrientationChanged(orientation: Int) {
                        if (orientation == ORIENTATION_UNKNOWN || closed.get()) return
                        // Hysteresis quantization so angle never jitters near 45-degree boundaries
                        val quantized = when {
                            orientation >= 325 || orientation < 35 -> 0
                            orientation in 55..125 -> 90
                            orientation in 145..215 -> 180
                            orientation in 235..305 -> 270
                            else -> return
                        }
                        if (quantized != currentDeviceOrientDeg) {
                            currentDeviceOrientDeg = quantized
                            sendOrientationOverDataChannel(quantized)
                        }
                    }
                }
                if (listener.canDetectOrientation()) {
                    listener.enable()
                    orientationListener = listener
                }
            }
        }
    }

    private fun sendOrientationOverDataChannel(deg: Int) {
        // Compensate relative to standard portrait capture so viewer displays upright instantly!
        val corr = when (deg) {
            90 -> 270
            270 -> 90
            180 -> 180
            else -> 0
        }
        sendStatusOverDataChannel(
            JSONObject()
                .put("type", "orient")
                .put("deg", corr)
                .put("front", frontCamera)
        )
    }

    private fun attachDataChannel(dc: DataChannel) {
        dataChannel = dc
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(prev: Long) {}
            override fun onStateChange() {
                if (dc.state() == DataChannel.State.OPEN) {
                    sendOrientationOverDataChannel(currentDeviceOrientDeg)
                }
            }
            override fun onMessage(buf: DataChannel.Buffer) {
                if (closed.get() || buf.binary) return
                val bytes = ByteArray(buf.data.remaining())
                buf.data.get(bytes)
                val cmd = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull() ?: return
                handleRemoteCommand(cmd)
            }
        })
    }

    private fun handleRemoteCommand(cmd: JSONObject) {
        when (cmd.optString("cmd")) {
            "switch_cam" -> {
                videoCapturer?.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
                    override fun onCameraSwitchDone(isFront: Boolean) {
                        frontCamera = isFront
                        if (isFront) torchEnabled = false
                        onStateChanged(isConnected, frontCamera, torchEnabled, hdMode)
                    }
                    override fun onCameraSwitchError(err: String?) {}
                })
            }
            "torch" -> {
                val want = cmd.optBoolean("on", !torchEnabled)
                setTorchSafe(want)
                onStateChanged(isConnected, frontCamera, torchEnabled, hdMode)
            }
            "quality_hd" -> {
                hdMode = true
                runCatching { videoCapturer?.changeCaptureFormat(1280, 720, 20) }
                onStateChanged(isConnected, frontCamera, torchEnabled, hdMode)
            }
            "quality_sd" -> {
                hdMode = false
                runCatching { videoCapturer?.changeCaptureFormat(640, 360, 15) }
                onStateChanged(isConnected, frontCamera, torchEnabled, hdMode)
            }
            "bye" -> close()
        }
    }

    private fun setTorchSafe(enable: Boolean) {
        runCatching {
            val cm = appCtx.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
            val backId = cm.cameraIdList.firstOrNull { id ->
                val ch = cm.getCameraCharacteristics(id)
                ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK &&
                    ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return
            cm.setTorchMode(backId, enable)
            torchEnabled = enable
        }
    }

    private fun startSignalingPollLoop() {
        val startAt = System.currentTimeMillis()
        Thread({
            while (!closed.get()) {
                val now = System.currentTimeMillis()
                val elapsed = now - startAt
                if (!isConnected && elapsed > 45_000L) {
                    close()
                    break
                }
                // Once connected for > 20s with an open DataChannel, stop HTTP polling completely (DataChannel handles "bye")!
                val dcOpen = dataChannel?.state() == DataChannel.State.OPEN
                if (isConnected && connectedAtMs > 0L && (now - connectedAtMs) > 20_000L && dcOpen) {
                    break
                }
                val msgs = CameraNodeRelayClient.pollEncryptedSignalsSync(
                    appCtx, cfg, sessionId, "viewer", lastViewerSeq
                )
                for (m in msgs) {
                    if (m.seq > lastViewerSeq) lastViewerSeq = m.seq
                    handleViewerSignal(m.json)
                }
                val sleepMs = when {
                    isConnected && !dcOpen -> 10_000L
                    isConnected -> 2_000L
                    else -> 450L
                }
                try {
                    Thread.sleep(sleepMs)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "CamNodeSigPoll").apply { isDaemon = true; start() }
    }

    private fun handleViewerSignal(msg: JSONObject) {
        val pc = peerConnection ?: return
        when (msg.optString("type")) {
            "offer" -> {
                val sdp = msg.optString("sdp", "")
                if (sdp.isBlank()) return
                Log.i(TAG, "Received viewer offer (${sdp.length} chars)")
                val desc = SessionDescription(SessionDescription.Type.OFFER, sdp)
                pc.setRemoteDescription(simpleSdpObserver {
                    // Unified Plan: bind local video & audio tracks AFTER setRemoteDescription(offer)
                    // so they attach directly to the viewer's RECV_ONLY m-lines (answer = sendonly)!
                    videoTrack?.let { vt ->
                        runCatching { pc.addTrack(vt, listOf("camnode_stream")) }
                    }
                    audioTrack?.let { at ->
                        runCatching { pc.addTrack(at, listOf("camnode_stream")) }
                    }
                    remoteDescReady.set(true)
                    synchronized(pendingRemoteIce) {
                        for (c in pendingRemoteIce) pc.addIceCandidate(c)
                        pendingRemoteIce.clear()
                    }
                    pc.createAnswer(object : SdpObserver {
                        override fun onCreateSuccess(answer: SessionDescription) {
                            pc.setLocalDescription(simpleSdpObserver {
                                val out = JSONObject()
                                    .put("type", "answer")
                                    .put("sdp", answer.description)
                                runCatching {
                                    signalExecutor.execute {
                                        if (closed.get()) return@execute
                                        val ok = CameraNodeRelayClient.postEncryptedSignalSync(
                                            appCtx, cfg, sessionId, "camera", outSeq.getAndIncrement(), out
                                        )
                                        Log.i(TAG, "Posted camera answer ok=$ok")
                                    }
                                }
                            }, answer)
                        }
                        override fun onSetSuccess() {}
                        override fun onCreateFailure(err: String?) {
                            Log.w(TAG, "createAnswer failed: $err")
                            close()
                        }
                        override fun onSetFailure(err: String?) {}
                    }, MediaConstraints())
                }, desc)
            }
            "ice" -> {
                val cand = msg.optString("candidate", "")
                if (cand.isBlank()) return
                val ic = IceCandidate(msg.optString("sdpMid", ""), msg.optInt("sdpMLineIndex", 0), cand)
                if (remoteDescReady.get()) {
                    pc.addIceCandidate(ic)
                } else {
                    synchronized(pendingRemoteIce) { pendingRemoteIce.add(ic) }
                }
            }
            "bye" -> close()
        }
    }

    private fun simpleSdpObserver(onSetOk: () -> Unit = {}): SdpObserver = object : SdpObserver {
        override fun onCreateSuccess(p0: SessionDescription?) {}
        override fun onSetSuccess() { onSetOk() }
        override fun onCreateFailure(p0: String?) {}
        override fun onSetFailure(p0: String?) {}
    }

    fun sendStatusOverDataChannel(statusJson: JSONObject) {
        val dc = dataChannel ?: return
        if (dc.state() != DataChannel.State.OPEN) return
        val bytes = statusJson.toString().toByteArray(Charsets.UTF_8)
        runCatching { dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false)) }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        isConnected = false
        if (torchEnabled) setTorchSafe(false)
        runCatching {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                runCatching { orientationListener?.disable() }
                orientationListener = null
            }
        }
        executor.execute {
            runCatching { dataChannel?.close() }
            runCatching { videoCapturer?.stopCapture() }
            runCatching { videoCapturer?.dispose() }
            runCatching { surfaceTextureHelper?.dispose() }
            runCatching { videoSource?.dispose() }
            runCatching { audioSource?.dispose() }
            runCatching { peerConnection?.close() }
            runCatching { peerConnection?.dispose() }
            runCatching { factory?.dispose() }
            runCatching { eglBase?.release() }
            dataChannel = null
            videoCapturer = null
            surfaceTextureHelper = null
            videoSource = null
            audioSource = null
            peerConnection = null
            factory = null
            eglBase = null
            onClosed()
            signalExecutor.shutdownNow()
            executor.shutdown()
        }
    }
}
