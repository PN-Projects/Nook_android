package nook.feature.chat

import kotlinx.coroutines.withContext
import nook.core.common.error.ErrorCode
import nook.core.common.platform.DispatcherProvider
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.SecretBytes
import nook.core.storage.StorageSession
import nook.core.storage.UnlockedStorage
import nook.core.storage.vault.AttachmentVault
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

/** A received file now in the vault, with the SHA-256 of its plaintext (checked against the offer). */
class StoredAttachment(val fileName: String, val byteSize: Long, contentHash: ByteArray, wrappedFileKey: ByteArray) {
    val contentHash: ByteArray = contentHash.copyOf()
    val wrappedFileKey: ByteArray = wrappedFileKey.copyOf()

    override fun toString(): String = "StoredAttachment(size=$byteSize)"
}

/** Reads an own vault file in chunks while it is sent; closed when the transfer ends or storage locks. */
interface ChunkSource : Closeable {
    /** Exactly [length] plaintext bytes at [offset], or a typed error (STORAGE_LOCKED after lock). */
    suspend fun read(offset: Long, length: Int): Outcome<ByteArray>
}

/**
 * The files behind attachments (ADR-068): partial transfers, still sealed under the transfer key, and the vault. File
 * names never leave this seam in logs or errors. Every call is bounded in memory (one chunk or one stream buffer).
 */
// One seam for the file side of transfers; each function is one storage operation.
@Suppress("TooManyFunctions")
interface AttachmentFiles {
    suspend fun createPartial(): Outcome<String>

    /** Whole chunks a partial file holds (a torn tail is cut back first). */
    suspend fun chunksHeld(name: String, size: Long): Outcome<Long>

    /** Appends exactly the next chunk, synced to disk when [sync]; PROTOCOL_INVALID_FIELD for anything else. */
    suspend fun append(name: String, size: Long, index: Long, sealed: ByteArray, sync: Boolean): Outcome<Unit>

    /**
     * Decrypts a complete partial file as a stream into the vault under a new per-file key bound to [attachmentId].
     * No plaintext file exists at any point (PROTOCOL.md section 7). The caller compares the hash.
     */
    suspend fun complete(
        attachmentId: String,
        partialName: String,
        size: Long,
        transferId: ByteArray,
        transferKey: SecretBytes,
    ): Outcome<StoredAttachment>

    suspend fun shredPartial(name: String): Outcome<Unit>

    /**
     * Seals a received item's transfer key under the vault key (ADR-069 point 9): only this form is stored while its
     * partial file exists. Needs the unlocked vault (STORAGE_LOCKED otherwise).
     */
    suspend fun sealTransferKey(attachmentId: String, transferKey: SecretBytes): Outcome<ByteArray>

    /** Opens what [sealTransferKey] sealed; fails closed on any change. */
    suspend fun openTransferKey(attachmentId: String, sealed: ByteArray): Outcome<SecretBytes>

    /** A vault file no row names any more (for example one whose hash did not match). */
    suspend fun shredVaultFile(fileName: String): Outcome<Unit>

    suspend fun openSource(attachmentId: String, fileName: String, wrappedFileKey: ByteArray): Outcome<ChunkSource>

    /** Crypto-shreds an attachment: row (wrapped key and thumbnail), vault file, partial file, then the WAL. */
    suspend fun shredAttachment(attachmentId: String): Outcome<Unit>

    /** Truncates the write-ahead log so removed rows leave no page image behind. */
    suspend fun checkpoint(): Outcome<Unit>

    /** Bytes free for partial and vault files; 0 when unknown (then nothing is fetched). */
    suspend fun usableSpace(): Long
}

/** The real files, inside the storage session's lease; blocking work runs on the IO dispatcher. */
class VaultAttachmentFiles(
    private val session: StorageSession,
    private val dispatchers: DispatcherProvider,
) : AttachmentFiles {
    override suspend fun createPartial(): Outcome<String> = io { it.partials.create() }

    override suspend fun chunksHeld(name: String, size: Long): Outcome<Long> = io { it.partials.chunksHeld(name, size) }

    override suspend fun append(
        name: String,
        size: Long,
        index: Long,
        sealed: ByteArray,
        sync: Boolean,
    ): Outcome<Unit> = io { it.partials.append(name, size, index, sealed, sync) }

    override suspend fun complete(
        attachmentId: String,
        partialName: String,
        size: Long,
        transferId: ByteArray,
        transferKey: SecretBytes,
    ): Outcome<StoredAttachment> = io { storage ->
        when (val opened = storage.partials.openPlaintext(partialName, size, transferId, transferKey)) {
            is Outcome.Failure -> opened
            is Outcome.Success -> opened.value.use { plain ->
                when (val written = storage.vault.write(attachmentId, plain, size)) {
                    is Outcome.Failure -> written
                    is Outcome.Success -> written.value.let {
                        Outcome.Success(StoredAttachment(it.fileName, it.byteSize, it.contentHash, it.wrappedFileKey))
                    }
                }
            }
        }
    }

    override suspend fun shredPartial(name: String): Outcome<Unit> = io { it.partials.shred(name) }

    override suspend fun sealTransferKey(attachmentId: String, transferKey: SecretBytes): Outcome<ByteArray> =
        io { storage -> transferKey.read { storage.vault.sealTransferKey(attachmentId, it) } }

    override suspend fun openTransferKey(attachmentId: String, sealed: ByteArray): Outcome<SecretBytes> =
        io { it.vault.openTransferKey(attachmentId, sealed) }

    override suspend fun shredVaultFile(fileName: String): Outcome<Unit> = io { it.vault.shred(fileName) }

    override suspend fun openSource(
        attachmentId: String,
        fileName: String,
        wrappedFileKey: ByteArray,
    ): Outcome<ChunkSource> = io { storage ->
        when (val opened = storage.vault.openSeekable(attachmentId, fileName, wrappedFileKey)) {
            is Outcome.Failure -> opened
            is Outcome.Success -> Outcome.Success(ChannelSource(opened.value))
        }
    }

    override suspend fun shredAttachment(attachmentId: String): Outcome<Unit> =
        flatten(session.withStorage { it.shredAttachment(attachmentId) })

    override suspend fun checkpoint(): Outcome<Unit> = flatten(session.withStorage { it.checkpointTruncate() })

    override suspend fun usableSpace(): Long =
        (io { Outcome.Success(it.partials.usableSpace()) } as? Outcome.Success)?.value ?: 0L

    private suspend fun <T> io(block: (UnlockedStorage) -> Outcome<T>): Outcome<T> =
        flatten(session.withStorage { storage -> withContext(dispatchers.io) { block(storage) } })

    private fun <T> flatten(outer: Outcome<Outcome<T>>): Outcome<T> = when (outer) {
        is Outcome.Failure -> outer
        is Outcome.Success -> outer.value
    }

    /** Positional reads from the vault's decrypting channel, on the IO dispatcher; the buffer is the caller's. */
    private inner class ChannelSource(private val channel: SeekableByteChannel) : ChunkSource {
        override suspend fun read(offset: Long, length: Int): Outcome<ByteArray> = withContext(dispatchers.io) {
            try {
                val bytes = ByteArray(length)
                val buffer = ByteBuffer.wrap(bytes)
                channel.position(offset)
                while (buffer.hasRemaining()) {
                    if (channel.read(buffer) < 0) return@withContext failure(ErrorCode.STORAGE_CORRUPT)
                }
                Outcome.Success(bytes)
            } catch (error: IOException) {
                failure(AttachmentVault.readError(error), cause = error)
            }
        }

        override fun close() = channel.close()
    }
}
