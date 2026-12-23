// Byte offsets and field widths below are those of the format specifications cited in each KDoc.
@file:Suppress("MagicNumber")

package nook.core.media.strip

import java.io.OutputStream

/**
 * ISO base media files: MP4, M4A, 3GP and QuickTime MOV (ISO/IEC 14496-12). Metadata boxes are turned into `free`
 * boxes of the same size with zeroed contents, so no offset in the sample tables moves and nothing is re-encoded:
 * - at the top level only the structural boxes in [KEPT_TOP_LEVEL] are kept; every other one (udta, meta, uuid such
 *   as XMP, Xtra, emsg and anything unknown) is neutralized: an allowlist, like the PNG and WebP strippers
 *   (security review M9);
 * - inside moov, trak and mdia, udta (location as ©xyz or 3GPP loci, device make and model, software), meta
 *   (QuickTime keys and ilst items such as com.apple.quicktime.location.ISO6709), uuid and Xtra are neutralized;
 * - a timed-metadata track (handler meta or camm: GoPro GPMF, Android camm, mebx) is refused, because its samples,
 *   which can be a GPS track, sit inside mdat where zeroing the box would leave them;
 * - the creation and modification times in mvhd, tkhd and mdhd are set to zero.
 * The moov box is processed in memory (bounded by maxBuffered); mdat and everything else stream through. Images in
 * this container family (HEIF, AVIF) are not handled here: they keep their pixels in a meta box.
 */
internal object IsoMediaStripper {
    private const val HEADER = 8
    private const val LARGE_HEADER = 16
    private const val FULL_BOX = 4
    private const val VERSION_1 = 1
    private val METADATA = setOf("udta", "meta", "uuid", "Xtra")
    private val CONTAINERS = setOf("moov", "trak", "mdia", "edts")
    private val TIMED = setOf("mvhd", "tkhd", "mdhd")
    private val IMAGE_BRANDS = setOf("heic", "heix", "heim", "heis", "hevc", "mif1", "msf1", "avif", "avis", "avci")
    private val TOP_LEVEL = setOf("ftyp", "moov", "mdat", "free", "skip", "wide", "pnot")
    private val KEPT_TOP_LEVEL = setOf("ftyp", "moov", "mdat", "free", "skip", "wide", "moof", "mfra", "sidx", "styp")
    private val METADATA_HANDLERS = setOf("meta", "camm")
    private val FREE = "free".toByteArray(Charsets.ISO_8859_1)

    fun looksLikeMovie(head: ByteArray): Boolean {
        if (head.size < HEADER + 4) return false
        val type = String(head, 4, 4, Charsets.ISO_8859_1)
        if (type == "ftyp") return String(head, 8, 4, Charsets.ISO_8859_1) !in IMAGE_BRANDS
        return type in TOP_LEVEL
    }

    /** One top-level box header; [body] is -1 for a box that runs to the end of the file. */
    private class Header(val bytes: ByteArray, val type: String, val size: Long, val body: Long)

    fun strip(input: BoundedInput, out: OutputStream, maxBuffered: Long): Int {
        var removed = 0
        while (!input.atEnd()) {
            val header = readHeader(input)
            when {
                header.type == "ftyp" -> copyBrands(input, out, header)
                header.type == "moov" -> removed += cleanMoov(input, out, header, maxBuffered)
                header.type !in KEPT_TOP_LEVEL -> {
                    out.write(header.bytes.copyOf().also { FREE.copyInto(it, 4) })
                    val length = if (header.body < 0) input.skipRest() else header.body.also { input.copy(it, null) }
                    writeZeros(out, length)
                    removed++
                }
                else -> {
                    out.write(header.bytes)
                    if (header.body < 0) input.copyRest(out) else input.copy(header.body, out)
                }
            }
        }
        return removed
    }

    private fun readHeader(input: BoundedInput): Header {
        val small = input.exact(HEADER)
        val sizeField = u32be(small, 0)
        val type = String(small, 4, 4, Charsets.ISO_8859_1)
        val large = if (sizeField == 1L) input.exact(HEADER) else null
        val bytes = if (large != null) small + large else small
        val size = when {
            large != null -> u64(large)
            sizeField == 0L -> -1L // To the end of the file.
            else -> sizeField
        }
        if (size != -1L && size < bytes.size) throw Malformed("box size")
        return Header(bytes, type, size, if (size == -1L) -1L else size - bytes.size)
    }

    /** The brands come first: an image brand is refused (HEIF keeps its pixels inside meta). */
    private fun copyBrands(input: BoundedInput, out: OutputStream, header: Header) {
        if (header.body !in 4..MAX_FTYP) throw Malformed("ftyp size")
        val brands = input.exact(header.body.toInt())
        if (String(brands, 0, 4, Charsets.ISO_8859_1) in IMAGE_BRANDS) throw Malformed("image brand")
        out.write(header.bytes)
        out.write(brands)
    }

    private fun cleanMoov(input: BoundedInput, out: OutputStream, header: Header, maxBuffered: Long): Int {
        if (header.body < 0 || header.size > maxBuffered) throw TooLarge()
        val box = header.bytes + input.exact(header.body.toInt())
        val removed = clean(box, 0, box.size)
        out.write(box)
        return removed
    }

    /** Cleans the boxes inside [box] from [start] to [end] in place; returns how many were neutralized. */
    private fun clean(box: ByteArray, start: Int, end: Int): Int {
        var removed = 0
        var at = start
        val (_, headerSize) = boxSize(box, at, end)
        // The outer box itself: walk its children (moov is the only caller-level box).
        at += headerSize
        while (at < end) {
            val (size, childHeader) = boxSize(box, at, end)
            val type = String(box, at + 4, 4, Charsets.ISO_8859_1)
            val childEnd = at + size
            when (type) {
                in METADATA -> {
                    FREE.copyInto(box, at + 4)
                    box.fill(0, at + childHeader, childEnd)
                    removed++
                }
                in CONTAINERS -> {
                    if (type == "trak" && handler(box, at, childEnd) in METADATA_HANDLERS) {
                        throw Malformed("timed metadata track")
                    }
                    removed += clean(box, at, childEnd)
                }
                in TIMED -> zeroTimes(box, at + childHeader, childEnd)
            }
            at = childEnd
        }
        return removed
    }

    /** The handler type of the trak box at [at] (mdia/hdlr), or null when it has none. */
    private fun handler(box: ByteArray, at: Int, end: Int): String? {
        val mdia = child(box, at, end, "mdia") ?: return null
        val hdlr = child(box, mdia.first, mdia.second, "hdlr") ?: return null
        val (_, header) = boxSize(box, hdlr.first, hdlr.second)
        // Full box header (4), pre_defined (4), then handler_type (4).
        val type = hdlr.first + header + FULL_BOX + 4
        if (hdlr.second - type < 4) throw Malformed("hdlr")
        return String(box, type, 4, Charsets.ISO_8859_1)
    }

    /** The (start, end) of the first child of [type] in the box at [at]. */
    private fun child(box: ByteArray, at: Int, end: Int, type: String): Pair<Int, Int>? {
        var child = at + boxSize(box, at, end).second
        while (child < end) {
            val (size, _) = boxSize(box, child, end)
            if (String(box, child + 4, 4, Charsets.ISO_8859_1) == type) return child to child + size
            child += size
        }
        return null
    }

    /** (size, header size) of the box at [at]; it must end inside [end]. */
    private fun boxSize(box: ByteArray, at: Int, end: Int): Pair<Int, Int> {
        if (end - at < HEADER) throw Malformed("box header")
        val small = u32be(box, at)
        val (size, header) = when (small) {
            1L -> {
                if (end - at < LARGE_HEADER) throw Malformed("large box header")
                u64(box.copyOfRange(at + HEADER, at + LARGE_HEADER)) to LARGE_HEADER
            }
            0L -> (end - at).toLong() to HEADER
            else -> small to HEADER
        }
        if (size < header || size > end - at) throw Malformed("box bounds")
        return size.toInt() to header
    }

    private fun zeroTimes(box: ByteArray, body: Int, end: Int) {
        if (end - body < FULL_BOX) throw Malformed("full box")
        val width = if (box[body].toInt() == VERSION_1) Long.SIZE_BYTES else Int.SIZE_BYTES
        val times = body + FULL_BOX
        if (end - times < 2 * width) throw Malformed("times")
        box.fill(0, times, times + 2 * width)
    }

    private fun writeZeros(out: OutputStream, length: Long) {
        val zeros = ByteArray(minOf(length, ZERO_CHUNK.toLong()).toInt())
        var left = length
        while (left > 0) {
            val n = minOf(left, zeros.size.toLong()).toInt()
            out.write(zeros, 0, n)
            left -= n
        }
    }

    private fun u64(b: ByteArray): Long {
        val value = (0 until Long.SIZE_BYTES).fold(0L) { acc, i -> (acc shl 8) or (b[i].toLong() and 0xFF) }
        if (value < 0) throw Malformed("box size")
        return value
    }

    private const val ZERO_CHUNK = 64 * 1024
    private const val MAX_FTYP = 4096L
}
