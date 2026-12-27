package nook.core.stickers

import kotlinx.coroutines.withContext
import nook.core.common.platform.DispatcherProvider
import nook.core.common.result.Outcome
import nook.core.storage.StorageSession
import nook.core.storage.db.StickerDao
import nook.core.storage.db.StickerRow
import javax.inject.Inject
import javax.inject.Singleton

/** One sticker that may float over a call (ADR-119): its identity and whether it animates. */
class OverlaySticker(val hash: StickerHash, val animated: Boolean) {
    override fun equals(other: Any?): Boolean = other is OverlaySticker && other.hash == hash

    override fun hashCode(): Int = hash.hashCode()

    override fun toString(): String = "OverlaySticker(animated=$animated)"
}

/**
 * The stickers a person may float over the partner's video, and whether a received identity may be shown (ADR-119,
 * CLAUDE.md rule 13). Never a sensitive sticker, never one in a locked pack (whether or not the packs are unlocked
 * now), never one whose file is missing. Reading only: nothing here marks a sticker used, so the overlay never
 * changes recents.
 */
interface OverlayStickerSource {
    /** At most [limit] (1 to [MAX_PICKS]) of the person's own stickers that may float: recents, favourites, packs. */
    suspend fun eligible(limit: Int = MAX_PICKS): Outcome<List<OverlaySticker>>

    /** The held sticker of [hash] when it may be shown over video, else null. O(log n) by the primary key. */
    suspend fun showable(hash: StickerHash): Outcome<OverlaySticker?>

    companion object {
        const val MAX_PICKS = 24
    }
}

/** The rule itself, pure (ADR-119). O(1) per sticker. */
object OverlayStickerRule {
    fun allowed(sensitive: Boolean, hasFile: Boolean, inLockedPack: Boolean): Boolean =
        !sensitive && hasFile && !inLockedPack
}

/**
 * [OverlayStickerSource] over the sticker library's tables. Each call is one bounded read: at most [MAX_PICKS]
 * rows from each of recents and favourites, then pack members until [MAX_PICKS] are found, with one indexed
 * locked-pack check per candidate, so O(k log n) for k candidates (k at most 2 x 24 + the pack limit). STORAGE_LOCKED
 * while storage is locked.
 */
@Singleton
class OverlayStickers @Inject constructor(
    private val session: StorageSession,
    private val dispatchers: DispatcherProvider,
) : OverlayStickerSource {

    override suspend fun eligible(limit: Int): Outcome<List<OverlaySticker>> {
        val wanted = limit.coerceIn(1, OverlayStickerSource.MAX_PICKS)
        return read { dao ->
            val picked = LinkedHashMap<StickerHash, OverlaySticker>()
            // `unlocked = false`: these queries already leave out every sticker of a locked pack.
            val candidates = dao.recents(false, wanted).asSequence() + dao.favorites(false, wanted).asSequence() +
                dao.packs(false).asSequence().filter { !it.locked }
                    .flatMap { dao.members(it.id, StickerLimits.STICKERS_PER_PACK).asSequence() }
            for (row in candidates) {
                if (picked.size >= wanted) break
                val hash = StickerHash(row.hash)
                if (hash !in picked && allowed(dao, row)) picked[hash] = OverlaySticker(hash, row.animated)
            }
            picked.values.toList()
        }
    }

    override suspend fun showable(hash: StickerHash): Outcome<OverlaySticker?> = read { dao ->
        val row = dao.byHash(hash.bytes) ?: return@read null
        val allowed = OverlayStickerRule.allowed(row.sensitive, row.vaultFileName != null, dao.inLockedPack(hash.bytes))
        if (allowed) OverlaySticker(hash, row.animated) else null
    }

    private fun allowed(dao: StickerDao, row: StickerRow): Boolean =
        OverlayStickerRule.allowed(row.sensitive, row.hasFile, dao.inLockedPack(row.hash))

    private suspend fun <T> read(block: (StickerDao) -> T): Outcome<T> =
        session.withStorage { storage -> withContext(dispatchers.io) { block(storage.database.stickerDao()) } }
}
