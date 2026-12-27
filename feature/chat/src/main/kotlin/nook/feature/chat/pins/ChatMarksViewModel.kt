package nook.feature.chat.pins

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.storage.db.Direction
import nook.core.storage.db.MarkedMessage
import nook.core.storage.db.StarredRow
import nook.feature.chat.ChatEngine
import javax.inject.Inject

/**
 * One pin as the pinned bar and the pinned list show it. Only pins of a message this phone holds in the current
 * pairing are among them: never a deleted one, and never one naming an earlier partner's message, an imported archive
 * row or a message not here (ADR-108 amendment, security review H1).
 */
class PinnedRow(
    val messageId: String,
    val preview: MarkPreview,
    /** Whose message it is; null when it is not on this phone. */
    val mine: Boolean?,
    val byPartner: Boolean,
) {
    override fun toString(): String = "PinnedRow($preview)"

    companion object {
        /**
         * The newest [PinLimits.MAX_PINS] pins whose message this phone holds in the current pairing, in the
         * listing's order (newest pin first). A pin whose message reads as deleted is left out at once (the keeper
         * unpins it); so is one whose message is not held in this pairing ([MarkPreview.Missing]): it is ignored,
         * takes no place among the shown pins, and shows once its message arrives. O(p) with a hash map for
         * p ≤ [PinLimits.READ].
         */
        fun of(listing: PinListing, messages: List<MarkedMessage>): List<PinnedRow> {
            val byId = messages.associateBy { it.id }
            return listing.ordered.asSequence().mapNotNull { pin ->
                val message = byId[pin.messageId]
                when (val preview = MarkRules.preview(message)) {
                    MarkPreview.Deleted, MarkPreview.Missing -> null
                    else -> PinnedRow(pin.messageId, preview, message?.direction == Direction.Outgoing, pin.byPartner)
                }
            }.take(PinLimits.MAX_PINS).toList()
        }

        /** How many of [listing]'s pins this phone holds in the current pairing: what its bound counts. O(p). */
        fun heldCount(listing: PinListing, messages: List<MarkedMessage>): Int = of(listing, messages).size
    }
}

/** A pin or star that did not go through, for one calm line. */
enum class MarkProblem { PinsFull, StarsFull, Locked, NotAllowed, Other }

/** Pins and stars for the conversation (ADR-108); each change goes through its store, lines through the chat engine. */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class ChatMarksViewModel @Inject constructor(
    private val pins: PinStore,
    private val stars: StarStore,
    marks: MarkStore,
    private val engine: ChatEngine,
) : ViewModel() {
    private val problemState = MutableStateFlow<MarkProblem?>(null)

    /** Pins newest first, with what each may show. */
    val pinned: StateFlow<List<PinnedRow>> = pinnedRows(pins.listing, marks)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_AFTER_MILLIS), emptyList())

    val starredIds: StateFlow<Set<String>> = stars.starredIds
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_AFTER_MILLIS), emptySet())

    val starred: StateFlow<List<StarredRow>> = stars.starred
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_AFTER_MILLIS), emptyList())

    val problem: StateFlow<MarkProblem?> = problemState.asStateFlow()

    fun pin(id: String) {
        viewModelScope.launch {
            when (val done = pins.pin(id)) {
                // A line only for a pin this phone wrote: pinning what is pinned already writes nothing (review L3).
                is Outcome.Success -> if (done.value) engine.notePinned()
                is Outcome.Failure -> problemState.value = problemOf(done.error.code, MarkProblem.PinsFull)
            }
        }
    }

    fun unpin(id: String) = act { pins.unpin(id) }

    fun star(id: String) {
        viewModelScope.launch {
            (stars.star(id) as? Outcome.Failure)?.let {
                problemState.value = problemOf(it.error.code, MarkProblem.StarsFull)
            }
        }
    }

    fun unstar(id: String) = act { stars.unstar(listOf(id)) }

    fun dismissProblem() {
        problemState.value = null
    }

    private fun act(block: suspend () -> Outcome<Unit>) {
        viewModelScope.launch {
            (block() as? Outcome.Failure)?.let { problemState.value = problemOf(it.error.code, MarkProblem.Other) }
        }
    }

    companion object {
        private const val STOP_AFTER_MILLIS = 5_000L

        internal fun pinnedRows(listing: Flow<PinListing>, marks: MarkStore): Flow<List<PinnedRow>> =
            listing.flatMapLatest { pins ->
                marks.observe(pins.ordered.map { it.messageId }).map { rows -> PinnedRow.of(pins, rows) }
            }

        internal fun problemOf(code: ErrorCode, full: MarkProblem): MarkProblem = when (code) {
            ErrorCode.PLATFORM_RESOURCE_EXHAUSTED -> full
            ErrorCode.STORAGE_LOCKED -> MarkProblem.Locked
            ErrorCode.PROTOCOL_INVALID_FIELD, ErrorCode.STORAGE_NOT_FOUND -> MarkProblem.NotAllowed
            else -> MarkProblem.Other
        }
    }
}
