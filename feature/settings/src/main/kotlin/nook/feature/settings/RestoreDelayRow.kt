package nook.feature.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import nook.core.designsystem.component.NookAlertDialog
import nook.core.designsystem.component.NookIcon
import nook.core.designsystem.component.NookListRow
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import java.text.DateFormat
import java.util.Date

/**
 * The security delay for restores this phone helps (FR-HIST-6, ADR-103), in hours: None (the default), 1, 4 or 24.
 * [onChoose] takes one of [RESTORE_DELAY_HOURS]; the app keeps the choice in the encrypted database. A shorter delay
 * counts only once the current one has passed (ADR-103 amendment): [pendingHours] from about [pendingAt].
 */
data class RestoreDelaySetting(
    val hours: Int,
    val onChoose: (Int) -> Unit,
    val pendingHours: Int? = null,
    val pendingAt: Long? = null,
)

/** The choices, in order; the app maps each to its stored value. */
val RESTORE_DELAY_HOURS = listOf(0, 1, 4, 24)

@Composable
internal fun RestoreDelayRow(setting: RestoreDelaySetting, enabled: Boolean) {
    var choosing by rememberSaveable { mutableStateOf(false) }
    NookListRow(
        title = stringResource(R.string.settings_restore_delay),
        supporting = if (setting.pendingHours != null && setting.pendingAt != null) {
            stringResource(
                R.string.settings_restore_delay_pending,
                delayText(setting.hours),
                delayText(setting.pendingHours),
                DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(setting.pendingAt)),
            )
        } else {
            delayText(setting.hours)
        },
        icon = NookIcons.Clock,
        onClick = if (enabled) ({ choosing = true }) else null,
    )
    if (choosing) {
        NookAlertDialog(
            onDismissRequest = { choosing = false },
            confirmButton = {
                NookQuietButton(text = stringResource(R.string.settings_restore_delay_close), onClick = {
                    choosing = false
                })
            },
            title = { Text(stringResource(R.string.settings_restore_delay)) },
            text = {
                Column {
                    Text(
                        text = stringResource(R.string.settings_restore_delay_help),
                        style = Nook.type.body,
                        color = Nook.colors.textSecondary,
                    )
                    for (hours in RESTORE_DELAY_HOURS) {
                        val chosen = hours == setting.hours
                        NookListRow(
                            title = delayText(hours),
                            // The check is decorative; TalkBack reads the chosen row as selected.
                            modifier = Modifier.semantics { selected = chosen },
                            onClick = {
                                choosing = false
                                setting.onChoose(hours)
                            },
                            trailing = if (chosen) ({ NookIcon(NookIcons.Check) }) else null,
                        )
                    }
                }
            },
            containerColor = Nook.colors.surfaceRaised,
        )
    }
}

@Composable
private fun delayText(hours: Int): String = if (hours == 0) {
    stringResource(R.string.settings_restore_delay_none)
} else {
    pluralStringResource(R.plurals.settings_restore_delay_hours, hours, hours)
}
