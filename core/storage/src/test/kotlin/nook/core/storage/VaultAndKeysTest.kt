package nook.core.storage

import nook.core.common.error.ErrorCode
import nook.core.common.platform.JvmSecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.primitive.StreamingFileCipher
import nook.core.storage.keys.StorageKey
import nook.core.storage.keys.WrappedKeyFile
import nook.core.storage.vault.AttachmentVault
import nook.core.storage.vault.VaultLockedException
import nook.core.testing.FakeKeyWrapper
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class VaultAndKeysTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val random = JvmSecureRandomSource()
    private val vaultKey = SecretBytes.random(32, random)

    private fun vault(dir: File = temp.newFolder("vault")) = AttachmentVault(dir, random)

    @Test
    fun `vault round trips streams and seeks without plaintext on disk`() {
        val dir = temp.newFolder("v")
        val vault = vault(dir)
        val plain = ByteArray(StreamingFileCipher.SEGMENT_SIZE * 3 + 77) { (it % 251).toByte() }
        val stored = vault.write(vaultKey, "att-1", ByteArrayInputStream(plain), maxBytes = plain.size.toLong()).value()
        assertEquals(plain.size.toLong(), stored.byteSize)
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(plain), stored.contentHash)
        assertEquals(setOf(stored.fileName), vault.fileNames())

        // Stolen-file inspection: no 32-byte window of the plaintext appears in the file.
        val onDisk = File(dir, stored.fileName).readBytes()
        assertFalse(onDisk.indexOf(plain.copyOfRange(1000, 1032)) >= 0)

        val read = vault.openStream(
            vaultKey,
            "att-1",
            stored.fileName,
            stored.wrappedFileKey
        ).value().use { it.readBytes() }
        assertArrayEquals(plain, read)

        vault.openSeekable(vaultKey, "att-1", stored.fileName, stored.wrappedFileKey).value().use { channel ->
            assertEquals(plain.size.toLong(), channel.size())
            val buffer = ByteBuffer.allocate(100)
            channel.position(StreamingFileCipher.SEGMENT_SIZE * 2L - 50)
            while (buffer.hasRemaining()) channel.read(buffer)
            val start = StreamingFileCipher.SEGMENT_SIZE * 2 - 50
            assertArrayEquals(plain.copyOfRange(start, start + 100), buffer.array())
        }
    }

    @Test
    fun `a restore secret opens only for the partner it was sealed for, unchanged`() {
        val vault = vault()
        val secret = ByteArray(32) { it.toByte() }
        val sealed = vault.sealRestoreSecret(vaultKey, "partner-a", secret).value()
        vault.openRestoreSecret(vaultKey, "partner-a", sealed).value().use { opened ->
            assertArrayEquals(secret, opened.read { it.copyOf() })
        }
        assertTrue(vault.openRestoreSecret(vaultKey, "partner-b", sealed) is Outcome.Failure)
        val flipped = sealed.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 1).toByte() }
        assertTrue(vault.openRestoreSecret(vaultKey, "partner-a", flipped) is Outcome.Failure)
        val otherKey = SecretBytes.random(32, random)
        assertTrue(vault.openRestoreSecret(otherKey, "partner-a", sealed) is Outcome.Failure)
    }

    @Test
    fun `file keys are bound to their attachment and to the vault key`() {
        val vault = vault()
        val stored = vault.write(vaultKey, "att-1", ByteArrayInputStream(ByteArray(10)), 100).value()
        // Moving a wrapped key to another row fails closed.
        assertEquals(
            ErrorCode.CRYPTO_AUTHENTICATION_FAILED,
            vault.openStream(vaultKey, "att-2", stored.fileName, stored.wrappedFileKey).code(),
        )
        val otherKey = SecretBytes.random(32, random)
        assertEquals(
            ErrorCode.CRYPTO_AUTHENTICATION_FAILED,
            vault.openStream(otherKey, "att-1", stored.fileName, stored.wrappedFileKey).code(),
        )
        // A closed (locked) vault key is refused before any file is created.
        val locked = SecretBytes.random(32, random).also { it.close() }
        assertEquals(
            ErrorCode.CRYPTO_KEY_UNAVAILABLE,
            vault.write(locked, "att-3", ByteArrayInputStream(ByteArray(10)), 100).code(),
        )
        assertEquals(setOf(stored.fileName), vault.fileNames())
    }

    @Test
    fun `transfer keys are sealed under the vault key and bound to their attachment`() {
        val vault = vault()
        val transferKey = ByteArray(32) { (it + 1).toByte() }
        val sealed = vault.sealTransferKey(vaultKey, "a1", transferKey).value()
        assertTrue("the stored form never contains the key", sealed.indexOf(transferKey) < 0)
        val opened = vault.openTransferKey(vaultKey, "a1", sealed).value()
        assertTrue(opened.read { it.contentEquals(transferKey) })
        assertEquals(ErrorCode.CRYPTO_AUTHENTICATION_FAILED, vault.openTransferKey(vaultKey, "a2", sealed).code())
        val otherKey = SecretBytes.random(32, random)
        assertEquals(ErrorCode.CRYPTO_AUTHENTICATION_FAILED, vault.openTransferKey(otherKey, "a1", sealed).code())
        sealed[sealed.size - 1] = (sealed.last() + 1).toByte()
        assertEquals(ErrorCode.CRYPTO_AUTHENTICATION_FAILED, vault.openTransferKey(vaultKey, "a1", sealed).code())
    }

    @Test
    fun `tampered files fail closed with the authentication error`() {
        val dir = temp.newFolder("t")
        val vault = vault(dir)
        val plain = ByteArray(StreamingFileCipher.SEGMENT_SIZE * 2) { 1 }
        val stored = vault.write(vaultKey, "a", ByteArrayInputStream(plain), plain.size.toLong()).value()
        val file = File(dir, stored.fileName)
        val bytes = file.readBytes()
        bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 1).toByte()
        file.writeBytes(bytes)
        val error = runCatching {
            vault.openStream(vaultKey, "a", stored.fileName, stored.wrappedFileKey).value().use { it.readBytes() }
        }.exceptionOrNull()
        assertTrue(error is IOException)
        assertEquals(ErrorCode.CRYPTO_AUTHENTICATION_FAILED, AttachmentVault.readError(error as IOException))

        // Truncated to a segment boundary: the seekable view refuses to open at all.
        file.writeBytes(file.readBytes().copyOf(StreamingFileCipher.SEGMENT_SIZE))
        assertEquals(
            ErrorCode.CRYPTO_AUTHENTICATION_FAILED,
            vault.openSeekable(vaultKey, "a", stored.fileName, stored.wrappedFileKey).code(),
        )
    }

    @Test
    fun `the streaming writer stores exactly what the producer writes, counted and hashed`() {
        val dir = temp.newFolder("w")
        val vault = vault(dir)
        val plain = ByteArray(StreamingFileCipher.SEGMENT_SIZE + 999) { (it % 241).toByte() }
        val stored = vault.writeWith(vaultKey, "att-w", plain.size.toLong()) { out ->
            // A media pipeline writes in uneven pieces, as an encoder or a stripper does.
            out.write(plain, 0, 10)
            out.write(plain[10].toInt())
            out.write(plain, 11, plain.size - 11)
            Outcome.Unit
        }.value()
        assertEquals(plain.size.toLong(), stored.byteSize)
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(plain), stored.contentHash)
        val read = vault.openStream(vaultKey, "att-w", stored.fileName, stored.wrappedFileKey).value().use {
            it.readBytes()
        }
        assertArrayEquals(plain, read)
        assertEquals("no temporary file is left", setOf(stored.fileName), dir.list().orEmpty().toSet())
    }

    @Test
    fun `the streaming writer keeps nothing when the producer fails or writes too much`() {
        val dir = temp.newFolder("wf")
        val vault = vault(dir)
        val refused = vault.writeWith(vaultKey, "a", 100) { out ->
            out.write(ByteArray(50))
            failure(ErrorCode.MEDIA_UNSUPPORTED_FORMAT)
        }
        assertEquals(ErrorCode.MEDIA_UNSUPPORTED_FORMAT, refused.code())
        val tooMuch = vault.writeWith(vaultKey, "b", 100) { out ->
            out.write(ByteArray(101))
            Outcome.Unit
        }
        assertEquals(ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED, tooMuch.code())
        val thrown = vault.writeWith(vaultKey, "c", 100) { throw IOException("encoder") }
        assertEquals(ErrorCode.STORAGE_IO, thrown.code())
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `size limit and source failures leave no file behind`() {
        val dir = temp.newFolder("l")
        val vault = vault(dir)
        assertEquals(
            ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED,
            vault.write(vaultKey, "big", ByteArrayInputStream(ByteArray(1001)), 1000).code(),
        )
        val failing = object : InputStream() {
            var count = 0
            override fun read(): Int = if (count++ < 10) 1 else throw IOException("source")
            override fun read(b: ByteArray, off: Int, len: Int): Int = if (count++ < 2) {
                len.coerceAtMost(
                    10
                )
            } else {
                throw IOException("source")
            }
        }
        assertEquals(ErrorCode.STORAGE_IO, vault.write(vaultKey, "f", failing, 10_000).code())
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `stored names are validated so a row can never address a path outside the vault`() {
        val vault = vault()
        listOf("../../databases/nook.db", "ABCDEF", "0".repeat(31), "/etc/passwd").forEach { name ->
            assertEquals(ErrorCode.STORAGE_NOT_FOUND, vault.openStream(vaultKey, "a", name, ByteArray(60)).code())
            assertEquals(ErrorCode.STORAGE_NOT_FOUND, vault.shred(name).code())
        }
    }

    @Test
    fun `sweep removes temporary and orphaned files and reports missing ones`() {
        val dir = temp.newFolder("s")
        val vault = vault(dir)
        val keep = vault.write(vaultKey, "k", ByteArrayInputStream(ByteArray(5)), 10).value()
        val orphan = vault.write(vaultKey, "o", ByteArrayInputStream(ByteArray(5)), 10).value()
        File(dir, "0123456789abcdef0123456789abcdef.part").writeBytes(ByteArray(8))
        File(dir, "not-a-vault-name").writeBytes(ByteArray(8))
        val missing = "f".repeat(32)
        val report = vault.sweep(setOf(keep.fileName, missing))
        assertEquals(1, report.removedTemporary)
        assertEquals(2, report.removedOrphans)
        assertEquals(setOf(missing), report.missing)
        assertEquals(setOf(keep.fileName), vault.fileNames())
        assertFalse(File(dir, orphan.fileName).exists())
    }

    @Test
    fun `shred removes the file`() {
        val dir = temp.newFolder("d")
        val vault = vault(dir)
        val stored = vault.write(vaultKey, "x", ByteArrayInputStream(ByteArray(70_000) { 3 }), 100_000).value()
        assertTrue(vault.shred(stored.fileName) is Outcome.Success)
        assertTrue(vault.fileNames().isEmpty())
        // Shredding again is idempotent.
        assertTrue(vault.shred(stored.fileName) is Outcome.Success)
    }

    @Test
    fun `storage key is created once and reopened, never regenerated`() {
        val wrapper = FakeKeyWrapper(random)
        val file = WrappedKeyFile(File(temp.root, "keys/db.key"))
        val first = StorageKey(file, wrapper, DomainLabel.WrapDatabaseKey, random).getOrCreate().value()
        val second = StorageKey(file, wrapper, DomainLabel.WrapDatabaseKey, random).getOrCreate().value()
        assertTrue(first.contentEquals(second))
        assertEquals(1, wrapper.wrapCount)

        // A key that exists but cannot be unwrapped is an error, not a reason to make a new key.
        wrapper.unavailable = true
        assertEquals(
            ErrorCode.CRYPTO_KEY_UNAVAILABLE,
            StorageKey(file, wrapper, DomainLabel.WrapDatabaseKey, random).getOrCreate().code(),
        )
        assertTrue(file.exists)
        wrapper.unavailable = false

        // The blob is bound to its purpose.
        assertEquals(
            ErrorCode.CRYPTO_AUTHENTICATION_FAILED,
            StorageKey(file, wrapper, DomainLabel.WrapVaultKey, random).getOrCreate().code(),
        )

        // Destroy crypto-shreds: the wrapping key goes first, then the blob.
        assertTrue(StorageKey(file, wrapper, DomainLabel.WrapDatabaseKey, random).destroy() is Outcome.Success)
        assertFalse(file.exists)
    }

    @Test
    fun `a missing key blob is never recreated when data may exist`() {
        val wrapper = FakeKeyWrapper(random)
        val file = WrappedKeyFile(File(temp.root, "keys/vault.key"))
        assertEquals(
            ErrorCode.STORAGE_CORRUPT,
            StorageKey(file, wrapper, DomainLabel.WrapVaultKey, random).getOrCreate(allowCreate = false).code(),
        )
        assertFalse(file.exists)
        assertEquals(0, wrapper.wrapCount)
    }

    @Test
    fun `lock revokes open vault streams and channels and refuses new ones`() {
        val dir = temp.newFolder("r")
        val unlocked = UnlockedVault(AttachmentVault(dir, random), vaultKey)
        val plain = ByteArray(StreamingFileCipher.SEGMENT_SIZE * 2) { 5 }
        val stored = unlocked.write("a", ByteArrayInputStream(plain), plain.size.toLong()).value()
        val stream = unlocked.openStream("a", stored.fileName, stored.wrappedFileKey).value()
        val channel = unlocked.openSeekable("a", stored.fileName, stored.wrappedFileKey).value()
        assertEquals(5, stream.read())
        assertEquals(2, unlocked.openHandles)

        unlocked.revokeAll()
        val streamError = runCatching { stream.read() }.exceptionOrNull()
        assertTrue(streamError is VaultLockedException)
        assertEquals(ErrorCode.STORAGE_LOCKED, AttachmentVault.readError(streamError as IOException))
        assertTrue(runCatching { channel.read(ByteBuffer.allocate(10)) }.exceptionOrNull() is VaultLockedException)
        assertFalse(channel.isOpen)
        // An open racing with lock is reported as locked, not as a resource problem.
        assertEquals(ErrorCode.STORAGE_LOCKED, unlocked.openStream("a", stored.fileName, stored.wrappedFileKey).code())
    }

    @Test
    fun `open handles are bounded and closing releases them`() {
        val dir = temp.newFolder("b")
        val unlocked = UnlockedVault(AttachmentVault(dir, random), vaultKey)
        val stored = unlocked.write("a", ByteArrayInputStream(ByteArray(10)), 100).value()
        val open = List(32) { unlocked.openStream("a", stored.fileName, stored.wrappedFileKey).value() }
        assertEquals(
            ErrorCode.PLATFORM_RESOURCE_EXHAUSTED,
            unlocked.openStream("a", stored.fileName, stored.wrappedFileKey).code(),
        )
        open.forEach { it.close() }
        assertEquals(0, unlocked.openHandles)
        unlocked.openStream("a", stored.fileName, stored.wrappedFileKey).value().close()
    }

    @Test
    fun `concurrent first use creates exactly one storage key`() {
        val wrapper = FakeKeyWrapper(random)
        val path = File(temp.root, "keys/vault.key")
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(8)
        val futures = List(8) {
            pool.submit<SecretBytes> {
                start.await()
                StorageKey(WrappedKeyFile(path), wrapper, DomainLabel.WrapVaultKey, random).getOrCreate().value()
            }
        }
        start.countDown()
        val keys = futures.map { it.get(30, TimeUnit.SECONDS) }
        pool.shutdown()
        assertEquals(1, wrapper.wrapCount)
        keys.forEach { assertTrue(it.contentEquals(keys[0])) }
    }

    @Test
    fun `wrapped key file reads are bounded and corrupt sizes are typed`() {
        val raw = File(temp.root, "k.key")
        val file = WrappedKeyFile(raw)
        assertEquals(null, file.read().value())
        raw.writeBytes(ByteArray(0))
        assertEquals(ErrorCode.STORAGE_CORRUPT, file.read().code())
        raw.writeBytes(ByteArray(WrappedKeyFile.MAX_BLOB_SIZE.toInt() + 1))
        assertEquals(ErrorCode.STORAGE_CORRUPT, file.read().code())
        assertTrue(file.write(byteArrayOf(1, 2, 3)) is Outcome.Success)
        assertArrayEquals(byteArrayOf(1, 2, 3), file.read().value())
        assertFalse(File(temp.root, "k.key.tmp").exists())
    }

    private fun <T> Outcome<T>.value(): T = when (this) {
        is Outcome.Success -> value
        is Outcome.Failure -> throw AssertionError("expected success, got ${error.code}")
    }

    private fun Outcome<*>.code(): ErrorCode? = (this as? Outcome.Failure)?.error?.code

    private fun ByteArray.indexOf(needle: ByteArray): Int {
        outer@ for (i in 0..size - needle.size) {
            for (j in needle.indices) if (this[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }
}
