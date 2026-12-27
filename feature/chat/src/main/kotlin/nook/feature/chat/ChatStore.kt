package nook.feature.chat

import kotlinx.coroutines.withContext
import nook.core.common.platform.DispatcherProvider
import nook.core.common.result.Outcome
import nook.core.ratchet.RatchetRecords
import nook.core.ratchet.RecordKind
import nook.core.storage.StorageSession
import nook.core.storage.db.AttachmentEntity
import nook.core.storage.db.Author
import nook.core.storage.db.Direction
import nook.core.storage.db.MessageEntity
import nook.core.storage.db.NookDatabase
import nook.core.storage.db.RatchetDao
import nook.core.storage.db.RatchetRecordEntity
import nook.core.storage.db.ReactionEntity
import nook.core.storage.db.SettingEntity
import nook.core.storage.db.StickerDao
import nook.core.storage.db.StickerEntity
import nook.core.storage.db.TransferDao
import nook.feature.chat.pins.PinCollections

/**
 * One atomic piece of chat storage work, run by the chat engine's single writer. Every call is blocking and runs
 * inside the transaction [ChatStore.transaction] opened, together with the ratchet [records]: a decryption and the
 * message it carried commit together or not at all (HISTORY_AND_RESTORE.md: delivered means persisted).
 */
// One storage seam for the engine: splitting it would split the transaction.
@Suppress("TooManyFunctions")
interface ChatTx {
    val records: RatchetRecords

    /** Attachment rows (M6), in the same transaction. */
    val transfers: TransferTx

    /** The sticker library's rows (M6A), in the same transaction. */
    val stickers: StickerTx

    /** False when the identifier exists already (a duplicate): acknowledged, never applied twice. O(log n). */
    fun insert(message: MessageEntity): Boolean

    fun find(id: String): MessageEntity?

    /**
     * The message exists and belongs to the current pairing: its epoch is current and it was created at or after
     * [since], or imported by a restore (ADR-072 amendment item 13). O(log n).
     */
    fun ofThisPairing(id: String, since: Long): Boolean

    /** Outgoing messages the partner has not stored, after [afterId] in identifier order. O(limit + log n). */
    fun undelivered(afterId: String, limit: Int): List<MessageEntity>

    /** How many own messages the partner has not stored; reads no bodies (ADR-084). O(log n + k). */
    fun undeliveredCount(): Int

    /** An own capture notice with [code] still waits for the partner (ADR-101). O(log n + k). */
    fun noticeWaiting(code: String): Boolean

    fun requeueSending()

    fun markSent(id: String, at: Long)

    /** An own message that can never be sent (it does not encode): Failed with [code], out of the outbox. */
    fun markFailed(id: String, code: Int)

    /** Only messages of the current pairing ([ofThisPairing]) move. */
    fun markDelivered(ids: List<String>, at: Long, since: Long)

    /** Only Delivered messages of the current pairing ([ofThisPairing]) become Read. */
    fun markReadUpTo(upTo: String, at: Long, since: Long)

    fun edit(id: String, direction: Direction, body: String, at: Long): Boolean

    fun delete(id: String, direction: Direction, at: Long): Boolean

    /** ADR-086: the ratchet's copy of a partner's text ([row]) replaces an early copy that differs. O(log n). */
    fun confirmText(row: MessageEntity): Boolean

    /** This phone's edits and deletions after [at]. O(limit + log n). */
    fun changedSince(at: Long, limit: Int): List<MessageEntity>

    fun reaction(messageId: String, author: Author): ReactionEntity?

    fun putReaction(reaction: ReactionEntity)

    /** This phone's reaction changes after [at]. O(limit + log n). */
    fun myReactionsSince(at: Long, limit: Int): List<ReactionEntity>

    /** The newest incoming message of the current pairing (created at or after [since]), or null. O(log n). */
    fun newestIncoming(since: Long): String?

    /** The largest own identifier ever stored, or null. O(log n). */
    fun newestOutgoing(): String?

    fun setting(key: String): String?

    fun putSetting(key: String, value: String)

    /** A view-once item was opened; false when it is not one, or was opened already. O(log n). */
    fun consumeViewOnce(id: String, direction: Direction, at: Long): Boolean

    /** View-once items this phone opened after [at] (the notices still to send). O(limit + log n). */
    fun consumedSince(at: Long, limit: Int): List<MessageEntity>

    /** Messages whose disappearing deadline is at or before [now]. O(limit + log n). */
    fun expired(now: Long, limit: Int): List<MessageEntity>

    /** Removes a message with its reactions (its attachment row too, by cascade). */
    fun remove(id: String): Boolean

    /** ADR-108 amendment (review L1): message [id] is pinned (present in the pins collection). O(log n). */
    fun pinned(id: String): Boolean

    /** The earliest disappearing deadline, or null. O(log n). */
    fun nextDeadline(): Long?

    /** ADR-114: call notes whose call has no chat line yet, oldest first, at most [limit]. O(limit + log n). */
    fun unlinkedCallNotes(limit: Int): List<String>

    /** ADR-114: ties call note [noteId] to its chat line [lineId], once. False when it has one or is gone. O(log n). */
    fun linkCallNote(noteId: String, lineId: String): Boolean
}

/** The attachment table as the chat and transfer engines use it (ADR-068); see TransferDao for each rule. */
@Suppress("TooManyFunctions") // Mirrors TransferDao.
interface TransferTx {
    fun insert(attachment: AttachmentEntity)

    fun find(id: String): AttachmentEntity?

    fun waitingIncoming(limit: Int): List<AttachmentEntity>

    /** Restored items the person chose to fetch, newest first (ADR-073 item 7). */
    fun waitingRestored(limit: Int): List<AttachmentEntity>

    /** Restored items given up while their partial file existed: shredded, then [clearPartial]. */
    fun abandonedPartials(limit: Int): List<AttachmentEntity>

    fun clearPartial(id: String): Boolean

    fun accept(id: String): Boolean

    /** Binds the partial file and stores [sealedKey] in place of the plain transfer key (ADR-069 point 9). */
    fun startIncoming(id: String, partialName: String, sealedKey: ByteArray): Boolean

    fun progress(id: String, bytes: Long)

    fun waiting(id: String, code: Int)

    fun completeIncoming(id: String, fileName: String, wrappedFileKey: ByteArray): Boolean

    fun completeOutgoing(id: String): Boolean

    /** A received sticker is complete without a file on its row: the sticker row holds the file (ADR-070). */
    fun completeSticker(id: String): Boolean

    fun fail(id: String, code: Int, dropThumbnail: Boolean): Boolean
}

/**
 * The sticker library as the chat and transfer engines use it (ADR-070): one row per distinct sticker content, named
 * by its SHA-256, holding the only copy of its file.
 */
interface StickerTx {
    fun find(hash: ByteArray): StickerEntity?

    fun tags(hash: ByteArray): List<String>

    /**
     * A sticker the partner offered, before its bytes: inserted once; an existing row keeps its own description but
     * becomes sensitive if this offer says so (sticky, STICKERS.md section 5 rule 2). The partner's tags are not
     * indexed: a received sticker enters this phone's search only when the person saves it (STICKERS.md section 1.5;
     * security review M6A M3).
     */
    fun offered(sticker: StickerEntity)

    /**
     * The bytes arrived and were checked: the row takes the file named by [sticker] and the description read from the
     * bytes. False when it already has one (the caller shreds the new file).
     */
    fun attachFile(sticker: StickerEntity): Boolean

    /** Counts a use for the tray's recents. */
    fun markUsed(hash: ByteArray, at: Long)
}

/** Where chat lives. STORAGE_LOCKED while storage is locked; a throwing block rolls the transaction back. */
interface ChatStore {
    suspend fun <T> transaction(block: (ChatTx) -> T): Outcome<T>
}

/** The encrypted database (SQLCipher through Room): one Room transaction per call, on the IO dispatcher. */
class RoomChatStore(private val session: StorageSession, private val dispatchers: DispatcherProvider) : ChatStore {
    override suspend fun <T> transaction(block: (ChatTx) -> T): Outcome<T> = session.withStorage { storage ->
        withContext(dispatchers.io) {
            val database = storage.database
            database.runInTransaction<T> { block(RoomChatTx(database)) }
        }
    }
}

// Mirrors ChatTx one to one.
@Suppress("TooManyFunctions")
private class RoomChatTx(database: NookDatabase) : ChatTx {
    private val chat = database.chatDao()
    private val reactions = database.reactionDao()
    private val callNotes = database.callNoteDao()
    override val records: RatchetRecords = RoomRatchetRecords(database.ratchetDao())
    override val transfers: TransferTx = RoomTransferTx(database.transferDao())
    override val stickers: StickerTx = RoomStickerTx(database.stickerDao())

    override fun insert(message: MessageEntity): Boolean {
        chat.dropArchived(message.id)
        return chat.insertIgnoring(message) != -1L
    }

    override fun find(id: String): MessageEntity? = chat.find(id)

    override fun ofThisPairing(id: String, since: Long): Boolean = chat.ofThisPairing(id, since)

    override fun undelivered(afterId: String, limit: Int) = chat.undelivered(afterId, limit)

    override fun undeliveredCount() = chat.undeliveredCount()

    override fun noticeWaiting(code: String) = chat.noticeWaiting(code)

    override fun requeueSending() {
        chat.requeueSending()
    }

    override fun markSent(id: String, at: Long) {
        chat.markSent(id, at)
    }

    override fun markFailed(id: String, code: Int) {
        chat.markFailed(id, code)
    }

    override fun markDelivered(ids: List<String>, at: Long, since: Long) {
        if (ids.isNotEmpty()) chat.markDelivered(ids, at, since)
    }

    override fun markReadUpTo(upTo: String, at: Long, since: Long) {
        chat.markReadUpTo(upTo, at, since)
    }

    override fun edit(id: String, direction: Direction, body: String, at: Long) = chat.edit(id, direction, body, at) > 0

    override fun delete(id: String, direction: Direction, at: Long) = chat.deleteForBoth(id, direction, at) > 0

    override fun confirmText(row: MessageEntity) = chat.confirmIncomingText(
        row.id,
        row.body,
        row.replyTo,
        row.sentAt,
        row.captureProtected,
        row.disappearAfterSeconds,
        row.disappearDeadline,
    ) > 0

    override fun changedSince(at: Long, limit: Int) = chat.changedSince(at, limit)

    override fun reaction(messageId: String, author: Author) = reactions.find(messageId, author)

    override fun putReaction(reaction: ReactionEntity) = reactions.put(reaction)

    override fun myReactionsSince(at: Long, limit: Int) = reactions.mineSince(at, limit)

    override fun newestIncoming(since: Long): String? = chat.newestIncomingId(since)

    override fun newestOutgoing(): String? = chat.newestOutgoingId()

    override fun setting(key: String): String? = chat.setting(key)

    override fun putSetting(key: String, value: String) = chat.putSetting(SettingEntity(key, value))

    override fun consumeViewOnce(id: String, direction: Direction, at: Long) =
        chat.consumeViewOnce(id, direction, at) > 0

    override fun consumedSince(at: Long, limit: Int) = chat.consumedSince(at, limit)

    override fun expired(now: Long, limit: Int) = chat.expired(now, limit)

    override fun remove(id: String) = chat.remove(id) > 0

    override fun pinned(id: String): Boolean = chat.sharedItemPresent(PinCollections.pins.text, id)

    override fun nextDeadline(): Long? = chat.nextDeadline()

    override fun unlinkedCallNotes(limit: Int): List<String> = callNotes.unlinked(limit)

    override fun linkCallNote(noteId: String, lineId: String): Boolean = callNotes.link(noteId, lineId) > 0
}

// Mirrors TransferTx one to one.
@Suppress("TooManyFunctions")
private class RoomTransferTx(private val dao: TransferDao) : TransferTx {
    override fun insert(attachment: AttachmentEntity) = dao.insert(attachment)

    override fun find(id: String): AttachmentEntity? = dao.find(id)

    override fun waitingIncoming(limit: Int) = dao.waitingIncoming(limit)

    override fun waitingRestored(limit: Int) = dao.waitingRestored(limit)

    override fun abandonedPartials(limit: Int) = dao.abandonedPartials(limit)

    override fun clearPartial(id: String) = dao.clearPartial(id) > 0

    override fun accept(id: String) = dao.accept(id) > 0

    override fun startIncoming(id: String, partialName: String, sealedKey: ByteArray) =
        dao.startIncoming(id, partialName, sealedKey) > 0

    override fun progress(id: String, bytes: Long) {
        dao.progress(id, bytes)
    }

    override fun waiting(id: String, code: Int) {
        dao.waiting(id, code)
    }

    override fun completeIncoming(id: String, fileName: String, wrappedFileKey: ByteArray) =
        dao.completeIncoming(id, fileName, wrappedFileKey) > 0

    override fun completeOutgoing(id: String) = dao.completeOutgoing(id) > 0

    override fun completeSticker(id: String) = dao.completeSticker(id) > 0

    override fun fail(id: String, code: Int, dropThumbnail: Boolean) = dao.fail(id, code, dropThumbnail) > 0
}

private class RoomStickerTx(private val dao: StickerDao) : StickerTx {
    override fun find(hash: ByteArray): StickerEntity? = dao.byHash(hash)

    override fun tags(hash: ByteArray): List<String> = dao.tags(hash)

    override fun offered(sticker: StickerEntity) {
        if (dao.insert(sticker) == -1L && sticker.sensitive) dao.markSensitive(sticker.hash)
    }

    override fun attachFile(sticker: StickerEntity): Boolean {
        val fileId = sticker.fileId ?: return false
        val fileName = sticker.vaultFileName ?: return false
        val wrapped = sticker.wrappedFileKey ?: return false
        if (dao.attachFile(sticker.hash, fileId, fileName, wrapped, sticker.byteSize) == 0) return false
        with(sticker) { dao.describe(hash, animated, width, height, frames, durationMs) }
        return true
    }

    override fun markUsed(hash: ByteArray, at: Long) {
        dao.markUsed(hash, at)
    }
}

/** The ratchet's records as rows of the encrypted database (ADR-064): never outside SQLCipher, never logged. */
private class RoomRatchetRecords(private val dao: RatchetDao) : RatchetRecords {
    override fun get(kind: RecordKind, id: Int): ByteArray? = dao.get(kind.id, id)

    override fun put(kind: RecordKind, id: Int, record: ByteArray) = dao.put(RatchetRecordEntity(kind.id, id, record))

    override fun delete(kind: RecordKind, id: Int) = dao.delete(kind.id, id)

    override fun ids(kind: RecordKind): List<Int> = dao.ids(kind.id)

    override fun clear() = dao.clear()
}
