package nook.core.shared

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.chat.MessageId
import nook.core.protocol.shared.CollectionId
import nook.core.storage.db.RestoreKeys
import nook.core.storage.db.SharedAuthor
import nook.core.testing.MemorySharedStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Two phones syncing in process (M5A acceptance): concurrent offline edits converge after reconnect across a chaos
 * matrix of partitions in mid-sync and full channels; sync cost follows the missed operations; compaction keeps
 * state while it deletes operations.
 */
class SharedSyncTest {
    private val list = collection(TestTypes.LIST)
    private val register = collection(TestTypes.REGISTER)
    private val set = collection(TestTypes.SET)
    private val secondList = collection(TestTypes.LIST, instance = 1)
    private val owned = collection(TestTypes.OWNED)
    private val all = listOf(list, register, set, secondList)

    private fun TestScope.phones(seed: Long): Pair<Phone, Phone> =
        Phone("a", rank = 0, test = this, seed = seed) to Phone("b", rank = 1, test = this, seed = seed + 1)

    private fun assertConverged(a: Phone, b: Phone, context: String) {
        for (c in all) assertEquals("$context: ${c.type}", a.state(c), b.state(c))
    }

    @Test
    fun `offline edits on both phones converge after reconnect, through partitions and full channels`() {
        var items = 0
        var crossed = 0
        repeat(SEEDS) { seed ->
            runTest {
                val random = Random(seed)
                val (a, b) = phones(seed.toLong() * 2)
                val wire = TestWire(a, b)
                val editor = Editor(random, all)
                repeat(ROUNDS) {
                    repeat(random.nextInt(EDITS)) { editor.edit(if (random.nextBoolean()) a else b) }
                    // A session that may break part-way and may find the channel full now and then.
                    val cut = if (random.nextInt(3) == 0) 1 + random.nextInt(CUT) else null
                    val busy = if (random.nextInt(3) == 0) 2 + random.nextInt(BUSY) else null
                    wire.connect(cutAfter = cut, busyEvery = busy)
                    // Live edits while connected stream at once.
                    repeat(random.nextInt(3)) { editor.edit(if (random.nextBoolean()) a else b) }
                    settle()
                    wire.disconnect()
                    settle()
                }
                wire.connect()
                settle()
                assertConverged(a, b, "seed $seed")
                assertTrue("no session aborted: ${wire.aborts}", wire.aborts.isEmpty())
                items += all.sumOf { a.state(it).size }
                if (wire.opsSent[0] > 0 && wire.opsSent[1] > 0) crossed++
                // What each phone shows can be rebuilt from what its log still holds (compaction lost nothing).
                for (phone in listOf(a, b)) {
                    for (c in all) assertEquals("rebuild $seed", phone.state(c), rebuild(phone, c))
                }
            }
        }
        // Not vacuous: most runs end with content, and operations crossed in both directions.
        assertTrue("items $items", items > SEEDS)
        assertTrue("crossed $crossed", crossed > SEEDS / 2)
    }

    @Test
    fun `each phone sees who wrote an item's value (ADR-089)`() = runTest {
        val (a, b) = phones(SEED)
        val wire = TestWire(a, b)
        val id = a.engine.newItemId()
        SharedSet(a.engine, set, TestTypes.ENTRY, StringCodec).put(id, "from a")
        wire.connect()
        settle()
        val onA = a.engine.items(set).first().single()
        val onB = b.engine.items(set).first().single()
        assertEquals(false, onA.valueByPartner)
        assertEquals(true, onB.valueByPartner)
        // B rewriting the value makes it B's on both phones.
        SharedSet(b.engine, set, TestTypes.ENTRY, StringCodec).put(id, "from b")
        settle()
        assertEquals(true, a.engine.items(set).first().single().valueByPartner)
        assertEquals(false, b.engine.items(set).first().single().valueByPartner)
    }

    @Test
    fun `lookup tells present, removed and never seen apart, and latest items come newest first`() = runTest {
        val (a, _) = phones(SEED)
        val writer = SharedSet(a.engine, set, TestTypes.ENTRY, StringCodec)
        val kept = a.engine.newItemId()
        val gone = a.engine.newItemId()
        val never = a.engine.newItemId()
        writer.put(kept, "kept")
        writer.put(gone, "gone")
        assertTrue(a.engine.change(set) { remove(gone) }.isSuccess)
        // No link: the tombstone stays until the partner has it.
        val found = (a.engine.lookup(set, listOf(kept, gone, never)) as Outcome.Success).value
        assertEquals("kept", (found[kept] as ItemLookup.Present).item.value?.toString(Charsets.UTF_8))
        assertEquals(ItemLookup.Removed, found[gone])
        assertEquals(null, found[never])
        val tooMany = List(SharedLimits.MAX_LOOKUP + 1) { a.engine.newItemId() }
        val refused = a.engine.lookup(set, tooMany) as Outcome.Failure
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, refused.error.code)
        // Newest identifier first for a collection without positions (identifiers start with their creation time).
        delay(1_000)
        val newer = a.engine.newItemId()
        writer.put(newer, "newer")
        assertEquals(listOf(newer, kept), a.engine.latestItems(set).first().map { it.id })
        assertEquals(listOf(newer), a.engine.latestItems(set, 1).first().map { it.id })
        a.store.locked = true
        assertEquals(ErrorCode.STORAGE_LOCKED, (a.engine.lookup(set, listOf(kept)) as Outcome.Failure).error.code)
    }

    @Test
    fun `sync sends exactly the operations the partner missed`() = runTest {
        val (a, b) = phones(SEED)
        val wire = TestWire(a, b)
        val shared = SharedList(a.engine, list, TestTypes.ENTRY, StringCodec)
        repeat(INITIAL) { shared.insert("item $it", null, null) }
        wire.connect()
        settle()
        assertEquals(INITIAL * OPS_PER_INSERT, wire.opsSent[0])
        wire.disconnect()

        // Offline, A writes a few more; the next session carries only those, whatever the history size.
        repeat(MISSED) { shared.insert("late $it", null, null) }
        wire.connect()
        settle()
        assertEquals((INITIAL + MISSED) * OPS_PER_INSERT, wire.opsSent[0])
        assertEquals(0, wire.opsSent[1])
        assertConverged(a, b, "after catch-up")

        // A session with nothing missed carries summaries only.
        val before = wire.opsSent[0]
        wire.connect()
        settle()
        assertEquals(before, wire.opsSent[0])
    }

    @Test
    fun `a restore hold stops sync on that phone, refuses its writes and loses nothing (ADR-072 item 10)`() = runTest {
        val (a, b) = phones(SEED)
        val wire = TestWire(a, b)
        SharedSet(a.engine, set, TestTypes.ENTRY, StringCodec).put(a.engine.newItemId(), "held")
        a.store.transaction { it.putSetting(RestoreKeys.SHARED_HOLD, "1") }
        // A held phone takes no write (ADR-103 amendment): it would never be sent, so the feature is told at once.
        val refused = SharedSet(a.engine, set, TestTypes.ENTRY, StringCodec).put(a.engine.newItemId(), "never sent")
        assertEquals(ErrorCode.PEER_STATE_DIVERGED, (refused as Outcome.Failure).error.code)
        SharedSet(b.engine, set, TestTypes.ENTRY, StringCodec).put(b.engine.newItemId(), "waiting")
        wire.connect()
        settle()
        wire.disconnect()
        // Nothing crossed in either direction: the held phone sends nothing and drops what arrives.
        assertEquals(1, a.state(set).size)
        assertEquals(1, b.state(set).size)
        assertEquals(0, wire.opsSent[0])
        // Both phones keep their own items: the hold loses nothing.
        assertEquals("held", a.state(set).single().split('/')[2])
        assertEquals("waiting", b.state(set).single().split('/')[2])
    }

    @Test
    fun `a held phone takes only the withdrawal of its own item (security re-review M-1)`() = runTest {
        val (a, b) = phones(SEED)
        val wire = TestWire(a, b)
        val own = a.engine.newItemId()
        val partners = b.engine.newItemId()
        SharedSet(a.engine, owned, TestTypes.ENTRY, StringCodec).put(own, "mine")
        SharedSet(b.engine, owned, TestTypes.ENTRY, StringCodec).put(partners, "theirs")
        wire.connect()
        settle()
        wire.disconnect()
        assertEquals(2, a.state(owned).size)
        // The source of a restore (its key, in the settings table the restore shares on a phone).
        a.store.transaction {
            it.putSetting(RestoreKeys.SHARED_HOLD, RestoreKeys.HOLD_SOURCE)
        }
        val onA = SharedSet(a.engine, owned, TestTypes.ENTRY, StringCodec)
        // Anything that is not a withdrawal of this phone's own value is refused: a new item, a new value, the
        // partner's item, a collection this phone does not have, and a change that mixes a withdrawal with a write.
        assertEquals(ErrorCode.PEER_STATE_DIVERGED, onA.put(a.engine.newItemId(), "new").code())
        assertEquals(ErrorCode.PEER_STATE_DIVERGED, onA.put(own, "changed").code())
        assertEquals(ErrorCode.PEER_STATE_DIVERGED, onA.remove(partners).code())
        assertEquals(
            ErrorCode.PEER_STATE_DIVERGED,
            SharedRegister(a.engine, register, TestTypes.ENTRY, StringCodec).set("fresh").code(),
        )
        val mixed = a.engine.change(owned) {
            remove(own)
            setValue(partners, "overwritten".toByteArray())
        }
        assertEquals(ErrorCode.PEER_STATE_DIVERGED, mixed.code())
        assertEquals("nothing of a refused change stays", 2, a.state(owned).size)
        // The withdrawal of its own item is taken, and reaches the partner once the hold is gone.
        assertEquals(Outcome.Success(Unit), onA.remove(own))
        assertEquals(listOf("theirs"), a.state(owned).map { it.split('/')[2] })
        a.store.transaction { it.deleteSetting(RestoreKeys.SHARED_HOLD) }
        a.engine.holdReleased()
        assertEquals(1L, a.engine.holdReleases.value)
        wire.connect()
        settle()
        assertEquals(listOf("theirs"), b.state(owned).map { it.split('/')[2] })
        assertConverged(a, b, "after the hold")
        assertEquals(a.state(owned), b.state(owned))
    }

    @Test
    fun `under the hold nothing co-owned is removed, whoever wrote its value last (security review M-A)`() =
        runTest {
            val (a, b) = phones(SEED)
            val wire = TestWire(a, b)
            // The partner adds a member of an owner-written collection; this phone then writes its value.
            val theirs = b.engine.newItemId()
            SharedSet(b.engine, owned, TestTypes.ENTRY, StringCodec).put(theirs, "theirs")
            // A co-edited set member and a co-owned register, both of whose values this phone wrote last.
            val member = a.engine.newItemId()
            SharedSet(a.engine, set, TestTypes.ENTRY, StringCodec).put(member, "mine")
            SharedRegister(b.engine, register, TestTypes.ENTRY, StringCodec).set("theirs")
            wire.connect()
            settle()
            assertEquals(Outcome.Success(Unit), a.engine.change(owned) { setValue(theirs, "set here".toByteArray()) })
            val reg = SharedRegister(a.engine, register, TestTypes.ENTRY, StringCodec)
            assertEquals(Outcome.Success(Unit), reg.set("mine"))
            settle()
            wire.disconnect()
            // The source, which may withdraw its own items: these are refused for what they are.
            a.store.transaction {
                it.putSetting(RestoreKeys.SHARED_HOLD, RestoreKeys.HOLD_SOURCE)
            }
            val tracked = listOf(owned, set, register)
            val before = tracked.associateWith { a.state(it) }
            // A Remove clears every Add it has seen, the partner's too: none of these is this phone's to remove.
            val partnerAdded = SharedSet(a.engine, owned, TestTypes.ENTRY, StringCodec).remove(theirs)
            assertEquals(ErrorCode.PEER_STATE_DIVERGED, partnerAdded.code())
            val coEdited = SharedSet(a.engine, set, TestTypes.ENTRY, StringCodec).remove(member)
            assertEquals(ErrorCode.PEER_STATE_DIVERGED, coEdited.code())
            assertEquals(ErrorCode.PEER_STATE_DIVERGED, reg.clear().code())
            assertEquals("nothing changed under the hold", before, tracked.associateWith { a.state(it) })
            assertTrue(before.values.all { it.isNotEmpty() })
        }

    @Test
    fun `only a hold that names the source takes a withdrawal (security review L-A, amendments C7 and C8)`() =
        runTest {
            val (a, _) = phones(SEED)
            val onA = SharedSet(a.engine, owned, TestTypes.ENTRY, StringCodec)
            suspend fun hold(value: String, vararg markers: String) = a.store.transaction { tx ->
                tx.putSetting(RestoreKeys.SHARED_HOLD, value)
                listOf(RestoreKeys.REQUESTER, RestoreKeys.SOURCE, RestoreKeys.SOURCE_SWAPPED_AT).forEach {
                    if (it in markers) tx.putSetting(it, "b") else tx.deleteSetting(it)
                }
            }
            suspend fun mine(): MessageId {
                a.store.transaction { it.deleteSetting(RestoreKeys.SHARED_HOLD) }
                val id = a.engine.newItemId()
                assertEquals(Outcome.Success(Unit), onA.put(id, "mine"))
                return id
            }
            val own = mine()
            // Refused: the requester's hold (with or without its key, even with a source key beside it), and a hold
            // of an earlier build ("1") with no source marker, which fails closed.
            for (refused in listOf(
                listOf(RestoreKeys.HOLD_REQUESTER, RestoreKeys.REQUESTER),
                listOf(RestoreKeys.HOLD_REQUESTER),
                listOf(RestoreKeys.HOLD_REQUESTER, RestoreKeys.SOURCE),
                listOf("1"),
                listOf("1", RestoreKeys.REQUESTER),
                listOf(RestoreKeys.HOLD_SOURCE, RestoreKeys.REQUESTER),
            )) {
                hold(refused[0], *refused.drop(1).toTypedArray())
                assertEquals("$refused", ErrorCode.PEER_STATE_DIVERGED, onA.remove(own).code())
                assertEquals(1, a.state(owned).size)
            }
            // Taken: the source's hold with no marker left (its session ended, the hold kept), and an earlier build's
            // hold with either source marker.
            hold(RestoreKeys.HOLD_SOURCE)
            assertEquals(Outcome.Success(Unit), onA.remove(own))
            assertTrue(a.state(owned).isEmpty())
            for (marker in listOf(RestoreKeys.SOURCE, RestoreKeys.SOURCE_SWAPPED_AT)) {
                val next = mine()
                hold("1", marker)
                assertEquals(marker, Outcome.Success(Unit), onA.remove(next))
                assertTrue(a.state(owned).isEmpty())
            }
        }

    private fun Outcome<Unit>.code() = (this as? Outcome.Failure)?.error?.code

    @Test
    fun `no local change without a verified partner, and a guard is checked in the write's transaction`() = runTest {
        // ADR-108 amendment 2 (pins re-review L1): an operation written then would wait for whoever is paired next.
        val (a, _) = phones(SEED)
        val id = a.engine.newItemId()
        a.store.pairing = null
        assertEquals(ErrorCode.PEER_NO_PARTNER, a.engine.change(set) { add(id, TestTypes.ENTRY) }.code())
        assertEquals(null, (a.engine.pairingStamp() as Outcome.Success).value)
        a.store.pairing = "first"
        val stamp = (a.engine.pairingStamp() as Outcome.Success).value
        // The pairing changed between the feature's check and its write: nothing is written.
        a.store.pairing = "second"
        val stale = a.engine.change(set, guard = { it.pairingStamp() == stamp }) { add(id, TestTypes.ENTRY) }
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, stale.code())
        assertTrue(a.store.allOps(set.text).isEmpty())
        a.store.pairing = "first"
        assertTrue(a.engine.change(set, guard = { it.pairingStamp() == stamp }) { add(id, TestTypes.ENTRY) }.isSuccess)
        assertEquals(1, a.store.allOps(set.text).size)
    }

    @Test
    fun `concurrent add and remove of one member keeps it, and the later value write wins`() = runTest {
        val (a, b) = phones(SEED)
        val wire = TestWire(a, b)
        val id = a.engine.newItemId()
        SharedSet(a.engine, set, TestTypes.ENTRY, StringCodec).put(id, "first")
        wire.connect()
        settle()
        wire.disconnect()

        // Offline: A removes the member while B, concurrently, writes it again.
        SharedSet(a.engine, set, TestTypes.ENTRY, StringCodec).remove(id)
        SharedSet(b.engine, set, TestTypes.ENTRY, StringCodec).put(id, "kept")
        wire.connect()
        settle()
        assertConverged(a, b, "add wins")
        val members = SharedSet(a.engine, set, TestTypes.ENTRY, StringCodec).members.first()
        assertEquals(listOf(Entry(id, "kept")), members)
    }

    @Test
    fun `equal clocks are broken by rank the same way on both phones`() = runTest {
        val (a, b) = phones(SEED)
        val wire = TestWire(a, b)
        // Both phones write the register once from clock 0: both writes carry clock 2 (add, then value).
        SharedRegister(a.engine, register, TestTypes.ENTRY, StringCodec).set("from a")
        SharedRegister(b.engine, register, TestTypes.ENTRY, StringCodec).set("from b")
        wire.connect()
        settle()
        assertConverged(a, b, "tie")
        // Rank 1 (B, the higher identity) wins a tie.
        assertEquals("from b", SharedRegister(a.engine, register, TestTypes.ENTRY, StringCodec).value.first())
    }

    @Test
    fun `a removed item's operations are collected once the partner has them, on both phones`() = runTest {
        val (a, b) = phones(SEED)
        val wire = TestWire(a, b)
        val shared = SharedList(a.engine, list, TestTypes.ENTRY, StringCodec)
        val id = (shared.insert("draft", null, null) as Outcome.Success).value
        repeat(EDITS) { shared.update(id, "draft $it") }
        // Superseded own writes wait for the partner's acknowledgment before they go.
        assertTrue(a.store.allOps(list.text).size > OPS_PER_INSERT)
        shared.remove(id)
        wire.connect()
        settle()
        assertConverged(a, b, "removed")
        assertEquals(emptyList<Any>(), a.store.allOps(list.text))
        assertEquals(emptyList<Any>(), a.store.allItems(list.text))
        assertEquals(emptyList<Any>(), b.store.allOps(list.text))
        assertEquals(emptyList<Any>(), b.store.allItems(list.text))
        assertEquals(0, a.store.row(list.text)?.opCount)
        assertEquals(0, b.store.row(list.text)?.itemCount)
    }

    @Test
    fun `register writes are compacted to the latest once acknowledged`() = runTest {
        val (a, b) = phones(SEED)
        val wire = TestWire(a, b)
        val shared = SharedRegister(a.engine, register, TestTypes.ENTRY, StringCodec)
        repeat(EDITS) { shared.set("value $it") }
        wire.connect()
        settle()
        // One Add and the winning write remain on each phone.
        assertEquals(2, a.store.allOps(register.text).size)
        assertEquals(2, b.store.allOps(register.text).size)
        assertEquals(
            "value ${EDITS - 1}",
            SharedRegister(b.engine, register, TestTypes.ENTRY, StringCodec).value.first()
        )
    }

    @Test
    fun `list inserts and moves keep their order on both phones`() = runTest {
        val (a, b) = phones(SEED)
        val wire = TestWire(a, b)
        val onA = SharedList(a.engine, list, TestTypes.ENTRY, StringCodec)
        val first = (onA.insert("one", null, null) as Outcome.Success).value
        val third = (onA.insert("three", first, null) as Outcome.Success).value
        onA.insert("two", first, third)
        onA.move(first, third, null)
        wire.connect()
        settle()
        val onB = SharedList(b.engine, list, TestTypes.ENTRY, StringCodec)
        assertEquals(listOf("two", "three", "one"), onB.entries.first().map { it.value })
        assertConverged(a, b, "order")
    }

    @Test
    fun `restarts on one or both phones, crossing or not, never ping-pong and still converge`() {
        repeat(RESYNC_SEEDS) { seed ->
            runTest {
                val random = Random(seed)
                val (a, b) = phones(seed.toLong() * 2)
                val wire = TestWire(a, b)
                val editor = Editor(random, all)
                // Some sessions also lose frames, each followed by the receiver's resync.
                wire.connect(loseEvery = if (random.nextBoolean()) LOSE + random.nextInt(LOSE) else null)
                repeat(ROUNDS) {
                    repeat(random.nextInt(EDITS)) { editor.edit(if (random.nextBoolean()) a else b) }
                    when (random.nextInt(3)) {
                        0 -> wire.resync(a)
                        1 -> wire.resync(b)
                        else -> {
                            wire.resync(a)
                            wire.resync(b)
                        }
                    }
                    if (random.nextBoolean()) settle()
                }
                repeat(RECOVERY) { settle() }
                assertConverged(a, b, "seed $seed")
                // A session that loses no frames goes quiet once converged: no summaries bouncing between the phones.
                wire.connect()
                settle()
                val before = wire.messagesSent.sum()
                settle()
                assertEquals("seed $seed ${wire.trace}", before, wire.messagesSent.sum())
                // The session still carries a new edit at once (not halted at the restart bound).
                editor.edit(a)
                settle()
                assertConverged(a, b, "seed $seed, after")
                assertTrue(wire.aborts.isEmpty())
            }
        }
    }

    @Test
    fun `items waiting for the partner's acknowledgment are not rescanned while nothing changes`() = runTest {
        val (a, b) = phones(SEED)
        val wire = TestWire(a, b)
        val shared = SharedSet(a.engine, set, TestTypes.ENTRY, StringCodec)
        val ids = List(MANY) { a.engine.newItemId() }
        for (id in ids) shared.put(id, "x")
        for (id in ids) shared.remove(id)
        // The session breaks after a few messages: most removals stay unacknowledged and uncollectable.
        wire.connect(cutAfter = MISSED)
        settle()
        val before = a.store.transactions
        repeat(IDLE_ROUNDS) { settle() }
        assertTrue("idle work ${a.store.transactions - before}", a.store.transactions - before <= IDLE_TX)
        wire.connect()
        settle()
        assertConverged(a, b, "after break")
        assertEquals(emptyList<Any>(), a.store.allOps(set.text))
        assertEquals(emptyList<Any>(), b.store.allOps(set.text))
    }

    @Test
    fun `an item rewritten offline without end is refused before it grows past its cap`() = runTest {
        val (a, b) = phones(SEED)
        val shared = SharedRegister(a.engine, register, TestTypes.ENTRY, StringCodec)
        var refused: ErrorCode? = null
        var written = 0
        while (refused == null && written <= SharedLimits.MAX_ITEM_OPS) {
            refused = shared.set("value $written").code()
            if (refused == null) written++
        }
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, refused)
        assertTrue(written < SharedLimits.MAX_ITEM_OPS)
        // Once the partner has the writes they compact away and writing works again.
        val wire = TestWire(a, b)
        wire.connect()
        settle()
        assertEquals(Outcome.Success(Unit), shared.set("after"))
        settle()
        assertEquals("after", SharedRegister(b.engine, register, TestTypes.ENTRY, StringCodec).value.first())
    }

    @Test
    fun `an insert between items with tied keys lands before the next distinct key`() = runTest {
        val (a, b) = phones(SEED)
        val onA = SharedList(a.engine, list, TestTypes.ENTRY, StringCodec)
        onA.insert("x", null, null)
        // The partner places an item at the very same key, as two phones drawing the same key at one spot would.
        val drawn = a.store.visible(list.text).single().position
        val y = b.engine.newItemId()
        b.engine.change(list) {
            add(y, TestTypes.ENTRY)
            setValue(y, "y".toByteArray())
            setPosition(y, checkNotNull(drawn))
        }
        val wire = TestWire(a, b)
        wire.connect()
        settle()
        val tied = onA.entries.first()
        assertEquals(2, tied.size)
        val keys = a.store.visible(list.text).map { it.position }
        assertEquals(keys[0], keys[1])
        val last = (onA.insert("w", tied[1].id, null) as Outcome.Success).value
        onA.insert("z", tied[0].id, tied[1].id)
        settle()
        val entries = onA.entries.first()
        assertEquals(listOf("z", "w"), entries.drop(2).map { it.value })
        assertEquals(last, entries.last().id)
        assertConverged(a, b, "tied")
    }

    @Test
    fun `local writes are bounded and typed`() = runTest {
        val (a, _) = phones(SEED)
        val unknown = CollectionId.singleton(UNKNOWN_TYPE)
        assertEquals(ErrorCode.PROTOCOL_UNKNOWN_TYPE, a.engine.change(unknown) { add(a.engine.newItemId(), 1) }.code())
        val id = a.engine.newItemId()
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, a.engine.change(list) { add(id, UNKNOWN_ITEM_TYPE) }.code())
        assertEquals(Outcome.Success(Unit), a.engine.change(list) { add(id, TestTypes.ENTRY) })
        // One item has one type forever.
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, a.engine.change(list) { add(id, TestTypes.HEADER) }.code())
        assertEquals(ErrorCode.PROTOCOL_OVERSIZE, a.engine.change(list) { setValue(id, ByteArray(OVERSIZE)) }.code())
        val tooMany = a.engine.change(list) { repeat(SharedLimits.MAX_CHANGE_OPS + 1) { setValue(id, byteArrayOf(1)) } }
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, tooMany.code())
        // A refused change wrote nothing at all.
        assertEquals(1L, a.store.row(list.text)?.ownCounter)
        a.store.locked = true
        assertEquals(ErrorCode.STORAGE_LOCKED, a.engine.change(list) { remove(id) }.code())
    }

    @Test
    fun `a change made while locked is not lost, and the next session carries everything written`() = runTest {
        val (a, b) = phones(SEED)
        val wire = TestWire(a, b)
        a.store.locked = true
        wire.connect()
        settle()
        a.store.locked = false
        val id = a.engine.newItemId()
        a.engine.change(set) {
            add(id, TestTypes.ENTRY)
            setValue(id, "x".toByteArray())
        }
        wire.connect()
        settle()
        assertConverged(a, b, "after lock")
        assertNotNull(b.store.visible(set.text).singleOrNull())
    }

    /** Replays a phone's remaining log into a fresh store: the materialized state is derived, not stored truth. */
    private suspend fun rebuild(phone: Phone, c: CollectionId): List<String> {
        val fresh = MemorySharedStore()
        val ops = causalOrder(phone.store.allOps(c.text), Random(c.type))
        val acked = phone.store.row(c.text)?.acked ?: 0
        fresh.transaction { tx ->
            tx.putSetting(nook.core.storage.db.SharedSettingKeys.RANK, phone.rank.toString())
            val state = CollectionState.empty(c.text, c.type, SharedAuthor.MINE).also { it.acked = acked }
            val materializer = Materializer(tx, phone.rank)
            for (op in ops) {
                tx.insertOp(op)
                state.opCount++
                materializer.apply(state, op)
            }
        }
        return fresh.visible(c.text).map {
            "${it.item}/${it.type}/${it.value?.toString(Charsets.UTF_8)}/${it.position}"
        }
    }

    private companion object {
        const val SEEDS = 60
        const val ROUNDS = 6
        const val EDITS = 8
        const val CUT = 6
        const val BUSY = 4
        const val SEED = 7L
        const val INITIAL = 40
        const val MISSED = 3
        const val OPS_PER_INSERT = 3
        const val UNKNOWN_TYPE = 99
        const val UNKNOWN_ITEM_TYPE = 9
        const val OVERSIZE = 4096
        const val MANY = 200
        const val RESYNC_SEEDS = 30
        const val LOSE = 7
        const val RECOVERY = 4
        const val IDLE_ROUNDS = 5
        const val IDLE_TX = 8
    }
}
