package nook.core.crypto

import nook.core.crypto.pairing.PairingKeySchedule
import nook.core.crypto.pairing.SasWords
import nook.core.crypto.primitive.Sha256
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-043 item 6: the SAS word list is frozen, distinct and easy to say; the derivation uses all 32 bits. */
class SasWordsTest {
    @Test
    fun `the list has 256 distinct short lower-case words with distinct four-letter prefixes`() {
        assertEquals(256, SasWords.all.size)
        assertEquals(256, SasWords.all.toSet().size)
        assertTrue(SasWords.all.all { it.matches(Regex("[a-z]{3,8}")) })
        assertEquals(256, SasWords.all.map { it.take(4) }.toSet().size)
    }

    @Test
    fun `the list is frozen`() {
        // Any edit changes every SAS on one side of a pairing; this digest makes such an edit a deliberate act.
        val digest = Sha256.digest(SasWords.all.joinToString("\n").toByteArray())
        assertEquals(FROZEN_DIGEST, digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) })
    }

    @Test
    fun `different transcripts give different words and each word maps one byte`() {
        val a = PairingKeySchedule.safetyWords(ByteArray(32))
        val b = PairingKeySchedule.safetyWords(ByteArray(32).also { it[31] = 1 })
        assertNotEquals(a, b)
        assertEquals("SafetyWords(redacted)", a.toString())
        (0 until 256).forEach { assertEquals(SasWords.all[it], SasWords.of(it.toByte())) }
    }

    private companion object {
        const val FROZEN_DIGEST = "0c07e2065de8cf18c3b26cb4983a2cd7206c37ba4ca096759d77613912a4805f"
    }
}
