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
    val origin = row.origin
    var bytes = row.bytes
    var partnerClock = row.partnerClock

    fun toEntity() = SharedCollectionEntity(
        collection, type, ownCounter, held, partnerSeen, acked, clock, opCount, itemCount, origin, bytes, partnerClock,
    )

    /** Counts a stored operation. */
    fun added(op: SharedOpEntity) {
        opCount++
        bytes += op.storedSize()
    }

    /** Uncounts a deleted operation. */
    fun removed(op: SharedOpEntity) {
        opCount--
        bytes -= op.storedSize()
    }

    companion object {
        fun empty(collection: String, type: Int, origin: Int) =
            CollectionState(SharedCollectionEntity(collection, type, 0, 0, 0, 0, 0, 0, 0, origin, 0, 0))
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
internal class Materializer(
    private val tx: SharedTx,
    private val rank: Int,
    /** This phone's own writes stop at [SharedLimits.MAX_ITEMS]; the partner's get headroom (ADR-066 item 8). */
    private val itemLimit: Int = SharedLimits.MAX_ITEMS,
) {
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
        if (existing == null && state.itemCount >= itemLimit) return Result.ItemLimit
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
                recompute(
                    item.copy(
                        clearedMine = maxOf(item.clearedMine, mine),
                        clearedPartner = maxOf(item.clearedPartner, partner)
                    )
                )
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
        // Each author's newest write per register: an older one by the same author can never win again (it happened
        // before the newer one, so any Remove clearing the newer one clears it too). This bounds what one item keeps,
        // whatever clocks a partner chooses (security review H1).
        val newest = HashMap<Pair<Int, Int>, Long>()
        for (op in ops) newest.merge(op.kind to op.author, op.counter, ::maxOf)
        var remaining = ops.size
        var pending = false
        for (op in ops) {
            val winner = when (op.kind) {
                OpKind.SetValue.id -> valueWinner
                OpKind.SetPosition.id -> positionWinner
                else -> null
            }
            if (!dead(item, op, newest, winner)) continue
            if (op.author == SharedAuthor.PARTNER || op.counter <= state.acked) {
                tx.deleteOp(state.collection, op.author, op.counter)
                state.removed(op)
                remaining--
            } else {
                pending = true
            }
        }
        if (remaining == 0 && item.deleted) {
            tx.deleteItem(state.collection, itemId)
            state.itemCount--
        } else if (item.gcPending != pending || item.ops != remaining) {
            tx.putItem(item.copy(gcPending = pending, ops = remaining))
        }
    }

    /**
     * True when [op] can never matter again: cleared, superseded by a newer write of its author and kind, or beaten by
     * the register's [winner]. A Remove is never superseded here: it stays until survives() says it clears nothing.
     */
    private fun dead(
        item: SharedItemEntity,
        op: SharedOpEntity,
        newest: Map<Pair<Int, Int>, Long>,
        winner: SharedOpEntity?,
    ): Boolean {
        val superseded = op.kind != OpKind.Remove.id && op.counter < (newest[op.kind to op.author] ?: 0)
        val beaten = winner != null && op !== winner && before(op, winner)
        return !survives(item, op) || superseded || beaten
    }

    /** Recomputes both registers from the surviving operations (after a Remove cleared some). */
    private fun recompute(item: SharedItemEntity): SharedItemEntity {
        var result = item.copy(
            value = null,
            valueClock = 0,
            valueAuthor = 0,
            position = null,
            positionClock = 0,
            positionAuthor = 0
        )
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
            clearedPartner = 0, deleted = true, gcPending = false, ops = 0,
        )
    }
}

/** Bytes an operation takes in storage, for the shared storage budget (an estimate with a fixed row overhead). */
internal fun SharedOpEntity.storedSize(): Long =
    SharedLimits.OP_OVERHEAD_BYTES + (value?.size ?: 0) + (position?.length ?: 0)
