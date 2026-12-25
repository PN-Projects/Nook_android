package nook.feature.sealed

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import nook.core.designsystem.component.BannerTone
import nook.core.designsystem.component.NookBanner
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookConfirmDialog
import nook.core.designsystem.component.NookEmptyState
import nook.core.designsystem.component.NookIconButton
import nook.core.designsystem.component.NookSectionHeader
import nook.core.designsystem.component.NookTopBar
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import nook.core.protocol.chat.MessageId
import nook.core.protocol.sealed.RevealAt
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/**
 * Sealed letters (UX_SPEC.md 3.11, COUPLE_FEATURES.md C1, ADR-089): letters for you as sealed envelopes with a
 * countdown (never their words before they open), ready ones to open with a short animation (none under reduce
 * motion), opened ones in the letter face; and the letters you sent, which you may take back before they open. The
 * pencil writes a new one.
 */
@Composable
fun SealedScreen(viewModel: SealedViewModel, onBack: () -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val problem by viewModel.problem.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    var composing by rememberSaveable { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        viewModel.visible()
        onPauseOrDispose {}
    }
    if (composing) {
        SealedComposer(
            busy = busy,
            problem = problem,
            onDismissProblem = viewModel::dismissProblem,
            onSend = { text, date, theirTime -> viewModel.send(text, date, theirTime) { composing = false } },
            onClose = {
                viewModel.dismissProblem()
                composing = false
            },
        )
        return
    }
    Column(
        Modifier
            .fillMaxSize()
            .background(Nook.colors.background),
    ) {
        NookTopBar(
            title = stringResource(R.string.sealed_title),
            onBack = onBack,
            backLabel = stringResource(R.string.sealed_back),
            actions = {
                NookIconButton(NookIcons.Edit, stringResource(R.string.sealed_write), onClick = { composing = true })
            },
        )
        Letters(state, problem, viewModel) { composing = true }
    }
}

@Composable
private fun Letters(state: SealedSnapshot, problem: SealedProblem?, viewModel: SealedViewModel, onWrite: () -> Unit) {
    var confirming by rememberSaveable(stateSaver = MessageIdSaver) { mutableStateOf<MessageId?>(null) }
    LazyColumn(
        Modifier
            .fillMaxSize()
            .navigationBarsPadding(),
        contentPadding = PaddingValues(horizontal = Nook.spacing.md, vertical = Nook.spacing.xs),
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
    ) {
        notices(state.clock, problem, viewModel::dismissProblem)
        if (state.loaded && state.received.isEmpty() && state.sent.isEmpty()) {
            item(key = "empty") {
                NookEmptyState(
                    headline = stringResource(R.string.sealed_empty_headline),
                    caption = stringResource(R.string.sealed_empty_caption),
                    motifDescription = stringResource(R.string.sealed_motif),
                    action = stringResource(R.string.sealed_empty_action),
                    onAction = onWrite,
                )
            }
        }
        if (state.received.isNotEmpty()) {
            item(key = "for-you") { NookSectionHeader(stringResource(R.string.sealed_for_you)) }
            items(state.received, key = { "r" + it.id.text }) { letter ->
                ReceivedCard(letter, onOpen = { viewModel.open(letter.id) }, onDelete = { confirming = letter.id })
            }
        }
        if (state.sent.isNotEmpty()) {
            item(key = "from-you") { NookSectionHeader(stringResource(R.string.sealed_from_you)) }
            items(state.sent, key = { "s" + it.id.text }) { letter ->
                SentCard(letter, onTakeBack = { confirming = letter.id })
            }
        }
    }
    confirming?.let { id ->
        val sent = state.sent.firstOrNull { it.id == id }
        // Honest copy (rule 20, security review M2): the sender never learns whether a letter was opened, and a take
        // back reaches the partner's phone only when both are next online.
        val (title, body) = when {
            sent == null -> R.string.sealed_delete_title to R.string.sealed_delete_body
            sent.mayBeOpen -> R.string.sealed_delete_title to R.string.sealed_delete_sent_body
            else -> R.string.sealed_take_back_title to R.string.sealed_take_back_body
        }
        NookConfirmDialog(
            title = stringResource(title),
            body = stringResource(body),
            confirmText = stringResource(R.string.sealed_confirm_delete),
            dismissText = stringResource(R.string.sealed_cancel),
            onConfirm = {
                viewModel.delete(id)
                confirming = null
            },
            onDismiss = { confirming = null },
            danger = true,
        )
    }
}

private fun LazyListScope.notices(
    clock: ClockNotice,
    problem: SealedProblem?,
    onDismiss: () -> Unit,
) {
    if (clock != ClockNotice.None) {
        item(key = "clock") {
            val text = if (clock == ClockNotice.Rewound) R.string.sealed_clock_rewound else R.string.sealed_clock_ahead
            NookBanner(text = stringResource(text), icon = NookIcons.Clock)
        }
    }
    if (problem != null) {
        item(key = "problem") {
            NookBanner(
                text = stringResource(problemText(problem)),
                tone = BannerTone.Warning,
                action = stringResource(R.string.sealed_ok),
                onAction = onDismiss,
            )
        }
    }
}

/** A letter for this person: sealed with a countdown, ready to open, or opened. */
@Composable
private fun ReceivedCard(letter: ReceivedLetter, onOpen: () -> Unit, onDelete: () -> Unit) {
    if (letter.phase == LetterPhase.Opened) {
        OpenedCard(letter, onDelete)
        return
    }
    val reduce = reduceMotion()
    var opening by rememberSaveable(letter.id.text) { mutableStateOf(false) }
    val progress by animateFloatAsState(
        targetValue = if (opening) 1f else 0f,
        animationSpec = tween(if (reduce) 0 else Nook.motion.longMillis * OPEN_FACTOR, easing = Nook.motion.easeOut),
        label = "envelope",
        finishedListener = { if (opening) onOpen() },
    )
    Card {
        Envelope(open = progress)
        Column(Modifier.weight(1f)) {
            val ready = letter.phase == LetterPhase.Ready
            Text(
                text = stringResource(if (ready) R.string.sealed_envelope_ready else R.string.sealed_envelope_sealed),
                style = Nook.type.body,
                color = Nook.colors.textPrimary,
            )
            Text(
                text = if (ready) opensAt(letter.dueAt, null) else countdown(letter.dueAt),
                style = Nook.type.caption,
                color = Nook.colors.textSecondary,
            )
        }
        if (letter.phase == LetterPhase.Ready) {
            NookCompactButton(
                text = stringResource(if (opening) R.string.sealed_opening else R.string.sealed_open),
                onClick = { if (reduce) onOpen() else opening = true },
                enabled = !opening,
            )
        }
    }
}

@Composable
private fun OpenedCard(letter: ReceivedLetter, onDelete: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(Nook.shapes.card)
            .background(Nook.colors.surface)
            .padding(Nook.spacing.md),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.sealed_sealed_until, formatInstant(letter.dueAt)),
                style = Nook.type.caption,
                color = Nook.colors.textSecondary,
                modifier = Modifier.weight(1f),
            )
            NookIconButton(NookIcons.Delete, stringResource(R.string.sealed_delete), onClick = onDelete)
        }
        Text(text = letter.text.orEmpty(), style = Nook.type.letter, color = Nook.colors.textPrimary)
    }
}

/**
 * A letter this person sent: when it opens, its words (theirs to read), and Take back; once its time may have come
 * anywhere, the same action reads "Delete from both phones", since the partner may already have read it.
 */
@Composable
private fun SentCard(letter: SentLetter, onTakeBack: () -> Unit) {
    Card {
        Envelope(open = 0f)
        Column(Modifier.weight(1f)) {
            Text(
                text = letter.text,
                style = Nook.type.body,
                color = Nook.colors.textPrimary,
                maxLines = SENT_PREVIEW_LINES,
            )
            Text(
                text = opensAt(letter.dueHere, letter.revealAt),
                style = Nook.type.caption,
                color = Nook.colors.textSecondary,
            )
        }
        val label = if (letter.mayBeOpen) R.string.sealed_delete else R.string.sealed_take_back
        NookIconButton(NookIcons.Delete, stringResource(label), onClick = onTakeBack)
    }
}

@Composable
private fun Card(content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = CARD_HEIGHT)
            .clip(Nook.shapes.card)
            .background(Nook.colors.surface)
            .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.md),
        content = content,
    )
}

/** "Opens in 2 days, 4 hours", ticking: every second in the last hour, every 30 seconds before. */
@Composable
private fun countdown(dueAt: Long): String {
    val now by produceState(System.currentTimeMillis(), dueAt) {
        while (true) {
            value = System.currentTimeMillis()
            delay(if (dueAt - value < HOUR) SECOND else HALF_MINUTE)
        }
    }
    val left = dueAt - now
    if (left < MINUTE) return stringResource(R.string.sealed_opens_soon)
    val days = (left / DAY).toInt()
    val hours = ((left % DAY) / HOUR).toInt()
    val minutes = ((left % HOUR) / MINUTE).toInt()
    val span = when {
        days > 0 && hours > 0 -> stringResource(
            R.string.sealed_two_units,
            pluralStringResource(R.plurals.sealed_days, days, days),
            pluralStringResource(R.plurals.sealed_hours, hours, hours),
        )
        days > 0 -> pluralStringResource(R.plurals.sealed_days, days, days)
        hours > 0 && minutes > 0 -> stringResource(
            R.string.sealed_two_units,
            pluralStringResource(R.plurals.sealed_hours, hours, hours),
            pluralStringResource(R.plurals.sealed_minutes, minutes, minutes),
        )
        hours > 0 -> pluralStringResource(R.plurals.sealed_hours, hours, hours)
        else -> pluralStringResource(R.plurals.sealed_minutes, minutes, minutes)
    }
    return stringResource(R.string.sealed_opens_in, span)
}

/** "Opens Dec 31, 23:59" (this phone's zone), or "…, their time" for a local time sent to the partner. */
@Composable
private fun opensAt(dueAt: Long, sent: RevealAt?): String =
    if (sent is RevealAt.LocalMinute) {
        stringResource(R.string.sealed_opens_at_their_time, formatter().format(RevealRule.localMinuteDate(sent.minute)))
    } else {
        stringResource(R.string.sealed_opens_at, formatInstant(dueAt))
    }

@Composable
private fun formatInstant(at: Long): String =
    formatter().format(Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()))

@Composable
private fun formatter(): DateTimeFormatter {
    val locale = LocalConfiguration.current.locales[0]
    return DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withLocale(locale)
}

internal fun problemText(problem: SealedProblem): Int = when (problem) {
    SealedProblem.TooLong -> R.string.sealed_problem_too_long
    SealedProblem.TimePassed -> R.string.sealed_problem_time_passed
    SealedProblem.TooMany -> R.string.sealed_problem_too_many
    SealedProblem.Locked -> R.string.sealed_problem_locked
    SealedProblem.Failed -> R.string.sealed_problem_failed
}

/** Saves the letter awaiting confirmation across configuration changes, as its text form. */
private val MessageIdSaver = Saver<MessageId?, String>(
    save = { it?.text },
    restore = { MessageId.parse(it) },
)

private const val OPEN_FACTOR = 3
private const val SENT_PREVIEW_LINES = 2
private val CARD_HEIGHT = 72.dp
private const val SECOND = 1_000L
private const val HALF_MINUTE = 30_000L
private const val MINUTE = 60_000L
private const val HOUR = 60 * MINUTE
private const val DAY = 24 * HOUR
