package nook.core.rtc

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import nook.core.protocol.location.LocationCodec

/**
 * One opened location payload of session [epoch] (PROTOCOL.md section 15.1, ADR-106), with this phone's monotonic
 * instant [receivedAtNanos] taken as the frame was opened. Redacted: it carries coordinates.
 */
class LocationInbound(val epoch: Int, payload: ByteArray, val receivedAtNanos: Long) {
    val payload: ByteArray = payload.copyOf()

    override fun toString(): String = "LocationInbound($epoch, size=${payload.size})"
}

/**
 * The location channel of the confirmed session, quiet or call (ADR-106): ordered, no retransmissions, latest wins.
 * Used only when both phones announced ProtocolFeatures.LOCATION in [partnerFeatures] for the same epoch; a phone whose
 * partner did not announce it never sends a location message. Live path only in this part: nothing is queued for a
 * later session, and nothing goes through the mailbox.
 */
interface LocationTransport {
    val link: StateFlow<ChatLink?>
    val partnerFeatures: StateFlow<PartnerFeatures?>

    /**
     * Bounded: when the consumer falls [LOCATION_INBOUND_CAPACITY] behind, newer payloads are dropped (latest-wins
     * traffic is re-sent within one sampling window). The consumer zeroes each payload once it has read it.
     */
    val locationInbound: Flow<LocationInbound>

    /**
     * The session whose location channel closed while the session went on (the channel closed, or the partner sent a
     * payload of the wrong size). Null until that happens.
     */
    val locationClosed: StateFlow<Int?>

    /**
     * Exactly [LOCATION_PAYLOAD_SIZE] bytes. Never throws, never queues: Busy when the channel's buffer is full or the
     * session's own bound ([LOCATION_RATE_PER_SECOND], burst [LOCATION_BURST]) is spent; Closed when there is no
     * session [epoch] or either phone did not announce location.
     */
    suspend fun sendLocation(epoch: Int, payload: ByteArray): ChatSend

    companion object {
        /** Every location payload is padded to one size (PROTOCOL.md section 15.1). */
        const val LOCATION_PAYLOAD_SIZE = LocationCodec.PADDED_SIZE

        /** Latest wins: a few waiting payloads are plenty; more would only be stale. */
        const val LOCATION_INBOUND_CAPACITY = 16

        /**
         * The session manager's own ceiling for location frames, whatever its callers do: above the sampling policy's
         * fastest rate (one update a second) plus requests, answers and stops, far below anything that could crowd the
         * voice (rule 16).
         */
        const val LOCATION_RATE_PER_SECOND = 4.0
        const val LOCATION_BURST = 8
    }
}
