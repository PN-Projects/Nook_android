package nook.core.history

import kotlinx.coroutines.withContext
import nook.core.common.platform.DispatcherProvider
import nook.core.common.result.Outcome
import nook.core.storage.StorageSession
import nook.core.storage.db.HistoryDao

/** Where history digests and repairs are read and written. STORAGE_LOCKED while locked; a throwing block rolls back. */
interface HistoryStore {
    suspend fun <T> transaction(block: (HistoryDao) -> T): Outcome<T>
}

/** The encrypted database (SQLCipher through Room): one Room transaction per call, on the IO dispatcher. */
class RoomHistoryStore(
    private val session: StorageSession,
    private val dispatchers: DispatcherProvider
) : HistoryStore {
    override suspend fun <T> transaction(block: (HistoryDao) -> T): Outcome<T> = session.withStorage { storage ->
        withContext(dispatchers.io) {
            val database = storage.database
            database.runInTransaction<T> { block(database.historyDao()) }
        }
    }
}
