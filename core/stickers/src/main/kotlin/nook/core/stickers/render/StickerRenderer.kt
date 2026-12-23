package nook.core.stickers.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Typeface
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withClip
import androidx.core.graphics.withRotation
import nook.core.stickers.edit.MaskOp
import nook.core.stickers.edit.Overlay
import nook.core.stickers.edit.Placement
import nook.core.stickers.edit.StickerEdit
import nook.core.stickers.edit.StickerShape
import nook.core.stickers.edit.Stroke
import nook.core.stickers.edit.TextFont
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Draws a source with a [StickerEdit] onto a square canvas (STICKERS.md section 1.3), the same way for a still and
 * for every frame of an animation, so cut-outs, overlays and the outline hold across frames. Everything happens in
 * memory on bitmaps this renderer owns and reuses: at most three canvas-sized bitmaps live at once, whatever the
 * frame count. Not thread-safe: one conversion at a time uses one renderer (StickerConverter's lock).
 *
 * Cost per frame: O(side squared) for the layers, plus O(points) for strokes and O(characters) for overlays.
 */
class StickerRenderer(private val typeface: (TextFont) -> Typeface) {
    private var side = 0
    private var content: Bitmap? = null
    private var output: Bitmap? = null

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val tintPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val matrix = Matrix()

    /**
     * Renders [source] (null for a text or drawing sticker on a blank canvas) at [canvasSide] pixels. The returned
     * bitmap belongs to this renderer and is overwritten by the next call; callers encode it before rendering again.
     */
    fun render(source: Bitmap?, edit: StickerEdit, canvasSide: Int): Bitmap {
        ensure(canvasSide)
        val layer = checkNotNull(content)
        val target = checkNotNull(output)
        val size = canvasSide.toFloat()
        layer.eraseColor(Color.TRANSPARENT)
        val canvas = Canvas(layer)
        if (source != null) drawSource(canvas, source, edit.placement, size)
        for (op in edit.mask) applyMask(canvas, op, source, edit.placement, size)
        clipShape(canvas, edit.shape, size)
        for (stroke in edit.doodles) drawStroke(canvas, stroke, size, stroke.color, PorterDuff.Mode.SRC_OVER)
        for (overlay in edit.overlays) drawOverlay(canvas, overlay, size)

        target.eraseColor(Color.TRANSPARENT)
        val out = Canvas(target)
        edit.outline?.takeIf { it.width > 0f }?.let { outline ->
            drawOutline(out, layer, outline.width.coerceAtMost(MAX_OUTLINE) * size, outline.color)
        }
        out.drawBitmap(layer, 0f, 0f, bitmapPaint)
        return target
    }

    /** Frees the scratch bitmaps (after a conversion, or when the editor closes). */
    fun release() {
        content?.recycle()
        output?.recycle()
        content = null
        output = null
        side = 0
    }

    private fun ensure(canvasSide: Int) {
        require(canvasSide in 1..MAX_SIDE)
        if (canvasSide == side) return
        release()
        side = canvasSide
        content = createBitmap(canvasSide, canvasSide)
        output = createBitmap(canvasSide, canvasSide)
    }

    /** Fits the source inside the canvas (aspect kept), then applies the person's scale, turn and move. */
    private fun drawSource(canvas: Canvas, source: Bitmap, placement: Placement, size: Float) {
        val fit = min(size / source.width, size / source.height)
        val scale = fit * placement.scale.coerceIn(Placement.MIN_SCALE, Placement.MAX_SCALE)
        matrix.reset()
        matrix.postTranslate(-source.width / 2f, -source.height / 2f)
        matrix.postScale(scale, scale)
        matrix.postRotate(placement.rotation)
        matrix.postTranslate(size / 2f + placement.offsetX * size, size / 2f + placement.offsetY * size)
        canvas.drawBitmap(source, matrix, bitmapPaint)
    }

    private fun applyMask(canvas: Canvas, op: MaskOp, source: Bitmap?, placement: Placement, size: Float) {
        when (op) {
            is MaskOp.Erase -> drawStroke(canvas, op.stroke, size, Color.BLACK, PorterDuff.Mode.CLEAR)
            is MaskOp.Restore -> if (source != null) {
                // The brush's area, as a fill, clips a fresh draw of the source: what was erased comes back.
                val area = Path()
                configureStroke(op.stroke, size, Color.BLACK)
                strokePaint.getFillPath(path(op.stroke, size, close = false), area)
                canvas.withClip(area) {
                    drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                    drawSource(this, source, placement, size)
                }
            }
            is MaskOp.Lasso -> if (op.outline.pointCount >= MIN_LASSO_POINTS) {
                keepInside(canvas, path(op.outline, size, close = true))
            }
        }
    }

    private fun clipShape(canvas: Canvas, shape: StickerShape, size: Float) {
        val path = when (shape) {
            StickerShape.Free -> return
            StickerShape.Square -> Path().apply { addRect(0f, 0f, size, size, Path.Direction.CW) }
            StickerShape.Circle -> Path().apply { addCircle(size / 2f, size / 2f, size / 2f, Path.Direction.CW) }
            StickerShape.RoundedSquare -> Path().apply {
                addRoundRect(RectF(0f, 0f, size, size), size * CORNER, size * CORNER, Path.Direction.CW)
            }
            StickerShape.Heart -> ShapePaths.heart(size / 2f, size / 2f, size * HEART_SCALE)
            StickerShape.Star -> ShapePaths.star(size / 2f, size / 2f, size / 2f, size * STAR_INNER)
        }
        keepInside(canvas, path)
    }

    /** Clears everything outside [path]. */
    private fun keepInside(canvas: Canvas, path: Path) {
        path.fillType = Path.FillType.INVERSE_WINDING
        canvas.drawPath(path, clearPaint)
    }

    private fun drawStroke(canvas: Canvas, stroke: Stroke, size: Float, color: Int, mode: PorterDuff.Mode) {
        if (stroke.pointCount == 0) return
        configureStroke(stroke, size, color)
        strokePaint.xfermode = if (mode == PorterDuff.Mode.SRC_OVER) null else PorterDuffXfermode(mode)
        canvas.drawPath(path(stroke, size, close = false), strokePaint)
        strokePaint.xfermode = null
    }

    private fun configureStroke(stroke: Stroke, size: Float, color: Int) {
        strokePaint.color = color
        strokePaint.strokeWidth = (stroke.width.coerceIn(MIN_STROKE, MAX_STROKE) * size)
    }

    private fun path(stroke: Stroke, size: Float, close: Boolean): Path = Path().apply {
        moveTo(stroke.x(0) * size, stroke.y(0) * size)
        // A single tap still leaves a dot.
        if (stroke.pointCount == 1) lineTo(stroke.x(0) * size + DOT, stroke.y(0) * size)
        for (i in 1 until stroke.pointCount) lineTo(stroke.x(i) * size, stroke.y(i) * size)
        if (close) close()
    }

    private fun drawOverlay(canvas: Canvas, overlay: Overlay, size: Float) {
        val text = overlay.text.take(Overlay.MAX_CHARS)
        if (text.isBlank()) return
        textPaint.typeface = typeface(overlay.font)
        textPaint.textSize = overlay.size.coerceIn(MIN_TEXT, MAX_TEXT) * size
        // Long text shrinks to the canvas width instead of being cut.
        val width = textPaint.measureText(text)
        if (width > size * TEXT_WIDTH) textPaint.textSize *= size * TEXT_WIDTH / width
        val x = overlay.x * size
        val baseline = overlay.y * size - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.withRotation(overlay.rotation, x, overlay.y * size) {
            overlay.outlineColor?.let { outline ->
                textPaint.style = Paint.Style.STROKE
                textPaint.strokeJoin = Paint.Join.ROUND
                textPaint.strokeWidth = textPaint.textSize * TEXT_OUTLINE
                textPaint.color = outline
                drawText(text, x, baseline, textPaint)
            }
            textPaint.style = Paint.Style.FILL
            textPaint.color = overlay.color
            drawText(text, x, baseline, textPaint)
        }
    }

    /**
     * The classic sticker border: the layer's silhouette, tinted, drawn at [OUTLINE_STEPS] offsets around a circle of
     * radius [width] beneath the layer. O(steps x side squared).
     */
    private fun drawOutline(canvas: Canvas, layer: Bitmap, width: Float, color: Int) {
        val alpha = layer.extractAlpha()
        try {
            tintPaint.color = color
            for (step in 0 until OUTLINE_STEPS) {
                val angle = 2.0 * PI * step / OUTLINE_STEPS
                canvas.drawBitmap(alpha, (cos(angle) * width).toFloat(), (sin(angle) * width).toFloat(), tintPaint)
            }
            // Fill the inside too, so a thin gap never shows between the border and the picture.
            canvas.drawBitmap(alpha, 0f, 0f, tintPaint)
        } finally {
            alpha.recycle()
        }
    }

    companion object {
        const val MAX_SIDE = 1_024
        private const val CORNER = 0.18f
        private const val HEART_SCALE = 0.5f
        private const val STAR_INNER = 0.21f
        private const val MIN_LASSO_POINTS = 3
        private const val MIN_STROKE = 0.002f
        private const val MAX_STROKE = 0.3f
        private const val MAX_OUTLINE = 0.08f
        private const val MIN_TEXT = 0.03f
        private const val MAX_TEXT = 0.6f
        private const val TEXT_WIDTH = 0.94f
        private const val TEXT_OUTLINE = 0.16f
        private const val OUTLINE_STEPS = 16
        private const val DOT = 0.01f
    }
}
