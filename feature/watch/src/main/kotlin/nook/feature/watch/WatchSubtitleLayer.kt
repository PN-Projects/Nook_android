package nook.feature.watch

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import nook.core.designsystem.theme.Nook
import nook.feature.watch.subtitle.SubtitleTrack

/**
 * The person's own subtitles over the film (ADR-105): plain text on a scrim near the bottom, raised above the
 * scrubber while the controls show. Takes no touches and has no animation (reduce motion needs nothing). The text is
 * looked up every [REFRESH_MILLIS] in O(log n) and only a change recomposes it.
 */
@Composable
internal fun OwnSubtitleText(
    player: WatchPlayer,
    track: SubtitleTrack,
    delayMillis: Long,
    raised: Boolean,
    small: Boolean,
    modifier: Modifier = Modifier,
) {
    val shift by rememberUpdatedState(delayMillis)
    val text by produceState<String?>(null, player, track) {
        while (true) {
            value = track.textAt(player.positionMillis, shift)
            delay(REFRESH_MILLIS)
        }
    }
    val shown = text ?: return
    Text(
        text = shown,
        style = if (small) Nook.type.caption else Nook.type.title,
        color = Nook.colors.onMedia,
        textAlign = TextAlign.Center,
        modifier = modifier
            .safeDrawingPadding()
            .padding(bottom = if (raised) RAISED_BOTTOM else Nook.spacing.md)
            .padding(horizontal = Nook.spacing.lg)
            .background(Nook.colors.scrim, Nook.shapes.input)
            .padding(horizontal = Nook.spacing.sm, vertical = Nook.spacing.xxs),
    )
}

/**
 * Opens the system document picker for a subtitle file (ADR-105): local files only, SRT or WebVTT (and the generic
 * types providers often give them), no storage permission, and the grant is never taken as persistable. The trip
 * counts as being in Nook (ADR-077). Returns the action for the tracks dialog's "Add a subtitle file".
 */
@Composable
internal fun rememberSubtitlePicker(viewModel: WatchViewModel): () -> Unit {
    val current by rememberUpdatedState(viewModel)
    val launcher = rememberLauncherForActivityResult(LocalSubtitleFile) { uri: Uri? ->
        current.picking(false)
        uri?.let(current.coordinator::addSubtitles)
    }
    return {
        current.picking(true)
        try {
            launcher.launch(SUBTITLE_TYPES)
        } catch (_: ActivityNotFoundException) {
            current.picking(false)
            current.noPicker()
        }
    }
}

/** The document picker limited to files on this phone, as for the film (security review L7). */
private object LocalSubtitleFile : ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

/** SubRip and WebVTT by their types, and the generic ones many file providers report for them. */
private val SUBTITLE_TYPES = arrayOf("application/x-subrip", "text/vtt", "text/plain", "application/octet-stream")

private const val REFRESH_MILLIS = 100L
private val RAISED_BOTTOM = 120.dp
