package nook.feature.planner.doodle

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure

/**
 * The value bytes of one stroke item (ADR-115, PROTOCOL.md section 12.5, type 0x0206 item type 2). Nothing may
 * follow, at most [MAX_BYTES]:
 *
 * | Field | Bytes |
 * |-------|-------|
 * | version | u8 = 1 |
 * | style | u8: bits 0 to 2 the ink (0 to 7), bits 3 and 4 the pen width (0 Fine, 1 Medium, 2 Bold), bits 5 to 7 zero |
 * | count | varint, 1 to [MAX_POINTS] |
 * | first point | varint x (0 to 3071), varint y (0 to 4095) |
 * | each further point | zigzag varint dx, zigzag varint dy: the step from the point before |
 *
 * Varints are unsigned LEB128, least significant group first, and must be minimal (no trailing zero group), so one
 * stroke has exactly one encoding: `encode(decode(b)) == b` for every accepted `b`. Every point, the first and each
 * one reached by a step, must lie inside [BoardSpace].
 *
 * [decode] is total: any input gives a stroke or a typed error (PROTOCOL_OVERSIZE, PROTOCOL_TRUNCATED,
 * PROTOCOL_UNSUPPORTED_VERSION, PROTOCOL_INVALID_FIELD, PROTOCOL_MALFORMED for a non-minimal varint, or
 * PROTOCOL_TRAILING_BYTES), never an exception, and it allocates nothing sized by the input beyond [MAX_POINTS]
 * points. O(n) for n bytes, both ways.
 */
object StrokeCodec {
    const val VERSION = 1
    const val MAX_POINTS = 512
    const val MAX_BYTES = 2048

    /** Version, style, a one-byte count and a one-byte point. */
    private const val MIN_BYTES = 5
    private const val HEADER_BYTES = 2
    private const val INK_MASK = 0x07
    private const val WIDTH_SHIFT = 3
    private const val WIDTH_MASK = 0x03
    private const val RESERVED_MASK = 0xE0
    private const val BYTE_MASK = 0xFF
    private const val GROUP_BITS = 7
    private const val GROUP_MASK = 0x7F
    private const val MORE = 0x80

    /** Three groups hold 21 bits: more than any field may need, so a longer varint is refused without reading on. */
    private const val MAX_VARINT_BYTES = 3

    /** The bytes of [stroke]; PROTOCOL_OVERSIZE when they would pass [MAX_BYTES] (the shaper avoids this). */
    fun encode(stroke: Stroke): Outcome<ByteArray> {
        val size = encodedSize(stroke)
        if (size > MAX_BYTES) return failure(ErrorCode.PROTOCOL_OVERSIZE)
        val out = ByteArray(size)
        var at = 0
        out[at++] = VERSION.toByte()
        out[at++] = (stroke.ink or (stroke.width.ordinal shl WIDTH_SHIFT)).toByte()
        at = putVarint(out, at, stroke.size)
        at = putVarint(out, at, stroke.x(0))
        at = putVarint(out, at, stroke.y(0))
        for (i in 1 until stroke.size) {
            at = putVarint(out, at, zigzag(stroke.x(i) - stroke.x(i - 1)))
            at = putVarint(out, at, zigzag(stroke.y(i) - stroke.y(i - 1)))
        }
        check(at == size) { "Invariant: encoded size" }
        return Outcome.Success(out)
    }

    /** What [encode] would write for [stroke], without allocating. O(points). */
    fun encodedSize(stroke: Stroke): Int {
        var size = HEADER_BYTES + varintSize(stroke.size) + varintSize(stroke.x(0)) + varintSize(stroke.y(0))
        for (i in 1 until stroke.size) {
            size += varintSize(zigzag(stroke.x(i) - stroke.x(i - 1)))
            size += varintSize(zigzag(stroke.y(i) - stroke.y(i - 1)))
        }
        return size
    }

    fun decode(bytes: ByteArray): Outcome<Stroke> {
        headerProblem(bytes)?.let { return failure(it) }
        val style = bytes[1].toInt() and BYTE_MASK
        val widthIndex = (style shr WIDTH_SHIFT) and WIDTH_MASK
        val reader = Reader(bytes, HEADER_BYTES)
        val count = reader.varint()
        val countProblem = when {
            reader.error != null -> reader.error
            count == 0 -> ErrorCode.PROTOCOL_INVALID_FIELD
            count > MAX_POINTS -> ErrorCode.PROTOCOL_OVERSIZE
            // Every coordinate takes at least one byte: refuse a count the bytes cannot hold before allocating.
            bytes.size - reader.at < 2 * count -> ErrorCode.PROTOCOL_TRUNCATED
            else -> null
        }
        if (countProblem != null) return failure(countProblem)
        val xs = IntArray(count)
        val ys = IntArray(count)
        xs[0] = reader.varint()
        ys[0] = reader.varint()
        for (i in 1 until count) {
            xs[i] = xs[i - 1] + unzigzag(reader.varint())
            ys[i] = ys[i - 1] + unzigzag(reader.varint())
            if (reader.error != null || !inside(xs[i], ys[i])) break
        }
        val problem = reader.error ?: when {
            xs.indices.any { !inside(xs[it], ys[it]) } -> ErrorCode.PROTOCOL_INVALID_FIELD
            reader.at != bytes.size -> ErrorCode.PROTOCOL_TRAILING_BYTES
            else -> null
        }
        if (problem != null) return failure(problem)
        return Outcome.Success(Stroke(style and INK_MASK, PenWidth.entries[widthIndex], xs, ys))
    }

    /** The size, version and style checks, in that order; null when they pass. */
    private fun headerProblem(bytes: ByteArray): ErrorCode? {
        if (bytes.size > MAX_BYTES) return ErrorCode.PROTOCOL_OVERSIZE
        if (bytes.size < MIN_BYTES) return ErrorCode.PROTOCOL_TRUNCATED
        if ((bytes[0].toInt() and BYTE_MASK) != VERSION) return ErrorCode.PROTOCOL_UNSUPPORTED_VERSION
        val style = bytes[1].toInt() and BYTE_MASK
        val widthIndex = (style shr WIDTH_SHIFT) and WIDTH_MASK
        return if (style and RESERVED_MASK != 0 || widthIndex >= PenWidth.entries.size) {
            ErrorCode.PROTOCOL_INVALID_FIELD
        } else {
            null
        }
    }

    private fun inside(x: Int, y: Int): Boolean = x in 0 until BoardSpace.WIDTH && y in 0 until BoardSpace.HEIGHT

    private fun zigzag(value: Int): Int = (value shl 1) xor (value shr (Int.SIZE_BITS - 1))

    private fun unzigzag(value: Int): Int = (value ushr 1) xor -(value and 1)

    private fun varintSize(value: Int): Int {
        var size = 1
        var rest = value ushr GROUP_BITS
        while (rest != 0) {
            size++
            rest = rest ushr GROUP_BITS
        }
        return size
    }

    private fun putVarint(out: ByteArray, start: Int, value: Int): Int {
        var at = start
        var rest = value
        while (rest ushr GROUP_BITS != 0) {
            out[at++] = ((rest and GROUP_MASK) or MORE).toByte()
            rest = rest ushr GROUP_BITS
        }
        out[at++] = rest.toByte()
        return at
    }

    /** A cursor that records the first problem and then reads zeros, so callers check [error] once. */
    private class Reader(private val bytes: ByteArray, var at: Int) {
        var error: ErrorCode? = null
            private set

        fun varint(): Int {
            if (error != null) return 0
            var value = 0
            for (group in 0 until MAX_VARINT_BYTES) {
                if (at >= bytes.size) return fail(ErrorCode.PROTOCOL_TRUNCATED)
                val byte = bytes[at++].toInt() and BYTE_MASK
                value = value or ((byte and GROUP_MASK) shl (group * GROUP_BITS))
                if (byte and MORE == 0) {
                    // Minimal: a zero last group after the first means the same value fits in fewer bytes.
                    return if (group > 0 && byte == 0) fail(ErrorCode.PROTOCOL_MALFORMED) else value
                }
            }
            return fail(ErrorCode.PROTOCOL_INVALID_FIELD)
        }

        private fun fail(code: ErrorCode): Int {
            error = code
            return 0
        }
    }
}
