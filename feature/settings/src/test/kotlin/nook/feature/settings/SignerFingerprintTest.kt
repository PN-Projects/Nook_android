package nook.feature.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import kotlin.random.Random

/** ADR-112: Settings > About shows the running copy's signer and says "official" only on an exact pin match. */
class SignerFingerprintTest {
    private val pin = File("../../config/release/signing-cert-sha256.txt").readLines()
        .map { it.trim() }.single { it.isNotEmpty() && !it.startsWith("#") }

    @Test
    fun `the pinned release fingerprint is the one the install guide names`() {
        assertEquals("c5616f5d3a5c439e240c8272617f5f591fe64e010c58cc18db4127e074d8313d", pin)
        assertTrue(File("../../docs/INSTALL.md").readText().contains(pin))
    }

    @Test
    fun `official only when the pin is the one and only current signer`() {
        assertEquals(SignerCheck.Official, SignerFingerprint.check(setOf(pin), pin))
        // Security review (ADR-112): the release has exactly one signer, so a multi-signer copy is never official.
        assertEquals(SignerCheck.Other, SignerFingerprint.check(setOf("0".repeat(64), pin), pin))
        assertEquals(SignerCheck.Other, SignerFingerprint.check(setOf(pin, "f".repeat(64)), pin))
        assertEquals(SignerCheck.Other, SignerFingerprint.check(setOf("0".repeat(64)), pin))
    }

    @Test
    fun `fails closed on anything malformed or missing`() {
        assertEquals(SignerCheck.Unknown, SignerFingerprint.check(null, pin))
        assertEquals(SignerCheck.Unknown, SignerFingerprint.check(emptySet(), pin))
        assertEquals(SignerCheck.NoPin, SignerFingerprint.check(setOf(pin), ""))
        // An uppercase or truncated pin is not a pin, even if a signer string equals it.
        assertEquals(SignerCheck.NoPin, SignerFingerprint.check(setOf(pin.uppercase()), pin.uppercase()))
        assertEquals(SignerCheck.NoPin, SignerFingerprint.check(setOf(pin.dropLast(1)), pin.dropLast(1)))
        assertEquals(SignerCheck.Other, SignerFingerprint.check(setOf(pin.uppercase()), pin))
    }

    @Test
    fun `a random signer never reads as official (seeded property)`() {
        val random = Random(SEED)
        repeat(RUNS) {
            val other = random.nextBytes(32).joinToString("") { "%02x".format(it) }
            if (other != pin) assertNotEquals(SignerCheck.Official, SignerFingerprint.check(setOf(other), pin))
        }
    }

    @Test
    fun `the digest is apksigner's lowercase hex SHA-256 of the certificate bytes`() {
        val der = "certificate".toByteArray()
        val expected = MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) }
        assertEquals(expected, SignerFingerprint.sha256(der))
        assertTrue(Regex("[0-9a-f]{64}").matches(SignerFingerprint.sha256(ByteArray(0))))
    }

    @Test
    fun `grouping keeps every character in order`() {
        val grouped = SignerFingerprint.grouped(pin)
        assertEquals(pin, grouped.replace(" ", ""))
        assertEquals(16, grouped.split(' ').size)
        assertTrue(grouped.startsWith("c561 6f5d "))
    }

    @Test
    fun `about lists the signers sorted and every check has copy`() {
        val about = SignerFingerprint.about(setOf("b".repeat(64), "a".repeat(64)), pin)
        assertEquals(listOf("a".repeat(64), "b".repeat(64)), about.fingerprints)
        assertEquals(SignerCheck.entries.size, SignerCheck.entries.map(::checkText).toSet().size)
    }

    private companion object {
        const val SEED = 112L
        const val RUNS = 500
    }
}
