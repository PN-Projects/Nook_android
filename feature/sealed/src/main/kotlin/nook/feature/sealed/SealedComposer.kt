package nook.feature.sealed

import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DatePicker
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import nook.core.designsystem.component.BannerTone
import nook.core.designsystem.component.NookAlertDialog
import nook.core.designsystem.component.NookBanner
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookDatePickerDialog
import nook.core.designsystem.component.NookGroup
import nook.core.designsystem.component.NookListRow
import nook.core.designsystem.component.NookMessageField
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.component.NookSwitchRow
import nook.core.designsystem.component.NookTopBar
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import nook.core.protocol.sealed.SealedCodec
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/**
 * Writing a sealed letter (UX_SPEC.md 3.11): the letter, the day and time it opens, and whether that time is in the
 * partner's zone (on by default: the partner's zone is never needed or sent; their phone reads the time in its own
 * zone). The note under it says plainly what the lock is and is not (rule 20). It is a page inside the sealed screen,
 * not a separate window; the pickers' dialogs inherit the window's secure flag.
 */
@Composable
internal fun SealedComposer(
    busy: Boolean,
    problem: SealedProblem?,
    onDismissProblem: () -> Unit,
    onSend: (text: String, date: LocalDateTime, theirTime: Boolean) -> Unit,
    onClose: () -> Unit,
) {
    BackHandler(onBack = onClose)
    val text = rememberTextFieldState()
    var day by rememberSaveable { mutableStateOf(LocalDate.now().plusDays(1).toEpochDay()) }
    var minuteOfDay by rememberSaveable { mutableStateOf(DEFAULT_MINUTE_OF_DAY) }
    var theirTime by rememberSaveable { mutableStateOf(true) }
    var picking by rememberSaveable { mutableStateOf(Picker.None) }
    val date = LocalDateTime.of(LocalDate.ofEpochDay(day), LocalTime.of(minuteOfDay / MINUTES, minuteOfDay % MINUTES))
    val locale = LocalConfiguration.current.locales[0]
    Column(
        Modifier
            .fillMaxSize()
            .background(Nook.colors.background)
            .imePadding(),
    ) {
        NookTopBar(
            title = stringResource(R.string.sealed_compose_title),
            onBack = onClose,
            backLabel = stringResource(R.string.sealed_compose_cancel),
        )
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xs),
        ) {
            problem?.let {
                NookBanner(
                    text = stringResource(problemText(it)),
                    tone = BannerTone.Warning,
                    action = stringResource(R.string.sealed_ok),
                    onAction = onDismissProblem,
                )
                Spacer(Modifier.height(Nook.spacing.sm))
            }
            NookMessageField(
                state = text,
                label = stringResource(R.string.sealed_compose_field),
                maxLength = SealedCodec.MAX_TEXT_BYTES,
                modifier = Modifier.fillMaxWidth(),
            )
            NookGroup(header = stringResource(R.string.sealed_compose_opens)) {
                NookListRow(
                    title = DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL).withLocale(locale).format(date),
                    supporting = stringResource(R.string.sealed_compose_date),
                    icon = NookIcons.Envelope,
                    onClick = { picking = Picker.Day },
                )
                NookListRow(
                    title = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale).format(date),
                    supporting = stringResource(R.string.sealed_compose_time),
                    icon = NookIcons.Clock,
                    onClick = { picking = Picker.Time },
                )
                NookSwitchRow(
                    title = stringResource(R.string.sealed_compose_their_time),
                    checked = theirTime,
                    onCheckedChange = { theirTime = it },
                    supporting = stringResource(
                        if (theirTime) R.string.sealed_compose_their_time_on else R.string.sealed_compose_their_time_off
                    ),
                )
            }
            Text(
                text = stringResource(R.string.sealed_compose_note),
                style = Nook.type.caption,
                color = Nook.colors.textSecondary,
                modifier = Modifier.padding(Nook.spacing.md),
            )
            NookPrimaryButton(
                text = stringResource(R.string.sealed_compose_send),
                onClick = { onSend(text.text.toString(), date, theirTime) },
                enabled = !busy && text.text.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
    when (picking) {
        Picker.Day -> DayPicker(day, onPicked = { day = it }, onDone = { picking = Picker.None })
        Picker.Time -> TimeOfDayPicker(minuteOfDay, onPicked = { minuteOfDay = it }, onDone = { picking = Picker.None })
        Picker.None -> Unit
    }
}

private enum class Picker { None, Day, Time }

/** The day: today up to about five years ahead. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DayPicker(epochDay: Long, onPicked: (Long) -> Unit, onDone: () -> Unit) {
    val today = LocalDate.now().toEpochDay()
    val last = today + MAX_DAYS
    val state = rememberDatePickerState(
        initialSelectedDateMillis = epochDay * DAY_MILLIS,
        selectableDates = object : SelectableDates {
            override fun isSelectableDate(utcTimeMillis: Long): Boolean =
                Math.floorDiv(utcTimeMillis, DAY_MILLIS) in today..last
        },
    )
    NookDatePickerDialog(
        onDismissRequest = onDone,
        properties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.Inherit),
        confirmButton = {
            NookCompactButton(
                text = stringResource(R.string.sealed_ok),
                onClick = {
                    state.selectedDateMillis?.let { millis ->
                        onPicked(Instant.ofEpochMilli(millis).atOffset(ZoneOffset.UTC).toLocalDate().toEpochDay())
                    }
                    onDone()
                },
            )
        },
        dismissButton = { NookQuietButton(text = stringResource(R.string.sealed_cancel), onClick = onDone) },
    ) {
        DatePicker(state = state)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TimeOfDayPicker(minuteOfDay: Int, onPicked: (Int) -> Unit, onDone: () -> Unit) {
    val state = rememberTimePickerState(
        initialHour = minuteOfDay / MINUTES,
        initialMinute = minuteOfDay % MINUTES,
        is24Hour = DateFormat.is24HourFormat(LocalContext.current),
    )
    NookAlertDialog(
        onDismissRequest = onDone,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.Inherit),
        containerColor = Nook.colors.surfaceRaised,
        text = { TimePicker(state = state) },
        confirmButton = {
            NookCompactButton(
                text = stringResource(R.string.sealed_ok),
                onClick = {
                    onPicked(state.hour * MINUTES + state.minute)
                    onDone()
                },
            )
        },
        dismissButton = { NookQuietButton(text = stringResource(R.string.sealed_cancel), onClick = onDone) },
    )
}

private const val MINUTES = 60
private const val DEFAULT_MINUTE_OF_DAY = 9 * MINUTES
private const val DAY_MILLIS = 24L * 60 * 60 * 1000
private const val MAX_DAYS = 5L * 365
