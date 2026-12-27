package nook.feature.chat.pins

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.chat.MessageId
import nook.core.protocol.shared.CollectionId
import nook.core.protocol.shared.OpKind
import nook.core.shared.SharedSet
import nook.core.shared.ValueCodec
import nook.core.storage.db.MessageKind
import nook.core.storage.db.RestoreKeys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Chat pins between two phones over core:shared (ADR-108): what travels (the message identifier and a time, never the
 * message), the bound, deletions, an older partner, and convergence over random interleavings of pins and unpins made
 * apart, with duplicated and reordered messages.
 */
class PinSyncTest {
    private fun TestScope.phones(seed: Long, bWithPins: Boolean = true): Triple<PinPhone, PinPhone, PinWire> {
        val a = PinPhone(rank = 0, test = this, seed = seed)
        val b = PinPhone(rank = 1, test = this, seed = seed + 1, withPins = bWithPins)
        return Triple(a, b, PinWire(a, b, Random(seed)))
    }

    /** A message both phones hold, as chat would have stored it. */
    private fun both(a: PinPhone, b: PinPhone, id: String, body: String = "hello", mine: Boolean = true) {
        a.marks.put(marked(id, body = body, mine = mine))
        b.marks.put(marked(id, body = body, mine = !mine))
    }

    private fun Outcome<*>.code(): ErrorCode? = (this as? Outcome.Failure)?.error?.code

    @Test
    fun `a pin reaches the partner, who sees it as the partner's`() = runTest {
        val (a, b, wire) = phones(SEED)
        val id = messageId(Random(1))
        both(a, b, id)
        wire.connect()
        assertTrue(a.pins.pin(id).isSuccess)
        settle()
        assertEquals(listOf(id), b.pinnedIds())
        assertTrue(b.listing().shown.single().byPartner)
        assertFalse(a.listing().shown.single().byPartner)
        assertEquals(listOf(id), b.listing().partnerPins)
        assertTrue(wire.aborts.isEmpty())
    }

    @Test
    fun `the payload carries the message identifier and a time, never the message`() = runTest {
        val (a, b, wire) = phones(SEED)
        val random = Random(2)
        val secret = "meet me at the old bridge at nine"
        val ids = List(5) { messageId(random) }
        ids.forEach { both(a, b, it, body = secret) }
        wire.connect()
        ids.forEach { assertTrue(a.pins.pin(it).isSuccess) }
        a.pins.unpin(ids[0])
        settle()
        val needle = secret.toByteArray(Charsets.UTF_8)
        assertTrue(wire.sent.isNotEmpty())
        wire.sent.forEach { payload -> assertFalse("message text on the wire", payload.contains(needle)) }
        val pinOps = wire.ops().filter { it.collection == PinCollections.pins }.flatMap { it.ops }
        assertTrue(pinOps.isNotEmpty())
        pinOps.forEach { op ->
            // The item is the message's own identifier; a value is exactly the 9-byte pin time.
            assertTrue(MessageId.fromBytes(op.item)!!.text in ids)
            when (op.kind) {
                OpKind.SetValue -> assertEquals(PinCodec.SIZE, op.value!!.size)
                OpKind.Add -> assertEquals(PinCollections.ITEM_PIN, op.itemType)
                OpKind.Remove -> Unit
                OpKind.SetPosition -> error("pins have no position")
            }
        }
    }

    @Test
    fun `at most twenty pins, and a refusal changes nothing`() = runTest {
        val (a, b, wire) = phones(SEED)
        val random = Random(3)
        val ids = List(PinLimits.MAX_PINS + 1) { messageId(random) }
        ids.forEach { both(a, b, it) }
        wire.connect()
        ids.take(PinLimits.MAX_PINS).forEach { assertTrue(a.pins.pin(it).isSuccess) }
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, a.pins.pin(ids.last()).code())
        settle()
        // The partner counts the same pins: its own pin is refused too.
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, b.pins.pin(ids.last()).code())
        // Pinning what is pinned already is no new pin.
        assertTrue(a.pins.pin(ids.first()).isSuccess)
        assertEquals(PinLimits.MAX_PINS, a.listing().shown.size)
        // Unpinning one makes room.
        assertTrue(b.pins.unpin(ids.first()).isSuccess)
        settle()
        assertTrue(a.pins.pin(ids.last()).isSuccess)
        settle()
        assertEquals(a.pinnedIds(), b.pinnedIds())
    }

    @Test
    fun `pins made apart beyond the bound show the same newest twenty on both phones`() = runTest {
        val (a, b, wire) = phones(SEED)
        val random = Random(4)
        val forA = List(PinLimits.MAX_PINS) { messageId(random) }
        val forB = List(PinLimits.MAX_PINS) { messageId(random) }
        (forA + forB).forEach { both(a, b, it) }
        forA.forEach { assertTrue(a.pins.pin(it).isSuccess) }
        settle()
        forB.forEach { assertTrue(b.pins.pin(it).isSuccess) }
        wire.connect()
        settle()
        assertEquals(PinLimits.MAX_PINS, a.listing().shown.size)
        assertEquals(a.pinnedIds(), b.pinnedIds())
        assertEquals(2 * PinLimits.MAX_PINS, a.listing().present)
        val extra = messageId(random)
        both(a, b, extra)
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, a.pins.pin(extra).code())
        // The newest pins are B's: they were made later.
        assertEquals(forB.toSet(), a.pinnedIds().toSet())
    }

    @Test
    fun `a pin concurrent with an unpin of the same message keeps the pin`() = runTest {
        val (a, b, wire) = phones(SEED)
        val id = messageId(Random(5))
        both(a, b, id)
        wire.connect()
        a.pins.pin(id)
        settle()
        wire.disconnect()
        b.pins.unpin(id)
        settle()
        a.pins.unpin(id)
        a.pins.pin(id)
        wire.connect()
        settle()
        assertEquals(listOf(id), a.pinnedIds())
        assertEquals(listOf(id), b.pinnedIds())
    }

    @Test
    fun `a message deleted for both is unpinned on both phones`() = runTest {
        val (a, b, wire) = phones(SEED)
        val random = Random(6)
        val kept = messageId(random)
        val deleted = messageId(random)
        both(a, b, kept)
        both(a, b, deleted)
        wire.connect()
        a.pins.pin(kept)
        a.pins.pin(deleted)
        settle()
        // Each phone unpins when it sees the deletion (the chat engine's callback); removing twice is harmless.
        wire.disconnect()
        a.marks.delete(deleted)
        b.marks.delete(deleted)
        assertTrue(a.pins.unpinAll(listOf(deleted)).isSuccess)
        assertTrue(b.pins.unpinAll(listOf(deleted)).isSuccess)
        wire.connect()
        settle()
        assertEquals(listOf(kept), a.pinnedIds())
        assertEquals(listOf(kept), b.pinnedIds())
    }

    @Test
    fun `the keeper unpins a pin that met a deletion while apart, and announces the partner's pins`() = runTest {
        val (a, b, wire) = phones(SEED)
        val random = Random(7)
        val id = messageId(random)
        val other = messageId(random)
        both(a, b, id)
        both(a, b, other)
        val announced = mutableListOf<List<String>>()
        backgroundScope.launch { PinKeeper(b.pins, b.marks) { announced += it }.run() }
        backgroundScope.launch { PinKeeper(a.pins, a.marks) { }.run() }
        // B deleted the message while apart; A pinned it meanwhile.
        b.marks.delete(id)
        a.pins.pin(id)
        a.pins.pin(other)
        settle()
        wire.connect()
        settle()
        settle()
        assertEquals(listOf(other), b.pinnedIds())
        assertEquals(listOf(other), a.pinnedIds())
        assertTrue(announced.flatten().contains(other))
    }

    @Test
    fun `only messages of the chat can be pinned`() = runTest {
        val (a, _, _) = phones(SEED)
        val random = Random(8)
        val line = messageId(random)
        val gone = messageId(random)
        val imported = messageId(random)
        a.marks.put(marked(line, kind = MessageKind.System))
        a.marks.put(marked(gone, deleted = true))
        a.marks.put(marked(imported, archived = true))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, a.pins.pin(line).code())
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, a.pins.pin(gone).code())
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, a.pins.pin(imported).code())
        // Anything not in the chat's own table (Intimacy Mode keeps its content elsewhere) is not found.
        assertEquals(ErrorCode.STORAGE_NOT_FOUND, a.pins.pin(messageId(random)).code())
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, a.pins.pin("not an id").code())
        a.marks.locked = true
        assertEquals(ErrorCode.STORAGE_LOCKED, a.pins.pin(line).code())
        assertTrue(a.listing().shown.isEmpty())
    }

    @Test
    fun `an earlier pairing's message can never be pinned, and nothing about it is sent`() = runTest {
        // Security review H1: its identifier carries the time it was written (as replies, ChatEngine.replyOf).
        val (a, b, wire) = phones(SEED)
        val random = Random(12)
        val earlier = messageId(random)
        val imported = messageId(random)
        a.marks.put(marked(earlier, thisPairing = false))
        b.marks.put(marked(earlier, thisPairing = false, mine = false))
        a.marks.put(marked(imported, archived = true, thisPairing = false))
        wire.connect()
        settle()
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, a.pins.pin(earlier).code())
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, a.pins.pin(imported).code())
        settle()
        assertTrue(a.listing().shown.isEmpty())
        assertTrue(b.listing().shown.isEmpty())
        assertTrue("no pin operation left the phone", wire.ops().none { it.collection == PinCollections.pins })
        val needles = listOf(earlier, imported).map { MessageId.parse(it)!!.bytes }
        wire.sent.forEach { payload -> needles.forEach { assertFalse(payload.contains(it)) } }
    }

    @Test
    fun `a partner pin naming a message not held in this pairing is ignored until it is`() = runTest {
        val (a, b, wire) = phones(SEED)
        val random = Random(13)
        // The same two phones paired again: B keeps this message from their earlier pairing.
        val earlier = messageId(random)
        a.marks.put(marked(earlier))
        b.marks.put(marked(earlier, thisPairing = false, mine = false))
        // A message A holds that has not reached B yet.
        val late = messageId(random)
        a.marks.put(marked(late))
        val announced = mutableListOf<List<String>>()
        backgroundScope.launch { PinKeeper(b.pins, b.marks) { announced += it }.run() }
        wire.connect()
        assertTrue(a.pins.pin(earlier).isSuccess)
        assertTrue(a.pins.pin(late).isSuccess)
        settle()
        assertEquals("the pins are present", 2, b.listing().present)
        assertTrue(ChatMarksViewModel.pinnedRows(b.pins.listing, b.marks).first().isEmpty())
        assertTrue("no line for either", announced.flatten().isEmpty())
        // The late message arrives: its pin shows and is announced; the earlier pairing's never is.
        b.marks.put(marked(late, mine = false))
        settle()
        assertEquals(listOf(late), ChatMarksViewModel.pinnedRows(b.pins.listing, b.marks).first().map { it.messageId })
        assertEquals(setOf(late), announced.flatten().toSet())
    }

    @Test
    fun `pinning what is pinned already writes nothing and says so`() = runTest {
        // Review L3: the caller writes "You pinned a message" only for a pin it wrote.
        val (a, b, wire) = phones(SEED)
        val id = messageId(Random(14))
        both(a, b, id)
        wire.connect()
        assertEquals(true, (a.pins.pin(id) as Outcome.Success).value)
        settle()
        val ops = a.store.allOps(PinCollections.pins.text).size
        assertEquals(false, (a.pins.pin(id) as Outcome.Success).value)
        assertEquals("the partner pinned it a moment ago", false, (b.pins.pin(id) as Outcome.Success).value)
        assertEquals(ops, a.store.allOps(PinCollections.pins.text).size)
    }

    @Test
    fun `a pin the disappearing sweep noted waits out a lock, then goes on both phones`() = runTest {
        // Review L1: the unpin right after the sweep was lost; the note survives and the keeper drains it.
        val (a, b, wire) = phones(SEED)
        val random = Random(15)
        val gone = messageId(random)
        val kept = messageId(random)
        both(a, b, gone)
        both(a, b, kept)
        wire.connect()
        assertTrue(a.pins.pin(gone).isSuccess)
        assertTrue(a.pins.pin(kept).isSuccess)
        settle()
        a.marks.remove(gone)
        a.marks.locked = true
        a.marks.forgetRecord.value = PinForget.add(null, gone)
        backgroundScope.launch { PinKeeper(a.pins, a.marks) { }.run() }
        settle()
        assertEquals("locked: nothing drained yet", listOf(gone), PinForget.decode(a.marks.forgetRecord.value))
        a.marks.locked = false
        a.marks.forgetRecord.value = a.marks.forgetRecord.value + "," // An unlock re-reads the record.
        settle()
        assertEquals(null, a.marks.forgetRecord.value)
        assertEquals(listOf(kept), a.pinnedIds())
        assertEquals(listOf(kept), b.pinnedIds())
    }

    @Test
    fun `the gone reports go through one bounded queue and take pins and stars`() = runTest {
        val (a, _, _) = phones(SEED)
        val random = Random(16)
        val ids = List(3) { messageId(random) }
        ids.forEach { a.marks.put(marked(it)) }
        ids.forEach { assertTrue(a.pins.pin(it).isSuccess) }
        val stars = StarStore(a.marks) { 1 }
        ids.forEach { assertTrue(stars.star(it).isSuccess) }
        val forget = ChatMarkHooks(a.pins, a.marks, stars).forgetter(backgroundScope)
        // Far more reports than the queue holds: the newest are kept, and none blocks the caller.
        repeat(PinLimits.GONE_QUEUE * 4) { forget(listOf(messageId(random))) }
        forget(ids.take(2))
        settle()
        assertEquals(listOf(ids[2]), a.pinnedIds())
        assertEquals(listOf(ids[2]), stars.starred.first().map { it.message.id })
    }

    @Test
    fun `an unpairing between the check and the write leaves nothing for the next partner`() = runTest {
        // Re-review L1: the pin's write re-checks the pairing in its own transaction.
        val (a, _, _) = phones(SEED)
        val random = Random(17)
        val id = messageId(random)
        a.marks.put(marked(id))
        // The check reads the message; then the pairing ends and a new one begins before the write.
        a.marks.afterRead = { a.store.pairing = "the next partner" }
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, a.pins.pin(id).code())
        assertTrue("no operation waits in the log", a.store.allOps(PinCollections.pins.text).isEmpty())
        // No verified partner at all: nothing is written either.
        a.marks.afterRead = {}
        a.store.pairing = null
        assertEquals(ErrorCode.PEER_NO_PARTNER, a.pins.pin(id).code())
        assertEquals(ErrorCode.PEER_NO_PARTNER, a.pins.unpin(id).code())
        assertTrue(a.store.allOps(PinCollections.pins.text).isEmpty())
    }

    @Test
    fun `pins of messages not here neither show nor count toward this phone's bound`() = runTest {
        // Re-review L2: B cannot unpin what it cannot see, so those pins must not block B either.
        val (a, b, wire) = phones(SEED)
        val random = Random(18)
        val notOnB = List(PinLimits.MAX_PINS) { messageId(random) }
        notOnB.forEach { a.marks.put(marked(it)) }
        val bOwn = List(2) { messageId(random, timeMillis = 1_600_000_000_000) }
        bOwn.forEach { both(a, b, it) }
        wire.connect()
        notOnB.forEach { assertTrue(a.pins.pin(it).isSuccess) }
        settle()
        assertEquals(PinLimits.MAX_PINS, b.listing().present)
        assertTrue(ChatMarksViewModel.pinnedRows(b.pins.listing, b.marks).first().isEmpty())
        // B holds none of them: its own pin goes through, and is the one B shows, though A's are newer.
        assertEquals(true, (b.pins.pin(bOwn[0]) as Outcome.Success).value)
        settle()
        val shownOnB = ChatMarksViewModel.pinnedRows(b.pins.listing, b.marks).first().map { it.messageId }
        assertEquals(listOf(bOwn[0]), shownOnB)
        // A holds all of them: its bound counts them, so A is full.
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, a.pins.pin(bOwn[1]).code())
    }

    @Test
    fun `a restore's hold refuses pins and keeps the forget note until it is released`() = runTest {
        // ADR-103: pins are co-edited, so the hold refuses every pin write; the note survives and is drained later.
        val (a, b, wire) = phones(SEED)
        val random = Random(19)
        val gone = messageId(random)
        val other = messageId(random)
        both(a, b, gone)
        both(a, b, other)
        wire.connect()
        assertTrue(a.pins.pin(gone).isSuccess)
        settle()
        wire.disconnect()
        a.store.transaction { it.putSetting(RestoreKeys.SHARED_HOLD, RestoreKeys.HOLD_REQUESTER) }
        assertEquals(ErrorCode.PEER_STATE_DIVERGED, a.pins.pin(other).code())
        a.marks.remove(gone)
        a.marks.forgetRecord.value = PinForget.add(null, gone)
        backgroundScope.launch { PinKeeper(a.pins, a.marks) { }.run() }
        settle()
        settle()
        assertEquals("held: the note stays", listOf(gone), PinForget.decode(a.marks.forgetRecord.value))
        assertEquals(listOf(gone), a.pinnedIds())
        a.store.transaction { it.deleteSetting(RestoreKeys.SHARED_HOLD) }
        a.engine.holdReleased()
        settle()
        assertEquals(null, a.marks.forgetRecord.value)
        assertTrue(a.pinnedIds().isEmpty())
        wire.connect()
        settle()
        assertTrue(b.pinnedIds().isEmpty())
    }

    @Test
    fun `a protected, view-once or disappearing message may be pinned, without its text`() = runTest {
        val (a, _, _) = phones(SEED)
        val random = Random(9)
        val ids = listOf(
            marked(messageId(random), protected = true),
            marked(messageId(random), viewOnce = true, kind = MessageKind.Photo),
            marked(messageId(random), disappears = true),
        )
        ids.forEach { a.marks.put(it) }
        ids.forEach { assertTrue(a.pins.pin(it.id).isSuccess) }
        val rows = ChatMarksViewModel.pinnedRows(a.pins.listing, a.marks).first()
        assertEquals(3, rows.size)
        rows.forEach { assertEquals(MarkPreview.Hidden, it.preview) }
    }

    @Test
    fun `an older partner without pins keeps syncing everything else and never sees a pin`() = runTest {
        val (a, b, wire) = phones(SEED, bWithPins = false)
        val id = messageId(Random(10))
        both(a, b, id)
        val otherA = SharedSet(a.engine, OTHER, 1, TextCodec)
        val otherB = SharedSet(b.engine, OTHER, 1, TextCodec)
        wire.connect()
        assertTrue(a.pins.pin(id).isSuccess)
        assertTrue(otherA.put(MessageId.parse(id)!!, "still syncs").isSuccess)
        settle()
        assertTrue("no session ended", wire.aborts.isEmpty())
        assertEquals(listOf("still syncs"), otherB.members.first().map { it.value })
        assertTrue("no pin operation went to the older phone", b.store.allOps(PinCollections.pins.text).isEmpty())
        assertTrue(wire.ops().none { it.collection == PinCollections.pins })
        // The pin stays on this phone and goes once the partner updates (a new build lists 0x0203).
        assertEquals(listOf(id), a.pinnedIds())
    }

    @Test
    fun `random interleavings of pins and unpins converge, with duplicated and reordered messages`() {
        repeat(HISTORIES) { round ->
            runTest {
                val seed = SEED + round * 13L
                val random = Random(seed)
                val (a, b, wire) = phones(seed)
                val ids = List(MESSAGES) { messageId(random) }
                ids.forEach { both(a, b, it) }
                repeat(STEPS) {
                    when (random.nextInt(10)) {
                        0 -> wire.disconnect()
                        1 -> wire.connect(duplicate = 3, reorder = 3)
                        2 -> settle()
                        3 -> {
                            // A deletion for both: each phone unpins it, at its own time.
                            val id = ids.random(random)
                            listOf(a, b).forEach { it.marks.delete(id) }
                            listOf(a, b).shuffled(random).forEach { it.pins.unpinAll(listOf(id)) }
                        }
                        else -> {
                            val phone = if (random.nextBoolean()) a else b
                            val id = ids.random(random)
                            // Pinning twice in a row is a duplicate of the person's own action.
                            if (random.nextInt(3) == 0) phone.pins.unpin(id) else repeat(2) { phone.pins.pin(id) }
                        }
                    }
                }
                wire.connect()
                settle()
                settle()
                assertEquals("seed $seed", a.pinnedIds(), b.pinnedIds())
                assertEquals("seed $seed", a.listing().present, b.listing().present)
                assertTrue("seed $seed", a.listing().shown.size <= PinLimits.MAX_PINS)
                // No deleted message stays pinned.
                val deleted = a.marks.messages.value.values.filter { it.deleted }.map { it.id }.toSet()
                assertTrue("seed $seed", a.pinnedIds().none { it in deleted })
                assertTrue("seed $seed", wire.aborts.none { it })
            }
        }
    }

    private object TextCodec : ValueCodec<String> {
        override fun encode(value: String): ByteArray = value.toByteArray(Charsets.UTF_8)

        override fun decode(bytes: ByteArray): String = bytes.toString(Charsets.UTF_8)
    }

    private fun ByteArray.contains(needle: ByteArray): Boolean =
        (0..size - needle.size).any { start -> needle.indices.all { this[start + it] == needle[it] } }

    private companion object {
        const val SEED = 108L
        const val HISTORIES = 40
        const val STEPS = 60
        const val MESSAGES = 30
        val OTHER: CollectionId = CollectionId.singleton(OTHER_TYPE.id)
    }
}
