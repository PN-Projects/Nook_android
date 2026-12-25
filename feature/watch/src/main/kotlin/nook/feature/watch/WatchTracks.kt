package nook.feature.watch

import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import nook.core.designsystem.component.NookAlertDialog
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookIcon
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import nook.feature.watch.subtitle.SubtitleDelay
import nook.feature.watch.subtitle.SubtitleProblem
import nook.feature.watch.subtitle.SubtitleUi
import java.util.Locale

/** One row of a choice list. */
internal class Choice(val label: String, val selected: Boolean, val onPick: () -> Unit)

/** A list dialog in sections; its window follows the activity's screenshot policy (ADR-059). */
@Composable
internal fun ChoiceDialog(
    title: String,
    sections: List<Pair<String?, List<Choice>>>,
    onDismiss: () -> Unit,
    extra: @Composable ColumnScope.() -> Unit = {},
) {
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
                extra()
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

/** The person's own subtitle file in the tracks dialog (ADR-105): its state and what the dialog may do with it. */
internal class OwnSubtitleChoices(
    val ui: SubtitleUi,
    val onAddFile: () -> Unit,
    val onShow: (Boolean) -> Unit,
    val onShift: (Boolean) -> Unit,
)

/**
 * Audio and subtitle tracks of this phone's copy (FR-WATCH-5): the choice is local and never sent. Embedded
 * subtitles render in the player's own subtitle layer. The Subtitles section also offers the person's own subtitle
 * file (ADR-105): "Add a subtitle file", the file once loaded, and its delay while it shows.
 */
@OptIn(UnstableApi::class)
@Composable
@Suppress("LongMethod")
internal fun TracksDialog(player: WatchPlayer, own: OwnSubtitleChoices, onDismiss: () -> Unit) {
    // Bumped after each choice so the list re-reads the player's selection.
    var version by remember { mutableIntStateOf(0) }
    val exo = player.exo
    val tracks = remember(version) { exo.currentTracks }
    val off = stringResource(R.string.watch_subtitles_off)
    val trackN = stringResource(R.string.watch_track_n)
    val audio = options(tracks, C.TRACK_TYPE_AUDIO, trackN)
    val text = options(tracks, C.TRACK_TYPE_TEXT, trackN)
    val ownShown = own.ui.shown
    val subtitlesOff = exo.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT) ||
        text.none { it.selected }
    fun choose(option: TrackOption) {
        // An embedded track replaces the own file's subtitles; audio leaves them as they are.
        if (option.type == C.TRACK_TYPE_TEXT) own.onShow(false)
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
        val ownChoice = own.ui.track?.let {
            Choice(stringResource(R.string.watch_subtitles_own), ownShown) {
                own.onShow(true)
                version++
            }
        }
        val subtitleChoices = listOf(
            Choice(off, subtitlesOff && !ownShown) {
                own.onShow(false)
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .build()
                version++
            },
        ) + text.map { Choice(it.label, it.selected && !subtitlesOff && !ownShown) { choose(it) } } +
            listOfNotNull(ownChoice)
        add(stringResource(R.string.watch_subtitles) to subtitleChoices)
    }
    ChoiceDialog(stringResource(R.string.watch_tracks), sections, onDismiss) { OwnSubtitleRows(own) }
}

/** "Add a subtitle file", a refusal in plain words, and the delay of the own file while it shows (ADR-105). */
@Composable
private fun OwnSubtitleRows(own: OwnSubtitleChoices) {
    val ui = own.ui
    if (ui.shown) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = Nook.spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
        ) {
            Text(
                stringResource(R.string.watch_subtitle_delay, SubtitleDelay.label(ui.delayMillis)),
                style = Nook.type.body,
                color = Nook.colors.textPrimary,
                modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
            )
            val earlier = stringResource(R.string.watch_subtitles_earlier)
            val later = stringResource(R.string.watch_subtitles_later)
            NookCompactButton(
                text = stringResource(R.string.watch_subtitle_step_earlier),
                onClick = { own.onShift(false) },
                enabled = ui.delayMillis > SubtitleDelay.MIN_MILLIS,
                modifier = Modifier.semantics { contentDescription = earlier },
            )
            NookCompactButton(
                text = stringResource(R.string.watch_subtitle_step_later),
                onClick = { own.onShift(true) },
                enabled = ui.delayMillis < SubtitleDelay.MAX_MILLIS,
                modifier = Modifier.semantics { contentDescription = later },
            )
        }
    }
    ui.problem?.let { problem ->
        Text(
            stringResource(problem.text()),
            style = Nook.type.caption,
            color = Nook.colors.textSecondary,
            modifier = Modifier
                .padding(top = Nook.spacing.xs)
                .semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .padding(top = Nook.spacing.xs)
            .clickable(enabled = !ui.loading, role = Role.Button, onClick = own.onAddFile)
            .padding(horizontal = Nook.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
    ) {
        NookIcon(NookIcons.File, tint = Nook.colors.textSecondary, size = 20.dp)
        Text(
            stringResource(if (ui.loading) R.string.watch_subtitles_reading else R.string.watch_subtitles_add),
            style = Nook.type.body,
            color = Nook.colors.textPrimary,
            modifier = Modifier.weight(1f),
        )
    }
}

/** One calm sentence per refusal (ADR-105). */
internal fun SubtitleProblem.text(): Int = when (this) {
    SubtitleProblem.Unreadable -> R.string.watch_subtitles_unreadable
    SubtitleProblem.Empty, SubtitleProblem.NoCues -> R.string.watch_subtitles_no_cues
    SubtitleProblem.TooLarge -> R.string.watch_subtitles_too_large
    SubtitleProblem.NotText, SubtitleProblem.LineTooLong -> R.string.watch_subtitles_not_text
    SubtitleProblem.TooManyCues -> R.string.watch_subtitles_too_many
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
