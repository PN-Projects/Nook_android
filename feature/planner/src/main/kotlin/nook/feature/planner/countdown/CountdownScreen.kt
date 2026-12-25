package nook.feature.planner.countdown

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nook.core.designsystem.component.NookBanner
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookEmptyState
import nook.core.designsystem.component.NookSectionHeader
import nook.core.designsystem.component.NookTopBar
import nook.core.designsystem.theme.Nook
import nook.core.designsystem.theme.NookFonts
import nook.core.protocol.chat.MessageId
import nook.feature.planner.R
import java.time.ZoneId

/**
 * Countdowns and special dates (UX_SPEC.md 3.10, FR-LD-4, FR-LD-5, ADR-088): today's and upcoming ones by when they
 * begin, then passed ones; a tap edits, New adds. Both partners see and change the same list. The editor opens in
 * place of the list, and Back closes it.
 */
@Composable
fun CountdownScreen(viewModel: CountdownViewModel, onBack: () -> Unit) {
    val ui by viewModel.state.collectAsStateWithLifecycle()
    val problem by viewModel.problem.collectAsStateWithLifecycle()
    // Null: the list. Empty: a new countdown. Otherwise the identifier of the one being edited.
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    val open = editing
    if (open != null) {
        BackHandler { editing = null }
        CountdownEditor(
            viewModel = viewModel,
            id = MessageId.parse(open),
            existing = ui.rows.firstOrNull { it.id.text == open },
            problem = problem,
            onClose = {
                viewModel.dismissProblem()
                editing = null
            },
        )
        return
    }
    Column(Modifier.fillMaxSize().background(Nook.colors.background)) {
        NookTopBar(
            title = stringResource(R.string.countdowns_title),
            onBack = onBack,
            backLabel = stringResource(R.string.countdowns_back),
            actions = {
                if (ui.canAdd && ui.rows.isNotEmpty()) {
                    NookCompactButton(
                        text = stringResource(R.string.countdowns_new),
                        onClick = { editing = "" },
                        modifier = Modifier.padding(end = Nook.spacing.xs),
                    )
                }
            },
        )
        problem?.let { code ->
            NookBanner(
                text = problemText(code),
                modifier = Modifier.padding(horizontal = Nook.spacing.md),
                action = stringResource(R.string.countdowns_problem_dismiss),
                onAction = viewModel::dismissProblem,
            )
        }
        if (ui.loaded && ui.rows.isEmpty()) {
            NookEmptyState(
                headline = stringResource(R.string.countdowns_empty_headline),
                caption = stringResource(R.string.countdowns_empty_caption),
                motifDescription = stringResource(R.string.countdowns_empty_motif),
                action = stringResource(R.string.countdowns_empty_action),
                onAction = { editing = "" },
            )
        } else {
            CountdownList(ui.rows, ui.zone, onOpen = { editing = it.id.text })
        }
    }
}

@Composable
private fun CountdownList(rows: List<CountdownRow>, zone: ZoneId, onOpen: (CountdownRow) -> Unit) {
    val (passed, ahead) = rows.partition { it.remaining.phase == Phase.Passed }
    LazyColumn(
        Modifier.fillMaxSize().navigationBarsPadding(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        items(ahead, key = { it.id.text }) { row ->
            CountdownListRow(row, zone, Modifier.widthIn(max = PAGE_MAX_WIDTH)) { onOpen(row) }
        }
        if (passed.isNotEmpty()) {
            item(key = "passed") {
                NookSectionHeader(
                    stringResource(R.string.countdowns_passed_header),
                    Modifier.widthIn(max = PAGE_MAX_WIDTH),
                )
            }
            items(passed, key = { it.id.text }) { row ->
                CountdownListRow(row, zone, Modifier.widthIn(max = PAGE_MAX_WIDTH)) { onOpen(row) }
            }
        }
        item(key = "footer") {
            Text(
                text = stringResource(R.string.countdowns_footer),
                style = Nook.type.caption,
                color = Nook.colors.textSecondary,
                modifier = Modifier.widthIn(max = PAGE_MAX_WIDTH).padding(Nook.spacing.lg),
            )
        }
    }
}

/** One countdown: its ring with the days, the title, how long, and when. TalkBack reads it as one button. */
@Composable
private fun CountdownListRow(row: CountdownRow, zone: ZoneId, modifier: Modifier, onClick: () -> Unit) {
    val left = remainingText(row.countdown, row.remaining)
    val at = whenText(row.countdown, row.remaining, zone)
    val description = stringResource(R.string.countdowns_row_description, row.countdown.title, left, at)
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xxs)
            .clip(Nook.shapes.card)
            .background(Nook.colors.surface)
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = ROW_MIN_HEIGHT)
            .padding(Nook.spacing.sm)
            .clearAndSetSemantics {
                contentDescription = description
                role = Role.Button
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.md),
    ) {
        CountdownRing(progress = row.remaining.ring, size = ROW_RING, stroke = ROW_STROKE) {
            RingCentre(row, compact = true)
        }
        Column(Modifier.weight(1f)) {
            Text(
                row.countdown.title,
                style = Nook.type.body,
                color = Nook.colors.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(left, style = Nook.type.label, color = Nook.colors.us)
            Text(at, style = Nook.type.caption, color = Nook.colors.textSecondary)
        }
    }
}

/** The ring's centre: the days in serif type with their unit, or "Today". */
@Composable
internal fun RingCentre(row: CountdownRow, compact: Boolean) {
    val left = row.remaining
    if (left.phase == Phase.Today) {
        Text(
            stringResource(R.string.countdowns_today),
            style = if (compact) Nook.type.caption else Nook.type.label,
            color = Nook.colors.textPrimary,
        )
        return
    }
    val days = left.days.coerceAtMost(MAX_SHOWN_DAYS).toInt()
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            days.toString(),
            style = if (compact) Nook.type.title.copy(fontFamily = NookFonts.Serif) else Nook.type.headline,
            color = Nook.colors.textPrimary,
            maxLines = 1,
        )
        if (!compact) {
            Text(
                pluralStringResource(R.plurals.countdowns_days_unit, days),
                style = Nook.type.caption,
                color = Nook.colors.textSecondary,
            )
        }
    }
}

private val PAGE_MAX_WIDTH = 560.dp
private val ROW_MIN_HEIGHT = 72.dp
private val ROW_RING = 56.dp
private val ROW_STROKE = 5.dp
private const val MAX_SHOWN_DAYS = 99_999L
