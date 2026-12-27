package nook.feature.chat

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.ProtocolVersion
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.ratchet.MemoryRatchetRecords
import nook.core.ratchet.RatchetRecords
import nook.core.rtc.ChatInbound
import nook.core.rtc.ChatLink
import nook.core.rtc.ChatSend
import nook.core.rtc.ChatTransport
import nook.core.rtc.PartnerFeatures
import nook.core.rtc.RoomView
import nook.core.rtc.TransferInbound
import nook.core.rtc.TransferTransport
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
import java.util.TreeMap

/**
 * The chat database in memory with the same rules as the Room queries in ChatDaos.kt (state changes only forward,
 * latest edit wins, duplicates ignored), and real transactions: a throwing block leaves nothing behind. It survives
 * a "process death" (a new engine over the same store), as the encrypted database does.
 */
class MemoryChatStore : ChatStore {
    private val mutex = Mutex()

    /** Messages a restore imported (Room tells them by their epoch): of this pairing whatever their time. */
    val restored: MutableSet<String> = HashSet()
    var messages = TreeMap<String, MessageEntity>()
        private set
    var reactions = HashMap<Pair<String, Author>, ReactionEntity>()
        private set
    var settings = HashMap<String, String>()
        private set
    var records = MemoryRatchetRecords()
        private set
    var attachments = HashMap<String, AttachmentEntity>()
        private set

    /** The sticker library's rows by hex hash, and their tags (as StickerDao). */
    var stickers = HashMap<String, StickerEntity>()
        private set
    var stickerTags = HashMap<String, List<String>>()
        private set
    var locked = false

    /** Message ids the pins collection holds (ADR-108 amendment): what [ChatTx.pinned] reads. */
    val pinned: MutableSet<String> = HashSet()

    /** Call notes (ADR-114) by identifier, in creation order, with their chat line once tied (as CallNoteDao). */
    var callNotes = LinkedHashMap<String, String?>()
        private set

    override suspend fun <T> transaction(block: (ChatTx) -> T): Outcome<T> = mutex.withLock {
        if (locked) return@withLock failure(ErrorCode.STORAGE_LOCKED)
        val saved = Snapshot(
            TreeMap(messages),
            HashMap(reactions),
            HashMap(settings),
            records.snapshot(),
            HashMap(attachments),
            HashMap(stickers),
            HashMap(stickerTags),
            LinkedHashMap(callNotes),
        )
        try {
            Outcome.Success(block(Tx()))
        } catch (error: IllegalStateException) {
            messages = saved.messages
            reactions = saved.reactions
            settings = saved.settings
            records = saved.records
            attachments = saved.attachments
            stickers = saved.stickers
            stickerTags = saved.stickerTags
            callNotes = saved.callNotes
            throw error
        }
    }

    fun outgoing(): List<MessageEntity> = messages.values.filter { it.direction == Direction.Outgoing }

    fun incoming(): List<MessageEntity> = messages.values.filter { it.direction == Direction.Incoming }

    /** As ChatDao.waitingCount: a message deleted before delivery is not waiting, nor is a capture notice. */
    fun waiting(): Int = outgoing().count { it.state in UNDELIVERED && !it.deleted && it.kind != MessageKind.System }

    private class Snapshot(
        val messages: TreeMap<String, MessageEntity>,
        val reactions: HashMap<Pair<String, Author>, ReactionEntity>,
        val settings: HashMap<String, String>,
        val records: MemoryRatchetRecords,
        val attachments: HashMap<String, AttachmentEntity>,
        val stickers: HashMap<String, StickerEntity>,
        val stickerTags: HashMap<String, List<String>>,
        val callNotes: LinkedHashMap<String, String?>,
    )

    @Suppress("TooManyFunctions")
    private inner class Tx : ChatTx {
        override val records: RatchetRecords get() = this@MemoryChatStore.records
        override val transfers: TransferTx = Transfers()
        override val stickers: StickerTx = Stickers()

        override fun insert(message: MessageEntity): Boolean {
            if (messages.containsKey(message.id)) return false
            messages[message.id] = message
            return true
        }

        override fun find(id: String): MessageEntity? = messages[id]

        override fun ofThisPairing(id: String, since: Long): Boolean =
            messages[id]?.let { current(it, since) } == true

        private fun current(row: MessageEntity, since: Long) = row.createdAt >= since || row.id in restored

        override fun undelivered(afterId: String, limit: Int): List<MessageEntity> = messages.tailMap(afterId, false)
            .values.filter { it.direction == Direction.Outgoing && it.state in UNDELIVERED && !it.deleted }.take(limit)

        override fun undeliveredCount(): Int = undelivered("", Int.MAX_VALUE).count { it.kind != MessageKind.System }

        override fun noticeWaiting(code: String): Boolean =
            undelivered("", Int.MAX_VALUE).any { it.kind == MessageKind.System && it.body == code }

        override fun requeueSending() {
            messages.replaceAll { _, m ->
                if (m.state == MessageState.Sending) m.copy(state = MessageState.Queued) else m
            }
        }

        override fun markSent(id: String, at: Long) {
            update(id) {
                if (it.direction == Direction.Outgoing && it.state in UNDELIVERED) {
                    it.copy(state = MessageState.Sent, sentAt = it.sentAt ?: at, retryCount = it.retryCount + 1)
                } else {
                    it
                }
            }
        }

        override fun markFailed(id: String, code: Int) {
            update(id) {
                if (it.direction == Direction.Outgoing && it.state in UNDELIVERED) {
                    it.copy(state = MessageState.Failed, failureCode = code)
                } else {
                    it
                }
            }
        }

        override fun markDelivered(ids: List<String>, at: Long, since: Long) = ids.forEach { id ->
            update(id) {
                if (it.direction == Direction.Outgoing && it.state in UNDELIVERED && current(it, since)) {
                    it.copy(state = MessageState.Delivered, deliveredAt = at)
                } else {
                    it
                }
            }
        }

        override fun markReadUpTo(upTo: String, at: Long, since: Long) {
            messages.headMap(upTo, true).keys.toList().forEach { id ->
                update(id) {
                    val read = it.direction == Direction.Outgoing && it.state == MessageState.Delivered
                    if (read && current(it, since)) {
                        it.copy(state = MessageState.Read, readAt = at)
                    } else {
                        it
                    }
                }
            }
        }

        override fun edit(id: String, direction: Direction, body: String, at: Long): Boolean {
            val m = messages[id] ?: return false
            val editable = m.direction == direction && !m.deleted && !m.viewOnce && m.kind != MessageKind.System
            if (!editable || (m.editedAt ?: Long.MIN_VALUE) >= at) return false
            messages[id] = m.copy(body = body, edited = true, editedAt = at)
            return true
        }

        override fun confirmText(row: MessageEntity): Boolean {
            val m = messages[row.id] ?: return false
            val replaceable = m.direction == Direction.Incoming && m.kind == MessageKind.Text &&
                m.attachmentId == null && !m.deleted && !m.edited && !m.viewOnce
            val same = m.body == row.body && m.replyTo == row.replyTo && m.sentAt == row.sentAt &&
                m.captureProtected == row.captureProtected && m.disappearAfterSeconds == row.disappearAfterSeconds
            if (!replaceable || same) return false
            messages[row.id] = m.copy(
                body = row.body,
                replyTo = row.replyTo,
                sentAt = row.sentAt,
                captureProtected = row.captureProtected,
                disappearAfterSeconds = row.disappearAfterSeconds,
                disappearDeadline = row.disappearDeadline,
            )
            return true
        }

        override fun delete(id: String, direction: Direction, at: Long): Boolean {
            val m = messages[id] ?: return false
            if (m.direction != direction || m.deleted || m.kind == MessageKind.System) return false
            messages[id] = m.copy(body = null, deleted = true, replyTo = null, editedAt = at)
            return true
        }

        override fun changedSince(at: Long, limit: Int): List<MessageEntity> = messages.values
            .filter { it.direction == Direction.Outgoing && (it.editedAt ?: Long.MIN_VALUE) > at }
            .sortedBy { it.editedAt }
            .take(limit)

        override fun reaction(messageId: String, author: Author): ReactionEntity? = reactions[messageId to author]

        override fun putReaction(reaction: ReactionEntity) {
            check(messages.containsKey(reaction.messageId)) { "foreign key" }
            reactions[reaction.messageId to reaction.author] = reaction
        }

        override fun myReactionsSince(at: Long, limit: Int): List<ReactionEntity> =
            reactions.values.filter { it.author == Author.Me && it.time > at }.sortedBy { it.time }.take(limit)

        override fun newestIncoming(since: Long): String? = messages.values
            .filter { it.direction == Direction.Incoming && it.createdAt >= since }
            .maxWithOrNull(compareBy<MessageEntity> { it.createdAt }.thenBy { it.id })?.id

        override fun newestOutgoing(): String? = messages.values.filter { it.direction == Direction.Outgoing }
            .maxOfOrNull { it.id }

        override fun setting(key: String): String? = settings[key]

        override fun putSetting(key: String, value: String) {
            settings[key] = value
        }

        override fun consumeViewOnce(id: String, direction: Direction, at: Long): Boolean {
            val m = messages[id] ?: return false
            if (m.direction != direction || !m.viewOnce || m.viewOnceConsumed) return false
            val editedAt = if (direction == Direction.Incoming) at else m.editedAt
            messages[id] = m.copy(viewOnceConsumed = true, body = null, editedAt = editedAt)
            return true
        }

        override fun consumedSince(at: Long, limit: Int): List<MessageEntity> = messages.values
            .filter { it.direction == Direction.Incoming && it.viewOnceConsumed }
            .filter { (it.editedAt ?: Long.MIN_VALUE) > at }
            .sortedBy { it.editedAt }
            .take(limit)

        override fun expired(now: Long, limit: Int): List<MessageEntity> = messages.values
            .filter { (it.disappearDeadline ?: Long.MAX_VALUE) <= now }
            .sortedBy { it.disappearDeadline }
            .take(limit)

        override fun remove(id: String): Boolean {
            messages.remove(id) ?: return false
            // The foreign keys cascade.
            reactions.keys.removeAll { it.first == id }
            attachments.values.removeAll { it.messageId == id }
            callNotes.values.removeAll { it == id }
            return true
        }

        override fun nextDeadline(): Long? = messages.values.mapNotNull { it.disappearDeadline }.minOrNull()

        override fun pinned(id: String): Boolean = id in this@MemoryChatStore.pinned

        override fun unlinkedCallNotes(limit: Int): List<String> =
            callNotes.filterValues { it == null }.keys.take(limit)

        override fun linkCallNote(noteId: String, lineId: String): Boolean {
            if (!callNotes.containsKey(noteId) || callNotes[noteId] != null) return false
            check(messages.containsKey(lineId)) { "foreign key" }
            callNotes[noteId] = lineId
            return true
        }

        private fun update(id: String, change: (MessageEntity) -> MessageEntity) {
            messages[id]?.let { messages[id] = change(it) }
        }
    }

    /** As TransferDao: state only moves forward, each update names the states it may leave. */
    @Suppress("TooManyFunctions")
    private inner class Transfers : TransferTx {
        override fun insert(attachment: AttachmentEntity) {
            check(attachment.id !in attachments) { "unique" }
            check(messages.containsKey(attachment.messageId)) { "foreign key" }
            attachments[attachment.id] = attachment
        }

        override fun find(id: String): AttachmentEntity? = attachments[id]

        override fun waitingIncoming(limit: Int): List<AttachmentEntity> = attachments.values
            .filter { it.transferState in ACTIVE && it.source == AttachmentSource.Received && it.accepted }
            .sortedWith(compareBy<AttachmentEntity> { ORDER.indexOf(it.kind) }.thenBy { it.createdAt }.thenBy { it.id })
            .take(limit)

        override fun waitingRestored(limit: Int): List<AttachmentEntity> = attachments.values
            .filter { it.transferState in ACTIVE && it.source == AttachmentSource.Restored && it.accepted }
            .sortedWith(compareByDescending<AttachmentEntity> { it.createdAt }.thenByDescending { it.id })
            .take(limit)

        override fun abandonedPartials(limit: Int): List<AttachmentEntity> = attachments.values
            .filter {
                it.source == AttachmentSource.Restored && !it.accepted && it.transferState == TransferState.Failed &&
                    it.partialFileName != null
            }
            .take(limit)

        // As the DAO: only a Failed row, which change() (active rows only) would never reach.
        override fun clearPartial(id: String): Boolean {
            val row = attachments[id]?.takeIf { it.transferState == TransferState.Failed } ?: return false
            attachments[id] = row.copy(partialFileName = null)
            return true
        }

        override fun accept(id: String): Boolean = change(id) {
            it.takeIf { it.source in FETCHED }?.copy(accepted = true, failureCode = null)
        }

        override fun startIncoming(id: String, partialName: String, sealedKey: ByteArray): Boolean = change(id) {
            it.takeIf { it.source in FETCHED }?.copy(
                partialFileName = partialName,
                transferKey = sealedKey.copyOf(),
                transferState = TransferState.Transferring,
                failureCode = null,
            )
        }

        override fun progress(id: String, bytes: Long) {
            change(id) { it.copy(bytesTransferred = bytes, transferState = TransferState.Transferring) }
        }

        override fun waiting(id: String, code: Int) {
            change(id) { it.copy(failureCode = code) }
        }

        override fun completeIncoming(id: String, fileName: String, wrappedFileKey: ByteArray): Boolean = change(id) {
            it.takeIf { it.source in FETCHED }?.copy(
                source = settled(it),
                vaultFileName = fileName,
                wrappedFileKey = wrappedFileKey,
                transferKey = null,
                partialFileName = null,
                transferState = TransferState.Complete,
                bytesTransferred = it.byteSize,
                failureCode = null,
                savedToVault = true,
            )
        }

        override fun completeSticker(id: String): Boolean = change(id) {
            it.takeIf { it.source in FETCHED && it.kind == MessageKind.Sticker }?.copy(
                source = settled(it),
                transferKey = null,
                partialFileName = null,
                transferState = TransferState.Complete,
                bytesTransferred = it.byteSize,
                failureCode = null,
            )
        }

        override fun completeOutgoing(id: String): Boolean = change(id) {
            it.takeIf { it.source == AttachmentSource.Sent }?.copy(
                transferKey = null,
                transferState = TransferState.Complete,
                bytesTransferred = it.byteSize,
                failureCode = null,
            )
        }

        override fun fail(id: String, code: Int, dropThumbnail: Boolean): Boolean = change(id) {
            it.copy(
                transferState = TransferState.Failed,
                failureCode = code,
                transferKey = null,
                partialFileName = null,
                accepted = false,
                thumbnail = if (dropThumbnail) null else it.thumbnail,
            )
        }

        /** As TransferDao's SETTLED_SOURCE: a fetched restored row becomes Sent or Received by its message. */
        private fun settled(row: AttachmentEntity): AttachmentSource = when {
            row.source != AttachmentSource.Restored -> row.source
            messages[row.messageId]?.direction == Direction.Outgoing -> AttachmentSource.Sent
            else -> AttachmentSource.Received
        }

        /** Only rows still Pending or Transferring change. */
        private fun change(id: String, update: (AttachmentEntity) -> AttachmentEntity?): Boolean {
            val row = attachments[id]?.takeIf { it.transferState in ACTIVE } ?: return false
            attachments[id] = update(row) ?: return false
            return true
        }
    }

    /** As StickerDao: insert ignores a known hash; a file is attached only to a row without one. */
    private inner class Stickers : StickerTx {
        override fun find(hash: ByteArray): StickerEntity? = stickers[hex(hash)]

        override fun tags(hash: ByteArray): List<String> = stickerTags[hex(hash)].orEmpty()

        override fun offered(sticker: StickerEntity) {
            val key = hex(sticker.hash)
            val known = stickers[key]
            if (known == null) {
                stickers[key] = sticker
            } else if (sticker.sensitive) {
                stickers[key] = known.copy(sensitive = true)
            }
        }

        override fun attachFile(sticker: StickerEntity): Boolean {
            val key = hex(sticker.hash)
            val known = stickers[key]?.takeIf { it.vaultFileName == null } ?: return false
            stickers[key] = known.copy(
                fileId = sticker.fileId,
                vaultFileName = sticker.vaultFileName,
                wrappedFileKey = sticker.wrappedFileKey,
                byteSize = sticker.byteSize,
                animated = sticker.animated,
                width = sticker.width,
                height = sticker.height,
                frames = sticker.frames,
                durationMs = sticker.durationMs,
            )
            return true
        }

        override fun markUsed(hash: ByteArray, at: Long) {
            val key = hex(hash)
            stickers[key]?.let { stickers[key] = it.copy(useCount = it.useCount + 1, lastUsedAt = at) }
        }
    }

    /** Adds a sticker of this phone's library with its bytes in [files]' vault (as StickerLibrary.save). */
    fun ownSticker(files: MemoryAttachmentFiles, bytes: ByteArray, sensitive: Boolean = false): StickerEntity {
        val info = (nook.core.stickers.webp.WebPContainer.inspect(bytes) as Outcome.Success).value
        val stored = files.put(bytes)
        val sticker = StickerEntity(
            hash = stored.contentHash,
            fileId = "sticker-" + hex(stored.contentHash),
            vaultFileName = stored.fileName,
            wrappedFileKey = stored.wrappedFileKey,
            animated = info.animated,
            width = info.width,
            height = info.height,
            frames = info.frames,
            durationMs = info.durationMs,
            byteSize = bytes.size,
            sensitive = sensitive,
            source = StickerSource.Image,
            createdAt = 0,
        )
        stickers[hex(sticker.hash)] = sticker
        return sticker
    }

    fun sticker(hash: ByteArray): StickerEntity? = stickers[hex(hash)]

    fun putSticker(sticker: StickerEntity) {
        stickers[hex(sticker.hash)] = sticker
    }

    /** As StickerLibrary.collect: a sticker no message names (and no pack, here none) is shredded. */
    fun collectStickers(files: MemoryAttachmentFiles) {
        val named = attachments.values.filter { it.kind == MessageKind.Sticker }.map { hex(it.contentHash) }.toSet()
        stickers.values.filter { hex(it.hash) !in named && !it.favorite }.forEach { sticker ->
            sticker.vaultFileName?.let(files.vault::remove)
            stickers.remove(hex(sticker.hash))
            stickerTags.remove(hex(sticker.hash))
        }
    }

    private companion object {
        fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

        val UNDELIVERED = setOf(MessageState.Queued, MessageState.Sending, MessageState.Sent)
        val ACTIVE = setOf(TransferState.Pending, TransferState.Transferring)
        val FETCHED = setOf(AttachmentSource.Received, AttachmentSource.Restored)
        val ORDER = listOf(
            MessageKind.Sticker,
            MessageKind.VoiceNote,
            MessageKind.Photo,
            MessageKind.Video,
            MessageKind.File
        )
    }
}

/**
 * Two phones' chat pipes joined in memory, as two confirmed Nook sessions are: ordered and reliable while the link
 * is up, gone when it drops. [drop] loses frames on purpose (a receipt that never arrives, for example).
 */
class FakeChatPipe {
    val offerer = End(isOfferer = true)
    val responder = End(isOfferer = false)
    private var epochs = 0

    init {
        offerer.peer = responder
        responder.peer = offerer
    }

    /** The feature bits each phone announces to the other on [connect]. */
    var features = ProtocolFeatures.SHARED_SYNC

    fun connect() {
        epochs++
        // Each phone numbers its sessions itself; different epochs on the two sides are normal.
        offerer.link.value = ChatLink(epochs, offerer = true, partnerMinor = ProtocolVersion.MINOR, call = false)
        responder.link.value = ChatLink(epochs + EPOCH_SKEW, offerer = false, ProtocolVersion.MINOR, call = false)
        offerer.partnerFeatures.value = PartnerFeatures(epochs, features)
        responder.partnerFeatures.value = PartnerFeatures(epochs + EPOCH_SKEW, features)
    }

    fun disconnect() {
        offerer.link.value = null
        responder.link.value = null
        offerer.partnerFeatures.value = null
        responder.partnerFeatures.value = null
    }

    inner class End(val isOfferer: Boolean) : ChatTransport, TransferTransport {
        lateinit var peer: End
        override val link = MutableStateFlow<ChatLink?>(null)
        override val room = MutableStateFlow(RoomView())
        override val partnerFeatures = MutableStateFlow<PartnerFeatures?>(null)
        private val inbox = Channel<ChatInbound>(Channel.UNLIMITED)
        override val inbound: Flow<ChatInbound> = inbox.receiveAsFlow()
        var drop: (ByteArray) -> Boolean = { false }
        var busy = 0
        var frames = 0
            private set
        private val transferInbox = Channel<TransferInbound>(Channel.UNLIMITED)
        override val transferInbound: Flow<TransferInbound> = transferInbox.receiveAsFlow()

        /** Rewrites (or, returning null, loses) a transfer payload on its way to the partner. */
        var tapTransfer: (ByteArray) -> ByteArray? = { it }

        /** The next this many transfer sends find the channel full. */
        var transferBusy = 0
        var transferFrames = 0
            private set

        /** Sessions ended as a security failure. */
        val aborted = mutableListOf<Int>()

        /** Sessions whose chat ended for a local reason (no safety notice). */
        val ended = mutableListOf<Int>()
        var chatOpen = false
            private set

        override fun abortChat(epoch: Int, security: Boolean) {
            if (security) aborted += epoch else ended += epoch
            // As the session manager does: the session ends for both phones.
            if (link.value?.epoch == epoch) this@FakeChatPipe.disconnect()
        }

        override fun setChatOpen(open: Boolean) {
            chatOpen = open
        }

        /** Delivers [payload] to this phone as if the partner had sent it on the current session. */
        suspend fun inject(payload: ByteArray) {
            val mine = link.value ?: return
            inbox.send(ChatInbound(mine.epoch, payload))
        }

        override suspend fun sendChat(epoch: Int, payload: ByteArray): ChatSend {
            val mine = link.value ?: return ChatSend.Closed
            if (mine.epoch != epoch) return ChatSend.Closed
            if (busy > 0) {
                busy--
                return ChatSend.Busy
            }
            val theirs = peer.link.value ?: return ChatSend.Closed
            frames++
            if (!drop(payload)) peer.inbox.send(ChatInbound(theirs.epoch, payload))
            return ChatSend.Sent
        }

        /** Delivers a transfer payload to this phone as if the partner had sent it on the current session. */
        suspend fun injectTransfer(payload: ByteArray) {
            val mine = link.value ?: return
            transferInbox.send(TransferInbound(mine.epoch, payload))
        }

        override suspend fun sendTransfer(epoch: Int, payload: ByteArray): ChatSend {
            val mine = link.value ?: return ChatSend.Closed
            if (mine.epoch != epoch) return ChatSend.Closed
            if (transferBusy > 0) {
                transferBusy--
                return ChatSend.Busy
            }
            val theirs = peer.link.value ?: return ChatSend.Closed
            transferFrames++
            tapTransfer(payload)?.let { peer.transferInbox.send(TransferInbound(theirs.epoch, it)) }
            return ChatSend.Sent
        }
    }

    private companion object {
        const val EPOCH_SKEW = 100
    }
}
