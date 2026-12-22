package nook.core.designsystem.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import nook.core.designsystem.theme.Nook

/**
 * A confirmation dialog whose own window inherits the activity window's secure flag (FR-SEC-2 as revised by
 * ADR-059: dialogs create separate windows, which the activity's flag does not cover). [danger] styles the confirm
 * action for irreversible steps such as revoking a partner.
 */
@Composable
fun NookConfirmDialog(
    title: String,
    body: String,
    confirmText: String,
    dismissText: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    danger: Boolean = false,
    extraText: String? = null,
    onExtra: () -> Unit = {},
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.Inherit),
        containerColor = Nook.colors.surfaceRaised,
        title = { Text(text = title, style = Nook.type.title, color = Nook.colors.textPrimary) },
        text = { Text(text = body, style = Nook.type.body, color = Nook.colors.textPrimary) },
        confirmButton = {
            Column(verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
                if (danger) {
                    NookDangerButton(text = confirmText, onClick = onConfirm, modifier = Modifier.fillMaxWidth())
                } else {
                    NookPrimaryButton(text = confirmText, onClick = onConfirm, modifier = Modifier.fillMaxWidth())
                }
                // A second, stronger action (for example "Remove and block"), always danger-styled.
                extraText?.let { NookDangerButton(text = it, onClick = onExtra, modifier = Modifier.fillMaxWidth()) }
            }
        },
        dismissButton = { NookQuietButton(text = dismissText, onClick = onDismiss) },
    )
}
