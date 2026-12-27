package nook.core.shared

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext
import nook.core.common.platform.DispatcherProvider
import nook.core.common.result.Outcome
import nook.core.storage.StorageSession
import nook.core.storage.db.NookDatabase
import nook.core.storage.db.SettingEntity
import nook.core.storage.db.SharedCollectionEntity
import nook.core.storage.db.SharedDao
import nook.core.storage.db.SharedItemEntity
import nook.core.storage.db.SharedOpEntity

/**
 * One atomic piece of shared-collections storage work (M5A). Every call is blocking and runs inside the transaction
 * [SharedStore.transaction] opened: an operation, the item state it produces and the collection's counters commit
 * together or not at all, so the materialized state never disagrees with the log.
 */
// One storage seam for the engine: splitting it would split the transaction.
@Suppress("TooManyFunctions")
interface SharedTx {
    fun collection(collection: String): SharedCollectionEntity?

    fun putCollection(collection: SharedCollectionEntity)

    /** Collections after [after] in key order. O(limit + log c). */
    fun collectionsAfter(after: String, limit: Int): List<SharedCollectionEntity>

    fun collectionCount(): Int

    /** Collections the partner created. O(c). */
    fun partnerCollectionCount(): Int

    /** Stored size of all shared operations (the storage budget). O(c). */
    fun totalBytes(): Long

    /** False when the operation exists already. O(log n). */
    fun insertOp(op: SharedOpEntity): Boolean

    fun op(collection: String, author: Int, counter: Long): SharedOpEntity?

    /** This phone's operations after [after] in counter order. O(limit + log n). */
    fun ownOpsAfter(collection: String, after: Long, limit: Int): List<SharedOpEntity>

    /** O(k + log n) for the k operations of one item. */
    fun itemOps(collection: String, item: String): List<SharedOpEntity>

    fun deleteOp(collection: String, author: Int, counter: Long)

    fun item(collection: String, item: String): SharedItemEntity?

    fun putItem(item: SharedItemEntity)

    fun deleteItem(collection: String, item: String)

    /** Items with collectable tombstones. O(limit + log n). */
    fun gcPending(collection: String, after: String, limit: Int): List<SharedItemEntity>

    /** The smallest position key after [after] among present items, or null. O(log n). */
    fun positionAfter(collection: String, after: String): String?

    fun setting(key: String): String?

    fun putSetting(key: String, value: String)

    fun deleteSetting(key: String)

    /**
     * The verified partner's pairing as an opaque stamp; null without a verified partner. Two equal stamps mean the
     * same pairing: a new pairing has a new pairing time, and an unpairing advances the epoch. O(1).
     */
    fun pairingStamp(): String?

    /**
     * Present items of [collection] in list order, at most [limit], read inside this transaction (ADR-110 amendment):
     * unlike [SharedStore.visibleItems], a locked or failing store is a typed failure, never an empty list.
     * O(limit + log n).
     */
    fun presentItems(collection: String, limit: Int): List<SharedItemEntity>

    /** A restore's export (ADR-103): items after [after] in identifier order, deleted ones too. O(limit + log n). */
    fun itemsAfter(collection: String, after: String, limit: Int): List<SharedItemEntity>

    /** A restore's export (ADR-103): [author]'s operations after [after] in counter order. O(limit + log n). */
    fun opsAfter(collection: String, author: Int, after: Long, limit: Int): List<SharedOpEntity>

    /** A restore's import starting [collection] afresh (ADR-103): its row, items and operations go. O(k + log n). */
    fun deleteCollection(collection: String)
}

/** Where shared collections live. STORAGE_LOCKED while storage is locked; a throwing block rolls back. */
interface SharedStore {
    suspend fun <T> transaction(block: (SharedTx) -> T): Outcome<T>

    /** Present items of [collection] in list order, at most [limit]; empty while storage is locked. */
    fun visibleItems(collection: String, limit: Int): Flow<List<SharedItemEntity>>

    /** Present items of [collection] in reverse list order, at most [limit]; empty while storage is locked. */
    fun latestItems(collection: String, limit: Int): Flow<List<SharedItemEntity>>
}

/** The encrypted database (SQLCipher through Room): one Room transaction per call, on the IO dispatcher. */
@OptIn(ExperimentalCoroutinesApi::class)
class RoomSharedStore(private val session: StorageSession, private val dispatchers: DispatcherProvider) : SharedStore {
    override suspend fun <T> transaction(block: (SharedTx) -> T): Outcome<T> = session.withStorage { storage ->
        withContext(dispatchers.io) {
            val database = storage.database
            database.runInTransaction<T> { block(RoomSharedTx(database)) }
        }
    }

    override fun visibleItems(collection: String, limit: Int): Flow<List<SharedItemEntity>> =
        shown { it.visibleItems(collection, limit) }

    override fun latestItems(collection: String, limit: Int): Flow<List<SharedItemEntity>> =
        shown { it.latestItems(collection, limit) }

    private fun shown(query: (SharedDao) -> Flow<List<SharedItemEntity>>): Flow<List<SharedItemEntity>> =
        // Content follows contentShown (ADR-084): empty behind the lock screen even while a delivery hold runs.
        session.contentShown.flatMapLatest { unlocked ->
            if (!unlocked) {
                flowOf(emptyList())
            } else {
                flow {
                    when (val dao = session.withStorage { it.database.sharedDao() }) {
                        is Outcome.Failure -> emit(emptyList())
                        is Outcome.Success -> emitAll(query(dao.value))
                    }
                }.catch { emit(emptyList()) } // The database closed under the query (a lock): empty until unlock.
            }
        }
}

// Mirrors SharedTx one to one.
@Suppress("TooManyFunctions")
private class RoomSharedTx(database: NookDatabase) : SharedTx {
    private val dao: SharedDao = database.sharedDao()

    override fun collection(collection: String) = dao.collection(collection)

    override fun putCollection(collection: SharedCollectionEntity) = dao.putCollection(collection)

    override fun collectionsAfter(after: String, limit: Int) = dao.collectionsAfter(after, limit)

    override fun collectionCount() = dao.collectionCount()

    override fun partnerCollectionCount() = dao.partnerCollectionCount()

    override fun totalBytes() = dao.totalBytes()

    override fun insertOp(op: SharedOpEntity) = dao.insertOp(op) != -1L

    override fun op(collection: String, author: Int, counter: Long) = dao.op(collection, author, counter)

    override fun ownOpsAfter(collection: String, after: Long, limit: Int) = dao.ownOpsAfter(collection, after, limit)

    override fun itemOps(collection: String, item: String) = dao.itemOps(collection, item)

    override fun deleteOp(collection: String, author: Int, counter: Long) {
        dao.deleteOp(collection, author, counter)
    }

    override fun item(collection: String, item: String) = dao.item(collection, item)

    override fun putItem(item: SharedItemEntity) = dao.putItem(item)

    override fun deleteItem(collection: String, item: String) {
        dao.deleteItem(collection, item)
    }

    override fun gcPending(collection: String, after: String, limit: Int) = dao.gcPending(collection, after, limit)

    override fun positionAfter(collection: String, after: String) = dao.positionAfter(collection, after)

    override fun setting(key: String) = dao.setting(key)

    override fun pairingStamp(): String? = dao.pairingStamp()

    override fun putSetting(key: String, value: String) = dao.putSetting(SettingEntity(key, value))

    override fun deleteSetting(key: String) {
        dao.deleteSetting(key)
    }

    override fun presentItems(collection: String, limit: Int) = dao.presentItems(collection, limit)

    override fun itemsAfter(collection: String, after: String, limit: Int) = dao.itemsAfter(collection, after, limit)

    override fun opsAfter(collection: String, author: Int, after: Long, limit: Int) =
        dao.opsAfter(collection, author, after, limit)

    override fun deleteCollection(collection: String) {
        dao.deleteCollectionOps(collection)
        dao.deleteCollectionItems(collection)
        dao.deleteCollectionRow(collection)
    }
}
