package nook.feature.call

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import nook.core.designsystem.component.NookIconButton
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.reaction.FloatingReactions
import nook.core.designsystem.reaction.ReactionTray
import nook.core.designsystem.reaction.rememberReactionStage
import nook.core.designsystem.theme.Nook
import nook.core.designsystem.theme.inkOn
import nook.core.designsystem.R as DesignR

/**
 * The reactions toggle and, when open, the tray above it (ADR-090). Lives among the call's controls, so it fades with
 * them (ADR-085); the caller shows it only while the partner can see a reaction.
 */
@Composable
internal fun CallReactionControls(
    open: Boolean,
    onToggle: () -> Unit,
    onReact: (Int) -> Unit,
    onStream: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        if (open) {
            // Six 48 dp targets fit a 360 dp phone's width; the toggle sits on its own line below them.
            ReactionTray(
                onReact = onReact,
                onStream = onStream,
                modifier = Modifier.align(Alignment.CenterHorizontally)
            )
            Spacer(Modifier.height(Nook.spacing.xs))
        }
        NookIconButton(
            icon = NookIcons.Smile,
            label = stringResource(if (open) DesignR.string.reaction_tray_close else DesignR.string.reaction_tray_open),
            onClick = onToggle,
            tint = if (open) inkOn(Nook.colors.onMedia) else Nook.colors.onMedia,
            container = if (open) Nook.colors.onMedia else Nook.colors.scrim,
        )
        Spacer(Modifier.height(Nook.spacing.xs))
    }
}

/**
 * Floats the call's reactions over the video, below the controls. Collects only while the call screen is composed:
 * a reaction that arrives while nobody is looking is simply missed (live only, ADR-090).
 */
@Composable
internal fun CallReactionLayer(viewModel: CallViewModel) {
    val stage = rememberReactionStage()
    LaunchedEffect(viewModel) {
        viewModel.reactions.collect { reaction -> stage.add(reaction.kind.id, reaction.mine, reaction.position) }
    }
    FloatingReactions(stage, Modifier.fillMaxSize())
}
