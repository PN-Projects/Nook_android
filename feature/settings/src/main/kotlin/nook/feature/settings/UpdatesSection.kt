package nook.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.theme.Nook

/** Where the last update check stands, as the Settings section shows it. */
enum class UpdateStatus { None, Checking, UpToDate, Available, Failed }

/**
 * The "App updates" section (ADR-057), supplied by the app as plain values so this feature does not depend on the
 * updater module. [enabled] is false in every build CI did not publish; the section then only shows the version.
 */
data class UpdateSettings(
    val currentVersion: String,
    val enabled: Boolean,
    val autoCheck: Boolean,
    val status: UpdateStatus,
    val onAutoCheckChange: (Boolean) -> Unit,
    val onCheckNow: () -> Unit,
)

@Composable
internal fun UpdatesSection(updates: UpdateSettings) {
    Column(
        Modifier
            .fillMaxWidth()
            .background(Nook.colors.surface, Nook.shapes.card)
            .padding(Nook.spacing.md),
    ) {
        Text(
            text = stringResource(R.string.settings_updates_section),
            style = Nook.type.title,
            color = Nook.colors.textPrimary,
            modifier = Modifier.semantics { heading() },
        )
        Spacer(Modifier.height(Nook.spacing.xs))
        Secondary(stringResource(R.string.settings_updates_version, updates.currentVersion))
        if (!updates.enabled) {
            Spacer(Modifier.height(Nook.spacing.xs))
            Secondary(stringResource(R.string.settings_updates_off_in_build))
            return@Column
        }
        Spacer(Modifier.height(Nook.spacing.sm))
        Row(
            Modifier
                .fillMaxWidth()
                .toggleable(value = updates.autoCheck, role = Role.Switch, onValueChange = updates.onAutoCheckChange),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
        ) {
            Text(
                text = stringResource(R.string.settings_updates_auto),
                style = Nook.type.body,
                color = Nook.colors.textPrimary,
                modifier = Modifier.weight(1f),
            )
            // The row is the toggle (one focus stop for TalkBack); the switch only shows the value.
            Switch(checked = updates.autoCheck, onCheckedChange = null)
        }
        Spacer(Modifier.height(Nook.spacing.xs))
        Secondary(stringResource(R.string.settings_updates_privacy))
        Spacer(Modifier.height(Nook.spacing.sm))
        NookQuietButton(
            text = stringResource(R.string.settings_updates_check),
            onClick = updates.onCheckNow,
            enabled = updates.status != UpdateStatus.Checking,
            modifier = Modifier.fillMaxWidth(),
        )
        statusText(updates.status)?.let { res ->
            Spacer(Modifier.height(Nook.spacing.xs))
            Text(
                text = stringResource(res),
                style = Nook.type.body,
                color = Nook.colors.textSecondary,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}

private fun statusText(status: UpdateStatus): Int? = when (status) {
    UpdateStatus.None -> null
    UpdateStatus.Checking -> R.string.settings_updates_checking
    UpdateStatus.UpToDate -> R.string.settings_updates_up_to_date
    UpdateStatus.Available -> R.string.settings_updates_available
    UpdateStatus.Failed -> R.string.settings_updates_failed
}

@Composable
private fun Secondary(text: String) = Text(text = text, style = Nook.type.body, color = Nook.colors.textSecondary)
