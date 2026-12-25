package nook.feature.vault

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import nook.core.designsystem.component.CoverAndLockInWindow
import nook.core.designsystem.component.HoldToReveal
import nook.core.designsystem.component.NookConfirmDialog
import nook.core.designsystem.component.NookDialog
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.secure.ProtectFromCapture
import nook.core.designsystem.theme.Nook
import nook.core.media.VaultEntry
import nook.core.media.VaultImage
import nook.core.media.VaultKind
import nook.core.media.VaultPlayer
import nook.core.media.VaultRef
import nook.core.media.reauthenticate
import java.io.FileNotFoundException

/**
 * "Make sticker" from a vault photo or GIF (FR-STK-2), supplied by the app: features never import features. It gets
 * the item, whether it is a GIF, and whether it must be sensitive (its sender protected it), and closes itself.
 */
typealias MakeSticker = @Composable (ref: VaultRef, gif: Boolean, sensitive: Boolean, onClose: () -> Unit) -> Unit

/**
 * One vault item, full screen, the plaintext only in memory (FR-MEDIA-4). A sender-protected item keeps the window
 * secure while open (ADR-059). Delete crypto-shreds it; export needs the switch, a warning and re-authentication.
 */
@Composable
internal fun VaultViewer(entry: VaultEntry, viewModel: VaultViewModel, makeSticker: MakeSticker?, onClose: () -> Unit) {
    var confirmDelete by remember { mutableStateOf(false) }
    var making by remember { mutableStateOf(false) }
    NookDialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.Inherit),
    ) {
        if (entry.captureProtected) ProtectFromCapture()
        Column(
            Modifier
                .fillMaxSize()
                .background(Nook.colors.background)
                .safeDrawingPadding()
                .padding(Nook.spacing.sm),
            verticalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    entry.displayName.ifEmpty { stringResource(kindLabel(entry.kind)) },
                    style = Nook.type.caption,
                    color = Nook.colors.textSecondary,
                    modifier = Modifier.weight(1f),
                )
                NookQuietButton(text = stringResource(R.string.vault_close), onClick = onClose)
            }
            if (entry.captureProtected && (entry.kind == VaultKind.Photos || entry.kind == VaultKind.Videos)) {
                // FR-MEDIA-12 (ADR-101): a photo or video its sender protected shows only while held; letting go
                // closes the viewer.
                HoldToReveal(
                    onClosed = onClose,
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    coverColor = Nook.colors.textPrimary,
                ) { revealed -> Content(entry, viewModel, revealed) }
            } else {
                Content(entry, viewModel, Modifier.fillMaxWidth().weight(1f))
            }
            if (entry.exported) {
                Text(stringResource(R.string.vault_exported), style = Nook.type.caption, color = Nook.colors.warning)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
                ExportButton(entry, viewModel)
                // Protected or disappearing items never become stickers: a sticker would outlive the sender's
                // protection and timer (security review M6A H1, M3; ADR-070).
                val keepable = !entry.captureProtected && !entry.disappears
                if (makeSticker != null && entry.kind == VaultKind.Photos && keepable) {
                    NookQuietButton(text = stringResource(R.string.vault_make_sticker), onClick = { making = true })
                }
                NookQuietButton(text = stringResource(R.string.vault_delete), onClick = { confirmDelete = true })
            }
        }
        if (making && makeSticker != null) {
            makeSticker(entry.ref, entry.mediaType == GIF_TYPE, false) { making = false }
        }
        if (confirmDelete) {
            NookConfirmDialog(
                title = stringResource(R.string.vault_delete_one_title),
                body = stringResource(R.string.vault_delete_body),
                confirmText = stringResource(R.string.vault_delete),
                dismissText = stringResource(R.string.vault_cancel),
                onConfirm = {
                    confirmDelete = false
                    viewModel.delete(entry)
                    onClose()
                },
                onDismiss = { confirmDelete = false },
                danger = true,
            )
        }
        // A dialog is a window of its own: the tab must be here to be reachable (FR-MEDIA-16, security M5).
        CoverAndLockInWindow()
    }
}

private const val GIF_TYPE = "image/gif"

@Composable
private fun Content(entry: VaultEntry, viewModel: VaultViewModel, modifier: Modifier) {
    val failed = stringResource(R.string.vault_open_failed)
    when (entry.kind) {
        VaultKind.Photos -> VaultImage(viewModel.media, entry.ref, failed, modifier, zoomable = true)
        VaultKind.Videos, VaultKind.Voice -> VaultPlayer(
            media = viewModel.media,
            ref = entry.ref,
            video = entry.kind == VaultKind.Videos,
            playText = stringResource(R.string.vault_play),
            pauseText = stringResource(R.string.vault_pause),
            failedText = failed,
            modifier = modifier,
        )
        VaultKind.Files -> Text(
            stringResource(R.string.vault_file_note),
            style = Nook.type.body,
            color = Nook.colors.textPrimary,
            modifier = modifier,
        )
    }
}

/**
 * Export (FR-MEDIA-17): off until the person allows it in the vault options; then a plain warning, the device
 * authentication, and the system's "save as" screen. Nothing is written before all three.
 */
@Composable
private fun ExportButton(entry: VaultEntry, viewModel: VaultViewModel) {
    val allowed by viewModel.exportAllowed.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var warn by remember { mutableStateOf(false) }
    var done by remember { mutableStateOf<Boolean?>(null) }
    val promptTitle = stringResource(R.string.vault_reauth_export)
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(entry.mediaType)) { uri ->
        if (uri != null) {
            scope.launch {
                done = viewModel.export(
                    entry,
                    open = { context.contentResolver.openOutputStream(uri, "wt") },
                    onFailed = { deleteQuietly(context, uri) },
                )
            }
        }
    }
    NookQuietButton(text = stringResource(R.string.vault_export), onClick = { warn = true })
    done?.let {
        Text(
            stringResource(if (it) R.string.vault_export_done else R.string.vault_export_failed),
            style = Nook.type.caption,
            color = if (it) Nook.colors.textSecondary else Nook.colors.danger,
        )
    }
    if (warn) {
        NookConfirmDialog(
            title = stringResource(if (allowed) R.string.vault_export_title else R.string.vault_export_off_title),
            body = stringResource(if (allowed) R.string.vault_export_warning else R.string.vault_export_off_body),
            confirmText = stringResource(if (allowed) R.string.vault_export_continue else R.string.vault_close),
            dismissText = stringResource(R.string.vault_cancel),
            onConfirm = {
                warn = false
                if (allowed) {
                    scope.launch { if (reauthenticate(context, promptTitle)) create.launch(exportName(entry)) }
                }
            },
            onDismiss = { warn = false },
            danger = allowed,
        )
    }
}

/** A neutral name: the item's own name if it had one, never the partner's name or a date. */
private fun exportName(entry: VaultEntry): String = entry.displayName.ifEmpty {
    when (entry.kind) {
        VaultKind.Photos -> "photo"
        VaultKind.Videos -> "video"
        VaultKind.Voice -> "voice"
        VaultKind.Files -> "file"
    }
}

/** Removes a document the export created but could not fill, so no half file is left in shared storage. */
internal fun deleteQuietly(context: Context, uri: Uri) {
    try {
        DocumentsContract.deleteDocument(context.contentResolver, uri)
    } catch (_: FileNotFoundException) {
        // Already gone.
    } catch (_: SecurityException) {
        // The provider does not let this app delete it; the person sees that export failed.
    } catch (_: UnsupportedOperationException) {
        // The provider cannot delete documents.
    } catch (_: IllegalArgumentException) {
        // Not a document URI.
    }
}
