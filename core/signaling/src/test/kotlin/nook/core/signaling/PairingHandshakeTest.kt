package nook.core.signaling

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.crypto.identity.LocalIdentityKeys
import nook.core.crypto.pairing.PairingKeySchedule
import nook.core.crypto.pairing.SasWords
import nook.core.protocol.WireBytes
import nook.core.protocol.pairing.Invitation
import nook.core.protocol.pairing.PairAbortReason
import nook.core.signaling.pairing.HandshakeResult
import nook.core.signaling.pairing.Invitations
import nook.core.signaling.pairing.PairingHandshake
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pairing handshake (PROTOCOL.md section 2.8.1, ADR-043) and its attack simulations (TESTING_STRATEGY.md,
 * "Pairing and Identity"): honest runs agree, a man in the middle who rewrites the invitation produces different
 * safety words, and every tampered field fails closed.
 */
class PairingHandshakeTest {
    private val now = clockAt().nowEpochMillis()

    private class Run(val inviter: HandshakeResult, val invitee: HandshakeResult)

    private fun invitation(owner: LocalIdentityKeys, secretByte: Int = 7, restore: Boolean = false): Invitation =
        Invitation.create(
            expiryMillis = now + Invitations.LIFETIME_MILLIS,
            inviterSigningKey = owner.signing.publicKey,
            inviterAgreementKey = owner.agreement.publicKey,
            pairingSecret = ByteArray(32) { (it + secretByte).toByte() },
            brokerHints = Invitations.ALL_BROKER_HINTS,
            restore = restore,
        ).value()

    /** An honest run; [inviteeView] is the invitation as the invitee received it (an attacker may rewrite it). */
    private fun run(
        inviter: LocalIdentityKeys,
        invitee: LocalIdentityKeys,
        sent: Invitation,
        inviteeView: Invitation = sent,
        seed: Long = 11,
    ): Run {
        val start = PairingHandshake.start(invitee, SeededRandomSource(seed)).value()
        val responded = PairingHandshake.respond(sent, inviter, start.init, SeededRandomSource(seed + 1)).value()
        val (confirm, inviteeResult) = PairingHandshake.complete(
            inviteeView,
            invitee,
            start,
            responded.response
        ).value()
        val inviterResult = PairingHandshake.finish(responded, confirm).value()
        return Run(inviterResult, inviteeResult)
    }

    @Test
    fun `an honest handshake agrees on transcript, safety words, tokens and relationship secret`() {
        val alice = identity(1)
        val bob = identity(2)
        val result = run(alice, bob, invitation(alice))
        assertArrayEquals(result.inviter.transcript2, result.invitee.transcript2)
        assertEquals(result.inviter.safetyWords, result.invitee.safetyWords)
        assertEquals(4, result.inviter.safetyWords.words.size)
        assertTrue(result.inviter.safetyWords.words.all { it in SasWords.all })
        assertEquals(bob.fingerprint, result.inviter.partnerFingerprint)
        assertEquals(alice.fingerprint, result.invitee.partnerFingerprint)
        // Each side accepts the other's verified token and refuses its own reflected back (direction binding).
        val inviterToken = result.inviter.ownVerifiedToken().value()
        val inviteeToken = result.invitee.ownVerifiedToken().value()
        assertTrue(result.invitee.isPartnerVerifiedToken(inviterToken))
        assertTrue(result.inviter.isPartnerVerifiedToken(inviteeToken))
        assertFalse(result.inviter.isPartnerVerifiedToken(inviterToken))
        assertFalse(result.invitee.isPartnerVerifiedToken(inviteeToken))
        val left = result.inviter.relationshipSecret().value()
        val right = result.invitee.relationshipSecret().value()
        assertTrue(left.contentEquals(right))
    }

    @Test
    fun `a man in the middle who rewrites the invitation gets different safety words on each side`() {
        // Mallory intercepts Alice's invitation to Bob, joins it herself, and hands Bob her own invitation instead.
        var collisions = 0
        repeat(TRIALS) { trial ->
            val alice = identity(100L + trial)
            val bob = identity(200L + trial)
            val mallory = identity(300L + trial)
            val alicesInvitation = invitation(alice, secretByte = trial)
            val mallorysInvitation = invitation(mallory, secretByte = trial + 1)
            val aliceSide = run(alice, mallory, alicesInvitation, seed = 400L + trial)
            val bobSide = run(mallory, bob, mallorysInvitation, seed = 500L + trial)
            if (aliceSide.inviter.safetyWords == bobSide.invitee.safetyWords) collisions++
            // Each victim pinned Mallory, never the real partner: only the SAS comparison can reveal it.
            assertEquals(mallory.fingerprint, aliceSide.inviter.partnerFingerprint)
            assertEquals(mallory.fingerprint, bobSide.invitee.partnerFingerprint)
        }
        // A 32-bit SAS collides with probability 2^-32 per trial.
        assertEquals(0, collisions)
    }

    @Test
    fun `a code relabelled between restore and pairing in transit fails the handshake before any safety words`() {
        // ADR-072 amendment item 14: the kind is only checksummed, so anyone relaying the text can switch it. Both
        // phones bind the kind they saw into the transcript, so key confirmation fails.
        val alice = identity(1)
        val bob = identity(2)
        for (restore in listOf(true, false)) {
            val sent = invitation(alice, restore = restore)
            val relabelled = invitation(alice, restore = !restore)
            val start = PairingHandshake.start(bob, SeededRandomSource(5)).value()
            val responded = PairingHandshake.respond(sent, alice, start.init, SeededRandomSource(6)).value()
            assertEquals(
                ErrorCode.CRYPTO_HANDSHAKE_FAILED,
                PairingHandshake.complete(relabelled, bob, start, responded.response).code(),
            )
        }
        // The same code, unchanged, still pairs as a restore.
        val restored = run(alice, bob, invitation(alice, restore = true))
        assertEquals(restored.inviter.safetyWords, restored.invitee.safetyWords)
    }

    @Test
    fun `a rewritten invitation that keeps Alice's keys cannot be answered by anyone but Alice`() {
        val alice = identity(1)
        val bob = identity(2)
        val mallory = identity(3)
        val sent = invitation(alice)
        val start = PairingHandshake.start(bob, SeededRandomSource(5)).value()
        // Mallory knows the pairing secret (she saw the invitation) and answers with her own signing key.
        val forged = PairingHandshake.respond(sent, mallory, start.init, SeededRandomSource(6)).value()
        assertEquals(
            ErrorCode.CRYPTO_HANDSHAKE_FAILED,
            PairingHandshake.complete(sent, bob, start, forged.response).code()
        )
    }

    @Test
    fun `every tampered PairResponse field fails closed`() {
        val alice = identity(1)
        val bob = identity(2)
        val sent = invitation(alice)
        val start = PairingHandshake.start(bob, SeededRandomSource(5)).value()
        val response = PairingHandshake.respond(sent, alice, start.init, SeededRandomSource(6)).value().response
        val tampered = listOf(
            response.copy(ephemeralPublicKey = flip(response.ephemeralPublicKey)),
            response.copy(nonce = flip(response.nonce)),
            response.copy(signature = flip(response.signature)),
            response.copy(confirmation = flip(response.confirmation)),
        )
        tampered.forEach { bad ->
            assertEquals(ErrorCode.CRYPTO_HANDSHAKE_FAILED, PairingHandshake.complete(sent, bob, start, bad).code())
        }
    }

    @Test
    fun `PairConfirm must open the commitment and carry a valid signature and confirmation`() {
        val alice = identity(1)
        val bob = identity(2)
        val sent = invitation(alice)
        val start = PairingHandshake.start(bob, SeededRandomSource(5)).value()
        val responded = PairingHandshake.respond(sent, alice, start.init, SeededRandomSource(6)).value()
        val confirm = PairingHandshake.complete(sent, bob, start, responded.response).value().first
        val tampered = listOf(
            confirm.copy(nonce = flip(confirm.nonce)),
            confirm.copy(signature = flip(confirm.signature)),
            confirm.copy(confirmation = flip(confirm.confirmation)),
        )
        tampered.forEach { bad ->
            assertEquals(ErrorCode.CRYPTO_HANDSHAKE_FAILED, PairingHandshake.finish(responded, bad).code())
        }
        // A PairConfirm from another session (replayed by a broker) does not verify either.
        val otherStart = PairingHandshake.start(bob, SeededRandomSource(9)).value()
        val otherResponded = PairingHandshake.respond(sent, alice, otherStart.init, SeededRandomSource(10)).value()
        val otherConfirm = PairingHandshake.complete(sent, bob, otherStart, otherResponded.response).value().first
        assertEquals(ErrorCode.CRYPTO_HANDSHAKE_FAILED, PairingHandshake.finish(responded, otherConfirm).code())
        assertTrue(PairingHandshake.finish(responded, confirm) is Outcome.Success)
    }

    @Test
    fun `the inviter refuses its own identity and unusable keys`() {
        val alice = identity(1)
        val sent = invitation(alice)
        val selfStart = PairingHandshake.start(alice, SeededRandomSource(5)).value()
        assertEquals(
            ErrorCode.SIGNALING_INVITATION_SELF,
            PairingHandshake.respond(sent, alice, selfStart.init, SeededRandomSource(6)).code()
        )
        val bob = identity(2)
        val start = PairingHandshake.start(bob, SeededRandomSource(5)).value()
        // A low-order (all-zero) ephemeral or agreement key would force a known shared secret: refused.
        listOf(
            start.init.copy(ephemeralPublicKey = WireBytes.of(ByteArray(32))),
            start.init.copy(agreementPublicKey = WireBytes.of(ByteArray(32))),
        ).forEach { init ->
            assertEquals(
                ErrorCode.CRYPTO_HANDSHAKE_FAILED,
                PairingHandshake.respond(sent, alice, init, SeededRandomSource(6)).code()
            )
        }
        // A signing key that is not a curve point could never verify: refused before the inviter pins it (ADR-047).
        val notAPoint = ByteArray(32) { 0xFF.toByte() }.also {
            it[0] = 0xED.toByte()
            it[31] = 0x7F
        }
        assertEquals(
            ErrorCode.CRYPTO_INVALID_KEY_MATERIAL,
            PairingHandshake.respond(
                sent,
                alice,
                start.init.copy(signingPublicKey = WireBytes.of(notAPoint)),
                SeededRandomSource(6)
            ).code()
        )
    }

    @Test
    fun `abort proofs are bound to role and reason and verify only on the other side`() {
        val pair = run(identity(1), identity(2), invitation(identity(1)))
        val inviterResult = pair.inviter
        val inviteeResult = pair.invitee
        val cancelled = PairAbortReason.Cancelled
        val fromInviter = inviterResult.ownAbortProof(cancelled).value()
        val fromInvitee = inviteeResult.ownAbortProof(cancelled).value()
        assertEquals(32, fromInviter.size)
        assertFalse(fromInviter.contentEquals(fromInvitee))
        assertTrue(inviteeResult.isPartnerAbortProof(cancelled, fromInviter))
        assertTrue(inviterResult.isPartnerAbortProof(cancelled, fromInvitee))
        // Re-review M1: a captured proof re-sealed with another reason is refused.
        PairAbortReason.entries.filter { it != cancelled }.forEach { other ->
            assertFalse(inviteeResult.isPartnerAbortProof(other, fromInviter))
            assertFalse(inviterResult.isPartnerAbortProof(other, fromInvitee))
        }
        // A phone's own proof reflected back is not the partner's.
        assertFalse(inviterResult.isPartnerAbortProof(cancelled, fromInviter))
        assertFalse(inviteeResult.isPartnerAbortProof(cancelled, fromInvitee))
        assertFalse(inviterResult.isPartnerAbortProof(cancelled, fromInvitee.copyOf(31)))
        val flipped = fromInvitee.copyOf().also { it[0] = (it[0] + 1).toByte() }
        assertFalse(inviterResult.isPartnerAbortProof(cancelled, flipped))
    }

    @Test
    fun `an inviter still waiting for PairConfirm can prove its abort to a comparing invitee`() {
        // Re-review M1/M3: the inviter has hs and TH1 before the PairConfirm arrives.
        val alice = identity(1)
        val bob = identity(2)
        val sent = invitation(alice)
        val start = PairingHandshake.start(bob, SeededRandomSource(5)).value()
        val responded = PairingHandshake.respond(sent, alice, start.init, SeededRandomSource(6)).value()
        val (_, invitee) = PairingHandshake.complete(sent, bob, start, responded.response).value()
        val early = responded.ownAbortProof(PairAbortReason.Expired).value()
        assertTrue(invitee.isPartnerAbortProof(PairAbortReason.Expired, early))
        assertFalse(invitee.isPartnerAbortProof(PairAbortReason.SasMismatch, early))
        // The inviter never accepts a TH1 proof: the invitee has no early abort to prove.
        val inviter = PairingHandshake.finish(
            responded,
            PairingHandshake.complete(sent, bob, start, responded.response)
                .value().first
        ).value()
        assertFalse(inviter.isPartnerAbortProof(PairAbortReason.Expired, early))
    }

    @Test
    fun `invitations are refused when expired, minted too far ahead or made by this phone`() {
        val alice = identity(1)
        val bob = identity(2)
        val text = nook.core.protocol.pairing.InvitationCodec.let { it.toText(it.encode(invitation(alice))) }
        assertTrue(Invitations.parse(text, bob, now) is Outcome.Success)
        assertEquals(
            ErrorCode.SIGNALING_INVITATION_EXPIRED,
            Invitations.parse(text, bob, now + Invitations.LIFETIME_MILLIS).code()
        )
        assertEquals(
            ErrorCode.SIGNALING_INVITATION_INVALID,
            Invitations.parse(text, bob, now - Invitations.SKEW_ALLOWANCE_MILLIS - 1).code(),
        )
        assertEquals(ErrorCode.SIGNALING_INVITATION_SELF, Invitations.parse(text, alice, now).code())
    }

    @Test
    fun `the commitment binds the nonce`() {
        val nonce = ByteArray(32) { it.toByte() }
        val commitment = PairingKeySchedule.commitment(nonce)
        assertTrue(PairingKeySchedule.opens(commitment, nonce))
        assertFalse(PairingKeySchedule.opens(commitment, nonce.copyOf().also { it[0] = 1 }))
        assertFalse(PairingKeySchedule.opens(commitment, ByteArray(31)))
    }

    /**
     * Known answers from tools/vectors/pairing_m3.py, an independent Python implementation of PROTOCOL.md section
     * 2.8.1, run on the inputs this test prints (test-only keys from the seeded fixtures).
     */
    @Test
    fun `transcripts, tokens, relationship secret and safety words match the independent implementation`() {
        val alice = identity(2026)
        val bob = identity(2027)
        val sent = invitation(alice, secretByte = 0)
        val start = PairingHandshake.start(bob, SeededRandomSource(7)).value()
        val responded = PairingHandshake.respond(sent, alice, start.init, SeededRandomSource(8)).value()
        val (confirm, invitee) = PairingHandshake.complete(sent, bob, start, responded.response).value()
        val inviter = PairingHandshake.finish(responded, confirm).value()
        val values = linkedMapOf(
            "expiry" to sent.expiryMillis.toString(),
            "pairing_secret" to sent.pairingSecret().hex(),
            "inviter_sign_seed" to alice.signing.seed.read { it.hex() },
            "inviter_agree_priv" to alice.agreement.privateKey.read { it.hex() },
            "invitee_sign_seed" to bob.signing.seed.read { it.hex() },
            "invitee_agree_priv" to bob.agreement.privateKey.read { it.hex() },
            "invitee_ephemeral_priv" to start.ephemeral.privateKey.read { it.hex() },
            "invitee_nonce" to start.nonce.read { it.hex() },
            "inviter_ephemeral_pub" to responded.response.ephemeralPublicKey.toByteArray().hex(),
            "inviter_nonce" to responded.response.nonce.toByteArray().hex(),
            "inviter_signature" to responded.response.signature.toByteArray().hex(),
            "inviter_confirmation" to responded.response.confirmation.toByteArray().hex(),
            "invitee_signature" to confirm.signature.toByteArray().hex(),
            "invitee_confirmation" to confirm.confirmation.toByteArray().hex(),
            "th1" to responded.transcript1.hex(),
            "th2" to inviter.transcript2.hex(),
            "verified_inviter" to inviter.ownVerifiedToken().value().hex(),
            "verified_invitee" to invitee.ownVerifiedToken().value().hex(),
            "relationship" to inviter.relationshipSecret().value().read { it.hex() },
            "abort_inviter" to inviter.ownAbortProof(PairAbortReason.Cancelled).value().hex(),
            "abort_invitee" to invitee.ownAbortProof(PairAbortReason.SasMismatch).value().hex(),
            "abort_inviter_early" to responded.ownAbortProof(PairAbortReason.Expired).value().hex(),
            "sas" to inviter.safetyWords.words.joinToString(" "),
        )
        values.forEach { (key, value) -> println("$key=$value") }
        assertEquals(TH2, values["th2"])
        assertEquals(VERIFIED_INVITER, values["verified_inviter"])
        assertEquals(VERIFIED_INVITEE, values["verified_invitee"])
        assertEquals(RELATIONSHIP, values["relationship"])
        assertEquals(ABORT_INVITER, values["abort_inviter"])
        assertEquals(ABORT_INVITEE, values["abort_invitee"])
        assertEquals(ABORT_INVITER_EARLY, values["abort_inviter_early"])
        assertEquals(SAS, values["sas"])
        val encoded = nook.core.protocol.pairing.InvitationCodec.encode(sent)
        assertEquals(INVITATION_TEXT, nook.core.protocol.pairing.InvitationCodec.toText(encoded))
        // The same handshake from a restore code: its own TH1 label (ADR-072 amendment item 14).
        val restoreStart = PairingHandshake.start(bob, SeededRandomSource(7)).value()
        val restoreCode = invitation(alice, secretByte = 0, restore = true)
        val restored = PairingHandshake.respond(restoreCode, alice, restoreStart.init, SeededRandomSource(8)).value()
        assertEquals(RESTORE_TH1, restored.transcript1.hex())
    }

    private fun flip(bytes: WireBytes): WireBytes =
        WireBytes.of(bytes.toByteArray().also { it[0] = (it[0].toInt() xor 1).toByte() })

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private companion object {
        const val TRIALS = 64
        const val TH2 = "0796f3779bb05b127f651d78ae57dc4eaee825671a89e111275de1a8905ffef3"
        const val RESTORE_TH1 = "6c367158cf7dd47a2ba8b13e676179df420893d680992fcfb2a4a9c93efba1e7"
        const val VERIFIED_INVITER = "6498dbf612406129e09e7c1ba7d00f1f3da42a3ded9e03a3954bc231fbde2a2b"
        const val VERIFIED_INVITEE = "4ea38f1f5b81f78f203b4ebe064b967aeb50e6a4d4fef54a51ee678de53e7cb1"
        const val RELATIONSHIP = "1b990e390f6b22b0aebb52550e74e2b65d037f564b39e0413339807c8d4696a4"
        const val ABORT_INVITER = "83a6fd03cfde7aff6ac017c42af792ad3c12cb7960231c0763076cefbc69e34e"
        const val ABORT_INVITEE = "bd764056628b4b0ed348da8870322e7092c78060e34a4b3f8939fada96d81014"
        const val ABORT_INVITER_EARLY = "b3aa0117ab124b48b93b32d59fb2cdf730df9ef33636645d5df548fe91e79bd3"
        const val SAS = "sunset canoe yogurt rainbow"
        const val INVITATION_TEXT = "NOOK1:" +
            "AEAQAAABTN4YSTKAECI2XV3P6YZ6DZARBTNSO5WMWKEYTRHAZM3OLHSEGBSEXWGFFCUEHIPYRICLASXN7NDJEXC" +
            "LRJPSJ5Q4627A2MHJ3GIPSDMLEDZ22WIAAEBAGBAFAYDQQCIKBMGA2DQPCAIREEYUCULBOGAZDINRYHI6D4AAPIZU3NLQ"
    }
}
