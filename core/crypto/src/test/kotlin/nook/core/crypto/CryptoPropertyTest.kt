package nook.core.crypto

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.int
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.platform.JvmSecureRandomSource
import nook.core.common.platform.NookClock
import nook.core.common.result.Outcome
import nook.core.common.result.errorOrNull
import nook.core.common.result.failure
import nook.core.common.result.getOrNull
import nook.core.crypto.identity.IdentityKeyManager
import nook.core.crypto.identity.WrappedIdentity
import nook.core.crypto.keystore.KeyWrapper
import nook.core.crypto.keystore.WrappingPolicy
import nook.core.crypto.primitive.Argon2id
import nook.core.crypto.primitive.Ed25519
import nook.core.crypto.primitive.StreamingFileCipher
import nook.core.crypto.primitive.X25519
import nook.core.crypto.primitive.XChaCha20Poly1305
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

class CryptoPropertyTest {
    private val random = JvmSecureRandomSource()

    @Test
    fun `aead round trips and fails closed on any change`() = runTest {
        val key = SecretBytes.random(XChaCha20Poly1305.KEY_SIZE, random)
        checkAll(PropTestConfig(seed = 1), Arb.byteArray(Arb.int(0, 512), Arb.byte()), Arb.int(0, 10_000)) { pt, flip ->
            val ad = DomainLabel.VaultFileKey.associatedData()
            val sealed = XChaCha20Poly1305.seal(key, pt, ad, random).orFail()
            assertArrayEquals(pt, XChaCha20Poly1305.open(key, sealed, ad).getOrNull())
            val tampered = sealed.copyOf().also { it[flip % it.size] = (it[flip % it.size].toInt() xor 1).toByte() }
            assertEquals(
                ErrorCode.CRYPTO_AUTHENTICATION_FAILED,
                XChaCha20Poly1305.open(key, tampered, ad).errorOrNull()?.code
            )
            val otherAd = DomainLabel.VaultFileContent.associatedData()
            assertFalse(XChaCha20Poly1305.open(key, sealed, otherAd).isSuccess)
            assertFalse(XChaCha20Poly1305.open(key, sealed.copyOf(sealed.size - 1), ad).isSuccess)
        }
        assertFalse(XChaCha20Poly1305.open(key, ByteArray(3), ByteArray(0)).isSuccess)
    }

    @Test
    fun `aead nonces are fresh per seal`() {
        val key = SecretBytes.random(XChaCha20Poly1305.KEY_SIZE, random)
        val nonces = (1..1000).map {
            XChaCha20Poly1305.seal(key, ByteArray(1), ByteArray(0), random).orFail().copyOf(24).hex()
        }
        assertEquals(1000, nonces.toSet().size)
    }

    @Test
    fun `signatures verify only for the signed message and key`() = runTest {
        val pair = Ed25519.generate(random).getOrNull()!!
        val other = Ed25519.generate(random).getOrNull()!!
        checkAll(PropTestConfig(seed = 2), Arb.byteArray(Arb.int(0, 256), Arb.byte())) { message ->
            val signature = Ed25519.sign(pair.seed, message).getOrNull()!!
            assertTrue(Ed25519.verify(pair.publicKey, message, signature).isSuccess)
            assertFalse(Ed25519.verify(other.publicKey, message, signature).isSuccess)
            assertFalse(Ed25519.verify(pair.publicKey, message + 0, signature).isSuccess)
        }
        // Malformed inputs are typed failures, never exceptions.
        assertFalse(Ed25519.verify(ByteArray(5), ByteArray(0), ByteArray(64)).isSuccess)
        assertFalse(Ed25519.verify(pair.publicKey, ByteArray(0), ByteArray(63)).isSuccess)
    }

    @Test
    fun `public key decode check accepts real keys and refuses non-points`() {
        repeat(200) {
            assertTrue(Ed25519.isValidPublicKey(Ed25519.generate(random).getOrNull()!!.publicKey))
        }
        // Small-order points (re-review L7): the identity, its "-0" twin, order 2, and both order-8 encodings that
        // libsodium also refuses.
        val identity = ByteArray(32).also { it[0] = 1 }
        listOf(
            identity,
            identity.copyOf().also { it[31] = 0x80.toByte() },
            ByteArray(32) { 0xFF.toByte() }.also {
                it[0] = 0xEC.toByte()
                it[31] = 0x7F
            },
            "26e8958fc2b227b045c3f489f2ef98f0d5dfac05d3c63339b13802886d53fc05".hexBytes(),
            "c7176a703d4dd84fba3c0b760d10670f2a2053fa2c39ccc64ec7fd7792ac037a".hexBytes(),
        ).forEach { assertFalse(Ed25519.isValidPublicKey(it)) }
        // y = p is a non-canonical encoding (RFC 8032 section 5.1.3 step 1).
        val fieldP = ByteArray(32) { 0xFF.toByte() }.also {
            it[0] = 0xED.toByte()
            it[31] = 0x7F
        }
        assertFalse(Ed25519.isValidPublicKey(fieldP))
        assertFalse(Ed25519.isValidPublicKey(ByteArray(31)))
        assertFalse(Ed25519.isValidPublicKey(ByteArray(33)))
        // Roughly half of all y values have no x: random bytes must hit both outcomes.
        val outcomes = (1..256).map { Ed25519.isValidPublicKey(random.nextBytes(32)) }.toSet()
        assertEquals(setOf(true, false), outcomes)
    }

    @Test
    fun `key agreement is symmetric`() {
        repeat(50) {
            val a = X25519.generate(random).getOrNull()!!
            val b = X25519.generate(random).getOrNull()!!
            val ab = X25519.agree(a.privateKey, b.publicKey).getOrNull()!!
            val ba = X25519.agree(b.privateKey, a.publicKey).getOrNull()!!
            assertTrue(ab.contentEquals(ba))
        }
    }

    @Test
    fun `secret bytes zero on close and never print`() {
        val secret = SecretBytes.copyOf(byteArrayOf(1, 2, 3))
        var live: ByteArray? = null
        secret.read { live = it }
        assertFalse(secret.toString().contains("1, 2"))
        secret.close()
        assertArrayEquals(ByteArray(3), live)
        assertTrue(runCatching { secret.read { it } }.isFailure)
    }

    @Test
    fun `streaming cipher round trips across segment boundaries`() {
        val sizes = listOf(0, 1, StreamingFileCipher.SEGMENT_SIZE - 100, StreamingFileCipher.SEGMENT_SIZE * 3 + 17)
        sizes.forEach { size ->
            val key = StreamingFileCipher.newFileKey(random)
            val ad = DomainLabel.VaultFileContent.associatedData("file-$size".toByteArray())
            val plain = random.nextBytes(size)
            val sink = ByteArrayOutputStream()
            StreamingFileCipher.encryptingStream(key, sink, ad).orFail().use { it.write(plain) }
            val cipherText = sink.toByteArray()
            assertEquals(StreamingFileCipher.ciphertextSize(key, size.toLong()).orFail(), cipherText.size.toLong())
            if (size > 32) assertFalse(cipherText.hex().contains(plain.copyOfRange(0, 32).hex()))
            val decrypted = StreamingFileCipher.decryptingStream(key, ByteArrayInputStream(cipherText), ad)
                .orFail()
                .use { it.readBytes() }
            assertArrayEquals(plain, decrypted)
        }
    }

    @Test
    fun `streaming cipher rejects tampering truncation and the wrong owner`() {
        val key = StreamingFileCipher.newFileKey(random)
        val ad = DomainLabel.VaultFileContent.associatedData("a".toByteArray())
        val plain = random.nextBytes(StreamingFileCipher.SEGMENT_SIZE * 2)
        val sink = ByteArrayOutputStream()
        StreamingFileCipher.encryptingStream(key, sink, ad).orFail().use { it.write(plain) }
        val good = sink.toByteArray()
        val tampered = good.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 1).toByte() }
        val truncated = good.copyOf(good.size - StreamingFileCipher.SEGMENT_SIZE / 2)
        val wrongOwner = DomainLabel.VaultFileContent.associatedData("b".toByteArray())
        listOf(tampered to ad, truncated to ad, good to wrongOwner).forEach { (bytes, owner) ->
            val error = runCatching {
                StreamingFileCipher.decryptingStream(
                    key,
                    ByteArrayInputStream(bytes),
                    owner
                ).orFail().use { it.readBytes() }
            }.exceptionOrNull()
            // Tampering is always the typed authentication failure, never a generic I/O error.
            assertTrue(
                "decryption must fail closed: $error",
                error is StreamingFileCipher.AuthenticationFailedException
            )
        }
        // A source that fails on its own is reported as a source failure, not as tampering.
        val failing = object : java.io.InputStream() {
            override fun read(): Int = throw IOException("disk")
        }
        val sourceError = runCatching {
            StreamingFileCipher.decryptingStream(key, failing, ad).orFail().use { it.readBytes() }
        }.exceptionOrNull()
        assertFalse(sourceError is StreamingFileCipher.AuthenticationFailedException)
        assertTrue(sourceError is IOException)
    }

    @Test
    fun `seekable decryption reads arbitrary ranges`() {
        val key = StreamingFileCipher.newFileKey(random)
        val ad = DomainLabel.VaultFileContent.associatedData()
        val plain = random.nextBytes(StreamingFileCipher.SEGMENT_SIZE * 4 + 123)
        val sink = ByteArrayOutputStream()
        StreamingFileCipher.encryptingStream(key, sink, ad).orFail().use { it.write(plain) }
        val channel = StreamingFileCipher.seekableDecrypting(key, InMemoryChannel(sink.toByteArray()), ad).orFail()
        listOf(0L, 5L, StreamingFileCipher.SEGMENT_SIZE - 3L, plain.size - 50L).forEach { position ->
            val buffer = ByteBuffer.allocate(40)
            channel.position(position)
            var read = 0
            while (buffer.hasRemaining() && read >= 0) read = channel.read(buffer)
            assertArrayEquals(plain.copyOfRange(position.toInt(), position.toInt() + 40), buffer.array())
        }
        assertEquals(plain.size.toLong(), channel.size())

        // Truncation at a segment boundary is refused when the channel is opened, not later.
        val boundary = sink.toByteArray().copyOf(StreamingFileCipher.SEGMENT_SIZE * 2)
        assertEquals(
            ErrorCode.CRYPTO_AUTHENTICATION_FAILED,
            StreamingFileCipher.seekableDecrypting(key, InMemoryChannel(boundary), ad).errorOrNull()?.code,
        )
    }

    @Test
    fun `closed and all-zero keys are refused rather than used`() {
        val closed = SecretBytes.random(XChaCha20Poly1305.KEY_SIZE, random).also { it.close() }
        val zero = SecretBytes.copyOf(ByteArray(XChaCha20Poly1305.KEY_SIZE))
        listOf(closed, zero).forEach { key ->
            assertEquals(
                ErrorCode.CRYPTO_KEY_UNAVAILABLE,
                XChaCha20Poly1305.seal(key, ByteArray(1), ByteArray(0), random).errorOrNull()?.code,
            )
            assertEquals(
                ErrorCode.CRYPTO_KEY_UNAVAILABLE,
                StreamingFileCipher.encryptingStream(key, ByteArrayOutputStream(), ByteArray(0)).errorOrNull()?.code,
            )
        }
        assertEquals(ErrorCode.CRYPTO_KEY_UNAVAILABLE, Ed25519.sign(closed, ByteArray(1)).errorOrNull()?.code)
        assertEquals(ErrorCode.CRYPTO_KEY_UNAVAILABLE, X25519.agree(closed, ByteArray(32)).errorOrNull()?.code)
    }

    @Test
    fun `closing a secret while it is being read never exposes zeroed or partial bytes`() {
        val pattern = ByteArray(32) { 0x5a }
        repeat(100) {
            val secret = SecretBytes.copyOf(pattern)
            val torn = java.util.concurrent.atomic.AtomicBoolean(false)
            val reading = java.util.concurrent.CountDownLatch(1)
            val reader = Thread {
                var first = true
                while (true) {
                    val seen = secret.readIfOpen { live ->
                        // Signal from inside the read lock, so close() is issued while a read is in progress.
                        if (first) {
                            first = false
                            reading.countDown()
                        }
                        if (!live.contentEquals(pattern)) torn.set(true)
                        true
                    }
                    if (seen == null) break
                }
            }
            reader.start()
            reading.await()
            secret.close()
            reader.join()
            assertFalse("a read observed a partially zeroed secret", torn.get())
            assertTrue(secret.isClosed)
        }
    }

    @Test
    fun `contentEquals is correct and never nests locks`() {
        val a = SecretBytes.copyOf(byteArrayOf(1, 2, 3))
        val b = SecretBytes.copyOf(byteArrayOf(1, 2, 3))
        val c = SecretBytes.copyOf(byteArrayOf(1, 2, 4))
        assertTrue(a.contentEquals(b))
        assertFalse(a.contentEquals(c))
        assertTrue(a.contentEquals(a))
        // Opposite-order comparisons from two threads must not deadlock.
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        val jobs = listOf(
            pool.submit { repeat(10_000) { a.contentEquals(b) } },
            pool.submit { repeat(10_000) { b.contentEquals(a) } },
        )
        jobs.forEach { it.get(30, java.util.concurrent.TimeUnit.SECONDS) }
        pool.shutdown()
    }

    @Test
    fun `argon2 refuses oversized parameters and closed passwords with typed errors`() {
        val salt = ByteArray(16) { 2 }
        val tooBig = Argon2id.Params(memoryKib = Argon2id.MAX_MEMORY_KIB + 1, iterations = 1, parallelism = 1)
        val password = SecretBytes.copyOf(ByteArray(8) { 1 })
        assertEquals(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL, Argon2id.derive(password, salt, tooBig).errorOrNull()?.code)
        val small = Argon2id.Params(memoryKib = 64, iterations = 1, parallelism = 1)
        password.close()
        assertEquals(ErrorCode.CRYPTO_KEY_UNAVAILABLE, Argon2id.derive(password, salt, small).errorOrNull()?.code)
    }

    @Test
    fun `chained seek and read on a tampered file still fails as authentication`() {
        val key = StreamingFileCipher.newFileKey(random)
        val ad = DomainLabel.VaultFileContent.associatedData()
        val plain = random.nextBytes(StreamingFileCipher.SEGMENT_SIZE * 3)
        val sink = ByteArrayOutputStream()
        StreamingFileCipher.encryptingStream(key, sink, ad).orFail().use { it.write(plain) }
        // Tamper with the middle segment only: the final segment still verifies at open. Flip bits rather than write a
        // constant: a random ciphertext byte already equal to the constant (1 in 256) would leave the file intact.
        val at = StreamingFileCipher.SEGMENT_SIZE + 100
        val bytes = sink.toByteArray().also { it[at] = (it[at].toInt() xor 0x5A).toByte() }
        val channel = StreamingFileCipher.seekableDecrypting(key, InMemoryChannel(bytes), ad).orFail()
        val error = runCatching {
            channel.position(StreamingFileCipher.SEGMENT_SIZE + 10L).read(ByteBuffer.allocate(100))
        }.exceptionOrNull()
        assertTrue("typed failure expected, got $error", error is StreamingFileCipher.AuthenticationFailedException)
    }

    @Test
    fun `wrapping policy is part of the key identity and requires a real validity window`() {
        assertTrue(runCatching { WrappingPolicy(requireUserAuthentication = true, authValiditySeconds = 0) }.isFailure)
        val tags = listOf(
            WrappingPolicy(),
            WrappingPolicy(unlockedDeviceRequired = true),
            WrappingPolicy(requireUserAuthentication = true, authValiditySeconds = 30),
            WrappingPolicy(requireUserAuthentication = true, authValiditySeconds = 300),
        ).map { it.aliasTag }
        assertEquals(tags.size, tags.toSet().size)
    }

    @Test
    fun `identity creation and unlock round trip and fail closed`() {
        val wrapper = FakeKeyWrapper()
        val manager = IdentityKeyManager(wrapper, random, FixedClock)
        val (wrapped, keys) = manager.create().getOrNull()!!
        val unlocked = manager.unlock(wrapped).getOrNull()!!
        assertEquals(keys.fingerprint, unlocked.fingerprint)
        assertEquals(wrapped.fingerprint, keys.fingerprint)
        assertEquals(64, keys.fingerprint.toHex().length)

        // Swapping the wrapped private keys between identities is detected.
        val (other, _) = manager.create().getOrNull()!!
        val franken = WrappedIdentity(
            wrapped.signingPublicKey,
            wrapped.agreementPublicKey,
            other.wrappedSigningSeed,
            wrapped.wrappedAgreementPrivateKey,
            0,
            1,
        )
        assertEquals(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL, manager.unlock(franken).errorOrNull()?.code)

        // The signing blob cannot be unwrapped as an agreement key (domain-separated associated data).
        val crossed = WrappedIdentity(
            wrapped.signingPublicKey,
            wrapped.agreementPublicKey,
            wrapped.wrappedAgreementPrivateKey,
            wrapped.wrappedSigningSeed,
            0,
            1,
        )
        assertFalse(manager.unlock(crossed).isSuccess)

        // Destroying the wrapping key crypto-shreds the identity.
        wrapper.destroy()
        assertEquals(ErrorCode.CRYPTO_KEY_UNAVAILABLE, manager.unlock(wrapped).errorOrNull()?.code)
        assertNotEquals(keys.fingerprint, other.fingerprint)
    }

    /** JVM stand-in for the Android Keystore with the same contract (the real one: AndroidKeystoreKeyWrapperTest). */
    private class FakeKeyWrapper : KeyWrapper {
        private val random = JvmSecureRandomSource()
        private var key: SecretBytes? = SecretBytes.random(XChaCha20Poly1305.KEY_SIZE, random)

        override fun wrap(secret: SecretBytes, associatedData: ByteArray): Outcome<ByteArray> {
            val current = key ?: return failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
            return secret.read { XChaCha20Poly1305.seal(current, it, associatedData, random) }
        }

        override fun unwrap(blob: ByteArray, associatedData: ByteArray): Outcome<SecretBytes> {
            val current = key ?: return failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
            return when (val opened = XChaCha20Poly1305.open(current, blob, associatedData)) {
                is Outcome.Success -> Outcome.Success(SecretBytes.adopt(opened.value))
                is Outcome.Failure -> opened
            }
        }

        override fun destroy(): Outcome<Unit> {
            key?.close()
            key = null
            return Outcome.Unit
        }
    }

    private object FixedClock : NookClock {
        override fun nowEpochMillis(): Long = 1_700_000_000_000
        override fun monotonicNanos(): Long = 0
        override fun bootElapsedMillis(): Long = 0
    }

    private class InMemoryChannel(private val bytes: ByteArray) : SeekableByteChannel {
        private var position = 0L
        override fun read(dst: ByteBuffer): Int {
            if (position >= bytes.size) return -1
            val count = minOf(dst.remaining(), bytes.size - position.toInt())
            dst.put(bytes, position.toInt(), count)
            position += count
            return count
        }
        override fun write(src: ByteBuffer): Int = throw IOException("read-only")
        override fun position(): Long = position
        override fun position(newPosition: Long): SeekableByteChannel = apply { position = newPosition }
        override fun size(): Long = bytes.size.toLong()
        override fun truncate(size: Long): SeekableByteChannel = throw IOException("read-only")
        override fun isOpen(): Boolean = true
        override fun close() = Unit
    }
}

internal fun <T> Outcome<T>.orFail(): T = when (this) {
    is Outcome.Success -> value
    is Outcome.Failure -> throw AssertionError("expected success, got ${error.code}")
}

private fun String.hexBytes(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
