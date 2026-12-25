package nook.feature.planner.lists

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.chat.MessageId
import nook.core.protocol.shared.OpKind
import nook.core.protocol.shared.PositionKeys
import nook.core.storage.db.SharedAuthor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Shared lists between two phones over core:shared (ADR-094): materialization, the conflict rules, orphan collection,
 * bounds on both sides, position keys under pressure, and convergence over random interleavings of offline edits with
 * duplicated and reordered messages.
 */
class ListSyncTest {
    private fun TestScope.phones(
        seed: Long,
        limitsA: ListLimits = ListLimits(),
        limitsB: ListLimits = ListLimits(),
    ): Triple<ListPhone, ListPhone, ListWire> {
        val a = ListPhone(rank = 0, test = this, seed = seed, limits = limitsA)
        val b = ListPhone(rank = 1, test = this, seed = seed + 1, limits = limitsB)
        return Triple(a, b, ListWire(a, b, Random(seed)))
    }

    private fun <T> Outcome<T>.value(): T = (this as Outcome.Success).value

    private fun Outcome<*>.code(): ErrorCode? = (this as? Outcome.Failure)?.error?.code

    private suspend fun ListPhone.newList(name: String, items: List<String> = emptyList()): MessageId =
        lists.createList(lists.newId(), name, items).value()

    private suspend fun ListPhone.add(list: MessageId, text: String): MessageId =
        lists.addEntry(list, lists.newId(), text).value()

    private suspend fun ListPhone.entries(list: MessageId): List<ListEntry> =
        checkNotNull(snapshot().list(list)).entries

    @Test
    fun `a list made from a template reaches the partner whole and in order`() = runTest {
        val (a, b, wire) = phones(SEED)
        wire.connect()
        val list = a.newList("Packing", listOf("Passport", "Charger", "Toothbrush"))
        // One change: a header and three items, three operations each.
        assertEquals(12, a.store.allOps(ListCollections.lists.text).size)
        settle()
        assertEquals(listOf("Passport", "Charger", "Toothbrush"), b.entries(list).map { it.text })
        assertEquals("Packing", b.snapshot().list(list)?.name)
        assertEquals(a.shown(), b.shown())
        assertTrue(wire.aborts.isEmpty())
    }

    @Test
    fun `a rename on one phone and a check on the other of the same item both survive`() = runTest {
        val (a, b, wire) = phones(SEED)
        wire.connect()
        val list = a.newList("Groceries")
        val milk = a.add(list, "Milk")
        settle()
        wire.disconnect()
        assertTrue(a.lists.editEntry(milk, "Oat milk").isSuccess)
        assertTrue(b.lists.setChecked(milk, true).isSuccess)
        wire.connect()
        settle()
        for (phone in listOf(a, b)) {
            val entry = phone.entries(list).single()
            assertEquals("Oat milk", entry.text)
            assertTrue(entry.checked)
        }
        assertEquals(a.shown(), b.shown())
    }

    @Test
    fun `concurrent renames and checks of one item keep the same winner on both phones`() = runTest {
        val (a, b, wire) = phones(SEED)
        wire.connect()
        val list = a.newList("Groceries")
        val bread = a.add(list, "Bread")
        settle()
        wire.disconnect()
        a.lists.editEntry(bread, "Rye bread")
        a.lists.setChecked(bread, true)
        b.lists.editEntry(bread, "Sourdough")
        b.lists.setChecked(bread, false)
        wire.connect()
        settle()
        assertEquals(a.shown(), b.shown())
        // Equal logical clocks: the higher author rank (b) wins both registers.
        val entry = a.entries(list).single()
        assertEquals("Sourdough", entry.text)
        assertFalse(entry.checked)
    }

    @Test
    fun `an edit concurrent with a removal leaves the item removed, and its stray register is collected`() = runTest {
        val (a, b, wire) = phones(SEED)
        wire.connect()
        val list = a.newList("Dates")
        val picnic = a.add(list, "Picnic")
        settle()
        wire.disconnect()
        assertTrue(a.lists.removeEntry(picnic).isSuccess)
        assertTrue(b.lists.setChecked(picnic, true).isSuccess)
        assertTrue(b.lists.editEntry(picnic, "Picnic by the lake").isSuccess)
        wire.connect()
        settle()
        assertTrue(a.entries(list).isEmpty())
        assertTrue(b.entries(list).isEmpty())
        assertEquals(1, b.snapshot().orphans.size)
        assertEquals(1, b.lists.sweep().value())
        settle()
        assertTrue(a.snapshot().orphans.isEmpty() && b.snapshot().orphans.isEmpty())
        assertEquals(ErrorCode.STORAGE_NOT_FOUND, b.lists.setChecked(picnic, false).code())
        assertEquals(a.shown(), b.shown())
    }

    @Test
    fun `deleting a list is a tombstone, and its items are collected, also ones added meanwhile`() = runTest {
        val (a, b, wire) = phones(SEED)
        wire.connect()
        val list = a.newList("Films", listOf("A comedy", "A classic"))
        settle()
        wire.disconnect()
        assertTrue(a.lists.deleteList(list).isSuccess)
        // The header is a tombstone at once and the items went with it on this phone.
        assertNull(a.snapshot().list(list))
        assertEquals(0, a.snapshot().presentEntries)
        b.add(list, "A documentary")
        assertTrue(b.lists.renameList(list, "Films to watch").isSuccess)
        wire.connect()
        settle()
        // The rename did not bring the list back; the item added meanwhile is an orphan until a sweep.
        assertNull(b.snapshot().list(list))
        assertEquals(1, b.snapshot().orphans.size)
        b.lists.sweep()
        settle()
        assertEquals(0, a.snapshot().presentEntries)
        assertEquals(0, b.snapshot().presentEntries)
        assertEquals(ErrorCode.STORAGE_NOT_FOUND, b.lists.addEntry(list, b.lists.newId(), "Late").code())
    }

    @Test
    fun `a move writes one position and keeps the order on both phones`() = runTest {
        val (a, b, wire) = phones(SEED)
        wire.connect()
        val list = a.newList("Packing", listOf("One", "Two", "Three", "Four"))
        settle()
        fun mine() = a.store.allOps(ListCollections.lists.text).filter { it.author == SharedAuthor.MINE }
        val before = mine().maxOf { it.counter }
        val three = a.entries(list)[2].id
        assertTrue(a.lists.moveBy(list, three, -1).isSuccess)
        // Exactly one new operation (older acknowledged position writes may have been compacted away).
        val written = mine().filter { it.counter > before }
        assertEquals(listOf(OpKind.SetPosition.id to three.text), written.map { it.kind to it.item })
        settle()
        assertEquals(listOf("One", "Three", "Two", "Four"), b.entries(list).map { it.text })
        val one = b.entries(list).first().id
        assertTrue(b.lists.moveBy(list, one, -1).isSuccess)
        assertTrue(b.lists.moveEntry(list, one, Int.MAX_VALUE).isSuccess)
        settle()
        assertEquals(listOf("Three", "Two", "Four", "One"), a.entries(list).map { it.text })
        assertEquals(a.shown(), b.shown())
    }

    @Test
    fun `concurrent inserts at one spot keep both, in the same order on both phones`() = runTest {
        val (a, b, wire) = phones(SEED)
        wire.connect()
        val list = a.newList("Ideas", listOf("First", "Last"))
        settle()
        wire.disconnect()
        a.lists.insertEntry(list, a.lists.newId(), "From A", index = 1)
        b.lists.insertEntry(list, b.lists.newId(), "From B", index = 1)
        wire.connect()
        settle()
        val texts = a.entries(list).map { it.text }
        assertEquals("First", texts.first())
        assertEquals("Last", texts.last())
        assertEquals(setOf("From A", "From B"), texts.subList(1, 3).toSet())
        assertEquals(a.shown(), b.shown())
        // An insert between the tied neighbours lands between them.
        val middle = a.entries(list)
        a.lists.insertEntry(list, a.lists.newId(), "Between", index = 2)
        val around = a.entries(list).subList(1, 4).map { it.text }
        assertEquals(listOf(middle[1].text, "Between", middle[2].text), around)
    }

    @Test
    fun `random interleavings of offline edits converge, with duplicated and reordered messages`() {
        var eventful = 0
        repeat(HISTORIES) { round ->
            runTest {
                val seed = SEED + round * 7L
                val random = Random(seed)
                val (a, b, wire) = phones(seed)
                wire.connect()
                val shared = a.newList("Shared", listOf("One", "Two", "Three"))
                settle()
                val editors = listOf(ListEditor(a, random, shared), ListEditor(b, random, shared))
                repeat(STEPS) {
                    when (random.nextInt(10)) {
                        0 -> wire.disconnect()
                        1 -> wire.connect(duplicate = 3, reorder = 3)
                        2 -> settle()
                        else -> editors.random(random).edit()
                    }
                }
                wire.connect()
                settle()
                settle()
                assertEquals("seed $seed", a.shown(), b.shown())
                // Collecting orphans on both phones at once keeps them converged.
                a.lists.sweep()
                b.lists.sweep()
                settle()
                assertEquals("seed $seed after sweep", a.shown(), b.shown())
                assertTrue("seed $seed", a.snapshot().orphans.isEmpty() && b.snapshot().orphans.isEmpty())
                if (a.snapshot().lists.any { list -> list.entries.any { it.checked } }) eventful++
            }
        }
        // The generator is not vacuous: most histories end with checked items in some list.
        assertTrue("eventful $eventful", eventful > HISTORIES / 2)
    }

    @Test
    fun `an oversized list from the partner is truncated the same way on both phones`() = runTest {
        // B allows more than A does: A shows at most twice its own bound, the first ones in list order.
        val small = ListLimits(maxLists = 2, maxEntriesPerList = 5, maxEntriesTotal = 50)
        val (a, b, wire) = phones(SEED, limitsA = small)
        wire.connect()
        val list = b.newList("Long")
        repeat(14) { b.add(list, "Item $it") }
        repeat(5) { b.newList("More $it") }
        settle()
        val shown = checkNotNull(a.snapshot().list(list))
        assertEquals(small.maxShownEntries, shown.entries.size)
        assertEquals(14, shown.present)
        assertTrue(shown.truncated)
        assertEquals(b.entries(list).take(small.maxShownEntries), shown.entries)
        assertEquals(small.maxShownLists, a.snapshot().lists.size)
        assertEquals(b.snapshot().lists.take(small.maxShownLists).map { it.id }, a.snapshot().lists.map { it.id })
        // A refuses its own writes past its bounds with a typed error, and nothing is written.
        assertFalse(a.snapshot().canAddList)
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, a.lists.createList(a.lists.newId(), "No").code())
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, a.lists.addEntry(list, a.lists.newId(), "No").code())
        assertTrue(a.store.allOps(ListCollections.lists.text).none { it.author == SharedAuthor.MINE })
    }

    @Test
    fun `local writes are bounded, typed and idempotent`() = runTest {
        val limits = ListLimits(maxLists = 2, maxEntriesPerList = 3, maxEntriesTotal = 4)
        val (a, _, _) = phones(SEED, limitsA = limits)
        val id = a.lists.newId()
        val first = a.lists.createList(id, "  Trip  ", listOf(" Tickets ")).value()
        // A retry with the same identifier writes nothing more.
        val ops = a.store.allOps(ListCollections.lists.text).size
        assertEquals(first, a.lists.createList(id, "Trip", listOf("Tickets")).value())
        assertEquals(ops, a.store.allOps(ListCollections.lists.text).size)
        assertEquals("Trip", a.snapshot().list(first)?.name)
        assertEquals("Tickets", a.entries(first).single().text)
        val entry = a.lists.newId()
        a.lists.addEntry(first, entry, "Charger").value()
        a.lists.addEntry(first, entry, "Charger").value()
        assertEquals(2, a.entries(first).size)
        a.add(first, "Toothbrush")
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, a.lists.addEntry(first, a.lists.newId(), "More").code())
        val second = a.newList("Second")
        a.add(second, "One")
        // Four items in all: the total bound.
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, a.lists.addEntry(second, a.lists.newId(), "Two").code())
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, a.lists.createList(a.lists.newId(), "Third").code())
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, a.lists.renameList(second, "a\nb").code())
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, a.lists.editEntry(entry, " ").code())
        val tooMany = List(ListStore.MAX_TEMPLATE_ITEMS + 1) { "Item $it" }
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, a.lists.createList(a.lists.newId(), "Big", tooMany).code())
        assertEquals(ErrorCode.STORAGE_NOT_FOUND, a.lists.editEntry(a.lists.newId(), "Gone").code())
        assertEquals(ErrorCode.STORAGE_NOT_FOUND, a.lists.renameList(a.lists.newId(), "Gone").code())
    }

    @Test
    fun `repeated inserts between two neighbours never run out of keys, and keys stay bounded`() = runTest {
        val (a, _, _) = phones(SEED)
        val list = a.newList("Tight", listOf("Left", "Right"))
        var longest = 0
        repeat(INSERTS) { round ->
            // Always just after the first item: the gap there halves every time.
            a.lists.insertEntry(list, a.lists.newId(), "Insert $round", index = 1).value()
            val entries = a.entries(list)
            assertEquals("Insert $round", entries[1].text)
            assertEquals("Right", entries.last().text)
            // Keep the list under its bound by removing the oldest inserts.
            if (entries.size > KEEP) a.lists.removeEntry(entries[entries.size - 2].id).value()
            val keys = a.store.visible(ListCollections.lists.text).mapNotNull { it.position }
            longest = maxOf(longest, keys.maxOf { it.length })
        }
        assertTrue("longest key $longest", longest <= PositionKeys.MAX_LENGTH)
        val texts = a.entries(list).map { it.text }
        assertEquals("Left", texts.first())
        val expected = (INSERTS - 1 downTo INSERTS - texts.size + 2).map { "Insert $it" }
        assertEquals(expected, texts.subList(1, texts.size - 1))
    }

    @Test
    fun `inserts in the middle of a long list respace a window and keep the order`() = runTest {
        val (a, _, _) = phones(SEED)
        val list = a.newList("Long")
        repeat(LONG) { a.add(list, "Base $it") }
        repeat(MIDDLE) { round ->
            a.lists.insertEntry(list, a.lists.newId(), "Middle $round", index = LONG / 2).value()
        }
        val texts = a.entries(list).map { it.text }
        assertEquals(LONG + MIDDLE, texts.size)
        assertEquals((0 until LONG / 2).map { "Base $it" }, texts.take(LONG / 2))
        assertEquals((MIDDLE - 1 downTo 0).map { "Middle $it" }, texts.subList(LONG / 2, LONG / 2 + MIDDLE))
        assertEquals((LONG / 2 until LONG).map { "Base $it" }, texts.takeLast(LONG / 2))
        val keys = a.store.visible(ListCollections.lists.text).mapNotNull { it.position }
        assertTrue(keys.all { it.length <= PositionKeys.MAX_LENGTH })
    }

    private companion object {
        const val SEED = 94L
        const val HISTORIES = 60
        const val STEPS = 80
        const val INSERTS = 1_000
        const val KEEP = 40
        const val LONG = 100
        const val MIDDLE = 350
    }
}

/** Random edits of every kind a person makes, on one phone, over the shared list and lists it creates. */
private class ListEditor(private val phone: ListPhone, private val random: Random, private val shared: MessageId) {
    suspend fun edit() {
        val snapshot = phone.snapshot()
        val lists = snapshot.lists
        val list = (lists.firstOrNull { it.id == shared } ?: lists.randomOrNull(random))
            ?.takeIf { random.nextInt(4) != 0 } ?: lists.randomOrNull(random)
        val entry = list?.entries?.randomOrNull(random)
        val store = phone.lists
        when (random.nextInt(12)) {
            0 -> store.createList(store.newId(), "List ${random.nextInt(100)}", listOf("a", "b"))
            1 -> list?.let { store.renameList(it.id, "Renamed ${random.nextInt(100)}") }
            2 -> if (random.nextInt(4) == 0) list?.let { store.deleteList(it.id) }
            3, 4 -> list?.let {
                store.insertEntry(it.id, store.newId(), "Item ${random.nextInt(1000)}", random.nextInt(0, 8))
            }
            5, 6 -> entry?.let { store.setChecked(it.id, !it.checked) }
            7 -> entry?.let { store.editEntry(it.id, "Edited ${random.nextInt(1000)}") }
            8, 9 -> if (list != null && entry != null) store.moveEntry(list.id, entry.id, random.nextInt(0, 8))
            10 -> entry?.let { store.removeEntry(it.id) }
            else -> store.sweep()
        }
    }
}
