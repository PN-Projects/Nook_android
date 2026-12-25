package nook.core.designsystem.component

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import nook.core.designsystem.theme.Nook

/**
 * An icon-only button (ADR-074 item 3): a round target of at least 48 dp, the icon at [iconSize], and [label] as the
 * TalkBack label (the icon itself is decoration). [container] fills the circle when given (call controls); without
 * it the button is bare, as in headers and the composer. Disabled buttons dim to the secondary text colour.
 * [onLongClick], when given, is a second action offered to TalkBack under [longClickLabel] (ADR-096: the call
 * buttons' long press opens the call modes).
 */
@Composable
fun NookIconButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tint: Color = Nook.colors.textPrimary,
    container: Color? = null,
    size: Dp = Nook.spacing.minTouchTarget,
    iconSize: Dp = ICON_SIZE,
    onLongClick: (() -> Unit)? = null,
    longClickLabel: String? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val press = if (onLongClick == null) {
        Modifier.clickable(
            interactionSource = interaction,
            indication = ripple(bounded = true),
            enabled = enabled,
            role = Role.Button,
            onClick = onClick,
        )
    } else {
        Modifier.combinedClickable(
            interactionSource = interaction,
            indication = ripple(bounded = true),
            enabled = enabled,
            role = Role.Button,
            onLongClickLabel = longClickLabel,
            onLongClick = onLongClick,
            onClick = onClick,
        )
    }
    Box(
        modifier = modifier
            .sizeIn(minWidth = Nook.spacing.minTouchTarget, minHeight = Nook.spacing.minTouchTarget)
            .size(size)
            .clip(CircleShape)
            .then(if (container != null) Modifier.background(container) else Modifier)
            .then(press)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (enabled) tint else Nook.colors.textSecondary,
            modifier = Modifier.size(iconSize),
        )
    }
}

/** A decorative icon (its meaning is in the text beside it), tinted by the caller. */
@Composable
fun NookIcon(
    icon: ImageVector,
    modifier: Modifier = Modifier,
    tint: Color = Nook.colors.textPrimary,
    size: Dp = ICON_SIZE,
) {
    Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = modifier.size(size))
}

private val ICON_SIZE = 24.dp
