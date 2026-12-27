package nook.feature.planner.dates

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import nook.core.common.error.ErrorCode
import nook.core.common.platform.NookClock
import nook.core.common.result.Outcome
import nook.core.protocol.chat.MessageId
import nook.feature.planner.countdown.LocalZone
import nook.feature.planner.countdown.ZoneSharing
import javax.inject.Inject

/**
 * The date planner (FR-LD-10, ADR-110). Rows are recomputed from the shared collection, both people's hours and an
 * injected clock every [TICK_MILLIS] while a screen collects them, O(n log n) for n ≤ [DateLimits.MAX_SHOWN] dates.
 */
@HiltViewModel
class DatesViewModel @Inject constructor(
    private val store: DateStore,
    private val clock: NookClock,
    private val zones: LocalZone,
    private val zoneSharing: ZoneSharing,
    hours: CoupleHoursSource,
) : ViewModel() {
    private val ticks = flow {
        while (true) {
            emit(clock.nowEpochMillis())
            delay(TICK_MILLIS)
        }
    }

    val state: StateFlow<DatesUi> = combine(store.listing, hours.hours(), ticks) { listing, couple, now ->
        DatesUi(
            rows = DatesModel.rows(listing.entries, now),
            loaded = true,
            canAdd = listing.canAdd,
            myZone = zones.current(),
            partnerZone = couple.partnerZone,
            finder = couple.finder,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), DatesUi())

    private val problemState = MutableStateFlow<ErrorCode?>(null)

    /** The last write that failed, as a code for calm copy. */
    val problem: StateFlow<ErrorCode?> = problemState.asStateFlow()

    init {
        // Proposals left behind by a deletion on the other phone (ADR-110 item 2), collected when the planner opens.
        viewModelScope.launch { store.sweep() }
    }

    fun newId(): MessageId = store.newId()

    fun nowMillis(): Long = clock.nowEpochMillis()

    fun zoneNow() = zones.current()

    /** The global sharing controls allow this phone's zone on a weekly date now (ADR-092, read at save time). */
    fun zoneSharingAllowed(): Boolean = zoneSharing.allowed()

    /** Saves a new date under the editing session's [id], or an edit of [id]; [onDone] runs only when saved. */
    fun save(id: MessageId, isNew: Boolean, date: PlanDate, onDone: () -> Unit = {}) {
        viewModelScope.launch { settle(if (isNew) store.add(id, date) else store.update(id, date), onDone) }
    }

    /** Accepts the partner's proposal, or the partner's time (ADR-110 item 2). */
    fun accept(row: DateRow) {
        val at = when (val status = row.status) {
            is DateStatus.PartnerProposed -> status.startMillis
            DateStatus.NeedsAnswer -> row.date.startMillis
            else -> return
        }
        // Re-decided at every write, as the editor does (rule 11, ADR-110 item 4).
        val anchor = zones.current().takeIf { zoneSharing.allowed() }
        viewModelScope.launch { settle(store.accept(row.id, row.date, at, anchor)) {} }
    }

    fun propose(row: DateRow, startMillis: Long) {
        viewModelScope.launch { settle(store.propose(row.id, row.date, startMillis)) {} }
    }

    fun delete(id: MessageId, onDone: () -> Unit = {}) {
        viewModelScope.launch { settle(store.remove(id), onDone) }
    }

    /** The next time both are usually awake for an hour, or null (none this week, or the finder is off). */
    fun findTime(finder: FinderState): Long? =
        (finder as? FinderState.Ready)?.let { TimeFinder.next(clock.nowEpochMillis(), it.me, it.partner) }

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

    companion object {
        /** Due windows open on the quarter hour: a tick every 30 seconds keeps them right without busy work. */
        const val TICK_MILLIS = 30_000L
        private const val STOP_TIMEOUT_MILLIS = 5_000L
    }
}
