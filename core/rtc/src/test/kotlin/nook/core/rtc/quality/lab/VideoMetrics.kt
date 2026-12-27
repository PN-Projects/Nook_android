package nook.core.rtc.quality.lab

import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.min

/**
 * One 8-bit luma plane, row-major without padding, values 0 to 255 held as floats for the metric arithmetic.
 * Bounded: at most [MAX_PIXELS] pixels.
 */
class Plane(val width: Int, val height: Int, val pixels: FloatArray) {
    init {
        require(width > 0 && height > 0 && width.toLong() * height <= MAX_PIXELS) { "Invariant: plane size" }
        require(pixels.size == width * height) { "Invariant: plane pixels" }
    }

    operator fun get(x: Int, y: Int): Float = pixels[y * width + x]

    companion object {
        /** 4096 x 2160 (DCI 4K): above any call resolution in CALL_QUALITY.md. */
        const val MAX_PIXELS = 4096 * 2160
    }
}

/**
 * Objective video metrics (CALL_QUALITY.md section 7.3, ADR-123) on luma: PSNR and SSIM, plus the scaling a ladder rung
 * applies. Pure; every function states its cost.
 */
object VideoMetrics {
    private const val PEAK = 255.0

    /** What PSNR reports for identical planes, where the true value is infinite. */
    const val PSNR_IDENTICAL = 100.0

    /**
     * Peak signal-to-noise ratio in dB, 10 log10(255^2 / MSE), capped at [PSNR_IDENTICAL]. O(n) in the pixels.
     */
    fun psnr(reference: Plane, test: Plane): Double {
        requireSameSize(reference, test)
        var sum = 0.0
        for (i in reference.pixels.indices) {
            val d = (reference.pixels[i] - test.pixels[i]).toDouble()
            sum += d * d
        }
        val mse = sum / reference.pixels.size
        return if (mse == 0.0) PSNR_IDENTICAL else min(PSNR_IDENTICAL, 10 * log10(PEAK * PEAK / mse))
    }

    /**
     * Mean SSIM (Wang, Bovik, Sheikh and Simoncelli, IEEE TIP 2004): an 11 x 11 Gaussian window with sigma 1.5,
     * K1 = 0.01 and K2 = 0.03 for 8-bit data, averaged over every window that fits inside the plane ("valid" mode,
     * as the paper's reference implementation). Planes smaller than the window are compared as one window.
     * O(n x 11) time through separable filtering, O(n) memory.
     */
    fun ssim(reference: Plane, test: Plane): Double {
        requireSameSize(reference, test)
        if (reference.width < WINDOW || reference.height < WINDOW) return globalSsim(reference, test)
        val x = reference.pixels
        val y = test.pixels
        val w = reference.width
        val h = reference.height
        val xx = FloatArray(x.size) { x[it] * x[it] }
        val yy = FloatArray(y.size) { y[it] * y[it] }
        val xy = FloatArray(x.size) { x[it] * y[it] }
        val muX = blur(x, w, h)
        val muY = blur(y, w, h)
        val sXX = blur(xx, w, h)
        val sYY = blur(yy, w, h)
        val sXY = blur(xy, w, h)
        var total = 0.0
        for (i in muX.indices) {
            val mx = muX[i].toDouble()
            val my = muY[i].toDouble()
            val vx = sXX[i] - mx * mx
            val vy = sYY[i] - my * my
            val cov = sXY[i] - mx * my
            total += ((2 * mx * my + C1) * (2 * cov + C2)) / ((mx * mx + my * my + C1) * (vx + vy + C2))
        }
        return total / muX.size
    }

    /** SSIM over the whole plane as one window (uniform weights). O(n). */
    private fun globalSsim(reference: Plane, test: Plane): Double {
        val n = reference.pixels.size
        val mx = reference.pixels.average()
        val my = test.pixels.average()
        var vx = 0.0
        var vy = 0.0
        var cov = 0.0
        for (i in 0 until n) {
            val dx = reference.pixels[i] - mx
            val dy = test.pixels[i] - my
            vx += dx * dx
            vy += dy * dy
            cov += dx * dy
        }
        vx /= n
        vy /= n
        cov /= n
        return ((2 * mx * my + C1) * (2 * cov + C2)) / ((mx * mx + my * my + C1) * (vx + vy + C2))
    }

    /**
     * The Gaussian-weighted local mean of every [WINDOW] x [WINDOW] window that fits, as a (w - 10) x (h - 10) map.
     * Separable: one horizontal and one vertical pass. O(w x h x 11).
     */
    private fun blur(source: FloatArray, w: Int, h: Int): FloatArray {
        val outW = w - WINDOW + 1
        val outH = h - WINDOW + 1
        val rows = FloatArray(outW * h)
        for (row in 0 until h) {
            val base = row * w
            for (column in 0 until outW) {
                var sum = 0f
                for (k in 0 until WINDOW) sum += KERNEL[k] * source[base + column + k]
                rows[row * outW + column] = sum
            }
        }
        val out = FloatArray(outW * outH)
        for (row in 0 until outH) {
            for (column in 0 until outW) {
                var sum = 0f
                for (k in 0 until WINDOW) sum += KERNEL[k] * rows[(row + k) * outW + column]
                out[row * outW + column] = sum
            }
        }
        return out
    }

    /**
     * Downscale by area averaging (each output pixel is the mean of the source pixels it covers, with fractional
     * edges weighted), as an encoder's input scaler roughly does. O(source pixels + output pixels).
     */
    fun downscale(source: Plane, width: Int, height: Int): Plane {
        require(width in 1..source.width && height in 1..source.height) { "Invariant: downscale size" }
        val out = FloatArray(width * height)
        val sx = source.width.toDouble() / width
        val sy = source.height.toDouble() / height
        for (oy in 0 until height) {
            val y0 = oy * sy
            val y1 = y0 + sy
            for (ox in 0 until width) {
                val x0 = ox * sx
                val x1 = x0 + sx
                var sum = 0.0
                var y = y0.toInt()
                while (y < y1 && y < source.height) {
                    val wy = min(y + 1.0, y1) - maxOf(y.toDouble(), y0)
                    var x = x0.toInt()
                    while (x < x1 && x < source.width) {
                        val wx = min(x + 1.0, x1) - maxOf(x.toDouble(), x0)
                        sum += source[x, y] * wx * wy
                        x++
                    }
                    y++
                }
                out[oy * width + ox] = (sum / (sx * sy)).toFloat()
            }
        }
        return Plane(width, height, out)
    }

    /** Bilinear upscale with pixel centres aligned, as a renderer's scaler does. O(output pixels). */
    fun upscale(source: Plane, width: Int, height: Int): Plane {
        require(width >= source.width && height >= source.height) { "Invariant: upscale size" }
        val out = FloatArray(width * height)
        val sx = source.width.toDouble() / width
        val sy = source.height.toDouble() / height
        for (oy in 0 until height) {
            val fy = ((oy + HALF) * sy - HALF).coerceIn(0.0, source.height - 1.0)
            val y0 = fy.toInt()
            val y1 = min(y0 + 1, source.height - 1)
            val ty = (fy - y0).toFloat()
            for (ox in 0 until width) {
                val fx = ((ox + HALF) * sx - HALF).coerceIn(0.0, source.width - 1.0)
                val x0 = fx.toInt()
                val x1 = min(x0 + 1, source.width - 1)
                val tx = (fx - x0).toFloat()
                val top = source[x0, y0] * (1 - tx) + source[x1, y0] * tx
                val bottom = source[x0, y1] * (1 - tx) + source[x1, y1] * tx
                out[oy * width + ox] = top * (1 - ty) + bottom * ty
            }
        }
        return Plane(width, height, out)
    }

    private fun requireSameSize(a: Plane, b: Plane) =
        require(a.width == b.width && a.height == b.height) { "Invariant: planes of one size" }

    private const val WINDOW = 11
    private const val SIGMA = 1.5
    private const val HALF = 0.5
    private const val C1 = (0.01 * PEAK) * (0.01 * PEAK)
    private const val C2 = (0.03 * PEAK) * (0.03 * PEAK)
    private val KERNEL: FloatArray = run {
        val raw = DoubleArray(WINDOW) {
            val d = it - WINDOW / 2
            exp(-(d * d) / (2 * SIGMA * SIGMA))
        }
        val sum = raw.sum()
        FloatArray(WINDOW) { (raw[it] / sum).toFloat() }
    }
}
