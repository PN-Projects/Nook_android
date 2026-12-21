package nook.core.signaling

import nook.core.common.error.ErrorCode
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.primitive.Hkdf
import nook.core.crypto.primitive.Sha256
import nook.core.crypto.primitive.XChaCha20Poly1305
import nook.core.protocol.ProtocolVersion
import nook.core.protocol.pairing.PairingEnvelope
import nook.core.protocol.pairing.PairingHeader
import nook.core.protocol.pairing.PairingMessage
import java.io.Closeable
import kotlin.math.abs

/** Which side of the invitation this phone is; each direction has its own key (ADR-042). */
enum class PairingRole(val id: Int) {
    Inviter(1),
    Invitee(2),
    ;

    val other: PairingRole get() = if (this == Inviter) Invitee else Inviter
}

/**
 * A pairing frame that decrypted under the partner's direction key and was fresh; M3 checks the transcript.
 * [guardFull] is true when the replay guard was full: the counter was not recorded and the caller must accept the
 * frame only if the handshake secret authenticates it (a verified token or a proven abort), counting anything else as
 * a security event (ADR-047 item 5).
 */
data class OpenedPairingFrame(
    val message: PairingMessage,
    val counter: Long,
    val timestampMillis: Long,
    val guardFull: Boolean = false,
)

/**
 * Seals and opens the fixed-size pairing envelope (PROTOCOL.md section 2.8, ADR-042) under keys derived from the
 * invitation's pairing secret, one per direction, so a broker cannot reflect a frame back to its sender. The message
 * type is sealed, so every pairing frame looks alike. Possession of the secret is what this authenticates; identities
 * are proven inside the bodies (M3).
 *
 * Receive order: structure, timestamp window (stateless), authenticated decryption, the counter-timestamp check,
 * then the replay guard (recorded only for authentic frames), then the body (ADR-047 item 5). Results that only a
 * holder of the invitation can cause are SIGNALING_AUTHENTICATED_FRAME_INVALID (a counter that disagrees with its
 * timestamp, an invalid padding or body), a security event for the caller. A frame that arrives while the replay
 * guard is full is returned with [OpenedPairingFrame.guardFull] for the caller to judge. An unknown type from a
 * newer minor version is PROTOCOL_UNKNOWN_TYPE and only dropped (PROTOCOL.md section 1.3). Owns its keys and
 * zeroes them on [close]. Thread-safe.
 */
class PairingCipher private constructor(
    private val sendKey: SecretBytes,
    private val receiveKey: SecretBytes,
    private val clock: NookClock,
    private val random: SecureRandomSource,
) : Closeable {
    private var lastCounter = 0L
    private val replay = PairingReplayGuard(countersPerMilli = COUNTERS_PER_MILLI)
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
            // Counters must agree with the timestamp (receiver rule). After this phone's clock stepped back, restart
            // from the clock: the receiver only refuses exact duplicates, so a rare collision costs one repeat.
            val next = maxOf(lastCounter + 1, now * COUNTERS_PER_MILLI)
            val counter = if (next / COUNTERS_PER_MILLI - now > COUNTER_LEAD_MILLIS) now * COUNTERS_PER_MILLI else next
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
            // Honest counters are the sender's clock × 1024 (or slightly ahead): one that disagrees with its own
            // authenticated timestamp was chosen by a holder of the invitation.
            if (abs(header.counter / COUNTERS_PER_MILLI - header.timestampMillis) > COUNTER_TOLERANCE_MILLIS) {
                return failure(ErrorCode.SIGNALING_AUTHENTICATED_FRAME_INVALID)
            }
            // A full guard does not refuse here (re-review 3, H-1): frames the handshake secret authenticates must
            // still get through a flood, so the caller decides with the decoded message.
            // The frame's identity is a hash of all its bytes, not its AEAD tag: every holder of the invitation knows
            // the Poly1305 key, so they can make a different frame with the same tag (re-review 5, H-1).
            val verdict = replay.check(header.counter, Sha256.digest(frame), now)
            if (verdict == PairingReplayGuard.Verdict.Replayed) return failure(ErrorCode.SIGNALING_REPLAY_REJECTED)
            val full = verdict == PairingReplayGuard.Verdict.Full
            val typed = PairingEnvelope.padding.unpad(plaintext).orReturn { return authenticatedInvalid(it) }
            val message = try {
                PairingEnvelope.decodeTyped(typed).orReturn { failed ->
                    // A newer minor version may add types: ignored, not a security event (PROTOCOL.md section 1.3).
                    // While the guard is full such frames are flood material and count (re-review 4, L-a).
                    val newer = header.minor > ProtocolVersion.MINOR
                    if (newer && !full && failed.error.code == ErrorCode.PROTOCOL_UNKNOWN_TYPE) return failed
                    return authenticatedInvalid(failed)
                }
            } finally {
                typed.fill(0)
            }
            if (!full) skew.observe(header.timestampMillis, now)
            return Outcome.Success(OpenedPairingFrame(message, header.counter, header.timestampMillis, full))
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
        private const val COUNTERS_PER_MILLI = PairingReplayGuard.DEFAULT_COUNTERS_PER_MILLI

        /** A counter may lead or trail its timestamp by at most one freshness window (ADR-047 item 5). */
        private const val COUNTER_TOLERANCE_MILLIS = ClockSkew.DEFAULT_WINDOW_MILLIS

        /** How far a sender lets its counter run ahead of its clock before restarting from the clock. */
        private const val COUNTER_LEAD_MILLIS = ClockSkew.DEFAULT_WINDOW_MILLIS / 2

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
