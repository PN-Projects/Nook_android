package nook.feature.sealed

import nook.core.protocol.chat.MessageId
import nook.core.protocol.sealed.RevealAt
import nook.core.protocol.sealed.SealedLetter
import java.time.ZoneId

/** One letter of the sealed collection as this phone reads it; [received]: written by the partner's phone. */
class Letter(val id: MessageId, val letter: SealedLetter, val received: Boolean) {
    override fun toString(): String = "Letter(received=$received, redacted)"
}

/**
 * A received letter as the screen may show it. [text] is null until the letter is [LetterPhase.Opened]: a sealed or
 * ready envelope never carries its words to the screen. [dueAt]: when it opens on this phone.
 */
class ReceivedLetter(
    val id: MessageId,
    val phase: LetterPhase,
    val dueAt: Long,
    val revealAt: RevealAt,
    val text: String?,
) {
    override fun toString(): String = "ReceivedLetter($phase, redacted)"
}

/**
 * A letter this phone sent; [dueHere]: when it would open in this phone's zone (exact for a moment). [mayBeOpen]: its
 * time may have come somewhere, so the partner may already have read it (also true while this phone's clock is
 * rewound, when the time is not known). The sender's phone never learns whether it was opened.
 */
class SentLetter(
    val id: MessageId,
    val revealAt: RevealAt,
    val dueHere: Long,
    val text: String,
    val mayBeOpen: Boolean,
) {
    override fun toString(): String = "SentLetter(redacted)"
}

/**
 * One evaluation of the letters (ADR-089). [records]: the records to keep; [upcoming]: when the next sealed letters
 * open, soonest first, at most [SealedLedger.MAX_UPCOMING]; [newlyReady]: letters that became ready in this
 * evaluation; [changed]: [records] differ from the ones given.
 */
class LedgerResult(
    val records: Map<MessageId, LetterRecord>,
    val received: List<ReceivedLetter>,
    val sent: List<SentLetter>,
    val upcoming: List<Long>,
    val newlyReady: Int,
    val changed: Boolean,
)

/**
 * The seal and reveal state machine (COUPLE_FEATURES.md C1, ADR-089), pure and deterministic:
 * - a received letter with no record gets one, Sealed, pinned at its opening instant in the current zone;
 * - Sealed becomes Ready when the clock guard allows a time at or after [RevealRule.due] (never while rewound);
 * - Ready becomes Opened only when the person opens it ([open]);
 * - a phase never goes back, so a letter already ready or opened stays so whatever the clock does later;
 * - records of letters no longer in the collection are dropped when [letters] is the whole collection ([complete]),
 *   so records of deleted letters never push out those of letters still present (security review L1).
 *
 * O(n log n) for n letters (the sort) plus O(r) for r records; both are bounded.
 */
object SealedLedger {
    /** Opening instants handed to the alarm at most. */
    const val MAX_UPCOMING = 16

    /**
     * A sent letter counts as possibly read this long before its earliest opening instant: the partner's clock may
     * run ahead within the clock guard's tolerance, and this phone's screen refreshes about once a minute.
     */
    const val MAY_BE_OPEN_MARGIN_MILLIS = 5L * 60 * 1000

    /**
     * [complete]: [letters] is every letter of the collection (fewer than the read limit), so a record whose letter
     * is absent belongs to a deleted letter.
     */
    fun evaluate(
        letters: List<Letter>,
        records: Map<MessageId, LetterRecord>,
        verdict: ClockVerdict,
        zone: ZoneId,
        complete: Boolean = letters.size < SealedCollection.MAX_LETTERS,
    ): LedgerResult {
        val openBy = verdict.openBy
        val kept = HashMap(records)
        val received = ArrayList<ReceivedLetter>()
        val sent = ArrayList<SentLetter>()
        var newlyReady = 0
        var changed = false
        for (item in letters) {
            val at = item.letter.revealAt
            if (!item.received) {
                val mayBeOpen = openBy == null || openBy >= RevealRule.earliest(at) - MAY_BE_OPEN_MARGIN_MILLIS
                sent += SentLetter(item.id, at, RevealRule.instant(at, zone), item.letter.text, mayBeOpen)
                continue
            }
            val before = kept[item.id]
            val record = before ?: LetterRecord(LetterPhase.Sealed, RevealRule.instant(at, zone))
            val due = RevealRule.due(at, zone, record.pinned)
            val now = if (record.phase == LetterPhase.Sealed && openBy != null && openBy >= due) {
                newlyReady++
                record.copy(phase = LetterPhase.Ready)
            } else {
                record
            }
            if (now != before) {
                kept[item.id] = now
                changed = true
            }
            val text = item.letter.text.takeIf { now.phase == LetterPhase.Opened }
            received += ReceivedLetter(item.id, now.phase, due, at, text)
        }
        // After the new records are in, so the bound counts them too.
        if (prune(kept, letters, complete)) changed = true
        received.sortWith(RECEIVED_ORDER)
        sent.sortBy { it.dueHere }
        val upcoming = received.asSequence().filter { it.phase == LetterPhase.Sealed }.map { it.dueAt }
            .take(MAX_UPCOMING).toList()
        return LedgerResult(kept, received, sent, upcoming, newlyReady, changed)
    }

    /**
     * Drops records of letters that are gone. With the whole collection in hand, every absent one goes. Otherwise only
     * when over [LocalStateCodec.MAX_RECORDS], absent ones oldest first, so a present letter's record is never the
     * one pushed out (present ones number at most [SealedCollection.MAX_LETTERS], half the bound). A cut-off read
     * is told by the number of letters decoded, so letters skipped as unreadable could make a read past the limit
     * look whole; honest builds never hold more than the limit (each phone at most half), so only a misbehaving
     * partner could cause that, and then only records of its own letters reset. True when anything was dropped.
     * O(r + n), plus O(r log r) when over the bound.
     */
    private fun prune(kept: HashMap<MessageId, LetterRecord>, letters: List<Letter>, complete: Boolean): Boolean {
        val present = letters.mapTo(HashSet(letters.size * 2)) { it.id }
        if (complete) return kept.keys.retainAll(present)
        if (kept.size <= LocalStateCodec.MAX_RECORDS) return false
        val absent = kept.keys.filter { it !in present }.sorted()
        val excess = kept.size - LocalStateCodec.MAX_RECORDS
        absent.take(excess).forEach(kept::remove)
        return true
    }

    /** The records after the person opened [id]: only a Ready letter opens; anything else leaves them as they are. */
    fun open(records: Map<MessageId, LetterRecord>, id: MessageId): Map<MessageId, LetterRecord>? {
        val record = records[id] ?: return null
        if (record.phase != LetterPhase.Ready) return null
        return records + (id to record.copy(phase = LetterPhase.Opened))
    }

    /** Ready first (soonest first), then sealed (soonest first), then opened (latest first). */
    private val RECEIVED_ORDER = Comparator<ReceivedLetter> { a, b ->
        val byPhase = rank(a.phase).compareTo(rank(b.phase))
        when {
            byPhase != 0 -> byPhase
            a.phase == LetterPhase.Opened -> b.dueAt.compareTo(a.dueAt)
            else -> a.dueAt.compareTo(b.dueAt)
        }.let { if (it != 0) it else a.id.compareTo(b.id) }
    }

    private fun rank(phase: LetterPhase): Int = when (phase) {
        LetterPhase.Ready -> 0
        LetterPhase.Sealed -> 1
        LetterPhase.Opened -> 2
    }
}
