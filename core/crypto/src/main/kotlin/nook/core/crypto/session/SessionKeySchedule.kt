package nook.core.crypto.session

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.primitive.Ed25519
import nook.core.crypto.primitive.Hkdf
import nook.core.crypto.primitive.Sha256
import nook.core.crypto.primitive.X25519
import java.io.Closeable

/** Which side of the application handshake this phone plays: the WebRTC offerer is always the initiator. */
enum class SessionRole { Initiator, Responder }

/**
 * Every field of the session transcript TH (PROTOCOL.md section 3.1). The session nonce is 16 bytes (the signaling
 * session nonce, PROTOCOL.md section 2.6) and every other field 32, all fixed, so their concatenation is
 * unambiguous. The DTLS fingerprints bind the application session to the transport the signed
 * signaling negotiated; the session nonce binds it to that signaling exchange.
 */
// One parameter per transcript field: grouping them would hide the order the transcript fixes.
@Suppress("LongParameterList")
class SessionTranscriptInputs(
    val major: Int,
    val minor: Int,
    val sessionNonce: ByteArray,
    val initiatorDtlsFingerprint: ByteArray,
    val responderDtlsFingerprint: ByteArray,
    val initiatorSigningKey: ByteArray,
    val initiatorAgreementKey: ByteArray,
    val responderSigningKey: ByteArray,
    val responderAgreementKey: ByteArray,
    val initiatorEphemeralKey: ByteArray,
    val initiatorNonce: ByteArray,
    val responderEphemeralKey: ByteArray,
    val responderNonce: ByteArray,
) {
    internal val fields: List<ByteArray> = listOf(
        sessionNonce,
        initiatorDtlsFingerprint,
        responderDtlsFingerprint,
        initiatorSigningKey,
        initiatorAgreementKey,
        responderSigningKey,
        responderAgreementKey,
        initiatorEphemeralKey,
        initiatorNonce,
        responderEphemeralKey,
        responderNonce,
    )

    init {
        require(major in 0..SessionKeySchedule.BYTE_MAX && minor in 0..SessionKeySchedule.BYTE_MAX) {
            "Invariant: version bytes"
        }
        require(
            sessionNonce.size == SessionKeySchedule.SESSION_NONCE_SIZE &&
                fields.drop(1).all { it.size == SessionKeySchedule.FIELD_SIZE },
        ) { "Invariant: transcript field sizes" }
    }

    override fun toString(): String = "SessionTranscriptInputs(redacted)"
}

/** The two directional keys of one session. Closing zeroes both. */
class SessionKeys internal constructor(
    val initiatorToResponder: SecretBytes,
    val responderToInitiator: SecretBytes,
) : Closeable {
    fun sending(role: SessionRole): SecretBytes =
        if (role == SessionRole.Initiator) initiatorToResponder else responderToInitiator

    fun receiving(role: SessionRole): SecretBytes =
        if (role == SessionRole.Initiator) responderToInitiator else initiatorToResponder

    override fun close() {
        initiatorToResponder.close()
        responderToInitiator.close()
    }

    override fun toString(): String = "SessionKeys(redacted)"
}

/**
 * The application session handshake's computations (PROTOCOL.md section 3.1, ADR-060): transcripts, signatures,
 * the master secret and the directional and per-channel keys. A signed Diffie-Hellman handshake (SIGMA-style) that
 * also mixes static-ephemeral agreements and the relationship secret from pairing, so a session needs the pinned
 * identity keys and the pairing relationship, and a later compromise of long-term keys does not reveal it (the
 * ephemeral-ephemeral agreement gives forward secrecy). Pure functions; every operation is O(1).
 */
object SessionKeySchedule {
    const val FIELD_SIZE = 32
    const val SESSION_NONCE_SIZE = 16
    internal const val BYTE_MAX = 0xFF
    const val KEY_SIZE = 32
    const val SIGNATURE_SIZE = 64

    /** TH = SHA-256(L(session/transcript, major ‖ minor ‖ fields)). */
    fun transcript(inputs: SessionTranscriptInputs): ByteArray {
        val body = ByteArray(2 + inputs.fields.sumOf { it.size })
        body[0] = inputs.major.toByte()
        body[1] = inputs.minor.toByte()
        var offset = 2
        inputs.fields.forEach { field ->
            field.copyInto(body, offset)
            offset += field.size
        }
        return Sha256.digest(DomainLabel.SessionTranscript.associatedData(body))
    }

    /**
     * TH2 = SHA-256(L(session/transcript-final, TH ‖ responder signature ‖ responder major ‖ responder minor)). The
     * initiator signs over the reply, including the responder's version, which TH (built before the responder
     * speaks) cannot hold; the session keys derive from TH2, so a changed version also breaks key confirmation.
     */
    fun transcriptFinal(
        transcript: ByteArray,
        responderSignature: ByteArray,
        responderMajor: Int,
        responderMinor: Int,
    ): ByteArray {
        require(transcript.size == FIELD_SIZE && responderSignature.size == SIGNATURE_SIZE) {
            "Invariant: transcript sizes"
        }
        require(responderMajor in 0..BYTE_MAX && responderMinor in 0..BYTE_MAX) { "Invariant: version bytes" }
        val version = byteArrayOf(responderMajor.toByte(), responderMinor.toByte())
        return Sha256.digest(
            DomainLabel.SessionTranscriptFinal.associatedData(transcript + responderSignature + version),
        )
    }

    fun signResponder(signingSeed: SecretBytes, transcript: ByteArray): Outcome<ByteArray> =
        Ed25519.sign(signingSeed, DomainLabel.SessionSignResponder.associatedData(transcript))

    fun verifyResponder(signingPublicKey: ByteArray, transcript: ByteArray, signature: ByteArray): Boolean =
        Ed25519.verify(signingPublicKey, DomainLabel.SessionSignResponder.associatedData(transcript), signature)
            .isSuccess

    fun signInitiator(signingSeed: SecretBytes, transcriptFinal: ByteArray): Outcome<ByteArray> =
        Ed25519.sign(signingSeed, DomainLabel.SessionSignInitiator.associatedData(transcriptFinal))

    fun verifyInitiator(signingPublicKey: ByteArray, transcriptFinal: ByteArray, signature: ByteArray): Boolean =
        Ed25519.verify(signingPublicKey, DomainLabel.SessionSignInitiator.associatedData(transcriptFinal), signature)
            .isSuccess

    /**
     * ms = HKDF(DH(e_i, e_r) ‖ DH(e_i, S_r) ‖ DH(S_i, e_r) ‖ relationship secret, salt = TH). Both sides compute the
     * same three agreements in the same order from their own private halves ([role] picks which half is whose).
     * X25519 rejects low-order points, so a peer cannot force a known secret. Every intermediate is zeroed.
     */
    // The four inputs are the handshake's four secrets; bundling them would only rename the same list.
    @Suppress("LongParameterList")
    fun masterSecret(
        role: SessionRole,
        ephemeralPrivate: SecretBytes,
        peerEphemeralPublic: ByteArray,
        agreementPrivate: SecretBytes,
        peerAgreementPublic: ByteArray,
        relationshipSecret: SecretBytes,
        transcript: ByteArray,
    ): Outcome<SecretBytes> {
        val parts = ArrayList<SecretBytes>(AGREEMENT_COUNT)
        try {
            // DH(e_i, S_r) then DH(S_i, e_r): the initiator holds e_i and S_i, the responder S_r and e_r.
            val mixed = when (role) {
                SessionRole.Initiator ->
                    listOf(ephemeralPrivate to peerAgreementPublic, agreementPrivate to peerEphemeralPublic)
                SessionRole.Responder ->
                    listOf(agreementPrivate to peerEphemeralPublic, ephemeralPrivate to peerAgreementPublic)
            }
            parts += X25519.agree(ephemeralPrivate, peerEphemeralPublic).orReturn { return it }
            for ((private, public) in mixed) parts += X25519.agree(private, public).orReturn { return it }
            val ikm = ByteArray(parts.sumOf { it.size } + relationshipSecret.size)
            try {
                var offset = 0
                parts.forEach { part ->
                    part.read { it.copyInto(ikm, offset) }
                    offset += part.size
                }
                relationshipSecret.readIfOpen { it.copyInto(ikm, offset) }
                    ?: return failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
                return SecretBytes.adopt(ikm.copyOf()).use { material ->
                    Hkdf.sha256(material, transcript, DomainLabel.SessionHandshake.associatedData(), KEY_SIZE)
                }
            } finally {
                ikm.fill(0)
            }
        } finally {
            parts.forEach(SecretBytes::close)
        }
    }

    /** The two directional keys, salted with TH2 so they exist only once the initiator's signature is bound. */
    fun sessionKeys(masterSecret: SecretBytes, transcriptFinal: ByteArray): Outcome<SessionKeys> {
        val i2r = Hkdf.sha256(
            masterSecret,
            transcriptFinal,
            DomainLabel.SessionKeyInitiator.associatedData(),
            KEY_SIZE,
        ).orReturn { return it }
        val r2i = Hkdf.sha256(masterSecret, transcriptFinal, DomainLabel.SessionKeyResponder.associatedData(), KEY_SIZE)
            .orReturn {
                i2r.close()
                return it
            }
        return Outcome.Success(SessionKeys(i2r, r2i))
    }

    /** One key per channel and direction, so counters of different channels can never collide under one key. */
    fun channelKey(directionKey: SecretBytes, channelId: Int): Outcome<SecretBytes> {
        require(channelId in 0..BYTE_MASK) { "Invariant: channel id is one byte" }
        return Hkdf.sha256(
            directionKey,
            ByteArray(0),
            DomainLabel.SessionChannelKey.associatedData(byteArrayOf(channelId.toByte())),
            KEY_SIZE,
        )
    }

    private const val AGREEMENT_COUNT = 3
    private const val BYTE_MASK = 0xFF

    private inline fun <T> Outcome<T>.orReturn(onFailure: (Outcome.Failure) -> Nothing): T = when (this) {
        is Outcome.Success -> value
        is Outcome.Failure -> onFailure(this)
    }
}
