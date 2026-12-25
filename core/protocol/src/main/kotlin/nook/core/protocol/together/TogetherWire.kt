package nook.core.protocol.together

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.chat.MessageId
import nook.core.protocol.wire.WireException
import nook.core.protocol.wire.WireReader
import nook.core.protocol.wire.WireWriter
import nook.core.protocol.wire.parseWire

/**
 * The haptic pattern a "thinking of you" pulse asks for (COUPLE_FEATURES.md B4, FR-LD-7). A closed enumeration on
 * the wire (PROTOCOL.md section 10): a new pattern needs a new Caps feature bit.
 */
enum class PulsePattern(val wire: Int) {
    Tap(1),
    Heartbeat(2),
    Kiss(3),
    Knock(4),
    Hug(5),
    ;

    companion object {
        /** O(1) over five values; null for anything else. */
        fun of(wire: Int): PulsePattern? = entries.firstOrNull { it.wire == wire }
    }
}

/** The preset answers to "Can you talk?" (COUPLE_FEATURES.md A4, FR-LD-3). Closed, like [PulsePattern]. */
enum class TalkAnswer(val wire: Int) {
    Now(1),
    InTenMinutes(2),
    LaterTonight(3),
    CantToday(4),
    ;

    /** Only these two may say "Free to talk" (and only while the answerer shares presence, CLAUDE.md rule 11). */
    val mayBeFree: Boolean get() = this == Now || this == InTenMinutes

    companion object {
        fun of(wire: Int): TalkAnswer? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * Together signals (ADR-087, PROTOCOL.md section 14.1), carried as the payload of a Together chat message (type 14)
 * inside the chat ratchet, never under a static key (CLAUDE.md rule 19). Every signal but [Ack] names itself with a
 * [MessageId] so the receiver applies it once and acknowledges it after it is stored. Times are the sender's clock,
 * a hint for display only. Nothing here is content beyond a pattern or a preset answer; toString stays quiet anyway.
 */
sealed interface TogetherMessage {
    /** A pulse; [count] pulses of one pattern queued while apart travel as one (1 to [TogetherCodec.MAX_COUNT]). */
    class Pulse(
        val id: MessageId,
        val sentAtMillis: Long,
        val pattern: PulsePattern,
        val count: Int,
    ) : TogetherMessage {
        override fun equals(other: Any?): Boolean = other is Pulse && other.id == id &&
            other.sentAtMillis == sentAtMillis && other.pattern == pattern && other.count == count

        override fun hashCode(): Int = id.hashCode()

        override fun toString(): String = "Pulse"
    }

    /** "Can you talk?" */
    class TalkAsk(val id: MessageId, val sentAtMillis: Long) : TogetherMessage {
        override fun equals(other: Any?): Boolean = other is TalkAsk && other.id == id &&
            other.sentAtMillis == sentAtMillis

        override fun hashCode(): Int = id.hashCode()

        override fun toString(): String = "TalkAsk"
    }

    /**
     * The answer to the partner's [question]. [freeToTalk]: the answerer shares presence and lets this answer show as
     * "Free to talk"; set only with [TalkAnswer.mayBeFree].
     */
    class TalkReply(
        val id: MessageId,
        val question: MessageId,
        val sentAtMillis: Long,
        val answer: TalkAnswer,
        val freeToTalk: Boolean,
    ) : TogetherMessage {
        init {
            require(!freeToTalk || answer.mayBeFree) { "Invariant: free to talk only with Now or In ten minutes" }
        }

        override fun equals(other: Any?): Boolean = other is TalkReply && other.id == id &&
            other.question == question && other.sentAtMillis == sentAtMillis && other.answer == answer &&
            other.freeToTalk == freeToTalk

        override fun hashCode(): Int = id.hashCode()

        override fun toString(): String = "TalkReply"
    }

    /** These signals are stored on the sender of the Ack (1 to [TogetherCodec.MAX_ACK_IDS] identifiers). */
    class Ack(ids: List<MessageId>) : TogetherMessage {
        val ids: List<MessageId> = ids.toList()

        override fun equals(other: Any?): Boolean = other is Ack && other.ids == ids

        override fun hashCode(): Int = ids.hashCode()

        override fun toString(): String = "Ack(${ids.size})"
    }
}

/**
 * The Together codec (PROTOCOL.md section 14.1). Big-endian; every message has exactly its size (trailing bytes are
 * PROTOCOL_TRAILING_BYTES), an unknown type is PROTOCOL_UNKNOWN_TYPE, and an out-of-range field is
 * PROTOCOL_INVALID_FIELD. Total: any input yields a message or a typed error, never an exception. O(n) in the
 * message, at most [MAX_MESSAGE] bytes; nothing is allocated from an unchecked length.
 *
 * | Type | Name | Body after the type byte |
 * |------|------|--------------------------|
 * | 1 | Pulse | id (16), sent (i64, 0 to 2^48 - 1), pattern (u8, 1 to 5), count (u8, 1 to 50) |
 * | 2 | TalkAsk | id (16), sent (i64) |
 * | 3 | TalkReply | id (16), question (16), sent (i64), answer (u8, 1 to 4), flags (u8, below) |
 * | 4 | Ack | count (u8, 1 to 16), ids (16 each) |
 *
 * TalkReply flags: bit 0 is "free to talk", allowed only with answer 1 or 2; every other bit is 0.
 */
object TogetherCodec {
    const val MAX_COUNT = 50
    const val MAX_ACK_IDS = 16
    const val MAX_TIME = (1L shl 48) - 1

    /** The largest message: a full Ack. */
    const val MAX_MESSAGE = 2 + MAX_ACK_IDS * MessageId.SIZE

    private const val PULSE = 1
    private const val TALK_ASK = 2
    private const val TALK_REPLY = 3
    private const val ACK = 4
    private const val FREE_TO_TALK = 1
    private const val STAMPED = 1 + MessageId.SIZE + Long.SIZE_BYTES
    private const val PULSE_SIZE = STAMPED + 1 + 1
    private const val REPLY_SIZE = STAMPED + MessageId.SIZE + 1 + 1

    fun encode(message: TogetherMessage): Outcome<ByteArray> = try {
        Outcome.Success(encodeBody(message))
    } catch (invalid: WireException) {
        failure(invalid.code)
    }

    fun decode(bytes: ByteArray): Outcome<TogetherMessage> {
        if (bytes.size > MAX_MESSAGE) return failure(ErrorCode.PROTOCOL_OVERSIZE)
        return parseWire(bytes) { reader ->
            when (reader.u8()) {
                PULSE -> TogetherMessage.Pulse(reader.id(), reader.time(), reader.pattern(), reader.count())
                TALK_ASK -> TogetherMessage.TalkAsk(reader.id(), reader.time())
                TALK_REPLY -> readReply(reader)
                ACK -> TogetherMessage.Ack(List(reader.ackCount()) { reader.id() })
                else -> throw WireException(ErrorCode.PROTOCOL_UNKNOWN_TYPE)
            }
        }
    }

    private fun encodeBody(message: TogetherMessage): ByteArray = when (message) {
        is TogetherMessage.Pulse -> {
            checkTime(message.sentAtMillis)
            if (message.count !in 1..MAX_COUNT) throw fieldError()
            WireWriter(PULSE_SIZE).u8(PULSE).bytes(message.id.bytes).i64(message.sentAtMillis)
                .u8(message.pattern.wire).u8(message.count).toByteArray()
        }
        is TogetherMessage.TalkAsk -> {
            checkTime(message.sentAtMillis)
            WireWriter(STAMPED).u8(TALK_ASK).bytes(message.id.bytes).i64(message.sentAtMillis).toByteArray()
        }
        is TogetherMessage.TalkReply -> {
            checkTime(message.sentAtMillis)
            WireWriter(REPLY_SIZE).u8(TALK_REPLY).bytes(message.id.bytes).bytes(message.question.bytes)
                .i64(message.sentAtMillis).u8(message.answer.wire).u8(if (message.freeToTalk) FREE_TO_TALK else 0)
                .toByteArray()
        }
        is TogetherMessage.Ack -> {
            if (message.ids.size !in 1..MAX_ACK_IDS) throw fieldError()
            WireWriter(2 + message.ids.size * MessageId.SIZE).u8(ACK).u8(message.ids.size)
                .apply { message.ids.forEach { bytes(it.bytes) } }
                .toByteArray()
        }
    }

    private fun readReply(reader: WireReader): TogetherMessage.TalkReply {
        val id = reader.id()
        val question = reader.id()
        val sent = reader.time()
        val answer = TalkAnswer.of(reader.u8()) ?: throw fieldError()
        val free = when (reader.u8()) {
            0 -> false
            FREE_TO_TALK -> true
            else -> throw fieldError()
        }
        if (free && !answer.mayBeFree) throw fieldError()
        return TogetherMessage.TalkReply(id, question, sent, answer, free)
    }

    private fun checkTime(millis: Long) {
        if (millis !in 0..MAX_TIME) throw fieldError()
    }

    private fun WireReader.id(): MessageId = checkNotNull(MessageId.fromBytes(fixed(MessageId.SIZE)))

    private fun WireReader.time(): Long = i64().also(::checkTime)

    private fun WireReader.pattern(): PulsePattern = PulsePattern.of(u8()) ?: throw fieldError()

    private fun WireReader.count(): Int = u8().also { if (it !in 1..MAX_COUNT) throw fieldError() }

    private fun WireReader.ackCount(): Int = u8().also { if (it !in 1..MAX_ACK_IDS) throw fieldError() }

    private fun fieldError() = WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
}
