package nook.core.signaling

import nook.core.common.collections.BoundedRecentSet
import nook.core.common.error.ErrorCode
import nook.core.common.error.safeContext
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.ConstantTime
import nook.core.crypto.DomainLabel
import nook.core.crypto.primitive.XChaCha20Poly1305
import nook.core.protocol.ProtocolVersion
import nook.core.protocol.WireBytes
import nook.core.protocol.signaling.DecodedSignal
import nook.core.protocol.signaling.SignalingBodies
import nook.core.protocol.signaling.SignalingEnvelope
import nook.core.protocol.signaling.SignalingHeader
import nook.core.protocol.signaling.SignalingMessage

/** An authenticated, fresh, decrypted signaling frame from the partner. The counter is sealed on the wire: redacted. */
data class VerifiedSignal(
    val signal: DecodedSignal,
    val sessionNonce: SessionNonce,
    val counter: Long,
    val timestampMillis: Long,
) {
    override fun toString(): String = "VerifiedSignal($signal, redacted)"
}

/**
 * Builds outbound envelopes (PROTOCOL.md section 2.6). The plaintext is the session nonce, the counter, the type and
 * the body, padded and sealed under a per-frame key salted by a fresh random frame salt, with the header as associated
 * data. Everything is signed, and the signature is masked so only the partner can verify it (ADR-039). Nothing in the
 * header is constant across frames except the per-day sender tag (ADR-040). Counters come from the keyring. Plaintext
 * buffers and masks are zeroed after use (best-effort: the message's own strings are immutable). The caller supplies
 * the time, so a topic derived from the same reading always matches the header's day. O(frame size). Thread-safe.
 */
class SignalingSealer(
    private val keyring: SignalingKeyring,
    private val random: SecureRandomSource,
) {
    /** Seals [message] for the session [nonce] at [nowMillis], with the next counter of the keyring. */
    fun seal(message: SignalingMessage, nonce: SessionNonce, nowMillis: Long): Outcome<ByteArray> {
        if (nowMillis !in 1 until SignalingKeyring.MAX_COUNTER_TIME) {
            return failure(ErrorCode.SIGNALING_TIMESTAMP_OUT_OF_WINDOW)
        }
        val counter = keyring.nextCounter(nowMillis)
        val content = SignalingBodies.encodePlaintext(nonce.bytes, counter, message).orReturn { return it }
        return sealContent(content, ProtocolVersion.MINOR, nowMillis)
    }

    /**
     * Pads and seals already encoded plaintext [content] (session nonce, counter, type, body) and zeroes it. [minor]
     * and arbitrary content are visible to tests that model a newer or a faulty partner.
     */
    internal fun sealContent(content: ByteArray, minor: Int, nowMillis: Long): Outcome<ByteArray> {
        val padded = try {
            SignalingEnvelope.padding.pad(content).orReturn { return it }
        } finally {
            content.fill(0)
        }
        return sealPadded(padded, minor, nowMillis)
    }

    /** Seals a bucket-sized [padded] plaintext as is, and zeroes it. Tests use it to model invalid padding. */
    // A linear pipeline of fail-closed steps, each returning its own typed error (PROTOCOL.md 2.6).
    @Suppress("ReturnCount")
    internal fun sealPadded(padded: ByteArray, minor: Int, nowMillis: Long): Outcome<ByteArray> {
        try {
            if (nowMillis !in 1 until SignalingKeyring.MAX_COUNTER_TIME) {
                return failure(ErrorCode.SIGNALING_TIMESTAMP_OUT_OF_WINDOW)
            }
            val tag = keyring.senderTag(fromLocal = true, UtcDays.dayOf(nowMillis)).orReturn { return it }
            val salt = random.nextBytes(SignalingEnvelope.FRAME_SALT_SIZE)
            val header = SignalingEnvelope.encodeHeader(
                SignalingHeader(
                    senderTag = tag,
                    timestampMillis = nowMillis,
                    frameSalt = WireBytes.of(salt),
                    sealedLength = padded.size + SignalingEnvelope.SEAL_OVERHEAD,
                    minor = minor,
                ),
            )
            val sealed = keyring.sealKey(fromLocal = true, salt).orReturn { return it }.use { key ->
                XChaCha20Poly1305.seal(key, padded, DomainLabel.SignalingSeal.associatedData(header), random)
            }.orReturn { return it }
            val signed = header + sealed
            val signature = keyring.sign(DomainLabel.SignalingSignature.associatedData(signed)).orReturn { return it }
            val mask = keyring.signatureMask(fromLocal = true, salt, signed).orReturn { return it }
            try {
                xorInPlace(signature, mask)
            } finally {
                mask.fill(0)
            }
            return Outcome.Success(SignalingEnvelope.assemble(header, sealed, signature))
        } finally {
            padded.fill(0)
        }
    }
}

/**
 * Validates inbound envelopes in the order of PROTOCOL.md section 2.6: structure and version; a stateless
 * plausibility check on the timestamp (SIGNALING_TIMESTAMP_IMPLAUSIBLE); sender tag; signature, after unmasking;
 * timestamp window; decryption and unpadding; the sealed counter against the replay window; then the session nonce,
 * type and body. Nothing is decrypted or recorded before the signature verifies, and the learned skew changes only on
 * acceptance. Once the signature has verified, a frame that fails to decrypt, unpad or decode is a security event,
 * SIGNALING_AUTHENTICATED_FRAME_INVALID; when its counter could be read, the counter stays consumed (the partner did
 * send it). O(frame size); bounded state. Thread-safe.
 */
class SignalingOpener(
    private val keyring: SignalingKeyring,
    private val clock: NookClock,
    private val replay: ReplayWindow = ReplayWindow(),
    private val skew: ClockSkew = ClockSkew(),
) {
    /**
     * Frame salts of authentic frames that failed before their counter could be read. The salt is signed, so a broker
     * can only replay such a frame unchanged; remembering it stops one partner fault from being replayed into many
     * security events. Bounded.
     */
    private val failedSalts = BoundedRecentSet<WireBytes>(FAILED_SALT_CAPACITY)

    /**
     * The partner's clock offset learned from accepted frames (their timestamp minus this phone's clock), within the
     * skew bound: positive when the partner's clock is ahead. Read by the call by hand's ordering check (ADR-116).
     */
    val learnedSkewMillis: Long get() = skew.skewMillis

    // Each step of the PROTOCOL.md 2.6 receive order fails closed with its own typed error; splitting it would
    // hide the order.
    /**
     * Opens one frame. [observeSkew] false (ADR-116, review L-3b): a code read by hand may be up to two minutes old
     * when it is read, so its timestamp says nothing about the partner's clock and must not bend the learned skew;
     * every check, the freshness window with the skew already learned included, is the same.
     */
    @Suppress("ReturnCount", "CyclomaticComplexMethod")
    @Synchronized
    fun open(frame: ByteArray, observeSkew: Boolean = true): Outcome<VerifiedSignal> {
        val parsed = SignalingEnvelope.parse(frame).orReturn { return it }
        val header = parsed.header
        val now = clock.nowEpochMillis()
        // No keyed work (tag derivation, HKDF, signature check) for a frame that could never be fresh.
        if (!skew.isPlausible(header.timestampMillis, now)) return failure(ErrorCode.SIGNALING_TIMESTAMP_IMPLAUSIBLE)
        val expectedTag = keyring.senderTag(
            fromLocal = false,
            UtcDays.dayOf(header.timestampMillis),
        ).orReturn { return it }
        if (!ConstantTime.equals(expectedTag.toByteArray(), header.senderTag.toByteArray())) {
            return failure(ErrorCode.SIGNALING_UNKNOWN_SENDER)
        }
        val salt = header.frameSalt.toByteArray()
        val signed = parsed.signedBytes()
        val signature = parsed.signature()
        val mask = keyring.signatureMask(fromLocal = false, salt, signed).orReturn { return it }
        try {
            xorInPlace(signature, mask)
        } finally {
            mask.fill(0)
        }
        val verified = keyring.verifyPartner(DomainLabel.SignalingSignature.associatedData(signed), signature)
        if (verified is Outcome.Failure) return failure(ErrorCode.SIGNALING_SIGNATURE_INVALID)
        if (!skew.isFresh(header.timestampMillis, now)) return failure(ErrorCode.SIGNALING_TIMESTAMP_OUT_OF_WINDOW)
        if (header.frameSalt in failedSalts) return failure(ErrorCode.SIGNALING_REPLAY_REJECTED)
        val plaintext = keyring.sealKey(fromLocal = false, salt).orReturn { return it }.use { key ->
            XChaCha20Poly1305.open(key, parsed.sealed(), DomainLabel.SignalingSeal.associatedData(parsed.headerBytes()))
        }.orReturn { return failedBeforeCounter(header, it) }
        val opened = try {
            val content = SignalingEnvelope.padding.unpad(plaintext).orReturn { return failedBeforeCounter(header, it) }
            try {
                val counter = SignalingBodies.plaintextCounter(content).orReturn {
                    return failedBeforeCounter(header, it)
                }
                if (!replay.tryAccept(counter)) return failure(ErrorCode.SIGNALING_REPLAY_REJECTED)
                SignalingBodies.decodePlaintext(content, header.minor).orReturn { return authenticatedInvalid(it) }
            } finally {
                content.fill(0)
            }
        } finally {
            plaintext.fill(0)
        }
        if (observeSkew) skew.observe(header.timestampMillis, now)
        return Outcome.Success(
            VerifiedSignal(opened.signal, SessionNonce.of(opened.sessionNonce), opened.counter, header.timestampMillis),
        )
    }

    private fun failedBeforeCounter(header: SignalingHeader, cause: Outcome.Failure): Outcome<Nothing> {
        failedSalts.add(header.frameSalt)
        return authenticatedInvalid(cause)
    }

    private companion object {
        const val FAILED_SALT_CAPACITY = 32
    }
}

/**
 * A frame that passed authentication (signature, or the pairing AEAD) but failed afterwards: only a holder of the
 * keys could have produced it, so it is a security event, never ordinary noise. The cause is kept as an error code.
 */
internal fun authenticatedInvalid(cause: Outcome.Failure): Outcome<Nothing> =
    failure(ErrorCode.SIGNALING_AUTHENTICATED_FRAME_INVALID, safeContext { enum("cause", cause.error.code) })

/** XORs [mask] into [target]; both are signature-sized. */
internal fun xorInPlace(target: ByteArray, mask: ByteArray) {
    require(target.size == mask.size) { "Invariant: mask size" }
    for (i in target.indices) target[i] = (target[i].toInt() xor mask[i].toInt()).toByte()
}

/** Unwraps a success or runs [onFailure] (which must return or throw) with the failure itself. */
internal inline fun <T> Outcome<T>.orReturn(onFailure: (Outcome.Failure) -> Nothing): T = when (this) {
    is Outcome.Success -> value
    is Outcome.Failure -> onFailure(this)
}
