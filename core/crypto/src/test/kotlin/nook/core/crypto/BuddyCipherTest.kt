package nook.core.crypto

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.crypto.buddy.BuddyCipher
import nook.core.crypto.buddy.BuddyHeader
import nook.core.crypto.buddy.BuddySecretKind
import nook.core.crypto.buddy.RecoveryCode
import nook.core.crypto.primitive.StreamingFileCipher
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

/** The buddy backup blob container and recovery codes (ADR-104 items 2 and 3). */
class BuddyCipherTest {
    private val salt = ByteArray(32) { it.toByte() }

    private fun <T> Outcome<T>.value(): T = (this as Outcome.Success).value
    private fun Outcome<*>.code(): ErrorCode = (this as Outcome.Failure).error.code

    private fun key(code: String, header: BuddyHeader): SecretBytes =
        RecoveryCode.parse(code).value().use { parsed ->
            parsed.secret().use { BuddyCipher.deriveKey(it, header).value() }
        }

    /**
     * Computed independently by tools/vectors/buddy_m6b.py (argon2-cffi and `cryptography`, not BouncyCastle or
     * Tink).
     */
    @Test
    fun `the header, check symbols, key and a body match the independent vectors`() {
        val header = BuddyHeader.withSalt(salt)
        assertEquals(HEADER, header.encoded.toHexString())
        assertTrue(RecoveryCode.parse(CODE) is Outcome.Success)
        assertTrue(RecoveryCode.parse("0".repeat(26) + "V9") is Outcome.Success)
        key(CODE, header).use { k -> assertEquals(KEY, k.read { it.toHexString() }) }

        val input = ByteArrayInputStream(FILE.hexToByteArray())
        val parsed = BuddyHeader.read(input).value()
        assertEquals(header, parsed)
        val body = key(CODE, parsed).use { BuddyCipher.decrypting(it, parsed, input).value().readBytes() }
        assertEquals("nook buddy vector", body.decodeToString())
    }

    /** The return token and its check (security re-review M5), computed independently by tools/vectors/buddy_m6b.py. */
    @Test
    fun `the return token and its check match the independent vectors and depend on the code and header`() {
        val header = BuddyHeader.withSalt(salt)
        val token = key(CODE, header).use { BuddyCipher.returnToken(it, header).value() }
        token.use { t ->
            assertEquals(TOKEN, t.read { it.toHexString() })
            assertEquals(CHECK, BuddyCipher.returnCheck(t).toHexString())
            // Never the content key itself.
            assertFalse(t.read { it.toHexString() } == KEY)
        }
        val other = RecoveryCode.generate(SeededRandomSource(5)).grouped()
        val wrong = key(other, header).use { BuddyCipher.returnToken(it, header).value() }
        wrong.use { assertFalse(BuddyCipher.returnCheck(it).toHexString() == CHECK) }
        val otherHeader = BuddyHeader.withSalt(ByteArray(32) { 9 })
        val moved = key(CODE, otherHeader).use { BuddyCipher.returnToken(it, otherHeader).value() }
        moved.use { assertFalse(BuddyCipher.returnCheck(it).toHexString() == CHECK) }
    }

    @Test
    fun `a blob written here reads back only under its own code and header`() {
        val random = SeededRandomSource(9)
        val code = RecoveryCode.generate(random)
        val typed = code.grouped()
        val header = BuddyHeader.fresh(random)
        val plain = ByteArray(150_000) { (it * 7).toByte() }
        val out = ByteArrayOutputStream()
        key(typed, header).use { k -> BuddyCipher.encrypting(k, header, out).value().use { it.write(plain) } }
        val blob = out.toByteArray()

        val input = ByteArrayInputStream(blob)
        val parsed = BuddyHeader.read(input).value()
        val read = key(typed, parsed).use { BuddyCipher.decrypting(it, parsed, input).value().readBytes() }
        assertArrayEquals(plain, read)

        val other = RecoveryCode.generate(random).grouped()
        assertUnreadable(blob, other)
        assertUnreadable(flipped(blob, BuddyHeader.SIZE - 1), typed) // salt
        assertUnreadable(flipped(blob, BuddyHeader.SIZE + 70), typed) // body
        assertUnreadable(blob.copyOf(blob.size - 1), typed) // truncated
        assertUnreadable(blob.copyOf(BuddyHeader.SIZE + StreamingFileCipher.SEGMENT_SIZE), typed)
        // The kind byte admits only the recovery code: the removed passphrase kind (2) is no longer a header.
        val relabelled = blob.copyOf(BuddyHeader.SIZE).also { it[10] = 2 }
        assertEquals(ErrorCode.STORAGE_ARCHIVE_INVALID, BuddyHeader.parse(relabelled).code())
    }

    @Test
    fun `an archive header is never a buddy header`() {
        val archive = "4e4f4f4b41524348000101000100000304" + "00".repeat(32)
        assertEquals(ErrorCode.STORAGE_ARCHIVE_INVALID, BuddyHeader.parse(archive.hexToByteArray()).code())
    }

    private fun flipped(file: ByteArray, at: Int) = file.copyOf().also { it[at] = (it[at] + 1).toByte() }

    private fun assertUnreadable(file: ByteArray, code: String) {
        val input = ByteArrayInputStream(file)
        val parsed = BuddyHeader.read(input).value()
        try {
            key(code, parsed).use { BuddyCipher.decrypting(it, parsed, input).value().readBytes() }
            fail("expected an authentication failure")
        } catch (expected: IOException) {
            assertTrue(expected is StreamingFileCipher.AuthenticationFailedException)
        }
    }

    @Test
    fun `headers are parsed totally and weak, oversized or newer ones are refused`() {
        val good = BuddyHeader.withSalt(salt).encoded
        assertEquals(BuddySecretKind.RecoveryCode, BuddyHeader.parse(good).value().kind)
        val invalid = listOf(
            good.copyOf(good.size - 1),
            good + 0,
            good.copyOf().also { it[0] = 'X'.code.toByte() },
            good.copyOf().also { it[10] = 0 }, // unknown secret kind
            good.copyOf().also { it[10] = 2 }, // the removed passphrase kind (security re-review M4)
            good.copyOf().also { it[10] = 3 },
            good.copyOf().also { it[11] = 2 }, // KDF 2
            good.copyOf().also { it[13] = 0 }, // memory below the conservative set
            good.copyOf().also { it[12] = 0x7F }, // memory far above the cap
            good.copyOf().also { it[16] = 2 }, // two passes
            good.copyOf().also { it[16] = 11 },
            good.copyOf().also { it[17] = 3 }, // three lanes
            good.copyOf().also { it[17] = 17 },
        )
        invalid.forEach {
            assertEquals(it.toHexString(), ErrorCode.STORAGE_ARCHIVE_INVALID, BuddyHeader.parse(it).code())
        }
        assertEquals(ErrorCode.STORAGE_ARCHIVE_UNSUPPORTED, BuddyHeader.parse(good.copyOf().also { it[8] = 2 }).code())
        assertEquals(ErrorCode.STORAGE_ARCHIVE_UNSUPPORTED, BuddyHeader.parse(good.copyOf().also { it[9] = 2 }).code())
        assertEquals(ErrorCode.STORAGE_ARCHIVE_INVALID, BuddyHeader.read(ByteArrayInputStream(good.copyOf(20))).code())

        val random = java.util.Random(13)
        repeat(5_000) {
            val bytes = good.copyOf()
            repeat(1 + random.nextInt(4)) { bytes[random.nextInt(bytes.size)] = random.nextInt().toByte() }
            when (val parsed = BuddyHeader.parse(bytes)) {
                is Outcome.Success -> assertTrue(parsed.value.params.isAtLeastConservative)
                is Outcome.Failure -> assertTrue(parsed.error.code in REFUSALS)
            }
        }
    }

    @Test
    fun `recovery codes carry at least 128 bits and read back however they are typed`() {
        assertTrue(RecoveryCode.ENTROPY_BITS >= 128)
        val random = SeededRandomSource(21)
        val seen = HashSet<String>()
        repeat(500) {
            RecoveryCode.generate(random).use { code ->
                val grouped = code.grouped()
                val separators = RecoveryCode.TOTAL_SYMBOLS / RecoveryCode.GROUP - 1
                assertEquals(RecoveryCode.TOTAL_SYMBOLS + separators, grouped.length)
                assertTrue(grouped.split('-').all { it.length == RecoveryCode.GROUP })
                assertTrue(seen.add(grouped))
                val sloppy = grouped.lowercase().replace("-", " ").replace('0', 'o').replace('1', 'l')
                RecoveryCode.parse(sloppy).value().use { assertTrue(it.matches(code)) }
                RecoveryCode.parse(grouped.replace("-", "")).value().use { assertTrue(it.matches(code)) }
            }
        }
        assertEquals("RecoveryCode(redacted)", RecoveryCode.generate(random).toString())
    }

    @Test
    fun `mistyped, short, long or foreign codes are refused before any derivation`() {
        val good = CODE
        assertTrue(RecoveryCode.parse(good) is Outcome.Success)
        // Every single-symbol change of the data is caught by the check (ten bits: most, and these).
        val swapped = good.substring(0, 3) + "Z" + good.substring(4)
        val refused = listOf(
            swapped,
            good.dropLast(1),
            good + "0",
            good.replace('A', 'U'), // U is not a Crockford symbol
            good.replace('B', '!'),
            "",
            "-".repeat(30),
            "A".repeat(RecoveryCode.MAX_TYPED_CHARS + 1),
        )
        refused.forEach { assertEquals(it, ErrorCode.CRYPTO_INVALID_KEY_MATERIAL, RecoveryCode.parse(it).code()) }
        // Typing mistakes in one symbol: at most 1 in 1024 slips past the check, so over all 31 changes of one place
        // nearly all are caught; none parses to the original code.
        var caught = 0
        for (i in 0 until RecoveryCode.DATA_SYMBOLS) {
            for (c in "0123456789ABCDEFGHJKMNPQRSTVWXYZ") {
                if (c == good[i]) continue
                if (RecoveryCode.parse(good.substring(0, i) + c + good.substring(i + 1)) is Outcome.Failure) caught++
            }
        }
        assertTrue("caught $caught", caught > RecoveryCode.DATA_SYMBOLS * 31 * 95 / 100)
    }

    @Test
    fun `codes differ in their secrets and every new header is a recovery code header`() {
        val random = SeededRandomSource(3)
        val a = RecoveryCode.generate(random)
        val b = RecoveryCode.generate(random)
        assertFalse(a.matches(b))
        a.secret().use { sa -> b.secret().use { sb -> assertFalse(sa.contentEquals(sb)) } }
        assertEquals(RecoveryCode.DATA_SYMBOLS, a.secret().use { it.size })
        assertEquals(listOf(BuddySecretKind.RecoveryCode), BuddySecretKind.entries)
        assertEquals(BuddySecretKind.RecoveryCode, BuddyHeader.fresh(random).kind)
    }

    private companion object {
        val REFUSALS = setOf(ErrorCode.STORAGE_ARCHIVE_INVALID, ErrorCode.STORAGE_ARCHIVE_UNSUPPORTED)
        const val CODE = "ABCDEFGHJKMNPQRSTVWXYZ01236V"
        const val HEADER = "4e4f4f4b4255445901010101000100000304" +
            "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
        const val KEY = "43a03f0813278d60790595e948934a0fc01bef5a6c2680af52f512b5c738179a"
        const val TOKEN = "bd8ba4f7a048c2822193b082ab766670ef8bef946f7565ded17ded94d6dcca90"
        const val CHECK = "88f01f56aeae2e9e72e25ec103dccfcbb23405c9362cf834aeb5316e59a56ed6"
        const val FILE = HEADER + "28404142434445464748494a4b4c4d4e4f505152535455565758595a5b5c5d5e5fa0a1a2a3a4a5a6" +
            "cd84beceea2572ea7d57fdd23c59de28077c1057b4fce1a59b52a4385e36f9d79b"
    }
}
