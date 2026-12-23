// Byte offsets and field widths below are those of the format specifications cited in each KDoc.
@file:Suppress("MagicNumber")

package nook.core.media.strip

import java.io.OutputStream

/**
 * JPEG (ITU T.81, with the JFIF and Exif conventions). Kept: every segment the decoder needs (frame and scan
 * headers, tables, restart intervals) and the entropy-coded data, byte for byte, so quality is unchanged. Removed:
 * - APP0 to APP15, except APP14 "Adobe", which only says how to convert colours and is needed to decode CMYK files.
 *   This drops Exif (location, device, times, the embedded thumbnail), XMP, ICC profiles, IPTC, JFIF thumbnails
 *   and maker data.
 * - COM (comments).
 * - Everything after EOI. Motion photos and some vendors append a video or a metadata trailer there.
 *
 * Dropping the ICC profile can shift colours slightly on wide-gamut photos: privacy wins (ADR-068). Streaming, O(1)
 * memory beyond one segment (at most 64 KiB by the format).
 */
internal object JpegStripper {
    private const val MARKER = 0xFF
    private const val SOI = 0xD8
    private const val EOI = 0xD9
    private const val SOS = 0xDA
    private const val TEM = 0x01
    private const val RST0 = 0xD0
    private const val RST7 = 0xD7
    private const val APP0 = 0xE0
    private const val APP14 = 0xEE
    private const val APP15 = 0xEF
    private const val COM = 0xFE
    private const val STUFFED = 0x00
    private val ADOBE = "Adobe".toByteArray(Charsets.US_ASCII)

    fun strip(input: BoundedInput, out: OutputStream): Int {
        if (input.byte() != MARKER || input.byte() != SOI) throw Malformed("no SOI")
        out.write(MARKER)
        out.write(SOI)
        var removed = 0
        var inScan = false
        while (true) {
            val marker = if (inScan) scanToMarker(input, out) else nextMarker(input)
            when {
                marker == EOI -> {
                    out.write(MARKER)
                    out.write(EOI)
                    // Whatever follows EOI is not part of the image (motion-photo videos, vendor trailers).
                    if (!input.atEnd()) removed++
                    return removed
                }
                marker in RST0..RST7 || marker == TEM -> {
                    // Standalone markers outside a scan carry no length.
                    out.write(MARKER)
                    out.write(marker)
                }
                else -> {
                    val length = input.byte() shl 8 or input.byte()
                    if (length < 2) throw Malformed("segment length")
                    val body = input.exact(length - 2)
                    if (dropped(marker, body)) {
                        removed++
                    } else {
                        out.write(MARKER)
                        out.write(marker)
                        out.write(length shr 8)
                        out.write(length and 0xFF)
                        out.write(body)
                    }
                    inScan = marker == SOS
                }
            }
        }
    }

    private fun dropped(marker: Int, body: ByteArray): Boolean = when (marker) {
        COM -> true
        APP14 -> !(body.size >= ADOBE.size && ADOBE.indices.all { body[it] == ADOBE[it] })
        in APP0..APP15 -> true
        else -> false
    }

    /** Between segments: fill bytes (0xFF repeated) may precede a marker; anything else is malformed. */
    private fun nextMarker(input: BoundedInput): Int {
        if (input.byte() != MARKER) throw Malformed("expected a marker")
        var marker = input.byte()
        while (marker == MARKER) marker = input.byte()
        if (marker == STUFFED) throw Malformed("stuffed byte outside a scan")
        return marker
    }

    /**
     * Copies entropy-coded data until a marker that ends it: 0xFF 0x00 (a stuffed byte) and restart markers belong
     * to the data and are copied; any other marker is returned to the segment loop.
     */
    private fun scanToMarker(input: BoundedInput, out: OutputStream): Int {
        while (true) {
            val b = input.byte()
            if (b != MARKER) {
                out.write(b)
                continue
            }
            var next = input.byte()
            while (next == MARKER) next = input.byte()
            if (next == STUFFED || next in RST0..RST7) {
                out.write(MARKER)
                out.write(next)
            } else {
                return next
            }
        }
    }
}
