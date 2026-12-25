package nook.feature.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import nook.core.designsystem.component.NookGroup
import nook.core.designsystem.component.NookListRow
import nook.core.designsystem.component.NookSwitchRow
import nook.core.designsystem.icon.NookIcons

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
    val version = stringResource(R.string.settings_updates_version, updates.currentVersion)
    NookGroup(
        header = stringResource(R.string.settings_updates_section),
        footer = stringResource(
            if (updates.enabled) R.string.settings_updates_privacy else R.string.settings_updates_off_in_build,
        ),
    ) {
        NookListRow(title = version, icon = NookIcons.Shield)
        if (!updates.enabled) return@NookGroup
        NookSwitchRow(
            title = stringResource(R.string.settings_updates_auto),
            checked = updates.autoCheck,
            onCheckedChange = updates.onAutoCheckChange,
            icon = NookIcons.Clock,
        )
        val status = statusText(updates.status)?.let { stringResource(it) }
        NookListRow(
            title = stringResource(R.string.settings_updates_check),
            supporting = status,
            icon = NookIcons.Download,
            onClick = if (updates.status == UpdateStatus.Checking) null else updates.onCheckNow,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

private fun statusText(status: UpdateStatus): Int? = when (status) {
    UpdateStatus.None -> null
    UpdateStatus.Checking -> R.string.settings_updates_checking
    UpdateStatus.UpToDate -> R.string.settings_updates_up_to_date
    UpdateStatus.Available -> R.string.settings_updates_available
    UpdateStatus.Failed -> R.string.settings_updates_failed
}
