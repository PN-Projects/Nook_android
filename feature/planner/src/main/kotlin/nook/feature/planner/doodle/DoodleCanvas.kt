package nook.feature.planner.doodle

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.PaintingStyle
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlin.math.roundToInt

/**
 * The drawing surface (ADR-115 item 6), sized by the caller to the board's 3:4 sheet.
 *
 * - **Baked layer.** Finished strokes are drawn once into an [ImageBitmap] ([BoardLayer]) and each frame draws that
 *   bitmap: a new stroke from either phone costs one stroke's drawing, not the board's. Only a new [BoardFrame]
 *   generation (an undo, a clear, a stroke that sorts before others), a new size or new inks bake again, O(n).
 * - **Pending and live strokes** are drawn over it each frame: this phone's strokes being saved (a few at most), and
 *   the stroke under the finger, kept in a local buffer of [DoodleViewModel.LIVE_POINTS] points whose count is the
 *   only state the draw reads, so moving a finger redraws without recomposing. A stroke longer than the buffer is
 *   saved and continued as a new stroke from the same point, which looks the same.
 * - **Input.** One finger draws; others are ignored. Every historical point of a move event is used, so fast strokes
 *   stay smooth. A stroke is committed when the finger lifts and dropped when the gesture is cancelled.
 *
 * [description] is what TalkBack reads ("Board with 42 strokes"); [enabled] false (a full board) ignores touches.
 */
@Composable
fun DoodleCanvas(
    frame: BoardFrame?,
    pending: List<DoodleStroke>,
    inks: List<Color>,
    pen: Pen,
    enabled: Boolean,
    description: String,
    onStroke: (FloatArray, FloatArray, Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val layer = remember { BoardLayer() }
    val live = remember { LiveStroke(DoodleViewModel.LIVE_POINTS) }
    val commit by rememberUpdatedState(onStroke)
    val palette = rememberUpdatedState(inks)
    val currentPen = rememberUpdatedState(pen)
    Canvas(
        modifier
            .semantics { contentDescription = description }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val scale = size.width.toFloat() / BoardSpace.WIDTH
                    if (scale <= 0f) return@awaitEachGesture
                    down.consume()
                    live.start(down.position.x / scale, down.position.y / scale)
                    var lifted = false
                    var tracking = true
                    try {
                        while (tracking) {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
                            if (change != null) {
                                follow(change, live, scale) { xs, ys, n -> commit(xs, ys, n) }
                                change.consume()
                                lifted = !change.pressed
                            }
                            // The finger lifted, or its pointer is gone (cancelled): either way the gesture ends.
                            tracking = change != null && change.pressed
                        }
                        if (lifted) commit(live.xs.copyOf(live.count), live.ys.copyOf(live.count), live.count)
                    } finally {
                        live.clear()
                    }
                }
            },
    ) {
        layer.draw(this, frame, palette.value)
        val scale = size.width / BoardSpace.WIDTH
        drawIntoCanvas { canvas ->
            pending.forEach { layer.drawStroke(canvas, it.stroke, palette.value, scale) }
            val count = live.count
            if (count > 0) layer.drawLive(canvas, live, count, currentPen.value, palette.value, scale)
        }
    }
}

/** The finger's points since the last event, in board units; a full buffer is saved and continued. */
private inline fun follow(
    change: PointerInputChange,
    live: LiveStroke,
    scale: Float,
    save: (FloatArray, FloatArray, Int) -> Unit,
) {
    val points = change.historical.map { it.position } + change.position
    for (point in points) {
        val x = point.x / scale
        val y = point.y / scale
        if (!live.add(x, y)) {
            save(live.xs.copyOf(live.count), live.ys.copyOf(live.count), live.count)
            val lastX = live.xs[live.count - 1]
            val lastY = live.ys[live.count - 1]
            live.start(lastX, lastY)
            live.add(x, y)
        }
    }
}

/** The stroke under the finger: a fixed buffer, and its count as the only state the draw reads. Main thread only. */
internal class LiveStroke(private val capacity: Int) {
    val xs = FloatArray(capacity)
    val ys = FloatArray(capacity)

    var count by mutableIntStateOf(0)
        private set

    fun start(x: Float, y: Float) {
        xs[0] = x
        ys[0] = y
        count = 1
    }

    /** False when full: the caller saves the stroke and starts a new one. */
    fun add(x: Float, y: Float): Boolean {
        if (count >= capacity) return false
        xs[count] = x
        ys[count] = y
        count++
        return true
    }

    fun clear() {
        count = 0
    }
}

/**
 * The baked layer: one bitmap the board's finished strokes are drawn into, kept between frames. It remembers the
 * generation and how many strokes of it are baked, so a frame that only appended draws only the new strokes.
 * Main thread only (it is used from the draw phase).
 */
internal class BoardLayer {
    private var bitmap: ImageBitmap? = null
    private var surface: Canvas? = null
    private var bakedInks: List<Color> = emptyList()
    private var generation = UNSET
    private var baked = 0
    private val path = Path()
    private val line = Paint().apply {
        style = PaintingStyle.Stroke
        strokeCap = StrokeCap.Round
        strokeJoin = StrokeJoin.Round
        isAntiAlias = true
    }
    private val dot = Paint().apply {
        style = PaintingStyle.Fill
        isAntiAlias = true
    }
    private val eraser = Paint().apply { blendMode = BlendMode.Clear }

    /** Brings the bitmap up to [frame] and draws it. O(new strokes · points), or O(all) after a new generation. */
    fun draw(scope: DrawScope, frame: BoardFrame?, inks: List<Color>) {
        val width = scope.size.width.roundToInt()
        val height = scope.size.height.roundToInt()
        if (width <= 0 || height <= 0) return
        var target = bitmap
        if (target == null || target.width != width || target.height != height) {
            target = ImageBitmap(width, height)
            bitmap = target
            surface = Canvas(target)
            generation = UNSET
        }
        val canvas = checkNotNull(surface)
        val strokes = frame?.strokes.orEmpty()
        val current = frame?.generation ?: NO_FRAME
        if (current != generation || inks != bakedInks || baked > strokes.size) {
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), eraser)
            generation = current
            bakedInks = inks
            baked = 0
        }
        val scale = width.toFloat() / BoardSpace.WIDTH
        for (i in baked until strokes.size) drawStroke(canvas, strokes[i].stroke, inks, scale)
        baked = strokes.size
        scope.drawImage(target)
    }

    fun drawStroke(canvas: Canvas, stroke: Stroke, inks: List<Color>, scale: Float) {
        if (inks.isEmpty()) return
        paint(canvas, stroke.size, ink(inks, stroke.ink), stroke.width.units * scale, { stroke.x(it) * scale }) {
            stroke.y(it) * scale
        }
    }

    /** The stroke under the finger, with the pen chosen now (the view model commits it with the same pen). */
    fun drawLive(canvas: Canvas, live: LiveStroke, count: Int, pen: Pen, inks: List<Color>, scale: Float) {
        if (inks.isEmpty()) return
        paint(canvas, count, ink(inks, pen.ink), pen.width.units * scale, { live.xs[it] * scale }) {
            live.ys[it] * scale
        }
    }

    /** The palette always has [BoardSpace.PALETTE_SIZE] inks; an index outside it (never decoded) takes the first. */
    private fun ink(inks: List<Color>, index: Int): Color = inks.getOrElse(index) { inks.first() }

    /** One point is a dot of the pen's width; more are a smooth line. */
    private inline fun paint(canvas: Canvas, n: Int, color: Color, width: Float, x: (Int) -> Float, y: (Int) -> Float) {
        if (n == 1) {
            dot.color = color
            canvas.drawCircle(Offset(x(0), y(0)), width / 2, dot)
            return
        }
        trace(n, x, y)
        line.color = color
        line.strokeWidth = width
        canvas.drawPath(path, line)
    }

    /**
     * A smooth path through [n] points: quadratic curves through the midpoints, with each point as the control, so
     * corners round off without overshooting. O(n).
     */
    private inline fun trace(n: Int, x: (Int) -> Float, y: (Int) -> Float) {
        path.reset()
        path.moveTo(x(0), y(0))
        for (i in 1 until n - 1) {
            path.quadraticTo(x(i), y(i), (x(i) + x(i + 1)) / 2, (y(i) + y(i + 1)) / 2)
        }
        path.lineTo(x(n - 1), y(n - 1))
    }

    private companion object {
        const val UNSET = Long.MIN_VALUE
        const val NO_FRAME = -1L
    }
}
