// Byte offsets and field widths below are those of the WebP container specification (ANMF chunk).
@file:Suppress("MagicNumber")

package nook.core.stickers.webp

import nook.core.stickers.StickerLimits

/**
 * Builds an animated sticker (VP8X with the animation and alpha flags, ANIM, then one ANMF per frame) from still
 * images the platform encoder wrote one frame at a time (ADR-070: no native encoder library). Every frame covers the
 * whole canvas and replaces the previous one (no blending, no disposal), so the file plays the same everywhere.
 *
 * Only the encoded frames are held, never decoded pixels, and [add] refuses a frame once the file would pass
 * [maxBytes]: memory is bounded by the cap, not by the source's frame count. Loops forever on a transparent background.
 */
class AnimationWriter(private val width: Int, private val height: Int, private val maxBytes: Int) {
    private val frames = ArrayList<Pair<WebPImage, Int>>()
    private var hasAlpha = false

    /** The file size so far, as [finish] would write it. */
    var byteSize: Int = HEADER_BYTES
        private set

    val frameCount: Int get() = frames.size

    val durationMs: Int get() = frames.sumOf { it.second }

    init {
        require(width in 1..StickerLimits.CANVAS && height in 1..StickerLimits.CANVAS) { "Invariant: canvas" }
    }

    /**
     * Adds a frame shown for [durationMs]. False, and nothing added, when the file would pass the byte cap, the frame
     * cap or the duration cap: the caller stops and fits the sticker again smaller. The image must cover the canvas.
     */
    fun add(image: WebPImage, durationMs: Int): Boolean {
        require(image.width == width && image.height == height) { "Invariant: frames cover the canvas" }
        require(durationMs in StickerLimits.MIN_FRAME_MS..WebPContainer.U24_MAX) { "Invariant: frame duration" }
        val size = WebPContainer.chunkSize(FRAME_HEADER + image.chunkBytes)
        if (frames.size == StickerLimits.MAX_FRAMES || byteSize + size > maxBytes ||
            this.durationMs + durationMs > StickerLimits.MAX_DURATION_MS
        ) {
            return false
        }
        frames += image to durationMs
        byteSize += size
        if (image.alpha != null || image.lossless) hasAlpha = true
        return true
    }

    /** The canonical file. Needs at least one frame. */
    fun finish(): ByteArray {
        check(frames.isNotEmpty()) { "Invariant: at least one frame" }
        val writer = ChunkWriter(byteSize)
        writer.riff()
        val flags = WebPContainer.FLAG_ANIMATION or (if (hasAlpha) WebPContainer.FLAG_ALPHA else 0)
        writer.chunk(WebPContainer.VP8X, WebPContainer.vp8x(flags, width, height))
        // Background colour 0 (transparent), loop count 0 (forever).
        writer.chunk(WebPContainer.ANIM, ByteArray(ANIM_SIZE))
        for ((image, duration) in frames) {
            writer.header(WebPContainer.ANMF, FRAME_HEADER + image.chunkBytes)
            val header = ByteArray(FRAME_HEADER)
            // Offset 0,0; size the whole canvas.
            WebPContainer.putU24(header, 6, width - 1)
            WebPContainer.putU24(header, 9, height - 1)
            WebPContainer.putU24(header, 12, duration)
            header[15] = NO_BLEND
            writer.bytes(header)
            image.alpha?.let { writer.chunk(WebPContainer.ALPH, it) }
            writer.chunk(if (image.lossless) WebPContainer.VP8L else WebPContainer.VP8, image.bitstream)
        }
        return writer.finish()
    }

    private companion object {
        const val FRAME_HEADER = 16
        const val ANIM_SIZE = 6
        const val NO_BLEND: Byte = 0x02

        /** RIFF header, VP8X chunk and ANIM chunk. */
        const val HEADER_BYTES = 12 + 18 + 14
    }
}
