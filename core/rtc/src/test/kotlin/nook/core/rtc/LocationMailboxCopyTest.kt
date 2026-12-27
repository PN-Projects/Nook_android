package nook.core.rtc

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Honest claims (CLAUDE.md rule 20, security re-review L3): the location mailbox port's own documentation says what
 * brokers learn as LOCATION_SHARING.md section 15 does, never that they see "only ciphertext".
 */
class LocationMailboxCopyTest {
    private val source = File("src/main/kotlin/nook/core/rtc/LocationMailbox.kt").readText(Charsets.UTF_8)
    private val prose = source.replace(Regex("\\s*\\n\\s*\\*\\s*"), " ")

    @Test
    fun thePortNeverClaimsBrokersSeeOnlyCiphertext() {
        assertFalse(prose.contains("only ciphertext", ignoreCase = true))
        assertFalse(prose.contains("see only", ignoreCase = true))
    }

    @Test
    fun thePortStatesWhatBrokersDoLearn() {
        listOf("network address", "how often", "only location is retained", "when a share ends").forEach { claim ->
            assertTrue(claim, prose.contains(claim))
        }
        assertTrue(prose.contains("LOCATION_SHARING.md section 15"))
    }

    @Test
    fun theRedactedTypesNeverPrintTheirContent() {
        val clear = RetainedClear("a".repeat(32), setOf("broker-1"), 1_000, lenient = false)
        assertFalse(clear.toString().contains("aaaa"))
        assertFalse(clear.toString().contains("broker-1"))
        assertFalse(MailboxLocationInbound(1, ByteArray(4) { 7 }).toString().contains("7"))
    }
}
