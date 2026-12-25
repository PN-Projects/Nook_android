package nook.core.history.buddy

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.SecretBytes
import nook.core.crypto.primitive.TransferChunks
import nook.core.protocol.ProtocolVersion
import nook.core.protocol.buddy.BuddyCodec
import nook.core.protocol.buddy.BuddyMessage
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.protocol.transfer.DecodedTransfer
import nook.core.protocol.transfer.TransferCodec
import nook.core.protocol.transfer.TransferMessage
import nook.core.shared.LinkSend
import nook.core.shared.SharedLink
import nook.core.stickers.webp.WebPContainer
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * [BuddyStore] in memory. Vault files keep the bytes they were given (a blob is already ciphertext) bound to the id
 * they were written for; sealing stands in for the vault key: the sealed form names what it is bound to and opens only
 * for that (as the AEAD's associated data does). [library] is the sticker library and [packs] its packs.
 */
@Suppress("TooManyFunctions") // Mirrors BuddyStore.
class MemoryBuddyStore : BuddyStore {
    class Stored(val id: String, val bytes: ByteArray)

    val settings = HashMap<String, String>()
    val files = HashMap<String, Stored>()
    val partials = HashMap<String, MutableList<ByteArray>>()
    val library = LinkedHashMap<String, Pair<BuddyRecord.Sticker, String>>()
    val packs = LinkedHashMap<String, BuddyRecord.Pack>()
    val memberships = ArrayList<BuddyRecord.Membership>()
    var pairing: BuddyPairing? = null
    var locked = false
    var free = Long.MAX_VALUE / 4

    /** Appends fail from this chunk index on (a full disk mid-transfer). */
    var failAppendFrom = Long.MAX_VALUE

    /** Vault writes fail with this code (a locked store, an I/O error, a full disk), or succeed when null. */
    var failWrites: ErrorCode? = null
    private var names = 0

    /** Every key material this store ever unsealed for a buddy key: the keeper must never have any. */
    val buddyKeysOpened = mutableListOf<String>()

    fun addSticker(record: BuddyRecord.Sticker, bytes: ByteArray) {
        val name = "s" + (++names)
        files[name] = Stored(STICKER + Hex.of(record.hash), bytes.copyOf())
        library[Hex.of(record.hash)] = record to name
    }

    override suspend fun <T> transaction(block: (BuddyTx) -> T): Outcome<T> {
        if (locked) return failure(ErrorCode.STORAGE_LOCKED)
        val before = HashMap(settings)
        return try {
            Outcome.Success(block(Tx()))
        } catch (failure: IllegalStateException) {
            settings.clear()
            settings.putAll(before)
            throw failure
        }
    }

    private inner class Tx : BuddyTx {
        override fun get(key: String): String? = settings[key]
        override fun put(key: String, value: String) {
            settings[key] = value
        }

        override fun remove(keys: List<String>) = keys.forEach { settings.remove(it) }
        override fun pairing(): BuddyPairing? = this@MemoryBuddyStore.pairing
    }

    override suspend fun writeFile(
        id: String,
        maxBytes: Long,
        producer: (OutputStream, BuddyStickerFiles) -> Outcome<Unit>,
    ): Outcome<BuddyFile> {
        if (locked) return failure(ErrorCode.STORAGE_LOCKED)
        failWrites?.let { return failure(it) }
        val out = Bounded(maxBytes)
        val stickers = BuddyStickerFiles { row ->
            files[row.fileName]?.takeIf { it.id == row.fileId }?.let { ByteArrayInputStream(it.bytes) }
        }
        val produced = try {
            producer(out, stickers)
        } catch (_: TooLarge) {
            failure(ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED)
        }
        if (produced is Outcome.Failure) return produced
        val bytes = out.toByteArray()
        val name = "f" + (++names)
        files[name] = Stored(id, bytes)
        return Outcome.Success(BuddyFile(name, bytes.size.toLong(), sha(bytes), WRAPPED))
    }

    private class TooLarge : IOException()

    private class Bounded(private val max: Long) : ByteArrayOutputStream() {
        override fun write(b: Int) {
            if (size() + 1L > max) throw TooLarge()
            super.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (size().toLong() + len > max) throw TooLarge()
            super.write(b, off, len)
        }
    }

    override suspend fun openFile(id: String, file: BuddyFile): Outcome<InputStream> {
        if (locked) return failure(ErrorCode.STORAGE_LOCKED)
        val stored = files[file.name] ?: return failure(ErrorCode.STORAGE_NOT_FOUND)
        // The vault's associated data: a file opens only under the id it was written for.
        if (stored.id != id) return failure(ErrorCode.CRYPTO_AUTHENTICATION_FAILED)
        return Outcome.Success(ByteArrayInputStream(stored.bytes))
    }

    override suspend fun shredFile(name: String) {
        files.remove(name)?.bytes?.fill(0)
    }

    override suspend fun newPartial(): Outcome<String> {
        val name = "p" + (++names)
        partials[name] = mutableListOf()
        return Outcome.Success(name)
    }

    override suspend fun partialHeld(name: String, size: Long): Outcome<Long> =
        partials[name]?.let { Outcome.Success(it.size.toLong()) } ?: failure(ErrorCode.STORAGE_NOT_FOUND)

    override suspend fun appendPartial(name: String, size: Long, index: Long, sealed: ByteArray): Outcome<Unit> {
        val chunks = partials[name] ?: return failure(ErrorCode.STORAGE_NOT_FOUND)
        // As PartialTransfers: a sealed chunk of the wrong length is the sender's fault.
        if (index !in 0 until TransferCodec.chunkCount(size)) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        val expected = TransferCodec.chunkLength(size, index) + TransferChunks.TAG_SIZE
        if (sealed.size != expected) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        if (index >= failAppendFrom) return failure(ErrorCode.STORAGE_IO)
        if (index != chunks.size.toLong()) return failure(ErrorCode.STORAGE_CORRUPT)
        chunks += sealed.copyOf()
        return Outcome.Unit
    }

    override suspend fun openPartial(name: String, size: Long, id: ByteArray, key: SecretBytes): Outcome<InputStream> {
        val chunks = partials[name] ?: return failure(ErrorCode.STORAGE_NOT_FOUND)
        val out = ByteArrayOutputStream()
        chunks.forEachIndexed { index, sealed ->
            val last = index == chunks.size - 1
            when (val opened = TransferChunks.open(key, id, index.toLong(), last, sealed)) {
                is Outcome.Failure -> return opened
                is Outcome.Success -> out.write(opened.value)
            }
        }
        return Outcome.Success(ByteArrayInputStream(out.toByteArray()))
    }

    override suspend fun shredPartial(name: String) {
        partials.remove(name)
    }

    override suspend fun freeBytes(): Long = free

    override suspend fun sealTransferKey(label: String, key: ByteArray): Outcome<ByteArray> = seal(label, key)

    override suspend fun openTransferKey(label: String, sealed: ByteArray): Outcome<SecretBytes> = open(label, sealed)

    override suspend fun sealBuddyKey(header: ByteArray, key: ByteArray): Outcome<ByteArray> =
        seal("buddy:" + Hex.of(header), key)

    override suspend fun openBuddyKey(header: ByteArray, sealed: ByteArray): Outcome<SecretBytes> =
        open("buddy:" + Hex.of(header), sealed).also { if (it is Outcome.Success) buddyKeysOpened += Hex.of(header) }

    private fun seal(label: String, key: ByteArray): Outcome<ByteArray> =
        if (locked) failure(ErrorCode.STORAGE_LOCKED) else Outcome.Success(label.toByteArray() + byteArrayOf(0) + key)

    private fun open(label: String, sealed: ByteArray): Outcome<SecretBytes> {
        if (locked) return failure(ErrorCode.STORAGE_LOCKED)
        val bound = label.toByteArray() + byteArrayOf(0)
        if (sealed.size <= bound.size || !sealed.copyOf(bound.size).contentEquals(bound)) {
            return failure(ErrorCode.CRYPTO_AUTHENTICATION_FAILED)
        }
        return Outcome.Success(SecretBytes.copyOf(sealed.copyOfRange(bound.size, sealed.size)))
    }

    override suspend fun snapshot(parts: Int): Outcome<BuddySnapshot> {
        if (locked) return failure(ErrorCode.STORAGE_LOCKED)
        val settingRecords = settings.filter { BuddySettings.allowed(it.key, it.value) }
            .map { BuddyRecord.Setting(it.key, it.value) }
        val rows = library.values.map { (record, name) ->
            BuddyStickerRow(record, files.getValue(name).id, name, WRAPPED)
        }
        return Outcome.Success(BuddySnapshot(settingRecords, rows, packs.values.toList(), memberships.toList()))
    }

    override suspend fun mergeSettings(settings: List<BuddyRecord.Setting>): Outcome<Int> =
        Outcome.Success(
            settings.count {
                val fresh = it.key !in this.settings
                if (fresh) this.settings[it.key] = it.value
                fresh
            },
        )

    override suspend fun mergeSticker(sticker: BuddyRecord.Sticker, bytes: ByteArray): Outcome<Boolean> {
        if (Hex.of(sticker.hash) in library) return Outcome.Success(false)
        addSticker(sticker, bytes)
        return Outcome.Success(true)
    }

    override suspend fun mergePacks(
        packs: List<BuddyRecord.Pack>,
        memberships: List<BuddyRecord.Membership>,
    ): Outcome<Int> {
        val added = packs.count { this.packs.putIfAbsent(it.id, it) == null }
        memberships.filter { m -> this.memberships.none { it.packId == m.packId && it.hash.contentEquals(m.hash) } }
            .forEach { this.memberships += it }
        return Outcome.Success(added)
    }

    companion object {
        const val STICKER = "sticker-"
        val WRAPPED = byteArrayOf(7)
        fun sha(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
    }
}

/** One phone: its store and engine; [sent] are the decoded type 16 messages it sent. */
class BuddyPhone(val name: String, test: TestScope, seed: Long, val store: MemoryBuddyStore = MemoryBuddyStore()) {
    val clock = SchedulerClock(test.testScheduler)
    var wire: BuddyWire? = null
    val transfer = BuddyTransferSend { epoch, payload -> wire?.transfer(this, epoch, payload) ?: LinkSend.Closed }
    val engine = BuddyEngine(store, transfer, SeededRandomSource(seed), clock, test.backgroundScope).also { it.start() }
}

/**
 * The chat ratchet and the transfer channel between two phones as buddy backup sees them: ordered and reliable within
 * a session. Transfer frames reach the other engine only for ids it claims, as TransferEngine forwards them.
 */
class BuddyWire(private val test: TestScope, private val a: BuddyPhone, private val b: BuddyPhone) {
    private var epochs = 0
    private var live: Int? = null
    var features = ProtocolFeatures.BUDDY
    val trace = mutableListOf<String>()
    val aborts = mutableListOf<Boolean>()

    /** Called for every transfer frame; may return a changed frame or null (lost). */
    var tamper: (String, TransferMessage) -> TransferMessage? = { _, m -> m }

    /** After a delivered frame; may disconnect. */
    var after: (String, TransferMessage) -> Unit = { _, _ -> }

    /** Every transfer frame sent, as "from:Type". */
    val frames = mutableListOf<String>()

    /** True to lose a type 16 message silently (it still shows in [trace], marked "lost"). */
    var lose: (String, ByteArray) -> Boolean = { _, _ -> false }

    init {
        a.wire = this
        b.wire = this
    }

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

    fun messages(from: String): List<String> = trace.filter { it.startsWith("$from:") }

    fun inject(to: BuddyPhone, payload: ByteArray): Boolean = to.engine.receive(live!!, payload)

    fun transfer(from: BuddyPhone, epoch: Int, payload: ByteArray): LinkSend {
        if (live != epoch) return LinkSend.Closed
        val to = if (from === a) b else a
        val decoded = TransferCodec.decode(payload, ProtocolVersion.MINOR)
        val message = ((decoded as? Outcome.Success)?.value as? DecodedTransfer.Message)?.message
            ?: return LinkSend.Sent
        frames += "${from.name}:${message::class.simpleName}"
        val changed = tamper(from.name, message) ?: return LinkSend.Sent
        test.backgroundScope.launch {
            if (live == epoch && to.engine.claims(changed.id)) {
                to.engine.onTransfer(epoch, changed)
                after(from.name, changed)
            }
        }
        return LinkSend.Sent
    }

    private inner class End(
        override val epoch: Int,
        private val from: BuddyPhone,
        private val to: BuddyPhone,
        override val rank: Int,
    ) : SharedLink {
        override val partnerFeatures: Long get() = features

        override suspend fun send(payload: ByteArray): LinkSend {
            if (live != epoch) return LinkSend.Closed
            val message = (BuddyCodec.decode(payload) as? Outcome.Success)?.value
            val lost = lose(from.name, payload)
            trace += "${from.name}:${message?.let(::describe) ?: "Refused"}" + if (lost) " lost" else ""
            if (!lost) to.engine.receive(epoch, payload)
            return LinkSend.Sent
        }

        override fun abort(security: Boolean) {
            aborts += security
            disconnect()
        }
    }

    private fun describe(message: BuddyMessage): String = when (message) {
        is BuddyMessage.Offer -> "Offer${message.purpose}"
        is BuddyMessage.Have -> "Have" + (if (message.held != null) "Held" else "None") +
            (if (message.refused) "Refused" else "") + (if (message.denied) "Denied" else "")
        is BuddyMessage.Delete -> "Delete${message.reason}"
        is BuddyMessage.Fetch -> "Fetch"
    }
}

/** Valid sticker WebPs (lossless stills of 512 x 512) and their records. */
object BuddyStickers {
    private const val SIDE = 512

    fun bytes(filler: Int): ByteArray = WebPContainer.still(
        (WebPContainer.image(riff(chunk("VP8L", vp8l(filler)))) as Outcome.Success).value,
    )

    fun record(bytes: ByteArray, sensitive: Boolean = false, tags: List<String> = listOf("hug")) = BuddyRecord.Sticker(
        hash = MemoryBuddyStore.sha(bytes),
        animated = false,
        width = SIDE,
        height = SIDE,
        frames = 1,
        durationMs = 0,
        byteSize = bytes.size,
        sensitive = sensitive,
        favorite = false,
        createdAtMillis = 1_000,
        tags = tags,
    )

    private fun vp8l(filler: Int): ByteArray {
        val bits = (SIDE - 1) or ((SIDE - 1) shl 14) or (1 shl 28)
        return byteArrayOf(0x2F) + le32(bits) + ByteArray(filler) { (it % 251).toByte() }
    }

    private fun riff(vararg chunks: ByteArray): ByteArray {
        val body = chunks.fold("WEBP".toByteArray()) { acc, c -> acc + c }
        return "RIFF".toByteArray() + le32(body.size) + body
    }

    private fun chunk(fourCc: String, payload: ByteArray): ByteArray {
        val pad = if (payload.size % 2 == 1) byteArrayOf(0) else ByteArray(0)
        return fourCc.toByteArray() + le32(payload.size) + payload + pad
    }

    private fun le32(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
}
