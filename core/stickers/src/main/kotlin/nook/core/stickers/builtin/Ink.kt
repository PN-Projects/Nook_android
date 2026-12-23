// Drawing coordinates for the built-in art are fractions of the canvas side, written as literals on purpose: each
// number is a position or size in a picture, and naming every one would hide the picture (ADR-070).
@file:Suppress("MagicNumber")

package nook.core.stickers.builtin

import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import androidx.core.graphics.withRotation
import nook.core.stickers.render.ShapePaths

/**
 * A small drawing kit for the built-in stickers: every shape gets the classic white sticker border, every length is
 * a fraction of the canvas side [s], so one drawing renders at any size. Allocation per call is O(1).
 */
internal class Ink(val canvas: Canvas, val s: Float, private val hand: Typeface, private val sans: Typeface) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }

    fun x(f: Float) = f * s

    /** Fills [path] with [color] over a white border of [border] (canvas fraction); no border when 0. */
    fun shape(path: Path, color: Int, border: Float = BORDER) {
        if (border > 0f) {
            stroke.color = WHITE
            stroke.strokeWidth = border * s
            stroke.pathEffect = null
            canvas.drawPath(path, stroke)
        }
        fill.color = color
        canvas.drawPath(path, fill)
    }

    fun heart(cx: Float, cy: Float, r: Float, color: Int, border: Float = BORDER) =
        shape(ShapePaths.heart(x(cx), x(cy), x(r)), color, border)

    fun star(cx: Float, cy: Float, r: Float, color: Int, border: Float = BORDER) =
        shape(ShapePaths.star(x(cx), x(cy), x(r), x(r) * 0.45f), color, border)

    fun circle(cx: Float, cy: Float, r: Float, color: Int, border: Float = BORDER) =
        shape(Path().apply { addCircle(x(cx), x(cy), x(r), Path.Direction.CW) }, color, border)

    fun round(left: Float, top: Float, right: Float, bottom: Float, radius: Float, color: Int, border: Float = BORDER) =
        shape(
            Path().apply {
                addRoundRect(
                    RectF(x(left), x(top), x(right), x(bottom)),
                    x(radius),
                    x(radius),
                    Path.Direction.CW
                )
            },
            color,
            border,
        )

    fun moon(cx: Float, cy: Float, r: Float, color: Int) = shape(ShapePaths.crescent(x(cx), x(cy), x(r)), color)

    fun lips(cx: Float, cy: Float, w: Float, color: Int) = shape(ShapePaths.lips(x(cx), x(cy), x(w)), color)

    fun cloud(cx: Float, cy: Float, w: Float, color: Int) = shape(ShapePaths.cloud(x(cx), x(cy), x(w)), color)

    fun person(cx: Float, cy: Float, size: Float, color: Int) = shape(ShapePaths.person(x(cx), x(cy), x(size)), color)

    fun plane(cx: Float, cy: Float, size: Float, rotation: Float, color: Int) {
        canvas.withRotation(rotation, x(cx), x(cy)) { shape(ShapePaths.plane(x(cx), x(cy), x(size)), color) }
    }

    fun envelope(cx: Float, cy: Float, w: Float, body: Int, line: Int) {
        val h = w * 0.65f
        round(cx - w, cy - h, cx + w, cy + h, 0.03f, body)
        line(cx - w + 0.02f, cy - h + 0.02f, cx, cy + h * 0.15f, line, 0.022f)
        line(cx, cy + h * 0.15f, cx + w - 0.02f, cy - h + 0.02f, line, 0.022f)
    }

    fun line(x1: Float, y1: Float, x2: Float, y2: Float, color: Int, width: Float, dashed: Boolean = false) {
        stroke.color = color
        stroke.strokeWidth = width * s
        stroke.pathEffect = if (dashed) DashPathEffect(floatArrayOf(width * s * 1.2f, width * s * 1.6f), 0f) else null
        canvas.drawLine(x(x1), x(y1), x(x2), x(y2), stroke)
        stroke.pathEffect = null
    }

    fun path(path: Path, color: Int, width: Float, dashed: Boolean = false) {
        stroke.color = color
        stroke.strokeWidth = width * s
        stroke.pathEffect = if (dashed) DashPathEffect(floatArrayOf(width * s * 1.2f, width * s * 1.6f), 0f) else null
        canvas.drawPath(path, stroke)
        stroke.pathEffect = null
    }

    fun scaled(path: Path): Path = Path(path).apply {
        transform(android.graphics.Matrix().apply { setScale(s, s) })
    }

    /** Handwritten (or sans) words with a thick white border, shrunk to fit [maxWidth]. */
    fun words(
        words: String,
        cx: Float,
        cy: Float,
        size: Float,
        color: Int,
        handwritten: Boolean = true,
        maxWidth: Float = 0.9f
    ) {
        text.typeface = if (handwritten) hand else sans
        text.textSize = size * s
        val width = text.measureText(words)
        if (width > maxWidth * s) text.textSize *= maxWidth * s / width
        val baseline = x(cy) - (text.descent() + text.ascent()) / 2f
        text.style = Paint.Style.STROKE
        text.strokeJoin = Paint.Join.ROUND
        text.strokeWidth = text.textSize * 0.22f
        text.color = WHITE
        canvas.drawText(words, x(cx), baseline, text)
        text.style = Paint.Style.FILL
        text.color = color
        canvas.drawText(words, x(cx), baseline, text)
    }

    /** Runs [block] with the canvas turned by [degrees] around ([cx], [cy]) and scaled by [scale]. */
    inline fun around(cx: Float, cy: Float, degrees: Float = 0f, scale: Float = 1f, block: () -> Unit) {
        canvas.withRotation(degrees, x(cx), x(cy)) {
            canvas.scale(scale, scale, x(cx), x(cy))
            block()
        }
    }

    companion object {
        const val BORDER = 0.06f
        const val WHITE = -1
    }
}

/** The warm couple palette of COUPLE_UI_AND_ASSETS.md section 3. */
internal object Palette {
    const val ROSE = 0xFFE8517A.toInt()
    const val BLUSH = 0xFFF7A6B9.toInt()
    const val CORAL = 0xFFFF7A6B.toInt()
    const val RED = 0xFFD93A4A.toInt()
    const val GOLD = 0xFFF5C451.toInt()
    const val PLUM = 0xFF7B4B94.toInt()
    const val LILAC = 0xFFB79CE0.toInt()
    const val NIGHT = 0xFF2B2D5C.toInt()
    const val SKY = 0xFF7DB7E8.toInt()
    const val CREAM = 0xFFFFF4E6.toInt()
    const val MINT = 0xFF8FD3B6.toInt()
    const val INK = 0xFF3A2E3F.toInt()
    const val BROWN = 0xFF9A6B4F.toInt()
    const val PEACH = 0xFFFFC9A8.toInt()

    val HEARTS = intArrayOf(ROSE, RED, CORAL, BLUSH, PLUM, GOLD, LILAC, MINT)
}
