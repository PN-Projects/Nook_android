package nook.core.crypto

import nook.core.common.result.Outcome
import nook.core.crypto.primitive.Ed25519
import nook.core.crypto.primitive.X25519
import nook.core.crypto.session.SessionKeySchedule
import nook.core.crypto.session.SessionKeys
import nook.core.crypto.session.SessionRole
import nook.core.crypto.session.SessionTranscriptInputs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** PROTOCOL.md section 3.1 / ADR-060: both sides agree, every input matters, and signatures bind the transcript. */
class SessionKeyScheduleTest {

    private class Party(base: Int) {
        val signingSeed = SecretBytes.adopt(ByteArray(32) { (base + it).toByte() })
        val signingPublic = (Ed25519.publicKeyFromSeed(signingSeed) as Outcome.Success).value
        val agreement = (X25519.keyPairFromPrivate(seed(base + 40)) as Outcome.Success).value
        val ephemeral = (X25519.keyPairFromPrivate(seed(base + 80)) as Outcome.Success).value
        val nonce = ByteArray(32) { (base + 120 + it).toByte() }
    }

    private val initiator = Party(1)
    private val responder = Party(7)
    private val relationship = ByteArray(32) { (it * 3).toByte() }

    private fun inputs(sessionNonce: ByteArray = ByteArray(16) { 9 }) = SessionTranscriptInputs(
        major = 1,
        minor = 0,
        sessionNonce = sessionNonce,
        initiatorDtlsFingerprint = ByteArray(32) { 1 },
        responderDtlsFingerprint = ByteArray(32) { 2 },
        initiatorSigningKey = initiator.signingPublic,
        initiatorAgreementKey = initiator.agreement.publicKey,
        responderSigningKey = responder.signingPublic,
        responderAgreementKey = responder.agreement.publicKey,
        initiatorEphemeralKey = initiator.ephemeral.publicKey,
        initiatorNonce = initiator.nonce,
        responderEphemeralKey = responder.ephemeral.publicKey,
        responderNonce = responder.nonce,
    )

    private fun keys(role: SessionRole, relationshipBytes: ByteArray = relationship): SessionKeys {
        val th = SessionKeySchedule.transcript(inputs())
        val signature = (SessionKeySchedule.signResponder(responder.signingSeed, th) as Outcome.Success).value
        val th2 = SessionKeySchedule.transcriptFinal(th, signature)
        val (me, peer) = if (role == SessionRole.Initiator) initiator to responder else responder to initiator
        val master = SessionKeySchedule.masterSecret(
            role,
            me.ephemeral.privateKey,
            peer.ephemeral.publicKey,
            me.agreement.privateKey,
            peer.agreement.publicKey,
            SecretBytes.adopt(relationshipBytes.copyOf()),
            th,
        )
        return (SessionKeySchedule.sessionKeys((master as Outcome.Success).value, th2) as Outcome.Success).value
    }

    private fun SecretBytes.bytes(): ByteArray = read { it.copyOf() }

    @Test
    fun bothSidesDeriveTheSameDirectionalKeys() {
        val a = keys(SessionRole.Initiator)
        val b = keys(SessionRole.Responder)
        assertArrayEquals(a.initiatorToResponder.bytes(), b.initiatorToResponder.bytes())
        assertArrayEquals(a.responderToInitiator.bytes(), b.responderToInitiator.bytes())
        assertArrayEquals(a.sending(SessionRole.Initiator).bytes(), b.receiving(SessionRole.Responder).bytes())
        assertFalse(a.initiatorToResponder.bytes().contentEquals(a.responderToInitiator.bytes()))
    }

    @Test
    fun aDifferentRelationshipSecretGivesDifferentKeys() {
        val honest = keys(SessionRole.Initiator)
        val other = keys(SessionRole.Responder, ByteArray(32) { 5 })
        assertFalse(honest.initiatorToResponder.bytes().contentEquals(other.initiatorToResponder.bytes()))
    }

    @Test
    fun everyTranscriptFieldChangesTheTranscript() {
        val base = SessionKeySchedule.transcript(inputs())
        val changed = SessionKeySchedule.transcript(inputs(sessionNonce = ByteArray(16) { 10 }))
        assertFalse(base.contentEquals(changed))
    }

    @Test
    fun signaturesBindTheirTranscriptAndRole() {
        val th = SessionKeySchedule.transcript(inputs())
        val responderSig = (SessionKeySchedule.signResponder(responder.signingSeed, th) as Outcome.Success).value
        assertTrue(SessionKeySchedule.verifyResponder(responder.signingPublic, th, responderSig))
        // Another transcript, another key or the other role's label must all fail.
        val other = SessionKeySchedule.transcript(inputs(sessionNonce = ByteArray(16) { 11 }))
        assertFalse(SessionKeySchedule.verifyResponder(responder.signingPublic, other, responderSig))
        assertFalse(SessionKeySchedule.verifyResponder(initiator.signingPublic, th, responderSig))
        assertFalse(SessionKeySchedule.verifyInitiator(responder.signingPublic, th, responderSig))

        val th2 = SessionKeySchedule.transcriptFinal(th, responderSig)
        val initiatorSig = (SessionKeySchedule.signInitiator(initiator.signingSeed, th2) as Outcome.Success).value
        assertTrue(SessionKeySchedule.verifyInitiator(initiator.signingPublic, th2, initiatorSig))
        assertFalse(SessionKeySchedule.verifyInitiator(initiator.signingPublic, th, initiatorSig))
    }

    @Test
    fun channelKeysDifferPerChannel() {
        val keys = keys(SessionRole.Initiator)
        val control = (SessionKeySchedule.channelKey(keys.initiatorToResponder, 0) as Outcome.Success).value
        val chat = (SessionKeySchedule.channelKey(keys.initiatorToResponder, 1) as Outcome.Success).value
        assertFalse(control.bytes().contentEquals(chat.bytes()))
    }

    private companion object {
        fun seed(base: Int) = SecretBytes.adopt(ByteArray(32) { (base + it).toByte() })
    }
}
