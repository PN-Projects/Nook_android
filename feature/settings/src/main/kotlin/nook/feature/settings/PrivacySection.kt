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
    /** FR-CHAT-9: the neutral "New message" notification, on unless the person hides it. */
    val messageNotificationsShown: Boolean = true,
    val onMessageNotificationsShownChange: (Boolean) -> Unit = {},
    /** COUPLE_FEATURES.md section 4 (rule 11): each shared item has its own explained toggle. */
    val typingAndReadShared: Boolean = false,
    val onTypingAndReadSharedChange: (Boolean) -> Unit = {},
    val presenceShared: Boolean = false,
    val onPresenceSharedChange: (Boolean) -> Unit = {},
    /** ADR-083: a content-free alert to the partner's closed Nook when this person writes while apart. */
    val writeAlertsShared: Boolean = false,
    val onWriteAlertsSharedChange: (Boolean) -> Unit = {},
    /** ADR-086: short plain texts themselves to the partner's closed Nook; off by default, only with the alerts. */
    val earlyTextsShared: Boolean = false,
    val onEarlyTextsSharedChange: (Boolean) -> Unit = {},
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
        Toggle(
            label = stringResource(R.string.settings_privacy_capture),
            help = stringResource(R.string.settings_privacy_capture_help),
            value = privacy.screenCaptureAllowed,
            onChange = privacy.onScreenCaptureAllowedChange,
        )
        Spacer(Modifier.height(Nook.spacing.md))
        Toggle(
            label = stringResource(R.string.settings_privacy_notifications),
            help = stringResource(R.string.settings_privacy_notifications_help),
            value = privacy.messageNotificationsShown,
            onChange = privacy.onMessageNotificationsShownChange,
        )
        Spacer(Modifier.height(Nook.spacing.lg))
        Text(
            text = stringResource(R.string.settings_sharing_section),
            style = Nook.type.title,
            color = Nook.colors.textPrimary,
            modifier = Modifier.semantics { heading() },
        )
        Spacer(Modifier.height(Nook.spacing.sm))
        Toggle(
            label = stringResource(R.string.settings_sharing_typing),
            help = stringResource(R.string.settings_sharing_typing_help),
            value = privacy.typingAndReadShared,
            onChange = privacy.onTypingAndReadSharedChange,
        )
        Spacer(Modifier.height(Nook.spacing.md))
        Toggle(
            label = stringResource(R.string.settings_sharing_presence),
            help = stringResource(R.string.settings_sharing_presence_help),
            value = privacy.presenceShared,
            onChange = privacy.onPresenceSharedChange,
        )
        Spacer(Modifier.height(Nook.spacing.md))
        Toggle(
            label = stringResource(R.string.settings_sharing_alerts),
            help = stringResource(R.string.settings_sharing_alerts_help),
            value = privacy.writeAlertsShared,
            onChange = privacy.onWriteAlertsSharedChange,
        )
        if (privacy.writeAlertsShared) {
            Spacer(Modifier.height(Nook.spacing.md))
            Toggle(
                label = stringResource(R.string.settings_sharing_texts),
                help = stringResource(R.string.settings_sharing_texts_help),
                value = privacy.earlyTextsShared,
                onChange = privacy.onEarlyTextsSharedChange,
            )
        }
    }
}

@Composable
private fun Toggle(label: String, help: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(value = value, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
    ) {
        Text(text = label, style = Nook.type.body, color = Nook.colors.textPrimary, modifier = Modifier.weight(1f))
        // The row is the toggle (one focus stop for TalkBack); the switch only shows the value.
        Switch(checked = value, onCheckedChange = null)
    }
    Spacer(Modifier.height(Nook.spacing.xs))
    Text(text = help, style = Nook.type.body, color = Nook.colors.textSecondary)
}
