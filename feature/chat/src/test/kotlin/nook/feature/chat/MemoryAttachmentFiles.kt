package nook.feature.chat

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.SecretBytes
import nook.core.crypto.primitive.TransferChunks
import nook.core.protocol.transfer.TransferCodec
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/**
 * The attachment files in memory with the rules of PartialTransfers and the vault: a partial file takes exactly the
 * next sealed chunk, completion opens every chunk under the transfer key (the real cipher) and hashes the plaintext.
 * The vault map stands in for encrypted files; tests read it to compare what arrived.
 */
// Mirrors AttachmentFiles one to one.
@Suppress("TooManyFunctions")
class MemoryAttachmentFiles(private val store: MemoryChatStore) : AttachmentFiles {
    val partials = HashMap<String, ByteArrayOutputStream>()
    val vault = HashMap<String, ByteArray>()
    var space = Long.MAX_VALUE / 4
    var locked = false

    /** Chunk reads served to the sender (to see that a resume does not start over). */
    var reads = 0
        private set
    private var names = 0

    /** Puts [bytes] into the vault as the media pipeline would, ready to offer. */
    fun put(bytes: ByteArray): StoredAttachment {
        val name = "v${names++}"
        vault[name] = bytes.copyOf()
        return StoredAttachment(name, bytes.size.toLong(), sha256(bytes), byteArrayOf(9))
    }

    override suspend fun createPartial(): Outcome<String> = guard {
        val name = "p${names++}"
        partials[name] = ByteArrayOutputStream()
        Outcome.Success(name)
    }

    override suspend fun chunksHeld(name: String, size: Long): Outcome<Long> = guard {
        val file = partials[name] ?: return@guard failure(ErrorCode.STORAGE_NOT_FOUND)
        var held = 0L
        var offset = 0L
        val count = TransferCodec.chunkCount(size)
        while (held < count && offset + record(size, held) <= file.size()) {
            offset += record(size, held)
            held++
        }
        Outcome.Success(held)
    }

    override suspend fun append(
        name: String,
        size: Long,
        index: Long,
        sealed: ByteArray,
        sync: Boolean,
    ): Outcome<Unit> = guard {
        val file = partials[name] ?: return@guard failure(ErrorCode.STORAGE_NOT_FOUND)
        val held = (chunksHeld(name, size) as Outcome.Success).value
        if (index != held || sealed.size != record(size, index)) return@guard failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        file.write(sealed)
        Outcome.Unit
    }

    override suspend fun complete(
        attachmentId: String,
        partialName: String,
        size: Long,
        transferId: ByteArray,
        transferKey: SecretBytes,
    ): Outcome<StoredAttachment> = guard {
        val sealed = partials[partialName]?.toByteArray() ?: return@guard failure(ErrorCode.STORAGE_NOT_FOUND)
        val count = TransferCodec.chunkCount(size)
        val plain = ByteArrayOutputStream()
        var offset = 0
        for (index in 0 until count) {
            val length = record(size, index)
            if (offset + length > sealed.size) return@guard failure(ErrorCode.PROTOCOL_INVALID_FIELD)
            val chunk = sealed.copyOfRange(offset, offset + length)
            val opened = TransferChunks.open(transferKey, transferId, index, index == count - 1, chunk)
            plain.write((opened as? Outcome.Success)?.value ?: return@guard failure(ErrorCode.STORAGE_IO))
            offset += length
        }
        val bytes = plain.toByteArray()
        val name = "v${names++}"
        vault[name] = bytes
        Outcome.Success(StoredAttachment(name, bytes.size.toLong(), sha256(bytes), byteArrayOf(7)))
    }

    override suspend fun shredPartial(name: String): Outcome<Unit> {
        partials.remove(name)
        return Outcome.Unit
    }

    /** A stand-in for sealing under the vault key: marked, bound to the id, and never the plain key itself. */
    override suspend fun sealTransferKey(attachmentId: String, transferKey: SecretBytes): Outcome<ByteArray> = guard {
        Outcome.Success(SEALED_MARK + binding(attachmentId) + transferKey.read { key -> key.reversedArray() })
    }

    override suspend fun openTransferKey(attachmentId: String, sealed: ByteArray): Outcome<SecretBytes> = guard {
        val head = SEALED_MARK + binding(attachmentId)
        if (sealed.size != head.size + TransferChunks.KEY_SIZE || !sealed.copyOf(head.size).contentEquals(head)) {
            return@guard failure(ErrorCode.CRYPTO_AUTHENTICATION_FAILED)
        }
        Outcome.Success(SecretBytes.adopt(sealed.copyOfRange(head.size, sealed.size).reversedArray()))
    }

    private fun binding(attachmentId: String): ByteArray = sha256(attachmentId.toByteArray()).copyOf(BINDING)

    override suspend fun shredVaultFile(fileName: String): Outcome<Unit> {
        vault.remove(fileName)
        return Outcome.Unit
    }

    override suspend fun openSource(
        attachmentId: String,
        fileName: String,
        wrappedFileKey: ByteArray,
    ): Outcome<ChunkSource> = guard {
        if (fileName !in vault) return@guard failure(ErrorCode.STORAGE_NOT_FOUND)
        Outcome.Success(
            object : ChunkSource {
                override suspend fun read(offset: Long, length: Int): Outcome<ByteArray> {
                    if (locked) return failure(ErrorCode.STORAGE_LOCKED)
                    val bytes = vault[fileName] ?: return failure(ErrorCode.STORAGE_NOT_FOUND)
                    reads++
                    return Outcome.Success(bytes.copyOfRange(offset.toInt(), offset.toInt() + length))
                }

                override fun close() = Unit
            },
        )
    }

    override suspend fun shredAttachment(attachmentId: String): Outcome<Unit> = guard {
        val row = store.attachments.remove(attachmentId) ?: return@guard failure(ErrorCode.STORAGE_NOT_FOUND)
        row.vaultFileName?.let(vault::remove)
        row.partialFileName?.let(partials::remove)
        Outcome.Unit
    }

    override suspend fun checkpoint(): Outcome<Unit> = Outcome.Unit

    override suspend fun usableSpace(): Long = space

    private fun record(size: Long, index: Long): Int = TransferCodec.chunkLength(size, index) + TransferChunks.TAG_SIZE

    private inline fun <T> guard(block: () -> Outcome<T>): Outcome<T> =
        if (locked) failure(ErrorCode.STORAGE_LOCKED) else block()

    companion object {
        fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

        /** Starts every stand-in sealed transfer key (tests tell it from a plain key by this and its size). */
        val SEALED_MARK = byteArrayOf(0x53, 0x4b)
        private const val BINDING = 4
    }
}
