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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import nook.core.designsystem.theme.Nook

/** The Settings "Privacy" section as plain values; the app owns the screenshot policy (ADR-059). */
data class PrivacySettings(
    val screenCaptureAllowed: Boolean,
    val onScreenCaptureAllowedChange: (Boolean) -> Unit,
)

@Composable
internal fun PrivacySection(privacy: PrivacySettings) {
    Column(
        Modifier
            .fillMaxWidth()
            .background(Nook.colors.surface, Nook.shapes.card)
            .padding(Nook.spacing.md),
    ) {
        Text(
            text = stringResource(R.string.settings_privacy_section),
            style = Nook.type.title,
            color = Nook.colors.textPrimary,
            modifier = Modifier.semantics { heading() },
        )
        Spacer(Modifier.height(Nook.spacing.sm))
        Row(
            Modifier
                .fillMaxWidth()
                .toggleable(
                    value = privacy.screenCaptureAllowed,
                    role = Role.Switch,
                    onValueChange = privacy.onScreenCaptureAllowedChange,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
        ) {
            Text(
                text = stringResource(R.string.settings_privacy_capture),
                style = Nook.type.body,
                color = Nook.colors.textPrimary,
                modifier = Modifier.weight(1f),
            )
            // The row is the toggle (one focus stop for TalkBack); the switch only shows the value.
            Switch(checked = privacy.screenCaptureAllowed, onCheckedChange = null)
        }
        Spacer(Modifier.height(Nook.spacing.xs))
        Text(
            text = stringResource(R.string.settings_privacy_capture_help),
            style = Nook.type.body,
            color = Nook.colors.textSecondary,
        )
    }
}
