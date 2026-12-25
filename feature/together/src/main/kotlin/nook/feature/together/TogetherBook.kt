package nook.feature.together

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.chat.MessageId
import nook.core.protocol.together.PulsePattern
import nook.core.protocol.together.TalkAnswer
import nook.core.protocol.together.TogetherCodec
import nook.core.protocol.together.TogetherMessage

/** What a card in Our space shows. Never content beyond a pattern or a preset answer (COUPLE_FEATURES.md A4, B4). */
sealed interface TogetherCard {
    /** The card's identifier: the partner's signal that made it (a merged pulse card keeps its first one). */
    val id: MessageId

    /** When the partner sent it, by the partner's clock, kept within the last [TogetherLimits.MAX_AGE_MILLIS]. */
    val atMillis: Long

    /** When this phone stored it (its clock); flood coalescing goes by this, never by the partner's clock. */
    val receivedAtMillis: Long

    /** [count] pulses arrived close together; [pattern] is the latest one's. */
    data class Pulse(
        override val id: MessageId,
        override val atMillis: Long,
        override val receivedAtMillis: Long,
        val pattern: PulsePattern,
        val count: Int,
    ) : TogetherCard

    /** The partner asks "Can you talk?"; answering removes the card. */
    data class Ask(override val id: MessageId, override val atMillis: Long, override val receivedAtMillis: Long) :
        TogetherCard

    /** The partner's answer to this phone's question; [freeToTalk] only when the partner shares presence. */
    data class Reply(
        override val id: MessageId,
        override val atMillis: Long,
        override val receivedAtMillis: Long,
        val answer: TalkAnswer,
        val freeToTalk: Boolean,
    ) : TogetherCard
}

/** One own signal waiting for the partner's Ack. [left]: it was handed to a link at least once (never merged into). */
internal class Outgoing(val message: TogetherMessage, val left: Boolean) {
    val id: MessageId
        get() = when (message) {
            is TogetherMessage.Pulse -> message.id
            is TogetherMessage.TalkAsk -> message.id
            is TogetherMessage.TalkReply -> message.id
            is TogetherMessage.Ack -> error("Invariant: acks are never queued")
        }
}

/** When the partner said they are free to talk, by this phone's clock: [fromMillis] until [untilMillis]. */
data class FreeWindow(val fromMillis: Long, val untilMillis: Long) {
    fun covers(nowMillis: Long): Boolean = nowMillis in fromMillis until untilMillis
}

/** What applying one partner signal did. */
internal sealed interface Applied {
    /** Seen before: acknowledge again, change nothing. */
    data object Duplicate : Applied

    /** Stored (a new card, or merged into the newest pulse card when [merged]). */
    data class Stored(val card: TogetherCard, val merged: Boolean) : Applied

    /** An Ack: [removed] own signals are now stored on the partner's phone. */
    data class Acknowledged(val removed: Int) : Applied
}

/** Every bound of Together state (ENGINEERING_STANDARDS.md section 4: nothing unbounded). */
object TogetherLimits {
    /** Own signals waiting for an Ack. Taps beyond merge into a waiting pulse or are refused. */
    const val MAX_OUTBOX = 16

    /** Cards kept for Our space; the oldest goes first. */
    const val MAX_CARDS = 12

    /** Partner signal identifiers remembered for de-duplication (insertion order). */
    const val MAX_SEEN = 64

    /** The count a merged pulse card shows at most ("99+" is not needed: a card says "many"). */
    const val MAX_CARD_COUNT = 999

    /** Pulses that arrive within this of the newest pulse card's arrival join it instead of a new card. */
    const val COALESCE_MILLIS = 2 * 60_000L

    /** A partner time older than this (or in the future) is clamped: it is shown, never trusted. */
    const val MAX_AGE_MILLIS = 7L * 24 * 3_600_000

    /** "Now" means free for this long; "In 10 minutes" from 10 minutes for the same span. */
    const val FREE_SPAN_MILLIS = 30 * 60_000L
    const val SOON_MILLIS = 10 * 60_000L
}

/**
 * Together state of one pairing (ADR-087): own signals waiting for the partner's Ack, the cards Our space shows, the
 * partner's recent signal identifiers, and the partner's "Free to talk" window. Pure and single-owner (the engine's
 * actor), so every rule is tested on the JVM without coroutines.
 *
 * Cost: every operation is O(1) amortized or O(k) over a bounded list (k ≤ [TogetherLimits.MAX_OUTBOX],
 * [TogetherLimits.MAX_CARDS] or [TogetherLimits.MAX_SEEN]); memory is bounded by the same constants.
 */
internal class TogetherBook(
    outbox: List<Outgoing> = emptyList(),
    cards: List<TogetherCard> = emptyList(),
    seen: List<MessageId> = emptyList(),
    /** The partner's latest "Free to talk" window, if shared. */
    free: FreeWindow? = null,
    /** An own question is open: it waits to leave, or the partner stored it and has not answered yet. */
    asking: Boolean = false,
) {
    private val queue = ArrayDeque(outbox.takeLast(TogetherLimits.MAX_OUTBOX))
    private val shown = ArrayDeque(cards.takeLast(TogetherLimits.MAX_CARDS))
    private val recent = LinkedHashSet(seen.takeLast(TogetherLimits.MAX_SEEN))

    var free: FreeWindow? = free
        private set

    /** Own signals not yet acknowledged, oldest first. */
    val outbox: List<Outgoing> get() = queue.toList()

    /** Cards, oldest first. */
    val cards: List<TogetherCard> get() = shown.toList()

    val seen: List<MessageId> get() = recent.toList()

    val waiting: Int get() = queue.size

    /** An own question not yet answered (it waits, or it was stored and no answer came yet). */
    var asking: Boolean = asking || outbox.any { it.message is TogetherMessage.TalkAsk }
        private set

    // ---- Own signals ---------------------------------------------------------------------------------------------

    /**
     * Adds one tap to a waiting pulse of [pattern] that never left (O(k)), so taps while apart travel as one message
     * and spend no rate token. False when there is none to join: the caller then [addPulse]s.
     */
    fun mergePulse(pattern: PulsePattern, nowMillis: Long): Boolean {
        val index = queue.indexOfLast { out ->
            val message = out.message
            !out.left && message is TogetherMessage.Pulse && message.pattern == pattern &&
                message.count < TogetherCodec.MAX_COUNT
        }
        if (index < 0) return false
        val waiting = queue[index].message as TogetherMessage.Pulse
        queue[index] = Outgoing(
            TogetherMessage.Pulse(waiting.id, nowMillis.wire(), pattern, waiting.count + 1),
            left = false,
        )
        return true
    }

    /** Queues a new pulse [id]. PLATFORM_RESOURCE_EXHAUSTED when [TogetherLimits.MAX_OUTBOX] signals wait. O(1). */
    fun addPulse(pattern: PulsePattern, nowMillis: Long, id: MessageId): Outcome<Unit> {
        if (queue.size >= TogetherLimits.MAX_OUTBOX) return failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
        queue.addLast(Outgoing(TogetherMessage.Pulse(id, nowMillis.wire(), pattern, 1), left = false))
        return Outcome.Success(Unit)
    }

    /** Restamps a question that waits and never left (O(k)); false when there is none (the caller [addAsk]s). */
    fun refreshAsk(nowMillis: Long): Boolean {
        val index = queue.indexOfLast { !it.left && it.message is TogetherMessage.TalkAsk }
        if (index < 0) return false
        val waiting = queue[index].message as TogetherMessage.TalkAsk
        queue[index] = Outgoing(TogetherMessage.TalkAsk(waiting.id, nowMillis.wire()), left = false)
        return true
    }

    /** Queues "Can you talk?" as [id]. PLATFORM_RESOURCE_EXHAUSTED when the outbox is full. O(1). */
    fun addAsk(nowMillis: Long, id: MessageId): Outcome<Unit> {
        if (queue.size >= TogetherLimits.MAX_OUTBOX) return failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
        queue.addLast(Outgoing(TogetherMessage.TalkAsk(id, nowMillis.wire()), left = false))
        asking = true
        return Outcome.Success(Unit)
    }

    /**
     * Answers the partner's question [question]: its card goes, and the answer waits for the link. [freeToTalk] is
     * honoured only for an answer that may say so. PROTOCOL_INVALID_FIELD when no such question is shown. O(k).
     */
    fun queueReply(
        question: MessageId,
        answer: TalkAnswer,
        freeToTalk: Boolean,
        nowMillis: Long,
        id: MessageId,
    ): Outcome<Unit> {
        val card = shown.indexOfFirst { it is TogetherCard.Ask && it.id == question }
        if (card < 0) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        if (queue.size >= TogetherLimits.MAX_OUTBOX) return failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
        shown.removeAt(card)
        val reply = TogetherMessage.TalkReply(
            id,
            question,
            nowMillis.wire(),
            answer,
            freeToTalk && answer.mayBeFree,
        )
        queue.addLast(Outgoing(reply, left = false))
        return Outcome.Success(Unit)
    }

    /** Marks [ids] as handed to a link: never merged into again, whatever the partner received. O(k). */
    fun left(ids: Collection<MessageId>) {
        for (i in queue.indices) {
            val out = queue[i]
            if (!out.left && out.id in ids) queue[i] = Outgoing(out.message, left = true)
        }
    }

    // ---- Partner signals -----------------------------------------------------------------------------------------

    /** Applies one partner signal (not an Ack) received at [nowMillis]. O(k). */
    fun receive(message: TogetherMessage, nowMillis: Long): Applied = when (message) {
        is TogetherMessage.Ack -> acknowledge(message.ids)
        is TogetherMessage.Pulse -> fresh(message.id) { receivePulse(message, nowMillis) }
        is TogetherMessage.TalkAsk -> fresh(message.id) {
            // Only the newest question matters: an older unanswered one is replaced.
            shown.removeAll { it is TogetherCard.Ask }
            add(TogetherCard.Ask(message.id, clamp(message.sentAtMillis, nowMillis), nowMillis))
        }
        is TogetherMessage.TalkReply -> fresh(message.id) { receiveReply(message, nowMillis) }
    }

    private fun receivePulse(message: TogetherMessage.Pulse, nowMillis: Long): Applied {
        val newest = shown.lastOrNull()
        val at = clamp(message.sentAtMillis, nowMillis)
        val joinable = newest is TogetherCard.Pulse &&
            nowMillis - newest.receivedAtMillis in 0..TogetherLimits.COALESCE_MILLIS
        if (joinable) {
            val merged = newest.copy(
                atMillis = maxOf(newest.atMillis, at),
                receivedAtMillis = nowMillis,
                pattern = message.pattern,
                count = (newest.count + message.count).coerceAtMost(TogetherLimits.MAX_CARD_COUNT),
            )
            shown[shown.lastIndex] = merged
            return Applied.Stored(merged, merged = true)
        }
        return add(TogetherCard.Pulse(message.id, at, nowMillis, message.pattern, message.count))
    }

    private fun receiveReply(message: TogetherMessage.TalkReply, nowMillis: Long): Applied {
        asking = queue.any { it.message is TogetherMessage.TalkAsk }
        shown.removeAll { it is TogetherCard.Reply }
        val at = clamp(message.sentAtMillis, nowMillis)
        free = when {
            !message.freeToTalk -> null
            message.answer == TalkAnswer.Now -> FreeWindow(at, at + TogetherLimits.FREE_SPAN_MILLIS)
            else -> FreeWindow(
                at + TogetherLimits.SOON_MILLIS,
                at + TogetherLimits.SOON_MILLIS + TogetherLimits.FREE_SPAN_MILLIS,
            )
        }
        return add(TogetherCard.Reply(message.id, at, nowMillis, message.answer, message.freeToTalk))
    }

    private fun acknowledge(ids: List<MessageId>): Applied {
        val before = queue.size
        val acked = ids.toHashSet()
        queue.removeAll { out ->
            val gone = out.id in acked
            // A question the partner stored stays open until its answer comes.
            if (gone && out.message is TogetherMessage.TalkAsk) asking = true
            gone
        }
        return Applied.Acknowledged(before - queue.size)
    }

    private inline fun fresh(id: MessageId, apply: () -> Applied): Applied {
        if (id in recent) return Applied.Duplicate
        recent.add(id)
        if (recent.size > TogetherLimits.MAX_SEEN) recent.remove(recent.first())
        return apply()
    }

    private fun add(card: TogetherCard): Applied {
        shown.addLast(card)
        while (shown.size > TogetherLimits.MAX_CARDS) shown.removeFirst()
        return Applied.Stored(card, merged = false)
    }

    // ---- Person's actions ----------------------------------------------------------------------------------------

    /** Removes a card (read, or dismissed). True when it was there. O(k). */
    fun dismiss(id: MessageId): Boolean = shown.removeAll { it.id == id }

    /** The partner's "Free to talk" ends early (they answered again without it, or the person dismissed it). */
    fun clearFree() {
        free = null
    }

    private fun clamp(partnerMillis: Long, nowMillis: Long): Long =
        partnerMillis.coerceIn(nowMillis - TogetherLimits.MAX_AGE_MILLIS, nowMillis)

    private fun Long.wire(): Long = coerceIn(0, TogetherCodec.MAX_TIME)
}
