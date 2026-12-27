package nook.feature.play.games

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nook.core.common.error.ErrorCode
import nook.core.designsystem.component.NookBadge
import nook.core.designsystem.component.NookChevron
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookGroup
import nook.core.designsystem.component.NookListRow
import nook.core.designsystem.component.NookTopBar
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import nook.core.games.KnowMe
import nook.core.games.PickState
import nook.core.games.RatherState
import nook.core.games.TicTacToe
import nook.core.games.TruthsState
import nook.core.games.TwoTruths
import nook.core.games.Wavelength
import nook.core.games.WouldYouRather
import nook.core.protocol.chat.MessageId
import nook.feature.play.R

/**
 * The Play page (FUN_ACTIVITIES.md section 3, ADR-099, ADR-120, UX_SPEC.md section 3.14), reached from Our space:
 * "Start a game" (tic-tac-toe, "Would you rather", "How well do you know me", "Two truths and a lie", "On the same
 * wavelength"), the games in progress and recently finished with their status, and each game's
 * board. A game's state is always the one replayed from its log on this phone.
 */
@Composable
fun PlayScreen(viewModel: PlayViewModel, onBack: () -> Unit) {
    val board by viewModel.board.collectAsStateWithLifecycle()
    val problem by viewModel.problem.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    val current = board
    val game = open?.let(MessageId::parse)?.let { current?.game(it) }
    if (game != null && current != null) {
        val close = {
            viewModel.dismissProblem()
            open = null
        }
        BackHandler(onBack = close)
        GameScreen(
            view = game,
            board = current,
            busy = busy,
            problem = problem,
            viewModel = viewModel,
            onBack = close,
            onOpen = { open = it.text },
        )
    } else {
        Overview(current, busy, problem, viewModel, onBack = onBack, onOpen = { open = it.text })
    }
}

@Composable
private fun Overview(
    board: GameBoard?,
    busy: Boolean,
    problem: ErrorCode?,
    viewModel: PlayViewModel,
    onBack: () -> Unit,
    onOpen: (MessageId) -> Unit,
) {
    Column(Modifier.fillMaxSize().background(Nook.colors.background)) {
        NookTopBar(
            title = stringResource(R.string.play_title),
            onBack = onBack,
            backLabel = stringResource(R.string.play_back),
        )
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = Nook.spacing.md),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.widthIn(max = PAGE_MAX_WIDTH)) {
                Problem(problem, viewModel::dismissProblem)
                val canStart = board?.canStart == true && !busy
                NookGroup(
                    header = stringResource(R.string.play_start_header),
                    footer = if (board != null && !board.canStart) stringResource(R.string.play_full) else null,
                ) {
                    NookListRow(
                        title = stringResource(R.string.play_tictactoe),
                        supporting = stringResource(R.string.play_tictactoe_hint),
                        icon = NookIcons.Check,
                        onClick = if (canStart) ({ viewModel.begin(TicTacToe.kind, onOpen) }) else null,
                        trailing = { NookChevron() },
                    )
                    NookListRow(
                        title = stringResource(R.string.play_rather),
                        supporting = stringResource(R.string.play_rather_hint),
                        icon = NookIcons.Heart,
                        onClick = if (canStart) ({ viewModel.begin(WouldYouRather.kind, onOpen) }) else null,
                        trailing = { NookChevron() },
                    )
                    MoreGames(canStart) { kind -> viewModel.begin(kind, onOpen) }
                }
                val games = board?.games.orEmpty()
                NookGroup(
                    header = stringResource(R.string.play_games_header),
                    footer = stringResource(R.string.play_footer),
                ) {
                    if (board != null && games.isEmpty()) {
                        Text(
                            stringResource(R.string.play_empty),
                            style = Nook.type.body,
                            color = Nook.colors.textSecondary,
                            modifier = Modifier.padding(Nook.spacing.md),
                        )
                    }
                    games.forEach { view ->
                        val status = GameStatus.of(view)
                        NookListRow(
                            title = stringResource(titleOf(view.kind)),
                            supporting = statusText(view, status),
                            onClick = { onOpen(view.id) },
                            trailing = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (status.asksMe) NookBadge(stringResource(R.string.play_badge_turn))
                                    NookChevron()
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

/** The ADR-120 games in "Start a game", in the same list row form as the others. */
@Composable
private fun MoreGames(canStart: Boolean, onStart: (Int) -> Unit) {
    val rows = listOf(
        Triple(KnowMe.kind, R.string.play_knowme_hint, NookIcons.Star),
        Triple(TwoTruths.kind, R.string.play_truths_hint, NookIcons.Edit),
        Triple(Wavelength.kind, R.string.play_wavelength_hint, NookIcons.Smile),
    )
    rows.forEach { (kind, hint, icon) ->
        NookListRow(
            title = stringResource(titleOf(kind)),
            supporting = stringResource(hint),
            icon = icon,
            onClick = if (canStart) ({ onStart(kind) }) else null,
            trailing = { NookChevron() },
        )
    }
}

/** One game's page: its board, status, and Play again or End game. */
@Composable
private fun GameScreen(
    view: GameView,
    board: GameBoard,
    busy: Boolean,
    problem: ErrorCode?,
    viewModel: PlayViewModel,
    onBack: () -> Unit,
    onOpen: (MessageId) -> Unit,
) {
    Column(Modifier.fillMaxSize().background(Nook.colors.background)) {
        NookTopBar(
            title = stringResource(titleOf(view.kind)),
            onBack = onBack,
            backLabel = stringResource(R.string.play_back),
        )
        Column(
            Modifier
                .fillMaxSize()
                // ADR-122: a statement field (Two truths and a lie) stays above the keyboard.
                .imePadding()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(Nook.spacing.md),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                Modifier.widthIn(max = PAGE_MAX_WIDTH).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(Nook.spacing.md),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Problem(problem, viewModel::dismissProblem)
                val status = GameStatus.of(view)
                TurnIndicator(statusText(view, status), status.asksMe)
                // A troubled game takes no moves (it fails closed); only End game stays.
                val playable = !busy && status != GameStatus.Troubled
                val myTurn = playable && status == GameStatus.YourTurn
                when (view.kind) {
                    TicTacToe.kind -> TicTacToeBoard(view, enabled = myTurn) { cell ->
                        viewModel.place(view.id, cell)
                    }
                    WouldYouRather.kind -> RatherBoard(view, board, enabled = playable) { option ->
                        viewModel.pick(view.id, option)
                    }
                    KnowMe.kind -> KnowMeBoard(view, board, enabled = playable) { self, guess ->
                        viewModel.answer(view.id, self, guess)
                    }
                    Wavelength.kind -> WavelengthBoard(view, board, enabled = playable) { option ->
                        viewModel.pick(view.id, option)
                    }
                    TwoTruths.kind -> TruthsBoard(
                        view = view,
                        board = board,
                        enabled = playable,
                        onTell = { statements, lie -> viewModel.tell(view.id, statements, lie) },
                        onGuess = { pick -> viewModel.guess(view.id, pick) },
                    )
                }
                Afterwards(view, busy, viewModel, onBack, onOpen)
            }
        }
    }
}

/** Play again (or open the rematch the partner started) once finished, and End game with a confirmation. */
@Composable
private fun Afterwards(
    view: GameView,
    busy: Boolean,
    viewModel: PlayViewModel,
    onBack: () -> Unit,
    onOpen: (MessageId) -> Unit,
) {
    val rematch = view.rematch
    when {
        rematch != null -> NookCompactButton(stringResource(R.string.play_open_rematch), onClick = { onOpen(rematch) })
        view.finished -> NookCompactButton(
            stringResource(R.string.play_again),
            onClick = { viewModel.rematch(view.id, onOpen) },
            enabled = !busy,
        )
    }
    var confirming by rememberSaveable(view.id.text) { mutableStateOf(false) }
    if (confirming) {
        Text(stringResource(R.string.play_end_confirm), style = Nook.type.body, color = Nook.colors.textPrimary)
        Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.sm)) {
            NookCompactButton(stringResource(R.string.play_end_no), onClick = { confirming = false })
            NookCompactButton(
                stringResource(R.string.play_end_yes),
                onClick = { viewModel.leave(view.id, onBack) },
                enabled = !busy,
            )
        }
    } else {
        NookCompactButton(stringResource(R.string.play_end), onClick = { confirming = true })
    }
}

@Composable
private fun TurnIndicator(text: String, mine: Boolean) {
    Box(
        Modifier
            .fillMaxWidth()
            .background(if (mine) Nook.colors.surfaceRaised else Nook.colors.surface, Nook.shapes.pill)
            .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.sm),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = Nook.type.label,
            color = if (mine) Nook.colors.us else Nook.colors.textSecondary,
            modifier = Modifier.politeLiveRegion(),
        )
    }
}

@Composable
private fun Problem(problem: ErrorCode?, onDismiss: () -> Unit) {
    val code = problem ?: return
    Row(
        Modifier.fillMaxWidth().padding(vertical = Nook.spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
    ) {
        Text(problemText(code), style = Nook.type.caption, color = Nook.colors.danger, modifier = Modifier.weight(1f))
        NookCompactButton(stringResource(R.string.play_problem_dismiss), onClick = onDismiss)
    }
}

@Composable
private fun problemText(code: ErrorCode): String = stringResource(
    when (code) {
        ErrorCode.PLATFORM_RESOURCE_EXHAUSTED -> R.string.play_problem_full
        ErrorCode.STORAGE_CONSTRAINT_VIOLATION -> R.string.play_problem_already
        else -> R.string.play_problem_generic
    },
)

private fun titleOf(kind: Int): Int = when (kind) {
    TicTacToe.kind -> R.string.play_tictactoe
    KnowMe.kind -> R.string.play_knowme
    TwoTruths.kind -> R.string.play_truths
    Wavelength.kind -> R.string.play_wavelength
    else -> R.string.play_rather
}

@Composable
private fun statusText(view: GameView, status: GameStatus): String = when (status) {
    GameStatus.YourTurn -> stringResource(R.string.play_status_your_turn)
    GameStatus.TheirTurn -> stringResource(R.string.play_status_their_turn)
    GameStatus.YourPick -> stringResource(R.string.play_status_your_pick)
    GameStatus.WaitingPick -> stringResource(R.string.play_status_waiting_pick)
    GameStatus.Revealing -> stringResource(R.string.play_status_revealing)
    GameStatus.YouWon -> stringResource(R.string.play_status_you_won)
    GameStatus.TheyWon -> stringResource(R.string.play_status_they_won)
    GameStatus.Draw -> stringResource(R.string.play_status_draw)
    GameStatus.CatchingUp -> stringResource(R.string.play_status_catching_up)
    GameStatus.Troubled -> stringResource(R.string.play_status_troubled)
    GameStatus.RatherDone -> {
        val state = view.replayed.state as? RatherState
        stringResource(R.string.play_rather_done, state?.matches ?: 0, state?.rounds ?: 0)
    }
    GameStatus.YourTell -> stringResource(R.string.play_status_your_tell)
    GameStatus.WaitingTell -> stringResource(R.string.play_status_waiting_tell)
    GameStatus.YourGuess -> stringResource(R.string.play_status_your_guess)
    GameStatus.WaitingGuess -> stringResource(R.string.play_status_waiting_guess)
    GameStatus.Finished -> finishedText(view)
}

/** The summary of a finished ADR-120 game: scores are shown once, calmly, and never kept beyond the game. */
@Composable
private fun finishedText(view: GameView): String = when (val state = view.replayed.state) {
    is PickState -> if (view.kind == KnowMe.kind) {
        stringResource(R.string.play_knowme_done, KnowMe.score(state, view.me), KnowMe.score(state, view.partner))
    } else {
        stringResource(R.string.play_wavelength_done, Wavelength.matches(state), state.rounds)
    }
    is TruthsState -> stringResource(R.string.play_truths_done, state.found(view.me), state.found(view.partner))
    else -> stringResource(R.string.play_status_finished)
}

private val PAGE_MAX_WIDTH = 480.dp
