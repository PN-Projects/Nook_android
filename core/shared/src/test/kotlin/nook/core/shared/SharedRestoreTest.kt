package nook.core.shared

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.chat.MessageId
import nook.core.protocol.history.CollectionRecord
import nook.core.protocol.history.ItemRecord
import nook.core.protocol.history.OpRecord
import nook.core.protocol.history.RestoreCodec
import nook.core.protocol.shared.CollectionId
import nook.core.protocol.shared.OpKind
import nook.core.protocol.shared.WireOp
import nook.core.storage.db.RestoreKeys
import nook.core.storage.db.SharedAuthor
import nook.core.storage.db.SharedItemEntity
import nook.core.storage.db.SharedSettingKeys
import nook.core.testing.MemorySharedStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Restore of shared collections (ADR-103), in core:shared alone: the source's export, carried page by page with random
 * interruptions, repeats and writes during the export, imported on the new phone, gives the new phone exactly the
 * source's state with authorship turned round; after the release both phones sync live, converge, and never stop a
 * collection for divergence.
 */
class SharedRestoreTest {
    private val list = collection(TestTypes.LIST)
    private val register = collection(TestTypes.REGISTER)
    private val set = collection(TestTypes.SET)
    private val secondList = collection(TestTypes.LIST, instance = 1)
    private val all = listOf(list, register, set, secondList)

    @Test
    fun `a restored phone holds the source's state, then syncs live and converges, across interruptions`() {
        var restoredItems = 0
        repeat(SEEDS) { seed ->
            runTest {
                val random = Random(seed)
                val source = history(random, seed.toLong())
                // The new phone's identity may sort either way against the source's: the session ranks then swap.
                val swapped = random.nextBoolean()
                val restored = Phone("n", rank = if (swapped) source.rank else 1 - source.rank, test = this, seed = 99)
                if (swapped) source.rank = 1 - source.rank
                hold(restored, requester = true)
                val expected = all.associateWith { source.state(it) }
                val byPartner = all.associateWith { partnerFlags(source, it) }
                // Writes during the export exercise its change detection; a held phone refuses writes, so the
                // source's hold comes after them (with a hold no write is taken, as asserted below).
                transfer(source, restored, random, writes = seed % 3 == 0)
                hold(source, requester = false)
                assertEquals(
                    ErrorCode.PEER_STATE_DIVERGED,
                    SharedSet(source.engine, set, TestTypes.ENTRY, StringCodec).put(source.engine.newItemId(), "y")
                        .code(),
                )
                // Before the release the new phone writes nothing shared: its counters continue the restored ones.
                assertEquals(
                    ErrorCode.PEER_STATE_DIVERGED,
                    SharedSet(restored.engine, set, TestTypes.ENTRY, StringCodec).put(restored.engine.newItemId(), "x")
                        .code(),
                )
                if (seed % 3 != 0) {
                    for (c in all) {
                        assertEquals("seed $seed state", expected.getValue(c), restored.state(c))
                        // Who wrote each value is turned round, so sealed letters stay sent or received (ADR-089).
                        assertEquals("seed $seed authors", byPartner.getValue(c).map { !it }, partnerFlags(restored, c))
                    }
                }
                val sourceRank = (SharedRestore(source.store, TestTypes.ALL).rank() as Outcome.Success).value
                // The wire is up while both are held: their runs halt, then start again on release (ADR-103).
                val wire = TestWire(restored, source)
                wire.connect()
                settle()
                assertEquals(0, wire.opsSent[0] + wire.opsSent[1])
                release(source, sourceRank)
                release(restored, 1 - sourceRank)
                restored.store.transaction { it.deleteSetting(RestoreKeys.REQUESTER) }
                settle()
                // From here on, nothing may stop or halt: the runs the hold halted were logged before the release.
                restored.log.clear()
                source.log.clear()
                val editor = Editor(random, all)
                repeat(EDITS) { editor.edit(if (random.nextBoolean()) source else restored) }
                settle()
                wire.connect()
                settle()
                for (c in all) assertEquals("seed $seed converged", source.state(c), restored.state(c))
                assertTrue("seed $seed aborts ${wire.aborts}", wire.aborts.isEmpty())
                assertTrue(
                    "seed $seed stops ${restored.log} ${source.log}",
                    (restored.log + source.log).none {
                        it.startsWith("shared.collection_stopped") || it.startsWith("shared.halted")
                    }
                )
                // The restored log rebuilds what the phone shows (compaction and import lost nothing).
                for (c in all) {
                    assertEquals("seed $seed rebuild", restored.state(c), rebuild(restored, c, 1 - sourceRank))
                }
                restoredItems += all.sumOf { restored.state(it).size }
            }
        }
        assertTrue("not vacuous: $restoredItems", restoredItems > SEEDS)
    }

    @Test
    fun `owner-written collections go last, in the same order on every resume (amendment C9)`() = runTest {
        val source = history(Random(7), 7)
        // Here the list type is the owner-written one: its keys sort first, yet it must still go last.
        val types = SharedTypes(
            listOf(
                SharedType(TestTypes.LIST, setOf(TestTypes.ENTRY, TestTypes.HEADER), ownerWritten = true),
                SharedType(TestTypes.REGISTER, setOf(TestTypes.ENTRY)),
                SharedType(TestTypes.SET, setOf(TestTypes.ENTRY)),
            ),
        )
        suspend fun order(maxRecords: Int): List<CollectionId> {
            val out = mutableListOf<CollectionId>()
            var cursor: String? = null
            var pages = 0
            do {
                val exported = SharedRestore(source.store, types).export(cursor, maxRecords = maxRecords)
                val page = (exported as Outcome.Success).value
                out += page.records.filterIsInstance<CollectionRecord>().map { it.collection }
                cursor = page.next
                assertTrue("bounded", ++pages < MAX_PAGES)
            } while (!page.done)
            return out
        }
        val whole = order(RestoreCodec.MAX_SHARED_RECORDS)
        // One record a page: every cursor kind is stored and resumed, and the order does not change.
        assertEquals(whole, order(1))
        assertEquals(whole.toSet().size, whole.size)
        assertTrue("not vacuous", whole.any { it.type == TestTypes.LIST } && whole.any { it.type != TestTypes.LIST })
        // Co-edited collections first, owner-written last, each in key order.
        val coEdited = whole.takeWhile { it.type != TestTypes.LIST }
        val owned = whole.drop(coEdited.size)
        assertTrue(owned.all { it.type == TestTypes.LIST })
        assertEquals(coEdited.sortedBy { it.text }, coEdited)
        assertEquals(owned.sortedBy { it.text }, owned)
    }

    @Test
    fun `applying a page twice changes nothing`() = runTest {
        val source = history(Random(3), 3)
        val target = MemorySharedStore()
        val into = SharedRestore(target, TestTypes.ALL)
        var cursor: String? = null
        do {
            val page = (SharedRestore(source.store, TestTypes.ALL).export(cursor) as Outcome.Success).value
            into.import(page.records)
            val once = snapshot(target)
            into.import(page.records)
            assertEquals(once, snapshot(target))
            cursor = page.next
        } while (!page.done)
        assertTrue(snapshot(target).isNotEmpty())
    }

    @Test
    fun `the authorship transform mirrors every row and turning it twice is the identity`() {
        val random = Random(5)
        val coll = collection(TestTypes.SET)
        repeat(PROPERTY_RUNS) {
            val row = randomItem(random, coll.text)
            val once = checkNotNull(itemRecord(coll, row))
            assertEquals(row.addMine, once.addPartner)
            assertEquals(row.clearedPartner, once.clearedMine)
            assertEquals(row.valueClock != 0L && row.valueAuthor == SharedAuthor.MINE, !once.valueMine)
            val back = checkNotNull(itemRecord(coll, mirror(once, coll.text)))
            assertEquals(once, mirrorRecord(back, coll))
            assertEquals(row.addMine, back.addMine)
            assertEquals(row.clearedPartner, back.clearedPartner)
        }
    }

    @Test
    fun `an import that cannot hold a record keeps the hold`() = runTest {
        val target = MemorySharedStore()
        target.transaction { it.putSetting(RestoreKeys.SHARED_HOLD, "1") }
        val restore = SharedRestore(target, TestTypes.ALL)
        val id = checkNotNull(MessageId.fromBytes(ByteArray(MessageId.SIZE) { 1 }))
        // An item of a collection whose record never came.
        val orphan = ItemRecord(
            set, id, TestTypes.ENTRY, null, 0, true, null, 0, true, 1, 0, 0, 0, deleted = false, gcPending = false,
            ops = 1,
        )
        restore.import(listOf(orphan))
        assertEquals(false, (restore.release(0, 0) as Outcome.Success).value)
        assertEquals("1", target.setting(RestoreKeys.SHARED_HOLD))
        assertNull(target.setting(SharedSettingKeys.RANK))
    }

    @Test
    fun `an operation beyond its collection's counters is not taken`() = runTest {
        val target = MemorySharedStore()
        val restore = SharedRestore(target, TestTypes.ALL)
        val id = checkNotNull(MessageId.fromBytes(ByteArray(MessageId.SIZE) { 2 }))
        val header = CollectionRecord(set, true, ownCounter = 1, held = 0, 0, 1, clock = 1, partnerClock = 0)
        val beyond = OpRecord(set, true, WireOp(2, 0, 2, OpKind.Add, id.bytes, itemType = TestTypes.ENTRY))
        restore.import(listOf(header, beyond))
        assertTrue(target.allOps(set.text).isEmpty())
        assertNotNull(target.setting(RestoreKeys.SHARED_INCOMPLETE))
    }

    @Test
    fun `records of a type this phone does not register, or of an item type their collection lacks, are refused`() =
        runTest {
            val id = checkNotNull(MessageId.fromBytes(ByteArray(MessageId.SIZE) { 3 }))
            val unknown = collection(UNREGISTERED)
            val cases = listOf(
                // A collection of a type no feature registers here.
                listOf(CollectionRecord(unknown, true, ownCounter = 1, held = 0, 0, 1, clock = 1, partnerClock = 0)),
                // An item row of an item type the set does not have (0, which live sync never writes).
                listOf(
                    CollectionRecord(set, true, ownCounter = 1, held = 0, 0, 1, clock = 1, partnerClock = 0),
                    ItemRecord(
                        set, id, 0, null, 0, true, null, 0, true, 1, 0, 0, 0, deleted = false, gcPending = false,
                        ops = 1,
                    ),
                ),
                // An Add naming an item type the set does not have.
                listOf(
                    CollectionRecord(set, true, ownCounter = 1, held = 0, 0, 1, clock = 1, partnerClock = 0),
                    OpRecord(set, true, WireOp(1, 0, 1, OpKind.Add, id.bytes, itemType = TestTypes.HEADER)),
                ),
            )
            for ((index, records) in cases.withIndex()) {
                val target = MemorySharedStore()
                SharedRestore(target, TestTypes.ALL).import(records)
                assertNotNull("case $index", target.setting(RestoreKeys.SHARED_INCOMPLETE))
                assertNull("case $index", target.row(unknown.text))
                assertTrue("case $index", target.allItems(set.text).isEmpty() && target.allOps(set.text).isEmpty())
            }
        }

    // ---- Helpers ----------------------------------------------------------------------------------------------------

    /**
     * The source phone of two with a synced history; the old phone also made a few edits that never reached it (they
     * are lost with the old phone, and the restored phone continues from the counters the source holds).
     */
    private suspend fun TestScope.history(random: Random, seed: Long): Phone {
        val lost = Phone("a", rank = 0, test = this, seed = seed * 2)
        val source = Phone("b", rank = 1, test = this, seed = seed * 2 + 1)
        val wire = TestWire(lost, source)
        val editor = Editor(random, all)
        repeat(ROUNDS) {
            repeat(1 + random.nextInt(EDITS)) { editor.edit(if (random.nextBoolean()) lost else source) }
            wire.connect()
            settle()
            wire.disconnect()
        }
        repeat(random.nextInt(3)) { editor.edit(lost) }
        return source
    }

    private suspend fun hold(phone: Phone, requester: Boolean) {
        phone.store.transaction {
            it.putSetting(RestoreKeys.SHARED_HOLD, "1")
            if (requester) it.putSetting(RestoreKeys.REQUESTER, "source")
        }
    }

    private suspend fun release(phone: Phone, rank: Int) {
        val released = SharedRestore(phone.store, TestTypes.ALL, phone.engine::holdReleased).release(rank, phone.rank)
        assertEquals(true, (released as Outcome.Success).value)
        assertEquals(if (rank != phone.rank) "1" else null, phone.store.setting(SharedSettingKeys.RANK_FLIP))
    }

    /** Pages from the acknowledged cursor; a page may be imported twice or lose its acknowledgment (a cut session). */
    private suspend fun transfer(source: Phone, target: Phone, random: Random, writes: Boolean) {
        val out = SharedRestore(source.store, TestTypes.ALL)
        val into = SharedRestore(target.store, TestTypes.ALL)
        var acked: String? = null
        var writesLeft = if (writes) WRITES else 0
        repeat(MAX_SESSIONS) {
            var next = acked
            while (true) {
                val page = (out.export(next, budget = 600 + random.nextInt(4000)) as Outcome.Success).value
                if (page.records.isNotEmpty()) {
                    into.import(page.records)
                    if (random.nextInt(6) == 0) into.import(page.records)
                    if (random.nextInt(5) == 0) break
                }
                acked = page.next
                if (writesLeft > 0 && random.nextInt(3) == 0) {
                    writesLeft--
                    Editor(random, all).edit(source)
                }
                if (page.done) return
                next = page.next
            }
        }
        error("the export never ended")
    }

    private suspend fun partnerFlags(phone: Phone, c: CollectionId): List<Boolean> =
        phone.engine.items(c).first().filter { it.value != null }.map { it.valueByPartner }

    private suspend fun snapshot(store: MemorySharedStore): List<String> {
        val rows = (store.transaction { it.collectionsAfter("", 1024) } as Outcome.Success).value
        return rows.flatMap { row ->
            listOf(row.toString()) + store.allItems(row.collection).map(::describe) +
                store.allOps(row.collection).map { "${it.author}:${it.counter}:${it.kind}:${it.clock}" }
        }
    }

    private fun describe(it: SharedItemEntity) = listOf(
        it.item, it.type, it.value?.toList(), it.valueClock, it.valueAuthor, it.position, it.positionClock,
        it.positionAuthor, it.addMine, it.addPartner, it.clearedMine, it.clearedPartner, it.deleted, it.gcPending,
        it.ops,
    ).joinToString("/")

    private suspend fun rebuild(phone: Phone, c: CollectionId, rank: Int): List<String> {
        val fresh = MemorySharedStore()
        val ops = causalOrder(phone.store.allOps(c.text), Random(c.type))
        val acked = phone.store.row(c.text)?.acked ?: 0
        fresh.transaction { tx ->
            val state = CollectionState.empty(c.text, c.type, SharedAuthor.MINE).also { it.acked = acked }
            val materializer = Materializer(tx, rank)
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

    private fun randomItem(random: Random, coll: String): SharedItemEntity {
        val valueClock = if (random.nextBoolean()) 0L else random.nextLong(1, 1000)
        val positionClock = if (random.nextBoolean()) 0L else random.nextLong(1, 1000)
        return SharedItemEntity(
            collection = coll,
            item = checkNotNull(MessageId.fromBytes(random.nextBytes(MessageId.SIZE))).text,
            type = random.nextInt(0, 3),
            value = if (valueClock == 0L) null else random.nextBytes(random.nextInt(0, 9)),
            valueClock = valueClock,
            valueAuthor = if (valueClock == 0L) SharedAuthor.MINE else random.nextInt(0, 2),
            position = if (positionClock == 0L) null else "a${random.nextInt(1, 9)}",
            positionClock = positionClock,
            positionAuthor = if (positionClock == 0L) SharedAuthor.MINE else random.nextInt(0, 2),
            addMine = random.nextLong(0, 100),
            addPartner = random.nextLong(0, 100),
            clearedMine = random.nextLong(0, 100),
            clearedPartner = random.nextLong(0, 100),
            deleted = random.nextBoolean(),
            gcPending = random.nextBoolean(),
            ops = random.nextInt(0, 512),
        )
    }

    /** The row the requester stores for [record] (as the import writes it). */
    private fun mirror(record: ItemRecord, coll: String) = SharedItemEntity(
        collection = coll, item = record.item.text, type = record.type, value = record.value,
        valueClock = record.valueClock,
        valueAuthor = if (record.valueMine) SharedAuthor.MINE else SharedAuthor.PARTNER,
        position = record.position, positionClock = record.positionClock,
        positionAuthor = if (record.positionMine) SharedAuthor.MINE else SharedAuthor.PARTNER,
        addMine = record.addMine, addPartner = record.addPartner, clearedMine = record.clearedMine,
        clearedPartner = record.clearedPartner, deleted = record.deleted, gcPending = record.gcPending,
        ops = record.ops,
    )

    /** [record] turned round once more, as the record the other phone would send back. */
    private fun mirrorRecord(record: ItemRecord, coll: CollectionId) =
        checkNotNull(itemRecord(coll, mirror(record, coll.text)))

    private companion object {
        const val SEEDS = 40
        const val ROUNDS = 4
        const val EDITS = 8
        const val WRITES = 3
        const val MAX_SESSIONS = 500
        const val PROPERTY_RUNS = 500
        const val MAX_PAGES = 100_000

        /** A collection type no test feature registers. */
        const val UNREGISTERED = 77
    }
}
