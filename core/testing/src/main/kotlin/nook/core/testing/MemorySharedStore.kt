package nook.core.testing

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.shared.SharedStore
import nook.core.shared.SharedTx
import nook.core.storage.db.SharedAuthor
import nook.core.storage.db.SharedCollectionEntity
import nook.core.storage.db.SharedItemEntity
import nook.core.storage.db.SharedOpEntity
import nook.core.storage.db.SharedSettingKeys
import java.util.TreeMap

/**
 * The shared tables in memory with the same keys, orders and rules as SharedDaos.kt, and real transactions: a
 * throwing block leaves nothing behind. It survives a "process death" (a new engine over the same store).
 */
class MemorySharedStore : SharedStore {
    private val mutex = Mutex()
    private var collections = TreeMap<String, SharedCollectionEntity>()
    private var ops = TreeMap<Triple<String, Int, Long>, SharedOpEntity>(OP_ORDER)
    private var items = TreeMap<Pair<String, String>, SharedItemEntity>(compareBy({ it.first }, { it.second }))
    private var settings = HashMap<String, String>()
    private val changes = MutableStateFlow(0)
    var locked = false

    /**
     * What [SharedTx.pairingStamp] reads: the verified partner's pairing, null without one. A test changes it to stand
     * for an unpairing (null) or a new pairing.
     */
    @Volatile
    var pairing: String? = "verified-partner"

    /** Transactions run (committed or not): lets tests bound the engine's work. */
    var transactions = 0
        private set

    override suspend fun <T> transaction(block: (SharedTx) -> T): Outcome<T> = mutex.withLock {
        transactions++
        if (locked) return@withLock failure(ErrorCode.STORAGE_LOCKED)
        val savedCollections = TreeMap(collections)
        val savedOps = TreeMap(ops)
        val savedItems = TreeMap(items)
        val savedSettings = HashMap(settings)
        try {
            // As Room's invalidation: the item queries re-emit only after a transaction that wrote items.
            val tx = Tx()
            Outcome.Success(block(tx)).also { if (tx.itemsWritten) changes.value++ }
        } catch (@Suppress("TooGenericExceptionCaught") error: RuntimeException) {
            // As a database transaction: whatever the block throws (a Refused write included) rolls everything back.
            collections = savedCollections
            ops = savedOps
            items = savedItems
            settings = savedSettings
            throw error
        }
    }

    override fun visibleItems(collection: String, limit: Int): Flow<List<SharedItemEntity>> =
        changes.map { visible(collection).take(limit) }

    override fun latestItems(collection: String, limit: Int): Flow<List<SharedItemEntity>> =
        changes.map { visible(collection).asReversed().take(limit) }

    /** Present items in the order the Room query gives (position with nulls first, then identifier). */
    fun visible(collection: String): List<SharedItemEntity> = items.values
        .filter { it.collection == collection && !it.deleted }
        .sortedWith(compareBy<SharedItemEntity, String?>(nullsFirst()) { it.position }.thenBy { it.item })

    fun allItems(collection: String): List<SharedItemEntity> = items.values.filter { it.collection == collection }

    fun allOps(collection: String): List<SharedOpEntity> = ops.values.filter { it.collection == collection }

    fun row(collection: String): SharedCollectionEntity? = collections[collection]

    fun setting(key: String): String? = settings[key]

    /** As PairingDao.resetPairingData does for the shared tables: everything shared, and the rank, are gone. */
    suspend fun wipe() = mutex.withLock {
        collections.clear()
        ops.clear()
        items.clear()
        settings.remove(SharedSettingKeys.RANK)
        settings.remove(SharedSettingKeys.RANK_FLIP)
        changes.value++
    }

    /** Writes a collection row directly (tests that need a store already near a limit). */
    suspend fun seed(row: SharedCollectionEntity) = mutex.withLock { collections[row.collection] = row }

    @Suppress("TooManyFunctions")
    private inner class Tx : SharedTx {
        var itemsWritten = false

        override fun collection(collection: String) = collections[collection]

        override fun putCollection(collection: SharedCollectionEntity) {
            collections[collection.collection] = collection
        }

        override fun collectionsAfter(after: String, limit: Int) =
            collections.tailMap(after, false).values.take(limit)

        override fun collectionCount() = collections.size

        override fun partnerCollectionCount() = collections.values.count { it.origin == SharedAuthor.PARTNER }

        override fun totalBytes() = collections.values.sumOf { it.bytes }

        override fun insertOp(op: SharedOpEntity): Boolean {
            val key = Triple(op.collection, op.author, op.counter)
            if (ops.containsKey(key)) return false
            ops[key] = op
            return true
        }

        override fun op(collection: String, author: Int, counter: Long) = ops[Triple(collection, author, counter)]

        override fun ownOpsAfter(collection: String, after: Long, limit: Int) =
            ops.subMap(Triple(collection, 0, after), false, Triple(collection, 0, Long.MAX_VALUE), true)
                .values.take(limit)

        override fun itemOps(collection: String, item: String) =
            ops.values.filter { it.collection == collection && it.item == item }

        override fun deleteOp(collection: String, author: Int, counter: Long) {
            ops.remove(Triple(collection, author, counter))
        }

        override fun item(collection: String, item: String) = items[collection to item]

        override fun putItem(item: SharedItemEntity) {
            items[item.collection to item.item] = item
            itemsWritten = true
        }

        override fun deleteItem(collection: String, item: String) {
            items.remove(collection to item)
            itemsWritten = true
        }

        override fun gcPending(collection: String, after: String, limit: Int) =
            items.values.filter { it.collection == collection && it.gcPending && it.item > after }.take(limit)

        override fun positionAfter(collection: String, after: String) = items.values
            .filter { it.collection == collection && !it.deleted && it.position != null && it.position!! > after }
            .minOfOrNull { it.position!! }

        override fun setting(key: String) = settings[key]

        override fun pairingStamp(): String? = pairing

        override fun putSetting(key: String, value: String) {
            settings[key] = value
        }

        override fun deleteSetting(key: String) {
            settings.remove(key)
        }

        override fun presentItems(collection: String, limit: Int) = visible(collection).take(limit)

        override fun itemsAfter(collection: String, after: String, limit: Int) =
            items.subMap(collection to after, false, collection to "\uFFFF", true).values.take(limit)

        override fun opsAfter(collection: String, author: Int, after: Long, limit: Int) =
            ops.subMap(Triple(collection, author, after), false, Triple(collection, author, Long.MAX_VALUE), true)
                .values.take(limit)

        override fun deleteCollection(collection: String) {
            ops.keys.removeIf { it.first == collection }
            items.keys.removeIf { it.first == collection }
            itemsWritten = true
            collections.remove(collection)
        }
    }

    private companion object {
        val OP_ORDER: Comparator<Triple<String, Int, Long>> =
            compareBy<Triple<String, Int, Long>>({ it.first }, { it.second }, { it.third })
    }
}
