// Byte offsets and field widths below are those of the WebP container specification and RFC 6386.
@file:Suppress("MagicNumber")

package nook.core.stickers.webp

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.stickers.StickerLimits

/**
 * One still image as an encoder wrote it: the bitstream (a `VP8 ` or `VP8L` payload) and, for lossy images with
 * transparency, the `ALPH` payload. Metadata chunks the encoder may have added (ICC profile, EXIF, XMP) are not kept.
 */
class WebPImage internal constructor(
    val width: Int,
    val height: Int,
    val lossless: Boolean,
    internal val alpha: ByteArray?,
    internal val bitstream: ByteArray,
) {
    /** Bytes this image takes as chunks inside a container. */
    val chunkBytes: Int
        get() = WebPContainer.chunkSize(bitstream.size) + (alpha?.let { WebPContainer.chunkSize(it.size) } ?: 0)

    override fun toString(): String = "WebPImage(${width}x$height)"
}

/** What a canonical sticker file holds; [durationMs] and [frames] are 0 and 1 for a static sticker. */
data class WebPInfo(
    val width: Int,
    val height: Int,
    val animated: Boolean,
    val frames: Int,
    val durationMs: Int,
    val hasAlpha: Boolean,
)

/**
 * The WebP container (RIFF) as stickers use it (STICKERS.md section 2, ADR-070).
 *
 * [inspect] is the total check every sticker file passes before it is kept or shown, whoever made it: a value or a
 * typed error for any input, never an exception, O(n) in the file size with no allocation proportional to it. It
 * accepts exactly the canonical forms [still] and [AnimationWriter] produce: no metadata chunks (EXIF, XMP, ICC), no
 * unknown chunks, a canvas within [StickerLimits.CANVAS], at most [StickerLimits.MAX_FRAMES] frames lasting at most
 * [StickerLimits.MAX_DURATION_MS] in all, each at least [StickerLimits.MIN_FRAME_MS].
 *
 * [image] takes an encoder's output apart (the platform encoder writes one still image per call), keeping only the
 * image data, so the canonical file carries no personal metadata whatever the encoder added.
 */
object WebPContainer {
    private const val RIFF_HEADER = 12
    private const val CHUNK_HEADER = 8
    private const val VP8X_SIZE = 10
    private const val ANIM_SIZE = 6
    private const val ANMF_HEADER = 16
    private const val VP8_MIN = 10
    private const val VP8L_MIN = 5
    private const val VP8L_SIGNATURE = 0x2F
    private const val VP8_KEY_FRAME_MASK = 1
    private const val VP8_START_0 = 0x9D
    private const val VP8_START_1 = 0x01
    private const val VP8_START_2 = 0x2A
    private const val DIMENSION_BITS = 14
    private const val DIMENSION_MASK = (1 shl DIMENSION_BITS) - 1
    private const val VP8L_VERSION_SHIFT = 29
    private const val ALPH_RESERVED_MASK = 0xC0
    private const val ALPH_COMPRESSION_MASK = 0x03
    private const val ALPH_MAX_COMPRESSION = 1

    // VP8X flags (WebP container specification): reserved bits must be zero.
    internal const val FLAG_ANIMATION = 0x02
    private const val FLAG_XMP = 0x04
    private const val FLAG_EXIF = 0x08
    internal const val FLAG_ALPHA = 0x10
    private const val FLAG_ICC = 0x20
    private const val FLAGS_RESERVED = 0xC1
    private const val ANMF_FLAGS_RESERVED = 0xFC

    /** RIFF chunk count bound: header chunks plus one per frame; anything longer is refused before it is walked. */
    private const val MAX_CHUNKS = StickerLimits.MAX_FRAMES + 4

    internal const val U24_MAX = 0xFFFFFF
    private const val BYTE = 0xFF

    internal fun chunkSize(payload: Int): Int = CHUNK_HEADER + payload + (payload and 1)

    /** The canonical check (see the class description). MEDIA_UNSUPPORTED_FORMAT or MEDIA_SIZE_LIMIT_EXCEEDED. */
    fun inspect(bytes: ByteArray): Outcome<WebPInfo> {
        if (bytes.size > StickerLimits.ANIMATED_CAP_BYTES) return failure(ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED)
        val chunks = chunks(bytes, strict = true) ?: return unsupported()
        val first = chunks.firstOrNull() ?: return unsupported()
        val single = chunks.size == 1
        val info = when {
            first.fourCc == VP8 && single -> lossy(bytes, first)?.let { still(it.first, it.second, alpha = false) }
            first.fourCc == VP8L && single -> lossless(bytes, first)?.let { still(it.first, it.second, it.third) }
            first.fourCc == VP8X -> extended(bytes, chunks)
            else -> null
        } ?: return unsupported()
        val cap = StickerLimits.capBytes(info.animated)
        return if (bytes.size > cap) failure(ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED) else Outcome.Success(info)
    }

    /** One still image out of an encoder's output (see the class description). MEDIA_UNSUPPORTED_FORMAT otherwise. */
    fun image(encoded: ByteArray): Outcome<WebPImage> {
        val chunks = chunks(encoded, strict = false) ?: return unsupported()
        var alpha: Chunk? = null
        var stream: Chunk? = null
        for (chunk in chunks) {
            when (chunk.fourCc) {
                ALPH -> {
                    if (alpha != null) return unsupported()
                    alpha = chunk
                }
                VP8, VP8L -> {
                    if (stream != null) return unsupported()
                    stream = chunk
                }
                ANIM, ANMF -> return unsupported()
                // VP8X, ICCP, EXIF, XMP and anything else carry no pixels: dropped.
            }
        }
        val bitstream = stream ?: return unsupported()
        val lossless = bitstream.fourCc == VP8L
        val size = if (lossless) {
            lossless(encoded, bitstream)?.let { it.first to it.second }
        } else {
            lossy(encoded, bitstream)
        }
        val alphaOk = alpha == null || (!lossless && validAlpha(encoded, alpha))
        if (size == null || !alphaOk) return unsupported()
        return Outcome.Success(
            WebPImage(size.first, size.second, lossless, alpha?.payload(encoded), bitstream.payload(encoded)),
        )
    }

    /** The canonical static file for [image]: VP8L alone, VP8 alone, or VP8X with ALPH and VP8 for transparency. */
    fun still(image: WebPImage): ByteArray {
        val writer = ChunkWriter(RIFF_HEADER + VP8X_SIZE + CHUNK_HEADER + image.chunkBytes)
        writer.riff()
        if (image.alpha != null) {
            writer.chunk(VP8X, vp8x(FLAG_ALPHA, image.width, image.height))
            writer.chunk(ALPH, image.alpha)
        }
        writer.chunk(if (image.lossless) VP8L else VP8, image.bitstream)
        return writer.finish()
    }

    internal fun vp8x(flags: Int, width: Int, height: Int): ByteArray = ByteArray(VP8X_SIZE).also {
        it[0] = flags.toByte()
        putU24(it, 4, width - 1)
        putU24(it, 7, height - 1)
    }

    internal fun putU24(target: ByteArray, at: Int, value: Int) {
        target[at] = (value and BYTE).toByte()
        target[at + 1] = (value shr 8 and BYTE).toByte()
        target[at + 2] = (value shr 16 and BYTE).toByte()
    }

    // ---- Parsing ----------------------------------------------------------------------------------------------------

    internal class Chunk(val fourCc: Int, val offset: Int, val size: Int) {
        fun payload(source: ByteArray): ByteArray = source.copyOfRange(offset, offset + size)
    }

    /**
     * The top-level chunks, or null when the RIFF structure is broken. Strict: the RIFF size must match exactly, and
     * every odd chunk carries its padding byte. O(chunks), at most [MAX_CHUNKS].
     */
    private fun chunks(bytes: ByteArray, strict: Boolean): List<Chunk>? {
        if (bytes.size < RIFF_HEADER || u32(bytes, 0) != RIFF || u32(bytes, 8) != WEBP) return null
        val declared = u32(bytes, 4).toLong() and 0xFFFFFFFFL
        val end = if (strict) {
            if (declared != (bytes.size - CHUNK_HEADER).toLong()) return null
            bytes.size
        } else {
            if (declared + CHUNK_HEADER > bytes.size || declared < RIFF_HEADER - CHUNK_HEADER) return null
            (declared + CHUNK_HEADER).toInt()
        }
        return walk(bytes, RIFF_HEADER, end, strict)
    }

    private fun walk(bytes: ByteArray, start: Int, end: Int, strict: Boolean): List<Chunk>? {
        val found = ArrayList<Chunk>()
        var at = start
        while (at < end) {
            if (found.size == MAX_CHUNKS || end - at < CHUNK_HEADER) return null
            val size = u32(bytes, at + 4).toLong() and 0xFFFFFFFFL
            val payload = at + CHUNK_HEADER
            if (size > end - payload) return null
            found += Chunk(u32(bytes, at), payload, size.toInt())
            val next = payload + size.toInt()
            at = when {
                size % 2 == 0L -> next
                next < end -> next + 1
                // An encoder may leave out the final padding byte; a canonical file never does.
                next == end && !strict -> next
                else -> return null
            }
        }
        return found
    }

    /** The VP8X header: flags, then the canvas width and height; null when it is not canonical. */
    private class Header(val flags: Int, val width: Int, val height: Int) {
        val alpha: Boolean get() = flags and FLAG_ALPHA != 0
        val animated: Boolean get() = flags and FLAG_ANIMATION != 0
    }

    private fun header(bytes: ByteArray, chunk: Chunk): Header? {
        if (chunk.size != VP8X_SIZE) return null
        val flags = bytes[chunk.offset].toInt() and BYTE
        // Metadata flags are refused: a canonical sticker carries no ICC profile, EXIF or XMP.
        if (flags and (FLAGS_RESERVED or FLAG_ICC or FLAG_EXIF or FLAG_XMP) != 0) return null
        if (u24(bytes, chunk.offset + 1) != 0) return null
        val width = u24(bytes, chunk.offset + 4) + 1
        val height = u24(bytes, chunk.offset + 7) + 1
        val fits = width <= StickerLimits.CANVAS && height <= StickerLimits.CANVAS
        return if (fits) Header(flags, width, height) else null
    }

    private fun extended(bytes: ByteArray, chunks: List<Chunk>): WebPInfo? {
        val header = header(bytes, chunks[0]) ?: return null
        val rest = chunks.subList(1, chunks.size)
        if (!header.animated) {
            val (w, h) = image(bytes, rest, header.alpha) ?: return null
            return if (w == header.width && h == header.height) {
                WebPInfo(w, h, false, 1, 0, header.alpha)
            } else {
                null
            }
        }
        return animation(bytes, header, rest)
    }

    private fun animation(bytes: ByteArray, header: Header, rest: List<Chunk>): WebPInfo? {
        val width = header.width
        val height = header.height
        val alphaFlag = header.alpha
        val anim = rest.firstOrNull()
        val frames = rest.drop(1)
        val wellFormed = anim != null && anim.fourCc == ANIM && anim.size == ANIM_SIZE &&
            frames.size in 1..StickerLimits.MAX_FRAMES && frames.all { it.fourCc == ANMF }
        if (!wellFormed) return null
        var total = 0
        for (frame in frames) {
            total += frame(bytes, frame, width, height, alphaFlag) ?: return null
            if (total > StickerLimits.MAX_DURATION_MS) return null
        }
        return WebPInfo(width, height, true, frames.size, total, alphaFlag)
    }

    /** The duration of one ANMF frame that fits the canvas, or null. */
    private fun frame(bytes: ByteArray, frame: Chunk, width: Int, height: Int, alphaFlag: Boolean): Int? {
        if (frame.size < ANMF_HEADER) return null
        val at = frame.offset
        val x = u24(bytes, at) * 2
        val y = u24(bytes, at + 3) * 2
        val w = u24(bytes, at + 6) + 1
        val h = u24(bytes, at + 9) + 1
        val duration = u24(bytes, at + 12)
        val flags = bytes[at + 15].toInt() and BYTE
        if (flags and ANMF_FLAGS_RESERVED != 0 || x + w > width || y + h > height) return null
        if (duration < StickerLimits.MIN_FRAME_MS) return null
        val inner = walk(bytes, at + ANMF_HEADER, at + frame.size, strict = true) ?: return null
        val (fw, fh) = image(bytes, inner, alphaFlag) ?: return null
        return if (fw == w && fh == h) duration else null
    }

    /** The size of one image's chunks: ALPH then VP8, or VP8L, and nothing else. */
    private fun image(bytes: ByteArray, chunks: List<Chunk>, alphaFlag: Boolean): Pair<Int, Int>? = when {
        chunks.size == 1 && chunks[0].fourCc == VP8L -> lossless(bytes, chunks[0])
            ?.takeIf { alphaFlag || !it.third }?.let { it.first to it.second }
        chunks.size == 1 && chunks[0].fourCc == VP8 -> lossy(bytes, chunks[0])
        chunks.size == 2 && chunks[0].fourCc == ALPH && chunks[1].fourCc == VP8 && alphaFlag ->
            if (validAlpha(bytes, chunks[0])) lossy(bytes, chunks[1]) else null
        else -> null
    }

    private fun validAlpha(bytes: ByteArray, chunk: Chunk): Boolean {
        if (chunk.size < 2) return false
        val header = bytes[chunk.offset].toInt() and BYTE
        return header and ALPH_RESERVED_MASK == 0 && header and ALPH_COMPRESSION_MASK <= ALPH_MAX_COMPRESSION
    }

    /** Width and height of a VP8 key frame, or null (VP8 frame header, RFC 6386 section 9.1). */
    private fun lossy(bytes: ByteArray, chunk: Chunk): Pair<Int, Int>? {
        if (chunk.size < VP8_MIN) return null
        val at = chunk.offset
        if (bytes[at].toInt() and VP8_KEY_FRAME_MASK != 0) return null
        if (bytes[at + 3].toInt() and BYTE != VP8_START_0 || bytes[at + 4].toInt() and BYTE != VP8_START_1 ||
            bytes[at + 5].toInt() and BYTE != VP8_START_2
        ) {
            return null
        }
        val width = u16(bytes, at + 6) and DIMENSION_MASK
        val height = u16(bytes, at + 8) and DIMENSION_MASK
        return if (width in 1..StickerLimits.CANVAS && height in 1..StickerLimits.CANVAS) width to height else null
    }

    /** Width, height and the alpha hint of a VP8L image header, or null. */
    private fun lossless(bytes: ByteArray, chunk: Chunk): Triple<Int, Int, Boolean>? {
        if (chunk.size < VP8L_MIN || bytes[chunk.offset].toInt() and BYTE != VP8L_SIGNATURE) return null
        val bits = u32(bytes, chunk.offset + 1)
        if (bits ushr VP8L_VERSION_SHIFT != 0) return null
        val width = (bits and DIMENSION_MASK) + 1
        val height = (bits ushr DIMENSION_BITS and DIMENSION_MASK) + 1
        val alpha = bits ushr (2 * DIMENSION_BITS) and 1 == 1
        val fits = width <= StickerLimits.CANVAS && height <= StickerLimits.CANVAS
        return if (fits) Triple(width, height, alpha) else null
    }

    private fun still(width: Int, height: Int, alpha: Boolean) = WebPInfo(width, height, false, 1, 0, alpha)

    private fun unsupported(): Outcome<Nothing> = failure(ErrorCode.MEDIA_UNSUPPORTED_FORMAT)

    private fun u16(bytes: ByteArray, at: Int): Int =
        (bytes[at].toInt() and BYTE) or ((bytes[at + 1].toInt() and BYTE) shl 8)

    private fun u24(bytes: ByteArray, at: Int): Int = u16(bytes, at) or ((bytes[at + 2].toInt() and BYTE) shl 16)

    internal fun u32(bytes: ByteArray, at: Int): Int = u24(bytes, at) or ((bytes[at + 3].toInt() and BYTE) shl 24)

    internal fun fourCc(text: String): Int = text.foldIndexed(0) { i, acc, c -> acc or (c.code shl (8 * i)) }

    internal val RIFF = fourCc("RIFF")
    internal val WEBP = fourCc("WEBP")
    internal val VP8 = fourCc("VP8 ")
    internal val VP8L = fourCc("VP8L")
    internal val VP8X = fourCc("VP8X")
    internal val ALPH = fourCc("ALPH")
    internal val ANIM = fourCc("ANIM")
    internal val ANMF = fourCc("ANMF")
}

/** Writes RIFF chunks into one array sized up front; [finish] fills in the RIFF size. */
internal class ChunkWriter(capacity: Int) {
    private var out = ByteArray(capacity)
    private var length = 0

    fun riff() {
        u32(WebPContainer.RIFF)
        u32(0)
        u32(WebPContainer.WEBP)
    }

    fun chunk(fourCc: Int, payload: ByteArray) {
        header(fourCc, payload.size)
        bytes(payload)
        if (payload.size % 2 == 1) bytes(PAD)
    }

    fun header(fourCc: Int, size: Int) {
        u32(fourCc)
        u32(size)
    }

    fun bytes(value: ByteArray) {
        ensure(value.size)
        value.copyInto(out, length)
        length += value.size
    }

    fun u32(value: Int) {
        ensure(4)
        for (i in 0 until 4) out[length + i] = (value ushr (8 * i)).toByte()
        length += 4
    }

    fun finish(): ByteArray {
        val result = out.copyOf(length)
        val riffSize = length - 8
        for (i in 0 until 4) result[4 + i] = (riffSize ushr (8 * i)).toByte()
        return result
    }

    private fun ensure(more: Int) {
        if (length + more > out.size) out = out.copyOf(maxOf(out.size * 2, length + more))
    }

    private companion object {
        val PAD = byteArrayOf(0)
    }
}
