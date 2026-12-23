// Byte offsets and field widths below are those of the format specifications cited in each KDoc.
@file:Suppress("MagicNumber")

package nook.core.media.strip

import java.io.OutputStream

/**
 * ISO base media files: MP4, M4A, 3GP and QuickTime MOV (ISO/IEC 14496-12). Every box is checked against an
 * allowlist, like the PNG and WebP strippers (security review M9, re-review M2). A box not on it is turned into a
 * `free` box of the same size with zeroed contents, so no offset in the sample tables moves and nothing is
 * re-encoded:
 * - at the top level only ftyp, moov and mdat keep their contents; padding (free, skip, wide) is zeroed and every
 *   other box (udta, meta, uuid such as XMP, Xtra, emsg, pnot and anything unknown) is neutralized;
 * - inside moov, trak, edts, mdia, minf, dinf and stbl only the children in [CHILDREN] are kept: udta (location as
 *   ©xyz or 3GPP loci, device make and model, software), meta (QuickTime keys such as
 *   com.apple.quicktime.location.ISO6709), uuid and anything unknown are neutralized;
 * - in stsd, each sample entry keeps only the codec boxes in [VIDEO_ENTRY] or [AUDIO_ENTRY], and a video entry's
 *   compressor name (often the encoder or camera model) is zeroed (security re-review round 3, M-A);
 * - in dref only self-contained `url ` and `alis` entries are accepted, their payload zeroed: an external reference
 *   names a path or a URL (a desktop alias can hold the user's folder);
 * - a track has exactly one mdia and one handler;
 * - only video and sound tracks are accepted. Any other track (timed metadata such as GoPro GPMF, Android camm or
 *   mebx, text, subtitles, timecode, hint) is refused, because its samples, which can be a GPS track or a reel name,
 *   sit inside mdat where zeroing the box would leave them;
 * - fragmented files (moof, mvex, sidx, styp, mfra) are refused: their per-fragment boxes are not walked;
 * - the creation and modification times in mvhd, tkhd and mdhd and the handler names in hdlr are set to zero.
 * The moov box is processed in memory (bounded by maxBuffered); mdat streams through. Images in this container
 * family (HEIF, AVIF) are not handled here: they keep their pixels in a meta box.
 */
internal object IsoMediaStripper {
    private const val HEADER = 8
    private const val LARGE_HEADER = 16
    private const val FULL_BOX = 4
    private const val VERSION_1 = 1
    private val CHILDREN = mapOf(
        "moov" to setOf("mvhd", "trak", "iods"),
        "trak" to setOf("tkhd", "tref", "edts", "mdia", "tapt"),
        "edts" to setOf("elst"),
        "mdia" to setOf("mdhd", "hdlr", "minf"),
        "minf" to setOf("vmhd", "smhd", "dinf", "stbl", "hdlr"),
        "dinf" to setOf("dref"),
        "stbl" to setOf(
            "stsd", "stts", "ctts", "cslg", "stss", "stps", "sdtp", "stsc", "stsz", "stz2", "stco", "co64", "sgpd",
            "sbgp", "subs",
        ),
    )

    /** Codec configuration a video sample entry may carry; anything else inside one is neutralized. */
    private val VIDEO_ENTRY = setOf(
        "avcC", "hvcC", "av1C", "vpcC", "esds", "colr", "pasp", "btrt", "clap", "fiel", "mdcv", "clli", "dvcC", "dvvC",
    )

    /** Codec configuration a sound sample entry may carry (wave is QuickTime's codec wrapper). */
    private val AUDIO_ENTRY = setOf("esds", "dOps", "dac3", "dec3", "dfLa", "alac", "chan", "btrt", "wave", "damr")

    /** Fields before a video sample entry's children, and the compressor name among them (ISO/IEC 14496-12 12.1.3). */
    private const val VISUAL_FIELDS = 78
    private const val COMPRESSOR_NAME = 42
    private const val COMPRESSOR_NAME_SIZE = 32

    /** Fields before a sound entry's children: version 0, then QuickTime's version 1 and 2 layouts (QTFF). */
    private const val AUDIO_FIELDS = 28
    private const val AUDIO_FIELDS_V1 = 44
    private const val AUDIO_FIELDS_V2 = 64
    private const val ENTRY_TABLE = 8
    private const val SELF_CONTAINED = 1
    private val TIMED = setOf("mvhd", "tkhd", "mdhd")
    private val FRAGMENTED = setOf("moof", "mvex", "sidx", "styp", "mfra")
    private val PADDING = setOf("free", "skip", "wide")
    private val KEPT_TOP_LEVEL = setOf("ftyp", "moov", "mdat")
    private val MEDIA_HANDLERS = setOf("vide", "soun")
    private val IMAGE_BRANDS = setOf("heic", "heix", "heim", "heis", "hevc", "mif1", "msf1", "avif", "avis", "avci")
    private val TOP_LEVEL = setOf("ftyp", "moov", "mdat", "free", "skip", "wide", "pnot")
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
                header.type in FRAGMENTED -> throw Malformed("fragmented")
                header.type !in KEPT_TOP_LEVEL -> {
                    out.write(header.bytes.copyOf().also { FREE.copyInto(it, 4) })
                    val length = if (header.body < 0) input.skipRest() else header.body.also { input.copy(it, null) }
                    writeZeros(out, length)
                    if (header.type !in PADDING) removed++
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
        val removed = clean(box, 0, box.size, "moov", null)
        out.write(box)
        return removed
    }

    /**
     * Cleans the children of the [parent] box that spans [start] to [end] of [box], in place; returns how many were
     * neutralized. [handler] is the enclosing track's (vide or soun), null above the tracks. O(n) in the box; depth is
     * bounded by [CHILDREN] (seven levels) plus the sample entries.
     */
    private fun clean(box: ByteArray, start: Int, end: Int, parent: String, handler: String?): Int {
        val allowed = CHILDREN.getValue(parent)
        var removed = 0
        val seen = HashSet<String>()
        var at = start + boxSize(box, start, end).second
        while (at < end) {
            val (size, childHeader) = boxSize(box, at, end)
            val type = String(box, at + 4, 4, Charsets.ISO_8859_1)
            val childEnd = at + size
            // A second mdia or handler could hide a track of another type behind the one checked.
            if ((type == "mdia" || type == "hdlr") && !seen.add(type)) throw Malformed("duplicate $type")
            when {
                type in FRAGMENTED -> throw Malformed("fragmented")
                type !in allowed -> removed += neutralize(box, at, childHeader, childEnd)
                type == "trak" -> {
                    val track = handler(box, at, childEnd)
                    if (track !in MEDIA_HANDLERS) throw Malformed("track type")
                    removed += clean(box, at, childEnd, type, track)
                }
                type in CHILDREN -> removed += clean(box, at, childEnd, type, handler)
                type in TIMED -> zeroTimes(box, at + childHeader, childEnd)
                type == "hdlr" -> zeroHandlerName(box, at + childHeader, childEnd)
                type == "stsd" -> removed += cleanSampleEntries(box, at + childHeader, childEnd, handler)
                type == "dref" -> cleanReferences(box, at + childHeader, childEnd)
            }
            at = childEnd
        }
        return removed
    }

    private fun neutralize(box: ByteArray, at: Int, header: Int, end: Int): Int {
        FREE.copyInto(box, at + 4)
        box.fill(0, at + header, end)
        return 1
    }

    /** The table of a full box with an entry count (stsd, dref): the entries start after version, flags and count. */
    private inline fun entries(box: ByteArray, body: Int, end: Int, each: (Int, Int, Int) -> Unit) {
        if (end - body < ENTRY_TABLE) throw Malformed("entry table")
        var at = body + ENTRY_TABLE
        while (at < end) {
            val (size, header) = boxSize(box, at, end)
            each(at, header, at + size)
            at += size
        }
    }

    /** Sample entries: the compressor name is zeroed and only codec configuration boxes stay. */
    private fun cleanSampleEntries(box: ByteArray, body: Int, end: Int, handler: String?): Int {
        var removed = 0
        entries(box, body, end) { at, header, entryEnd ->
            val fields = at + header
            val length = if (handler == "vide") VISUAL_FIELDS else soundFields(box, fields, entryEnd)
            if (entryEnd - fields < length) throw Malformed("sample entry")
            if (handler == "vide") {
                box.fill(0, fields + COMPRESSOR_NAME, fields + COMPRESSOR_NAME + COMPRESSOR_NAME_SIZE)
            }
            val children = fields + length
            val kept = if (handler == "vide") VIDEO_ENTRY else AUDIO_ENTRY
            var child = children
            while (entryEnd - child >= HEADER) {
                val (size, childHeader) = boxSize(box, child, entryEnd)
                if (String(box, child + 4, 4, Charsets.ISO_8859_1) !in kept) {
                    removed += neutralize(box, child, childHeader, child + size)
                }
                child += size
            }
            // QuickTime ends some entries with a 4-byte terminator: whatever is left is zeroed.
            box.fill(0, child, entryEnd)
        }
        return removed
    }

    /** How many bytes of fields come before a sound entry's children, by its QuickTime version. */
    private fun soundFields(box: ByteArray, fields: Int, end: Int): Int {
        if (end - fields < AUDIO_FIELDS) throw Malformed("sound entry")
        return when (u16(box, fields + 8)) {
            0 -> AUDIO_FIELDS
            1 -> AUDIO_FIELDS_V1
            2 -> AUDIO_FIELDS_V2
            else -> throw Malformed("sound entry version")
        }
    }

    /** Data references: only "the media is in this file" is accepted, with nothing else in the entry. */
    private fun cleanReferences(box: ByteArray, body: Int, end: Int) {
        entries(box, body, end) { at, header, entryEnd ->
            val type = String(box, at + 4, 4, Charsets.ISO_8859_1)
            val fields = at + header
            if (type != "url " && type != "alis") throw Malformed("data reference")
            if (entryEnd - fields < FULL_BOX) throw Malformed("data reference")
            if (box[fields + 3].toInt() and SELF_CONTAINED == 0) throw Malformed("external data")
            box.fill(0, fields + FULL_BOX, entryEnd)
        }
    }

    private fun u16(b: ByteArray, at: Int): Int = ((b[at].toInt() and 0xFF) shl 8) or (b[at + 1].toInt() and 0xFF)

    /** The handler name (after version, pre_defined, handler_type and 12 reserved bytes) can name a device or app. */
    private fun zeroHandlerName(box: ByteArray, body: Int, end: Int) {
        val name = body + FULL_BOX + 4 + 4 + 12
        if (name > end) throw Malformed("hdlr")
        box.fill(0, name, end)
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
