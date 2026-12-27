package nook.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import nook.core.designsystem.theme.Nook
import nook.core.storage.db.MessageState
import kotlin.math.min

/**
 * Where the "New messages" divider sits in the conversation (ADR-122, UX_SPEC.md section 3.6): above the oldest partner
 * message that was unread when the conversation opened. Reading the messages does not move it (they turn Read a moment
 * after the conversation opens, and the divider is there to show where the reading started). Sending something clears
 * it, as replying means the person has caught up. When it is clear and new partner messages arrive while the person
 * is scrolled away from the newest, it is set above the oldest unread one.
 *
 * Pure and immutable so the rules are JVM tests; [step] is O(n) in the loaded window, and only when the window
 * changes.
 */
internal data class UnreadDivider(
    /** The message the divider sits above, or null for none. */
    val anchor: String? = null,
    /** Whether the first window with messages has been seen. */
    val seeded: Boolean = false,
    /** The newest message id at the last step, to tell a new arrival from a re-read window. */
    val newestId: String? = null,
) {
    /** The next divider for a new window [items] (newest first); [away] is whether the list is off its newest rows. */
    fun step(items: List<ChatItem>, away: Boolean): UnreadDivider {
        val newest = items.firstOrNull() ?: return this
        return when {
            !seeded -> UnreadDivider(oldestUnreadId(items), seeded = true, newestId = newest.id)
            newest.id == newestId -> this
            newest.mine -> copy(anchor = null, newestId = newest.id)
            anchor == null && away -> copy(anchor = oldestUnreadId(items), newestId = newest.id)
            else -> copy(newestId = newest.id)
        }
    }

    companion object {
        /** The oldest partner message not yet read here in [items] (newest first), or null. O(n). */
        fun oldestUnreadId(items: List<ChatItem>): String? =
            items.lastOrNull { !it.mine && !it.system && it.state != MessageState.Read }?.id
    }
}

/**
 * Swipe to reply's feel (ADR-122): the bubble follows the finger one to one up to the reply point, then with
 * resistance (a rubber band) up to its limit, so the point where the reply arms is felt as well as heard (the haptic
 * tick). Pure, O(1), monotone in [raw] and bounded to 0..[limit].
 */
internal object SwipeFeel {
    /** Past the reply point the bubble moves this much per pixel of finger travel. */
    const val RESISTANCE = 0.35f

    fun resist(raw: Float, trigger: Float, limit: Float): Float {
        if (raw.isNaN() || raw <= 0f) return 0f
        if (raw <= trigger) return min(raw, limit)
        return min(trigger + (raw - trigger) * RESISTANCE, limit)
    }

    /** Finger travel towards the reply side: rightwards in left-to-right layouts, leftwards in right-to-left ones. */
    fun towardsReply(delta: Float, rtl: Boolean): Float = if (rtl) -delta else delta
}

/** The jump-to-newest badge's text (ADR-122): the count, or "99+" beyond [MAX_JUMP_BADGE]; null for none. O(1). */
internal fun jumpBadgeText(unread: Int): String? = when {
    unread <= 0 -> null
    unread > MAX_JUMP_BADGE -> "$MAX_JUMP_BADGE+"
    else -> unread.toString()
}

internal const val MAX_JUMP_BADGE = 99

/**
 * The "New messages" divider (ADR-122): a full-width band with a centred label, as messengers draw it. A heading for
 * TalkBack, so a person using headings navigation lands where the unread messages start.
 */
@Composable
internal fun UnreadDividerLine() {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(vertical = Nook.spacing.xs)
            .background(Nook.colors.surface),
        contentAlignment = Alignment.Center,
    ) {
        Row(horizontalArrangement = Arrangement.Center, modifier = Modifier.padding(vertical = Nook.spacing.xxs)) {
            Text(
                stringResource(R.string.chat_new_messages),
                style = Nook.type.label,
                color = Nook.colors.textSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { heading() },
            )
        }
    }
}
