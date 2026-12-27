package nook.feature.planner.plans

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DatePicker
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import nook.core.designsystem.component.NookDatePickerDialog
import nook.core.designsystem.component.NookDialog
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.theme.Nook
import nook.feature.planner.R
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * A day picker in the design system's dialog (ADR-085), inheriting the window's secure flag (ADR-059). The picker
 * speaks UTC midnights; a LocalDate is converted at UTC both ways, so no zone shifts the day.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DayPicker(day: LocalDate, years: IntRange, onPick: (LocalDate) -> Unit, onDismiss: () -> Unit) {
    val state = rememberDatePickerState(
        initialSelectedDateMillis = day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
        yearRange = years,
    )
    NookDatePickerDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.Inherit),
        confirmButton = {
            NookQuietButton(
                text = stringResource(R.string.plans_ok),
                onClick = {
                    state.selectedDateMillis?.let { onPick(LocalDate.ofEpochDay(Math.floorDiv(it, DAY_MILLIS))) }
                        ?: onDismiss()
                },
            )
        },
        dismissButton = { NookQuietButton(text = stringResource(R.string.plans_cancel), onClick = onDismiss) },
    ) {
        DatePicker(state = state, title = { PickerTitle(stringResource(R.string.plans_pick_date)) })
    }
}

/** A time picker in the design system's dialog, inheriting the window's secure flag. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TimeOfDayPicker(minuteOfDay: Int, onPick: (Int) -> Unit, onDismiss: () -> Unit) {
    val state = rememberTimePickerState(
        initialHour = minuteOfDay / MINUTES_PER_HOUR,
        initialMinute = minuteOfDay % MINUTES_PER_HOUR,
    )
    NookDialog(onDismissRequest = onDismiss, properties = DialogProperties(securePolicy = SecureFlagPolicy.Inherit)) {
        Column(
            Modifier
                .background(Nook.colors.surfaceRaised, Nook.shapes.card)
                .padding(Nook.spacing.lg),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Nook.spacing.md),
        ) {
            PickerTitle(stringResource(R.string.plans_pick_time))
            TimePicker(state = state)
            Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
                NookQuietButton(text = stringResource(R.string.plans_cancel), onClick = onDismiss)
                NookQuietButton(
                    text = stringResource(R.string.plans_ok),
                    onClick = { onPick(state.hour * MINUTES_PER_HOUR + state.minute) },
                )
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

private const val DAY_MILLIS = 86_400_000L
private const val MINUTES_PER_HOUR = 60
