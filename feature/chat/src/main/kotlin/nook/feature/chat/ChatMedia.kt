package nook.feature.chat

import android.Manifest
import android.content.Context
import android.content.IntentSender
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import nook.core.common.error.ErrorCode
import nook.core.designsystem.component.CoverAndLockInWindow
import nook.core.designsystem.component.NookConfirmDialog
import nook.core.designsystem.component.NookIconButton
import nook.core.designsystem.component.NookMessageField
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.secure.ProtectFromCapture
import nook.core.designsystem.theme.Nook
import nook.core.media.BlurredPreview
import nook.core.media.CameraTexts
import nook.core.media.ImportedMedia
import nook.core.media.InAppCamera
import nook.core.media.VaultImage
import nook.core.media.VaultPlayer
import nook.core.media.VaultRef
import nook.core.media.VoiceRecorder
import nook.core.protocol.chat.AttachmentKind
import nook.core.protocol.chat.ChatCodec
import nook.core.protocol.transfer.AbortReason
import nook.core.storage.db.AttachmentSource
import nook.core.storage.db.ChatRow
import nook.core.storage.db.MessageKind
import nook.core.storage.db.TransferState
import java.io.File
import java.io.FileNotFoundException
import kotlin.math.roundToInt

/** The media choices that live on this phone (FR-MEDIA-6) and the chat's disappearing timer. */
data class MediaSettings(
    val autoAccept: Boolean = false,
    val paused: Boolean = false,
    val disappearSeconds: Int = 0,
    /** The section 6 notice was shown; until then the first send waits for it (INTIMATE_MEDIA_PROTECTION.md). */
    val introSeen: Boolean = true,
    /** The gallery warning was shown (FR-MEDIA-9). */
    val galleryNoticeSeen: Boolean = true,
)

/** What a message's attachment row says, for the bubble. Never prints content or names. */
// A flat view model: one value per thing the bubble shows.
@Suppress("LongParameterList")
class AttachmentView(
    val kind: MessageKind,
    /** Null once the row is gone: consumed, shredded or deleted from the vault. */
    val state: TransferState?,
    val size: Long,
    val done: Long,
    thumbnail: ByteArray?,
    val accepted: Boolean,
    val failure: Int?,
    val name: String?,
    val ref: VaultRef?,
    val viewOnce: Boolean,
    val consumed: Boolean,
    /** The offer's media type, for "Make sticker" (a GIF becomes an animated sticker). */
    val mediaType: String? = null,
    /** Restored from the partner's phone, fetched only when the person chooses (ADR-073 item 4). */
    val restored: Boolean = false,
) {
    val thumbnail: ByteArray? = thumbnail?.copyOf()

    override fun toString(): String = "AttachmentView($kind, $state)"

    companion object {
        fun of(row: ChatRow): AttachmentView? {
            val message = row.message
            if (message.kind == MessageKind.Text || message.kind == MessageKind.System) return null
            val file = row.attachmentFile
            val key = row.attachmentKey
            val id = message.attachmentId
            // A consumed view-once item can never be opened again, even while its file still exists.
            val openable = file != null && key != null && id != null && !(message.viewOnce && message.viewOnceConsumed)
            return AttachmentView(
                kind = message.kind,
                state = row.attachmentState,
                size = row.attachmentSize ?: 0,
                done = row.attachmentDone ?: 0,
                thumbnail = row.attachmentThumbnail,
                accepted = row.attachmentAccepted == true,
                failure = row.attachmentFailure,
                name = row.attachmentName,
                ref = if (openable) VaultRef(checkNotNull(id), checkNotNull(file), checkNotNull(key)) else null,
                viewOnce = message.viewOnce,
                consumed = message.viewOnceConsumed,
                mediaType = row.attachmentType,
                restored = row.attachmentSource == AttachmentSource.Restored,
            )
        }
    }
}

/** The attachment part of a bubble: what it is, how far it got, and what can be done with it. */
@Composable
internal fun AttachmentContent(
    item: ChatItem,
    attachment: AttachmentView,
    viewModel: ChatMediaViewModel,
    onOpen: () -> Unit
) {
    val settings by viewModel.mediaSettings.collectAsStateWithLifecycle()
    val label = kindLabel(attachment)
    Column(verticalArrangement = Arrangement.spacedBy(Nook.spacing.xxs)) {
        val state = attachment.state
        // Fetched from the partner's phone: an offer, or a restored item of either side.
        val fetched = !item.mine || attachment.restored
        when {
            state == null -> Caption(
                stringResource(
                    if (attachment.consumed || attachment.viewOnce) R.string.media_opened else R.string.media_gone
                ),
            )
            state == TransferState.Failed -> Caption(stringResource(failureText(attachment, item.mine)))
            fetched && state != TransferState.Complete && !attachment.accepted -> Offer(
                item,
                attachment,
                label,
                settings,
                viewModel
            )
            state != TransferState.Complete && (fetched || state == TransferState.Transferring) -> Progress(
                item,
                attachment,
                viewModel
            )
            else -> Openable(attachment, label, onOpen)
        }
        if (attachment.viewOnce && state != null) Caption(stringResource(R.string.media_view_once))
    }
}

@Composable
private fun Offer(
    item: ChatItem,
    attachment: AttachmentView,
    label: String,
    settings: MediaSettings,
    viewModel: ChatMediaViewModel,
) {
    BlurredPreview(attachment.thumbnail, label, Modifier.size(PREVIEW))
    if (attachment.failure == ErrorCode.STORAGE_FULL.stableId) Caption(stringResource(R.string.media_no_space))
    if (settings.paused) Caption(stringResource(R.string.media_paused_note))
    if (attachment.restored) Caption(stringResource(R.string.media_restore_note))
    Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        val take = if (attachment.restored) R.string.media_restore else R.string.media_download
        val skip = if (attachment.restored) R.string.media_restore_skip else R.string.media_decline
        NookPrimaryButton(text = stringResource(take), onClick = { viewModel.accept(item.id) })
        NookQuietButton(text = stringResource(skip), onClick = { viewModel.decline(item.id) })
    }
}

@Composable
private fun Progress(item: ChatItem, attachment: AttachmentView, viewModel: ChatMediaViewModel) {
    val fraction = if (attachment.size > 0) (attachment.done.toFloat() / attachment.size).coerceIn(0f, 1f) else 0f
    val percent = (fraction * PERCENT).toInt()
    val sending = item.mine && !attachment.restored
    Caption(stringResource(if (sending) R.string.media_sending else R.string.media_receiving, percent))
    LinearProgressIndicator(progress = { fraction }, color = Nook.colors.us, modifier = Modifier.fillMaxWidth())
    if (sending) {
        NookQuietButton(text = stringResource(R.string.media_cancel), onClick = { viewModel.cancelSending(item.id) })
    }
}

@Composable
private fun Openable(attachment: AttachmentView, label: String, onOpen: () -> Unit) {
    val tapLabel = stringResource(R.string.media_tap_to_view)
    // Always blurred until tapped (FR-MEDIA-3), even the sender's own copy.
    BlurredPreview(
        attachment.thumbnail,
        "$label · $tapLabel",
        Modifier
            .size(PREVIEW)
            .clickable(enabled = attachment.ref != null, role = Role.Button, onClick = onOpen),
    )
}

@Composable
private fun kindLabel(attachment: AttachmentView): String {
    val kind = when (attachment.kind) {
        MessageKind.Photo -> stringResource(R.string.media_photo)
        MessageKind.Video -> stringResource(R.string.media_video)
        MessageKind.VoiceNote -> stringResource(R.string.media_voice)
        else -> attachment.name ?: stringResource(R.string.media_file)
    }
    return "$kind · ${size(attachment.size)}"
}

private fun failureText(attachment: AttachmentView, mine: Boolean): Int =
    if (attachment.restored) restoreFailureText(attachment.failure) else failureText(attachment.failure, mine)

/** A restored item that did not come: the partner's phone no longer holds it, or stopped sharing it (ADR-073). */
private fun restoreFailureText(failure: Int?): Int = when (failure) {
    ErrorCode.MEDIA_FILE_UNAVAILABLE.stableId -> R.string.media_restore_unavailable
    TransferEngine.abortCode(AbortReason.Declined) -> R.string.media_restore_skipped
    else -> R.string.media_restore_failed
}

private fun failureText(failure: Int?, mine: Boolean): Int = when (failure) {
    TransferEngine.abortCode(
        AbortReason.Declined
    ) -> if (mine) R.string.media_declined_by_partner else R.string.media_declined
    TransferEngine.abortCode(AbortReason.Cancelled) -> R.string.media_cancelled
    else -> if (mine) R.string.media_send_failed else R.string.media_receive_failed
}

private fun size(bytes: Long): String = when {
    bytes >= MIB -> "%.1f MB".format(bytes / MIB.toDouble())
    bytes >= KIB -> "${bytes / KIB} KB"
    else -> "$bytes B"
}

@Composable
private fun Caption(text: String) {
    Text(text, style = Nook.type.caption, color = Nook.colors.textSecondary)
}

/**
 * The viewer: full screen, the plaintext only in memory. A protected or view-once item keeps the window secure while
 * it is open (ADR-059). A partner's view-once item was consumed as it opened; its file is crypto-shredded when the
 * viewer goes, however it goes (closed, locked, the screen left), so it can never be seen twice (FR-MEDIA-7).
 */
@Composable
internal fun MediaViewer(item: ChatItem, viewModel: ChatMediaViewModel, onClose: () -> Unit) {
    val attachment = item.attachment ?: return
    val ref = attachment.ref ?: return
    val consumeOnClose = item.viewOnceHere
    DisposableEffect(item.id) {
        onDispose { if (consumeOnClose) viewModel.shredViewOnce(item.id) }
    }
    val close = onClose
    // Swipe down to close, as photo viewers do (ADR-085): the picture follows the finger and the backdrop fades;
    // let go past [DISMISS_DRAG] and it closes through the same path as Close (so view-once still shreds).
    val drag = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val dismissAt = with(LocalDensity.current) { DISMISS_DRAG.toPx() }
    Dialog(
        onDismissRequest = close,
        properties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.Inherit),
    ) {
        if (item.captureProtected || attachment.viewOnce) ProtectFromCapture()
        val fade = (1f - drag.value / (dismissAt * BACKDROP_FADE_SPAN)).coerceIn(MIN_BACKDROP, 1f)
        Column(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = fade))
                .safeDrawingPadding()
                .padding(Nook.spacing.sm),
            verticalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                NookIconButton(NookIcons.Close, stringResource(R.string.media_close), onClick = close)
                Text(
                    stringResource(if (consumeOnClose) R.string.media_view_once_closing else R.string.media_viewer),
                    style = Nook.type.caption,
                    color = Nook.colors.onMedia,
                    modifier = Modifier.weight(1f),
                )
            }
            val failed = stringResource(R.string.media_open_failed)
            val content = Modifier
                .fillMaxWidth()
                .weight(1f)
                .offset { IntOffset(0, drag.value.roundToInt()) }
                .pointerInput(Unit) {
                    detectVerticalDragGestures(
                        onDragEnd = { if (drag.value > dismissAt) close() else scope.launch { drag.animateTo(0f) } },
                        onDragCancel = { scope.launch { drag.animateTo(0f) } },
                    ) { change, dy ->
                        val next = (drag.value + dy).coerceAtLeast(0f)
                        if (next != drag.value) {
                            change.consume()
                            scope.launch { drag.snapTo(next) }
                        }
                    }
                }
            when (attachment.kind) {
                MessageKind.Photo -> VaultImage(viewModel.media, ref, failed, content, zoomable = true)
                MessageKind.Video, MessageKind.VoiceNote -> VaultPlayer(
                    media = viewModel.media,
                    ref = ref,
                    video = attachment.kind == MessageKind.Video,
                    playText = stringResource(R.string.media_play),
                    pauseText = stringResource(R.string.media_pause),
                    failedText = failed,
                    modifier = content,
                )
                else -> Text(
                    stringResource(R.string.media_file_in_vault),
                    style = Nook.type.body,
                    color = Nook.colors.onMedia,
                )
            }
            item.body?.let { Text(it, style = Nook.type.body, color = Nook.colors.onMedia) }
        }
        // A dialog is a window of its own: the tab must be here to be reachable (FR-MEDIA-16, security M5).
        CoverAndLockInWindow()
    }
}

/** What the attach button offers: the photo picker, the in-app camera, a voice note, a document. */
@Composable
internal fun AttachButton(viewModel: ChatMediaViewModel, onCamera: () -> Unit, onVoice: () -> Unit) {
    val settings by viewModel.mediaSettings.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf(false) }
    var galleryNotice by remember { mutableStateOf(false) }
    // The system photo picker: no storage permission, only what the person picks (FR-MEDIA-9).
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri?.let { viewModel.import(it, asFile = false) }
    }
    val documents = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { viewModel.import(it, asFile = true) }
    }
    Box {
        NookIconButton(NookIcons.Attach, stringResource(R.string.media_attach), onClick = { open = true })
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            MenuItem(R.string.media_pick) {
                open = false
                if (settings.galleryNoticeSeen) {
                    picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                } else {
                    galleryNotice = true
                }
            }
            MenuItem(R.string.media_camera) {
                open = false
                onCamera()
            }
            MenuItem(R.string.media_record_voice) {
                open = false
                onVoice()
            }
            MenuItem(R.string.media_document) {
                open = false
                documents.launch(arrayOf("*/*"))
            }
        }
    }
    if (galleryNotice) {
        // FR-MEDIA-9, once: a gallery photo may already be in cloud backup; Nook's own camera never leaves a copy.
        NookConfirmDialog(
            title = stringResource(R.string.media_gallery_title),
            body = stringResource(R.string.media_gallery_body),
            confirmText = stringResource(R.string.media_gallery_continue),
            dismissText = stringResource(R.string.chat_cancel),
            onConfirm = {
                galleryNotice = false
                viewModel.markGalleryNoticeSeen()
                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
            },
            onDismiss = { galleryNotice = false },
            extraText = stringResource(R.string.media_gallery_camera),
            onExtra = {
                galleryNotice = false
                viewModel.markGalleryNoticeSeen()
                onCamera()
            },
        )
    }
}

/**
 * After an item from the gallery or files is sent: offer to delete the original there (FR-MEDIA-9). The system asks
 * the person to confirm; where the system cannot delete it (the photo picker may hand out copies), the dialog says
 * to delete it in the gallery app instead of pretending.
 */
@Composable
internal fun DeleteOriginalOffer(uri: Uri, viewModel: ChatMediaViewModel) {
    val context = LocalContext.current
    var manual by remember(uri) { mutableStateOf(false) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        viewModel.dismissDeleteOffer()
    }
    if (manual) {
        NookConfirmDialog(
            title = stringResource(R.string.media_delete_original_manual_title),
            body = stringResource(R.string.media_delete_original_manual_body),
            confirmText = stringResource(R.string.media_close),
            dismissText = stringResource(R.string.chat_cancel),
            onConfirm = viewModel::dismissDeleteOffer,
            onDismiss = viewModel::dismissDeleteOffer,
        )
        return
    }
    NookConfirmDialog(
        title = stringResource(R.string.media_delete_original_title),
        body = stringResource(R.string.media_delete_original_body),
        confirmText = stringResource(R.string.media_delete_original),
        dismissText = stringResource(R.string.media_keep_original),
        onConfirm = {
            when (deleteOriginal(context, uri) { request.launch(IntentSenderRequest.Builder(it).build()) }) {
                DeleteRoute.SystemAsks -> Unit
                DeleteRoute.Deleted -> viewModel.dismissDeleteOffer()
                DeleteRoute.Manual -> manual = true
            }
        },
        onDismiss = viewModel::dismissDeleteOffer,
    )
}

private enum class DeleteRoute { SystemAsks, Deleted, Manual }

/** The system's own delete confirmation for media items (API 30+), else a document delete, else by hand. */
private fun deleteOriginal(context: Context, uri: Uri, ask: (IntentSender) -> Unit): DeleteRoute {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && uri.authority == MediaStore.AUTHORITY) {
        try {
            ask(MediaStore.createDeleteRequest(context.contentResolver, listOf(uri)).intentSender)
            return DeleteRoute.SystemAsks
        } catch (_: IllegalArgumentException) {
            // A photo picker address is not a media store item: fall through.
        } catch (_: SecurityException) {
            // Not allowed for this address: fall through.
        }
    }
    if (DocumentsContract.isDocumentUri(context, uri)) {
        try {
            if (DocumentsContract.deleteDocument(context.contentResolver, uri)) return DeleteRoute.Deleted
        } catch (_: FileNotFoundException) {
            return DeleteRoute.Deleted
        } catch (_: SecurityException) {
            // The provider refuses: by hand.
        } catch (_: UnsupportedOperationException) {
            // The provider cannot delete: by hand.
        } catch (_: IllegalArgumentException) {
            // Not a deletable document: by hand.
        }
    }
    return DeleteRoute.Manual
}

@Composable
private fun MenuItem(label: Int, onClick: () -> Unit) {
    DropdownMenuItem(text = { Text(stringResource(label), style = Nook.type.body) }, onClick = onClick)
}

/** The in-app camera over the chat, after asking for the camera (and, for sound in videos, the microphone). */
@Composable
internal fun CameraOverlay(viewModel: ChatMediaViewModel, onClose: () -> Unit) {
    val context = LocalContext.current
    var granted by remember {
        mutableStateOf(hasPermission(context, Manifest.permission.CAMERA))
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        granted = result[Manifest.permission.CAMERA] == true
        if (!granted) onClose()
    }
    DisposableEffect(Unit) {
        if (!granted) ask.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
        onDispose { }
    }
    if (!granted) return
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.Inherit),
    ) {
        InAppCamera(
            texts = CameraTexts(
                photo = stringResource(R.string.camera_photo_mode),
                video = stringResource(R.string.camera_video_mode),
                shutter = stringResource(R.string.camera_shutter),
                record = stringResource(R.string.camera_record),
                stop = stringResource(R.string.camera_stop),
                flip = stringResource(R.string.camera_flip),
                close = stringResource(R.string.media_close),
                failed = stringResource(R.string.camera_failed),
            ),
            newVideoFile = { viewModel.newRecording("mp4") },
            onPhoto = { jpeg, rotation ->
                // The import zeroes the bytes when it is done with them, not before (security review M8).
                viewModel.importPhoto(jpeg, rotation)
                onClose()
            },
            onVideo = { file ->
                viewModel.importRecording(file, AttachmentKind.Video)
                onClose()
            },
            onDiscardVideo = viewModel::discardRecording,
            onClose = onClose,
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding(),
        )
        CoverAndLockInWindow()
    }
}

/** Recording a voice note: started on show, sent to the preview on Stop, shredded on Cancel. */
@Composable
internal fun VoiceBar(viewModel: ChatMediaViewModel, onDone: () -> Unit) {
    val context = LocalContext.current
    val recorder = remember { VoiceRecorder(context) }
    var file by remember { mutableStateOf<File?>(null) }
    var granted by remember {
        mutableStateOf(hasPermission(context, Manifest.permission.RECORD_AUDIO))
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        granted = ok
        if (!ok) onDone()
    }
    DisposableEffect(granted) {
        val target = if (granted) viewModel.newRecording("m4a") else null
        if (!granted) {
            ask.launch(Manifest.permission.RECORD_AUDIO)
        } else if (target == null || !recorder.start(target)) {
            onDone()
        } else {
            file = target
        }
        onDispose {
            // Left while recording (locked, the screen gone): the partial plaintext is shredded now (security M7).
            if (recorder.isRecording) {
                recorder.cancel()
                target?.let(viewModel::discardRecording)
            }
        }
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(Nook.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
    ) {
        Text(
            stringResource(R.string.media_recording),
            style = Nook.type.body,
            color = Nook.colors.danger,
            modifier = Modifier.weight(1f)
        )
        NookPrimaryButton(text = stringResource(R.string.camera_stop), onClick = {
            val recorded = file
            val usable = recorder.stop()
            if (recorded != null) {
                // Nothing captured (stopped at once): the empty file is shredded, never offered.
                if (usable) {
                    viewModel.importRecording(recorded, AttachmentKind.VoiceNote)
                } else {
                    viewModel.discardRecording(recorded)
                }
            }
            onDone()
        })
        NookQuietButton(text = stringResource(R.string.chat_cancel), onClick = {
            recorder.cancel()
            // The importer shreds the file whatever happens; a cancelled one is never offered.
            file?.let { viewModel.discardRecording(it) }
            onDone()
        })
    }
}

/**
 * The send preview (FR-MEDIA-5, FR-MEDIA-19, INTIMATE_MEDIA_PROTECTION.md section 6): who it goes to and how, the
 * screenshot protection switch (locked on for view-once), view-once for photos and videos, a caption.
 */
@Composable
internal fun SendPreview(
    item: ImportedMedia,
    partnerName: String,
    replyTo: String?,
    viewModel: ChatMediaViewModel,
    onMakeSticker: ((MakeStickerSource) -> Unit)? = null,
) {
    val settings by viewModel.mediaSettings.collectAsStateWithLifecycle()
    var protect by rememberSaveable { mutableStateOf(false) }
    var viewOnce by rememberSaveable { mutableStateOf(false) }
    val caption = rememberTextFieldState()
    val canViewOnce = item.kind == AttachmentKind.Photo || item.kind == AttachmentKind.Video
    // Full screen, so the window behind never shows around it and the cover hides the whole of it (security
    // re-review L6).
    Dialog(
        onDismissRequest = viewModel::discardDraft,
        properties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.Inherit),
    ) {
        // What is about to be sent is treated as protected while it is on screen.
        ProtectFromCapture()
        Box(
            Modifier
                .fillMaxSize()
                .background(Nook.colors.background)
                .padding(Nook.spacing.md),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                Modifier
                    .background(Nook.colors.surfaceRaised, Nook.shapes.card)
                    .padding(Nook.spacing.md),
                verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
            ) {
                val title = item.displayName.ifEmpty { stringResource(R.string.media_ready) }
                BlurredPreview(item.thumbnail, title, Modifier.size(PREVIEW))
                val verified = if (partnerName.isEmpty()) {
                    stringResource(R.string.media_verified_plain)
                } else {
                    stringResource(R.string.media_verified, partnerName)
                }
                Text(
                    verified,
                    style = Nook.type.body,
                    color = Nook.colors.success,
                )
                if (!item.cleaned) Caption(stringResource(R.string.media_not_cleaned))
                Toggle(R.string.media_protect, protect || viewOnce, enabled = !viewOnce) { protect = it }
                if (protect || viewOnce) Caption(stringResource(R.string.media_protect_best_effort))
                if (canViewOnce) Toggle(R.string.media_view_once_switch, viewOnce, enabled = true) { viewOnce = it }
                NookMessageField(
                    state = caption,
                    label = stringResource(R.string.media_caption),
                    maxLength = ChatCodec.MAX_CAPTION_BYTES / MAX_BYTES_PER_CODE_POINT,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
                    NookPrimaryButton(
                        text = stringResource(R.string.chat_send),
                        onClick = { viewModel.sendDraft(caption.text.toString(), protect, viewOnce, replyTo) },
                        enabled = settings.introSeen,
                    )
                    NookQuietButton(text = stringResource(R.string.chat_cancel), onClick = viewModel::discardDraft)
                }
                // Photo or Sticker (FR-STK-2): the same stripped vault file becomes the editor's source.
                if (onMakeSticker != null && item.kind == AttachmentKind.Photo) {
                    NookQuietButton(text = stringResource(R.string.chat_make_sticker), onClick = {
                        val ref = VaultRef(item.attachmentId, item.file.fileName, item.file.wrappedFileKey)
                        onMakeSticker(
                            MakeStickerSource(ref, gif = item.mediaType == "image/gif", sensitive = protect || viewOnce)
                        )
                    })
                }
            }
        }
        if (!settings.introSeen) {
            // INTIMATE_MEDIA_PROTECTION.md section 6: once, before the first media send.
            NookConfirmDialog(
                title = stringResource(R.string.media_intro_title),
                body = stringResource(R.string.media_intro_body),
                confirmText = stringResource(R.string.media_intro_ok),
                dismissText = stringResource(R.string.chat_cancel),
                onConfirm = viewModel::markIntroSeen,
                onDismiss = viewModel::discardDraft,
            )
        }
        CoverAndLockInWindow()
    }
}

@Composable
private fun Toggle(label: Int, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(
            stringResource(label),
            style = Nook.type.body,
            color = Nook.colors.textPrimary,
            modifier = Modifier.weight(1f)
        )
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

/** Media and disappearing choices, from the chat header's overflow. */
@Composable
internal fun MediaSettingsMenu(viewModel: ChatMediaViewModel, expanded: Boolean, onDismiss: () -> Unit) {
    val settings by viewModel.mediaSettings.collectAsStateWithLifecycle()
    Box {
        DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
            Column(
                Modifier.padding(horizontal = Nook.spacing.sm),
                verticalArrangement = Arrangement.spacedBy(Nook.spacing.xxs)
            ) {
                Toggle(
                    R.string.media_auto_accept,
                    settings.autoAccept,
                    enabled = !settings.paused
                ) { viewModel.setAutoAccept(it) }
                Toggle(R.string.media_pause_downloads, settings.paused, enabled = true) { viewModel.setMediaPaused(it) }
                Text(
                    stringResource(R.string.media_disappear),
                    style = Nook.type.label,
                    color = Nook.colors.textSecondary
                )
            }
            DISAPPEAR_CHOICES.forEach { (seconds, label) ->
                DropdownMenuItem(
                    text = {
                        val mark = if (settings.disappearSeconds == seconds) "✓ " else ""
                        Text(mark + stringResource(label), style = Nook.type.body)
                    },
                    onClick = {
                        viewModel.setDisappearSeconds(seconds)
                        onDismiss()
                    },
                )
            }
            Box(Modifier.height(Nook.spacing.xxs))
        }
    }
}

private fun hasPermission(context: Context, permission: String): Boolean =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

private val PREVIEW = 180.dp
private const val PERCENT = 100
private const val KIB = 1024L
private const val MIB = 1024L * 1024
private const val MAX_BYTES_PER_CODE_POINT = 4
private val DISAPPEAR_CHOICES = listOf(
    0 to R.string.media_disappear_off,
    3_600 to R.string.media_disappear_hour,
    86_400 to R.string.media_disappear_day,
    604_800 to R.string.media_disappear_week,
)

private val DISMISS_DRAG = 120.dp
private const val BACKDROP_FADE_SPAN = 3f
private const val MIN_BACKDROP = 0.4f
