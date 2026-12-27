package nook.feature.planner.doodle

/**
 * The board's coordinate space (ADR-115): integer units on a 3:4 portrait sheet, the same on every phone whatever
 * its screen, so a stroke drawn on one phone lands in the same place on the other. A unit is about a third of a pixel
 * on a 1080-pixel-wide board, so quantizing to units is invisible.
 */
object BoardSpace {
    /** x runs from 0 to [WIDTH] - 1. */
    const val WIDTH = 3072

    /** y runs from 0 to [HEIGHT] - 1. */
    const val HEIGHT = 4096

    /** Width over height, for laying the sheet out on a screen. */
    const val ASPECT = WIDTH.toFloat() / HEIGHT

    /** Inks in the design palette: the encoded colour is an index into it (DoodleInks in the UI). */
    const val PALETTE_SIZE = 8
}

/** The three pen widths, in board units (about 3.5, 8 and 20 pixels on a 1080-pixel-wide board). */
enum class PenWidth(val units: Int) {
    Fine(10),
    Medium(24),
    Bold(56),
}

/**
 * One simplified, quantized stroke (ADR-115): an ink index into the design palette, a pen width, and 1 to
 * [StrokeCodec.MAX_POINTS] points inside [BoardSpace]. One point is a dot. Immutable: the arrays are copied in and
 * never handed out (the renderer reads them through [x] and [y]).
 *
 * Who drew a stroke is not part of it: that comes from the engine's authenticated author of the value
 * ([DoodleStroke.mine]), never from bytes the partner could write (ADR-115 item 3). Content: [toString] is redacted.
 */
class Stroke(val ink: Int, val width: PenWidth, xs: IntArray, ys: IntArray) {
    private val xs: IntArray = xs.copyOf()
    private val ys: IntArray = ys.copyOf()

    init {
        require(ink in 0 until BoardSpace.PALETTE_SIZE) { "Invariant: ink" }
        require(this.xs.size == this.ys.size && this.xs.size in 1..StrokeCodec.MAX_POINTS) { "Invariant: points" }
        require(this.xs.all { it in 0 until BoardSpace.WIDTH } && this.ys.all { it in 0 until BoardSpace.HEIGHT }) {
            "Invariant: inside the board"
        }
    }

    val size: Int get() = xs.size

    fun x(index: Int): Int = xs[index]

    fun y(index: Int): Int = ys[index]

    override fun equals(other: Any?): Boolean = other is Stroke && other.ink == ink && other.width == width &&
        other.xs.contentEquals(xs) && other.ys.contentEquals(ys)

    override fun hashCode(): Int = ((ink * HASH + width.hashCode()) * HASH + xs.contentHashCode()) * HASH +
        ys.contentHashCode()

    override fun toString(): String = "Stroke(redacted)"

    private companion object {
        const val HASH = 31
    }
}
