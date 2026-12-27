package nook.core.designsystem.color

import kotlin.math.cbrt
import kotlin.math.pow

/**
 * Pure color math on packed 0xRRGGBB integers so the contrast rules can be verified by JVM unit tests
 * (UX_SPEC.md section 1.1, COUPLE_UI_AND_ASSETS.md section 1.2).
 */
object ColorMath {
    private const val CHANNEL_MAX = 255.0
    private const val SRGB_LINEAR_THRESHOLD = 0.04045
    private const val SRGB_LINEAR_DIVISOR = 12.92
    private const val SRGB_OFFSET = 0.055
    private const val SRGB_SCALE = 1.055
    private const val SRGB_GAMMA = 2.4
    private const val LUMA_R = 0.2126
    private const val LUMA_G = 0.7152
    private const val LUMA_B = 0.0722
    private const val CONTRAST_OFFSET = 0.05
    private const val ADJUST_STEPS = 40

    /** WCAG AA for normal text. */
    const val AA_TEXT = 4.5

    /** WCAG AA for large text and essential non-text UI. */
    const val AA_LARGE = 3.0

    private const val RED_SHIFT = 16
    private const val GREEN_SHIFT = 8
    private const val BYTE_MASK = 0xFF
    private const val WHITE = 0xFFFFFF
    private const val INK = 0x120F14

    fun red(rgb: Int) = (rgb shr RED_SHIFT) and BYTE_MASK

    fun green(rgb: Int) = (rgb shr GREEN_SHIFT) and BYTE_MASK

    fun blue(rgb: Int) = rgb and BYTE_MASK

    fun rgb(r: Int, g: Int, b: Int): Int =
        (r.coerceIn(0, BYTE_MASK) shl RED_SHIFT) or (g.coerceIn(0, BYTE_MASK) shl GREEN_SHIFT) or
            b.coerceIn(0, BYTE_MASK)

    /** WCAG relative luminance in [0, 1]. */
    fun luminance(rgb: Int): Double =
        LUMA_R * linear(red(rgb)) + LUMA_G * linear(green(rgb)) + LUMA_B * linear(blue(rgb))

    /** WCAG contrast ratio in [1, 21]. */
    fun contrast(a: Int, b: Int): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + CONTRAST_OFFSET) / (minOf(la, lb) + CONTRAST_OFFSET)
    }

    /**
     * Perceptual blend of two accents in Oklab, so the shared "us" color never turns muddy the way an sRGB average
     * of complementary hues does. [t] = 0 gives [a], 1 gives [b].
     */
    fun blend(a: Int, b: Int, t: Double = 0.5): Int {
        val la = toOklab(a)
        val lb = toOklab(b)
        return fromOklab(
            doubleArrayOf(
                la[0] + (lb[0] - la[0]) * t,
                la[1] + (lb[1] - la[1]) * t,
                la[2] + (lb[2] - la[2]) * t,
            ),
        )
    }

    /**
     * Returns [foreground] with its Oklab lightness moved away from [background] just enough to reach [minimum]
     * contrast, keeping hue and chroma. Bounded: at most [ADJUST_STEPS] steps, then falls back to white or near-black,
     * whichever contrasts more, so the result always satisfies AA against any background.
     */
    fun ensureContrast(foreground: Int, background: Int, minimum: Double = AA_TEXT): Int {
        if (contrast(foreground, background) >= minimum) return foreground
        val lab = toOklab(foreground)
        val lighten = luminance(background) < BACKGROUND_MIDPOINT
        for (step in 1..ADJUST_STEPS) {
            val l = (lab[0] + (if (lighten) 1 else -1) * step / ADJUST_STEPS.toDouble()).coerceIn(0.0, 1.0)
            val candidate = fromOklab(doubleArrayOf(l, lab[1], lab[2]))
            if (contrast(candidate, background) >= minimum) return candidate
        }
        return if (contrast(WHITE, background) >= contrast(INK, background)) WHITE else INK
    }

    /**
     * Returns [foreground] adjusted until it reaches [minimum] against every one of [backgrounds] (ADR-122). A theme's
     * surfaces sit on one side of mid-grey (all dark or all light), so moving the colour away from the background it
     * contrasts least with also moves it away from the others. Bounded: at most `backgrounds.size + 1` passes of
     * [ensureContrast], each O(40) steps, then white or near-black, whichever contrasts more with the worst background.
     */
    fun ensureContrastOnAll(foreground: Int, backgrounds: List<Int>, minimum: Double = AA_TEXT): Int {
        if (backgrounds.isEmpty()) return foreground
        var color = foreground
        repeat(backgrounds.size + 1) {
            val worst = backgrounds.minBy { contrast(color, it) }
            if (contrast(color, worst) >= minimum) return color
            color = ensureContrast(color, worst, minimum)
        }
        val worst = backgrounds.minBy { contrast(color, it) }
        if (contrast(color, worst) >= minimum) return color
        return if (contrast(WHITE, worst) >= contrast(INK, worst)) WHITE else INK
    }

    private const val BACKGROUND_MIDPOINT = 0.18

    /** The ink drawn on accent fills (badges, avatars, switch thumbs): white or this near-black. */
    const val ACCENT_INK = 0x141414

    /** White or [ACCENT_INK], whichever contrasts more with [background] (packed 0xRRGGBB). O(1). */
    fun inkFor(background: Int): Int =
        if (contrast(WHITE, background) >= contrast(ACCENT_INK, background)) WHITE else ACCENT_INK

    /**
     * Opaque black at [alpha] (0..1) composited over [background]: what a scrim looks like over a picture. Each
     * channel is scaled by (1 - alpha) and rounded. O(1).
     */
    fun blackOver(alpha: Float, background: Int): Int {
        val keep = 1.0 - alpha.coerceIn(0f, 1f)
        return rgb(
            Math.round(red(background) * keep).toInt(),
            Math.round(green(background) * keep).toInt(),
            Math.round(blue(background) * keep).toInt(),
        )
    }

    private fun linear(channel: Int): Double {
        val c = channel / CHANNEL_MAX
        return if (c <= SRGB_LINEAR_THRESHOLD) {
            c / SRGB_LINEAR_DIVISOR
        } else {
            ((c + SRGB_OFFSET) / SRGB_SCALE).pow(SRGB_GAMMA)
        }
    }

    private fun gamma(linear: Double): Int {
        val v = linear.coerceIn(0.0, 1.0)
        val c = if (v <= SRGB_LINEAR_THRESHOLD / SRGB_LINEAR_DIVISOR) {
            v * SRGB_LINEAR_DIVISOR
        } else {
            SRGB_SCALE * v.pow(1.0 / SRGB_GAMMA) - SRGB_OFFSET
        }
        return Math.round(c * CHANNEL_MAX).toInt()
    }

    // Oklab conversion matrices from Björn Ottosson, "A perceptual color space for image processing" (2020).
    @Suppress("MagicNumber") // Published conversion coefficients.
    private fun toOklab(rgb: Int): DoubleArray {
        val r = linear(red(rgb))
        val g = linear(green(rgb))
        val b = linear(blue(rgb))
        val l = cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b)
        val m = cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b)
        val s = cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b)
        return doubleArrayOf(
            0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s,
            1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s,
            0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s,
        )
    }

    @Suppress("MagicNumber") // Published conversion coefficients.
    private fun fromOklab(lab: DoubleArray): Int {
        val l = (lab[0] + 0.3963377774 * lab[1] + 0.2158037573 * lab[2]).pow(3)
        val m = (lab[0] - 0.1055613458 * lab[1] - 0.0638541728 * lab[2]).pow(3)
        val s = (lab[0] - 0.0894841775 * lab[1] - 1.2914855480 * lab[2]).pow(3)
        return rgb(
            gamma(4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s),
            gamma(-1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s),
            gamma(-0.0041960863 * l - 0.7034186147 * m + 1.7076147010 * s),
        )
    }
}
