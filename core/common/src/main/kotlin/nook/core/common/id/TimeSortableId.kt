package nook.core.common.id

import nook.core.common.error.ErrorCode
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import javax.inject.Inject

/**
 * A 128-bit, globally unique, time-sortable identifier (PROTOCOL.md section 6): 48 bits of Unix milliseconds followed
 * by 80 random bits. Ordering by ([high], [low]) matches creation time at millisecond resolution, which makes it the
 * keyset pagination key for chat history. Text form is 26 characters of Crockford base32.
 */
data class TimeSortableId(val high: Long, val low: Long) : Comparable<TimeSortableId> {

    /** Milliseconds since the Unix epoch encoded in the identifier. */
    val epochMillis: Long get() = high ushr RANDOM_HIGH_BITS

    override fun compareTo(other: TimeSortableId): Int {
        val first = java.lang.Long.compareUnsigned(high, other.high)
        return if (first != 0) first else java.lang.Long.compareUnsigned(low, other.low)
    }

    fun toBytes(): ByteArray = ByteArray(BYTE_SIZE).also { out ->
        for (i in 0 until Long.SIZE_BYTES) {
            out[i] = (high ushr (BYTE_BITS * (Long.SIZE_BYTES - 1 - i))).toByte()
            out[i + Long.SIZE_BYTES] = (low ushr (BYTE_BITS * (Long.SIZE_BYTES - 1 - i))).toByte()
        }
    }

    override fun toString(): String {
        val chars = CharArray(TEXT_LENGTH)
        // 130 bits of text space; the top two bits are always zero. Encode from the least significant end.
        var lo = low
        var hi = high
        for (i in TEXT_LENGTH - 1 downTo 0) {
            chars[i] = ALPHABET[(lo and FIVE_BIT_MASK).toInt()]
            lo = (lo ushr BASE32_BITS) or (hi shl (Long.SIZE_BITS - BASE32_BITS))
            hi = hi ushr BASE32_BITS
        }
        return String(chars)
    }

    companion object {
        const val BYTE_SIZE = 16
        const val TEXT_LENGTH = 26
        private const val RANDOM_HIGH_BITS = 16
        private const val BYTE_BITS = 8
        private const val BASE32_BITS = 5
        private const val FIVE_BIT_MASK = 0x1FL
        private const val BYTE_MASK = 0xFFL
        private const val RANDOM_HIGH_MASK = 0xFFFFL

        /** The first of 26 characters carries the top 3 of 130 bits, so it may only encode 0 to 7. */
        private const val FIRST_CHAR_MAX_VALUE = 7
        private const val MAX_EPOCH_MILLIS = (1L shl 48) - 1
        private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        private val DECODE: IntArray = IntArray(128) { -1 }.also { table ->
            ALPHABET.forEachIndexed { index, c ->
                table[c.code] = index
                table[c.lowercaseChar().code] = index
            }
        }

        /** Total parser for the 16-byte wire form. */
        fun fromBytes(bytes: ByteArray): Outcome<TimeSortableId> {
            if (bytes.size != BYTE_SIZE) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
            var high = 0L
            var low = 0L
            for (i in 0 until Long.SIZE_BYTES) {
                high = (high shl BYTE_BITS) or (bytes[i].toLong() and BYTE_MASK)
                low = (low shl BYTE_BITS) or (bytes[i + Long.SIZE_BYTES].toLong() and BYTE_MASK)
            }
            return Outcome.Success(TimeSortableId(high, low))
        }

        /** Total parser for the text form. Rejects wrong length, bad characters and values above 128 bits. */
        fun parse(text: String): Outcome<TimeSortableId> {
            if (text.length != TEXT_LENGTH) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
            val first = text[0].code
            // The first character carries only 3 meaningful bits (130 - 128 = 2 spare bits).
            if (first >= DECODE.size || DECODE[first] !in 0..FIRST_CHAR_MAX_VALUE) {
                return failure(
                    ErrorCode.PROTOCOL_INVALID_FIELD
                )
            }
            var high = 0L
            var low = 0L
            for (c in text) {
                val value = if (c.code < DECODE.size) DECODE[c.code] else -1
                if (value < 0) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
                high = (high shl BASE32_BITS) or (low ushr (Long.SIZE_BITS - BASE32_BITS))
                low = (low shl BASE32_BITS) or value.toLong()
            }
            return Outcome.Success(TimeSortableId(high, low))
        }

        internal fun create(epochMillis: Long, randomHigh: Long, randomLow: Long): TimeSortableId {
            val millis = epochMillis.coerceIn(0L, MAX_EPOCH_MILLIS)
            val high = (millis shl RANDOM_HIGH_BITS) or (randomHigh and RANDOM_HIGH_MASK)
            return TimeSortableId(high, randomLow)
        }
    }
}

/** Generates identifiers from the injected clock and secure random source. O(1) per identifier. */
class TimeSortableIdGenerator @Inject constructor(
    private val clock: NookClock,
    private val random: SecureRandomSource,
) {
    fun next(): TimeSortableId = TimeSortableId.create(clock.nowEpochMillis(), random.nextLong(), random.nextLong())
}
