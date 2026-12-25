package nook.feature.lock

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nook.core.designsystem.component.NookGroup
import nook.core.designsystem.component.NookSwitchRow
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.secure.DiscreetMode

/**
 * Settings, Privacy and Security: discreet mode and the panic gesture (UX_SPEC.md section 3.8, ADR-098). Both are
 * this phone's own choices; neither is ever sent to the partner.
 */
@Composable
fun PanicSettingsSection(settings: PanicSettings) {
    val context = LocalContext.current
    val discreet by DiscreetMode.choice.collectAsStateWithLifecycle()
    val shake by settings.shakeToLock.collectAsStateWithLifecycle()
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
            title = stringResource(R.string.panic_shake),
            supporting = stringResource(R.string.panic_shake_help),
            icon = NookIcons.Lock,
            checked = shake,
            onCheckedChange = settings::setShakeToLock,
        )
    }
}
