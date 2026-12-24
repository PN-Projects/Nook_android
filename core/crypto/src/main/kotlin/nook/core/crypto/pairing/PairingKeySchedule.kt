package nook.core.crypto.pairing

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.ConstantTime
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.primitive.Ed25519
import nook.core.crypto.primitive.Hkdf
import nook.core.crypto.primitive.Sha256
import nook.core.crypto.primitive.X25519

/** The safety words both phones show (ADR-043 item 6). Public by design: they are read aloud. */
class SafetyWords internal constructor(private val indices: IntArray) {
    val words: List<String> get() = indices.map { SasWords.all[it] }

    override fun equals(other: Any?): Boolean = other is SafetyWords && other.indices.contentEquals(indices)

    override fun hashCode(): Int = indices.contentHashCode()

    /** Not secret, but kept out of logs anyway: a log line has no reason to carry them. */
    override fun toString(): String = "SafetyWords(redacted)"

    companion object {
        const val WORD_COUNT = 4
    }
}

/**
 * Every value field of the first transcript, TH1 (PROTOCOL.md section 2.8.1). All keys and nonces are 32 bytes, so
 * the concatenation is unambiguous.
 */
// One parameter per transcript field: grouping them would hide the order the transcript fixes.
@Suppress("LongParameterList")
class TranscriptInputs(
    val major: Int,
    val minor: Int,
    val invitationExpiryMillis: Long,
    val inviterSigningKey: ByteArray,
    val inviterAgreementKey: ByteArray,
    val inviteeSigningKey: ByteArray,
    val inviteeAgreementKey: ByteArray,
    val inviteeEphemeralKey: ByteArray,
    val commitment: ByteArray,
    val inviterEphemeralKey: ByteArray,
    val inviterNonce: ByteArray,
    /**
     * The invitation was a restore code (ADR-072 amendment item 14). The code's kind is only checksummed, not keyed, so
     * it is bound here: phones that disagree about it derive different transcripts, and key confirmation fails before
     * any safety words are shown.
     */
    val restore: Boolean = false,
) {
    init {
        require(major in 0..BYTE_MAX && minor in 0..BYTE_MAX) { "Invariant: version bytes" }
        val fields = listOf(
            inviterSigningKey,
            inviterAgreementKey,
            inviteeSigningKey,
            inviteeAgreementKey,
            inviteeEphemeralKey,
            commitment,
            inviterEphemeralKey,
            inviterNonce,
        )
        require(fields.all { it.size == PairingKeySchedule.FIELD_SIZE }) { "Invariant: transcript field sizes" }
    }

    override fun toString(): String = "TranscriptInputs(redacted)"

    private companion object {
        const val BYTE_MAX = 0xFF
    }
}

/** The tokens derived from the handshake secret (PROTOCOL.md section 2.8.1). */
enum class PairingToken(val label: DomainLabel) {
    ConfirmInviter(DomainLabel.PairConfirmInviter),
    ConfirmInvitee(DomainLabel.PairConfirmInvitee),
    VerifiedInviter(DomainLabel.PairVerifiedInviter),
    VerifiedInvitee(DomainLabel.PairVerifiedInvitee),
    AbortInviter(DomainLabel.PairAbortInviter),
    AbortInvitee(DomainLabel.PairAbortInvitee),
}

/**
 * The pairing handshake's computations (ADR-043, PROTOCOL.md section 2.8.1): commitment, transcripts, the handshake
 * secret, key confirmations, verified tokens, the relationship secret, signatures and the SAS. Pure functions; the
 * message flow and its checks are in core:signaling. Every operation is O(1) (fixed-size inputs).
 */
object PairingKeySchedule {
    const val FIELD_SIZE = 32
    const val TOKEN_SIZE = 32
    private const val BYTE_BITS = 8
    private const val BYTE_MASK = 0xFFL

    /** SHA-256(L(commit, nonce)): binds the invitee to its nonce before it sees the inviter's (ADR-043 item 1). */
    fun commitment(inviteeNonce: ByteArray): ByteArray {
        require(inviteeNonce.size == FIELD_SIZE) { "Invariant: nonce size" }
        return Sha256.digest(DomainLabel.PairCommit.associatedData(inviteeNonce))
    }

    /** Constant-time check that [inviteeNonce] opens [commitment]. */
    fun opens(commitment: ByteArray, inviteeNonce: ByteArray): Boolean =
        inviteeNonce.size == FIELD_SIZE && ConstantTime.equals(commitment(inviteeNonce), commitment)

    fun transcript1(inputs: TranscriptInputs): ByteArray {
        val body = ByteArray(2 + Long.SIZE_BYTES + FIELD_SIZE * FIELD_COUNT)
        body[0] = inputs.major.toByte()
        body[1] = inputs.minor.toByte()
        for (i in 0 until Long.SIZE_BYTES) {
            body[2 + i] = ((inputs.invitationExpiryMillis ushr ((Long.SIZE_BYTES - 1 - i) * BYTE_BITS)) and BYTE_MASK)
                .toByte()
        }
        var offset = 2 + Long.SIZE_BYTES
        listOf(
            inputs.inviterSigningKey,
            inputs.inviterAgreementKey,
            inputs.inviteeSigningKey,
            inputs.inviteeAgreementKey,
            inputs.inviteeEphemeralKey,
            inputs.commitment,
            inputs.inviterEphemeralKey,
            inputs.inviterNonce,
        ).forEach { field ->
            field.copyInto(body, offset)
            offset += FIELD_SIZE
        }
        val label = if (inputs.restore) DomainLabel.PairRestoreTranscript else DomainLabel.PairTranscript
        return Sha256.digest(label.associatedData(body))
    }

    fun transcript2(transcript1: ByteArray, inviteeNonce: ByteArray): ByteArray {
        require(transcript1.size == FIELD_SIZE && inviteeNonce.size == FIELD_SIZE) { "Invariant: transcript sizes" }
        return Sha256.digest(DomainLabel.PairTranscriptFinal.associatedData(transcript1 + inviteeNonce))
    }

    /**
     * hs = HKDF(DH(ephemeral, ephemeral) ‖ DH(agreement, agreement) ‖ pairing secret, salt = TH1). Both sides compute
     * the same two shared secrets from their own private halves. X25519 rejects low-order points and all-zero
     * results, so a malicious peer cannot force a known secret. Every intermediate is zeroed.
     */
    fun handshakeSecret(
        ephemeralPrivate: SecretBytes,
        peerEphemeralPublic: ByteArray,
        agreementPrivate: SecretBytes,
        peerAgreementPublic: ByteArray,
        pairingSecret: SecretBytes,
        transcript1: ByteArray,
    ): Outcome<SecretBytes> {
        val ee = X25519.agree(ephemeralPrivate, peerEphemeralPublic).orReturn { return it }
        val ss = X25519.agree(agreementPrivate, peerAgreementPublic).orReturn {
            ee.close()
            return it
        }
        val ikm = ByteArray(ee.size + ss.size + pairingSecret.size)
        try {
            ee.read { it.copyInto(ikm, 0) }
            ss.read { it.copyInto(ikm, ee.size) }
            val secretCopied = pairingSecret.readIfOpen { it.copyInto(ikm, ee.size + ss.size) }
            if (secretCopied == null) return failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
            return SecretBytes.adopt(ikm.copyOf()).use { material ->
                Hkdf.sha256(material, transcript1, DomainLabel.PairHandshake.associatedData(), FIELD_SIZE)
            }
        } finally {
            ikm.fill(0)
            ee.close()
            ss.close()
        }
    }

    /** K(label, transcript) = HKDF(hs, empty salt, L(label, transcript)), 32 bytes. */
    fun token(handshakeSecret: SecretBytes, token: PairingToken, transcript: ByteArray): Outcome<ByteArray> =
        derive(handshakeSecret, token.label, transcript).flatMapSecret { secret -> secret.read { it.copyOf() } }

    /** Constant-time comparison of a received token with the expected one; a derivation failure is a mismatch. */
    fun tokenMatches(
        handshakeSecret: SecretBytes,
        token: PairingToken,
        transcript: ByteArray,
        received: ByteArray,
    ): Boolean {
        val expected = (token(handshakeSecret, token, transcript) as? Outcome.Success)?.value ?: return false
        return try {
            ConstantTime.equals(expected, received)
        } finally {
            expected.fill(0)
        }
    }

    /** The long-term relationship secret both phones keep, wrapped, after pairing (DATA_MODEL.md, Partner). */
    fun relationshipSecret(handshakeSecret: SecretBytes, transcript2: ByteArray): Outcome<SecretBytes> =
        derive(handshakeSecret, DomainLabel.PairRelationship, transcript2)

    fun signInviter(signingSeed: SecretBytes, transcript1: ByteArray): Outcome<ByteArray> =
        Ed25519.sign(signingSeed, DomainLabel.PairSignInviter.associatedData(transcript1))

    fun verifyInviter(signingPublicKey: ByteArray, transcript1: ByteArray, signature: ByteArray): Boolean =
        Ed25519.verify(signingPublicKey, DomainLabel.PairSignInviter.associatedData(transcript1), signature).isSuccess

    fun signInvitee(signingSeed: SecretBytes, transcript2: ByteArray): Outcome<ByteArray> =
        Ed25519.sign(signingSeed, DomainLabel.PairSignInvitee.associatedData(transcript2))

    fun verifyInvitee(signingPublicKey: ByteArray, transcript2: ByteArray, signature: ByteArray): Boolean =
        Ed25519.verify(signingPublicKey, DomainLabel.PairSignInvitee.associatedData(transcript2), signature).isSuccess

    /** Bytes 0 to 3 of SHA-256(L(sas, TH2)), one word each, in order. */
    fun safetyWords(transcript2: ByteArray): SafetyWords {
        require(transcript2.size == FIELD_SIZE) { "Invariant: transcript size" }
        val digest = Sha256.digest(DomainLabel.PairSas.associatedData(transcript2))
        return SafetyWords(IntArray(SafetyWords.WORD_COUNT) { digest[it].toInt() and BYTE_MASK.toInt() })
    }

    private const val FIELD_COUNT = 8

    private fun derive(handshakeSecret: SecretBytes, label: DomainLabel, transcript: ByteArray): Outcome<SecretBytes> =
        Hkdf.sha256(handshakeSecret, ByteArray(0), label.associatedData(transcript), TOKEN_SIZE)

    private inline fun <T> Outcome<SecretBytes>.flatMapSecret(block: (SecretBytes) -> T): Outcome<T> = when (this) {
        is Outcome.Failure -> this
        is Outcome.Success -> value.use { Outcome.Success(block(it)) }
    }

    private inline fun <T> Outcome<T>.orReturn(onFailure: (Outcome.Failure) -> Nothing): T = when (this) {
        is Outcome.Success -> value
        is Outcome.Failure -> onFailure(this)
    }
}
