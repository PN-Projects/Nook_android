package nook.core.rtc

import nook.core.common.result.Outcome
import nook.core.protocol.session.SessionChannel
import nook.core.protocol.signaling.IceCandidate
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

/** What to capture for a call. */
data class MediaOptions(val audio: Boolean = true, val video: Boolean = true)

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

    /** Low-data mode (FR-CALL-2): caps video bitrate and resolution; audio is never reduced. */
    fun setLowData(enabled: Boolean)

    /** Which kind of path the selected candidate pair uses; Unknown before connection. */
    suspend fun selectedPath(): PathKind
}

/** Creates connections. One engine per process; the session owns at most one connection at a time. */
interface RtcEngine {
    fun open(config: IceConfig, media: MediaOptions, events: RtcEvents): Outcome<RtcConnection>
}
