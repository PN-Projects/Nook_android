package nook.feature.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import nook.core.designsystem.component.NookGroup
import nook.core.designsystem.component.NookSwitchRow
import nook.core.designsystem.icon.NookIcons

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
    NookGroup(header = stringResource(R.string.settings_privacy_section)) {
        NookSwitchRow(
            title = stringResource(R.string.settings_privacy_capture),
            supporting = stringResource(R.string.settings_privacy_capture_help),
            icon = NookIcons.EyeOff,
            checked = privacy.screenCaptureAllowed,
            onCheckedChange = privacy.onScreenCaptureAllowedChange,
        )
        NookSwitchRow(
            title = stringResource(R.string.settings_privacy_notifications),
            supporting = stringResource(R.string.settings_privacy_notifications_help),
            icon = NookIcons.Chat,
            checked = privacy.messageNotificationsShown,
            onCheckedChange = privacy.onMessageNotificationsShownChange,
        )
    }
    NookGroup(header = stringResource(R.string.settings_sharing_section)) {
        NookSwitchRow(
            title = stringResource(R.string.settings_sharing_typing),
            supporting = stringResource(R.string.settings_sharing_typing_help),
            icon = NookIcons.Edit,
            checked = privacy.typingAndReadShared,
            onCheckedChange = privacy.onTypingAndReadSharedChange,
        )
        NookSwitchRow(
            title = stringResource(R.string.settings_sharing_presence),
            supporting = stringResource(R.string.settings_sharing_presence_help),
            icon = NookIcons.Heart,
            checked = privacy.presenceShared,
            onCheckedChange = privacy.onPresenceSharedChange,
        )
        NookSwitchRow(
            title = stringResource(R.string.settings_sharing_alerts),
            supporting = stringResource(R.string.settings_sharing_alerts_help),
            icon = NookIcons.Send,
            checked = privacy.writeAlertsShared,
            onCheckedChange = privacy.onWriteAlertsSharedChange,
        )
        if (privacy.writeAlertsShared) {
            NookSwitchRow(
                title = stringResource(R.string.settings_sharing_texts),
                supporting = stringResource(R.string.settings_sharing_texts_help),
                icon = NookIcons.Chat,
                checked = privacy.earlyTextsShared,
                onCheckedChange = privacy.onEarlyTextsSharedChange,
            )
        }
    }
}
