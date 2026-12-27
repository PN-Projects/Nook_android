package nook.feature.chat.pins

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import nook.core.designsystem.component.NookEmptyState
import nook.core.designsystem.component.NookIconButton
import nook.core.designsystem.component.NookListRow
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.component.NookTopBar
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import nook.core.storage.db.Direction
import nook.core.storage.db.MessageKind
import nook.core.storage.db.StarredRow
import nook.feature.chat.R
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** Which page over the conversation is open (ADR-108). */
enum class MarksPage { Pinned, Starred }

/**
 * Pin, Unpin, Star and Unstar in a message's action card (ADR-108): [pinned] and [starred] are the identifiers marked
 * now, so the card offers the right one of each.
 */
class MarkMenu(
    val pinned: Set<String>,
    val starred: Set<String>,
    val onPin: (id: String, pin: Boolean) -> Unit,
    val onStar: (id: String, star: Boolean) -> Unit,
)

/** What the pinned bar and pages may do. */
class PinActions(
    /** Jump to the message, lighting it briefly. */
    val onJump: (String) -> Unit,
    val onUnpin: (String) -> Unit,
    val onShowAll: () -> Unit,
)

/**
 * The slim pinned bar under the conversation's header (ADR-108, UX_SPEC.md section 3.6): the shown pin's one-line
 * preview and, with more than one, "2 of 3". A tap jumps to that message and moves on to the next older pin (after
 * the oldest, back to the newest); the button at the end lists them all. Nothing shows without pins.
 */
@Composable
fun PinnedBar(pins: List<PinnedRow>, actions: PinActions) {
    if (pins.isEmpty()) return
    var position by rememberSaveable { mutableIntStateOf(0) }
    val index = position.coerceIn(0, pins.lastIndex)
    val current = pins[index]
    val label = stringResource(R.string.chat_pinned_label)
    val heading = if (pins.size > 1) {
        label + " · " + stringResource(R.string.chat_pinned_position, index + 1, pins.size)
    } else {
        label
    }
    Row(
        Modifier
            .fillMaxWidth()
            .background(Nook.colors.surface)
            .heightIn(min = Nook.spacing.minTouchTarget)
            .clickable(onClickLabel = stringResource(R.string.chat_pinned_open), role = Role.Button) {
                actions.onJump(current.messageId)
                position = (index + 1) % pins.size
            }
            .padding(start = Nook.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
    ) {
        Box(
            Modifier
                .width(ACCENT_WIDTH)
                .height(ACCENT_HEIGHT)
                .background(Nook.colors.us, Nook.shapes.pill),
        )
        Column(Modifier.weight(1f).padding(vertical = Nook.spacing.xxs)) {
            Text(
                heading,
                style = Nook.type.caption,
                color = Nook.colors.us,
                maxLines = 1,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            Text(
                previewText(current.preview),
                style = Nook.type.body,
                color = Nook.colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        NookIconButton(NookIcons.Rows, stringResource(R.string.chat_pinned_show_all), onClick = actions.onShowAll)
    }
}

/** Every pin, newest first; a tap jumps to its message, the button at the end unpins it on both phones. */
@Composable
fun PinnedPage(pins: List<PinnedRow>, actions: PinActions, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    MarksScaffold(
        title = stringResource(R.string.chat_pinned_title),
        subtitle = pluralStringResource(R.plurals.chat_pinned_count, pins.size, pins.size),
        onBack = onBack,
    ) {
        if (pins.isEmpty()) {
            item {
                NookEmptyState(
                    stringResource(R.string.chat_pinned_empty_title),
                    stringResource(R.string.chat_pinned_footer),
                )
            }
            return@MarksScaffold
        }
        items(pins, key = { it.messageId }) { pin ->
            NookListRow(
                title = previewText(pin.preview),
                supporting = stringResource(
                    if (pin.byPartner) R.string.chat_pinned_by_partner else R.string.chat_pinned_by_you,
                ),
                icon = NookIcons.Pin,
                onClick = { actions.onJump(pin.messageId) },
                trailing = {
                    NookIconButton(NookIcons.Close, stringResource(R.string.chat_unpin), onClick = {
                        actions.onUnpin(pin.messageId)
                    })
                },
            )
        }
        item { Footer(stringResource(R.string.chat_pinned_footer)) }
    }
}

/** The starred messages, newest message first; this phone only. */
@Composable
fun StarredPage(
    rows: List<StarredRow>,
    partnerName: String,
    onJump: (String) -> Unit,
    onUnstar: (String) -> Unit,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    val zone = remember { ZoneId.systemDefault() }
    val format = remember { DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT) }
    MarksScaffold(title = stringResource(R.string.chat_starred_title), subtitle = null, onBack = onBack) {
        if (rows.isEmpty()) {
            item {
                NookEmptyState(
                    stringResource(R.string.chat_starred_empty_title),
                    stringResource(R.string.chat_starred_empty),
                )
            }
            return@MarksScaffold
        }
        items(rows, key = { it.message.id }) { row ->
            val author = if (row.message.direction == Direction.Outgoing) {
                stringResource(R.string.chat_you)
            } else {
                partnerName.trim().ifEmpty { stringResource(R.string.chat_your_partner) }
            }
            // Formatted once per row, not on every recomposition.
            val time = remember(row.message.createdAt) {
                format.format(Instant.ofEpochMilli(row.message.createdAt).atZone(zone))
            }
            NookListRow(
                title = previewText(MarkRules.preview(row.message)),
                supporting = "$author · $time",
                icon = NookIcons.StarFilled,
                iconTint = Nook.colors.us,
                onClick = { onJump(row.message.id) },
                trailing = {
                    NookIconButton(NookIcons.Close, stringResource(R.string.chat_unstar), onClick = {
                        onUnstar(row.message.id)
                    })
                },
            )
        }
        item { Footer(stringResource(R.string.chat_starred_footer)) }
    }
}

/** A pin or star that did not go through: one calm line with Dismiss. */
@Composable
fun MarkProblemLine(problem: MarkProblem, onDismiss: () -> Unit) {
    val text = when (problem) {
        MarkProblem.PinsFull -> R.string.chat_problem_pins_full
        MarkProblem.StarsFull -> R.string.chat_problem_stars_full
        MarkProblem.Locked -> R.string.chat_problem_marks_locked
        MarkProblem.NotAllowed -> R.string.chat_problem_marks_not_allowed
        MarkProblem.Other -> R.string.chat_problem_marks_other
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Nook.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(text),
            style = Nook.type.caption,
            color = Nook.colors.textSecondary,
            modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
        )
        NookQuietButton(text = stringResource(R.string.media_close), onClick = onDismiss)
    }
}

/** What a pin or star shows of its message: its own line, its kind, or only "Pinned message". */
@Composable
fun previewText(preview: MarkPreview): String = when (preview) {
    is MarkPreview.Text -> preview.text
    is MarkPreview.Media -> stringResource(kindLabel(preview.kind))
    MarkPreview.Hidden, MarkPreview.Deleted -> stringResource(R.string.chat_pinned_label)
    MarkPreview.Missing -> stringResource(R.string.chat_pinned_missing)
}

internal fun kindLabel(kind: MessageKind): Int = when (kind) {
    MessageKind.Photo -> R.string.media_photo
    MessageKind.Video -> R.string.media_video
    MessageKind.VoiceNote -> R.string.media_voice
    MessageKind.File -> R.string.chat_kind_file
    MessageKind.Sticker -> R.string.chat_kind_sticker
    MessageKind.Text, MessageKind.System -> R.string.chat_pinned_label
}

@Composable
private fun MarksScaffold(
    title: String,
    subtitle: String?,
    onBack: () -> Unit,
    content: LazyListScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize().background(Nook.colors.background)) {
        NookTopBar(
            title = title,
            subtitle = subtitle,
            onBack = onBack,
            backLabel = stringResource(R.string.chat_back),
        )
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = WindowInsets.navigationBars.asPaddingValues(),
            content = content,
        )
    }
}

@Composable
private fun Footer(text: String) {
    Text(
        text,
        style = Nook.type.caption,
        color = Nook.colors.textSecondary,
        modifier = Modifier.fillMaxWidth().padding(Nook.spacing.md),
    )
}

private val ACCENT_WIDTH = 3.dp
private val ACCENT_HEIGHT = 32.dp
