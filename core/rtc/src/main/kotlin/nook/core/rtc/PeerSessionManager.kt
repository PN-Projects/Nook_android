package nook.core.rtc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import nook.core.common.error.ErrorCode
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.crypto.SecretBytes
import nook.core.crypto.identity.IdentityFingerprint
import nook.core.crypto.identity.LocalIdentityKeys
import nook.core.crypto.session.SessionRole
import nook.core.protocol.ProtocolVersion
import nook.core.protocol.WireBytes
import nook.core.protocol.session.CallMediaState
import nook.core.protocol.session.Capabilities
import nook.core.protocol.session.ChannelFrames
import nook.core.protocol.session.ControlCodec
import nook.core.protocol.session.ControlMessage
import nook.core.protocol.session.DecodedControl
import nook.core.protocol.session.FrameKind
import nook.core.protocol.session.HandshakeCodec
import nook.core.protocol.session.HandshakeMessage
import nook.core.protocol.session.SessionChannel
import nook.core.protocol.signaling.ByeReason
import nook.core.protocol.signaling.DecodedSignal
import nook.core.protocol.signaling.FingerprintAlgorithm
import nook.core.protocol.signaling.HelloIntent
import nook.core.protocol.signaling.IceCandidate
import nook.core.protocol.signaling.SessionDescription
import nook.core.protocol.signaling.SignalingBodies
import nook.core.protocol.signaling.SignalingMessage
import nook.core.rtc.session.EstablishedSession
import nook.core.rtc.session.HandshakeParameters
import nook.core.rtc.session.SdpFingerprint
import nook.core.rtc.session.SessionHandshake
import nook.core.signaling.SessionNonce
import nook.core.signaling.VerifiedSignal
import java.io.Closeable
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The Peer Session Manager's states (ARCHITECTURE.md section 5). */
enum class PeerState { Idle, Preparing, Signaling, Connecting, Connected, Degraded, Reconnecting, Closing, Failed }

/** Why the last call ended, for the UI's one-line explanation. */
enum class CallEnd { None, YouHungUp, PartnerHungUp, PartnerDeclined, PartnerBusy, NoAnswer, Failed }

/** Everything the call UI shows, as one immutable value (UX_SPEC.md sections 3.3 and 3.4). */
data class CallView(
    val state: PeerState = PeerState.Idle,
    /** The partner is calling and waiting for this phone to join. */
    val incomingCall: Boolean = false,
    val path: PathKind = PathKind.Unknown,
    val local: CallMediaState = CallMediaState(microphoneOn = true, cameraOn = true),
    val partner: CallMediaState? = null,
    val speakerphone: Boolean = true,
    val connectedAtMillis: Long? = null,
    val lastEnd: CallEnd = CallEnd.None,
    val error: ErrorCode? = null,
    /** A check that protects the session failed (signature, fingerprint, handshake): shown as a security notice. */
    val securityAlert: Boolean = false,
)

/** Signed, sealed signaling with the pinned partner (core:signaling's SignalingChannel in the app). */
interface SignalingPort {
    val incoming: Flow<VerifiedSignal>

    suspend fun send(message: SignalingMessage, nonce: SessionNonce): Outcome<Unit>
}

/**
 * The material a session needs, unlocked for one attempt and closed when it ends: this phone's identity keys, the
 * pinned partner's public keys and the relationship secret from pairing.
 */
class PeerIdentity(
    val local: LocalIdentityKeys,
    partnerSigningKey: ByteArray,
    partnerAgreementKey: ByteArray,
    val relationshipSecret: SecretBytes,
) : Closeable {
    val partnerSigningKey: ByteArray = partnerSigningKey.copyOf()
    val partnerAgreementKey: ByteArray = partnerAgreementKey.copyOf()

    /** Glare rule (ARCHITECTURE.md section 5): the phone whose identity sorts lower is the offerer. */
    val isOfferer: Boolean =
        local.fingerprint.toHex() < IdentityFingerprint.of(partnerSigningKey, partnerAgreementKey).toHex()

    override fun close() {
        local.close()
        relationshipSecret.close()
    }

    override fun toString(): String = "PeerIdentity(redacted)"
}

/** Timeouts and limits from PROTOCOL.md section 3. */
data class SessionTimeouts(
    val signaling: Duration = 45.seconds,
    val ice: Duration = 30.seconds,
    val handshake: Duration = 10.seconds,
    val ring: Duration = 45.seconds,
    val degradedGrace: Duration = 5.seconds,
    val reconnectCap: Duration = 60.seconds,
    val maxReconnects: Int = 3,
    val candidateBatchDelay: Duration = 150.milliseconds,
)

/**
 * The Peer Session Manager (ARCHITECTURE.md section 5, PROTOCOL.md section 3, ADR-060). It owns the only peer
 * connection and drives it as a state machine from three inputs: the person (call, join, decline, hang up, media
 * controls), verified signaling from the pinned partner, and engine callbacks.
 *
 * - **Consent:** a session starts only when both phones said so: one calls (Hello), the other joins (Hello with the
 *   same nonce). An Offer without that is ignored. When both call at once, the offerer's nonce wins (glare rule).
 * - **Binding:** each description must carry the DTLS fingerprint its signed envelope names; the application
 *   handshake then binds both fingerprints, the nonce, both identities and the relationship secret. Any failure
 *   ends the session with [CallView.securityAlert] set and is never retried silently.
 * - **Isolation:** until the handshake completes only handshake frames are accepted, and only on the control
 *   channel; then each side sends a sealed Ready and accepts nothing else until it has opened the partner's Ready
 *   (mutual key confirmation, so a partner with a different relationship secret never reaches Connected).
 * - **Timeouts and reconnect:** signaling 45 s, ICE 30 s, handshake 10 s, each with its own code. A lost transport
 *   is restarted by the offerer with ICE restart, with exponential back-off and jitter capped at 60 s, at most
 *   [SessionTimeouts.maxReconnects] times; then the session fails visibly.
 *
 * Concurrency: every event goes through one bounded queue consumed by a single coroutine in [scope] (which must be
 * a serial dispatcher), so state is never shared across threads. Engine callbacks never block; if the queue
 * overflows, the session fails with PLATFORM_RESOURCE_EXHAUSTED instead of dropping protocol events.
 */
// The state machine is one cohesive unit; splitting it would scatter the transitions it has to keep consistent.
@Suppress("TooManyFunctions", "LargeClass")
class PeerSessionManager(
    private val scope: CoroutineScope,
    private val signaling: SignalingPort,
    private val engine: RtcEngine,
    private val identity: suspend () -> Outcome<PeerIdentity>,
    private val iceConfig: suspend () -> IceConfig,
    private val clock: NookClock,
    private val random: SecureRandomSource,
    private val appVersionCode: Long,
    private val timeouts: SessionTimeouts = SessionTimeouts(),
) {
    private sealed interface Event {
        data class Command(val command: UserCommand) : Event

        data class Signal(val signal: VerifiedSignal) : Event

        data class Engine(val attempt: Int, val event: EngineEvent) : Event

        data class Timeout(val attempt: Int, val kind: TimerKind) : Event

        data object Overflow : Event
    }

    private sealed interface UserCommand {
        data object Call : UserCommand
        data object Decline : UserCommand
        data object Hangup : UserCommand
        data class Microphone(val on: Boolean) : UserCommand
        data class Camera(val on: Boolean) : UserCommand
        data object SwitchCamera : UserCommand
        data class Speaker(val on: Boolean) : UserCommand
    }

    private sealed interface EngineEvent {
        data class Candidate(val candidate: IceCandidate) : EngineEvent
        data object GatheringDone : EngineEvent
        data class Transport(val state: TransportState) : EngineEvent
        data class ChannelOpen(val channel: SessionChannel) : EngineEvent
        data class ChannelClosed(val channel: SessionChannel) : EngineEvent
        data class Message(val channel: SessionChannel, val bytes: ByteArray) : EngineEvent
        data object FlushCandidates : EngineEvent
    }

    private enum class TimerKind { Signaling, Ice, Handshake, Ring, Degraded, Restart }

    /** One attempt to establish (and keep) a session under one nonce. */
    private inner class Attempt(val id: Int, var nonce: SessionNonce, val peer: PeerIdentity) {
        val offerer = peer.isOfferer
        var partnerJoined = false
        var connection: RtcConnection? = null
        var localFingerprint: ByteArray? = null
        var remoteFingerprint: ByteArray? = null
        var remoteDescriptionSet = false
        var awaitingAnswer = false
        val pendingRemote = ArrayDeque<IceCandidate>()
        val outgoing = ArrayList<IceCandidate>()
        var flushScheduled = false
        var handshake: SessionHandshake? = null
        var handshakeCounterIn = 0L
        var handshakeCounterOut = 0L
        var session: EstablishedSession? = null
        var confirmed = false
        var reconnects = 0
        var timer: Job? = null
        var timerKind: TimerKind? = null
        var partnerMinor = 0
        var partnerCaps: Capabilities? = null

        fun close() {
            timer?.cancel()
            handshake?.close()
            session?.cipher?.close()
            connection?.close()
            peer.close()
        }
    }

    private val events = Channel<Event>(EVENT_CAPACITY)
    private val viewState = MutableStateFlow(CallView())
    private var attempt: Attempt? = null
    private var attemptIds = 0
    private var incomingNonce: SessionNonce? = null
    private var ringTimer: Job? = null
    private var started = false

    val view: StateFlow<CallView> = viewState.asStateFlow()

    /** Starts consuming events. Call once. */
    fun start() {
        check(!started) { "Invariant: session manager started once" }
        started = true
        scope.launch { for (event in events) handleSafely(event) }
        scope.launch { signaling.incoming.collect { post(Event.Signal(it)) } }
    }

    fun call() = post(Event.Command(UserCommand.Call))

    fun decline() = post(Event.Command(UserCommand.Decline))

    fun hangup() = post(Event.Command(UserCommand.Hangup))

    fun setMicrophone(on: Boolean) = post(Event.Command(UserCommand.Microphone(on)))

    fun setCamera(on: Boolean) = post(Event.Command(UserCommand.Camera(on)))

    fun switchCamera() = post(Event.Command(UserCommand.SwitchCamera))

    fun setSpeakerphone(on: Boolean) = post(Event.Command(UserCommand.Speaker(on)))

    private fun post(event: Event) {
        if (!events.trySend(event).isSuccess) events.trySend(Event.Overflow)
    }

    /**
     * A bug in one transition must not kill the loop (that would leave the call stuck with no way to hang up): the
     * current attempt fails closed with PLATFORM_INTERNAL and its keys are zeroed; the manager stays usable.
     */
    // Deliberately broad: any unexpected exception ends only the current attempt. Cancellation still propagates.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun handleSafely(event: Event) {
        try {
            handle(event)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            attempt?.let { fail(it, ErrorCode.PLATFORM_INTERNAL) }
        }
    }

    private suspend fun handle(event: Event) {
        when (event) {
            is Event.Command -> onCommand(event.command)
            is Event.Signal -> onSignal(event.signal)
            is Event.Engine -> if (event.attempt == attempt?.id) onEngine(attempt!!, event.event)
            is Event.Timeout -> onTimeout(event)
            Event.Overflow -> attempt?.let { fail(it, ErrorCode.PLATFORM_RESOURCE_EXHAUSTED) }
        }
    }

    // ---- The person -----------------------------------------------------------------------------------------------

    private suspend fun onCommand(command: UserCommand) {
        when (command) {
            UserCommand.Call -> startOrJoin()
            UserCommand.Decline -> incomingNonce?.let { nonce ->
                signaling.send(SignalingMessage.Bye(ByeReason.Declined), nonce)
                clearIncoming()
            }
            UserCommand.Hangup -> attempt?.let { current ->
                current.session?.let { sendControl(current, ControlMessage.Hangup) }
                signaling.send(SignalingMessage.Bye(ByeReason.Hangup), current.nonce)
                end(current, CallEnd.YouHungUp)
            }
            is UserCommand.Microphone -> updateLocalMedia { it.copy(microphoneOn = command.on) }
            is UserCommand.Camera -> updateLocalMedia { it.copy(cameraOn = command.on) }
            UserCommand.SwitchCamera -> attempt?.connection?.switchCamera()
            is UserCommand.Speaker -> {
                viewState.update { it.copy(speakerphone = command.on) }
                attempt?.connection?.setSpeakerphone(command.on)
            }
        }
    }

    private suspend fun startOrJoin() {
        if (attempt != null) return
        val peer = when (val loaded = identity()) {
            is Outcome.Failure -> {
                viewState.update { it.copy(state = PeerState.Failed, error = loaded.error.code) }
                return
            }
            is Outcome.Success -> loaded.value
        }
        val joining = incomingNonce
        val current = Attempt(++attemptIds, joining ?: SessionNonce.random(random), peer)
        attempt = current
        clearIncoming()
        viewState.update {
            CallView(
                state = PeerState.Preparing,
                local = it.local,
                speakerphone = it.speakerphone,
            )
        }
        val sent = signaling.send(SignalingMessage.Hello(HelloIntent.Connect), current.nonce)
        if (sent is Outcome.Failure) return fail(current, sent.error.code)
        setState(PeerState.Signaling)
        if (joining != null) {
            current.partnerJoined = true
            if (current.offerer) beginOffer(current) else arm(current, TimerKind.Signaling, timeouts.signaling)
        } else {
            arm(current, TimerKind.Signaling, timeouts.signaling)
        }
    }

    private fun updateLocalMedia(transform: (CallMediaState) -> CallMediaState) {
        val next = transform(viewState.value.local)
        viewState.update { it.copy(local = next) }
        attempt?.let { current ->
            current.connection?.setMicrophoneEnabled(next.microphoneOn)
            current.connection?.setCameraEnabled(next.cameraOn)
            if (current.confirmed) sendControl(current, ControlMessage.Media(next))
        }
    }

    // ---- Signaling ------------------------------------------------------------------------------------------------

    private suspend fun onSignal(verified: VerifiedSignal) {
        val message = (verified.signal as? DecodedSignal.Message)?.message ?: return
        val nonce = verified.sessionNonce
        val current = attempt
        when (message) {
            is SignalingMessage.Hello -> onHello(current, nonce)
            is SignalingMessage.Offer -> if (current != null && !current.offerer && nonce == current.nonce) {
                onOffer(current, message.description)
            }
            is SignalingMessage.Answer -> if (current != null && current.offerer && nonce == current.nonce) {
                onAnswer(current, message.description)
            }
            is SignalingMessage.Candidates -> if (current != null && nonce == current.nonce) {
                message.candidates.forEach { candidate -> addRemote(current, candidate) }
            }
            is SignalingMessage.Bye -> when {
                current != null && nonce == current.nonce -> end(
                    current,
                    when (message.reason) {
                        ByeReason.Declined -> CallEnd.PartnerDeclined
                        ByeReason.Busy -> CallEnd.PartnerBusy
                        ByeReason.Hangup -> CallEnd.PartnerHungUp
                        ByeReason.Failure -> CallEnd.Failed
                    },
                )
                nonce == incomingNonce -> clearIncoming()
            }
            SignalingMessage.CandidateEnd, SignalingMessage.Nudge -> Unit
        }
    }

    private suspend fun onHello(current: Attempt?, nonce: SessionNonce) {
        if (current == null) {
            // The partner is calling: ring until this phone joins, declines, or the ring times out.
            incomingNonce = nonce
            ringTimer?.cancel()
            ringTimer = scope.launch {
                delay(timeouts.ring)
                post(Event.Timeout(0, TimerKind.Ring))
            }
            viewState.update { it.copy(incomingCall = true, lastEnd = CallEnd.None) }
            return
        }
        if (nonce != current.nonce && current.partnerJoined) {
            // A fresh Hello under another nonce after both joined: the partner lost this session (restart, crash) and
            // is calling again. End ours and ring, so a stale session never blocks a new call.
            end(current, CallEnd.Failed)
            onHello(null, nonce)
            return
        }
        if (current.partnerJoined || current.connection != null) return
        if (nonce != current.nonce) {
            // Glare: both called. The offerer keeps its own nonce; the answerer adopts the offerer's.
            if (!current.offerer) current.nonce = nonce
        }
        current.partnerJoined = true
        if (current.offerer) beginOffer(current) else arm(current, TimerKind.Signaling, timeouts.signaling)
    }

    private suspend fun beginOffer(current: Attempt) {
        val connection = openConnection(current) ?: return
        val sdp = when (val offer = connection.createOffer(iceRestart = false)) {
            is Outcome.Failure -> return fail(current, offer.error.code)
            is Outcome.Success -> offer.value
        }
        val fingerprint = ownFingerprint(current, sdp) ?: return
        current.awaitingAnswer = true
        val sent = signaling.send(SignalingMessage.Offer(description(false, fingerprint, sdp)), current.nonce)
        if (sent is Outcome.Failure) return fail(current, sent.error.code)
        arm(current, TimerKind.Signaling, timeouts.signaling)
    }

    private suspend fun onOffer(current: Attempt, description: SessionDescription) {
        if (!current.partnerJoined) return
        val fingerprint = verifiedFingerprint(current, description) ?: return
        if (description.iceRestart) {
            val connection = current.connection ?: return
            if (!fingerprint.contentEquals(current.remoteFingerprint)) {
                return fail(current, ErrorCode.CRYPTO_FINGERPRINT_MISMATCH, security = true)
            }
            if (connection.setRemoteDescription(isOffer = true, description.sdp) is Outcome.Failure) {
                return fail(current, ErrorCode.PEER_CONNECTION_FAILED)
            }
            answer(current, connection, iceRestart = true)
            return
        }
        if (current.connection != null) return
        current.remoteFingerprint = fingerprint
        val connection = openConnection(current) ?: return
        val applied = connection.setRemoteDescription(isOffer = true, description.sdp)
        if (applied is Outcome.Failure) return fail(current, applied.error.code)
        current.remoteDescriptionSet = true
        drainRemote(current)
        answer(current, connection, iceRestart = false)
        setState(PeerState.Connecting)
        arm(current, TimerKind.Ice, timeouts.ice)
    }

    private suspend fun answer(current: Attempt, connection: RtcConnection, iceRestart: Boolean) {
        val sdp = when (val created = connection.createAnswer()) {
            is Outcome.Failure -> return fail(current, created.error.code)
            is Outcome.Success -> created.value
        }
        val fingerprint = ownFingerprint(current, sdp) ?: return
        val sent = signaling.send(SignalingMessage.Answer(description(iceRestart, fingerprint, sdp)), current.nonce)
        if (sent is Outcome.Failure) fail(current, sent.error.code)
    }

    private suspend fun onAnswer(current: Attempt, description: SessionDescription) {
        val connection = current.connection ?: return
        if (!current.awaitingAnswer) return
        val fingerprint = verifiedFingerprint(current, description) ?: return
        val expected = current.remoteFingerprint
        if (expected != null && !expected.contentEquals(fingerprint)) {
            return fail(current, ErrorCode.CRYPTO_FINGERPRINT_MISMATCH, security = true)
        }
        current.remoteFingerprint = fingerprint
        current.awaitingAnswer = false
        val applied = connection.setRemoteDescription(isOffer = false, description.sdp)
        if (applied is Outcome.Failure) return fail(current, applied.error.code)
        current.remoteDescriptionSet = true
        drainRemote(current)
        if (!description.iceRestart) setState(PeerState.Connecting)
        arm(current, TimerKind.Ice, timeouts.ice)
    }

    /** The fingerprint in the signed envelope must be the one inside the SDP itself (section 4.3). */
    private fun verifiedFingerprint(current: Attempt, description: SessionDescription): ByteArray? {
        val signed = description.fingerprint.toByteArray()
        val inSdp = (SdpFingerprint.sha256(description.sdp) as? Outcome.Success)?.value
        if (description.fingerprintAlgorithm != FingerprintAlgorithm.Sha256 || inSdp == null ||
            !inSdp.contentEquals(signed)
        ) {
            fail(current, ErrorCode.CRYPTO_FINGERPRINT_MISMATCH, security = true)
            return null
        }
        return signed
    }

    private fun ownFingerprint(current: Attempt, sdp: String): ByteArray? {
        val fingerprint = (SdpFingerprint.sha256(sdp) as? Outcome.Success)?.value
        if (fingerprint == null) {
            fail(current, ErrorCode.PEER_CONNECTION_FAILED)
            return null
        }
        val previous = current.localFingerprint
        if (previous != null && !previous.contentEquals(fingerprint)) {
            // The local certificate never changes within a connection; anything else is a bug, so stop.
            fail(current, ErrorCode.CRYPTO_FINGERPRINT_MISMATCH, security = true)
            return null
        }
        current.localFingerprint = fingerprint
        return fingerprint
    }

    private fun addRemote(current: Attempt, candidate: IceCandidate) {
        val connection = current.connection
        if (connection != null && current.remoteDescriptionSet) {
            connection.addRemoteCandidate(candidate)
        } else if (current.pendingRemote.size < MAX_PENDING_CANDIDATES) {
            current.pendingRemote.addLast(candidate)
        }
    }

    private fun drainRemote(current: Attempt) {
        val connection = current.connection ?: return
        while (current.pendingRemote.isNotEmpty()) connection.addRemoteCandidate(current.pendingRemote.removeFirst())
    }

    private suspend fun openConnection(current: Attempt): RtcConnection? {
        val id = current.id
        val events = object : RtcEvents {
            fun emit(event: EngineEvent) = post(Event.Engine(id, event))

            override fun onLocalCandidate(candidate: IceCandidate) = emit(EngineEvent.Candidate(candidate))

            override fun onGatheringComplete() = emit(EngineEvent.GatheringDone)

            override fun onTransportState(state: TransportState) = emit(EngineEvent.Transport(state))

            override fun onChannelOpen(channel: SessionChannel) = emit(EngineEvent.ChannelOpen(channel))

            override fun onChannelClosed(channel: SessionChannel) = emit(EngineEvent.ChannelClosed(channel))

            override fun onChannelMessage(channel: SessionChannel, bytes: ByteArray) =
                emit(EngineEvent.Message(channel, bytes))
        }
        val media = MediaOptions(audio = true, video = viewState.value.local.cameraOn)
        return when (val opened = engine.open(iceConfig(), media, events)) {
            is Outcome.Failure -> {
                fail(current, opened.error.code)
                null
            }
            is Outcome.Success -> opened.value.also { connection ->
                current.connection = connection
                connection.setMicrophoneEnabled(viewState.value.local.microphoneOn)
                connection.setSpeakerphone(viewState.value.speakerphone)
            }
        }
    }

    private fun description(iceRestart: Boolean, fingerprint: ByteArray, sdp: String) =
        SessionDescription(iceRestart, FingerprintAlgorithm.Sha256, WireBytes.of(fingerprint), sdp)

    // ---- Engine ---------------------------------------------------------------------------------------------------

    private suspend fun onEngine(current: Attempt, event: EngineEvent) {
        when (event) {
            is EngineEvent.Candidate -> {
                current.outgoing += event.candidate
                if (current.outgoing.size >= SignalingBodies.MAX_CANDIDATES) {
                    flushCandidates(current)
                } else if (!current.flushScheduled) {
                    current.flushScheduled = true
                    scope.launch {
                        delay(timeouts.candidateBatchDelay)
                        post(Event.Engine(current.id, EngineEvent.FlushCandidates))
                    }
                }
            }
            EngineEvent.FlushCandidates -> flushCandidates(current)
            EngineEvent.GatheringDone -> {
                flushCandidates(current)
                signaling.send(SignalingMessage.CandidateEnd, current.nonce)
            }
            is EngineEvent.Transport -> onTransport(current, event.state)
            is EngineEvent.ChannelOpen -> if (event.channel == SessionChannel.Control) startHandshake(current)
            is EngineEvent.ChannelClosed -> if (event.channel == SessionChannel.Control && current.confirmed) {
                end(current, CallEnd.PartnerHungUp)
            }
            is EngineEvent.Message -> onChannelMessage(current, event.channel, event.bytes)
        }
    }

    private suspend fun flushCandidates(current: Attempt) {
        current.flushScheduled = false
        while (current.outgoing.isNotEmpty()) {
            val batch = current.outgoing.take(SignalingBodies.MAX_CANDIDATES)
            repeat(batch.size) { current.outgoing.removeAt(0) }
            signaling.send(SignalingMessage.Candidates(batch), current.nonce)
        }
    }

    private suspend fun onTransport(current: Attempt, state: TransportState) {
        when (state) {
            TransportState.Connected -> {
                if (current.timerKind == TimerKind.Ice || current.timerKind == TimerKind.Degraded ||
                    current.timerKind == TimerKind.Restart
                ) {
                    disarm(current)
                }
                if (current.confirmed) {
                    current.reconnects = 0
                    setState(PeerState.Connected)
                    refreshPath(current)
                } else if (current.handshake == null) {
                    arm(current, TimerKind.Handshake, timeouts.handshake)
                }
            }
            TransportState.Disconnected -> if (current.confirmed && viewState.value.state == PeerState.Connected) {
                setState(PeerState.Degraded)
                arm(current, TimerKind.Degraded, timeouts.degradedGrace)
            }
            TransportState.Failed ->
                if (current.confirmed) reconnect(current) else fail(current, ErrorCode.PEER_ICE_TIMEOUT)
            TransportState.Closed -> if (current.confirmed) end(current, CallEnd.PartnerHungUp)
            TransportState.New, TransportState.Connecting -> Unit
        }
    }

    /** ICE restart by the offerer with exponential back-off and jitter; the answerer waits for the restart offer. */
    private suspend fun reconnect(current: Attempt) {
        if (current.reconnects >= timeouts.maxReconnects) return fail(current, ErrorCode.PEER_CONNECTION_FAILED)
        current.reconnects++
        setState(PeerState.Reconnecting)
        val base = BACKOFF_BASE_MILLIS shl (current.reconnects - 1).coerceAtMost(MAX_BACKOFF_SHIFT)
        val capped = minOf(base, timeouts.reconnectCap.inWholeMilliseconds)
        val wait = (capped / 2 + random.nextLong(capped / 2 + 1)).milliseconds
        if (current.offerer) {
            arm(current, TimerKind.Restart, wait)
        } else {
            arm(current, TimerKind.Ice, timeouts.ice + wait)
        }
    }

    private suspend fun restartIce(current: Attempt) {
        val connection = current.connection ?: return fail(current, ErrorCode.PEER_CONNECTION_FAILED)
        val sdp = when (val offer = connection.createOffer(iceRestart = true)) {
            is Outcome.Failure -> return reconnect(current)
            is Outcome.Success -> offer.value
        }
        val fingerprint = ownFingerprint(current, sdp) ?: return
        current.awaitingAnswer = true
        signaling.send(SignalingMessage.Offer(description(true, fingerprint, sdp)), current.nonce)
        arm(current, TimerKind.Ice, timeouts.ice)
    }

    private suspend fun refreshPath(current: Attempt) {
        val path = current.connection?.selectedPath() ?: PathKind.Unknown
        viewState.update { it.copy(path = path) }
    }

    // ---- Application handshake and control channel ----------------------------------------------------------------

    private fun startHandshake(current: Attempt) {
        if (current.handshake != null) return
        val local = current.localFingerprint
        val remote = current.remoteFingerprint
        if (local == null || remote == null) return fail(current, ErrorCode.CRYPTO_HANDSHAKE_FAILED, security = true)
        val role = if (current.offerer) SessionRole.Initiator else SessionRole.Responder
        val params = HandshakeParameters(
            role,
            current.peer.local,
            current.peer.partnerSigningKey,
            current.peer.partnerAgreementKey,
            current.peer.relationshipSecret,
            current.nonce.bytes.toByteArray(),
            initiatorDtlsFingerprint = if (current.offerer) local else remote,
            responderDtlsFingerprint = if (current.offerer) remote else local,
        )
        val handshake = SessionHandshake(params, random) // Owns params: closing it zeroes their secret copies.
        current.handshake = handshake
        arm(current, TimerKind.Handshake, timeouts.handshake)
        when (val step = handshake.start()) {
            is Outcome.Failure -> fail(current, step.error.code, security = true)
            is Outcome.Success -> step.value.send?.let { sendHandshake(current, it) }
        }
    }

    private fun sendHandshake(current: Attempt, message: HandshakeMessage) {
        val frame = ChannelFrames.encode(
            SessionChannel.Control,
            FrameKind.Handshake,
            current.handshakeCounterOut++,
            HandshakeCodec.encode(message),
        )
        val bytes = (frame as? Outcome.Success)?.value
        if (bytes == null || current.connection?.send(SessionChannel.Control, bytes) != true) {
            fail(current, ErrorCode.PEER_CONNECTION_FAILED)
        }
    }

    private suspend fun onChannelMessage(current: Attempt, channel: SessionChannel, bytes: ByteArray) {
        // Chat and the other channels arrive with later milestones; until then only control frames are read.
        if (channel != SessionChannel.Control) return
        val session = current.session
        if (session == null) {
            // Before the handshake completes only handshake frames are acceptable.
            onHandshakeFrame(current, bytes)
            return
        }
        val message = openControl(current, session, bytes) ?: return
        if (!current.confirmed && message != ControlMessage.Ready) {
            return fail(current, ErrorCode.CRYPTO_HANDSHAKE_FAILED, security = true)
        }
        when (message) {
            ControlMessage.Ready -> if (!current.confirmed) onConfirmed(current)
            is ControlMessage.Caps -> current.partnerCaps = message.capabilities
            is ControlMessage.Media -> viewState.update { it.copy(partner = message.state) }
            is ControlMessage.Ping -> sendControl(current, ControlMessage.Pong(message.token))
            is ControlMessage.Pong -> Unit
            ControlMessage.Hangup -> {
                signaling.send(SignalingMessage.Bye(ByeReason.Hangup), current.nonce)
                end(current, CallEnd.PartnerHungUp)
            }
        }
    }

    /** Authenticates, replay-checks and decodes a control frame; any failure ends the session (returns null). */
    private fun openControl(current: Attempt, session: EstablishedSession, bytes: ByteArray): ControlMessage? {
        val plaintext = when (val opened = session.cipher.open(SessionChannel.Control, bytes)) {
            is Outcome.Failure -> {
                fail(current, opened.error.code, security = true)
                return null
            }
            is Outcome.Success -> opened.value
        }
        return when (val decoded = ControlCodec.decode(plaintext, current.partnerMinor)) {
            is Outcome.Failure -> {
                fail(current, decoded.error.code, security = true)
                null
            }
            // A type from a newer minor version is ignored (PROTOCOL.md section 8).
            is Outcome.Success -> (decoded.value as? DecodedControl.Message)?.message
        }
    }

    private suspend fun onHandshakeFrame(current: Attempt, bytes: ByteArray) {
        // The answerer may see the initiator's first frame before its own channel-open callback: start lazily.
        if (current.handshake == null && !current.offerer) startHandshake(current)
        val handshake = current.handshake ?: return fail(current, ErrorCode.CRYPTO_HANDSHAKE_FAILED, security = true)
        val frame = (ChannelFrames.decode(SessionChannel.Control, bytes) as? Outcome.Success)?.value
        if (frame == null || frame.kind != FrameKind.Handshake || frame.counter != current.handshakeCounterIn++) {
            return fail(current, ErrorCode.CRYPTO_HANDSHAKE_FAILED, security = true)
        }
        val message = (HandshakeCodec.decode(frame.body.toByteArray()) as? Outcome.Success)?.value
            ?: return fail(current, ErrorCode.CRYPTO_HANDSHAKE_FAILED, security = true)
        val step = when (val received = handshake.receive(message)) {
            is Outcome.Failure -> return fail(
                current,
                received.error.code,
                security = received.error.code != ErrorCode.PEER_INCOMPATIBLE_VERSION,
            )
            is Outcome.Success -> received.value
        }
        step.send?.let { sendHandshake(current, it) }
        val established = step.established ?: return
        current.session = established
        current.partnerMinor = established.partnerMinor
        current.handshake = null
        handshake.close()
        // Mutual key confirmation: each side's first sealed frame is Ready, and each side counts the session as
        // established only once it has opened the partner's Ready. Signatures prove identity; this proves both
        // derived the same keys, which also depend on the relationship secret.
        sendControl(current, ControlMessage.Ready)
    }

    private suspend fun onConfirmed(current: Attempt) {
        current.confirmed = true
        disarm(current)
        viewState.update { it.copy(connectedAtMillis = clock.nowEpochMillis(), error = null, securityAlert = false) }
        setState(PeerState.Connected)
        sendControl(
            current,
            ControlMessage.Caps(Capabilities(appVersionCode, ProtocolVersion.MINOR, features = 0)),
        )
        sendControl(current, ControlMessage.Media(viewState.value.local))
        refreshPath(current)
    }

    private fun sendControl(current: Attempt, message: ControlMessage) {
        val session = current.session ?: return
        val sealed = session.cipher.seal(SessionChannel.Control, ControlCodec.encode(message))
        val frame = (sealed as? Outcome.Success)?.value
        if (frame == null || current.connection?.send(SessionChannel.Control, frame) != true) {
            if (message != ControlMessage.Hangup) fail(current, ErrorCode.PEER_CONNECTION_FAILED)
        }
    }

    // ---- Timers, ending and failing -------------------------------------------------------------------------------

    private fun arm(current: Attempt, kind: TimerKind, after: Duration) {
        current.timer?.cancel()
        current.timerKind = kind
        current.timer = scope.launch {
            delay(after)
            post(Event.Timeout(current.id, kind))
        }
    }

    private fun disarm(current: Attempt) {
        current.timer?.cancel()
        current.timer = null
        current.timerKind = null
    }

    private suspend fun onTimeout(event: Event.Timeout) {
        if (event.kind == TimerKind.Ring) {
            if (attempt == null) clearIncoming()
            return
        }
        val current = attempt?.takeIf { it.id == event.attempt && it.timerKind == event.kind } ?: return
        current.timer = null
        current.timerKind = null
        when (event.kind) {
            TimerKind.Signaling -> if (current.partnerJoined) {
                fail(current, ErrorCode.SIGNALING_WAIT_TIMEOUT)
            } else {
                signaling.send(SignalingMessage.Bye(ByeReason.Hangup), current.nonce)
                end(current, CallEnd.NoAnswer)
            }
            TimerKind.Ice -> if (current.confirmed) reconnect(current) else fail(current, ErrorCode.PEER_ICE_TIMEOUT)
            TimerKind.Handshake -> fail(current, ErrorCode.CRYPTO_HANDSHAKE_TIMEOUT)
            TimerKind.Degraded -> reconnect(current)
            TimerKind.Restart -> restartIce(current)
            TimerKind.Ring -> Unit
        }
    }

    private fun clearIncoming() {
        incomingNonce = null
        ringTimer?.cancel()
        ringTimer = null
        viewState.update { it.copy(incomingCall = false) }
    }

    private fun end(current: Attempt, reason: CallEnd) {
        if (attempt !== current) return
        setState(PeerState.Closing)
        attempt = null
        current.close()
        viewState.update {
            CallView(
                state = PeerState.Idle,
                incomingCall = it.incomingCall,
                lastEnd = reason,
                local = CallMediaState(microphoneOn = true, cameraOn = it.local.cameraOn),
                speakerphone = it.speakerphone,
            )
        }
    }

    private fun fail(current: Attempt, code: ErrorCode, security: Boolean = false) {
        if (attempt !== current) return
        attempt = null
        current.close()
        viewState.update {
            CallView(
                state = PeerState.Failed,
                incomingCall = it.incomingCall,
                lastEnd = CallEnd.Failed,
                error = code,
                securityAlert = security,
                local = CallMediaState(microphoneOn = true, cameraOn = it.local.cameraOn),
                speakerphone = it.speakerphone,
            )
        }
    }

    private fun setState(state: PeerState) = viewState.update { it.copy(state = state) }

    private companion object {
        const val EVENT_CAPACITY = 1_024
        const val MAX_PENDING_CANDIDATES = 64
        const val MAX_BACKOFF_SHIFT = 6
        const val BACKOFF_BASE_MILLIS = 1_000L
    }
}
