package nook.feature.planner.plans

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.mapSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nook.core.designsystem.component.NookBanner
import nook.core.designsystem.component.NookChevron
import nook.core.designsystem.component.NookConfirmDialog
import nook.core.designsystem.component.NookDangerButton
import nook.core.designsystem.component.NookDropdownMenu
import nook.core.designsystem.component.NookGroup
import nook.core.designsystem.component.NookIcon
import nook.core.designsystem.component.NookListRow
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.component.NookSwitchRow
import nook.core.designsystem.component.NookTextField
import nook.core.designsystem.component.NookTopBar
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import nook.core.protocol.chat.MessageId
import nook.feature.planner.R
import nook.feature.planner.countdown.currentLocale
import nook.feature.planner.countdown.formatTime
import nook.feature.planner.dates.DateAction
import nook.feature.planner.dates.DateCheck
import nook.feature.planner.dates.DateDraft
import nook.feature.planner.dates.DateKind
import nook.feature.planner.dates.DateLimits
import nook.feature.planner.dates.DateProblem
import nook.feature.planner.dates.DateReminder
import nook.feature.planner.dates.DateRow
import nook.feature.planner.dates.DateStatus
import nook.feature.planner.dates.DatesUi
import nook.feature.planner.dates.DatesViewModel
import nook.feature.planner.dates.FinderState
import nook.feature.planner.dates.actionsFor

/** A date opened from the list: its detail, or the editor ([editing], or a new one when [id] is empty). */
@Composable
internal fun DatePage(
    viewModel: DatesViewModel,
    ui: DatesUi,
    id: String,
    editing: Boolean,
    onEdit: () -> Unit,
    onClose: () -> Unit,
    onAction: (DateAction) -> Unit,
) {
    val row = ui.rows.firstOrNull { it.id.text == id }
    when {
        id.isEmpty() -> DateEditor(viewModel, ui, existing = null, onClose = onClose)
        // The partner removed it while open: back to the list once the list has loaded.
        row == null -> LaunchedEffect(ui.loaded) { if (ui.loaded) onClose() }
        editing -> DateEditor(viewModel, ui, existing = row, onClose = onClose)
        else -> DateDetail(viewModel, ui, row, onEdit, onClose, onAction)
    }
}

/** What is being picked in a dialog. */
private enum class Picking { None, Day, Time, ProposeDay, ProposeTime }

@Composable
private fun DateDetail(
    viewModel: DatesViewModel,
    ui: DatesUi,
    row: DateRow,
    onEdit: () -> Unit,
    onClose: () -> Unit,
    onAction: (DateAction) -> Unit,
) {
    val locale = currentLocale()
    val problem by viewModel.problem.collectAsStateWithLifecycle()
    var picking by rememberSaveable { mutableStateOf(Picking.None) }
    var proposal by rememberSaveable(stateSaver = DraftSaver) {
        mutableStateOf(DateDraft.from(row.date, viewModel.nowMillis(), ui.myZone))
    }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    Page(row.date.title, onClose) {
        problem?.let { NookBanner(text = plansProblem(it)) }
        NookGroup {
            NookListRow(
                title = bothTimes(row.at, ui.myZone, ui.partnerZone, locale),
                supporting = listOfNotNull(
                    kindText(row.date.kind),
                    stringResource(R.string.dates_every_week).takeIf { row.date.weekly },
                    reminderText(row.date.reminder),
                ).joinToString(" · "),
                icon = kindIcon(row.date.kind),
                iconTint = Nook.colors.us,
            )
        }
        Text(statusText(row.status, ui.myZone, locale), style = Nook.type.body, color = Nook.colors.textPrimary)
        val status = row.status
        if (status is DateStatus.PartnerProposed || status == DateStatus.NeedsAnswer) {
            NookPrimaryButton(
                text = stringResource(
                    if (status is DateStatus.PartnerProposed) R.string.dates_accept_new_time else R.string.dates_accept,
                ),
                onClick = { viewModel.accept(row) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (!row.passed) {
            NookQuietButton(
                text = stringResource(R.string.dates_propose),
                onClick = { picking = Picking.ProposeDay },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (row.due) StartActions(row, onAction)
        NookQuietButton(
            text = stringResource(R.string.plans_edit),
            onClick = onEdit,
            modifier = Modifier.fillMaxWidth(),
        )
        NookDangerButton(
            text = stringResource(R.string.plans_delete),
            onClick = { confirmDelete = true },
            modifier = Modifier.fillMaxWidth(),
        )
    }
    when (picking) {
        Picking.ProposeDay -> DayPicker(
            proposal.day,
            DateLimits.MIN_YEAR..DateLimits.MAX_YEAR,
            onPick = {
                proposal = proposal.copy(epochDay = it.toEpochDay())
                picking = Picking.ProposeTime
            },
            onDismiss = { picking = Picking.None },
        )
        Picking.ProposeTime -> TimeOfDayPicker(
            proposal.minuteOfDay,
            onPick = {
                proposal = proposal.copy(minuteOfDay = it)
                picking = Picking.None
                viewModel.propose(row, proposal.startMillis(viewModel.zoneNow()))
            },
            onDismiss = { picking = Picking.None },
        )
        else -> Unit
    }
    if (confirmDelete) {
        NookConfirmDialog(
            title = stringResource(R.string.dates_delete_title),
            body = stringResource(R.string.dates_delete_body),
            confirmText = stringResource(R.string.plans_delete),
            dismissText = stringResource(R.string.plans_keep),
            danger = true,
            onConfirm = {
                confirmDelete = false
                viewModel.delete(row.id, onClose)
            },
            onDismiss = { confirmDelete = false },
        )
    }
}

/** The actions a due date offers (ADR-110 item 8): the matching call mode, or Watch together. */
@Composable
internal fun StartActions(row: DateRow, onAction: (DateAction) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(top = Nook.spacing.xs),
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
    ) {
        actionsFor(row.date.kind).forEachIndexed { index, action ->
            if (index == 0) {
                NookPrimaryButton(text = actionText(action), onClick = { onAction(action) })
            } else {
                NookQuietButton(text = actionText(action), onClick = { onAction(action) })
            }
        }
    }
}

/**
 * The date editor (UX_SPEC.md 3.15): title, kind, day and time (shown in both zones), weekly, reminder, and "Find a
 * time" when both share their sleep hours. Pickers inherit the window's secure flag (ADR-059).
 */
@Composable
private fun DateEditor(viewModel: DatesViewModel, ui: DatesUi, existing: DateRow?, onClose: () -> Unit) {
    val locale = currentLocale()
    val problem by viewModel.problem.collectAsStateWithLifecycle()
    var draft by rememberSaveable(stateSaver = DraftSaver) {
        mutableStateOf(DateDraft.from(existing?.date, viewModel.nowMillis(), ui.myZone))
    }
    val title = rememberTextFieldState(existing?.date?.title.orEmpty())
    var invalid by rememberSaveable { mutableStateOf<DateProblem?>(null) }
    var picking by rememberSaveable { mutableStateOf(Picking.None) }
    var noneFound by rememberSaveable { mutableStateOf(false) }
    // One identifier per editing session, so a retried Save never adds the date twice.
    val newIdText = rememberSaveable { if (existing == null) viewModel.newId().text else "" }
    Page(stringResource(if (existing == null) R.string.dates_new_title else R.string.dates_edit_title), onClose) {
        (invalid?.let { plansProblem(it) } ?: problem?.let { plansProblem(it) })?.let { NookBanner(text = it) }
        NookTextField(
            state = title,
            label = stringResource(R.string.dates_field_title),
            maxLength = DateLimits.MAX_TITLE_CHARS,
            modifier = Modifier.fillMaxWidth(),
            keyboardType = KeyboardType.Text,
            imeAction = ImeAction.Done,
        )
        KindChips(draft.kind) { draft = draft.copy(kind = it) }
        NookGroup {
            NookListRow(
                title = stringResource(R.string.dates_day),
                supporting = formatDay(draft.day, locale),
                icon = NookIcons.Clock,
                onClick = { picking = Picking.Day },
                trailing = { NookChevron() },
            )
            NookListRow(
                title = stringResource(R.string.dates_time),
                supporting = formatTime(draft.hour, draft.minute, locale),
                icon = NookIcons.Timer,
                onClick = { picking = Picking.Time },
                trailing = { NookChevron() },
            )
        }
        Text(
            bothTimes(draft.startMillis(ui.myZone), ui.myZone, ui.partnerZone, locale),
            style = Nook.type.label,
            color = Nook.colors.us,
        )
        FindTime(ui.finder, noneFound) {
            val found = viewModel.findTime(ui.finder)
            noneFound = found == null
            if (found != null) draft = draft.at(found, ui.myZone)
        }
        NookGroup {
            NookSwitchRow(
                title = stringResource(R.string.dates_weekly),
                supporting = stringResource(
                    if (viewModel.zoneSharingAllowed()) R.string.dates_weekly_hint else R.string.dates_weekly_exact,
                ),
                checked = draft.weekly,
                onCheckedChange = { draft = draft.copy(weekly = it) },
            )
            ReminderRow(draft.reminder) { draft = draft.copy(reminder = it) }
        }
        NookPrimaryButton(
            text = stringResource(R.string.plans_save),
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                // ADR-110 item 4: the global "Local time and time zone" control, read at the moment of saving.
                val checked = draft.toDate(
                    title.text.toString(),
                    viewModel.zoneNow(),
                    viewModel.zoneSharingAllowed(),
                    existing?.date,
                )
                val target = existing?.id ?: MessageId.parse(newIdText)
                when {
                    checked is DateCheck.Invalid -> invalid = checked.problem
                    checked is DateCheck.Valid && target != null -> {
                        invalid = null
                        viewModel.save(target, existing == null, checked.date, onClose)
                    }
                    else -> Unit
                }
            },
        )
    }
    when (picking) {
        Picking.Day -> DayPicker(
            draft.day,
            DateLimits.MIN_YEAR..DateLimits.MAX_YEAR,
            onPick = {
                draft = draft.copy(epochDay = it.toEpochDay())
                picking = Picking.None
            },
            onDismiss = { picking = Picking.None },
        )
        Picking.Time -> TimeOfDayPicker(
            draft.minuteOfDay,
            onPick = {
                draft = draft.copy(minuteOfDay = it)
                picking = Picking.None
            },
            onDismiss = { picking = Picking.None },
        )
        else -> Unit
    }
}

/** "Find a time": a button when both share their hours, else one line saying what is missing (ADR-110 item 5). */
@Composable
private fun FindTime(finder: FinderState, noneFound: Boolean, onFind: () -> Unit) {
    val hint = when (finder) {
        FinderState.NeedMine -> R.string.dates_find_time_need_mine
        FinderState.NeedPartner -> R.string.dates_find_time_need_partner
        is FinderState.Ready -> if (noneFound) R.string.dates_find_time_none else R.string.dates_find_time_hint
    }
    Column(verticalArrangement = Arrangement.spacedBy(Nook.spacing.xxs)) {
        NookQuietButton(
            text = stringResource(R.string.dates_find_time),
            onClick = onFind,
            enabled = finder is FinderState.Ready,
        )
        Text(stringResource(hint), style = Nook.type.caption, color = Nook.colors.textSecondary)
    }
}

/** The kinds as selectable pills in one scrolling row; each at least 48 dp. */
@Composable
private fun KindChips(selected: DateKind, onSelect: (DateKind) -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
    ) {
        DateKind.entries.forEach { kind ->
            val chosen = kind == selected
            Row(
                Modifier
                    .heightIn(min = Nook.spacing.minTouchTarget)
                    .clip(Nook.shapes.pill)
                    .background(if (chosen) Nook.colors.us else Nook.colors.surfaceRaised)
                    .selectable(selected = chosen, role = Role.RadioButton, onClick = { onSelect(kind) })
                    .padding(horizontal = Nook.spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xxs),
            ) {
                val ink = if (chosen) Nook.colors.onAccent else Nook.colors.textPrimary
                NookIcon(kindIcon(kind), tint = ink)
                Text(kindText(kind), style = Nook.type.label, color = ink)
            }
        }
    }
}

@Composable
private fun ReminderRow(reminder: DateReminder, onChange: (DateReminder) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    Box {
        NookListRow(
            title = stringResource(R.string.dates_reminder),
            supporting = reminderText(reminder),
            icon = NookIcons.Clock,
            onClick = { open = true },
            trailing = { NookChevron() },
        )
        NookDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DateReminder.entries.forEach { option ->
                DropdownMenuItem(
                    text = { Text(reminderText(option), style = Nook.type.body, color = Nook.colors.textPrimary) },
                    onClick = {
                        open = false
                        onChange(option)
                    },
                )
            }
        }
    }
}

/** A page over the list: a top bar with Back, then a scrolling column of at most the page width. */
@Composable
internal fun Page(title: String, onClose: () -> Unit, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize().background(Nook.colors.background)) {
        NookTopBar(title = title, onBack = onClose, backLabel = stringResource(R.string.plans_back))
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.sm),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                Modifier.widthIn(max = PAGE_MAX_WIDTH),
                verticalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
            ) {
                content()
            }
        }
    }
}

/** The editor's draft across configuration changes, as plain values. */
private val DraftSaver = mapSaver(
    save = {
        mapOf(
            "kind" to it.kind.code,
            "epochDay" to it.epochDay,
            "minuteOfDay" to it.minuteOfDay,
            "weekly" to it.weekly,
            "reminder" to it.reminder.code,
        )
    },
    restore = { values ->
        DateDraft(
            kind = DateKind.of(values["kind"] as Int) ?: DateKind.JustTalk,
            epochDay = values["epochDay"] as Long,
            minuteOfDay = values["minuteOfDay"] as Int,
            weekly = values["weekly"] as Boolean,
            reminder = DateReminder.of(values["reminder"] as Int) ?: DateReminder.QuarterHour,
        )
    },
)
