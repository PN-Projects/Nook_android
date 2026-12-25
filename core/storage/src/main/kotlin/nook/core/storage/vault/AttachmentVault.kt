package nook.core.storage.vault

import nook.core.common.error.ErrorCode
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.primitive.StreamingFileCipher
import nook.core.crypto.primitive.XChaCha20Poly1305
import nook.core.storage.Shredder
import nook.core.storage.keys.WrappedKeyFile
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.channels.SeekableByteChannel
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/**
 * Encrypted attachment vault (SECURITY_AND_THREAT_MODEL.md section 4.5; INTIMATE_MEDIA_PROTECTION.md leak paths 6, 7,
 * 8 and 16).
 *
 * - Every file has its own random key; the key is sealed under the vault key with the attachment identifier as
 *   associated data and stored in the attachment row. Deleting the row crypto-shreds the file.
 * - Content is encrypted while streaming through a bounded buffer; no plaintext file ever exists. Files are written
 *   to a temporary name, synced and renamed atomically, so a crash leaves only a temporary file the sweeper removes.
 * - File names are random and validated on every access, so a stored name can never address a path outside the vault.
 *
 * Not thread-safe per file; distinct files may be written concurrently.
 */
class AttachmentVault(
    private val directory: File,
    private val random: SecureRandomSource,
) {
    private val shredder = Shredder(random)
    data class StoredFile(
        val fileName: String,
        val byteSize: Long,
        val contentHash: ByteArray,
        val wrappedFileKey: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean = other is StoredFile && other.fileName == fileName
        override fun hashCode(): Int = fileName.hashCode()
        override fun toString(): String = "StoredFile(size=$byteSize)"
    }

    data class SweepReport(val removedTemporary: Int, val removedOrphans: Int, val missing: Set<String>) {
        /** Counts only: vault file names never reach logs. */
        override fun toString(): String =
            "SweepReport(temporary=$removedTemporary, orphans=$removedOrphans, missing=${missing.size})"
    }

    /**
     * Streams [source] into the vault. Fails with MEDIA_SIZE_LIMIT_EXCEEDED once more than [maxBytes] arrive (the
     * partial file is shredded). O(size) time, O(buffer) memory.
     */
    fun write(vaultKey: SecretBytes, attachmentId: String, source: InputStream, maxBytes: Long): Outcome<StoredFile> =
        writeWith(vaultKey, attachmentId, maxBytes) { out ->
            copy(source, out)
            Outcome.Unit
        }

    /**
     * Like [write], but [producer] writes the plaintext itself (for example the metadata stripper copying from a
     * picker stream), on the calling thread, so no plaintext ever sits in a pipe or a file. A failure from [producer]
     * shreds what was written and is returned as is. The stream counts, hashes and bounds what passes through it.
     */
    fun writeWith(
        vaultKey: SecretBytes,
        attachmentId: String,
        maxBytes: Long,
        producer: (OutputStream) -> Outcome<Unit>,
    ): Outcome<StoredFile> {
        require(maxBytes > 0) { "Invariant: size limit must be positive" }
        val fileKey = StreamingFileCipher.newFileKey(random)
        return try {
            // Sealing first means a locked or closed vault key fails before any file exists.
            when (val wrapped = fileKey.read { XChaCha20Poly1305.seal(vaultKey, it, keyAd(attachmentId), random) }) {
                is Outcome.Failure -> wrapped
                is Outcome.Success -> encryptToVault(fileKey, attachmentId, maxBytes, wrapped.value, producer)
            }
        } finally {
            fileKey.close()
        }
    }

    /** Encrypts what [producer] writes into [raw], counted, hashed and bounded by [maxBytes]; [raw] stays open. */
    private fun encryptInto(
        raw: FileOutputStream,
        fileKey: SecretBytes,
        attachmentId: String,
        maxBytes: Long,
        producer: (OutputStream) -> Outcome<Unit>,
    ): Outcome<Measured> =
        when (val opened = StreamingFileCipher.encryptingStream(fileKey, KeepOpen(raw), contentAd(attachmentId))) {
            is Outcome.Failure -> opened
            is Outcome.Success -> opened.value.use { encrypting ->
                val measured = Measured(encrypting, maxBytes)
                when (val produced = producer(measured)) {
                    is Outcome.Failure -> produced
                    is Outcome.Success -> Outcome.Success(measured)
                }
            }
        }

    /** Streams into a temporary file, syncs, then renames atomically; any failure shreds the temporary file. */
    private fun encryptToVault(
        fileKey: SecretBytes,
        attachmentId: String,
        maxBytes: Long,
        wrappedKey: ByteArray,
        producer: (OutputStream) -> Outcome<Unit>,
    ): Outcome<StoredFile> {
        directory.mkdirs()
        val fileName = newFileName()
        val temp = File(directory, fileName + TEMP_SUFFIX)
        return try {
            val written = FileOutputStream(temp).use { raw ->
                encryptInto(raw, fileKey, attachmentId, maxBytes, producer).also { raw.fd.sync() }
            }
            when (written) {
                is Outcome.Failure -> written.also { shredQuietly(temp) }
                is Outcome.Success -> {
                    WrappedKeyFile.moveAtomically(temp, File(directory, fileName))
                    Outcome.Success(StoredFile(fileName, written.value.total, written.value.hash(), wrappedKey))
                }
            }
        } catch (limit: SizeLimitExceeded) {
            shredQuietly(temp)
            failure(ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED, cause = limit)
        } catch (io: IOException) {
            shredQuietly(temp)
            failure(ErrorCode.STORAGE_IO, cause = io)
        }
    }

    /** Copies through one bounded buffer; the buffer is zeroed afterwards. O(size). */
    private fun copy(source: InputStream, out: OutputStream) {
        val buffer = ByteArray(BUFFER_SIZE)
        try {
            var read = source.read(buffer)
            while (read >= 0) {
                out.write(buffer, 0, read)
                read = source.read(buffer)
            }
        } finally {
            buffer.fill(0)
        }
    }

    /** Counts, hashes and bounds the plaintext on its way into the encrypting stream. */
    private class Measured(out: OutputStream, private val maxBytes: Long) : FilterOutputStream(out) {
        private val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
            private set

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            total += len
            if (total > maxBytes) throw SizeLimitExceeded()
            digest.update(b, off, len)
            out.write(b, off, len)
        }

        /** The encrypting stream is closed by its owner, never by the producer. */
        override fun close() = flush()

        fun hash(): ByteArray = digest.digest()
    }

    /**
     * Decrypting stream; failures while reading are IOExceptions mapped by [readError]. Results derived from the
     * stream must be discarded unless it was read to the end without error (later segments authenticate later).
     */
    fun openStream(
        vaultKey: SecretBytes,
        attachmentId: String,
        fileName: String,
        wrappedFileKey: ByteArray
    ): Outcome<InputStream> {
        // The name is validated before any key is unwrapped: a bad row costs nothing and touches no path.
        val file = existingFile(fileName) ?: return failure(ErrorCode.STORAGE_NOT_FOUND)
        return withFileKey(vaultKey, attachmentId, wrappedFileKey) { key ->
            val raw = FileInputStream(file)
            StreamingFileCipher.decryptingStream(
                key,
                raw,
                contentAd(attachmentId)
            ).also { if (it is Outcome.Failure) raw.close() }
        }
    }

    /** Random-access decryption for video playback; reads only the segments covering each request. */
    fun openSeekable(
        vaultKey: SecretBytes,
        attachmentId: String,
        fileName: String,
        wrappedFileKey: ByteArray,
    ): Outcome<SeekableByteChannel> {
        val file = existingFile(fileName) ?: return failure(ErrorCode.STORAGE_NOT_FOUND)
        return withFileKey(vaultKey, attachmentId, wrappedFileKey) { key ->
            val channel = FileChannel.open(file.toPath(), StandardOpenOption.READ)
            // Opening authenticates the final segment; on failure the file handle must not leak.
            StreamingFileCipher.seekableDecrypting(key, channel, contentAd(attachmentId))
                .also { if (it is Outcome.Failure) channel.close() }
        }
    }

    /**
     * Removes a file after its key row is gone: overwrite once with random bytes, sync, delete (leak path 16; the key
     * destruction is what makes it unreadable, the overwrite is defense in depth). O(size).
     */
    fun shred(fileName: String): Outcome<Unit> {
        val file = vaultFile(fileName) ?: return failure(ErrorCode.STORAGE_NOT_FOUND)
        if (!file.exists()) return Outcome.Unit
        return try {
            overwriteAndDelete(file)
            Outcome.Unit
        } catch (io: IOException) {
            failure(ErrorCode.STORAGE_IO, cause = io)
        }
    }

    /**
     * Startup reconciliation (DATA_MODEL.md section 5, FR-MEDIA-18): shreds temporary files and files no row refers to,
     * and reports referenced names whose file is missing so their rows can be marked Failed. O(files + referenced).
     */
    fun sweep(referenced: Set<String>): SweepReport {
        val present = HashSet<String>()
        var temporary = 0
        var orphans = 0
        directory.listFiles().orEmpty().forEach { file ->
            when {
                file.isDirectory -> Unit
                file.name.endsWith(TEMP_SUFFIX) -> if (shredQuietly(file)) temporary++
                file.name !in referenced || !FILE_NAME.matches(file.name) -> if (shredQuietly(file)) orphans++
                else -> present += file.name
            }
        }
        return SweepReport(temporary, orphans, referenced - present)
    }

    /**
     * Seals a received item's transfer key under the vault key, bound to [attachmentId] (ADR-069 point 9). While a
     * partial file holds that item's sealed chunks, the database keeps only this form: the database key alone (which
     * needs no user presence) can then never open them.
     */
    fun sealTransferKey(vaultKey: SecretBytes, attachmentId: String, transferKey: ByteArray): Outcome<ByteArray> =
        XChaCha20Poly1305.seal(vaultKey, transferKey, transferKeyAd(attachmentId), random)

    /** The transfer key [sealTransferKey] sealed; fails closed on any change to the blob or the id. */
    fun openTransferKey(vaultKey: SecretBytes, attachmentId: String, sealed: ByteArray): Outcome<SecretBytes> =
        when (val opened = XChaCha20Poly1305.open(vaultKey, sealed, transferKeyAd(attachmentId))) {
            is Outcome.Failure -> opened
            is Outcome.Success -> Outcome.Success(SecretBytes.adopt(opened.value))
        }

    /**
     * Seals a restore's secret under the vault key, bound to the [partner] it serves (ADR-073 item 2): restore keys
     * derived from it then need the vault key, and the blob opens for no other partner.
     */
    fun sealRestoreSecret(vaultKey: SecretBytes, partner: String, secret: ByteArray): Outcome<ByteArray> =
        XChaCha20Poly1305.seal(vaultKey, secret, restoreSecretAd(partner), random)

    /** The secret [sealRestoreSecret] sealed; fails closed on any change to the blob or the partner. */
    fun openRestoreSecret(vaultKey: SecretBytes, partner: String, sealed: ByteArray): Outcome<SecretBytes> =
        when (val opened = XChaCha20Poly1305.open(vaultKey, sealed, restoreSecretAd(partner))) {
            is Outcome.Failure -> opened
            is Outcome.Success -> Outcome.Success(SecretBytes.adopt(opened.value))
        }

    /**
     * Seals the owner's buddy backup key under the vault key, bound to the blob [header] it was derived for (ADR-104
     * item 4), so periodic refreshes need no recovery code and the database key alone never opens it.
     */
    fun sealBuddyKey(vaultKey: SecretBytes, header: ByteArray, key: ByteArray): Outcome<ByteArray> =
        XChaCha20Poly1305.seal(vaultKey, key, buddyKeyAd(header), random)

    /** The key [sealBuddyKey] sealed; fails closed on any change to the blob or the header. */
    fun openBuddyKey(vaultKey: SecretBytes, header: ByteArray, sealed: ByteArray): Outcome<SecretBytes> =
        when (val opened = XChaCha20Poly1305.open(vaultKey, sealed, buddyKeyAd(header))) {
            is Outcome.Failure -> opened
            is Outcome.Success -> Outcome.Success(SecretBytes.adopt(opened.value))
        }

    /** Names currently stored (for tests and the integrity check). */
    fun fileNames(): Set<String> = directory.listFiles().orEmpty().filter { it.isFile }.map { it.name }.toSet()

    private inline fun <T> withFileKey(
        vaultKey: SecretBytes,
        attachmentId: String,
        wrappedFileKey: ByteArray,
        block: (SecretBytes) -> Outcome<T>,
    ): Outcome<T> {
        val opened = XChaCha20Poly1305.open(vaultKey, wrappedFileKey, keyAd(attachmentId))
        val raw = when (opened) {
            is Outcome.Failure -> return opened
            is Outcome.Success -> opened.value
        }
        // Tink copies the key into its cipher object, so ours is zeroed as soon as the stream exists.
        return SecretBytes.adopt(raw).use { key ->
            try {
                block(key)
            } catch (io: IOException) {
                failure(ErrorCode.STORAGE_IO, cause = io)
            }
        }
    }

    private fun existingFile(fileName: String): File? = vaultFile(fileName)?.takeIf { it.isFile }

    private fun vaultFile(fileName: String): File? = if (FILE_NAME.matches(
            fileName
        )
    ) {
        File(directory, fileName)
    } else {
        null
    }

    private fun newFileName(): String = random.nextBytes(
        NAME_BYTES
    ).joinToString("") { HEX.format(it.toInt() and BYTE_MASK) }

    private fun shredQuietly(file: File): Boolean = shredder.shredQuietly(file)

    private fun overwriteAndDelete(file: File) = shredder.shred(file)

    private fun contentAd(attachmentId: String) = DomainLabel.VaultFileContent.associatedData(
        attachmentId.toByteArray()
    )

    private fun keyAd(attachmentId: String) = DomainLabel.VaultFileKey.associatedData(attachmentId.toByteArray())

    private fun transferKeyAd(attachmentId: String) =
        DomainLabel.VaultTransferKey.associatedData(attachmentId.toByteArray())

    private fun buddyKeyAd(header: ByteArray) = DomainLabel.VaultBuddyKey.associatedData(header)

    private fun restoreSecretAd(partner: String) =
        DomainLabel.VaultRestoreSecret.associatedData(partner.toByteArray())

    /** Lets the cipher stream finish its final segment without closing the file before fsync. */
    private class KeepOpen(out: OutputStream) : FilterOutputStream(out) {
        override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)

        override fun close() = flush()
    }

    private class SizeLimitExceeded : IOException("size limit")

    companion object {
        const val BUFFER_SIZE = 64 * 1024
        private const val NAME_BYTES = 16
        private const val TEMP_SUFFIX = ".part"
        private const val HEX = "%02x"
        private const val BYTE_MASK = 0xFF
        private val FILE_NAME = Regex("[0-9a-f]{32}")

        /** Maps an exception thrown while reading a vault stream to the typed taxonomy. */
        fun readError(error: IOException) = when (error) {
            is StreamingFileCipher.AuthenticationFailedException -> ErrorCode.CRYPTO_AUTHENTICATION_FAILED
            is VaultLockedException -> ErrorCode.STORAGE_LOCKED
            else -> ErrorCode.STORAGE_IO
        }
    }
}
