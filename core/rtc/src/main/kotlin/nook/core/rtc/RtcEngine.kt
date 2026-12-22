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
 * [relayOnly] the engine offers only relay candidates, hiding both phones' addresses from each other.
 */
class IceConfig(val servers: List<IceServer>, val relayOnly: Boolean = false) {
    override fun toString(): String = "IceConfig(${servers.size} servers, relayOnly=$relayOnly)"
}

/** How the media flows once connected (UX_SPEC.md section 3.4: "Direct or Relayed"). */
enum class PathKind { Unknown, Direct, Relayed }

/** The transport's aggregate state, reduced from WebRTC's peer connection state. */
enum class TransportState { New, Connecting, Connected, Disconnected, Failed, Closed }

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
}

/**
 * One peer connection with Nook's negotiated data channels (fixed ids, created on both sides before the offer, so
 * nothing about them travels in-band) and the call's media tracks. Implemented over the native WebRTC library in
 * [nook.core.rtc.webrtc.WebRtcEngine] and by an in-memory fake in tests.
 */
interface RtcConnection : Closeable {
    /** Creates the offer and sets it as the local description; returns its SDP. */
    suspend fun createOffer(iceRestart: Boolean): Outcome<String>

    /** Creates the answer to the remote offer and sets it as the local description; returns its SDP. */
    suspend fun createAnswer(): Outcome<String>

    suspend fun setRemoteDescription(isOffer: Boolean, sdp: String): Outcome<Unit>

    fun addRemoteCandidate(candidate: IceCandidate)

    /** Queues a frame on [channel]; false when the channel is not open or its buffer is over the limit. */
    fun send(channel: SessionChannel, frame: ByteArray): Boolean

    fun setMicrophoneEnabled(enabled: Boolean)

    fun setCameraEnabled(enabled: Boolean)

    fun switchCamera()

    /** Speakerphone or earpiece (UX_SPEC.md section 3.4, "speaker route"). */
    fun setSpeakerphone(enabled: Boolean)

    /** Which kind of path the selected candidate pair uses; Unknown before connection. */
    suspend fun selectedPath(): PathKind
}

/** Creates connections. One engine per process; the session owns at most one connection at a time. */
interface RtcEngine {
    fun open(config: IceConfig, media: MediaOptions, events: RtcEvents): Outcome<RtcConnection>
}
