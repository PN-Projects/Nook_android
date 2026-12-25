package nook.feature.sealed

import nook.core.common.result.Outcome
import nook.core.storage.StorageSession
import nook.core.storage.db.SettingEntity
import nook.core.storage.db.SharedSettingKeys

/** Where [SealedLocalState] is kept. STORAGE_LOCKED while storage is locked. */
interface SealedLocalStore {
    suspend fun load(): Outcome<SealedLocalState>

    /** Records and clock are written together or not at all. */
    suspend fun save(state: SealedLocalState): Outcome<Unit>
}

/**
 * Two rows of the encrypted settings table (SQLCipher, like every chat message): the letter records and the clock
 * guard's state. Neither holds letter text. Two primary-key reads to load, one upsert statement to save.
 */
class RoomSealedLocalStore(private val session: StorageSession) : SealedLocalStore {
    override suspend fun load(): Outcome<SealedLocalState> = session.withStorage { storage ->
        val settings = storage.database.settingDao()
        SealedLocalState(
            records = LocalStateCodec.decodeRecords(settings.get(RECORDS)),
            clock = LocalStateCodec.decodeClock(settings.get(CLOCK)),
        )
    }

    override suspend fun save(state: SealedLocalState): Outcome<Unit> = session.withStorage { storage ->
        val rows = buildList {
            add(SettingEntity(RECORDS, LocalStateCodec.encodeRecords(state.records)))
            state.clock?.let { add(SettingEntity(CLOCK, LocalStateCodec.encodeClock(it))) }
        }
        storage.database.settingDao().putAll(rows)
    }

    private companion object {
        /** Pairing-scoped: an unpairing deletes it with the shared collections (security review L1). */
        const val RECORDS = SharedSettingKeys.SEALED_RECORDS
        const val CLOCK = "sealed.clock"
    }
}
