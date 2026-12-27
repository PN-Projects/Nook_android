package nook.core.protocol.overlay

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.wire.WireException
import nook.core.protocol.wire.WireWriter
import nook.core.protocol.wire.parseWire

/**
 * The live reactions a phone can float over a call or a film (PROTOCOL.md section 9, ADR-090, UX_SPEC.md 3.5). A
 * closed set: a new kind needs a new feature bit, never a silent reinterpretation by an older phone.
 */
enum class ReactionKind(val id: Int) {
    Heart(1),
    Kiss(2),
    Laugh(3),
    Fire(4),
    Tear(5),
    Blush(6),
    ;

    companion object {
        /** O(k) over the six kinds; null for anything else. */
        fun fromId(id: Int): ReactionKind? = entries.firstOrNull { it.id == id }
    }
}

/** Messages of the overlay channel (PROTOCOL.md section 9). Live only: never stored, never in the chat history. */
sealed interface OverlayMessage {
    /**
     * One floating reaction. [position] is where the sender showed it, as a percentage of the screen's width from the
     * start edge (1 to 100), or [OverlayCodec.NO_POSITION] to let the receiver choose.
     */
    data class Reaction(val kind: ReactionKind, val position: Int) : OverlayMessage

    /**
     * One on-screen line over a film (PROTOCOL.md section 9.2, ADR-113): text [OverlayText.isText] accepts. Sent only
     * to a partner that announced ProtocolFeatures.OVERLAY_TEXT. [toString] never shows the text (no content in logs).
     */
    class Text(val text: String) : OverlayMessage {
        override fun equals(other: Any?): Boolean = other is Text && other.text == text

        override fun hashCode(): Int = text.hashCode()

        override fun toString(): String = "Text(length=${text.length})"
    }
}

/**
 * Overlay channel codec (PROTOCOL.md section 9, ADR-090, ADR-113): one message per frame, its type byte first, then
 * exactly its body. Total: every input yields a message or a typed error, and nothing is allocated from a length on
 * the wire beyond its bound. O(1) per reaction ([REACTION_SIZE] bytes); O(1) per text too, since every text payload
 * is exactly [TEXT_MAX_SIZE] bytes (O(n) in that bound).
 */
object OverlayCodec {
    const val REACTION = 1
    const val REACTION_SIZE = 3
    const val NO_POSITION = 0
    const val MAX_POSITION = 100

    /**
     * On-screen text (ADR-113): the type byte, a length byte (1 to [OverlayText.MAX_BYTES]), that much UTF-8, then
     * zero bytes up to [OverlayText.MAX_BYTES] of text. Every text payload is exactly [TEXT_MAX_SIZE] bytes, so a
     * frame's size tells an observer only that a line went, never how long it was (SECURITY_AND_THREAT_MODEL.md
     * section 11 item 9).
     */
    const val TEXT = 2
    const val TEXT_MAX_SIZE = 2 + OverlayText.MAX_BYTES

    /** A 4 KiB overlay frame less the frame header, nonce and tag (PROTOCOL.md section 4). */
    const val MAX_PAYLOAD = 4096 - 12 - 24 - 16

    fun encode(message: OverlayMessage): Outcome<ByteArray> = when (message) {
        is OverlayMessage.Reaction -> if (message.position in NO_POSITION..MAX_POSITION) {
            Outcome.Success(
                WireWriter(REACTION_SIZE).u8(REACTION).u8(message.kind.id).u8(message.position).toByteArray(),
            )
        } else {
            failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        }
        is OverlayMessage.Text -> {
            val text = OverlayText.encode(message.text)
            if (text == null) {
                failure(ErrorCode.PROTOCOL_INVALID_FIELD)
            } else {
                try {
                    // The writer's buffer starts zeroed, so the rest after the text is the padding.
                    val writer = WireWriter(TEXT_MAX_SIZE).u8(TEXT).u8(text.size).bytes(text)
                    repeat(OverlayText.MAX_BYTES - text.size) { writer.u8(0) }
                    Outcome.Success(writer.toByteArray())
                } finally {
                    text.fill(0)
                }
            }
        }
    }

    /**
     * Total: empty or short input is PROTOCOL_TRUNCATED, an unknown type PROTOCOL_UNKNOWN_TYPE, an unknown kind, a
     * position above [MAX_POSITION], a text length of 0 or above [OverlayText.MAX_BYTES], malformed UTF-8, text
     * [OverlayText.isText] refuses or a nonzero padding byte PROTOCOL_INVALID_FIELD, a text payload shorter than
     * [TEXT_MAX_SIZE] PROTOCOL_TRUNCATED, anything after the body PROTOCOL_TRAILING_BYTES. Input longer than
     * [MAX_PAYLOAD] is refused before it is read.
     */
    fun decode(bytes: ByteArray): Outcome<OverlayMessage> {
        if (bytes.size > MAX_PAYLOAD) return failure(ErrorCode.PROTOCOL_OVERSIZE)
        return parseWire(bytes) { reader ->
            when (reader.u8()) {
                REACTION -> {
                    val kind = ReactionKind.fromId(reader.u8()) ?: invalid()
                    val position = reader.u8()
                    if (position > MAX_POSITION) invalid()
                    OverlayMessage.Reaction(kind, position)
                }
                TEXT -> {
                    val length = reader.u8()
                    if (length !in 1..OverlayText.MAX_BYTES) invalid()
                    // The whole padded body must be there before any of it is read: short is truncated.
                    if (reader.remaining < OverlayText.MAX_BYTES) throw WireException(ErrorCode.PROTOCOL_TRUNCATED)
                    val text = reader.utf8(length, 1, OverlayText.MAX_BYTES)
                    repeat(OverlayText.MAX_BYTES - length) { if (reader.u8() != 0) invalid() }
                    if (!OverlayText.isText(text)) invalid()
                    OverlayMessage.Text(text)
                }
                else -> throw WireException(ErrorCode.PROTOCOL_UNKNOWN_TYPE)
            }
        }
    }

    private fun invalid(): Nothing = throw WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
}
