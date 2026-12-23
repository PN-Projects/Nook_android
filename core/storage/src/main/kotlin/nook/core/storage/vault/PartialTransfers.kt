package nook.core.storage.vault

import android.annotation.SuppressLint
import nook.core.common.error.ErrorCode
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.SecretBytes
import nook.core.crypto.primitive.TransferChunks
import nook.core.storage.Shredder
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile

/**
 * Incoming attachments while they arrive (ADR-068, PROTOCOL.md section 7). Chunks are appended exactly as received,
 * still sealed under the attachment's transfer key, so no plaintext of an unfinished file ever exists on disk.
 * Chunk i starts at i x ([chunkSize] + tag), so the number of chunks held follows from the file's length and a resume
 * needs no other record. A torn tail (a crash mid-append) is cut back to the last whole chunk.
 *
 * File names are random and validated on every access. Not thread-safe per file: the attachment engine is the one
 * writer of each file.
 */
class PartialTransfers(
    private val directory: File,
    private val random: SecureRandomSource,
    private val chunkSize: Int,
) {
    private val shredder = Shredder(random)
    private val record = chunkSize + TransferChunks.TAG_SIZE

    init {
        require(chunkSize > 0) { "Invariant: chunks hold at least one byte" }
    }

    /** A new, empty partial file; its name is stored with the attachment row. */
    fun create(): Outcome<String> = io {
        directory.mkdirs()
        val name = random.nextBytes(NAME_BYTES).joinToString("") { HEX.format(it.toInt() and BYTE_MASK) }
        File(directory, name).createNewFile()
        name
    }

    /** Whole chunks held for a file of [size] bytes, cutting a torn tail back first. O(1). */
    fun chunksHeld(name: String, size: Long): Outcome<Long> {
        val file = file(name) ?: return failure(ErrorCode.STORAGE_NOT_FOUND)
        if (!file.isFile) return failure(ErrorCode.STORAGE_NOT_FOUND)
        return io {
            RandomAccessFile(file, "rw").use { raf ->
                val length = raf.length()
                val held = held(length, size)
                val whole = offset(held, size)
                if (whole != length) raf.setLength(whole)
                held
            }
        }
    }

    /**
     * Appends chunk [index] of a file of [size] bytes. It must be exactly the next chunk; anything else is
     * PROTOCOL_INVALID_FIELD (the transfer is corrupt). The data is synced before success, so a resume never asks
     * for a chunk past one that was lost. O(chunk).
     */
    fun append(name: String, size: Long, index: Long, sealed: ByteArray, sync: Boolean = true): Outcome<Unit> {
        val file = file(name)?.takeIf { it.isFile } ?: return failure(ErrorCode.STORAGE_NOT_FOUND)
        val expected = expectedSealedLength(size, index) ?: return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        if (sealed.size != expected) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        return io {
            RandomAccessFile(file, "rw").use { raf ->
                if (raf.length() != offset(index, size)) throw OutOfOrder()
                raf.seek(raf.length())
                raf.write(sealed)
                // Unsynced chunks lost to a crash are cut back as a torn tail or found missing, then asked for again.
                if (sync) raf.fd.sync()
            }
        }
    }

    /**
     * The plaintext of a complete partial file, opened chunk by chunk under [transferKey] as it is read. A chunk that
     * does not open throws [StreamingCorruption] (CRYPTO_AUTHENTICATION_FAILED for the caller); nothing read from a
     * stream that failed may be kept. O(chunk) memory.
     */
    fun openPlaintext(name: String, size: Long, id: ByteArray, transferKey: SecretBytes): Outcome<InputStream> {
        val file = file(name)?.takeIf { it.isFile } ?: return failure(ErrorCode.STORAGE_NOT_FOUND)
        if (file.length() != offset(chunkCount(size), size)) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        return io { PlaintextStream(FileInputStream(file), size, id.copyOf(), transferKey) }
    }

    /** Overwrites and removes a partial file; a missing one is already gone. O(size). */
    fun shred(name: String): Outcome<Unit> {
        val file = file(name) ?: return failure(ErrorCode.STORAGE_NOT_FOUND)
        if (!file.exists()) return Outcome.Unit
        return io { shredder.shred(file) }
    }

    /** Bytes free where partial files live (the vault shares the volume). O(1). */
    // getAllocatableBytes would count other apps' clearable caches as free; the conservative figure keeps the
    // reserve honest, so a transfer never starts that only fits after the system clears something.
    @SuppressLint("UsableSpace")
    fun usableSpace(): Long = directory.apply { mkdirs() }.usableSpace

    /** Startup sweep (FR-MEDIA-18): shreds every partial file no attachment row names. Returns how many. */
    fun sweep(referenced: Set<String>): Int = directory.listFiles().orEmpty().count { file ->
        val orphan = file.isFile && (file.name !in referenced || !FILE_NAME.matches(file.name))
        orphan && shredder.shredQuietly(file)
    }

    /** Names on disk (tests and the integrity check). */
    fun names(): Set<String> = directory.listFiles().orEmpty().filter { it.isFile }.map { it.name }.toSet()

    private fun chunkCount(size: Long): Long = (size + chunkSize - 1) / chunkSize

    private fun plainLength(size: Long, index: Long): Int =
        if (index == chunkCount(size) - 1) (size - index * chunkSize).toInt() else chunkSize

    private fun expectedSealedLength(size: Long, index: Long): Int? = when {
        size <= 0 || index !in 0 until chunkCount(size) -> null
        else -> plainLength(size, index) + TransferChunks.TAG_SIZE
    }

    /** Where chunk [index] starts; for index == count, the whole file's length. */
    private fun offset(index: Long, size: Long): Long {
        val count = chunkCount(size)
        return if (index < count) index * record else (count - 1) * record + expectedSealedLength(size, count - 1)!!
    }

    private fun held(length: Long, size: Long): Long {
        val count = chunkCount(size)
        return if (length >= offset(count, size)) count else minOf(length / record, count - 1)
    }

    private fun file(name: String): File? = if (FILE_NAME.matches(name)) File(directory, name) else null

    private inline fun <T> io(block: () -> T): Outcome<T> = try {
        Outcome.Success(block())
    } catch (error: OutOfOrder) {
        failure(ErrorCode.PROTOCOL_INVALID_FIELD, cause = error)
    } catch (error: IOException) {
        failure(ErrorCode.STORAGE_IO, cause = error)
    }

    private class OutOfOrder : IOException("chunk out of order")

    /** A chunk failed to open: the partner's file is corrupt or forged. */
    class StreamingCorruption : IOException("chunk failed authentication")

    /** Reads sealed records and yields their plaintext; buffers one chunk, zeroed as it is replaced and on close. */
    private inner class PlaintextStream(
        private val source: InputStream,
        private val size: Long,
        private val id: ByteArray,
        private val key: SecretBytes,
    ) : InputStream() {
        private val count = chunkCount(size)
        private var index = 0L
        private var plain = ByteArray(0)
        private var position = 0

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and BYTE_MASK
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (position == plain.size && !next()) return -1
            val n = minOf(len, plain.size - position)
            plain.copyInto(b, off, position, position + n)
            position += n
            return n
        }

        private fun next(): Boolean {
            if (index == count) return false
            val sealed = ByteArray(plainLength(size, index) + TransferChunks.TAG_SIZE)
            var filled = 0
            while (filled < sealed.size) {
                val n = source.read(sealed, filled, sealed.size - filled)
                if (n < 0) throw StreamingCorruption()
                filled += n
            }
            val last = index == count - 1
            val opened = TransferChunks.open(key, id, index, last, sealed)
            plain.fill(0)
            plain = (opened as? Outcome.Success)?.value ?: throw StreamingCorruption()
            position = 0
            index++
            return true
        }

        override fun close() {
            plain.fill(0)
            source.close()
        }
    }

    private companion object {
        const val NAME_BYTES = 16
        const val HEX = "%02x"
        const val BYTE_MASK = 0xFF
        val FILE_NAME = Regex("[0-9a-f]{32}")
    }
}
