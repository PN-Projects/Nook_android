package nook.core.designsystem.component

import androidx.compose.animation.core.InfiniteRepeatableSpec
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import nook.core.designsystem.R
import nook.core.designsystem.theme.Nook

/**
 * Loading placeholders (ADR-122, UX_SPEC.md section 4): while a list loads it shows the shape of what is coming instead
 * of a spinner, so the screen does not jump when the rows arrive. One gentle pulse per skeleton (one infinite
 * transition, read in the draw phase, so the pulse never recomposes the blocks); still when motion is reduced.
 * TalkBack reads the whole placeholder once as "Loading".
 */
object NookSkeleton {
    /** Rows or cells a placeholder draws at most: enough to fill a tall screen, never more (bounded work). */
    const val MAX_ITEMS = 12

    /** [requested] clamped to 1..[MAX_ITEMS]. */
    fun itemCount(requested: Int): Int = requested.coerceIn(1, MAX_ITEMS)

    /** Lowest and highest alpha of the pulse. */
    internal const val PULSE_LOW = 0.45f
    internal const val PULSE_HIGH = 0.9f
    internal const val PULSE_MILLIS = 900
}

/** The pulse shared by every block of one placeholder; a constant when motion is reduced. */
@Composable
private fun rememberPulse(): State<Float> {
    if (Nook.motion.reduceMotion) return remember { mutableFloatStateOf(NookSkeleton.PULSE_HIGH) }
    val transition = rememberInfiniteTransition(label = "skeleton")
    return transition.animateFloat(
        initialValue = NookSkeleton.PULSE_LOW,
        targetValue = NookSkeleton.PULSE_HIGH,
        animationSpec = pulseSpec(),
        label = "pulse",
    )
}

private fun pulseSpec(): InfiniteRepeatableSpec<Float> =
    infiniteRepeatable(tween(NookSkeleton.PULSE_MILLIS), repeatMode = RepeatMode.Reverse)

/** One placeholder block in the raised surface tone; [pulse] is read only while drawing. */
@Composable
fun NookSkeletonBlock(modifier: Modifier = Modifier, shape: Shape = Nook.shapes.input, pulse: State<Float>? = null) {
    Box(
        modifier
            .graphicsLayer { alpha = pulse?.value ?: NookSkeleton.PULSE_HIGH }
            .background(Nook.colors.surfaceRaised, shape),
    )
}

/** The placeholder's container: one TalkBack phrase, nothing inside it read on its own. */
@Composable
private fun SkeletonFrame(modifier: Modifier, content: @Composable (State<Float>) -> Unit) {
    val loading = stringResource(R.string.nook_loading)
    val pulse = rememberPulse()
    Box(modifier.clearAndSetSemantics { contentDescription = loading }) { content(pulse) }
}

/**
 * A list loading: [rows] placeholder rows shaped like [NookListRow] (a 40 dp circle, a title line and a shorter
 * supporting line). O(rows), rows at most [NookSkeleton.MAX_ITEMS].
 */
@Composable
fun NookSkeletonList(modifier: Modifier = Modifier, rows: Int = DEFAULT_ROWS) {
    SkeletonFrame(modifier.fillMaxWidth()) { pulse ->
        Column(Modifier.fillMaxWidth()) {
            repeat(NookSkeleton.itemCount(rows)) { index ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = ROW_HEIGHT)
                        .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Nook.spacing.md),
                ) {
                    NookSkeletonBlock(Modifier.size(CIRCLE), CircleShape, pulse)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
                        // Varied widths read as text rather than as a table of bars.
                        val title = TITLE_WIDTHS[index % TITLE_WIDTHS.size]
                        NookSkeletonBlock(Modifier.fillMaxWidth(title).height(LINE), pulse = pulse)
                        NookSkeletonBlock(Modifier.fillMaxWidth(SUPPORT_WIDTH).height(LINE_SMALL), pulse = pulse)
                    }
                }
            }
        }
    }
}

/**
 * A grid loading: [cells] square placeholders, [columns] to a row. O(cells), cells at most [NookSkeleton.MAX_ITEMS].
 */
@Composable
fun NookSkeletonGrid(modifier: Modifier = Modifier, cells: Int = NookSkeleton.MAX_ITEMS, columns: Int = 3) {
    val count = NookSkeleton.itemCount(cells)
    val perRow = columns.coerceIn(1, count)
    SkeletonFrame(modifier.fillMaxWidth()) { pulse ->
        Column(verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
            for (start in 0 until count step perRow) {
                Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
                    repeat(perRow) { offset ->
                        val cell = Modifier.weight(1f).aspectRatio(1f)
                        if (start + offset < count) NookSkeletonBlock(cell, pulse = pulse) else Box(cell)
                    }
                }
            }
        }
    }
}

/**
 * Message bubbles loading, alternating sides as a conversation does: [count] bubbles of varied widths. O(count),
 * count at most [NookSkeleton.MAX_ITEMS].
 */
@Composable
fun NookSkeletonBubbles(modifier: Modifier = Modifier, count: Int = DEFAULT_BUBBLES) {
    SkeletonFrame(modifier.fillMaxWidth()) { pulse ->
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = Nook.spacing.sm, vertical = Nook.spacing.xs),
            verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
        ) {
            repeat(NookSkeleton.itemCount(count)) { index ->
                val mine = index % 2 == 1
                val side = if (mine) Alignment.CenterEnd else Alignment.CenterStart
                Box(Modifier.fillMaxWidth(), contentAlignment = side) {
                    NookSkeletonBlock(
                        Modifier
                            .fillMaxWidth(BUBBLE_WIDTHS[index % BUBBLE_WIDTHS.size])
                            .height(BUBBLE_HEIGHT),
                        shape = Nook.shapes.card,
                        pulse = pulse,
                    )
                }
            }
        }
    }
}

private const val DEFAULT_ROWS = 6
private const val DEFAULT_BUBBLES = 8
private val ROW_HEIGHT: Dp = 72.dp
private val CIRCLE: Dp = 40.dp
private val LINE: Dp = 14.dp
private val LINE_SMALL: Dp = 10.dp
private val BUBBLE_HEIGHT: Dp = 40.dp
private const val SUPPORT_WIDTH = 0.4f
private val TITLE_WIDTHS = floatArrayOf(0.7f, 0.55f, 0.8f, 0.6f)
private val BUBBLE_WIDTHS = floatArrayOf(0.55f, 0.4f, 0.65f, 0.35f, 0.5f)
