package nook.core.rtc.session

import nook.core.common.error.ErrorCode
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.primitive.XChaCha20Poly1305
import nook.core.crypto.session.SessionKeySchedule
import nook.core.crypto.session.SessionKeys
import nook.core.crypto.session.SessionRole
import nook.core.protocol.session.ChannelFrames
import nook.core.protocol.session.FrameKind
import nook.core.protocol.session.SessionChannel
import java.io.Closeable
import java.util.EnumMap

/**
 * Replay protection for one channel and direction (PROTOCOL.md section 4, SECURITY_AND_THREAT_MODEL.md section 4.3).
 * Ordered reliable channels accept only the next counter: SCTP delivers them in order and complete, so anything else
 * is an attack or a bug. Unordered or lossy channels accept a counter at most [WINDOW] behind the highest seen, once.
 * O(1) per check; 64 bits of state.
 */
internal class ReplayWindow(private val strict: Boolean) {
    private var highest = -1L
    private var seen = 0L

    fun accept(counter: Long): Boolean {
        if (counter < 0) return false
        if (strict) {
            if (counter != highest + 1) return false
            highest = counter
            return true
        }
        if (counter > highest) {
            val shift = counter - highest
            seen = if (shift >= WINDOW) 0L else seen shl shift.toInt()
            seen = seen or 1L
            highest = counter
            return true
        }
        val behind = highest - counter
        if (behind >= WINDOW) return false
        val bit = 1L shl behind.toInt()
        if (seen and bit != 0L) return false
        seen = seen or bit
        return true
    }

    companion object {
        const val WINDOW = 64L
    }
}

/**
 * Seals and opens frames of one session (PROTOCOL.md section 4, ADR-060). Each channel and direction has its own
 * key derived from the session keys, its own monotonic send counter and its own [ReplayWindow]. The AEAD is
 * XChaCha20-Poly1305 with a random 192-bit nonce; the associated data binds the channel id and the 12-byte frame
 * header (version, kind, flags, counter, length), so a frame cannot be moved between channels, re-counted or resized.
 *
 * Thread-safe (each operation locks its own channel state). O(n) in the frame size. Closing zeroes every key.
 */
class ChannelCipher private constructor(
    private val sendKeys: EnumMap<SessionChannel, SecretBytes>,
    private val receiveKeys: EnumMap<SessionChannel, SecretBytes>,
    private val random: SecureRandomSource,
) : Closeable {
    private val sendCounters = EnumMap<SessionChannel, Long>(SessionChannel::class.java)
    private val windows = EnumMap<SessionChannel, ReplayWindow>(SessionChannel::class.java).apply {
        SessionChannel.entries.forEach { put(it, ReplayWindow(strict = it.ordered && it.reliable)) }
    }

    /** A sealed frame for [channel] carrying [plaintext]. */
    fun seal(channel: SessionChannel, plaintext: ByteArray): Outcome<ByteArray> {
        val maxPlaintext = channel.maxFrame - ChannelFrames.HEADER_SIZE - XChaCha20Poly1305.OVERHEAD
        if (plaintext.size > maxPlaintext) return failure(ErrorCode.PROTOCOL_OVERSIZE)
        val counter = synchronized(sendCounters) {
            val next = sendCounters[channel] ?: 0L
            if (next == Long.MAX_VALUE) return failure(ErrorCode.CRYPTO_NONCE_EXHAUSTED)
            sendCounters[channel] = next + 1
            next
        }
        val header = ChannelFrames.header(FrameKind.Sealed, counter, plaintext.size + XChaCha20Poly1305.OVERHEAD)
        val key = sendKeys.getValue(channel)
        val aad = associatedData(channel, header)
        val sealed = when (val result = XChaCha20Poly1305.seal(key, plaintext, aad, random)) {
            is Outcome.Failure -> return result
            is Outcome.Success -> result.value
        }
        return ChannelFrames.encode(channel, FrameKind.Sealed, counter, sealed)
    }

    /**
     * Opens a received frame: parses it, authenticates it, and only then applies replay protection (a forged counter
     * must not advance the window). Fails closed with a typed error for anything else.
     */
    fun open(channel: SessionChannel, frame: ByteArray): Outcome<ByteArray> {
        val parsed = when (val decoded = ChannelFrames.decode(channel, frame)) {
            is Outcome.Failure -> return decoded
            is Outcome.Success -> decoded.value
        }
        if (parsed.kind != FrameKind.Sealed) return failure(ErrorCode.PROTOCOL_UNKNOWN_TYPE)
        val body = parsed.body.toByteArray()
        val header = ChannelFrames.header(FrameKind.Sealed, parsed.counter, body.size)
        val plaintext = when (
            val opened = XChaCha20Poly1305.open(receiveKeys.getValue(channel), body, associatedData(channel, header))
        ) {
            is Outcome.Failure -> return failure(ErrorCode.CRYPTO_AUTHENTICATION_FAILED)
            is Outcome.Success -> opened.value
        }
        val fresh = windows.getValue(channel).let { window -> synchronized(window) { window.accept(parsed.counter) } }
        if (!fresh) {
            plaintext.fill(0)
            return failure(ErrorCode.SIGNALING_REPLAY_REJECTED)
        }
        return Outcome.Success(plaintext)
    }

    override fun close() {
        sendKeys.values.forEach(SecretBytes::close)
        receiveKeys.values.forEach(SecretBytes::close)
    }

    override fun toString(): String = "ChannelCipher(redacted)"

    private fun associatedData(channel: SessionChannel, header: ByteArray): ByteArray =
        DomainLabel.SessionFrame.associatedData(byteArrayOf(channel.id.toByte()) + header)

    companion object {
        /** Derives every channel key for [role] from [keys]; [keys] stay the caller's to close. */
        fun create(keys: SessionKeys, role: SessionRole, random: SecureRandomSource): Outcome<ChannelCipher> {
            val send = EnumMap<SessionChannel, SecretBytes>(SessionChannel::class.java)
            val receive = EnumMap<SessionChannel, SecretBytes>(SessionChannel::class.java)
            for (channel in SessionChannel.entries) {
                val out = SessionKeySchedule.channelKey(keys.sending(role), channel.id)
                val inbound = SessionKeySchedule.channelKey(keys.receiving(role), channel.id)
                if (out !is Outcome.Success || inbound !is Outcome.Success) {
                    (out as? Outcome.Success)?.value?.close()
                    (inbound as? Outcome.Success)?.value?.close()
                    send.values.forEach(SecretBytes::close)
                    receive.values.forEach(SecretBytes::close)
                    return failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
                }
                send[channel] = out.value
                receive[channel] = inbound.value
            }
            return Outcome.Success(ChannelCipher(send, receive, random))
        }
    }
}
