package nook.feature.planner.countdown

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nook.core.designsystem.component.NookChevron
import nook.core.designsystem.component.NookIcon
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import nook.feature.planner.R

/**
 * The next countdown in Our space (COUPLE_FEATURES.md A5, "Home screen displays the next countdown"; ADR-088): its
 * days in the countdown ring, the title, how long and when. With none ahead it is a quiet row that invites adding one.
 * The whole card opens the countdowns; TalkBack reads it as one button.
 */
@Composable
fun NextCountdownCard(viewModel: CountdownViewModel, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val ui by viewModel.state.collectAsStateWithLifecycle()
    // Nothing until the list is read, so the card never flashes "add one" over a countdown that exists.
    if (!ui.loaded) return
    val next = ui.next
    val openLabel = stringResource(R.string.countdowns_card_open)
    val base = modifier
        .fillMaxWidth()
        .clip(Nook.shapes.card)
        .background(Nook.colors.surface)
        .clickable(role = Role.Button, onClickLabel = openLabel, onClick = onOpen)
        .heightIn(min = Nook.spacing.minTouchTarget)
        .padding(Nook.spacing.md)
    if (next == null) {
        val title = stringResource(R.string.countdowns_card_empty_title)
        val hint = stringResource(R.string.countdowns_card_empty_hint)
        Row(
            base.clearAndSetSemantics {
                contentDescription = "$title. $hint"
                role = Role.Button
                onClick(openLabel) {
                    onOpen()
                    true
                }
            },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Nook.spacing.md),
        ) {
            NookIcon(NookIcons.Heart, tint = Nook.colors.us)
            Column(Modifier.weight(1f)) {
                Text(title, style = Nook.type.body, color = Nook.colors.textPrimary)
                Text(hint, style = Nook.type.caption, color = Nook.colors.textSecondary)
            }
            NookChevron()
        }
        return
    }
    val label = stringResource(R.string.countdowns_card_label)
    val left = remainingText(next.countdown, next.remaining)
    val at = whenText(next.countdown, next.remaining, ui.zone)
    val description = stringResource(R.string.countdowns_row_description, next.countdown.title, left, at)
    Row(
        base.clearAndSetSemantics {
            contentDescription = "$label. $description"
            role = Role.Button
            onClick(openLabel) {
                onOpen()
                true
            }
        },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.md),
    ) {
        CountdownRing(progress = next.remaining.ring, size = CARD_RING) { RingCentre(next, compact = false) }
        Column(Modifier.weight(1f)) {
            Text(label, style = Nook.type.caption, color = Nook.colors.us)
            Text(
                next.countdown.title,
                style = Nook.type.title,
                color = Nook.colors.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(left, style = Nook.type.label, color = Nook.colors.textPrimary)
            Text(at, style = Nook.type.caption, color = Nook.colors.textSecondary)
        }
    }
}

private val CARD_RING = 96.dp
