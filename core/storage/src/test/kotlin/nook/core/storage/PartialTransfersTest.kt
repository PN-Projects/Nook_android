package nook.core.storage

import nook.core.common.error.ErrorCode
import nook.core.common.platform.JvmSecureRandomSource
import nook.core.common.result.Outcome
import nook.core.crypto.SecretBytes
import nook.core.crypto.primitive.TransferChunks
import nook.core.storage.vault.AttachmentVault
import nook.core.storage.vault.PartialTransfers
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest

/** Partial incoming transfers (ADR-068): sealed on disk, resumable, order-checked, streamed into the vault. */
class PartialTransfersTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val random = JvmSecureRandomSource()
    private val id = ByteArray(16) { it.toByte() }
    private val key = SecretBytes.random(32, random)

    private fun store(dir: File) = PartialTransfers(dir, random, CHUNK)

    private fun plain(size: Int) = ByteArray(size) { (it % 251).toByte() }

    private fun sealed(plain: ByteArray, index: Int): ByteArray {
        val count = (plain.size + CHUNK - 1) / CHUNK
        val part = plain.copyOfRange(index * CHUNK, minOf(plain.size, (index + 1) * CHUNK))
        return TransferChunks.seal(key, id, index.toLong(), index == count - 1, part).value()
    }

    @Test
    fun `chunks append in order resume after a torn tail and stream back as plaintext`() {
        val dir = temp.newFolder("partial")
        val store = store(dir)
        val data = plain(CHUNK * 3 + 17)
        val size = data.size.toLong()
        val name = store.create().value()
        assertEquals(0L, store.chunksHeld(name, size).value())
        repeat(2) { assertTrue(store.append(name, size, it.toLong(), sealed(data, it)) is Outcome.Success) }
        // A crash half-way through the third chunk leaves a torn tail: it is cut back, and the resume asks for 2.
        RandomAccessFile(File(dir, name), "rw").use { file ->
            file.seek(file.length())
            file.write(ByteArray(9))
        }
        assertEquals(2L, store.chunksHeld(name, size).value())
        listOf(2, 3).forEach { store.append(name, size, it.toLong(), sealed(data, it)).value() }
        assertEquals(4L, store.chunksHeld(name, size).value())
        // No plaintext window on disk.
        assertFalse(File(dir, name).readBytes().indexOf(data.copyOfRange(100, 132)) >= 0)
        val read = store.openPlaintext(name, size, id, key).value().use { it.readBytes() }
        assertArrayEquals(data, read)
        store.shred(name).value()
        assertTrue(store.names().isEmpty())
    }

    @Test
    fun `a chunk out of order or of the wrong length is refused and changes nothing`() {
        val store = store(temp.newFolder("partial"))
        val data = plain(CHUNK * 2 + 5)
        val size = data.size.toLong()
        val name = store.create().value()
        val invalid = ErrorCode.PROTOCOL_INVALID_FIELD
        assertEquals(invalid, store.append(name, size, 1, sealed(data, 1)).code())
        assertEquals(invalid, store.append(name, size, 0, sealed(data, 2)).code()) // The last chunk's length.
        assertEquals(invalid, store.append(name, size, 3, ByteArray(21)).code())
        assertEquals(0L, store.chunksHeld(name, size).value())
        store.append(name, size, 0, sealed(data, 0)).value()
        assertEquals(invalid, store.append(name, size, 0, sealed(data, 0)).code())
        assertEquals(1L, store.chunksHeld(name, size).value())
        // An unfinished file cannot be opened as plaintext.
        assertEquals(invalid, store.openPlaintext(name, size, id, key).code())
    }

    @Test
    fun `a forged chunk fails while streaming and the vault keeps nothing`() {
        val dir = temp.newFolder("partial")
        val store = store(dir)
        val data = plain(CHUNK + 3)
        val name = store.create().value()
        val forged = sealed(data, 0).also { it[5] = (it[5].toInt() xor 1).toByte() }
        store.append(name, data.size.toLong(), 0, forged).value()
        store.append(name, data.size.toLong(), 1, sealed(data, 1)).value()
        val vaultDir = temp.newFolder("vault")
        val vault = AttachmentVault(vaultDir, random)
        val stream = store.openPlaintext(name, data.size.toLong(), id, key).value()
        val written = try {
            vault.write(key, "att", stream, data.size.toLong())
        } catch (corrupt: IOException) {
            assertTrue(corrupt is PartialTransfers.StreamingCorruption)
            null
        }
        assertTrue("nothing reaches the vault", written == null || written is Outcome.Failure)
        assertTrue(vault.fileNames().isEmpty())
    }

    @Test
    fun `the plaintext hash equals the sender's hash for files of every chunk boundary`() {
        val store = store(temp.newFolder("partial"))
        listOf(1, CHUNK - 1, CHUNK, CHUNK + 1, CHUNK * 2).forEach { size ->
            val data = plain(size)
            val name = store.create().value()
            val count = (size + CHUNK - 1) / CHUNK
            repeat(count) { store.append(name, size.toLong(), it.toLong(), sealed(data, it)).value() }
            assertEquals(count.toLong(), store.chunksHeld(name, size.toLong()).value())
            val hash = MessageDigest.getInstance("SHA-256")
            store.openPlaintext(name, size.toLong(), id, key).value().use { hash.update(it.readBytes()) }
            assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(data), hash.digest())
        }
    }

    @Test
    fun `the sweep shreds partial files no row names and invalid names never touch a path`() {
        val dir = temp.newFolder("partial")
        val store = store(dir)
        val kept = store.create().value()
        store.create().value()
        File(dir, "stray.tmp").writeBytes(byteArrayOf(1))
        assertEquals(2, store.sweep(setOf(kept)))
        assertEquals(setOf(kept), store.names())
        assertEquals(ErrorCode.STORAGE_NOT_FOUND, store.chunksHeld("../vault.key", 10).code())
        assertEquals(ErrorCode.STORAGE_NOT_FOUND, store.shred("../x").code())
    }

    private fun <T> Outcome<T>.value(): T = (this as Outcome.Success).value

    private fun Outcome<*>.code(): ErrorCode = (this as Outcome.Failure).error.code

    private fun ByteArray.indexOf(needle: ByteArray): Int {
        outer@ for (i in 0..size - needle.size) {
            for (j in needle.indices) if (this[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    private companion object {
        const val CHUNK = 1000
    }
}
