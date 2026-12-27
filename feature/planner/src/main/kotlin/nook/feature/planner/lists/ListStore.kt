package nook.feature.planner.lists

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.common.result.map
import nook.core.protocol.chat.MessageId
import nook.core.shared.SharedEngine
import nook.core.shared.SharedLimits
import nook.core.shared.SharedWriter

/**
 * Shared lists over core:shared (CLAUDE.md rule 12, ADR-094): a typed layer over one singleton collection. Nothing
 * here talks to the partner: the engine carries the operations under the chat ratchet (rule 19) and merges them.
 *
 * Conflict rules (PROTOCOL.md section 12.4 underneath):
 * - Lists and items are members of an add-wins set. Each is added once under a fresh identifier, so an add never
 *   meets a concurrent removal of itself; a removal is a tombstone, and edits never re-add (as core:shared's
 *   `SharedList.update`), so an edit concurrent with a removal does not bring the list or item back.
 * - A list's name, an item's text, an item's checked state and every position are separate last-writer-wins
 *   registers: a rename on one phone and a check on the other both survive; two renames keep the later one.
 * - Order is a fractional position key per item: an insert or move writes one item and never the list. When keys
 *   between two neighbours run out, a window of at most [RESPACE_MAX] neighbours is respaced in the same change.
 *
 * Cost: every read decodes the collection once, O(n) for n items (at most [READ_LIMIT]); a write is one read plus
 * one engine transaction of at most [SharedLimits.MAX_CHANGE_OPS] operations. Local writes are serialized, so a
 * bound checked before a write holds, and each waits at most [WRITE_TIMEOUT_MILLIS] (STORAGE_IO).
 */
class ListStore(private val engine: SharedEngine, private val limits: ListLimits = ListLimits()) {
    private val writes = Mutex()

    val snapshot: Flow<ListsSnapshot> =
        engine.items(ListCollections.lists, READ_LIMIT).map { ListsSnapshot.of(it, limits) }

    /**
     * A fresh identifier for a list or item not yet created. A screen takes one per attempt and passes it to every
     * retry, so a write that committed but was reported failed (a timeout) never creates anything twice.
     */
    fun newId(): MessageId = engine.newItemId()

    /**
     * Creates a list named [name] (trimmed) as [id], with [items] (trimmed; a template's) in order, all in one change.
     * Idempotent: nothing is written when [id] is already present. PROTOCOL_INVALID_FIELD for a name or item
     * [ListText] refuses or more than [MAX_TEMPLATE_ITEMS] items; PLATFORM_RESOURCE_EXHAUSTED at a bound.
     */
    suspend fun createList(id: MessageId, name: String, items: List<String> = emptyList()): Outcome<MessageId> {
        val title = name.trim()
        val texts = items.map(String::trim)
        val valid = ListText.nameProblem(title) == null && texts.size <= MAX_TEMPLATE_ITEMS &&
            texts.all { ListText.itemProblem(it) == null }
        if (!valid) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        return write { current ->
            val full = current.presentLists >= limits.maxLists ||
                current.presentEntries + texts.size > limits.maxEntriesTotal
            val lastHeader = current.lists.lastOrNull()?.id
            change {
                when {
                    item(id) != null -> Unit
                    full -> throw Stop(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
                    else -> {
                        add(id, ListCollections.ITEM_LIST)
                        setValue(id, ListCodec.encodeHeader(title))
                        setPosition(id, keyAfter(lastHeader))
                        var previous: String? = null
                        for (text in texts) {
                            val entry = engine.newItemId()
                            add(entry, ListCollections.ITEM_ENTRY)
                            setValue(entry, ListCodec.encodeEntry(EntryValue(id, text)))
                            val key = engine.positionBetween(previous, null) ?: throw Stop(NO_ROOM)
                            setPosition(entry, key)
                            previous = key
                        }
                    }
                }
            }.map { id }
        }
    }

    /** Renames a present list. Does not re-add it: a rename concurrent with its deletion leaves it deleted. */
    suspend fun renameList(id: MessageId, name: String): Outcome<Unit> {
        val title = name.trim()
        if (ListText.nameProblem(title) != null) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        return write {
            change {
                if (item(id)?.type != ListCollections.ITEM_LIST) throw Stop(ErrorCode.STORAGE_NOT_FOUND)
                setValue(id, ListCodec.encodeHeader(title))
            }
        }
    }

    /**
     * Deletes a list: a tombstone on its header (PROTOCOL.md section 12.4), then its items are collected by [sweep]
     * in bounded batches. Items the partner adds to it meanwhile become orphans, which a later sweep collects.
     */
    suspend fun deleteList(id: MessageId): Outcome<Unit> {
        val removed = write {
            change { if (item(id)?.type == ListCollections.ITEM_LIST) remove(id) }
        }
        if (removed is Outcome.Success) sweep()
        return removed
    }

    /**
     * Appends [text] (trimmed) to [list] as [id]. Idempotent on [id]. STORAGE_NOT_FOUND when the list is gone,
     * PROTOCOL_INVALID_FIELD for text [ListText] refuses, PLATFORM_RESOURCE_EXHAUSTED at a bound.
     */
    suspend fun addEntry(list: MessageId, id: MessageId, text: String): Outcome<MessageId> =
        insertEntry(list, id, text, index = Int.MAX_VALUE)

    /** Inserts [text] at [index] of [list]'s shown items (clamped); see [addEntry]. */
    suspend fun insertEntry(list: MessageId, id: MessageId, text: String, index: Int): Outcome<MessageId> {
        val trimmed = text.trim()
        if (ListText.itemProblem(trimmed) != null) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        return write { current ->
            val shown = current.list(list)
            val full = (shown?.present ?: 0) >= limits.maxEntriesPerList ||
                current.presentEntries >= limits.maxEntriesTotal
            val order = shown?.entries?.map { it.id }.orEmpty()
            change {
                when {
                    item(id) != null -> Unit
                    item(list)?.type != ListCollections.ITEM_LIST -> throw Stop(ErrorCode.STORAGE_NOT_FOUND)
                    full -> throw Stop(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
                    else -> {
                        add(id, ListCollections.ITEM_ENTRY)
                        setValue(id, ListCodec.encodeEntry(EntryValue(list, trimmed)))
                        place(order, id, index.coerceIn(0, order.size))
                    }
                }
            }.map { id }
        }
    }

    /** Changes a present item's text; its list and checked state stay. Does not re-add it. */
    suspend fun editEntry(id: MessageId, text: String): Outcome<Unit> {
        val trimmed = text.trim()
        if (ListText.itemProblem(trimmed) != null) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        return write {
            change {
                val current = entry(id)
                setValue(id, ListCodec.encodeEntry(EntryValue(current.list, trimmed)))
            }
        }
    }

    /** Checks or unchecks a present item: its own register, so a concurrent rename is kept too. */
    suspend fun setChecked(id: MessageId, checked: Boolean): Outcome<Unit> = write {
        change {
            entry(id)
            val register = ListCollections.checkIdOf(id)
            when (item(register)?.type) {
                null -> add(register, ListCollections.ITEM_CHECK)
                ListCollections.ITEM_CHECK -> Unit
                // An identifier the partner made collide with another kind of item: refused, nothing written.
                else -> throw Stop(ErrorCode.PROTOCOL_INVALID_FIELD)
            }
            setValue(register, ListCodec.encodeCheck(checked))
        }
    }

    /**
     * Moves a present item of [list] to [index] of the list's shown items without it (clamped): one position write,
     * or a respaced window when the neighbours' keys leave no room. A move concurrent with the partner's keeps the
     * later; a move concurrent with a deletion leaves the item deleted.
     */
    suspend fun moveEntry(list: MessageId, id: MessageId, index: Int): Outcome<Unit> = write { current ->
        val order = current.list(list)?.entries?.map { it.id }?.filter { it != id }.orEmpty()
        change {
            entry(id)
            place(order, id, index.coerceIn(0, order.size))
        }
    }

    /** Moves an item one place up (-1) or down (+1) in its list; nothing at either end. */
    suspend fun moveBy(list: MessageId, id: MessageId, step: Int): Outcome<Unit> {
        val shown = snapshot.firstOrTimeout()?.list(list) ?: return failure(ErrorCode.STORAGE_NOT_FOUND)
        val at = shown.entries.indexOfFirst { it.id == id }
        if (at < 0) return failure(ErrorCode.STORAGE_NOT_FOUND)
        val target = at + step
        if (target !in shown.entries.indices) return Outcome.Success(Unit)
        return moveEntry(list, id, target)
    }

    /** Removes an item and its checked register; nothing when it is already gone. */
    suspend fun removeEntry(id: MessageId): Outcome<Unit> = write {
        change {
            if (item(id)?.type == ListCollections.ITEM_ENTRY) remove(id)
            val register = ListCollections.checkIdOf(id)
            if (item(register)?.type == ListCollections.ITEM_CHECK) remove(register)
        }
    }

    /**
     * Collects orphans (items of a deleted list, checked registers of a deleted item) in batches of [SWEEP_BATCH],
     * at most [SWEEP_ROUNDS] batches, each orphan checked again inside its transaction, and returns how many were
     * removed. Safe on both phones at once: removing twice is harmless. O(rounds · n).
     */
    suspend fun sweep(): Outcome<Int> {
        var removed = 0
        repeat(SWEEP_ROUNDS) {
            val round = write { current ->
                val batch = current.orphans.take(SWEEP_BATCH)
                var count = 0
                change { count = batch.count { collect(it) } }.map { count }
            }
            when (round) {
                is Outcome.Failure -> return if (removed > 0) Outcome.Success(removed) else round
                is Outcome.Success -> if (round.value == 0) return Outcome.Success(removed) else removed += round.value
            }
        }
        return Outcome.Success(removed)
    }

    // ---- Inside a change --------------------------------------------------------------------------------------------

    private fun SharedWriter.collect(orphan: ListsSnapshot.Orphan): Boolean {
        val owner = orphan.list
        if (owner == null) {
            // A checked register: an orphan while its entry is absent.
            val gone = item(orphan.id)?.type == ListCollections.ITEM_CHECK &&
                item(ListCollections.checkIdOf(orphan.id)) == null
            if (gone) remove(orphan.id)
            return gone
        }
        val gone = item(orphan.id)?.type == ListCollections.ITEM_ENTRY && item(owner) == null
        if (gone) {
            remove(orphan.id)
            val register = ListCollections.checkIdOf(orphan.id)
            if (item(register)?.type == ListCollections.ITEM_CHECK) remove(register)
        }
        return gone
    }

    /** The present entry [id]'s value; STORAGE_NOT_FOUND when gone, PROTOCOL_INVALID_FIELD when unreadable. */
    private fun SharedWriter.entry(id: MessageId): EntryValue {
        val current = item(id)?.takeIf { it.type == ListCollections.ITEM_ENTRY }
            ?: throw Stop(ErrorCode.STORAGE_NOT_FOUND)
        return current.value?.let(ListCodec::decodeEntry) ?: throw Stop(ErrorCode.PROTOCOL_INVALID_FIELD)
    }

    /** A key after the list header [after] (null: the first list). */
    private fun SharedWriter.keyAfter(after: MessageId?): String {
        val low = after?.let { item(it)?.position }
        return engine.positionBetween(low, null) ?: throw Stop(NO_ROOM)
    }

    /**
     * Puts [id] at [index] of [order] (the list without it): a key between its neighbours, or, when none fits, fresh
     * keys for a window around the spot (8, then 16, 32 and [RESPACE_MAX] items) between the keys just outside it.
     * Neighbours with equal or crossed keys (both phones placed items at one spot at once) use the next distinct
     * key as the upper bound, as `SharedList` does. O(w log w · k) for a window of w and keys of k characters.
     */
    private fun SharedWriter.place(order: List<MessageId>, id: MessageId, index: Int) {
        val low = order.getOrNull(index - 1)?.let { position(it) }
        val high = order.getOrNull(index)?.let { position(it) }
        val key = engine.positionBetween(low, upperBound(low, high))
        if (key != null) return setPosition(id, key)
        val arranged = ArrayList(order).apply { add(index, id) }
        var span = RESPACE_START
        while (true) {
            val window = ListKeys.window(arranged.size, index, span)
            val outerLow = arranged.getOrNull(window.first - 1)?.let { position(it) }
            val outerHigh = arranged.getOrNull(window.last + 1)?.let { position(it) }
            val upper = upperBound(outerLow, outerHigh)
            val keys = ListKeys.spread(outerLow, upper, window.count(), engine::positionBetween)
            if (keys != null) {
                window.forEachIndexed { i, at -> setPosition(arranged[at], keys[i]) }
                return
            }
            if (window.count() >= arranged.size || span >= RESPACE_MAX) throw Stop(NO_ROOM)
            span = minOf(span * 2, RESPACE_MAX)
        }
    }

    private fun SharedWriter.position(id: MessageId): String? =
        (item(id) ?: throw Stop(ErrorCode.STORAGE_NOT_FOUND)).position

    private fun SharedWriter.upperBound(low: String?, high: String?): String? =
        if (low != null && high != null && low >= high) positionAfter(low) else high

    // ---- Plumbing ---------------------------------------------------------------------------------------------------

    private suspend fun change(block: SharedWriter.() -> Unit): Outcome<Unit> = try {
        engine.change(ListCollections.lists, block = block)
    } catch (stop: Stop) {
        failure(stop.code)
    }

    /** Serialized, bounded in time, and given a fresh snapshot to check bounds and neighbours against. */
    private suspend fun <T> write(block: suspend (ListsSnapshot) -> Outcome<T>): Outcome<T> =
        withTimeoutOrNull(WRITE_TIMEOUT_MILLIS) {
            writes.withLock { block(snapshot.first()) }
        } ?: failure(ErrorCode.STORAGE_IO)

    private suspend fun Flow<ListsSnapshot>.firstOrTimeout(): ListsSnapshot? =
        withTimeoutOrNull(WRITE_TIMEOUT_MILLIS) { first() }

    // Thrown inside the change's transaction so that it rolls back.
    private class Stop(val code: ErrorCode) : RuntimeException(null, null, false, false)

    companion object {
        /** A write waits at most this long for the lock and storage. */
        const val WRITE_TIMEOUT_MILLIS = 10_000L

        /** Items read per snapshot: the engine's own item bound, which every honest state fits (ListLimits). */
        const val READ_LIMIT = SharedLimits.MAX_ITEMS

        /** Items a list may be created with in one change: a header and its items take 3 operations each. */
        const val MAX_TEMPLATE_ITEMS = (SharedLimits.MAX_CHANGE_OPS - 3) / 3

        /** Window sizes for respacing; the largest plus the insert's own operations fits one change. */
        const val RESPACE_START = 8
        const val RESPACE_MAX = SharedLimits.MAX_CHANGE_OPS - 4

        /** Orphans per change (an entry and its register: 2 operations each), and changes per sweep. */
        const val SWEEP_BATCH = SharedLimits.MAX_CHANGE_OPS / 2
        const val SWEEP_ROUNDS = 128

        private val NO_ROOM = ErrorCode.PLATFORM_RESOURCE_EXHAUSTED
    }
}
