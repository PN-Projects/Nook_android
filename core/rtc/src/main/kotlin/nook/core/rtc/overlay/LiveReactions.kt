package nook.core.rtc.overlay

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.ratelimit.TokenBucket
import nook.core.common.result.Outcome
import nook.core.protocol.overlay.OverlayCodec
import nook.core.protocol.overlay.OverlayMessage
import nook.core.protocol.overlay.ReactionKind
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.rtc.ChatLink
import nook.core.rtc.ChatSend
import nook.core.rtc.OverlayInbound
import nook.core.rtc.OverlayTransport
import nook.core.rtc.PartnerFeatures

/** One reaction to float: [mine] when this phone sent it; [position] 1 to 100 percent across, or 0 for "any". */
data class LiveReaction(val kind: ReactionKind, val mine: Boolean, val position: Int)

/**
 * A partner's text on its way to [LiveText], with the session it arrived in so [LiveText] checks it again when it
 * takes it (it may have waited while the session ended). [toString] never shows the text.
 */
internal class InboundText(val epoch: Int, val text: String) {
    override fun toString(): String = "InboundText(epoch=$epoch, length=${text.length})"
}

/** What happened to one tap. Throttled: too many too fast (try in a moment). Unavailable: no partner to see it. */
enum class ReactionSend { Sent, Throttled, Unavailable }

/**
 * Live reactions over a call or a film (PROTOCOL.md section 9, ADR-090), shared by every screen that floats them so
 * feature:call and feature:watch never import each other. It is also the overlay's one reader: on-screen texts
 * (ADR-113) are decoded here and handed to [LiveText]. Live only: nothing is stored, logged or put in the chat
 * history; a screen that is not collecting [reactions] simply misses them.
 *
 * Bounds (all O(1) per event, memory O(1)):
 * - sending: a token bucket of [SEND_RATE_PER_SECOND] a second, burst [SEND_BURST], below the receiver's limit, so an
 *   honest phone is never cut by its partner; the session manager adds its own ceiling behind it;
 * - receiving: payloads of another session, older than [STALE_MILLIS] or over the receiver's bucket
 *   ([RECEIVE_RATE_PER_SECOND], burst [RECEIVE_BURST]) are dropped before decoding; a malformed payload from an
 *   authenticated partner turns reactions off for that session (fail closed, as a malformed Watch message ends the
 *   watch session);
 * - delivery to screens: a shared flow with [EVENT_BUFFER] slots that drops the oldest, so a slow screen never
 *   blocks the overlay or the session.
 */
class LiveReactions(
    private val transport: OverlayTransport,
    private val clock: NookClock,
    private val random: SecureRandomSource,
    scope: CoroutineScope,
    /** Readers of the other overlay types (ADR-119), each owning its own type bytes; at most a handful. */
    private val extensions: Set<OverlayExtension> = emptySet(),
    /** The one refusal record, shared with every [OverlayExtension] (ADR-119 item 3); only this class writes it. */
    val refusal: OverlayRefusal = OverlayRefusal(),
) {
    private val events = MutableSharedFlow<LiveReaction>(
        extraBufferCapacity = EVENT_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Mine as they leave, the partner's as they arrive. Hot; nothing is replayed to a late screen. */
    val reactions: SharedFlow<LiveReaction> = events.asSharedFlow()

    /**
     * The partner's on-screen texts (ADR-113), decoded here because one collector reads the overlay and zeroes each
     * payload; [LiveText] takes them from this flow. At most [LiveText.VISIBLE] wait; the oldest is dropped.
     */
    private val texts = MutableSharedFlow<InboundText>(
        extraBufferCapacity = LiveText.VISIBLE,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    internal val inboundTexts: SharedFlow<InboundText> = texts.asSharedFlow()

    /** The session whose partner sent a malformed overlay message: nothing more on the overlay in it, either way. */
    private val refusedEpoch: StateFlow<Int?> = refusal.refusedEpoch

    /**
     * Whether a reaction sent now could be seen: a confirmed session whose partner announced the overlay, whose overlay
     * is still open, and whose partner has not sent a malformed message (ADR-090 item 9: no button nor tray otherwise).
     */
    val available: StateFlow<Boolean> = combine(
        transport.link,
        transport.partnerFeatures,
        refusedEpoch,
        transport.overlayClosed,
    ) { link, features, refused, closed -> usable(link, features, refused, closed) }
        .stateIn(scope, SharingStarted.Eagerly, false)

    private val sendLock = Any()
    private val sendBucket = TokenBucket(SEND_RATE_PER_SECOND, SEND_BURST, clock.monotonicNanos())

    /** Touched only by [accept], which one collector calls in order. */
    private val receiveBucket = TokenBucket(RECEIVE_RATE_PER_SECOND, RECEIVE_BURST, clock.monotonicNanos())

    init {
        scope.launch { transport.overlayInbound.collect { accept(it) } }
    }

    /** Sends one reaction and floats it here too. Never throws; waits at most the session loop's send timeout. */
    suspend fun send(kind: ReactionKind): ReactionSend {
        val link = transport.link.value
        if (link == null ||
            !usable(link, transport.partnerFeatures.value, refusedEpoch.value, transport.overlayClosed.value)
        ) {
            return ReactionSend.Unavailable
        }
        val allowed = synchronized(sendLock) { sendBucket.tryAcquire(clock.monotonicNanos()) }
        if (!allowed) return ReactionSend.Throttled
        val position = position()
        val payload = (OverlayCodec.encode(OverlayMessage.Reaction(kind, position)) as? Outcome.Success)?.value
            ?: return ReactionSend.Unavailable
        val sent = try {
            transport.sendOverlay(link.epoch, payload)
        } finally {
            payload.fill(0)
        }
        return when (sent) {
            ChatSend.Sent -> {
                events.tryEmit(LiveReaction(kind, mine = true, position = position))
                ReactionSend.Sent
            }
            ChatSend.Busy -> ReactionSend.Throttled
            ChatSend.Closed -> ReactionSend.Unavailable
        }
    }

    /**
     * Press and hold (UX_SPEC.md 3.5): [STREAM_COUNT] reactions, [STREAM_SPACING_MILLIS] apart, stopping at the first
     * that cannot go. Bounded by the same bucket as single taps.
     */
    suspend fun stream(kind: ReactionKind) {
        repeat(STREAM_COUNT) { index ->
            if (index > 0) delay(STREAM_SPACING_MILLIS)
            if (send(kind) != ReactionSend.Sent) return
        }
    }

    /**
     * One opened overlay payload; true when it became a reaction on screen (or a text queued for [LiveText]). O(n)
     * with n at most [OverlayCodec.TEXT_MAX_SIZE] (122): every check before the decode is constant time, a reaction
     * decodes in O(1), and a text runs strict UTF-8 decoding and [nook.core.protocol.overlay.OverlayText.isText] over
     * its bounded body. The payload is zeroed once read, whatever became of it (security review L2).
     */
    internal fun accept(item: OverlayInbound): Boolean = try {
        decodeAndFloat(item)
    } finally {
        item.payload.fill(0)
    }

    private fun decodeAndFloat(item: OverlayInbound): Boolean {
        val link = transport.link.value
        val now = clock.monotonicNanos()
        val fresh = link != null && link.epoch == item.epoch && refusedEpoch.value != item.epoch &&
            now - item.receivedAtNanos <= STALE_NANOS
        if (!fresh || !receiveBucket.tryAcquire(now)) return false
        // ADR-119: a type another reader owns goes to it, after the same checks; O(e) over the few extensions.
        val type = if (item.payload.isEmpty()) -1 else item.payload[0].toInt() and BYTE_MASK
        val extension = extensions.firstOrNull { it.owns(type) }
        if (extension != null) {
            if (!extension.accept(item.epoch, item.payload)) refuse(item.epoch)
            return false
        }
        val message = when (val decoded = OverlayCodec.decode(item.payload)) {
            is Outcome.Success -> decoded.value
            is Outcome.Failure -> {
                refuse(item.epoch)
                return false
            }
        }
        return when (message) {
            is OverlayMessage.Reaction -> events.tryEmit(LiveReaction(message.kind, false, message.position))
            is OverlayMessage.Text -> acceptText(item.epoch, message)
        }
    }

    /**
     * ADR-113: a text from a partner whose Caps of this session did not announce on-screen text had no right to send
     * it, so it is malformed and turns the overlay off for the session, like any other malformed payload.
     */
    private fun acceptText(epoch: Int, message: OverlayMessage.Text): Boolean {
        val features = transport.partnerFeatures.value
        if (features?.epoch != epoch || !ProtocolFeatures.has(features.features, ProtocolFeatures.OVERLAY_TEXT)) {
            refuse(epoch)
            return false
        }
        return texts.tryEmit(InboundText(epoch, message.text))
    }

    /** O(1): whether the overlay of [link]'s session can carry anything now (for [LiveText]). */
    internal fun usableNow(link: ChatLink): Boolean =
        usable(link, transport.partnerFeatures.value, refusedEpoch.value, transport.overlayClosed.value)

    /**
     * Malformed input of any type: the overlay is off for [epoch], here, in [LiveText] and in every extension, which
     * all read the one [refusal] (ADR-090 item 5, ADR-119 item 3). Every refusal path comes through here.
     */
    private fun refuse(epoch: Int) {
        refusal.refuse(epoch)
    }

    /** Somewhere across the middle, so the emoji never clips at an edge. Decoration only. */
    private fun position(): Int =
        (MIN_POSITION + random.nextLong((MAX_POSITION - MIN_POSITION + 1).toLong())).toInt()

    companion object {
        const val SEND_RATE_PER_SECOND = 5.0
        const val SEND_BURST = 10
        const val RECEIVE_RATE_PER_SECOND = 8.0
        const val RECEIVE_BURST = 20
        const val STALE_MILLIS = 1_500L
        const val EVENT_BUFFER = 16
        const val STREAM_COUNT = 5
        const val STREAM_SPACING_MILLIS = 200L
        private const val STALE_NANOS = STALE_MILLIS * 1_000_000L
        private const val BYTE_MASK = 0xFF
        private const val MIN_POSITION = 12
        private const val MAX_POSITION = 88

        /** O(1): the session's partner announced the overlay, which is neither closed nor refused in it. */
        private fun usable(link: ChatLink?, features: PartnerFeatures?, refused: Int?, closed: Int?): Boolean =
            link != null && features?.epoch == link.epoch &&
                ProtocolFeatures.has(features.features, ProtocolFeatures.OVERLAY) &&
                refused != link.epoch && closed != link.epoch
    }
}
