package nook.feature.planner.doodle

import nook.core.protocol.chat.MessageId
import nook.core.protocol.shared.CollectionId
import nook.core.shared.SharedLimits
import nook.core.shared.SharedType

/**
 * Shared doodle boards (ADR-115, PROTOCOL.md section 12.5, COUPLE_FEATURES.md D6). Each board is its own collection
 * of type [BOARDS], one instance per board. The instances are ten fixed places ([board] 1 to [MAX_BOARDS]) rather than
 * fresh identifiers: the engine never deletes a collection row, so a board deleted and made again reuses its place
 * instead of using up the collection quota every shared feature shares, and no index of boards is needed (a phone
 * looks at the ten places). Two boards made apart in the same free place become one board.
 *
 * The item-type set is frozen at {1, 2}: the engine refuses an Add with any other item type for this collection, so
 * a new kind of item needs a new value version or a new collection type.
 */
object DoodleCollections {
    /** Shared doodle boards (COUPLE_FEATURES.md D6). */
    const val BOARDS = 0x0206

    /** The board's header: identifier [HEADER] (all zero), value [HEADER_VALUE]. Makes an empty board exist. */
    const val ITEM_BOARD = 1

    /** One stroke: a fresh identifier (creation time first, so identifier order is drawing order), [StrokeCodec]. */
    const val ITEM_STROKE = 2

    const val MAX_BOARDS = 10

    val boardType: SharedType = SharedType(BOARDS, setOf(ITEM_BOARD, ITEM_STROKE))

    /** Sorts before every stroke identifier, so a read in identifier order sees the header first. */
    val HEADER: MessageId = checkNotNull(MessageId.fromBytes(ByteArray(MessageId.SIZE)))

    /** Version 1, nothing else: boards have no name, they are numbered by place. */
    val HEADER_VALUE: ByteArray get() = byteArrayOf(1)

    val places: IntRange = 1..MAX_BOARDS

    /** The collection of board [place] (1 to [MAX_BOARDS]): an instance of all zeros but its last byte. */
    fun board(place: Int): CollectionId {
        require(place in places) { "Invariant: board place" }
        val instance = ByteArray(CollectionId.INSTANCE_SIZE)
        instance[instance.size - 1] = place.toByte()
        return CollectionId(BOARDS, instance)
    }
}

/**
 * Bounds of doodle boards (ENGINEERING_STANDARDS: nothing unbounded; ADR-115 item 5). This phone refuses its own new
 * stroke once [maxStrokes] strokes (both partners' together) are on the board, or once the board's strokes take
 * [maxBoardBytes] (10 boards at most take 5 MiB of the engine's 32 MiB shared budget). Two phones apart may each reach
 * a bound, so up to twice as many strokes can be present; a phone shows at most [maxShownStrokes], the first in
 * identifier order, which is the same on both phones once synced.
 */
data class DoodleLimits(
    val maxStrokes: Int = DEFAULT_STROKES,
    val maxBoardBytes: Int = DEFAULT_BOARD_BYTES,
) {
    init {
        require(maxStrokes in 1..MAX_STROKES_CAP) { "Invariant: stroke bound" }
        require(maxBoardBytes in StrokeCodec.MAX_BYTES..MAX_BYTES_CAP) { "Invariant: byte bound" }
    }

    val maxShownStrokes: Int get() = maxStrokes * 2

    /** Items read per board: the header and every stroke that may be shown. */
    val readLimit: Int get() = maxShownStrokes + 1

    companion object {
        const val DEFAULT_STROKES = 2_000
        const val DEFAULT_BOARD_BYTES = 512 * 1024

        /** Both phones' strokes and the tombstones of a clear stay under the engine's item bound (10,000). */
        private const val MAX_STROKES_CAP = SharedLimits.MAX_ITEMS / 4
        private const val MAX_BYTES_CAP = 1024 * 1024
    }
}
