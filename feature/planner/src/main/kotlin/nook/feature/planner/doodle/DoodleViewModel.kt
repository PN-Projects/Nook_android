package nook.feature.planner.doodle

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import javax.inject.Inject

/** The boards overview: the places that hold a board, and whether they have been read once (no empty-state flash). */
data class BoardsUi(val places: List<Int> = emptyList(), val loaded: Boolean = false) {
    val canCreate: Boolean get() = places.size < DoodleCollections.MAX_BOARDS
}

/** The pen: an ink of the palette and a width. */
data class Pen(val ink: Int = 0, val width: PenWidth = PenWidth.Medium)

/** Why the last action did not happen, for calm copy (UX_SPEC.md 3.15). */
enum class DoodleProblem { Full, Locked, Failed }

/**
 * Shared doodle boards (COUPLE_FEATURES.md D6, ADR-115): the overview, one open board, the pen, and strokes saved but
 * not yet read back ([pending]), which the canvas draws over the baked layer so a finished stroke never blinks out
 * between finger up and the store's next read. Every write goes through [DoodleStore]; local actions run one at a
 * time in the order they were asked for ([ordered]), so Undo right after a stroke removes that stroke even while the
 * stroke is still being shaped.
 */
@HiltViewModel
@OptIn(ExperimentalCoroutinesApi::class)
class DoodleViewModel @Inject constructor(private val store: DoodleStore) : ViewModel() {
    val boards: StateFlow<BoardsUi> = store.boards
        .map { BoardsUi(it, loaded = true) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), BoardsUi())

    private val openPlace = MutableStateFlow<Int?>(null)
    private val pendingState = MutableStateFlow<List<DoodleStroke>>(emptyList())
    private val penState = MutableStateFlow(Pen())
    private val problemState = MutableStateFlow<DoodleProblem?>(null)
    private val actions = Mutex()

    /** The open board, decoded and diffed off the main thread; null while none is open or before the first read. */
    val frame: StateFlow<BoardFrame?> = openPlace
        .flatMapLatest { place ->
            if (place == null) {
                flowOf(null)
            } else {
                flow<BoardFrame?> {
                    val tracker = FrameTracker()
                    emitAll(store.board(place).map(tracker::next))
                }
            }
        }
        .onEach(::prune)
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), null)

    /** This phone's strokes being saved, newest last, at most [MAX_PENDING]. */
    val pending: StateFlow<List<DoodleStroke>> = pendingState.asStateFlow()

    val pen: StateFlow<Pen> = penState.asStateFlow()

    /** The last action that failed; cleared by [dismissProblem] or the next success. */
    val problem: StateFlow<DoodleProblem?> = problemState.asStateFlow()

    /** Opens board [place] (null: back to the overview). */
    fun open(place: Int?) {
        if (openPlace.value == place) return
        openPlace.value = place
        pendingState.value = emptyList()
        problemState.value = null
    }

    fun createBoard(onDone: (Int) -> Unit) {
        ordered { settle(store.createBoard(), onDone) }
    }

    fun choose(pen: Pen) {
        penState.value = pen
    }

    /**
     * A finished stroke: the first [count] points of [xs] and [ys], in board units; the caller hands the arrays over
     * and does not touch them again. A [StrokeShaper.preview] (O(n)) is drawn as pending in the same frame the live
     * stroke ends; [StrokeShaper.shape] then runs on [Dispatchers.Default] (O(n²) worst case, O(n log n) typically,
     * for n ≤ [LIVE_POINTS], where the canvas splits a stroke), replaces the preview, and is saved. Refused with the
     * Full problem when the board is full.
     */
    fun commit(xs: FloatArray, ys: FloatArray, count: Int) {
        val place = openPlace.value ?: return
        val pen = penState.value
        val preview = StrokeShaper.preview(pen.ink, pen.width, xs, ys, count) ?: return
        val full = frame.value?.snapshot?.canDraw == false
        if (full || pendingState.value.size >= MAX_PENDING) {
            problemState.value = if (full) DoodleProblem.Full else DoodleProblem.Failed
            return
        }
        val id = store.newStrokeId()
        pendingState.update { it + DoodleStroke(id, preview, mine = true) }
        ordered {
            val shaped = withContext(Dispatchers.Default) { StrokeShaper.shape(pen.ink, pen.width, xs, ys, count) }
            if (shaped == null) {
                // Not reached: the preview had a point, so the shape has one too.
                pendingState.update { list -> list.filter { it.id != id } }
                return@ordered
            }
            val stroke = DoodleStroke(id, shaped.stroke, mine = true)
            pendingState.update { list -> list.map { if (it.id == id) stroke else it } }
            val saved = store.addStroke(place, id, stroke.stroke)
            if (saved is Outcome.Failure) pendingState.update { list -> list.filter { it.id != id } }
            settle(saved) {}
        }
    }

    fun undo() {
        val place = openPlace.value ?: return
        ordered { settle(store.undo(place)) {} }
    }

    fun clear() {
        val place = openPlace.value ?: return
        ordered { settle(store.clear(place)) {} }
    }

    fun deleteBoard(onDone: () -> Unit) {
        val place = openPlace.value ?: return
        ordered { settle(store.deleteBoard(place)) { onDone() } }
    }

    /**
     * Runs [action] after every action asked for before it: started undispatched, so each queues on the fair [actions]
     * lock in the order of the calls, whatever the dispatcher.
     */
    private fun ordered(action: suspend () -> Unit) {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) { actions.withLock { action() } }
    }

    fun dismissProblem() {
        problemState.value = null
    }

    /** Drops pending strokes the board now holds. O(n) for n strokes, only while something is pending. */
    private fun prune(frame: BoardFrame?) {
        if (frame == null || pendingState.value.isEmpty()) return
        val held = frame.strokes.mapTo(HashSet()) { it.id }
        pendingState.update { list -> list.filter { it.id !in held } }
    }

    private inline fun <T> settle(outcome: Outcome<T>, onSuccess: (T) -> Unit) {
        when (outcome) {
            is Outcome.Success -> {
                problemState.value = null
                onSuccess(outcome.value)
            }
            is Outcome.Failure -> problemState.value = when (outcome.error.code) {
                ErrorCode.PLATFORM_RESOURCE_EXHAUSTED -> DoodleProblem.Full
                ErrorCode.STORAGE_LOCKED -> DoodleProblem.Locked
                else -> DoodleProblem.Failed
            }
        }
    }

    companion object {
        /** Raw points the canvas holds for one live stroke before it saves it and goes on with a new one. */
        const val LIVE_POINTS = 1024

        /** Strokes waiting for the store; beyond this (storage stalled) new strokes are refused. */
        const val MAX_PENDING = 64

        private const val STOP_TIMEOUT_MILLIS = 5_000L
    }
}
