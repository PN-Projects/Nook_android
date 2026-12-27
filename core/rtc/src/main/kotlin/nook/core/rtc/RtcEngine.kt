package nook.core.rtc

import nook.core.common.result.Outcome
import nook.core.protocol.session.SessionChannel
import nook.core.protocol.signaling.IceCandidate
import nook.core.rtc.quality.AudioProcessing
import nook.core.rtc.quality.AudioProfile
import nook.core.rtc.quality.CodecSupport
import nook.core.rtc.quality.QualityTarget
import nook.core.rtc.quality.StatEntry
import nook.core.rtc.quality.VideoCodec
import nook.core.rtc.session.MediaKeys
import java.io.Closeable

/** One ICE server: STUN (no credentials) or a user-configured TURN server (ADR-007). */
class IceServer(val urls: List<String>, val username: String? = null, val credential: String? = null) {
    /** Credentials never appear in logs or diagnostics. */
    override fun toString(): String {
        val credentials = if (username != null) "with" else "no"
        return "IceServer(${urls.size} urls, $credentials credentials)"
    }
}

/**
 * The ICE configuration (ARCHITECTURE.md section 5): STUN servers from ADR-012 plus an optional TURN server. With
 * [relayOnly] this phone offers only relay candidates, so its own address is hidden from the partner; the partner's
 * address is hidden too only if the partner also turns relay-only on.
 */
class IceConfig(val servers: List<IceServer>, val relayOnly: Boolean = false) {
    override fun toString(): String = "IceConfig(${servers.size} servers, relayOnly=$relayOnly)"
}

/** How the media flows once connected (UX_SPEC.md section 3.4: "Direct or Relayed"). */
enum class PathKind { Unknown, Direct, Relayed }

/**
 * The transport's aggregate state, reduced from WebRTC's peer connection state. DtlsFailed: ICE connected but the
 * DTLS handshake failed, which means the certificate was not the one the signed signaling named (an attack or a
 * bug): a security event, never retried.
 */
enum class TransportState { New, Connecting, Connected, Disconnected, Failed, DtlsFailed, Closed }

/**
 * What to capture for a call and how to encode it: the Opus [audioProfile] goes into both descriptions at the start
 * (its bitrate then adapts within the profile), and [videoCodecs] is the receive preference order (CodecRanking).
 */
data class MediaOptions(
    val audio: Boolean = true,
    val video: Boolean = true,
    val audioProfile: AudioProfile = AudioProfile.SpeechStandard,
    val videoCodecs: List<VideoCodec> = DEFAULT_VIDEO_CODECS,
) {
    /**
     * A quiet session for chat (ADR-065): data channels only. No audio or video section is negotiated, the
     * microphone and camera are never touched, and the phone's audio mode is left alone.
     */
    val dataOnly: Boolean get() = !audio && !video

    companion object {
        val DEFAULT_VIDEO_CODECS = listOf(VideoCodec.Vp8, VideoCodec.Vp9)
        val DATA_ONLY = MediaOptions(audio = false, video = false)
    }
}

/**
 * Callbacks from the engine. They arrive on engine threads; the session posts them into its own serial queue and
 * never blocks here.
 */
interface RtcEvents {
    fun onLocalCandidate(candidate: IceCandidate)

    fun onGatheringComplete()

    fun onTransportState(state: TransportState)

    fun onChannelOpen(channel: SessionChannel)

    fun onChannelClosed(channel: SessionChannel)

    fun onChannelMessage(channel: SessionChannel, bytes: ByteArray)

    /** A message over the channel's maximum arrived and was dropped without being copied (a protocol violation). */
    fun onOversizeFrame(channel: SessionChannel) = Unit

    /**
     * This phone's frames could not be encrypted, or a remote track could not be protected (ADR-062): a security
     * event, and the session ends. No frame is ever sent or played unprotected in the meantime.
     */
    fun onMediaProtectionFailed() = Unit

    /**
     * The partner's frames started ([authentic] true) or stopped passing end-to-end decryption under this session's
     * frame keys (ADR-062). Reported on changes only, after the keys are installed.
     */
    fun onPartnerFrames(authentic: Boolean) = Unit
}

/**
 * Every method is a no-op (or returns a failure) after [close], so a late call from the session never touches
 * released native objects.
 *
 * One peer connection with Nook's negotiated data channels (fixed ids, created on both sides before the offer, so
 * nothing about them travels in-band) and the call's media tracks. Implemented over the native WebRTC library in
 * [nook.core.rtc.webrtc.WebRtcEngine] and by an in-memory fake in tests.
 */
interface RtcConnection : Closeable {
    /** Whether this connection can capture the camera at all (permission granted and a camera present). */
    val hasCamera: Boolean get() = true

    /** Creates the offer and sets it as the local description; returns its SDP. */
    suspend fun createOffer(iceRestart: Boolean): Outcome<String>

    /** Creates the answer to the remote offer and sets it as the local description; returns its SDP. */
    suspend fun createAnswer(): Outcome<String>

    suspend fun setRemoteDescription(isOffer: Boolean, sdp: String): Outcome<Unit>

    fun addRemoteCandidate(candidate: IceCandidate)

    /** Whether [send] on [channel] would accept a frame now (open, buffer under its limit). Checked before sealing. */
    fun canSend(channel: SessionChannel): Boolean

    /** Queues a frame on [channel]; false when the channel is not open or its buffer is over the limit. */
    fun send(channel: SessionChannel, frame: ByteArray): Boolean

    /**
     * Whether the partner's audio is played and video drawn. Off until mutual key confirmation, so nothing from an
     * unconfirmed peer reaches the speaker or screen.
     */
    fun setReceiving(enabled: Boolean)

    fun setMicrophoneEnabled(enabled: Boolean)

    fun setCameraEnabled(enabled: Boolean)

    fun switchCamera()

    /** Speakerphone or earpiece (UX_SPEC.md section 3.4, "speaker route"). */
    fun setSpeakerphone(enabled: Boolean)

    /**
     * Applies the adaptation's decision to the senders (CALL_QUALITY.md section 4.3): the video rung's bitrate,
     * frame rate and resolution (or no video at all when paused), and the audio bitrate within its profile.
     * False when the library refused a setting, so the caller applies the target again later (protocol review L6).
     */
    fun applyQuality(target: QualityTarget): Boolean

    /**
     * One statistics report reduced to the values quality reads (never addresses or identifiers of the network),
     * or null when closed or late.
     */
    suspend fun qualityReport(): Map<String, StatEntry>? = null

    /**
     * Installs this session's frame keys (ADR-062). Every audio and video frame is encrypted or dropped from the
     * moment the connection opens, so until this succeeds nothing is sent or played. False if the keys could not be
     * set: the session fails closed. The caller keeps and closes [keys].
     */
    fun protectMedia(keys: MediaKeys): Boolean

    /** Which kind of path the selected candidate pair uses; Unknown before connection. */
    suspend fun selectedPath(): PathKind

    /**
     * Audio and video RTP packets received so far (all receivers), or -1 when unknown. Counted before frame
     * decryption, so it tells "the partner's frames arrive but fail" from "nothing arrives" (ADR-062).
     */
    suspend fun inboundMediaPackets(): Long
}

/** Creates connections. One engine per process; the session owns at most one connection at a time. */
interface RtcEngine {
    fun open(config: IceConfig, media: MediaOptions, events: RtcEvents): Outcome<RtcConnection>

    /** This phone's hardware video codecs (CALL_QUALITY.md section 4.2); empty when unknown. */
    fun videoCodecSupport(): Map<VideoCodec, CodecSupport> = emptyMap()

    /** Where this phone's echo canceller, noise suppressor and gain control run (ADR-123); null when unknown. */
    fun audioProcessing(): AudioProcessing? = null
}
