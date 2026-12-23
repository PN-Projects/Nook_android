package nook.core.ratchet

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.WireBytes
import nook.core.protocol.chat.ChatEnvelope
import nook.core.protocol.chat.EnvelopeKind
import nook.core.protocol.chat.RatchetBundle
import nook.core.testing.FakeClock
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The chat ratchet over the real Signal library (ADR-064; SECURITY_AND_THREAT_MODEL.md section 14 item 17): a
 * post-quantum session, ordering, duplicates, forward secrecy, post-compromise recovery, pinning, replay of a
 * first message, bounds and survival across process death.
 */
class ChatRatchetTest {
    private val clock = FakeClock()
    private var seed = 1L

    private inner class Phone(var records: MemoryRatchetRecords = MemoryRatchetRecords()) {
        var ratchet = ChatRatchet(records, SeededRandomSource(seed++), clock)

        /** Process death: everything in memory is gone, the records survive. */
        fun restart() {
            records = records.snapshot()
            ratchet = ChatRatchet(records, SeededRandomSource(seed++), clock)
        }

        fun send(text: String): ChatEnvelope = ratchet.encrypt(text.toByteArray()).value()

        fun read(envelope: ChatEnvelope): String = String(ratchet.decrypt(envelope).value().plaintext)
    }

    /** Alice starts from Bob's bundle, as the offerer does on the first connection. */
    private fun pair(): Pair<Phone, Phone> {
        val alice = Phone()
        val bob = Phone()
        val bundle = bob.ratchet.bundle().value()
        assertTrue(bundle.needSession)
        alice.ratchet.start(bundle).value()
        return alice to bob
    }

    @Test
    fun `a post-quantum session carries messages both ways`() {
        val (alice, bob) = pair()
        val first = alice.send("hello")
        assertEquals(EnvelopeKind.PreKey, first.kind)
        val decrypted = bob.ratchet.decrypt(first).value()
        assertTrue(decrypted.firstContact)
        assertEquals("hello", String(decrypted.plaintext))
        assertTrue(bob.ratchet.hasSession())
        assertFalse(bob.ratchet.bundle().value().needSession)
        repeat(50) { round ->
            assertEquals("b$round", alice.read(bob.send("b$round")))
            assertEquals("a$round", bob.read(alice.send("a$round")))
        }
        assertEquals(EnvelopeKind.Signal, alice.send("x").kind)
    }

    @Test
    fun `messages arriving out of order and twice are each read once`() {
        val (alice, bob) = pair()
        bob.read(alice.send("start"))
        val batch = (0 until 20).map { alice.send("m$it") }
        batch.reversed().forEach { envelope -> bob.read(envelope) }
        batch.forEach { envelope ->
            assertEquals(ErrorCode.CRYPTO_RATCHET_DUPLICATE, bob.ratchet.decrypt(envelope).code())
        }
    }

    @Test
    fun `the conversation survives process death on both phones`() {
        val (alice, bob) = pair()
        bob.read(alice.send("one"))
        alice.restart()
        bob.restart()
        assertEquals("two", alice.read(bob.send("two")))
        val pending = alice.send("three")
        bob.restart()
        assertEquals("three", bob.read(pending))
    }

    @Test
    fun `forward secrecy - a later state cannot open earlier messages`() {
        val (alice, bob) = pair()
        val early = alice.send("early")
        bob.read(early)
        repeat(3) {
            alice.read(bob.send("r$it"))
            bob.read(alice.send("s$it"))
        }
        // An attacker who takes Bob's whole state now still cannot read what was already read.
        val stolen = ChatRatchet(bob.records.snapshot(), SeededRandomSource(99), clock)
        assertTrue(stolen.decrypt(early) is Outcome.Failure)
    }

    @Test
    fun `post-compromise recovery - a stolen state goes blind after the ratchet turns`() {
        val (alice, bob) = pair()
        bob.read(alice.send("hi"))
        alice.read(bob.send("hi back"))
        val stolen = ChatRatchet(alice.records.snapshot(), SeededRandomSource(98), clock)
        // Two round trips turn the Diffie-Hellman ratchet with keys the attacker never saw.
        repeat(2) {
            bob.read(alice.send("a$it"))
            alice.read(bob.send("b$it"))
        }
        val later = bob.send("after recovery")
        assertTrue(stolen.decrypt(later) is Outcome.Failure)
        assertEquals("after recovery", alice.read(later))
    }

    @Test
    fun `the partner identity is pinned and a different one fails closed`() {
        val (alice, bob) = pair()
        bob.read(alice.send("pin"))
        val mallory = Phone()
        assertEquals(ErrorCode.CRYPTO_IDENTITY_CHANGED, alice.ratchet.start(mallory.ratchet.bundle().value()).code())
        mallory.ratchet.start(bob.ratchet.bundle().value()).value()
        assertEquals(ErrorCode.CRYPTO_IDENTITY_CHANGED, bob.ratchet.decrypt(mallory.send("it is me")).code())
        assertEquals("still fine", bob.read(alice.send("still fine")))
    }

    @Test
    fun `a replayed first message cannot start a session again`() {
        val (alice, bob) = pair()
        val first = alice.send("first")
        val before = bob.records.snapshot()
        bob.read(first)
        // Bob's session is lost but the one-time Kyber pre-key was spent: the replay is refused.
        bob.records.delete(RecordKind.Session, 0)
        assertEquals(ErrorCode.CRYPTO_RATCHET_NO_SESSION, bob.ratchet.decrypt(first).code())
        // Sanity: before the key was spent the same message opened.
        val fresh = ChatRatchet(before, SeededRandomSource(5), clock)
        assertEquals("first", String(fresh.decrypt(first).value().plaintext))
    }

    @Test
    fun `a lost session is rebuilt from a new bundle`() {
        val (alice, bob) = pair()
        bob.read(alice.send("one"))
        bob.records.delete(RecordKind.Session, 0)
        assertFalse(bob.ratchet.hasSession())
        val bundle = bob.ratchet.bundle().value()
        assertTrue(bundle.needSession)
        alice.ratchet.start(bundle).value()
        assertEquals("two", bob.read(alice.send("two")))
        assertEquals("three", alice.read(bob.send("three")))
    }

    @Test
    fun `tampering is an authentication failure`() {
        val (alice, bob) = pair()
        bob.read(alice.send("ok"))
        val envelope = alice.send("secret")
        val bytes = envelope.ciphertext
        bytes[bytes.size - 3] = (bytes[bytes.size - 3].toInt() xor 1).toByte()
        assertEquals(
            ErrorCode.CRYPTO_AUTHENTICATION_FAILED,
            bob.ratchet.decrypt(ChatEnvelope(EnvelopeKind.Signal, bytes)).code(),
        )
        assertEquals("secret", bob.read(envelope))
    }

    @Test
    fun `a bundle with a bad pre-key signature is refused`() {
        val alice = Phone()
        val bundle = Phone().ratchet.bundle().value()
        val signature = bundle.kyberPreKeySignature.toByteArray().also { it[0] = (it[0].toInt() xor 1).toByte() }
        val forged = bundle.copy(kyberPreKeySignature = WireBytes.of(signature))
        assertTrue(alice.ratchet.start(forged) is Outcome.Failure)
        assertFalse(alice.ratchet.hasSession())
        val signed = bundle.signedPreKeySignature.toByteArray().also { it[5] = (it[5].toInt() xor 1).toByte() }
        assertTrue(alice.ratchet.start(bundle.copy(signedPreKeySignature = WireBytes.of(signed))) is Outcome.Failure)
    }

    @Test
    fun `nothing is sent without a session`() {
        assertEquals(ErrorCode.CRYPTO_RATCHET_NO_SESSION, Phone().ratchet.encrypt(byteArrayOf(1)).code())
    }

    @Test
    fun `pre-keys stay bounded however many bundles are made`() {
        val phone = Phone()
        repeat(30) {
            phone.ratchet.bundle().value()
            clock.advanceMillis(ChatRatchet.SIGNED_ROTATION_MILLIS / 2)
        }
        assertTrue(phone.records.ids(RecordKind.PreKey).size <= ChatRatchet.MAX_ONE_TIME)
        assertTrue(phone.records.ids(RecordKind.KyberPreKey).size <= ChatRatchet.MAX_ONE_TIME)
        assertTrue(phone.records.ids(RecordKind.SignedPreKey).size <= ChatRatchet.MAX_SIGNED)
        // An older bundle that is still kept works.
        val bob = Phone()
        val kept = bob.ratchet.bundle().value()
        repeat(ChatRatchet.MAX_ONE_TIME - 1) { bob.ratchet.bundle().value() }
        val alice = Phone()
        alice.ratchet.start(kept).value()
        assertEquals("kept", bob.read(alice.send("kept")))
    }

    @Test
    fun `binding to a new pairing erases everything`() {
        val (alice, _) = pair()
        alice.ratchet.bind(byteArrayOf(1))
        assertFalse(alice.ratchet.hasSession())
        alice.ratchet.bundle().value()
        alice.ratchet.bind(byteArrayOf(1))
        assertTrue(alice.records.ids(RecordKind.PreKey).isNotEmpty())
        alice.ratchet.bind(byteArrayOf(2))
        assertEquals(listOf(0), alice.records.ids(RecordKind.Binding))
        assertEquals(1, alice.records.size)
    }

    @Test
    fun `bundles have the wire sizes the protocol fixes`() {
        val bundle: RatchetBundle = Phone().ratchet.bundle().value()
        assertEquals(RatchetBundle.KYBER_KEY_SIZE, bundle.kyberPreKey.size)
        assertEquals(RatchetBundle.EC_KEY_SIZE, bundle.identityKey.size)
        assertArrayEquals(bundle.identityKey.toByteArray(), bundle.identityKey.toByteArray())
    }

    private fun <T> Outcome<T>.value(): T = when (this) {
        is Outcome.Success -> value
        is Outcome.Failure -> throw AssertionError("expected success, got ${error.code}")
    }

    private fun Outcome<*>.code(): ErrorCode? = (this as? Outcome.Failure)?.error?.code
}
