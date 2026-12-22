package nook.core.rtc.session

import nook.core.common.error.ErrorCode
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.SecretBytes
import nook.core.crypto.identity.LocalIdentityKeys
import nook.core.crypto.primitive.X25519
import nook.core.crypto.session.SessionKeySchedule
import nook.core.crypto.session.SessionRole
import nook.core.crypto.session.SessionTranscriptInputs
import nook.core.protocol.ProtocolVersion
import nook.core.protocol.WireBytes
import nook.core.protocol.session.HandshakeMessage
import java.io.Closeable

/**
 * What one side brings to the application handshake. [sessionNonce] comes from the signed signaling exchange that
 * set this transport up, and the DTLS fingerprints are the ones that exchange signed and the transport verified, so
 * the application session is bound to both. Byte arrays are copied in; [relationshipSecret] is copied too.
 */
// One field per input the protocol binds; a smaller shape would only hide them.
@Suppress("LongParameterList")
class HandshakeParameters(
    val role: SessionRole,
    val local: LocalIdentityKeys,
    partnerSigningKey: ByteArray,
    partnerAgreementKey: ByteArray,
    relationshipSecret: SecretBytes,
    sessionNonce: ByteArray,
    initiatorDtlsFingerprint: ByteArray,
    responderDtlsFingerprint: ByteArray,
) : Closeable {
    val partnerSigningKey: ByteArray = partnerSigningKey.copyOf()
    val partnerAgreementKey: ByteArray = partnerAgreementKey.copyOf()
    val relationshipSecret: SecretBytes = relationshipSecret.copy()
    val sessionNonce: ByteArray = sessionNonce.copyOf()
    val initiatorDtlsFingerprint: ByteArray = initiatorDtlsFingerprint.copyOf()
    val responderDtlsFingerprint: ByteArray = responderDtlsFingerprint.copyOf()

    override fun close() = relationshipSecret.close()

    override fun toString(): String = "HandshakeParameters($role, redacted)"
}

/** The outcome of one handshake step: a message to send (if any) and, at the end, the established session. */
class HandshakeStep(val send: HandshakeMessage?, val established: EstablishedSession?)

/** A finished handshake: the channel cipher and the partner's protocol minor (for optional message types). */
class EstablishedSession(val cipher: ChannelCipher, val partnerMinor: Int) {
    override fun toString(): String = "EstablishedSession(minor=$partnerMinor)"
}

/**
 * The application handshake (PROTOCOL.md section 3.1, ADR-060), one instance per transport. Three messages:
 *
 * 1. Init (initiator): version, ephemeral key e_i, nonce n_i.
 * 2. Response (responder): version, e_r, n_r, Sig_r(TH). TH binds the version, session nonce, both DTLS fingerprints,
 *    both identities and every ephemeral value.
 * 3. Finish (initiator): Sig_i(TH2), TH2 = H(TH ‖ Sig_r ‖ responder major ‖ responder minor), so the responder's
 *    version is authenticated too.
 *
 * Both sides then derive ms from DH(e_i,e_r), DH(e_i,S_r), DH(S_i,e_r) and the relationship secret, and the
 * directional keys from ms and TH2. Each side then sends a sealed Ready and waits for the partner's (handled by the
 * session), so both have proof the other holds the same keys before any application data or media. Any unexpected,
 * malformed or unverifiable message fails closed with CRYPTO_HANDSHAKE_FAILED (or PEER_INCOMPATIBLE_VERSION) and
 * the session is torn down.
 *
 * Not thread-safe: driven by the session's single serial scope. O(1) per step. Takes ownership of the parameters:
 * closing zeroes the ephemeral key and the parameters' copy of the relationship secret.
 */
class SessionHandshake(
    private val params: HandshakeParameters,
    private val random: SecureRandomSource,
) : Closeable {
    private enum class Phase { New, AwaitingResponse, AwaitingFinish, Done, Failed }

    private var phase = Phase.New
    private var ephemeral: X25519.KeyPair? = null
    private val nonce: ByteArray = random.nextBytes(SessionKeySchedule.FIELD_SIZE)
    private var transcript: ByteArray? = null
    private var responderSignature: ByteArray? = null
    private var peerEphemeral: ByteArray? = null

    /** Initiator: the Init message. Responder: nothing (it waits for Init). */
    fun start(): Outcome<HandshakeStep> {
        if (phase != Phase.New) return fail()
        if (params.role == SessionRole.Responder) return Outcome.Success(HandshakeStep(null, null))
        val pair = newEphemeral() ?: return fail()
        phase = Phase.AwaitingResponse
        val init = HandshakeMessage.Init(
            ProtocolVersion.MAJOR,
            ProtocolVersion.MINOR,
            WireBytes.of(pair.publicKey),
            WireBytes.of(nonce),
        )
        return Outcome.Success(HandshakeStep(init, null))
    }

    fun receive(message: HandshakeMessage): Outcome<HandshakeStep> = when {
        params.role == SessionRole.Responder && phase == Phase.New && message is HandshakeMessage.Init ->
            onInit(message)
        params.role == SessionRole.Initiator && phase == Phase.AwaitingResponse &&
            message is HandshakeMessage.Response -> onResponse(message)
        params.role == SessionRole.Responder && phase == Phase.AwaitingFinish && message is HandshakeMessage.Finish ->
            onFinish(message)
        else -> fail()
    }

    private fun onInit(init: HandshakeMessage.Init): Outcome<HandshakeStep> {
        if (init.major != ProtocolVersion.MAJOR) return failVersion()
        val pair = newEphemeral() ?: return fail()
        val initiatorEphemeral = init.ephemeralKey.toByteArray()
        val th = SessionKeySchedule.transcript(
            inputs(initiatorEphemeral, init.nonce.toByteArray(), pair.publicKey, nonce, init.minor),
        )
        val signature = SessionKeySchedule.signResponder(params.local.signing.seed, th).orFail { return it }
        transcript = th
        responderSignature = signature
        peerEphemeral = initiatorEphemeral
        partnerMinor = init.minor
        phase = Phase.AwaitingFinish
        val response = HandshakeMessage.Response(
            ProtocolVersion.MAJOR,
            ProtocolVersion.MINOR,
            WireBytes.of(pair.publicKey),
            WireBytes.of(nonce),
            WireBytes.of(signature),
        )
        return Outcome.Success(HandshakeStep(response, null))
    }

    private fun onResponse(response: HandshakeMessage.Response): Outcome<HandshakeStep> {
        if (response.major != ProtocolVersion.MAJOR) return failVersion()
        val pair = ephemeral ?: return fail()
        val responderEphemeral = response.ephemeralKey.toByteArray()
        val th = SessionKeySchedule.transcript(
            inputs(pair.publicKey, nonce, responderEphemeral, response.nonce.toByteArray(), ProtocolVersion.MINOR),
        )
        val signature = response.signature.toByteArray()
        if (!SessionKeySchedule.verifyResponder(params.partnerSigningKey, th, signature)) return fail()
        val th2 = SessionKeySchedule.transcriptFinal(th, signature, response.major, response.minor)
        val finishSignature = SessionKeySchedule.signInitiator(params.local.signing.seed, th2).orFail { return it }
        val session = establish(pair, responderEphemeral, th, th2, response.minor) ?: return fail()
        phase = Phase.Done
        return Outcome.Success(HandshakeStep(HandshakeMessage.Finish(WireBytes.of(finishSignature)), session))
    }

    private fun onFinish(finish: HandshakeMessage.Finish): Outcome<HandshakeStep> {
        val pair = ephemeral ?: return fail()
        val th = transcript ?: return fail()
        val th2 = SessionKeySchedule.transcriptFinal(
            th,
            responderSignature ?: return fail(),
            ProtocolVersion.MAJOR,
            ProtocolVersion.MINOR,
        )
        if (!SessionKeySchedule.verifyInitiator(params.partnerSigningKey, th2, finish.signature.toByteArray())) {
            return fail()
        }
        val session = establish(pair, peerEphemeral ?: return fail(), th, th2, partnerMinor) ?: return fail()
        phase = Phase.Done
        return Outcome.Success(HandshakeStep(null, session))
    }

    private var partnerMinor = 0

    /**
     * TH holds the initiator's minor (it speaks first); the responder's major and minor are bound by TH2, which the
     * initiator signs and from which the session keys derive.
     */
    private fun inputs(
        initiatorEphemeral: ByteArray,
        initiatorNonce: ByteArray,
        responderEphemeral: ByteArray,
        responderNonce: ByteArray,
        initiatorMinor: Int,
    ): SessionTranscriptInputs {
        val local = params.local
        val mine = local.signing.publicKey to local.agreement.publicKey
        val partners = params.partnerSigningKey to params.partnerAgreementKey
        val (initiator, responder) = if (params.role == SessionRole.Initiator) mine to partners else partners to mine
        return SessionTranscriptInputs(
            major = ProtocolVersion.MAJOR,
            minor = initiatorMinor.coerceIn(0, BYTE_MAX),
            sessionNonce = params.sessionNonce,
            initiatorDtlsFingerprint = params.initiatorDtlsFingerprint,
            responderDtlsFingerprint = params.responderDtlsFingerprint,
            initiatorSigningKey = initiator.first,
            initiatorAgreementKey = initiator.second,
            responderSigningKey = responder.first,
            responderAgreementKey = responder.second,
            initiatorEphemeralKey = initiatorEphemeral,
            initiatorNonce = initiatorNonce,
            responderEphemeralKey = responderEphemeral,
            responderNonce = responderNonce,
        )
    }

    private fun establish(
        pair: X25519.KeyPair,
        peerEphemeralKey: ByteArray,
        th: ByteArray,
        th2: ByteArray,
        minor: Int,
    ): EstablishedSession? {
        val master = SessionKeySchedule.masterSecret(
            params.role,
            pair.privateKey,
            peerEphemeralKey,
            params.local.agreement.privateKey,
            params.partnerAgreementKey,
            params.relationshipSecret,
            th,
        ) as? Outcome.Success ?: return null
        val keys = master.value.use { SessionKeySchedule.sessionKeys(it, th2) } as? Outcome.Success ?: return null
        val cipher = keys.value.use { ChannelCipher.create(it, params.role, random) } as? Outcome.Success ?: return null
        // The ephemeral private key is no longer needed: drop it now for forward secrecy.
        close()
        return EstablishedSession(cipher.value, minor)
    }

    private fun newEphemeral(): X25519.KeyPair? =
        (X25519.generate(random) as? Outcome.Success)?.value?.also { ephemeral = it }

    private fun fail(): Outcome<HandshakeStep> {
        phase = Phase.Failed
        close()
        return failure(ErrorCode.CRYPTO_HANDSHAKE_FAILED)
    }

    private fun failVersion(): Outcome<HandshakeStep> {
        phase = Phase.Failed
        close()
        return failure(ErrorCode.PEER_INCOMPATIBLE_VERSION)
    }

    /** Zeroes the ephemeral key and the parameters' copies of secret material; the handshake owns [params]. */
    override fun close() {
        ephemeral?.close()
        ephemeral = null
        params.close()
    }

    override fun toString(): String = "SessionHandshake(${params.role}, $phase)"

    private inline fun <T> Outcome<T>.orFail(onFailure: (Outcome<HandshakeStep>) -> Nothing): T = when (this) {
        is Outcome.Success -> value
        is Outcome.Failure -> onFailure(fail())
    }

    private companion object {
        const val BYTE_MAX = 0xFF
    }
}
