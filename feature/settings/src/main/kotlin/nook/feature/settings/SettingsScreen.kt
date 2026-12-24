package nook.feature.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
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
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import nook.core.designsystem.component.NookConfirmDialog
import nook.core.designsystem.component.NookDangerButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.theme.Nook

/** What the settings screen knows about the partner; supplied by the app, which owns the trust state. */
enum class PartnerSummary { None, Unverified, Verified }

/**
 * Settings, M3 scope: the partner section with "Remove partner" (ADR-045 item 4), confirmed in a danger-styled
 * secure dialog that offers removing with or without blocking (ADR-047 item 7). [revokePartner] takes the block
 * choice and returns true when the partner was removed. [helpRestore] (ADR-072 item 2), offered with a verified
 * partner after a warning: it asks for the device credential and makes a restore code; true when the code is out.
 * [archive] opens Backup and archive (ADR-082).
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
) {
    BackHandler(onBack = onBack)
    var confirming by remember { mutableStateOf(false) }
    var restoring by remember { mutableStateOf(false) }
    var restoreFailed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Nook.colors.background)
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Nook.spacing.lg, vertical = Nook.spacing.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.widthIn(max = PAGE_MAX_WIDTH).fillMaxWidth()) {
            Text(
                text = stringResource(R.string.settings_title),
                style = Nook.type.headline,
                color = Nook.colors.textPrimary,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(Modifier.height(Nook.spacing.lg))
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(Nook.colors.surface, Nook.shapes.card)
                    .padding(Nook.spacing.md),
            ) {
                Text(
                    text = stringResource(R.string.settings_partner_section),
                    style = Nook.type.title,
                    color = Nook.colors.textPrimary,
                    modifier = Modifier.semantics { heading() },
                )
                Spacer(Modifier.height(Nook.spacing.xs))
                Text(
                    text = stringResource(
                        when (partner) {
                            PartnerSummary.None -> R.string.settings_partner_none
                            PartnerSummary.Unverified -> R.string.settings_partner_unverified
                            PartnerSummary.Verified -> R.string.settings_partner_verified
                        },
                    ),
                    style = Nook.type.body,
                    color = Nook.colors.textSecondary,
                )
                if (partner != PartnerSummary.None) {
                    Spacer(Modifier.height(Nook.spacing.md))
                    NookDangerButton(
                        text = stringResource(R.string.settings_revoke),
                        onClick = { confirming = true },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (partner == PartnerSummary.Verified && helpRestore != null) {
                    Spacer(Modifier.height(Nook.spacing.md))
                    Text(
                        text = stringResource(R.string.settings_restore_help_hint),
                        style = Nook.type.body,
                        color = Nook.colors.textSecondary,
                    )
                    Spacer(Modifier.height(Nook.spacing.xs))
                    NookQuietButton(
                        text = stringResource(R.string.settings_restore_help),
                        onClick = { restoring = true },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (restoreFailed) {
                    Spacer(Modifier.height(Nook.spacing.sm))
                    Text(
                        text = stringResource(R.string.settings_restore_failed),
                        style = Nook.type.body,
                        color = Nook.colors.textPrimary,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                if (failed) {
                    Spacer(Modifier.height(Nook.spacing.sm))
                    Text(
                        text = stringResource(R.string.settings_revoke_failed),
                        style = Nook.type.body,
                        color = Nook.colors.textPrimary,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
            if (archive != null) {
                Spacer(Modifier.height(Nook.spacing.md))
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(Nook.colors.surface, Nook.shapes.card)
                        .padding(Nook.spacing.md),
                ) {
                    Text(
                        text = stringResource(R.string.settings_archive_section),
                        style = Nook.type.title,
                        color = Nook.colors.textPrimary,
                        modifier = Modifier.semantics { heading() },
                    )
                    Spacer(Modifier.height(Nook.spacing.xs))
                    Text(
                        text = stringResource(R.string.settings_archive_hint),
                        style = Nook.type.body,
                        color = Nook.colors.textSecondary,
                    )
                    Spacer(Modifier.height(Nook.spacing.sm))
                    NookQuietButton(
                        text = stringResource(R.string.settings_archive_open),
                        onClick = archive,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            Spacer(Modifier.height(Nook.spacing.md))
            PrivacySection(privacy)
            Spacer(Modifier.height(Nook.spacing.md))
            UpdatesSection(updates)
            Spacer(Modifier.height(Nook.spacing.md))
            // TURN relay, relay-only mode and diagnostics; owned by feature:call and passed in by the app (ADR-061).
            connection()
            Spacer(Modifier.height(Nook.spacing.xl))
            NookQuietButton(text = stringResource(R.string.settings_back), onClick = onBack)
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

private val PAGE_MAX_WIDTH = 480.dp
