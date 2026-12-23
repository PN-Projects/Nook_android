package nook.core.shared

import nook.core.protocol.shared.OpKind
import nook.core.storage.db.SharedAuthor
import nook.core.storage.db.SharedCollectionEntity
import nook.core.storage.db.SharedItemEntity
import nook.core.storage.db.SharedOpEntity

/** One collection's row, changed in place during a transaction and written back once at its end. */
internal class CollectionState(row: SharedCollectionEntity) {
    val collection = row.collection
    val type = row.type
    var ownCounter = row.ownCounter
    var held = row.held
    var partnerSeen = row.partnerSeen
    var acked = row.acked
    var clock = row.clock
    var opCount = row.opCount
    var itemCount = row.itemCount

    fun toEntity() = SharedCollectionEntity(
        collection, type, ownCounter, held, partnerSeen, acked, clock, opCount, itemCount,
    )

    companion object {
        fun empty(collection: String, type: Int) =
            CollectionState(SharedCollectionEntity(collection, type, 0, 0, 0, 0, 0, 0, 0))
    }
}

/**
 * The conflict rules (PROTOCOL.md section 12.1, ADR-066), applied one stored operation at a time inside the
 * transaction that stored it. Operations arrive in a causal order, which the protocol guarantees: a phone applies its
 * own when it writes them and the partner's in counter order, and an operation is only ever written after the ones it
 * has seen. Within that, the result depends only on the set of operations, never on their interleaving (repeats are
 * recognised by counter before they get here):
 *
 * - An operation `a` happened before `b` when both have one author and `a.counter < b.counter`, or when `b`'s author
 *   had applied it (`a.counter <= b.seen`). Two people need no more than these two numbers.
 * - Remove clears every operation that happened before it: per author, the item keeps the highest cleared counter.
 * - Add-wins presence: an item is present while an Add survives (a remove concurrent with an add loses).
 * - Value and position are last-writer-wins registers over the surviving operations: highest (clock, author rank).
 *
 * Compaction ([collect]) deletes operations that can never matter again (cleared ones, older Adds of one author,
 * register writes that happened before the current winner). This phone's own operations are kept until the partner
 * acknowledged them, because the partner may still need them; the partner's are never needed back. A deleted item
 * row with no operations left is gone; every later operation is above its cleared counters, so nothing is lost.
 */
internal class Materializer(private val tx: SharedTx, private val rank: Int) {
    sealed interface Result {
        data object Applied : Result

        /** An Add names a different item type than the item has: the operation is refused. */
        data object TypeConflict : Result

        /** A new item would exceed [SharedLimits.MAX_ITEMS]. */
        data object ItemLimit : Result
    }

    private fun rankOf(author: Int) = if (author == SharedAuthor.MINE) rank else 1 - rank

    private fun newer(clock: Long, author: Int, thanClock: Long, thanAuthor: Int): Boolean =
        thanClock == 0L || clock > thanClock || (clock == thanClock && rankOf(author) > rankOf(thanAuthor))

    /** Applies [op], which the caller has just stored (and counted). */
    fun apply(state: CollectionState, op: SharedOpEntity): Result {
        val existing = tx.item(state.collection, op.item)
        if (existing == null && state.itemCount >= SharedLimits.MAX_ITEMS) return Result.ItemLimit
        var item = existing ?: emptyItem(state.collection, op.item)
        item = when (OpKind.entries.first { it.id == op.kind }) {
            OpKind.Add -> {
                if (item.type != 0 && item.type != op.itemType) return Result.TypeConflict
                if (op.author == SharedAuthor.MINE) {
                    item.copy(type = op.itemType, addMine = maxOf(item.addMine, op.counter))
                } else {
                    item.copy(type = op.itemType, addPartner = maxOf(item.addPartner, op.counter))
                }
            }
            OpKind.Remove -> {
                val mine = if (op.author == SharedAuthor.MINE) op.counter else op.seen
                val partner = if (op.author == SharedAuthor.MINE) op.seen else op.counter
                recompute(item.copy(clearedMine = maxOf(item.clearedMine, mine),
                    clearedPartner = maxOf(item.clearedPartner, partner)))
            }
            OpKind.SetValue -> if (survives(item, op) &&
                newer(op.clock, op.author, item.valueClock, item.valueAuthor)
            ) {
                item.copy(value = op.value, valueClock = op.clock, valueAuthor = op.author)
            } else {
                item
            }
            OpKind.SetPosition -> if (survives(item, op) &&
                newer(op.clock, op.author, item.positionClock, item.positionAuthor)
            ) {
                item.copy(position = op.position, positionClock = op.clock, positionAuthor = op.author)
            } else {
                item
            }
        }
        if (existing == null) state.itemCount++
        tx.putItem(item.copy(deleted = !present(item)))
        collect(state, op.item)
        return Result.Applied
    }

    /**
     * Deletes what can never matter again for one item (see the class comment); keeps the item's tombstone flag while
     * some of this phone's dead operations still wait for the partner's acknowledgment. O(k) for k item operations.
     */
    fun collect(state: CollectionState, itemId: String) {
        val item = tx.item(state.collection, itemId) ?: return
        val ops = tx.itemOps(state.collection, itemId)
        val valueWinner = winner(ops, OpKind.SetValue, item.valueClock, item.valueAuthor)
        val positionWinner = winner(ops, OpKind.SetPosition, item.positionClock, item.positionAuthor)
        var remaining = ops.size
        var pending = false
        for (op in ops) {
            val dead = !survives(item, op) || when (op.kind) {
                OpKind.Add.id -> op.counter < (if (op.author == SharedAuthor.MINE) item.addMine else item.addPartner)
                OpKind.SetValue.id -> valueWinner != null && op !== valueWinner && before(op, valueWinner)
                OpKind.SetPosition.id -> positionWinner != null && op !== positionWinner && before(op, positionWinner)
                else -> false
            }
            if (!dead) continue
            if (op.author == SharedAuthor.PARTNER || op.counter <= state.acked) {
                tx.deleteOp(state.collection, op.author, op.counter)
                state.opCount--
                remaining--
            } else {
                pending = true
            }
        }
        if (remaining == 0 && item.deleted) {
            tx.deleteItem(state.collection, itemId)
            state.itemCount--
        } else if (item.gcPending != pending) {
            tx.putItem(item.copy(gcPending = pending))
        }
    }

    /** Recomputes both registers from the surviving operations (after a Remove cleared some). */
    private fun recompute(item: SharedItemEntity): SharedItemEntity {
        var result = item.copy(value = null, valueClock = 0, valueAuthor = 0, position = null, positionClock = 0,
            positionAuthor = 0)
        for (op in tx.itemOps(item.collection, item.item)) {
            if (!survives(result, op)) continue
            if (op.kind == OpKind.SetValue.id && newer(op.clock, op.author, result.valueClock, result.valueAuthor)) {
                result = result.copy(value = op.value, valueClock = op.clock, valueAuthor = op.author)
            }
            if (op.kind == OpKind.SetPosition.id &&
                newer(op.clock, op.author, result.positionClock, result.positionAuthor)
            ) {
                result = result.copy(position = op.position, positionClock = op.clock, positionAuthor = op.author)
            }
        }
        return result
    }

    private fun survives(item: SharedItemEntity, op: SharedOpEntity): Boolean =
        op.counter > if (op.author == SharedAuthor.MINE) item.clearedMine else item.clearedPartner

    private fun present(item: SharedItemEntity): Boolean =
        item.addMine > item.clearedMine || item.addPartner > item.clearedPartner

    private fun winner(ops: List<SharedOpEntity>, kind: OpKind, clock: Long, author: Int): SharedOpEntity? =
        if (clock == 0L) null else ops.firstOrNull { it.kind == kind.id && it.clock == clock && it.author == author }

    companion object {
        /** [a] happened before [b] (see the class comment). */
        fun before(a: SharedOpEntity, b: SharedOpEntity): Boolean =
            if (a.author == b.author) a.counter < b.counter else a.counter <= b.seen

        fun emptyItem(collection: String, item: String) = SharedItemEntity(
            collection = collection, item = item, type = 0, value = null, valueClock = 0, valueAuthor = 0,
            position = null, positionClock = 0, positionAuthor = 0, addMine = 0, addPartner = 0, clearedMine = 0,
            clearedPartner = 0, deleted = true, gcPending = false,
        )
    }
}
