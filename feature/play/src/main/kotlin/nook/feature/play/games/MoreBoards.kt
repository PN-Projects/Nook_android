package nook.feature.play.games

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import nook.core.designsystem.component.NookBadge
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookTextField
import nook.core.designsystem.theme.Nook
import nook.core.games.KnowMe
import nook.core.games.OptionCard
import nook.core.games.PickRounds
import nook.core.games.PickState
import nook.core.games.TruthsState
import nook.core.games.TwoTruths
import nook.core.games.Wavelength
import nook.feature.play.R

/**
 * "How well do you know me" (ADR-120): the round's question, then two single-choice groups (about you, and your guess
 * of your partner's answer) sealed together, then this person's own answers (on this phone only) while waiting, the
 * running score, and every revealed round with both answers and both guesses. Nothing of the partner's answers is
 * shown before replay has verified their reveal.
 */
@Composable
internal fun KnowMeBoard(view: GameView, board: GameBoard, enabled: Boolean, onAnswer: (Int, Int) -> Unit) {
    val state = view.replayed.state as? PickState ?: return
    val still = rememberStill()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Nook.spacing.sm)) {
        if (state.round > 0) {
            Score(
                stringResource(
                    R.string.play_knowme_score,
                    KnowMe.score(state, view.me),
                    KnowMe.score(state, view.partner),
                ),
            )
        }
        if (!state.finished) {
            val card = OptionCardText.of(board.decks[KnowMe.kind]?.get(state.cards[state.round]))
            Caption(stringResource(R.string.play_round, state.round + 1, state.rounds))
            Heading(card.prompt ?: stringResource(R.string.play_card_missing))
            val pending = board.pendingSecret(view)
            if (!state.committed(view.me)) {
                if (state.committed(view.partner)) Note(stringResource(R.string.play_knowme_partner_answered))
                KnowMeChoice(view, card, enabled, onAnswer)
            } else if (pending != null && pending.size == 2) {
                val said = card.option(pending[0].toInt())
                val guessed = card.option(pending[1].toInt())
                Text(
                    stringResource(R.string.play_knowme_you_said, said, guessed),
                    style = Nook.type.body,
                    color = Nook.colors.mine,
                )
            }
        }
        for (round in (minOf(state.round, state.rounds) - 1) downTo 0) {
            val card = OptionCardText.of(board.decks[KnowMe.kind]?.get(state.cards[round]))
            Revealed(view.id.text, round, still) { KnowMeResult(view, state, round, card) }
        }
    }
}

/** One revealed "How well do you know me" round: both own answers, then both guesses with right or missed. */
@Composable
private fun KnowMeResult(view: GameView, state: PickState, round: Int, card: OptionCardText) {
    val me = view.me
    val partner = view.partner
    RoundHeader(stringResource(R.string.play_round, round + 1, state.rounds), card.prompt)
    Pick(stringResource(R.string.play_rather_you), card.option(KnowMe.self(state, round, me)), Nook.colors.mine)
    Pick(
        stringResource(R.string.play_rather_partner),
        card.option(KnowMe.self(state, round, partner)),
        Nook.colors.partner,
    )
    GuessLine(
        R.string.play_knowme_your_guess,
        card.option(KnowMe.guess(state, round, me)),
        KnowMe.right(state, round, me),
    )
    GuessLine(
        R.string.play_knowme_their_guess,
        card.option(KnowMe.guess(state, round, partner)),
        KnowMe.right(state, round, partner),
    )
}

/** The two answer groups and the seal button; both must be chosen. Choices survive rotation. */
@Composable
private fun KnowMeChoice(view: GameView, card: OptionCardText, enabled: Boolean, onAnswer: (Int, Int) -> Unit) {
    val round = (view.replayed.state as? PickState)?.round ?: 0
    var self by rememberSaveable(view.id.text, round) { mutableIntStateOf(-1) }
    var guess by rememberSaveable(view.id.text, round) { mutableIntStateOf(-1) }
    Label(stringResource(R.string.play_knowme_about_you))
    Choices(card, self, enabled) { self = it }
    Label(stringResource(R.string.play_knowme_guess_partner))
    Choices(card, guess, enabled) { guess = it }
    NookPrimaryButton(
        stringResource(R.string.play_knowme_seal),
        onClick = { onAnswer(self, guess) },
        enabled = enabled && self >= 0 && guess >= 0,
        modifier = Modifier.fillMaxWidth(),
    )
    Caption(stringResource(R.string.play_knowme_hidden))
}

/**
 * "On the same wavelength" (ADR-120): the prompt and its four words or emoji as large buttons while this person has
 * not picked, then their own pick (this phone only) while waiting, and every revealed round with both picks.
 */
@Composable
internal fun WavelengthBoard(view: GameView, board: GameBoard, enabled: Boolean, onPick: (Int) -> Unit) {
    val state = view.replayed.state as? PickState ?: return
    val still = rememberStill()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Nook.spacing.sm)) {
        if (!state.finished) {
            val card = OptionCardText.of(board.decks[Wavelength.kind]?.get(state.cards[state.round]))
            Caption(stringResource(R.string.play_round, state.round + 1, state.rounds))
            Caption(stringResource(R.string.play_wavelength_prompt))
            Heading(card.prompt ?: stringResource(R.string.play_card_missing))
            val pending = board.pendingSecret(view)
            if (!state.committed(view.me)) {
                if (state.committed(view.partner)) Note(stringResource(R.string.play_rather_partner_picked))
                for (option in 0 until PickRounds.OPTIONS) Option(card.option(option), enabled) { onPick(option) }
                Caption(stringResource(R.string.play_rather_hidden))
            } else if (pending != null) {
                Text(
                    stringResource(R.string.play_rather_you_picked, card.option(pending[0].toInt())),
                    style = Nook.type.body,
                    color = Nook.colors.mine,
                )
            }
        }
        for (round in (minOf(state.round, state.rounds) - 1) downTo 0) {
            val card = OptionCardText.of(board.decks[Wavelength.kind]?.get(state.cards[round]))
            val mine = Wavelength.pick(state, round, view.me)
            val theirs = Wavelength.pick(state, round, view.partner)
            Revealed(view.id.text, round, still) {
                RoundHeader(
                    stringResource(R.string.play_round, round + 1, state.rounds),
                    card.prompt,
                    badge = if (mine == theirs) stringResource(R.string.play_wavelength_same) else null,
                )
                Pick(stringResource(R.string.play_rather_you), card.option(mine), Nook.colors.mine)
                Pick(stringResource(R.string.play_rather_partner), card.option(theirs), Nook.colors.partner)
            }
        }
    }
}

/**
 * "Two truths and a lie" (ADR-120). The teller writes three statements and marks which one is not true; the lie's
 * position stays on this phone (sealed) until the partner has guessed. The guesser sees the three statements and
 * picks the one they think is the lie. Each finished round shows the statements, the lie and the guess.
 */
@Composable
internal fun TruthsBoard(
    view: GameView,
    board: GameBoard,
    enabled: Boolean,
    onTell: (List<String>, Int) -> Unit,
    onGuess: (Int) -> Unit,
) {
    val state = view.replayed.state as? TruthsState ?: return
    val still = rememberStill()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Nook.spacing.sm)) {
        if (!state.finished) {
            Caption(stringResource(R.string.play_round, state.round + 1, state.rounds))
            if (state.teller() == view.me) {
                Teller(view, board, state, enabled, onTell)
            } else {
                Guesser(state, enabled, onGuess)
            }
        }
        for (round in (minOf(state.round, state.rounds) - 1) downTo 0) {
            val mine = state.teller(round) == view.me
            Revealed(view.id.text, round, still) {
                val found = state.caught(round)
                val badge = when {
                    mine && found -> R.string.play_truths_they_found
                    mine -> R.string.play_truths_you_fooled
                    found -> R.string.play_truths_you_found
                    else -> R.string.play_truths_they_fooled
                }
                RoundHeader(
                    stringResource(R.string.play_round, round + 1, state.rounds),
                    stringResource(if (mine) R.string.play_truths_yours else R.string.play_truths_theirs),
                    badge = stringResource(badge),
                )
                for (index in 0 until TwoTruths.STATEMENTS) {
                    StatementLine(
                        text = state.statement(round, index).orEmpty(),
                        lie = index == state.lie(round),
                        guessed = index == state.guess(round),
                    )
                }
            }
        }
    }
}

@Composable
private fun Teller(
    view: GameView,
    board: GameBoard,
    state: TruthsState,
    enabled: Boolean,
    onTell: (List<String>, Int) -> Unit,
) {
    if (!state.committed) {
        Heading(stringResource(R.string.play_truths_write))
        val fields = key(view.id.text, state.round) { List(TwoTruths.STATEMENTS) { rememberTextFieldState() } }
        var lie by rememberSaveable(view.id.text, state.round) { mutableIntStateOf(-1) }
        val texts = fields.map { it.text.toString().trim() }
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
            fields.forEachIndexed { index, field ->
                StatementField(field, index, lie == index, enabled) { lie = index }
            }
        }
        val valid = texts.all(TwoTruths::validStatement)
        if (texts.any { it.isNotEmpty() && !TwoTruths.validStatement(it) }) {
            Text(stringResource(R.string.play_truths_too_long), style = Nook.type.caption, color = Nook.colors.danger)
        }
        NookPrimaryButton(
            stringResource(R.string.play_truths_send),
            onClick = { onTell(texts, lie) },
            enabled = enabled && valid && lie >= 0,
            modifier = Modifier.fillMaxWidth(),
        )
        Caption(stringResource(R.string.play_truths_hidden))
        return
    }
    // Written: this person's own statements, with their lie marked on this phone only, until the reveal.
    val lie = board.pendingSecret(view)?.firstOrNull()?.toInt() ?: -1
    for (index in 0 until TwoTruths.STATEMENTS) {
        StatementLine(state.statement(state.round, index).orEmpty(), lie == index, guessed = index == state.guess())
    }
    Note(
        stringResource(
            if (state.guess() < 0) R.string.play_truths_waiting_guess else R.string.play_status_revealing_truths,
        ),
    )
}

@Composable
private fun Guesser(state: TruthsState, enabled: Boolean, onGuess: (Int) -> Unit) {
    when {
        !state.told -> Note(stringResource(R.string.play_truths_waiting_tell))
        state.guess() < 0 -> {
            Heading(stringResource(R.string.play_truths_which))
            for (index in 0 until TwoTruths.STATEMENTS) {
                Option(state.statement(state.round, index).orEmpty(), enabled) { onGuess(index) }
            }
        }
        else -> {
            for (index in 0 until TwoTruths.STATEMENTS) {
                val text = state.statement(state.round, index).orEmpty()
                StatementLine(text, lie = false, guessed = index == state.guess())
            }
            Note(stringResource(R.string.play_status_revealing_truths))
        }
    }
}

/** One statement input with its "this one is the lie" choice (a radio button, 48 dp tall at least). */
@Composable
private fun StatementField(field: TextFieldState, index: Int, isLie: Boolean, enabled: Boolean, onLie: () -> Unit) {
    NookTextField(
        state = field,
        label = stringResource(R.string.play_truths_statement, index + 1),
        maxLength = TwoTruths.MAX_STATEMENT_BYTES,
        modifier = Modifier.fillMaxWidth(),
        keyboardType = KeyboardType.Text,
        imeAction = if (index < TwoTruths.STATEMENTS - 1) ImeAction.Next else ImeAction.Done,
    )
    ChoiceRow(stringResource(R.string.play_truths_is_lie), isLie, enabled, onLie)
}

/** A statement in a result or waiting view: the lie and the guess marked in words, not only in colour. */
@Composable
private fun StatementLine(text: String, lie: Boolean, guessed: Boolean) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(Nook.shapes.input)
            .background(if (lie) Nook.colors.surfaceRaised else Nook.colors.surface)
            .padding(Nook.spacing.sm),
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.xxs),
    ) {
        Text(text, style = Nook.type.body, color = Nook.colors.textPrimary)
        Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
            if (lie) NookBadge(stringResource(R.string.play_truths_the_lie))
            if (guessed) NookBadge(stringResource(R.string.play_truths_guessed))
        }
    }
}

/** A single-choice group of a card's four options. */
@Composable
private fun Choices(card: OptionCardText, selected: Int, enabled: Boolean, onSelect: (Int) -> Unit) {
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        for (option in 0 until PickRounds.OPTIONS) {
            ChoiceRow(card.option(option), selected == option, enabled) { onSelect(option) }
        }
    }
}

/** One selectable row (radio semantics), at least 48 dp tall; the selection is shown by outline and a word. */
@Composable
private fun ChoiceRow(text: String, selected: Boolean, enabled: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = CHOICE_HEIGHT)
            .clip(Nook.shapes.input)
            .background(if (selected) Nook.colors.surfaceRaised else Nook.colors.surface)
            .border(if (selected) SELECTED_BORDER else HAIRLINE, outline(selected), Nook.shapes.input)
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect)
            .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, style = Nook.type.body, color = Nook.colors.textPrimary, modifier = Modifier.weight(1f))
        if (selected) NookBadge(stringResource(R.string.play_chosen))
    }
}

@Composable
private fun outline(selected: Boolean): Color = if (selected) Nook.colors.us else Nook.colors.hairline

/** A revealed round's card: fades in once, or appears at once with reduce motion. */
@Composable
private fun Revealed(game: String, round: Int, still: Boolean, content: @Composable () -> Unit) {
    val shown = remember(game, round) { Animatable(if (still) 1f else 0f) }
    val millis = if (still) 0 else Nook.motion.longMillis
    LaunchedEffect(game, round) { shown.animateTo(1f, tween(millis)) }
    Column(
        Modifier
            .fillMaxWidth()
            .alpha(shown.value)
            .clip(Nook.shapes.card)
            .background(Nook.colors.surface)
            .padding(Nook.spacing.md),
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.xxs),
    ) { content() }
}

@Composable
private fun RoundHeader(round: String, prompt: String?, badge: String? = null) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(round, style = Nook.type.caption, color = Nook.colors.textSecondary, modifier = Modifier.weight(1f))
        if (badge != null) NookBadge(badge)
    }
    if (prompt != null) Text(prompt, style = Nook.type.label, color = Nook.colors.textPrimary)
}

@Composable
private fun GuessLine(label: Int, option: String, right: Boolean) {
    Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs), verticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(label, option),
            style = Nook.type.caption,
            color = Nook.colors.textSecondary,
            modifier = Modifier.weight(1f),
        )
        NookBadge(stringResource(if (right) R.string.play_knowme_right else R.string.play_knowme_missed))
    }
}

@Composable
private fun Heading(text: String) {
    Text(text, style = Nook.type.title, color = Nook.colors.textPrimary, modifier = Modifier.semantics { heading() })
}

@Composable
private fun Label(text: String) {
    Text(text, style = Nook.type.label, color = Nook.colors.textSecondary, modifier = Modifier.semantics { heading() })
}

@Composable
private fun Note(text: String) {
    Text(text, style = Nook.type.body, color = Nook.colors.us, modifier = Modifier.politeLiveRegion())
}

@Composable
private fun Score(text: String) {
    Box(
        Modifier
            .fillMaxWidth()
            .background(Nook.colors.surfaceRaised, Nook.shapes.pill)
            .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xs),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = Nook.type.label, color = Nook.colors.textPrimary)
    }
}

/** A card's texts, or neutral labels when this phone's deck lacks the card (another edition). */
private class OptionCardText(
    val prompt: String?,
    private val options: List<String>?,
    private val fallback: List<String>,
) {
    fun option(index: Int): String = options?.getOrNull(index) ?: fallback.getOrElse(index) { "" }

    companion object {
        @Composable
        fun of(card: OptionCard?): OptionCardText {
            val fallback = List(PickRounds.OPTIONS) { stringResource(R.string.play_option_number, it + 1) }
            return OptionCardText(card?.prompt, card?.options, fallback)
        }
    }
}

private val CHOICE_HEIGHT = 52.dp
private val HAIRLINE = 1.dp
private val SELECTED_BORDER = 2.dp
