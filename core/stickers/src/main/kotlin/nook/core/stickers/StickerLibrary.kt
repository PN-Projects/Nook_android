package nook.core.stickers

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nook.core.common.error.ErrorCode
import nook.core.common.id.TimeSortableIdGenerator
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.shared.PositionKeys
import nook.core.stickers.webp.WebPContainer
import nook.core.stickers.webp.WebPInfo
import nook.core.storage.StorageSession
import nook.core.storage.UnlockedStorage
import nook.core.storage.db.PackOrigin
import nook.core.storage.db.PackRow
import nook.core.storage.db.SettingEntity
import nook.core.storage.db.StickerDao
import nook.core.storage.db.StickerEntity
import nook.core.storage.db.StickerMembershipEntity
import nook.core.storage.db.StickerPackEntity
import nook.core.storage.db.StickerRow
import nook.core.storage.db.StickerSource
import nook.core.storage.db.StickerTagEntity
import java.io.ByteArrayInputStream
import java.io.IOException
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/** A sticker's identity: the SHA-256 of its canonical bytes (STICKERS.md section 2). */
class StickerHash(bytes: ByteArray) {
    private val value: ByteArray = bytes.copyOf()

    init {
        require(value.size == SIZE) { "Invariant: SHA-256" }
    }

    val bytes: ByteArray get() = value.copyOf()

    /** For in-memory keys only (caches, list keys): never logged, never shown, never sent. */
    val hex: String by lazy { value.joinToString("") { "%02x".format(it) } }

    override fun equals(other: Any?): Boolean = other is StickerHash && other.value.contentEquals(value)
    override fun hashCode(): Int = value.contentHashCode()

    /** Never the hash itself: a sticker's identity is content-derived (STICKERS.md section 5). */
    override fun toString(): String = "StickerHash(redacted)"

    companion object {
        const val SIZE = 32

        fun of(content: ByteArray): StickerHash = StickerHash(MessageDigest.getInstance("SHA-256").digest(content))
    }
}

/** What saving bytes as a sticker did. */
class SavedSticker(val hash: StickerHash, val created: Boolean)

/** What adding a sticker to a pack did (STICKERS.md section 1.5: saving is idempotent). */
enum class AddResult { Added, AlreadyInPack, PackFull, NeedsConfirmation, ReadOnly }

/** A sticker's description, without its key or file. */
// One flat value for the editor's and tray's detail views; grouping its fields would only add types.
@Suppress("LongParameterList")
class StickerDetails(
    val hash: StickerHash,
    val animated: Boolean,
    val width: Int,
    val height: Int,
    val frames: Int,
    val durationMs: Int,
    val byteSize: Int,
    val sensitive: Boolean,
    val favorite: Boolean,
    val hasFile: Boolean,
    val tags: List<String>,
    val packs: List<String>,
) {
    override fun toString(): String = "StickerDetails(animated=$animated, sensitive=$sensitive)"
}

/** Storage the library holds, for the settings screen (FR-STK-17 groundwork). */
data class StickerUsage(val stickers: Int, val packs: Int)

/**
 * The sticker library (STICKERS.md sections 1.4, 1.5, 5 and 6; ADR-070): stickers in the vault, packs, favourites,
 * recents and tag search. Every sticker file is written through the vault's encryption stream under its own key and
 * never anywhere else; deleting crypto-shreds the file and checkpoints the write-ahead log. A file is shared by every
 * pack, favourite and chat message that shows it, and is destroyed when the last of them goes ([collect]).
 *
 * Locked packs: [unlocked] is false until the person authenticates ([unlock]) and goes back to false when the app goes
 * to the background ([relock]); while false, locked packs and their stickers are absent from every list.
 *
 * Every operation is bounded: at most [StickerLimits.MAX_PACKS] packs of [StickerLimits.STICKERS_PER_PACK] stickers,
 * and every list query has a limit. STORAGE_LOCKED while storage is locked.
 */
// The library's operations are each one transaction; grouping them by table would split the invariants.
@Suppress("TooManyFunctions")
@Singleton
class StickerLibrary @Inject constructor(
    private val session: StorageSession,
    private val dispatchers: DispatcherProvider,
    private val clock: NookClock,
    private val ids: TimeSortableIdGenerator,
    private val random: SecureRandomSource,
) {
    private val unlockedState = MutableStateFlow(false)
    private val version = MutableStateFlow(0L)
    private val removalCount = MutableStateFlow(0L)
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)

    /** Packs deleted with undo still pending (FR-STK-6): hidden from every list until they go or come back. */
    private val pendingDeletes = java.util.concurrent.ConcurrentHashMap<String, Job>()

    init {
        // Fail closed: an unlock of locked packs never outlives the storage unlock it was granted under, whichever
        // screen happened to be open when the app locked (STICKERS.md section 6), even when a delivery hold keeps
        // storage open behind the lock screen (ADR-084, security review L3).
        scope.launch { session.contentShown.collect { if (!it) unlockedState.value = false } }
    }

    /** True only after the person authenticated for locked packs, until the app goes to the background. */
    val unlocked: StateFlow<Boolean> = unlockedState.asStateFlow()

    /** Bumped after every change, so lists reload. */
    val changes: StateFlow<Long> = version.asStateFlow()

    /**
     * Bumped after something left the library: a sticker deleted or collected, a pack deleted, a sticker taken out of
     * a pack. Buddy backup follows it so a deletion does not live on in the backup (ADR-104 item 6, CLAUDE.md rule
     * 13). A count only: it never says what went.
     */
    val removals: StateFlow<Long> = removalCount.asStateFlow()

    fun unlock() {
        unlockedState.value = true
    }

    fun relock() {
        unlockedState.value = false
    }

    // ---- Stickers ---------------------------------------------------------------------------------------------------

    /**
     * Keeps canonical sticker bytes (already checked by the converter; checked again here, fail closed): one vault
     * file per distinct content. When the content exists already, nothing is written and [SavedSticker.created] is
     * false; a sensitive save still makes the existing sticker sensitive. MEDIA_UNSUPPORTED_FORMAT for anything that
     * is not a canonical sticker.
     */
    suspend fun save(
        bytes: ByteArray,
        source: StickerSource,
        tags: List<String>,
        sensitive: Boolean,
        thumbnail: ByteArray?,
    ): Outcome<SavedSticker> {
        val info = when (val checked = WebPContainer.inspect(bytes)) {
            is Outcome.Failure -> return checked
            is Outcome.Success -> checked.value
        }
        val hash = StickerHash.of(bytes)
        return flatten(
            session.withStorage { storage ->
                withContext(
                    dispatchers.io
                ) { saveLocked(storage, bytes, hash, info, source, tags, sensitive, thumbnail) }
            },
        ).also { if (it is Outcome.Success) changed() }
    }

    // Blocking, on the IO dispatcher: one vault write, then one transaction.
    @Suppress("LongParameterList")
    private fun saveLocked(
        storage: UnlockedStorage,
        bytes: ByteArray,
        hash: StickerHash,
        info: WebPInfo,
        source: StickerSource,
        tags: List<String>,
        sensitive: Boolean,
        thumbnail: ByteArray?,
    ): Outcome<SavedSticker> {
        val dao = storage.database.stickerDao()
        val existing = dao.byHash(hash.bytes)
        if (existing?.vaultFileName != null) {
            if (sensitive) dao.markSensitive(hash.bytes)
            return Outcome.Success(SavedSticker(hash, created = false))
        }
        val fileId = fileId(hash)
        val stored = when (
            val written = storage.vault.write(
                fileId,
                ByteArrayInputStream(bytes),
                bytes.size.toLong()
            )
        ) {
            is Outcome.Failure -> return written
            is Outcome.Success -> written.value
        }
        if (!stored.contentHash.contentEquals(hash.bytes)) {
            storage.vault.shred(stored.fileName)
            return failure(ErrorCode.STORAGE_CORRUPT)
        }
        val kept = storage.database.runInTransaction<Boolean> {
            val row = StickerEntity(
                hash = hash.bytes,
                fileId = fileId,
                vaultFileName = stored.fileName,
                wrappedFileKey = stored.wrappedFileKey,
                animated = info.animated,
                width = info.width,
                height = info.height,
                frames = info.frames,
                durationMs = info.durationMs,
                byteSize = bytes.size,
                sensitive = sensitive,
                source = source,
                createdAt = clock.nowEpochMillis(),
                thumbnail = thumbnail?.takeIf { it.size <= StickerLimits.MAX_THUMBNAIL_BYTES },
            )
            val attached = dao.insert(row) != -1L ||
                dao.attachFile(hash.bytes, fileId, stored.fileName, stored.wrappedFileKey, bytes.size) > 0
            if (attached) {
                // A row an offer made first carries the offer's claims: the bytes' own description replaces them.
                with(info) { dao.describe(hash.bytes, animated, width, height, frames, durationMs) }
                if (sensitive) dao.markSensitive(hash.bytes)
                dao.insertTags(StickerTags.normalize(tags).map { StickerTagEntity(it, hash.bytes) })
            }
            attached
        }
        // Another save of the same content won the race: its file stays, this one goes.
        if (!kept) storage.vault.shred(stored.fileName)
        return Outcome.Success(SavedSticker(hash, created = kept))
    }

    /** The canonical bytes, read through the vault's decrypting stream and checked again. At most the hard cap. */
    suspend fun bytes(hash: StickerHash): Outcome<ByteArray> = flatten(
        session.withStorage { storage ->
            withContext(dispatchers.io) {
                val row = storage.database.stickerDao().byHash(hash.bytes)
                val name = row?.vaultFileName
                val key = row?.wrappedFileKey
                val fileId = row?.fileId
                if (name == null || key == null || fileId == null) {
                    failure(ErrorCode.STORAGE_NOT_FOUND)
                } else {
                    readFile(storage, fileId, name, key)
                }
            }
        },
    )

    private fun readFile(storage: UnlockedStorage, fileId: String, name: String, key: ByteArray): Outcome<ByteArray> {
        val opened = storage.vault.openStream(fileId, name, key)
        if (opened is Outcome.Failure) return opened
        val bytes = try {
            (opened as Outcome.Success).value.use { input -> readBounded(input) }
        } catch (error: IOException) {
            return failure(ErrorCode.STORAGE_CORRUPT, cause = error)
        } ?: return failure(ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED)
        return WebPContainer.inspect(bytes).let { if (it is Outcome.Failure) it else Outcome.Success(bytes) }
    }

    /** At most the animated hard cap; null when the stream is longer. */
    private fun readBounded(input: java.io.InputStream): ByteArray? {
        // Sized for the cap up front, so it never grows and leaves no copy behind; wiped on every path.
        val out = WipingOutput(StickerLimits.ANIMATED_CAP_BYTES)
        val buffer = ByteArray(READ_BUFFER)
        try {
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) return out.toByteArray()
                total += read
                if (total > StickerLimits.ANIMATED_CAP_BYTES) return null
                out.write(buffer, 0, read)
            }
        } finally {
            buffer.fill(0)
            out.wipe()
        }
    }

    private class WipingOutput(size: Int) : java.io.ByteArrayOutputStream(size) {
        fun wipe() = buf.fill(0)
    }

    suspend fun details(hash: StickerHash): Outcome<StickerDetails?> = read { dao ->
        dao.byHash(hash.bytes)?.let { row ->
            StickerDetails(
                hash = hash,
                animated = row.animated,
                width = row.width,
                height = row.height,
                frames = row.frames,
                durationMs = row.durationMs,
                byteSize = row.byteSize,
                sensitive = row.sensitive,
                favorite = row.favorite,
                hasFile = row.vaultFileName != null,
                tags = dao.tags(hash.bytes),
                packs = dao.packsOf(hash.bytes),
            )
        }
    }

    suspend fun thumbnail(hash: StickerHash): Outcome<ByteArray?> = read { it.thumbnail(hash.bytes) }

    suspend fun setThumbnail(hash: StickerHash, thumbnail: ByteArray): Outcome<Unit> {
        if (thumbnail.size > StickerLimits.MAX_THUMBNAIL_BYTES) return failure(ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED)
        return write { it.setThumbnail(hash.bytes, thumbnail) }
    }

    /** Whether showing this sticker needs the locked-pack authentication first. */
    suspend fun hiddenWhileLocked(hash: StickerHash): Outcome<Boolean> =
        if (unlockedState.value) Outcome.Success(false) else read { it.inLockedPack(hash.bytes) }

    suspend fun recents(limit: Int = LIST_LIMIT): Outcome<List<StickerRow>> =
        read { it.recents(unlockedState.value, limit.coerceIn(1, LIST_LIMIT)) }

    suspend fun favorites(limit: Int = LIST_LIMIT): Outcome<List<StickerRow>> =
        read { it.favorites(unlockedState.value, limit.coerceIn(1, LIST_LIMIT)) }

    /** Local tag search only (STICKERS.md section 5 rule 5): prefix match on normalized tags. */
    suspend fun search(query: String, limit: Int = LIST_LIMIT): Outcome<List<StickerRow>> {
        val prefix = StickerTags.normalizeOne(query) ?: return Outcome.Success(emptyList())
        return read {
            it.search(
                prefix,
                prefix + StickerTags.UPPER_BOUND,
                unlockedState.value,
                limit.coerceIn(1, LIST_LIMIT)
            )
        }
    }

    suspend fun setFavorite(hash: StickerHash, favorite: Boolean): Outcome<Unit> =
        write { it.setFavorite(hash.bytes, favorite) }.also { if (!favorite) collect() }

    /** Counts a use for recents. */
    suspend fun markUsed(hash: StickerHash): Outcome<Unit> = write { it.markUsed(hash.bytes, clock.nowEpochMillis()) }

    /** Removes a sticker from every pack and crypto-shreds it (STICKERS.md section 5 rule 8). */
    suspend fun delete(hash: StickerHash): Outcome<Unit> = flatten(
        session.withStorage { storage ->
            withContext(dispatchers.io) {
                val dao = storage.database.stickerDao()
                val name = storage.database.runInTransaction<String?> {
                    dao.byHash(hash.bytes)?.vaultFileName.also { dao.delete(hash.bytes) }
                }
                shredAll(storage, listOfNotNull(name))
            }
        },
    ).also {
        changed()
        removed()
    }

    // ---- Packs ------------------------------------------------------------------------------------------------------

    suspend fun packs(): Outcome<List<PackRow>> =
        read { dao -> dao.packs(unlockedState.value).filter { !pendingDeletes.containsKey(it.id) } }

    /** A pack's stickers in order, at most the pack limit (STICKERS.md section 6: proportional to the pack only). */
    suspend fun members(packId: String): Outcome<List<StickerRow>> = read { dao ->
        val pack = dao.pack(packId)
        if (pack == null || (pack.locked && !unlockedState.value)) {
            emptyList()
        } else {
            dao.members(packId, StickerLimits.STICKERS_PER_PACK)
        }
    }

    /** A new pack at the end. PLATFORM_RESOURCE_EXHAUSTED at the pack limit. */
    suspend fun createPack(
        name: String,
        origin: PackOrigin = PackOrigin.Mine,
        locked: Boolean = false
    ): Outcome<String> {
        val clean = packName(name) ?: return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        return transaction { dao ->
            val position = after(dao.lastPackPosition())
            if (dao.packCount() >= StickerLimits.MAX_PACKS || position == null) {
                return@transaction failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
            }
            val id = ids.next().toString()
            val now = clock.nowEpochMillis()
            dao.insertPack(StickerPackEntity(id, clean, null, origin, locked, position, now, now))
            Outcome.Success(id)
        }
    }

    suspend fun renamePack(packId: String, name: String): Outcome<Unit> {
        val clean = packName(name) ?: return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        return editable(packId) { it.renamePack(packId, clean, clock.nowEpochMillis()) }
    }

    suspend fun setCover(packId: String, hash: StickerHash): Outcome<Unit> =
        editable(packId) { it.setCover(packId, hash.bytes, clock.nowEpochMillis()) }

    suspend fun setLocked(packId: String, locked: Boolean): Outcome<Unit> =
        write { it.setLocked(packId, locked, clock.nowEpochMillis()) }

    /** Moves a pack between two neighbours (null: an end); one row changes. */
    suspend fun movePack(packId: String, beforeId: String?, afterId: String?): Outcome<Unit> = transaction { dao ->
        val position = PositionKeys.between(
            beforeId?.let { dao.pack(it)?.position },
            afterId?.let { dao.pack(it)?.position },
            ::randomDigit,
        ) ?: return@transaction failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
        dao.movePack(packId, position, clock.nowEpochMillis())
        Outcome.Unit
    }

    /**
     * Deletes a pack in [UNDO_MILLIS] unless [undoDelete] comes first (STICKERS.md section 1.4: undo for ten
     * seconds). The pack is hidden at once; if the process ends first, the pack simply stays (the safe direction).
     */
    fun deletePackLater(packId: String) {
        pendingDeletes[packId]?.cancel()
        pendingDeletes[packId] = scope.launch {
            delay(UNDO_MILLIS)
            deletePack(packId)
            pendingDeletes.remove(packId)
        }
        changed()
    }

    /** True when the pending delete was stopped in time. */
    fun undoDelete(packId: String): Boolean {
        val job = pendingDeletes.remove(packId) ?: return false
        job.cancel()
        changed()
        return true
    }

    /** Deletes a pack; stickers that were only in it (and are not favourites or in a chat) are shredded. */
    suspend fun deletePack(packId: String): Outcome<Unit> =
        write { it.deletePack(packId) }.also {
            if (it is Outcome.Success) {
                removed()
                collect()
            }
        }

    /**
     * Adds a sticker at the end of a pack. AlreadyInPack is the duplicate detection of STICKERS.md section 8 test 4
     * (no second entry). A sensitive sticker goes into a pack that is not locked only with [confirmed]
     * (section 5 rule 2); otherwise NeedsConfirmation and nothing changes.
     */
    suspend fun addToPack(packId: String, hash: StickerHash, confirmed: Boolean = false): Outcome<AddResult> =
        transaction { dao -> Outcome.Success(addLocked(dao, packId, hash.bytes, confirmed)) }

    /** The built-in installer's way into its own read-only packs (no one else writes there). */
    internal suspend fun addBuiltIn(packId: String, hash: StickerHash): Outcome<AddResult> =
        transaction { dao -> Outcome.Success(addLocked(dao, packId, hash.bytes, confirmed = true, installing = true)) }

    private fun addLocked(
        dao: StickerDao,
        packId: String,
        hash: ByteArray,
        confirmed: Boolean,
        installing: Boolean = false,
    ): AddResult {
        val pack = dao.pack(packId) ?: return AddResult.PackFull
        // Built-in packs are read-only (STICKERS.md section 1.4): their stickers can be copied out, never in.
        if (pack.origin == PackOrigin.BuiltIn && !installing) return AddResult.ReadOnly
        val sticker = dao.byHash(hash) ?: return AddResult.PackFull
        if (dao.packsOf(hash).contains(packId)) return AddResult.AlreadyInPack
        if (sticker.sensitive && !pack.locked && !confirmed) return AddResult.NeedsConfirmation
        if (dao.memberCount(packId) >= StickerLimits.STICKERS_PER_PACK) return AddResult.PackFull
        val position = after(dao.lastMemberPosition(packId)) ?: return AddResult.PackFull
        dao.insertMembership(StickerMembershipEntity(packId, hash, position, clock.nowEpochMillis()))
        if (pack.coverHash == null) dao.setCover(packId, hash, clock.nowEpochMillis())
        return AddResult.Added
    }

    suspend fun removeFromPack(packId: String, hash: StickerHash): Outcome<Unit> =
        editable(packId) { it.deleteMembership(packId, hash.bytes) }.also {
            if (it is Outcome.Success) {
                removed()
                collect()
            }
        }

    /** Reorders a sticker inside its pack between two neighbours (drag), one row changed. */
    suspend fun moveInPack(
        packId: String,
        hash: StickerHash,
        before: StickerHash?,
        after: StickerHash?
    ): Outcome<Unit> =
        transaction { dao ->
            if (dao.pack(packId)?.origin == PackOrigin.BuiltIn) return@transaction failure(READ_ONLY)
            val rows = dao.memberships(packId, StickerLimits.STICKERS_PER_PACK)
            fun positionOf(
                target: StickerHash?
            ) = target?.let { t -> rows.firstOrNull { it.hash.contentEquals(t.bytes) }?.position }
            val position = PositionKeys.between(positionOf(before), positionOf(after), ::randomDigit)
                ?: return@transaction failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
            dao.moveMembership(packId, hash.bytes, position)
            Outcome.Unit
        }

    /** Copies stickers into a pack (already there: skipped); the count of stickers added. */
    suspend fun copyToPack(targetId: String, hashes: List<StickerHash>): Outcome<Int> = transaction { dao ->
        Outcome.Success(
            hashes.take(
                StickerLimits.STICKERS_PER_PACK
            ).count { addLocked(dao, targetId, it.bytes, true) == AddResult.Added }
        )
    }

    /**
     * Moves stickers: copied into the target, then removed from the source (only those the target took). Taking them
     * out of the source is a removal buddy backup hears of (security re-review L5): a pack that left the backup's
     * scope, or a locked pack, may otherwise live on in it.
     */
    suspend fun moveToPack(
        sourceId: String,
        targetId: String,
        hashes: List<StickerHash>
    ): Outcome<Int> = transaction { dao ->
        if (dao.pack(sourceId)?.origin == PackOrigin.BuiltIn) return@transaction failure(READ_ONLY)
        var moved = 0
        hashes.take(StickerLimits.STICKERS_PER_PACK).forEach { hash ->
            val result = addLocked(dao, targetId, hash.bytes, true)
            if (result == AddResult.Added || result == AddResult.AlreadyInPack) {
                dao.deleteMembership(sourceId, hash.bytes)
                moved++
            }
        }
        Outcome.Success(moved)
    }.also { if (tookOut((it as? Outcome.Success)?.value ?: 0, packDeleted = false)) removed() }

    /**
     * Merges one pack into another, then deletes it; stickers that do not fit stay in the source pack. Taking them
     * out and deleting the pack are removals buddy backup hears of (security re-review L5).
     */
    suspend fun mergePacks(sourceId: String, targetId: String): Outcome<Int> {
        val result = transaction { dao ->
            if (dao.pack(sourceId)?.origin == PackOrigin.BuiltIn) return@transaction failure(READ_ONLY)
            val members = dao.memberships(sourceId, StickerLimits.STICKERS_PER_PACK)
            var merged = 0
            members.forEach { member ->
                val added = addLocked(dao, targetId, member.hash, true)
                if (added == AddResult.Added || added == AddResult.AlreadyInPack) {
                    dao.deleteMembership(sourceId, member.hash)
                    merged++
                }
            }
            val deleted = dao.memberCount(sourceId) == 0
            if (deleted) dao.deletePack(sourceId)
            Outcome.Success(merged to deleted)
        }
        return when (result) {
            is Outcome.Failure -> result
            is Outcome.Success -> {
                if (tookOut(result.value.first, result.value.second)) removed()
                Outcome.Success(result.value.first)
            }
        }
    }

    /** A copy of a pack (same stickers, by reference) at the end of the list. */
    suspend fun duplicatePack(packId: String, name: String): Outcome<String> = when (val created = createPack(name)) {
        is Outcome.Failure -> created
        is Outcome.Success -> transaction { dao ->
            dao.memberships(
                packId,
                StickerLimits.STICKERS_PER_PACK
            ).forEach { addLocked(dao, created.value, it.hash, true) }
            Outcome.Success(created.value)
        }
    }

    /** The pack used last for saving, preselected in the picker (FR-STK-4). */
    suspend fun lastUsedPack(): Outcome<String?> = setting(LAST_PACK_KEY)

    suspend fun rememberPack(packId: String): Outcome<Unit> = putSetting(LAST_PACK_KEY, packId)

    /** The built-in set this phone installed last (BuiltInPacks), null before the first. */
    internal suspend fun builtInVersion(): Outcome<Int?> = when (val stored = setting(BUILT_IN_KEY)) {
        is Outcome.Failure -> stored
        is Outcome.Success -> Outcome.Success(stored.value?.toIntOrNull())
    }

    internal suspend fun markBuiltIn(version: Int): Outcome<Unit> = putSetting(BUILT_IN_KEY, version.toString())

    private suspend fun setting(key: String): Outcome<String?> = flatten(
        session.withStorage { storage ->
            withContext(dispatchers.io) { Outcome.Success(storage.database.chatDao().setting(key)) }
        },
    )

    private suspend fun putSetting(key: String, value: String): Outcome<Unit> = flatten(
        session.withStorage { storage ->
            withContext(dispatchers.io) {
                storage.database.chatDao().putSetting(SettingEntity(key, value))
                Outcome.Unit
            }
        },
    )

    /** What the person can see: locked packs count only once unlocked, so the totals never hint they exist. */
    suspend fun usage(): Outcome<StickerUsage> = read { dao ->
        val visible = dao.packs(unlockedState.value).filter { !pendingDeletes.containsKey(it.id) }
        StickerUsage(visible.sumOf { it.count }, visible.size)
    }

    /**
     * Shreds stickers nothing refers to any more (no pack, not a favourite, no chat message), in bounded batches.
     * Run after anything that may drop the last reference; also safe to run at any time. The number shredded.
     */
    suspend fun collect(): Outcome<Int> = flatten(
        session.withStorage { storage ->
            withContext(dispatchers.io) {
                var total = 0
                val before = clock.nowEpochMillis() - SAVE_GRACE_MILLIS
                repeat(MAX_COLLECT_BATCHES) {
                    val dao = storage.database.stickerDao()
                    val gone = storage.database.runInTransaction<List<String?>> {
                        dao.unreferenced(before, COLLECT_BATCH).map { file ->
                            dao.delete(file.hash)
                            file.vaultFileName
                        }
                    }
                    if (gone.isEmpty()) return@withContext Outcome.Success(total)
                    shredAll(storage, gone.filterNotNull())
                    total += gone.size
                }
                Outcome.Success(total)
            }
        },
    ).also(::collected)

    /**
     * [collect] for the stickers of messages just removed: O(k log n), no library scan (protocol review M6A M4). At
     * most [COLLECT_BATCH] hashes are looked at; the rest wait for a library-wide [collect].
     */
    suspend fun collect(hashes: List<ByteArray>): Outcome<Int> {
        if (hashes.isEmpty()) return Outcome.Success(0)
        return flatten(
            session.withStorage { storage ->
                withContext(dispatchers.io) {
                    val dao = storage.database.stickerDao()
                    val before = clock.nowEpochMillis() - SAVE_GRACE_MILLIS
                    val gone = storage.database.runInTransaction<List<String?>> {
                        dao.unreferencedAmong(hashes.take(COLLECT_BATCH), before).map { file ->
                            dao.delete(file.hash)
                            file.vaultFileName
                        }
                    }
                    shredAll(storage, gone.filterNotNull())
                    Outcome.Success(gone.size)
                }
            },
        ).also(::collected)
    }

    // ---- Helpers ----------------------------------------------------------------------------------------------------

    /** Files after their rows: the WAL is checkpointed so no page image keeps a wrapped key (crypto-shredding). */
    private suspend fun shredAll(storage: UnlockedStorage, names: List<String>): Outcome<Unit> {
        val failed = names.map { storage.vault.shred(it) }.firstOrNull { it is Outcome.Failure }
        val checkpointed = storage.checkpointTruncate()
        return failed ?: checkpointed
    }

    private fun fileId(hash: StickerHash): String = "sticker-" + hash.bytes.joinToString("") { "%02x".format(it) }

    private fun after(last: String?): String? = PositionKeys.between(last, null, ::randomDigit)

    private fun randomDigit(bound: Int): Int = random.nextLong(bound.toLong()).toInt()

    private fun packName(name: String): String? =
        name.trim().filter {
            !Character.isISOControl(
                it
            )
        }.take(StickerLimits.MAX_PACK_NAME_CHARS).takeIf { it.isNotBlank() }

    private fun changed() = version.update { it + 1 }

    private fun removed() = removalCount.update { it + 1 }

    /** After a collection: lists reload and buddy backup hears of a removal, unless nothing went. */
    private fun collected(result: Outcome<Int>) {
        if ((result as? Outcome.Success)?.value != 0) {
            changed()
            removed()
        }
    }

    private suspend fun <T> read(block: (StickerDao) -> T): Outcome<T> = flatten(
        session.withStorage { storage ->
            withContext(dispatchers.io) { Outcome.Success(block(storage.database.stickerDao())) }
        },
    )

    /** A change to a pack the person may edit: STORAGE_CONSTRAINT_VIOLATION for a built-in one. */
    private suspend fun editable(packId: String, block: (StickerDao) -> Int): Outcome<Unit> = transaction { dao ->
        when {
            dao.pack(packId)?.origin == PackOrigin.BuiltIn -> failure(READ_ONLY)
            block(dao) > 0 -> Outcome.Unit
            else -> failure(ErrorCode.STORAGE_NOT_FOUND)
        }
    }

    private suspend fun write(block: (StickerDao) -> Int): Outcome<Unit> = transaction { dao ->
        if (block(dao) > 0) Outcome.Unit else failure(ErrorCode.STORAGE_NOT_FOUND)
    }

    private suspend fun <T> transaction(block: (StickerDao) -> Outcome<T>): Outcome<T> = flatten(
        session.withStorage { storage ->
            withContext(dispatchers.io) {
                storage.database.runInTransaction<Outcome<T>> { block(storage.database.stickerDao()) }
            }
        },
    ).also { if (it is Outcome.Success) changed() }

    private fun <T> flatten(outer: Outcome<Outcome<T>>): Outcome<T> = when (outer) {
        is Outcome.Failure -> outer
        is Outcome.Success -> outer.value
    }

    companion object {
        /** Whether a move or merge took anything out of a pack (and so is a removal for buddy backup). O(1). */
        internal fun tookOut(moved: Int, packDeleted: Boolean): Boolean = moved > 0 || packDeleted

        const val LIST_LIMIT = 60
        const val LAST_PACK_KEY = "stickers.last_pack"
        const val UNDO_MILLIS = 10_000L
        private const val BUILT_IN_KEY = "stickers.built_in"
        private val READ_ONLY = ErrorCode.STORAGE_CONSTRAINT_VIOLATION
        private const val READ_BUFFER = 16 * 1024
        private const val COLLECT_BATCH = 64

        /** A sticker made here and not yet in a pack or a message is kept this long (security review M6A L1). */
        private const val SAVE_GRACE_MILLIS = 30L * 60 * 1000
        private const val MAX_COLLECT_BATCHES = 64
    }
}
