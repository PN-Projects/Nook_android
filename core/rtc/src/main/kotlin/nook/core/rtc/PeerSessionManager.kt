package nook.core.rtc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.error.ErrorCode
import nook.core.common.log.LogEvent
import nook.core.common.log.LogField
import nook.core.common.log.LogTag
import nook.core.common.log.NoOpLogger
import nook.core.common.log.NookLogger
import nook.core.common.log.debug
import nook.core.common.platform.NookClock
import nook.core.common.platform.PICKER_TRIP_MILLIS
import nook.core.common.platform.SecureRandomSource
import nook.core.common.ratelimit.TokenBucket
import nook.core.common.result.Outcome
import nook.core.common.result.failure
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
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.protocol.signaling.ByeReason
import nook.core.protocol.signaling.DecodedSignal
import nook.core.protocol.signaling.FingerprintAlgorithm
import nook.core.protocol.signaling.HelloIntent
import nook.core.protocol.signaling.IceCandidate
import nook.core.protocol.signaling.SessionDescription
import nook.core.protocol.signaling.SignalingBodies
import nook.core.protocol.signaling.SignalingEnvelope
import nook.core.protocol.signaling.SignalingMessage
import nook.core.rtc.quality.AudioProfile
import nook.core.rtc.quality.BulkBudget
import nook.core.rtc.quality.CallQuality
import nook.core.rtc.quality.CodecFeatures
import nook.core.rtc.quality.CodecRanking
import nook.core.rtc.quality.CodecSupport
import nook.core.rtc.quality.DeviceState
import nook.core.rtc.quality.QualityChoices
import nook.core.rtc.quality.QualityTarget
import nook.core.rtc.quality.QualityView
import nook.core.rtc.quality.StatEntry
import nook.core.rtc.quality.StatsReader
import nook.core.rtc.quality.VideoCodec
import nook.core.rtc.quality.VideoPreset
import nook.core.rtc.session.EstablishedSession
import nook.core.rtc.session.HandshakeParameters
import nook.core.rtc.session.MailboxSeedMaterial
import nook.core.rtc.session.SdpFingerprint
import nook.core.rtc.session.SessionHandshake
import nook.core.signaling.ClockSkew
import nook.core.signaling.SessionNonce
import nook.core.signaling.VerifiedSignal
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.ContinuationInterceptor
import kotlin.math.abs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The Peer Session Manager's states (ARCHITECTURE.md section 5). Closing is transient: teardown is synchronous, so
 * the view goes straight from the call to Idle or Failed.
 */
enum class PeerState { Idle, Preparing, Signaling, Connecting, Connected, Degraded, Reconnecting, Closing, Failed }

/** Why the last call ended, for the UI's one-line explanation. */
enum class CallEnd {
    None,
    YouHungUp,
    PartnerHungUp,
    PartnerDeclined,
    PartnerBusy,
    NoAnswer,
    Incompatible,
    Failed,

    /** The call reached [SessionTimeouts.maxCall]: ended so frame keys never outlive their IV space (ADR-062). */
    TimeLimit,
}

/** Everything the call UI shows, as one immutable value (UX_SPEC.md sections 3.3 and 3.4). */
data class CallView(
    val state: PeerState = PeerState.Idle,
    /** The partner is calling and waiting for this phone to join. */
    val incomingCall: Boolean = false,
    val path: PathKind = PathKind.Unknown,
    /** What the person chose. Nothing is sent before mutual key confirmation, whatever this says. */
    val local: CallMediaState = CallMediaState(microphoneOn = true, cameraOn = false),
    val partner: CallMediaState? = null,
    val speakerphone: Boolean = true,
    /** Cover (FR-CALL-4): camera blanked and microphone muted until uncovered; the partner sees a placeholder. */
    val covered: Boolean = false,
    /** Low-data mode (FR-CALL-2): video capped, audio untouched. */
    val lowData: Boolean = false,
    /** The video preset and audio profile chosen in the Quality Lab (CALL_QUALITY.md sections 3.2 and 4.3). */
    val preset: VideoPreset = VideoPreset.Balanced,
    val audioProfile: AudioProfile = AudioProfile.SpeechStandard,
    val connectedAtMillis: Long? = null,
    val lastEnd: CallEnd = CallEnd.None,
    val error: ErrorCode? = null,
    /** A check that protects the session failed (signature, fingerprint, handshake): shown as a security notice. */
    val securityAlert: Boolean = false,
    /**
     * The partner's audio and video are currently passing end-to-end decryption under this call's post-quantum frame
     * keys (ADR-062): at least one stream decrypts and none is failing. The call screen says "Post-quantum encrypted"
     * only while this holds, so the claim about incoming media is observed, not assumed; outgoing frames are
     * encrypted by construction (a call whose frames cannot be encrypted never connects).
     */
    val mediaVerified: Boolean = false,
    /**
     * This attempt is connected by hand (ADR-116): the two phones exchange their Offer and Answer as codes, because no
     * rendezvous broker can be reached. The call screen shows the codes and the scanner while this is set.
     */
    val byHand: Boolean = false,
)

/**
 * The quiet chat session's state (ADR-065), apart from the call view so a chat session never looks like a call.
 * [securityAlert]: a check that protects the session failed (shown by the chat screen as a safety notice).
 */
data class RoomView(
    val state: PeerState = PeerState.Idle,
    val securityAlert: Boolean = false,
    val error: ErrorCode? = null,
    /** The last quiet session ended because the partner's phone never joined (Nook is not open there). */
    val unanswered: Boolean = false,
)

/**
 * A confirmed session's chat pipe (ADR-065): present while a quiet session or a call is confirmed. [epoch] names
 * the session (a new one starts a new ratchet exchange); [offerer] decides who starts the ratchet session;
 * [partnerMinor] is the partner's protocol minor from the authenticated handshake.
 */
data class ChatLink(val epoch: Int, val offerer: Boolean, val partnerMinor: Int, val call: Boolean)

/** The feature bits the partner announced in session [epoch] (its capabilities, PROTOCOL.md section 4). */
data class PartnerFeatures(val epoch: Int, val features: Long)

/** One opened chat-channel plaintext of session [epoch]. */
class ChatInbound(val epoch: Int, plaintext: ByteArray) {
    val plaintext: ByteArray = plaintext.copyOf()

    override fun toString(): String = "ChatInbound($epoch, redacted)"
}

/** What happened to one chat send. Busy: the channel's buffer is full, try again shortly. Closed: no such session. */
enum class ChatSend { Sent, Busy, Closed }

/** One opened transfer-channel plaintext of session [epoch] (PROTOCOL.md section 7). */
class TransferInbound(val epoch: Int, plaintext: ByteArray) {
    val plaintext: ByteArray = plaintext.copyOf()

    override fun toString(): String = "TransferInbound($epoch, size=${plaintext.size})"
}

/** One opened stream-channel plaintext of session [epoch] (PROTOCOL.md section 8, ADR-076). */
class StreamInbound(val epoch: Int, plaintext: ByteArray) {
    val plaintext: ByteArray = plaintext.copyOf()

    override fun toString(): String = "StreamInbound($epoch, size=${plaintext.size})"
}

/**
 * The transfer channel of the peer session, for attachments (ADR-068). It opens with [ChatTransport.link] and closes
 * with it. Payloads are sealed under the session's transfer channel key, in strict order. During a call they are
 * paced below the media (rule 16); in a quiet session only the channel's buffer limits them.
 */
interface TransferTransport {
    val link: StateFlow<ChatLink?>
    val partnerFeatures: StateFlow<PartnerFeatures?>
    val transferInbound: Flow<TransferInbound>

    /** At most [TRANSFER_PAYLOAD_MAX] bytes. Never throws. Busy: try again shortly; Closed: no transfer in [epoch]. */
    suspend fun sendTransfer(epoch: Int, payload: ByteArray): ChatSend

    companion object {
        /** A 16 KiB transfer frame less the frame header, nonce and tag (PROTOCOL.md section 4). */
        const val TRANSFER_PAYLOAD_MAX = 16 * 1024 - 12 - 24 - 16
    }
}

/**
 * The chat side of the peer session, for feature:chat (which may depend only on core modules). Payloads are sealed
 * under the session's chat channel key and counted strictly in order; nothing is sent before mutual key confirmation.
 */
interface ChatTransport {
    val link: StateFlow<ChatLink?>
    val room: StateFlow<RoomView>
    val inbound: Flow<ChatInbound>

    /**
     * The partner's feature bits for the current session, once its capabilities arrive (they may come before or after
     * [link] opens); null when there is no session or they have not arrived. A feature is used only when present here.
     */
    val partnerFeatures: StateFlow<PartnerFeatures?>

    /** At most [CHAT_PAYLOAD_MAX] bytes. Never throws; a payload for another epoch is Closed. */
    suspend fun sendChat(epoch: Int, payload: ByteArray): ChatSend

    /**
     * [security]: the partner's phone sent chat input that can only come from a broken or hostile sender (a malformed
     * frame, a spliced envelope, repeated authentication failures): session [epoch] ends as a security failure
     * (ADR-060). Otherwise chat cannot go on in [epoch] for a local reason (a bound was reached): a quiet session ends
     * plainly so that a fresh one replaces it, and a call goes on without chat. Latched: never dropped.
     */
    fun abortChat(epoch: Int, security: Boolean)

    /** The chat is on screen: a wish to talk, which keeps a quiet session even when presence is not shared. */
    fun setChatOpen(open: Boolean)

    companion object {
        /** A 4 KiB chat frame less the frame header, nonce and tag (PROTOCOL.md section 4). */
        const val CHAT_PAYLOAD_MAX = 4096 - 12 - 24 - 16
    }
}

/**
 * One opened Watch Together payload of session [epoch] (PROTOCOL.md section 5.1, ADR-075), with the receiver's
 * monotonic instant [receivedAtNanos] taken as the frame was opened, for clock alignment.
 */
class WatchInbound(val epoch: Int, payload: ByteArray, val receivedAtNanos: Long) {
    val payload: ByteArray = payload.copyOf()

    override fun toString(): String = "WatchInbound($epoch, size=${payload.size})"
}

/**
 * Watch Together's pipe (ADR-075): control message Watch of the confirmed session, quiet or call. Small, so it is
 * never paced behind media; the watch layer bounds its own rate. Sent only when the partner announced
 * ProtocolFeatures.WATCH in [partnerFeatures] for the same epoch.
 */
interface WatchTransport {
    val link: StateFlow<ChatLink?>
    val partnerFeatures: StateFlow<PartnerFeatures?>

    /** Bounded: when the consumer falls [WATCH_INBOUND_CAPACITY] behind, newer payloads are dropped (lossy). */
    val watchInbound: Flow<WatchInbound>

    /** At most [WATCH_PAYLOAD_MAX] bytes. Never throws. Busy: try again shortly; Closed: no session [epoch]. */
    suspend fun sendWatch(epoch: Int, payload: ByteArray): ChatSend

    /**
     * A watch session is being set up or runs: like an open chat, a wish to talk that keeps a quiet session while Nook
     * is in front even when presence is not shared (COUPLE_FEATURES.md section 4).
     */
    fun setWatching(active: Boolean)

    /**
     * The system file picker that Watch Together opened is in front. Nook is in the background while it is, which
     * would end the quiet session and with it the link the invitation needs, so the session is kept while the picker
     * is open, for at most [PICKER_HOLD_MILLIS] (the person is still choosing a film in Nook's own flow).
     */
    fun setPicking(active: Boolean)

    /**
     * Stream mode's channel (PROTOCOL.md section 8, ADR-076), ordered and reliable, used only when both phones
     * announced ProtocolFeatures.WATCH_STREAM in this session. Bounded: a partner that overruns
     * [STREAM_INBOUND_CAPACITY] closes the stream for the session (chat and the call go on).
     */
    val streamInbound: Flow<StreamInbound>

    /** At most [STREAM_PAYLOAD_MAX] bytes. Never throws. Busy: try again shortly; Closed: no stream in [epoch]. */
    suspend fun sendStream(epoch: Int, payload: ByteArray): ChatSend

    /**
     * The session whose stream channel closed or was overrun while the session went on (ADR-076): Stream mode cannot
     * continue in it, and the watch layer says so instead of waiting. Null until that happens.
     */
    val streamClosed: StateFlow<Int?>

    /** This phone serves a film in Stream mode: a call's video is capped (CALL_QUALITY.md section 4.4). */
    fun setStreaming(active: Boolean)

    /**
     * The session's path is degraded or reconnecting (ICE lost its checks and is restarting), the session unchanged
     * (ADR-081): a watch session does not take the partner's silence meanwhile as their leaving.
     */
    val linkDegraded: StateFlow<Boolean> get() = NEVER_DEGRADED

    companion object {
        /** For transports that cannot tell. */
        val NEVER_DEGRADED: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()

        const val PICKER_HOLD_MILLIS = PICKER_TRIP_MILLIS
        const val WATCH_PAYLOAD_MAX = ControlCodec.MAX_WATCH_PAYLOAD
        const val WATCH_INBOUND_CAPACITY = 64

        /** A 16 KiB stream frame less the frame header, nonce and tag (PROTOCOL.md section 4). */
        const val STREAM_PAYLOAD_MAX = 16 * 1024 - 12 - 24 - 16

        /** Twice the guest's window of 8 blocks of 17 chunks, with its requests: at most about 4 MiB of memory. */
        const val STREAM_INBOUND_CAPACITY = 320

        /**
         * Stream frames kept until the partner's Ready and Caps: a guest's first wave after a reconnect is up to nine
         * requests, so 32 leaves room, and at most 32 sealed frames (about 512 KiB) are ever held.
         */
        const val MAX_EARLY_STREAM = 32
    }
}

/** Signed, sealed signaling with the pinned partner (core:signaling's SignalingChannel in the app). */
interface SignalingPort {
    val incoming: Flow<VerifiedSignal>

    suspend fun send(message: SignalingMessage, nonce: SessionNonce): Outcome<Unit>

    /**
     * ADR-116: the Offer or Answer of a session connected by hand, and its candidates until the code is sealed. The
     * port seals it into a code for the person to pass on (core:signaling's ManualExchange), with the same sealer as
     * [send]. A port without manual signaling refuses, which fails the attempt.
     */
    suspend fun sendByHand(message: SignalingMessage, nonce: SessionNonce): Outcome<Unit> =
        failure(ErrorCode.SIGNALING_ALL_BROKERS_DOWN)

    /**
     * How far the partner's clock is ahead of this phone's, as signaling learned it from accepted broker frames
     * (core:signaling's SignalingOpener.learnedSkewMillis); 0 when unknown. The call by hand's ordering check uses it
     * to compare a partner timestamp with this phone's tap (ADR-116, review L-3a). The manager bounds it to the
     * signaling skew bound, so a port cannot widen the check without limit.
     */
    val partnerAheadMillis: Long get() = 0L
}

/**
 * The material one attempt needs: this phone's identity keys, the pinned partner's public keys and the relationship
 * secret from pairing. The supplier must return a **fresh unlock per attempt** (never an instance shared with
 * signaling): the manager owns it and zeroes it when the attempt ends.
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
    val probe: Duration = 3.seconds,
    val reconnectCap: Duration = 60.seconds,
    val maxReconnects: Int = 3,
    val candidateBatchDelay: Duration = 150.milliseconds,
    /** How much earlier than this attempt a partner's Hello may have been sent to count as a simultaneous call. */
    val glareWindow: Duration = 30.seconds,
    /** After connecting, the partner's frames must pass authenticated decryption within this, or the call ends. */
    val mediaVerify: Duration = 15.seconds,
    /** Partner frames failing authentication for this long (with a working path) end the call as a security event. */
    val mediaRejected: Duration = 5.seconds,
    /** Before failing, packets are counted over this long: only media that arrives and fails is a security event. */
    val mediaSample: Duration = 2.seconds,
    /**
     * Longest call under one set of frame keys. The library builds frame IVs from RTP timestamps, which wrap after
     * about 13.3 hours for video; ending first means an IV can never repeat under a key (ADR-062).
     */
    val maxCall: Duration = 12.hours,
    /** How long a quiet session's announcement waits for the partner (ADR-065) before it ends quietly. */
    val roomWait: Duration = 60.seconds,
    /**
     * The longest a call waits for the partner once its mailbox invitation went out (ADR-067): time for the partner
     * to see the notification, unlock the phone and Nook, and answer. The caller passes what is left of the
     * invitation's lifetime, so both phones stop at the same moment (protocol review M-B); this only caps it.
     */
    val invitedWait: Duration = 90.seconds,
    /** While invited and unanswered, the signaling Hello is sent again this often, for a partner who opens Nook. */
    val helloEvery: Duration = 10.seconds,
    /**
     * ADR-116: how long a session connected by hand waits for the partner's code (the signaling wait), and how long
     * its answerer waits for ICE while the offerer reads the Answer. Each code is accepted for about two minutes
     * (signaling freshness), so two codes and the reading of both fit.
     */
    val byHand: Duration = 5.minutes,
)

/**
 * The Peer Session Manager (ARCHITECTURE.md section 5, PROTOCOL.md section 3, ADR-060). It owns the only peer
 * connection and drives it as a state machine from the person (call, join, decline, hang up, media controls),
 * verified signaling from the pinned partner, engine callbacks and its own timers.
 *
 * - **Consent and trust:** a session starts only when both phones said so (Hello from each under one nonce, or the
 *   partner's signed Offer under the nonce this phone called with), and only with a partner the trust policy allows
 *   to call ([callsAllowed], checked before ringing and before every attempt). Stale signals cannot ring or end a
 *   call: nonces that ended are remembered, a Hello older than the last accepted one is ignored, and a Hello under a
 *   new nonce during a confirmed call ends it only if the partner fails a sealed liveness probe.
 * - **Binding:** each description must carry the DTLS fingerprint its signed envelope names; the application
 *   handshake binds both fingerprints, the nonce, both identities, both versions and the relationship secret. Any
 *   failure ends the session with [CallView.securityAlert] set and is never retried silently. A version mismatch is
 *   reported as such on both phones (Bye Incompatible), never as a security alert.
 * - **Isolation:** only handshake frames on the control channel until the handshake completes; then each side
 *   sends a sealed Ready and accepts nothing else until it opened the partner's. **No media flows before that:**
 *   microphone and camera stay off and the partner's media is not played until mutual key confirmation.
 * - **Timeouts and reconnect:** signaling 45 s, ICE 30 s, handshake 10 s, each with its own code. A lost transport
 *   is restarted by the offerer with ICE restart, exponential back-off with jitter (half to full of 1, 2, 4 s...,
 *   capped at 60 s), at most [SessionTimeouts.maxReconnects] times; then the session fails visibly.
 *
 * Concurrency: one consumer coroutine in [scope] (a serial dispatcher) owns all state. Inputs arrive through three
 * bounded queues read in priority order (the person's commands, timers, then signaling and engine events). A full
 * queue never loses an event silently: it fails the current attempt (PLATFORM_RESOURCE_EXHAUSTED), and hang-up is
 * also latched in a flag that is checked before every event. Engine callbacks never block, and data-channel
 * messages are filtered (channel, size) before they are queued. Outbound signaling goes through its own bounded
 * queue and sender, so a slow broker never delays a hang-up: teardown happens first, Bye follows.
 */
// The state machine is one cohesive unit; splitting it would scatter the transitions it has to keep consistent.
@Suppress("TooManyFunctions", "LargeClass", "LongParameterList")
class PeerSessionManager(
    scope: CoroutineScope,
    private val signaling: SignalingPort,
    private val engine: RtcEngine,
    private val callsAllowed: suspend () -> Outcome<Unit>,
    private val identity: suspend () -> Outcome<PeerIdentity>,
    /**
     * Whether a ring could be shown now (ADR-084). False while a delivery hold keeps storage open behind the lock
     * screen: a Hello then waits, as it does with storage locked, and rings once Nook is unlocked again, instead of
     * ringing a call the policy would end at once (security review round 3, M1). Never ends anything already running.
     */
    private val mayRing: () -> Boolean = { true },
    private val iceConfig: suspend () -> Outcome<IceConfig>,
    private val clock: NookClock,
    private val random: SecureRandomSource,
    private val appVersionCode: Long,
    private val timeouts: SessionTimeouts = SessionTimeouts(),
    private val logger: NookLogger = NoOpLogger(),
    private val device: StateFlow<DeviceState> = MutableStateFlow(DeviceState()),
    /** Protocol feature bits this phone implements (ProtocolFeatures), announced with the codec bits in Caps. */
    private val localFeatures: Long = 0,
    /**
     * What Caps announces; [localFeatures] unless a test models a partner that sends what it never announced (an
     * announcement can only narrow what the partner sends this phone, never widen what this phone accepts).
     */
    private val announcedFeatures: Long = localFeatures,
    /**
     * Feature bits that describe a choice of the person's at session start rather than code (ProtocolFeatures.ALERTS
     * and SMALL_CHAT), read once per Caps. Only announced: this phone never accepts more because of them.
     */
    private val statusFeatures: () -> Long = { 0L },
    /**
     * ADR-067: takes each confirmed session's mailbox seed and owns it from then on (closes it). Called on the loop:
     * must not block. The default drops it.
     */
    private val mailboxSeeds: (MailboxSeedMaterial) -> Unit = { it.close() },
    /**
     * ADR-067: told the nonce of each call this phone places, so the mailbox can invite a partner whose Nook is
     * closed. Called on the loop: must not block.
     */
    private val placedCalls: (SessionNonce) -> Unit = {},
    /**
     * ADR-067: told the nonce of an invited call this phone gave up before the partner joined (hang-up, no answer,
     * failure), so the mailbox can stop it ringing on a partner whose Nook is closed. Not called when the partner
     * ended it. Called on the loop: must not block.
     */
    private val cancelledInvitations: (SessionNonce) -> Unit = {},
    /**
     * The protocol minor this phone speaks in its handshake, Caps and control codec: always this build's
     * [ProtocolVersion.MINOR]. Only a test that models an older build passes a lower one (ADR-107); a higher or
     * negative one is refused here, at wiring time (HandshakeParameters checks it again when a handshake starts).
     */
    private val protocolMinor: Int = ProtocolVersion.MINOR,
) {
    init {
        require(protocolMinor in 0..ProtocolVersion.MINOR) { "Invariant: a phone never claims a newer minor" }
    }

    private sealed interface Event {
        data class Command(val command: UserCommand) : Event

        /**
         * [byHand]: read from the partner's code on this phone (ADR-116), not from a broker; [taken] is answered on the
         * loop with whether the call by hand took it.
         */
        data class Signal(
            val signal: VerifiedSignal,
            val byHand: Boolean = false,
            val taken: CompletableDeferred<Boolean>? = null,
        ) : Event

        data class Engine(val attempt: Int, val event: EngineEvent) : Event

        data class Timeout(val generation: Long, val kind: TimerKind) : Event

        data class SendFailed(val attempt: Int, val code: ErrorCode) : Event
        data class RestartUnsent(val attempt: Int, val generation: Long) : Event

        data class Path(val attempt: Int, val path: PathKind) : Event

        /** One statistics report, read off the loop; [atMillis] is monotonic. */
        class Quality(val attempt: Int, val atMillis: Long, val report: Map<String, StatEntry>) : Event

        data class Device(val state: DeviceState) : Event

        /** Sent by exactly one of the loop or the waiting caller's timeout: whichever claims it first. */
        class ChatOut(
            val epoch: Int,
            val payload: ByteArray,
            val reply: CompletableDeferred<ChatSend>,
            val channel: SessionChannel = SessionChannel.Chat,
        ) : Event {
            private val claimed = AtomicBoolean(false)

            fun claim(): Boolean = claimed.compareAndSet(false, true)
        }
    }

    private sealed interface UserCommand {
        data object Call : UserCommand
        data object Decline : UserCommand
        data object Hangup : UserCommand
        data class Microphone(val on: Boolean) : UserCommand
        data class Camera(val on: Boolean) : UserCommand
        data object SwitchCamera : UserCommand
        data class Speaker(val on: Boolean) : UserCommand
        data class Cover(val on: Boolean) : UserCommand
        data class LowData(val on: Boolean) : UserCommand
        data class Streaming(val on: Boolean) : UserCommand
        data class Preset(val preset: VideoPreset) : UserCommand
        data class Audio(val profile: AudioProfile) : UserCommand
        data object NetworkChanged : UserCommand
        data object Room : UserCommand

        /** [started] is answered on the loop: true once a call by hand replaced whatever was waiting. */
        class ByHand(val started: CompletableDeferred<Boolean>) : UserCommand

        class MailboxRing(val nonce: SessionNonce, val remaining: Duration, val sentAt: Long) : UserCommand
        class MailboxCancel(val nonce: SessionNonce) : UserCommand
        class InvitationSent(val nonce: SessionNonce, val remaining: Duration) : UserCommand
        data object LeaveRoom : UserCommand
        data class ChatAbort(val epoch: Int, val security: Boolean) : UserCommand
    }

    private sealed interface EngineEvent {
        data class Candidate(val candidate: IceCandidate) : EngineEvent
        data object GatheringDone : EngineEvent
        data class Transport(val state: TransportState) : EngineEvent
        data class ChannelOpen(val channel: SessionChannel) : EngineEvent
        data class ChannelClosed(val channel: SessionChannel) : EngineEvent
        data class Message(val bytes: ByteArray) : EngineEvent
        class ChatFrame(val bytes: ByteArray) : EngineEvent

        class TransferFrame(val bytes: ByteArray) : EngineEvent
        class StreamFrame(val bytes: ByteArray) : EngineEvent

        class OverlayFrame(val bytes: ByteArray) : EngineEvent

        class LocationFrame(val bytes: ByteArray) : EngineEvent
        data object OversizeFrame : EngineEvent
        data object MediaProtectionFailed : EngineEvent
        data class PartnerFrames(val authentic: Boolean) : EngineEvent
    }

    private enum class TimerKind {
        Signaling,
        Ice,
        Handshake,
        Ring,
        Degraded,
        Restart,
        Probe,
        Flush,
        Resend,
        Media,
        Limit,
        Hello,
    }

    /** [essential]: a failed send fails [attempt]; a full queue fails it either way (nothing is lost silently). */
    private class Outbound(
        val message: SignalingMessage,
        val nonce: SessionNonce,
        val attempt: Int?,
        val essential: Boolean,
        /**
         * The restart generation of a restart offer (0 for anything else): a failed send shortens that restart's
         * wait instead of ending the call (H1), and a failure of an older generation is ignored.
         */
        val restart: Long = 0,
        /** ADR-116: part of a code connected by hand, so it goes to [SignalingPort.sendByHand]. */
        val byHand: Boolean = false,
    )

    /** One attempt to establish (and keep) a session under one nonce. */
    private inner class Attempt(
        val id: Int,
        var nonce: SessionNonce,
        val peer: PeerIdentity,
        val startedAt: Long,
        /** A quiet, data-only chat session (ADR-065) rather than a call. */
        val room: Boolean = false,
        /** Connected by hand (ADR-116): the Offer and Answer travel as codes the two people exchange. */
        val byHand: Boolean = false,
    ) {
        val offerer = peer.isOfferer

        /** Chat frames that arrived after the handshake but before the partner's Ready (other stream): bounded. */
        val earlyChat = ArrayDeque<ByteArray>()

        /** Transfer frames from the same window (ADR-068): only a few requests can be in it, so the bound is small. */
        val earlyTransfer = ArrayDeque<ByteArray>()

        /** Stream frames from the same window (ADR-076). */
        val earlyStream = ArrayDeque<ByteArray>()

        /** The chat channel closed under a call: chat is over for this session, the call goes on. */
        var chatClosed = false

        /** The transfer channel closed: attachments wait for the next session, chat and the call go on. */
        var transferClosed = false

        /** The stream channel closed or was overrun: Stream mode waits for the next session (ADR-076). */
        var streamClosed = false

        /** The overlay channel closed: live reactions wait for the next session, chat and the call go on (ADR-090). */
        var overlayClosed = false

        /**
         * An overlay frame arrived before the partner's Caps (dropped unopened): judged when Caps arrives, so a partner
         * that leaves the overlay bit out cannot hide its traffic in that window (security review L1, ADR-090).
         */
        var earlyOverlay = false

        /** The location channel closed or was misused: location waits for the next session (ADR-106). */
        var locationClosed = false

        /** As [earlyOverlay], for the location channel (ADR-106): judged when the partner's Caps arrive. */
        var earlyLocation = false

        /** The probe was started by a quiet Hello: if it fails, this phone joins that session instead of ringing. */
        var probeRoom = false

        /** Other nonces the partner used for this attempt (glare): Bye and Candidates are accepted under them. */
        val aliases = LinkedHashSet<SessionNonce>()
        var partnerJoined = false
        var connection: RtcConnection? = null
        var localFingerprint: ByteArray? = null
        var remoteFingerprint: ByteArray? = null
        var remoteUfrag: String? = null
        var awaitingAnswer = false
        val pendingRemote = ArrayDeque<IceCandidate>()
        val outgoing = ArrayDeque<IceCandidate>()
        var flushScheduled = false
        var handshake: SessionHandshake? = null
        var handshakeCounterIn = 0L
        var handshakeCounterOut = 0L
        var session: EstablishedSession? = null
        var confirmed = false
        var transport = TransportState.New
        var reconnects = 0
        var timer: Job? = null
        var timerKind: TimerKind? = null
        var timerGeneration = 0L
        var probe: Job? = null
        var probeGeneration = 0L
        var probeToken = 0L
        var probeNonce: SessionNonce? = null
        var partnerMinor = 0
        var partnerCaps: Capabilities? = null

        /** ADR-062: whether the partner's frames currently decrypt, and the deadline that ends the call if not. */
        var partnerAuthentic = false
        var mediaCheck: Job? = null
        var mediaGeneration = 0L
        var mediaGrace = false

        /** Inbound packet count at the last media check, or -1 when none was taken since media was last authentic. */
        var mediaPackets = -1L
        var mediaRejections = 0
        var limit: Job? = null
        var limitGeneration = 0L

        /** Call quality (M4A): adaptation state and the once-a-second statistics reader. */
        var quality: CallQuality? = null
        var sampler: Job? = null

        /**
         * A quiet session streaming a film (ADR-080): its delay-based budget, the statistics reader that feeds it,
         * and the consent-check count of the last sample (a new count is a fresh round trip). Null when not streaming.
         */
        var quietBulk: BulkBudget? = null
        var quietReader: StatsReader? = null
        var pairResponses: Long? = null

        /** Network-change restarts (handovers) in the current burst, and when the last one began (monotonic ms). */
        var handovers = 0
        var lastHandoverAt: Long? = null

        /** Restart offers sent in this attempt: a send failure names its generation, so a stale one is ignored. */
        var restarts = 0L

        /** The first offer and its candidates, kept (bounded) to answer a late glare Hello with a re-send. */
        var lastOffer: SignalingMessage.Offer? = null
        val sentCandidates = ArrayDeque<IceCandidate>()
        var gatheringDone = false
        var offerResends = 0
        var resendGeneration = 0L
        var resend: Job? = null

        /** Signaling Hello re-sends while a mailbox-invited call waits (ADR-067). */
        var helloGeneration = 0L
        var hello: Job? = null

        /** This phone's call whose mailbox invitation reached a broker (ADR-067). */
        var invited = false

        /** This phone placed the call, so an invitation may be on its way: a give-up cancels it (review M1). */
        var placed = false

        /** When the invitation ends, on the monotonic clock; meaningful only while [invited]. */
        var invitedUntilNanos = 0L

        /** Join Hellos re-sent by an answerer whose join the offerer has not heard (bounded, protocol review L-I). */
        var joinResends = 0

        /** The answerer's own nonce while it has adopted the offerer's after glare; null otherwise. */
        var adoptedFrom: SessionNonce? = null

        /** Remote ICE generations already applied (bounded); their late candidates are stale and dropped. */
        val appliedUfrags = LinkedHashSet<String>()

        fun owns(candidate: SessionNonce) = candidate == nonce || candidate in aliases

        /**
         * Secrets first, then native objects (security review M1): keys are zeroed even if a native dispose throws,
         * and one throwing step never skips the others.
         */
        fun close() {
            timer?.cancel()
            probe?.cancel()
            resend?.cancel()
            hello?.cancel()
            mediaCheck?.cancel()
            limit?.cancel()
            sampler?.cancel()
            handshake?.close()
            session?.close()
            peer.close()
            lastOffer = null
            sentCandidates.clear()
            earlyChat.clear()
            earlyTransfer.clear()
            earlyStream.clear()
            connection?.let { native -> runCatching { native.close() } }
        }
    }

    /**
     * Everything runs here, one at a time, whatever dispatcher the owner's scope uses (handlers, timers, stats reads
     * and native close never overlap). A child of the owner's job, so cancelling the owner tears the session down.
     */
    private val scope: CoroutineScope = CoroutineScope(
        scope.coroutineContext +
            (scope.coroutineContext[ContinuationInterceptor] as? CoroutineDispatcher ?: Dispatchers.Default)
                .limitedParallelism(1),
    )
    private var loops: List<Job> = emptyList()
    private val commands = Channel<UserCommand>(COMMAND_CAPACITY)
    private val timers = Channel<Event.Timeout>(TIMER_CAPACITY)
    private val events = Channel<Event>(EVENT_CAPACITY)
    private val outbound = Channel<Outbound>(OUTBOUND_CAPACITY)
    private val overflowed = AtomicBoolean(false)
    private val hangupRequested = AtomicBoolean(false)
    private val abortRequested = AtomicReference<UserCommand.ChatAbort?>(null)
    private val viewState = MutableStateFlow(CallView())
    private val roomState = MutableStateFlow(RoomView())
    private val linkState = MutableStateFlow<ChatLink?>(null)
    private val linkDegradedState = MutableStateFlow(false)
    private val featuresState = MutableStateFlow<PartnerFeatures?>(null)
    private val chatIn = Channel<ChatInbound>(CHAT_INBOUND_CAPACITY)
    private val chatOut = Channel<Event.ChatOut>(CHAT_OUTBOUND_CAPACITY)
    private val transferIn = Channel<TransferInbound>(TRANSFER_INBOUND_CAPACITY)
    private val watchIn = Channel<WatchInbound>(WatchTransport.WATCH_INBOUND_CAPACITY)
    private val transferPacer = ChatPacer(TRANSFER_CALL_RATE_BYTES_PER_SECOND, TRANSFER_CALL_BURST_BYTES)
    private val streamIn = Channel<StreamInbound>(WatchTransport.STREAM_INBOUND_CAPACITY)
    private val streamPacer = ChatPacer(BulkBudget.MIN_BPS / BITS_PER_BYTE, STREAM_MIN_BURST_BYTES)
    private val overlayIn = Channel<OverlayInbound>(OverlayTransport.OVERLAY_INBOUND_CAPACITY)
    private val locationIn = Channel<LocationInbound>(LocationTransport.LOCATION_INBOUND_CAPACITY)

    /** ADR-106: this phone's own ceiling for location frames, whatever its callers ask; used only on the loop. */
    private val locationBucket by lazy {
        TokenBucket(
            LocationTransport.LOCATION_RATE_PER_SECOND,
            LocationTransport.LOCATION_BURST,
            clock.monotonicNanos(),
        )
    }

    /** ADR-090: this phone's own ceiling for overlay frames, whatever its callers ask; used only on the loop. */
    private val overlayBucket by lazy {
        TokenBucket(OverlayTransport.OVERLAY_RATE_PER_SECOND, OverlayTransport.OVERLAY_BURST, clock.monotonicNanos())
    }

    /** This phone serves a Stream mode film (ADR-076): the call's video ceiling is lowered while it does. */
    private var streaming = false
    private var attempt: Attempt? = null
    private var attemptIds = 0
    private var generations = 0L
    private var incomingNonce: SessionNonce? = null
    private var ring: Job? = null
    private var ringGeneration = 0L

    /** The caller's send time of the invitation ringing now, when it came through the mailbox; null otherwise. */
    private var mailboxRingSentAt: Long? = null
    private var lastHelloCounter = Long.MIN_VALUE
    private var lastHelloAt = 0L
    private var roomsWanted = false
    private val chatPacer = ChatPacer()
    private val endedNonces = LinkedHashSet<SessionNonce>()

    /** A copy of [endedNonces] for other threads (bounded the same way); written only on the loop. */
    @Volatile
    private var endedSnapshot: Set<SessionNonce> = emptySet()
    private var started = false

    val view: StateFlow<CallView> = viewState.asStateFlow()

    /** The quiet chat session (ADR-065). */
    val room: StateFlow<RoomView> = roomState.asStateFlow()

    /** The confirmed session chat can use, quiet or call; null when there is none. */
    val link: StateFlow<ChatLink?> = linkState.asStateFlow()

    /** The current session's path is degraded or reconnecting (ADR-081); false with no session. */
    val linkDegraded: StateFlow<Boolean> = linkDegradedState.asStateFlow()

    /** See [ChatTransport.partnerFeatures]. */
    val partnerFeatures: StateFlow<PartnerFeatures?> = featuresState.asStateFlow()

    /**
     * Opened chat plaintexts, in order. Bounded: a consumer that falls more than [CHAT_INBOUND_CAPACITY] behind fails
     * the session (PLATFORM_RESOURCE_EXHAUSTED) rather than losing a message silently; the sender re-sends.
     */
    val chatInbound: Flow<ChatInbound> = chatIn.receiveAsFlow()

    /**
     * Opened transfer plaintexts, in order. Bounded: the sender keeps at most 64 chunks in flight, so a partner that
     * overruns [TRANSFER_INBOUND_CAPACITY] is broken, and the session fails rather than dropping one silently.
     */
    val transferInbound: Flow<TransferInbound> = transferIn.receiveAsFlow()

    /** Opened Watch Together payloads, in order; lossy when the consumer is far behind (see [WatchTransport]). */
    val watchInbound: Flow<WatchInbound> = watchIn.receiveAsFlow()

    /** Opened stream plaintexts, in order (see [WatchTransport.streamInbound]). */
    val streamInbound: Flow<StreamInbound> = streamIn.receiveAsFlow()

    /** Opened overlay payloads (see [OverlayTransport.overlayInbound]); lossy when the consumer is behind. */
    val overlayInbound: Flow<OverlayInbound> = overlayIn.receiveAsFlow()

    private val streamClosedState = MutableStateFlow<Int?>(null)

    /** See [WatchTransport.streamClosed]. */
    val streamClosed: StateFlow<Int?> = streamClosedState.asStateFlow()

    private val overlayClosedState = MutableStateFlow<Int?>(null)

    /** See [OverlayTransport.overlayClosed]. */
    val overlayClosed: StateFlow<Int?> = overlayClosedState.asStateFlow()

    /** Opened location payloads (see [LocationTransport.locationInbound]); lossy when the consumer is behind. */
    val locationInbound: Flow<LocationInbound> = locationIn.receiveAsFlow()

    private val locationClosedState = MutableStateFlow<Int?>(null)

    /** See [LocationTransport.locationClosed]. */
    val locationClosed: StateFlow<Int?> = locationClosedState.asStateFlow()

    /**
     * The Quality Lab's live view (CALL_QUALITY.md section 6): the current call's last minute of statistics and the
     * adaptation's decisions, kept after the call until the next one starts (the replay). Memory only; nothing here
     * is sent, stored or logged, and it holds no addresses.
     */
    val quality: StateFlow<QualityView?> get() = qualityState.asStateFlow()
    private val qualityState = MutableStateFlow<QualityView?>(null)

    /** The partner's hardware codecs from the last call's capabilities (memory only); null: unknown, as software. */
    /** The partner's video capabilities (Caps), with the signing key they belong to: a new partner starts unknown. */
    private var partnerVideo: Pair<ByteArray, Map<VideoCodec, CodecSupport>>? = null

    /** Starts consuming events and sending signaling. Call once. */
    fun start() {
        check(!started) { "Invariant: session manager started once" }
        started = true
        loops = listOf(
            scope.launch { consume() },
            scope.launch { for (item in outbound) deliver(item) },
            scope.launch { receive() },
            scope.launch { device.collect { postLossy(Event.Device(it)) } },
        )
    }

    /**
     * Stops the manager for good (app wipe, partner removal, process teardown): the loops end and the current
     * attempt is torn down with its keys zeroed and capture released, exactly as when the owner's scope ends.
     */
    fun close() {
        loops.forEach { it.cancel() }
    }

    fun call() = command(UserCommand.Call)

    /**
     * Connect by hand (ADR-116), for when no rendezvous broker can be reached: starts a call whose Offer and Answer
     * travel as codes the two people pass between the phones ([SignalingPort.sendByHand], [acceptByHand]). Each
     * person taps it on their own phone, which is their consent, and the partner must be allowed to call, as for any
     * call. The offerer (the glare rule decides) makes its Offer at once; the answerer waits for the partner's code.
     * A quiet session or an unanswered call gives way; a confirmed call, another call by hand or a ringing call is
     * left alone.
     */
    fun connectByHand(): Deferred<Boolean> {
        val started = CompletableDeferred<Boolean>()
        if (!commands.trySend(UserCommand.ByHand(started)).isSuccess) started.complete(false)
        return started
    }

    /**
     * The partner's code, already verified by the signaling opener (signature, freshness, replay window): handled
     * like any verified signal. Only through this path may a waiting answerer by hand take the Offer's nonce as its
     * own (ADR-116). Answers whether the call by hand took it: an Offer for the answerer that adopted (or already had)
     * its nonce, an Answer for the offerer that owns it; false for a code of another step or of an ended attempt, so
     * the person is told instead of waiting out the timer (review L-2).
     */
    fun acceptByHand(signal: VerifiedSignal): Deferred<Boolean> {
        val taken = CompletableDeferred<Boolean>()
        if (!events.trySend(Event.Signal(signal, byHand = true, taken)).isSuccess) {
            overflowed.set(true)
            taken.complete(false)
        }
        return taken
    }

    /**
     * A call invitation that came through the mailbox (ADR-067), sent at [sentAt] by the caller's clock: rings like a
     * signaled Hello, under the caller's [nonce], so answering joins that call, for [remaining] (what is left of the
     * invitation's lifetime, which the caller waits too). A quiet session gives way, as for a signaled Hello; a newer
     * mailbox invitation replaces an older one still ringing (protocol review L-A). Ignored while a call is being set
     * up or running, or another call rings; the trust policy and the ended-call list apply as for any Hello. Only
     * ever a prompt: the call itself still needs the full signed and verified signaling.
     */
    fun ringFromMailbox(nonce: SessionNonce, remaining: Duration, sentAt: Long) =
        command(UserCommand.MailboxRing(nonce, remaining, sentAt))

    /**
     * True when the call under [nonce] ended here (or was declined, cancelled or replaced): it never rings again.
     * Thread-safe; reflects the session loop's view a moment ago.
     */
    fun hasEnded(nonce: SessionNonce): Boolean = nonce in endedSnapshot

    /** The caller gave up the invited call under [nonce] (ADR-067): it stops ringing and never rings again. */
    fun cancelMailboxRing(nonce: SessionNonce) = command(UserCommand.MailboxCancel(nonce))

    /**
     * This phone's invitation for the call under [nonce] reached a broker (ADR-067): the call now waits [remaining]
     * (what is left of the invitation's lifetime, at most [SessionTimeouts.invitedWait]) for the partner and repeats
     * its signaling Hello, so a partner who opens Nook from the notification hears the call (and, later, its end) on
     * room signaling.
     */
    fun invitationSent(nonce: SessionNonce, remaining: Duration) =
        command(UserCommand.InvitationSent(nonce, remaining))

    /**
     * Opens a quiet, data-only session for chat (ADR-065) when nothing else is going on: no attempt, no ringing. The
     * partner's phone joins without ringing while Nook is open there; otherwise this ends quietly after
     * [SessionTimeouts.roomWait].
     */
    fun connectRoom() = command(UserCommand.Room)

    /** Ends the quiet session (Nook went to the background); a call is never ended by this. */
    fun leaveRoom() = command(UserCommand.LeaveRoom)

    /**
     * Seals and sends one chat payload in session [epoch]. Waits at most [CHAT_SEND_TIMEOUT] for the session loop;
     * a full chat buffer is Busy (never queued here), a session that is gone or another epoch is Closed.
     */
    suspend fun sendChat(epoch: Int, payload: ByteArray): ChatSend {
        if (payload.size > ChatTransport.CHAT_PAYLOAD_MAX) return ChatSend.Closed
        val reply = CompletableDeferred<ChatSend>()
        val event = Event.ChatOut(epoch, payload.copyOf(), reply)
        if (!chatOut.trySend(event).isSuccess) return ChatSend.Busy
        // Once the loop has claimed the frame, its answer stands (it always gives one). A frame taken back here never
        // left, so a session that is still up says Busy and the sender tries again: Closed would make it start the
        // next envelope while the partner holds this one half-read (protocol review N-H1).
        return withTimeoutOrNull(CHAT_SEND_TIMEOUT) { reply.await() }
            ?: if (event.claim()) timedOut(epoch) else reply.await()
    }

    /** As [sendChat], on the transfer channel (ADR-068). */
    suspend fun sendTransfer(epoch: Int, payload: ByteArray): ChatSend {
        if (payload.size > TransferTransport.TRANSFER_PAYLOAD_MAX) return ChatSend.Closed
        val reply = CompletableDeferred<ChatSend>()
        val event = Event.ChatOut(epoch, payload.copyOf(), reply, SessionChannel.Transfer)
        if (!chatOut.trySend(event).isSuccess) return ChatSend.Busy
        return withTimeoutOrNull(CHAT_SEND_TIMEOUT) { reply.await() }
            ?: if (event.claim()) timedOut(epoch) else reply.await()
    }

    /** As [sendChat], as control message Watch (ADR-075). */
    suspend fun sendWatch(epoch: Int, payload: ByteArray): ChatSend {
        if (payload.isEmpty() || payload.size > WatchTransport.WATCH_PAYLOAD_MAX) return ChatSend.Closed
        val reply = CompletableDeferred<ChatSend>()
        val event = Event.ChatOut(epoch, payload.copyOf(), reply, SessionChannel.Control)
        if (!chatOut.trySend(event).isSuccess) return ChatSend.Busy
        return withTimeoutOrNull(CHAT_SEND_TIMEOUT) { reply.await() }
            ?: if (event.claim()) timedOut(epoch) else reply.await()
    }

    /** As [sendChat], on the stream channel (ADR-076). */
    suspend fun sendStream(epoch: Int, payload: ByteArray): ChatSend {
        if (payload.isEmpty() || payload.size > WatchTransport.STREAM_PAYLOAD_MAX) return ChatSend.Closed
        val reply = CompletableDeferred<ChatSend>()
        val event = Event.ChatOut(epoch, payload.copyOf(), reply, SessionChannel.Stream)
        try {
            if (!chatOut.trySend(event).isSuccess) return ChatSend.Busy
            return withTimeoutOrNull(CHAT_SEND_TIMEOUT) { reply.await() }
                ?: if (event.claim()) timedOut(epoch) else reply.await()
        } finally {
            // Sealed or dropped by now: the film's plaintext copy is not left behind (protocol re-review L-A).
            event.payload.fill(0)
        }
    }

    /**
     * As [sendChat], on the overlay channel (ADR-090), but never waits for a busy channel: a reaction that cannot
     * leave now is worth nothing later.
     */
    suspend fun sendOverlay(epoch: Int, payload: ByteArray): ChatSend {
        if (payload.isEmpty() || payload.size > OverlayTransport.OVERLAY_PAYLOAD_MAX) return ChatSend.Closed
        val reply = CompletableDeferred<ChatSend>()
        val event = Event.ChatOut(epoch, payload.copyOf(), reply, SessionChannel.Overlay)
        try {
            if (!chatOut.trySend(event).isSuccess) return ChatSend.Busy
            return withTimeoutOrNull(CHAT_SEND_TIMEOUT) { reply.await() }
                ?: if (event.claim()) timedOut(epoch) else reply.await()
        } finally {
            // Sealed or dropped by now, as in [sendStream]: the plaintext copy is not left behind (review L2).
            event.payload.fill(0)
        }
    }

    /**
     * As [sendOverlay], on the location channel (ADR-106): exactly [LocationTransport.LOCATION_PAYLOAD_SIZE] bytes,
     * never waiting for a busy channel, since the next sample replaces this one anyway.
     */
    suspend fun sendLocation(epoch: Int, payload: ByteArray): ChatSend {
        if (payload.size != LocationTransport.LOCATION_PAYLOAD_SIZE) return ChatSend.Closed
        val reply = CompletableDeferred<ChatSend>()
        val event = Event.ChatOut(epoch, payload.copyOf(), reply, SessionChannel.Location)
        try {
            if (!chatOut.trySend(event).isSuccess) return ChatSend.Busy
            return withTimeoutOrNull(CHAT_SEND_TIMEOUT) { reply.await() }
                ?: if (event.claim()) timedOut(epoch) else reply.await()
        } finally {
            // Sealed or dropped by now: the plaintext copy, which holds coordinates, is not left behind.
            event.payload.fill(0)
        }
    }

    private fun timedOut(epoch: Int): ChatSend = if (linkState.value?.epoch == epoch) ChatSend.Busy else ChatSend.Closed

    /** See [ChatTransport.abortChat]. Latched like a hang-up: a poisoned session never stays up for a full queue. */
    fun abortChat(epoch: Int, security: Boolean) {
        val abort = UserCommand.ChatAbort(epoch, security)
        abortRequested.getAndUpdate { pending -> if (pending?.security == true) pending else abort }
        commands.trySend(abort)
    }

    fun decline() = command(UserCommand.Decline)

    /** Latched: a hang-up is never lost, even when every queue is full. */
    fun hangup() {
        hangupRequested.set(true)
        commands.trySend(UserCommand.Hangup)
    }

    fun setMicrophone(on: Boolean) = command(UserCommand.Microphone(on))

    fun setCamera(on: Boolean) = command(UserCommand.Camera(on))

    fun switchCamera() = command(UserCommand.SwitchCamera)

    fun setSpeakerphone(on: Boolean) = command(UserCommand.Speaker(on))

    fun setCovered(on: Boolean) = command(UserCommand.Cover(on))

    fun setLowData(on: Boolean) = command(UserCommand.LowData(on))

    /** See [WatchTransport.setStreaming]. */
    fun setStreaming(on: Boolean) = command(UserCommand.Streaming(on))

    fun setPreset(preset: VideoPreset) = command(UserCommand.Preset(preset))

    /** The bitrate range applies at once; stereo and packet time apply from the next call (they are in the SDP). */
    fun setAudioProfile(profile: AudioProfile) = command(UserCommand.Audio(profile))

    /** The default network changed (Wi-Fi to mobile data): the offerer restarts ICE at once (section 5). */
    fun onNetworkChanged() = command(UserCommand.NetworkChanged)

    /** A tap that does not fit 64 pending commands is dropped: the person can tap again. */
    private fun command(command: UserCommand) {
        commands.trySend(command)
    }

    private fun post(event: Event) {
        if (!events.trySend(event).isSuccess) overflowed.set(true)
    }

    /**
     * For advisory events (quality samples, device changes) that a later one supersedes: when the queue is full the
     * event is dropped instead of failing the call (protocol review L1); the essential events keep their guarantee.
     */
    private fun postLossy(event: Event) {
        events.trySend(event)
    }

    private fun postTimer(event: Event.Timeout) {
        if (!timers.trySend(event).isSuccess) overflowed.set(true)
    }

    private suspend fun consume() {
        try {
            loop()
        } finally {
            // Whatever ends the loop (the owner's scope, close, a bug), no connection, capture or key outlives it.
            withContext(NonCancellable) {
                attempt?.let(::retire)
                clearIncoming(remember = false)
                while (true) {
                    val left = chatOut.tryReceive().getOrNull() ?: break
                    if (left.claim()) left.reply.complete(ChatSend.Closed)
                }
            }
        }
    }

    private suspend fun loop() {
        while (true) {
            if (hangupRequested.getAndSet(false)) handleSafely(Event.Command(UserCommand.Hangup))
            abortRequested.getAndSet(null)?.let { handleSafely(Event.Command(it)) }
            val event = select {
                commands.onReceive { Event.Command(it) }
                timers.onReceive { it }
                events.onReceive { it }
                chatOut.onReceive { it }
            }
            // Checked after waking and before handling: events were lost, so this attempt's view of the session is
            // incomplete and nothing it does next can be trusted. Its remaining events are ignored by attempt id.
            if (overflowed.getAndSet(false)) attempt?.let { fail(it, ErrorCode.PLATFORM_RESOURCE_EXHAUSTED) }
            if (event is Event.Command && event.command == UserCommand.Hangup) hangupRequested.set(false)
            handleSafely(event)
        }
    }

    /**
     * A bug in one transition must not kill the loop (that would leave the call stuck with no way to hang up): the
     * current attempt fails closed with PLATFORM_INTERNAL and its keys are zeroed; the manager stays usable. Only
     * the loop's own cancellation stops it.
     */
    // Deliberately broad: any unexpected exception ends only the current attempt.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun handleSafely(event: Event) {
        try {
            handle(event)
        } catch (cancelled: CancellationException) {
            if (!currentCoroutineContext().isActive) throw cancelled
            attempt?.let { fail(it, ErrorCode.PLATFORM_INTERNAL) }
        } catch (_: Exception) {
            attempt?.let { fail(it, ErrorCode.PLATFORM_INTERNAL) }
        }
    }

    private suspend fun handle(event: Event) {
        when (event) {
            is Event.Command -> onCommand(event.command)
            is Event.Signal -> try {
                val took = onSignal(event.signal, event.byHand)
                event.taken?.complete(took)
            } finally {
                event.taken?.complete(false)
            }
            is Event.Engine -> attempt?.takeIf { it.id == event.attempt }?.let { onEngine(it, event.event) }
            is Event.Timeout -> onTimeout(event)
            is Event.SendFailed -> attempt?.takeIf { it.id == event.attempt }?.let { fail(it, event.code) }
            is Event.RestartUnsent -> attempt?.takeIf { it.id == event.attempt && it.restarts == event.generation }
                ?.let(::onRestartUnsent)
            is Event.Path -> if (attempt?.id == event.attempt && attempt?.room == false) {
                viewState.update { it.copy(path = event.path) }
            }
            is Event.Quality -> onQuality(event)
            // Lossy, so the latest state is read rather than the event's: a dropped event loses nothing.
            is Event.Device -> attempt?.let { current ->
                current.quality?.onDevice(device.value)?.let { target -> applyTarget(current, target) }
            }
            is Event.ChatOut -> if (event.claim()) {
                // A throw below is caught by handleSafely; the waiting sender must still get an answer.
                var answer = ChatSend.Closed
                try {
                    answer = onChatOut(event)
                } finally {
                    event.reply.complete(answer)
                }
            }
        }
    }

    // ---- Outbound signaling -------------------------------------------------------------------------------------

    /** Queues a signaling message; [forAttempt] makes a failed send fail that attempt (null: best effort). */
    private fun send(
        message: SignalingMessage,
        nonce: SessionNonce,
        forAttempt: Attempt?,
        essential: Boolean = true,
        restart: Long = 0,
    ) {
        val manual = byHand(message, forAttempt)
        val queued = outbound.trySend(Outbound(message, nonce, forAttempt?.id, essential, restart, manual)).isSuccess
        if (!queued && forAttempt != null && essential) overflowed.set(true)
    }

    /**
     * ADR-116: what a session connected by hand sends as its code: the first Offer or Answer and its candidates, until
     * the path first comes up. A restart (and everything else: Hello, Bye) goes to the brokers as usual, best effort.
     */
    private fun byHand(message: SignalingMessage, forAttempt: Attempt?): Boolean {
        if (forAttempt?.byHand != true || forAttempt.confirmed || forAttempt.reconnects > 0) return false
        return when (message) {
            is SignalingMessage.Offer -> !message.description.iceRestart
            is SignalingMessage.Answer -> !message.description.iceRestart
            is SignalingMessage.Candidates, SignalingMessage.CandidateEnd -> true
            else -> false
        }
    }

    /** Supervised: a throwing port fails the attempt instead of killing the sender (ENGINEERING_STANDARDS 2.10). */
    // Deliberately broad: any failure of the port is a failed send.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun deliver(item: Outbound) {
        val sent = try {
            if (item.byHand) {
                signaling.sendByHand(item.message, item.nonce)
            } else {
                signaling.send(item.message, item.nonce)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failure(ErrorCode.PLATFORM_INTERNAL)
        }
        val id = item.attempt
        if (sent is Outcome.Failure && id != null) {
            when {
                item.essential -> post(Event.SendFailed(id, sent.error.code))
                item.restart > 0 -> post(Event.RestartUnsent(id, item.restart))
            }
        }
    }

    /** Supervised like [deliver]: a failing port stops incoming signaling, never the session loop. */
    // Deliberately broad: the port is outside this class.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun receive() {
        try {
            signaling.incoming.collect { post(Event.Signal(it)) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            logger.debug(TAG, RECEIVE_FAILED)
        }
    }

    // ---- The person -----------------------------------------------------------------------------------------------

    private suspend fun onCommand(command: UserCommand) {
        when (command) {
            UserCommand.Call -> startOrJoin()
            is UserCommand.MailboxRing -> onMailboxRing(command.nonce, command.remaining, command.sentAt)
            is UserCommand.MailboxCancel -> onMailboxCancel(command.nonce)
            is UserCommand.InvitationSent -> onInvitationSent(command.nonce, command.remaining)
            UserCommand.Decline -> incomingNonce?.let { nonce ->
                clearIncoming(remember = true)
                send(SignalingMessage.Bye(ByeReason.Declined), nonce, null)
            }
            // The call screen's commands never touch a quiet session: a stale latched hang-up must not end a room,
            // and a data-only session never changes the audio route (ADR-065).
            UserCommand.Hangup -> attempt?.takeIf { !it.room }?.let { current -> hangUp(current, CallEnd.YouHungUp) }
            is UserCommand.Microphone -> updateLocalMedia { it.copy(microphoneOn = command.on) }
            is UserCommand.Camera -> updateLocalMedia { it.copy(cameraOn = command.on) }
            UserCommand.SwitchCamera -> attempt?.takeIf { it.confirmed && !it.room }?.connection?.switchCamera()
            is UserCommand.Speaker -> {
                viewState.update { it.copy(speakerphone = command.on) }
                attempt?.takeIf { !it.room }?.connection?.setSpeakerphone(command.on)
            }
            is UserCommand.Cover -> {
                viewState.update { it.copy(covered = command.on) }
                applyMedia()
            }
            is UserCommand.LowData -> {
                viewState.update { it.copy(lowData = command.on) }
                applyChoices()
            }
            is UserCommand.Streaming -> {
                streaming = command.on
                applyChoices()
                attempt?.let(::quietStreamSampling)
            }
            is UserCommand.Preset -> {
                viewState.update { it.copy(preset = command.preset) }
                applyChoices()
            }
            is UserCommand.Audio -> {
                viewState.update { it.copy(audioProfile = command.profile) }
                applyChoices()
            }
            UserCommand.NetworkChanged -> attempt?.let { restartForNetwork(it) }
            UserCommand.Room -> {
                roomsWanted = true
                startRoom()
            }
            is UserCommand.ByHand -> try {
                command.started.complete(startByHand())
            } finally {
                command.started.complete(false)
            }
            UserCommand.LeaveRoom -> {
                roomsWanted = false
                attempt?.takeIf { it.room }?.let { hangUp(it, CallEnd.None) }
            }
            is UserCommand.ChatAbort -> attempt?.takeIf { it.id == command.epoch }?.let { current ->
                when {
                    command.security -> fail(current, ErrorCode.PROTOCOL_INVALID_FIELD, security = true)
                    current.room -> fail(current, ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
                    else -> current.chatClosed = true
                }
            }
        }
    }

    private fun choices(): QualityChoices =
        viewState.value.let { view -> QualityChoices(view.preset, view.audioProfile, view.lowData, streaming) }

    private fun applyChoices() {
        val current = attempt ?: return
        current.quality?.onChoices(choices())?.let { target -> applyTarget(current, target) }
    }

    /** A refused setting is applied again with the next sample instead of being remembered as applied (L6). */
    private fun applyTarget(current: Attempt, target: QualityTarget) {
        val connection = current.connection ?: return
        if (!connection.applyQuality(target)) current.quality?.retry()
    }

    private fun partnerVideo(current: Attempt): Map<VideoCodec, CodecSupport>? =
        partnerVideo?.takeIf { (key, _) -> key.contentEquals(current.peer.partnerSigningKey) }?.second

    /**
     * Handover (CALL_QUALITY.md section 5): the offerer restarts ICE at once instead of waiting for the old path to
     * time out; media pipelines stay up. The answerer's new candidates reach the offerer by trickle (continual
     * gathering). Bounded (protocol review M1, security review L2): a restart in flight is not repeated, and
     * successive ones are spaced 5 s, 10 s, 20 s ... up to 60 s apart until the network has been quiet for two
     * minutes (ARCHITECTURE.md section 5 back-off); a change inside the spacing is left to the ordinary recovery.
     * The restart offer is best effort (H1): signaling is often reconnecting at this very moment, so a failed send
     * falls back to the ordinary, budgeted reconnect when the short answer timer ends instead of failing the call.
     * The call shows Reconnecting only when the path is actually down: when the old path stays up
     * (make-before-break) the call stays Connected throughout (H2).
     */
    private suspend fun restartForNetwork(current: Attempt) {
        if (!current.confirmed || !current.offerer) return
        if (stateOf(current) !in RESTARTABLE) return
        if (current.awaitingAnswer && current.timerKind == TimerKind.Ice) return
        val now = clock.monotonicNanos() / NANOS_PER_MILLI
        val last = current.lastHandoverAt
        if (last != null && now - last > HANDOVER_QUIET_MILLIS) current.handovers = 0
        if (last != null && now - last < handoverSpacing(current.handovers)) return
        current.handovers++
        current.lastHandoverAt = now
        disarm(current)
        if (current.transport != TransportState.Connected) setState(PeerState.Reconnecting)
        restartIce(current, handover = true)
    }

    private fun handoverSpacing(handovers: Int): Long =
        minOf(HANDOVER_SPACING_MILLIS shl (handovers - 1).coerceIn(0, MAX_BACKOFF_SHIFT), HANDOVER_SPACING_CAP_MILLIS)

    /** Once a second while confirmed, off the loop: a slow stats read never delays an event. */
    private fun startSampler(current: Attempt) {
        if (current.sampler != null) return
        val connection = current.connection ?: return
        val id = current.id
        current.sampler = scope.launch {
            while (true) {
                delay(QUALITY_PERIOD)
                val report = connection.qualityReport() ?: continue
                postLossy(Event.Quality(id, clock.monotonicNanos() / NANOS_PER_MILLI, report))
            }
        }
    }

    private fun onQuality(event: Event.Quality) {
        val current = attempt?.takeIf { it.id == event.attempt } ?: return
        if (current.room) return onQuietQuality(current, event)
        val quality = current.quality ?: return
        // The device state is re-read each second: a dropped (lossy) Device event is never lost for long.
        quality.onDevice(device.value)?.let { target -> applyTarget(current, target) }
        quality.onReport(event.atMillis, event.report)?.let { target -> applyTarget(current, target) }
        qualityState.value = quality.view()
    }

    private suspend fun startOrJoin() {
        // A quiet chat session gives way to a call: it ends (the partner sees it end) and the call starts.
        attempt?.takeIf { it.room }?.let { hangUp(it, CallEnd.None) }
        if (attempt != null) return
        val joining = incomingNonce
        val refused = (callsAllowed() as? Outcome.Failure)?.error?.code
            ?: return beginAttempt(joining)
        joining?.let { nonce ->
            clearIncoming(remember = true)
            send(SignalingMessage.Bye(ByeReason.Failure), nonce, null)
        }
        viewState.update { it.copy(state = PeerState.Failed, error = refused, lastEnd = CallEnd.Failed) }
    }

    /** A quiet session (ADR-065) only when idle: never while ringing, calling or already connected. */
    private suspend fun startRoom() {
        if (attempt != null || incomingNonce != null) return
        if (callsAllowed() is Outcome.Failure) return
        beginAttempt(joining = null, room = true)
    }

    /**
     * ADR-116: a call connected by hand. Only when no call is ringing, being placed by hand or confirmed; a quiet
     * session or an unanswered call (waiting on brokers that cannot be reached) gives way. The trust policy and the
     * identity are checked as for any call. The offerer makes its Offer at once: the two people's taps are the two
     * consents, and the partner's code is the join. The answerer waits for the partner's code, under a placeholder
     * nonce that is never sent; the Offer it reads names the session's nonce (onOffer).
     */
    private suspend fun startByHand(): Boolean {
        if (incomingNonce != null) return false
        val waiting = attempt
        if (waiting != null && (waiting.confirmed || waiting.byHand)) return false
        // The checks come before the waiting attempt gives way, so it is replaced in one turn of the loop and the call
        // view never passes through Idle: a Private call stays Private, its secure window held throughout (security
        // review M-1). A refusal ends the waiting attempt as before.
        val refused = (callsAllowed() as? Outcome.Failure)?.error?.code
        val loaded = if (refused == null) identity() else null
        val peer = (loaded as? Outcome.Success)?.value
        if (peer == null || attempt !== waiting) {
            peer?.close()
            if (attempt !== waiting) return false
            waiting?.let { hangUp(it, CallEnd.None) }
            (refused ?: (loaded as? Outcome.Failure)?.error?.code)?.let(::failByHand)
            return false
        }
        waiting?.let { hangUp(it, CallEnd.None, replaced = true) }
        // Drawing nothing for the answerer keeps this phone's use of randomness exactly that of a broker call.
        val nonce = if (peer.isOfferer) SessionNonce.random(random) else BY_HAND_PLACEHOLDER
        val current = Attempt(++attemptIds, nonce, peer, clock.nowEpochMillis(), byHand = true)
        linkDegradedState.value = false
        attempt = current
        qualityState.value = null
        clearIncoming(remember = false)
        viewState.update {
            CallView(
                state = PeerState.Preparing,
                local = it.local,
                speakerphone = it.speakerphone,
                covered = it.covered,
                lowData = it.lowData,
                preset = it.preset,
                audioProfile = it.audioProfile,
                byHand = true,
            )
        }
        setState(PeerState.Signaling)
        if (current.offerer) {
            current.partnerJoined = true
            beginOffer(current)
        } else {
            arm(current, TimerKind.Signaling, timeouts.byHand)
        }
        return true
    }

    private fun failByHand(code: ErrorCode) {
        viewState.update { it.copy(state = PeerState.Failed, error = code, lastEnd = CallEnd.Failed) }
    }

    private suspend fun beginAttempt(joining: SessionNonce?, room: Boolean = false) {
        val peer = when (val loaded = identity()) {
            is Outcome.Failure -> if (room) {
                roomState.value = RoomView(error = loaded.error.code)
                return
            } else {
                // The caller is told at once instead of waiting out its timer for a phone that cannot answer.
                joining?.let { nonce ->
                    clearIncoming(remember = true)
                    send(SignalingMessage.Bye(ByeReason.Failure), nonce, null)
                }
                viewState.update {
                    it.copy(state = PeerState.Failed, error = loaded.error.code, lastEnd = CallEnd.Failed)
                }
                return
            }
            is Outcome.Success -> loaded.value
        }
        val nonce = joining ?: SessionNonce.random(random)
        val current = Attempt(++attemptIds, nonce, peer, clock.nowEpochMillis(), room)
        linkDegradedState.value = false
        attempt = current
        if (room) return beginRoom(current, joining != null)
        qualityState.value = null // The last call's numbers are never shown as this call's (L3).
        clearIncoming(remember = false)
        viewState.update {
            CallView(
                state = PeerState.Preparing,
                local = it.local,
                speakerphone = it.speakerphone,
                covered = it.covered,
                lowData = it.lowData,
                preset = it.preset,
                audioProfile = it.audioProfile,
            )
        }
        send(SignalingMessage.Hello(HelloIntent.Connect), current.nonce, current)
        // A partner whose Nook is closed hears this call only through the mailbox (ADR-067).
        if (joining == null) {
            current.placed = true
            placedCalls(current.nonce)
        }
        setState(PeerState.Signaling)
        if (joining != null) onPartnerJoined(current) else arm(current, TimerKind.Signaling, timeouts.signaling)
    }

    private suspend fun beginRoom(current: Attempt, joining: Boolean) {
        roomState.value = RoomView(state = PeerState.Signaling)
        log(PeerState.Signaling)
        send(SignalingMessage.RoomHello, current.nonce, current)
        if (joining) onPartnerJoined(current) else arm(current, TimerKind.Signaling, timeouts.roomWait)
    }

    /** The Hello that names this attempt's kind: quiet sessions use RoomHello, calls Hello (Connect). */
    private fun hello(current: Attempt): SignalingMessage =
        if (current.room) SignalingMessage.RoomHello else SignalingMessage.Hello(HelloIntent.Connect)

    private suspend fun onPartnerJoined(current: Attempt) {
        current.partnerJoined = true
        if (current.offerer) beginOffer(current) else arm(current, TimerKind.Signaling, timeouts.signaling)
    }

    private fun updateLocalMedia(transform: (CallMediaState) -> CallMediaState) {
        viewState.update { it.copy(local = transform(it.local)) }
        applyMedia()
    }

    /** What actually leaves the phone: nothing before key confirmation, nothing while covered, else the choice. */
    private fun effectiveMedia(current: Attempt?): CallMediaState {
        val view = viewState.value
        val off = CallMediaState(microphoneOn = false, cameraOn = false)
        if (current?.confirmed != true || view.covered) return off
        // Never tell the partner the camera is on when this phone cannot capture (no permission or no camera).
        return view.local.copy(cameraOn = view.local.cameraOn && current.connection?.hasCamera == true)
    }

    private fun applyMedia() {
        val current = attempt?.takeIf { !it.room } ?: return
        val media = effectiveMedia(current)
        current.connection?.setMicrophoneEnabled(media.microphoneOn)
        current.connection?.setCameraEnabled(media.cameraOn)
        if (current.confirmed) sendControl(current, ControlMessage.Media(media))
    }

    // ---- Signaling ------------------------------------------------------------------------------------------------

    /** True when [byHand] and the call by hand took this Offer or Answer (see [acceptByHand]). */
    private suspend fun onSignal(verified: VerifiedSignal, byHand: Boolean = false): Boolean {
        val message = (verified.signal as? DecodedSignal.Message)?.message ?: return false
        val nonce = verified.sessionNonce
        val current = attempt
        // What the call by hand waited for before this signal: whether it took the code is read from what changed
        // (review L-2), never from the role alone.
        val before = byHandStep(current, byHand)
        // Every accepted signal of this attempt moves the ordering baseline, so an older Hello (withheld by a
        // broker) can never end this attempt or ring after it.
        // Hellos and RoomHellos pass their own ordering check (freshHello) instead: moving the baseline first would
        // make the partner's join of this phone's own quiet session look stale (protocol review H1).
        val hello = message is SignalingMessage.Hello || message == SignalingMessage.RoomHello
        val owned = current?.owns(nonce) == true
        if (!hello && owned) moveBaseline(verified)
        when (message) {
            is SignalingMessage.Hello -> onHello(current, verified)
            SignalingMessage.RoomHello -> onRoomHello(current, verified)
            is SignalingMessage.Offer -> if (current != null && !current.offerer) {
                onOffer(current, nonce, message, byHand)
            }
            is SignalingMessage.Answer -> if (current != null && current.offerer && current.owns(nonce)) {
                onAnswer(current, message.description)
            }
            is SignalingMessage.Candidates -> if (current != null && current.owns(nonce)) {
                message.candidates.forEach { candidate -> addRemote(current, candidate) }
            }
            is SignalingMessage.Bye -> onBye(current, nonce, message.reason)
            SignalingMessage.CandidateEnd, SignalingMessage.Nudge -> Unit
        }
        // ADR-116: the Offer an answerer by hand read from a code named this attempt's nonce only now (onOffer), so it
        // moves the baseline now: no Hello the partner sent before that code can end this attempt or ring after it.
        if (!hello && !owned) moveBaselineIfAdopted(current, verified)
        return tookByHand(current, before, nonce, message)
    }

    private fun byHandStep(current: Attempt?, byHand: Boolean): ByHandStep? =
        if (byHand && current != null) ByHandStep(current.awaitingAnswer, current.connection != null) else null

    /**
     * The step a call by hand was at when a code was handed to it: the offerer's wait for the Answer, the answerer's
     * connection (made by the partner's Offer).
     */
    private class ByHandStep(val awaitingAnswer: Boolean, val connected: Boolean)

    private fun moveBaselineIfAdopted(current: Attempt?, verified: VerifiedSignal) {
        if (current != null && attempt === current && current.owns(verified.sessionNonce)) moveBaseline(verified)
    }

    /**
     * Whether a call by hand took [message] from a code (review L-2): the attempt is still the live one and owns the
     * code's nonce, and the code moved it on. An answerer's Offer made its connection (and so its Answer); an
     * offerer's Answer ended its wait for the Answer and was applied. A dropped code (no wait for an Answer, an Offer
     * for a connection that already exists), a refused fingerprint or a connection that could not open (both end the
     * attempt) is not taken.
     */
    private fun tookByHand(
        current: Attempt?,
        before: ByHandStep?,
        nonce: SessionNonce,
        message: SignalingMessage,
    ): Boolean {
        val mine = current?.takeIf { alive(it) && it.byHand && it.owns(nonce) }
        if (mine == null || before == null) return false
        return when (message) {
            is SignalingMessage.Offer -> !mine.offerer && !before.connected && mine.connection != null
            is SignalingMessage.Answer -> mine.offerer && before.awaitingAnswer && !mine.awaitingAnswer
            else -> false
        }
    }

    private fun moveBaseline(verified: VerifiedSignal) {
        lastHelloCounter = maxOf(lastHelloCounter, verified.counter)
        lastHelloAt = clock.bootElapsedMillis()
    }

    /**
     * ADR-116: until a call by hand is confirmed, a partner Hello or RoomHello under another nonce sealed before this
     * phone's tap is older than the call by hand and changes nothing (protocol review H1). The offerer by hand has no
     * partner signal to move the baseline until it reads the answer, and the answerer none until it reads the offer,
     * so the tap itself is the bound. The partner's timestamp is on the partner's clock, so the tap is moved onto it
     * by the skew signaling learned (review L-3a): a partner clock ahead of this one by d stamps a Hello it sealed
     * just before the tap up to d later, and is still refused. The skew is bounded to [0, the signaling skew bound]:
     * a partner clock behind this one delays a genuinely newer call by at most the difference (their Hello repeats
     * pass once it is past), as before.
     */
    private fun olderThanByHand(current: Attempt?, verified: VerifiedSignal): Boolean {
        val waiting = current?.takeIf { it.byHand && !it.confirmed } ?: return false
        if (waiting.owns(verified.sessionNonce)) return false
        val ahead = signaling.partnerAheadMillis.coerceIn(0L, ClockSkew.DEFAULT_MAX_SKEW_MILLIS)
        return verified.timestampMillis < waiting.startedAt + ahead
    }

    /**
     * The ordering rules every Hello passes (PROTOCOL.md section 3 step 2): never a nonce that ended, never older than
     * the last accepted signal. The baseline is forgotten five minutes after the last accepted one, whatever is
     * running (quiet sessions keep an attempt open almost all the time): signaling's freshness check already refuses
     * any frame more than three minutes old, so no withheld Hello can be accepted by the reset (protocol review M10).
     * Only accepted signals refresh the time, so a stale baseline cannot keep refusing the partner forever.
     */
    private fun freshHello(verified: VerifiedSignal): Boolean {
        if (verified.sessionNonce in endedNonces) return false
        val now = clock.bootElapsedMillis()
        if (now - lastHelloAt > BASELINE_RESET_MILLIS) lastHelloCounter = Long.MIN_VALUE
        if (verified.counter <= lastHelloCounter) return false
        lastHelloCounter = verified.counter
        lastHelloAt = now
        return true
    }

    /**
     * The partner opened or joined a quiet session (ADR-065). Never rings: idle, this phone joins; its own quiet
     * session merges by the glare rules; a newer one replaces a stale one. A confirmed session is ended by it only
     * through the liveness probe (the partner lost it), and a call this phone is placing ignores it (the partner's
     * phone will ring for that call instead).
     */
    private suspend fun onRoomHello(current: Attempt?, verified: VerifiedSignal) {
        if (olderThanByHand(current, verified) || !freshHello(verified)) return
        val nonce = verified.sessionNonce
        when {
            current == null -> if (incomingNonce == null) joinRoom(nonce)
            current.owns(nonce) -> if (!current.partnerJoined) onPartnerJoined(current) else scheduleResend(current)
            current.confirmed -> startProbe(current, nonce, room = true)
            !current.room -> if (current.partnerJoined) {
                // The partner gave up the call being set up and is back in a quiet session.
                end(current, CallEnd.PartnerHungUp)
                joinRoom(nonce)
            }
            !current.partnerJoined -> onUnjoinedRoomHello(current, verified)
            else -> {
                end(current, CallEnd.None)
                joinRoom(nonce)
            }
        }
    }

    /** Both phones announced a quiet session: the same window rule as calls, and the later announcement wins. */
    private suspend fun onUnjoinedRoomHello(current: Attempt, verified: VerifiedSignal) {
        val nonce = verified.sessionNonce
        val offset = verified.timestampMillis - current.startedAt
        val window = timeouts.glareWindow.inWholeMilliseconds
        when {
            abs(offset) <= window -> glare(current, nonce)
            offset > window -> {
                val own = current.nonce
                end(current, CallEnd.None)
                send(SignalingMessage.Bye(ByeReason.Hangup), own, null)
                joinRoom(nonce)
            }
            else -> Unit
        }
    }

    /** Joins only while this phone wants quiet sessions ([connectRoom] since the last [leaveRoom], protocol M7). */
    private suspend fun joinRoom(nonce: SessionNonce) {
        if (!roomsWanted || nonce in endedNonces || callsAllowed() is Outcome.Failure) return
        beginAttempt(joining = nonce, room = true)
    }

    private fun onBye(current: Attempt?, nonce: SessionNonce, reason: ByeReason) {
        // A cancelled restart call must not ring when a running probe times out.
        if (current?.probeNonce == nonce) current.probeNonce = null
        when {
            current != null && nonce == current.nonce && current.adoptedFrom != null && current.connection == null ->
                revertAdoption(current, nonce)
            current != null && current.owns(nonce) -> when (reason) {
                ByeReason.Declined -> end(current, CallEnd.PartnerDeclined)
                ByeReason.Busy -> end(current, CallEnd.PartnerBusy)
                ByeReason.Hangup -> end(current, CallEnd.PartnerHungUp)
                ByeReason.Failure -> fail(current, ErrorCode.PEER_CONNECTION_FAILED, notify = false)
                ByeReason.Incompatible -> fail(current, ErrorCode.PEER_INCOMPATIBLE_VERSION, notify = false)
            }
            nonce == incomingNonce -> clearIncoming(remember = true)
            // A Bye that overtook its Hello (another broker was faster): the late Hello must not ring.
            else -> remember(nonce)
        }
    }

    /**
     * The offerer's call this phone adopted in glare has ended before any connection (its Hello was a withheld one
     * from a call the partner already cancelled): this phone's own call goes on waiting for the partner's join,
     * instead of ending with it (protocol review M1).
     */
    private fun revertAdoption(current: Attempt, adopted: SessionNonce) {
        val own = current.adoptedFrom ?: return
        remember(adopted)
        current.aliases -= own
        current.nonce = own
        current.adoptedFrom = null
        current.partnerJoined = false
        current.pendingRemote.clear()
        // Back to waiting for its own invitation: the same deadline, and the Hello repeats again (review L3).
        if (current.invited) {
            val left = (current.invitedUntilNanos - clock.monotonicNanos()).nanoseconds
            if (left > Duration.ZERO) {
                arm(current, TimerKind.Signaling, left)
                scheduleHello(current)
            } else {
                // The invitation is already over: unanswered now, as its timer would have said (review N4).
                end(current, CallEnd.NoAnswer)
                send(SignalingMessage.Bye(ByeReason.Hangup), own, null)
            }
        }
    }

    private suspend fun onHello(current: Attempt?, verified: VerifiedSignal) {
        val nonce = verified.sessionNonce
        // Counters are time-based and increase per sender: an older Hello (delayed or replayed) changes nothing.
        // A quiet phone forgets the baseline (protocol review L5, security L-4): after the partner's clock stepped
        // back, or a new pairing, their Hellos would otherwise be ignored. Signals that old are refused by signaling
        // freshness (ADR-040) before they get here, so this reopens nothing.
        if (olderThanByHand(current, verified) || !freshHello(verified)) return
        when {
            // A repeat of the Hello already ringing keeps its ring as it is: its end and whether a newer mailbox
            // invitation may replace it (protocol review L1).
            current == null -> if (nonce != incomingNonce) ringFor(nonce)
            // The partner is calling: a quiet chat session gives way (it is newer than everything in it) and rings.
            // Not while a ring cannot show (a delivery hold, ADR-084): the session the hold keeps stays (round 4, L1).
            current.room && !current.owns(nonce) -> if (mayRing()) {
                hangUp(current, CallEnd.None)
                ringFor(nonce)
            }
            current.owns(nonce) -> if (!current.partnerJoined) {
                onPartnerJoined(current)
            } else {
                resendJoin(current)
                scheduleResend(current)
            }
            // ADR-116: the brokers carry the partner's call after all; it rings instead of the wait for a code.
            !current.partnerJoined && current.byHand -> {
                end(current, CallEnd.None)
                ringFor(nonce)
            }
            !current.partnerJoined -> onUnjoinedHello(current, verified)
            current.confirmed -> startProbe(current, nonce)
            // Partner signals move the counter baseline, so this Hello is newer than everything of this attempt the
            // partner sent: they started over.
            else -> {
                // The partner started over during setup (restart): this setup cannot finish; ring for the new one.
                end(current, CallEnd.Failed)
                ringFor(nonce)
            }
        }
    }

    /**
     * Glare (both called): the offerer keeps its nonce and takes the answerer's as an alias; the answerer adopts the
     * offerer's and says so with another Hello.
     */
    private suspend fun glare(current: Attempt, nonce: SessionNonce) {
        if (current.offerer) {
            // An invited offerer may glare with a call that started after its last Hello repeat: the partner has not
            // seen a current Hello from it, so it says so again and the partner adopts (protocol review H1).
            if (current.invited) send(hello(current), current.nonce, current)
            current.aliases += nonce
        } else {
            current.adoptedFrom = current.nonce
            current.aliases += current.nonce
            current.nonce = nonce
            send(hello(current), nonce, current)
        }
        onPartnerJoined(current)
    }

    /**
     * A partner Hello under another nonce while this phone's call is unanswered. The same rule on both phones
     * (protocol review M2):
     * - sent within [SessionTimeouts.glareWindow] of this attempt's start, either way: both called, resolve glare;
     * - sent later: the partner gave up waiting and called back, so this call ends quietly and theirs rings; except
     *   while this call is invited (ADR-067): it repeats its Hello, so the partner sees it as current and resolves
     *   glare, and so does this phone (protocol review M-A);
     * - sent earlier: a Hello from an abandoned call that a broker withheld; it changes nothing (review N1).
     * Timestamps come from the partner's clock; with clocks further apart than the window the cases shift, and the
     * attempt times out or rings instead, never connecting the wrong call.
     */
    private suspend fun onUnjoinedHello(current: Attempt, verified: VerifiedSignal) {
        val nonce = verified.sessionNonce
        val offset = verified.timestampMillis - current.startedAt
        val window = timeouts.glareWindow.inWholeMilliseconds
        when {
            abs(offset) <= window || (current.invited && offset > window) -> glare(current, nonce)
            offset > window -> {
                val own = current.nonce
                end(current, CallEnd.None)
                send(SignalingMessage.Bye(ByeReason.Hangup), own, null)
                ringFor(nonce)
            }
            else -> Unit
        }
    }

    /**
     * A mailbox invitation (ADR-067): only when no call is being set up or running, and only for a call this phone
     * may ring for. A quiet session then gives way, as for a signaled Hello (protocol review M2). Another ringing
     * call wins unless it too came through the mailbox and was sent earlier: the caller of that one called again.
     */
    private suspend fun onMailboxRing(nonce: SessionNonce, remaining: Duration, sentAt: Long) {
        val current = attempt
        if (current?.room == false || remaining <= Duration.ZERO || nonce == incomingNonce) return
        val ringing = incomingNonce
        val replaces = ringing != null && mailboxRingSentAt?.let { older -> sentAt > older } == true
        if (ringing != null && !replaces) return
        if (nonce in endedNonces || !mayRing() || callsAllowed() is Outcome.Failure) return
        // Replaced without showing "not ringing" in between, so the notification for the newer one stays (M2).
        if (replaces) remember(ringing)
        if (current != null) hangUp(current, CallEnd.None)
        // Never longer than an invited call waits, whatever the sender's clock claims (protocol review L2).
        ringFor(nonce, minOf(remaining, timeouts.invitedWait))
        if (incomingNonce == nonce) {
            mailboxRingSentAt = sentAt
        } else if (replaces) {
            // The newer one could not ring after all: the replaced one must not keep ringing (review N3).
            clearIncoming(remember = true)
        }
    }

    /** The caller gave up its invited call (ADR-067): a ring for it stops; otherwise it is remembered, never rung. */
    private fun onMailboxCancel(nonce: SessionNonce) {
        if (nonce == incomingNonce) clearIncoming(remember = true) else remember(nonce)
    }

    /** This phone's invitation went out: its call waits until the invitation ends, repeating its Hello. */
    private fun onInvitationSent(nonce: SessionNonce, remaining: Duration) {
        val current = attempt?.takeIf { it.waitingForPartner(nonce) } ?: return
        if (remaining <= Duration.ZERO) return
        val wait = minOf(remaining, timeouts.invitedWait)
        current.invited = true
        current.invitedUntilNanos = clock.monotonicNanos() + wait.inWholeNanoseconds
        arm(current, TimerKind.Signaling, wait)
        scheduleHello(current)
    }

    /**
     * The offerer repeats its Hello: this answerer joined, yet no offer came, so its join Hello may have been lost.
     * Sent again, at most [MAX_JOIN_RESENDS] times per attempt (protocol review L-I).
     */
    private fun resendJoin(current: Attempt) {
        if (current.offerer || current.remoteUfrag != null || current.confirmed) return
        if (current.joinResends >= MAX_JOIN_RESENDS) return
        current.joinResends++
        send(hello(current), current.nonce, current)
    }

    /** This phone's own call, still waiting for the partner's Hello under [nonce]. */
    private fun Attempt.waitingForPartner(nonce: SessionNonce): Boolean =
        !room && nonce == this.nonce && !partnerJoined && timerKind == TimerKind.Signaling

    private fun scheduleHello(current: Attempt) {
        val generation = ++generations
        current.helloGeneration = generation
        current.hello?.cancel()
        current.hello = scope.launch {
            delay(timeouts.helloEvery)
            postTimer(Event.Timeout(generation, TimerKind.Hello))
        }
    }

    /**
     * The answerer adopted this attempt's nonce with another Hello. If its adoption came after the Offer arrived
     * (the offerer's Hello was on a slower broker), the answerer dropped the Offer and its candidates. An answer
     * normally follows at once; if none came within [OFFER_RESEND_DELAY_MILLIS], send them again. Bounded per attempt.
     */
    private fun scheduleResend(current: Attempt) {
        if (!resendable(current) || current.offerResends >= MAX_OFFER_RESENDS) return
        val generation = ++generations
        current.resendGeneration = generation
        current.resend?.cancel()
        current.resend = scope.launch {
            delay(OFFER_RESEND_DELAY_MILLIS)
            postTimer(Event.Timeout(generation, TimerKind.Resend))
        }
    }

    /** Only the first offer of an unconfirmed attempt, while its answer is still missing. */
    private fun resendable(current: Attempt): Boolean = current.offerer && current.lastOffer != null &&
        current.awaitingAnswer && current.remoteUfrag == null && !current.confirmed && current.reconnects == 0

    /** Re-sends, then re-arms while still unanswered (bounded by [MAX_OFFER_RESENDS]), so one loss is survived. */
    private fun resendOffer(current: Attempt) {
        val offer = current.lastOffer ?: return
        if (!resendable(current) || current.offerResends >= MAX_OFFER_RESENDS) return
        current.offerResends++
        send(offer, current.nonce, current)
        current.sentCandidates.chunked(SignalingBodies.MAX_CANDIDATES).forEach { batch ->
            send(SignalingMessage.Candidates(batch), current.nonce, current, essential = false)
        }
        if (current.gatheringDone) send(SignalingMessage.CandidateEnd, current.nonce, current, essential = false)
        scheduleResend(current)
    }

    private suspend fun ringFor(nonce: SessionNonce, duration: Duration = timeouts.ring) {
        if (nonce in endedNonces) return
        // Only a partner the trust policy allows to call can make this phone ring (unverified: never).
        if (!mayRing() || callsAllowed() is Outcome.Failure) return
        incomingNonce = nonce
        mailboxRingSentAt = null
        ring?.cancel()
        val generation = ++generations
        ringGeneration = generation
        ring = scope.launch {
            delay(duration)
            postTimer(Event.Timeout(generation, TimerKind.Ring))
        }
        viewState.update { it.copy(incomingCall = true, lastEnd = CallEnd.None) }
    }

    /**
     * A Hello under a new nonce during a confirmed call is either a partner who restarted (the live session is
     * gone on their side) or a stale signal. A sealed Ping over the live control channel decides: a Pong within
     * [SessionTimeouts.probe] keeps the call and forgets the Hello; silence ends the call and rings.
     */
    private fun startProbe(current: Attempt, nonce: SessionNonce, room: Boolean = false) {
        // A newer Hello while probing replaces the nonce that would ring (protocol review N2); one Ping is enough.
        val probing = current.probeNonce != null
        current.probeNonce = nonce
        current.probeRoom = room
        if (probing) return
        current.probeToken = random.nextLong()
        sendControl(current, ControlMessage.Ping(current.probeToken))
        val generation = ++generations
        current.probeGeneration = generation
        current.probe = scope.launch {
            delay(timeouts.probe)
            postTimer(Event.Timeout(generation, TimerKind.Probe))
        }
    }

    // Each check of an Offer fails closed on its own (PROTOCOL.md section 3 steps 4 to 6), in order.
    @Suppress("ReturnCount")
    private suspend fun onOffer(
        current: Attempt,
        nonce: SessionNonce,
        offer: SignalingMessage.Offer,
        byHand: Boolean = false,
    ) {
        // ADR-116: the answerer by hand has no nonce of its own; the partner's first Offer read from their code names
        // it. Only the partner can sign an Offer, and only a code the person scanned or pasted can do this.
        // A code from an attempt that already ended here names no live call (review L-2).
        val adoptable = byHand && !offer.description.iceRestart && nonce !in endedNonces
        if (adoptable && waitsForCode(current)) current.nonce = nonce
        if (!current.owns(nonce)) return
        // The offerer never changes its nonce, so the one its first Offer carries is the session's: the Answer and
        // the handshake use it, even if a stale glare Hello made this phone adopt another (protocol review M1).
        // Only a nonce this phone already owns can be chosen, so this confers nothing new.
        if (!current.offerer && current.connection == null && nonce != current.nonce) {
            // The nonce left behind belongs to no live call (the offerer offers only under its own): drop it, so its
            // late Bye cannot end this call (protocol review N1). Its buffered candidates go with it (N3).
            val dead = current.nonce
            current.aliases -= nonce
            current.aliases -= dead
            remember(dead)
            current.nonce = nonce
            current.adoptedFrom = null
            current.pendingRemote.clear()
        }
        // Implicit join (PROTOCOL.md section 3 step 2): only the partner can sign an Offer under the nonce this
        // phone called with, so it proves the join even if the partner's Hello is still on a slower broker.
        if (!current.partnerJoined) current.partnerJoined = true
        val description = offer.description
        val fingerprint = verifiedFingerprint(current, description) ?: return
        if (description.iceRestart) return onRestartOffer(current, fingerprint, description)
        if (current.connection != null) return
        current.remoteFingerprint = fingerprint
        val connection = openConnection(current) ?: return
        if (!applyRemote(current, connection, isOffer = true, description.sdp)) return
        if (!answer(current, connection, iceRestart = false)) return
        setState(PeerState.Connecting)
        // By hand, the path can only come up once the partner has read this phone's code (ADR-116).
        arm(current, TimerKind.Ice, if (current.byHand) timeouts.byHand else timeouts.ice)
    }

    /** An answerer by hand that has not yet read the partner's Offer (ADR-116). */
    private fun waitsForCode(current: Attempt): Boolean =
        current.byHand && !current.offerer && !current.partnerJoined && current.connection == null

    private suspend fun onRestartOffer(current: Attempt, fingerprint: ByteArray, description: SessionDescription) {
        val connection = current.connection ?: return
        if (!fingerprint.contentEquals(current.remoteFingerprint)) {
            return fail(current, ErrorCode.CRYPTO_FINGERPRINT_MISMATCH, security = true)
        }
        if (!applyRemote(current, connection, isOffer = true, description.sdp)) return
        answer(current, connection, iceRestart = true)
    }

    /** Applies a remote description, then the buffered candidates of its ICE generation. False if the attempt ended. */
    private suspend fun applyRemote(
        current: Attempt,
        connection: RtcConnection,
        isOffer: Boolean,
        sdp: String,
    ): Boolean {
        val applied = connection.setRemoteDescription(isOffer, sdp)
        if (!alive(current)) return false
        if (applied is Outcome.Failure) {
            fail(current, applied.error.code)
            return false
        }
        val ufrag = IceUfrag.ofSdp(sdp)
        current.remoteUfrag = ufrag
        if (ufrag != null) {
            current.appliedUfrags.remove(ufrag)
            current.appliedUfrags += ufrag
            while (current.appliedUfrags.size > MAX_GENERATIONS) {
                current.appliedUfrags.remove(current.appliedUfrags.first())
            }
        }
        val buffered = current.pendingRemote.toList()
        current.pendingRemote.clear()
        buffered.forEach { addRemote(current, it) }
        return true
    }

    private suspend fun answer(current: Attempt, connection: RtcConnection, iceRestart: Boolean): Boolean {
        val created = connection.createAnswer()
        if (!alive(current)) return false
        val sdp = when (created) {
            is Outcome.Failure -> {
                fail(current, created.error.code)
                return false
            }
            is Outcome.Success -> created.value
        }
        val fingerprint = ownFingerprint(current, sdp) ?: return false
        // A restart answer is best effort, like the restart offer (protocol re-review): the offerer's timer and
        // back-off recover a lost one, so a broker outage on this phone's own network change never ends the call.
        send(SignalingMessage.Answer(description(iceRestart, fingerprint, sdp)), current.nonce, current, !iceRestart)
        return true
    }

    private suspend fun beginOffer(current: Attempt) {
        val connection = openConnection(current) ?: return
        val created = connection.createOffer(iceRestart = false)
        if (!alive(current)) return
        val sdp = when (created) {
            is Outcome.Failure -> return fail(current, created.error.code)
            is Outcome.Success -> created.value
        }
        val fingerprint = ownFingerprint(current, sdp) ?: return
        current.awaitingAnswer = true
        val offer = SignalingMessage.Offer(description(false, fingerprint, sdp))
        current.lastOffer = offer
        send(offer, current.nonce, current)
        arm(current, TimerKind.Signaling, if (current.byHand) timeouts.byHand else timeouts.signaling)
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
        if (!applyRemote(current, connection, isOffer = false, description.sdp)) return
        if (!description.iceRestart && !current.confirmed) setState(PeerState.Connecting)
        if (description.iceRestart && current.transport == TransportState.Connected) {
            // The path is up (it recovered, or the old one stayed up through a handover) and the aggregate state
            // usually stays connected through a restart, so no Connected event will follow: the restart ends here
            // instead of leaving the call shown as Reconnecting until its timer runs out (protocol review H2).
            if (current.timerKind == TimerKind.Ice) disarm(current)
            if (current.confirmed) setState(PeerState.Connected)
        } else {
            arm(current, TimerKind.Ice, timeouts.ice)
        }
    }

    /**
     * A quiet session never carries media (ADR-065): a description with any section other than the data section
     * (m=application) is refused as a security event, so no track of any kind can ever be negotiated into it
     * (security review L4: an allow-list, not a deny-list of audio and video). O(n) in the description.
     */
    private fun mediaAllowed(current: Attempt, sdp: String): Boolean {
        if (!current.room) return true
        val media = sdp.lineSequence().any { line -> line.startsWith("m=") && !line.startsWith("m=application ") }
        if (media) fail(current, ErrorCode.CRYPTO_MEDIA_PROTECTION_FAILED, security = true)
        return !media
    }

    /**
     * The fingerprint in the signed envelope must be the one inside the SDP itself (section 4.3); a quiet session's
     * description must carry no media.
     */
    private fun verifiedFingerprint(current: Attempt, description: SessionDescription): ByteArray? {
        val signed = description.fingerprint.toByteArray()
        val inSdp = (SdpFingerprint.sha256(description.sdp) as? Outcome.Success)?.value
        if (description.fingerprintAlgorithm != FingerprintAlgorithm.Sha256 || inSdp == null ||
            !inSdp.contentEquals(signed)
        ) {
            fail(current, ErrorCode.CRYPTO_FINGERPRINT_MISMATCH, security = true)
            return null
        }
        return signed.takeIf { mediaAllowed(current, description.sdp) }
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

    /**
     * Adds a remote candidate when it belongs to the applied description's ICE generation; otherwise buffers it (at
     * most 64) until the description of its generation arrives, as after an ICE restart.
     */
    private fun addRemote(current: Attempt, candidate: IceCandidate) {
        val connection = current.connection
        val ufrag = IceUfrag.ofCandidate(candidate.line)
        val applied = current.remoteUfrag
        val sameGeneration = ufrag == null || ufrag == applied
        if (connection != null && applied != null && sameGeneration) {
            connection.addRemoteCandidate(candidate)
        } else if (ufrag != null && ufrag in current.appliedUfrags) {
            // A late candidate of an older generation: stale, never buffered (it would crowd out the new ones).
            return
        } else if (current.pendingRemote.size < MAX_PENDING_CANDIDATES) {
            current.pendingRemote.addLast(candidate)
        }
    }

    private suspend fun openConnection(current: Attempt): RtcConnection? {
        val id = current.id
        val events = object : RtcEvents {
            fun emit(event: EngineEvent) = post(Event.Engine(id, event))

            override fun onLocalCandidate(candidate: IceCandidate) = emit(EngineEvent.Candidate(candidate))

            override fun onGatheringComplete() = emit(EngineEvent.GatheringDone)

            override fun onTransportState(state: TransportState) = emit(EngineEvent.Transport(state))

            override fun onChannelOpen(channel: SessionChannel) {
                if (channel == SessionChannel.Control) emit(EngineEvent.ChannelOpen(channel))
            }

            override fun onChannelClosed(channel: SessionChannel) {
                if (channel !in READ_CHANNELS && channel !in LOSSY_CHANNELS) return
                emit(EngineEvent.ChannelClosed(channel))
            }

            /**
             * Filtered before queueing: control, chat, transfer, stream and overlay are read, never above their
             * maximum.
             */
            override fun onChannelMessage(channel: SessionChannel, bytes: ByteArray) {
                when {
                    channel !in READ_CHANNELS && channel !in LOSSY_CHANNELS -> Unit
                    bytes.size > channel.maxFrame -> emit(EngineEvent.OversizeFrame)
                    channel == SessionChannel.Overlay -> emit(EngineEvent.OverlayFrame(bytes))
                    channel == SessionChannel.Location -> emit(EngineEvent.LocationFrame(bytes))
                    channel == SessionChannel.Control -> emit(EngineEvent.Message(bytes))
                    channel == SessionChannel.Chat -> emit(EngineEvent.ChatFrame(bytes))
                    channel == SessionChannel.Stream -> emit(EngineEvent.StreamFrame(bytes))
                    else -> emit(EngineEvent.TransferFrame(bytes))
                }
            }

            override fun onOversizeFrame(channel: SessionChannel) {
                if (channel in READ_CHANNELS || channel in LOSSY_CHANNELS) emit(EngineEvent.OversizeFrame)
            }

            override fun onMediaProtectionFailed() = emit(EngineEvent.MediaProtectionFailed)

            override fun onPartnerFrames(authentic: Boolean) = emit(EngineEvent.PartnerFrames(authentic))
        }
        // The camera track always exists (capture stays off until confirmed and while the camera is off), so the
        // camera can be turned on mid-call. An engine without camera access downgrades to receive-only video.
        val media = if (current.room) {
            MediaOptions.DATA_ONLY
        } else {
            MediaOptions(
                audio = true,
                video = true,
                audioProfile = viewState.value.audioProfile,
                videoCodecs = CodecRanking.rank(
                    VideoCodec.entries.toSet(),
                    engine.videoCodecSupport(),
                    partnerVideo(current),
                ),
            )
        }
        // Unreadable settings or relay-only without a usable relay fail the attempt: never a quiet direct path.
        val opened = when (val config = iceConfig()) {
            is Outcome.Failure -> config
            is Outcome.Success -> engine.open(config.value, media, events)
        }
        if (!alive(current)) {
            (opened as? Outcome.Success)?.value?.close()
            return null
        }
        return when (opened) {
            is Outcome.Failure -> {
                fail(current, opened.error.code)
                null
            }
            is Outcome.Success -> opened.value.also { connection ->
                current.connection = connection
                // Nothing is sent or played before mutual key confirmation (ADR-060 item 2).
                connection.setMicrophoneEnabled(false)
                connection.setCameraEnabled(false)
                connection.setReceiving(false)
                if (!current.room) {
                    connection.setSpeakerphone(viewState.value.speakerphone)
                    val quality = CallQuality(choices(), device.value, audioProcessing = engine.audioProcessing())
                    current.quality = quality
                    applyTarget(current, quality.initial())
                }
            }
        }
    }

    private fun description(iceRestart: Boolean, fingerprint: ByteArray, sdp: String) =
        SessionDescription(iceRestart, FingerprintAlgorithm.Sha256, WireBytes.of(fingerprint), sdp)

    // ---- Engine ---------------------------------------------------------------------------------------------------

    private suspend fun onEngine(current: Attempt, event: EngineEvent) {
        when (event) {
            is EngineEvent.Candidate -> {
                current.outgoing.addLast(event.candidate)
                if (current.outgoing.size >= SignalingBodies.MAX_CANDIDATES) {
                    flushCandidates(current)
                } else if (!current.flushScheduled) {
                    current.flushScheduled = true
                    val generation = ++generations
                    scope.launch {
                        delay(timeouts.candidateBatchDelay)
                        postTimer(Event.Timeout(generation, TimerKind.Flush))
                    }
                }
            }
            EngineEvent.GatheringDone -> {
                flushCandidates(current)
                if (current.reconnects == 0) current.gatheringDone = true
                send(SignalingMessage.CandidateEnd, current.nonce, current, essential = false)
            }
            is EngineEvent.Transport -> onTransport(current, event.state)
            is EngineEvent.ChannelOpen -> startHandshake(current)
            is EngineEvent.ChannelClosed -> when {
                // Live reactions wait for the next session, before or after confirmation; nothing depends on them, so
                // a lossy, optional channel closing never ends a session (ADR-090).
                event.channel == SessionChannel.Overlay -> closeOverlay(current)
                // Location waits for the next session in the same way (ADR-106): the sharer's phone keeps its share and
                // the partner sees "Location turned off" after one missed window.
                event.channel == SessionChannel.Location -> closeLocation(current)
                // Chat alone closing (protocol review L1): a call goes on without it; a quiet session, which exists
                // only for chat, has failed and backs off rather than being renewed at once.
                event.channel == SessionChannel.Chat && current.confirmed ->
                    if (current.room) fail(current, ErrorCode.PEER_CONNECTION_FAILED) else current.chatClosed = true
                // Attachments wait for the next session; chat and the call are not affected (ADR-068).
                event.channel == SessionChannel.Transfer && current.confirmed -> current.transferClosed = true
                // Stream mode waits for the next session; the watch session has its own reconnect wait (ADR-076).
                event.channel == SessionChannel.Stream && current.confirmed -> closeStream(current)
                current.confirmed -> end(current, CallEnd.PartnerHungUp)
                else -> fail(current, ErrorCode.PEER_CONNECTION_FAILED)
            }
            is EngineEvent.Message -> onControlFrame(current, event.bytes)
            is EngineEvent.ChatFrame -> onChatFrame(current, event.bytes)
            is EngineEvent.TransferFrame -> onTransferFrame(current, event.bytes)
            is EngineEvent.StreamFrame -> onStreamFrame(current, event.bytes)
            is EngineEvent.OverlayFrame -> onOverlayFrame(current, event.bytes)
            is EngineEvent.LocationFrame -> onLocationFrame(current, event.bytes)
            EngineEvent.OversizeFrame -> fail(current, ErrorCode.PROTOCOL_OVERSIZE, security = true)
            EngineEvent.MediaProtectionFailed ->
                fail(current, ErrorCode.CRYPTO_MEDIA_PROTECTION_FAILED, security = true)
            is EngineEvent.PartnerFrames -> onPartnerFrames(current, event.authentic)
        }
    }

    /** O(k) per flush, k at most 16 per batch. */
    private fun flushCandidates(current: Attempt) {
        current.flushScheduled = false
        while (current.outgoing.isNotEmpty()) {
            val batch = ArrayList<IceCandidate>(SignalingBodies.MAX_CANDIDATES)
            while (batch.size < SignalingBodies.MAX_CANDIDATES && current.outgoing.isNotEmpty()) {
                batch += current.outgoing.removeFirst()
            }
            // Kept for a glare re-send only before the first path exists; bounded like the remote buffer.
            if (current.reconnects == 0 && !current.confirmed) {
                batch.forEach { if (current.sentCandidates.size < MAX_PENDING_CANDIDATES) current.sentCandidates += it }
            }
            send(SignalingMessage.Candidates(batch), current.nonce, current, essential = false)
        }
    }

    private fun onTransport(current: Attempt, state: TransportState) {
        current.transport = state
        when (state) {
            TransportState.Connected -> {
                if (current.timerKind in RECOVERY_TIMERS) disarm(current)
                if (current.confirmed) {
                    current.reconnects = 0
                    setState(PeerState.Connected)
                    refreshPath(current)
                } else if (current.timerKind != TimerKind.Handshake) {
                    arm(current, TimerKind.Handshake, timeouts.handshake)
                }
            }
            TransportState.Disconnected -> when {
                !current.confirmed || stateOf(current) != PeerState.Connected -> Unit
                // A restart is already under way (a handover over a path that has now gone): its own timer stays, so
                // no second offer races the first one's answer.
                current.awaitingAnswer && current.timerKind == TimerKind.Ice -> setState(PeerState.Reconnecting)
                else -> {
                    setState(PeerState.Degraded)
                    arm(current, TimerKind.Degraded, timeouts.degradedGrace)
                }
            }
            // One outage, one restart: a Failed that follows the Degraded grace (or a restart in flight) is the same
            // outage, so it does not count again (protocol review N4).
            TransportState.Failed -> when {
                !current.confirmed -> fail(current, ErrorCode.PEER_ICE_TIMEOUT)
                current.timerKind == TimerKind.Restart || current.timerKind == TimerKind.Ice -> Unit
                else -> reconnect(current)
            }
            // DTLS refused the partner's certificate: an attack or a bug, never a network problem (section 4.3).
            TransportState.DtlsFailed -> fail(current, ErrorCode.CRYPTO_FINGERPRINT_MISMATCH, security = true)
            TransportState.Closed -> if (current.confirmed) end(current, CallEnd.PartnerHungUp)
            TransportState.New, TransportState.Connecting -> Unit
        }
    }

    /**
     * A restart offer could not be sent (every broker reconnecting, protocol review H1). The call does not end: with
     * the path down, the restart's wait shrinks to the Degraded grace, after which the ordinary reconnect (counted
     * against the budget, backed off) sends another, so the brokers get time to come back and the budget still
     * bounds it. With the path up the restart's own timer ends it quietly.
     */
    private fun onRestartUnsent(current: Attempt) {
        if (!current.confirmed || !current.awaitingAnswer || current.timerKind != TimerKind.Ice) return
        if (current.transport != TransportState.Connected) arm(current, TimerKind.Ice, timeouts.degradedGrace)
    }

    /** ICE restart by the offerer with exponential back-off and jitter; the answerer waits for the restart offer. */
    private fun reconnect(current: Attempt) {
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

    private suspend fun restartIce(current: Attempt, handover: Boolean = false) {
        val connection = current.connection ?: return fail(current, ErrorCode.PEER_CONNECTION_FAILED)
        val created = connection.createOffer(iceRestart = true)
        if (!alive(current)) return
        val sdp = when (created) {
            is Outcome.Failure -> return reconnect(current)
            is Outcome.Success -> created.value
        }
        val fingerprint = ownFingerprint(current, sdp) ?: return
        current.awaitingAnswer = true
        // Candidates of the new generation wait for the restart answer (they carry its ufrag, not the old one).
        // A new offer supersedes any unanswered generation: its buffered candidates go (protocol review L6).
        current.remoteUfrag = null
        current.pendingRemote.clear()
        // A restart offer is best effort (H1): a failed send shortens its wait ([onRestartUnsent]). A handover's
        // answer timer is short; when it ends without the path, the ordinary reconnect (counted, backed off) follows.
        current.restarts++
        send(
            SignalingMessage.Offer(description(true, fingerprint, sdp)),
            current.nonce,
            current,
            essential = false,
            restart = current.restarts,
        )
        arm(current, TimerKind.Ice, if (handover) timeouts.degradedGrace * 2 else timeouts.ice)
    }

    /** Off the event loop: stats can take up to 2 s and must never delay a hang-up. */
    private fun refreshPath(current: Attempt) {
        val connection = current.connection ?: return
        val id = current.id
        scope.launch { post(Event.Path(id, connection.selectedPath())) }
    }

    // ---- Application handshake and control channel ----------------------------------------------------------------

    private fun startHandshake(current: Attempt) {
        // Idempotent: a duplicate or late channel-open must never start a second handshake.
        if (current.handshake != null || current.session != null) return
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
            localMinor = protocolMinor,
        )
        val handshake = SessionHandshake(params, random) // Owns params: closing it zeroes their secret copies.
        current.handshake = handshake
        if (current.timerKind != TimerKind.Handshake) arm(current, TimerKind.Handshake, timeouts.handshake)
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

    private suspend fun onControlFrame(current: Attempt, bytes: ByteArray) {
        val session = current.session
        if (session == null) {
            onHandshakeFrame(current, bytes)
            return
        }
        val message = openControl(current, session, bytes) ?: return
        if (!current.confirmed && message != ControlMessage.Ready) {
            return fail(current, ErrorCode.CRYPTO_HANDSHAKE_FAILED, security = true)
        }
        when (message) {
            ControlMessage.Ready -> if (!current.confirmed) onConfirmed(current)
            is ControlMessage.Caps -> {
                current.partnerCaps = message.capabilities
                featuresState.value = PartnerFeatures(current.id, message.capabilities.features)
                val video = CodecFeatures.decode(message.capabilities.features)
                partnerVideo = current.peer.partnerSigningKey.copyOf() to video
                val decoded = video.filterValues { it.hardwareDecode }.keys
                current.quality?.onPartnerVideo(decoded)?.let { target -> applyTarget(current, target) }
                if (alive(current)) checkEarlyOverlay(current)
                if (alive(current)) checkEarlyLocation(current)
                if (alive(current)) flushStream(current)
            }
            is ControlMessage.Media -> if (!current.room) viewState.update { it.copy(partner = message.state) }
            is ControlMessage.Ping -> sendControl(current, ControlMessage.Pong(message.token))
            is ControlMessage.Pong -> if (current.probeNonce != null && message.token == current.probeToken) {
                // The partner is alive in this session: the new Hello was stale.
                current.probeNonce?.let(::remember)
                current.probe?.cancel()
                current.probeNonce = null
            }
            ControlMessage.Hangup -> {
                val nonce = current.nonce
                end(current, CallEnd.PartnerHungUp)
                send(SignalingMessage.Bye(ByeReason.Hangup), nonce, null)
            }
            is ControlMessage.Watch -> onWatch(current, message)
        }
    }

    /**
     * A Watch payload (ADR-075): only on a session where both phones announced ProtocolFeatures.WATCH (this phone
     * never sends it otherwise); anything else is a broken or hostile sender. A full queue drops it: watch heartbeats
     * repair a lost command within 2 seconds, and a flood must not grow memory.
     */
    private fun onWatch(current: Attempt, message: ControlMessage.Watch) {
        val announced = current.partnerCaps?.features?.let { ProtocolFeatures.has(it, ProtocolFeatures.WATCH) } == true
        if (!announced || !ProtocolFeatures.has(localFeatures, ProtocolFeatures.WATCH)) {
            return fail(
                current,
                ErrorCode.PROTOCOL_UNKNOWN_TYPE,
                security = true
            )
        }
        watchIn.trySend(WatchInbound(current.id, message.payload, clock.monotonicNanos()))
    }

    /** Authenticates, replay-checks and decodes a control frame; any failure ends the session (returns null). */
    private fun openControl(current: Attempt, session: EstablishedSession, bytes: ByteArray): ControlMessage? {
        val plaintext = when (val opened = session.cipher.open(SessionChannel.Control, bytes)) {
            is Outcome.Failure -> {
                // Control is ordered and reliable: a replayed or missing counter is an attack, not loss (section 4).
                fail(current, opened.error.code, security = true)
                return null
            }
            is Outcome.Success -> opened.value
        }
        return when (val decoded = ControlCodec.decode(plaintext, current.partnerMinor, protocolMinor)) {
            is Outcome.Failure -> {
                fail(current, decoded.error.code, security = true)
                null
            }
            // A type from a newer minor version is ignored (PROTOCOL.md sections 5 and 10).
            is Outcome.Success -> (decoded.value as? DecodedControl.Message)?.message
        }
    }

    private fun onHandshakeFrame(current: Attempt, bytes: ByteArray) {
        // The answerer may see the initiator's first frame before its own channel-open callback: start lazily.
        if (current.handshake == null && !current.offerer) startHandshake(current)
        if (!alive(current)) return
        val handshake = current.handshake ?: return fail(current, ErrorCode.CRYPTO_HANDSHAKE_FAILED, security = true)
        val message = decodeHandshake(current, bytes) ?: return
        val step = when (val received = handshake.receive(message)) {
            is Outcome.Failure -> return failHandshake(current, received.error.code)
            is Outcome.Success -> received.value
        }
        val established = step.established
        // Frame keys go in before Finish leaves (protocol review L2): a phone that cannot encrypt its frames never
        // lets the partner count the session as established.
        if (established != null && !adoptMediaKeys(current, established)) return
        step.send?.let { sendHandshake(current, it) }
        if (established != null) adoptSession(current, handshake, established)
    }

    private fun adoptSession(current: Attempt, handshake: SessionHandshake, established: EstablishedSession) {
        if (!alive(current)) return established.close() // Sending failed: never keep a dead session's keys.
        current.session = established
        current.partnerMinor = established.partnerMinor
        current.handshake = null
        handshake.close()
        // The identity keys and relationship secret did their work: zero this attempt's copy now, not at hang-up.
        current.peer.close()
        // Mutual key confirmation: each side's first sealed frame is Ready, and each side counts the session as
        // established only once it has opened the partner's Ready. Signatures prove identity; this proves both
        // derived the same keys, which also depend on the relationship secret.
        sendControl(current, ControlMessage.Ready)
    }

    /**
     * ADR-062: hands the frame keys to the native encryptor and zeroes this copy at once. Until they are in, frames
     * are encrypted under random placeholder keys nobody else has; if they cannot be installed the call ends, never
     * runs unprotected. False
     * (with every key of [established] closed) when the session must not continue.
     */
    private fun adoptMediaKeys(current: Attempt, established: EstablishedSession): Boolean {
        val alive = alive(current)
        val installed = alive && current.connection?.protectMedia(established.media) == true
        established.media.close()
        if (installed) return true
        established.close() // Never keep keys for a dead or unprotected session.
        if (alive) fail(current, ErrorCode.CRYPTO_MEDIA_PROTECTION_FAILED, security = true)
        return false
    }

    /** The handshake message in [bytes], in order; null after failing the attempt. */
    private fun decodeHandshake(current: Attempt, bytes: ByteArray): HandshakeMessage? {
        val frame = when (val decoded = ChannelFrames.decode(SessionChannel.Control, bytes)) {
            is Outcome.Failure -> return null.also { failHandshake(current, decoded.error.code) }
            is Outcome.Success -> decoded.value
        }
        if (frame.kind != FrameKind.Handshake || frame.counter != current.handshakeCounterIn++) {
            fail(current, ErrorCode.CRYPTO_HANDSHAKE_FAILED, security = true)
            return null
        }
        return when (val decoded = HandshakeCodec.decode(frame.body.toByteArray())) {
            is Outcome.Failure -> null.also { failHandshake(current, decoded.error.code) }
            is Outcome.Success -> decoded.value
        }
    }

    /** Version mismatches are reported as such on both phones; every other handshake failure is a security event. */
    private fun failHandshake(current: Attempt, code: ErrorCode) {
        val version = code == ErrorCode.PROTOCOL_UNSUPPORTED_VERSION || code == ErrorCode.PEER_INCOMPATIBLE_VERSION
        if (version) {
            fail(current, ErrorCode.PEER_INCOMPATIBLE_VERSION)
        } else {
            fail(current, ErrorCode.CRYPTO_HANDSHAKE_FAILED, security = true)
        }
    }

    private fun onConfirmed(current: Attempt) {
        current.confirmed = true
        // Both phones now hold the same keys: the mailbox may seed from this session (ADR-067).
        current.session?.takeMailbox()?.let(mailboxSeeds)
        // The initial offer and the candidate addresses are never needed again: not held for the whole call.
        current.lastOffer = null
        current.sentCandidates.clear()
        current.resend?.cancel()
        disarm(current)
        if (current.room) return onRoomConfirmed(current)
        viewState.update { it.copy(connectedAtMillis = clock.nowEpochMillis(), error = null, securityAlert = false) }
        setState(PeerState.Connected)
        current.connection?.setReceiving(true)
        sendCaps(current)
        if (!alive(current)) return
        // A grace period already running (partner frames failed before Ready) is kept, not extended.
        if (!current.partnerAuthentic && current.mediaCheck == null) {
            armMediaCheck(current, timeouts.mediaVerify, grace = false)
        }
        armLimit(current)
        startSampler(current)
        applyMedia()
        if (alive(current)) refreshPath(current)
        if (alive(current)) openChat(current)
    }

    /** A quiet session is confirmed: no media, no call timer; Caps, then the chat pipe. */
    private fun onRoomConfirmed(current: Attempt) {
        roomState.value = RoomView(state = PeerState.Connected)
        log(PeerState.Connected)
        sendCaps(current)
        if (alive(current)) openChat(current)
        if (alive(current)) quietStreamSampling(current)
    }

    /**
     * A confirmed quiet session reads its statistics once a second only while this phone streams a film (ADR-080):
     * the round trip paces the film below the path's capacity, so the watch messages and ICE consent checks that
     * share the path are never stuck behind it. Off again when the stream stops, to save the battery.
     */
    private fun quietStreamSampling(current: Attempt) {
        if (!current.room || !current.confirmed) return
        if (streaming) {
            if (current.quietBulk == null) {
                current.quietBulk = BulkBudget(BulkBudget.Profile.Quiet)
                current.quietReader = StatsReader()
                current.pairResponses = null
            }
            startSampler(current)
        } else {
            current.sampler?.cancel()
            current.sampler = null
            current.quietBulk = null
            current.quietReader = null
            current.pairResponses = null
        }
    }

    /** One second's statistics for a streaming quiet session: only the film's budget uses them (ADR-080). */
    private fun onQuietQuality(current: Attempt, event: Event.Quality) {
        val bulk = current.quietBulk ?: return
        val sample = current.quietReader?.read(event.atMillis, event.report) ?: return
        val responses = sample.pairResponses
        val previous = current.pairResponses
        // A counter that went down is a new candidate pair: a new path, with its own base round trip.
        if (responses != null && previous != null && responses < previous) bulk.newPath()
        current.pairResponses = responses
        // Without the counter nothing tells a fresh round trip from a stale one: the floor (fails closed).
        val roundTrip = if (responses == null) null else sample.roundTripMs
        bulk.onSample(event.atMillis, sample.outgoingLoss, roundTrip, fresh = responses != previous)
    }

    /** Video codec bits (0 to 15) and protocol feature bits (16 and up) in one field. */
    private fun sendCaps(current: Attempt) {
        // A status that cannot be read is not announced: confirmation never stops on it (security review round 3, L-B).
        val status = runCatching { statusFeatures() }.getOrDefault(0L)
        val features = CodecFeatures.encode(engine.videoCodecSupport()) or announcedFeatures or
            statusBits(status)
        // All 64 bits go to the codec, which writes bits 32 to 63 only for a minor-2 partner (ADR-107, [peerMinor]).
        sendControl(current, ControlMessage.Caps(Capabilities(appVersionCode, protocolMinor, features)))
    }

    /**
     * The minor the control codec writes for (ADR-107): the partner's, from the authenticated handshake (TH binds the
     * initiator's, TH2 the responder's), so it is always known before Ready and Caps; never above this phone's own.
     */
    private fun peerMinor(current: Attempt): Int = minOf(current.partnerMinor, protocolMinor)

    /** Only the choice bits: SMALL_CHAT never without ALERTS, which it builds on (ADR-086). */
    private fun statusBits(status: Long): Long {
        val alerts = status and ProtocolFeatures.ALERTS
        return if (alerts == 0L) 0L else alerts or (status and ProtocolFeatures.SMALL_CHAT)
    }

    /** Chat may flow from now on: frames that arrived before the partner's Ready are opened first, in order. */
    private fun openChat(current: Attempt) {
        if (!alive(current)) return
        // The link first: a consumer on another thread that sees an early frame then always finds its session's link
        // (protocol re-review M1).
        linkState.value = ChatLink(current.id, current.offerer, current.partnerMinor, !current.room)
        while (alive(current) && current.earlyChat.isNotEmpty()) deliverChat(current, current.earlyChat.removeFirst())
        while (alive(current) && current.earlyTransfer.isNotEmpty()) {
            deliverTransfer(current, current.earlyTransfer.removeFirst())
        }
        checkEarlyOverlay(current)
        if (alive(current)) checkEarlyLocation(current)
        if (alive(current)) flushStream(current)
    }

    /**
     * Stream frames wait for the partner's Caps as well as its Ready: Caps travels on the control channel, a separate
     * SCTP stream, so the partner's first film bytes may overtake it (protocol review H2). Called once the chat pipe
     * is open and again when Caps arrives; Caps can only follow Ready, so one of the two always finds both. Kept
     * frames from a partner whose Caps lacks Stream mode are a security failure, closed stream or not (security
     * re-review L1).
     */
    private fun flushStream(current: Attempt) {
        if (!current.confirmed || current.partnerCaps == null) return
        if (current.earlyStream.isNotEmpty() && !streamAgreed(current)) {
            return fail(current, ErrorCode.PROTOCOL_UNKNOWN_TYPE, security = true)
        }
        while (alive(current) && current.earlyStream.isNotEmpty()) {
            deliverStream(current, current.earlyStream.removeFirst())
        }
    }

    /**
     * A chat frame. Before the handshake: an attack (no key could have sealed it). After the handshake but before the
     * partner's Ready: kept (at most [MAX_EARLY_CHAT]), because chat and control are separate streams and the
     * partner may send chat right after its Ready. After confirmation: opened strictly in order.
     */
    private fun onChatFrame(current: Attempt, bytes: ByteArray) {
        when {
            current.session == null -> fail(current, ErrorCode.CRYPTO_HANDSHAKE_FAILED, security = true)
            current.confirmed -> deliverChat(current, bytes)
            current.earlyChat.size >= MAX_EARLY_CHAT -> fail(current, ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
            else -> current.earlyChat.addLast(bytes)
        }
    }

    private fun deliverChat(current: Attempt, bytes: ByteArray) {
        val session = current.session ?: return
        when (val opened = session.cipher.open(SessionChannel.Chat, bytes)) {
            // Ordered and reliable: a forged, replayed or missing frame is an attack, never loss (section 4).
            is Outcome.Failure -> fail(current, opened.error.code, security = true)
            is Outcome.Success -> if (!chatIn.trySend(ChatInbound(current.id, opened.value)).isSuccess) {
                fail(current, ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
            }
        }
    }

    /** Like [onChatFrame], for the transfer channel (ADR-068); its early bound is smaller. */
    private fun onTransferFrame(current: Attempt, bytes: ByteArray) {
        when {
            current.session == null -> fail(current, ErrorCode.CRYPTO_HANDSHAKE_FAILED, security = true)
            current.confirmed -> deliverTransfer(current, bytes)
            current.earlyTransfer.size >= MAX_EARLY_TRANSFER -> fail(current, ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
            else -> current.earlyTransfer.addLast(bytes)
        }
    }

    private fun deliverTransfer(current: Attempt, bytes: ByteArray) {
        val session = current.session ?: return
        when (val opened = session.cipher.open(SessionChannel.Transfer, bytes)) {
            // Ordered and reliable like chat: a frame that fails here is an attack, never loss (section 4).
            is Outcome.Failure -> fail(current, opened.error.code, security = true)
            is Outcome.Success -> if (!transferIn.trySend(TransferInbound(current.id, opened.value)).isSuccess) {
                fail(current, ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
            }
        }
    }

    /**
     * Like [onTransferFrame], for the stream channel (ADR-076), but kept until the partner's Caps ([flushStream]).
     * Too many kept frames close the stream for this session, never the call (protocol re-review M-C): no counter of
     * the stream channel has been used yet, so nothing is out of step.
     */
    private fun onStreamFrame(current: Attempt, bytes: ByteArray) {
        val known = current.confirmed && current.partnerCaps != null
        when {
            current.session == null -> fail(current, ErrorCode.CRYPTO_HANDSHAKE_FAILED, security = true)
            known && current.earlyStream.isEmpty() -> deliverStream(current, bytes)
            current.streamClosed -> Unit
            current.earlyStream.size >= WatchTransport.MAX_EARLY_STREAM -> {
                current.earlyStream.clear()
                closeStream(current)
            }
            else -> current.earlyStream.addLast(bytes)
        }
    }

    /**
     * Ordered and reliable like transfer: a frame that fails to open is an attack. Stream frames from a partner that
     * did not announce Stream mode, or to a phone that did not, are a broken or hostile sender (as for Watch). An
     * overrun closes the stream for this session rather than the session: films are never worth a call.
     */
    private fun deliverStream(current: Attempt, bytes: ByteArray) {
        val session = current.session ?: return
        // Agreement first: closing the channel never turns a frame the partner had no right to send into a quiet drop
        // (security re-review L1).
        if (!streamAgreed(current)) return fail(current, ErrorCode.PROTOCOL_UNKNOWN_TYPE, security = true)
        if (current.streamClosed) return
        when (val opened = session.cipher.open(SessionChannel.Stream, bytes)) {
            is Outcome.Failure -> fail(current, opened.error.code, security = true)
            is Outcome.Success -> {
                // The guest's window bounds honest traffic far below the queue: an overrun is a misbehaving peer.
                val inbound = StreamInbound(current.id, opened.value)
                opened.value.fill(0) // StreamInbound holds its own copy; film bytes are not left behind (review L1).
                if (!streamIn.trySend(inbound).isSuccess) {
                    inbound.plaintext.fill(0)
                    closeStream(current)
                }
            }
        }
    }

    private fun closeStream(current: Attempt) {
        current.streamClosed = true
        streamClosedState.value = current.id
    }

    private fun streamAgreed(current: Attempt): Boolean {
        val partner = current.partnerCaps?.features ?: return false
        return ProtocolFeatures.has(partner, ProtocolFeatures.WATCH_STREAM) &&
            ProtocolFeatures.has(localFeatures, ProtocolFeatures.WATCH_STREAM)
    }

    /**
     * An overlay frame (ADR-090). Lossy by design, so nothing is kept: before the partner's Ready and Caps it is
     * dropped unopened (no counter moves) and only remembered, so [checkEarlyOverlay] can judge it once Caps is known.
     * After that, agreement comes first, as for the stream channel (security review L1): a frame from a partner that
     * did not announce the overlay, or to a phone that did not, is a broken or hostile sender (as for Watch), even
     * when the channel is closed for this session. A frame that fails to open, forged or replayed, ends the session
     * (section 4: authentication first, then the 64-entry window); the sender's bound keeps honest traffic far inside
     * that window.
     */
    private fun onOverlayFrame(current: Attempt, bytes: ByteArray) {
        val session = current.session ?: return fail(current, ErrorCode.CRYPTO_HANDSHAKE_FAILED, security = true)
        if (!current.confirmed || current.partnerCaps == null) {
            current.earlyOverlay = true
            return
        }
        if (!overlayAgreed(current)) return fail(current, ErrorCode.PROTOCOL_UNKNOWN_TYPE, security = true)
        if (current.overlayClosed) return
        when (val opened = session.cipher.open(SessionChannel.Overlay, bytes)) {
            is Outcome.Failure -> fail(current, opened.error.code, security = true)
            is Outcome.Success -> deliverOverlay(current, opened.value)
        }
    }

    /**
     * Bounded to [OverlayTransport.OVERLAY_PAYLOAD_MAX], at least every message this build defines (the longest is
     * OverlayCodec.TEXT_MAX_SIZE, 122 bytes): a longer payload from the authenticated partner is malformed and turns
     * the overlay off for this session (PROTOCOL.md 9.1), before any copy is made. Every plaintext copy is zeroed once
     * handed on or dropped (security review L2). A full inbound queue drops the newest.
     */
    private fun deliverOverlay(current: Attempt, plaintext: ByteArray) {
        if (plaintext.size > OverlayTransport.OVERLAY_PAYLOAD_MAX) {
            plaintext.fill(0)
            closeOverlay(current)
            return
        }
        val inbound = OverlayInbound(current.id, plaintext, clock.monotonicNanos())
        plaintext.fill(0)
        if (!overlayIn.trySend(inbound).isSuccess) inbound.payload.fill(0)
    }

    /**
     * Overlay frames that arrived before the partner's Caps were dropped unopened; a partner whose Caps then leave the
     * overlay out had no right to send them (security review L1, matching [flushStream] for the stream channel).
     */
    private fun checkEarlyOverlay(current: Attempt) {
        if (!current.confirmed || current.partnerCaps == null || !current.earlyOverlay) return
        current.earlyOverlay = false
        if (!overlayAgreed(current)) fail(current, ErrorCode.PROTOCOL_UNKNOWN_TYPE, security = true)
    }

    private fun closeOverlay(current: Attempt) {
        current.overlayClosed = true
        overlayClosedState.value = current.id
    }

    private fun overlayAgreed(current: Attempt): Boolean {
        val partner = current.partnerCaps?.features ?: return false
        return ProtocolFeatures.has(partner, ProtocolFeatures.OVERLAY) &&
            ProtocolFeatures.has(localFeatures, ProtocolFeatures.OVERLAY)
    }

    /**
     * An overlay payload (ADR-090), only when both phones announced the overlay in this session, under this phone's
     * own token bucket. Never paced behind media and never waits: a few 55-byte frames a second cannot crowd the
     * voice (rule 16). A frame sealed but not sent leaves a gap in the overlay counters only, which the partner's
     * sliding window tolerates: the session goes on.
     */
    private fun onOverlayOut(event: Event.ChatOut): ChatSend {
        val current = attempt?.takeIf { it.id == event.epoch && it.confirmed && !it.overlayClosed }
            ?: return ChatSend.Closed
        if (!overlayAgreed(current)) return ChatSend.Closed
        val session = current.session ?: return ChatSend.Closed
        val connection = current.connection ?: return ChatSend.Closed
        if (!connection.canSend(SessionChannel.Overlay)) return ChatSend.Busy
        if (!overlayBucket.tryAcquire(clock.monotonicNanos())) return ChatSend.Busy
        val frame = (session.cipher.seal(SessionChannel.Overlay, event.payload) as? Outcome.Success)?.value
        return if (frame != null && connection.send(SessionChannel.Overlay, frame)) ChatSend.Sent else ChatSend.Busy
    }

    /**
     * A location frame (ADR-106), judged exactly as an overlay frame: dropped unopened and remembered before the
     * partner's Ready and Caps; then agreement first (a frame from a partner that did not announce location, or to a
     * phone that did not, is a security failure); a frame that fails to open, forged or replayed, ends the session
     * (PROTOCOL.md section 4: authentication first, then the 64-entry window). The channel is ordered, so an honest
     * sender's frames never arrive out of order; the window only has to tolerate losses.
     */
    private fun onLocationFrame(current: Attempt, bytes: ByteArray) {
        val session = current.session ?: return fail(current, ErrorCode.CRYPTO_HANDSHAKE_FAILED, security = true)
        if (!current.confirmed || current.partnerCaps == null) {
            current.earlyLocation = true
            return
        }
        if (!locationAgreed(current)) return fail(current, ErrorCode.PROTOCOL_UNKNOWN_TYPE, security = true)
        if (current.locationClosed) return
        when (val opened = session.cipher.open(SessionChannel.Location, bytes)) {
            is Outcome.Failure -> fail(current, opened.error.code, security = true)
            is Outcome.Success -> deliverLocation(current, opened.value)
        }
    }

    /**
     * Exactly [LocationTransport.LOCATION_PAYLOAD_SIZE] bytes: anything else from the authenticated partner is
     * malformed and turns location off for this session before any copy is made. Every plaintext copy is zeroed once
     * handed on or dropped; a full inbound queue drops the newest.
     */
    private fun deliverLocation(current: Attempt, plaintext: ByteArray) {
        if (plaintext.size != LocationTransport.LOCATION_PAYLOAD_SIZE) {
            plaintext.fill(0)
            closeLocation(current)
            return
        }
        val inbound = LocationInbound(current.id, plaintext, clock.monotonicNanos())
        plaintext.fill(0)
        if (!locationIn.trySend(inbound).isSuccess) inbound.payload.fill(0)
    }

    private fun checkEarlyLocation(current: Attempt) {
        if (!current.confirmed || current.partnerCaps == null || !current.earlyLocation) return
        current.earlyLocation = false
        if (!locationAgreed(current)) fail(current, ErrorCode.PROTOCOL_UNKNOWN_TYPE, security = true)
    }

    private fun closeLocation(current: Attempt) {
        current.locationClosed = true
        locationClosedState.value = current.id
    }

    private fun locationAgreed(current: Attempt): Boolean {
        val partner = current.partnerCaps?.features ?: return false
        return ProtocolFeatures.has(partner, ProtocolFeatures.LOCATION) &&
            ProtocolFeatures.has(localFeatures, ProtocolFeatures.LOCATION)
    }

    /**
     * A location payload (ADR-106), only when both phones announced location in this session, under this phone's own
     * token bucket; never paced behind media (a 116-byte frame a second cannot crowd the voice, rule 16) and never
     * waits. A frame sealed but not sent leaves a gap the partner's sliding window tolerates.
     */
    private fun onLocationOut(event: Event.ChatOut): ChatSend {
        val current = attempt?.takeIf { it.id == event.epoch && it.confirmed && !it.locationClosed }
            ?: return ChatSend.Closed
        if (!locationAgreed(current)) return ChatSend.Closed
        val session = current.session ?: return ChatSend.Closed
        val connection = current.connection ?: return ChatSend.Closed
        if (!connection.canSend(SessionChannel.Location)) return ChatSend.Busy
        if (!locationBucket.tryAcquire(clock.monotonicNanos())) return ChatSend.Busy
        val frame = (session.cipher.seal(SessionChannel.Location, event.payload) as? Outcome.Success)?.value
        return if (frame != null && connection.send(SessionChannel.Location, frame)) ChatSend.Sent else ChatSend.Busy
    }

    /** Back-pressure is checked before sealing, so a full buffer never uses up a counter (section 4). */
    private fun onChatOut(event: Event.ChatOut): ChatSend {
        if (event.channel == SessionChannel.Control) return onWatchOut(event)
        if (event.channel == SessionChannel.Overlay) return onOverlayOut(event)
        if (event.channel == SessionChannel.Location) return onLocationOut(event)
        if (event.channel == SessionChannel.Stream) return onStreamOut(event)
        val transfer = event.channel == SessionChannel.Transfer
        val current = attempt?.takeIf {
            it.id == event.epoch && it.confirmed && !(if (transfer) it.transferClosed else it.chatClosed)
        } ?: return ChatSend.Closed
        val session = current.session
        val connection = current.connection
        if (session == null || connection == null) return ChatSend.Closed
        if (!connection.canSend(event.channel)) return ChatSend.Busy
        // Audio first (rule 16): during a call chat and files are paced below the media, before any counter is used.
        val pacer = if (transfer) transferPacer else chatPacer
        if (!current.room && !pacer.take(event.payload.size, clock.bootElapsedMillis())) return ChatSend.Busy
        val frame = (session.cipher.seal(event.channel, event.payload) as? Outcome.Success)?.value
        if (frame != null && connection.send(event.channel, frame)) return ChatSend.Sent
        // A sealed frame that did not leave is a counter gap the partner would treat as an attack: stop here.
        fail(current, ErrorCode.PEER_CONNECTION_FAILED)
        return ChatSend.Closed
    }

    /**
     * A stream payload (ADR-076), only when both phones announced Stream mode in this session. During a call it is
     * paced at the call's budget for bulk data ([nook.core.rtc.quality.BulkBudget]), a background flow that yields as
     * soon as the call's packets queue (rule 16), with a burst of about 100 ms at that rate. A frame sealed but not
     * sent leaves a gap in the stream channel's counters only: the stream closes, the call goes on (re-review M-D).
     */
    private fun onStreamOut(event: Event.ChatOut): ChatSend {
        val current = attempt?.takeIf { it.id == event.epoch && it.confirmed && !it.streamClosed }
            ?: return ChatSend.Closed
        if (!streamAgreed(current)) return ChatSend.Closed
        val session = current.session ?: return ChatSend.Closed
        val connection = current.connection ?: return ChatSend.Closed
        if (!connection.canSend(SessionChannel.Stream)) return ChatSend.Busy
        // Paced in a call (the voice first) and in a quiet session (ADR-080: the watch messages and ICE consent
        // checks share the path, and SCTP's loss-based control alone fills a deep queue before it slows).
        val now = clock.monotonicNanos() / NANOS_PER_MILLI
        val bps = if (current.room) {
            // While ICE restarts, its checks need the path more than the film does.
            if (linkDegradedState.value) {
                BulkBudget.Profile.Quiet.starvedBps
            } else {
                current.quietBulk?.bps(now) ?: BulkBudget.Profile.Quiet.floorBps
            }
        } else {
            current.quality?.bulkBudgetBps(now) ?: BulkBudget.MIN_BPS
        }
        val rate = bps / BITS_PER_BYTE
        streamPacer.setRate(rate, maxOf(STREAM_MIN_BURST_BYTES, rate / STREAM_BURSTS_PER_SECOND))
        if (!streamPacer.take(event.payload.size, clock.bootElapsedMillis())) return ChatSend.Busy
        val frame = (session.cipher.seal(SessionChannel.Stream, event.payload) as? Outcome.Success)?.value
        if (frame != null && connection.send(SessionChannel.Stream, frame)) return ChatSend.Sent
        closeStream(current)
        return ChatSend.Closed
    }

    /**
     * A Watch payload as control message Watch, only to a partner that announced the feature in this session. Not
     * paced: watch messages are a few dozen bytes a second, and a late command is worse than a busy channel.
     */
    private fun onWatchOut(event: Event.ChatOut): ChatSend {
        val current = attempt?.takeIf { it.id == event.epoch && it.confirmed } ?: return ChatSend.Closed
        val features = current.partnerCaps?.features ?: return ChatSend.Closed
        // Both must have announced it: the partner fails a session that carries Watch from a phone that did not.
        val both = ProtocolFeatures.has(features, ProtocolFeatures.WATCH) &&
            ProtocolFeatures.has(localFeatures, ProtocolFeatures.WATCH)
        if (!both) return ChatSend.Closed
        val session = current.session ?: return ChatSend.Closed
        val connection = current.connection ?: return ChatSend.Closed
        if (!connection.canSend(SessionChannel.Control)) return ChatSend.Busy
        val plaintext = ControlCodec.encode(ControlMessage.Watch(event.payload), peerMinor(current))
        val frame = (session.cipher.seal(SessionChannel.Control, plaintext) as? Outcome.Success)?.value
        if (frame != null && connection.send(SessionChannel.Control, frame)) return ChatSend.Sent
        // A sealed frame that did not leave is a counter gap the partner would treat as an attack: stop here.
        fail(current, ErrorCode.PEER_CONNECTION_FAILED)
        return ChatSend.Closed
    }

    /**
     * Seals and sends one control message. Back-pressure is checked before sealing, so a full buffer never burns a
     * counter: informational messages (Media, Ping, Pong) are then skipped; Ready or Caps failing ends the attempt.
     */
    private fun sendControl(current: Attempt, message: ControlMessage) {
        val session = current.session ?: return
        val connection = current.connection ?: return
        // Caps too: a skipped Caps would make the partner treat this phone's later feature messages as an attack.
        val essential = message == ControlMessage.Ready || message is ControlMessage.Caps
        if (!connection.canSend(SessionChannel.Control)) {
            if (essential) fail(current, ErrorCode.PEER_CONNECTION_FAILED)
            return
        }
        val sealed = session.cipher.seal(SessionChannel.Control, ControlCodec.encode(message, peerMinor(current)))
        val frame = (sealed as? Outcome.Success)?.value
        val sent = frame != null && connection.send(SessionChannel.Control, frame)
        // A sealed frame that did not leave leaves a counter gap the partner would treat as an attack: stop here.
        if (!sent && message != ControlMessage.Hangup) fail(current, ErrorCode.PEER_CONNECTION_FAILED)
    }

    // ---- Timers, ending and failing -------------------------------------------------------------------------------

    private fun arm(current: Attempt, kind: TimerKind, after: Duration) {
        current.timer?.cancel()
        val generation = ++generations
        current.timerKind = kind
        current.timerGeneration = generation
        current.timer = scope.launch {
            delay(after)
            postTimer(Event.Timeout(generation, kind))
        }
    }

    private fun disarm(current: Attempt) {
        current.timer?.cancel()
        current.timer = null
        current.timerKind = null
        current.timerGeneration = 0
    }

    private suspend fun onTimeout(event: Event.Timeout) {
        when (event.kind) {
            // A quiet session never keeps an invitation ringing past its time (protocol review M2).
            TimerKind.Ring -> if (event.generation == ringGeneration && attempt?.room != false) {
                clearIncoming(remember = true)
            }
            TimerKind.Hello -> attempt?.takeIf { it.helloGeneration == event.generation }?.let { current ->
                if (current.waitingForPartner(current.nonce)) {
                    // Best effort: a lost repeat changes nothing, the call's own timer still bounds the wait.
                    send(SignalingMessage.Hello(HelloIntent.Connect), current.nonce, null)
                    scheduleHello(current)
                }
            }
            TimerKind.Probe -> attempt?.takeIf { it.probeGeneration == event.generation }?.let { current ->
                val nonce = current.probeNonce ?: return
                val room = current.probeRoom
                end(current, CallEnd.Failed)
                if (room) joinRoom(nonce) else ringFor(nonce)
            }
            TimerKind.Flush -> attempt?.takeIf { it.flushScheduled }?.let(::flushCandidates)
            TimerKind.Resend -> attempt?.takeIf { it.resendGeneration == event.generation }?.let(::resendOffer)
            TimerKind.Media -> attempt?.takeIf { it.mediaGeneration == event.generation }?.let { onMediaDeadline(it) }
            TimerKind.Limit -> attempt?.takeIf { it.limitGeneration == event.generation }?.let { current ->
                hangUp(current, CallEnd.TimeLimit)
            }
            else -> attempt?.takeIf { it.timerGeneration == event.generation && it.timerKind == event.kind }
                ?.let { onAttemptTimeout(it, event.kind) }
        }
    }

    private suspend fun onAttemptTimeout(current: Attempt, kind: TimerKind) {
        current.timer = null
        current.timerKind = null
        when (kind) {
            TimerKind.Signaling -> when {
                current.partnerJoined -> fail(current, ErrorCode.SIGNALING_WAIT_TIMEOUT)
                // ADR-116: no code was read in time; nobody was called, so nobody is told.
                current.byHand -> fail(current, ErrorCode.SIGNALING_WAIT_TIMEOUT, notify = false)
                else -> {
                    val nonce = current.nonce
                    end(current, CallEnd.NoAnswer)
                    send(SignalingMessage.Bye(ByeReason.Hangup), nonce, null)
                }
            }
            TimerKind.Ice -> when {
                !current.confirmed -> fail(current, ErrorCode.PEER_ICE_TIMEOUT)
                // The path recovered without a new Connected event (common during a restart), or a handover's offer
                // went unanswered while the old path stayed up: the partner's candidates under the ufrag in use are
                // accepted again (they were held back for the restart's answer); a late answer is still taken.
                current.transport == TransportState.Connected -> {
                    if (current.remoteUfrag == null) current.remoteUfrag = current.appliedUfrags.lastOrNull()
                    setState(PeerState.Connected)
                }
                else -> reconnect(current)
            }
            TimerKind.Handshake -> fail(current, ErrorCode.CRYPTO_HANDSHAKE_TIMEOUT)
            TimerKind.Degraded -> reconnect(current)
            TimerKind.Restart -> restartIce(current)
            TimerKind.Ring, TimerKind.Probe, TimerKind.Flush, TimerKind.Resend, TimerKind.Media, TimerKind.Limit,
            TimerKind.Hello,
            -> Unit
        }
    }

    private fun alive(current: Attempt) = attempt === current

    /** The state shown for [current]: a quiet session's own, never the call screen's (protocol review M6). */
    private fun stateOf(current: Attempt): PeerState =
        if (current.room) roomState.value.state else viewState.value.state

    /** Ends the call from this side: a sealed Hangup if confirmed, then a Bye under every nonce of the attempt. */
    private fun hangUp(current: Attempt, reason: CallEnd, replaced: Boolean = false) {
        if (current.confirmed) sendControl(current, ControlMessage.Hangup)
        // Every nonce of this attempt, glare alias included (at most one), so a partner whose own call was merged
        // into this one stops waiting too (protocol review N4).
        // The placeholder of an answerer by hand that never read a code names no call (ADR-116).
        val nonces = (listOf(current.nonce) + current.aliases).filter { it != BY_HAND_PLACEHOLDER }
        end(current, reason, replaced)
        nonces.forEach { send(SignalingMessage.Bye(ByeReason.Hangup), it, null) }
    }

    /**
     * ADR-062: the partner's frames started or stopped passing authenticated decryption. Failing frames are dropped
     * by the cryptor, never played; if they keep failing for [SessionTimeouts.mediaRejected] the call ends.
     */
    private fun onPartnerFrames(current: Attempt, authentic: Boolean) {
        if (current.session == null) return // Reported only once keys are in; anything earlier is not this session.
        current.partnerAuthentic = authentic
        viewState.update { it.copy(mediaVerified = authentic) }
        when {
            authentic -> {
                current.mediaCheck?.cancel()
                current.mediaCheck = null
                current.mediaPackets = -1
            }
            // Honest calls fail at most once per stream, while the keys switch over. Media that keeps flipping
            // between failing and passing is forged frames mixed into real ones (security re-review N3).
            ++current.mediaRejections > MAX_MEDIA_REJECTIONS ->
                fail(current, ErrorCode.CRYPTO_MEDIA_PROTECTION_FAILED, security = true)
            // A pending "never verified" deadline is shortened; a running grace period is not extended.
            !current.mediaGrace || current.mediaCheck == null -> armMediaCheck(current, timeouts.mediaRejected, true)
        }
    }

    private fun armMediaCheck(current: Attempt, after: Duration, grace: Boolean) {
        current.mediaCheck?.cancel()
        val generation = ++generations
        current.mediaGeneration = generation
        current.mediaGrace = grace
        current.mediaCheck = scope.launch {
            delay(after)
            postTimer(Event.Timeout(generation, TimerKind.Media))
        }
    }

    /**
     * Partner frames are still not authentic. Packets that keep arriving and never authenticate are tampering or a
     * broken peer: a security event. No packets at all (no path, or a partner whose microphone produces nothing) is
     * not; the claim simply stays off and the check waits. The first check only takes a packet count and looks
     * again [SessionTimeouts.mediaSample] later (security re-review N1). Nothing unauthenticated is ever played.
     */
    private suspend fun onMediaDeadline(current: Attempt) {
        current.mediaCheck = null
        if (current.partnerAuthentic) return
        val connection = current.connection ?: return
        if (current.transport != TransportState.Connected) {
            armMediaCheck(current, timeouts.mediaRejected, grace = true)
            return
        }
        val packets = connection.inboundMediaPackets()
        if (!alive(current) || current.partnerAuthentic) return
        val baseline = current.mediaPackets
        current.mediaPackets = packets
        when {
            baseline in 0 until packets -> fail(current, ErrorCode.CRYPTO_MEDIA_PROTECTION_FAILED, security = true)
            baseline < 0 -> armMediaCheck(current, timeouts.mediaSample, grace = true)
            else -> armMediaCheck(current, timeouts.mediaRejected, grace = true)
        }
    }

    private fun armLimit(current: Attempt) {
        current.limit?.cancel()
        val generation = ++generations
        current.limitGeneration = generation
        current.limit = scope.launch {
            delay(timeouts.maxCall)
            postTimer(Event.Timeout(generation, TimerKind.Limit))
        }
    }

    private fun clearIncoming(remember: Boolean) {
        if (remember) incomingNonce?.let(::remember)
        incomingNonce = null
        mailboxRingSentAt = null
        ring?.cancel()
        ring = null
        ringGeneration = 0
        viewState.update { it.copy(incomingCall = false) }
    }

    /** Nonces that ended never ring or start anything again. Bounded: the oldest is forgotten first. */
    private fun remember(nonce: SessionNonce) {
        endedNonces.remove(nonce)
        endedNonces += nonce
        while (endedNonces.size > ENDED_NONCES) endedNonces.remove(endedNonces.first())
        endedSnapshot = endedNonces.toSet()
    }

    /** [partnerEnded]: the partner ended it (their Bye), so an invitation needs no cancel. */
    private fun retire(current: Attempt, partnerEnded: Boolean = false) {
        attempt = null
        // An invited call given up before the partner joined: the mailbox stops it ringing there (ADR-067).
        val mayBeInvited = current.invited || current.placed
        if (mayBeInvited && !current.partnerJoined && !partnerEnded) cancelledInvitations(current.nonce)
        if (linkState.value?.epoch == current.id) linkState.value = null
        linkDegradedState.value = false
        if (featuresState.value?.epoch == current.id) featuresState.value = null
        remember(current.nonce)
        current.aliases.forEach(::remember)
        current.close()
    }

    /**
     * Ends [current]. [replaced]: another attempt takes its place at once on this loop turn (a call by hand, ADR-116),
     * so the call view is left for that attempt to write and never shows Idle in between: watchers of the call (the
     * Date Mode, CallModes) see one call continuing, and a Private call stays Private (security review M-1).
     */
    private fun end(current: Attempt, reason: CallEnd, replaced: Boolean = false) {
        if (!alive(current)) return
        retire(current, partnerEnded = reason in PARTNER_ENDS)
        if (current.room) {
            // One write, so a watcher never sees a plain Idle before "unanswered" (protocol review L3).
            roomState.value = RoomView(unanswered = reason == CallEnd.NoAnswer)
            return log(PeerState.Idle)
        }
        if (replaced) return log(PeerState.Idle)
        viewState.update {
            CallView(
                state = PeerState.Idle,
                incomingCall = it.incomingCall,
                lastEnd = reason,
                // The person's choices outlive the call (security review M3): a covered or muted phone stays so.
                local = it.local,
                covered = it.covered,
                speakerphone = it.speakerphone,
                lowData = it.lowData,
                preset = it.preset,
                audioProfile = it.audioProfile,
            )
        }
        log(PeerState.Idle)
    }

    /**
     * Ends the attempt as failed. Teardown first (keys zeroed, capture released); then, unless the partner told us
     * ([notify] false), a best-effort Bye so the partner stops waiting: Incompatible for a version mismatch, else
     * Failure.
     */
    private fun fail(current: Attempt, code: ErrorCode, security: Boolean = false, notify: Boolean = true) {
        if (!alive(current)) return
        val nonce = current.nonce
        retire(current, partnerEnded = !notify)
        val incompatible = code == ErrorCode.PEER_INCOMPATIBLE_VERSION
        // Media that cannot be protected is always a security event, whichever step found it (ADR-062).
        val alert = security || code == ErrorCode.CRYPTO_MEDIA_PROTECTION_FAILED
        val reason = if (incompatible) ByeReason.Incompatible else ByeReason.Failure
        if (current.room) {
            roomState.value = RoomView(state = PeerState.Failed, securityAlert = alert, error = code)
            // A hostile or broken peer is never joined again on its own announcement: only this phone asking for
            // quiet sessions afresh (Nook reopened) re-arms joining, which also keeps the safety notice on screen.
            if (alert) roomsWanted = false
            log(PeerState.Failed)
            if (notify) send(SignalingMessage.Bye(reason), nonce, null)
            return
        }
        viewState.update {
            CallView(
                state = PeerState.Failed,
                incomingCall = it.incomingCall,
                lastEnd = if (incompatible) CallEnd.Incompatible else CallEnd.Failed,
                error = code,
                securityAlert = alert,
                local = it.local,
                covered = it.covered,
                speakerphone = it.speakerphone,
                lowData = it.lowData,
                preset = it.preset,
                audioProfile = it.audioProfile,
            )
        }
        log(PeerState.Failed)
        if (notify && nonce != BY_HAND_PLACEHOLDER) send(SignalingMessage.Bye(reason), nonce, null)
    }

    private fun setState(state: PeerState) {
        val wasDegraded = linkDegradedState.value
        linkDegradedState.value = state == PeerState.Degraded || state == PeerState.Reconnecting
        if (wasDegraded && state == PeerState.Connected) attempt?.quietBulk?.recovered()
        if (attempt?.room == true) {
            if (roomState.value.state == state) return
            roomState.value = roomState.value.copy(state = state)
            return log(state)
        }
        if (viewState.value.state == state) return
        viewState.update { it.copy(state = state) }
        log(state)
    }

    /** Transitions are logged as enum names only (CLAUDE.md rule 2): never a nonce, key, address or SDP. */
    private fun log(state: PeerState) {
        logger.debug(TAG, TRANSITION) { listOf(LogField.Name("state", state)) }
    }

    private companion object {
        /**
         * ADR-116: the nonce of an answerer by hand until it reads the partner's Offer. All zeros, never sent and never
         * owned by a partner's message (a partner's nonce is 128 random bits), and nothing is drawn to make it.
         */
        val BY_HAND_PLACEHOLDER: SessionNonce =
            SessionNonce.of(WireBytes.of(ByteArray(SignalingEnvelope.SESSION_NONCE_SIZE)))
        val TAG = LogTag.of("PeerSession")
        val TRANSITION = LogEvent.of("session.transition")
        val RECEIVE_FAILED = LogEvent.of("session.receiveFailed")
        val RECOVERY_TIMERS = setOf(TimerKind.Ice, TimerKind.Degraded, TimerKind.Restart)

        /** States from which a network change restarts ICE at once (handover). */
        val RESTARTABLE = setOf(PeerState.Connected, PeerState.Degraded, PeerState.Reconnecting)

        /** One statistics sample a second (CALL_QUALITY.md section 6). */
        val QUALITY_PERIOD = 1.seconds
        const val NANOS_PER_MILLI = 1_000_000L
        const val COMMAND_CAPACITY = 64
        const val TIMER_CAPACITY = 32
        const val EVENT_CAPACITY = 1_024
        const val OUTBOUND_CAPACITY = 64
        const val MAX_PENDING_CANDIDATES = 64

        // Quiet sessions end often, so room nonces churn through this set too (protocol review L6).
        const val ENDED_NONCES = 64
        const val MAX_OFFER_RESENDS = 3
        const val MAX_JOIN_RESENDS = 3

        /** Ends the partner told this phone about: an invitation needs no cancel then. */
        val PARTNER_ENDS = setOf(CallEnd.PartnerDeclined, CallEnd.PartnerBusy, CallEnd.PartnerHungUp)

        /** Opened chat plaintexts waiting for the chat engine; a slower consumer fails the session (no silent loss). */
        const val CHAT_INBOUND_CAPACITY = 1_024
        const val CHAT_OUTBOUND_CAPACITY = 64

        /** Chat frames kept between the handshake and the partner's Ready (two streams, no cross-stream order). */
        const val MAX_EARLY_CHAT = 32

        /** The channels this manager reads; the others are not used yet and their frames are ignored. */
        val READ_CHANNELS =
            setOf(SessionChannel.Control, SessionChannel.Chat, SessionChannel.Transfer, SessionChannel.Stream)

        /** Lossy channels this manager reads, each with its own gating (ADR-090, ADR-106). */
        val LOSSY_CHANNELS = setOf(SessionChannel.Overlay, SessionChannel.Location)

        /** One full stream frame always fits the bucket, whatever the budget. */
        const val STREAM_MIN_BURST_BYTES = WatchTransport.STREAM_PAYLOAD_MAX.toLong()
        const val STREAM_BURSTS_PER_SECOND = 10L
        private const val BITS_PER_BYTE = 8L

        /**
         * Opened transfer frames waiting for the attachment engine: twice the sender's 64-chunk window plus its
         * control messages. At most 16 KiB each, so at most about 4 MiB of memory.
         */
        const val TRANSFER_INBOUND_CAPACITY = 256
        const val MAX_EARLY_TRANSFER = 8

        /** During a call: 512 kbit/s for files, well under a call's own budget (CALL_QUALITY.md, rule 16). */
        const val TRANSFER_CALL_RATE_BYTES_PER_SECOND = 64L * 1024
        const val TRANSFER_CALL_BURST_BYTES = 32L * 1024
        val CHAT_SEND_TIMEOUT = 5.seconds

        /** Failing transitions of the partner's media per call before it ends (at most one per stream is honest). */
        const val MAX_MEDIA_REJECTIONS = 8

        /** Longer than signaling freshness (120 s) plus the largest skew (60 s), with margin. */
        const val BASELINE_RESET_MILLIS = 5 * 60_000L
        const val OFFER_RESEND_DELAY_MILLIS = 2_000L
        const val MAX_GENERATIONS = 8
        const val MAX_BACKOFF_SHIFT = 6
        const val BACKOFF_BASE_MILLIS = 1_000L
        const val HANDOVER_SPACING_MILLIS = 5_000L
        const val HANDOVER_SPACING_CAP_MILLIS = 60_000L
        const val HANDOVER_QUIET_MILLIS = 120_000L
    }
}

/** ICE username fragments, used only to tell ICE generations apart (never logged). Total; O(n) in the input. */
internal object IceUfrag {
    private const val SDP_PREFIX = "a=ice-ufrag:"
    private const val CANDIDATE_KEY = "ufrag"

    fun ofSdp(sdp: String): String? = sdp.lineSequence()
        .map { it.trimEnd('\r') }
        .firstOrNull { it.startsWith(SDP_PREFIX) }
        ?.substring(SDP_PREFIX.length)
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

    fun ofCandidate(line: String): String? {
        val parts = line.trim().split(' ')
        val index = parts.indexOf(CANDIDATE_KEY)
        return if (index >= 0 && index + 1 < parts.size) parts[index + 1].takeIf { it.isNotEmpty() } else null
    }
}
