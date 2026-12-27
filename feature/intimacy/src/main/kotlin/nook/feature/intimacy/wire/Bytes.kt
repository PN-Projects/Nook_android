package nook.feature.intimacy.wire

import java.io.ByteArrayOutputStream

/** Big-endian writer for the feature's small fixed formats. O(n). */
internal class ByteWriter {
    private val out = ByteArrayOutputStream()

    fun u8(value: Int) = out.write(value and BYTE_MASK)

    fun u16(value: Int) {
        u8(value ushr Byte.SIZE_BITS)
        u8(value)
    }

    fun u32(value: Int) {
        u16(value ushr Short.SIZE_BITS)
        u16(value)
    }

    fun bytes(value: ByteArray) = out.write(value, 0, value.size)

    fun toByteArray(): ByteArray = out.toByteArray()

    private companion object {
        const val BYTE_MASK = 0xFF
    }
}

/** Total big-endian reader: every read past the end gives null, never an exception. O(1) per read. */
internal class ByteReader(private val data: ByteArray) {
    private var offset = 0

    val atEnd: Boolean get() = offset == data.size

    fun u8(): Int? = if (offset < data.size) data[offset++].toInt() and BYTE_MASK else null

    fun u16(): Int? {
        val high = u8() ?: return null
        val low = u8() ?: return null
        return (high shl Byte.SIZE_BITS) or low
    }

    /** An unsigned 32-bit value, as a Long so it is never negative. */
    fun u32(): Long? {
        val high = u16() ?: return null
        val low = u16() ?: return null
        return (high.toLong() shl Short.SIZE_BITS) or low.toLong()
    }

    /** True when every byte left is zero (padding); consumes them. O(remaining). */
    fun restIsZero(): Boolean {
        var zero = true
        while (offset < data.size) zero = zero and (data[offset++].toInt() == 0)
        return zero
    }

    fun bytes(count: Int): ByteArray? {
        if (count < 0 || count > data.size - offset) return null
        return data.copyOfRange(offset, offset + count).also { offset += count }
    }

    private companion object {
        const val BYTE_MASK = 0xFF
    }
}
