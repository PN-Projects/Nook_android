package nook.core.rtc.webrtc

import android.content.Context
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.session.SessionChannel
import nook.core.rtc.IceConfig
import nook.core.rtc.MediaOptions
import nook.core.rtc.PathKind
import nook.core.rtc.RtcConnection
import nook.core.rtc.RtcEvents
import nook.core.rtc.TransportState
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStatsReport
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.EnumMap
import kotlin.coroutines.resume
import nook.core.protocol.signaling.IceCandidate as WireCandidate
import org.webrtc.IceCandidate as NativeCandidate

/**
 * One call's native objects. Everything is created in [open] and released in [close] in the documented order.
 *
 * - **Channels:** the seven Nook data channels are negotiated with fixed ids (PROTOCOL.md section 4) and created
 *   before the first offer, so no channel metadata travels in-band and later features never renegotiate.
 *   Unreliable channels use maxRetransmits 0. A frame larger than its channel's maximum, or a text message, is
 *   refused before it is copied and reported with onOversizeFrame; the session fails closed.
 * - **Back-pressure:** [send] refuses when a channel's buffered amount is over its limit (256 KiB for small
 *   channels, 1 MiB for bulk), so bulk data can never starve control and chat (call quality: audio first).
 * - **Media:** one audio track always; a camera track when [MediaOptions.video], otherwise a receive-only video
 *   transceiver so the partner's camera still shows. Hardware echo cancellation and noise suppression when the
 *   device has them. Turning the camera off stops capture, so the camera is released, not just muted.
 * - **Privacy:** relay-only mode offers only this phone's relay candidates, so the partner never learns this
 *   phone's addresses (the partner's are hidden only if the partner uses relay-only too); [selectedPath] reads
 *   only candidate types, never addresses.
 *
 * Callbacks arrive on WebRTC threads and are forwarded to [RtcEvents], which never blocks. Not for concurrent
 * [close] with other calls from several threads: the session drives it from one serial dispatcher.
 */
@Suppress("TooManyFunctions") // One method per RtcConnection operation plus the native observers.
internal class WebRtcConnection private constructor(
    private val context: Context,
    private val egl: EglBase,
    private val events: RtcEvents,
    private val local: ProxySink,
    private val remote: ProxySink,
) : RtcConnection {
    private lateinit var factory: PeerConnectionFactory
    private lateinit var audioDevice: JavaAudioDeviceModule
    private lateinit var peer: PeerConnection
    private val channels = EnumMap<SessionChannel, DataChannel>(SessionChannel::class.java)
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var capturer: CameraVideoCapturer? = null
    private var textureHelper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var remoteVideo: VideoTrack? = null
    private var remoteAudio: AudioTrack? = null

    /** Read on WebRTC's signaling thread: volatile so playback never starts on a stale value (review L-11). */
    @Volatile
    private var receiving = false
    private var iceConnected = false
    private var videoSender: RtpSender? = null
    private var capturing = false

    @Volatile private var everConnected = false

    /** Extra remote tracks beyond one audio and one video: never played (security review L1). */
    private val ignoredRemote = ArrayList<MediaStreamTrack>()

    override val hasCamera: Boolean get() = capturer != null
    private val audio = AudioRoute(context)

    @Volatile private var closed = false

    private fun start(config: IceConfig, media: MediaOptions): Boolean {
        audioDevice = JavaAudioDeviceModule.builder(context)
            .setUseHardwareAcousticEchoCanceler(JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported())
            .setUseHardwareNoiseSuppressor(JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported())
            .createAudioDeviceModule()
        factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(audioDevice)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
        peer = factory.createPeerConnection(rtcConfiguration(config), observer) ?: return false
        SessionChannel.entries.forEach { channel -> openChannel(channel) }
        addAudio()
        if (media.video && startCamera()) {
            videoSender = peer.addTrack(videoTrack, listOf(STREAM_ID))
        } else {
            peer.addTransceiver(
                MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY),
            )
        }
        audio.startCall()
        return true
    }

    private fun rtcConfiguration(config: IceConfig): PeerConnection.RTCConfiguration {
        val servers = config.servers.map { server ->
            PeerConnection.IceServer.builder(server.urls).apply {
                server.username?.let(::setUsername)
                server.credential?.let(::setPassword)
            }.createIceServer()
        }
        return PeerConnection.RTCConfiguration(servers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            // Relay-only: only TURN candidates are offered, so neither phone learns the other's address.
            iceTransportsType = if (config.relayOnly) {
                PeerConnection.IceTransportsType.RELAY
            } else {
                PeerConnection.IceTransportsType.ALL
            }
            // Keeps gathering on network changes so an ICE restart has fresh candidates (Wi-Fi to cellular).
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            keyType = PeerConnection.KeyType.ECDSA
            // Security: no TCP host candidates, so a call never opens a listening TCP socket on the phone's
            // interfaces (the E2E egress gate refuses any listening socket). Calls use UDP; TURN over TCP or TLS is
            // a relay port and is not affected by this policy.
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
        }
    }

    private fun openChannel(channel: SessionChannel) {
        val init = DataChannel.Init().apply {
            negotiated = true
            id = channel.id
            ordered = channel.ordered
            if (!channel.reliable) maxRetransmits = 0
        }
        val dataChannel = peer.createDataChannel(channel.label, init) ?: return
        dataChannel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) = Unit

            override fun onStateChange() {
                when (dataChannel.state()) {
                    DataChannel.State.OPEN -> events.onChannelOpen(channel)
                    DataChannel.State.CLOSED -> events.onChannelClosed(channel)
                    else -> Unit
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer) {
                val data = buffer.data
                // Bounded before copying: never allocate from a peer-controlled size above the channel maximum.
                if (!buffer.binary || data.remaining() > channel.maxFrame) return events.onOversizeFrame(channel)
                val bytes = ByteArray(data.remaining())
                data.get(bytes)
                events.onChannelMessage(channel, bytes)
            }
        })
        channels[channel] = dataChannel
    }

    private fun addAudio() {
        val source = factory.createAudioSource(MediaConstraints())
        audioSource = source
        audioTrack = factory.createAudioTrack(AUDIO_TRACK_ID, source).also {
            it.setEnabled(false) // Silence until the session confirms keys and enables it.
            peer.addTrack(it, listOf(STREAM_ID))
        }
    }

    /** Front camera first. False when there is no usable camera (the call continues with audio). */
    private fun startCamera(): Boolean {
        val enumerator = Camera2Enumerator(context)
        val names = enumerator.deviceNames
        val name = names.firstOrNull(enumerator::isFrontFacing) ?: names.firstOrNull() ?: return false
        val camera = enumerator.createCapturer(name, null) ?: return false
        val helper = SurfaceTextureHelper.create(CAPTURE_THREAD, egl.eglBaseContext) ?: run {
            camera.dispose()
            return false
        }
        val source = factory.createVideoSource(false)
        camera.initialize(helper, context, source.capturerObserver)
        // Capture starts only when the session enables the camera (after key confirmation), so the camera is not
        // even opened while the call is being set up.
        capturer = camera
        textureHelper = helper
        videoSource = source
        capturing = false
        videoTrack = factory.createVideoTrack(VIDEO_TRACK_ID, source).also {
            it.setEnabled(false)
            it.addSink(local)
        }
        return true
    }

    override suspend fun createOffer(iceRestart: Boolean): Outcome<String> {
        if (closed) return failure(ErrorCode.PEER_CONNECTION_FAILED)
        if (iceRestart) peer.restartIce()
        return describe { observer -> peer.createOffer(observer, MediaConstraints()) }
    }

    override suspend fun createAnswer(): Outcome<String> {
        if (closed) return failure(ErrorCode.PEER_CONNECTION_FAILED)
        return describe { observer -> peer.createAnswer(observer, MediaConstraints()) }
    }

    /** Creates a description, sets it as local and returns its SDP. Bounded by [SDP_TIMEOUT_MS]. */
    private suspend fun describe(create: (SdpObserver) -> Unit): Outcome<String> {
        val created = sdpCall<SessionDescription> { resume -> create(Observer(onCreate = resume)) }
            ?: return failure(ErrorCode.PEER_CONNECTION_FAILED)
        val set = sdpCall<Unit> { resume -> peer.setLocalDescription(Observer(onSet = resume), created) }
        return if (set == null) failure(ErrorCode.PEER_CONNECTION_FAILED) else Outcome.Success(created.description)
    }

    override suspend fun setRemoteDescription(isOffer: Boolean, sdp: String): Outcome<Unit> {
        if (closed) return failure(ErrorCode.PEER_CONNECTION_FAILED)
        val type = if (isOffer) SessionDescription.Type.OFFER else SessionDescription.Type.ANSWER
        val set = sdpCall<Unit> { resume ->
            peer.setRemoteDescription(Observer(onSet = resume), SessionDescription(type, sdp))
        }
        return if (set == null) failure(ErrorCode.PEER_CONNECTION_FAILED) else Outcome.Success(Unit)
    }

    private suspend fun <T> sdpCall(start: ((T?) -> Unit) -> Unit): T? = withTimeoutOrNull(SDP_TIMEOUT_MS) {
        suspendCancellableCoroutine { continuation ->
            start { value -> if (continuation.isActive) continuation.resume(value) }
        }
    }

    /** Adapts the callback interface; a failure resumes with null (the reason string may hold SDP: never logged). */
    private class Observer(
        private val onCreate: ((SessionDescription?) -> Unit)? = null,
        private val onSet: ((Unit?) -> Unit)? = null,
    ) : SdpObserver {
        override fun onCreateSuccess(description: SessionDescription) {
            onCreate?.invoke(description)
        }

        override fun onSetSuccess() {
            onSet?.invoke(Unit)
        }

        override fun onCreateFailure(reason: String?) {
            onCreate?.invoke(null)
        }

        override fun onSetFailure(reason: String?) {
            onSet?.invoke(null)
        }
    }

    override fun addRemoteCandidate(candidate: WireCandidate) {
        if (!closed) peer.addIceCandidate(NativeCandidate(candidate.mid, candidate.mLineIndex, candidate.line))
    }

    override fun canSend(channel: SessionChannel): Boolean {
        if (closed) return false
        val dataChannel = channels[channel] ?: return false
        val limit = if (channel.maxFrame > SMALL_LIMIT_FRAME) BULK_BUFFER_LIMIT else SMALL_BUFFER_LIMIT
        return dataChannel.state() == DataChannel.State.OPEN && dataChannel.bufferedAmount() <= limit
    }

    override fun send(channel: SessionChannel, frame: ByteArray): Boolean {
        if (!canSend(channel)) return false
        val dataChannel = channels[channel] ?: return false
        return dataChannel.send(DataChannel.Buffer(ByteBuffer.wrap(frame), true))
    }

    /** Partner audio is muted and partner video not forwarded to the screen until the session enables them. */
    override fun setReceiving(enabled: Boolean) {
        if (closed) return
        receiving = enabled
        remoteAudio?.setEnabled(enabled)
        remoteVideo?.let { track -> if (enabled) track.addSink(remote) else track.removeSink(remote) }
    }

    /** Two layers: the track stops sending and the recording itself is muted at the audio device. */
    override fun setMicrophoneEnabled(enabled: Boolean) {
        if (closed) return
        audioTrack?.setEnabled(enabled)
        audioDevice.setMicrophoneMute(!enabled)
    }

    /** Off stops capture, so the camera is released and its indicator goes away, not only the track muted. */
    override fun setCameraEnabled(enabled: Boolean) {
        val camera = capturer ?: return
        if (closed || enabled == capturing) return
        videoTrack?.setEnabled(enabled)
        if (enabled) camera.startCapture(CAPTURE_WIDTH, CAPTURE_HEIGHT, CAPTURE_FPS) else camera.stopCapture()
        capturing = enabled
    }

    override fun switchCamera() {
        if (!closed && capturing) capturer?.switchCamera(null)
    }

    override fun setSpeakerphone(enabled: Boolean) {
        if (!closed) audio.setSpeakerphone(enabled)
    }

    override fun setLowData(enabled: Boolean) {
        val sender = videoSender ?: return
        if (closed) return
        val parameters = sender.parameters
        parameters.encodings.forEach { encoding ->
            encoding.maxBitrateBps = if (enabled) LOW_DATA_VIDEO_BPS else null
            encoding.maxFramerate = if (enabled) LOW_DATA_FPS else null
            encoding.scaleResolutionDownBy = if (enabled) LOW_DATA_SCALE else null
        }
        sender.parameters = parameters
    }

    override suspend fun selectedPath(): PathKind {
        if (closed) return PathKind.Unknown
        val report = withTimeoutOrNull(STATS_TIMEOUT_MS) {
            suspendCancellableCoroutine<RTCStatsReport> { continuation ->
                peer.getStats { report -> if (continuation.isActive) continuation.resume(report) }
            }
        } ?: return PathKind.Unknown
        return pathOf(report)
    }

    /**
     * Disposal order (upstream AppRTC client), after silencing capture (microphone muted, camera stopped): channels,
     * the peer connection (which releases its senders and tracks), the audio source, the camera, the video source and
     * capture thread, the factory, and the audio device last. Each step is isolated. Idempotent.
     */
    override fun close() {
        if (closed) return
        closed = true
        local.target = null
        remote.target = null
        // Each native step is isolated (security review): one that throws never leaves the microphone or the
        // camera held by skipping the steps after it. Capture is silenced first, before any disposal.
        quietly { audioDevice.setMicrophoneMute(true) }
        quietly { if (capturing) capturer?.stopCapture() }
        quietly { remoteVideo?.removeSink(remote) }
        channels.values.forEach { channel ->
            quietly {
                channel.unregisterObserver()
                channel.close()
                channel.dispose()
            }
        }
        channels.clear()
        ignoredRemote.clear()
        quietly { peer.dispose() }
        // This class's own references to the local tracks (the senders released theirs with the peer).
        quietly { videoTrack?.removeSink(local) }
        quietly { videoTrack?.dispose() }
        quietly { audioTrack?.dispose() }
        quietly { audioSource?.dispose() }
        quietly { capturer?.dispose() }
        quietly { videoSource?.dispose() }
        quietly { textureHelper?.dispose() }
        quietly { factory.dispose() }
        quietly { audioDevice.release() }
        quietly { audio.endCall() }
    }

    private inline fun quietly(step: () -> Unit) {
        runCatching(step)
    }

    private val observer = object : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit

        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
            if (state == PeerConnection.IceConnectionState.CONNECTED ||
                state == PeerConnection.IceConnectionState.COMPLETED
            ) {
                iceConnected = true
            }
        }

        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            if (closed) return
            if (state == PeerConnection.PeerConnectionState.CONNECTED) everConnected = true
            events.onTransportState(
                when (state) {
                    PeerConnection.PeerConnectionState.NEW -> TransportState.New
                    PeerConnection.PeerConnectionState.CONNECTING -> TransportState.Connecting
                    PeerConnection.PeerConnectionState.CONNECTED -> TransportState.Connected
                    PeerConnection.PeerConnectionState.DISCONNECTED -> TransportState.Disconnected
                    // ICE had a working path, so the failure is DTLS refusing the partner's certificate.
                    PeerConnection.PeerConnectionState.FAILED ->
                        if (iceConnected && !everConnected) TransportState.DtlsFailed else TransportState.Failed
                    PeerConnection.PeerConnectionState.CLOSED -> TransportState.Closed
                },
            )
        }

        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
            if (!closed && state == PeerConnection.IceGatheringState.COMPLETE) events.onGatheringComplete()
        }

        override fun onIceCandidate(candidate: NativeCandidate) {
            if (closed) return
            events.onLocalCandidate(WireCandidate(candidate.sdpMid, candidate.sdpMLineIndex, candidate.sdp))
        }

        override fun onIceCandidatesRemoved(candidates: Array<out NativeCandidate>) = Unit

        override fun onAddStream(stream: MediaStream) = Unit

        override fun onRemoveStream(stream: MediaStream) = Unit

        // Negotiated channels only: a channel the partner opens in-band is refused.
        override fun onDataChannel(channel: DataChannel) {
            channel.close()
            channel.dispose()
        }

        override fun onRenegotiationNeeded() = Unit

        override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) {
            if (closed) return
            when (val track = receiver.track()) {
                is VideoTrack -> if (remoteVideo == null) {
                    remoteVideo = track
                    if (receiving) track.addSink(remote)
                } else {
                    ignoredRemote += track
                }
                is AudioTrack -> if (remoteAudio == null) {
                    remoteAudio = track
                    track.setEnabled(receiving)
                } else {
                    // Only the first audio track can ever play; anything else stays silent for the whole call.
                    track.setEnabled(false)
                    ignoredRemote += track
                }
                else -> Unit
            }
        }
    }

    companion object {
        private const val STREAM_ID = "nook"
        private const val AUDIO_TRACK_ID = "nook-audio"
        private const val VIDEO_TRACK_ID = "nook-video"
        private const val CAPTURE_THREAD = "nook-capture"
        private const val CAPTURE_WIDTH = 1280
        private const val CAPTURE_HEIGHT = 720
        private const val CAPTURE_FPS = 30
        private const val LOW_DATA_VIDEO_BPS = 150_000
        private const val LOW_DATA_FPS = 15
        private const val LOW_DATA_SCALE = 2.0
        private const val SDP_TIMEOUT_MS = 10_000L
        private const val STATS_TIMEOUT_MS = 2_000L
        private const val SMALL_LIMIT_FRAME = 4 * 1024
        private const val SMALL_BUFFER_LIMIT = 256L * 1024
        private const val BULK_BUFFER_LIMIT = 1024L * 1024

        fun open(
            context: Context,
            egl: EglBase,
            config: IceConfig,
            media: MediaOptions,
            events: RtcEvents,
            local: ProxySink,
            remote: ProxySink,
        ): WebRtcConnection? {
            val connection = WebRtcConnection(context, egl, events, local, remote)

            // Native setup can throw on broken devices (no audio, camera in use): fail this call, never the app.
            @Suppress("TooGenericExceptionCaught")
            val started = try {
                connection.start(config, media)
            } catch (_: RuntimeException) {
                false
            }
            if (!started) runCatching { connection.closePartial() }
            return connection.takeIf { started }
        }

        /** Candidate types only; the report's addresses are never read or kept. */
        internal fun pathOf(report: RTCStatsReport): PathKind {
            val stats = report.statsMap
            val pairId = stats.values.firstOrNull { it.type == "transport" }
                ?.members?.get("selectedCandidatePairId") as? String ?: return PathKind.Unknown
            val pair = stats[pairId]?.members ?: return PathKind.Unknown
            val types = listOf("localCandidateId", "remoteCandidateId").mapNotNull { key ->
                (pair[key] as? String)?.let { stats[it]?.members?.get("candidateType") as? String }
            }
            return when {
                types.isEmpty() -> PathKind.Unknown
                types.any { it == "relay" } -> PathKind.Relayed
                else -> PathKind.Direct
            }
        }
    }

    /** Releases whatever [start] managed to create before it failed. */
    private fun closePartial() {
        closed = true
        channels.values.forEach { it.dispose() }
        if (::peer.isInitialized) peer.dispose()
        audioSource?.dispose()
        capturer?.dispose()
        videoSource?.dispose()
        textureHelper?.dispose()
        if (::factory.isInitialized) factory.dispose()
        if (::audioDevice.isInitialized) audioDevice.release()
        audio.endCall()
    }
}
