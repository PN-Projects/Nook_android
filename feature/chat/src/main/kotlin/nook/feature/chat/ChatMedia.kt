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
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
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
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import nook.core.designsystem.component.CoverAndLockInWindow
import nook.core.designsystem.component.HoldToReveal
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookConfirmDialog
import nook.core.designsystem.component.NookDialog
import nook.core.designsystem.component.NookDropdownMenu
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
import nook.core.protocol.chat.AttachmentKind
import nook.core.protocol.chat.ChatCodec
import nook.core.storage.db.AttachmentSource
import nook.core.storage.db.ChatRow
import nook.core.storage.db.MessageKind
import nook.core.storage.db.TransferState
import nook.feature.chat.voice.LocalVoiceNotes
import nook.feature.chat.voice.VoiceNoteBubble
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

/**
 * What a message's attachment row says, for the bubble. Never prints content or names.
 *
 * ADR-111: immutable and compared by value (the thumbnail and the vault reference by content), so an unchanged
 * attachment never recomposes its bubble and an open viewer is not reloaded when another row changes.
 */
// A flat view model: one value per thing the bubble shows.
@Suppress("LongParameterList")
@Immutable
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
    /** The length the offer stated (video, voice note); 0 when unknown. */
    val durationMillis: Long = 0,
    /**
     * The pixel size the offer stated, for sizing the bubble before the bytes arrive (ADR-100); 0 when unknown, and
     * always 0 for a view-once item, which shows nothing of itself before it is opened.
     */
    val width: Int = 0,
    val height: Int = 0,
) {
    /** A private copy; shared with the previous read of the same row only when the bytes are equal. */
    var thumbnail: ByteArray? = thumbnail?.copyOf()
        private set

    /**
     * ADR-111: takes [previous]'s thumbnail array when its bytes equal this one's, so the identity-keyed thumbnail
     * memory keeps hitting while only the transfer progress changes. The value (and so [equals]) is unchanged; only
     * which equal array stands for it. Called by the window's structural sharing on a view built for that read and
     * not yet published to the UI. O(thumbnail size).
     */
    internal fun shareThumbnailWith(previous: AttachmentView) {
        val mine = thumbnail ?: return
        val theirs = previous.thumbnail ?: return
        if (mine !== theirs && mine.contentEquals(theirs)) thumbnail = theirs
    }

    override fun toString(): String = "AttachmentView($kind, $state)"

    /** Field by field; byte arrays by content. O(fields + thumbnail size), only for rows with the same id. */
    @Suppress("CyclomaticComplexMethod")
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AttachmentView) return false
        return kind == other.kind && state == other.state && size == other.size && done == other.done &&
            accepted == other.accepted && failure == other.failure && name == other.name &&
            viewOnce == other.viewOnce && consumed == other.consumed && mediaType == other.mediaType &&
            restored == other.restored && durationMillis == other.durationMillis && width == other.width &&
            height == other.height && sameRef(ref, other.ref) && sameBytes(thumbnail, other.thumbnail)
    }

    /** Over the cheap fields only (equal values still hash equally); the byte arrays are left to [equals]. */
    override fun hashCode(): Int {
        var hash = kind.hashCode()
        hash = HASH_PRIME * hash + (state?.hashCode() ?: 0)
        hash = HASH_PRIME * hash + size.hashCode()
        hash = HASH_PRIME * hash + done.hashCode()
        hash = HASH_PRIME * hash + (ref?.attachmentId?.hashCode() ?: 0)
        return hash
    }

    companion object {
        private const val HASH_PRIME = 31

        private fun sameBytes(a: ByteArray?, b: ByteArray?): Boolean = a === b || (a != null && a.contentEquals(b))

        private fun sameRef(a: VaultRef?, b: VaultRef?): Boolean = a === b ||
            (
                a != null && b != null && a.attachmentId == b.attachmentId && a.fileName == b.fileName &&
                    a.wrappedFileKey.contentEquals(b.wrappedFileKey)
                )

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
                durationMillis = row.attachmentDuration ?: 0,
                width = if (message.viewOnce) 0 else row.attachmentWidth ?: 0,
                height = if (message.viewOnce) 0 else row.attachmentHeight ?: 0,
            )
        }
    }
}

/**
 * The attachment part of a bubble (ADR-100): a picture tile for a photo or video, an inline player for a held voice
 * note, a file row for anything else; then what the phase needs said under it. [meta]: the time and ticks drawn in
 * the picture tile's corner, when nothing follows the tile (see [mediaLayout]).
 */
@Composable
internal fun AttachmentContent(
    item: ChatItem,
    attachment: AttachmentView,
    viewModel: ChatMediaViewModel,
    onOpen: () -> Unit,
    meta: (@Composable () -> Unit)? = null,
) {
    val phase = mediaPhase(item.mine, attachment)
    Column(verticalArrangement = Arrangement.spacedBy(Nook.spacing.xxs)) {
        when {
            phase is MediaPhase.Gone -> Caption(
                stringResource(if (phase.opened) R.string.media_opened else R.string.media_gone),
            )
            isVisual(attachment.kind) -> PictureTile(item, attachment, phase, viewModel, onOpen, meta)
            phase == MediaPhase.Ready && attachment.kind == MessageKind.VoiceNote -> Ready(item, attachment, onOpen)
            else -> FileRow(item, attachment, phase, viewModel, onOpen)
        }
        when (phase) {
            is MediaPhase.Failed -> Caption(stringResource(phase.text))
            is MediaPhase.Offered -> OfferNotes(item, phase, viewModel)
            else -> Unit
        }
        if (attachment.viewOnce && attachment.state != null) Caption(stringResource(R.string.media_view_once))
    }
}

/** Under an offer: why it waits, if it does, and the way to refuse it (FR-MEDIA-6, ADR-073 item 4). */
@Composable
private fun OfferNotes(item: ChatItem, phase: MediaPhase.Offered, viewModel: ChatMediaViewModel) {
    val settings by viewModel.mediaSettings.collectAsStateWithLifecycle()
    if (phase.retry) Caption(stringResource(R.string.media_no_space))
    if (settings.paused) Caption(stringResource(R.string.media_paused_note))
    if (phase.restored) Caption(stringResource(R.string.media_restore_note))
    val skip = if (phase.restored) R.string.media_restore_skip else R.string.media_decline
    NookCompactButton(text = stringResource(skip), onClick = { viewModel.decline(item.id) })
}

/**
 * Whether a held item plays inline in the conversation (ADR-091): a voice note that is not view-once. A view-once
 * voice note is valid on the wire (PROTOCOL.md: view-once on any kind, with protect), so it takes the viewer's path,
 * which consumes it before anything is decoded or played and shreds it as the viewer closes (FR-MEDIA-7); nothing of
 * it, not even its waveform, is decoded inline. O(1).
 */
internal fun playsInline(attachment: AttachmentView): Boolean =
    attachment.kind == MessageKind.VoiceNote && !attachment.viewOnce && attachment.ref != null

/**
 * Whether the loaded voice note [id] may keep playing: it is still in [items], not deleted, still openable (its
 * file and key are there) and still plays inline. O(n) in the items, run when the list or the loaded note changes.
 */
internal fun stillPlayable(items: List<ChatItem>, id: String): Boolean {
    val item = items.firstOrNull { it.id == id } ?: return false
    val attachment = item.attachment ?: return false
    return !item.deleted && playsInline(attachment)
}

/** A held voice note plays inline in the conversation (ADR-091); a view-once one keeps the tap-to-view tile. */
@Composable
private fun Ready(item: ChatItem, attachment: AttachmentView, onOpen: () -> Unit) {
    val voice = LocalVoiceNotes.current
    val ref = attachment.ref
    if (voice != null && ref != null && playsInline(attachment)) {
        VoiceNoteBubble(
            id = item.id,
            ref = ref,
            protected = item.captureProtected,
            knownDurationMillis = attachment.durationMillis,
            voice = voice,
        )
    } else {
        Openable(attachment, kindLabel(attachment), onOpen)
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
    return "$kind · ${sizeLabel(attachment.size)}"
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
    NookDialog(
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
            if (holdsToView(item, attachment)) {
                // FR-MEDIA-12 (ADR-101): shown only while held; letting go closes through the same path as Close,
                // so a view-once item is still shredded as the viewer goes.
                HoldToReveal(onClosed = close, modifier = content) { revealed ->
                    Column(revealed, verticalArrangement = Arrangement.spacedBy(Nook.spacing.sm)) {
                        ViewerMedia(attachment, ref, viewModel, failed, Modifier.fillMaxWidth().weight(1f))
                        item.body?.let { Text(it, style = Nook.type.body, color = Nook.colors.onMedia) }
                    }
                }
            } else {
                ViewerMedia(attachment, ref, viewModel, failed, content)
                item.body?.let { Text(it, style = Nook.type.body, color = Nook.colors.onMedia) }
            }
        }
        // A dialog is a window of its own: the tab must be here to be reachable (FR-MEDIA-16, security M5).
        CoverAndLockInWindow()
    }
}

/**
 * Whether the viewer shows [attachment] only while held (FR-MEDIA-12, ADR-101): a photo or video that is view-once or
 * that its sender protected. A voice note or a file shows nothing to hold back (the file stays in the vault), so it
 * opens as before. O(1).
 */
internal fun holdsToView(item: ChatItem, attachment: AttachmentView): Boolean =
    (item.captureProtected || attachment.viewOnce) &&
        (attachment.kind == MessageKind.Photo || attachment.kind == MessageKind.Video)

/** The item itself in the viewer: a zoomable photo, a player, or a note that a file stays in the vault. */
@Composable
private fun ViewerMedia(
    attachment: AttachmentView,
    ref: VaultRef,
    viewModel: ChatMediaViewModel,
    failed: String,
    modifier: Modifier,
) {
    when (attachment.kind) {
        MessageKind.Photo -> VaultImage(viewModel.media, ref, failed, modifier, zoomable = true)
        MessageKind.Video, MessageKind.VoiceNote -> VaultPlayer(
            media = viewModel.media,
            ref = ref,
            video = attachment.kind == MessageKind.Video,
            playText = stringResource(R.string.media_play),
            pauseText = stringResource(R.string.media_pause),
            failedText = failed,
            modifier = modifier,
        )
        else -> Text(
            stringResource(R.string.media_file_in_vault),
            style = Nook.type.body,
            color = Nook.colors.onMedia,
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
    NookDialog(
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
    NookDialog(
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
        NookDropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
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
