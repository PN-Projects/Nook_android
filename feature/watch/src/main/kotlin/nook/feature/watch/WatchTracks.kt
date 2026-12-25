package nook.feature.watch

import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import nook.core.designsystem.component.NookAlertDialog
import nook.core.designsystem.component.NookIcon
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import java.util.Locale

/** One row of a choice list. */
internal class Choice(val label: String, val selected: Boolean, val onPick: () -> Unit)

/** A list dialog in sections; its window follows the activity's screenshot policy (ADR-059). */
@Composable
internal fun ChoiceDialog(title: String, sections: List<Pair<String?, List<Choice>>>, onDismiss: () -> Unit) {
    NookAlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.Inherit),
        containerColor = Nook.colors.surfaceRaised,
        title = { Text(title, style = Nook.type.title, color = Nook.colors.textPrimary) },
        text = {
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                sections.forEach { (heading, choices) ->
                    heading?.let {
                        Text(
                            it,
                            style = Nook.type.label,
                            color = Nook.colors.textSecondary,
                            modifier = Modifier.padding(top = Nook.spacing.sm, bottom = Nook.spacing.xxs),
                        )
                    }
                    choices.forEach { choice -> ChoiceRow(choice) }
                }
            }
        },
        confirmButton = { NookQuietButton(stringResource(R.string.watch_done), onDismiss) },
    )
}

@Composable
private fun ChoiceRow(choice: Choice) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .background(if (choice.selected) Nook.colors.surface else Nook.colors.surfaceRaised, Nook.shapes.input)
            .selectable(selected = choice.selected, role = Role.RadioButton, onClick = choice.onPick)
            .padding(horizontal = Nook.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
    ) {
        Text(choice.label, style = Nook.type.body, color = Nook.colors.textPrimary, modifier = Modifier.weight(1f))
        if (choice.selected) NookIcon(NookIcons.Check, tint = Nook.colors.us, size = 20.dp)
    }
}

/**
 * Audio and subtitle tracks of this phone's copy (FR-WATCH-5): the choice is local and never sent. Embedded
 * subtitles render in the player's own subtitle layer.
 */
@OptIn(UnstableApi::class)
@Composable
internal fun TracksDialog(player: WatchPlayer, onDismiss: () -> Unit) {
    // Bumped after each choice so the list re-reads the player's selection.
    var version by remember { mutableIntStateOf(0) }
    val exo = player.exo
    val tracks = remember(version) { exo.currentTracks }
    val off = stringResource(R.string.watch_subtitles_off)
    val trackN = stringResource(R.string.watch_track_n)
    val audio = options(tracks, C.TRACK_TYPE_AUDIO, trackN)
    val text = options(tracks, C.TRACK_TYPE_TEXT, trackN)
    val subtitlesOff = exo.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT) ||
        text.none { it.selected }
    fun choose(option: TrackOption) {
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(option.type, false)
            .setOverrideForType(TrackSelectionOverride(option.group.mediaTrackGroup, option.index))
            .build()
        version++
    }
    val sections = buildList {
        if (audio.isNotEmpty()) {
            add(stringResource(R.string.watch_audio) to audio.map { Choice(it.label, it.selected) { choose(it) } })
        }
        val subtitleChoices = listOf(
            Choice(off, subtitlesOff) {
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .build()
                version++
            },
        ) + text.map { Choice(it.label, it.selected && !subtitlesOff) { choose(it) } }
        add(stringResource(R.string.watch_subtitles) to subtitleChoices)
    }
    ChoiceDialog(stringResource(R.string.watch_tracks), sections, onDismiss)
}

private class TrackOption(
    val type: Int,
    val group: Tracks.Group,
    val index: Int,
    val label: String,
    val selected: Boolean,
)

@OptIn(UnstableApi::class)
private fun options(tracks: Tracks, type: Int, trackN: String): List<TrackOption> {
    var n = 0
    return tracks.groups.filter { it.type == type }.flatMap { group ->
        (0 until group.length).filter { group.isTrackSupported(it) }.map { index ->
            n++
            TrackOption(
                type,
                group,
                index,
                label(group.getTrackFormat(index), trackN.format(n)),
                group.isTrackSelected(index)
            )
        }
    }
}

/** "English", "English · Commentary", "Français · 5.1"; the format's own label when it has one. */
private fun label(format: Format, fallback: String): String {
    val language = format.language?.takeIf { it.isNotBlank() && it != C.LANGUAGE_UNDETERMINED }?.let { tag ->
        Locale.forLanguageTag(tag).getDisplayName(Locale.getDefault()).ifBlank { tag }
    }
    val name = WatchNames.clean(format.label.orEmpty()).takeIf { it.isNotEmpty() }
    val channels = when (format.channelCount) {
        SURROUND_6 -> "5.1"
        SURROUND_8 -> "7.1"
        else -> null
    }
    return listOfNotNull(language ?: name ?: fallback, name.takeIf { language != null && it != language }, channels)
        .joinToString(" · ")
}

private const val SURROUND_6 = 6
private const val SURROUND_8 = 8
