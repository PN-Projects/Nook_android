// Byte offsets and field widths below are those of the GIF89a specification.
@file:Suppress("MagicNumber")

package nook.core.stickers.gif

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure

/**
 * A GIF file probed without decoding any frame (STICKERS.md section 3, animated step 1): screen size, frame count and
 * timing. [reader] then composites frames one at a time into a single canvas, so a GIF of any length costs the same
 * memory: the canvas, one optional restore buffer and the LZW tables (O(1) in the frame count).
 *
 * Every input is total (ENGINEERING_STANDARDS.md, rule 6): [GifDecoder.probe] returns a value or a typed error, and
 * corrupt image data inside an otherwise well-formed file ends that frame early, as browsers do, never with an
 * exception.
 */
class GifAnimation internal constructor(
    private val bytes: ByteArray,
    val width: Int,
    val height: Int,
    private val global: IntArray?,
    private val frames: List<GifFrame>,
) {
    val frameCount: Int get() = frames.size

    /** How long frame [index] shows, in milliseconds (a GIF's 0 or 10 ms means 100 ms, as browsers play it). */
    fun delayMs(index: Int): Int = frames[index].delayMs

    /** A fresh reader from the first frame. Not thread-safe; one per conversion. */
    fun reader(): GifReader = GifReader(bytes, width, height, global, frames)

    override fun toString(): String = "GifAnimation(${width}x$height, $frameCount frames)"
}

internal class GifFrame(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
    val interlaced: Boolean,
    val palette: IntArray?,
    val control: GifDecoder.Control,
    /** The LZW minimum code size byte; the sub-blocks follow it. */
    val dataOffset: Int,
) {
    val transparent: Int get() = control.transparent
    val disposal: Int get() = control.disposal
    val delayMs: Int get() = control.delayMs
}

object GifDecoder {
    /** Screen pixels a GIF may have: the canvas is width × height ARGB integers (8 MB at this bound). */
    const val MAX_PIXELS = 1920 * 1080

    /** Pixels all frames of one GIF may decode in one pass: about 300 frames of a 1-megapixel screen. */
    const val MAX_WORK_PIXELS = 300L * 1024 * 1024
    const val MAX_FRAMES = 3_000

    private const val HEADER = 6
    private const val SCREEN = 7
    private const val EXTENSION = 0x21
    private const val IMAGE = 0x2C
    private const val TRAILER = 0x3B
    private const val CONTROL = 0xF9
    private const val CONTROL_SIZE = 4
    private const val DESCRIPTOR = 9
    private const val TABLE_FLAG = 0x80
    private const val INTERLACE_FLAG = 0x40
    private const val TABLE_SIZE_MASK = 0x07
    private const val TRANSPARENT_FLAG = 0x01
    private const val DISPOSAL_SHIFT = 2
    private const val DISPOSAL_MASK = 0x07
    private const val MIN_CODE_SIZE = 2
    private const val MAX_CODE_SIZE = 8
    private const val MIN_DELAY_MS = 20
    private const val DEFAULT_DELAY_MS = 100
    private const val CENTISECOND = 10
    private const val BYTE = 0xFF
    private const val OPAQUE = 0xFF000000.toInt()

    /** MEDIA_UNSUPPORTED_FORMAT for anything that is not a GIF this decoder can play; MEDIA_SIZE_LIMIT_EXCEEDED. */
    fun probe(bytes: ByteArray): Outcome<GifAnimation> {
        if (bytes.size < HEADER + SCREEN) return unsupported()
        val signature = String(bytes, 0, HEADER, Charsets.US_ASCII)
        if (signature != "GIF87a" && signature != "GIF89a") return unsupported()
        val width = u16(bytes, HEADER)
        val height = u16(bytes, HEADER + 2)
        if (width == 0 || height == 0) return unsupported()
        if (width.toLong() * height > MAX_PIXELS) return failure(ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED)
        val packed = bytes[HEADER + 4].toInt() and BYTE
        var at = HEADER + SCREEN
        val global = if (packed and TABLE_FLAG != 0) {
            palette(bytes, at, packed)?.also { at += it.size * 3 } ?: return unsupported()
        } else {
            null
        }
        return blocks(bytes, at, width to height, global)
    }

    /** The graphic control extension that applies to the next image (GIF89a section 23). */
    internal class Control(val transparent: Int = -1, val disposal: Int = 0, val delayMs: Int = DEFAULT_DELAY_MS)

    private fun blocks(bytes: ByteArray, start: Int, screen: Pair<Int, Int>, global: IntArray?): Outcome<GifAnimation> {
        val frames = ArrayList<GifFrame>()
        var at = start
        var control = Control()
        var work = 0L
        // A missing trailer (a truncated file) ends the GIF where its last whole frame ends.
        while (at < bytes.size && byte(bytes, at) != TRAILER) {
            val next = when (byte(bytes, at)) {
                EXTENSION -> {
                    control = control(bytes, at) ?: control
                    skipBlocks(bytes, at + 2)
                }
                IMAGE -> {
                    val frame = image(bytes, at, control)
                    if (frame != null) {
                        refusal(frame, screen, global, frames.size, work)?.let { return failure(it) }
                        work += frame.width.toLong() * frame.height
                    }
                    frame?.let { found ->
                        skipBlocks(bytes, found.dataOffset + 1)?.also {
                            frames += found
                            control = Control()
                        }
                    }
                }
                else -> if (frames.isEmpty()) return unsupported() else null
            }
            at = next ?: break
        }
        if (frames.isEmpty()) return unsupported()
        return Outcome.Success(GifAnimation(bytes, screen.first, screen.second, global, frames))
    }

    /**
     * Why [frame] cannot be taken, or null. Work is bounded by the screen, not by the descriptor (security review M6A
     * M4): a frame must lie on the logical screen, and all frames together decode at most [MAX_WORK_PIXELS] per pass.
     */
    private fun refusal(
        frame: GifFrame,
        screen: Pair<Int, Int>,
        global: IntArray?,
        count: Int,
        work: Long,
    ): ErrorCode? {
        val offScreen = frame.left + frame.width > screen.first || frame.top + frame.height > screen.second
        return when {
            frame.palette == null && global == null || offScreen -> ErrorCode.MEDIA_UNSUPPORTED_FORMAT
            count == MAX_FRAMES || work + frame.width.toLong() * frame.height > MAX_WORK_PIXELS ->
                ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED
            else -> null
        }
    }

    /** The graphic control extension at [at], or null for any other extension or a short one. */
    private fun control(bytes: ByteArray, at: Int): Control? {
        if (at + 3 + CONTROL_SIZE > bytes.size) return null
        if (byte(bytes, at + 1) != CONTROL || byte(bytes, at + 2) != CONTROL_SIZE) return null
        val flags = byte(bytes, at + 3)
        val delay = u16(bytes, at + 4) * CENTISECOND
        return Control(
            transparent = if (flags and TRANSPARENT_FLAG != 0) byte(bytes, at + 6) else -1,
            disposal = flags shr DISPOSAL_SHIFT and DISPOSAL_MASK,
            delayMs = if (delay < MIN_DELAY_MS) DEFAULT_DELAY_MS else delay,
        )
    }

    private fun image(bytes: ByteArray, at: Int, control: Control): GifFrame? {
        if (at + 1 + DESCRIPTOR > bytes.size) return null
        val packed = byte(bytes, at + DESCRIPTOR)
        var next = at + 1 + DESCRIPTOR
        val local = if (packed and TABLE_FLAG != 0) {
            palette(bytes, next, packed)?.also { next += it.size * 3 } ?: return null
        } else {
            null
        }
        if (next >= bytes.size || byte(bytes, next) !in MIN_CODE_SIZE..MAX_CODE_SIZE) return null
        return GifFrame(
            left = u16(bytes, at + 1),
            top = u16(bytes, at + 3),
            width = u16(bytes, at + 5),
            height = u16(bytes, at + 7),
            interlaced = packed and INTERLACE_FLAG != 0,
            palette = local,
            control = control,
            dataOffset = next,
        )
    }

    /** The colour table at [at] (2^(n+1) RGB entries), as opaque ARGB, or null when the file ends inside it. */
    private fun palette(bytes: ByteArray, at: Int, packed: Int): IntArray? {
        val entries = 2 shl (packed and TABLE_SIZE_MASK)
        if (at + entries * 3 > bytes.size) return null
        return IntArray(entries) { i ->
            val p = at + i * 3
            OPAQUE or ((bytes[p].toInt() and BYTE) shl 16) or ((bytes[p + 1].toInt() and BYTE) shl 8) or
                (bytes[p + 2].toInt() and BYTE)
        }
    }

    /** The offset after a run of data sub-blocks starting at [at], or null when the file ends inside it. */
    internal fun skipBlocks(bytes: ByteArray, at: Int): Int? {
        var p = at
        while (p < bytes.size) {
            val size = bytes[p].toInt() and BYTE
            if (size == 0) return p + 1
            p += 1 + size
        }
        return null
    }

    private fun byte(bytes: ByteArray, at: Int): Int = bytes[at].toInt() and BYTE

    private fun u16(bytes: ByteArray, at: Int): Int = byte(bytes, at) or (byte(bytes, at + 1) shl 8)

    private fun unsupported(): Outcome<Nothing> = failure(ErrorCode.MEDIA_UNSUPPORTED_FORMAT)
}

/**
 * Composites a GIF's frames in order into one ARGB canvas (transparent where nothing was drawn). [next] returns the
 * canvas after the next frame; the array is reused, so copy or draw it before calling [next] again.
 */
class GifReader internal constructor(
    private val bytes: ByteArray,
    private val width: Int,
    private val height: Int,
    private val global: IntArray?,
    private val frames: List<GifFrame>,
) {
    private val canvas = IntArray(width * height)
    private var saved: IntArray? = null
    private var index = 0
    private val lzw = Lzw()

    val hasNext: Boolean get() = index < frames.size

    /** The canvas after the next frame. Must only be called while [hasNext]. O(screen pixels + frame data). */
    fun next(): IntArray {
        check(hasNext) { "Invariant: a frame remains" }
        if (index > 0) dispose(frames[index - 1])
        val frame = frames[index++]
        if (frame.disposal == RESTORE_PREVIOUS) {
            val copy = saved ?: IntArray(canvas.size).also { saved = it }
            canvas.copyInto(copy)
        }
        draw(frame)
        return canvas
    }

    private fun dispose(frame: GifFrame) {
        when (frame.disposal) {
            RESTORE_BACKGROUND -> forEachRow(
                frame
            ) { row, from, to -> canvas.fill(0, row * width + from, row * width + to) }
            RESTORE_PREVIOUS -> saved?.let { copy ->
                forEachRow(
                    frame
                ) { row, from, to -> copy.copyInto(canvas, row * width + from, row * width + from, row * width + to) }
            }
        }
    }

    /** Calls [block] for each canvas row the frame covers, clipped to the screen. */
    private inline fun forEachRow(frame: GifFrame, block: (row: Int, from: Int, to: Int) -> Unit) {
        val from = frame.left.coerceAtMost(width)
        val to = (frame.left + frame.width).coerceAtMost(width)
        val bottom = (frame.top + frame.height).coerceAtMost(height)
        for (row in frame.top until bottom) block(row, from, to)
    }

    private fun draw(frame: GifFrame) {
        val colours = frame.palette ?: global ?: return
        val total = frame.width * frame.height
        if (total == 0) return
        var pixel = 0
        lzw.decode(bytes, frame.dataOffset) { index ->
            if (pixel < total) {
                val x = pixel % frame.width
                val y = row(frame, pixel / frame.width)
                val cx = frame.left + x
                val cy = frame.top + y
                val onScreen = cx < width && cy < height
                if (onScreen && index != frame.transparent && index < colours.size) {
                    canvas[cy * width + cx] = colours[index]
                }
                pixel++
            }
            pixel < total
        }
    }

    /** The image row the [n]th decoded row lands on (interlace passes: rows 0, 8...; 4, 12...; 2, 6...; 1, 3...). */
    private fun row(frame: GifFrame, n: Int): Int {
        if (!frame.interlaced) return n
        val h = frame.height
        val pass1 = (h + 7) / 8
        val pass2 = (h + 3) / 8
        val pass3 = (h + 1) / 4
        return when {
            n < pass1 -> n * 8
            n < pass1 + pass2 -> (n - pass1) * 8 + 4
            n < pass1 + pass2 + pass3 -> (n - pass1 - pass2) * 4 + 2
            else -> (n - pass1 - pass2 - pass3) * 2 + 1
        }
    }

    private companion object {
        const val RESTORE_BACKGROUND = 2
        const val RESTORE_PREVIOUS = 3
    }
}

/**
 * GIF's variable-width LZW (GIF89a appendix F), reading straight from the data sub-blocks without joining them.
 * Tables are fixed at 4,096 codes. An invalid code, or the data running out, ends the image quietly.
 */
internal class Lzw {
    internal val prefix = IntArray(MAX_CODES)
    internal val suffix = ByteArray(MAX_CODES)
    internal val stack = ByteArray(MAX_CODES + 1)

    /** Emits palette indexes to [emit] until it returns false, the end code, or the data ends. */
    // One state machine over the bit stream (GIF89a appendix F); each exit is one way the data ends.
    @Suppress("CyclomaticComplexMethod", "NestedBlockDepth", "LoopWithTooManyJumpStatements", "ReturnCount")
    inline fun decode(bytes: ByteArray, offset: Int, emit: (Int) -> Boolean) {
        val minSize = bytes[offset].toInt() and BYTE
        val clear = 1 shl minSize
        val end = clear + 1
        var size = minSize + 1
        var available = clear + 2
        var old = -1
        var first = 0
        var bits = 0
        var buffer = 0
        var block = offset + 1
        var remaining = 0
        var p = 0
        while (true) {
            while (bits < size) {
                if (remaining == 0) {
                    if (block >= bytes.size) return
                    remaining = bytes[block].toInt() and BYTE
                    if (remaining == 0) return
                    p = block + 1
                    block = p + remaining
                    if (block > bytes.size) return
                }
                buffer = buffer or ((bytes[p++].toInt() and BYTE) shl bits)
                bits += 8
                remaining--
            }
            val code = buffer and ((1 shl size) - 1)
            buffer = buffer ushr size
            bits -= size
            if (code == clear) {
                size = minSize + 1
                available = clear + 2
                old = -1
                continue
            }
            if (code == end) return
            if (old == -1) {
                if (code >= clear) return
                first = code
                old = code
                if (!emit(code)) return
                continue
            }
            if (code > available) return
            var top = 0
            var current = code
            if (code == available) {
                stack[top++] = first.toByte()
                current = old
            }
            while (current >= clear) {
                stack[top++] = suffix[current]
                current = prefix[current]
            }
            first = current
            stack[top++] = current.toByte()
            if (available < MAX_CODES) {
                prefix[available] = old
                suffix[available] = first.toByte()
                available++
                if (available == 1 shl size && size < MAX_BITS) size++
            }
            old = code
            while (top > 0) {
                if (!emit(stack[--top].toInt() and BYTE)) return
            }
        }
    }

    companion object {
        const val MAX_CODES = 4096
        const val MAX_BITS = 12
        const val BYTE = 0xFF
    }
}
