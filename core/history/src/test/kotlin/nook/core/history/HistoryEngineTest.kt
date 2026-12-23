package nook.core.history

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.protocol.history.DayRange
import nook.core.protocol.history.HistoryCodec
import nook.core.protocol.history.HistoryMessage
import nook.core.storage.db.Direction
import nook.core.storage.db.MessageKind
import nook.core.storage.db.MessageState
import nook.core.testing.FakeClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * History checks between two phones (HISTORY_AND_RESTORE.md section 2.3, ADR-071): digests narrow differences down to
 * days, and each phone repairs only its own side, never resurrecting a deletion or sending the partner's messages back.
 */
@OptIn(ExperimentalCoroutinesApi::class) // advanceTimeBy, runCurrent
class HistoryEngineTest {
    private val now = FakeClock.DEFAULT_START_MILLIS
    private val day = HistoryDays.DAY_MILLIS
    private val paired = now - 400 * day
    private val ids = Ids()

    private class Phones(val a: HistoryPhone, val b: HistoryPhone, val wire: HistoryWire)

    private fun TestScope.phones(sinceA: Long = paired, sinceB: Long = paired + 1_000): Phones {
        val a = HistoryPhone("a", 0, this, sinceA, 1)
        val b = HistoryPhone("b", 1, this, sinceB, 2)
        return Phones(a, b, HistoryWire(a, b))
    }

    /** A message [writer] sent and [reader] stored: Delivered on both sides. */
    private fun mirror(writer: HistoryPhone, reader: HistoryPhone, at: Long, kind: MessageKind = MessageKind.Text) =
        ids.at(at).also { id ->
            writer.dao.put(FakeMessage(id, Direction.Outgoing, MessageState.Delivered, kind))
            reader.dao.put(FakeMessage(id, Direction.Incoming, MessageState.Delivered, kind))
        }

    private fun TestScope.check(pair: Phones) {
        pair.wire.connect()
        settle()
        pair.wire.disconnect()
        settle()
    }

    private fun Phones.history(count: Int, random: Random = Random(5)): List<String> = List(count) {
        val at = now - random.nextLong(day, 300 * day)
        if (random.nextBoolean()) mirror(a, b, at) else mirror(b, a, at)
    }

    @Test
    fun `equal histories end after one digest`() = runTest {
        val pair = phones()
        pair.history(500)
        check(pair)
        assertEquals(listOf("a:Start", "b:Digest1"), pair.wire.trace)
        assertEquals(listOf(0, 0), pair.wire.outboxChanges.toList())
    }

    @Test
    fun `an own message the partner lost goes back in the outbox, in few messages`() = runTest {
        val pair = phones()
        pair.history(2_000)
        val lost = mirror(pair.a, pair.b, now - 123 * day)
        pair.b.dao.remove(lost)
        check(pair)
        // Missing once: only remembered, since it might have been crossing the link.
        assertEquals(MessageState.Delivered, pair.a.dao.messages.getValue(lost).state)
        val before = pair.wire.sent.sum()
        check(pair)
        assertEquals(MessageState.Queued, pair.a.dao.messages.getValue(lost).state)
        assertEquals(1, pair.wire.outboxChanges[0])
        assertEquals(0, pair.wire.outboxChanges[1])
        // The outbox is read again from the lost message on, not from its beginning.
        assertEquals(listOf(HistoryDays.justBefore(lost)), pair.wire.rewinds)
        // Four rounds of 16-way splits down to one day, then the day's pages: never the whole history.
        assertTrue("${pair.wire.trace}", pair.wire.sent.sum() - before <= 16)
        assertTrue(pair.a.dao.messages.values.count { it.state == MessageState.Queued } == 1)
    }

    @Test
    fun `an own message the partner holds without a receipt becomes delivered`() = runTest {
        val pair = phones()
        pair.history(100)
        val held = ids.at(now - 50 * day)
        pair.a.dao.put(FakeMessage(held, Direction.Outgoing, MessageState.Sent))
        pair.b.dao.put(FakeMessage(held, Direction.Incoming, MessageState.Delivered))
        check(pair)
        assertEquals(MessageState.Delivered, pair.a.dao.messages.getValue(held).state)
        assertEquals(listOf(0, 0), pair.wire.outboxChanges.toList())
    }

    @Test
    fun `a message the partner deleted is held there, so it is never sent again`() = runTest {
        val pair = phones()
        pair.history(100)
        val photo = mirror(pair.a, pair.b, now - 20 * day, MessageKind.Photo)
        pair.a.dao.messages[photo] = pair.a.dao.messages.getValue(photo).copy(attachmentId = "att")
        pair.a.dao.attachments["att"] = FakeAttachment("att", MessageKind.Photo, "vault-1")
        // B deletes A's photo for itself: a tombstone, never a loss.
        pair.b.dao.put(pair.b.dao.messages.getValue(photo).copy(deleted = true))
        repeat(3) { check(pair) }
        assertEquals(MessageState.Delivered, pair.a.dao.messages.getValue(photo).state)
        assertNull(pair.a.dao.attachments.getValue("att").key)
        assertEquals(List(3) { listOf("a:Start", "b:Digest1") }.flatten(), pair.wire.trace)
    }

    @Test
    fun `a deletion is never undone`() = runTest {
        val pair = phones()
        pair.history(100)
        val gone = mirror(pair.a, pair.b, now - 30 * day)
        pair.a.dao.put(pair.a.dao.messages.getValue(gone).copy(deleted = true))
        pair.b.dao.remove(gone)
        repeat(2) { check(pair) }
        val kept = pair.a.dao.messages.getValue(gone)
        assertTrue(kept.deleted)
        assertEquals(MessageState.Delivered, kept.state)
        assertEquals(listOf(0, 0), pair.wire.outboxChanges.toList())
    }

    @Test
    fun `messages of an earlier pairing are never compared or sent`() = runTest {
        val pair = phones()
        pair.history(50)
        // Kept from a pairing that ended (epoch 0), with an identifier time inside this pairing's coverage, as a
        // clock that ran ahead would leave it.
        pair.a.dao.epoch = 1
        pair.b.dao.epoch = 1
        val current = pair.history(50, Random(9))
        val old = ids.at(now - 3 * day)
        pair.a.dao.put(FakeMessage(old, Direction.Outgoing, MessageState.Delivered, epoch = 0))
        repeat(2) { check(pair) }
        assertEquals(MessageState.Delivered, pair.a.dao.messages.getValue(old).state)
        assertEquals(List(2) { listOf("a:Start", "b:Digest1") }.flatten(), pair.wire.trace)
        assertEquals(50, current.size)
    }

    @Test
    fun `view-once, disappearing and system items are never compared`() = runTest {
        val pair = phones()
        pair.history(50)
        val at = now - 10 * day
        pair.a.dao.put(FakeMessage(ids.at(at), Direction.Outgoing, MessageState.Delivered, viewOnce = true))
        pair.a.dao.put(
            FakeMessage(ids.at(at), Direction.Outgoing, MessageState.Delivered, disappearAfterSeconds = 60),
        )
        pair.a.dao.put(FakeMessage(ids.at(at), Direction.Outgoing, MessageState.Delivered, MessageKind.System))
        check(pair)
        assertEquals(listOf("a:Start", "b:Digest1"), pair.wire.trace)
    }

    @Test
    fun `an attachment goes again under a fresh key, but only while its file is here`() = runTest {
        val pair = phones()
        pair.history(50)
        val photo = mirror(pair.a, pair.b, now - 40 * day, MessageKind.Photo)
        val shredded = mirror(pair.a, pair.b, now - 40 * day, MessageKind.Photo)
        val sticker = mirror(pair.a, pair.b, now - 40 * day, MessageKind.Sticker)
        val collected = mirror(pair.a, pair.b, now - 40 * day, MessageKind.Sticker)
        listOf(photo to "vault-1", shredded to null, sticker to "library-1", collected to null).forEach { (id, file) ->
            val kind = pair.a.dao.messages.getValue(id).kind
            pair.a.dao.messages[id] = pair.a.dao.messages.getValue(id).copy(attachmentId = "att-$id")
            pair.a.dao.attachments["att-$id"] = FakeAttachment("att-$id", kind, file)
            pair.b.dao.remove(id)
        }
        repeat(2) { check(pair) }
        assertEquals(MessageState.Queued, pair.a.dao.messages.getValue(photo).state)
        assertEquals(32, pair.a.dao.attachments.getValue("att-$photo").key?.size)
        assertEquals(MessageState.Queued, pair.a.dao.messages.getValue(sticker).state)
        // Its file was shredded, or the library collected the sticker: offering it again would only fail.
        assertEquals(MessageState.Delivered, pair.a.dao.messages.getValue(shredded).state)
        assertNull(pair.a.dao.attachments.getValue("att-$shredded").key)
        assertEquals(MessageState.Delivered, pair.a.dao.messages.getValue(collected).state)
    }

    @Test
    fun `the partner's own lost message is never sent back by this phone`() = runTest {
        val pair = phones()
        pair.history(100)
        val theirs = mirror(pair.b, pair.a, now - 60 * day)
        pair.b.dao.remove(theirs)
        repeat(2) { check(pair) }
        assertEquals(MessageState.Delivered, pair.a.dao.messages.getValue(theirs).state)
        assertEquals(listOf(0, 0), pair.wire.outboxChanges.toList())
    }

    @Test
    fun `a message too fresh to judge is left alone`() = runTest {
        val pair = phones()
        val fresh = mirror(pair.a, pair.b, now - 30_000)
        pair.b.dao.remove(fresh)
        // Written long ago, but acknowledged only now: its page may have been made before it arrived.
        val late = mirror(pair.a, pair.b, now - 9 * day)
        pair.a.dao.put(pair.a.dao.messages.getValue(late).copy(deliveredAt = now))
        pair.b.dao.remove(late)
        repeat(2) { check(pair) }
        assertEquals(MessageState.Delivered, pair.a.dao.messages.getValue(fresh).state)
        assertEquals(MessageState.Delivered, pair.a.dao.messages.getValue(late).state)
    }

    @Test
    fun `coverage starts at the later pairing time of the two phones`() = runTest {
        val pair = phones(sinceA = paired, sinceB = paired + 200 * day)
        pair.history(50)
        // Before B's pairing: only A has it (an earlier pairing of A's, say). Not compared.
        val earlier = ids.at(paired + 10 * day)
        pair.a.dao.put(FakeMessage(earlier, Direction.Outgoing, MessageState.Delivered))
        repeat(2) { check(pair) }
        assertEquals(MessageState.Delivered, pair.a.dao.messages.getValue(earlier).state)
    }

    @Test
    fun `a second check reads only the days that changed`() = runTest {
        val pair = phones()
        pair.history(3_000)
        check(pair)
        val reads = pair.a.dao.coveredReads + pair.b.dao.coveredReads
        mirror(pair.a, pair.b, now - 2 * day)
        check(pair)
        val again = pair.a.dao.coveredReads + pair.b.dao.coveredReads - reads
        // The partial first day of each phone, plus the one day each phone's new message dirtied.
        assertTrue("$again reads", again <= 4)
        assertEquals(listOf("a:Start", "b:Digest1", "a:Start", "b:Digest1"), pair.wire.trace)
    }

    @Test
    fun `a payload that is not a history message ends the session as a security failure`() = runTest {
        val pair = phones()
        pair.wire.connect()
        settle()
        pair.wire.inject(pair.b, byteArrayOf(9, 9, 9))
        settle()
        assertEquals(listOf(true), pair.wire.aborts)
    }

    @Test
    fun `locked storage checks nothing and repairs nothing`() = runTest {
        val pair = phones()
        val lost = mirror(pair.a, pair.b, now - 5 * day)
        pair.b.dao.remove(lost)
        pair.b.store.locked = true
        check(pair)
        assertEquals(listOf("a:Start"), pair.wire.trace)
        assertEquals(MessageState.Delivered, pair.a.dao.messages.getValue(lost).state)
    }

    @Test
    fun `endless digests from the partner are bounded`() = runTest {
        val pair = phones()
        pair.wire.connect()
        settle()
        val digest = HistoryCodec.encode(
            HistoryMessage.Digest(paired, listOf(DayRange(0, 0, 1, ByteArray(16) { 1 }))),
        )
        repeat(HistoryLimits.MAX_DIGESTS + 50) { pair.wire.inject(pair.b, digest) }
        settle()
        // Day 0 lies before the pairing: nothing is answered, whatever the partner keeps sending.
        assertTrue("${pair.wire.trace}", pair.wire.sent[1] <= 1)
    }

    @Test
    fun `messages out of turn stop the check without repairing anything`() = runTest {
        val pair = phones()
        val lost = mirror(pair.a, pair.b, now - 5 * day)
        pair.b.dao.remove(lost)
        pair.wire.connect()
        settle()
        val sentByB = pair.wire.sent[1]
        // A second Start, and pages B never asked for that would make it look as if A lacked everything.
        pair.wire.inject(pair.b, HistoryCodec.encode(HistoryMessage.Start(paired)))
        val unasked = HistoryMessage.DayItems(paired, HistoryDays.dayOf(now - 5 * day), 0, true, false, emptyList())
        pair.wire.inject(pair.a, HistoryCodec.encode(unasked))
        pair.wire.inject(pair.a, HistoryCodec.encode(unasked))
        settle()
        assertEquals(sentByB, pair.wire.sent[1])
        assertEquals(MessageState.Delivered, pair.a.dao.messages.getValue(lost).state)
        assertEquals(emptyList<Boolean>(), pair.wire.aborts)
    }

    @Test
    fun `a flood of history messages stops the check but never ends the chat session`() = runTest {
        val pair = phones()
        pair.wire.connect()
        settle()
        val digest = HistoryCodec.encode(
            HistoryMessage.Digest(paired + 1_000, listOf(DayRange(1, 2, 0, ByteArray(16))))
        )
        repeat(HistoryLimits.INBOX * 3) { assertTrue(pair.wire.inject(pair.a, digest)) }
        settle()
        assertEquals(emptyList<Boolean>(), pair.wire.aborts)
    }

    @Test
    fun `a busy day is compared over several pages`() = runTest {
        val pair = phones()
        pair.history(50)
        val busy = now - 77 * day
        val all = List(HistoryCodec.MAX_PAGE_ITEMS * 2 + 30) { mirror(pair.a, pair.b, busy + it * 1_000L) }
        val lost = all.shuffled(Random(3)).take(4)
        lost.forEach(pair.b.dao::remove)
        repeat(2) { check(pair) }
        val queued = pair.a.dao.messages.values.filter { it.state == MessageState.Queued }.map { it.id }.toSet()
        assertEquals(lost.toSet(), queued)
        assertTrue(pair.wire.trace.toString(), "b:Day?400" in pair.wire.trace)
    }

    @Test
    fun `a page lost in flight drops only its day, and the next sessions repair it`() = runTest {
        val pair = phones()
        pair.history(50)
        val busy = now - 33 * day
        val all = List(HistoryCodec.MAX_PAGE_ITEMS + 20) { mirror(pair.a, pair.b, busy + it * 1_000L) }
        val older = mirror(pair.a, pair.b, now - 200 * day)
        pair.b.dao.remove(all[7])
        pair.b.dao.remove(older)
        // B's first page of the busy day is lost: A sees page 1 first.
        var lost = false
        pair.wire.lose = { from, message ->
            val first = from == "b" && message is HistoryMessage.DayItems && message.page == 0 && message.answer &&
                message.day == HistoryDays.dayOf(busy) && !lost
            first.also { if (it) lost = true }
        }
        repeat(2) { check(pair) }
        // The busy day was dropped in the first check (A freed B's slot with "not compared"); the older day went on.
        assertTrue(pair.wire.trace.toString(), "a:Day-" in pair.wire.trace)
        assertEquals(MessageState.Queued, pair.a.dao.messages.getValue(older).state)
        assertEquals(emptyList<Boolean>(), pair.wire.aborts)
        check(pair)
        assertEquals(MessageState.Queued, pair.a.dao.messages.getValue(all[7]).state)
    }

    @Test
    fun `a day too large to compare is skipped and older days are still repaired`() = runTest {
        val pair = phones()
        val huge = now - 3 * day
        List(HistoryLimits.MAX_DAY_ITEMS + 1) { mirror(pair.a, pair.b, huge + it * 10L) }
            .also { pair.b.dao.remove(it[5]) }
        val older = mirror(pair.a, pair.b, now - 90 * day)
        pair.b.dao.remove(older)
        repeat(2) { check(pair) }
        assertEquals(MessageState.Queued, pair.a.dao.messages.getValue(older).state)
        assertEquals(1, pair.a.dao.messages.values.count { it.state == MessageState.Queued })
        assertEquals(emptyList<Boolean>(), pair.wire.aborts)
    }

    @Test
    fun `a deleted message whose receipt was lost becomes delivered and stays deleted`() = runTest {
        val pair = phones()
        pair.history(30)
        val gone = ids.at(now - 12 * day)
        pair.a.dao.put(FakeMessage(gone, Direction.Outgoing, MessageState.Sent, deleted = true))
        pair.b.dao.put(FakeMessage(gone, Direction.Incoming, MessageState.Delivered, deleted = true))
        check(pair)
        val kept = pair.a.dao.messages.getValue(gone)
        assertEquals(MessageState.Delivered, kept.state)
        assertTrue(kept.deleted)
        pair.wire.trace.clear()
        check(pair)
        assertEquals(listOf("a:Start", "b:Digest1"), pair.wire.trace)
    }

    @Test
    fun `a check chat may have lost messages of is abandoned`() = runTest {
        val pair = phones()
        pair.history(30)
        pair.wire.connect()
        settle()
        val sent = pair.wire.sent.sum()
        pair.wire.resync(pair.b)
        pair.wire.inject(pair.b, HistoryCodec.encode(HistoryMessage.Start(paired)))
        val digest = HistoryMessage.Digest(paired, listOf(DayRange(1, 2, 0, ByteArray(16))))
        pair.wire.inject(pair.b, HistoryCodec.encode(digest))
        settle()
        assertEquals(sent, pair.wire.sent.sum())
        assertEquals(emptyList<Boolean>(), pair.wire.aborts)
    }

    @Test
    fun `a Start the partner dropped is sent again until its digest arrives`() = runTest {
        val pair = phones()
        pair.history(30)
        var dropped = false
        pair.wire.lose = { _, message ->
            (message is HistoryMessage.Start && !dropped).also { if (it) dropped = true }
        }
        pair.wire.connect()
        settle()
        assertEquals(listOf("a:Start"), pair.wire.trace)
        advanceTimeBy(HistoryLimits.OPEN_RETRY_MILLIS)
        settle()
        advanceTimeBy(HistoryLimits.OPEN_RETRY_MILLIS * 3)
        settle()
        assertEquals(listOf("a:Start", "a:Start", "b:Digest1"), pair.wire.trace)
    }

    /**
     * Random histories with losses on both sides: after one check each phone has re-queued exactly its own messages
     * the partner lost; once those arrive, the next check finds nothing to do.
     */
    @Test
    fun `random losses converge after the repaired messages arrive`() = runTest {
        repeat(10) { round ->
            val pair = phones()
            val random = Random(round)
            val all = pair.history(800, random)
            val byA = all.filter { pair.a.dao.messages.getValue(it).direction == Direction.Outgoing }
            val byB = all.filter { pair.b.dao.messages.getValue(it).direction == Direction.Outgoing }
            val lostByB = byA.shuffled(random).take(7)
            val lostByA = byB.shuffled(random).take(5)
            lostByB.forEach(pair.b.dao::remove)
            lostByA.forEach(pair.a.dao::remove)
            repeat(2) { check(pair) }
            assertEquals(emptyList<Boolean>(), pair.wire.aborts)
            val queuedA = pair.a.dao.messages.values.filter { it.state == MessageState.Queued }.map { it.id }.toSet()
            val queuedB = pair.b.dao.messages.values.filter { it.state == MessageState.Queued }.map { it.id }.toSet()
            assertEquals(lostByB.toSet(), queuedA)
            assertEquals(lostByA.toSet(), queuedB)
            // The outbox delivers them: stored on the partner, Delivered on the writer.
            queuedA.forEach { deliver(pair.a, pair.b, it) }
            queuedB.forEach { deliver(pair.b, pair.a, it) }
            pair.wire.trace.clear()
            check(pair)
            assertEquals(listOf("a:Start", "b:Digest1"), pair.wire.trace)
        }
    }

    private fun deliver(writer: HistoryPhone, reader: HistoryPhone, id: String) {
        writer.dao.put(writer.dao.messages.getValue(id).copy(state = MessageState.Delivered))
        reader.dao.put(FakeMessage(id, Direction.Incoming, MessageState.Delivered))
    }
}

/** Runs the engines' background actors: advanceUntilIdle ignores backgroundScope work. */
@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.settle() {
    advanceTimeBy(SETTLE_MILLIS)
    runCurrent()
}

private const val SETTLE_MILLIS = 5_000L
