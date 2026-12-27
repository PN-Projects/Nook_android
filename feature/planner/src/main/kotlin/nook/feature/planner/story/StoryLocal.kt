package nook.feature.planner.story

import nook.core.common.result.Outcome
import nook.core.media.VaultCursor
import nook.core.media.VaultEntry
import nook.core.media.VaultKind
import nook.core.media.VaultLibrary
import nook.core.protocol.chat.MessageId
import nook.core.storage.StorageSession
import nook.core.storage.db.SettingEntity

/**
 * Suggestions this person said "Not now" to, kept on this phone only (ADR-110 item 7). Stored in one encrypted
 * setting row as the pairing's start time and a bit mask, so a later pairing reads as nothing dismissed.
 */
interface StoryDismissals {
    suspend fun read(): Set<MilestoneSource>

    suspend fun dismiss(source: MilestoneSource): Outcome<Unit>
}

/** [StoryDismissals] in the encrypted database. O(1) per call. */
class RoomStoryDismissals(private val session: StorageSession) : StoryDismissals {
    override suspend fun read(): Set<MilestoneSource> {
        val read = session.withStorage { storage ->
            val pairedAt = storage.database.pairingDao().partnerPairedAt()
            decode(storage.database.settingDao().get(KEY), pairedAt)
        }
        return (read as? Outcome.Success)?.value ?: emptySet()
    }

    override suspend fun dismiss(source: MilestoneSource): Outcome<Unit> = session.withStorage { storage ->
        val pairedAt = storage.database.pairingDao().partnerPairedAt() ?: return@withStorage
        val now = decode(storage.database.settingDao().get(KEY), pairedAt) + source
        storage.database.settingDao().put(SettingEntity(KEY, encode(now, pairedAt)))
    }

    companion object {
        const val KEY = "story.dismissed"

        fun encode(sources: Set<MilestoneSource>, pairedAt: Long): String =
            "$pairedAt:" + sources.fold(0) { mask, source -> mask or (1 shl source.code) }

        /** Total: anything malformed, or a row of another pairing, reads as nothing dismissed. */
        fun decode(value: String?, pairedAt: Long?): Set<MilestoneSource> {
            if (value == null || pairedAt == null || value.length > MAX_VALUE) return emptySet()
            val owner = value.substringBefore(':', "").toLongOrNull()
            val mask = value.substringAfter(':', "").toIntOrNull()
            if (owner != pairedAt || mask == null) return emptySet()
            return MilestoneSource.entries.filterTo(HashSet()) {
                it != MilestoneSource.Person && mask and (1 shl it.code) != 0
            }
        }

        private const val MAX_VALUE = 64
    }
}

/**
 * Vault photos for Our story (ADR-110 item 7), by reference only: a page of the vault's photos that may be shown
 * outside the chat (never view-once, sender-protected or disappearing ones), and a lookup by identifier. Nothing is
 * copied out of the vault; thumbnails stay inside the encrypted database until shown, blurred.
 */
interface StoryPhotos {
    suspend fun page(from: VaultCursor): Outcome<Pair<List<VaultEntry>, VaultCursor?>>

    suspend fun photo(id: MessageId): Outcome<VaultEntry?>
}

class VaultStoryPhotos(private val library: VaultLibrary) : StoryPhotos {
    override suspend fun page(from: VaultCursor): Outcome<Pair<List<VaultEntry>, VaultCursor?>> =
        when (val page = library.page(VaultKind.Photos, mine = null, from = from, size = PAGE)) {
            is Outcome.Failure -> page
            is Outcome.Success -> Outcome.Success(
                page.value.entries.filter { !it.captureProtected && !it.disappears } to page.value.next,
            )
        }

    override suspend fun photo(id: MessageId): Outcome<VaultEntry?> = library.shareablePhoto(id.text)

    private companion object {
        const val PAGE = 60
    }
}
