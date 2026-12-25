package nook.feature.watch.resume

import kotlinx.coroutines.withContext
import nook.core.common.platform.DispatcherProvider
import nook.core.common.result.Outcome
import nook.core.storage.StorageSession
import nook.core.storage.db.WatchProgressEntity

/**
 * [ResumeRows] over the encrypted database's watch_progress table (DATA_MODEL.md, ADR-105). The fingerprint column
 * holds the keyed name and the display name column stays empty: no film name is written. The duration column is
 * always 0: a film's exact length would identify it to anyone holding the database or an archive, key or no key
 * (security review). Audio and subtitle language columns are left empty too. Locked storage answers with
 * STORAGE_LOCKED, which the caller treats as "nothing".
 */
internal class StorageResumeRows(
    private val session: StorageSession,
    private val dispatchers: DispatcherProvider,
) : ResumeRows {
    override suspend fun read(key: String): Outcome<ResumeRow?> = session.withStorage { storage ->
        withContext(dispatchers.io) {
            storage.database.watchDao().progress(key)?.let { row ->
                ResumeRow(row.fingerprint, row.lastPositionMs, row.lastWatchedAt)
            }
        }
    }

    override suspend fun save(row: ResumeRow, cap: Int): Outcome<Unit> = session.withStorage { storage ->
        withContext(dispatchers.io) {
            val entity = WatchProgressEntity(
                fingerprint = row.key,
                displayName = "",
                lastPositionMs = row.positionMillis,
                durationMs = NO_DURATION,
                lastWatchedAt = row.watchedAtMillis,
                audioLanguage = null,
                subtitleLanguage = null,
            )
            storage.database.watchDao().saveProgressBounded(entity, cap)
        }
    }

    override suspend fun delete(key: String): Outcome<Unit> = session.withStorage { storage ->
        withContext(dispatchers.io) { storage.database.watchDao().deleteProgress(key) }
    }

    override suspend fun clear(): Outcome<Unit> = session.withStorage { storage ->
        withContext(dispatchers.io) { storage.database.watchDao().clearProgress() }
    }

    internal companion object {
        /** What the duration column always holds (ADR-105 item 1). */
        const val NO_DURATION = 0L
    }
}
