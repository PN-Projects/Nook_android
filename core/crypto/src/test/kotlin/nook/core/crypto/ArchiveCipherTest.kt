package nook.core.crypto

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.crypto.archive.ArchiveCipher
import nook.core.crypto.archive.ArchiveHeader
import nook.core.crypto.primitive.StreamingFileCipher
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

/** The encrypted archive container (ADR-082 items 1 and 2). */
class ArchiveCipherTest {
    private val salt = ByteArray(32) { it.toByte() }
    private val passphrase = "correct horse battery staple"

    private fun <T> Outcome<T>.value(): T = (this as Outcome.Success).value
    private fun Outcome<*>.code(): ErrorCode = (this as Outcome.Failure).error.code

    private fun key(text: String, header: ArchiveHeader): SecretBytes =
        ArchiveCipher.passphrase(text).value().use { ArchiveCipher.deriveKey(it, header).value() }

    /**
     * Computed independently by tools/vectors/archive_m6b.py (argon2-cffi and `cryptography`, not BouncyCastle or
     * Tink).
     */
    @Test
    fun `the header, key and a body match the independent vectors`() {
        val header = ArchiveHeader.withSalt(salt)
        assertEquals(HEADER, header.encoded.toHexString())
        key(passphrase, header).use { k -> assertEquals(KEY, k.read { it.toHexString() }) }

        val file = FILE.hexToByteArray()
        val input = ByteArrayInputStream(file)
        val parsed = ArchiveHeader.read(input).value()
        assertEquals(header, parsed)
        val body = key(passphrase, parsed).use { ArchiveCipher.decrypting(it, parsed, input).value().readBytes() }
        assertEquals("nook archive vector", body.decodeToString())
    }

    @Test
    fun `an archive written here reads back, and only under its own passphrase and header`() {
        val random = SeededRandomSource(7)
        val header = ArchiveHeader.fresh(random)
        val plain = ByteArray(200_000) { (it * 31).toByte() }
        val out = ByteArrayOutputStream()
        key(passphrase, header).use { k -> ArchiveCipher.encrypting(k, header, out).value().use { it.write(plain) } }
        val file = out.toByteArray()

        val input = ByteArrayInputStream(file)
        val parsed = ArchiveHeader.read(input).value()
        val read = key(passphrase, parsed).use { ArchiveCipher.decrypting(it, parsed, input).value().readBytes() }
        assertArrayEquals(plain, read)

        assertUnreadable(file, "correct horse battery stapl3")
        // A changed salt is a different key; a changed cost is refused before any derivation or accepted and fails.
        assertUnreadable(flipped(file, ArchiveHeader.SIZE - 1), passphrase)
        assertUnreadable(flipped(file, ArchiveHeader.SIZE + 60), passphrase)
        assertUnreadable(file.copyOf(file.size - 1), passphrase)
        assertUnreadable(file.copyOf(ArchiveHeader.SIZE + StreamingFileCipher.SEGMENT_SIZE), passphrase)
    }

    private fun flipped(file: ByteArray, at: Int) = file.copyOf().also { it[at] = (it[at] + 1).toByte() }

    private fun assertUnreadable(file: ByteArray, text: String) {
        val input = ByteArrayInputStream(file)
        val parsed = ArchiveHeader.read(input).value()
        try {
            key(text, parsed).use { ArchiveCipher.decrypting(it, parsed, input).value().readBytes() }
            fail("expected an authentication failure")
        } catch (expected: IOException) {
            assertTrue(expected is StreamingFileCipher.AuthenticationFailedException)
        }
    }

    @Test
    fun `headers are parsed totally and weak or oversized costs are refused`() {
        val good = ArchiveHeader.withSalt(salt).encoded
        assertEquals(ArchiveHeader.withSalt(salt), ArchiveHeader.parse(good).value())
        val cases = listOf(
            good.copyOf(good.size - 1), // short
            good + 0, // long
            good.copyOf().also { it[0] = 'X'.code.toByte() }, // magic
            good.copyOf().also { it[10] = 2 }, // KDF 2
            good.copyOf().also { it[12] = 0 }, // no memory: below the conservative set
            good.copyOf().also { it[11] = 0x7F }, // ~2 TiB: above the cap
            good.copyOf().also { it[15] = 2 }, // two passes
            good.copyOf().also { it[15] = 11 }, // eleven passes
            good.copyOf().also { it[16] = 3 }, // three lanes: below the conservative four
            good.copyOf().also { it[16] = 0 }, // no lanes
            good.copyOf().also { it[16] = 17 }, // seventeen lanes
        )
        cases.forEach { assertEquals(ErrorCode.STORAGE_ARCHIVE_INVALID, ArchiveHeader.parse(it).code()) }
        // A newer version is not garbage: the screen asks for an update.
        assertEquals(
            ErrorCode.STORAGE_ARCHIVE_UNSUPPORTED,
            ArchiveHeader.parse(good.copyOf().also { it[9] = 2 }).code()
        )
        assertEquals(
            ErrorCode.STORAGE_ARCHIVE_INVALID,
            ArchiveHeader.read(ByteArrayInputStream(good.copyOf(20))).code()
        )

        // Fuzz: random headers never throw.
        val random = java.util.Random(11)
        repeat(5_000) {
            val bytes = good.copyOf()
            repeat(1 + random.nextInt(4)) { bytes[random.nextInt(bytes.size)] = random.nextInt().toByte() }
            when (val parsed = ArchiveHeader.parse(bytes)) {
                is Outcome.Success -> assertTrue(parsed.value.params.isAtLeastConservative)
                is Outcome.Failure -> assertTrue(
                    parsed.error.code in
                        setOf(ErrorCode.STORAGE_ARCHIVE_INVALID, ErrorCode.STORAGE_ARCHIVE_UNSUPPORTED),
                )
            }
        }
    }

    @Test
    fun `passphrases are normalized and must be long enough`() {
        assertEquals(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL, ArchiveCipher.passphrase("eleven char").code())
        assertEquals(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL, ArchiveCipher.passphrase("x".repeat(1025)).code())
        // "é" composed and decomposed give one key.
        val composed = ArchiveCipher.passphrase("caf\u00e9 au lait!").value()
        val decomposed = ArchiveCipher.passphrase("cafe\u0301 au lait!").value()
        assertTrue(composed.contentEquals(decomposed))
    }

    private companion object {
        const val HEADER = "4e4f4f4b41524348000101000100000304" +
            "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
        const val KEY = "2a8fe5e552f65c28a48a9dc3937195d3dabb6eb0b0ec10e8c30a0e3547710514"
        const val FILE = HEADER + "28404142434445464748494a4b4c4d4e4f505152535455565758595a5b5c5d5e5fa0a1a2a3a4a5a6" +
            "d77859512f498ec1e6f93a97ac9762c15058cf536ba0a1c5e8f1d77551720f353be593"
    }
}
