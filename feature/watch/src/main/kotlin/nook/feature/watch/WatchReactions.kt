package nook.feature.watch

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import nook.core.designsystem.component.NookIconButton
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.reaction.FloatingReactions
import nook.core.designsystem.reaction.rememberReactionStage
import nook.core.designsystem.theme.Nook
import nook.core.designsystem.theme.inkOn
import nook.core.designsystem.R as DesignR

/**
 * Floats the film's reactions over the picture, under the controls (FR-WATCH-7, ADR-090). Collects only while the
 * player is composed: a reaction that arrives while nobody is looking is simply missed (live only).
 */
@Composable
internal fun WatchReactionLayer(viewModel: WatchViewModel) {
    val stage = rememberReactionStage()
    LaunchedEffect(viewModel) {
        viewModel.reactions.collect { reaction -> stage.add(reaction.kind.id, reaction.mine, reaction.position) }
    }
    FloatingReactions(stage, Modifier.fillMaxSize())
}

/** The reactions toggle in the player's top bar; filled while the tray is open. */
@Composable
internal fun WatchReactionToggle(open: Boolean, onToggle: () -> Unit) {
    NookIconButton(
        icon = NookIcons.Smile,
        label = stringResource(if (open) DesignR.string.reaction_tray_close else DesignR.string.reaction_tray_open),
        onClick = onToggle,
        tint = if (open) inkOn(Nook.colors.onMedia) else Nook.colors.onMedia,
        container = if (open) Nook.colors.onMedia else null,
    )
}
