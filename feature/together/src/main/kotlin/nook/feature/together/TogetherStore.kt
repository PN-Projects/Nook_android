package nook.feature.together

import kotlinx.coroutines.withContext
import nook.core.common.error.ErrorCode
import nook.core.common.platform.DispatcherProvider
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.storage.StorageSession
import nook.core.storage.db.HistoryKeys
import nook.core.storage.db.SettingEntity
import nook.core.storage.db.TogetherKeys
import java.util.Base64

/** Where Together state is kept between runs (ADR-087). Implemented over the encrypted database; faked in tests. */
interface TogetherStore {
    /** The kept state of the current pairing; null when there is none. STORAGE_LOCKED while storage is locked. */
    suspend fun load(): Outcome<ByteArray?>

    /**
     * Replaces the kept state, bound to the pairing it was loaded under. PEER_REVOKED when the pairing changed since
     * the last [load]: the state is then deleted instead, and the caller loads again.
     */
    suspend fun save(state: ByteArray): Outcome<Unit>
}

/**
 * Together state as one row of the encrypted database's setting table (SQLCipher at rest, never in a backup), so this
 * slice needs no schema migration. The value is the pairing epoch the state belongs to, a colon, and the state in
 * Base64. Unpairing deletes the row and advances that epoch in one transaction (`resetPairingData`), so a new partner
 * never sees the last one's pulses or questions; the epoch check is a second guard: a value of another epoch reads as
 * none and is deleted, and a save under a stale epoch deletes instead of writing. One row of at most 8 KiB (ADR-093:
 * check-in notes); O(n) to read or write.
 */
class RoomTogetherStore(
    private val session: StorageSession,
    private val dispatchers: DispatcherProvider,
) : TogetherStore {
    /** The pairing epoch of the last load: a save under another one belongs to a former partner. */
    @Volatile
    private var loadedEpoch: String? = null

    override suspend fun load(): Outcome<ByteArray?> = session.withStorage { storage ->
        withContext(dispatchers.io) {
            val settings = storage.database.settingDao()
            val epoch = settings.get(HistoryKeys.PAIRING_EPOCH) ?: NO_EPOCH
            loadedEpoch = epoch
            val stored = settings.get(KEY) ?: return@withContext null
            val state = decode(stored, epoch)
            // Another pairing's (or an unreadable) state is deleted, not only ignored: nothing of a former partner's
            // pulses or questions stays at rest once read.
            if (state == null) settings.remove(KEY)
            state
        }
    }

    override suspend fun save(state: ByteArray): Outcome<Unit> {
        if (state.size > MAX_STATE_BYTES) return failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
        val saved = session.withStorage { storage ->
            withContext(dispatchers.io) {
                val settings = storage.database.settingDao()
                val epoch = settings.get(HistoryKeys.PAIRING_EPOCH) ?: NO_EPOCH
                if (epoch != loadedEpoch) {
                    settings.remove(KEY)
                    false
                } else {
                    settings.put(SettingEntity(KEY, epoch + SEPARATOR + Base64.getEncoder().encodeToString(state)))
                    true
                }
            }
        }
        return when (saved) {
            is Outcome.Failure -> saved
            is Outcome.Success -> if (saved.value) Outcome.Success(Unit) else failure(ErrorCode.PEER_REVOKED)
        }
    }

    private fun decode(stored: String, epoch: String): ByteArray? {
        val at = stored.indexOf(SEPARATOR)
        if (at < 0 || stored.substring(0, at) != epoch) return null
        return try {
            Base64.getDecoder().decode(stored.substring(at + 1))
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private companion object {
        const val KEY = TogetherKeys.STATE
        const val SEPARATOR = ':'
        const val NO_EPOCH = "0"
        const val MAX_STATE_BYTES = 8 * 1024
    }
}
