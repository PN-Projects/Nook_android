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
}

/**
 * Overlay channel codec (PROTOCOL.md section 9, ADR-090): one message per frame, its type byte first, then exactly its
 * body. Total: every input yields a message or a typed error, and nothing is allocated from a length on the wire
 * (there are none). O(1) per message: a reaction is [REACTION_SIZE] bytes.
 */
object OverlayCodec {
    const val REACTION = 1
    const val REACTION_SIZE = 3
    const val NO_POSITION = 0
    const val MAX_POSITION = 100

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
    }

    /**
     * Total: empty or short input is PROTOCOL_TRUNCATED, an unknown type PROTOCOL_UNKNOWN_TYPE, an unknown kind or a
     * position above [MAX_POSITION] PROTOCOL_INVALID_FIELD, anything after the body PROTOCOL_TRAILING_BYTES. Input
     * longer than [MAX_PAYLOAD] is refused before it is read.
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
                else -> throw WireException(ErrorCode.PROTOCOL_UNKNOWN_TYPE)
            }
        }
    }

    private fun invalid(): Nothing = throw WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
}
