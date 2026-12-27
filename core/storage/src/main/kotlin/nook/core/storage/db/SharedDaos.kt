package nook.core.storage.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** Setting keys of shared collections (M5A); pairing-scoped, so they are reset with the partner (PairingDao). */
object SharedSettingKeys {
    /** This phone's author rank in the pairing (0 or 1): breaks ties between equal Lamport clocks (ADR-066). */
    const val RANK = "shared.rank"

    /**
     * This phone's records of received sealed letters (phase and pinned opening instant, ADR-089): identifiers of the
     * pairing's letters, so they end with it. The sealed clock guard's state (`sealed.clock`) is the phone's own and
     * stays.
     */
    const val SEALED_RECORDS = "sealed.records"

    /**
     * This phone's daily question records (ADR-095): the opening (nonce and answer) of each of its commitments and the
     * partner's pinned commitment. Personal content of the pairing, so it ends with it.
     */
    const val DAILY_RECORDS = "daily.records"

    /**
     * This phone's game openings (ADR-099): the nonce and pick behind each of its "Would you rather" commitments until
     * revealed. Personal content of the pairing, so it ends with it.
     */
    const val GAME_OPENINGS = "games.openings"

    /**
     * Set by a partner-assisted restore of shared collections (ADR-103) when this phone's [RANK] (which orders equal
     * clocks, and so the compacted state) is the opposite of the session's offerer rank: the new phone's identity may
     * sort the other way round, yet the pairing's tie-break order must never change.
     */
    const val RANK_FLIP = "shared.rank_flip"

    val PAIRING_SCOPED = listOf(RANK, SEALED_RECORDS, DAILY_RECORDS, GAME_OPENINGS, RANK_FLIP)
}

/**
 * Shared collections storage (M5A, DATA_MODEL.md). The blocking functions run inside the shared engine's
 * transactions (an operation and the item state it produces commit together); the flows are for screens. Every
 * query is a primary-key or index lookup; complexities are stated per function.
 */
// One DAO for the three shared tables: the engine's transaction needs them together.
@Suppress("TooManyFunctions")
@Dao
interface SharedDao {
    /** O(log c). */
    @Query("SELECT * FROM shared_collection WHERE collection = :collection")
    fun collection(collection: String): SharedCollectionEntity?

    @Upsert
    fun putCollection(collection: SharedCollectionEntity)

    /** Collections after [after] in key order, for a paged summary. O(limit + log c). */
    @Query("SELECT * FROM shared_collection WHERE collection > :after ORDER BY collection LIMIT :limit")
    fun collectionsAfter(after: String, limit: Int): List<SharedCollectionEntity>

    /** O(c), c bounded by the collection limit. */
    @Query("SELECT COUNT(*) FROM shared_collection")
    fun collectionCount(): Int

    /** Collections the partner created. O(c), c bounded by the collection limit. */
    @Query("SELECT COUNT(*) FROM shared_collection WHERE origin = 1")
    fun partnerCollectionCount(): Int

    /** Stored size of every shared operation. O(c), c bounded by the collection limit. */
    @Query("SELECT COALESCE(SUM(bytes), 0) FROM shared_collection")
    fun totalBytes(): Long

    /** O(log n). -1 when the operation exists already. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertOp(op: SharedOpEntity): Long

    /** O(log n). */
    @Query("SELECT * FROM shared_op WHERE collection = :collection AND author = :author AND counter = :counter")
    fun op(collection: String, author: Int, counter: Long): SharedOpEntity?

    /** This phone's operations after [after], in counter order: a primary-key range, O(limit + log n). */
    @Query(
        """
        SELECT * FROM shared_op WHERE collection = :collection AND author = 0 AND counter > :after
        ORDER BY counter LIMIT :limit
        """,
    )
    fun ownOpsAfter(collection: String, after: Long, limit: Int): List<SharedOpEntity>

    /** One item's operations: O(k + log n) for k operations of the item (bounded by compaction). */
    @Query("SELECT * FROM shared_op WHERE collection = :collection AND item = :item")
    fun itemOps(collection: String, item: String): List<SharedOpEntity>

    /** Every operation of a collection (rebuild and tests): O(n). */
    @Query("SELECT * FROM shared_op WHERE collection = :collection ORDER BY author, counter")
    fun allOps(collection: String): List<SharedOpEntity>

    /** O(log n). */
    @Query("DELETE FROM shared_op WHERE collection = :collection AND author = :author AND counter = :counter")
    fun deleteOp(collection: String, author: Int, counter: Long): Int

    /** O(log n). */
    @Query("SELECT * FROM shared_item WHERE collection = :collection AND item = :item")
    fun item(collection: String, item: String): SharedItemEntity?

    @Upsert
    fun putItem(item: SharedItemEntity)

    /** O(log n). */
    @Query("DELETE FROM shared_item WHERE collection = :collection AND item = :item")
    fun deleteItem(collection: String, item: String): Int

    /**
     * Items after [after] whose tombstoned operations may still be collected, in identifier order (a cursor, so a pass
     * that cannot collect some never sees them again): the gc index, O(limit + log n).
     */
    @Query(
        """
        SELECT * FROM shared_item WHERE collection = :collection AND gc_pending = 1 AND item > :after
        ORDER BY item LIMIT :limit
        """,
    )
    fun gcPending(collection: String, after: String, limit: Int): List<SharedItemEntity>

    /** The smallest position key after [after] among present items: the order index, O(log n). */
    @Query(
        """
        SELECT position FROM shared_item INDEXED BY index_shared_item_order
        WHERE collection = :collection AND deleted = 0 AND position > :after ORDER BY position LIMIT 1
        """,
    )
    fun positionAfter(collection: String, after: String): String?

    /** Every item of a collection, deleted ones too (rebuild and tests): O(n). */
    @Query("SELECT * FROM shared_item WHERE collection = :collection ORDER BY item")
    fun allItems(collection: String): List<SharedItemEntity>

    /**
     * The present items of a collection in list order (position key, then identifier; items without a position
     * first): the order index, O(limit + log n).
     */
    @Query(
        """
        SELECT * FROM shared_item INDEXED BY index_shared_item_order
        WHERE collection = :collection AND deleted = 0 ORDER BY position, item LIMIT :limit
        """,
    )
    fun visibleItems(collection: String, limit: Int): Flow<List<SharedItemEntity>>

    /** [visibleItems] read once, inside the caller's transaction (ADR-110 amendment). O(limit + log n). */
    @Query(
        """
        SELECT * FROM shared_item INDEXED BY index_shared_item_order
        WHERE collection = :collection AND deleted = 0 ORDER BY position, item LIMIT :limit
        """,
    )
    fun presentItems(collection: String, limit: Int): List<SharedItemEntity>

    /**
     * The present items of a collection in reverse list order: for a collection without position keys, the newest
     * identifier first (identifiers start with their creation time). The order index read backwards, O(limit + log n).
     */
    @Query(
        """
        SELECT * FROM shared_item INDEXED BY index_shared_item_order
        WHERE collection = :collection AND deleted = 0 ORDER BY position DESC, item DESC LIMIT :limit
        """,
    )
    fun latestItems(collection: String, limit: Int): Flow<List<SharedItemEntity>>

    @Query("SELECT value FROM setting WHERE `key` = :key")
    fun setting(key: String): String?

    /**
     * The verified partner's pairing as an opaque stamp (identity hash, pairing time and pairing epoch), or null
     * without a verified partner: equal stamps mean the same pairing (ADR-108 amendment 2, ADR-066). O(1).
     */
    @Query(
        "SELECT identity_hash || ':' || paired_at || ':' || $CURRENT_EPOCH FROM partner " +
            "WHERE id = 1 AND verification_state = 'Verified'",
    )
    fun pairingStamp(): String?

    @Upsert
    fun putSetting(setting: SettingEntity)

    /** O(log s). */
    @Query("DELETE FROM setting WHERE `key` = :key")
    fun deleteSetting(key: String): Int

    /** A restore's export (ADR-103): items after [after] in identifier order, deleted ones too. O(limit + log n). */
    @Query("SELECT * FROM shared_item WHERE collection = :collection AND item > :after ORDER BY item LIMIT :limit")
    fun itemsAfter(collection: String, after: String, limit: Int): List<SharedItemEntity>

    /** A restore's export (ADR-103): one author's operations after [after]: a primary-key range, O(limit + log n). */
    @Query(
        """
        SELECT * FROM shared_op WHERE collection = :collection AND author = :author AND counter > :after
        ORDER BY counter LIMIT :limit
        """,
    )
    fun opsAfter(collection: String, author: Int, after: Long, limit: Int): List<SharedOpEntity>

    /** A restore's import starting a collection afresh (ADR-103): its operations go. O(k + log n). */
    @Query("DELETE FROM shared_op WHERE collection = :collection")
    fun deleteCollectionOps(collection: String): Int

    /** As [deleteCollectionOps], for its items. O(k + log n). */
    @Query("DELETE FROM shared_item WHERE collection = :collection")
    fun deleteCollectionItems(collection: String): Int

    /** As [deleteCollectionOps], for its row. O(log c). */
    @Query("DELETE FROM shared_collection WHERE collection = :collection")
    fun deleteCollectionRow(collection: String): Int
}
