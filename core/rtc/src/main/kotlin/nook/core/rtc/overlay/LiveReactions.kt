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

/** What happened to one tap. Throttled: too many too fast (try in a moment). Unavailable: no partner to see it. */
enum class ReactionSend { Sent, Throttled, Unavailable }

/**
 * Live reactions over a call or a film (PROTOCOL.md section 9, ADR-090), shared by every screen that floats them so
 * feature:call and feature:watch never import each other. Live only: nothing is stored, logged or put in the chat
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
) {
    private val events = MutableSharedFlow<LiveReaction>(
        extraBufferCapacity = EVENT_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Mine as they leave, the partner's as they arrive. Hot; nothing is replayed to a late screen. */
    val reactions: SharedFlow<LiveReaction> = events.asSharedFlow()

    /** Whether a reaction sent now could be seen: a confirmed session whose partner announced the overlay. */
    val available: StateFlow<Boolean> =
        combine(transport.link, transport.partnerFeatures) { link, features -> agreed(link, features) }
            .stateIn(scope, SharingStarted.Eagerly, false)

    private val sendLock = Any()
    private val sendBucket = TokenBucket(SEND_RATE_PER_SECOND, SEND_BURST, clock.monotonicNanos())

    /** Touched only by [accept], which one collector calls in order. */
    private val receiveBucket = TokenBucket(RECEIVE_RATE_PER_SECOND, RECEIVE_BURST, clock.monotonicNanos())

    /** The session whose partner sent a malformed overlay message: no more reactions in it, either way. */
    @Volatile
    private var refusedEpoch: Int? = null

    init {
        scope.launch { transport.overlayInbound.collect { accept(it) } }
    }

    /** Sends one reaction and floats it here too. Never throws; waits at most the session loop's send timeout. */
    suspend fun send(kind: ReactionKind): ReactionSend {
        val link = transport.link.value
        if (link == null || !agreed(link, transport.partnerFeatures.value) || refusedEpoch == link.epoch) {
            return ReactionSend.Unavailable
        }
        val allowed = synchronized(sendLock) { sendBucket.tryAcquire(clock.monotonicNanos()) }
        if (!allowed) return ReactionSend.Throttled
        val position = position()
        val payload = (OverlayCodec.encode(OverlayMessage.Reaction(kind, position)) as? Outcome.Success)?.value
            ?: return ReactionSend.Unavailable
        return when (transport.sendOverlay(link.epoch, payload)) {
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
     * One opened overlay payload; true when it became a reaction on screen. O(1): every check before the decode is
     * constant time, and the decode reads at most [OverlayCodec.REACTION_SIZE] bytes of a refused-if-longer input.
     */
    internal fun accept(item: OverlayInbound): Boolean {
        val link = transport.link.value
        val now = clock.monotonicNanos()
        val usable = link != null && link.epoch == item.epoch && refusedEpoch != item.epoch &&
            now - item.receivedAtNanos <= STALE_NANOS
        if (!usable || !receiveBucket.tryAcquire(now)) return false
        val message = when (val decoded = OverlayCodec.decode(item.payload)) {
            is Outcome.Success -> decoded.value
            is Outcome.Failure -> {
                refusedEpoch = item.epoch
                return false
            }
        }
        return when (message) {
            is OverlayMessage.Reaction -> events.tryEmit(LiveReaction(message.kind, false, message.position))
        }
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
        private const val MIN_POSITION = 12
        private const val MAX_POSITION = 88

        private fun agreed(link: ChatLink?, features: PartnerFeatures?): Boolean = link != null &&
            features?.epoch == link.epoch && ProtocolFeatures.has(features.features, ProtocolFeatures.OVERLAY)
    }
}
