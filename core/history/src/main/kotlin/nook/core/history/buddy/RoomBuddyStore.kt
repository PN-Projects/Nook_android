package nook.core.history.buddy

import kotlinx.coroutines.withContext
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.crypto.SecretBytes
import nook.core.protocol.shared.PositionKeys
import nook.core.stickers.StickerLimits
import nook.core.storage.StorageSession
import nook.core.storage.UnlockedStorage
import nook.core.storage.db.NookDatabase
import nook.core.storage.db.PackOrigin
import nook.core.storage.db.RestoreDao
import nook.core.storage.db.SettingEntity
import nook.core.storage.db.StickerDao
import nook.core.storage.db.StickerEntity
import nook.core.storage.db.StickerMembershipEntity
import nook.core.storage.db.StickerPackEntity
import nook.core.storage.db.StickerSource
import nook.core.storage.db.StickerTagEntity
import nook.core.storage.vault.AttachmentVault
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * [BuddyStore] over the encrypted database and the vault (ADR-104). State lives in setting rows (BuddyKeys), each read
 * and write one Room transaction on the IO dispatcher; blobs are vault files under their own keys, so a kept partner
 * blob is encrypted at rest twice (the owner's key, which this phone never has, and this phone's vault key). Partial
 * transfers hold sealed chunks only. [freeSpace] reports the bytes free where the vault lives.
 */
@Suppress("TooManyFunctions") // One override per BuddyStore step.
class RoomBuddyStore(
    private val session: StorageSession,
    private val dispatchers: DispatcherProvider,
    private val clock: NookClock,
    private val random: SecureRandomSource,
    private val freeSpace: () -> Long,
) : BuddyStore {
    override suspend fun <T> transaction(block: (BuddyTx) -> T): Outcome<T> = session.withStorage { storage ->
        withContext(dispatchers.io) {
            val database = storage.database
            database.runInTransaction<T> { block(Tx(database.restoreDao())) }
        }
    }

    override suspend fun writeFile(
        id: String,
        maxBytes: Long,
        producer: (OutputStream, BuddyStickerFiles) -> Outcome<Unit>,
    ): Outcome<BuddyFile> = storage { storage ->
        val files = BuddyStickerFiles { row ->
            (storage.vault.openStream(row.fileId, row.fileName, row.wrappedKey) as? Outcome.Success)?.value
        }
        when (val written = storage.vault.writeWith(id, maxBytes) { producer(it, files) }) {
            is Outcome.Failure -> written
            is Outcome.Success -> with(written.value) {
                Outcome.Success(BuddyFile(fileName, byteSize, contentHash, wrappedFileKey))
            }
        }
    }

    override suspend fun openFile(id: String, file: BuddyFile): Outcome<InputStream> = storage { storage ->
        storage.vault.openStream(id, file.name, file.wrappedKey)
    }

    override suspend fun shredFile(name: String) {
        storage { it.vault.shred(name) }
    }

    override suspend fun newPartial(): Outcome<String> = storage { it.partials.create() }

    override suspend fun partialHeld(name: String, size: Long): Outcome<Long> =
        storage { it.partials.chunksHeld(name, size) }

    override suspend fun appendPartial(name: String, size: Long, index: Long, sealed: ByteArray): Outcome<Unit> =
        storage { it.partials.append(name, size, index, sealed) }

    override suspend fun openPartial(name: String, size: Long, id: ByteArray, key: SecretBytes): Outcome<InputStream> =
        storage { it.partials.openPlaintext(name, size, id, key) }

    override suspend fun shredPartial(name: String) {
        storage { it.partials.shred(name) }
    }

    override suspend fun freeBytes(): Long = withContext(dispatchers.io) { freeSpace().coerceAtLeast(0) }

    override suspend fun sealTransferKey(label: String, key: ByteArray): Outcome<ByteArray> =
        storage { it.vault.sealTransferKey(label, key) }

    override suspend fun openTransferKey(label: String, sealed: ByteArray): Outcome<SecretBytes> =
        storage { it.vault.openTransferKey(label, sealed) }

    override suspend fun sealBuddyKey(header: ByteArray, key: ByteArray): Outcome<ByteArray> =
        storage { it.vault.sealBuddyKey(header, key) }

    override suspend fun openBuddyKey(header: ByteArray, sealed: ByteArray): Outcome<SecretBytes> =
        storage { it.vault.openBuddyKey(header, sealed) }

    /**
     * Settings by allow-list; the private library: packs of origin Mine and FromPartner (shared and built-in packs
     * are not the person's own), their memberships, and the stickers they hold plus favourites, each with its file.
     * O(p + m + s) point reads for p packs, m memberships and s stickers, all bounded by the sticker limits.
     */
    override suspend fun snapshot(parts: Int): Outcome<BuddySnapshot> = session.withStorage { storage ->
        withContext(dispatchers.io) {
            val database = storage.database
            database.runInTransaction<BuddySnapshot> {
                val withSettings = parts and BuddyLimits.PART_SETTINGS != 0
                val settings = if (withSettings) settings(database.restoreDao()) else emptyList()
                if (parts and BuddyLimits.PART_STICKERS == 0) {
                    BuddySnapshot(settings, emptyList(), emptyList(), emptyList())
                } else {
                    library(database.stickerDao(), settings)
                }
            }
        }
    }

    private fun settings(dao: RestoreDao): List<BuddyRecord.Setting> = BuddySettings.ALLOWED.mapNotNull { key ->
        dao.setting(key)?.takeIf { BuddySettings.allowed(key, it) }?.let { BuddyRecord.Setting(key, it) }
    }

    private fun library(dao: StickerDao, settings: List<BuddyRecord.Setting>): BuddySnapshot {
        val packs = dao.packs(unlocked = true)
            .filter { it.origin == PackOrigin.Mine || it.origin == PackOrigin.FromPartner }
            .take(BuddyLimits.MAX_PACKS)
            .mapNotNull { dao.pack(it.id) }
        val memberships = packs.flatMap { pack ->
            dao.memberships(pack.id, StickerLimits.STICKERS_PER_PACK).map {
                BuddyRecord.Membership(pack.id, it.hash, it.position, it.addedAt)
            }
        }.take(BuddyLimits.MAX_MEMBERSHIPS)
        val hashes = LinkedHashMap<String, ByteArray>()
        memberships.forEach { hashes.putIfAbsent(Hex.of(it.hash), it.hash) }
        dao.favorites(unlocked = true, limit = BuddyLimits.MAX_STICKERS).forEach {
            hashes.putIfAbsent(Hex.of(it.hash), it.hash)
        }
        val stickers = hashes.values.take(BuddyLimits.MAX_STICKERS).mapNotNull { hash ->
            dao.byHash(hash)?.let { row(it, dao.tags(hash)) }
        }
        val records = packs.map { pack ->
            BuddyRecord.Pack(
                id = pack.id,
                name = pack.name,
                fromPartner = pack.origin == PackOrigin.FromPartner,
                locked = pack.locked,
                coverHash = pack.coverHash?.let(Hex::of),
                createdAtMillis = pack.createdAt.coerceIn(0, BuddyRecordCodec.MAX_TIME),
            )
        }
        return BuddySnapshot(settings, stickers, records, memberships)
    }

    /** A library row with its file as a record; null without a file (nothing to back up). */
    private fun row(entity: StickerEntity, tags: List<String>): BuddyStickerRow? {
        val fileId = entity.fileId ?: return null
        val name = entity.vaultFileName ?: return null
        val key = entity.wrappedFileKey ?: return null
        val record = BuddyRecord.Sticker(
            hash = entity.hash,
            animated = entity.animated,
            width = entity.width,
            height = entity.height,
            frames = entity.frames,
            durationMs = entity.durationMs,
            byteSize = entity.byteSize,
            sensitive = entity.sensitive,
            favorite = entity.favorite,
            createdAtMillis = entity.createdAt.coerceIn(0, BuddyRecordCodec.MAX_TIME),
            tags = tags.filter(BuddyRecordCodec::isTag).take(BuddyLimits.MAX_TAGS),
        )
        return BuddyStickerRow(record, fileId, name, key)
    }

    /** Only keys this phone never set: a setting chosen here is newer than any backup of it. */
    override suspend fun mergeSettings(settings: List<BuddyRecord.Setting>): Outcome<Int> = transactionRaw { database ->
        val dao = database.restoreDao()
        settings.count { setting ->
            val fresh = BuddySettings.allowed(setting.key, setting.value) && dao.setting(setting.key) == null
            if (fresh) dao.putSetting(SettingEntity(setting.key, setting.value))
            fresh
        }
    }

    /**
     * The file is written to the vault first (bound to the library's sticker file id), then the row is added in one
     * transaction; a row that appeared meanwhile, or one that already held a file, keeps its own and the new file is
     * shredded. A sticker already here only becomes sensitive when this one is, never less.
     */
    override suspend fun mergeSticker(sticker: BuddyRecord.Sticker, bytes: ByteArray): Outcome<Boolean> {
        val hash = sticker.hash
        val held = transactionRaw { database ->
            val dao = database.stickerDao()
            val existing = dao.byHash(hash)
            if (existing != null && sticker.sensitive) dao.markSensitive(hash)
            existing?.vaultFileName != null
        }
        when (held) {
            is Outcome.Failure -> return held
            is Outcome.Success -> if (held.value) return Outcome.Success(false)
        }
        val fileId = STICKER_FILE_PREFIX + Hex.of(hash)
        val written = storage { it.vault.write(fileId, ByteArrayInputStream(bytes), sticker.byteSize.toLong()) }
        val file = when (written) {
            is Outcome.Failure -> return written
            is Outcome.Success -> written.value
        }
        val added = transactionRaw { database -> attach(database.stickerDao(), sticker, fileId, file) }
        if (added.getOrFalse().not()) storage { it.vault.shred(file.fileName) }
        return added
    }

    private fun attach(
        dao: StickerDao,
        sticker: BuddyRecord.Sticker,
        fileId: String,
        file: AttachmentVault.StoredFile,
    ): Boolean {
        val hash = sticker.hash
        if (!file.contentHash.contentEquals(hash) || file.byteSize != sticker.byteSize.toLong()) return false
        val now = clock.nowEpochMillis()
        val inserted = dao.insert(
            StickerEntity(
                hash = hash,
                fileId = fileId,
                vaultFileName = file.fileName,
                wrappedFileKey = file.wrappedFileKey,
                animated = sticker.animated,
                width = sticker.width,
                height = sticker.height,
                frames = sticker.frames,
                durationMs = sticker.durationMs,
                byteSize = sticker.byteSize,
                sensitive = sticker.sensitive,
                source = StickerSource.Received,
                createdAt = sticker.createdAtMillis.coerceAtMost(now),
                favorite = sticker.favorite,
            ),
        ) != -1L
        if (inserted) {
            dao.insertTags(sticker.tags.map { StickerTagEntity(it, hash) })
            return true
        }
        // A fileless row (still on its way from the partner) takes this file; the bytes were checked already.
        val attached = dao.attachFile(hash, fileId, file.fileName, file.wrappedFileKey, sticker.byteSize) == 1
        if (attached) {
            dao.describe(hash, sticker.animated, sticker.width, sticker.height, sticker.frames, sticker.durationMs)
            if (sticker.sensitive) dao.markSensitive(hash)
        }
        return attached
    }

    /**
     * Packs this phone does not have are added at the end of its order, within the library's pack limit; a pack it
     * has keeps its name, lock and order. Memberships are added where both the pack and the sticker are here and the
     * pack has room; one already here keeps its place. One transaction. Returns the packs added.
     */
    override suspend fun mergePacks(
        packs: List<BuddyRecord.Pack>,
        memberships: List<BuddyRecord.Membership>,
    ): Outcome<Int> = transactionRaw { database ->
        val dao = database.stickerDao()
        val now = clock.nowEpochMillis()
        val added = packs.count { addPack(dao, it, now) }
        memberships.forEach { member ->
            val hash = member.hash
            val room = dao.memberCount(member.packId) < StickerLimits.STICKERS_PER_PACK
            if (room && dao.pack(member.packId) != null && dao.byHash(hash) != null) {
                val position = member.position.takeIf(PositionKeys::isValid)
                    ?: PositionKeys.between(dao.lastMemberPosition(member.packId), null, ::digit)
                position?.let {
                    val added = member.addedAtMillis.coerceAtMost(now)
                    dao.insertMembership(StickerMembershipEntity(member.packId, hash, it, added))
                }
            }
        }
        added
    }

    private fun addPack(dao: StickerDao, pack: BuddyRecord.Pack, now: Long): Boolean {
        if (dao.pack(pack.id) != null || dao.packCount() >= StickerLimits.MAX_PACKS) return false
        val position = PositionKeys.between(dao.lastPackPosition(), null, ::digit) ?: return false
        val name = pack.name.trim().take(StickerLimits.MAX_PACK_NAME_CHARS).ifEmpty { return false }
        val cover = pack.coverHash?.let(Hex::parse)?.takeIf { dao.byHash(it) != null }
        val origin = if (pack.fromPartner) PackOrigin.FromPartner else PackOrigin.Mine
        val created = pack.createdAtMillis.coerceAtMost(now)
        dao.insertPack(StickerPackEntity(pack.id, name, cover, origin, pack.locked, position, created, now))
        return true
    }

    private fun digit(bound: Int): Int = random.nextLong(bound.toLong()).toInt()

    private suspend fun <T> storage(block: (UnlockedStorage) -> Outcome<T>): Outcome<T> {
        val outer = session.withStorage { storage -> withContext(dispatchers.io) { block(storage) } }
        return when (outer) {
            is Outcome.Failure -> outer
            is Outcome.Success -> outer.value
        }
    }

    private suspend fun <T> transactionRaw(block: (NookDatabase) -> T): Outcome<T> =
        session.withStorage { storage ->
            withContext(dispatchers.io) {
                val database = storage.database
                database.runInTransaction<T> { block(database) }
            }
        }

    private fun Outcome<Boolean>.getOrFalse(): Boolean = (this as? Outcome.Success)?.value == true

    /** One transaction's view: settings and the Verified partner, through RestoreDao's blocking statements. */
    private class Tx(private val dao: RestoreDao) : BuddyTx {
        override fun get(key: String): String? = dao.setting(key)
        override fun put(key: String, value: String) = dao.putSetting(SettingEntity(key, value))
        override fun remove(keys: List<String>) = dao.deleteSettings(keys)
        override fun pairing(): BuddyPairing? {
            val partner = dao.verifiedPartner() ?: return null
            val pairedAt = dao.partnerPairedAt() ?: return null
            return BuddyPairing(partner, pairedAt)
        }
    }

    private companion object {
        /** The vault binding of library sticker files written by imports (ArchiveRows.fileId). */
        const val STICKER_FILE_PREFIX = "sticker-"
    }
}
