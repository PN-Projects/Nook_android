package nook.feature.chat

import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nook.core.designsystem.component.NookConfirmDialog
import nook.core.designsystem.component.NookIcon
import nook.core.designsystem.theme.Nook

/** One choice of the attach sheet (ADR-100). */
internal class AttachOption(val label: String, val icon: ImageVector, val onClick: () -> Unit)

/**
 * The attach sheet's system pickers (ADR-100). They are registered where the composer always lives, not inside the
 * sheet, so a result that comes back after the sheet closed still arrives. The photo picker needs no storage
 * permission and hands over only what the person picks (FR-MEDIA-9); the system camera is never launched (rule 10).
 */
@Stable
internal class AttachActions(val gallery: () -> Unit, val document: () -> Unit)

/** The pickers, and the once-only gallery notice before the first pick (FR-MEDIA-9). */
@Composable
internal fun rememberAttachActions(viewModel: ChatMediaViewModel, onCamera: () -> Unit): AttachActions {
    val settings by viewModel.mediaSettings.collectAsStateWithLifecycle()
    var galleryNotice by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri?.let { viewModel.import(it, asFile = false) }
    }
    val documents = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { viewModel.import(it, asFile = true) }
    }
    val pick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) }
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
                pick()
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
    val seen = settings.galleryNoticeSeen
    return remember(seen, picker, documents) {
        AttachActions(
            gallery = { if (seen) pick() else galleryNotice = true },
            document = { documents.launch(arrayOf("*/*")) },
        )
    }
}

/**
 * The attach sheet (ADR-100): a panel that rises above the composer with round choices, each a 48 dp or larger
 * target with its label. It is drawn in the chat's own window (not a separate sheet window), so the conversation's
 * capture protection and the Cover tab cover it as they cover the sticker tray. Back closes it. With reduced motion
 * it appears and goes without animating.
 */
@Composable
internal fun AttachSheet(visible: Boolean, options: List<AttachOption>, onDismiss: () -> Unit) {
    BackHandler(enabled = visible, onBack = onDismiss)
    val still = rememberReducedMotion()
    val millis = Nook.motion.shortMillis
    AnimatedVisibility(
        visible = visible,
        enter = if (still) EnterTransition.None else expandVertically(tween(millis)) + fadeIn(tween(millis)),
        exit = if (still) ExitTransition.None else shrinkVertically(tween(millis)) + fadeOut(tween(millis)),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(bottom = Nook.spacing.xs)
                .background(Nook.colors.surfaceRaised, Nook.shapes.card)
                .padding(vertical = Nook.spacing.sm, horizontal = Nook.spacing.xs),
            verticalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
        ) {
            // At most four a row, so the labels stay readable on a narrow phone. O(options), a handful.
            options.chunked(PER_ROW).forEach { row ->
                Row(Modifier.fillMaxWidth()) {
                    row.forEach { option ->
                        Choice(option, onDismiss, Modifier.weight(1f))
                    }
                    repeat(PER_ROW - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
private fun Choice(option: AttachOption, onDismiss: () -> Unit, modifier: Modifier) {
    Column(
        modifier
            .sizeIn(minWidth = Nook.spacing.minTouchTarget, minHeight = Nook.spacing.minTouchTarget)
            .clickable(role = Role.Button) {
                onDismiss()
                option.onClick()
            }
            .padding(vertical = Nook.spacing.xxs),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.xxs),
    ) {
        Box(
            Modifier
                .size(CHOICE_SIZE)
                .background(Nook.colors.us.copy(alpha = CHOICE_ALPHA), CircleShape),
            contentAlignment = Alignment.Center,
        ) { NookIcon(option.icon, tint = Nook.colors.us) }
        Text(
            option.label,
            style = Nook.type.caption,
            color = Nook.colors.textPrimary,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Reduced motion: the theme's choice, or the system's animator scale set to off (the accessibility "Remove
 * animations" switch). Read once per composition entry.
 */
@Composable
internal fun rememberReducedMotion(): Boolean {
    val themed = Nook.motion.reduceMotion
    val context = LocalContext.current
    val system = remember(context) {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }
    return themed || system
}

private const val PER_ROW = 4
private val CHOICE_SIZE = 52.dp
private const val CHOICE_ALPHA = 0.16f
