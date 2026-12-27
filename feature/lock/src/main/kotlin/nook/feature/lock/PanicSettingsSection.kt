package nook.feature.lock

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nook.core.designsystem.component.BannerTone
import nook.core.designsystem.component.NookBanner
import nook.core.designsystem.component.NookGroup
import nook.core.designsystem.component.NookSwitchRow
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.secure.DiscreetMode
import nook.core.designsystem.theme.Nook

/**
 * Settings, Privacy and Security: discreet mode, the neutral app icon and the panic gesture (UX_SPEC.md section 3.8,
 * ADR-098, ADR-112). All are this phone's own choices; none is ever sent to the partner.
 */
@Composable
fun PanicSettingsSection(settings: PanicSettings, launcher: LauncherIconViewModel = hiltViewModel()) {
    val context = LocalContext.current
    val discreet by DiscreetMode.choice.collectAsStateWithLifecycle()
    val shake by settings.shakeToLock.collectAsStateWithLifecycle()
    val reading by launcher.current.collectAsStateWithLifecycle()
    val launcherFailed by launcher.failed.collectAsStateWithLifecycle()
    NookGroup(
        header = stringResource(R.string.panic_section),
        footer = stringResource(R.string.panic_section_footer),
    ) {
        NookSwitchRow(
            title = stringResource(R.string.panic_discreet),
            supporting = stringResource(R.string.panic_discreet_help),
            icon = NookIcons.EyeOff,
            checked = discreet,
            onCheckedChange = { DiscreetMode.set(context, it) },
        )
        NookSwitchRow(
            title = stringResource(R.string.panic_launcher),
            supporting = stringResource(R.string.panic_launcher_help),
            icon = NookIcons.Home,
            // On only when the "Nook" entry is really gone (ADR-112); a half-done switch reads off and says so below.
            checked = reading == LauncherReading.Discreet,
            onCheckedChange = launcher::setNeutral,
            enabled = reading != null,
        )
        if (launcherFailed || reading == LauncherReading.Incomplete || reading == LauncherReading.Unknown) {
            NookBanner(
                text = stringResource(R.string.panic_launcher_failed),
                tone = BannerTone.Warning,
                modifier = Modifier.padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xs),
            )
        }
        NookSwitchRow(
            title = stringResource(R.string.panic_shake),
            supporting = stringResource(R.string.panic_shake_help),
            icon = NookIcons.Lock,
            checked = shake,
            onCheckedChange = settings::setShakeToLock,
        )
    }
}
