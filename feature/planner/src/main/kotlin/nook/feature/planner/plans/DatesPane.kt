package nook.feature.planner.plans

import androidx.compose.animation.core.tween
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nook.core.designsystem.component.NookBadge
import nook.core.designsystem.component.NookBanner
import nook.core.designsystem.component.NookEmptyState
import nook.core.designsystem.component.NookIcon
import nook.core.designsystem.component.NookSectionHeader
import nook.core.designsystem.theme.Nook
import nook.core.protocol.chat.MessageId
import nook.feature.planner.R
import nook.feature.planner.countdown.currentLocale
import nook.feature.planner.countdown.rememberReduceMotion
import nook.feature.planner.dates.DateAction
import nook.feature.planner.dates.DateRow
import nook.feature.planner.dates.DateStatus
import nook.feature.planner.dates.DatesUi
import nook.feature.planner.dates.DatesViewModel

/** The date list: due and upcoming dates by time, then earlier ones; a tap opens one. */
@Composable
internal fun DatesPane(
    viewModel: DatesViewModel,
    ui: DatesUi,
    onOpen: (MessageId) -> Unit,
    onNew: () -> Unit,
    onAction: (DateAction) -> Unit,
) {
    val problem by viewModel.problem.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxSize()) {
        problem?.let { code ->
            NookBanner(
                text = plansProblem(code),
                modifier = Modifier.padding(horizontal = Nook.spacing.md),
                action = stringResource(R.string.plans_dismiss),
                onAction = viewModel::dismissProblem,
            )
        }
        if (ui.loaded && ui.rows.isEmpty()) {
            NookEmptyState(
                headline = stringResource(R.string.dates_empty_headline),
                caption = stringResource(R.string.dates_empty_caption),
                motifDescription = stringResource(R.string.dates_empty_motif),
                action = stringResource(R.string.dates_empty_action).takeIf { ui.canAdd },
                onAction = onNew.takeIf { ui.canAdd },
            )
        } else {
            DateList(ui, onOpen, onAction)
        }
    }
}

@Composable
private fun DateList(ui: DatesUi, onOpen: (MessageId) -> Unit, onAction: (DateAction) -> Unit) {
    val (passed, ahead) = ui.rows.partition { it.passed }
    val reduceMotion = rememberReduceMotion()
    val millis = Nook.motion.mediumMillis
    LazyColumn(Modifier.fillMaxSize().navigationBarsPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        items(ahead, key = { it.id.text }) { row ->
            val motion = if (reduceMotion) {
                Modifier.animateItem(fadeInSpec = null, placementSpec = null, fadeOutSpec = null)
            } else {
                Modifier.animateItem(
                    fadeInSpec = tween(millis),
                    placementSpec = tween(millis),
                    fadeOutSpec = tween(millis),
                )
            }
            DateListRow(row, ui, motion.widthIn(max = PAGE_MAX_WIDTH), onOpen = { onOpen(row.id) }, onAction)
        }
        if (passed.isNotEmpty()) {
            item(key = "passed") {
                NookSectionHeader(stringResource(R.string.dates_passed_header), Modifier.widthIn(max = PAGE_MAX_WIDTH))
            }
            items(passed, key = { it.id.text }) { row ->
                DateListRow(row, ui, Modifier.widthIn(max = PAGE_MAX_WIDTH), onOpen = { onOpen(row.id) }, onAction)
            }
        }
        item(key = "footer") {
            Text(
                text = stringResource(R.string.dates_footer),
                style = Nook.type.caption,
                color = Nook.colors.textSecondary,
                modifier = Modifier.widthIn(max = PAGE_MAX_WIDTH).padding(Nook.spacing.lg),
            )
        }
    }
}

/**
 * One date: its kind's icon, the title, the time in both zones, and where it stands. A due date shows its start
 * actions under the row. TalkBack reads the row as one button.
 */
@Composable
private fun DateListRow(
    row: DateRow,
    ui: DatesUi,
    modifier: Modifier,
    onOpen: () -> Unit,
    onAction: (DateAction) -> Unit,
) {
    val locale = currentLocale()
    val times = bothTimes(row.at, ui.myZone, ui.partnerZone, locale)
    val status = statusText(row.status, ui.myZone, locale)
    val kind = kindText(row.date.kind)
    val weekly = if (row.date.weekly) stringResource(R.string.dates_every_week) else null
    val description = stringResource(R.string.dates_row_description, row.date.title, kind, times, status)
    val needsMe = row.status is DateStatus.NeedsAnswer || row.status is DateStatus.PartnerProposed
    Column(modifier.fillMaxWidth().padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xxs)) {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(Nook.shapes.card)
                .background(Nook.colors.surface)
                .clickable(role = Role.Button, onClick = onOpen)
                .heightIn(min = ROW_MIN_HEIGHT)
                .padding(Nook.spacing.sm)
                .clearAndSetSemantics {
                    contentDescription = description
                    role = Role.Button
                },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Nook.spacing.md),
        ) {
            NookIcon(kindIcon(row.date.kind), tint = if (row.passed) Nook.colors.textSecondary else Nook.colors.us)
            Column(Modifier.weight(1f)) {
                Text(
                    row.date.title,
                    style = Nook.type.body,
                    color = Nook.colors.textPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(times, style = Nook.type.label, color = Nook.colors.us)
                Text(
                    listOfNotNull(kind, weekly).joinToString(" · "),
                    style = Nook.type.caption,
                    color = Nook.colors.textSecondary,
                )
                Text(
                    status,
                    style = Nook.type.caption,
                    color = if (needsMe) Nook.colors.us else Nook.colors.textSecondary,
                )
            }
            if (row.due) NookBadge(stringResource(R.string.dates_due))
        }
        if (row.due) StartActions(row, onAction)
    }
}

private val ROW_MIN_HEIGHT = 72.dp
