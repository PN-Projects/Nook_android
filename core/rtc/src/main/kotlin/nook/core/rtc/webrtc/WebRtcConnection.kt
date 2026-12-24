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
import nook.core.rtc.quality.AudioProfile
import nook.core.rtc.quality.QualityTarget
import nook.core.rtc.quality.StatEntry
import nook.core.rtc.quality.StatsReader
import nook.core.rtc.quality.VideoCodec
import nook.core.rtc.quality.VideoStep
import nook.core.rtc.session.MediaKeys
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.CryptoOptions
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
import org.webrtc.RtpCapabilities
import org.webrtc.RtpParameters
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
 * - **Frame encryption (ADR-062):** every sender and receiver gets an enabled [MediaFrameProtection] cryptor before
 *   the first offer, and again after every remote description (a transceiver the partner's offer creates is
 *   protected before any of its frames can flow), so no audio or video frame is ever sent or played without the
 *   session's frame keys. Cryptors are never disabled: [close] disposes the peer connection first. Descriptions
 *   offering H.264 video are refused ([MediaSdp]), and audio asks for constant-bitrate Opus.
 * - **Transport (defence in depth):** DTLS-SRTP with AES-GCM suites preferred (the library cannot turn the
 *   classic AES-CM suite off; two Nook phones negotiate GCM), and RTP header extensions encrypted (RFC 6904), so
 *   the per-packet audio level (RFC 6464) is not visible on the path.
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
    private var protection: MediaFrameProtection? = null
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
    private var audioSender: RtpSender? = null
    private var capturing = false
    private var audioProfile = AudioProfile.SpeechStandard
    private var videoCodecs = MediaOptions.DEFAULT_VIDEO_CODECS

    /** The camera format: 720p, or 1080p while the adaptation is on the 1080p rung (section 4.3). */
    private var captureWidth = CAPTURE_WIDTH
    private var captureHeight = CAPTURE_HEIGHT

    @Volatile private var everConnected = false

    /** The congestion estimate was seeded for this call (CALL_QUALITY.md section 5); once only. */
    private var estimateSeeded = false

    /**
     * Which camera captures: set when the camera opens and by the camera thread after a switch. It picks the
     * encoder's degradation policy ([degradation]).
     */
    @Volatile private var frontCamera = true

    /**
     * Serializes each read-modify-write of the video sender's parameters (the session thread's [applyQuality] and the
     * camera thread's switch callback), and the peer connection's disposal, so a late camera callback never touches
     * a disposed sender.
     */
    private val senderLock = Any()

    /** Extra remote tracks beyond one audio and one video: never played (security review L1). */
    private val ignoredRemote = ArrayList<MediaStreamTrack>()

    override val hasCamera: Boolean get() = capturer != null
    private val audio = AudioRoute(context)

    @Volatile private var closed = false

    private fun start(config: IceConfig, media: MediaOptions): Boolean {
        audioProfile = media.audioProfile
        videoCodecs = media.videoCodecs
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
        // Fail closed: a call that cannot encrypt its frames does not start.
        protection = MediaFrameProtection.create(
            factory,
            onFailure = { if (!closed) events.onMediaProtectionFailed() },
            onPartnerFrames = { authentic -> if (!closed) events.onPartnerFrames(authentic) },
        ) ?: return false
        SessionChannel.entries.forEach { channel -> openChannel(channel) }
        // A quiet chat session (ADR-065) has no media sections at all: no track, no capture, no audio mode change.
        if (media.dataOnly) return protectTransceivers()
        addAudio()
        if (media.video && startCamera()) {
            videoSender = peer.addTrack(videoTrack, listOf(STREAM_ID))
        } else {
            peer.addTransceiver(
                MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY),
            )
        }
        if (!protectTransceivers()) return false
        preferVideoCodecsThatEncryptCleanly()
        audio.startCall()
        return true
    }

    /**
     * Every sender with a track and every receiver gets an enabled cryptor: before the first offer, and again after
     * each remote description (which can create transceivers). Already protected ones are skipped. False fails the
     * call.
     *
     * A sender without a track (the receive-only video slot of a call without a camera) sends no media at all, and
     * the library crashes on a cryptor for one (null track, found by FrameEncryptionLoopbackTest). Nook only ever
     * adds tracks with addTrack at setup, before this runs; attaching a track to an existing sender later is a
     * forbidden API (config/forbidden-apis.txt), so a track-less sender stays silent for the whole call.
     */
    private fun protectTransceivers(): Boolean {
        val guard = protection ?: return false
        return runCatching {
            peer.transceivers.all { transceiver ->
                val sender = transceiver.sender
                (sender.track() == null || guard.protect(sender)) && guard.protect(transceiver.receiver)
            }
        }.getOrDefault(false)
    }

    /**
     * Leaves H.264 and AV1 out of video negotiation: this library's frame decryption reads H.264 frames before
     * un-escaping them, so some frames would fail, and AV1 frames never rendered under it in the loopback test.
     * VP8 and VP9 are encrypted whole after their small header. If the preference
     * cannot be set, the description check in [describe] refuses the resulting offer: the call fails closed.
     */
    private fun preferVideoCodecsThatEncryptCleanly() {
        val video = MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO
        // Receiver capabilities: codec preferences are validated against what this phone can receive.
        val codecs = runCatching { factory.getRtpReceiverCapabilities(video).codecs }.getOrNull() ?: return
        val allowed = codecs.filterNot { codec ->
            ALLOWED_VIDEO_MIMES.none { it.equals(codec.mimeType, ignoreCase = true) } &&
                !codec.mimeType.startsWith(FLEXFEC_MIME, ignoreCase = true)
        }
        if (allowed.none { it.mimeType in CLEAN_VIDEO_MIMES }) return
        // The ranking's order (CodecRanking), then retransmission, redundancy and FEC entries as the library lists.
        val rank = { codec: RtpCapabilities.CodecCapability ->
            VideoCodec.ofMime(codec.mimeType)?.let(videoCodecs::indexOf)?.takeIf { it >= 0 } ?: videoCodecs.size
        }
        val preferred = allowed.sortedBy(rank)
        peer.transceivers.filter { it.mediaType == video }.forEach { quietly { it.setCodecPreferences(preferred) } }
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
            // Defence in depth under the frame encryption: AES-GCM SRTP suites offered and preferred (authenticated
            // encryption), no 32-bit-tag suite, and encrypted RTP header extensions so the audio level is not sent in
            // the clear.
            cryptoOptions = CryptoOptions.builder()
                .setEnableGcmCryptoSuites(true)
                .setEnableAes128Sha1_32CryptoCipher(false)
                .setEnableEncryptedRtpHeaderExtensions(true)
                .setRequireFrameEncryption(false) // Applies to the older FrameEncryptor API, not to FrameCryptor.
                .createCryptoOptions()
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
            audioSender = peer.addTrack(it, listOf(STREAM_ID))
        }
    }

    /** Front camera first. False when there is no usable camera (the call continues with audio). */
    private fun startCamera(): Boolean {
        val enumerator = Camera2Enumerator(context)
        val names = enumerator.deviceNames
        val name = names.firstOrNull(enumerator::isFrontFacing) ?: names.firstOrNull() ?: return false
        frontCamera = enumerator.isFrontFacing(name)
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

    /**
     * Creates a description, asks for constant-bitrate Opus, refuses it if it offers H.264 video ([MediaSdp]), sets
     * it as local and returns its SDP. Bounded by [SDP_TIMEOUT_MS] per step.
     */
    private suspend fun describe(create: (SdpObserver) -> Unit): Outcome<String> {
        val created = sdpCall<SessionDescription> { resume -> create(Observer(onCreate = resume)) }
            ?: return failure(ErrorCode.PEER_CONNECTION_FAILED)
        val sdp = MediaSdp.withOpusProfile(created.description, audioProfile)
        val clean = MediaSdp.encryptsCleanly(sdp) && MediaSdp.onlyVerifiedVideo(sdp) && MediaSdp.audioLeadsWithOpus(sdp)
        if (!clean) return failure(ErrorCode.CRYPTO_MEDIA_PROTECTION_FAILED)
        val local = SessionDescription(created.type, sdp)
        val set = sdpCall<Unit> { resume -> peer.setLocalDescription(Observer(onSet = resume), local) }
        return when {
            set == null -> failure(ErrorCode.PEER_CONNECTION_FAILED)
            // An answer completes negotiation on this side: the encoders it chose are checked here (R1).
            !sendsProtectedMedia() -> failure(ErrorCode.CRYPTO_MEDIA_PROTECTION_FAILED)
            else -> Outcome.Success(sdp)
        }
    }

    /**
     * Refuses a description offering H.264 video before applying it, then protects any transceiver it created
     * before returning, so none of its frames can flow without a cryptor. Bounded by [SDP_TIMEOUT_MS].
     */
    override suspend fun setRemoteDescription(isOffer: Boolean, sdp: String): Outcome<Unit> {
        if (closed) return failure(ErrorCode.PEER_CONNECTION_FAILED)
        if (!MediaSdp.encryptsCleanly(sdp) || !MediaSdp.audioLeadsWithOpus(sdp)) {
            return failure(ErrorCode.CRYPTO_MEDIA_PROTECTION_FAILED)
        }
        val type = if (isOffer) SessionDescription.Type.OFFER else SessionDescription.Type.ANSWER
        // This phone's encoder follows the partner's description: constant bitrate is applied here too, so a
        // partner build that forgot to ask for it cannot bring back size leakage of this phone's speech (N5). The
        // session verified the signed description's fingerprint before this call. The partner's own receive
        // preferences (bitrate, stereo) are kept (security review L4).
        val constant = MediaSdp.withSendingRules(sdp)
        val set = sdpCall<Unit> { resume ->
            peer.setRemoteDescription(Observer(onSet = resume), SessionDescription(type, constant))
        }
        return when {
            set == null -> failure(ErrorCode.PEER_CONNECTION_FAILED)
            closed || !protectTransceivers() || !sendsProtectedMedia() ->
                failure(ErrorCode.CRYPTO_MEDIA_PROTECTION_FAILED)
            else -> Outcome.Success(Unit)
        }
    }

    /**
     * What the encoders will really use, read back from the library after each description (security review L1,
     * R1): the first audio send codec must be Opus with constant bitrate and without DTX, and the first video send
     * codec VP8 or VP9, or the call fails closed. While negotiation is incomplete there may be no codecs yet, which
     * passes; once it is complete (signaling stable) the audio sender must report its codec.
     */
    private fun sendsProtectedMedia(): Boolean {
        val stable = runCatching { peer.signalingState() == PeerConnection.SignalingState.STABLE }.getOrDefault(false)
        // Every sender is judged (no early return), and once negotiation is complete a sender must report its codec.
        val audio = audioSender?.let { sender ->
            when (val codec = runCatching { sender.parameters.codecs.firstOrNull() }.getOrElse { return false }) {
                null -> !stable
                else -> codec.name.equals(OPUS, ignoreCase = true) &&
                    codec.parameters.orEmpty()["cbr"] == "1" && codec.parameters.orEmpty()["usedtx"] != "1"
            }
        } ?: true
        val video = videoSender?.let { sender ->
            when (val codec = runCatching { sender.parameters.codecs.firstOrNull() }.getOrElse { return false }) {
                null -> !stable
                else -> SENT_VIDEO_CODECS.any { it.equals(codec.name, ignoreCase = true) }
            }
        } ?: true
        return audio && video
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
        val limit = when {
            // A seek's urgent chunk waits behind whatever the stream channel already buffered: keep that short
            // (protocol review M3): about a quarter second at 4 Mbit/s, a few seconds at the in-call floor.
            channel == SessionChannel.Stream -> STREAM_BUFFER_LIMIT
            channel.maxFrame > SMALL_LIMIT_FRAME -> BULK_BUFFER_LIMIT
            else -> SMALL_BUFFER_LIMIT
        }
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
        if (enabled) camera.startCapture(captureWidth, captureHeight, CAPTURE_FPS) else camera.stopCapture()
        capturing = enabled
    }

    override fun switchCamera() {
        if (!closed && capturing) capturer?.switchCamera(switched)
    }

    /** On the camera thread: the policy follows the camera now capturing (CALL_QUALITY.md section 4.3). */
    private val switched = object : CameraVideoCapturer.CameraSwitchHandler {
        override fun onCameraSwitchDone(isFrontCamera: Boolean) {
            frontCamera = isFrontCamera
            synchronized(senderLock) {
                val sender = videoSender
                if (closed || sender == null) return
                runCatching {
                    val parameters = sender.parameters
                    parameters.degradationPreference = degradation()
                    sender.setParameters(parameters)
                }
            }
        }

        override fun onCameraSwitchError(error: String?) = Unit
    }

    /**
     * CALL_QUALITY.md section 4.3, "degradation policy by content", with the camera as the cue: the front camera
     * films a face, where detail matters more than the last few frames per second, so the encoder lowers the frame
     * rate a little before the resolution (BALANCED); the back camera films the room, a walk or a dance, where motion
     * matters, so the frame rate is kept and the resolution gives way first (MAINTAIN_FRAMERATE). The mapping is the
     * one the W3C "MediaStreamTrack Content Hints" draft gives for its "detail"/"motion" hints. The adaptation's
     * own rung (resolution, frame rate, bitrate) still bounds both; this only steers the encoder's own adaptation
     * under CPU or quality pressure inside that rung.
     */
    private fun degradation(): RtpParameters.DegradationPreference = if (frontCamera) {
        RtpParameters.DegradationPreference.BALANCED
    } else {
        RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
    }

    override fun setSpeakerphone(enabled: Boolean) {
        if (!closed) audio.setSpeakerphone(enabled)
    }

    /**
     * The adaptation's decision (CALL_QUALITY.md section 4.3). Video: the rung's bitrate and frame rate, its
     * resolution as a scale of the camera format (which moves to 1080p only on the 1080p rung), or no encoding at all
     * while paused. Audio: the bitrate within the profile; constant bitrate keeps every packet the same size at it.
     */
    override fun applyQuality(target: QualityTarget): Boolean {
        if (closed) return false
        val video = videoSender?.let { sender ->
            synchronized(senderLock) { runCatching { applyVideo(sender, target) }.getOrDefault(false) }
        }
        val audio = audioSender?.let { sender ->
            runCatching {
                val parameters = sender.parameters
                parameters.encodings.forEach { it.maxBitrateBps = target.audioBps }
                sender.setParameters(parameters)
            }.getOrDefault(false)
        }
        seedEstimate(target)
        return video != false && audio != false
    }

    /**
     * CALL_QUALITY.md section 5: "quality starts high instead of ramping from zero". The library's send-side estimate
     * otherwise starts low and climbs over several seconds, so a call opens blurred. Once per call, the estimate starts
     * at the bottom of the rung the adaptation chose for these conditions plus the voice, never above what it allows
     * (low-data mode or a cellular preset start lower). The library's congestion control (transport-wide feedback,
     * Google Congestion Control) then confirms that rate by probing or lowers it within a few round trips; voice is
     * protected by its own fixed reservation. Calls without video keep the library's default.
     */
    private fun seedEstimate(target: QualityTarget) {
        if (estimateSeeded || videoSender == null || target.videoStep == VideoStep.Paused) return
        estimateSeeded = true
        val start = target.videoStep.minBps + target.audioBps
        runCatching { peer.setBitrate(null, start, null) }
    }

    private fun applyVideo(sender: RtpSender, target: QualityTarget): Boolean {
        val step = target.videoStep
        val full = step == VideoStep.Fhd
        val (width, height) = if (full) FULL_WIDTH to FULL_HEIGHT else CAPTURE_WIDTH to CAPTURE_HEIGHT
        if (height != captureHeight) {
            captureWidth = width
            captureHeight = height
            if (capturing) capturer?.changeCaptureFormat(width, height, CAPTURE_FPS)
        }
        val parameters = sender.parameters
        parameters.degradationPreference = degradation()
        parameters.encodings.forEach { encoding ->
            encoding.active = step != VideoStep.Paused
            if (step != VideoStep.Paused) {
                encoding.maxBitrateBps = target.videoMaxBps
                encoding.maxFramerate = step.fps
                encoding.scaleResolutionDownBy = (captureHeight.toDouble() / step.height).coerceAtLeast(1.0)
            }
        }
        return sender.setParameters(parameters)
    }

    override fun protectMedia(keys: MediaKeys): Boolean = !closed && protection?.install(keys) == true

    override suspend fun selectedPath(): PathKind = stats()?.let(::pathOf) ?: PathKind.Unknown

    override suspend fun inboundMediaPackets(): Long = stats()?.let(::inboundPacketsOf) ?: -1L

    override suspend fun qualityReport(): Map<String, StatEntry>? = stats()?.let(::qualityOf)

    /** One stats report, bounded by [STATS_TIMEOUT_MS]; null when closed or late. */
    private suspend fun stats(): RTCStatsReport? {
        if (closed) return null
        return withTimeoutOrNull(STATS_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                peer.getStats { report -> if (continuation.isActive) continuation.resume(report) }
            }
        }
    }

    /**
     * Disposal order (upstream AppRTC client), after silencing capture (microphone muted, camera stopped) and
     * playback: channels, the peer connection (which releases its senders and tracks), then the frame cryptors and
     * their keys, the audio source, the camera, the video source and capture thread, the factory, and the audio
     * device last. Cryptors stay enabled until the peer connection is gone, so no frame ever passes unprotected
     * during teardown (ADR-062). Each step is isolated. Idempotent.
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
        quietly { remoteAudio?.setEnabled(false) }
        channels.values.forEach { channel ->
            quietly {
                channel.unregisterObserver()
                channel.close()
                channel.dispose()
            }
        }
        channels.clear()
        ignoredRemote.clear()
        quietly { synchronized(senderLock) { peer.dispose() } }
        // After the peer connection: the cryptors were enabled until no frame could pass (never disabled), and the
        // key provider holding the frame keys goes with them, before the factory and its threads.
        quietly { protection?.close() }
        protection = null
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

        /**
         * Runs on WebRTC's signaling thread, inside setRemoteDescription: nothing may throw back into native code
         * (security review L3). Protection is not done here: [setRemoteDescription] protects every transceiver
         * before it returns (one place, no race between two threads; security re-review N7), and nothing is played
         * before the session is confirmed, which needs that call to have succeeded.
         */
        override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) {
            if (closed) return
            runCatching { addRemoteTrack(receiver) }.onFailure { if (!closed) events.onMediaProtectionFailed() }
        }
    }

    private fun addRemoteTrack(receiver: RtpReceiver) {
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

    companion object {
        private const val STREAM_ID = "nook"
        private const val AUDIO_TRACK_ID = "nook-audio"
        private const val VIDEO_TRACK_ID = "nook-video"
        private const val CAPTURE_THREAD = "nook-capture"
        private const val CAPTURE_WIDTH = 1280
        private const val CAPTURE_HEIGHT = 720
        private const val CAPTURE_FPS = 30
        private const val FULL_WIDTH = 1920
        private const val FULL_HEIGHT = 1080
        private const val MAX_STATS_ENTRIES = 256
        private const val SDP_TIMEOUT_MS = 10_000L
        private const val STATS_TIMEOUT_MS = 2_000L
        private const val SMALL_LIMIT_FRAME = 4 * 1024
        private const val SMALL_BUFFER_LIMIT = 256L * 1024
        private const val BULK_BUFFER_LIMIT = 1024L * 1024
        private const val STREAM_BUFFER_LIMIT = 128L * 1024

        /**
         * An allow-list (security review R2): VP8 and VP9, the codecs shown to pass frame encryption, plus the
         * retransmission, redundancy and FEC entries. H.264 and AV1 do not pass it (ADR-062, ADR-063).
         */
        private val ALLOWED_VIDEO_MIMES = setOf("video/VP8", "video/VP9", "video/rtx", "video/red", "video/ulpfec")
        private const val FLEXFEC_MIME = "video/flexfec"
        private val CLEAN_VIDEO_MIMES = setOf("video/VP8", "video/VP9")
        private val SENT_VIDEO_CODECS = listOf("VP8", "VP9")
        private const val OPUS = "opus"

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

        /** Sum of packetsReceived over inbound RTP streams; counters only, nothing else is read. O(n) in the report. */
        internal fun inboundPacketsOf(report: RTCStatsReport): Long = report.statsMap.values
            .filter { it.type == "inbound-rtp" }
            .sumOf { (it.members["packetsReceived"] as? Number)?.toLong() ?: 0L }

        /**
         * The report reduced to the values quality reads ([StatsReader.KEYS]): addresses, ports and other network
         * identifiers are never copied out of the native report. Bounded to [MAX_STATS_ENTRIES] entries.
         */
        /** Through [StatsReader.sanitize]: allow-listed members only, under opaque identifiers, bounded. */
        internal fun qualityOf(report: RTCStatsReport): Map<String, StatEntry> = StatsReader.sanitize(
            report.statsMap.mapValues { (_, stats) -> StatEntry(stats.type, stats.members) },
            MAX_STATS_ENTRIES,
        )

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
        protection?.close() // After the peer connection, as in close().

        audioSource?.dispose()
        capturer?.dispose()
        videoSource?.dispose()
        textureHelper?.dispose()
        if (::factory.isInitialized) factory.dispose()
        if (::audioDevice.isInitialized) audioDevice.release()
        audio.endCall()
    }
}
