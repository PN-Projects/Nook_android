// Byte offsets and field widths below are those of the format specifications cited in each KDoc.
@file:Suppress("MagicNumber")

package nook.core.media.strip

import java.io.ByteArrayOutputStream
import java.io.OutputStream

/**
 * WebP (RIFF container, RFC 9649). EXIF, XMP and ICCP chunks are dropped and their flags cleared in VP8X; the image
 * chunks (VP8, VP8L, ALPH, ANIM, ANMF) are copied unchanged. The RIFF size must be rewritten, so the cleaned file is
 * built in memory first: bounded by [maxBuffered] and by the RIFF size field. Unknown chunks are dropped too.
 */
internal object WebPStripper {
    private const val HEADER = 12
    private const val CHUNK_HEADER = 8
    private const val VP8X_ICC = 0x20
    private const val VP8X_EXIF = 0x08
    private const val VP8X_XMP = 0x04
    private val KEPT = setOf("VP8 ", "VP8L", "VP8X", "ALPH", "ANIM", "ANMF")

    fun strip(input: BoundedInput, out: OutputStream, maxBuffered: Long): Int {
        val header = input.exact(HEADER)
        val magic = String(header, 0, 4, Charsets.ISO_8859_1) + String(header, 8, 4, Charsets.ISO_8859_1)
        ensure(magic == "RIFFWEBP", "WebP signature")
        val riffSize = u32le(header, 4)
        if (riffSize < 4 || riffSize + CHUNK_HEADER > maxBuffered) throw TooLarge()
        val body = ByteArrayOutputStream()
        var left = riffSize - 4
        var removed = 0
        while (left > 0) {
            ensure(left >= CHUNK_HEADER, "chunk header")
            val chunk = input.exact(CHUNK_HEADER)
            val type = String(chunk, 0, 4, Charsets.ISO_8859_1)
            val size = u32le(chunk, 4)
            val padded = size + (size and 1)
            ensure(padded <= left - CHUNK_HEADER, "chunk size")
            left -= CHUNK_HEADER + padded
            if (type !in KEPT) {
                input.copy(padded, null)
                removed++
                continue
            }
            val data = input.exact(padded.toInt())
            if (type == "VP8X" && data.isNotEmpty()) {
                data[0] = (data[0].toInt() and (VP8X_ICC or VP8X_EXIF or VP8X_XMP).inv()).toByte()
            }
            body.write(chunk)
            body.write(data)
        }
        if (!input.atEnd()) removed++
        val cleaned = body.toByteArray()
        putU32le(header, 4, cleaned.size + 4L)
        out.write(header)
        out.write(cleaned)
        return removed
    }
}
