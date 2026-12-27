package nook.feature.play.games

import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import nook.core.designsystem.component.NookBadge
import nook.core.designsystem.theme.Nook
import nook.core.games.RatherState
import nook.core.games.TicTacToe
import nook.core.games.TicTacToeState
import nook.feature.play.R

/** Read changes to this text aloud politely (the turn indicator). */
internal fun Modifier.politeLiveRegion(): Modifier = semantics { liveRegion = LiveRegionMode.Polite }

/** True when motion should be skipped: the theme's reduce-motion flag, or the system animator scale at 0. */
@Composable
internal fun rememberStill(): Boolean {
    val context = LocalContext.current
    return Nook.motion.reduceMotion || remember(context) {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }
}

/**
 * The tic-tac-toe board (ADR-099): a 3 × 3 grid of 88 dp cells (above the 48 dp minimum), this person's marks in
 * their accent and the partner's in the partner accent, the winning line on a raised tone. An empty cell is a button
 * only on this person's turn; every cell tells TalkBack its row, column and whose mark it holds. A new mark fades in
 * over the short duration, or appears at once with reduce motion.
 */
@Composable
internal fun TicTacToeBoard(view: GameView, enabled: Boolean, onCell: (Int) -> Unit) {
    val state = view.replayed.state as? TicTacToeState ?: return
    val winning = TicTacToe.LINES.getOrNull(state.line)?.toSet().orEmpty()
    val still = rememberStill()
    Legend(view)
    Column(verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        for (row in 0 until SIDE) {
            Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
                for (column in 0 until SIDE) {
                    val cell = row * SIDE + column
                    Cell(view, state.at(cell), row, column, cell in winning, still, enabled && state.at(cell) == 0) {
                        onCell(cell)
                    }
                }
            }
        }
    }
}

@Composable
private fun Legend(view: GameView) {
    Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.lg), verticalAlignment = Alignment.CenterVertically) {
        LegendEntry(mark = view.me + 1, color = Nook.colors.mine, label = stringResource(R.string.play_rather_you))
        LegendEntry(
            mark = view.partner + 1,
            color = Nook.colors.partner,
            label = stringResource(R.string.play_rather_partner),
        )
    }
}

@Composable
private fun LegendEntry(mark: Int, color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        Mark(mark, color, Modifier.size(LEGEND_MARK))
        Text(label, style = Nook.type.caption, color = Nook.colors.textSecondary)
    }
}

@Composable
private fun Cell(
    view: GameView,
    mark: Int,
    row: Int,
    column: Int,
    winning: Boolean,
    still: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val description = when {
        mark == 0 -> stringResource(R.string.play_cell_empty, row + 1, column + 1)
        mark - 1 == view.me -> stringResource(R.string.play_cell_mine, row + 1, column + 1)
        else -> stringResource(R.string.play_cell_theirs, row + 1, column + 1)
    }
    val color = if (mark - 1 == view.me) Nook.colors.mine else Nook.colors.partner
    // Starts hidden only for a mark that appears while the board is shown (an empty cell filling in).
    val shown = remember(mark != 0) { Animatable(if (still || mark != 0) 1f else 0f) }
    val millis = if (still) 0 else Nook.motion.mediumMillis
    LaunchedEffect(mark) {
        if (mark != 0) shown.animateTo(1f, tween(millis))
    }
    Box(
        Modifier
            .size(CELL)
            .clip(Nook.shapes.input)
            .background(if (winning) Nook.colors.surfaceRaised else Nook.colors.surface)
            .border(HAIRLINE, Nook.colors.hairline, Nook.shapes.input)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .clearAndSetSemantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        if (mark != 0) Mark(mark, color, Modifier.size(CELL_MARK).alpha(shown.value))
    }
}

/** A drawn mark: a cross for slot 0's (mark 1), a ring for slot 1's (mark 2). Decorative. */
@Composable
private fun Mark(mark: Int, color: Color, modifier: Modifier) {
    Canvas(modifier) {
        val stroke = size.minDimension * STROKE_RATIO
        if (mark == 1) {
            drawLine(color, Offset(0f, 0f), Offset(size.width, size.height), stroke)
            drawLine(color, Offset(size.width, 0f), Offset(0f, size.height), stroke)
        } else {
            drawCircle(color, radius = (size.minDimension - stroke) / 2, style = Stroke(stroke))
        }
    }
}

/**
 * The "Would you rather" board (ADR-099): the round, the card's two options as large buttons while this person has
 * not picked, then their own pick (shown on this phone only) while waiting, and every revealed round with both picks
 * side by side. Nothing of the partner's pick is shown before it is revealed and verified by replay.
 */
@Composable
internal fun RatherBoard(view: GameView, board: GameBoard, enabled: Boolean, onPick: (Int) -> Unit) {
    val state = view.replayed.state as? RatherState ?: return
    val still = rememberStill()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Nook.spacing.sm)) {
        if (!state.finished) {
            Caption(stringResource(R.string.play_round, state.round + 1, state.rounds))
            Text(
                stringResource(R.string.play_rather_prompt),
                style = Nook.type.title,
                color = Nook.colors.textPrimary,
                modifier = Modifier.semantics { heading() },
            )
            val options = options(board, state.cards[state.round])
            if (board.deck?.get(state.cards[state.round]) == null) {
                Caption(stringResource(R.string.play_rather_card_missing))
            }
            val pending = board.pendingPick(view)
            if (!state.committed(view.me)) {
                if (state.committed(view.partner)) {
                    Text(
                        stringResource(R.string.play_rather_partner_picked),
                        style = Nook.type.body,
                        color = Nook.colors.us,
                    )
                }
                Option(options.first, enabled) { onPick(0) }
                Option(options.second, enabled) { onPick(1) }
                Caption(stringResource(R.string.play_rather_hidden))
            } else if (pending != null) {
                val picked = if (pending == 0) options.first else options.second
                Text(
                    stringResource(R.string.play_rather_you_picked, picked),
                    style = Nook.type.body,
                    color = Nook.colors.mine,
                )
            }
        }
        for (round in (minOf(state.round, state.rounds) - 1) downTo 0) {
            RoundResult(view, board, state, round, still)
        }
    }
}

@Composable
internal fun Caption(text: String) {
    Text(text, style = Nook.type.caption, color = Nook.colors.textSecondary)
}

@Composable
internal fun Option(text: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .fillMaxWidth()
            .heightIn(min = OPTION_HEIGHT)
            .clip(Nook.shapes.card)
            .background(Nook.colors.surfaceRaised)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(Nook.spacing.md),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(text, style = Nook.type.body, color = Nook.colors.textPrimary)
    }
}

/** One revealed round: the card and both picks; fades in once, or appears at once with reduce motion. */
@Composable
private fun RoundResult(view: GameView, board: GameBoard, state: RatherState, round: Int, still: Boolean) {
    val mine = state.pick(round, view.me)
    val theirs = state.pick(round, view.partner)
    if (mine < 0 || theirs < 0) return
    val options = options(board, state.cards[round])
    val shown = remember(view.id, round) { Animatable(if (still) 1f else 0f) }
    val millis = if (still) 0 else Nook.motion.longMillis
    LaunchedEffect(view.id, round) { shown.animateTo(1f, tween(millis)) }
    Column(
        Modifier
            .fillMaxWidth()
            .alpha(shown.value)
            .clip(Nook.shapes.card)
            .background(Nook.colors.surface)
            .padding(Nook.spacing.md),
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.xxs),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.play_round, round + 1, state.rounds),
                style = Nook.type.caption,
                color = Nook.colors.textSecondary,
                modifier = Modifier.weight(1f),
            )
            if (mine == theirs) NookBadge(stringResource(R.string.play_rather_same))
        }
        Pick(
            stringResource(R.string.play_rather_you),
            if (mine == 0) options.first else options.second,
            Nook.colors.mine,
        )
        Pick(
            stringResource(R.string.play_rather_partner),
            if (theirs == 0) options.first else options.second,
            Nook.colors.partner,
        )
    }
}

@Composable
internal fun Pick(who: String, text: String, color: Color) {
    Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        Text(who, style = Nook.type.label, color = color)
        Text(text, style = Nook.type.body, color = Nook.colors.textPrimary, modifier = Modifier.weight(1f))
    }
}

/** The card's two options, or neutral labels when this phone's deck lacks the card (another edition). */
@Composable
private fun options(board: GameBoard, card: Int): Pair<String, String> {
    val found = board.deck?.get(card)
    return if (found != null) {
        found.first to found.second
    } else {
        stringResource(R.string.play_rather_option_first) to stringResource(R.string.play_rather_option_second)
    }
}

private const val SIDE = 3
private const val STROKE_RATIO = 0.12f
private val CELL = 88.dp
private val CELL_MARK = 44.dp
private val LEGEND_MARK = 14.dp
private val HAIRLINE = 1.dp
private val OPTION_HEIGHT = 64.dp
