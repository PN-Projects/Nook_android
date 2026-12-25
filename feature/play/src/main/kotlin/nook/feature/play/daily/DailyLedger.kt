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

    /** A reveal that does not open the pinned commitment, or one that cannot be checked: never shown. */
    data object Unverified : Theirs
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
 *    before this phone reveals.
 * 3. This phone reveals ([DailyValue.Reveal]) only once its own commitment is written and the partner's is pinned, so
 *    its answer cannot reach the partner before the partner has committed.
 * 4. A partner reveal is shown only when it opens the pinned commitment ([CommitReveal.verify]); anything else is
 *    [Theirs.Unverified] ("Could not verify") and its text is never shown.
 * 5. Registers dated more than [DailyCalendar.KEEP_DAYS] before today are removed from both phones.
 *
 * The commitment context is `1 (daily question) || day (i32) || question (u16) || the author's item id (16)`, so a
 * commitment cannot be replayed for another day or question, nor copied into the partner's own register.
 *
 * Cost: O(n log n + r) for n items and r records (grouping and sorting), plus one SHA-256 per record and per partner
 * reveal over at most [DailyAnswer.MAX_BYTES] bytes.
 */
object DailyLedger {
    private const val GAME_DAILY: Byte = 1

    /** Own registers found missing are written again only for days this recent (the answer window plus a day). */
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
    fun partnerFor(day: Int, items: List<DailyItem>, own: Set<MessageId>): DailyItem? =
        items.filter { it.byPartner && it.id !in own && it.value.day == day }.minByOrNull { it.id }

    /**
     * Evaluates [items] and [records] at [today]; [pick] gives this phone's question for a day it has no record of.
     */
    fun plan(items: List<DailyItem>, records: List<DailyRecord>, today: Int, pick: (Int) -> Int): DailyPlan {
        val kept = records.filterNot { DailyCalendar.expired(it.day, today) }
        val own = kept.mapTo(HashSet()) { it.item }
        val byId = items.associateBy { it.id }
        var changed = kept.size != records.size
        val pinned = kept.map { record ->
            if (record.pinned) return@map record
            val partner = partnerFor(record.day, items, own) ?: return@map record
            changed = true
            record.pin(partner.id, partner.value.commitment)
        }
        val writes = pinned.mapNotNull { write(it, byId[it.item], today) }
        val removals = items.filter { DailyCalendar.expired(it.value.day, today) }.map { it.id }
        return DailyPlan(pinned, changed, writes, removals, views(items, pinned, own, today, pick))
    }

    private fun write(record: DailyRecord, mine: DailyItem?, today: Int): DailyWrite? {
        val commitment = commitmentOf(record)
        val reveal = DailyValue.Reveal(record.day, record.question, commitment, record.nonce, record.answer)
        val commit = DailyValue.Commit(record.day, record.question, commitment)
        return when {
            // Missing and recent (a commit that did not land): written again, revealed only if pinned. An old day's
            // register gone missing was removed by the partner's expiry, whose date may be ahead: never re-added, so
            // the two phones cannot undo each other's removal.
            mine == null && record.day >= today - RECENT_DAYS ->
                DailyWrite(record.item, if (record.pinned) reveal else commit, add = true)
            mine == null -> null
            // The partner wrote into this phone's register: leave it, never reveal into it.
            mine.byPartner -> null
            record.pinned && mine.value is DailyValue.Commit -> DailyWrite(record.item, reveal, add = true)
            else -> null
        }
    }

    private fun views(
        items: List<DailyItem>,
        records: List<DailyRecord>,
        own: Set<MessageId>,
        today: Int,
        pick: (Int) -> Int,
    ): List<DayView> {
        val recordByDay = records.associateBy { it.day }
        val lost = items.filter { !it.byPartner && it.id !in own }.groupBy { it.value.day }
        // Today is always present, so the card has a question even before anyone answers.
        val days = (recordByDay.keys + items.map { it.value.day } + today).filter { DailyCalendar.kept(it, today) }
        return days.distinct().sortedDescending().map { day ->
            val record = recordByDay[day]
            val partner = record?.partnerItem?.let { id -> items.firstOrNull { it.id == id && it.byPartner } }
                ?: partnerFor(day, items, own)
            if (record != null) {
                DayView(day, record.question, Mine.Answered(record.answer), theirs(record, partner), record.opened)
            } else {
                val mine = lost[day]?.minByOrNull { it.id }
                val text = (mine?.value as? DailyValue.Reveal)?.answer
                val theirs = when {
                    partner == null -> Theirs.None
                    // Without this phone's own opening and pin nothing can be checked: fail closed.
                    mine != null && partner.value is DailyValue.Reveal -> Theirs.Unverified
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
