package nook.feature.together.skies

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookDialog
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.theme.Nook
import nook.core.protocol.skies.SleepWindow
import nook.feature.together.R

/**
 * Sets this person's usual sleep hours (COUPLE_FEATURES.md A2, ADR-092). Two times, "asleep from" and "awake at";
 * tapping one opens a time picker for it. Save is refused while both are the same. The dialog inherits the window's
 * secure flag (ADR-059). The hours stay on this phone unless the person shares them in Settings.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SleepHoursDialog(initial: SleepWindow?, onSave: (SleepWindow?) -> Unit, onDismiss: () -> Unit) {
    var sleep by rememberSaveable { mutableIntStateOf(initial?.sleepMinute ?: DEFAULT_SLEEP) }
    var wake by rememberSaveable { mutableIntStateOf(initial?.wakeMinute ?: DEFAULT_WAKE) }
    var picking by rememberSaveable { mutableStateOf(Field.None) }
    val formatter = timeFormatter(LocalContext.current, LocalConfiguration.current.locales[0])
    NookDialog(onDismissRequest = onDismiss, properties = DialogProperties(securePolicy = SecureFlagPolicy.Inherit)) {
        Column(
            Modifier
                .background(Nook.colors.surfaceRaised, Nook.shapes.card)
                .verticalScroll(rememberScrollState())
                .padding(Nook.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(Nook.spacing.md),
        ) {
            Text(
                stringResource(R.string.skies_sleep_title),
                style = Nook.type.title,
                color = Nook.colors.textPrimary,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                stringResource(R.string.skies_sleep_help),
                style = Nook.type.caption,
                color = Nook.colors.textSecondary,
            )
            TimeRow(stringResource(R.string.skies_sleep_from), minuteText(formatter, sleep)) { picking = Field.Sleep }
            TimeRow(stringResource(R.string.skies_sleep_until), minuteText(formatter, wake)) { picking = Field.Wake }
            if (picking != Field.None) {
                val start = if (picking == Field.Sleep) sleep else wake
                key(picking) {
                    Picker(start) { minute ->
                        if (picking == Field.Sleep) sleep = minute else wake = minute
                        picking = Field.None
                    }
                }
            }
            val valid = sleep != wake
            if (!valid) {
                Text(stringResource(R.string.skies_sleep_same), style = Nook.type.caption, color = Nook.colors.warning)
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs, Alignment.End),
            ) {
                NookQuietButton(stringResource(R.string.skies_cancel), onClick = onDismiss)
                if (initial != null) NookQuietButton(stringResource(R.string.skies_clear), onClick = { onSave(null) })
                NookQuietButton(
                    stringResource(R.string.skies_save),
                    onClick = { onSave(SleepWindow(sleep, wake)) },
                    enabled = valid,
                )
            }
        }
    }
}

@Composable
private fun TimeRow(label: String, value: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
    ) {
        Text(label, style = Nook.type.body, color = Nook.colors.textPrimary, modifier = Modifier.weight(1f))
        NookCompactButton(value, onClick = onClick)
    }
}

/** A time picker for one field; the caller keys it, so switching fields starts from that field's time. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Picker(startMinute: Int, onDone: (Int) -> Unit) {
    val state = rememberTimePickerState(
        initialHour = startMinute / MINUTES_PER_HOUR,
        initialMinute = startMinute % MINUTES_PER_HOUR,
    )
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
        TimePicker(state = state)
        NookQuietButton(
            stringResource(R.string.skies_done),
            onClick = { onDone(state.hour * MINUTES_PER_HOUR + state.minute) },
        )
    }
}

private enum class Field { None, Sleep, Wake }

private const val MINUTES_PER_HOUR = 60
private const val DEFAULT_SLEEP = 23 * MINUTES_PER_HOUR
private const val DEFAULT_WAKE = 7 * MINUTES_PER_HOUR
