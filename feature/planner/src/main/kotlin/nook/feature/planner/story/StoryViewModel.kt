package nook.feature.planner.story

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import nook.core.common.error.ErrorCode
import nook.core.common.platform.NookClock
import nook.core.common.result.Outcome
import nook.core.media.VaultCursor
import nook.core.media.VaultEntry
import nook.core.protocol.chat.MessageId
import nook.core.shared.Entry
import nook.feature.planner.countdown.LocalZone
import java.time.LocalDate
import javax.inject.Inject

/** The timeline as shown: one or more pages, newest first, and the suggestions on offer. */
data class StoryUi(
    val shown: List<Entry<Milestone>> = emptyList(),
    val more: Boolean = false,
    val loaded: Boolean = false,
    val canAdd: Boolean = false,
    val suggestions: List<StorySuggestion> = emptyList(),
) {
    override fun toString(): String = "StoryUi(${shown.size})"
}

/**
 * Our story (FR-LD-18, ADR-110): the shared timeline, paged by key ([StoryPages]), and suggestions computed on this
 * phone ([StorySuggestions]) that the person accepts or dismisses.
 */
@HiltViewModel
class StoryViewModel @Inject constructor(
    private val store: StoryStore,
    private val facts: StoryFactsSource,
    private val dismissals: StoryDismissals,
    private val photos: StoryPhotos,
    private val zones: LocalZone,
    private val clock: NookClock,
) : ViewModel() {
    private val through = MutableStateFlow<StoryCursor?>(null)
    private val known = MutableStateFlow(StoryFacts.NONE)
    private val dismissed = MutableStateFlow<Set<MilestoneSource>>(emptySet())
    private var sorted: List<Entry<Milestone>> = emptyList()
    private val suggestionIds = SuggestionIds(store::newId)

    val state: StateFlow<StoryUi> =
        combine(store.listing, through, known, dismissed) { listing, cursor, facts, gone ->
            sorted = listing.entries
            val page = StoryPages.shown(listing.entries, cursor)
            StoryUi(
                shown = page.entries,
                more = page.more,
                loaded = true,
                canAdd = listing.canAdd,
                suggestions = StorySuggestions.offer(facts, listing.taken, gone, zones.current()),
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), StoryUi())

    private val problemState = MutableStateFlow<ErrorCode?>(null)
    val problem: StateFlow<ErrorCode?> = problemState.asStateFlow()

    init {
        viewModelScope.launch {
            (facts.read() as? Outcome.Success)?.let { known.value = it.value }
            dismissed.value = dismissals.read()
        }
    }

    /** The next page: everything up to the key of its last milestone stays loaded (O(1)). */
    fun loadMore() {
        val page = StoryPages.shown(sorted, through.value)
        StoryPages.nextCursor(sorted, page)?.let { through.value = it }
    }

    fun newId(): MessageId = store.newId()

    fun today(): LocalDate = StorySuggestions.day(clock.nowEpochMillis(), zones.current())

    fun save(id: MessageId, isNew: Boolean, milestone: Milestone, onDone: () -> Unit = {}) {
        viewModelScope.launch { settle(if (isNew) store.add(id, milestone) else store.update(id, milestone), onDone) }
    }

    fun delete(id: MessageId, onDone: () -> Unit = {}) {
        viewModelScope.launch { settle(store.remove(id), onDone) }
    }

    /**
     * Adds the suggestion with [title] (in this phone's language) as a milestone of its source, under the one
     * identifier this session keeps for that source: a double tap or a retry never adds it twice (ADR-110 item 6).
     */
    fun accept(suggestion: StorySuggestion, title: String) {
        val checked = Milestone.of(title, suggestion.day, source = suggestion.source)
        if (checked is MilestoneCheck.Valid) save(suggestionIds.of(suggestion.source), isNew = true, checked.milestone)
    }

    /** "Not now": this phone does not offer it again for this pairing. */
    fun dismiss(suggestion: StorySuggestion) {
        dismissed.value = dismissed.value + suggestion.source
        viewModelScope.launch { dismissals.dismiss(suggestion.source) }
    }

    suspend fun photoPage(from: VaultCursor): Outcome<Pair<List<VaultEntry>, VaultCursor?>> = photos.page(from)

    suspend fun photo(id: MessageId): VaultEntry? = (photos.photo(id) as? Outcome.Success)?.value

    fun dismissProblem() {
        problemState.value = null
    }

    private fun settle(outcome: Outcome<*>, onDone: () -> Unit) {
        when (outcome) {
            is Outcome.Success -> {
                problemState.value = null
                onDone()
            }
            is Outcome.Failure -> problemState.value = outcome.error.code
        }
    }

    private companion object {
        const val STOP_TIMEOUT_MILLIS = 5_000L
    }
}
