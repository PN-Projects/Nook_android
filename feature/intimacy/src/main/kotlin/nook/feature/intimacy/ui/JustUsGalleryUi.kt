package nook.feature.intimacy.ui

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.ContextCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nook.core.designsystem.component.HoldToReveal
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookConfirmDialog
import nook.core.designsystem.component.NookDialog
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.secure.ProtectFromCapture
import nook.core.designsystem.theme.Nook
import nook.core.media.CameraTexts
import nook.core.media.InAppCamera
import nook.core.media.OriginalDelete
import nook.feature.intimacy.GalleryItemView
import nook.feature.intimacy.Link
import nook.feature.intimacy.R
import nook.feature.intimacy.gallery.GalleryState
import nook.feature.intimacy.gallery.HideStyle

/**
 * The Just us gallery (INTIMACY_MODE.md section 3.7, ADR-121 item 2). No thumbnails: every photo is listed by who it
 * is from and where it stands, and opens only while a finger is held (hold to view, ADR-101). New photos are taken
 * with the in-app camera (never the system camera) or chosen with the system photo picker, edited here (hide faces,
 * the blur and cover brush), and kept here or sent into the partner's gallery.
 */
@Composable
internal fun GalleryPage(link: Link, viewModel: JustUsGalleryViewModel = hiltViewModel()) {
    val gallery by viewModel.gallery.collectAsStateWithLifecycle()
    val editing by viewModel.editing.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val problem by viewModel.problem.collectAsStateWithLifecycle()
    var camera by rememberSaveable { mutableStateOf(false) }
    var holding by remember { mutableStateOf<ByteArray?>(null) }
    var deleting by remember { mutableStateOf<ByteArray?>(null) }
    // FR-MEDIA-9: before the first pick on this page, the warning that a gallery original may be in a cloud backup.
    var noticeSeen by rememberSaveable { mutableStateOf(false) }
    var notice by remember { mutableStateOf(false) }
    val original by viewModel.original.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) viewModel.pick(uri)
    }
    val askCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        camera = granted
    }
    val takePhoto: () -> Unit = {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) camera = true else askCamera.launch(Manifest.permission.CAMERA)
    }
    val choose: () -> Unit = {
        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }
    // The partner's photos are looked at again whenever the page comes on screen (the pause may have been lifted).
    LaunchedEffect(Unit) { viewModel.refresh() }
    Column(verticalArrangement = Arrangement.spacedBy(Nook.spacing.sm)) {
        if (problem != null) Problem(problem)
        val edit = editing
        val held = holding
        when {
            edit != null -> Editor(viewModel, edit, together = link == Link.Together, busy = busy)
            held != null -> Viewer(viewModel, held) {
                holding = null
                viewModel.closeViewer()
            }
            else -> {
                Quiet(stringResource(R.string.justus_gallery_body))
                Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
                    NookPrimaryButton(stringResource(R.string.justus_gallery_take), takePhoto, enabled = !busy)
                    NookQuietButton(stringResource(R.string.justus_gallery_choose), {
                        if (noticeSeen) choose() else notice = true
                    }, enabled = !busy)
                }
                Small(stringResource(R.string.justus_gallery_picker_note))
                if (gallery.incomingPaused) Quiet(stringResource(R.string.justus_gallery_paused))
                if (gallery.waitingForRoom) Quiet(stringResource(R.string.justus_gallery_full))
                gallery.offers.forEach { offer ->
                    OfferRow(
                        busy,
                        onAccept = { viewModel.accept(offer.id) },
                        onDecline = { viewModel.decline(offer.id) },
                    )
                }
                if (gallery.items.isEmpty()) Quiet(stringResource(R.string.justus_gallery_empty))
                gallery.items.forEach { item ->
                    GalleryRow(item, onView = { holding = item.id }, onDelete = { deleting = item.id })
                }
            }
        }
    }
    if (camera) Camera(viewModel) { camera = false }
    if (notice) {
        NookConfirmDialog(
            title = stringResource(R.string.justus_gallery_notice_title),
            body = stringResource(R.string.justus_gallery_notice_body),
            confirmText = stringResource(R.string.justus_gallery_notice_continue),
            dismissText = stringResource(R.string.justus_cancel),
            onConfirm = {
                notice = false
                noticeSeen = true
                choose()
            },
            onDismiss = { notice = false },
            extraText = stringResource(R.string.justus_gallery_notice_camera),
            onExtra = {
                notice = false
                noticeSeen = true
                takePhoto()
            },
        )
    }
    original?.let { uri -> DeleteOriginalOffer(uri, viewModel::dismissOriginal) }
    deleting?.let { id ->
        NookConfirmDialog(
            title = stringResource(R.string.justus_gallery_delete_title),
            body = stringResource(R.string.justus_gallery_delete_body),
            confirmText = stringResource(R.string.justus_gallery_delete),
            dismissText = stringResource(R.string.justus_cancel),
            onConfirm = {
                deleting = null
                viewModel.delete(id)
            },
            onDismiss = { deleting = null },
            danger = true,
        )
    }
}

/** A partner's photo waiting for an answer: nothing of it is shown or stored until it is accepted (FR-MEDIA-6). */
@Composable
private fun OfferRow(busy: Boolean, onAccept: () -> Unit, onDecline: () -> Unit) {
    Panel {
        Text(stringResource(R.string.justus_gallery_offer), style = Nook.type.body, color = Nook.colors.textPrimary)
        Small(stringResource(R.string.justus_gallery_offer_body))
        Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
            NookCompactButton(stringResource(R.string.justus_gallery_accept), onAccept, enabled = !busy)
            NookCompactButton(stringResource(R.string.justus_gallery_decline), onDecline, enabled = !busy)
        }
    }
}

/**
 * After a photo chosen from the phone's gallery was kept or sent: offer to delete the original there (FR-MEDIA-9).
 * The system asks the person to confirm; where Android cannot delete it (a photo picker address may not be a media
 * store item), the dialog says to delete it in the gallery app instead of pretending.
 */
@Composable
private fun DeleteOriginalOffer(uri: Uri, onDone: () -> Unit) {
    val context = LocalContext.current
    var manual by remember(uri) { mutableStateOf(false) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { onDone() }
    if (manual) {
        NookConfirmDialog(
            title = stringResource(R.string.justus_gallery_original_manual_title),
            body = stringResource(R.string.justus_gallery_original_manual_body),
            confirmText = stringResource(R.string.justus_gallery_close),
            dismissText = stringResource(R.string.justus_cancel),
            onConfirm = onDone,
            onDismiss = onDone,
        )
        return
    }
    NookConfirmDialog(
        title = stringResource(R.string.justus_gallery_original_title),
        body = stringResource(R.string.justus_gallery_original_body),
        confirmText = stringResource(R.string.justus_gallery_original_delete),
        dismissText = stringResource(R.string.justus_gallery_original_keep),
        onConfirm = {
            when (val route = OriginalDelete.request(context, uri)) {
                is OriginalDelete.Route.SystemAsks ->
                    request.launch(IntentSenderRequest.Builder(route.sender).build())
                OriginalDelete.Route.Deleted -> onDone()
                OriginalDelete.Route.Manual -> manual = true
            }
        },
        onDismiss = onDone,
    )
}

@Composable
private fun GalleryRow(item: GalleryItemView, onView: () -> Unit, onDelete: () -> Unit) {
    Panel {
        Text(
            stringResource(if (item.state.mine) R.string.justus_from_you else R.string.justus_from_partner),
            style = Nook.type.body,
            color = Nook.colors.textPrimary,
        )
        Small(
            stringResource(
                when (item.state) {
                    GalleryState.Kept -> R.string.justus_gallery_kept
                    GalleryState.Sending -> R.string.justus_gallery_sending
                    GalleryState.Sent -> R.string.justus_gallery_sent
                    GalleryState.Received -> R.string.justus_gallery_received
                    GalleryState.NotDelivered -> R.string.justus_gallery_not_delivered
                },
            ),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
            NookCompactButton(stringResource(R.string.justus_gallery_view), onView)
            NookCompactButton(stringResource(R.string.justus_gallery_delete), onDelete)
        }
    }
}

/** Hold to view (ADR-101): decoded only while held, gone when let go. */
@Composable
private fun Viewer(viewModel: JustUsGalleryViewModel, id: ByteArray, onClosed: () -> Unit) {
    val shown by viewModel.shown.collectAsStateWithLifecycle()
    Column(verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        HoldToReveal(
            onClosed = onClosed,
            modifier = Modifier.fillMaxWidth().aspectRatio(VIEW_RATIO).background(Nook.colors.surfaceRaised),
        ) { modifier ->
            // Composed only while held: the photo is opened on the press and dropped on the release.
            LaunchedEffect(Unit) { viewModel.open(id) }
            val photo = stringResource(R.string.justus_gallery_photo)
            shown?.let { Image(it, photo, modifier, contentScale = ContentScale.Fit) }
        }
        NookQuietButton(stringResource(R.string.justus_gallery_close), onClosed)
    }
}

/**
 * The identity-protection editor: "Hide faces" (Android's on-device detector), a brush that blurs or covers where it
 * is dragged, "Start over", then keep or send. Every change is on the pixels in memory, before anything is stored.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Editor(viewModel: JustUsGalleryViewModel, edit: PhotoEdit, together: Boolean, busy: Boolean) {
    var style by rememberSaveable { mutableStateOf(HideStyle.Blur) }
    var noFaces by remember { mutableStateOf(false) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val image = remember(edit.version, edit.working) { edit.working.asImageBitmap() }
    // Cover is solid black whatever the theme: the scrim token made opaque.
    val cover = Nook.colors.scrim.toArgb()
    val radius = maxOf(edit.working.width, edit.working.height) * BRUSH_FRACTION
    val toPixels: (Offset) -> Offset = { point ->
        BrushMath.toImage(point, size, edit.working.width, edit.working.height)
    }
    Quiet(stringResource(R.string.justus_editor_body))
    Image(
        image,
        stringResource(R.string.justus_editor_photo),
        Modifier
            .fillMaxWidth()
            .aspectRatio(VIEW_RATIO)
            .background(Nook.colors.surfaceRaised)
            .onSizeChanged { size = it }
            .pointerInput(edit.working, style) {
                detectTapGestures { tap ->
                    val p = toPixels(tap)
                    viewModel.brush(p.x, p.y, radius, style, cover)
                }
            }
            .pointerInput(edit.working, style) {
                detectDragGestures { change, _ ->
                    val p = toPixels(change.position)
                    viewModel.brush(p.x, p.y, radius, style, cover)
                }
            },
        contentScale = ContentScale.Fit,
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        Chip(stringResource(R.string.justus_editor_blur), style == HideStyle.Blur) { style = HideStyle.Blur }
        Chip(stringResource(R.string.justus_editor_cover), style == HideStyle.Cover) { style = HideStyle.Cover }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        NookCompactButton(stringResource(R.string.justus_editor_faces), {
            noFaces = false
            viewModel.hideFaces { noFaces = true }
        }, enabled = !busy)
        NookCompactButton(stringResource(R.string.justus_editor_start_over), viewModel::startOver, enabled = !busy)
    }
    Small(stringResource(if (noFaces) R.string.justus_editor_no_faces else R.string.justus_editor_faces_note))
    Small(stringResource(R.string.justus_editor_metadata))
    Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        NookQuietButton(stringResource(R.string.justus_editor_discard), viewModel::discard)
        NookQuietButton(stringResource(R.string.justus_editor_keep), { viewModel.save(send = false) }, enabled = !busy)
        if (together) {
            NookPrimaryButton(
                stringResource(R.string.justus_editor_send),
                { viewModel.save(send = true) },
                enabled = !busy,
            )
        }
    }
}

/** The in-app camera, photos only, in a window of its own that holds the secure flag first (ADR-059). */
@Composable
private fun Camera(viewModel: JustUsGalleryViewModel, onClose: () -> Unit) {
    NookDialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn),
    ) {
        ProtectFromCapture()
        Box(Modifier.fillMaxSize().background(Nook.colors.scrim)) {
            InAppCamera(
                texts = CameraTexts(
                    photo = stringResource(R.string.justus_camera_photo),
                    video = stringResource(R.string.justus_camera_photo),
                    shutter = stringResource(R.string.justus_camera_shutter),
                    record = stringResource(R.string.justus_camera_shutter),
                    stop = stringResource(R.string.justus_gallery_close),
                    flip = stringResource(R.string.justus_camera_flip),
                    close = stringResource(R.string.justus_gallery_close),
                    failed = stringResource(R.string.justus_camera_failed),
                ),
                newVideoFile = { null },
                onPhoto = { jpeg, rotation ->
                    viewModel.captured(jpeg, rotation)
                    onClose()
                },
                onVideo = { },
                onDiscardVideo = { },
                onClose = onClose,
                modifier = Modifier.fillMaxSize().safeDrawingPadding(),
                allowVideo = false,
            )
        }
    }
}

/** Where a touch on the fitted photo lands in its pixels. Pure, O(1). */
internal object BrushMath {
    fun toImage(point: Offset, box: IntSize, width: Int, height: Int): Offset {
        val noBox = box.width <= 0 || box.height <= 0
        if (noBox || width <= 0 || height <= 0) return Offset(-1f, -1f)
        val scale = minOf(box.width.toFloat() / width, box.height.toFloat() / height)
        val left = (box.width - width * scale) / 2f
        val top = (box.height - height * scale) / 2f
        return Offset((point.x - left) / scale, (point.y - top) / scale)
    }
}

private const val VIEW_RATIO = 3f / 4f
private const val BRUSH_FRACTION = 0.035f
