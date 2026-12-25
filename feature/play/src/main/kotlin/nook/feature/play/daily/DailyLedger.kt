package nook.feature.play.daily

import nook.core.games.CommitReveal
import nook.core.protocol.chat.MessageId
import nook.core.protocol.text.StrictUtf8

/** One readable answer register: its identifier, whether the partner's phone wrote it, and its value. */
class DailyItem(val id: MessageId, val byPartner: Boolean, val value: DailyValue) {
    override fun toString(): String = "DailyItem(redacted)"
}

/** This person's side of a day. */
sealed interface Mine {
    data object None : Mine

    /** Answered on this phone; [text] is theirs to see at any time. */
    data class Answered(val text: String) : Mine {
        override fun toString(): String = "Answered(redacted)"
    }

    /** Answered, but the opening is not on this phone (for example after a restore): it cannot be revealed. */
    data class Lost(val text: String?) : Mine {
        override fun toString(): String = "Lost(redacted)"
    }
}

/** The partner's side of a day, as far as this phone can tell. */
sealed interface Theirs {
    data object None : Theirs

    /** Committed: the partner answered; the answer is not here (or not yet checkable), so nothing is shown. */
    data object Answered : Theirs

    /** Revealed and verified against the commitment pinned before this phone revealed. */
    data class Revealed(val text: String, val question: Int) : Theirs {
        override fun toString(): String = "Revealed(redacted)"
    }

    /** A reveal that does not open the pinned commitment: the partner's answer changed. Never shown. */
    data object Unverified : Theirs

    /**
     * A reveal this phone cannot check because its own opening and pin are not here (for example after a restore).
     * The partner did nothing wrong; the text is still never shown (fail closed).
     */
    data object Uncheckable : Theirs
}

/**
 * A register looked up by its identifier ([nook.core.shared.SharedEngine.lookup]) rather than found in the capped
 * list, so its presence never depends on what else the collection holds. Absent from the map: never seen here.
 */
sealed interface Register {
    class Present(val item: DailyItem) : Register

    /** Removed (its tombstone is kept), or present but not a readable answer: never written over. */
    data object Removed : Register
}

/** Where a day stands, for the card's copy. */
enum class Stage { Unanswered, Waiting, Exchanging, Ready, Open }

/** One day as the card and history show it. [question] is this phone's card identifier for the day. */
data class DayView(val day: Int, val question: Int, val mine: Mine, val theirs: Theirs, val opened: Boolean) {
    val stage: Stage
        get() = when {
            mine == Mine.None -> Stage.Unanswered
            theirs == Theirs.None -> Stage.Waiting
            theirs == Theirs.Answered -> Stage.Exchanging
            opened -> Stage.Open
            else -> Stage.Ready
        }
}

/** One register write: [add] re-asserts the item (add-wins) before setting [value]. */
class DailyWrite(val item: MessageId, val value: DailyValue, val add: Boolean) {
    override fun toString(): String = "DailyWrite(redacted)"
}

/** What one evaluation decided: records to keep (and whether they changed), writes, removals and the day views. */
class DailyPlan(
    val records: List<DailyRecord>,
    val recordsChanged: Boolean,
    val writes: List<DailyWrite>,
    val removals: List<MessageId>,
    val days: List<DayView>,
)

/**
 * The daily question's commit-reveal rules (ADR-095 items 4 and 5), pure so both phones' behaviour is testable:
 *
 * 1. A person's answer is first shared only as a commitment ([DailyValue.Commit]).
 * 2. The partner's commitment for a day is **pinned** in this phone's record the first time it is seen, and always
 *    before this phone reveals. With several partner registers for a day, the smallest identifier counts.
 * 3. This phone reveals ([DailyValue.Reveal]) only once its own commitment is written and the partner's is pinned, so
 *    its answer cannot reach the partner before the partner has committed.
 * 4. A partner reveal is shown only when it opens the pinned commitment ([CommitReveal.verify]); anything else is
 *    [Theirs.Unverified] ("Could not verify") and its text is never shown.
 * 5. Each phone removes only its **own** registers dated more than [DailyCalendar.KEEP_DAYS] before its today. A
 *    partner register outside [DailyCalendar.kept] is ignored (never pinned, never shown), never removed: a phone with
 *    a wrong clock cannot delete the other phone's live answers.
 * 6. An own register is written again only if it never landed ([DailyRecord.landed]) and was never removed, and only
 *    for a recent day. Whether it exists comes from [Register] lookups, never from the capped list. So nothing the
 *    partner writes, and no clock gap, can make this phone write the same register over and over.
 *
 * The commitment context is `1 (daily question) || day (i32) || question (u16) || the author's item id (16)`, so a
 * commitment cannot be replayed for another day or question, nor copied into the partner's own register.
 *
 * Cost: O(n log n + r) for n items and r records (grouping and sorting), plus one SHA-256 per record and per partner
 * reveal over at most [DailyAnswer.MAX_BYTES] bytes.
 */
object DailyLedger {
    private const val GAME_DAILY: Byte = 1

    /** Own registers that never landed are written again only for days this recent (the answer window plus a day). */
    private const val RECENT_DAYS = 2
    private const val CONTEXT_SIZE = 1 + Int.SIZE_BYTES + Short.SIZE_BYTES + MessageId.SIZE

    /** The commitment context of [author]'s register for [day] and [question]. */
    fun context(day: Int, question: Int, author: MessageId): ByteArray {
        val out = ByteArray(CONTEXT_SIZE)
        out[0] = GAME_DAILY
        for (i in 0 until Int.SIZE_BYTES) out[1 + i] = (day ushr ((Int.SIZE_BYTES - 1 - i) * Byte.SIZE_BITS)).toByte()
        out[1 + Int.SIZE_BYTES] = (question ushr Byte.SIZE_BITS).toByte()
        out[2 + Int.SIZE_BYTES] = question.toByte()
        author.bytes.copyInto(out, 1 + Int.SIZE_BYTES + Short.SIZE_BYTES)
        return out
    }

    /** The commitment of a record's own answer. */
    fun commitmentOf(record: DailyRecord): ByteArray = CommitReveal.commitment(
        context(record.day, record.question, record.item),
        record.nonce,
        requireNotNull(StrictUtf8.encode(record.answer)),
    )

    /** The partner register for [day] to pin: the smallest identifier among the partner's, as both phones would. */
    fun partnerFor(day: Int, items: Collection<DailyItem>, own: Set<MessageId>): DailyItem? =
        items.filter { it.byPartner && it.id !in own && it.value.day == day }.minByOrNull { it.id }

    /** The [Register]s [items] imply on their own: each present, nothing removed (tests and simple callers). */
    fun present(items: List<DailyItem>): Map<MessageId, Register> = items.associate { it.id to Register.Present(it) }

    /**
     * Evaluates [items] (the latest of the collection, possibly capped), [records] and the looked-up [registers] of
     * the records' own and pinned items at [today]; [pick] gives this phone's question for a day it has no record of.
     */
    fun plan(
        items: List<DailyItem>,
        records: List<DailyRecord>,
        today: Int,
        registers: Map<MessageId, Register> = present(items),
        pick: (Int) -> Int,
    ): DailyPlan {
        val expired = records.filter { DailyCalendar.expired(it.day, today) }
        val kept = records.filterNot { DailyCalendar.expired(it.day, today) }
        val own = kept.mapTo(HashSet()) { it.item }
        val visible = counted(items, registers, own, today)
        var changed = expired.isNotEmpty()
        val updated = kept.map { record ->
            var next = record
            // Seen in the collection (or as a tombstone): it landed, and is never written again once gone.
            if (!next.landed && registers[next.item] != null) next = next.land()
            val partner = if (next.pinned) null else partnerFor(next.day, visible.values, own)
            if (partner != null) next = next.pin(partner.id, partner.value.commitment)
            if (next !== record) changed = true
            next
        }
        val writes = updated.mapNotNull { write(it, registers[it.item], today) }
        // Only this phone's own registers: expired records' items, and anything this phone wrote that is expired.
        val removals = (
            expired.map { it.item }.filter { registers[it] is Register.Present } +
                visible.values.filter { !it.byPartner && it.id !in own && DailyCalendar.expired(it.value.day, today) }
                    .map { it.id }
            ).distinct()
        return DailyPlan(updated, changed, writes, removals, views(visible, updated, own, today, pick))
    }

    /**
     * The items this evaluation counts, by identifier: the list and the present looked-up registers, without partner
     * registers outside [DailyCalendar.kept] (a partner date far ahead or long past is never pinned nor shown).
     */
    private fun counted(
        items: List<DailyItem>,
        registers: Map<MessageId, Register>,
        own: Set<MessageId>,
        today: Int,
    ): Map<MessageId, DailyItem> {
        val all = LinkedHashMap<MessageId, DailyItem>()
        items.forEach { all[it.id] = it }
        registers.forEach { (id, register) ->
            when (register) {
                is Register.Present -> all[id] = register.item
                Register.Removed -> all.remove(id)
            }
        }
        all.values.removeAll { it.byPartner && it.id !in own && !DailyCalendar.kept(it.value.day, today) }
        return all
    }

    private fun write(record: DailyRecord, register: Register?, today: Int): DailyWrite? {
        val commitment = commitmentOf(record)
        val reveal = DailyValue.Reveal(record.day, record.question, commitment, record.nonce, record.answer)
        val commit = DailyValue.Commit(record.day, record.question, commitment)
        return when (register) {
            // Never seen here: a commit that did not land, written again (revealed only if pinned) once, for a recent
            // day. A landed register that is gone was removed on purpose and is never re-added.
            null -> if (!record.landed && record.day >= today - RECENT_DAYS) {
                DailyWrite(record.item, if (record.pinned) reveal else commit, add = true)
            } else {
                null
            }
            Register.Removed -> null
            is Register.Present -> when {
                // The partner wrote into this phone's register: leave it, never reveal into it.
                register.item.byPartner -> null
                record.pinned && register.item.value is DailyValue.Commit -> DailyWrite(record.item, reveal, add = true)
                else -> null
            }
        }
    }

    private fun views(
        items: Map<MessageId, DailyItem>,
        records: List<DailyRecord>,
        own: Set<MessageId>,
        today: Int,
        pick: (Int) -> Int,
    ): List<DayView> {
        val recordByDay = records.associateBy { it.day }
        val lost = items.values.filter { !it.byPartner && it.id !in own }.groupBy { it.value.day }
        // Today is always present, so the card has a question even before anyone answers.
        val days = (recordByDay.keys + items.values.map { it.value.day } + today)
            .filter { DailyCalendar.kept(it, today) }
        return days.distinct().sortedDescending().map { day ->
            val record = recordByDay[day]
            val partner = record?.partnerItem?.let { id -> items[id]?.takeIf { it.byPartner } }
                ?: partnerFor(day, items.values, own)
            if (record != null) {
                DayView(day, record.question, Mine.Answered(record.answer), theirs(record, partner), record.opened)
            } else {
                val mine = lost[day]?.minByOrNull { it.id }
                val text = (mine?.value as? DailyValue.Reveal)?.answer
                val theirs = when {
                    partner == null -> Theirs.None
                    // Without this phone's own opening and pin nothing can be checked: fail closed, and say why.
                    mine != null && partner.value is DailyValue.Reveal -> Theirs.Uncheckable
                    else -> Theirs.Answered
                }
                DayView(day, pick(day), if (mine == null) Mine.None else Mine.Lost(text), theirs, opened = mine != null)
            }
        }
    }
    private fun theirs(record: DailyRecord, partner: DailyItem?): Theirs {
        val pin = record.partnerCommitment
        val value = partner?.value
        return when {
            partner == null || value == null -> if (record.pinned) Theirs.Answered else Theirs.None
            pin == null -> Theirs.Answered
            !value.commitment.contentEquals(pin) || value.day != record.day -> Theirs.Unverified
            value is DailyValue.Commit -> Theirs.Answered
            value is DailyValue.Reveal -> verified(record.day, partner.id, value, pin)
            else -> Theirs.Unverified
        }
    }

    private fun verified(day: Int, author: MessageId, value: DailyValue.Reveal, pin: ByteArray): Theirs {
        val secret = StrictUtf8.encode(value.answer) ?: return Theirs.Unverified
        val ok = CommitReveal.verify(pin, context(day, value.question, author), value.nonce, secret)
        return if (ok) Theirs.Revealed(value.answer, value.question) else Theirs.Unverified
    }
}
