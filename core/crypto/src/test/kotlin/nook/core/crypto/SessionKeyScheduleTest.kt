package nook.core.crypto

import nook.core.common.result.Outcome
import nook.core.crypto.primitive.Ed25519
import nook.core.crypto.primitive.X25519
import nook.core.crypto.session.SessionKeySchedule
import nook.core.crypto.session.SessionKeys
import nook.core.crypto.session.SessionRole
import nook.core.crypto.session.SessionTranscriptInputs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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

    private fun inputs(
        sessionNonce: ByteArray = ByteArray(16) { 9 },
        major: Int = 1,
        minor: Int = 0,
    ) = SessionTranscriptInputs(
        major = major,
        minor = minor,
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
        val th2 = SessionKeySchedule.transcriptFinal(th, signature, 1, 0)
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
        val base = inputs()
        val reference = SessionKeySchedule.transcript(base)
        // Flip one byte in each of the 11 fields in turn, then each version byte.
        base.fields.indices.forEach { index ->
            val fields = base.fields.map { it.copyOf() }
            fields[index][0] = (fields[index][0].toInt() xor 1).toByte()
            val changed = SessionTranscriptInputs(
                base.major, base.minor, fields[0], fields[1], fields[2], fields[3], fields[4], fields[5], fields[6],
                fields[7], fields[8], fields[9], fields[10],
            )
            assertFalse("field $index", reference.contentEquals(SessionKeySchedule.transcript(changed)))
        }
        assertFalse(reference.contentEquals(SessionKeySchedule.transcript(inputs(major = 2))))
        assertFalse(reference.contentEquals(SessionKeySchedule.transcript(inputs(minor = 1))))
    }

    @Test
    fun theResponderVersionChangesTheFinalTranscript() {
        val th = SessionKeySchedule.transcript(inputs())
        val signature = ByteArray(SessionKeySchedule.SIGNATURE_SIZE) { 3 }
        val reference = SessionKeySchedule.transcriptFinal(th, signature, 1, 0)
        assertFalse(reference.contentEquals(SessionKeySchedule.transcriptFinal(th, signature, 1, 1)))
        assertFalse(reference.contentEquals(SessionKeySchedule.transcriptFinal(th, signature, 2, 0)))
    }

    /**
     * Known answers (SECURITY_AND_THREAT_MODEL.md section 10 item 4): frozen outputs for fixed inputs, so a refactor
     * that changes field order, a label or a derivation on both sides at once still fails here, and builds stay
     * compatible. The values were checked against an independent implementation of PROTOCOL.md section 3.1
     * (Python `cryptography` X25519/Ed25519 and RFC 5869 HKDF-SHA256), not only produced by this code. Regenerate
     * only with a protocol major change and an ADR.
     */
    @Test
    fun knownAnswers() {
        val th = SessionKeySchedule.transcript(inputs())
        val signature = (SessionKeySchedule.signResponder(responder.signingSeed, th) as Outcome.Success).value
        val th2 = SessionKeySchedule.transcriptFinal(th, signature, 1, 0)
        val master = (
            SessionKeySchedule.masterSecret(
                SessionRole.Initiator,
                initiator.ephemeral.privateKey,
                responder.ephemeral.publicKey,
                initiator.agreement.privateKey,
                responder.agreement.publicKey,
                SecretBytes.adopt(relationship.copyOf()),
                th,
            ) as Outcome.Success
            ).value
        val keys = keys(SessionRole.Initiator)
        val control = (SessionKeySchedule.channelKey(keys.initiatorToResponder, 0) as Outcome.Success).value
        assertEquals(KAT_TH, th.hex())
        assertEquals(KAT_TH2, th2.hex())
        assertEquals(KAT_MASTER, master.bytes().hex())
        assertEquals(KAT_I2R, keys.initiatorToResponder.bytes().hex())
        assertEquals(KAT_R2I, keys.responderToInitiator.bytes().hex())
        assertEquals(KAT_CONTROL_I2R, control.bytes().hex())
    }

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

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

        val th2 = SessionKeySchedule.transcriptFinal(th, responderSig, 1, 0)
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

        const val KAT_TH = "eca68cd43f0cd1d352bd15547c9135638238edf3e9c27fb240b45510b6daab0e"
        const val KAT_TH2 = "48426a543f78c49edc6e73aa5fff4c753f75769455e9654dba153b65051ae354"
        const val KAT_MASTER = "b753ca6023dfca618d397271cd6d858e4381af3f4de10e78077a0a0ee27eb76b"
        const val KAT_I2R = "86aee3f4d59b954e5fcb33d7e493a29568e384dca996d5fda0481d5b74d48bc1"
        const val KAT_R2I = "f2f3aceed1c838bb3c3036e61d9af3b3baff1a78cb54ab748e1d861f637fc35b"
        const val KAT_CONTROL_I2R = "8f0b24112998729baac5f91a81d2e8f5951a1f8a21e0f2be1ddbbaa024afc35e"
    }
}
