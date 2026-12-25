package nook.feature.planner.countdown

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
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DatePicker
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.mapSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import nook.core.common.error.ErrorCode
import nook.core.designsystem.component.NookBanner
import nook.core.designsystem.component.NookChevron
import nook.core.designsystem.component.NookConfirmDialog
import nook.core.designsystem.component.NookDangerButton
import nook.core.designsystem.component.NookDatePickerDialog
import nook.core.designsystem.component.NookDialog
import nook.core.designsystem.component.NookGroup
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
import java.time.ZoneOffset

/**
 * The countdown editor (UX_SPEC.md 3.10, ADR-088): a title, every year or once, all day or at a time, the date and
 * time, and (for a moment only) whether to show the person's time zone with it, off by default (CLAUDE.md rule 11).
 * Pickers open in dialogs that inherit the window's secure flag (ADR-059). Saving closes the editor; a failure stays
 * here with its reason.
 */
@Composable
internal fun CountdownEditor(
    viewModel: CountdownViewModel,
    /** The countdown being edited; null for a new one. */
    id: MessageId?,
    existing: CountdownRow?,
    problem: ErrorCode?,
    onClose: () -> Unit,
) {
    val zone = viewModel.zoneNow()
    var draft by rememberSaveable(stateSaver = DraftSaver) {
        mutableStateOf(CountdownDraft.from(existing?.countdown, viewModel.nowMillis(), zone))
    }
    val title = rememberTextFieldState(existing?.countdown?.title.orEmpty())
    var invalid by rememberSaveable { mutableStateOf<CountdownProblem?>(null) }
    var picking by rememberSaveable { mutableStateOf(Picking.None) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    val isNew = id == null
    // One identifier per editing session for a new countdown, kept across configuration changes, so a Save retried
    // after a write that committed but was reported failed does not add the countdown twice.
    val newIdText = rememberSaveable { if (isNew) viewModel.newId().text else "" }
    Column(Modifier.fillMaxSize().background(Nook.colors.background)) {
        NookTopBar(
            title = stringResource(if (isNew) R.string.countdowns_new_label else R.string.countdowns_edit_title),
            onBack = onClose,
            backLabel = stringResource(R.string.countdowns_back),
        )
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
                val shownProblem = invalid?.let { problemText(it) } ?: problem?.let { problemText(it) }
                shownProblem?.let { NookBanner(text = it) }
                NookTextField(
                    state = title,
                    label = stringResource(R.string.countdowns_field_title),
                    maxLength = CountdownLimits.MAX_TITLE_CHARS,
                    modifier = Modifier.fillMaxWidth(),
                    keyboardType = KeyboardType.Text,
                    imeAction = ImeAction.Done,
                )
                WhenGroup(draft, onChange = { draft = it }, onPick = { picking = it })
                if (draft.isMoment) {
                    // ADR-092: with the global "Local time and time zone" off (or sharing paused) no zone is sent,
                    // whatever this switch says; it then reads off and says where to change that.
                    val allowed = viewModel.zoneSharingAllowed()
                    val zoneHint =
                        if (allowed) R.string.countdowns_share_zone_hint else R.string.countdowns_share_zone_off
                    NookGroup {
                        NookSwitchRow(
                            title = stringResource(R.string.countdowns_share_zone),
                            supporting = stringResource(zoneHint),
                            checked = draft.shareZone && allowed,
                            onCheckedChange = { draft = draft.copy(shareZone = it) },
                            enabled = allowed,
                        )
                    }
                }
                NookPrimaryButton(
                    text = stringResource(R.string.countdowns_save),
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        // The global "Local time and time zone" and "Pause all sharing" controls (ADR-088 item 4,
                        // ADR-092), read at the moment of saving.
                        val checked = draft.toCountdown(
                            title.text.toString(),
                            viewModel.zoneNow(),
                            zoneSharingAllowed = viewModel.zoneSharingAllowed(),
                        )
                        val target = id ?: MessageId.parse(newIdText)
                        when {
                            checked is CountdownCheck.Invalid -> invalid = checked.problem
                            checked is CountdownCheck.Valid && target != null -> {
                                invalid = null
                                viewModel.save(target, isNew, checked.countdown, onClose)
                            }
                            else -> Unit
                        }
                    },
                )
                if (id != null) {
                    NookDangerButton(
                        text = stringResource(R.string.countdowns_delete),
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { confirmDelete = true },
                    )
                }
            }
        }
    }
    Pickers(picking, draft, onChange = { draft = it }, onDone = { picking = Picking.None })
    if (confirmDelete && id != null) {
        NookConfirmDialog(
            title = stringResource(R.string.countdowns_delete_title),
            body = stringResource(R.string.countdowns_delete_body),
            confirmText = stringResource(R.string.countdowns_delete),
            dismissText = stringResource(R.string.countdowns_keep),
            danger = true,
            onConfirm = {
                confirmDelete = false
                viewModel.delete(id, onClose)
            },
            onDismiss = { confirmDelete = false },
        )
    }
}

/** Every year or once, all day or at a time, and the rows that open the pickers. */
@Composable
private fun WhenGroup(draft: CountdownDraft, onChange: (CountdownDraft) -> Unit, onPick: (Picking) -> Unit) {
    val locale = currentLocale()
    NookGroup {
        NookSwitchRow(
            title = stringResource(R.string.countdowns_repeat),
            supporting = stringResource(R.string.countdowns_repeat_hint),
            checked = draft.yearly,
            onCheckedChange = { onChange(draft.copy(yearly = it)) },
        )
        if (draft.yearly) {
            NookSwitchRow(
                title = stringResource(R.string.countdowns_count_years),
                supporting = stringResource(R.string.countdowns_count_years_hint),
                checked = draft.countYears,
                onCheckedChange = { onChange(draft.copy(countYears = it)) },
            )
        } else {
            NookSwitchRow(
                title = stringResource(R.string.countdowns_all_day),
                supporting = stringResource(R.string.countdowns_all_day_hint),
                checked = draft.allDay,
                onCheckedChange = { onChange(draft.copy(allDay = it)) },
            )
        }
        NookListRow(
            title = stringResource(R.string.countdowns_date),
            supporting = formatDate(draft.date, locale),
            icon = NookIcons.Clock,
            onClick = { onPick(Picking.Date) },
            trailing = { NookChevron() },
        )
        if (draft.isMoment) {
            NookListRow(
                title = stringResource(R.string.countdowns_time),
                supporting = formatTime(draft.hour, draft.minute, locale),
                icon = NookIcons.Timer,
                onClick = { onPick(Picking.Time) },
                trailing = { NookChevron() },
            )
        }
    }
}

/** Which picker is open. */
private enum class Picking { None, Date, Time }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Pickers(picking: Picking, draft: CountdownDraft, onChange: (CountdownDraft) -> Unit, onDone: () -> Unit) {
    when (picking) {
        Picking.None -> Unit
        Picking.Date -> {
            // The picker speaks UTC midnights; a LocalDate is converted at UTC both ways, so no zone shifts the day.
            val state = rememberDatePickerState(
                initialSelectedDateMillis = draft.date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
                yearRange = CountdownLimits.MIN_YEAR..CountdownLimits.MAX_YEAR,
            )
            NookDatePickerDialog(
                onDismissRequest = onDone,
                properties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.Inherit),
                confirmButton = {
                    NookQuietButton(
                        text = stringResource(R.string.countdowns_ok),
                        onClick = {
                            state.selectedDateMillis?.let { millis ->
                                onChange(draft.copy(epochDay = Math.floorDiv(millis, DAY_MILLIS)))
                            }
                            onDone()
                        },
                    )
                },
                dismissButton = {
                    NookQuietButton(text = stringResource(R.string.countdowns_cancel), onClick = onDone)
                },
            ) {
                DatePicker(state = state, title = { PickerTitle(stringResource(R.string.countdowns_pick_date)) })
            }
        }
        Picking.Time -> {
            val state = rememberTimePickerState(initialHour = draft.hour, initialMinute = draft.minute)
            NookDialog(
                onDismissRequest = onDone,
                properties = DialogProperties(securePolicy = SecureFlagPolicy.Inherit),
            ) {
                Column(
                    Modifier
                        .background(Nook.colors.surfaceRaised, Nook.shapes.card)
                        .padding(Nook.spacing.lg),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(Nook.spacing.md),
                ) {
                    PickerTitle(stringResource(R.string.countdowns_pick_time))
                    TimePicker(state = state)
                    Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
                        NookQuietButton(text = stringResource(R.string.countdowns_cancel), onClick = onDone)
                        NookQuietButton(
                            text = stringResource(R.string.countdowns_ok),
                            onClick = {
                                onChange(draft.copy(minuteOfDay = state.hour * MINUTES_PER_HOUR + state.minute))
                                onDone()
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PickerTitle(text: String) {
    Box(Modifier.padding(start = Nook.spacing.lg, top = Nook.spacing.md)) {
        Text(text, style = Nook.type.label, color = Nook.colors.textSecondary)
    }
}

/** Saves the draft across configuration changes as plain values. */
private val DraftSaver = mapSaver(
    save = {
        mapOf(
            "yearly" to it.yearly,
            "allDay" to it.allDay,
            "countYears" to it.countYears,
            "shareZone" to it.shareZone,
            "epochDay" to it.epochDay,
            "minuteOfDay" to it.minuteOfDay,
        )
    },
    restore = { values ->
        CountdownDraft(
            yearly = values["yearly"] as Boolean,
            allDay = values["allDay"] as Boolean,
            countYears = values["countYears"] as Boolean,
            shareZone = values["shareZone"] as Boolean,
            epochDay = values["epochDay"] as Long,
            minuteOfDay = values["minuteOfDay"] as Int,
        )
    },
)

private val PAGE_MAX_WIDTH = 560.dp
private const val DAY_MILLIS = 86_400_000L
private const val MINUTES_PER_HOUR = 60
