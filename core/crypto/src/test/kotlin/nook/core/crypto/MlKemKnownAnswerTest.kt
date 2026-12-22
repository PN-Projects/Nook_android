package nook.core.crypto

import nook.core.common.result.Outcome
import nook.core.crypto.primitive.MlKem768
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ML-KEM-768 against NIST's ACVP vectors for FIPS 203 (key generation, encapsulation, decapsulation including
 * implicit rejection, and the encapsulation key check), extracted by tools/vectors/mlkem768_acvp.py, plus the
 * properties the session handshake relies on (ADR-062).
 */
class MlKemKnownAnswerTest {
    private class Vector(val kind: String, val id: Int, val fields: Map<String, String>) {
        fun bytes(name: String): ByteArray = fields.getValue(name).chunked(2).map { it.toInt(16).toByte() }
            .toByteArray()
    }

    private val vectors: List<Vector> by lazy {
        val stream = checkNotNull(javaClass.getResourceAsStream("/vectors/mlkem768-acvp.txt")) { "vectors" }
        stream.bufferedReader().useLines { lines ->
            lines.filter { it.isNotBlank() && !it.startsWith("#") }.map { line ->
                val parts = line.split(' ')
                val fields = parts.drop(2).associate { it.substringBefore('=') to it.substringAfter('=') }
                Vector(parts[0], parts[1].toInt(), fields)
            }.toList()
        }
    }

    private fun of(kind: String) = vectors.filter { it.kind == kind }.also { assertEquals(kind, CASES, it.size) }

    @Test
    fun keyGenerationMatchesNist() {
        for (v in of("keygen")) {
            val seed = v.bytes("d") + v.bytes("z")
            val pair = MlKem768.keyPairFromSeed(SecretBytes.copyOf(seed)).orFail()
            assertArrayEquals("ek ${v.id}", v.bytes("ek"), pair.encapsulationKey)
            assertArrayEquals("dk ${v.id}", v.bytes("dk"), MlKem768.expandedDecapsulationKey(seed).orFail())
            pair.close()
        }
    }

    @Test
    fun encapsulationMatchesNist() {
        for (v in of("encap")) {
            val result = MlKem768.encapsulateWith(v.bytes("ek"), v.bytes("m")).orFail()
            assertArrayEquals("c ${v.id}", v.bytes("c"), result.ciphertext)
            result.sharedSecret.read { assertArrayEquals("k ${v.id}", v.bytes("k"), it) }
            result.close()
        }
    }

    /** Includes modified ciphertexts: FIPS 203 implicit rejection must give NIST's pseudorandom key, not an error. */
    @Test
    fun decapsulationMatchesNistIncludingImplicitRejection() {
        for (v in of("decap")) {
            val secret = MlKem768.decapsulateExpanded(v.bytes("dk"), v.bytes("c")).orFail()
            assertArrayEquals("k ${v.id}", v.bytes("k"), secret)
        }
    }

    @Test
    fun encapsulationKeyCheckMatchesNist() {
        val checks = of("ekcheck")
        val outcomes = checks.map { it.fields["testPassed"] }.toSet()
        assertEquals("both outcomes covered", setOf("0", "1"), outcomes)
        for (v in checks) {
            val valid = v.fields.getValue("testPassed") == "1"
            assertEquals("ek check ${v.id}", valid, MlKem768.isValidEncapsulationKey(v.bytes("ek")))
            val m = ByteArray(MlKem768.MESSAGE_SIZE)
            assertEquals("encapsulation refuses ${v.id}", valid, MlKem768.encapsulateWith(v.bytes("ek"), m).isSuccess)
        }
    }

    @Test
    fun bothSidesAgreeAndAWrongCiphertextGivesAnUnrelatedSecret() {
        val random = SeededRandomSource(7)
        val pair = MlKem768.generate(random).orFail()
        val sent = MlKem768.encapsulate(pair.encapsulationKey, random).orFail()
        val received = pair.decapsulate(sent.ciphertext).orFail()
        assertTrue(received.contentEquals(sent.sharedSecret))
        val tampered = sent.ciphertext.also { it[0] = (it[0].toInt() xor 1).toByte() }
        val rejected = pair.decapsulate(tampered).orFail()
        assertFalse(rejected.contentEquals(sent.sharedSecret))
    }

    @Test
    fun wrongSizesAndAClosedKeyAreTypedFailures() {
        val random = SeededRandomSource(8)
        val pair = MlKem768.generate(random).orFail()
        assertFalse(pair.decapsulate(ByteArray(MlKem768.CIPHERTEXT_SIZE - 1)).isSuccess)
        assertFalse(MlKem768.encapsulate(ByteArray(MlKem768.ENCAPSULATION_KEY_SIZE + 1), random).isSuccess)
        assertFalse(MlKem768.keyPairFromSeed(SecretBytes.copyOf(ByteArray(MlKem768.SEED_SIZE - 1))).isSuccess)
        val ciphertext = MlKem768.encapsulate(pair.encapsulationKey, random).orFail().ciphertext
        pair.close()
        assertFalse(pair.decapsulate(ciphertext).isSuccess)
    }

    private fun <T> Outcome<T>.orFail(): T = when (this) {
        is Outcome.Success -> value
        is Outcome.Failure -> throw AssertionError("unexpected failure: ${error.code}")
    }

    private companion object {
        const val CASES = 10
    }
}
