package nook.core.stickers.edit

/** Crop shapes of the sticker editor (STICKERS.md section 1.3). Free keeps the whole canvas. */
enum class StickerShape { Free, Square, Circle, RoundedSquare, Heart, Star }

/** Fonts for text overlays: bundled faces only, no downloads (ADR-017). */
enum class TextFont { Sans, Serif, Hand }

/**
 * A freehand line in canvas coordinates (0 to 1 on both axes, so one edit renders at any canvas size and on every
 * frame). [width] is a fraction of the canvas side. Points are x, y pairs, at most [MAX_POINTS] of them.
 */
class Stroke(points: FloatArray, val width: Float, val color: Int) {
    private val xy: FloatArray = points.copyOf(minOf(points.size - points.size % 2, MAX_POINTS * 2))

    val pointCount: Int get() = xy.size / 2

    fun x(i: Int): Float = xy[2 * i]

    fun y(i: Int): Float = xy[2 * i + 1]

    /** This stroke with one more point; unchanged at [MAX_POINTS]. */
    fun plus(x: Float, y: Float): Stroke =
        if (pointCount >= MAX_POINTS) this else Stroke(xy + floatArrayOf(x, y), width, color)

    override fun toString(): String = "Stroke($pointCount)"

    companion object {
        const val MAX_POINTS = 2_000
    }
}

/** Cut-out steps, applied in order to the mask: erase and restore brushes, and a lasso that keeps only its inside. */
sealed interface MaskOp {
    class Erase(val stroke: Stroke) : MaskOp

    class Restore(val stroke: Stroke) : MaskOp

    class Lasso(val outline: Stroke) : MaskOp
}

/** The white sticker border (or any colour): [width] is a fraction of the canvas side. */
data class Outline(val width: Float = 0.025f, val color: Int = WHITE) {
    companion object {
        const val WHITE = -1
    }
}

/** Text or emoji placed on the sticker; [x] and [y] are its centre, [size] its height, all canvas fractions. */
data class Overlay(
    val text: String,
    val x: Float = 0.5f,
    val y: Float = 0.8f,
    val size: Float = 0.14f,
    val rotation: Float = 0f,
    val color: Int = Outline.WHITE,
    val outlineColor: Int? = BLACK,
    val font: TextFont = TextFont.Sans,
) {
    companion object {
        const val BLACK = 0xFF000000.toInt()
        const val MAX_CHARS = 60
    }
}

/**
 * Where the source sits on the canvas: fitted inside it, then scaled by [scale], turned by [rotation] degrees and
 * moved by [offsetX] and [offsetY] (canvas fractions). Pinch and drag in the editor change only this.
 */
data class Placement(
    val scale: Float = 1f,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
    val rotation: Float = 0f
) {
    companion object {
        const val MIN_SCALE = 0.2f
        const val MAX_SCALE = 8f
    }
}

/**
 * Everything the editor did to a source, as data (STICKERS.md section 1.3). Rendering applies it the same way to a
 * still image and to each frame of an animation, so overlays and cut-outs hold across all frames. Bounded: at most
 * [MAX_MASK_OPS] cut-out steps, [MAX_DOODLES] doodle lines and [MAX_OVERLAYS] overlays.
 */
data class StickerEdit(
    val placement: Placement = Placement(),
    val shape: StickerShape = StickerShape.Free,
    val mask: List<MaskOp> = emptyList(),
    val outline: Outline? = null,
    val doodles: List<Stroke> = emptyList(),
    val overlays: List<Overlay> = emptyList(),
) {
    fun withMask(op: MaskOp): StickerEdit = if (mask.size >= MAX_MASK_OPS) this else copy(mask = mask + op)

    fun withDoodle(stroke: Stroke): StickerEdit =
        if (doodles.size >= MAX_DOODLES) this else copy(doodles = doodles + stroke)

    fun withOverlay(overlay: Overlay): StickerEdit = if (overlays.size >= MAX_OVERLAYS) {
        this
    } else {
        copy(overlays = overlays + overlay.copy(text = overlay.text.take(Overlay.MAX_CHARS)))
    }

    companion object {
        const val MAX_MASK_OPS = 200
        const val MAX_DOODLES = 200
        const val MAX_OVERLAYS = 20
    }
}

/**
 * Undo and redo over immutable edits, bounded to [capacity] steps (the oldest is dropped). O(1) per step; the edits
 * share their unchanged lists, so memory is the steps' own additions.
 */
class EditHistory(initial: StickerEdit = StickerEdit(), private val capacity: Int = DEFAULT_CAPACITY) {
    private val undo = ArrayDeque<StickerEdit>()
    private val redo = ArrayDeque<StickerEdit>()

    var current: StickerEdit = initial
        private set

    val canUndo: Boolean get() = undo.isNotEmpty()
    val canRedo: Boolean get() = redo.isNotEmpty()

    fun push(next: StickerEdit) {
        if (next == current) return
        undo.addLast(current)
        if (undo.size > capacity) undo.removeFirst()
        redo.clear()
        current = next
    }

    fun undo(): StickerEdit {
        if (undo.isEmpty()) return current
        redo.addLast(current)
        current = undo.removeLast()
        return current
    }

    fun redo(): StickerEdit {
        if (redo.isEmpty()) return current
        undo.addLast(current)
        current = redo.removeLast()
        return current
    }

    companion object {
        const val DEFAULT_CAPACITY = 40
    }
}
