package nook.core.crypto

import nook.core.common.result.Outcome
import nook.core.common.result.getOrNull
import nook.core.crypto.identity.IdentityFingerprint
import nook.core.crypto.primitive.Argon2id
import nook.core.crypto.primitive.Ed25519
import nook.core.crypto.primitive.Hkdf
import nook.core.crypto.primitive.Sha256
import nook.core.crypto.primitive.StreamingFileCipher
import nook.core.crypto.primitive.X25519
import nook.core.crypto.primitive.XChaCha20Poly1305
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

/** Published test vectors for every primitive (TESTING_STRATEGY.md section 1 item 4). */
class KnownAnswerTest {

    @Test
    fun `sha256 FIPS 180-2 abc`() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            Sha256.digest("abc".toByteArray()).hex(),
        )
    }

    @Test
    fun `ed25519 RFC 8032 section 7_1 tests 1 and 2`() {
        val cases = listOf(
            Triple(
                "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60",
                "",
                "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
                    "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
            ) to "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a",
            Triple(
                "4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb",
                "72",
                "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da" +
                    "085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00",
            ) to "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c",
        )
        cases.forEach { (vector, publicHex) ->
            val (seedHex, messageHex, signatureHex) = vector
            SecretBytes.copyOf(seedHex.unhex()).use { seed ->
                assertEquals(publicHex, Ed25519.publicKeyFromSeed(seed).getOrNull()!!.hex())
                assertEquals(signatureHex, Ed25519.sign(seed, messageHex.unhex()).getOrNull()!!.hex())
            }
            assertTrue(Ed25519.verify(publicHex.unhex(), messageHex.unhex(), signatureHex.unhex()).isSuccess)
            val forged = signatureHex.unhex().also { it[0] = (it[0].toInt() xor 1).toByte() }
            assertFalse(Ed25519.verify(publicHex.unhex(), messageHex.unhex(), forged).isSuccess)
        }
    }

    @Test
    fun `x25519 RFC 7748 section 6_1`() {
        val alicePrivate = SecretBytes.copyOf(
            "77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a".unhex()
        )
        val bobPrivate = SecretBytes.copyOf("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb".unhex())
        val alicePublic = "8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a"
        val bobPublic = "de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f"
        val shared = "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742"
        assertEquals(alicePublic, X25519.publicKeyFromPrivate(alicePrivate).getOrNull()!!.hex())
        assertEquals(bobPublic, X25519.publicKeyFromPrivate(bobPrivate).getOrNull()!!.hex())
        assertEquals(shared, X25519.agree(alicePrivate, bobPublic.unhex()).getOrNull()!!.read { it.hex() })
        assertEquals(shared, X25519.agree(bobPrivate, alicePublic.unhex()).getOrNull()!!.read { it.hex() })
    }

    @Test
    fun `x25519 rejects low-order points`() {
        val private = SecretBytes.copyOf("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a".unhex())
        val zero = ByteArray(32)
        val one = ByteArray(32).also { it[0] = 1 }
        assertFalse(X25519.agree(private, zero).isSuccess)
        assertFalse(X25519.agree(private, one).isSuccess)
        assertFalse(X25519.agree(private, ByteArray(31)).isSuccess)
    }

    @Test
    fun `hkdf RFC 5869 test case 1`() {
        val okm = Hkdf.sha256(
            ikm = SecretBytes.copyOf(ByteArray(22) { 0x0b }),
            salt = "000102030405060708090a0b0c".unhex(),
            info = "f0f1f2f3f4f5f6f7f8f9".unhex(),
            length = 42,
        ).orFail()
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            okm.read { it.hex() },
        )
    }

    @Test
    fun `hkdf RFC 5869 test case 3 empty salt and info`() {
        val okm = Hkdf.sha256(SecretBytes.copyOf(ByteArray(22) { 0x0b }), ByteArray(0), ByteArray(0), 42).orFail()
        assertEquals(
            "8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8",
            okm.read { it.hex() },
        )
    }

    /** Frozen on-disk formats: a change here is a format break that needs a migration and an ADR. */
    @Test
    fun `domain label associated data and identity fingerprint are frozen`() {
        assertEquals(
            "000000166e6f6f6b2f76312f7661756c742f66696c652d6b65790102",
            DomainLabel.VaultFileKey.associatedData(byteArrayOf(1, 2)).hex(),
        )
        // RFC 8032 test 1 public key and RFC 7748 Alice public key, hashed by an independent implementation.
        val fingerprint = IdentityFingerprint.of(
            "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a".unhex(),
            "8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a".unhex(),
        )
        assertEquals("c422f07b84aa670298a75bb620d139bf294b6b582dba8cd780104f151e60f6c1", fingerprint.toHex())
    }

    /**
     * Vectors produced by an independent encoder of Tink's documented AES-GCM-HKDF streaming format (Python
     * `cryptography`, fixed salt and nonce prefix), so a library upgrade that changes the format fails here.
     */
    @Test
    fun `streaming vault format decrypts frozen ciphertexts`() {
        val key = SecretBytes.copyOf(ByteArray(32) { it.toByte() })
        val ad = DomainLabel.VaultFileContent.associatedData("vector".toByteArray())
        val small = (
            "28404142434445464748494a4b4c4d4e4f505152535455565758595a5b5c5d5e5f" +
                "a0a1a2a3a4a5a6a4b5402a1c30ae44e39b8359f88547acafdb876d"
            ).unhex()
        val opened = StreamingFileCipher.decryptingStream(key, ByteArrayInputStream(small), ad).orFail()
        assertEquals("nook", opened.use { String(it.readBytes()) })

        val large = requireNotNull(javaClass.getResourceAsStream("/vectors/streaming-aes-gcm-hkdf-v1.bin")).use {
            it.readBytes()
        }
        assertEquals("0fc77f30c0226e86f159d96103daf265aef6a0f37e185bb31526e2049cdaaf39", Sha256.digest(large).hex())
        val plain = StreamingFileCipher.decryptingStream(key, ByteArrayInputStream(large), ad).orFail()
            .use { it.readBytes() }
        assertEquals(StreamingFileCipher.SEGMENT_SIZE + 1000, plain.size)
        assertEquals("1fdbbd35359335cf83e95c5171dd6c4ca4af6463a5c71a8a99eb1a5dfa4b625c", Sha256.digest(plain).hex())
        assertEquals(large.size.toLong(), StreamingFileCipher.ciphertextSize(key, plain.size.toLong()).orFail())
    }

    @Test
    fun `xchacha20-poly1305 draft-irtf-cfrg-xchacha-03 appendix A_3_1`() {
        val key = SecretBytes.copyOf("808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f".unhex())
        val nonce = "404142434445464748494a4b4c4d4e4f5051525354555657".unhex()
        val aad = "50515253c0c1c2c3c4c5c6c7".unhex()
        val plaintext = (
            "Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, " +
                "sunscreen would be it."
            ).toByteArray()
        val expectedCiphertext =
            "bd6d179d3e83d43b9576579493c0e939572a1700252bfaccbed2902c21396cbb731c7f1b0b4aa6440bf3a82f4eda7e39" +
                "ae64c6708c54c216cb96b72e1213b4522f8c9ba40db5d945b11b69b982c1bb9e3f3fac2bc369488f76b2383565d3ff" +
                "f921f9664c97637da9768812f615c68b13b52e"
        val expectedTag = "c0875924c1c7987947deafd8780acf49"
        val sealed = XChaCha20Poly1305.sealWithNonce(key, nonce, plaintext, aad).orFail()
        assertEquals(expectedCiphertext + expectedTag, sealed.hex())
        assertArrayEquals(plaintext, XChaCha20Poly1305.openWithNonce(key, nonce, sealed, aad).getOrNull())
        // The random-nonce envelope is nonce || ciphertext || tag and opens the same vector.
        assertArrayEquals(plaintext, XChaCha20Poly1305.open(key, nonce + sealed, aad).getOrNull())
    }

    @Test
    fun `argon2id RFC 9106 section 5_3`() {
        val out = Argon2id.derive(
            password = SecretBytes.copyOf(ByteArray(32) { 0x01 }),
            salt = ByteArray(16) { 0x02 },
            params = Argon2id.Params(memoryKib = 32, iterations = 3, parallelism = 4),
            outputLength = 32,
            secret = ByteArray(8) { 0x03 },
            associatedData = ByteArray(12) { 0x04 },
        )
        assertEquals(
            "0d640df58d78766c08c037a34a8b53c9d01ef0452d75b65eb52520e96b01e659",
            (out as Outcome.Success).value.read { it.hex() },
        )
    }
}

internal fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }

internal fun String.unhex(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
