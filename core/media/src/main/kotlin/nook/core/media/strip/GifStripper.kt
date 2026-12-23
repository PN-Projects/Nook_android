// Byte offsets and field widths below are those of the format specifications cited in each KDoc.
@file:Suppress("MagicNumber")

package nook.core.media.strip

import java.io.OutputStream

/**
 * GIF (87a and 89a). Kept: the screen descriptor, colour tables, images, graphic control extensions and the
 * NETSCAPE2.0 / ANIMEXTS1.0 looping extension. Dropped: comment and plain-text extensions, every other application
 * extension (XMP lives in one), and anything after the trailer. Streaming, O(1) memory.
 */
internal object GifStripper {
    private const val EXTENSION = 0x21
    private const val IMAGE = 0x2C
    private const val TRAILER = 0x3B
    private const val GRAPHIC_CONTROL = 0xF9
    private const val APPLICATION = 0xFF
    private const val HAS_TABLE = 0x80
    private const val TABLE_BITS = 0x07
    private const val SCREEN = 7
    private const val IMAGE_DESCRIPTOR = 9
    private const val APP_ID = 11
    private val LOOPING = setOf("NETSCAPE2.0", "ANIMEXTS1.0")

    fun strip(input: BoundedInput, out: OutputStream): Int {
        val header = input.exact(6)
        if (String(header, 0, 4, Charsets.ISO_8859_1) != "GIF8") throw Malformed("GIF signature")
        out.write(header)
        val screen = input.exact(SCREEN)
        out.write(screen)
        copyTable(input, out, screen[4].toInt())
        var removed = 0
        while (true) {
            when (val introducer = input.byte()) {
                TRAILER -> {
                    out.write(TRAILER)
                    if (!input.atEnd()) removed++
                    return removed
                }
                IMAGE -> {
                    out.write(IMAGE)
                    val descriptor = input.exact(IMAGE_DESCRIPTOR)
                    out.write(descriptor)
                    copyTable(input, out, descriptor[8].toInt())
                    out.write(input.byte()) // LZW minimum code size.
                    copyBlocks(input, out)
                }
                EXTENSION -> if (!extension(input, out)) removed++
                else -> throw Malformed("block $introducer")
            }
        }
    }

    /** True when the extension was kept. */
    private fun extension(input: BoundedInput, out: OutputStream): Boolean {
        val label = input.byte()
        val keep = when (label) {
            GRAPHIC_CONTROL -> {
                out.write(EXTENSION)
                out.write(label)
                true
            }
            APPLICATION -> {
                val size = input.byte()
                if (size != APP_ID) throw Malformed("application block size")
                val id = input.exact(APP_ID)
                val looping = String(id, Charsets.ISO_8859_1) in LOOPING
                if (looping) {
                    out.write(EXTENSION)
                    out.write(label)
                    out.write(size)
                    out.write(id)
                }
                looping
            }
            else -> false
        }
        copyBlocks(input, if (keep) out else null)
        return keep
    }

    private fun copyTable(input: BoundedInput, out: OutputStream, flags: Int) {
        if (flags and HAS_TABLE != 0) input.copy(3L * (2 shl (flags and TABLE_BITS)), out)
    }

    /** Data sub-blocks up to and including the zero-length terminator. */
    private fun copyBlocks(input: BoundedInput, out: OutputStream?) {
        while (true) {
            val size = input.byte()
            out?.write(size)
            if (size == 0) return
            input.copy(size.toLong(), out)
        }
    }
}
