package nook.core.history

import nook.core.crypto.primitive.Sha256
import nook.core.protocol.chat.MessageId
import nook.core.protocol.history.DayRange
import nook.core.protocol.history.HistoryCodec

/**
 * Day arithmetic for history checks (ADR-071). A message's day is the UTC day of the time inside its identifier, set
 * once by its sender, so both phones agree on it whatever their clocks say now. Identifiers sort by time as text, so
 * a day is a primary-key range: [floorText] of its first millisecond up to [floorText] of the next day's.
 */
internal object HistoryDays {
    const val DAY_MILLIS = 86_400_000L

    /** Seven text characters of an identifier: 35 bits, of which the top two are zero, so 33 bits of time. */
    const val PREFIX_LENGTH = 7
    private const val PREFIX_TIME_BITS = 33
    private const val TIME_BITS = 48
    private const val BASE32_BITS = 5
    private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    /** An identifier's random part: everything after its six bytes of time. */
    private const val RANDOM_BYTES = MessageId.SIZE - TIME_BITS / Byte.SIZE_BITS
    private val DOMAIN = "nook/v1/history/item".toByteArray(Charsets.US_ASCII)

    fun dayOf(millis: Long): Int = Math.floorDiv(millis, DAY_MILLIS).coerceIn(0, HistoryCodec.MAX_DAY.toLong()).toInt()

    fun startOf(day: Int): Long = day * DAY_MILLIS

    /** The smallest identifier text at [millis]: every message made at or after it sorts at or after this. */
    fun floorText(millis: Long): String = MessageId.of(millis.coerceAtLeast(0), ByteArray(RANDOM_BYTES)).text

    /**
     * The days a dirty prefix can touch (one, or two when its 33-second window spans midnight). Empty for text no
     * identifier starts with. O(1).
     */
    fun daysOfPrefix(prefix: String): List<Int> {
        if (prefix.length != PREFIX_LENGTH) return emptyList()
        var value = 0L
        for (char in prefix) {
            val digit = ALPHABET.indexOf(char)
            if (digit < 0) return emptyList()
            value = (value shl BASE32_BITS) or digit.toLong()
        }
        // Identifiers are written in upper case with the two top bits zero; anything else names no identifier.
        if (value shr PREFIX_TIME_BITS != 0L) return emptyList()
        val shift = TIME_BITS - PREFIX_TIME_BITS
        val first = value shl shift
        val last = first + (1L shl shift) - 1
        return listOf(dayOf(first), dayOf(last)).distinct()
    }

    /**
     * A text that sorts just below [id] with no identifier between the two, so "every identifier after it" starts at
     * [id] itself. O(1).
     */
    fun justBefore(id: String): String {
        val digit = ALPHABET.indexOf(id.last())
        return if (digit <= 0) id.dropLast(1) else id.dropLast(1) + ALPHABET[digit - 1]
    }

    /** 16 bytes of SHA-256 over a domain label and the identifier: what a digest XORs together. */
    fun itemHash(id: MessageId): ByteArray = Sha256.digest(DOMAIN, id.bytes).copyOf(HistoryCodec.HASH_SIZE)
}

/** A running digest: a count and the XOR of item hashes, so days combine into ranges in any order. */
internal class Digest(var count: Long = 0, val hash: ByteArray = ByteArray(HistoryCodec.HASH_SIZE)) {
    fun add(itemHash: ByteArray) {
        count++
        xor(itemHash)
    }

    fun add(other: Digest) {
        count += other.count
        xor(other.hash)
    }

    fun range(from: Int, to: Int): DayRange = DayRange(from, to, count.coerceAtMost(HistoryCodec.MAX_COUNT), hash)

    private fun xor(bytes: ByteArray) {
        for (i in hash.indices) hash[i] = (hash[i].toInt() xor bytes[i].toInt()).toByte()
    }
}
