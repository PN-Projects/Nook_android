package nook.core.signaling

import nook.core.common.error.ErrorCode
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.primitive.Hkdf
import nook.core.crypto.primitive.XChaCha20Poly1305
import nook.core.protocol.pairing.PairingEnvelope
import nook.core.protocol.pairing.PairingHeader
import nook.core.protocol.pairing.PairingMessage
import java.io.Closeable

/** Which side of the invitation this phone is; each direction has its own key (ADR-042). */
enum class PairingRole(val id: Int) {
    Inviter(1),
    Invitee(2),
    ;

    val other: PairingRole get() = if (this == Inviter) Invitee else Inviter
}

/** A pairing frame that decrypted under the partner's direction key and was fresh; M3 checks the transcript. */
data class OpenedPairingFrame(val message: PairingMessage, val counter: Long, val timestampMillis: Long)

/**
 * Seals and opens the fixed-size pairing envelope (PROTOCOL.md section 2.8, ADR-042) under keys derived from the
 * invitation's pairing secret, one per direction, so a broker cannot reflect a frame back to its sender. The message
 * type is sealed, so every pairing frame looks alike. Possession of the secret is what this authenticates; identities
 * are proven inside the bodies (M3).
 *
 * Receive order: structure, timestamp window (stateless), authenticated decryption, then the replay window (recorded
 * only for authentic frames, so injected junk cannot poison it), then the body. An authentic frame whose padding or
 * body is invalid is a security event, SIGNALING_AUTHENTICATED_FRAME_INVALID. Owns its keys and zeroes them on
 * [close]. Thread-safe.
 */
class PairingCipher private constructor(
    private val sendKey: SecretBytes,
    private val receiveKey: SecretBytes,
    private val clock: NookClock,
    private val random: SecureRandomSource,
) : Closeable {
    private var lastCounter = 0L
    private val replay = ReplayWindow(REPLAY_CAPACITY)
    private val skew = ClockSkew()

    @Synchronized
    fun seal(message: PairingMessage): Outcome<ByteArray> {
        val typed = PairingEnvelope.encodeTyped(message).orReturn { return it }
        val padded = try {
            PairingEnvelope.padding.pad(typed).orReturn { return it }
        } finally {
            typed.fill(0)
        }
        try {
            val now = clock.nowEpochMillis()
            if (now !in 1 until SignalingKeyring.MAX_COUNTER_TIME) {
                return failure(ErrorCode.SIGNALING_TIMESTAMP_OUT_OF_WINDOW)
            }
            val counter = maxOf(lastCounter + 1, now * COUNTERS_PER_MILLI)
            val header = PairingEnvelope.encodeHeader(PairingHeader(counter, now))
            val sealed = XChaCha20Poly1305.seal(sendKey, padded, DomainLabel.PairingSeal.associatedData(header), random)
                .orReturn { return it }
            lastCounter = counter
            return Outcome.Success(PairingEnvelope.assemble(header, sealed))
        } finally {
            padded.fill(0)
        }
    }

    /** Total: any input yields a frame or a typed error. */
    // Each receive step fails closed with its own typed error (PROTOCOL.md section 2.8).
    @Suppress("ReturnCount")
    @Synchronized
    fun open(frame: ByteArray): Outcome<OpenedPairingFrame> {
        val parsed = PairingEnvelope.parse(frame).orReturn { return it }
        val header = parsed.header
        val now = clock.nowEpochMillis()
        if (!skew.isFresh(header.timestampMillis, now)) return failure(ErrorCode.SIGNALING_TIMESTAMP_OUT_OF_WINDOW)
        val plaintext = XChaCha20Poly1305.open(
            receiveKey,
            parsed.sealed(),
            DomainLabel.PairingSeal.associatedData(parsed.headerBytes()),
        ).orReturn { return it }
        try {
            if (!replay.tryAccept(header.counter)) return failure(ErrorCode.SIGNALING_REPLAY_REJECTED)
            val typed = PairingEnvelope.padding.unpad(plaintext).orReturn { return authenticatedInvalid(it) }
            val message = try {
                PairingEnvelope.decodeTyped(typed).orReturn { return authenticatedInvalid(it) }
            } finally {
                typed.fill(0)
            }
            skew.observe(header.timestampMillis, now)
            return Outcome.Success(OpenedPairingFrame(message, header.counter, header.timestampMillis))
        } finally {
            plaintext.fill(0)
        }
    }

    @Synchronized
    override fun close() {
        sendKey.close()
        receiveKey.close()
    }

    override fun toString(): String = "PairingCipher(redacted)"

    companion object {
        /** The threat model requires at least 128 bits (SECURITY_AND_THREAT_MODEL.md section 4.2). */
        const val MIN_SECRET_SIZE = 16
        private const val KEY_SIZE = 32
        private const val COUNTERS_PER_MILLI = 1024L
        private const val REPLAY_CAPACITY = 32

        fun create(
            pairingSecret: SecretBytes,
            role: PairingRole,
            clock: NookClock,
            random: SecureRandomSource,
        ): Outcome<PairingCipher> {
            if (pairingSecret.size < MIN_SECRET_SIZE) return failure(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL)
            val send = directionKey(pairingSecret, role).orReturn { return it }
            val receive = directionKey(pairingSecret, role.other).orReturn {
                send.close()
                return it
            }
            return Outcome.Success(PairingCipher(send, receive, clock, random))
        }

        /** HKDF(pairing secret, empty salt, label pair/seal ‖ sender role), 32 bytes. */
        private fun directionKey(secret: SecretBytes, sender: PairingRole): Outcome<SecretBytes> {
            val info = DomainLabel.PairingSeal.associatedData(byteArrayOf(sender.id.toByte()))
            return Hkdf.sha256(secret, ByteArray(0), info, KEY_SIZE)
        }
    }
}
