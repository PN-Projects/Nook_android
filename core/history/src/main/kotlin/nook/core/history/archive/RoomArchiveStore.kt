package nook.core.history.archive

import kotlinx.coroutines.withContext
import nook.core.common.error.ErrorCode
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.NookClock
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.identity.IdentityFingerprint
import nook.core.stickers.webp.WebPContainer
import nook.core.storage.StorageSession
import nook.core.storage.db.ArchiveDao
import nook.core.storage.db.AttachmentEntity
import nook.core.storage.db.AttachmentSource
import nook.core.storage.db.Author
import nook.core.storage.db.Direction
import nook.core.storage.db.MessageEntity
import nook.core.storage.db.MessageKind
import nook.core.storage.db.MessageState
import nook.core.storage.db.ReactionEntity
import nook.core.storage.db.StickerEntity
import nook.core.storage.db.StickerSource
import nook.core.storage.db.TransferState
import nook.core.storage.db.WatchProgressEntity
import java.io.ByteArrayInputStream
import java.io.InputStream

/**
 * [ArchiveStore] over the encrypted database and the vault (ADR-082). Each call is one Room transaction on the IO
 * dispatcher; files stream through the vault's encryption, never through a plaintext file. [freeSpace] reports the
 * bytes free where the vault lives.
 */
class RoomArchiveStore(
    private val session: StorageSession,
    private val dispatchers: DispatcherProvider,
    private val clock: NookClock,
    private val freeSpace: () -> Long,
) : ArchiveStore {
    override suspend fun identity(): Outcome<ArchiveIdentity> = flat {
        session.withStorage { storage ->
            val identities = storage.database.identityDao()
            val own = identities.localIdentity()
            val exporter = own?.let { IdentityFingerprint.of(it.signingPublicKey, it.agreementPublicKey).value }
            Outcome.Success(ArchiveIdentity(exporter ?: ByteArray(0), identities.partner()?.identityHash))
        }
    }

    override suspend fun totals(): Outcome<ArchiveTotals> = read { dao ->
        dao.count().let { ArchiveTotals(it.messages, it.bytes ?: 0) }
    }

    override suspend fun exportPage(after: String, limit: Int): Outcome<ArchiveExportPage> = read { dao ->
        val messages = dao.exportPage(after, limit)
        val reactions = dao.reactions(messages.map { it.id }).groupBy { it.messageId }
        val attachments = dao.attachments(messages.mapNotNull { it.attachmentId }).associateBy { it.id }
        val items = messages.mapNotNull { message ->
            val mine = reactions[message.id].orEmpty().map { ArchiveRows.reaction(it) }
            val attachment = message.attachmentId?.let { attachments[it] }
            when {
                message.kind == MessageKind.Text -> ArchiveExportItem(ArchiveRows.message(message), mine, null, null)
                attachment == null -> null
                message.kind == MessageKind.Sticker -> dao.sticker(attachment.contentHash)?.let { sticker ->
                    ArchiveRows.stickerItem(message, mine, attachment, sticker)
                }
                else -> ArchiveRows.mediaItem(message, mine, attachment)
            }
        }
        ArchiveExportPage(items, messages.size, messages.lastOrNull()?.id)
    }

    override suspend fun watchPage(after: String, limit: Int): Outcome<List<ArchiveRecord.Watch>> = read { dao ->
        dao.watchPage(after, limit).map { ArchiveRows.watch(it) }
    }

    override suspend fun openFile(file: ArchiveFileRef): Outcome<InputStream> = flat {
        session.withStorage { storage ->
            withContext(dispatchers.io) { storage.vault.openStream(file.fileId, file.fileName, file.wrappedKey) }
        }
    }

    /** Two point reads; no transaction needed, as the batch insert ignores whatever appears in between. */
    override suspend fun presence(item: ArchiveItem): Outcome<ArchivePresence> = plain { dao ->
        val attachment = item.attachment
        when {
            dao.present(item.message.id, attachment?.id) -> ArchivePresence.Present
            attachment == null -> ArchivePresence.Absent
            attachment.kind == ArchiveKind.Sticker &&
                dao.sticker(attachment.contentHash)?.vaultFileName != null -> ArchivePresence.FileHeld
            else -> ArchivePresence.Absent
        }
    }

    override suspend fun writeFile(item: ArchiveItem, source: InputStream): Outcome<ArchiveWrittenFile?> {
        val attachment = item.attachment ?: return failure(ErrorCode.STORAGE_ARCHIVE_INVALID)
        val fileId = ArchiveRows.fileId(attachment)
        return flat {
            session.withStorage { storage ->
                withContext(dispatchers.io) {
                    val isSticker = attachment.kind == ArchiveKind.Sticker
                    val sticker = if (isSticker) stickerBytes(attachment, source) else null
                    if (isSticker && sticker == null) return@withContext Outcome.Success(null)
                    val input = sticker?.let(::ByteArrayInputStream) ?: source
                    // The sticker's plaintext is zeroed however the write ends (security re-review L-b).
                    try {
                        when (val written = storage.vault.write(fileId, input, attachment.byteSize)) {
                            is Outcome.Failure -> written
                            is Outcome.Success -> with(written.value) {
                                // The walker checked the hash already; the vault's own count is checked once more.
                                val same = contentHash.contentEquals(attachment.contentHash)
                                if (byteSize != attachment.byteSize || !same) {
                                    storage.vault.shred(fileName)
                                    failure(ErrorCode.STORAGE_ARCHIVE_INVALID)
                                } else {
                                    Outcome.Success(ArchiveWrittenFile(fileId, fileName, byteSize, wrappedFileKey))
                                }
                            }
                        }
                    } finally {
                        sticker?.fill(0)
                    }
                }
            }
        }
    }

    /**
     * A sticker's bytes, read whole (at most 1.5 MiB: the decoder's sticker bound) and inspected as the live chat does
     * (TransferEngine.stickerInfo): null unless they are a WebP of exactly the recorded shape. The caller zeroes them.
     */
    private fun stickerBytes(attachment: ArchiveRecord.Attachment, source: InputStream): ByteArray? {
        val bytes = ByteArray(attachment.byteSize.toInt())
        var filled = 0
        while (filled < bytes.size) {
            val n = source.read(bytes, filled, bytes.size - filled)
            if (n < 0) break
            filled += n
        }
        val info = (WebPContainer.inspect(bytes) as? Outcome.Success)?.value
        val matches = info != null && filled == bytes.size && info.width == attachment.width &&
            info.height == attachment.height && info.animated == attachment.animated &&
            info.durationMs.toLong() == (attachment.durationMs ?: 0L) && info.frames == attachment.frames
        if (!matches) bytes.fill(0)
        return bytes.takeIf { matches }
    }

    /**
     * One transaction: messages, then their attachments; a message whose attachment identifier is taken by now is taken
     * back, so no message ever points at another message's attachment (protocol review M3). Times are clamped to now
     * (security review M1).
     */
    override suspend fun importRows(rows: List<ArchiveImportRow>): Outcome<ArchiveImported> = write { dao ->
        val now = clock.nowEpochMillis()
        // Imported rows sort before the current pairing's, so its own cursors meet them only past its first message.
        val ceiling = dao.pairedAt()?.let { minOf(now, it - 1) } ?: now
        val results = dao.insertMessages(rows.map { ArchiveRows.messageEntity(it.item.message, ceiling) })
        val added = rows.filterIndexed { index, _ -> results[index] != -1L }
        val withAttachment = added.mapNotNull { row -> ArchiveRows.attachmentEntity(row)?.let { row to it } }
        val attached = dao.insertAttachments(withAttachment.map { it.second })
        val orphaned = withAttachment.filterIndexed { index, _ -> attached[index] == -1L }.map {
            it.first.item.message.id
        }.toSet()
        // A media message whose file was not written (not importable as media) is taken back too.
        val fileless = added.filter { row ->
            row.item.attachment != null && row.item.attachment.kind != ArchiveKind.Sticker && row.file == null
        }.map { it.item.message.id }
        val unused = mutableListOf<ArchiveWrittenFile>()
        // A sticker whose file no row of the library holds or brings is taken back too (protocol re-review L-5).
        val stickerless = added.filter { it.item.message.id !in orphaned }.filterNot { row ->
            sticker(dao, row, now, unused)
        }.map { it.item.message.id }
        val dropped = orphaned + fileless + stickerless
        if (dropped.isNotEmpty()) dao.dropUnattached(dropped.toList())
        val inserted = added.filter { it.item.message.id !in dropped }
        dao.markArchived(inserted.map { it.item.message.id })
        val reactions = inserted.flatMap { row ->
            row.item.reactions.map { ArchiveRows.reactionEntity(row.item, it, now) }
        }
        dao.insertReactions(reactions)
        ArchiveImported(inserted.map { it.item.message.id }.toSet(), unused)
    }

    /**
     * A sticker's library row: created with the written file, or given it, or left as it is (held already). A written
     * file the row already held goes to [unused], for the caller to shred. False when nothing would hold the sticker's
     * file (no library row and no file brought): its message is taken back. True for every other kind.
     */
    private fun sticker(
        dao: ArchiveDao,
        row: ArchiveImportRow,
        now: Long,
        unused: MutableList<ArchiveWrittenFile>,
    ): Boolean {
        val attachment = row.item.attachment?.takeIf { it.kind == ArchiveKind.Sticker } ?: return true
        val file = row.file
        val hash = attachment.contentHash
        val existing = dao.sticker(hash)
        when {
            existing == null && file == null -> return false
            existing == null -> dao.insertSticker(ArchiveRows.stickerEntity(attachment, file, now))
            file != null && !attach(dao, hash, file, attachment) -> unused += file
        }
        if (attachment.sensitive) dao.markStickerSensitive(hash)
        return true
    }

    /**
     * Gives a fileless library row the written file and the shape its bytes were checked against, as the live path does
     * (protocol re-review: a later export then writes the true shape); false when the row already held one.
     */
    private fun attach(
        dao: ArchiveDao,
        hash: ByteArray,
        file: ArchiveWrittenFile,
        attachment: ArchiveRecord.Attachment,
    ): Boolean = dao.attachStickerFile(
        hash,
        file.fileId,
        file.fileName,
        file.wrappedKey,
        file.byteSize.toInt(),
        attachment.animated,
        attachment.width ?: 0,
        attachment.height ?: 0,
        attachment.frames ?: 1,
        (attachment.durationMs ?: 0L).toInt(),
    ) == 1

    override suspend fun discard(file: ArchiveWrittenFile) {
        session.withStorage { storage -> withContext(dispatchers.io) { storage.vault.shred(file.fileName) } }
    }

    override suspend fun importWatch(rows: List<ArchiveRecord.Watch>): Outcome<Unit> = write { dao ->
        dao.insertWatch(rows.map { ArchiveRows.watchEntity(it) }).let { }
    }

    override suspend fun freeBytes(): Long = withContext(dispatchers.io) { freeSpace() }

    private suspend fun <T> read(block: (ArchiveDao) -> T): Outcome<T> = write(block)

    private suspend fun <T> plain(block: (ArchiveDao) -> T): Outcome<T> = session.withStorage { storage ->
        withContext(dispatchers.io) { block(storage.database.archiveDao()) }
    }

    private suspend fun <T> write(block: (ArchiveDao) -> T): Outcome<T> = session.withStorage { storage ->
        withContext(dispatchers.io) {
            val database = storage.database
            database.runInTransaction<T> { block(database.archiveDao()) }
        }
    }

    private inline fun <T> flat(block: () -> Outcome<Outcome<T>>): Outcome<T> = when (val outer = block()) {
        is Outcome.Failure -> outer
        is Outcome.Success -> outer.value
    }
}

/** Rows to records and back (ADR-082 items 4 and 7). Pure, so the mapping is unit tested without a database. */
internal object ArchiveRows {
    private const val STICKER_PREFIX = "sticker-"

    fun message(row: MessageEntity) = ArchiveRecord.Message(
        id = row.id,
        outgoing = row.direction == Direction.Outgoing,
        kind = kind(row.kind),
        body = row.body,
        replyTo = row.replyTo,
        read = row.state == MessageState.Read,
        createdAt = row.createdAt,
        sentAt = row.sentAt,
        deliveredAt = row.deliveredAt,
        readAt = row.readAt,
        edited = row.edited,
        editedAt = row.editedAt,
        captureProtected = row.captureProtected,
        attachmentId = row.attachmentId,
    )

    fun reaction(row: ReactionEntity) = ArchiveRecord.Reaction(row.author == Author.Me, row.emoji, row.time)

    fun mediaItem(
        message: MessageEntity,
        reactions: List<ArchiveRecord.Reaction>,
        row: AttachmentEntity,
    ): ArchiveExportItem? {
        val name = row.vaultFileName ?: return null
        val key = row.wrappedFileKey ?: return null
        val attachment = ArchiveRecord.Attachment(
            id = row.id, kind = kind(row.kind), displayName = row.displayName, byteSize = row.byteSize,
            mimeType = row.mimeType, contentHash = row.contentHash, thumbnail = row.thumbnail, width = row.width,
            height = row.height, durationMs = row.durationMs, createdAt = row.createdAt,
            savedToVault = row.savedToVault,
        )
        return ArchiveExportItem(message(message), reactions, attachment, ArchiveFileRef(row.id, name, key))
    }

    fun stickerItem(
        message: MessageEntity,
        reactions: List<ArchiveRecord.Reaction>,
        row: AttachmentEntity,
        sticker: StickerEntity,
    ): ArchiveExportItem? {
        val fileId = sticker.fileId ?: return null
        val name = sticker.vaultFileName ?: return null
        val key = sticker.wrappedFileKey ?: return null
        val attachment = ArchiveRecord.Attachment(
            id = row.id, kind = ArchiveKind.Sticker, displayName = null, byteSize = sticker.byteSize.toLong(),
            mimeType = row.mimeType, contentHash = sticker.hash, thumbnail = sticker.thumbnail, width = sticker.width,
            height = sticker.height, durationMs = sticker.durationMs.toLong(), createdAt = row.createdAt,
            savedToVault = false, animated = sticker.animated, frames = sticker.frames, sensitive = sticker.sensitive,
        )
        return ArchiveExportItem(message(message), reactions, attachment, ArchiveFileRef(fileId, name, key))
    }

    fun watch(row: WatchProgressEntity) = ArchiveRecord.Watch(
        row.fingerprint,
        row.displayName,
        row.lastPositionMs,
        row.durationMs,
        row.lastWatchedAt,
        row.audioLanguage,
        row.subtitleLanguage,
    )

    /** The vault binds a file to this identifier: the attachment's own, or the library's for a sticker. */
    fun fileId(attachment: ArchiveRecord.Attachment): String = if (attachment.kind == ArchiveKind.Sticker) {
        STICKER_PREFIX + hex(attachment.contentHash)
    } else {
        attachment.id
    }

    /**
     * The row an imported message becomes. Its times are clamped to [now], so a crafted archive cannot stall cursors
     * that follow the newest time (security review M1); the edit time is not kept, as editing is closed for it.
     */
    fun messageEntity(record: ArchiveRecord.Message, now: Long) = MessageEntity(
        id = record.id,
        direction = if (record.outgoing) Direction.Outgoing else Direction.Incoming,
        kind = kind(record.kind),
        body = record.body,
        replyTo = record.replyTo,
        state = if (record.read) MessageState.Read else MessageState.Delivered,
        failureCode = null,
        createdAt = record.createdAt.coerceAtMost(now),
        sentAt = record.sentAt?.coerceAtMost(now),
        deliveredAt = record.deliveredAt?.coerceAtMost(now),
        readAt = record.readAt?.coerceAtMost(now),
        disappearAfterSeconds = null,
        disappearDeadline = null,
        viewOnce = false,
        viewOnceConsumed = false,
        edited = record.edited,
        deleted = false,
        attachmentId = record.attachmentId,
        retryCount = 0,
        nextAttemptAt = null,
        captureProtected = record.captureProtected,
        editedAt = null,
    )

    fun reactionEntity(item: ArchiveItem, record: ArchiveRecord.Reaction, now: Long) = ReactionEntity(
        item.message.id,
        if (record.mine) Author.Me else Author.Partner,
        record.emoji,
        record.time.coerceAtMost(now),
    )

    /** The attachment row; a sticker's file lives in the library, so its row holds none. */
    fun attachmentEntity(row: ArchiveImportRow): AttachmentEntity? {
        val record = row.item.attachment ?: return null
        val sticker = record.kind == ArchiveKind.Sticker
        val file = row.file.takeUnless { sticker }
        if (!sticker && file == null) return null
        return AttachmentEntity(
            id = record.id,
            messageId = row.item.message.id,
            kind = kind(record.kind),
            vaultFileName = file?.fileName,
            displayName = record.displayName,
            byteSize = record.byteSize,
            mimeType = record.mimeType,
            contentHash = record.contentHash,
            wrappedFileKey = file?.wrappedKey,
            thumbnail = record.thumbnail.takeUnless { sticker },
            width = record.width,
            height = record.height,
            durationMs = record.durationMs,
            transferState = TransferState.Complete,
            bytesTransferred = record.byteSize,
            source = if (row.item.message.outgoing) AttachmentSource.Sent else AttachmentSource.Received,
            savedToVault = record.savedToVault,
            exported = false,
            createdAt = record.createdAt,
            accepted = true,
        )
    }

    fun stickerEntity(record: ArchiveRecord.Attachment, file: ArchiveWrittenFile?, now: Long) = StickerEntity(
        hash = record.contentHash,
        fileId = file?.fileId,
        vaultFileName = file?.fileName,
        wrappedFileKey = file?.wrappedKey,
        animated = record.animated,
        width = record.width ?: 0,
        height = record.height ?: 0,
        frames = record.frames ?: 1,
        durationMs = (record.durationMs ?: 0).coerceIn(0, Int.MAX_VALUE.toLong()).toInt(),
        byteSize = record.byteSize.toInt(),
        sensitive = record.sensitive,
        source = StickerSource.Received,
        createdAt = now,
        thumbnail = record.thumbnail,
    )

    fun watchEntity(record: ArchiveRecord.Watch) = WatchProgressEntity(
        record.fingerprint,
        record.displayName,
        record.lastPositionMs,
        record.durationMs,
        record.lastWatchedAt,
        record.audioLanguage,
        record.subtitleLanguage,
    )

    fun kind(kind: MessageKind): ArchiveKind = when (kind) {
        MessageKind.Text, MessageKind.System -> ArchiveKind.Text
        MessageKind.Photo -> ArchiveKind.Photo
        MessageKind.Video -> ArchiveKind.Video
        MessageKind.VoiceNote -> ArchiveKind.VoiceNote
        MessageKind.File -> ArchiveKind.File
        MessageKind.Sticker -> ArchiveKind.Sticker
    }

    fun kind(kind: ArchiveKind): MessageKind = when (kind) {
        ArchiveKind.Text -> MessageKind.Text
        ArchiveKind.Photo -> MessageKind.Photo
        ArchiveKind.Video -> MessageKind.Video
        ArchiveKind.VoiceNote -> MessageKind.VoiceNote
        ArchiveKind.File -> MessageKind.File
        ArchiveKind.Sticker -> MessageKind.Sticker
    }
}

/** One message of the earlier history (ADR-082 item 7), as the read-only view shows it. */
data class EarlierMessage(
    val id: String,
    val outgoing: Boolean,
    val kind: ArchiveKind,
    val body: String?,
    val createdAt: Long,
    val edited: Boolean,
) {
    override fun toString(): String = "EarlierMessage($kind)"
}

/** The earlier history imported from archives: never part of the current chat, read only. */
class EarlierHistory(private val session: StorageSession, private val dispatchers: DispatcherProvider) {
    suspend fun count(): Outcome<Long> = session.withStorage { storage ->
        withContext(dispatchers.io) { storage.database.archiveDao().earlierCount() }
    }

    /** Newest first, before [before] (exclusive; null for the newest), at most [limit]. */
    suspend fun page(
        before: EarlierMessage?,
        limit: Int
    ): Outcome<List<EarlierMessage>> = session.withStorage { storage ->
        withContext(dispatchers.io) {
            storage.database.archiveDao()
                .earlierPage(before?.createdAt ?: Long.MAX_VALUE, before?.id ?: NEWEST, limit)
                .map {
                    val outgoing = it.direction == Direction.Outgoing
                    EarlierMessage(it.id, outgoing, ArchiveRows.kind(it.kind), it.body, it.createdAt, it.edited)
                }
        }
    }

    private companion object {
        /** Above every identifier: Crockford base32 never uses '~'. */
        const val NEWEST = "~"
    }
}
