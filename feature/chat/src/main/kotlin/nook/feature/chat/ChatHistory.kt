package nook.feature.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import nook.core.common.result.Outcome
import nook.core.storage.StorageSession
import nook.core.storage.db.ChatDao
import nook.core.storage.db.ChatRow

/**
 * What the chat screen reads: live queries over the encrypted database, emptied the moment storage locks (the flows
 * restart on unlock). Each window is the newest [cap] messages, O(cap + log n) on the (created, id) index whatever
 * the history size (DATA_MODEL.md complexity targets).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatHistory(private val session: StorageSession) {
    fun window(cap: Int): Flow<List<ChatRow>> = observe(emptyList()) { it.window(Long.MIN_VALUE, "", cap) }

    /** Outgoing messages the partner has not stored yet ("Waiting for partner", FR-CHAT-3). */
    fun waiting(): Flow<Int> = observe(0) { it.waitingCount() }

    /**
     * ADR-108: how many live messages come after [id], counting at most [cap]; null when it is not in the live chat or
     * storage is locked. O(min(k, cap) + log n) on the window's index.
     */
    suspend fun newerThan(id: String, cap: Int): Int? =
        (session.withStorage { it.database.markDao().newerThan(id, cap) } as? Outcome.Success)?.value

    private fun <T> observe(empty: T, query: (ChatDao) -> Flow<T>): Flow<T> =
        // Content follows contentShown (ADR-084): empty behind the lock screen even while a delivery hold runs.
        session.contentShown.flatMapLatest { unlocked ->
            if (!unlocked) {
                flowOf(empty)
            } else {
                flow {
                    when (val dao = session.withStorage { it.database.chatDao() }) {
                        is Outcome.Failure -> emit(empty)
                        is Outcome.Success -> emitAll(query(dao.value))
                    }
                }.catch { emit(empty) } // The database closed under the query (a lock): empty until unlock.
            }
        }
}
