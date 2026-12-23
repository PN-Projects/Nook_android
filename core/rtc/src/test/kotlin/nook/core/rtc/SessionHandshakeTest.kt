package nook.core.rtc

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.errorOrNull
import nook.core.crypto.SecretBytes
import nook.core.crypto.identity.IdentityKeyManager
import nook.core.crypto.identity.LocalIdentityKeys
import nook.core.crypto.session.SessionRole
import nook.core.protocol.ProtocolVersion
import nook.core.protocol.WireBytes
import nook.core.protocol.session.HandshakeCodec
import nook.core.protocol.session.HandshakeMessage
import nook.core.protocol.session.SessionChannel
import nook.core.rtc.session.EstablishedSession
import nook.core.rtc.session.HandshakeParameters
import nook.core.rtc.session.SessionHandshake
import nook.core.testing.FakeClock
import nook.core.testing.FakeKeyWrapper
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** PROTOCOL.md section 3.1 / ADR-060: the handshake agrees, binds its inputs and fails closed. */
class SessionHandshakeTest {

    private fun <T> Outcome<T>.value(): T = (this as? Outcome.Success)?.value ?: throw AssertionError("$this")

    private fun Outcome<*>.code(): ErrorCode? = errorOrNull()?.code

    private fun identity(seed: Long): LocalIdentityKeys {
        val random = SeededRandomSource(seed)
        return IdentityKeyManager(FakeKeyWrapper(random), random, FakeClock()).create().value().second
    }

    private val alice = identity(1)
    private val bob = identity(2)
    private val relationship = SecretBytes.random(32, SeededRandomSource(3))
    private val nonce = ByteArray(16) { 4 }
    private val aliceDtls = ByteArray(32) { 5 }
    private val bobDtls = ByteArray(32) { 6 }

    private fun params(
        role: SessionRole,
        relationshipSecret: SecretBytes = relationship,
        sessionNonce: ByteArray = nonce,
        responderDtls: ByteArray = bobDtls,
    ): HandshakeParameters {
        val (me, partner) = if (role == SessionRole.Initiator) alice to bob else bob to alice
        return HandshakeParameters(
            role,
            me,
            partner.signing.publicKey,
            partner.agreement.publicKey,
            relationshipSecret,
            sessionNonce,
            initiatorDtlsFingerprint = aliceDtls,
            responderDtlsFingerprint = responderDtls,
        )
    }

    /** Runs the three messages through the wire codec; returns both sides' results or the first failure. */
    private fun run(
        initiator: SessionHandshake,
        responder: SessionHandshake,
        tamper: (HandshakeMessage) -> HandshakeMessage = { it },
    ): Pair<Outcome<EstablishedSession?>, Outcome<EstablishedSession?>> {
        fun wire(message: HandshakeMessage) = HandshakeCodec.decode(HandshakeCodec.encode(tamper(message))).value()
        assertNull(responder.start().value().send)
        val init = initiator.start().value().send!!
        val response = when (val r = responder.receive(wire(init))) {
            is Outcome.Failure -> return Outcome.Success(null) to r
            is Outcome.Success -> r.value.send!!
        }
        val atInitiator = initiator.receive(wire(response))
        val finish = (atInitiator as? Outcome.Success)?.value?.send ?: return atInitiator.map() to Outcome.Success(null)
        return atInitiator.map() to responder.receive(wire(finish)).map()
    }

    private fun Outcome<nook.core.rtc.session.HandshakeStep>.map(): Outcome<EstablishedSession?> = when (this) {
        is Outcome.Failure -> this
        is Outcome.Success -> Outcome.Success(value.established)
    }

    @Test
    fun honestPeersEstablishMatchingCiphers() {
        val random = SeededRandomSource(10)
        val (a, b) = run(
            SessionHandshake(params(SessionRole.Initiator), random),
            SessionHandshake(params(SessionRole.Responder), random),
        )
        val initiator = a.value()!!
        val responder = b.value()!!
        val sealed = initiator.cipher.seal(SessionChannel.Chat, "hello".toByteArray()).value()
        assertArrayEquals("hello".toByteArray(), responder.cipher.open(SessionChannel.Chat, sealed).value())
        val reply = responder.cipher.seal(SessionChannel.Control, byteArrayOf(1)).value()
        assertArrayEquals(byteArrayOf(1), initiator.cipher.open(SessionChannel.Control, reply).value())
        assertEquals(ProtocolVersion.MINOR, responder.partnerMinor)
        // ADR-062: each phone's media sending key is the other's receiving key, and the two directions differ.
        assertTrue(initiator.media.sending.contentEquals(responder.media.receiving))
        assertTrue(responder.media.sending.contentEquals(initiator.media.receiving))
        assertFalse(initiator.media.sending.contentEquals(initiator.media.receiving))
        // ADR-067: both phones derive one mailbox seed and generation from the session, with opposite roles.
        val mine = initiator.takeMailbox()!!
        val theirs = responder.takeMailbox()!!
        assertEquals(mine.generation, theirs.generation)
        assertTrue(mine.seed.contentEquals(theirs.seed))
        assertTrue(mine.initiator)
        assertFalse(theirs.initiator)
        assertNull("handed on exactly once", initiator.takeMailbox())
        assertFalse(mine.seed.contentEquals(initiator.media.sending))
    }

    @Test
    fun aDifferentRelationshipSecretCannotEstablish() {
        val random = SeededRandomSource(11)
        val stranger = SecretBytes.random(32, SeededRandomSource(99))
        val (a, b) = run(
            SessionHandshake(params(SessionRole.Initiator), random),
            SessionHandshake(params(SessionRole.Responder, relationshipSecret = stranger), random),
        )
        // Signatures still verify, but the keys differ: the first sealed frame fails to open.
        val sealed = a.value()!!.cipher.seal(SessionChannel.Control, byteArrayOf(1)).value()
        val opened = b.value()!!.cipher.open(SessionChannel.Control, sealed)
        assertEquals(ErrorCode.CRYPTO_AUTHENTICATION_FAILED, opened.code())
    }

    @Test
    fun mismatchedBindingsFailTheSignatureCheck() {
        val random = SeededRandomSource(12)
        // The responder saw another DTLS fingerprint (a relayed transport): the initiator must refuse its signature.
        val (a, _) = run(
            SessionHandshake(params(SessionRole.Initiator), random),
            SessionHandshake(params(SessionRole.Responder, responderDtls = ByteArray(32) { 7 }), random),
        )
        assertEquals(ErrorCode.CRYPTO_HANDSHAKE_FAILED, a.code())
        val (c, _) = run(
            SessionHandshake(params(SessionRole.Initiator), random),
            SessionHandshake(params(SessionRole.Responder, sessionNonce = ByteArray(16) { 8 }), random),
        )
        assertEquals(ErrorCode.CRYPTO_HANDSHAKE_FAILED, c.code())
    }

    @Test
    fun tamperedMessagesFail() {
        val random = SeededRandomSource(13)
        val flipEphemeral: (HandshakeMessage) -> HandshakeMessage = { message ->
            if (message is HandshakeMessage.Init) {
                val key = message.ephemeralKey.toByteArray().also { it[0] = (it[0].toInt() xor 1).toByte() }
                HandshakeMessage.Init(message.major, message.minor, WireBytes.of(key), message.nonce, message.kemKey)
            } else {
                message
            }
        }
        val (a, _) = run(
            SessionHandshake(params(SessionRole.Initiator), random),
            SessionHandshake(params(SessionRole.Responder), random),
            flipEphemeral,
        )
        assertEquals(ErrorCode.CRYPTO_HANDSHAKE_FAILED, a.code())
        val forgeFinish: (HandshakeMessage) -> HandshakeMessage = { message ->
            if (message is HandshakeMessage.Finish) HandshakeMessage.Finish(WireBytes.of(ByteArray(64))) else message
        }
        val (_, b) = run(
            SessionHandshake(params(SessionRole.Initiator), random),
            SessionHandshake(params(SessionRole.Responder), random),
            forgeFinish,
        )
        assertEquals(ErrorCode.CRYPTO_HANDSHAKE_FAILED, b.code())
    }

    /**
     * ADR-062: a relay or broker that swaps the ML-KEM key or ciphertext is caught by the signatures over TH (which
     * holds both digests), and an encapsulation key failing the FIPS 203 check is refused outright.
     */
    @Test
    fun tamperingWithThePostQuantumExchangeFails() {
        val random = SeededRandomSource(15)
        fun flip(bytes: WireBytes, at: Int): WireBytes {
            val copy = bytes.toByteArray()
            copy[at] = (copy[at].toInt() xor 1).toByte()
            return WireBytes.of(copy)
        }
        val swapKey: (HandshakeMessage) -> HandshakeMessage = { m ->
            if (m is HandshakeMessage.Init) {
                HandshakeMessage.Init(m.major, m.minor, m.ephemeralKey, m.nonce, flip(m.kemKey, 5))
            } else {
                m
            }
        }
        val (a, _) = run(
            SessionHandshake(params(SessionRole.Initiator), random),
            SessionHandshake(params(SessionRole.Responder), random),
            swapKey,
        )
        assertEquals(ErrorCode.CRYPTO_HANDSHAKE_FAILED, a.code())
        val swapCiphertext: (HandshakeMessage) -> HandshakeMessage = { m ->
            if (m is HandshakeMessage.Response) {
                HandshakeMessage.Response(
                    m.major,
                    m.minor,
                    m.ephemeralKey,
                    m.nonce,
                    flip(m.kemCiphertext, 9),
                    m.signature,
                )
            } else {
                m
            }
        }
        val (c, _) = run(
            SessionHandshake(params(SessionRole.Initiator), random),
            SessionHandshake(params(SessionRole.Responder), random),
            swapCiphertext,
        )
        assertEquals(ErrorCode.CRYPTO_HANDSHAKE_FAILED, c.code())
        // Every coefficient of t must be below q = 3329; 0xFFF is not.
        val invalidKey: (HandshakeMessage) -> HandshakeMessage = { m ->
            if (m is HandshakeMessage.Init) {
                val key = m.kemKey.toByteArray()
                key[0] = 0xFF.toByte()
                key[1] = 0x0F
                HandshakeMessage.Init(m.major, m.minor, m.ephemeralKey, m.nonce, WireBytes.of(key))
            } else {
                m
            }
        }
        val (_, d) = run(
            SessionHandshake(params(SessionRole.Initiator), random),
            SessionHandshake(params(SessionRole.Responder), random),
            invalidKey,
        )
        assertEquals(ErrorCode.CRYPTO_HANDSHAKE_FAILED, d.code())
    }

    @Test
    fun outOfOrderAndVersionMismatchFail() {
        val random = SeededRandomSource(14)
        val responder = SessionHandshake(params(SessionRole.Responder), random)
        assertEquals(
            ErrorCode.CRYPTO_HANDSHAKE_FAILED,
            responder.receive(HandshakeMessage.Finish(WireBytes.of(ByteArray(64)))).code(),
        )
        val fresh = SessionHandshake(params(SessionRole.Responder), random)
        val future = HandshakeMessage.Init(
            HandshakeCodec.MAJOR + 1,
            0,
            WireBytes.of(ByteArray(32) { 9 }),
            WireBytes.of(ByteArray(32)),
            WireBytes.of(ByteArray(HandshakeCodec.KEM_KEY_SIZE)),
        )
        assertEquals(ErrorCode.PEER_INCOMPATIBLE_VERSION, fresh.receive(future).code())
        val initiator = SessionHandshake(params(SessionRole.Initiator), random)
        assertNotNull(initiator.start().value().send)
        assertEquals(ErrorCode.CRYPTO_HANDSHAKE_FAILED, initiator.start().code())
    }

    @Test
    fun messagesInTheWrongRoleOrRepeatedFail() {
        // Protocol review: Init to the initiator, Response to the responder, a second Init, a Response after Done.
        val random = SeededRandomSource(16)
        val initiator = SessionHandshake(params(SessionRole.Initiator), random)
        val responder = SessionHandshake(params(SessionRole.Responder), random)
        responder.start().value()
        val init = initiator.start().value().send as HandshakeMessage.Init
        val response = responder.receive(init).value().send as HandshakeMessage.Response
        val again = SessionHandshake(params(SessionRole.Responder), random).also { it.start().value() }
        assertEquals(ErrorCode.CRYPTO_HANDSHAKE_FAILED, again.receive(response).code())
        assertEquals(ErrorCode.CRYPTO_HANDSHAKE_FAILED, responder.receive(init).code())
        assertNotNull(initiator.receive(response).value().established)
        assertEquals(ErrorCode.CRYPTO_HANDSHAKE_FAILED, initiator.receive(response).code())
        val other = SessionHandshake(params(SessionRole.Initiator), random)
        other.start().value()
        assertEquals(ErrorCode.CRYPTO_HANDSHAKE_FAILED, other.receive(init).code())
    }

    @Test
    fun arbitraryKemInputsNeverThrow() {
        // Property: well-formed (every coefficient < q) but random encapsulation keys and random ciphertexts give
        // a typed result, never an exception. Random bytes alone would almost always fail the FIPS 203 check first.
        val random = SeededRandomSource(17)
        repeat(KEM_CASES) { case ->
            val key = validRandomEncapsulationKey(random)
            val responder = SessionHandshake(params(SessionRole.Responder), random).also { it.start().value() }
            val init = HandshakeMessage.Init(
                HandshakeCodec.MAJOR,
                0,
                WireBytes.of(identity(case + 100L).agreement.publicKey),
                WireBytes.of(random.nextBytes(32)),
                WireBytes.of(key),
            )
            assertTrue(responder.receive(init) is Outcome.Success)
            val initiator = SessionHandshake(params(SessionRole.Initiator), random)
            val sent = initiator.start().value().send as HandshakeMessage.Init
            val forged = HandshakeMessage.Response(
                sent.major,
                0,
                WireBytes.of(identity(case + 200L).agreement.publicKey),
                WireBytes.of(random.nextBytes(32)),
                WireBytes.of(random.nextBytes(HandshakeCodec.KEM_CIPHERTEXT_SIZE)),
                WireBytes.of(random.nextBytes(64)),
            )
            assertEquals(ErrorCode.CRYPTO_HANDSHAKE_FAILED, initiator.receive(forged).code())
        }
    }

    /** 384 coefficient pairs packed as 12-bit values below q = 3329, then a 32-byte seed (FIPS 203 ek layout). */
    private fun validRandomEncapsulationKey(random: SeededRandomSource): ByteArray {
        val key = random.nextBytes(HandshakeCodec.KEM_KEY_SIZE)
        for (offset in 0 until KEM_T_BYTES step 3) {
            val a = random.nextLong(Q)
            val b = random.nextLong(Q)
            key[offset] = (a and 0xFF).toByte()
            key[offset + 1] = ((a shr 8) or ((b and 0x0F) shl 4)).toByte()
            key[offset + 2] = (b shr 4).toByte()
        }
        return key
    }

    private companion object {
        const val KEM_CASES = 12
        const val KEM_T_BYTES = 1152
        const val Q = 3329L
    }
}
