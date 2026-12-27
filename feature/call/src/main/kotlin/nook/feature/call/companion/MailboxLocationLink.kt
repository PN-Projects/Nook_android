package nook.feature.call.companion

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.mailbox.MailboxCodec
import nook.core.protocol.mailbox.MailboxMessage
import nook.core.rtc.LocationMailbox
import nook.core.rtc.MailboxLocationInbound
import nook.core.rtc.RetainedClear
import nook.core.signaling.mailbox.Mailbox
import nook.core.signaling.mailbox.RetainedDebt

/**
 * [LocationMailbox] over the mailbox (ADR-117): the Companion Link's inbox hands each opened Location message to
 * [offer]; feature:location publishes through [publishUpdate], [publishStop] and [clearRetained], and keeps what is
 * owed a clear across a process death through [owedClears] and [oweClears] (no key, only topics). Carries bytes only:
 * whether anything may be sent, and what an update means, is decided by the location engine. Inbound is bounded to
 * [CAPACITY] messages, the oldest dropped (latest wins) and zeroed. What arrives before the location engine collects
 * (the Companion Link runs in a process with no screen yet, after a reboot) waits here for it: the ratchet has already
 * committed it, so a broker's retained copy would be refused as a replay, and "Last seen" would be lost (security
 * review). Single consumer: the location engine. Thread-safe.
 */
class MailboxLocationLink(private val mailbox: Mailbox) : LocationMailbox {
    private val received = Channel<MailboxLocationInbound>(
        capacity = CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
        // A dropped (or never collected) message carries coordinates: zeroed, never left for the collector.
        onUndeliveredElement = { dropped -> dropped.payload.fill(0) },
    )

    override val inbound: Flow<MailboxLocationInbound> = received.receiveAsFlow()

    /** One Location message the inbox opened; its payload is zeroed here once copied. */
    fun offer(message: MailboxMessage.Location) {
        try {
            val copy = MailboxLocationInbound(message.sentAt, message.payload)
            if (received.trySend(copy).isFailure) copy.payload.fill(0)
        } finally {
            message.wipe()
        }
    }

    override suspend fun publishUpdate(
        payload: ByteArray,
        sentAtMillis: Long,
        retainSeconds: Long,
        keep: suspend (List<RetainedClear>) -> Boolean,
    ): Outcome<Unit> = send(payload, sentAtMillis, retainSeconds.coerceAtLeast(1L), keep)

    override suspend fun publishStop(
        payload: ByteArray,
        sentAtMillis: Long,
        retainSeconds: Long?,
        keep: suspend (List<RetainedClear>) -> Boolean,
    ): Outcome<Unit> = send(payload, sentAtMillis, retainSeconds?.coerceAtLeast(1L), keep)

    override suspend fun clearRetained(): Outcome<Unit> = mailbox.clearRetained()

    override fun owedClears(): List<RetainedClear> = mailbox.retainedDebts().map(::clearOf)

    override fun oweClears(clears: List<RetainedClear>) {
        mailbox.oweAgain(
            clears.map { clear ->
                RetainedDebt(clear.topic, clear.brokers, clear.leftMillis, clear.lenient, clear.brokerSet)
            },
        )
    }

    /** [retainSeconds] null: sent once, not retained (never for an update). */
    private suspend fun send(
        payload: ByteArray,
        sentAtMillis: Long,
        retainSeconds: Long?,
        keep: suspend (List<RetainedClear>) -> Boolean,
    ): Outcome<Unit> {
        if (!MailboxCodec.locationAllowed(payload)) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        val message = MailboxMessage.Location(sentAtMillis, payload)
        return try {
            mailbox.send(message, retainSeconds) { debts -> keep(debts.map(::clearOf)) }
        } finally {
            message.wipe()
        }
    }

    private fun clearOf(debt: RetainedDebt) =
        RetainedClear(debt.topic, debt.brokers, debt.leftMillis, debt.lenient, debt.brokerSet)

    private companion object {
        const val CAPACITY = 4
    }
}
