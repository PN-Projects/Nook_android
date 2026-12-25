package nook.core.crypto

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.crypto.archive.ArchiveCipher
import nook.core.crypto.buddy.BuddyPassphrase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The buddy passphrase floor (ADR-104 item 2, security review): stricter than the archive's 12 characters. */
class BuddyPassphraseTest {
    @Test
    fun `a twelve character passphrase the archive accepts is refused for buddy backup`() {
        val short = "Summer2024!!"
        assertTrue(ArchiveCipher.passphrase(short) is Outcome.Success)
        assertFalse(BuddyPassphrase.strongEnough(short))
        val refused = BuddyPassphrase.derive(short)
        assertEquals(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL, (refused as Outcome.Failure).error.code)
    }

    @Test
    fun `five distinct words pass, repeats, short words and too few words do not`() {
        assertTrue(BuddyPassphrase.strongEnough("copper lantern orbit meadow violin"))
        assertTrue(BuddyPassphrase.strongEnough("Copper-lantern, orbit; MEADOW violin"))
        assertFalse(BuddyPassphrase.strongEnough("copper lantern orbit meadow"))
        assertFalse(BuddyPassphrase.strongEnough("love love love love love"))
        assertFalse(BuddyPassphrase.strongEnough("a b c d e f g h i j k l m"))
        assertFalse(BuddyPassphrase.strongEnough("correcthorsebatterystaplecorrecthorse"))
        assertFalse(BuddyPassphrase.strongEnough(""))
        assertFalse(BuddyPassphrase.strongEnough("word ".repeat(ArchiveCipher.MAX_PASSPHRASE_CHARS)))
    }

    @Test
    fun `a passphrase that passes derives the archive's normalized bytes`() {
        val text = "copper lantern orbit meadow violin"
        val derived = (BuddyPassphrase.derive(text) as Outcome.Success).value
        val expected = (ArchiveCipher.passphrase(text) as Outcome.Success).value
        derived.use { d -> expected.use { e -> assertTrue(d.read { a -> e.read { b -> a.contentEquals(b) } }) } }
    }
}
