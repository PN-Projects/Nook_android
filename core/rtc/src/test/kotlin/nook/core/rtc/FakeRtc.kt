package nook.core.rtc

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.session.SessionChannel
import nook.core.protocol.signaling.DecodedSignal
import nook.core.protocol.signaling.IceCandidate
import nook.core.protocol.signaling.SignalingMessage
import nook.core.signaling.SessionNonce
import nook.core.signaling.VerifiedSignal

/**
 * An in-memory "network" joining two [FakeRtcEngine]s. Connectivity is established when the offerer applies the
 * answer (both sides then hold both descriptions); [breakLink] simulates a lost path and [connectable] = false an
 * impossible one (no candidate pair ever succeeds).
 */
class FakeNetwork {
    var connectable = true
    var path = PathKind.Direct

    /** Every frame on a channel passes through here; return null to drop it. */
    var onFrame: (from: FakeConnection, channel: SessionChannel, frame: ByteArray) -> ByteArray? = { _, _, f -> f }
    internal val connections = ArrayList<FakeConnection>()
    private var fingerprintSeed = 0x10

    internal fun nextFingerprint(): ByteArray = ByteArray(32) { (fingerprintSeed + it).toByte() }.also {
        fingerprintSeed += 0x20
    }

    internal fun peerOf(connection: FakeConnection): FakeConnection? =
        connections.lastOrNull { it !== connection && !it.closed && it.engine !== connection.engine }

    internal fun negotiated(offerer: FakeConnection) {
        val answerer = peerOf(offerer) ?: return
        if (!connectable) return
        listOf(offerer, answerer).forEach { it.up() }
    }

    /** Delivers [frame] to the live connection opened by [engine], as a replaying attacker on the path would. */
    fun inject(engine: FakeRtcEngine, channel: SessionChannel, frame: ByteArray) {
        connections.lastOrNull { it.engine === engine && !it.closed }?.deliver(channel, frame)
    }

    fun breakLink() {
        connections.filter { !it.closed }.forEach { it.down() }
    }
}

class FakeRtcEngine(private val network: FakeNetwork) : RtcEngine {
    var opened = 0
        private set
    var failOpen = false

    override fun open(config: IceConfig, media: MediaOptions, events: RtcEvents): Outcome<RtcConnection> {
        if (failOpen) return failure(ErrorCode.PEER_CONNECTION_FAILED)
        opened++
        val connection = FakeConnection(this, network, events, network.nextFingerprint())
        network.connections += connection
        return Outcome.Success(connection)
    }
}

class FakeConnection(
    internal val engine: FakeRtcEngine,
    private val network: FakeNetwork,
    private val events: RtcEvents,
    private val fingerprint: ByteArray,
) : RtcConnection {
    var closed = false
        private set
    var microphone = true
    var camera = true
    var speaker = false
    var cameraSwitches = 0
    var restartOffers = 0
    val remoteCandidates = ArrayList<IceCandidate>()
    private var connected = false
    private var controlOpen = false
    private var generation = 0

    /** A minimal SDP that carries what Nook reads from it: the DTLS fingerprint and the ICE credentials. */
    fun sdp(kind: String): String {
        val hex = fingerprint.joinToString(":") { "%02X".format(it) }
        return "v=0\r\no=- $generation 2 IN IP4 0.0.0.0\r\ns=$kind\r\na=ice-ufrag:g$generation\r\n" +
            "a=fingerprint:sha-256 $hex\r\na=setup:actpass\r\n"
    }

    override suspend fun createOffer(iceRestart: Boolean): Outcome<String> {
        if (closed) return failure(ErrorCode.PEER_CONNECTION_FAILED)
        if (iceRestart) {
            generation++
            restartOffers++
        }
        gather()
        return Outcome.Success(sdp("offer"))
    }

    override suspend fun createAnswer(): Outcome<String> {
        if (closed) return failure(ErrorCode.PEER_CONNECTION_FAILED)
        gather()
        return Outcome.Success(sdp("answer"))
    }

    override suspend fun setRemoteDescription(isOffer: Boolean, sdp: String): Outcome<Unit> {
        if (closed) return failure(ErrorCode.PEER_CONNECTION_FAILED)
        if (!isOffer) network.negotiated(this)
        return Outcome.Success(Unit)
    }

    private fun gather() {
        events.onLocalCandidate(IceCandidate("0", 0, "candidate:1 1 udp 2122260223 192.0.2.$generation 4000 typ host"))
        events.onLocalCandidate(IceCandidate("0", 0, "candidate:2 1 udp 1686052607 198.51.100.1 4001 typ srflx"))
        events.onGatheringComplete()
    }

    override fun addRemoteCandidate(candidate: IceCandidate) {
        remoteCandidates += candidate
    }

    override fun send(channel: SessionChannel, frame: ByteArray): Boolean {
        val open = connected && (channel != SessionChannel.Control || controlOpen)
        if (closed || !open) return false
        val peer = network.peerOf(this) ?: return false
        val delivered = network.onFrame(this, channel, frame.copyOf()) ?: return true
        peer.deliver(channel, delivered)
        return true
    }

    internal fun deliver(channel: SessionChannel, frame: ByteArray) {
        if (!closed && connected) events.onChannelMessage(channel, frame)
    }

    internal fun up() {
        if (closed) return
        connected = true
        events.onTransportState(TransportState.Connected)
        if (!controlOpen) {
            controlOpen = true
            events.onChannelOpen(SessionChannel.Control)
        }
    }

    internal fun down() {
        connected = false
        events.onTransportState(TransportState.Disconnected)
        events.onTransportState(TransportState.Failed)
    }

    override fun setMicrophoneEnabled(enabled: Boolean) {
        microphone = enabled
    }

    override fun setCameraEnabled(enabled: Boolean) {
        camera = enabled
    }

    override fun switchCamera() {
        cameraSwitches++
    }

    override fun setSpeakerphone(enabled: Boolean) {
        speaker = enabled
    }

    override suspend fun selectedPath(): PathKind = if (connected) network.path else PathKind.Unknown

    override fun close() {
        closed = true
        connected = false
    }
}

/**
 * Two signaling ports joined back to back, as the real SignalingChannel delivers them after verification. [tamper]
 * models what a broker could do if it could forge signatures (it cannot; the tests show the session layer would
 * still catch the forgery) and returning null drops a message.
 */
class FakeSignaling : SignalingPort {
    lateinit var peer: FakeSignaling
    val sent = ArrayList<SignalingMessage>()
    var tamper: (SignalingMessage) -> SignalingMessage? = { it }
    private var counter = 0L
    private val inbox = MutableSharedFlow<VerifiedSignal>(extraBufferCapacity = 256)

    override val incoming: Flow<VerifiedSignal> = inbox

    override suspend fun send(message: SignalingMessage, nonce: SessionNonce): Outcome<Unit> {
        sent += message
        val delivered = tamper(message) ?: return Outcome.Success(Unit)
        peer.inbox.emit(VerifiedSignal(DecodedSignal.Message(delivered), nonce, counter++, 0))
        return Outcome.Success(Unit)
    }

    companion object {
        fun pair(): Pair<FakeSignaling, FakeSignaling> {
            val a = FakeSignaling()
            val b = FakeSignaling()
            a.peer = b
            b.peer = a
            return a to b
        }
    }
}
