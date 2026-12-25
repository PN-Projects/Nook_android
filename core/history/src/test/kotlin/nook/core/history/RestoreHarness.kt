package nook.core.history

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import nook.core.common.error.ErrorCode
import nook.core.common.platform.NookClock
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.SecretBytes
import nook.core.protocol.history.RestoreCodec
import nook.core.protocol.history.RestoreMessage
import nook.core.shared.LinkSend
import nook.core.shared.SharedLink
import nook.core.shared.SharedRestore
import nook.core.shared.SharedType
import nook.core.shared.SharedTypes
import nook.core.storage.db.ARCHIVE_EPOCH
import nook.core.storage.db.AttachmentEntity
import nook.core.storage.db.AttachmentSource
import nook.core.storage.db.Direction
import nook.core.storage.db.MessageEntity
import nook.core.storage.db.MessageKind
import nook.core.storage.db.MessageState
import nook.core.storage.db.RestoreDao
import nook.core.storage.db.RestoreMediaTotals
import nook.core.storage.db.RestoreRow
import nook.core.storage.db.RestoreServable
import nook.core.storage.db.SettingEntity
import nook.core.storage.db.StickerEntity
import nook.core.storage.db.TransferState
import nook.core.testing.FakeClock
import nook.core.testing.MemorySharedStore
import nook.core.testing.SeededRandomSource
import java.util.TreeMap

/** The restore DAO in memory, with the same rules as the SQL (RESTORABLE, held files, insert-or-ignore). */
@Suppress("TooManyFunctions") // Mirrors RestoreDao.
class FakeRestoreDao : RestoreDao {
    val settings = HashMap<String, String>()
    val messages = TreeMap<String, MessageEntity>()
    val attachments = TreeMap<String, AttachmentEntity>()

    /** The sticker library, by hex hash. */
    val stickers = HashMap<String, StickerEntity>()

    /** Identifiers kept from an earlier pairing (their epoch is not the current one). */
    val earlierEpoch = HashSet<String>()
    var partner: String? = null
    private var rowids = 0L

    fun put(message: MessageEntity) {
        messages[message.id] = message
    }

    fun attach(attachment: AttachmentEntity) {
        attachments[attachment.id] = attachment
    }

    fun sticker(sticker: StickerEntity) {
        stickers[hex(sticker.hash)] = sticker
    }

    fun restorableRows(media: Boolean = false): List<MessageEntity> = messages.values.filter { restorable(it, media) }

    private fun restorable(m: MessageEntity, media: Boolean): Boolean {
        val base = m.id !in earlierEpoch && !m.deleted && !m.viewOnce && m.disappearAfterSeconds == null &&
            (m.direction == Direction.Incoming || m.state == MessageState.Delivered || m.state == MessageState.Read)
        val text = m.kind == MessageKind.Text && m.attachmentId == null && m.body != null
        return base && (text || media && m.kind in MEDIA_KINDS && m.attachmentId != null)
    }

    /** As ATTACHMENT_HELD. */
    private fun held(a: AttachmentEntity) = a.vaultFileName != null && a.wrappedFileKey != null &&
        a.transferState != TransferState.Failed &&
        (a.source == AttachmentSource.Sent || a.transferState == TransferState.Complete)

    private fun stickerOf(m: MessageEntity, a: AttachmentEntity?) =
        if (m.kind == MessageKind.Sticker && a != null) stickers[hex(a.contentHash)] else null

    private fun rowOf(m: MessageEntity): RestoreRow {
        val a = m.attachmentId?.let(attachments::get)
        val s = stickerOf(m, a)
        return RestoreRow(
            id = m.id,
            direction = m.direction,
            state = m.state,
            kind = m.kind,
            body = m.body,
            replyTo = m.replyTo,
            createdAt = m.createdAt,
            readAt = m.readAt,
            edited = m.edited,
            editedAt = m.editedAt,
            captureProtected = m.captureProtected,
            attachmentSize = a?.byteSize,
            mediaType = a?.mimeType,
            contentHash = a?.contentHash,
            width = a?.width,
            height = a?.height,
            durationMs = a?.durationMs,
            thumbnail = a?.thumbnail,
            displayName = a?.displayName,
            attachmentHeld = a?.let(::held) == true,
            liveKey = a?.takeIf { it.source == AttachmentSource.Sent && it.transferState in ACTIVE }?.transferKey,
            stickerAnimated = s?.animated,
            stickerWidth = s?.width,
            stickerHeight = s?.height,
            stickerFrames = s?.frames,
            stickerDurationMs = s?.durationMs,
            stickerSize = s?.byteSize,
            stickerSensitive = s?.sensitive,
            stickerHeld = s?.let { it.vaultFileName != null && it.wrappedFileKey != null } == true,
        )
    }

    override fun setting(key: String): String? = settings[key]

    override fun putSetting(setting: SettingEntity) {
        settings[setting.key] = setting.value
    }

    override fun deleteSettings(keys: List<String>) {
        keys.forEach(settings::remove)
    }

    override fun verifiedPartner(): String? = partner

    /** When this phone paired; restored items must be older. */
    var pairedAt = Long.MAX_VALUE

    override fun partnerPairedAt(): Long? = partner?.let { pairedAt }

    override fun restorableCount(media: Boolean): Long = messages.values.count { restorable(it, media) }.toLong()

    override fun restorableCountIn(media: Boolean, files: Boolean, stickers: Boolean, from: Long, to: Long): Long =
        messages.values.count { restorable(it, media) && it.createdAt in from..to && kindIn(it, files, stickers) }
            .toLong()

    private fun kindIn(m: MessageEntity, files: Boolean, stickers: Boolean) = when (m.kind) {
        MessageKind.Text -> true
        MessageKind.Sticker -> stickers
        else -> files
    }

    override fun restorableMediaIn(media: Boolean, files: Boolean, stickers: Boolean, from: Long, to: Long) =
        totalsOf(
            messages.values.filter {
                restorable(it, media) && it.kind != MessageKind.Text && it.createdAt in from..to &&
                    kindIn(it, files, stickers)
            },
        )

    override fun restorable(before: String, limit: Int, media: Boolean): List<RestoreRow> =
        messages.headMap(before, false).descendingMap().values.asSequence().filter { restorable(it, media) }
            .take(limit).map(::rowOf).toList()

    override fun restorableMedia(media: Boolean): RestoreMediaTotals =
        totalsOf(messages.values.filter { restorable(it, media) && it.kind != MessageKind.Text })

    /** Only files this phone holds, as the query counts them. */
    private fun totalsOf(rows: List<MessageEntity>): RestoreMediaTotals {
        val files = rows.mapNotNull { m ->
            m.attachmentId?.let(attachments::get)?.let { a -> a.takeIf { heldFile(m, it) } }
        }
        return RestoreMediaTotals(files.size.toLong(), files.sumOf { it.byteSize })
    }

    private fun heldFile(m: MessageEntity, a: AttachmentEntity): Boolean = if (m.kind == MessageKind.Sticker) {
        stickerOf(m, a)?.let { it.vaultFileName != null && it.wrappedFileKey != null } == true
    } else {
        held(a)
    }

    override fun stickerHeld(hash: ByteArray): Boolean =
        stickers[hex(hash)]?.let { it.vaultFileName != null && it.wrappedFileKey != null } == true

    override fun servable(id: String, media: Boolean): RestoreServable? {
        val m = messages[id]?.takeIf { restorable(it, media) && it.kind != MessageKind.Text } ?: return null
        val a = m.attachmentId?.let(attachments::get) ?: return null
        val s = stickerOf(m, a)
        return RestoreServable(
            id = m.id,
            kind = m.kind,
            attachmentId = a.id,
            contentHash = a.contentHash,
            attachmentHeld = held(a),
            stickerHeld = s?.let { it.vaultFileName != null && it.wrappedFileKey != null } == true,
            createdAt = m.createdAt,
        )
    }

    override fun importAttachments(rows: List<AttachmentEntity>): List<Long> = rows.map { row ->
        if (row.id in attachments) {
            -1L
        } else {
            attachments[row.id] = row
            ++rowids
        }
    }

    override fun offerSticker(sticker: StickerEntity): Long {
        val key = hex(sticker.hash)
        if (key in stickers) return -1L
        stickers[key] = sticker
        return ++rowids
    }

    override fun markStickerSensitive(hash: ByteArray): Int {
        val key = hex(hash)
        val found = stickers[key] ?: return 0
        stickers[key] = found.copy(sensitive = true)
        return 1
    }

    private fun restoredWaitingRows(accepted: Boolean?) = attachments.values.filter {
        it.source == AttachmentSource.Restored && it.transferState in ACTIVE &&
            (accepted == null || it.accepted == accepted)
    }

    override fun acceptRestored(): Int = restoredWaitingRows(false).onEach {
        attachments[it.id] = it.copy(accepted = true, failureCode = null)
    }.size

    override fun restoredWaiting(): Long = restoredWaitingRows(null).size.toLong()

    override fun restoredUnaccepted(): RestoreMediaTotals {
        val rows = restoredWaitingRows(false)
        return RestoreMediaTotals(rows.size.toLong(), rows.sumOf { it.byteSize })
    }

    override fun giveUpRestored(code: Int): Int = restoredWaitingRows(null).onEach {
        attachments[it.id] =
            it.copy(transferState = TransferState.Failed, failureCode = code, transferKey = null, accepted = false)
    }.size

    override fun dropArchived(ids: List<String>): Int =
        ids.count { id ->
            messages[id]?.takeIf { it.pairingEpoch == ARCHIVE_EPOCH }?.let { messages.remove(id) } != null
        }

    override fun importMessages(rows: List<MessageEntity>): List<Long> = rows.map { row ->
        if (row.id in messages) {
            -1L
        } else {
            messages[row.id] = row
            ++rowids
        }
    }

    override fun insertMessage(row: MessageEntity) {
        check(row.id !in messages) { "UNIQUE constraint failed" }
        messages[row.id] = row
    }

    private companion object {
        val MEDIA_KINDS =
            setOf(MessageKind.Photo, MessageKind.Video, MessageKind.VoiceNote, MessageKind.File, MessageKind.Sticker)
        val ACTIVE = setOf(TransferState.Pending, TransferState.Transferring)
    }
}

/**
 * Collection types the restore tests register: a list, sealed letters' type (ADR-089), and an owner-written type as
 * Two Skies' (ADR-103 amendment C).
 */
val RESTORE_TEST_TYPES = SharedTypes(
    listOf(SharedType(1, setOf(1)), SharedType(0x5E01, setOf(1)), SharedType(0x0401, setOf(1), ownerWritten = true)),
)

fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

/**
 * The restore store in memory. Sealing stands in for the vault: the sealed form names the partner it is bound to, and
 * opens only for that partner (as the AEAD's associated data does).
 */
class FakeRestoreStore(val dao: FakeRestoreDao = FakeRestoreDao()) : RestoreStore {
    var locked = false

    override suspend fun <T> transaction(block: (RestoreDao) -> T): Outcome<T> =
        if (locked) failure(ErrorCode.STORAGE_LOCKED) else Outcome.Success(block(dao))

    override suspend fun sealSecret(partner: String, secret: ByteArray): ByteArray? =
        if (locked) null else partner.toByteArray(Charsets.UTF_8) + SEP + secret

    override suspend fun openSecret(partner: String, sealed: ByteArray): SecretBytes? {
        if (locked) return null
        val bound = partner.toByteArray(Charsets.UTF_8) + SEP
        if (sealed.size <= bound.size || !sealed.copyOf(bound.size).contentEquals(bound)) return null
        return SecretBytes.copyOf(sealed.copyOfRange(bound.size, sealed.size))
    }

    private companion object {
        val SEP = byteArrayOf(0)
    }
}

/**
 * Virtual time as a phone sees it: the wall clock may be moved ([wallShift], a person editing the system time) and the
 * boot clock may restart ([reboot]); both otherwise follow the test scheduler.
 */
@OptIn(ExperimentalCoroutinesApi::class) // currentTime
class PhoneClock(private val scheduler: TestCoroutineScheduler) : NookClock {
    var wallShift = 0L
    private var bootBase = 0L

    override fun nowEpochMillis(): Long = FakeClock.DEFAULT_START_MILLIS + scheduler.currentTime + wallShift

    override fun monotonicNanos(): Long = bootElapsedMillis() * NANOS_PER_MILLI

    override fun bootElapsedMillis(): Long = scheduler.currentTime - bootBase

    /** The phone restarted: the boot clock starts again from zero. */
    fun reboot() {
        bootBase = scheduler.currentTime
    }

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
    }
}

/** One phone of a restore: its store and engine, and its shared tables (ADR-103). */
class RestorePhone(val name: String, private val test: TestScope, private val seed: Long) {
    val store = FakeRestoreStore()
    val dao get() = store.dao
    val clock = PhoneClock(test.testScheduler)

    /** "Cancel restore" kept outside the database; it outlives a [restart], as the app's preference does. */
    val cancelRequest = MemoryRestoreCancelRequest()

    /** The shared tables; in the app they share the setting table with [dao], here each keeps its own. */
    val shared = MemorySharedStore()

    /** Called when this phone's restore released the shared hold. */
    var onReleased: () -> Unit = {}
    var releases = 0
        private set

    /** Restores this phone started giving (ADR-103 amendment C8). */
    var starts = 0
        private set

    var engine = newEngine()
        private set

    private fun newEngine() = RestoreEngine(
        store,
        SeededRandomSource(seed),
        clock,
        test.backgroundScope,
        startDelayMillis = 0,
        sharedRestore = SharedRestore(
            shared,
            RESTORE_TEST_TYPES,
            onReleased = {
                releases++
                onReleased()
            },
            onStarted = { starts++ },
        ),
        cancelRequest = cancelRequest,
    ).also { it.start() }

    /** A process death: a new engine over the same stores (the old one only ever hears links it already had). */
    fun restart() {
        engine = newEngine()
    }

    /** The System lines this phone holds, by code. */
    fun lines(): List<String> = dao.messages.values.filter { it.kind == MessageKind.System }.mapNotNull { it.body }
}

/** The chat ratchet between two phones as restore sees it: ordered and reliable within a session. */
class RestoreWire(private val a: RestorePhone, private val b: RestorePhone) {
    private var epochs = 0
    val aborts = mutableListOf<Boolean>()

    /** Messages this returns true for are traced but never delivered (a frame lost in flight). */
    var lose: (String, RestoreMessage) -> Boolean = { _, _ -> false }

    /** Called after each delivered message; may disconnect (an interruption at that point). */
    var after: (String, RestoreMessage) -> Unit = { _, _ -> }
    val trace = mutableListOf<String>()

    /** The phones whose restore asked chat to flush its changes now. */
    val nudges = mutableListOf<String>()

    /** What each phone's partner announced in the session; RESTORE_MEDIA turns on restored files (ADR-073). */
    var features = 0L
    private var live: Int? = null

    fun connect() {
        val epoch = ++epochs
        live = epoch
        a.engine.linkUp(End(epoch, a, b, 0))
        b.engine.linkUp(End(epoch, b, a, 1))
    }

    fun disconnect() {
        val epoch = live ?: return
        live = null
        a.engine.linkDown(epoch)
        b.engine.linkDown(epoch)
    }

    fun inject(to: RestorePhone, payload: ByteArray): Boolean = to.engine.receive(live!!, payload)

    /** Chat tells [at] that restore messages of this session may have been lost. */
    fun resync(at: RestorePhone) = at.engine.resync(live!!)

    private inner class End(
        override val epoch: Int,
        private val from: RestorePhone,
        private val to: RestorePhone,
        override val rank: Int,
    ) : SharedLink {
        override val partnerFeatures: Long = features

        override suspend fun send(payload: ByteArray): LinkSend {
            if (live != epoch) return LinkSend.Closed
            val decoded = RestoreCodec.decode(payload)
            val message = (decoded as? Outcome.Success)?.value
            trace += "${from.name}:${message?.let(::describe) ?: "Refused"}"
            if (message != null && lose(from.name, message)) return LinkSend.Sent
            to.engine.receive(epoch, payload)
            message?.let { after(from.name, it) }
            return LinkSend.Sent
        }

        override fun abort(security: Boolean) {
            aborts += security
            disconnect()
        }

        override fun flushNow() {
            nudges += from.name
        }
    }

    private fun describe(message: RestoreMessage): String = when (message) {
        is RestoreMessage.Plan -> "Plan"
        is RestoreMessage.Page -> "Page${message.seq}"
        is RestoreMessage.Ack -> "Ack${message.seq}"
        is RestoreMessage.Done -> "Done"
        RestoreMessage.Cancel -> "Cancel"
        is RestoreMessage.MediaPlan -> "MediaPlan${message.items}"
        is RestoreMessage.MediaDone -> "MediaDone${message.items}"
        is RestoreMessage.SharedPlan -> "SharedPlan"
        is RestoreMessage.SharedPage -> "SharedPage${message.seq}"
        is RestoreMessage.SharedAck -> "SharedAck${message.seq}"
        is RestoreMessage.SharedDone -> "SharedDone${message.collections}"
        is RestoreMessage.Scope -> "Scope"
        is RestoreMessage.SharedReleased -> "SharedReleased${message.released}"
    }
}
