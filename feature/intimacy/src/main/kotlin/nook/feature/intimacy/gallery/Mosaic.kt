package nook.feature.intimacy.gallery

/** A rectangle of the working photo in pixels, [left] and [top] inclusive, [right] and [bottom] exclusive. */
internal data class Region(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val empty: Boolean get() = width <= 0 || height <= 0

    /** This region inside a [width] by [height] image. */
    fun clamp(width: Int, height: Int): Region =
        Region(left.coerceIn(0, width), top.coerceIn(0, height), right.coerceIn(0, width), bottom.coerceIn(0, height))

    companion object {
        /** The square around ([x], [y]) with half side [radius], rounded outwards. */
        fun around(x: Float, y: Float, radius: Float): Region = Region(
            kotlin.math.floor(x - radius).toInt(),
            kotlin.math.floor(y - radius).toInt(),
            kotlin.math.ceil(x + radius).toInt(),
            kotlin.math.ceil(y + radius).toInt(),
        )
    }
}

/** How a region is hidden (INTIMACY_MODE.md section 3.7: cover or blur regions). */
internal enum class HideStyle {
    /** Coarse blocks, each the average of its pixels. */
    Blur,

    /** One solid colour: nothing of the region survives. */
    Cover,
}

/**
 * Identity-protection edits on the photo's pixels (ADR-121 item 2), on this phone, before anything is kept or sent.
 * Pure: an ARGB IntArray in row-major order, so it is tested on the JVM. Each call is O(region area).
 *
 * [Blur] is a heavy mosaic: blocks of at least [MIN_BLOCK] pixels, and at least a sixth of the region's shorter side,
 * so a face is a handful of blocks across. A mosaic keeps the region's average colours; [Cover] keeps nothing, and the
 * copy recommends it where a region must not be recognised at all.
 */
internal object Mosaic {
    const val MIN_BLOCK = 12
    private const val BLOCKS_ACROSS = 6
    private const val OPAQUE = -0x1000000
    private const val CHANNEL = 0xFF
    private const val RED = 16
    private const val GREEN = 8

    /** The block side used for [region]. */
    fun blockFor(region: Region): Int = maxOf(MIN_BLOCK, minOf(region.width, region.height) / BLOCKS_ACROSS)

    /** Hides [region] of the [width] by [height] image in [pixels], in place; nothing outside it changes. */
    fun hide(pixels: IntArray, width: Int, height: Int, region: Region, style: HideStyle, coverColor: Int) {
        require(width > 0 && height > 0 && pixels.size == width * height) { "Invariant: image shape" }
        val area = region.clamp(width, height)
        if (area.empty) return
        when (style) {
            HideStyle.Cover -> fill(pixels, width, area, coverColor or OPAQUE)
            HideStyle.Blur -> blur(pixels, width, area, blockFor(area))
        }
    }

    private fun fill(pixels: IntArray, width: Int, area: Region, color: Int) {
        for (y in area.top until area.bottom) pixels.fill(color, y * width + area.left, y * width + area.right)
    }

    private fun blur(pixels: IntArray, width: Int, area: Region, block: Int) {
        var top = area.top
        while (top < area.bottom) {
            val bottom = minOf(top + block, area.bottom)
            var left = area.left
            while (left < area.right) {
                val right = minOf(left + block, area.right)
                fill(pixels, width, Region(left, top, right, bottom), average(pixels, width, left, top, right, bottom))
                left = right
            }
            top = bottom
        }
    }

    private fun average(pixels: IntArray, width: Int, left: Int, top: Int, right: Int, bottom: Int): Int {
        var r = 0L
        var g = 0L
        var b = 0L
        for (y in top until bottom) {
            for (x in left until right) {
                val p = pixels[y * width + x]
                r += (p shr RED) and CHANNEL
                g += (p shr GREEN) and CHANNEL
                b += p and CHANNEL
            }
        }
        val n = ((right - left) * (bottom - top)).toLong()
        return OPAQUE or ((r / n).toInt() shl RED) or ((g / n).toInt() shl GREEN) or (b / n).toInt()
    }
}

/**
 * The region hidden around a face Android's on-device detector found (android.media.FaceDetector, in the platform: no
 * model download, no network). The detector reports the point between the eyes and the distance between them; a
 * face spans about 3.2 eye distances across and from 1.6 above to 2.4 below that point. Pure, O(1).
 */
internal object FaceBox {
    private const val ACROSS = 1.6f
    private const val ABOVE = 1.6f
    private const val BELOW = 2.4f

    /** The face's region in the full image, from a detection on a copy scaled by [scale] (detection / full). */
    fun around(midX: Float, midY: Float, eyes: Float, scale: Float, width: Int, height: Int): Region {
        val x = midX / scale
        val y = midY / scale
        val d = eyes / scale
        return Region(
            (x - ACROSS * d).toInt(),
            (y - ABOVE * d).toInt(),
            kotlin.math.ceil(x + ACROSS * d).toInt(),
            kotlin.math.ceil(y + BELOW * d).toInt(),
        ).clamp(width, height)
    }
}
