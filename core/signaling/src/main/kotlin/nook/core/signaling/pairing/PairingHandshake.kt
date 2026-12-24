package nook.core.signaling.pairing

import nook.core.common.error.ErrorCode
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.ConstantTime
import nook.core.crypto.SecretBytes
import nook.core.crypto.identity.IdentityFingerprint
import nook.core.crypto.identity.LocalIdentityKeys
import nook.core.crypto.pairing.PairingKeySchedule
import nook.core.crypto.pairing.PairingToken
import nook.core.crypto.pairing.SafetyWords
import nook.core.crypto.pairing.TranscriptInputs
import nook.core.crypto.primitive.Ed25519
import nook.core.crypto.primitive.X25519
import nook.core.protocol.WireBytes
import nook.core.protocol.pairing.Invitation
import nook.core.protocol.pairing.PairAbortReason
import nook.core.protocol.pairing.PairingMessage
import nook.core.signaling.PairingRole
import java.io.Closeable

/** The invitee's opening move: its ephemeral key and committed nonce, and the PairInit that carries them. */
class InviteeStart(val ephemeral: X25519.KeyPair, val nonce: SecretBytes, val init: PairingMessage.PairInit) :
    Closeable {
    override fun close() {
        ephemeral.close()
        nonce.close()
    }

    override fun toString(): String = "InviteeStart(redacted)"
}

/** The inviter after answering the first acceptable PairInit; waits for PairConfirm (ADR-043 item 8). */
class InviterResponded(
    val init: PairingMessage.PairInit,
    val response: PairingMessage.PairResponse,
    transcript1: ByteArray,
    val handshakeSecret: SecretBytes,
) : Closeable {
    private val th1 = transcript1.copyOf()
    val transcript1: ByteArray get() = th1.copyOf()

    /**
     * Proof for an abort sent before the PairConfirm arrived (ADR-047 item 2): K(abort/inviter, TH1 ‖ reason). The
     * invitee may already be comparing; this lets it tell the inviter's abort from a forgery.
     */
    fun ownAbortProof(reason: PairAbortReason): Outcome<ByteArray> =
        PairingKeySchedule.token(handshakeSecret, PairingToken.AbortInviter, abortInput(th1, reason))

    override fun close() = handshakeSecret.close()

    override fun toString(): String = "InviterResponded(redacted)"
}

/** The abort proof's transcript input: the transcript, then the reason byte, so a proof is bound to its reason. */
internal fun abortInput(transcript: ByteArray, reason: PairAbortReason): ByteArray =
    transcript + byteArrayOf(reason.id.toByte())

/**
 * A completed handshake on either side: the partner's identity, the final transcript and the handshake secret, from
 * which the verified tokens and the relationship secret derive. [safetyWords] is what both phones show.
 */
class HandshakeResult(
    val role: PairingRole,
    partnerSigningKey: ByteArray,
    partnerAgreementKey: ByteArray,
    transcript1: ByteArray,
    transcript2: ByteArray,
    val handshakeSecret: SecretBytes,
) : Closeable {
    private val signing = partnerSigningKey.copyOf()
    private val agreement = partnerAgreementKey.copyOf()
    private val th1 = transcript1.copyOf()
    private val th2 = transcript2.copyOf()

    val partnerSigningKey: ByteArray get() = signing.copyOf()
    val partnerAgreementKey: ByteArray get() = agreement.copyOf()
    val transcript1: ByteArray get() = th1.copyOf()
    val transcript2: ByteArray get() = th2.copyOf()
    val partnerFingerprint: IdentityFingerprint get() = IdentityFingerprint.of(signing, agreement)
    val safetyWords: SafetyWords get() = PairingKeySchedule.safetyWords(th2)

    /** The token this phone sends once its person tapped "It matches". */
    fun ownVerifiedToken(): Outcome<ByteArray> = PairingKeySchedule.token(handshakeSecret, ownToken(), th2)

    /** Constant time. */
    fun isPartnerVerifiedToken(token: ByteArray): Boolean =
        PairingKeySchedule.tokenMatches(handshakeSecret, partnerToken(), th2, token)

    fun relationshipSecret(): Outcome<SecretBytes> = PairingKeySchedule.relationshipSecret(handshakeSecret, th2)

    /** Proof carried by this phone's PairAbort during the comparison: K(abort/role, TH2 ‖ reason) (ADR-047 item 2). */
    fun ownAbortProof(reason: PairAbortReason): Outcome<ByteArray> =
        PairingKeySchedule.token(handshakeSecret, abortToken(role), abortInput(th2, reason))

    /**
     * Constant time: true only for an abort with this [reason] sent by the partner of this handshake. With
     * [acceptEarly] an invitee also accepts the inviter's early proof over TH1, sent before the inviter had the
     * PairConfirm. A lingering phone passes false: its partner was already past that point (re-review 3, L-2).
     */
    fun isPartnerAbortProof(reason: PairAbortReason, proof: ByteArray, acceptEarly: Boolean = true): Boolean {
        val sender = abortToken(role.other)
        if (PairingKeySchedule.tokenMatches(handshakeSecret, sender, abortInput(th2, reason), proof)) return true
        return acceptEarly && role == PairingRole.Invitee &&
            PairingKeySchedule.tokenMatches(handshakeSecret, sender, abortInput(th1, reason), proof)
    }

    override fun close() = handshakeSecret.close()

    override fun toString(): String = "HandshakeResult(redacted)"

    private fun ownToken() =
        if (role == PairingRole.Inviter) PairingToken.VerifiedInviter else PairingToken.VerifiedInvitee

    private fun partnerToken() =
        if (role == PairingRole.Inviter) PairingToken.VerifiedInvitee else PairingToken.VerifiedInviter

    private fun abortToken(sender: PairingRole) =
        if (sender == PairingRole.Inviter) PairingToken.AbortInviter else PairingToken.AbortInvitee
}

/**
 * The pairing handshake (PROTOCOL.md section 2.8.1, ADR-043) as pure functions over the message bodies: no I/O, no
 * clock, no storage. The coordinator in feature:pairing drives them, persists the states between steps and decides
 * policy (revoked identities, single use, timeouts). Each step is O(1).
 *
 * Every check fails closed with CRYPTO_HANDSHAKE_FAILED, except a PairInit carrying this phone's own identity, which
 * is SIGNALING_INVITATION_SELF. Secrets created inside a failing step are zeroed before returning.
 */
object PairingHandshake {
    private const val FIELD = PairingKeySchedule.FIELD_SIZE

    /** Invitee: a fresh ephemeral key and nonce, and the PairInit committing to the nonce. */
    fun start(identity: LocalIdentityKeys, random: SecureRandomSource): Outcome<InviteeStart> {
        val ephemeral = X25519.generate(random).orReturn { return it }
        val nonce = SecretBytes.random(FIELD, random)
        val commitment = nonce.read { PairingKeySchedule.commitment(it) }
        val init = PairingMessage.PairInit(
            signingPublicKey = WireBytes.of(identity.signing.publicKey),
            agreementPublicKey = WireBytes.of(identity.agreement.publicKey),
            ephemeralPublicKey = WireBytes.of(ephemeral.publicKey),
            commitment = WireBytes.of(commitment),
        )
        return Outcome.Success(InviteeStart(ephemeral, nonce, init))
    }

    /**
     * Inviter: answers [init] for [invitation] (its own). Refuses its own identity; checks key sizes; derives TH1 and
     * the handshake secret; signs TH1 and adds the key confirmation.
     */
    // Each failure path zeroes what it created before returning.
    @Suppress("ReturnCount")
    fun respond(
        invitation: Invitation,
        identity: LocalIdentityKeys,
        init: PairingMessage.PairInit,
        random: SecureRandomSource,
    ): Outcome<InviterResponded> {
        val inviteeSigning = init.signingPublicKey.toByteArray()
        val inviteeAgreement = init.agreementPublicKey.toByteArray()
        if (ConstantTime.equals(inviteeSigning, identity.signing.publicKey) ||
            ConstantTime.equals(inviteeAgreement, identity.agreement.publicKey)
        ) {
            return failure(ErrorCode.SIGNALING_INVITATION_SELF)
        }
        // PROTOCOL.md 2.8.1: the signing key must decode, or the pairing could only fail later, after commitment.
        if (!Ed25519.isValidPublicKey(inviteeSigning)) return failure(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL)
        val ephemeral = X25519.generate(random).orReturn { return it }
        val nonce = random.nextBytes(FIELD)
        try {
            val th1 = PairingKeySchedule.transcript1(
                inputs(invitation, init, inviterEphemeral = ephemeral.publicKey, inviterNonce = nonce),
            )
            val hs = handshakeSecret(
                invitation,
                ephemeral.privateKey,
                init.ephemeralPublicKey.toByteArray(),
                identity.agreement.privateKey,
                inviteeAgreement,
                th1,
            ).orReturn { return it }
            val signature = PairingKeySchedule.signInviter(identity.signing.seed, th1).orReturn {
                hs.close()
                return it
            }
            val confirmation = PairingKeySchedule.token(hs, PairingToken.ConfirmInviter, th1).orReturn {
                hs.close()
                return it
            }
            val response = PairingMessage.PairResponse(
                ephemeralPublicKey = WireBytes.of(ephemeral.publicKey),
                nonce = WireBytes.of(nonce),
                signature = WireBytes.of(signature),
                confirmation = WireBytes.of(confirmation),
            )
            confirmation.fill(0)
            return Outcome.Success(InviterResponded(init, response, th1, hs))
        } finally {
            ephemeral.close()
        }
    }

    /**
     * Invitee: checks the inviter's signature (under the invitation's key) and key confirmation over TH1, then reveals
     * the nonce in PairConfirm with its own signature and confirmation over TH2.
     */
    @Suppress("ReturnCount")
    fun complete(
        invitation: Invitation,
        identity: LocalIdentityKeys,
        start: InviteeStart,
        response: PairingMessage.PairResponse,
    ): Outcome<Pair<PairingMessage.PairConfirm, HandshakeResult>> {
        val nonce = start.nonce.read { it.copyOf() }
        try {
            val th1 = PairingKeySchedule.transcript1(
                inputs(
                    invitation,
                    start.init,
                    inviterEphemeral = response.ephemeralPublicKey.toByteArray(),
                    inviterNonce = response.nonce.toByteArray(),
                ),
            )
            val inviterSigning = invitation.inviterSigningKey.toByteArray()
            if (!PairingKeySchedule.verifyInviter(inviterSigning, th1, response.signature.toByteArray())) {
                return failure(ErrorCode.CRYPTO_HANDSHAKE_FAILED)
            }
            val hs = handshakeSecret(
                invitation,
                start.ephemeral.privateKey,
                response.ephemeralPublicKey.toByteArray(),
                identity.agreement.privateKey,
                invitation.inviterAgreementKey.toByteArray(),
                th1,
            ).orReturn { return it }
            val confirmed = PairingKeySchedule.tokenMatches(
                hs,
                PairingToken.ConfirmInviter,
                th1,
                response.confirmation.toByteArray()
            )
            if (!confirmed) {
                hs.close()
                return failure(ErrorCode.CRYPTO_HANDSHAKE_FAILED)
            }
            val th2 = PairingKeySchedule.transcript2(th1, nonce)
            val signature = PairingKeySchedule.signInvitee(identity.signing.seed, th2).orReturn {
                hs.close()
                return it
            }
            val confirmation = PairingKeySchedule.token(hs, PairingToken.ConfirmInvitee, th2).orReturn {
                hs.close()
                return it
            }
            val confirm = PairingMessage.PairConfirm(
                nonce = WireBytes.of(nonce),
                signature = WireBytes.of(signature),
                confirmation = WireBytes.of(confirmation),
            )
            confirmation.fill(0)
            val result = HandshakeResult(
                PairingRole.Invitee,
                inviterSigning,
                invitation.inviterAgreementKey.toByteArray(),
                th1,
                th2,
                hs,
            )
            return Outcome.Success(confirm to result)
        } finally {
            nonce.fill(0)
        }
    }

    /**
     * Inviter: the revealed nonce must open the commitment, then the invitee's signature (under PairInit's key) and
     * key confirmation over TH2 must verify. On success the handshake secret moves into the result.
     */
    fun finish(state: InviterResponded, confirm: PairingMessage.PairConfirm): Outcome<HandshakeResult> {
        val nonce = confirm.nonce.toByteArray()
        try {
            if (!PairingKeySchedule.opens(state.init.commitment.toByteArray(), nonce)) {
                return failure(ErrorCode.CRYPTO_HANDSHAKE_FAILED)
            }
            val th2 = PairingKeySchedule.transcript2(state.transcript1, nonce)
            val inviteeSigning = state.init.signingPublicKey.toByteArray()
            val valid = PairingKeySchedule.verifyInvitee(inviteeSigning, th2, confirm.signature.toByteArray()) &&
                PairingKeySchedule.tokenMatches(
                    state.handshakeSecret,
                    PairingToken.ConfirmInvitee,
                    th2,
                    confirm.confirmation.toByteArray(),
                )
            if (!valid) return failure(ErrorCode.CRYPTO_HANDSHAKE_FAILED)
            val secret = state.handshakeSecret.copy()
            return Outcome.Success(
                HandshakeResult(
                    PairingRole.Inviter,
                    inviteeSigning,
                    state.init.agreementPublicKey.toByteArray(),
                    state.transcript1,
                    th2,
                    secret,
                ),
            )
        } finally {
            nonce.fill(0)
        }
    }

    private fun inputs(
        invitation: Invitation,
        init: PairingMessage.PairInit,
        inviterEphemeral: ByteArray,
        inviterNonce: ByteArray,
    ) = TranscriptInputs(
        major = invitation.major,
        minor = invitation.minor,
        invitationExpiryMillis = invitation.expiryMillis,
        inviterSigningKey = invitation.inviterSigningKey.toByteArray(),
        inviterAgreementKey = invitation.inviterAgreementKey.toByteArray(),
        inviteeSigningKey = init.signingPublicKey.toByteArray(),
        inviteeAgreementKey = init.agreementPublicKey.toByteArray(),
        inviteeEphemeralKey = init.ephemeralPublicKey.toByteArray(),
        commitment = init.commitment.toByteArray(),
        inviterEphemeralKey = inviterEphemeral,
        inviterNonce = inviterNonce,
        restore = invitation.restore,
    )

    /** Any DH failure (a low-order or malformed peer key) is a failed handshake, never a crash. */
    private fun handshakeSecret(
        invitation: Invitation,
        ephemeralPrivate: SecretBytes,
        peerEphemeral: ByteArray,
        agreementPrivate: SecretBytes,
        peerAgreement: ByteArray,
        th1: ByteArray,
    ): Outcome<SecretBytes> = SecretBytes.adopt(invitation.pairingSecret()).use { pairingSecret ->
        when (
            val hs = PairingKeySchedule.handshakeSecret(
                ephemeralPrivate,
                peerEphemeral,
                agreementPrivate,
                peerAgreement,
                pairingSecret,
                th1,
            )
        ) {
            is Outcome.Success -> hs
            is Outcome.Failure -> if (hs.error.code == ErrorCode.CRYPTO_INVALID_KEY_MATERIAL) {
                failure(ErrorCode.CRYPTO_HANDSHAKE_FAILED)
            } else {
                hs
            }
        }
    }

    private inline fun <T> Outcome<T>.orReturn(onFailure: (Outcome.Failure) -> Nothing): T = when (this) {
        is Outcome.Success -> value
        is Outcome.Failure -> onFailure(this)
    }
}
