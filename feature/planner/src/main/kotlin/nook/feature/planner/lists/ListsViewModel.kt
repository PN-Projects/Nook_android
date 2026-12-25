package nook.feature.planner.lists

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.chat.MessageId
import javax.inject.Inject

/** The lists screens' state: the snapshot, and whether it has been read once (so an empty state is not a flash). */
data class ListsUi(val snapshot: ListsSnapshot = ListsSnapshot.EMPTY, val loaded: Boolean = false)

/**
 * Shared lists (FR-LD-9, ADR-094): the overview, a list's items, and the new-list panel with templates. Every write
 * goes through [ListStore]; a failure is kept as a code for calm copy until dismissed or the next success.
 *
 * New lists and items take one identifier per attempt and keep it until it succeeds, so a retry after a timed-out
 * write that did commit never creates anything twice.
 */
@HiltViewModel
class ListsViewModel @Inject constructor(private val store: ListStore) : ViewModel() {
    val state: StateFlow<ListsUi> = store.snapshot
        .map { ListsUi(it, loaded = true) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), ListsUi())

    private val problemState = MutableStateFlow<ErrorCode?>(null)

    /** The last write that failed; cleared by [dismissProblem] or the next success. */
    val problem: StateFlow<ErrorCode?> = problemState.asStateFlow()

    private var pendingList: MessageId? = null
    private var pendingEntry: MessageId? = null

    init {
        // Items left behind by a deletion concurrent with an edit on the other phone (bounded, best effort).
        viewModelScope.launch { store.sweep() }
    }

    /** Creates a list, from a template's [items] or empty; [onDone] gets its identifier. */
    fun createList(name: String, items: List<String>, onDone: (MessageId) -> Unit) {
        val id = pendingList ?: store.newId().also { pendingList = it }
        viewModelScope.launch {
            settle(store.createList(id, name, items)) {
                pendingList = null
                onDone(it)
            }
        }
    }

    /** Forgets a new list's identifier when its panel closes, so the next one is a different list. */
    fun abandonNewList() {
        pendingList = null
    }

    fun renameList(id: MessageId, name: String, onDone: () -> Unit = {}) {
        viewModelScope.launch { settle(store.renameList(id, name)) { onDone() } }
    }

    fun deleteList(id: MessageId, onDone: () -> Unit = {}) {
        viewModelScope.launch { settle(store.deleteList(id)) { onDone() } }
    }

    /** Appends [text] to [list]; [onDone] runs only once it is saved (the field is then cleared). */
    fun addEntry(list: MessageId, text: String, onDone: () -> Unit) {
        val id = pendingEntry ?: store.newId().also { pendingEntry = it }
        viewModelScope.launch {
            settle(store.addEntry(list, id, text)) {
                pendingEntry = null
                onDone()
            }
        }
    }

    fun editEntry(id: MessageId, text: String, onDone: () -> Unit) {
        viewModelScope.launch { settle(store.editEntry(id, text)) { onDone() } }
    }

    fun setChecked(id: MessageId, checked: Boolean) {
        viewModelScope.launch { settle(store.setChecked(id, checked)) {} }
    }

    /** One place up (-1) or down (+1). */
    fun move(list: MessageId, id: MessageId, step: Int) {
        viewModelScope.launch { settle(store.moveBy(list, id, step)) {} }
    }

    fun removeEntry(id: MessageId) {
        viewModelScope.launch { settle(store.removeEntry(id)) {} }
    }

    fun dismissProblem() {
        problemState.value = null
    }

    private inline fun <T> settle(outcome: Outcome<T>, onSuccess: (T) -> Unit) {
        when (outcome) {
            is Outcome.Success -> {
                problemState.value = null
                onSuccess(outcome.value)
            }
            is Outcome.Failure -> problemState.value = outcome.error.code
        }
    }

    private companion object {
        const val STOP_TIMEOUT_MILLIS = 5_000L
    }
}
