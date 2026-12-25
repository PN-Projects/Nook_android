package nook.feature.stickers

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import nook.core.designsystem.component.NookDialog
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.theme.Nook
import nook.core.media.VaultRef
import nook.core.stickers.StickerHash

/**
 * The tray with everything it opens: Create (source choice, then the editor), Packs (the manager) and Add to a
 * pack. The app hands this to chat as a slot, so chat never imports this module (ARCHITECTURE.md section 3).
 */
@Composable
fun StickerTrayHost(onSend: (StickerHash) -> Unit, onClose: () -> Unit) {
    var choosing by remember { mutableStateOf(false) }
    var request by remember { mutableStateOf<EditorRequest?>(null) }
    var managing by remember { mutableStateOf(false) }
    var filing by remember { mutableStateOf<StickerHash?>(null) }
    StickerTray(
        viewModel = hiltViewModel(),
        onSend = onSend,
        onCreate = { choosing = true },
        onManage = { managing = true },
        onSaveToPack = { filing = it },
        onClose = onClose,
    )
    if (choosing) {
        CreateChooser(onPick = {
            choosing = false
            request = it
        }, onClose = { choosing = false })
    }
    request?.let { started ->
        StickerEditor(
            viewModel = hiltViewModel(),
            request = started,
            onSaved = { hash, send, file ->
                request = null
                if (send) onSend(hash)
                if (file) filing = hash
            },
            onClose = { request = null },
        )
    }
    filing?.let { hash -> PackPicker(hiltViewModel(), hash) { filing = null } }
    if (managing) {
        NookDialog(
            onDismissRequest = { managing = false },
            properties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn),
        ) {
            PackManager(hiltViewModel(), onBack = { managing = false })
        }
    }
}

/**
 * "Make sticker" from a photo or GIF already in the vault (FR-STK-2), then Send, Save to pack, or both. Without
 * [onSend] (from the vault screen, which has no conversation) the editor offers Save to pack only.
 */
@Composable
fun StickerMakeHost(
    ref: VaultRef,
    gif: Boolean,
    sensitive: Boolean,
    onSend: ((StickerHash) -> Unit)?,
    onClose: () -> Unit,
) {
    val request = remember(ref) { EditorRequest.FromVault(ref, gif, sensitive) }
    var filing by remember { mutableStateOf<StickerHash?>(null) }
    var editing by remember { mutableStateOf(true) }
    if (editing) {
        StickerEditor(
            viewModel = hiltViewModel(),
            request = request,
            onSaved = { hash, send, file ->
                editing = false
                if (send) onSend?.invoke(hash)
                if (file) filing = hash else onClose()
            },
            onClose = onClose,
            canSend = onSend != null,
        )
    }
    filing?.let { hash ->
        PackPicker(hiltViewModel(), hash) {
            filing = null
            onClose()
        }
    }
}

/** Save to pack for a received sticker (FR-STK-7). */
@Composable
fun SaveToPackHost(hash: StickerHash, onDone: () -> Unit) {
    PackPicker(hiltViewModel(), hash, onDone)
}

/** Where a new sticker starts: a photo or GIF (imported and stripped first), words, or a drawing. */
@Composable
private fun CreateChooser(onPick: (EditorRequest) -> Unit, onClose: () -> Unit) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) onPick(EditorRequest.FromPicker(uri)) else onClose()
    }
    NookDialog(
        onDismissRequest = onClose,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.Inherit),
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(
                Modifier.fillMaxWidth().background(
                    Nook.colors.surfaceRaised,
                    Nook.shapes.card
                ).padding(Nook.spacing.md),
                verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
            ) {
                Text(stringResource(R.string.stickers_editor), style = Nook.type.title, color = Nook.colors.textPrimary)
                NookQuietButton(stringResource(R.string.stickers_from_photo), {
                    picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                })
                NookQuietButton(stringResource(R.string.stickers_from_words), { onPick(EditorRequest.Words) })
                NookQuietButton(stringResource(R.string.stickers_from_drawing), { onPick(EditorRequest.Drawing) })
                NookQuietButton(stringResource(R.string.stickers_cancel), onClose)
            }
        }
    }
}
