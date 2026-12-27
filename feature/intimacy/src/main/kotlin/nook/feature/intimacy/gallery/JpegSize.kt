package nook.feature.intimacy.gallery

/** A JPEG's declared width and height in pixels. */
internal class PixelSize(val width: Int, val height: Int) {
    val longer: Int get() = maxOf(width, height)

    override fun toString(): String = "PixelSize(${width}x$height)"
}

/**
 * Reads the size a JPEG declares in its frame header (SOF0 to SOF15, not DHT, JPG or DAC) before anything decodes it,
 * so a photo that declares more pixels than [PhotoPrep.MAX_SIDE] is refused before a decoder allocates for it (ADR-121
 * item 2, CLAUDE.md rule 6: bounded before allocation). Total: a size or null for anything it cannot read (no start
 * marker, a segment past the end, scan data before a frame header, a zero side), never an exception. O(n) in the
 * header's length, no allocation but the result.
 */
internal object JpegSize {
    fun of(jpeg: ByteArray): PixelSize? {
        if (jpeg.size < 2 || u8(jpeg, 0) != MARK || u8(jpeg, 1) != SOI) return null
        var at = 2
        while (at < jpeg.size && u8(jpeg, at) == MARK) {
            // Fill bytes: any number of 0xFF before the marker code.
            while (at < jpeg.size && u8(jpeg, at) == MARK) at++
            val marker = if (at < jpeg.size) u8(jpeg, at++) else END
            val standalone = marker == TEM || marker in RST0..RST7
            if (!standalone) {
                val length = segmentLength(jpeg, at, marker)
                if (length < 0) return null
                if (isFrame(marker)) return frame(jpeg, at, length)
                at += length
            }
        }
        return null
    }

    /** The length of the segment whose length field starts at [at]; -1 for one that ends the header or is broken. */
    private fun segmentLength(jpeg: ByteArray, at: Int, marker: Int): Int {
        val ends = marker == SOS || marker == EOI || marker == SOI || marker == 0 || marker == END
        if (ends || at + LENGTH_SIZE > jpeg.size) return -1
        val length = u16(jpeg, at)
        return if (length < LENGTH_SIZE || at + length > jpeg.size) -1 else length
    }

    /** Length (2), precision (1), height (2), width (2). */
    private fun frame(jpeg: ByteArray, at: Int, length: Int): PixelSize? {
        if (length < FRAME_MIN) return null
        val height = u16(jpeg, at + HEIGHT_AT)
        val width = u16(jpeg, at + WIDTH_AT)
        return if (width == 0 || height == 0) null else PixelSize(width, height)
    }

    private fun isFrame(marker: Int): Boolean = marker in SOF0..SOF15 && marker != DHT && marker != JPG && marker != DAC

    private fun u8(bytes: ByteArray, at: Int): Int = bytes[at].toInt() and BYTE

    private fun u16(bytes: ByteArray, at: Int): Int = (u8(bytes, at) shl BITS) or u8(bytes, at + 1)

    private const val BYTE = 0xFF
    private const val BITS = 8
    private const val MARK = 0xFF
    private const val SOI = 0xD8
    private const val EOI = 0xD9
    private const val SOS = 0xDA
    private const val TEM = 0x01
    private const val RST0 = 0xD0
    private const val RST7 = 0xD7
    private const val SOF0 = 0xC0
    private const val SOF15 = 0xCF
    private const val DHT = 0xC4
    private const val JPG = 0xC8
    private const val DAC = 0xCC

    /** No marker code before the end of the bytes. */
    private const val END = -1
    private const val LENGTH_SIZE = 2
    private const val HEIGHT_AT = 3
    private const val WIDTH_AT = 5
    private const val FRAME_MIN = 7
}
