package nook.feature.chat.pins

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import nook.core.common.platform.DispatcherProvider
import nook.core.common.result.Outcome
import nook.core.storage.StorageSession
import nook.core.storage.db.ChatSettingKeys
import nook.core.storage.db.MarkDao
import nook.core.storage.db.MarkedMessage
import nook.core.storage.db.SettingEntity
import nook.core.storage.db.StarredMessageEntity
import nook.core.storage.db.StarredRow

/** The star table inside one transaction (ADR-108). Blocking; every call is O(log n). */
interface StarTx {
    fun message(id: String): MarkedMessage?

    fun count(): Int

    fun starred(id: String): Boolean

    /** False when the message is starred already. */
    fun insert(id: String, at: Long): Boolean

    fun delete(ids: List<String>): Int
}

/**
 * Where pins and stars read their messages, and where stars live (ADR-108): the encrypted database. Reads follow
 * StorageSession.contentShown, so they are empty behind the lock screen; writes fail with STORAGE_LOCKED there.
 */
interface MarkStore {
    suspend fun <T> stars(block: (StarTx) -> T): Outcome<T>

    /** The messages behind [ids], once. O(k log n). */
    suspend fun messages(ids: List<String>): Outcome<List<MarkedMessage>>

    /** The messages behind [ids], live (an edit or deletion re-emits). O(k log n) per emission. */
    fun observe(ids: List<String>): Flow<List<MarkedMessage>>

    fun starredIds(limit: Int): Flow<List<String>>

    fun starred(limit: Int): Flow<List<StarredRow>>

    /** How many live chat messages come after [id], counting at most [cap]; null when [id] is not in the live chat. */
    suspend fun newerThan(id: String, cap: Int): Outcome<Int?>

    /**
     * The pinned messages removed when they disappeared whose pins are still to go ([PinForget], ADR-108 amendment),
     * live; empty while content does not show. O(1) per emission.
     */
    fun toForget(): Flow<List<String>>

    /** Takes [ids] off the record of [toForget] once their pins went, in one transaction. O(r + k). */
    suspend fun forgotten(ids: List<String>): Outcome<Unit>
}

/** [MarkStore] over the SQLCipher database: one Room transaction per write, on the IO dispatcher. */
@OptIn(ExperimentalCoroutinesApi::class)
class RoomMarkStore(private val session: StorageSession, private val dispatchers: DispatcherProvider) : MarkStore {
    override suspend fun <T> stars(block: (StarTx) -> T): Outcome<T> = session.withStorage { storage ->
        withContext(dispatchers.io) {
            val database = storage.database
            database.runInTransaction<T> { block(RoomStarTx(database.markDao())) }
        }
    }

    override suspend fun messages(ids: List<String>): Outcome<List<MarkedMessage>> = session.withStorage { storage ->
        withContext(dispatchers.io) { storage.database.markDao().messagesNow(ids) }
    }

    override fun observe(ids: List<String>): Flow<List<MarkedMessage>> =
        if (ids.isEmpty()) flowOf(emptyList()) else live(emptyList()) { it.messages(ids) }

    override fun starredIds(limit: Int): Flow<List<String>> = live(emptyList()) { it.starredIds(limit) }

    override fun starred(limit: Int): Flow<List<StarredRow>> = live(emptyList()) { it.starred(limit) }

    override suspend fun newerThan(id: String, cap: Int): Outcome<Int?> = session.withStorage { storage ->
        storage.database.markDao().newerThan(id, cap)
    }

    override fun toForget(): Flow<List<String>> =
        live<String?>(null) { it.settingFlow(ChatSettingKeys.PINS_TO_FORGET) }.map(PinForget::decode)

    override suspend fun forgotten(ids: List<String>): Outcome<Unit> = session.withStorage { storage ->
        withContext(dispatchers.io) {
            val database = storage.database
            database.runInTransaction<Unit> {
                val dao = database.markDao()
                when (val left = PinForget.drop(dao.setting(ChatSettingKeys.PINS_TO_FORGET), ids)) {
                    null -> dao.deleteSetting(ChatSettingKeys.PINS_TO_FORGET)
                    else -> dao.putSetting(SettingEntity(ChatSettingKeys.PINS_TO_FORGET, left))
                }
            }
        }
    }

    private fun <T> live(empty: T, query: (MarkDao) -> Flow<T>): Flow<T> =
        // As the chat window (ChatHistory): empty while content does not show, restarted on unlock (ADR-084).
        session.contentShown.flatMapLatest { shown ->
            if (!shown) {
                flowOf(empty)
            } else {
                flow {
                    when (val dao = session.withStorage { it.database.markDao() }) {
                        is Outcome.Failure -> emit(empty)
                        is Outcome.Success -> emitAll(query(dao.value))
                    }
                }.catch { emit(empty) } // The database closed under the query (a lock): empty until unlock.
            }
        }
}

private class RoomStarTx(private val dao: MarkDao) : StarTx {
    override fun message(id: String): MarkedMessage? = dao.messagesNow(listOf(id)).firstOrNull()

    override fun count(): Int = dao.starCount()

    override fun starred(id: String): Boolean = dao.isStarred(id)

    override fun insert(id: String, at: Long): Boolean = dao.star(StarredMessageEntity(id, at)) != -1L

    override fun delete(ids: List<String>): Int = if (ids.isEmpty()) 0 else dao.unstar(ids)
}
