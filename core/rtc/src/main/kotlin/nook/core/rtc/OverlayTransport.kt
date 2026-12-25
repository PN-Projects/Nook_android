package nook.core.rtc

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import nook.core.protocol.overlay.OverlayCodec

/**
 * One opened overlay payload of session [epoch] (PROTOCOL.md section 9, ADR-090), with this phone's monotonic instant
 * [receivedAtNanos] taken as the frame was opened, so a consumer can drop what waited too long.
 */
class OverlayInbound(val epoch: Int, payload: ByteArray, val receivedAtNanos: Long) {
    val payload: ByteArray = payload.copyOf()

    override fun toString(): String = "OverlayInbound($epoch, size=${payload.size})"
}

/**
 * The overlay channel of the confirmed session, quiet or call (ADR-090): unordered, unreliable, lossy by design. Used
 * only when both phones announced ProtocolFeatures.OVERLAY in [partnerFeatures] for the same epoch. It carries live
 * reactions only; nothing on it is stored or shown in the chat history.
 */
interface OverlayTransport {
    val link: StateFlow<ChatLink?>
    val partnerFeatures: StateFlow<PartnerFeatures?>

    /**
     * Bounded: when the consumer falls [OVERLAY_INBOUND_CAPACITY] behind, newer payloads are dropped (lossy). The
     * consumer zeroes each payload once it has read it.
     */
    val overlayInbound: Flow<OverlayInbound>

    /**
     * The session whose overlay closed while the session went on (the channel closed, or the partner sent a payload
     * longer than [OVERLAY_PAYLOAD_MAX]): reactions cannot be sent or received in it. Null until that happens.
     */
    val overlayClosed: StateFlow<Int?>

    /**
     * 1 to [OVERLAY_PAYLOAD_MAX] bytes. Never throws, never queues: Busy when the channel's buffer is full or the
     * session's own overlay bound ([OVERLAY_RATE_PER_SECOND], burst [OVERLAY_BURST]) is spent; Closed when there is no
     * session [epoch] or the partner did not announce the overlay.
     */
    suspend fun sendOverlay(epoch: Int, payload: ByteArray): ChatSend

    companion object {
        /**
         * The session's own ceiling for one overlay payload, either way: above every message this build defines (a
         * reaction is [OverlayCodec.REACTION_SIZE] bytes) and far below the wire's [OverlayCodec.MAX_PAYLOAD], so the
         * inbound queue holds at most 32 x 16 bytes of partner-chosen plaintext (security review L2).
         */
        const val OVERLAY_PAYLOAD_MAX = 16

        /** A reaction is shown for at most 2 seconds: 32 waiting is more than a screen can show. */
        const val OVERLAY_INBOUND_CAPACITY = 32

        /**
         * The session manager's own ceiling for overlay frames, whatever its callers do (PROTOCOL.md section 9's
         * receiver limit): a phone never sends faster than its partner accepts.
         */
        const val OVERLAY_RATE_PER_SECOND = 8.0
        const val OVERLAY_BURST = 20
    }
}
