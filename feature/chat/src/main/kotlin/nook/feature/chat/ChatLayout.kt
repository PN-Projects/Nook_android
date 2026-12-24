package nook.feature.chat

import nook.core.storage.db.MessageState
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs

/**
 * How one row of the conversation is drawn (ADR-074 item 4), worked out from its neighbours.
 *
 * @property tail the last bubble of a run: it carries the tail.
 * @property runTop the first bubble of a run: more space above it, a full corner on the author's side.
 * @property day set on the oldest row of a day: the date pill goes above it.
 */
internal data class RowShape(val tail: Boolean, val runTop: Boolean, val day: LocalDate?)

/**
 * The shapes of [items] (newest first, as the list holds them), in one pass: O(n) time, O(n) space, n bounded by the
 * loaded window. A run is consecutive bubbles of one author with at most [RUN_GAP_MILLIS] between neighbours; a local
 * line (ADR-072) or a new day breaks it.
 */
internal fun rowShapes(items: List<ChatItem>, zone: ZoneId): List<RowShape> {
    if (items.isEmpty()) return emptyList()
    val days = items.map { Instant.ofEpochMilli(it.timeMillis).atZone(zone).toLocalDate() }
    return items.indices.map { i ->
        val newer = items.getOrNull(i - 1)
        val older = items.getOrNull(i + 1)
        val joinsNewer = newer != null && sameRun(items[i], newer) && days[i] == days[i - 1]
        val joinsOlder = older != null && sameRun(items[i], older) && days[i] == days[i + 1]
        RowShape(
            tail = !joinsNewer,
            runTop = !joinsOlder,
            day = days[i].takeIf { older == null || days[i + 1] != it },
        )
    }
}

private fun sameRun(a: ChatItem, b: ChatItem): Boolean =
    !a.system && !b.system && a.mine == b.mine && abs(a.timeMillis - b.timeMillis) <= RUN_GAP_MILLIS

/** Partner messages loaded and not yet read here: the jump-to-newest badge. O(n). */
internal fun unreadCount(items: List<ChatItem>): Int =
    items.count { !it.mine && !it.system && it.state != MessageState.Read }

/** Neighbours further apart than this start a new run (ADR-074 item 4). */
internal const val RUN_GAP_MILLIS = 2 * 60 * 1000L
