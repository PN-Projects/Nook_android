package nook.feature.planner.doodle

import nook.core.common.result.Outcome
import nook.core.protocol.chat.MessageId
import nook.core.shared.CollectionItem

/**
 * One stroke on a board: its item identifier, the stroke, and [mine], whether this phone wrote it. [mine] comes from
 * the engine's authenticated author of the value (`CollectionItem.valueByPartner`), never from the bytes, so the
 * partner can never make a stroke look like this person's (ADR-115 item 3). Content: [toString] is redacted.
 */
class DoodleStroke(val id: MessageId, val stroke: Stroke, val mine: Boolean) {
    override fun equals(other: Any?): Boolean =
        other is DoodleStroke && other.id == id && other.stroke == stroke && other.mine == mine

    override fun hashCode(): Int = (id.hashCode() * HASH + stroke.hashCode()) * HASH + mine.hashCode()

    override fun toString(): String = "DoodleStroke(redacted)"

    private companion object {
        const val HASH = 31
    }
}

/**
 * What a board holds, counted for the bounds without decoding: [present] stroke items (unreadable ones included),
 * their value bytes, whether the header is there, and this phone's newest stroke (by identifier, which starts with
 * its creation time) for Undo. O(n) for n items read.
 *
 * A stroke counts as this phone's only when it has a value and this phone wrote that value (ADR-115 items 3 and 5).
 * An item with no value has no authenticated author (the engine reports such an item as not the partner's), so the
 * partner could otherwise Add an empty stroke item under a far-future identifier and steer Undo to it.
 */
class BoardCount(
    val present: Int,
    val bytes: Long,
    val hasHeader: Boolean,
    val lastMine: MessageId?,
    /** Every present stroke, for Clear (at most the read limit). */
    val strokes: List<MessageId>,
) {
    /** The board exists: made empty (a header) or drawn on. */
    val exists: Boolean get() = hasHeader || present > 0

    /** Counts items one at a time, from values the caller already read (each `CollectionItem.value` read copies). */
    class Builder {
        private var bytes = 0L
        private var header = false
        private var lastMine: MessageId? = null
        private val strokes = ArrayList<MessageId>()

        /** Adds [item], whose value is [value] (read once by the caller; ignored for items that are not strokes). */
        fun add(item: CollectionItem, value: ByteArray?) {
            when (item.type) {
                DoodleCollections.ITEM_BOARD -> header = header || item.id == DoodleCollections.HEADER
                DoodleCollections.ITEM_STROKE -> {
                    strokes += item.id
                    bytes += value?.size ?: 0
                    val newer = lastMine.let { it == null || item.id > it }
                    if (isMine(item, value) && newer) lastMine = item.id
                }
            }
        }

        fun build(): BoardCount = BoardCount(strokes.size, bytes, header, lastMine, strokes)
    }

    companion object {
        fun of(items: List<CollectionItem>): BoardCount {
            val builder = Builder()
            for (item in items) builder.add(item, if (item.type == DoodleCollections.ITEM_STROKE) item.value else null)
            return builder.build()
        }

        /** A stroke this phone may undo: it has a value, and this phone wrote it. */
        fun isMine(item: CollectionItem, value: ByteArray?): Boolean = value != null && !item.valueByPartner
    }
}

/**
 * A board as the screen shows it (ADR-115): [strokes] in drawing order (identifier order, the same on both phones),
 * readable ones only, at most [DoodleLimits.maxShownStrokes]; [count] what the bounds see.
 */
class BoardSnapshot(
    val place: Int,
    val strokes: List<DoodleStroke>,
    val count: BoardCount,
    private val limits: DoodleLimits,
) {
    /** True when [DoodleStore.addStroke] would not refuse for the count (a stroke's own bytes are checked then). */
    val canDraw: Boolean get() = count.present < limits.maxStrokes && count.bytes < limits.maxBoardBytes

    val canUndo: Boolean get() = count.lastMine != null

    override fun toString(): String = "BoardSnapshot($place, ${strokes.size} strokes)"
}

/**
 * Decodes one board's items into [BoardSnapshot]s, keeping each stroke decoded once: a stroke whose value bytes are
 * unchanged since the last read is reused, so a new snapshot costs O(n) comparisons of small arrays and decodes only
 * new strokes; each value is read (copied) once per snapshot, and the count is made in the same pass. The cache holds
 * only the last read's strokes (at most the read limit). Not thread-safe: one per collector.
 */
class StrokeDecoder(private val place: Int, private val limits: DoodleLimits) {
    private class Cached(val bytes: ByteArray, val stroke: Stroke?)

    private var cache: Map<MessageId, Cached> = emptyMap()

    fun snapshot(items: List<CollectionItem>): BoardSnapshot {
        val next = HashMap<MessageId, Cached>()
        val strokes = ArrayList<DoodleStroke>()
        val count = BoardCount.Builder()
        for (item in items) {
            // Read once: each read of a value copies it, and a full board holds megabytes of them.
            val value = if (item.type == DoodleCollections.ITEM_STROKE) item.value else null
            count.add(item, value)
            val bytes = value ?: continue
            val known = cache[item.id]?.takeIf { it.bytes.contentEquals(bytes) }
            val cached = known ?: Cached(bytes, (StrokeCodec.decode(bytes) as? Outcome.Success)?.value)
            next[item.id] = cached
            val stroke = cached.stroke
            if (stroke != null && strokes.size < limits.maxShownStrokes) {
                strokes += DoodleStroke(item.id, stroke, !item.valueByPartner)
            }
        }
        cache = next
        return BoardSnapshot(place, strokes, count.build(), limits)
    }
}

/**
 * What the renderer needs to stay O(new strokes) (ADR-115 item 6): the strokes, and a [generation] that changes only
 * when the new list is not the old one with strokes appended (an undo, a clear, a stroke from the partner that sorts
 * before others). A renderer that baked the first k strokes of a generation draws only strokes k and on; a new
 * generation means bake again from the start.
 */
class BoardFrame(val snapshot: BoardSnapshot, val generation: Long) {
    val strokes: List<DoodleStroke> get() = snapshot.strokes
}

/**
 * Tells appends from other changes between successive snapshots. A stroke counts as unchanged only when it is the
 * same decoded object ([StrokeDecoder] reuses it while its bytes stay the same) with the same author, so a value the
 * partner rewrote also starts a new generation. O(n) per snapshot, off the main thread.
 */
class FrameTracker {
    private var previous: List<DoodleStroke> = emptyList()
    private var generation = 0L

    fun next(snapshot: BoardSnapshot): BoardFrame {
        val strokes = snapshot.strokes
        val appended = strokes.size >= previous.size && previous.indices.all { same(strokes[it], previous[it]) }
        if (!appended) generation++
        previous = strokes
        return BoardFrame(snapshot, generation)
    }

    private fun same(a: DoodleStroke, b: DoodleStroke): Boolean =
        a.id == b.id && a.stroke === b.stroke && a.mine == b.mine
}
