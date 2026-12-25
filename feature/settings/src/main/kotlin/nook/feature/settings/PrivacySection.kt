package nook.feature.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import nook.core.designsystem.component.NookGroup
import nook.core.designsystem.component.NookSwitchRow
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.secure.CaptureSupport
import nook.core.designsystem.secure.CaptureWatch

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
    /** ADR-092: this phone's time zone, for the partner's Two Skies; off by default. */
    val localTimeShared: Boolean = false,
    val onLocalTimeSharedChange: (Boolean) -> Unit = {},
    /** ADR-092: the usual sleep hours, sent only together with the local time; off by default. */
    val sleepHoursShared: Boolean = false,
    val onSleepHoursSharedChange: (Boolean) -> Unit = {},
    /** FR-LD-13: "Pause all sharing" turns every item below off at once and keeps the choices for later. */
    val sharingPaused: Boolean = false,
    val onSharingPausedChange: (Boolean) -> Unit = {},
)

/**
 * What this phone's Android lets Nook notice (ADR-101, FR-MEDIA-11), said plainly: below Android 14 nothing, and
 * Nook does not pretend otherwise.
 */
internal fun captureNoticeHelp(support: CaptureSupport): Int = when (support) {
    CaptureSupport.None -> R.string.settings_privacy_capture_notice_none
    CaptureSupport.Screenshots -> R.string.settings_privacy_capture_notice_screenshots
    CaptureSupport.ScreenshotsAndRecordings -> R.string.settings_privacy_capture_notice_all
}

@Composable
internal fun PrivacySection(privacy: PrivacySettings) {
    NookGroup(header = stringResource(R.string.settings_privacy_section)) {
        NookSwitchRow(
            title = stringResource(R.string.settings_privacy_capture),
            supporting = stringResource(R.string.settings_privacy_capture_help) + " " +
                stringResource(captureNoticeHelp(CaptureWatch.support)),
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
            title = stringResource(R.string.settings_sharing_pause),
            supporting = stringResource(R.string.settings_sharing_pause_help),
            icon = NookIcons.Pause,
            checked = privacy.sharingPaused,
            onCheckedChange = privacy.onSharingPausedChange,
        )
        SharedItemRows(privacy, enabled = !privacy.sharingPaused)
    }
}

/**
 * One row per shared item, showing the person's kept choice; while sharing is paused the rows are greyed out and cannot
 * be changed, so the person sees what turning the pause off shares again.
 */
@Composable
private fun SharedItemRows(privacy: PrivacySettings, enabled: Boolean) {
    NookSwitchRow(
        title = stringResource(R.string.settings_sharing_local_time),
        supporting = stringResource(R.string.settings_sharing_local_time_help),
        icon = NookIcons.Clock,
        checked = privacy.localTimeShared,
        onCheckedChange = privacy.onLocalTimeSharedChange,
        enabled = enabled,
    )
    NookSwitchRow(
        title = stringResource(R.string.settings_sharing_sleep),
        supporting = stringResource(R.string.settings_sharing_sleep_help),
        icon = NookIcons.Timer,
        checked = privacy.sleepHoursShared,
        onCheckedChange = privacy.onSleepHoursSharedChange,
        enabled = enabled,
    )
    NookSwitchRow(
        title = stringResource(R.string.settings_sharing_typing),
        supporting = stringResource(R.string.settings_sharing_typing_help),
        icon = NookIcons.Edit,
        checked = privacy.typingAndReadShared,
        onCheckedChange = privacy.onTypingAndReadSharedChange,
        enabled = enabled,
    )
    NookSwitchRow(
        title = stringResource(R.string.settings_sharing_presence),
        supporting = stringResource(R.string.settings_sharing_presence_help),
        icon = NookIcons.Heart,
        checked = privacy.presenceShared,
        onCheckedChange = privacy.onPresenceSharedChange,
        enabled = enabled,
    )
    NookSwitchRow(
        title = stringResource(R.string.settings_sharing_alerts),
        supporting = stringResource(R.string.settings_sharing_alerts_help),
        icon = NookIcons.Send,
        checked = privacy.writeAlertsShared,
        onCheckedChange = privacy.onWriteAlertsSharedChange,
        enabled = enabled,
    )
    if (privacy.writeAlertsShared) {
        NookSwitchRow(
            title = stringResource(R.string.settings_sharing_texts),
            supporting = stringResource(R.string.settings_sharing_texts_help),
            icon = NookIcons.Chat,
            checked = privacy.earlyTextsShared,
            onCheckedChange = privacy.onEarlyTextsSharedChange,
            enabled = enabled,
        )
    }
}
