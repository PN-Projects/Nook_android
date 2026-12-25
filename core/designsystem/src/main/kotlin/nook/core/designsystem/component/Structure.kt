package nook.core.designsystem.component

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook

/**
 * The screen header (ADR-085): 64 dp, an optional back button, a one-line title with an optional subtitle under it,
 * and trailing [actions] (icon buttons). It draws under the status bar on the background tone, so screens read as one
 * sheet rather than a coloured bar.
 */
@Composable
fun NookTopBar(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    onBack: (() -> Unit)? = null,
    backLabel: String = "",
    actions: @Composable RowScope.() -> Unit = {},
) {
    Row(
        modifier
            .fillMaxWidth()
            .background(Nook.colors.background)
            .windowInsetsPadding(WindowInsets.statusBars)
            .height(TOP_BAR_HEIGHT)
            .padding(horizontal = Nook.spacing.xxs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) {
            NookIconButton(icon = NookIcons.Back, label = backLabel, onClick = onBack)
        } else {
            Spacer(Modifier.width(Nook.spacing.sm))
        }
        Column(
            Modifier
                .weight(1f)
                .padding(horizontal = Nook.spacing.xxs),
        ) {
            Text(
                text = title,
                style = Nook.type.title,
                color = Nook.colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() },
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = Nook.type.caption,
                    color = Nook.colors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        actions()
    }
}

/** A group heading in a list of rows: small, secondary, and a heading for TalkBack. */
@Composable
fun NookSectionHeader(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = Nook.type.label,
        color = Nook.colors.us,
        modifier = modifier
            .fillMaxWidth()
            .padding(
                start = Nook.spacing.md,
                end = Nook.spacing.md,
                top = Nook.spacing.lg,
                bottom = Nook.spacing.xs,
            )
            .semantics { heading() },
    )
}

/**
 * One row of a settings-style list (ADR-085): at least 56 dp (72 dp with a [supporting] line), an optional leading
 * icon in a 40 dp tonal circle, and a trailing slot ([NookChevron], a switch, a value). The whole row is the touch
 * target when [onClick] is given.
 */
@Composable
fun NookListRow(
    title: String,
    modifier: Modifier = Modifier,
    supporting: String? = null,
    icon: ImageVector? = null,
    iconTint: Color = Nook.colors.textPrimary,
    titleColor: Color = Nook.colors.textPrimary,
    onClick: (() -> Unit)? = null,
    trailing: @Composable (() -> Unit)? = null,
) {
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = if (supporting == null) ROW_HEIGHT else ROW_HEIGHT_TWO_LINES)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.md),
    ) {
        if (icon != null) RowIcon(icon, iconTint)
        RowText(title, supporting, titleColor, Modifier.weight(1f))
        trailing?.invoke()
    }
}

/** A row whose trailing switch and whole surface toggle [checked]; TalkBack reads it as one switch. */
@Composable
fun NookSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    supporting: String? = null,
    icon: ImageVector? = null,
    enabled: Boolean = true,
) {
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = if (supporting == null) ROW_HEIGHT else ROW_HEIGHT_TWO_LINES)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.md),
    ) {
        if (icon != null) RowIcon(icon, Nook.colors.textPrimary)
        RowText(title, supporting, Nook.colors.textPrimary, Modifier.weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Nook.colors.onAccent,
                checkedTrackColor = Nook.colors.mine,
                uncheckedThumbColor = Nook.colors.textSecondary,
                uncheckedTrackColor = Nook.colors.surfaceRaised,
                uncheckedBorderColor = Nook.colors.hairline,
            ),
        )
    }
}

/**
 * A group of rows on one rounded surface (ADR-085), with an optional [header] above it and a [footer] note below, as
 * settings lists in messengers group them. Rows inside are separated by space, not lines.
 */
@Composable
fun NookGroup(
    modifier: Modifier = Modifier,
    header: String? = null,
    footer: String? = null,
    content: @Composable () -> Unit,
) {
    Column(modifier.fillMaxWidth()) {
        if (header != null) NookSectionHeader(header)
        Column(
            Modifier
                .fillMaxWidth()
                .clip(Nook.shapes.card)
                .background(Nook.colors.surface)
                .padding(vertical = Nook.spacing.xxs),
        ) {
            content()
        }
        if (footer != null) {
            Text(
                text = footer,
                style = Nook.type.caption,
                color = Nook.colors.textSecondary,
                modifier = Modifier.padding(
                    start = Nook.spacing.md,
                    end = Nook.spacing.md,
                    top = Nook.spacing.xs,
                ),
            )
        }
    }
}

/** The trailing "opens more" mark of a list row. Decorative: the row's title says where it goes. */
@Composable
fun NookChevron() {
    NookIcon(icon = NookIcons.ChevronRight, tint = Nook.colors.textSecondary, size = CHEVRON_SIZE)
}

@Composable
private fun RowIcon(icon: ImageVector, tint: Color) {
    Box(
        Modifier
            .size(ICON_CIRCLE)
            .clip(CircleShape)
            .background(Nook.colors.surfaceRaised),
        contentAlignment = Alignment.Center,
    ) {
        NookIcon(icon = icon, tint = tint, size = ROW_ICON)
    }
}

@Composable
private fun RowText(title: String, supporting: String?, titleColor: Color, modifier: Modifier) {
    Column(modifier) {
        Text(text = title, style = Nook.type.body, color = titleColor)
        if (supporting != null) {
            Text(text = supporting, style = Nook.type.caption, color = Nook.colors.textSecondary)
        }
    }
}

private val TOP_BAR_HEIGHT = 64.dp
private val ROW_HEIGHT = 56.dp
private val ROW_HEIGHT_TWO_LINES = 72.dp
private val ICON_CIRCLE = 40.dp
private val ROW_ICON = 22.dp
private val CHEVRON_SIZE = 20.dp
