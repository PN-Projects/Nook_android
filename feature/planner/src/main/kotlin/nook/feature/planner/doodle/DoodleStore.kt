package nook.feature.planner.doodle

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.chat.MessageId
import nook.core.shared.SharedEngine
import nook.core.shared.SharedLimits
import nook.core.shared.SharedWriter

/**
 * Shared doodle boards over core:shared (CLAUDE.md rule 12, ADR-115): a typed layer over one collection per board.
 * Nothing here talks to the partner: the engine carries the operations under the chat ratchet (rule 19) and merges
 * them, offline edits included.
 *
 * Conflict rules (PROTOCOL.md section 12.4 underneath): a board's strokes are an add-wins set. Each stroke is added
 * once under a fresh identifier and never edited, so two phones drawing at once never conflict, and a stroke drawn
 * while the other phone clears the board stays (it was not there to be cleared). Undo and Clear are Removes. The
 * header is re-asserted with every stroke, so drawing on a board the partner deleted meanwhile keeps the board.
 *
 * Cost: reading a board decodes only new strokes ([StrokeDecoder]); a write reads the board once, O(n) for n items
 * (at most [DoodleLimits.readLimit]), and writes one engine transaction of at most [SharedLimits.MAX_CHANGE_OPS]
 * operations. Clear removes n strokes in ⌈n / 64⌉ transactions after one read. Local writes are serialized, so a
 * bound checked before a write holds, and each waits at most [WRITE_TIMEOUT_MILLIS] (STORAGE_IO).
 */
class DoodleStore(private val engine: SharedEngine, private val limits: DoodleLimits = DoodleLimits()) {
    private val writes = Mutex()
    private val ids = Any()
    private var lastId: MessageId? = null

    /** The places (1 to 10) that hold a board, ascending. Reads one item of each of the ten collections. */
    val boards: Flow<List<Int>> = combine(
        DoodleCollections.places.map { place ->
            engine.items(DoodleCollections.board(place), 1).map { items -> place.takeIf { items.isNotEmpty() } }
        },
    ) { places -> places.filterNotNull() }.distinctUntilChanged()

    /**
     * Board [place] as the screen shows it; each collector decodes with its own cache. Every read also raises the
     * floor for [newStrokeId] to this phone's newest stroke on the board, so the floor survives a process restart.
     */
    fun board(place: Int): Flow<BoardSnapshot> = flow {
        val decoder = StrokeDecoder(place, limits)
        emitAll(
            engine.items(DoodleCollections.board(place), limits.readLimit).map { items ->
                decoder.snapshot(items).also { raiseFloor(it.count.lastMine) }
            },
        )
    }

    /**
     * A fresh identifier for a stroke not yet saved. The screen takes one per stroke and passes it to every retry, so
     * a write that committed but was reported failed (a timeout) never adds the stroke twice.
     *
     * This phone's own strokes sort in the order they were drawn, even within one millisecond or after the clock
     * stepped back, so Undo finds the newest (the ULID monotonic rule, MessageId.successor). The floor is the last
     * identifier given out here and this phone's newest stroke on every board read since the store was made (the
     * screen reads a board before it can be drawn on), so a restart with the clock set back keeps the order too.
     */
    fun newStrokeId(): MessageId = synchronized(ids) {
        val fresh = engine.newItemId()
        val previous = lastId
        val id = if (previous != null && fresh <= previous) MessageId.successor(previous) ?: fresh else fresh
        lastId = id
        id
    }

    /** Raises the [newStrokeId] floor to [mine], one of this phone's stored strokes. O(1). */
    private fun raiseFloor(mine: MessageId?) {
        if (mine == null) return
        synchronized(ids) {
            val previous = lastId
            if (previous == null || mine > previous) lastId = mine
        }
    }

    /** Makes a board in the lowest free place and returns it; PLATFORM_RESOURCE_EXHAUSTED when all ten are taken. */
    suspend fun createBoard(): Outcome<Int> = write {
        val taken = boards.first()
        val place = DoodleCollections.places.firstOrNull { it !in taken } ?: throw Stop(NO_ROOM)
        change(place) { assertHeader() }
        place
    }

    /**
     * Adds [stroke] to board [place] as [id]. Idempotent on [id]. PLATFORM_RESOURCE_EXHAUSTED when the board is full
     * ([DoodleLimits]: strokes or bytes), PROTOCOL_OVERSIZE for a stroke the codec refuses.
     */
    suspend fun addStroke(place: Int, id: MessageId, stroke: Stroke): Outcome<Unit> {
        val bytes = when (val encoded = StrokeCodec.encode(stroke)) {
            is Outcome.Failure -> return encoded
            is Outcome.Success -> encoded.value
        }
        return write {
            val count = count(place)
            val full = count.present >= limits.maxStrokes || count.bytes + bytes.size > limits.maxBoardBytes
            change(place) {
                when {
                    item(id) != null -> Unit
                    full -> throw Stop(NO_ROOM)
                    else -> {
                        assertHeader()
                        add(id, DoodleCollections.ITEM_STROKE)
                        setValue(id, bytes)
                    }
                }
            }
        }
    }

    /** Removes this phone's newest stroke on board [place]; false when there is none of its own. */
    suspend fun undo(place: Int): Outcome<Boolean> = write {
        val last = count(place).lastMine ?: return@write false
        var removed = false
        change(place) {
            // Checked again inside the transaction: only a stroke whose value this phone wrote (ADR-115 item 5).
            val found = item(last)
            if (found?.type == DoodleCollections.ITEM_STROKE && BoardCount.isMine(found, found.value)) {
                remove(last)
                removed = true
            }
        }
        removed
    }

    /**
     * Removes every stroke on board [place] that this phone holds now, in transactions of [CLEAR_BATCH] after one
     * read, and returns how many. Strokes the partner draws meanwhile stay (add-wins). Not atomic: a phone stopped
     * half way keeps the rest, and Clear can simply be asked again.
     */
    suspend fun clear(place: Int): Outcome<Int> = write(CLEAR_TIMEOUT_MILLIS) { removeStrokes(place) }

    /** Clears board [place] and removes its header, which frees the place. */
    suspend fun deleteBoard(place: Int): Outcome<Unit> = write(CLEAR_TIMEOUT_MILLIS) {
        removeStrokes(place)
        change(place) {
            if (item(DoodleCollections.HEADER)?.type == DoodleCollections.ITEM_BOARD) remove(DoodleCollections.HEADER)
        }
    }

    // ---- Inside the write lock ---------------------------------------------------------------------------------

    private suspend fun removeStrokes(place: Int): Int {
        var removed = 0
        count(place).strokes.chunked(CLEAR_BATCH).forEach { batch ->
            change(place) {
                batch.forEach { id ->
                    if (item(id)?.type == DoodleCollections.ITEM_STROKE) {
                        remove(id)
                        removed++
                    }
                }
            }
        }
        return removed
    }

    private suspend fun count(place: Int): BoardCount =
        BoardCount.of(engine.items(DoodleCollections.board(place), limits.readLimit).first())
            .also { raiseFloor(it.lastMine) }

    private fun SharedWriter.assertHeader() {
        val header = item(DoodleCollections.HEADER)
        when {
            header == null -> {
                add(DoodleCollections.HEADER, DoodleCollections.ITEM_BOARD)
                setValue(DoodleCollections.HEADER, DoodleCollections.HEADER_VALUE)
            }
            // An identifier the partner made collide with a stroke: refused, nothing written.
            header.type != DoodleCollections.ITEM_BOARD -> throw Stop(ErrorCode.PROTOCOL_INVALID_FIELD)
        }
    }

    /** One engine transaction on board [place]; a failure stops the write with its code. */
    private suspend fun change(place: Int, block: SharedWriter.() -> Unit) {
        // A Stop thrown by [block] rolls the transaction back and passes through to [write].
        val result = engine.change(DoodleCollections.board(place), block = block)
        if (result is Outcome.Failure) throw Stop(result.error.code)
    }

    /** Serialized and bounded in time; a [Stop] becomes its typed failure. */
    private suspend fun <T> write(timeout: Long = WRITE_TIMEOUT_MILLIS, block: suspend () -> T): Outcome<T> =
        withTimeoutOrNull(timeout) {
            writes.withLock {
                try {
                    Outcome.Success(block())
                } catch (stop: Stop) {
                    failure(stop.code)
                }
            }
        } ?: failure(ErrorCode.STORAGE_IO)

    // Thrown inside a change's transaction so that it rolls back, and out of a write to end it.
    private class Stop(val code: ErrorCode) : RuntimeException(null, null, false, false)

    companion object {
        /** A write waits at most this long for the lock and storage. */
        const val WRITE_TIMEOUT_MILLIS = 10_000L

        /** Clear and Delete run up to ⌈4,001 / 64⌉ transactions. */
        const val CLEAR_TIMEOUT_MILLIS = 60_000L

        /** Removes per transaction: the engine's bound on one change. */
        const val CLEAR_BATCH = SharedLimits.MAX_CHANGE_OPS

        private val NO_ROOM = ErrorCode.PLATFORM_RESOURCE_EXHAUSTED
    }
}
