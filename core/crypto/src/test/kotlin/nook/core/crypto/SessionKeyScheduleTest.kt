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

/**
 * PROTOCOL.md section 3.1 / ADR-060 / ADR-062: both sides agree, every input (including the ML-KEM secret, key and
 * ciphertext) matters, and signatures bind the transcript.
 */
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
    private val kemKey = ByteArray(1184) { (it * 7 + 1).toByte() }
    private val kemCiphertext = ByteArray(1088) { (it * 11 + 3).toByte() }
    private val kemSecret = ByteArray(32) { (200 + it).toByte() }

    private fun inputs(
        sessionNonce: ByteArray = ByteArray(16) { 9 },
        major: Int = 2,
        minor: Int = 0,
        ciphertext: ByteArray = kemCiphertext,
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
        initiatorKemKeyDigest = SessionKeySchedule.kemDigest(kemKey),
        responderEphemeralKey = responder.ephemeral.publicKey,
        responderNonce = responder.nonce,
        responderKemCiphertextDigest = SessionKeySchedule.kemDigest(ciphertext),
    )

    private fun keys(
        role: SessionRole,
        relationshipBytes: ByteArray = relationship,
        kemBytes: ByteArray = kemSecret,
    ): SessionKeys {
        val th = SessionKeySchedule.transcript(inputs())
        val signature = (SessionKeySchedule.signResponder(responder.signingSeed, th) as Outcome.Success).value
        val th2 = SessionKeySchedule.transcriptFinal(th, signature, 2, 0)
        val (me, peer) = if (role == SessionRole.Initiator) initiator to responder else responder to initiator
        val master = SessionKeySchedule.masterSecret(
            role,
            me.ephemeral.privateKey,
            peer.ephemeral.publicKey,
            me.agreement.privateKey,
            peer.agreement.publicKey,
            SecretBytes.adopt(kemBytes.copyOf()),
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

    /** Hybrid: the ML-KEM secret alone changes every key, so breaking X25519 alone recovers nothing. */
    @Test
    fun aDifferentKemSecretGivesDifferentKeys() {
        val honest = keys(SessionRole.Initiator)
        val other = keys(SessionRole.Responder, kemBytes = ByteArray(32) { 5 })
        assertFalse(honest.initiatorToResponder.bytes().contentEquals(other.initiatorToResponder.bytes()))
        assertFalse(honest.responderToInitiator.bytes().contentEquals(other.responderToInitiator.bytes()))
    }

    @Test
    fun theKemCiphertextIsBoundIntoTheTranscript() {
        val changed = kemCiphertext.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        val reference = SessionKeySchedule.transcript(inputs())
        assertFalse(reference.contentEquals(SessionKeySchedule.transcript(inputs(ciphertext = changed))))
    }

    @Test
    fun mediaKeysDifferPerDirectionAndFromChannelKeys() {
        val keys = keys(SessionRole.Initiator)
        val mediaOut = (SessionKeySchedule.mediaKey(keys.initiatorToResponder) as Outcome.Success).value
        val mediaIn = (SessionKeySchedule.mediaKey(keys.responderToInitiator) as Outcome.Success).value
        assertFalse(mediaOut.bytes().contentEquals(mediaIn.bytes()))
        (0..6).forEach { channel ->
            val channelKey =
                (SessionKeySchedule.channelKey(keys.initiatorToResponder, channel) as Outcome.Success).value
            assertFalse("channel $channel", mediaOut.bytes().contentEquals(channelKey.bytes()))
        }
    }

    @Test
    fun everyTranscriptFieldChangesTheTranscript() {
        val base = inputs()
        val reference = SessionKeySchedule.transcript(base)
        // Flip one byte in each of the 13 fields in turn, then each version byte.
        base.fields.indices.forEach { index ->
            val fields = base.fields.map { it.copyOf() }
            fields[index][0] = (fields[index][0].toInt() xor 1).toByte()
            val changed = SessionTranscriptInputs(
                base.major, base.minor, fields[0], fields[1], fields[2], fields[3], fields[4], fields[5], fields[6],
                fields[7], fields[8], fields[9], fields[10], fields[11], fields[12],
            )
            assertFalse("field $index", reference.contentEquals(SessionKeySchedule.transcript(changed)))
        }
        assertFalse(reference.contentEquals(SessionKeySchedule.transcript(inputs(major = 1))))
        assertFalse(reference.contentEquals(SessionKeySchedule.transcript(inputs(minor = 1))))
    }

    @Test
    fun theResponderVersionChangesTheFinalTranscript() {
        val th = SessionKeySchedule.transcript(inputs())
        val signature = ByteArray(SessionKeySchedule.SIGNATURE_SIZE) { 3 }
        val reference = SessionKeySchedule.transcriptFinal(th, signature, 2, 0)
        assertFalse(reference.contentEquals(SessionKeySchedule.transcriptFinal(th, signature, 2, 1)))
        assertFalse(reference.contentEquals(SessionKeySchedule.transcriptFinal(th, signature, 1, 0)))
    }

    /**
     * Known answers (SECURITY_AND_THREAT_MODEL.md section 10 item 4): frozen outputs for fixed inputs, so a refactor
     * that changes field order, a label or a derivation on both sides at once still fails here, and builds stay
     * compatible. The values were checked against an independent implementation of PROTOCOL.md section 3.1
     * (tools/vectors/session_m4.py: Python `cryptography` X25519/Ed25519 and RFC 5869 HKDF-SHA256), not only
     * produced by this code. Regenerate only with a handshake major change and an ADR (last: ADR-062, v2).
     */
    @Test
    fun knownAnswers() {
        val th = SessionKeySchedule.transcript(inputs())
        val signature = (SessionKeySchedule.signResponder(responder.signingSeed, th) as Outcome.Success).value
        val th2 = SessionKeySchedule.transcriptFinal(th, signature, 2, 0)
        val master = (
            SessionKeySchedule.masterSecret(
                SessionRole.Initiator,
                initiator.ephemeral.privateKey,
                responder.ephemeral.publicKey,
                initiator.agreement.privateKey,
                responder.agreement.publicKey,
                SecretBytes.adopt(kemSecret.copyOf()),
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
        val media = (SessionKeySchedule.mediaKey(keys.initiatorToResponder) as Outcome.Success).value
        assertEquals(KAT_MEDIA_I2R, media.bytes().hex())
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

        val th2 = SessionKeySchedule.transcriptFinal(th, responderSig, 2, 0)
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

        const val KAT_TH = "f206b60add937ec05c5a9611c6f004e1a02425749ebab12218be136eac028302"
        const val KAT_TH2 = "329db1cf31de3ccac3bf646f93b5679229bf1819df8d7acdcd9439f9a8612739"
        const val KAT_MASTER = "e319f9610bb467cfcb989db9aa1e46d36486d2939f2334c6d487c2a6bb351f82"
        const val KAT_I2R = "a2138ab3f4cb4028d92104a78611d19abcf6ad4d59d3a81283fcf6adcb4ad75b"
        const val KAT_R2I = "351eb8fe5e41b3f34d05f5654420032a3a5e180a9d71b1fcbf25ce97b08a31ba"
        const val KAT_CONTROL_I2R = "6e474fa0364eba57c5d51fab7462237bd9ebd1d5438cef23a81926d583de5f2c"
        const val KAT_MEDIA_I2R = "65d1c3170fe7b30aec4af55534421206b609d0d02509d60cc8302c54ee22e811"
    }
}
