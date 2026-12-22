package nook.core.protocol.wire

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.text.StrictUtf8

/**
 * Raised only inside this module while a reader walks a frame; [parseWire] turns it into a typed failure, so no
 * exception ever crosses the module boundary (PROTOCOL.md section 1 rule 4). Stackless: malformed input is
 * expected and fuzzed, and must stay cheap.
 */
internal class WireException(val code: ErrorCode) : RuntimeException(null, null, false, false)

/**
 * Runs [block] over [bytes] and converts any [WireException] into a typed failure. When [requireEnd] is set, unread
 * bytes are PROTOCOL_TRAILING_BYTES. Total: every input yields a value or a typed error.
 */
internal fun <T> parseWire(bytes: ByteArray, requireEnd: Boolean = true, block: (WireReader) -> T): Outcome<T> =
    try {
        val reader = WireReader(bytes)
        val value = block(reader)
        if (requireEnd) reader.expectEnd()
        Outcome.Success(value)
    } catch (malformed: WireException) {
        failure(malformed.code)
    }

/**
 * Big-endian cursor over a byte array (PROTOCOL.md section 1 rule 1). Every read checks the remaining length first
 * and every variable-length read checks its declared maximum before allocating (rule 2). O(1) per fixed-size read,
 * O(n) per n-byte read.
 */
internal class WireReader(private val buffer: ByteArray, start: Int = 0, private val limit: Int = buffer.size) {
    private var position = start

    val remaining: Int get() = limit - position

    fun u8(): Int {
        need(1)
        return buffer[position++].toInt() and BYTE_MASK
    }

    fun u16(): Int {
        need(Short.SIZE_BYTES)
        val high = buffer[position].toInt() and BYTE_MASK
        val value = (high shl BYTE_BITS) or (buffer[position + 1].toInt() and BYTE_MASK)
        position += Short.SIZE_BYTES
        return value
    }

    fun u32(): Long {
        need(Int.SIZE_BYTES)
        var value = 0L
        repeat(Int.SIZE_BYTES) { value = (value shl BYTE_BITS) or (buffer[position++].toLong() and BYTE_MASK.toLong()) }
        return value
    }

    /** A 64-bit value read as signed; callers bound it explicitly (no unsigned values above 2^63 are defined). */
    fun i64(): Long {
        need(Long.SIZE_BYTES)
        var value = 0L
        repeat(
            Long.SIZE_BYTES
        ) { value = (value shl BYTE_BITS) or (buffer[position++].toLong() and BYTE_MASK.toLong()) }
        return value
    }

    /** Exactly [count] bytes; [count] is a compile-time constant of the layout, never a value from the wire. */
    fun fixed(count: Int): ByteArray {
        need(count)
        return buffer.copyOfRange(position, position + count).also { position += count }
    }

    /** [length] came from the wire: checked against [max] and the remaining bytes before anything is allocated. */
    fun bytes(length: Int, min: Int, max: Int): ByteArray {
        if (length < min || length > max) throw WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
        return fixed(length)
    }

    /** Strict UTF-8 (malformed sequences and unpaired surrogates rejected), bounded like [bytes]. */
    fun utf8(length: Int, min: Int, max: Int): String {
        if (length < min || length > max) throw WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
        need(length)
        val text = StrictUtf8.decode(buffer, position, length) ?: throw WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
        position += length
        return text
    }

    /** Advances over [count] bytes without copying them (ignored extensions from a newer minor version). */
    fun skip(count: Int) {
        need(count)
        position += count
    }

    fun skipZeros(count: Int) {
        need(count)
        for (i in position until position + count) {
            if (buffer[i].toInt() != 0) throw WireException(ErrorCode.PROTOCOL_MALFORMED)
        }
        position += count
    }

    fun expectEnd() {
        if (position != limit) throw WireException(ErrorCode.PROTOCOL_TRAILING_BYTES)
    }

    private fun need(count: Int) {
        if (count < 0 || count > remaining) throw WireException(ErrorCode.PROTOCOL_TRUNCATED)
    }
}

/**
 * Fixed-capacity big-endian writer. Encoders compute the exact size first, so overflowing is a programming error
 * (an invariant), not an input condition.
 */
internal class WireWriter(capacity: Int) {
    private val buffer = ByteArray(capacity)
    private var position = 0

    fun u8(value: Int): WireWriter {
        require(value in 0..UBYTE_MAX) { "Invariant: u8 out of range" }
        room(1)
        buffer[position++] = value.toByte()
        return this
    }

    fun u16(value: Int): WireWriter {
        require(value in 0..USHORT_MAX) { "Invariant: u16 out of range" }
        room(Short.SIZE_BYTES)
        buffer[position++] = (value ushr BYTE_BITS).toByte()
        buffer[position++] = value.toByte()
        return this
    }

    fun u32(value: Long): WireWriter {
        require(value in 0..UINT_MAX) { "Invariant: u32 out of range" }
        room(Int.SIZE_BYTES)
        for (shift in (Int.SIZE_BYTES - 1) downTo 0) buffer[position++] = (value ushr (shift * BYTE_BITS)).toByte()
        return this
    }

    fun i64(value: Long): WireWriter {
        room(Long.SIZE_BYTES)
        for (shift in (Long.SIZE_BYTES - 1) downTo 0) buffer[position++] = (value ushr (shift * BYTE_BITS)).toByte()
        return this
    }

    fun bytes(value: ByteArray): WireWriter {
        room(value.size)
        value.copyInto(buffer, position)
        position += value.size
        return this
    }

    /** The written bytes; the writer must have been sized exactly. */
    fun toByteArray(): ByteArray {
        check(position == buffer.size) { "Invariant: encoder size calculation" }
        return buffer
    }

    private fun room(count: Int) = check(count <= buffer.size - position) { "Invariant: encoder size calculation" }

    companion object {
        const val UBYTE_MAX = 0xFF
        const val USHORT_MAX = 0xFFFF
        const val UINT_MAX = 0xFFFF_FFFFL
    }
}

private const val BYTE_MASK = 0xFF
private const val BYTE_BITS = 8
