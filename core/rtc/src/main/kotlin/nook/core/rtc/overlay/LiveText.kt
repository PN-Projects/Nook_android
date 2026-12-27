package nook.core.rtc.overlay

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import nook.core.common.platform.NookClock
import nook.core.common.ratelimit.TokenBucket
import nook.core.common.result.Outcome
import nook.core.protocol.overlay.OverlayCodec
import nook.core.protocol.overlay.OverlayMessage
import nook.core.protocol.overlay.OverlayText
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.rtc.ChatLink
import nook.core.rtc.ChatSend
import nook.core.rtc.OverlayTransport
import nook.core.rtc.PartnerFeatures

/** One on-screen line over a film: [mine] when this phone sent it. Live only; [toString] never shows the text. */
class OnScreenText(val text: String, val mine: Boolean) {
    override fun equals(other: Any?): Boolean = other is OnScreenText && other.text == text && other.mine == mine

    override fun hashCode(): Int = text.hashCode() * HASH_PRIME + mine.hashCode()

    override fun toString(): String = "OnScreenText(mine=$mine, length=${text.length})"

    private companion object {
        const val HASH_PRIME = 31
    }
}

/**
 * What happened to one Send. Empty: nothing was left once cleaned. Throttled: too many too fast (try in a moment).
 * Unavailable: no partner who could see it (not connected, or their phone does not speak on-screen text).
 */
enum class TextSend { Sent, Empty, Throttled, Unavailable }

/**
 * On-screen text over a film (PROTOCOL.md section 9.2, ADR-113, UX_SPEC.md 3.5): one short line that shows as a pill on
 * both screens for a few seconds. Live only: nothing is stored, logged, put in the chat history or a notification.
 *
 * Gating: sent only on a session whose partner announced both ProtocolFeatures.OVERLAY and
 * ProtocolFeatures.OVERLAY_TEXT (bit 32, the minor-2 extension, so never to a minor-1 phone), and whose overlay is
 * neither closed nor refused ([LiveReactions] owns those). A text from a partner that did not announce bit 32 is
 * refused by [LiveReactions] as malformed.
 *
 * Bounds (O(1) per event, memory O(1)):
 * - sending: at most one every [SEND_INTERVAL_MILLIS] with a burst of [SEND_BURST]; each text cleaned and cut to
 *   [OverlayText.MAX_BYTES] bytes by [OverlayText.fit];
 * - receiving: [RECEIVE_RATE_PER_SECOND] a second, burst [RECEIVE_BURST] (above the sender's, so an honest partner is
 *   never cut), on top of the overlay's own limiter in [LiveReactions];
 * - delivery to screens: [VISIBLE] slots that drop the oldest, matching what a screen shows at once.
 */
class LiveText(
    private val reactions: LiveReactions,
    private val transport: OverlayTransport,
    private val clock: NookClock,
    scope: CoroutineScope,
) {
    private val events = MutableSharedFlow<OnScreenText>(
        extraBufferCapacity = VISIBLE,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Mine as they leave, the partner's as they arrive. Hot; nothing is replayed to a late screen. */
    val texts: SharedFlow<OnScreenText> = events.asSharedFlow()

    /** Whether a text sent now could be seen: the overlay is usable and the partner announced bit 32 this session. */
    val available: StateFlow<Boolean> = combine(reactions.available, transport.partnerFeatures) { usable, features ->
        usable && speaksText(features)
    }.stateIn(scope, SharingStarted.Eagerly, false)

    private val sendLock = Any()
    private val sendBucket = TokenBucket(SEND_RATE_PER_SECOND, SEND_BURST, clock.monotonicNanos())

    /** Touched only by [accept], which one collector calls in order. */
    private val receiveBucket = TokenBucket(RECEIVE_RATE_PER_SECOND, RECEIVE_BURST, clock.monotonicNanos())

    init {
        scope.launch { reactions.inboundTexts.collect { accept(it) } }
    }

    /**
     * Cleans [typed], sends it and shows it here too. Never throws; never waits on a busy channel. O(length of
     * [typed]) for the cleaning, O(1) otherwise.
     */
    suspend fun send(typed: String): TextSend {
        val text = OverlayText.fit(typed)
        if (text.isEmpty()) return TextSend.Empty
        val link = transport.link.value
        if (link == null || !reactions.usableNow(link) || !speaksText(link)) return TextSend.Unavailable
        val allowed = synchronized(sendLock) { sendBucket.tryAcquire(clock.monotonicNanos()) }
        if (!allowed) return TextSend.Throttled
        val payload = (OverlayCodec.encode(OverlayMessage.Text(text)) as? Outcome.Success)?.value
            ?: return TextSend.Empty
        val sent = try {
            transport.sendOverlay(link.epoch, payload)
        } finally {
            payload.fill(0)
        }
        return when (sent) {
            ChatSend.Sent -> {
                events.tryEmit(OnScreenText(text, mine = true))
                TextSend.Sent
            }
            ChatSend.Busy -> TextSend.Throttled
            ChatSend.Closed -> TextSend.Unavailable
        }
    }

    /**
     * One of the partner's texts, checked by [LiveReactions] for session, freshness and bit 32 when it arrived, and
     * checked again here because it may have waited: it shows only while its session is still the current one, its
     * overlay usable (not closed, not refused) and bit 32 announced. True when it reached screens. O(1).
     */
    internal fun accept(item: InboundText): Boolean {
        val link = transport.link.value
        if (link == null || link.epoch != item.epoch) return false
        if (!reactions.usableNow(link) || !speaksText(link)) return false
        if (!receiveBucket.tryAcquire(clock.monotonicNanos())) return false
        return events.tryEmit(OnScreenText(item.text, mine = false))
    }

    private fun speaksText(link: ChatLink): Boolean {
        val features = transport.partnerFeatures.value
        return features?.epoch == link.epoch && speaksText(features)
    }

    companion object {
        /** At most one every two seconds, three at once (ADR-113). */
        const val SEND_INTERVAL_MILLIS = 2_000L
        const val SEND_RATE_PER_SECOND = 1_000.0 / SEND_INTERVAL_MILLIS
        const val SEND_BURST = 3
        const val RECEIVE_RATE_PER_SECOND = 1.0
        const val RECEIVE_BURST = 4

        /** How many lines a screen shows at once, and how many wait for it. */
        const val VISIBLE = 3

        /** How long a line shows on each screen (UX_SPEC.md 3.5). */
        const val SHOWN_MILLIS = 6_000L

        private fun speaksText(features: PartnerFeatures?): Boolean = features != null &&
            ProtocolFeatures.has(features.features, ProtocolFeatures.OVERLAY or ProtocolFeatures.OVERLAY_TEXT)
    }
}
