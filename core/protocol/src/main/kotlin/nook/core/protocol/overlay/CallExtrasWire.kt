package nook.core.protocol.overlay

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.wire.WireException
import nook.core.protocol.wire.WireReader
import nook.core.protocol.wire.WireWriter
import nook.core.protocol.wire.parseWire

/** How a phone answered "Take a photo together" (PROTOCOL.md section 9.3, ADR-119). A closed set. */
enum class SnapshotReply(val id: Int) {
    /** The person tapped Accept in a fresh dialog for exactly this request. */
    Accept(1),

    /** The person tapped Not now, or let the dialog lapse. */
    Decline(2),

    /** The phone cannot take part now (a Private or Sleep call, covered, camera off, busy); no dialog was shown. */
    Unavailable(3),
    ;

    companion object {
        /** O(k) over the three replies; null for anything else. */
        fun fromId(id: Int): SnapshotReply? = entries.firstOrNull { it.id == id }
    }
}

/**
 * The call extras of the overlay channel (PROTOCOL.md section 9.3, ADR-119), gated by Caps bit 35
 * (ProtocolFeatures.CALL_EXTRAS). Live only: never stored, never in the chat history, never in a notification.
 */
sealed interface CallExtrasMessage {
    /** "Take a photo together?" [request] is fresh and random for every ask; an answer names it. */
    data class SnapshotAsk(val request: Long) : CallExtrasMessage

    /** The answer to [request]. Only [SnapshotReply.Accept] lets the asker capture, and only for that request. */
    data class SnapshotAnswer(val request: Long, val reply: SnapshotReply) : CallExtrasMessage

    /** The asker withdrew [request] (it lapsed, or the person cancelled, covered or made the call private). */
    data class SnapshotCancel(val request: Long) : CallExtrasMessage

    /** Hold hands: [holding] while a finger is on the heart, false once it lifts. Sent at most twice a second. */
    data class Hold(val holding: Boolean) : CallExtrasMessage

    /**
     * A sticker to float over the receiver's view of the sender: only its identity, the SHA-256 of its canonical
     * bytes (STICKERS.md section 2). The receiver shows it only if it already holds that sticker; nothing else of it
     * is ever sent on the overlay.
     */
    class Sticker(hash: ByteArray) : CallExtrasMessage {
        private val value: ByteArray = hash.copyOf()

        init {
            require(value.size == CallExtrasCodec.HASH_SIZE) { "Invariant: sticker hash size" }
        }

        val hash: ByteArray get() = value.copyOf()

        override fun equals(other: Any?): Boolean = other is Sticker && other.value.contentEquals(value)

        override fun hashCode(): Int = value.contentHashCode()

        /** A sticker's identity is content-derived: never printed (STICKERS.md section 5). */
        override fun toString(): String = "Sticker(redacted)"
    }
}

/**
 * Codec for overlay types 3 (call moments: the consented snapshot and hold hands) and 4 (a sticker over video),
 * PROTOCOL.md section 9.3, ADR-119. One message per frame: its type byte, its body, then zero bytes up to
 * [PADDED_SIZE], so every payload of either type has the same length and the frame's size never tells an observer
 * which message it is (SECURITY_AND_THREAT_MODEL.md section 9, as for on-screen text, ADR-113, and location).
 *
 * Total: every input yields a message or a typed error; nothing is allocated from a length on the wire (there are
 * none) and every payload is exactly [PADDED_SIZE] bytes. O(1) per message (O(n) in that fixed bound).
 */
object CallExtrasCodec {
    /** Overlay type 3: a call moment, its subkind byte next. */
    const val MOMENT = 3

    /** Overlay type 4: a sticker identity. */
    const val STICKER = 4

    const val ASK = 1
    const val ANSWER = 2
    const val CANCEL = 3
    const val HOLD = 4

    const val HASH_SIZE = 32
    const val ASK_SIZE = 1 + 1 + 8
    const val ANSWER_SIZE = 1 + 1 + 8 + 1
    const val CANCEL_SIZE = 1 + 1 + 8
    const val HOLD_SIZE = 1 + 1 + 1
    const val STICKER_SIZE = 1 + HASH_SIZE

    /** The longest message body of either type, before padding. */
    const val MAX_SIZE = STICKER_SIZE

    /**
     * Every type 3 and type 4 payload, padded: the length of an on-screen text payload (ADR-113), so a call extra, a
     * line of text and every call extra among themselves look the same on the wire (12 + 24 + 122 + 16 = 174 bytes).
     * Within the session's overlay bound (128).
     */
    const val PADDED_SIZE = OverlayCodec.TEXT_MAX_SIZE

    private const val RELEASED = 0
    private const val HOLDING = 1

    /** O(1): whether an overlay type byte is one of this codec's (types 3 and 4). */
    fun owns(type: Int): Boolean = type == MOMENT || type == STICKER

    /** Every message is valid by construction, so encoding cannot fail. O(1). Exactly [PADDED_SIZE] bytes. */
    fun encode(message: CallExtrasMessage): ByteArray {
        val body = body(message)
        // copyOf appends zero bytes: the padding. The unpadded copy is zeroed (a sticker's identity is
        // content-derived).
        return body.copyOf(PADDED_SIZE).also { body.fill(0) }
    }

    private fun body(message: CallExtrasMessage): ByteArray = when (message) {
        is CallExtrasMessage.SnapshotAsk -> WireWriter(ASK_SIZE).u8(MOMENT).u8(ASK).i64(message.request).toByteArray()
        is CallExtrasMessage.SnapshotAnswer -> WireWriter(ANSWER_SIZE).u8(MOMENT).u8(ANSWER).i64(message.request)
            .u8(message.reply.id).toByteArray()
        is CallExtrasMessage.SnapshotCancel ->
            WireWriter(CANCEL_SIZE).u8(MOMENT).u8(CANCEL).i64(message.request).toByteArray()
        is CallExtrasMessage.Hold ->
            WireWriter(HOLD_SIZE).u8(MOMENT).u8(HOLD).u8(if (message.holding) HOLDING else RELEASED).toByteArray()
        is CallExtrasMessage.Sticker -> WireWriter(STICKER_SIZE).u8(STICKER).bytes(message.hash).toByteArray()
    }

    /**
     * Total: input longer than [PADDED_SIZE] is PROTOCOL_OVERSIZE before it is read; input shorter than [PADDED_SIZE]
     * (empty included) is PROTOCOL_TRUNCATED before it is read; a type other than 3 or 4 or an unknown subkind
     * PROTOCOL_UNKNOWN_TYPE; an unknown reply, a hold state other than 0 or 1, or a padding byte that is not zero
     * PROTOCOL_INVALID_FIELD.
     */
    fun decode(bytes: ByteArray): Outcome<CallExtrasMessage> {
        if (bytes.size > PADDED_SIZE) return failure(ErrorCode.PROTOCOL_OVERSIZE)
        if (bytes.size < PADDED_SIZE) return failure(ErrorCode.PROTOCOL_TRUNCATED)
        return parseWire(bytes) { reader ->
            val message = when (reader.u8()) {
                MOMENT -> moment(reader)
                STICKER -> CallExtrasMessage.Sticker(reader.fixed(HASH_SIZE))
                else -> throw WireException(ErrorCode.PROTOCOL_UNKNOWN_TYPE)
            }
            // The rest is padding: zero, every byte of it, or the payload is malformed.
            while (reader.remaining > 0) if (reader.u8() != 0) invalid()
            message
        }
    }

    private fun moment(reader: WireReader): CallExtrasMessage = when (reader.u8()) {
        ASK -> CallExtrasMessage.SnapshotAsk(reader.i64())
        ANSWER -> {
            val request = reader.i64()
            CallExtrasMessage.SnapshotAnswer(request, SnapshotReply.fromId(reader.u8()) ?: invalid())
        }
        CANCEL -> CallExtrasMessage.SnapshotCancel(reader.i64())
        HOLD -> when (reader.u8()) {
            RELEASED -> CallExtrasMessage.Hold(false)
            HOLDING -> CallExtrasMessage.Hold(true)
            else -> invalid()
        }
        else -> throw WireException(ErrorCode.PROTOCOL_UNKNOWN_TYPE)
    }

    private fun invalid(): Nothing = throw WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
}
