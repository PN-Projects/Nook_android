package nook.feature.play.daily

import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nook.core.common.error.ErrorCode
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookIcon
import nook.core.designsystem.component.NookMessageField
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import nook.feature.play.R
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/**
 * The Daily question card in Our space (COUPLE_FEATURES.md E1, FR-LD-11, ADR-095; UX_SPEC.md section 3.12): today's
 * question, the answer field, "Waiting for your partner" or "Both answered — tap to reveal", then both answers side by
 * side, and a short history. Nothing about the partner's answer is shown until it is verified against their
 * commitment; a mismatch says "Could not verify". The reveal fades in, or appears at once under reduce motion.
 */
@Composable
fun DailyQuestionCard(viewModel: DailyQuestionViewModel, modifier: Modifier = Modifier) {
    val board by viewModel.board.collectAsStateWithLifecycle()
    val problem by viewModel.problem.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val current = board ?: return
    var chosen by rememberSaveable { mutableStateOf<Int?>(null) }
    val yesterday = current.day(current.today - 1)
    val yesterdayOpen = yesterday?.view?.let { it.stage == Stage.Unanswered && it.theirs == Theirs.Answered } == true
    val selectedDay = chosen?.takeIf { it == current.today - 1 && yesterdayOpen } ?: current.today
    val selected = current.day(selectedDay)
    Column(
        modifier
            .fillMaxWidth()
            .clip(Nook.shapes.card)
            .background(Nook.colors.surface)
            .padding(Nook.spacing.md),
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
    ) {
        Header(if (selectedDay == current.today) R.string.daily_today else R.string.daily_yesterday)
        Text(
            selected?.question?.text ?: stringResource(R.string.daily_unavailable),
            style = Nook.type.title,
            color = Nook.colors.textPrimary,
        )
        when {
            selectedDay != current.today ->
                NookQuietButton(stringResource(R.string.daily_back_to_today), onClick = { chosen = null })
            yesterdayOpen ->
                NookQuietButton(stringResource(R.string.daily_yesterday_open), onClick = { chosen = current.today - 1 })
        }
        selected?.let { day ->
            Today(day, busy, onAnswer = viewModel::answer, onOpen = viewModel::open)
        }
        problem?.let { code ->
            Text(problemText(code), style = Nook.type.caption, color = Nook.colors.danger)
            NookCompactButton(stringResource(R.string.daily_problem_dismiss), onClick = viewModel::dismissProblem)
        }
        History(current, exclude = selectedDay, onOpen = viewModel::open)
    }
}

@Composable
private fun Header(dayLabel: Int) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        NookIcon(NookIcons.Chat, tint = Nook.colors.us)
        Text(
            stringResource(R.string.daily_title),
            style = Nook.type.label,
            color = Nook.colors.us,
            modifier = Modifier.weight(1f).semantics { heading() },
        )
        Text(stringResource(dayLabel), style = Nook.type.caption, color = Nook.colors.textSecondary)
    }
}

@Composable
private fun Today(day: DailyDay, busy: Boolean, onAnswer: (Int, String, () -> Unit) -> Unit, onOpen: (Int) -> Unit) {
    val view = day.view
    when (view.stage) {
        Stage.Unanswered -> {
            if (view.theirs == Theirs.Answered) Status(NookIcons.CheckCircle, R.string.daily_partner_answered)
            // One field per day, so switching to yesterday's question never carries text across.
            val field = key(view.day) { rememberTextFieldState() }
            val valid = DailyAnswer.check(field.text.toString()) is AnswerCheck.Valid
            NookMessageField(
                state = field,
                label = stringResource(R.string.daily_answer_label),
                maxLength = DailyAnswer.MAX_CHARS,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.daily_answer_hint),
                    style = Nook.type.caption,
                    color = Nook.colors.textSecondary,
                    modifier = Modifier.weight(1f).padding(end = Nook.spacing.xs),
                )
                NookCompactButton(
                    stringResource(R.string.daily_answer_send),
                    onClick = { onAnswer(view.day, field.text.toString()) { field.clearText() } },
                    enabled = valid && !busy,
                )
            }
        }
        Stage.Waiting -> {
            MineOnly(view.mine)
            Status(NookIcons.Clock, R.string.daily_waiting)
        }
        Stage.Exchanging -> {
            MineOnly(view.mine)
            Status(NookIcons.Lock, R.string.daily_exchanging)
        }
        Stage.Ready -> NookPrimaryButton(
            stringResource(R.string.daily_reveal),
            onClick = { onOpen(view.day) },
            modifier = Modifier.fillMaxWidth(),
        )
        Stage.Open -> Revealed(day)
    }
}

@Composable
private fun MineOnly(mine: Mine) {
    Text(stringResource(R.string.daily_you), style = Nook.type.caption, color = Nook.colors.mine)
    Text(mineText(mine), style = Nook.type.body, color = Nook.colors.textPrimary)
}

@Composable
private fun Status(icon: ImageVector, text: Int) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        NookIcon(icon, tint = Nook.colors.textSecondary)
        Text(stringResource(text), style = Nook.type.caption, color = Nook.colors.textSecondary)
    }
}

/** Both answers side by side; fades in once, or appears at once under reduce motion. */
@Composable
private fun Revealed(day: DailyDay) {
    val context = LocalContext.current
    val still = Nook.motion.reduceMotion || remember(context) {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }
    val shown = remember(day.view.day) { MutableTransitionState(still) }.apply { targetState = true }
    AnimatedVisibility(visibleState = shown, enter = fadeIn(tween(if (still) 0 else Nook.motion.longMillis))) {
        Column(verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Nook.spacing.sm)) {
                Answer(R.string.daily_you, mineText(day.view.mine), Nook.colors.mine, Modifier.weight(1f))
                val theirs = day.view.theirs
                val text = if (theirs is Theirs.Revealed) theirs.text else stringResource(R.string.daily_unverified)
                Answer(R.string.daily_partner, text, Nook.colors.partner, Modifier.weight(1f))
            }
            // Two different reasons, said honestly: their answer changed, or this phone lost its own check.
            when (day.view.theirs) {
                Theirs.Unverified -> Status(NookIcons.Alert, R.string.daily_unverified_hint)
                Theirs.Uncheckable -> Status(NookIcons.Alert, R.string.daily_uncheckable_hint)
                else -> Unit
            }
            day.partnerQuestion?.let {
                Text(
                    stringResource(R.string.daily_their_question, it.text),
                    style = Nook.type.caption,
                    color = Nook.colors.textSecondary,
                )
            }
        }
    }
}

@Composable
private fun Answer(label: Int, text: String, accent: Color, modifier: Modifier) {
    Column(
        modifier
            .clip(Nook.shapes.input)
            .background(Nook.colors.surfaceRaised)
            .padding(Nook.spacing.sm),
    ) {
        Text(stringResource(label), style = Nook.type.caption, color = accent)
        Text(text, style = Nook.type.body, color = Nook.colors.textPrimary)
    }
}

/** Past days, most recent first: a few at once, all of them (at most the kept 60 days) on request. */
@Composable
private fun History(board: DailyBoard, exclude: Int, onOpen: (Int) -> Unit) {
    val past = board.days.filter { day ->
        val view = day.view
        view.day < board.today && view.day != exclude && (view.mine != Mine.None || view.theirs != Theirs.None)
    }
    if (past.isEmpty()) return
    var all by rememberSaveable { mutableStateOf(false) }
    val locale = LocalConfiguration.current.locales[0]
    val format = remember(locale) { DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale) }
    Text(
        stringResource(R.string.daily_history),
        style = Nook.type.label,
        color = Nook.colors.textSecondary,
        modifier = Modifier.padding(top = Nook.spacing.xs).semantics { heading() },
    )
    (if (all) past else past.take(HISTORY_PREVIEW)).forEach { day ->
        HistoryRow(day, LocalDate.ofEpochDay(day.view.day.toLong()).format(format), onOpen)
    }
    if (past.size > HISTORY_PREVIEW) {
        NookQuietButton(
            stringResource(if (all) R.string.daily_history_less else R.string.daily_history_more),
            onClick = { all = !all },
        )
    }
}

@Composable
private fun HistoryRow(day: DailyDay, date: String, onOpen: (Int) -> Unit) {
    val view = day.view
    Column(Modifier.fillMaxWidth().padding(vertical = Nook.spacing.xxs)) {
        Text(date, style = Nook.type.caption, color = Nook.colors.textSecondary)
        Text(
            day.question?.text.orEmpty(),
            style = Nook.type.body,
            color = Nook.colors.textPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        when (view.stage) {
            Stage.Open -> {
                val you = stringResource(R.string.daily_you)
                val partner = stringResource(R.string.daily_partner)
                val theirs = (view.theirs as? Theirs.Revealed)?.text ?: stringResource(R.string.daily_unverified)
                HistoryNote(stringResource(R.string.daily_answer_pair, you, mineText(view.mine)))
                HistoryNote(stringResource(R.string.daily_answer_pair, partner, theirs))
            }
            Stage.Ready -> NookCompactButton(
                stringResource(R.string.daily_history_reveal),
                onClick = { onOpen(view.day) },
            )
            Stage.Waiting -> HistoryNote(stringResource(R.string.daily_waiting))
            Stage.Exchanging -> HistoryNote(stringResource(R.string.daily_history_both))
            Stage.Unanswered -> {
                val note = if (view.theirs == Theirs.None) {
                    R.string.daily_history_not_answered
                } else {
                    R.string.daily_history_partner_answered
                }
                HistoryNote(stringResource(note))
            }
        }
    }
}

@Composable
private fun HistoryNote(text: String) {
    Text(text, style = Nook.type.caption, color = Nook.colors.textSecondary)
}

@Composable
private fun mineText(mine: Mine): String = when (mine) {
    is Mine.Answered -> mine.text
    is Mine.Lost -> mine.text ?: stringResource(R.string.daily_lost)
    Mine.None -> ""
}

@Composable
private fun problemText(code: ErrorCode): String = stringResource(
    when (code) {
        ErrorCode.PROTOCOL_INVALID_FIELD -> R.string.daily_problem_closed
        ErrorCode.STORAGE_CONSTRAINT_VIOLATION -> R.string.daily_problem_already
        else -> R.string.daily_problem_generic
    },
)

private const val HISTORY_PREVIEW = 5
