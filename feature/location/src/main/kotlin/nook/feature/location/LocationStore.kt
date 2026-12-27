package nook.feature.location

import kotlinx.coroutines.withContext
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.protocol.chat.MessageId
import nook.core.storage.StorageSession
import nook.core.storage.db.Direction
import nook.core.storage.db.MessageEntity
import nook.core.storage.db.MessageKind
import nook.core.storage.db.MessageState
import nook.core.storage.db.SettingEntity

/**
 * Where location keeps its few rows (ADR-106): setting rows of the encrypted database, faked in tests. Never a
 * coordinate: the own share row, the grid seed and three switches.
 */
interface LocationRows {
    suspend fun read(key: String): Outcome<String?>

    suspend fun write(key: String, value: String): Outcome<Unit>

    suspend fun delete(key: String): Outcome<Unit>
}

/**
 * Chat system lines for location (LOCATION_SHARING.md section 10): a code from SystemLines, stored as this phone's
 * own row and never sent. Faked in tests.
 */
fun interface LocationLines {
    suspend fun add(code: String)
}

/** [LocationRows] over the encrypted database's setting table (SQLCipher at rest, never in a backup). */
internal class DatabaseLocationRows(
    private val session: StorageSession,
    private val dispatchers: DispatcherProvider,
) : LocationRows {
    override suspend fun read(key: String): Outcome<String?> = session.withStorage { storage ->
        withContext(dispatchers.io) { storage.database.settingDao().get(key) }
    }

    override suspend fun write(key: String, value: String): Outcome<Unit> = session.withStorage { storage ->
        withContext(dispatchers.io) { storage.database.settingDao().put(SettingEntity(key, value)) }
    }

    override suspend fun delete(key: String): Outcome<Unit> = session.withStorage { storage ->
        withContext(dispatchers.io) { storage.database.settingDao().remove(key) }
    }
}

/**
 * [LocationLines] as own System rows, Delivered at once so the outbox never sends them (as the restore lines,
 * ADR-072). A line that cannot be written while storage is locked is skipped: it is a courtesy record, never state.
 */
internal class DatabaseLocationLines(
    private val session: StorageSession,
    private val dispatchers: DispatcherProvider,
    private val clock: NookClock,
    private val random: SecureRandomSource,
) : LocationLines {
    override suspend fun add(code: String) {
        val now = clock.nowEpochMillis()
        val row = MessageEntity(
            id = MessageId.of(now, random.nextBytes(ID_RANDOM_BYTES)).text,
            direction = Direction.Outgoing,
            kind = MessageKind.System,
            body = code,
            replyTo = null,
            state = MessageState.Delivered,
            failureCode = null,
            createdAt = now,
            sentAt = null,
            deliveredAt = now,
            readAt = null,
            disappearAfterSeconds = null,
            disappearDeadline = null,
            viewOnce = false,
            viewOnceConsumed = false,
            edited = false,
            deleted = false,
            attachmentId = null,
            retryCount = 0,
            nextAttemptAt = null,
        )
        session.withStorage { storage -> withContext(dispatchers.io) { storage.database.messageDao().insert(row) } }
    }

    private companion object {
        /** A message id is 6 bytes of time and 10 random bytes (PROTOCOL.md section 6). */
        const val ID_RANDOM_BYTES = 10
    }
}
