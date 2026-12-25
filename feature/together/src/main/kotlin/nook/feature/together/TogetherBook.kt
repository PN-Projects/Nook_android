package nook.feature.together

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.chat.MessageId
import nook.core.protocol.together.CheckInKind
import nook.core.protocol.together.PulsePattern
import nook.core.protocol.together.TalkAnswer
import nook.core.protocol.together.TogetherCodec
import nook.core.protocol.together.TogetherMessage

/**
 * What a card in Our space shows: a pattern, a preset answer, a check-in kind with the partner's short note, or a
 * "call me when you're free" (COUPLE_FEATURES.md A4, B3, B4, H3). A note is the person's words: it is shown on the card
 * and nowhere else, never in toString, logs or notifications.
 */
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

    /** The partner checked in (ADR-093): [kind] and an optional [note] ("" for none). */
    data class CheckIn(
        override val id: MessageId,
        override val atMillis: Long,
        override val receivedAtMillis: Long,
        val kind: CheckInKind,
        val note: String,
    ) : TogetherCard {
        override fun toString(): String = "CheckIn"
    }

    /**
     * The partner asks to be called when this person is free (ADR-093). It shows until [untilMillis] (this phone's
     * clock), until the partner takes it back, or until a call connects, whichever comes first.
     */
    data class CallMe(override val id: MessageId, override val atMillis: Long, override val receivedAtMillis: Long) :
        TogetherCard {
        val untilMillis: Long get() = atMillis + TogetherLimits.CALL_ME_SPAN_MILLIS
    }
}

/** This person's own "call me when you're free" (ADR-093): the request [id], set at [setAtMillis] by this phone. */
data class CallRequest(val id: MessageId, val setAtMillis: Long) {
    val untilMillis: Long get() = setAtMillis + TogetherLimits.CALL_ME_SPAN_MILLIS

    fun active(nowMillis: Long): Boolean = nowMillis in setAtMillis until untilMillis
}

/** The identifier a signal names itself with; null for an Ack or a Features message, which are never queued. */
internal val TogetherMessage.signalId: MessageId?
    get() = when (this) {
        is TogetherMessage.Pulse -> id
        is TogetherMessage.TalkAsk -> id
        is TogetherMessage.TalkReply -> id
        is TogetherMessage.CheckIn -> id
        is TogetherMessage.CallMe -> id
        is TogetherMessage.CallMeDone -> id
        is TogetherMessage.Ack, is TogetherMessage.Features -> null
    }

/** A type a partner may receive only after announcing [TogetherCodec.FEATURE_CHECK_INS] (ADR-093). */
internal val TogetherMessage.needsCheckIns: Boolean
    get() = this is TogetherMessage.CheckIn || this is TogetherMessage.CallMe || this is TogetherMessage.CallMeDone

/** A CallMe or a CallMeDone. */
internal val TogetherMessage.isCallRequest: Boolean
    get() = this is TogetherMessage.CallMe || this is TogetherMessage.CallMeDone

/** One own signal waiting for the partner's Ack. [left]: it was handed to a link at least once (never merged into). */
internal class Outgoing(val message: TogetherMessage, val left: Boolean) {
    val id: MessageId get() = checkNotNull(message.signalId) { "Invariant: acks and features are never queued" }
}

/** When the partner said they are free to talk, by this phone's clock: [fromMillis] until [untilMillis]. */
data class FreeWindow(val fromMillis: Long, val untilMillis: Long) {
    fun covers(nowMillis: Long): Boolean = nowMillis in fromMillis until untilMillis
}

/** What applying one partner signal did. */
internal sealed interface Applied {
    /** Seen before: acknowledge again, change nothing. */
    data object Duplicate : Applied

    /** An answer to no question this phone has open: acknowledged so it is not sent again, nothing kept. */
    data object Ignored : Applied

    /** Stored (a new card, or merged into the newest pulse card when [merged]). */
    data class Stored(val card: TogetherCard, val merged: Boolean) : Applied

    /** The partner took back a request this phone showed: its card is gone (kept, acknowledged, nothing played). */
    data object Withdrawn : Applied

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

    /** Own questions the partner stored and has not answered; an answer must name one (or a waiting question). */
    const val MAX_OPEN_ASKS = 4

    /** The count a merged pulse card shows at most ("99+" is not needed: a card says "many"). */
    const val MAX_CARD_COUNT = 999

    /** Pulses that arrive within this of the newest pulse card's arrival join it instead of a new card. */
    const val COALESCE_MILLIS = 2 * 60_000L

    /** A partner time older than this (or in the future) is clamped: it is shown, never trusted. */
    const val MAX_AGE_MILLIS = 7L * 24 * 3_600_000

    /** "Now" means free for this long; "In 10 minutes" from 10 minutes for the same span. */
    const val FREE_SPAN_MILLIS = 30 * 60_000L
    const val SOON_MILLIS = 10 * 60_000L

    /** Own check-ins waiting for an Ack (ADR-093); the outbox keeps room for pulses, questions and answers. */
    const val MAX_WAITING_CHECK_INS = 4

    /** Check-in cards kept; the oldest check-in goes first (the newest says where the partner is now). */
    const val MAX_CHECK_IN_CARDS = 3

    /** A "call me when you're free" lasts this long on both phones, each by its own clock (ADR-093). */
    const val CALL_ME_SPAN_MILLIS = 12 * 3_600_000L
}

/**
 * Together state of one pairing (ADR-087): own signals waiting for the partner's Ack, own questions the partner stored
 * and has not answered, the cards Our space shows, the partner's recent signal identifiers, and the partner's "Free to
 * talk" window. Pure and single-owner (the engine's actor), so every rule is tested on the JVM without coroutines.
 *
 * Cost: every operation is O(1) amortized or O(k) over a bounded list (k ≤ [TogetherLimits.MAX_OUTBOX],
 * [TogetherLimits.MAX_CARDS], [TogetherLimits.MAX_SEEN] or [TogetherLimits.MAX_OPEN_ASKS]); memory is bounded by the
 * same constants.
 */
internal class TogetherBook(
    outbox: List<Outgoing> = emptyList(),
    cards: List<TogetherCard> = emptyList(),
    seen: List<MessageId> = emptyList(),
    /** The partner's latest "Free to talk" window, if shared. */
    free: FreeWindow? = null,
    /** Own questions the partner stored (acknowledged) and has not answered yet, oldest first. */
    asked: List<MessageId> = emptyList(),
    /** This person's own "call me when you're free", if set (ADR-093). */
    calling: CallRequest? = null,
    /**
     * A CallMe of this person's left the phone and no CallMeDone after it is known to be stored (ADR-093): the partner
     * may show a request card, so taking a request back must tell them, whatever the current request's state.
     */
    partnerMayHold: Boolean = false,
) {
    private val queue = ArrayDeque(outbox.takeLast(TogetherLimits.MAX_OUTBOX))
    private val shown = ArrayDeque(cards.takeLast(TogetherLimits.MAX_CARDS))
    private val recent = LinkedHashSet(seen.takeLast(TogetherLimits.MAX_SEEN))
    private val open = LinkedHashSet(asked.takeLast(TogetherLimits.MAX_OPEN_ASKS))

    var free: FreeWindow? = free
        private set

    var calling: CallRequest? = calling
        private set

    var partnerMayHold: Boolean = partnerMayHold
        private set

    /** Own signals not yet acknowledged, oldest first. */
    val outbox: List<Outgoing> get() = queue.toList()

    /** Cards, oldest first. */
    val cards: List<TogetherCard> get() = shown.toList()

    val seen: List<MessageId> get() = recent.toList()

    val waiting: Int get() = queue.size

    /** Own questions the partner stored and has not answered, oldest first. */
    val asked: List<MessageId> get() = open.toList()

    /** An own question not yet answered (it waits, or it was stored and no answer came yet). O(k). */
    val asking: Boolean get() = open.isNotEmpty() || queue.any { it.message is TogetherMessage.TalkAsk }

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

    /**
     * Queues a check-in (ADR-093). [note] must already be a valid note ([TogetherCodec.fitNote]).
     * PLATFORM_RESOURCE_EXHAUSTED when the outbox is full or [TogetherLimits.MAX_WAITING_CHECK_INS] check-ins wait.
     * O(k).
     */
    fun addCheckIn(kind: CheckInKind, note: String, nowMillis: Long, id: MessageId): Outcome<Unit> {
        val waitingCheckIns = queue.count { it.message is TogetherMessage.CheckIn }
        if (queue.size >= TogetherLimits.MAX_OUTBOX || waitingCheckIns >= TogetherLimits.MAX_WAITING_CHECK_INS) {
            return failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
        }
        queue.addLast(Outgoing(TogetherMessage.CheckIn(id, nowMillis.wire(), kind, note), left = false))
        return Outcome.Success(Unit)
    }

    /**
     * Restamps an own "call me when you're free" whose message waits and never left (O(k)), so asking again while
     * apart sends one message and spends no rate token. False when there is none (the caller [setCallMe]s).
     */
    fun refreshCallMe(nowMillis: Long): Boolean {
        val own = calling ?: return false
        val index = queue.indexOfFirst { !it.left && it.id == own.id }
        if (index < 0) return false
        queue[index] = Outgoing(TogetherMessage.CallMe(own.id, nowMillis.wire()), left = false)
        calling = CallRequest(own.id, nowMillis)
        return true
    }

    /**
     * Sets this person's "call me when you're free" as [id]; one that is already set is replaced (the partner's card
     * follows the newest). An older request that never left is dropped; one that left stays queued until its Ack, so
     * a take-back or a call still finds it, and [partnerMayHold] already records that the partner may show it.
     * PLATFORM_RESOURCE_EXHAUSTED when the outbox is full. O(k).
     */
    fun setCallMe(nowMillis: Long, id: MessageId): Outcome<Unit> {
        if (queue.size >= TogetherLimits.MAX_OUTBOX) return failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
        calling?.let { old -> queue.removeAll { !it.left && it.id == old.id } }
        queue.addLast(Outgoing(TogetherMessage.CallMe(id, nowMillis.wire()), left = false))
        calling = CallRequest(id, nowMillis)
        return Outcome.Success(Unit)
    }

    /**
     * Takes back this person's request: every own CallMe still queued goes, and a CallMeDone [id] follows whenever any
     * request may be on the partner's phone ([partnerMayHold]), whichever request it was, so neither an older card
     * nor a late arrival outlives the take-back. Nothing changes when it fails: PROTOCOL_INVALID_FIELD when no request
     * is set, PLATFORM_RESOURCE_EXHAUSTED when the CallMeDone does not fit (the request stays, the person sees "Full").
     * O(k).
     */
    fun takeBackCallMe(nowMillis: Long, id: MessageId): Outcome<Unit> {
        val own = calling ?: return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        val tell = partnerMayHold && !doneWaits()
        val kept = queue.count { it.message !is TogetherMessage.CallMe }
        if (tell && kept >= TogetherLimits.MAX_OUTBOX) return failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
        calling = null
        queue.removeAll { it.message is TogetherMessage.CallMe }
        if (tell) queue.addLast(Outgoing(TogetherMessage.CallMeDone(id, own.id, nowMillis.wire()), left = false))
        return Outcome.Success(Unit)
    }

    /**
     * A call connected (COUPLE_FEATURES.md H3: the request clears when a call starts). Both phones see the call, so
     * each clears its own side: this person's request and the partner's card. A CallMe that left but is not
     * acknowledged may still land after the call, so a CallMeDone [id] follows it (there is room: the CallMe it
     * replaces is removed); otherwise the partner holds nothing of ours any more. O(k). True when anything changed.
     */
    fun callConnected(nowMillis: Long, id: MessageId): Boolean {
        val own = calling != null
        calling = null
        val flying = queue.lastOrNull { it.left && it.message is TogetherMessage.CallMe }
        val removed = queue.removeAll { it.message is TogetherMessage.CallMe }
        val held = partnerMayHold
        if (flying == null) {
            partnerMayHold = false
        } else if (!doneWaits()) {
            queue.addLast(Outgoing(TogetherMessage.CallMeDone(id, flying.id, nowMillis.wire()), left = false))
        }
        val card = shown.removeAll { it is TogetherCard.CallMe }
        return own || removed || card || held != partnerMayHold
    }

    /** A CallMeDone waits that never left: it goes after every CallMe already sent, so it clears them all. O(k). */
    private fun doneWaits(): Boolean = queue.any { !it.left && it.message is TogetherMessage.CallMeDone }

    /**
     * Drops what has run out by this phone's clock: an own request past [TogetherLimits.CALL_ME_SPAN_MILLIS] (its
     * message too, if it never left) and the partner's request cards past theirs. O(k). True when anything changed.
     */
    fun expire(nowMillis: Long): Boolean {
        var changed = false
        calling?.let { own ->
            if (!own.active(nowMillis)) {
                calling = null
                queue.removeAll { !it.left && it.id == own.id }
                changed = true
            }
        }
        if (shown.removeAll { it is TogetherCard.CallMe && nowMillis !in it.atMillis until it.untilMillis }) {
            changed = true
        }
        return changed
    }

    /**
     * Takes "Free to talk" off every answer still waiting (CLAUDE.md rule 11): presence sharing is off now, so the
     * flag must not leave the phone, even on an answer queued while it was on. The answer keeps its id, so a partner
     * that already holds it changes nothing. True when one changed (the caller keeps the change before sending). O(k).
     */
    fun withdrawFree(): Boolean {
        var changed = false
        for (i in queue.indices) {
            val out = queue[i]
            val reply = out.message
            if (reply is TogetherMessage.TalkReply && reply.freeToTalk) {
                val plain = TogetherMessage.TalkReply(reply.id, reply.question, reply.sentAtMillis, reply.answer, false)
                queue[i] = Outgoing(plain, out.left)
                changed = true
            }
        }
        return changed
    }

    /**
     * Marks [ids] as handed to a link: never merged into again, whatever the partner received. A CallMe that leaves
     * may now be shown on the partner's phone ([partnerMayHold]). O(k).
     */
    fun left(ids: Collection<MessageId>) {
        for (i in queue.indices) {
            val out = queue[i]
            if (!out.left && out.id in ids) {
                queue[i] = Outgoing(out.message, left = true)
                if (out.message is TogetherMessage.CallMe) partnerMayHold = true
            }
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
        is TogetherMessage.TalkReply -> if (answers(message.question)) {
            fresh(message.id) { receiveReply(message, nowMillis) }
        } else {
            // Not an answer to anything this phone asked: no card and no "Free to talk" window. O(k).
            if (message.id in recent) Applied.Duplicate else Applied.Ignored
        }
        is TogetherMessage.CheckIn -> fresh(message.id) { receiveCheckIn(message, nowMillis) }
        is TogetherMessage.CallMe -> fresh(message.id) { receiveCallMe(message, nowMillis) }
        // Every request card goes, whichever request it names: at most one is shown, and the partner's outbox is
        // FIFO, so a newer CallMe always arrives after a CallMeDone for an older one (ADR-093).
        is TogetherMessage.CallMeDone -> fresh(message.id) {
            if (shown.removeAll { it is TogetherCard.CallMe }) {
                Applied.Withdrawn
            } else {
                Applied.Ignored
            }
        }
        // Link-scoped, handled by the engine; never part of the book.
        is TogetherMessage.Features -> Applied.Ignored
    }

    private fun receiveCheckIn(message: TogetherMessage.CheckIn, nowMillis: Long): Applied {
        val kept = shown.count { it is TogetherCard.CheckIn }
        if (kept >= TogetherLimits.MAX_CHECK_IN_CARDS) {
            shown.removeAt(shown.indexOfFirst { it is TogetherCard.CheckIn })
        }
        val at = clamp(message.sentAtMillis, nowMillis)
        return add(TogetherCard.CheckIn(message.id, at, nowMillis, message.kind, message.note))
    }

    private fun receiveCallMe(message: TogetherMessage.CallMe, nowMillis: Long): Applied {
        val card = TogetherCard.CallMe(message.id, clamp(message.sentAtMillis, nowMillis), nowMillis)
        // Already over (sent long before this session): acknowledged, nothing shown.
        if (nowMillis >= card.untilMillis) return Applied.Ignored
        // Only the newest request matters: an older one is replaced.
        shown.removeAll { it is TogetherCard.CallMe }
        return add(card)
    }

    /** [question] is an own question that waits or that the partner stored and has not answered. O(k). */
    private fun answers(question: MessageId): Boolean = question in open || queue.any { it.isAsk(question) }

    private fun Outgoing.isAsk(question: MessageId): Boolean {
        val ask = message
        return ask is TogetherMessage.TalkAsk && ask.id == question
    }

    private fun receivePulse(message: TogetherMessage.Pulse, nowMillis: Long): Applied {
        val newest = shown.lastOrNull()
        val at = clamp(message.sentAtMillis, nowMillis)
        if (newest is TogetherCard.Pulse &&
            nowMillis - newest.receivedAtMillis in 0..TogetherLimits.COALESCE_MILLIS
        ) {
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
        // Answered: that question and every older one are done (the partner shows only the newest), and a waiting
        // copy needs no Ack any more, since the partner could only answer what it stored.
        if (message.question in open) {
            val iterator = open.iterator()
            while (iterator.hasNext()) {
                val done = iterator.next()
                iterator.remove()
                if (done == message.question) break
            }
        }
        queue.removeAll { it.isAsk(message.question) }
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
        var doneStored = false
        queue.removeAll { out ->
            val gone = out.id in acked
            if (gone && out.message is TogetherMessage.CallMeDone) doneStored = true
            // A question the partner stored stays open until its answer comes; only the newest few are remembered.
            if (gone && out.message is TogetherMessage.TalkAsk) {
                open.add(out.id)
                if (open.size > TogetherLimits.MAX_OPEN_ASKS) open.remove(open.first())
            }
            gone
        }
        // The partner stored a CallMeDone, so it shows no card of ours, unless a request was set or sent since.
        if (doneStored && calling == null && queue.none { it.message.isCallRequest }) partnerMayHold = false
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

    /** Removes a card (read, or dismissed); dismissing the partner's answer also ends its "Free to talk". O(k). */
    fun dismiss(id: MessageId): Boolean {
        val answer = shown.any { it is TogetherCard.Reply && it.id == id }
        val removed = shown.removeAll { it.id == id }
        if (answer) free = null
        return removed
    }

    private fun clamp(partnerMillis: Long, nowMillis: Long): Long =
        partnerMillis.coerceIn(nowMillis - TogetherLimits.MAX_AGE_MILLIS, nowMillis)

    private fun Long.wire(): Long = coerceIn(0, TogetherCodec.MAX_TIME)
}
