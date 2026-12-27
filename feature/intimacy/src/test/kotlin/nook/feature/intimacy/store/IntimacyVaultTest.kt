package nook.feature.intimacy.store

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.crypto.DomainLabel
import nook.core.testing.FakeKeyWrapper
import nook.core.testing.SeededRandomSource
import nook.feature.intimacy.wire.HeatLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The Intimacy key tier and store (ADR-109 items 1 and 2, INTIMACY_MODE.md section 6 tests 2 and 6): created only when
 * turned on, unreadable while locked (nothing at rest is plaintext), refused when tampered, and crypto-shredded with
 * no key or file residue.
 */
class IntimacyVaultTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val random = SeededRandomSource(109)
    private val wrapper = FakeKeyWrapper(SeededRandomSource(7))

    private fun vault(dir: File = File(folder.root, IntimacyVault.DIRECTORY)) = IntimacyVault(dir, wrapper, random)

    @Test
    fun `no key and no file exist until the mode is turned on`() {
        val vault = vault()
        assertFalse(vault.isEnabled())
        assertEquals(0, vault.residue())
        assertEquals(0, wrapper.wrapCount)
        assertEquals(ErrorCode.STORAGE_NOT_FOUND, (vault.open() as Outcome.Failure).error.code)
    }

    @Test
    fun `turning on makes a key wrapped by its own wrapper and a sealed record`() {
        val vault = vault()
        val opened = (vault.create() as Outcome.Success).value
        assertTrue(vault.isEnabled())
        assertEquals(1, wrapper.wrapCount)
        val private = opened.record.agreementPrivate.copyOf()
        opened.close()
        // Locked: the key is closed in memory and nothing at rest is the plaintext record or its private half.
        assertTrue(opened.key.isClosed)
        val store = File(folder.root, "${IntimacyVault.DIRECTORY}/${IntimacyVault.STORE_FILE}").readBytes()
        assertFalse(store.containsRun(private))
        val key = File(folder.root, "${IntimacyVault.DIRECTORY}/${IntimacyVault.KEY_FILE}").readBytes()
        assertFalse(key.containsRun(private))
        // Turning on twice is refused.
        assertEquals(ErrorCode.STORAGE_CONSTRAINT_VIOLATION, (vault.create() as Outcome.Failure).error.code)
    }

    @Test
    fun `a saved record opens again only through the wrapper`() {
        val vault = vault()
        val opened = (vault.create() as Outcome.Success).value
        val answers = List(LocalRecord.TOPICS) { if (it % 2 == 0) Answer.Yes else Answer.No }
        assertTrue(vault.save(opened, opened.record.copy(heat = HeatLevel.Sensual, answers = answers)).isSuccess)
        opened.close()
        val again = (vault.open() as Outcome.Success).value
        assertEquals(HeatLevel.Sensual, again.record.heat)
        assertEquals(answers, again.record.answers)
        again.close()
        // Without the fresh authentication the wrapper needs, nothing opens.
        wrapper.unavailable = true
        assertEquals(ErrorCode.CRYPTO_KEY_UNAVAILABLE, (vault.open() as Outcome.Failure).error.code)
    }

    @Test
    fun `a tampered store or key fails closed`() {
        val vault = vault()
        (vault.create() as Outcome.Success).value.close()
        val store = File(folder.root, "${IntimacyVault.DIRECTORY}/${IntimacyVault.STORE_FILE}")
        val bytes = store.readBytes()
        store.writeBytes(bytes.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() })
        assertEquals(ErrorCode.CRYPTO_AUTHENTICATION_FAILED, (vault.open() as Outcome.Failure).error.code)
        store.writeBytes(bytes)
        val key = File(folder.root, "${IntimacyVault.DIRECTORY}/${IntimacyVault.KEY_FILE}")
        key.writeBytes(key.readBytes().also { it[3] = (it[3].toInt() xor 1).toByte() })
        assertTrue(vault.open() is Outcome.Failure)
    }

    @Test
    fun `turning off crypto-shreds the key and leaves no residue`() {
        val vault = vault()
        val opened = (vault.create() as Outcome.Success).value
        opened.close()
        val keyFile = File(folder.root, "${IntimacyVault.DIRECTORY}/${IntimacyVault.KEY_FILE}")
        val wrapped = keyFile.readBytes()
        assertTrue(vault.shred().isSuccess)
        assertEquals(0, vault.residue())
        assertFalse(vault.isEnabled())
        // The wrapping key is gone: the old wrapped blob cannot be opened any more, even if a copy survived on flash.
        assertTrue(wrapper.unwrap(wrapped, DomainLabel.WrapIntimacyKey.associatedData()) is Outcome.Failure)
        assertEquals(ErrorCode.STORAGE_NOT_FOUND, (vault.open() as Outcome.Failure).error.code)
    }

    /** True when 16 bytes of [needle] in a row appear here. */
    private fun ByteArray.containsRun(needle: ByteArray): Boolean {
        val run = needle.copyOf(16)
        for (i in 0..size - run.size) {
            if (run.indices.all { this[i + it] == run[it] }) return true
        }
        return false
    }
}
