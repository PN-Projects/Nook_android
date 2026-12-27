package nook.feature.watch

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import nook.core.designsystem.component.NookAlertDialog
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookConfirmDialog
import nook.core.designsystem.component.NookIcon
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import nook.core.media.watch.WatchPhase
import nook.core.protocol.overlay.ReactionKind
import nook.core.rtc.overlay.LiveReaction
import nook.core.rtc.overlay.LiveReactions
import nook.core.rtc.overlay.LiveText
import nook.core.rtc.overlay.OnScreenText
import nook.core.rtc.overlay.TextSend
import javax.inject.Inject

/** The screens' handle on the app-wide [WatchCoordinator]. */
@HiltViewModel
class WatchViewModel @Inject constructor(
    internal val coordinator: WatchCoordinator,
    private val live: LiveReactions,
    private val liveText: LiveText,
) : ViewModel() {
    val ui: StateFlow<WatchUi> get() = coordinator.ui

    /** Live reactions over the film (ADR-090): the same source as the call's, never stored. */
    val reactions: SharedFlow<LiveReaction> get() = live.reactions

    /** Whether the partner can see a reaction sent now; the tray shows only then. */
    val reactionsAvailable: StateFlow<Boolean> get() = live.available

    /** On-screen lines over the film (ADR-113): mine as they leave, the partner's as they arrive; never stored. */
    val texts: SharedFlow<OnScreenText> get() = liveText.texts

    /** Whether the partner's phone can show a line sent now; the button shows only then. */
    val textAvailable: StateFlow<Boolean> get() = liveText.available

    /** Sends one line (cleaned and bounded by [LiveText]); [onResult] runs on the main thread with what happened. */
    fun sendText(typed: String, onResult: (TextSend) -> Unit) {
        viewModelScope.launch { onResult(liveText.send(typed)) }
    }

    /** At most one press-and-hold stream at a time; a new one replaces it. */
    private var stream: Job? = null

    /** A tap in the tray ([code] as in PROTOCOL.md section 9); throttled and best effort. */
    fun react(code: Int) {
        val kind = ReactionKind.fromId(code) ?: return
        viewModelScope.launch { live.send(kind) }
    }

    /** Press and hold in the tray: a short, bounded stream of one reaction. */
    fun reactStream(code: Int) {
        val kind = ReactionKind.fromId(code) ?: return
        stream?.cancel()
        stream = viewModelScope.launch { live.stream(kind) }
    }

    fun propose(uri: Uri, stream: Boolean = false) = coordinator.propose(uri, stream)

    /** The system picker opens (true) or returns (false). */
    fun picking(active: Boolean) = coordinator.picking(active)

    fun accept(uri: Uri) = coordinator.accept(uri)

    fun acceptStream() = coordinator.acceptStream()

    fun decline() = coordinator.decline()

    fun clearNotice() = coordinator.clearNotice()

    fun noPicker() = coordinator.noPicker()

    /** The resume offer's answer (ADR-105): from the remembered position, or from the start. */
    fun startFrom(resume: Boolean) = coordinator.startFrom(resume)

    fun cancelStart() = coordinator.cancelStart()
}

/** Whether the full-screen player belongs on screen. Listen together uses the compact player instead (ADR-118). */
val WatchUi.fullScreen: Boolean
    get() = when {
        listening -> false
        phase == WatchPhase.Idle || phase is WatchPhase.Invited -> false
        else -> true
    }

/**
 * Opens the system picker for a video and proposes it; returns the action for a menu entry. The picker grants
 * access to the one file chosen; Nook never asks for storage permission. When the partner's phone can receive a
 * stream (ADR-076), the person chooses how: stream it from this phone, or each plays their own copy.
 */
@Composable
fun rememberWatchStarter(viewModel: WatchViewModel): () -> Unit {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    var picked by remember { mutableStateOf<Uri?>(null) }
    val launcher = rememberLauncherForActivityResult(LocalVideo) { uri ->
        viewModel.picking(false)
        if (uri != null && ui.canStream) picked = uri else uri?.let { viewModel.propose(it) }
    }
    picked?.let { uri ->
        NookConfirmDialog(
            title = stringResource(R.string.watch_mode_title),
            body = stringResource(R.string.watch_mode_body),
            confirmText = stringResource(R.string.watch_mode_stream),
            dismissText = stringResource(R.string.watch_cancel),
            extraText = stringResource(R.string.watch_mode_sync),
            onConfirm = {
                picked = null
                viewModel.propose(uri, stream = true)
            },
            onExtra = {
                picked = null
                viewModel.propose(uri, stream = false)
            },
            onDismiss = { picked = null },
        )
    }
    ui.resumeOffer?.let { offered ->
        ResumeOfferDialog(
            positionMillis = offered,
            onResume = { viewModel.startFrom(resume = true) },
            onStartOver = { viewModel.startFrom(resume = false) },
            onDismiss = viewModel::cancelStart,
        )
    }
    return { launcher.pick(viewModel) }
}

/**
 * "Resume from 42:10" or "Start over" (ADR-105), before the invitation goes. Dismissing proposes nothing. The film's
 * name is not repeated here: the person picked it a moment ago.
 */
@Composable
private fun ResumeOfferDialog(
    positionMillis: Long,
    onResume: () -> Unit,
    onStartOver: () -> Unit,
    onDismiss: () -> Unit,
) {
    NookAlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.Inherit),
        containerColor = Nook.colors.surfaceRaised,
        title = {
            Text(stringResource(R.string.watch_resume_title), style = Nook.type.title, color = Nook.colors.textPrimary)
        },
        text = {
            Text(stringResource(R.string.watch_resume_body), style = Nook.type.body, color = Nook.colors.textPrimary)
        },
        confirmButton = {
            Column(verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
                NookPrimaryButton(
                    text = stringResource(R.string.watch_resume_from, formatTime(positionMillis)),
                    onClick = onResume,
                    modifier = Modifier.fillMaxWidth(),
                )
                NookQuietButton(
                    text = stringResource(R.string.watch_start_over),
                    onClick = onStartOver,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        dismissButton = { NookQuietButton(text = stringResource(R.string.watch_cancel), onClick = onDismiss) },
    )
}

/**
 * Announces the trip (ADR-077) and opens the system picker. A phone without one gets a notice and the trip is called
 * off at once, never a crash (security review L-3).
 */
private fun ActivityResultLauncher<Array<String>>.pick(viewModel: WatchViewModel) {
    viewModel.picking(true)
    try {
        launch(VIDEO_TYPES)
    } catch (_: ActivityNotFoundException) {
        viewModel.picking(false)
        viewModel.noPicker()
    }
}

/**
 * The chat's watch banner: the partner's invitation (UX_SPEC.md 3.5), the file check, and any notice. Nothing when
 * there is nothing to say.
 */
@Composable
fun WatchBanner(viewModel: WatchViewModel, modifier: Modifier = Modifier) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val current by rememberUpdatedState(viewModel)
    val picker = rememberLauncherForActivityResult(LocalVideo) { uri ->
        viewModel.picking(false)
        uri?.let(current::accept)
    }
    ui.notice?.let { notice ->
        NookConfirmDialog(
            title = stringResource(R.string.watch_entry),
            body = stringResource(notice.text()),
            confirmText = stringResource(R.string.watch_ok),
            dismissText = stringResource(R.string.watch_close),
            onConfirm = viewModel::clearNotice,
            onDismiss = viewModel::clearNotice,
        )
    }
    val invited = ui.phase as? WatchPhase.Invited ?: return
    // A playlist's invitation is the compact player's (ADR-118).
    if (invited.file.listen != null) return
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xs)
            .background(Nook.colors.surfaceRaised, Nook.shapes.card)
            .padding(Nook.spacing.md)
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)
        ) {
            NookIcon(NookIcons.Watch, tint = Nook.colors.partner)
            Text(stringResource(R.string.watch_invited_title), style = Nook.type.title, color = Nook.colors.textPrimary)
        }
        Text(
            stringResource(
                if (invited.file.stream) R.string.watch_invited_stream_body else R.string.watch_invited_body,
                ui.title,
            ),
            style = Nook.type.body,
            color = Nook.colors.textPrimary,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            stringResource(
                R.string.watch_invited_details,
                formatDuration(invited.file.durationMillis),
                formatSize(invited.file.size)
            ),
            style = Nook.type.caption,
            color = Nook.colors.textSecondary,
        )
        if (ui.checking) {
            Text(stringResource(R.string.watch_checking), style = Nook.type.caption, color = Nook.colors.textSecondary)
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = Nook.colors.us)
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
                if (invited.file.stream) {
                    NookCompactButton(stringResource(R.string.watch_join), onClick = viewModel::acceptStream)
                } else {
                    NookCompactButton(stringResource(R.string.watch_choose_copy), onClick = { picker.pick(viewModel) })
                }
                NookQuietButton(stringResource(R.string.watch_not_now), onClick = viewModel::decline)
            }
        }
    }
}

internal fun WatchNotice.text(): Int = when (this) {
    WatchNotice.PartnerAway -> R.string.watch_notice_away
    WatchNotice.Unreadable -> R.string.watch_notice_unreadable
    WatchNotice.NotAVideo -> R.string.watch_notice_not_video
    WatchNotice.TooLarge -> R.string.watch_notice_too_large
    WatchNotice.PartnerInvitedFirst -> R.string.watch_notice_invited_first
    WatchNotice.NoPicker -> R.string.watch_notice_no_picker
    WatchNotice.NeedsUpdate -> R.string.listen_notice_update
}

/** 1:42:05 or 4:05. */
internal fun formatTime(millis: Long): String {
    val total = (millis.coerceAtLeast(0) / MILLIS_PER_SECOND)
    val hours = total / SECONDS_PER_HOUR
    val minutes = total % SECONDS_PER_HOUR / SECONDS_PER_MINUTE
    val seconds = total % SECONDS_PER_MINUTE
    return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds) else "%d:%02d".format(minutes, seconds)
}

/** "1 h 42 min" or "4 min"; unknown durations read as an em dash. */
internal fun formatDuration(millis: Long): String {
    if (millis <= 0) return "—"
    val minutes = (millis + MILLIS_PER_MINUTE / 2) / MILLIS_PER_MINUTE
    if (minutes < MINUTES_PER_HOUR) return "$minutes min"
    return "${minutes / MINUTES_PER_HOUR} h ${minutes % MINUTES_PER_HOUR} min"
}

/** "1.4 GB", "700 MB". */
internal fun formatSize(bytes: Long): String = when {
    bytes >= GIGABYTE -> "%.1f GB".format(bytes / GIGABYTE.toDouble())
    else -> "${(bytes + MEGABYTE / 2) / MEGABYTE} MB"
}

private val VIDEO_TYPES = arrayOf("video/*")

/**
 * The document picker limited to files on this phone (security review L7): a file from a cloud provider would be
 * fetched by that provider as it is fingerprinted and played, which Sync mode promises not to do.
 */
private object LocalVideo : ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}
private const val MILLIS_PER_SECOND = 1_000L
private const val MILLIS_PER_MINUTE = 60_000L
private const val SECONDS_PER_MINUTE = 60L
private const val SECONDS_PER_HOUR = 3_600L
private const val MINUTES_PER_HOUR = 60L
private const val MEGABYTE = 1_000_000L
private const val GIGABYTE = 1_000_000_000L
