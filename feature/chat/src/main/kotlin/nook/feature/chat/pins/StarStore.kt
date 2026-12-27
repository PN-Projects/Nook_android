package nook.feature.chat.pins

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.storage.db.StarredRow

/**
 * Starred messages (ADR-108): kept on this phone only, in the encrypted database, never sent, never in a shared
 * collection, a notification, an archive or a backup. At most [MAX_STARS]; a star names its message and goes with it.
 *
 * Cost: a star or unstar is one transaction of O(log n) primary-key work; the Starred page reads at most [MAX_STARS]
 * rows.
 */
class StarStore(private val store: MarkStore, private val now: () -> Long) {
    /** Starred identifiers, for the action card's Star or Unstar. */
    val starredIds: Flow<Set<String>> = store.starredIds(MAX_STARS).map { it.toHashSet() }

    /** The Starred page: starred messages that are not deleted, newest message first. */
    val starred: Flow<List<StarredRow>> = store.starred(MAX_STARS)

    /**
     * Stars [id]. STORAGE_NOT_FOUND when the message is not in the live chat; PROTOCOL_INVALID_FIELD when it may not
     * be starred (protected, view-once, disappearing, deleted or a system line); PLATFORM_RESOURCE_EXHAUSTED at
     * [MAX_STARS]; STORAGE_LOCKED while locked; STORAGE_IO when storage does not answer in time. Starring a starred
     * message changes nothing and succeeds.
     */
    suspend fun star(id: String): Outcome<Unit> = bounded {
        val at = now()
        val result = store.stars { tx ->
            val message = tx.message(id)
            when {
                message == null || message.archived -> ErrorCode.STORAGE_NOT_FOUND
                !MarkRules.starrable(message) -> ErrorCode.PROTOCOL_INVALID_FIELD
                // At the bound, a message already starred stays starred (idempotent) and nothing is written.
                tx.count() >= MAX_STARS -> if (tx.starred(id)) null else ErrorCode.PLATFORM_RESOURCE_EXHAUSTED
                else -> {
                    tx.insert(id, at)
                    null
                }
            }
        }
        when (result) {
            is Outcome.Failure -> result
            is Outcome.Success -> result.value?.let { failure(it) } ?: Outcome.Success(Unit)
        }
    }

    /** Removes the stars of [ids] (any that are not starred are ignored). */
    suspend fun unstar(ids: List<String>): Outcome<Unit> = bounded {
        var result: Outcome<Unit> = Outcome.Success(Unit)
        // Bounded statements: SQLite's variable limit is far above one chunk.
        for (chunk in ids.distinct().chunked(CHUNK)) {
            val done = store.stars { tx -> tx.delete(chunk) }
            if (done is Outcome.Failure) result = failure(done.error.code)
        }
        result
    }

    private suspend fun bounded(block: suspend () -> Outcome<Unit>): Outcome<Unit> =
        withTimeoutOrNull(WRITE_TIMEOUT_MILLIS) { block() } ?: failure(ErrorCode.STORAGE_IO)

    companion object {
        /** Stars kept on this phone (ADR-108 item 6). */
        const val MAX_STARS = 1_000
        const val WRITE_TIMEOUT_MILLIS = 10_000L
        private const val CHUNK = 256
    }
}
