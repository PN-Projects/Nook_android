package nook.core.protocol.together

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.chat.MessageId
import nook.core.protocol.text.StrictUtf8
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
 * The one-tap check-ins (COUPLE_FEATURES.md B3, FR-LD-6, ADR-093). Closed like [PulsePattern]: a new kind needs a new
 * Together feature bit ([TogetherCodec.FEATURE_CHECK_INS] names the set below).
 */
enum class CheckInKind(val wire: Int) {
    Arrived(1),
    Home(2),
    GoingToBed(3),
    Awake(4),
    LeavingNow(5),
    ;

    companion object {
        /** O(1) over five values; null for anything else. */
        fun of(wire: Int): CheckInKind? = entries.firstOrNull { it.wire == wire }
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

    /**
     * A check-in (ADR-093): [kind] and an optional one-line [note] ("" for none; at most
     * [TogetherCodec.MAX_NOTE_CHARS] characters and [TogetherCodec.MAX_NOTE_BYTES] bytes of UTF-8, no control
     * characters). The note is the person's words: it never appears in toString, logs or notifications.
     */
    class CheckIn(
        val id: MessageId,
        val sentAtMillis: Long,
        val kind: CheckInKind,
        val note: String,
    ) : TogetherMessage {
        override fun equals(other: Any?): Boolean = other is CheckIn && other.id == id &&
            other.sentAtMillis == sentAtMillis && other.kind == kind && other.note == note

        override fun hashCode(): Int = id.hashCode()

        override fun toString(): String = "CheckIn"
    }

    /** "Call me when you're free" (COUPLE_FEATURES.md H3, FR-LD-12, ADR-093). A newer one replaces an older one. */
    class CallMe(val id: MessageId, val sentAtMillis: Long) : TogetherMessage {
        override fun equals(other: Any?): Boolean = other is CallMe && other.id == id &&
            other.sentAtMillis == sentAtMillis

        override fun hashCode(): Int = id.hashCode()

        override fun toString(): String = "CallMe"
    }

    /** The asker took back the [CallMe] named [request] (ADR-093). */
    class CallMeDone(val id: MessageId, val request: MessageId, val sentAtMillis: Long) : TogetherMessage {
        override fun equals(other: Any?): Boolean = other is CallMeDone && other.id == id &&
            other.request == request && other.sentAtMillis == sentAtMillis

        override fun hashCode(): Int = id.hashCode()

        override fun toString(): String = "CallMeDone"
    }

    /**
     * The Together features this phone speaks (ADR-093): a bit set, [TogetherCodec.FEATURE_CHECK_INS] and so on.
     * Sent first on every link. On the wire it is an [Ack] naming one reserved identifier that no phone ever makes
     * (its clock part is zero), so a build that predates it reads an Ack of nothing and ignores it; a phone sends a
     * message type above [TogetherCodec.BASE_TYPES] only after the partner announced the feature that defines it.
     */
    class Features(val bits: Long) : TogetherMessage {
        init {
            require(bits in 0..TogetherCodec.MAX_FEATURE_BITS) { "Invariant: features fit 32 bits" }
        }

        override fun equals(other: Any?): Boolean = other is Features && other.bits == bits

        override fun hashCode(): Int = bits.hashCode()

        override fun toString(): String = "Features"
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
 * | 4 | Features | an Ack of count 1 naming 00 00 00 00 00 00, "nookTF" (6e 6f 6f 6b 54 46), bits (u32) |
 * | 5 | CheckIn | id (16), sent (i64), kind (u8, 1 to 5), note length (u8, 0 to 200), note (strict UTF-8) |
 * | 6 | CallMe | id (16), sent (i64) |
 * | 7 | CallMeDone | id (16), request (16), sent (i64) |
 *
 * TalkReply flags: bit 0 is "free to talk", allowed only with answer 1 or 2; every other bit is 0. Types 5 to 7
 * (ADR-093) are sent only to a partner that announced [FEATURE_CHECK_INS] in a Features message on the current link: a
 * build that predates them refuses an unknown type as a broken partner (ADR-060), so they are never sent blind. A
 * check-in note has at most [MAX_NOTE_CHARS] code points and no control characters (one calm line).
 */
object TogetherCodec {
    const val MAX_COUNT = 50
    const val MAX_ACK_IDS = 16
    const val MAX_TIME = (1L shl 48) - 1

    /** The largest message: a full Ack. */
    const val MAX_MESSAGE = 2 + MAX_ACK_IDS * MessageId.SIZE

    /** A check-in note: one short line (ADR-093). The byte bound keeps the largest check-in in the 256-byte bucket. */
    const val MAX_NOTE_CHARS = 80
    const val MAX_NOTE_BYTES = 200

    /** The message types every Together build speaks (ADR-087); higher ones need a feature bit (ADR-093). */
    const val BASE_TYPES = 4

    /** Feature bit 0: check-ins, CallMe and CallMeDone (types 5 to 7). Other bits are reserved and sent as 0. */
    const val FEATURE_CHECK_INS = 1L

    /** What this build speaks, announced first on every link. */
    const val OWN_FEATURES = FEATURE_CHECK_INS
    const val MAX_FEATURE_BITS = 0xFFFF_FFFFL

    private const val PULSE = 1
    private const val TALK_ASK = 2
    private const val TALK_REPLY = 3
    private const val ACK = 4
    private const val CHECK_IN = 5
    private const val CALL_ME = 6
    private const val CALL_ME_DONE = 7
    private const val FREE_TO_TALK = 1
    private const val STAMPED = 1 + MessageId.SIZE + Long.SIZE_BYTES
    private const val PULSE_SIZE = STAMPED + 1 + 1
    private const val REPLY_SIZE = STAMPED + MessageId.SIZE + 1 + 1
    private const val CHECK_IN_HEAD = STAMPED + 1 + 1
    private const val DONE_SIZE = STAMPED + MessageId.SIZE
    private const val FEATURES_SIZE = 2 + MessageId.SIZE
    private const val ZERO_CLOCK = 6

    /** The reserved identifier's fixed part: a zero clock (no phone makes one) and the tag "nookTF". */
    private val FEATURES_PREFIX = ByteArray(ZERO_CLOCK) + "nookTF".toByteArray(Charsets.US_ASCII)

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
                ACK -> readAck(reader)
                CHECK_IN -> readCheckIn(reader)
                CALL_ME -> TogetherMessage.CallMe(reader.id(), reader.time())
                CALL_ME_DONE -> TogetherMessage.CallMeDone(reader.id(), reader.id(), reader.time())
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
        is TogetherMessage.CheckIn -> {
            checkTime(message.sentAtMillis)
            val note = noteBytes(message.note)
            WireWriter(CHECK_IN_HEAD + note.size).u8(CHECK_IN).bytes(message.id.bytes).i64(message.sentAtMillis)
                .u8(message.kind.wire).u8(note.size).bytes(note).toByteArray()
        }
        is TogetherMessage.CallMe -> {
            checkTime(message.sentAtMillis)
            WireWriter(STAMPED).u8(CALL_ME).bytes(message.id.bytes).i64(message.sentAtMillis).toByteArray()
        }
        is TogetherMessage.CallMeDone -> {
            checkTime(message.sentAtMillis)
            WireWriter(DONE_SIZE).u8(CALL_ME_DONE).bytes(message.id.bytes).bytes(message.request.bytes)
                .i64(message.sentAtMillis).toByteArray()
        }
        is TogetherMessage.Features ->
            WireWriter(FEATURES_SIZE).u8(ACK).u8(1).bytes(FEATURES_PREFIX).u32(message.bits).toByteArray()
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

    /** An Ack, or the Features message an Ack of the one reserved identifier carries. O(count). */
    private fun readAck(reader: WireReader): TogetherMessage {
        val ids = List(reader.ackCount()) { reader.id() }
        val only = ids.singleOrNull()?.bytes ?: return TogetherMessage.Ack(ids)
        if (!FEATURES_PREFIX.indices.all { only[it] == FEATURES_PREFIX[it] }) return TogetherMessage.Ack(ids)
        var bits = 0L
        for (i in FEATURES_PREFIX.size until MessageId.SIZE) {
            bits = (bits shl Byte.SIZE_BITS) or (only[i].toLong() and BYTE_MASK)
        }
        return TogetherMessage.Features(bits)
    }

    private fun readCheckIn(reader: WireReader): TogetherMessage.CheckIn {
        val id = reader.id()
        val sent = reader.time()
        val kind = CheckInKind.of(reader.u8()) ?: throw fieldError()
        val note = reader.utf8(reader.u8(), 0, MAX_NOTE_BYTES)
        if (!isNote(note)) throw fieldError()
        return TogetherMessage.CheckIn(id, sent, kind, note)
    }

    /** The note's strict UTF-8, or PROTOCOL_INVALID_FIELD for one the decoder would refuse. O(length). */
    private fun noteBytes(note: String): ByteArray {
        if (!isNote(note)) throw fieldError()
        val bytes = StrictUtf8.encode(note) ?: throw fieldError()
        if (bytes.size > MAX_NOTE_BYTES) throw fieldError()
        return bytes
    }

    /**
     * One calm line of at most [MAX_NOTE_CHARS] code points: no control characters (no line breaks, no bidi
     * overrides that could disguise it) and no unpaired surrogates. O(length).
     */
    fun isNote(note: String): Boolean {
        if (note.codePointCount(0, note.length) > MAX_NOTE_CHARS) return false
        var i = 0
        while (i < note.length) {
            val point = note.codePointAt(i)
            if (refused(point)) return false
            i += Character.charCount(point)
        }
        return true
    }

    /**
     * What the person typed, made into a note [isNote] accepts: refused characters dropped, the ends trimmed, then cut
     * at a character boundary to [MAX_NOTE_CHARS] characters and [MAX_NOTE_BYTES] bytes of UTF-8. O(length).
     */
    fun fitNote(typed: String): String {
        val out = StringBuilder(minOf(typed.length, MAX_NOTE_CHARS * 2))
        var chars = 0
        var bytes = 0
        val clean = typed.trim()
        var i = 0
        var full = false
        while (i < clean.length && chars < MAX_NOTE_CHARS && !full) {
            val point = clean.codePointAt(i)
            i += Character.charCount(point)
            val size = utf8Size(point)
            val keep = !refused(point)
            full = keep && bytes + size > MAX_NOTE_BYTES
            if (keep && !full) {
                out.appendCodePoint(point)
                chars++
                bytes += size
            }
        }
        return out.toString().trim()
    }

    private fun utf8Size(point: Int): Int = when {
        point < UTF8_ONE -> 1
        point < UTF8_TWO -> 2
        point < UTF8_THREE -> THREE_BYTES
        else -> FOUR_BYTES
    }

    private const val THREE_BYTES = 3
    private const val FOUR_BYTES = 4

    private const val UTF8_ONE = 0x80
    private const val UTF8_TWO = 0x800
    private const val UTF8_THREE = 0x10000

    private fun refused(point: Int): Boolean =
        Character.isISOControl(point) || point in BIDI_CONTROLS || Character.getType(point) in REFUSED_TYPES

    /** Embeddings, overrides and isolates (U+202A to U+202E, U+2066 to U+2069). */
    private val BIDI_CONTROLS = (0x202A..0x202E).toSet() + (0x2066..0x2069)

    /** Line and paragraph separators (a second line) and unpaired surrogates (no UTF-8 form). */
    private val REFUSED_TYPES = setOf(
        Character.LINE_SEPARATOR.toInt(),
        Character.PARAGRAPH_SEPARATOR.toInt(),
        Character.SURROGATE.toInt(),
    )
    private const val BYTE_MASK = 0xFFL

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
