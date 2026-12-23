package nook.core.storage.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index

/**
 * Shared collections (M5A, PROTOCOL.md section 12, ADR-066). Authors are relative to this phone: [SharedAuthor.MINE]
 * or [SharedAuthor.PARTNER]; the order used to break ties between equal clocks comes from the pairing (the
 * "shared.rank" setting), never from the table. Values may be personal: no entity prints them.
 */
object SharedAuthor {
    const val MINE = 0
    const val PARTNER = 1
}

/**
 * One collection's sync state: O(1) to read for a summary entry. [ownCounter]: this phone's highest counter; [held]:
 * the partner's operations applied, 1 to [held] contiguous; [partnerSeen]: the causal context of the partner's latest
 * operation (it never goes down); [acked]: the partner holds this phone's operations up to it; [clock]: the
 * collection's Lamport clock; [opCount] and [itemCount] enforce the collection bounds without counting rows.
 * [origin]: who created the collection (the partner may create at most half of the collection limit); [bytes]: the
 * stored size of its operations, for the storage budget of all shared tables together; [partnerClock]: the clock of
 * the partner's latest operation (an honest author's clocks only rise).
 */
@Entity(tableName = "shared_collection", primaryKeys = ["collection"])
data class SharedCollectionEntity(
    val collection: String,
    val type: Int,
    @ColumnInfo(name = "own_counter") val ownCounter: Long,
    val held: Long,
    @ColumnInfo(name = "partner_seen") val partnerSeen: Long,
    val acked: Long,
    val clock: Long,
    @ColumnInfo(name = "op_count") val opCount: Int,
    @ColumnInfo(name = "item_count") val itemCount: Int,
    val origin: Int,
    val bytes: Long,
    @ColumnInfo(name = "partner_clock") val partnerClock: Long,
)

/**
 * One operation (DATA_MODEL.md SharedOp). Primary key (collection, author, counter): counters are per author and per
 * collection (ADR-066), which is what makes a per-collection summary exact. The (collection, item) index serves
 * recomputing one item and collecting its tombstone.
 */
@Entity(
    tableName = "shared_op",
    primaryKeys = ["collection", "author", "counter"],
    indices = [Index(value = ["collection", "item"], name = "index_shared_op_collection_item")],
)
@Suppress("LongParameterList") // One value per column.
class SharedOpEntity(
    val collection: String,
    val author: Int,
    val counter: Long,
    val seen: Long,
    val clock: Long,
    val kind: Int,
    val item: String,
    @ColumnInfo(name = "item_type") val itemType: Int,
    val value: ByteArray?,
    val position: String?,
) {
    override fun toString(): String = "SharedOpEntity($kind, $author:$counter, redacted)"
}

/**
 * One item's current state (DATA_MODEL.md SharedItem), derived from the operations and rebuildable from them. The
 * value and position registers keep the (clock, author) of the operation that set them; [addMine], [addPartner]: the
 * highest Add counter of each author; [clearedMine], [clearedPartner]: every operation at or below these counters
 * was cleared by a Remove. [deleted] is "no Add survives"; [gcPending]: tombstoned operations may still be collected;
 * [ops]: operations stored for the item after its last compaction (the per-item bound).
 */
@Entity(
    tableName = "shared_item",
    primaryKeys = ["collection", "item"],
    indices = [
        Index(value = ["collection", "deleted", "position", "item"], name = "index_shared_item_order"),
        Index(value = ["collection", "type"], name = "index_shared_item_type"),
        Index(value = ["collection", "gc_pending", "item"], name = "index_shared_item_gc"),
    ],
)
@Suppress("LongParameterList") // One value per column.
class SharedItemEntity(
    val collection: String,
    val item: String,
    val type: Int,
    val value: ByteArray?,
    @ColumnInfo(name = "value_clock") val valueClock: Long,
    @ColumnInfo(name = "value_author") val valueAuthor: Int,
    val position: String?,
    @ColumnInfo(name = "position_clock") val positionClock: Long,
    @ColumnInfo(name = "position_author") val positionAuthor: Int,
    @ColumnInfo(name = "add_mine") val addMine: Long,
    @ColumnInfo(name = "add_partner") val addPartner: Long,
    @ColumnInfo(name = "cleared_mine") val clearedMine: Long,
    @ColumnInfo(name = "cleared_partner") val clearedPartner: Long,
    val deleted: Boolean,
    @ColumnInfo(name = "gc_pending") val gcPending: Boolean,
    val ops: Int,
) {
    fun copy(
        type: Int = this.type,
        value: ByteArray? = this.value,
        valueClock: Long = this.valueClock,
        valueAuthor: Int = this.valueAuthor,
        position: String? = this.position,
        positionClock: Long = this.positionClock,
        positionAuthor: Int = this.positionAuthor,
        addMine: Long = this.addMine,
        addPartner: Long = this.addPartner,
        clearedMine: Long = this.clearedMine,
        clearedPartner: Long = this.clearedPartner,
        deleted: Boolean = this.deleted,
        gcPending: Boolean = this.gcPending,
        ops: Int = this.ops,
    ) = SharedItemEntity(
        collection, item, type, value, valueClock, valueAuthor, position, positionClock, positionAuthor, addMine,
        addPartner, clearedMine, clearedPartner, deleted, gcPending, ops,
    )

    /** Same materialized state (for rebuild checks); value bytes compared by content. */
    fun sameState(other: SharedItemEntity): Boolean = other.collection == collection && other.item == item &&
        other.type == type && other.position == position && other.deleted == deleted &&
        if (value == null) other.value == null else other.value?.contentEquals(value) == true

    override fun toString(): String = "SharedItemEntity(type=$type, deleted=$deleted, redacted)"
}
