package nook.feature.intimacy.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import nook.core.designsystem.component.NookConfirmDialog
import nook.core.designsystem.component.NookDialog
import nook.core.designsystem.component.NookGroup
import nook.core.designsystem.component.NookIcon
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.component.NookSwitchRow
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.secure.ProtectFromCapture
import nook.core.designsystem.theme.Nook
import nook.core.media.reauthenticate
import nook.feature.intimacy.R
import nook.feature.intimacy.SpaceState

/**
 * The small heart tile in Our space (ADR-109 item 9): "Just us" while the mode is on, nothing while it is off, and a
 * neutral invitation card while it is off and the partner invited this person. Dismissing the card sends nothing; it
 * stays hidden until Nook next starts. Nothing inside the section is ever shown here.
 */
@Composable
fun JustUsTile(onOpen: () -> Unit, onOpenSettings: () -> Unit, viewModel: JustUsViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var dismissed by rememberSaveable { mutableStateOf(false) }
    when (val current = state) {
        is SpaceState.Off -> if (current.invited && !dismissed) {
            InvitationCard(onOpenSettings = onOpenSettings, onDismiss = { dismissed = true })
        }
        else -> TileRow(onOpen)
    }
}

@Composable
private fun TileRow(onOpen: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(Nook.shapes.card)
            .background(Nook.colors.surface)
            .clickable(role = Role.Button, onClick = onOpen)
            .sizeIn(minHeight = TILE_HEIGHT)
            .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.md),
    ) {
        NookIcon(NookIcons.Heart, tint = Nook.colors.us)
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.justus_title), style = Nook.type.body, color = Nook.colors.textPrimary)
            Caption(stringResource(R.string.justus_tile_hint))
        }
        NookIcon(NookIcons.Lock, tint = Nook.colors.textSecondary)
    }
}

@Composable
private fun InvitationCard(onOpenSettings: () -> Unit, onDismiss: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(Nook.shapes.card)
            .background(Nook.colors.surface)
            .padding(Nook.spacing.md),
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
        ) {
            NookIcon(NookIcons.Heart, tint = Nook.colors.us)
            Text(stringResource(R.string.justus_tile_invited), style = Nook.type.body, color = Nook.colors.textPrimary)
        }
        Caption(stringResource(R.string.justus_tile_invited_hint))
        Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
            NookQuietButton(stringResource(R.string.justus_tile_dismiss), onDismiss)
            NookPrimaryButton(stringResource(R.string.justus_tile_settings), onOpenSettings)
        }
    }
}

/**
 * Settings, Privacy, "Just us" (INTIMACY_MODE.md section 2). Turning it on shows the plain explanation and the adult
 * confirmation, then a fresh credential prompt; turning it off asks before destroying everything. The dialogs hold
 * the secure flag while they show.
 */
@Composable
fun JustUsSettingsSection(viewModel: JustUsViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val problem by viewModel.problem.collectAsStateWithLifecycle()
    var enabling by remember { mutableStateOf(false) }
    var disabling by remember { mutableStateOf(false) }
    // The section's scope, not the dialog's: the prompt outlives the dialog it was started from.
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val prompt = stringResource(R.string.justus_enable_prompt)
    val on = state !is SpaceState.Off
    val supporting = when {
        on -> stringResource(R.string.justus_settings_on)
        (state as? SpaceState.Off)?.invited == true -> stringResource(R.string.justus_settings_invited)
        else -> stringResource(R.string.justus_settings_off)
    }
    NookGroup(
        header = stringResource(R.string.justus_settings_title),
        footer = stringResource(R.string.justus_settings_footer),
    ) {
        NookSwitchRow(
            title = stringResource(R.string.justus_settings_title),
            checked = on,
            onCheckedChange = { wanted -> if (wanted) enabling = true else disabling = true },
            supporting = supporting,
            icon = NookIcons.Heart,
            enabled = !busy,
        )
    }
    // A failed turn on or off is never silent (security review): the calm problem line shows under the switch.
    if (problem != null) Problem(problem)
    if (enabling) {
        EnableDialog(
            onConfirm = {
                enabling = false
                // A fresh credential every time, never a recent unlock (INTIMACY_MODE.md section 2).
                scope.launch { if (reauthenticate(context, prompt)) viewModel.enable() }
            },
            onClose = { enabling = false },
        )
    }
    if (disabling) {
        NookConfirmDialog(
            title = stringResource(R.string.justus_disable_title),
            body = stringResource(R.string.justus_disable_body),
            confirmText = stringResource(R.string.justus_disable_confirm),
            dismissText = stringResource(R.string.justus_disable_cancel),
            onConfirm = {
                disabling = false
                viewModel.disable()
            },
            onDismiss = { disabling = false },
            danger = true,
        )
    }
}

@Composable
private fun EnableDialog(onConfirm: () -> Unit, onClose: () -> Unit) {
    var adults by remember { mutableStateOf(false) }
    NookDialog(onDismissRequest = onClose) {
        ProtectFromCapture()
        Column(
            Modifier
                .clip(Nook.shapes.card)
                .background(Nook.colors.surfaceRaised)
                .padding(Nook.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
        ) {
            Text(stringResource(R.string.justus_enable_title), style = Nook.type.title, color = Nook.colors.textPrimary)
            Text(stringResource(R.string.justus_enable_body), style = Nook.type.body, color = Nook.colors.textSecondary)
            Row(
                Modifier
                    .fillMaxWidth()
                    .sizeIn(minHeight = Nook.spacing.minTouchTarget)
                    .toggleable(value = adults, role = Role.Checkbox, onValueChange = { adults = it }),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
            ) {
                Checkbox(checked = adults, onCheckedChange = null)
                Text(
                    stringResource(R.string.justus_enable_adult),
                    style = Nook.type.body,
                    color = Nook.colors.textPrimary,
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs, Alignment.End)) {
                NookQuietButton(stringResource(R.string.justus_enable_cancel), onClose)
                NookPrimaryButton(stringResource(R.string.justus_enable_confirm), onClick = onConfirm, enabled = adults)
            }
        }
    }
}

@Composable
private fun Caption(text: String) {
    Text(text, style = Nook.type.caption, color = Nook.colors.textSecondary)
}

private val TILE_HEIGHT = 64.dp
