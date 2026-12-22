package nook.core.rtc

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.errorOrNull
import nook.core.crypto.SecretBytes
import nook.core.crypto.identity.IdentityKeyManager
import nook.core.crypto.identity.LocalIdentityKeys
import nook.core.crypto.session.SessionRole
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
        assertEquals(0, responder.partnerMinor)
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
                HandshakeMessage.Init(message.major, message.minor, WireBytes.of(key), message.nonce)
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

    @Test
    fun outOfOrderAndVersionMismatchFail() {
        val random = SeededRandomSource(14)
        val responder = SessionHandshake(params(SessionRole.Responder), random)
        assertEquals(
            ErrorCode.CRYPTO_HANDSHAKE_FAILED,
            responder.receive(HandshakeMessage.Finish(WireBytes.of(ByteArray(64)))).code(),
        )
        val fresh = SessionHandshake(params(SessionRole.Responder), random)
        val future = HandshakeMessage.Init(2, 0, WireBytes.of(ByteArray(32) { 9 }), WireBytes.of(ByteArray(32)))
        assertEquals(ErrorCode.PEER_INCOMPATIBLE_VERSION, fresh.receive(future).code())
        val initiator = SessionHandshake(params(SessionRole.Initiator), random)
        assertNotNull(initiator.start().value().send)
        assertEquals(ErrorCode.CRYPTO_HANDSHAKE_FAILED, initiator.start().code())
    }
}
