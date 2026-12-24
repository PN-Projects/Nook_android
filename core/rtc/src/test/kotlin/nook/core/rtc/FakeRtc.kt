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
import nook.core.rtc.quality.CodecSupport
import nook.core.rtc.quality.QualityTarget
import nook.core.rtc.quality.StatEntry
import nook.core.rtc.quality.VideoCodec
import nook.core.rtc.quality.VideoStep
import nook.core.rtc.session.MediaKeys
import nook.core.signaling.SessionNonce
import nook.core.signaling.VerifiedSignal

/**
 * An in-memory "network" joining two [FakeRtcEngine]s. Connectivity is established when the offerer applies the
 * answer (both sides then hold both descriptions); [breakLink] simulates a lost path and [connectable] = false an
 * impossible one (no candidate pair ever succeeds).
 */
class FakeNetwork {
    var connectable = true

    /** A man in the middle presents its own DTLS certificate: ICE works, DTLS fails. */
    var dtlsAttack = false

    /** Real stacks usually stay "connected" through an ICE restart: no new Connected event after a restart. */
    var silentRestart = false
    var path = PathKind.Direct

    /** What the congestion controller estimates for each phone's uplink, and the fraction of its packets lost. */
    var uplinkBps = 10_000_000.0
    var uplinkLoss = 0.0

    /** The candidate pair's consent answers (`responsesReceived`); null leaves the member out, as an old library. */
    var pairResponses: Long? = null

    /** Whether each report finds a consent check answered since the last one. */
    var responsesAdvance = true

    /** What the sender reports: the video codec in use and whether a hardware encoder runs it. */
    var sendingCodec = "video/VP9"
    var hardwareEncoder = true

    /** Every frame on a channel passes through here; return null to drop it. */
    var onFrame: (from: FakeConnection, channel: SessionChannel, frame: ByteArray) -> ByteArray? = { _, _, f -> f }
    internal val connections = ArrayList<FakeConnection>()
    private var fingerprintSeed = 0x10

    internal fun nextFingerprint(): ByteArray = ByteArray(32) { (fingerprintSeed + it).toByte() }.also {
        fingerprintSeed += 0x20
    }

    internal fun peerOf(connection: FakeConnection): FakeConnection? =
        connections.lastOrNull { it !== connection && !it.closed && it.engine !== connection.engine }

    internal fun negotiated(offerer: FakeConnection, restart: Boolean) {
        val answerer = peerOf(offerer) ?: return
        if (!connectable) return
        if (dtlsAttack) return listOf(offerer, answerer).forEach { it.dtlsFailed() }
        if (restart && silentRestart) return
        listOf(offerer, answerer).forEach { it.up() }
    }

    /** The path comes back on its own (no restart needed). */
    fun recover() {
        connections.filter { !it.closed }.forEach { it.up() }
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

    /** False models a phone without camera access: its connections cannot capture. */
    var cameraAvailable = true

    /** New connections refuse their frame keys (ADR-062 fail-closed path). */
    var refuseMediaKeys = false

    /** When false, partner frames are reported authentic only when a test says so ([FakeConnection.partnerFrames]). */
    var autoAuthentic = true

    /** New connections refuse remote descriptions ([FakeConnection.refuseDescriptions]). */
    var refuseDescriptionsNext = false

    /** This phone's hardware codecs, and the media options of the last connection opened. */
    var codecSupport: Map<VideoCodec, CodecSupport> = emptyMap()
    var lastMedia: MediaOptions? = null
        private set

    /** Extra lines this phone's descriptions carry (for example a media section a quiet session must refuse). */
    var sdpExtra = ""

    /** Restart offers take this long (a slow native createOffer, which blocks the session loop). */
    var restartOfferDelayMillis = 0L

    override fun videoCodecSupport(): Map<VideoCodec, CodecSupport> = codecSupport

    override fun open(config: IceConfig, media: MediaOptions, events: RtcEvents): Outcome<RtcConnection> {
        if (failOpen) return failure(ErrorCode.PEER_CONNECTION_FAILED)
        opened++
        lastMedia = media
        val connection = FakeConnection(this, network, events, network.nextFingerprint(), media.video)
        connection.refuseMediaKeys = refuseMediaKeys
        connection.autoAuthentic = autoAuthentic
        connection.refuseDescriptions = refuseDescriptionsNext
        network.connections += connection
        return Outcome.Success(connection)
    }
}

class FakeConnection(
    internal val engine: FakeRtcEngine,
    private val network: FakeNetwork,
    private val events: RtcEvents,
    private val fingerprint: ByteArray,
    private val videoRequested: Boolean = true,
) : RtcConnection {
    var closed = false
        private set
    var microphone = true
    var camera = true
    var speaker = false

    /** Every quality decision applied, in order. */
    val qualities = ArrayList<QualityTarget>()
    val quality: QualityTarget? get() = qualities.lastOrNull()
    val lowDataOn: Boolean get() = quality?.videoStep?.atOrBelow(VideoStep.Sd) == true
    var cameraSwitches = 0
    var restartOffers = 0
    val remoteCandidates = ArrayList<IceCandidate>()

    /** Copies of the installed frame keys (ADR-062); null until the session installs them. */
    var mediaSending: ByteArray? = null
        private set
    var mediaReceiving: ByteArray? = null
        private set

    /** Makes [protectMedia] refuse, like a native key provider that cannot take the keys. */
    var refuseMediaKeys = false

    /** Like a partner whose frames decrypt as soon as the keys are in (the real cryptor reports it on the first). */
    var autoAuthentic = true

    /** Whether the partner's packets keep arriving ([inboundMediaPackets] grows); false models a silent partner. */
    var mediaFlowing = true
    private var packets = 0L

    /** Makes [setRemoteDescription] refuse, like a description offering H.264 video (ADR-062). */
    var refuseDescriptions = false

    /** Simulates the native frame cryptor reporting repeated failures. */
    fun failMediaProtection() = events.onMediaProtectionFailed()

    /** Simulates the partner's frames starting ([authentic]) or stopping to pass decryption. */
    fun partnerFrames(authentic: Boolean) = events.onPartnerFrames(authentic)

    override fun protectMedia(keys: MediaKeys): Boolean {
        if (closed || refuseMediaKeys || mediaSending != null) return false
        mediaSending = keys.sending.read { it.copyOf() }
        mediaReceiving = keys.receiving.read { it.copyOf() }
        if (autoAuthentic) events.onPartnerFrames(true)
        return true
    }

    private var connected = false
    private var controlOpen = false
    private var generation = 0

    /** A minimal SDP that carries what Nook reads from it: the DTLS fingerprint and the ICE credentials. */
    fun sdp(kind: String): String {
        val hex = fingerprint.joinToString(":") { "%02X".format(it) }
        return "v=0\r\no=- $generation 2 IN IP4 0.0.0.0\r\ns=$kind\r\na=ice-ufrag:g$generation\r\n" +
            "a=fingerprint:sha-256 $hex\r\na=setup:actpass\r\n" + engine.sdpExtra
    }

    override suspend fun createOffer(iceRestart: Boolean): Outcome<String> {
        if (closed) return failure(ErrorCode.PEER_CONNECTION_FAILED)
        if (iceRestart) {
            generation++
            restartOffers++
            if (engine.restartOfferDelayMillis > 0) kotlinx.coroutines.delay(engine.restartOfferDelayMillis)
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
        if (refuseDescriptions) return failure(ErrorCode.CRYPTO_MEDIA_PROTECTION_FAILED)
        if (!isOffer) network.negotiated(this, restart = generation > 0)
        return Outcome.Success(Unit)
    }

    private fun gather() {
        // Real candidate lines carry their ICE generation's ufrag; the session drops stale generations by it.
        val ufrag = "ufrag g$generation"
        val host = "candidate:1 1 udp 2122260223 192.0.2.$generation 4000 typ host $ufrag"
        val reflexive = "candidate:2 1 udp 1686052607 198.51.100.1 4001 typ srflx $ufrag"
        events.onLocalCandidate(IceCandidate("0", 0, host))
        events.onLocalCandidate(IceCandidate("0", 0, reflexive))
        events.onGatheringComplete()
    }

    /** Continual gathering: one more candidate of the current generation (a new network on this phone). */
    fun trickle() {
        val line = "candidate:3 1 udp 2122260222 192.0.2.99 4002 typ host ufrag g$generation"
        events.onLocalCandidate(IceCandidate("0", 0, line))
    }

    override fun addRemoteCandidate(candidate: IceCandidate) {
        remoteCandidates += candidate
    }

    var receivingOn = true
    var canSendControl = true
    var cameraAvailable = engine.cameraAvailable

    /** As the real connection: a camera only when video was asked for and capture is possible. */
    override val hasCamera: Boolean get() = videoRequested && cameraAvailable

    override fun canSend(channel: SessionChannel): Boolean = !closed && connected && canSendControl

    override fun setReceiving(enabled: Boolean) {
        receivingOn = enabled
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

    internal fun dtlsFailed() {
        events.onTransportState(TransportState.DtlsFailed)
    }

    /** One data channel closes under the session (the others stay open). */
    fun closeChannel(channel: SessionChannel) {
        events.onChannelClosed(channel)
    }

    /** A duplicate or late open callback for the control channel. */
    fun reopenControl() {
        events.onChannelOpen(SessionChannel.Control)
    }

    /** A short interruption that recovers by itself. */
    fun blip() {
        events.onTransportState(TransportState.Disconnected)
        events.onTransportState(TransportState.Connected)
    }

    /** The path drops; Failed follows only when [fail] is called (real stacks report it seconds later). */
    fun disconnect() {
        connected = false
        events.onTransportState(TransportState.Disconnected)
    }

    fun failNow() {
        events.onTransportState(TransportState.Failed)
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

    /** The library refuses the next settings (setParameters returned false). */
    var refuseQuality = false

    override fun applyQuality(target: QualityTarget): Boolean {
        qualities += target
        return !refuseQuality
    }

    /** A report shaped like the native one, from the fake network's uplink; null while the path is down. */
    override suspend fun qualityReport(): Map<String, StatEntry>? {
        if (closed || !connected) return null
        return mapOf(
            "T" to StatEntry("transport", mapOf("selectedCandidatePairId" to "P")),
            "P" to StatEntry(
                "candidate-pair",
                buildMap {
                    put("availableOutgoingBitrate", network.uplinkBps)
                    put("currentRoundTripTime", 0.05)
                    val responses = network.pairResponses?.let { if (network.responsesAdvance) it + 1 else it }
                    network.pairResponses = responses
                    if (responses != null) put("responsesReceived", responses)
                },
            ),
            "R" to StatEntry("remote-inbound-rtp", mapOf("fractionLost" to network.uplinkLoss)),
            "V" to StatEntry(
                "outbound-rtp",
                mapOf("kind" to "video", "codecId" to "C", "powerEfficientEncoder" to network.hardwareEncoder),
            ),
            "C" to StatEntry("codec", mapOf("mimeType" to network.sendingCodec)),
        )
    }

    override suspend fun selectedPath(): PathKind = if (connected) network.path else PathKind.Unknown

    override suspend fun inboundMediaPackets(): Long {
        if (mediaFlowing) packets += PACKETS_PER_READ
        return packets
    }

    /** Closing releases capture, as the real connection does. */
    override fun close() {
        closed = true
        connected = false
        microphone = false
        camera = false
    }

    private companion object {
        const val PACKETS_PER_READ = 50L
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

    /** Messages matching this are held back (a slower broker) until [release]. */
    var hold: (SignalingMessage) -> Boolean = { false }

    /** Every send waits this long first (a slow or half-open broker). */
    var delayMillis = 0L

    /** A broken port (a bug below the session): every send throws. */
    var throwOnSend = false

    /** Sends that fail as the brokers would (for example every broker reconnecting): the code, or null to send. */
    var refuse: (SignalingMessage) -> ErrorCode? = { null }

    /** Stamps signals with the sender's time, as the real envelope does; null stamps 0. */
    var clock: nook.core.common.platform.NookClock? = null
    val delivered = ArrayList<VerifiedSignal>()
    private val held = ArrayList<VerifiedSignal>()
    private var counter = 1_000L
    private val inbox = MutableSharedFlow<VerifiedSignal>(extraBufferCapacity = 256)

    override val incoming: Flow<VerifiedSignal> = inbox

    override suspend fun send(message: SignalingMessage, nonce: SessionNonce): Outcome<Unit> {
        if (delayMillis > 0) kotlinx.coroutines.delay(delayMillis)
        check(!throwOnSend) { "fake port failure" }
        refuse(message)?.let { return failure(it) }
        sent += message
        val changed = tamper(message) ?: return Outcome.Success(Unit)
        // Counters are time-based and increasing per sender, as SignalingKeyring makes them.
        val signal = VerifiedSignal(DecodedSignal.Message(changed), nonce, counter++, clock?.nowEpochMillis() ?: 0)
        if (hold(changed)) held += signal else deliver(signal)
        return Outcome.Success(Unit)
    }

    private suspend fun deliver(signal: VerifiedSignal) {
        delivered += signal
        peer.inbox.emit(signal)
    }

    /** Delivers the held signals that match [which] (all by default), in order; the rest stay held. */
    suspend fun release(which: (SignalingMessage) -> Boolean = { true }) {
        val pending = held.filter { which((it.signal as DecodedSignal.Message).message) }
        held.removeAll(pending.toSet())
        pending.forEach { deliver(it) }
    }

    /** Delivers an earlier signal again, as a replaying broker would (signature and counter unchanged). */
    suspend fun replay(signal: VerifiedSignal) {
        peer.inbox.emit(signal)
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
