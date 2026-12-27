package nook.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import nook.core.designsystem.component.NookChevron
import nook.core.designsystem.component.NookConfirmDialog
import nook.core.designsystem.component.NookGroup
import nook.core.designsystem.component.NookListRow
import nook.core.designsystem.component.NookTopBar
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook

/** What the settings screen knows about the partner; supplied by the app, which owns the trust state. */
enum class PartnerSummary { None, Unverified, Verified }

/**
 * Settings, M3 scope: the partner section with "Remove partner" (ADR-045 item 4), confirmed in a danger-styled
 * secure dialog that offers removing with or without blocking (ADR-047 item 7). [revokePartner] takes the block
 * choice and returns true when the partner was removed. [helpRestore] (ADR-072 item 2), offered with a verified
 * partner after a warning: it asks for the device credential and makes a restore code; true when the code is out.
 * [archive] opens Backup and archive (ADR-082). [quickLock] is the panic lock and discreet mode group (ADR-098),
 * supplied by the app from feature:lock and shown under Privacy. [watch] is Watch together's group ("Forget watch
 * positions", ADR-105), supplied by the app from feature:watch and shown after it. [restoreDelay] is the security
 * delay before this phone gives a restore (ADR-103), shown with helping a restore. [about] is "About this copy" with
 * the running app's signing certificate (ADR-112), supplied by the app ([AboutSection]) and shown after App updates.
 */
@Composable
fun SettingsScreen(
    partner: PartnerSummary,
    connection: @Composable () -> Unit,
    revokePartner: suspend (block: Boolean) -> Boolean,
    updates: UpdateSettings,
    privacy: PrivacySettings,
    onBack: () -> Unit,
    helpRestore: (suspend () -> Boolean)? = null,
    archive: (() -> Unit)? = null,
    quickLock: (@Composable () -> Unit)? = null,
    watch: (@Composable () -> Unit)? = null,
    restoreDelay: RestoreDelaySetting? = null,
    about: (@Composable () -> Unit)? = null,
) {
    var confirming by remember { mutableStateOf(false) }
    var restoring by remember { mutableStateOf(false) }
    var restoreFailed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Nook.colors.background),
    ) {
        NookTopBar(
            title = stringResource(R.string.settings_title),
            onBack = onBack,
            backLabel = stringResource(R.string.settings_back),
        )
        Column(
            Modifier
                .fillMaxSize()
                .navigationBarsPadding()
                // ADR-122: the connection fields (TURN, brokers) stay above the keyboard as it slides in.
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Nook.spacing.md),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.widthIn(max = PAGE_MAX_WIDTH).fillMaxWidth()) {
                PartnerGroup(
                    partner = partner,
                    busy = busy,
                    canHelpRestore = partner == PartnerSummary.Verified && helpRestore != null,
                    onRemove = { confirming = true },
                    onHelpRestore = { restoring = true },
                    restoreDelay = restoreDelay,
                )
                if (restoreFailed) Problem(stringResource(R.string.settings_restore_failed))
                if (failed) Problem(stringResource(R.string.settings_revoke_failed))
                archive?.let { open -> ArchiveGroup(open) }
                PrivacySection(privacy)
                quickLock?.invoke()
                watch?.invoke()
                Spacer(Modifier.height(Nook.spacing.md))
                UpdatesSection(updates)
                about?.invoke()
                Spacer(Modifier.height(Nook.spacing.md))
                // TURN relay, relay-only mode and diagnostics: owned by feature:call, passed in by the app (ADR-061).
                connection()
                Spacer(Modifier.height(Nook.spacing.xl))
            }
        }
    }
    if (restoring && helpRestore != null) {
        NookConfirmDialog(
            title = stringResource(R.string.settings_restore_title),
            body = stringResource(R.string.settings_restore_body),
            confirmText = stringResource(R.string.settings_restore_confirm),
            dismissText = stringResource(R.string.settings_restore_keep),
            onConfirm = {
                restoring = false
                busy = true
                restoreFailed = false
                scope.launch {
                    restoreFailed = !helpRestore()
                    busy = false
                }
            },
            onDismiss = { restoring = false },
            danger = true,
        )
    }
    if (confirming) {
        val remove: (Boolean) -> Unit = { block ->
            confirming = false
            busy = true
            failed = false
            scope.launch {
                failed = !revokePartner(block)
                busy = false
            }
        }
        NookConfirmDialog(
            title = stringResource(R.string.settings_revoke_title),
            body = stringResource(R.string.settings_revoke_body),
            confirmText = stringResource(R.string.settings_revoke_confirm),
            dismissText = stringResource(R.string.settings_revoke_keep),
            onConfirm = { remove(false) },
            onDismiss = { confirming = false },
            danger = true,
            extraText = stringResource(R.string.settings_revoke_block),
            onExtra = { remove(true) },
        )
    }
}

/** The partner group (ADR-085): who the partner is, then helping a restore, then removing them, as rows. */
@Composable
private fun PartnerGroup(
    partner: PartnerSummary,
    busy: Boolean,
    canHelpRestore: Boolean,
    onRemove: () -> Unit,
    onHelpRestore: () -> Unit,
    restoreDelay: RestoreDelaySetting?,
) {
    NookGroup(
        header = stringResource(R.string.settings_partner_section),
        footer = if (canHelpRestore) stringResource(R.string.settings_restore_help_hint) else null,
    ) {
        NookListRow(
            title = stringResource(
                when (partner) {
                    PartnerSummary.None -> R.string.settings_partner_none
                    PartnerSummary.Unverified -> R.string.settings_partner_unverified
                    PartnerSummary.Verified -> R.string.settings_partner_verified
                },
            ),
            icon = if (partner == PartnerSummary.Verified) NookIcons.Shield else NookIcons.Heart,
            iconTint = if (partner == PartnerSummary.Verified) Nook.colors.success else Nook.colors.textPrimary,
        )
        if (canHelpRestore) {
            NookListRow(
                title = stringResource(R.string.settings_restore_help),
                icon = NookIcons.Replay,
                onClick = if (busy) null else onHelpRestore,
                trailing = { NookChevron() },
            )
            restoreDelay?.let { RestoreDelayRow(it, enabled = !busy) }
        }
        if (partner != PartnerSummary.None) {
            NookListRow(
                title = stringResource(R.string.settings_revoke),
                icon = NookIcons.Delete,
                iconTint = Nook.colors.danger,
                titleColor = Nook.colors.danger,
                onClick = if (busy) null else onRemove,
            )
        }
    }
}

/** Backup and archive (ADR-082): one row that opens its own screen. */
@Composable
private fun ArchiveGroup(onOpen: () -> Unit) {
    NookGroup(
        header = stringResource(R.string.settings_archive_section),
        footer = stringResource(R.string.settings_archive_hint),
    ) {
        NookListRow(
            title = stringResource(R.string.settings_archive_open),
            icon = NookIcons.Download,
            onClick = onOpen,
            trailing = { NookChevron() },
        )
    }
}

@Composable
private fun Problem(text: String) {
    Text(
        text = text,
        style = Nook.type.body,
        color = Nook.colors.textPrimary,
        modifier = Modifier
            .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xs)
            .semantics { liveRegion = LiveRegionMode.Polite },
    )
}

private val PAGE_MAX_WIDTH = 560.dp
