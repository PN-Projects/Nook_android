package nook.core.history

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.protocol.history.RestoreCodec
import nook.core.protocol.history.RestoreMessage
import nook.core.storage.db.ChatSettingKeys
import nook.core.storage.db.Direction
import nook.core.storage.db.MessageEntity
import nook.core.storage.db.MessageKind
import nook.core.storage.db.MessageState
import nook.core.storage.db.RestoreKeys
import nook.core.storage.db.SystemLines
import nook.core.testing.FakeClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Partner-assisted restore between the source and the new phone (HISTORY_AND_RESTORE.md section 3, ADR-072): every
 * restorable message arrives once, turned around, whatever interrupts the transfer; nothing else is ever sent.
 */
@OptIn(ExperimentalCoroutinesApi::class) // advanceTimeBy, runCurrent
class RestoreEngineTest {
    private val now = FakeClock.DEFAULT_START_MILLIS
    private val ids = Ids()

    private class Pair(val source: RestorePhone, val requester: RestorePhone, val wire: RestoreWire)

    /** The source kept the history; the requester joined with its restore code; both recorded that. */
    private fun TestScope.restore(): Pair {
        val source = RestorePhone("s", this, 1)
        val requester = RestorePhone("r", this, 2)
        source.dao.partner = "new"
        requester.dao.partner = "src"
        source.dao.settings[RestoreKeys.SOURCE] = "new"
        requester.dao.settings[RestoreKeys.REQUESTER] = "src"
        return Pair(source, requester, RestoreWire(source, requester))
    }

    private fun TestScope.settle(rounds: Int = 4) = repeat(rounds) {
        advanceTimeBy(SETTLE_MILLIS)
        runCurrent()
    }

    private fun message(
        direction: Direction,
        state: MessageState = MessageState.Delivered,
        kind: MessageKind = MessageKind.Text,
        body: String? = "hello",
        at: Long = now - Random.nextLong(1, 1_000_000_000),
        deleted: Boolean = false,
        viewOnce: Boolean = false,
        disappear: Int? = null,
        attachment: String? = null,
        edited: Long? = null,
    ) = MessageEntity(
        id = ids.at(at),
        direction = direction,
        kind = kind,
        body = body,
        replyTo = null,
        state = state,
        failureCode = null,
        createdAt = at,
        sentAt = null,
        deliveredAt = null,
        readAt = null,
        disappearAfterSeconds = disappear,
        disappearDeadline = null,
        viewOnce = viewOnce,
        viewOnceConsumed = false,
        edited = edited != null,
        deleted = deleted,
        attachmentId = attachment,
        retryCount = 0,
        nextAttemptAt = null,
        editedAt = edited,
    )

    /** A mixed history: restorable text both ways, and every kind of row a restore must leave out. */
    private fun RestorePhone.history(texts: Int): List<MessageEntity> {
        val restorable = List(texts) { i ->
            message(if (i % 3 == 0) Direction.Outgoing else Direction.Incoming, body = "m$i ".repeat(i % 40 + 1))
        }
        val excluded = listOf(
            message(Direction.Outgoing, state = MessageState.Queued),
            message(Direction.Outgoing, state = MessageState.Failed),
            message(Direction.Outgoing, deleted = true),
            message(Direction.Incoming, deleted = true),
            message(Direction.Incoming, viewOnce = true),
            message(Direction.Incoming, disappear = 3600),
            message(Direction.Incoming, kind = MessageKind.Photo, attachment = "a1"),
            message(Direction.Outgoing, kind = MessageKind.System, body = "fixture.line"),
        )
        val earlier = message(Direction.Incoming)
        (restorable + excluded + earlier).forEach(dao::put)
        dao.earlierEpoch += earlier.id
        return restorable
    }

    @Test
    fun `every restorable message arrives once, turned around, and both phones end the restore`() = runTest {
        val phones = restore()
        val expected = phones.source.history(1_000)
        phones.wire.connect()
        settle(rounds = 20)
        val got = phones.requester.dao.messages.values.filter { it.kind == MessageKind.Text }
        assertEquals(expected.map { it.id }.sorted(), got.map { it.id })
        expected.forEach { original ->
            val copy = phones.requester.dao.messages.getValue(original.id)
            assertEquals(original.body, copy.body)
            assertEquals(original.createdAt, copy.createdAt)
            val flipped = if (original.direction == Direction.Outgoing) Direction.Incoming else Direction.Outgoing
            assertEquals(flipped, copy.direction)
            assertFalse(copy.deleted || copy.viewOnce)
        }
        // Both sides ended: state gone, one "History restored" line each, the shared hold untouched.
        assertNull(phones.source.dao.settings[RestoreKeys.SOURCE])
        assertNull(phones.source.dao.settings[RestoreKeys.SOURCE_CURSOR])
        assertNull(phones.requester.dao.settings[RestoreKeys.REQUESTER])
        assertEquals(listOf("fixture.line", SystemLines.RESTORE_DONE), phones.source.lines())
        assertEquals(listOf(SystemLines.RESTORE_DONE), phones.requester.lines())
        assertEquals(RestoreStatus.None, phones.source.engine.status.value)
        assertEquals(RestoreStatus.None, phones.requester.engine.status.value)
        assertTrue(phones.wire.aborts.isEmpty())
        // Newest first: the first page holds the newest messages.
        assertEquals("s:Plan", phones.wire.trace.first())
    }

    @Test
    fun `read states are conservative and own messages keep no edit time`() = runTest {
        val phones = restore()
        val theirsRead = message(Direction.Outgoing, state = MessageState.Read, at = now - 5_000)
        val theirsUnread = message(Direction.Outgoing, state = MessageState.Delivered, at = now - 4_000)
        val mineSeen = message(Direction.Incoming, at = now - 3_000, edited = now - 2_500)
        val mineUnseen = message(Direction.Incoming, at = now - 1_000)
        listOf(theirsRead, theirsUnread, mineSeen, mineUnseen).forEach(phones.source.dao::put)
        // The source's person had seen everything up to mineSeen when the swap reset chat's read position.
        phones.source.dao.settings[RestoreKeys.SOURCE_READ_MARKER] = mineSeen.id
        phones.wire.connect()
        settle()
        val got = phones.requester.dao.messages
        // The requester's own messages: Read when the source's person saw them.
        assertEquals(MessageState.Read, got.getValue(mineSeen.id).state)
        assertEquals(MessageState.Delivered, got.getValue(mineUnseen.id).state)
        assertTrue(got.getValue(mineSeen.id).edited)
        assertNull("own edits are never sent again", got.getValue(mineSeen.id).editedAt)
        // The partner's messages: read on the requester only when the source saw them read.
        assertTrue(got.getValue(theirsRead.id).readAt != null)
        assertNull(got.getValue(theirsUnread.id).readAt)
    }

    @Test
    fun `interrupted at random points ten times, the restore resumes and ends identical`() = runTest {
        val phones = restore()
        val expected = phones.source.history(2_000)
        val random = Random(42)
        var cuts = 0
        phones.wire.after = { _, message ->
            if (message is RestoreMessage.Page && cuts < 10 && random.nextInt(4) == 0) {
                cuts++
                phones.wire.disconnect()
            }
        }
        repeat(30) {
            phones.wire.connect()
            settle()
            phones.wire.disconnect()
        }
        assertEquals(10, cuts)
        val got = phones.requester.dao.messages.values.filter { it.kind == MessageKind.Text }
        assertEquals(expected.map { it.id }.sorted(), got.map { it.id })
        assertEquals(listOf(SystemLines.RESTORE_DONE), phones.requester.lines())
        assertNull(phones.source.dao.settings[RestoreKeys.SOURCE])
    }

    @Test
    fun `a lost answer to Done is answered again in the next session`() = runTest {
        val phones = restore()
        phones.source.history(50)
        phones.wire.lose = { from, message -> from == "r" && message is RestoreMessage.Done }
        phones.wire.connect()
        settle()
        phones.wire.disconnect()
        assertNull(phones.requester.dao.settings[RestoreKeys.REQUESTER])
        assertEquals("new", phones.source.dao.settings[RestoreKeys.SOURCE])
        phones.wire.lose = { _, _ -> false }
        phones.wire.connect()
        settle()
        assertNull(phones.source.dao.settings[RestoreKeys.SOURCE])
        assertEquals(1, phones.requester.lines().size)
        // The source finished, not cancelled: a session with nothing left sends no Plan, only Done.
        assertEquals(listOf("fixture.line", SystemLines.RESTORE_DONE), phones.source.lines())
    }

    @Test
    fun `a page lost within a session is sent again after the Ack watch, without a new session`() = runTest {
        val phones = restore()
        val expected = phones.source.history(1_000)
        var lost = false
        phones.wire.lose = { from, message ->
            (from == "s" && message is RestoreMessage.Page && message.seq == 1L && !lost).also { if (it) lost = true }
        }
        phones.wire.connect()
        settle()
        assertTrue(lost)
        advanceTimeBy(RestoreLimits.ACK_TIMEOUT_MILLIS)
        settle(rounds = 20)
        val got = phones.requester.dao.messages.values.filter { it.kind == MessageKind.Text }
        assertEquals(expected.map { it.id }.sorted(), got.map { it.id })
        assertEquals(listOf("fixture.line", SystemLines.RESTORE_DONE), phones.source.lines())
        assertEquals(listOf(SystemLines.RESTORE_DONE), phones.requester.lines())
        assertEquals(2, phones.wire.trace.count { it == "s:Plan" })
    }

    @Test
    fun `when the restore ends, finished or cancelled, chat sends the changes since the swap again`() = runTest {
        for (cancel in listOf(false, true)) {
            val phones = restore()
            phones.source.history(20)
            phones.source.dao.settings[RestoreKeys.SOURCE_SWAPPED_AT] = "100"
            phones.source.dao.settings[ChatSettingKeys.CHANGES_SENT_AT] = "500"
            phones.wire.connect()
            // Queued after the link, as a tap on "Cancel restore" while both phones are connected.
            if (cancel) phones.source.engine.cancel()
            settle()
            val ended = if (cancel) SystemLines.RESTORE_CANCELLED else SystemLines.RESTORE_DONE
            assertEquals(listOf("fixture.line", ended), phones.source.lines())
            assertEquals("100", phones.source.dao.settings[ChatSettingKeys.CHANGES_SENT_AT])
            assertNull(phones.source.dao.settings[RestoreKeys.SOURCE_SWAPPED_AT])
            // Ended with the link up: chat is asked to send those changes now, not at the next session.
            assertTrue("s" in phones.wire.nudges)
            phones.wire.disconnect()
        }
    }

    @Test
    fun `a resync from chat holds pages until the next round and the restore ends in the same session`() = runTest {
        val phones = restore()
        val expected = phones.source.history(1_000)
        var resynced = false
        phones.wire.after = { from, message ->
            val firstPage = message is RestoreMessage.Page && message.seq == 0L
            if (from == "s" && firstPage && !resynced) {
                resynced = true
                phones.wire.resync(phones.requester)
            }
        }
        phones.wire.connect()
        settle()
        assertTrue(resynced)
        advanceTimeBy(RestoreLimits.ACK_TIMEOUT_MILLIS)
        settle(rounds = 20)
        val got = phones.requester.dao.messages.values.filter { it.kind == MessageKind.Text }
        assertEquals(expected.map { it.id }.sorted(), got.map { it.id })
        assertEquals(listOf(SystemLines.RESTORE_DONE), phones.requester.lines())
        assertEquals(listOf("fixture.line", SystemLines.RESTORE_DONE), phones.source.lines())
        assertEquals(2, phones.wire.trace.count { it == "s:Plan" })
        assertTrue(phones.wire.aborts.isEmpty())
    }

    @Test
    fun `the resync chat asks for when the new ratchet first speaks does not stop the restore`() = runTest {
        val phones = restore()
        val expected = phones.source.history(300)
        phones.wire.connect()
        // The swap gave the pair a new ratchet: its first contact makes chat resync every port on both phones.
        phones.wire.resync(phones.source)
        phones.wire.resync(phones.requester)
        settle(rounds = 20)
        val got = phones.requester.dao.messages.values.filter { it.kind == MessageKind.Text }
        assertEquals(expected.map { it.id }.sorted(), got.map { it.id })
        assertEquals(listOf(SystemLines.RESTORE_DONE), phones.requester.lines())
        assertEquals(listOf("fixture.line", SystemLines.RESTORE_DONE), phones.source.lines())
    }

    @Test
    fun `pages wait while a call is active, count no rounds, and go once it ends`() = runTest {
        val phones = restore()
        val expected = phones.source.history(300)
        phones.source.engine.pause(true)
        phones.wire.connect()
        settle()
        repeat(RestoreLimits.MAX_ROUNDS + 2) {
            advanceTimeBy(RestoreLimits.ACK_TIMEOUT_MILLIS)
            runCurrent()
        }
        assertTrue(phones.wire.trace.none { it.startsWith("s:Page") })
        assertEquals(1, phones.wire.trace.count { it == "s:Plan" })
        phones.source.engine.pause(false)
        settle(rounds = 20)
        val got = phones.requester.dao.messages.values.filter { it.kind == MessageKind.Text }
        assertEquals(expected.map { it.id }.sorted(), got.map { it.id })
        assertEquals(listOf(SystemLines.RESTORE_DONE), phones.requester.lines())
    }

    @Test
    fun `call signals that overtake each other leave the latest state, and Done still passes during a call`() =
        runTest {
            val phones = restore()
            val expected = phones.source.history(30)
            repeat(5) {
                phones.source.engine.pause(true)
                phones.source.engine.pause(false)
            }
            phones.wire.connect()
            settle(rounds = 10)
            val got = phones.requester.dao.messages.values.filter { it.kind == MessageKind.Text }
            assertEquals(expected.map { it.id }.sorted(), got.map { it.id })
            // Everything was acknowledged: a call that starts now still lets the last Done through.
            val again = restore()
            again.source.history(3)
            var paused = false
            again.wire.after = { from, message ->
                if (from == "r" && message is RestoreMessage.Ack && !paused) {
                    paused = true
                    again.source.engine.pause(true)
                }
            }
            again.wire.connect()
            settle(rounds = 10)
            assertEquals(listOf(SystemLines.RESTORE_DONE), again.requester.lines())
            assertEquals(listOf("fixture.line", SystemLines.RESTORE_DONE), again.source.lines())
        }

    @Test
    fun `a cancel on a link opened with the old partner is owed, never sent to that identity`() = runTest {
        val phones = restore()
        phones.source.history(5)
        phones.source.engine.pause(true)
        phones.wire.connect()
        settle()
        phones.source.dao.partner = "someone-else"
        phones.source.dao.settings[RestoreKeys.SOURCE] = "someone-else"
        phones.source.engine.cancel()
        settle()
        assertTrue(phones.wire.trace.none { it == "s:Cancel" })
        assertEquals("1", phones.source.dao.settings[RestoreKeys.CANCEL_OWED])
    }

    @Test
    fun `a cancel made while the phones are apart reaches the other phone in the next session`() = runTest {
        val phones = restore()
        phones.source.history(100)
        phones.source.engine.cancel()
        settle()
        assertEquals("1", phones.source.dao.settings[RestoreKeys.CANCEL_OWED])
        phones.wire.connect()
        settle()
        assertNull(phones.requester.dao.settings[RestoreKeys.REQUESTER])
        assertEquals(listOf(SystemLines.RESTORE_CANCELLED), phones.requester.lines())
        assertNull(phones.source.dao.settings[RestoreKeys.CANCEL_OWED])
        assertTrue(phones.requester.dao.messages.values.none { it.kind == MessageKind.Text })
    }

    @Test
    fun `a link opened with the old identity gets nothing after the swap`() = runTest {
        val phones = restore()
        phones.source.history(100)
        // The session came up with the lost phone just before the swap made "new" the partner.
        phones.source.dao.partner = "old"
        phones.wire.connect()
        runCurrent()
        phones.source.dao.partner = "new"
        settle()
        assertTrue(phones.wire.trace.none { it.startsWith("s:") })
        // The next session belongs to the new phone: the restore runs.
        phones.wire.disconnect()
        phones.wire.connect()
        settle()
        assertEquals(100, phones.requester.dao.messages.values.count { it.kind == MessageKind.Text })
    }

    @Test
    fun `the new phone takes only history older than its pairing`() = runTest {
        val phones = restore()
        val all = phones.source.history(300)
        val pairedAt = now - 500_000_000
        phones.requester.dao.pairedAt = pairedAt
        phones.wire.connect()
        settle(rounds = 10)
        val got = phones.requester.dao.messages.values.filter { it.kind == MessageKind.Text }.map { it.id }
        assertEquals(all.filter { it.createdAt < pairedAt }.map { it.id }.sorted(), got)
        assertTrue(got.size in 1 until all.size)
        assertEquals(listOf(SystemLines.RESTORE_DONE), phones.requester.lines())
    }

    @Test
    fun `cancelling on the new phone ends the restore on both and keeps what arrived`() = runTest {
        val phones = restore()
        phones.source.history(3_000)
        phones.wire.after = { from, message ->
            if (from == "s" && message is RestoreMessage.Page && message.seq == 2L) phones.requester.engine.cancel()
        }
        phones.wire.connect()
        settle()
        assertNull(phones.source.dao.settings[RestoreKeys.SOURCE])
        assertNull(phones.requester.dao.settings[RestoreKeys.REQUESTER])
        assertEquals(listOf("fixture.line", SystemLines.RESTORE_CANCELLED), phones.source.lines())
        assertEquals(listOf(SystemLines.RESTORE_CANCELLED), phones.requester.lines())
        val kept = phones.requester.dao.messages.values.count { it.kind == MessageKind.Text }
        assertTrue(kept in 1 until 3_000)
    }

    @Test
    fun `a stale restore heals itself - pages for a phone without a restore get Cancel`() = runTest {
        val phones = restore()
        phones.source.history(100)
        phones.requester.dao.settings.remove(RestoreKeys.REQUESTER)
        phones.wire.connect()
        settle()
        assertTrue(phones.requester.dao.messages.isEmpty())
        assertNull(phones.source.dao.settings[RestoreKeys.SOURCE])
        assertEquals(listOf("fixture.line", SystemLines.RESTORE_CANCELLED), phones.source.lines())
    }

    @Test
    fun `nothing is sent for a restore approved for someone other than the current partner`() = runTest {
        val phones = restore()
        phones.source.history(100)
        phones.source.dao.partner = "someone else"
        phones.wire.connect()
        settle()
        assertTrue(phones.wire.trace.none { it.startsWith("s:Page") || it.startsWith("s:Plan") })
        assertTrue(phones.requester.dao.messages.isEmpty())
    }

    @Test
    fun `a malformed restore payload ends the session as a security failure`() = runTest {
        val phones = restore()
        phones.wire.connect()
        settle()
        phones.wire.inject(phones.requester, byteArrayOf(0x02, 0x00))
        settle()
        assertEquals(listOf(true), phones.wire.aborts)
    }

    @Test
    fun `pages fill up to the message bound and a maximum text travels alone`() = runTest {
        val phones = restore()
        repeat(5) { phones.source.dao.put(message(Direction.Incoming, body = "x".repeat(RestoreCodec.MAX_BODY_BYTES))) }
        phones.wire.connect()
        settle()
        assertEquals(5, phones.requester.dao.messages.values.count { it.kind == MessageKind.Text })
        assertEquals(5, phones.wire.trace.count { it.startsWith("s:Page") })
    }

    @Test
    fun `a locked store sends nothing and the restore starts once it opens`() = runTest {
        val phones = restore()
        phones.source.history(10)
        phones.source.store.locked = true
        phones.wire.connect()
        settle()
        assertTrue(phones.wire.trace.isEmpty())
        phones.source.store.locked = false
        advanceTimeBy(RestoreLimits.OPEN_RETRY_MILLIS)
        settle()
        assertEquals(10, phones.requester.dao.messages.values.count { it.kind == MessageKind.Text })
    }

    private companion object {
        const val SETTLE_MILLIS = 5_000L
    }
}
