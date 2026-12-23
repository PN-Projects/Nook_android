// Byte offsets and field widths below are those of the format specifications cited in each KDoc.
@file:Suppress("MagicNumber")

package nook.core.media.strip

import java.io.OutputStream

/**
 * PNG (ISO/IEC 15948) and APNG. Chunks are copied only when they are on a fixed allowlist of what drawing needs:
 * the critical chunks, transparency, colour space hints without a profile, and APNG animation. Everything else is
 * dropped, including text (tEXt, iTXt, zTXt), eXIf, tIME, iCCP, pHYs and private chunks. Nothing after IEND is kept.
 * Chunk CRCs are copied as they are (the chunk bytes are unchanged). Streaming, O(1) memory beyond one buffer.
 */
internal object PngStripper {
    private val SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    private val KEPT = setOf(
        "IHDR", "PLTE", "IDAT", "IEND", "tRNS", "gAMA", "cHRM", "sRGB", "sBIT", "acTL", "fcTL", "fdAT",
    )
    private const val MAX_CHUNK = 0x7FFF_FFFFL
    private const val CRC = 4

    fun strip(input: BoundedInput, out: OutputStream): Int {
        val signature = input.exact(SIGNATURE.size)
        ensure(signature.contentEquals(SIGNATURE), "PNG signature")
        out.write(signature)
        var removed = 0
        var first = true
        while (true) {
            val header = input.exact(8)
            val length = u32be(header, 0)
            ensure(length <= MAX_CHUNK, "chunk length")
            val type = String(header, 4, 4, Charsets.ISO_8859_1)
            ensure(type.all { it in 'A'..'Z' || it in 'a'..'z' }, "chunk type")
            ensure(!first || type == "IHDR", "IHDR first")
            first = false
            if (type in KEPT) {
                out.write(header)
                input.copy(length + CRC, out)
            } else {
                input.copy(length + CRC, null)
                removed++
            }
            if (type == "IEND") {
                if (!input.atEnd()) removed++
                return removed
            }
        }
    }
}
