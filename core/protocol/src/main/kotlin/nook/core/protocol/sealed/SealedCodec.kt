package nook.core.protocol.sealed

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.text.StrictUtf8
import nook.core.protocol.wire.WireException
import nook.core.protocol.wire.WireWriter
import nook.core.protocol.wire.parseWire

/** When a sealed letter opens (ADR-089, COUPLE_FEATURES.md C1). */
sealed interface RevealAt {
    /** One exact moment, the same for both phones: milliseconds since the Unix epoch. */
    data class Moment(val epochMillis: Long) : RevealAt

    /**
     * A wall-clock time with no zone, read in whatever zone the receiving phone is in when it checks: minutes since
     * 1970-01-01T00:00 as a local date and time ("Dec 31, 23:59 their time"). The sender never needs, and is never
     * sent, the partner's time zone.
     */
    data class LocalMinute(val minute: Long) : RevealAt
}

/**
 * One sealed letter as it is stored in the sealed collection (ADR-089): when it opens and its text. Content: never in
 * toString. Text only in this slice; a later kind (photo, voice, sticker) gets its own kind byte.
 */
class SealedLetter(val revealAt: RevealAt, val text: String) {
    override fun equals(other: Any?): Boolean =
        other is SealedLetter && other.revealAt == revealAt && other.text == text

    override fun hashCode(): Int = 31 * revealAt.hashCode() + text.hashCode()

    override fun toString(): String = "SealedLetter(redacted)"
}

/**
 * The value register of one sealed letter (PROTOCOL.md section 12.5, ADR-089). It travels inside shared-collection
 * operations, which ride the chat ratchet (rule 19), and is stored in the encrypted database on both phones.
 *
 * Layout, big-endian: version (u8, 1), kind (u8: 1 text), mode (u8: 1 moment, 2 local minute), time (i64: epoch
 * milliseconds for a moment, local minutes for a local minute, both within 2020-01-01 to 2200-01-01), text length
 * (u16, 1 to [MAX_TEXT_BYTES]), text (strict UTF-8). Nothing may follow. At most [MAX_SIZE] bytes, inside the shared
 * value limit of 2,048.
 *
 * Total: [decode] yields a letter or a typed error for any input and never throws. O(n) in the value's size both ways.
 */
object SealedCodec {
    /** The sealed collection's registered type (PROTOCOL.md section 12.5); stable forever. */
    const val COLLECTION_TYPE = 0x5E01

    /** The one item type of the collection: a letter. */
    const val ITEM_LETTER = 1

    const val VERSION = 1
    const val KIND_TEXT = 1
    const val MODE_MOMENT = 1
    const val MODE_LOCAL_MINUTE = 2

    /** Text bytes at most: keeps the whole value well inside one shared operation's 2,048 bytes. */
    const val MAX_TEXT_BYTES = 2000
    private const val HEADER = 1 + 1 + 1 + Long.SIZE_BYTES + Short.SIZE_BYTES
    const val MAX_SIZE = HEADER + MAX_TEXT_BYTES

    /** 2020-01-01T00:00:00Z: nothing is sealed before Nook existed. */
    const val MIN_EPOCH_MILLIS = 1_577_836_800_000L

    /** 2200-01-01T00:00:00Z: far enough for any letter, and far from any arithmetic overflow. */
    const val MAX_EPOCH_MILLIS = 7_258_118_400_000L
    private const val MILLIS_PER_MINUTE = 60_000L
    const val MIN_LOCAL_MINUTE = MIN_EPOCH_MILLIS / MILLIS_PER_MINUTE
    const val MAX_LOCAL_MINUTE = MAX_EPOCH_MILLIS / MILLIS_PER_MINUTE

    /**
     * The value bytes of [letter], or null when it cannot be sealed: empty text, text that is not well-formed UTF-8
     * (an unpaired surrogate), text over [MAX_TEXT_BYTES], or a time out of range. O(n).
     */
    fun encode(letter: SealedLetter): ByteArray? {
        val (mode, time) = when (val at = letter.revealAt) {
            is RevealAt.Moment -> MODE_MOMENT to at.epochMillis
            is RevealAt.LocalMinute -> MODE_LOCAL_MINUTE to at.minute
        }
        if (!inRange(mode, time)) return null
        val text = StrictUtf8.encode(letter.text) ?: return null
        if (text.isEmpty() || text.size > MAX_TEXT_BYTES) return null.also { text.fill(0) }
        return try {
            WireWriter(HEADER + text.size)
                .u8(VERSION)
                .u8(KIND_TEXT)
                .u8(mode)
                .i64(time)
                .u16(text.size)
                .bytes(text)
                .toByteArray()
        } finally {
            text.fill(0)
        }
    }

    /**
     * The letter in [bytes]. PROTOCOL_OVERSIZE over [MAX_SIZE]; PROTOCOL_UNSUPPORTED_VERSION for another version;
     * PROTOCOL_UNKNOWN_TYPE for a kind this build does not know (a newer phone's photo letter: skipped, never shown
     * wrong); PROTOCOL_INVALID_FIELD for an unknown mode, a time out of range or bad text; PROTOCOL_TRUNCATED and
     * PROTOCOL_TRAILING_BYTES for a short or long value.
     */
    fun decode(bytes: ByteArray): Outcome<SealedLetter> {
        if (bytes.size > MAX_SIZE) return failure(ErrorCode.PROTOCOL_OVERSIZE)
        return parseWire(bytes) { reader ->
            if (reader.u8() != VERSION) throw WireException(ErrorCode.PROTOCOL_UNSUPPORTED_VERSION)
            if (reader.u8() != KIND_TEXT) throw WireException(ErrorCode.PROTOCOL_UNKNOWN_TYPE)
            val mode = reader.u8()
            val time = reader.i64()
            if (!inRange(mode, time)) throw WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
            val text = reader.utf8(reader.u16(), 1, MAX_TEXT_BYTES)
            val at = if (mode == MODE_MOMENT) RevealAt.Moment(time) else RevealAt.LocalMinute(time)
            SealedLetter(at, text)
        }
    }

    private fun inRange(mode: Int, time: Long): Boolean = when (mode) {
        MODE_MOMENT -> time in MIN_EPOCH_MILLIS..MAX_EPOCH_MILLIS
        MODE_LOCAL_MINUTE -> time in MIN_LOCAL_MINUTE..MAX_LOCAL_MINUTE
        else -> false
    }
}
