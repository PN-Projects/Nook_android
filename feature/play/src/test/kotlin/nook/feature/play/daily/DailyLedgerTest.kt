package nook.feature.play.daily

import nook.core.games.CommitReveal
import nook.core.protocol.chat.MessageId
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import kotlin.random.Random

/**
 * The commit-reveal rules (ADR-095 items 4 and 5) on one phone, without transport: pin before reveal, reveal only
 * once both have committed, verification against the pin, fail closed on every mismatch, pruning, and the records row.
 */
class DailyLedgerTest {
    private val random = Random(SEED)
    private val mineId = id(1)
    private val theirsId = id(2)

    private fun id(n: Int): MessageId = MessageId.of(n.toLong(), ByteArray(10) { n.toByte() })

    private fun record(answer: String = "Pancakes", day: Int = TODAY) =
        DailyRecord(day, QUESTION, mineId, random.nextBytes(32), answer)

    private fun partnerOpening(answer: String, item: MessageId = theirsId, day: Int = TODAY): DailyValue.Reveal {
        val nonce = random.nextBytes(32)
        val commitment = CommitReveal.commitment(DailyLedger.context(day, QUESTION, item), nonce, answer.toByteArray())
        return DailyValue.Reveal(day, QUESTION, commitment, nonce, answer)
    }

    private fun commitOf(reveal: DailyValue.Reveal) = DailyValue.Commit(reveal.day, reveal.question, reveal.commitment)

    private fun plan(items: List<DailyItem>, records: List<DailyRecord>) =
        DailyLedger.plan(items, records, TODAY) { QUESTION }

    private fun plan(items: List<DailyItem>, records: List<DailyRecord>, registers: Map<MessageId, Register>) =
        DailyLedger.plan(items, records, TODAY, registers) { QUESTION }

    private fun ownCommit(record: DailyRecord) =
        DailyItem(record.item, false, DailyValue.Commit(record.day, QUESTION, DailyLedger.commitmentOf(record)))

    @Test
    fun `nothing is revealed while the partner has not committed`() {
        val mine = record().land()
        val own = DailyItem(mineId, false, DailyValue.Commit(TODAY, QUESTION, DailyLedger.commitmentOf(mine)))
        val plan = plan(listOf(own), listOf(mine))
        assertTrue(plan.writes.isEmpty())
        assertFalse(plan.recordsChanged)
        assertEquals(Stage.Waiting, plan.days.first { it.day == TODAY }.stage)
    }

    @Test
    fun `the partner's commitment is pinned, then this phone reveals`() {
        val mine = record()
        val own = DailyItem(mineId, false, DailyValue.Commit(TODAY, QUESTION, DailyLedger.commitmentOf(mine)))
        val theirs = partnerOpening("Waffles")
        val plan = plan(listOf(own, DailyItem(theirsId, true, commitOf(theirs))), listOf(mine))
        assertTrue(plan.recordsChanged)
        val pinned = plan.records.single()
        assertEquals(theirsId, pinned.partnerItem)
        assertArrayEquals(theirs.commitment, pinned.partnerCommitment)
        val reveal = plan.writes.single().value as DailyValue.Reveal
        assertEquals("Pancakes", reveal.answer)
        assertArrayEquals(mine.nonce, reveal.nonce)
        val context = DailyLedger.context(TODAY, QUESTION, mineId)
        assertTrue(CommitReveal.verify(reveal.commitment, context, reveal.nonce, "Pancakes".toByteArray()))
        assertEquals(Stage.Exchanging, plan.days.first { it.day == TODAY }.stage)
    }

    @Test
    fun `a verified partner reveal is shown after the tap, never before`() {
        val theirs = partnerOpening("Waffles")
        val mine = record().pin(theirsId, theirs.commitment)
        val ownReveal = DailyValue.Reveal(TODAY, QUESTION, DailyLedger.commitmentOf(mine), mine.nonce, mine.answer)
        val items = listOf(DailyItem(mineId, false, ownReveal), DailyItem(theirsId, true, theirs))
        val ready = plan(items, listOf(mine)).days.first { it.day == TODAY }
        assertEquals(Stage.Ready, ready.stage)
        assertEquals(Theirs.Revealed("Waffles", QUESTION), ready.theirs)
        assertEquals(Stage.Open, plan(items, listOf(mine.open())).days.first { it.day == TODAY }.stage)
    }

    @Test
    fun `a reveal that does not open the pinned commitment is never shown`() {
        val honest = partnerOpening("Waffles")
        val mine = record().pin(theirsId, honest.commitment)
        // Same commitment, different answer: the hash does not match.
        val swapped = DailyValue.Reveal(TODAY, QUESTION, honest.commitment, honest.nonce, "Pancakes too")
        assertEquals(Theirs.Unverified, theirsFor(mine, swapped))
        // A fresh, self-consistent commitment that differs from the pin: changed after this phone pinned.
        assertEquals(Theirs.Unverified, theirsFor(mine, partnerOpening("Pancakes too")))
        // The honest opening under another author's item (a copied commitment) does not verify either.
        val copied = partnerOpening("Waffles", item = id(9))
        assertEquals(Theirs.Unverified, theirsFor(record().pin(theirsId, copied.commitment), copied))
        // And the honest one does.
        assertEquals(Theirs.Revealed("Waffles", QUESTION), theirsFor(mine, honest))
    }

    private fun theirsFor(mine: DailyRecord, value: DailyValue): Theirs =
        plan(listOf(DailyItem(theirsId, true, value)), listOf(mine)).days.first { it.day == TODAY }.theirs

    @Test
    fun `an early partner reveal is not shown before this person answers`() {
        val plan = plan(listOf(DailyItem(theirsId, true, partnerOpening("Waffles"))), emptyList())
        val view = plan.days.first { it.day == TODAY }
        assertEquals(Stage.Unanswered, view.stage)
        assertEquals(Theirs.Answered, view.theirs)
        assertTrue(plan.writes.isEmpty())
    }

    @Test
    fun `this phone never reveals into a register the partner wrote`() {
        val theirs = partnerOpening("Waffles")
        val mine = record().pin(theirsId, theirs.commitment)
        val hijacked = DailyItem(mineId, true, DailyValue.Commit(TODAY, QUESTION, ByteArray(32)))
        assertTrue(plan(listOf(hijacked, DailyItem(theirsId, true, theirs)), listOf(mine)).writes.isEmpty())
    }

    @Test
    fun `a missing own register is written again, as a commitment until the partner is pinned`() {
        val mine = record()
        val write = plan(emptyList(), listOf(mine)).writes.single()
        assertTrue(write.add && write.value is DailyValue.Commit)
        assertArrayEquals(DailyLedger.commitmentOf(mine), write.value.commitment)
    }

    @Test
    fun `an old register that went missing is not written again`() {
        val nearlyOld = record(day = TODAY - DailyCalendar.KEEP_DAYS + 1)
        assertTrue(plan(emptyList(), listOf(nearlyOld)).writes.isEmpty())
        assertTrue(plan(emptyList(), listOf(record(day = TODAY - 1))).writes.single().add)
    }

    @Test
    fun `a register that landed and then went missing is never written again`() {
        // Removed on purpose (the partner, or this phone's own expiry): writing it again would start a tug of war.
        val landed = record().land()
        assertTrue(plan(emptyList(), listOf(landed)).writes.isEmpty())
        val tombstone = mapOf(mineId to Register.Removed)
        assertTrue(plan(emptyList(), listOf(record()), tombstone).writes.isEmpty())
        // A tombstone also marks the record landed, so the decision survives the tombstone's collection.
        val marked = plan(emptyList(), listOf(record()), tombstone)
        assertTrue(marked.recordsChanged && marked.records.single().landed)
        assertTrue(plan(emptyList(), marked.records).writes.isEmpty())
    }

    @Test
    fun `a register seen in the collection is marked landed`() {
        val mine = record()
        val plan = plan(listOf(ownCommit(mine)), listOf(mine))
        assertTrue(plan.recordsChanged && plan.records.single().landed)
        assertTrue(plan.writes.isEmpty())
    }

    @Test
    fun `an own register outside the capped list is found by lookup and not written again`() {
        // The latest-items read may not reach it (a partner filling the collection): the lookup decides, not the list.
        val mine = record()
        val plan = plan(emptyList(), listOf(mine), mapOf(mineId to Register.Present(ownCommit(mine))))
        assertTrue(plan.writes.isEmpty() && plan.removals.isEmpty())
        assertEquals(Stage.Waiting, plan.days.first { it.day == TODAY }.stage)
    }

    @Test
    fun `answers older than sixty days are removed with their records, but only this phone's own`() {
        val old = TODAY - DailyCalendar.KEEP_DAYS - 1
        val stale = record(day = old)
        val items = listOf(
            DailyItem(mineId, false, DailyValue.Commit(old, QUESTION, DailyLedger.commitmentOf(stale))),
            DailyItem(theirsId, true, commitOf(partnerOpening("Old", day = old))),
        )
        val plan = plan(items, listOf(stale))
        // The partner's old register is hidden, never removed: a phone with a wrong clock cannot delete live answers.
        assertEquals(listOf(mineId), plan.removals)
        assertTrue(plan.records.isEmpty() && plan.recordsChanged)
        assertTrue(plan.days.none { it.day == old })
    }

    @Test
    fun `a partner register dated far from today is neither pinned nor shown nor removed`() {
        val mine = record()
        val ahead = TODAY + DailyCalendar.AHEAD_DAYS + 1
        val behind = TODAY - DailyCalendar.KEEP_DAYS - 30
        val items = listOf(
            ownCommit(mine),
            DailyItem(theirsId, true, commitOf(partnerOpening("Ahead", day = ahead))),
            DailyItem(id(3), true, commitOf(partnerOpening("Behind", item = id(3), day = behind))),
        )
        val plan = plan(items, listOf(mine))
        assertFalse(plan.records.single().pinned)
        assertTrue(plan.writes.isEmpty() && plan.removals.isEmpty())
        assertTrue(plan.days.none { it.day == ahead || it.day == behind })
        assertEquals(Theirs.None, plan.days.first { it.day == TODAY }.theirs)
    }

    @Test
    fun `of several partner registers for a day only the smallest identifier counts`() {
        val mine = record()
        val first = partnerOpening("First", item = id(3))
        val items = listOf(
            ownCommit(mine),
            DailyItem(id(7), true, commitOf(partnerOpening("Later", item = id(7)))),
            DailyItem(id(3), true, commitOf(first)),
        )
        val pinned = plan(items, listOf(mine)).records.single()
        assertEquals(id(3), pinned.partnerItem)
        assertArrayEquals(first.commitment, pinned.partnerCommitment)
    }

    @Test
    fun `without its own opening a phone cannot check a reveal and fails closed, without blaming the partner`() {
        val ownReveal = DailyValue.Reveal(TODAY, QUESTION, ByteArray(32), ByteArray(32), "Mine")
        val items = listOf(DailyItem(mineId, false, ownReveal), DailyItem(theirsId, true, partnerOpening("Waffles")))
        val view = plan(items, emptyList()).days.first { it.day == TODAY }
        assertEquals(Mine.Lost("Mine"), view.mine)
        // Not Unverified: that would say their answer changed, which this phone cannot know.
        assertEquals(Theirs.Uncheckable, view.theirs)
    }

    @Test
    fun `records round trip through the settings row and broken rows give none`() {
        val theirs = partnerOpening("Waffles")
        val records = listOf(
            record("Two\nlines ☕").pin(theirsId, theirs.commitment).open(),
            record(day = TODAY - 1).land(),
        )
        val decoded = DailyRecordCodec.decode(DailyRecordCodec.encode(records))
        assertEquals(records.size, decoded.size)
        records.sortedByDescending { it.day }.zip(decoded).forEach { (a, b) ->
            assertEquals(a.day, b.day)
            assertEquals(a.answer, b.answer)
            assertEquals(a.item, b.item)
            assertEquals(a.opened, b.opened)
            assertEquals(a.landed, b.landed)
            assertEquals(a.partnerItem, b.partnerItem)
            assertArrayEquals(a.nonce, b.nonce)
        }
        assertTrue(DailyRecordCodec.decode(null).isEmpty())
        assertTrue(DailyRecordCodec.decode("not base64 !").isEmpty())
        val row = DailyRecordCodec.encode(records)
        val bytes = Base64.getDecoder().decode(row)
        for (cut in 0 until bytes.size) {
            assertTrue(DailyRecordCodec.decode(Base64.getEncoder().encodeToString(bytes.copyOf(cut))).isEmpty())
        }
    }

    private companion object {
        const val TODAY = 20_812
        const val QUESTION = 70
        const val SEED = 95
    }
}
