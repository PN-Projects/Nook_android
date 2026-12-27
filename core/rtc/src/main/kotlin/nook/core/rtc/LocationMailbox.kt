package nook.core.rtc

import kotlinx.coroutines.flow.Flow
import nook.core.common.result.Outcome

/**
 * One location message that came through the mailbox (ADR-117): the sender's clock when it was sealed
 * ([sentAtMillis], so the time the share has left can be measured from it), and exactly one padded location payload
 * holding a Live update or a Stop. Redacted: it carries coordinates. The consumer zeroes [payload] once read.
 */
class MailboxLocationInbound(val sentAtMillis: Long, payload: ByteArray) {
    val payload: ByteArray = payload.copyOf()

    override fun toString(): String = "MailboxLocationInbound(redacted)"
}

/**
 * A topic that may still hold this phone's retained location message (ADR-117 amendment 2), as the location ledger
 * keeps it across a process death: the [topic] as every broker sees it (a derived id, never a key), the [brokers]
 * (configuration ids) not yet known to have taken its clear, and how long from now, on the boot clock, the clear stays
 * owed ([leftMillis]: until every broker has dropped the message by itself). [lenient]: known without a retained send,
 * so a broker that keeps no retained messages counts as clear. [brokerSet]: a fingerprint of the broker list the ids
 * refer to (ids are positional; under another list every configured broker owes it). No coordinate, no key, no host
 * name. Redacted.
 */
data class RetainedClear(
    val topic: String,
    val brokers: Set<String>,
    val leftMillis: Long,
    val lenient: Boolean,
    val brokerSet: String = "",
) {
    override fun toString(): String = "RetainedClear(brokers=${brokers.size}, redacted)"

    companion object {
        /**
         * The most topics owed a clear at once, on both sides: the mailbox (core:signaling) and the location ledger
         * keep the same number, so neither drops what the other owes (security re-review N2).
         */
        const val MAX_OWED = 8
    }
}

/**
 * Live location's mailbox path (ADR-117, LOCATION_SHARING.md section 3 item 2): while the two phones have no session,
 * the sharer's updates are sealed with the mailbox ratchet (a one-time key per update, never a static key) and
 * published to the partner's mailbox topic, the latest retained where a broker supports it so a partner who opens Nook
 * later sees "Last seen 4 minutes ago". Brokers never see the location itself, but like any internet service they see
 * this phone's network address on every publish (which can show roughly where it is), when updates go and how often,
 * that these frames are location (only location is retained), and when a share ends (the retained Stop and the empty
 * clear); LOCATION_SHARING.md section 15 states it in full (rule 20).
 *
 * The caller decides whether the partner may be sent anything at all (its last session announced Caps bits 31 and 33,
 * and its Companion Link); this port only carries bytes. Implemented over the mailbox by the app's room connection.
 */
interface LocationMailbox {
    /**
     * Location messages the Companion Link opened from the partner: authentic, opened once, and at most a day old.
     * Bounded: when the consumer falls behind, the oldest are dropped (latest wins).
     */
    val inbound: Flow<MailboxLocationInbound>

    /**
     * Seals [payload] (exactly one padded Live update) and publishes it as the retained message of the partner's
     * mailbox topics, kept by brokers for at most [retainSeconds] (the share's time left). Fails, without sending, when
     * the mailbox was never seeded or its sending key cannot be used now (it needs an unlocked device, ADR-067). Before
     * anything leaves, [keep] is handed every topic that may hold a retained message once it is out; false refuses the
     * send, so nothing is retained that could not be cleared after a process death (security re-review M1).
     */
    suspend fun publishUpdate(
        payload: ByteArray,
        sentAtMillis: Long,
        retainSeconds: Long,
        keep: suspend (List<RetainedClear>) -> Boolean,
    ): Outcome<Unit>

    /**
     * Seals [payload] (exactly one padded Stop) and publishes it as the retained message in place of the update, kept
     * for at most [retainSeconds] (as long as the update it replaces could still be kept), so a broker that misses the
     * clear that follows hands out the Stop, never a stale position (security review: partial clears). [keep] as for
     * [publishUpdate]. [retainSeconds] null: published once, not retained ([keep] is not asked), for when the retained
     * one could not be kept (security re-review N4).
     */
    suspend fun publishStop(
        payload: ByteArray,
        sentAtMillis: Long,
        retainSeconds: Long?,
        keep: suspend (List<RetainedClear>) -> Boolean,
    ): Outcome<Unit>

    /**
     * Clears this phone's retained message from every broker that may hold it (the share stopped or ended). Success
     * only once each such broker took the clear; otherwise the caller tries again.
     */
    suspend fun clearRetained(): Outcome<Unit>

    /** What is still owed a clear now (after a clear, for the ledger). Bounded by the mailbox's own limit. */
    fun owedClears(): List<RetainedClear>

    /** After a process death: what the ledger kept is owed again, so [clearRetained] clears it (re-review M1). */
    fun oweClears(clears: List<RetainedClear>)
}
