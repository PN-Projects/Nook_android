package nook.core.rtc.session

import nook.core.common.error.ErrorCode
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.SecretBytes
import nook.core.crypto.identity.LocalIdentityKeys
import nook.core.crypto.primitive.MlKem768
import nook.core.crypto.primitive.X25519
import nook.core.crypto.session.SessionKeySchedule
import nook.core.crypto.session.SessionKeys
import nook.core.crypto.session.SessionRole
import nook.core.crypto.session.SessionTranscriptInputs
import nook.core.protocol.ProtocolVersion
import nook.core.protocol.WireBytes
import nook.core.protocol.session.HandshakeCodec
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
    /**
     * The protocol minor this phone states in its handshake (bound by TH or TH2). Always this build's
     * [ProtocolVersion.MINOR]; only a test that models an older build passes a lower one (ADR-107), never a higher.
     */
    val localMinor: Int = ProtocolVersion.MINOR,
) : Closeable {
    init {
        require(localMinor in 0..ProtocolVersion.MINOR) { "Invariant: a phone never claims a newer minor" }
    }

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

/**
 * The two frame-encryption keys of one session (ADR-062): [sending] seals this phone's audio and video, [receiving]
 * opens the partner's. Distinct per direction, so the two phones never encrypt under one key. Closing zeroes both.
 */
class MediaKeys internal constructor(val sending: SecretBytes, val receiving: SecretBytes) : Closeable {
    override fun close() {
        sending.close()
        receiving.close()
    }

    override fun toString(): String = "MediaKeys(redacted)"
}

/**
 * A session's mailbox seed (ADR-067): [generation] names it on the wire, [initiator] is this phone's role, which
 * decides which direction is which. Whoever holds it closes it; the mailbox store adopts it once the session is
 * confirmed by both Ready messages.
 */
class MailboxSeedMaterial(val generation: Long, val seed: SecretBytes, val initiator: Boolean) : Closeable {
    override fun close() = seed.close()

    override fun toString(): String = "MailboxSeedMaterial(redacted)"
}

/**
 * A finished handshake: the channel cipher, the media frame keys, the partner's protocol minor (for optional
 * message types) and the mailbox seed, which [takeMailbox] hands on exactly once.
 */
class EstablishedSession(
    val cipher: ChannelCipher,
    val media: MediaKeys,
    val partnerMinor: Int,
    private var mailbox: MailboxSeedMaterial? = null,
) {
    /** The mailbox seed, to its new owner; null after the first call. */
    fun takeMailbox(): MailboxSeedMaterial? = mailbox.also { mailbox = null }

    /** Zeroes what this session still holds: the channel keys and an untaken mailbox seed. */
    fun close() {
        cipher.close()
        takeMailbox()?.close()
    }

    override fun toString(): String = "EstablishedSession(minor=$partnerMinor)"
}

/**
 * The application handshake (PROTOCOL.md section 3.1, ADR-060, ADR-062), one instance per transport. Three messages:
 *
 * 1. Init (initiator): version, ephemeral key e_i, nonce n_i, ML-KEM-768 encapsulation key ek_i.
 * 2. Response (responder): version, e_r, n_r, ML-KEM ciphertext ct_r for ek_i, Sig_r(TH). TH binds the version,
 *    session nonce, both DTLS fingerprints, both identities, every ephemeral value and digests of ek_i and ct_r.
 * 3. Finish (initiator): Sig_i(TH2), TH2 = H(TH ‖ Sig_r ‖ responder major ‖ responder minor), so the responder's
 *    version is authenticated too.
 *
 * Both sides then derive ms from DH(e_i,e_r), DH(e_i,S_r), DH(S_i,e_r), the ML-KEM shared secret and the
 * relationship secret (hybrid: secret while either X25519 or ML-KEM holds), and the directional and media keys
 * from ms and TH2. Each side then sends a sealed Ready and waits for the partner's (handled by the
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

    /** Initiator: the ML-KEM key pair whose seed is zeroed with [ephemeral]. */
    private var kem: MlKem768.KeyPair? = null

    /** Responder: the ML-KEM shared secret it encapsulated, kept until Finish, then zeroed. */
    private var kemSecret: SecretBytes? = null
    private var kemKeyDigest: ByteArray? = null
    private var kemCiphertextDigest: ByteArray? = null
    private val nonce: ByteArray = random.nextBytes(SessionKeySchedule.FIELD_SIZE)
    private var transcript: ByteArray? = null
    private var responderSignature: ByteArray? = null
    private var peerEphemeral: ByteArray? = null

    /** Initiator: the Init message. Responder: nothing (it waits for Init). */
    fun start(): Outcome<HandshakeStep> {
        if (phase != Phase.New) return fail()
        if (params.role == SessionRole.Responder) return Outcome.Success(HandshakeStep(null, null))
        val pair = newEphemeral() ?: return fail()
        val kemPair = (MlKem768.generate(random) as? Outcome.Success)?.value?.also { kem = it } ?: return fail()
        phase = Phase.AwaitingResponse
        val init = HandshakeMessage.Init(
            HandshakeCodec.MAJOR,
            params.localMinor,
            WireBytes.of(pair.publicKey),
            WireBytes.of(nonce),
            WireBytes.of(kemPair.encapsulationKey),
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
        if (init.major != HandshakeCodec.MAJOR) return failVersion()
        val pair = newEphemeral() ?: return fail()
        val initiatorEphemeral = init.ephemeralKey.toByteArray()
        val kemKey = init.kemKey.toByteArray()
        // An encapsulation key failing the FIPS 203 input check is a malformed handshake: fail closed.
        val encapsulated = (MlKem768.encapsulate(kemKey, random) as? Outcome.Success)?.value ?: return fail()
        val ciphertext = encapsulated.ciphertext
        kemSecret = encapsulated.sharedSecret
        kemKeyDigest = SessionKeySchedule.kemDigest(kemKey)
        kemCiphertextDigest = SessionKeySchedule.kemDigest(ciphertext)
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
            HandshakeCodec.MAJOR,
            params.localMinor,
            WireBytes.of(pair.publicKey),
            WireBytes.of(nonce),
            WireBytes.of(ciphertext),
            WireBytes.of(signature),
        )
        return Outcome.Success(HandshakeStep(response, null))
    }

    private fun onResponse(response: HandshakeMessage.Response): Outcome<HandshakeStep> {
        if (response.major != HandshakeCodec.MAJOR) return failVersion()
        val pair = ephemeral ?: return fail()
        val kemPair = kem ?: return fail()
        val responderEphemeral = response.ephemeralKey.toByteArray()
        val ciphertext = response.kemCiphertext.toByteArray()
        kemKeyDigest = SessionKeySchedule.kemDigest(kemPair.encapsulationKey)
        kemCiphertextDigest = SessionKeySchedule.kemDigest(ciphertext)
        val th = SessionKeySchedule.transcript(
            inputs(pair.publicKey, nonce, responderEphemeral, response.nonce.toByteArray(), params.localMinor),
        )
        val signature = response.signature.toByteArray()
        // The responder signed D(ct) inside TH: a tampered ciphertext fails here, before it is ever decapsulated
        // (security review L8). Only an authenticated ciphertext reaches the private key.
        if (!SessionKeySchedule.verifyResponder(params.partnerSigningKey, th, signature)) return fail()
        kemSecret = (kemPair.decapsulate(ciphertext) as? Outcome.Success)?.value ?: return fail()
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
            HandshakeCodec.MAJOR,
            params.localMinor,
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
            major = HandshakeCodec.MAJOR,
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
            initiatorKemKeyDigest = checkNotNull(kemKeyDigest) { "Invariant: KEM key digest before TH" },
            responderEphemeralKey = responderEphemeral,
            responderNonce = responderNonce,
            responderKemCiphertextDigest = checkNotNull(kemCiphertextDigest) { "Invariant: KEM digest before TH" },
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
            kemSecret ?: return null,
            params.relationshipSecret,
            th,
        ) as? Outcome.Success ?: return null
        val (keys, mailbox) = master.value.use { derived(it, th2) } ?: return null
        val session = keys.use { directional ->
            val media = mediaKeys(directional) ?: return null.also { mailbox.close() }
            val cipher = ChannelCipher.create(directional, params.role, random) as? Outcome.Success
            if (cipher == null) {
                media.close()
                mailbox.close()
                return null
            }
            EstablishedSession(cipher.value, media, minor, mailbox)
        }
        // The ephemeral private keys and the KEM secret are no longer needed: drop them now for forward secrecy.
        close()
        return session
    }

    /** The session keys and the mailbox seed from ms and TH2 (ADR-067); null on failure, keeping nothing. */
    private fun derived(master: SecretBytes, th2: ByteArray): Pair<SessionKeys, MailboxSeedMaterial>? {
        val keys = (SessionKeySchedule.sessionKeys(master, th2) as? Outcome.Success)?.value ?: return null
        val seed = (SessionKeySchedule.mailboxSeed(master, th2) as? Outcome.Success)?.value
            ?: return null.also { keys.close() }
        val generation = SessionKeySchedule.mailboxGeneration(th2)
        return keys to MailboxSeedMaterial(generation, seed, params.role == SessionRole.Initiator)
    }

    private fun mediaKeys(keys: SessionKeys): MediaKeys? {
        val sending = (SessionKeySchedule.mediaKey(keys.sending(params.role)) as? Outcome.Success)?.value ?: return null
        val receiving = (SessionKeySchedule.mediaKey(keys.receiving(params.role)) as? Outcome.Success)?.value
        if (receiving == null) {
            sending.close()
            return null
        }
        return MediaKeys(sending, receiving)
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
        kem?.close()
        kem = null
        kemSecret?.close()
        kemSecret = null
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
