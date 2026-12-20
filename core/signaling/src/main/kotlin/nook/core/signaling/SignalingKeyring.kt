package nook.core.signaling

import nook.core.common.collections.LruCache
import nook.core.common.error.ErrorCode
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.common.result.map
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.identity.IdentityFingerprint
import nook.core.crypto.identity.LocalIdentityKeys
import nook.core.crypto.primitive.Ed25519
import nook.core.crypto.primitive.Hkdf
import nook.core.crypto.primitive.Sha256
import nook.core.crypto.primitive.X25519
import nook.core.protocol.WireBytes
import nook.core.protocol.signaling.SignalingEnvelope
import java.io.Closeable

/**
 * Random per connection attempt (PROTOCOL.md section 3 step 1); identifies the session to the partner. It only ever
 * travels inside the sealed plaintext, never in a header, so a broker cannot link one session's frames across UTC
 * days or networks (ADR-040).
 */
class SessionNonce private constructor(val bytes: WireBytes) {
    override fun equals(other: Any?): Boolean = other is SessionNonce && other.bytes == bytes

    override fun hashCode(): Int = bytes.hashCode()

    override fun toString(): String = "SessionNonce(redacted)"

    companion object {
        fun random(random: SecureRandomSource): SessionNonce =
            SessionNonce(WireBytes.of(random.nextBytes(SignalingEnvelope.SESSION_NONCE_SIZE)))

        fun of(bytes: WireBytes): SessionNonce {
            require(bytes.size == SignalingEnvelope.SESSION_NONCE_SIZE) { "Invariant: session nonce size" }
            return SessionNonce(bytes)
        }
    }
}

/**
 * Key material for signaling with the pinned partner (PROTOCOL.md section 2.6, ADR-039).
 *
 * Owns the static X25519 secret between the two identity agreement keys and zeroes it on [close]. Borrows the local
 * signing key: when the identity keys are closed at app lock, [sign] fails with CRYPTO_KEY_UNAVAILABLE instead of
 * signing with stale material. Also owns this phone's outbound counter, so every sealer on one keyring shares one
 * strictly increasing sequence. Thread-safe.
 *
 * Lifetime: the session layer (M4) closes the keyring when the app locks, together with [RoomTopics].
 */
class SignalingKeyring private constructor(
    private val staticSecret: SecretBytes,
    private val localKeys: LocalIdentityKeys,
    private val partnerSigningKey: ByteArray,
    val partner: IdentityFingerprint,
) : Closeable {
    val local: IdentityFingerprint get() = localKeys.fingerprint

    private val tags = LruCache<Pair<Boolean, Long>, WireBytes>(TAG_CACHE_SIZE)
    private var lastCounter = 0L

    /** The next outbound counter: max(previous + 1, [nowMillis] × 1024) (PROTOCOL.md section 2.6). */
    @Synchronized
    fun nextCounter(nowMillis: Long): Long {
        require(nowMillis in 1 until MAX_COUNTER_TIME) { "Invariant: counter time range" }
        lastCounter = maxOf(lastCounter + 1, nowMillis * COUNTERS_PER_MILLI)
        return lastCounter
    }

    /** The sender tag of [sender] (this phone or the partner) for a UTC [day]. */
    @Synchronized
    fun senderTag(fromLocal: Boolean, day: Long): Outcome<WireBytes> {
        tags[fromLocal to day]?.let { return Outcome.Success(it) }
        val dayBytes = UtcDays.encode(day) ?: return failure(ErrorCode.SIGNALING_TIMESTAMP_OUT_OF_WINDOW)
        val sender = if (fromLocal) local else partner
        val info = DomainLabel.SignalingSenderTag.associatedData(sender.value + dayBytes)
        return Hkdf.sha256(staticSecret, ByteArray(0), info, SignalingEnvelope.SENDER_TAG_SIZE).map { okm ->
            okm.use { secret -> secret.read { WireBytes.of(it) } }.also { tags.put(fromLocal to day, it) }
        }
    }

    /**
     * The seal key of one frame this phone sends ([fromLocal]) or receives, salted by the frame's random
     * [frameSalt] so every frame has its own key. The caller closes it.
     */
    fun sealKey(fromLocal: Boolean, frameSalt: ByteArray): Outcome<SecretBytes> {
        require(frameSalt.size == SignalingEnvelope.FRAME_SALT_SIZE) { "Invariant: frame salt size" }
        val (sender, recipient) = if (fromLocal) local to partner else partner to local
        val info = DomainLabel.SignalingSeal.associatedData(sender.value + recipient.value)
        return Hkdf.sha256(staticSecret, frameSalt, info, SEAL_KEY_SIZE)
    }

    /**
     * The 64-byte mask over the signature of a frame with these [signedBytes] (header and sealed part), sent by this
     * phone ([fromLocal]) or by the partner, salted by the frame's [frameSalt]. The caller zeroes it. Only the two
     * partners can compute it, so a third party who knows both public identity keys still cannot verify a frame or
     * link frames to an identity (ADR-039).
     */
    fun signatureMask(fromLocal: Boolean, frameSalt: ByteArray, signedBytes: ByteArray): Outcome<ByteArray> {
        require(frameSalt.size == SignalingEnvelope.FRAME_SALT_SIZE) { "Invariant: frame salt size" }
        val (sender, recipient) = if (fromLocal) local to partner else partner to local
        val info = DomainLabel.SignalingSignatureMask.associatedData(
            sender.value + recipient.value + Sha256.digest(signedBytes),
        )
        return Hkdf.sha256(staticSecret, frameSalt, info, SignalingEnvelope.SIGNATURE_SIZE)
            .map { okm -> okm.use { secret -> secret.read { it.copyOf() } } }
    }

    fun sign(message: ByteArray): Outcome<ByteArray> = Ed25519.sign(localKeys.signing.seed, message)

    fun verifyPartner(message: ByteArray, signature: ByteArray): Outcome<Unit> =
        Ed25519.verify(partnerSigningKey, message, signature)

    @Synchronized
    override fun close() {
        staticSecret.close()
        tags.clear()
    }

    override fun toString(): String = "SignalingKeyring(redacted)"

    companion object {
        private const val TAG_CACHE_SIZE = 6L
        private const val SEAL_KEY_SIZE = 32
        private const val COUNTERS_PER_MILLI = 1024L

        /** Keeps time × 1024 inside a positive Long (year ~144,000). */
        const val MAX_COUNTER_TIME = 1L shl 52

        /** Computes the static secret; fails closed on malformed or low-order partner keys. */
        fun create(
            localKeys: LocalIdentityKeys,
            partnerSigningKey: ByteArray,
            partnerAgreementKey: ByteArray,
        ): Outcome<SignalingKeyring> {
            if (partnerSigningKey.size != Ed25519.PUBLIC_KEY_SIZE || partnerAgreementKey.size != X25519.KEY_SIZE) {
                return failure(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL)
            }
            val partner = IdentityFingerprint.of(partnerSigningKey, partnerAgreementKey)
            return X25519.agree(localKeys.agreement.privateKey, partnerAgreementKey).map { secret ->
                SignalingKeyring(secret, localKeys, partnerSigningKey.copyOf(), partner)
            }
        }
    }
}
