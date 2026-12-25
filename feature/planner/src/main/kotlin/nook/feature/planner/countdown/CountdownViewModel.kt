package nook.feature.planner.countdown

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
import java.time.ZoneId
import javax.inject.Inject

/** This phone's current time zone; read at every tick so a change while travelling shows at once. */
fun interface LocalZone {
    fun current(): ZoneId
}

/**
 * Whether the person's global sharing controls allow their time zone to leave the phone now ("Local time and time
 * zone" on and sharing not paused, ADR-092). Read at save time; a countdown carries a zone only when this and the
 * countdown's own switch both say so (ADR-088 item 4).
 */
fun interface ZoneSharing {
    fun allowed(): Boolean
}

/** One countdown as the list shows it. */
data class CountdownRow(val id: MessageId, val countdown: Countdown, val remaining: Remaining)

/**
 * The countdown screens' state: rows in reading order, this phone's zone, and whether a new one may be added.
 * [canAdd] comes from the same present count the store checks (unreadable items included), not from [rows].
 */
data class CountdownsUi(
    val rows: List<CountdownRow> = emptyList(),
    val zone: ZoneId = ZoneId.of("UTC"),
    val loaded: Boolean = false,
    val canAdd: Boolean = false,
) {
    /** The next one to look forward to (today's or upcoming), for Our space; null when there is none. */
    val next: CountdownRow? get() = rows.firstOrNull { it.remaining.phase != Phase.Passed }
}

/**
 * The countdown list, editor and Our space card (FR-LD-4, FR-LD-5, ADR-088). Rows are recomputed from the shared
 * collection and an injected clock every [TICK_MILLIS], O(n log n) for n rows (n ≤ [CountdownLimits.MAX_SHOWN]).
 * The ticker runs only while a screen collects the state.
 */
@HiltViewModel
class CountdownViewModel @Inject constructor(
    private val store: CountdownStore,
    private val clock: NookClock,
    private val zones: LocalZone,
    private val zoneSharing: ZoneSharing,
) : ViewModel() {
    private val ticks = flow {
        while (true) {
            emit(clock.nowEpochMillis() to zones.current())
            delay(TICK_MILLIS)
        }
    }

    val state: StateFlow<CountdownsUi> = combine(store.listing, ticks) { listing, (now, zone) ->
        val arranged = CountdownMath.arrange(listing.entries, { it.value.whenever }, { it.id }, now, zone)
        CountdownsUi(
            rows = arranged.map { (entry, left) -> CountdownRow(entry.id, entry.value, left) },
            zone = zone,
            loaded = true,
            canAdd = listing.canAdd,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), CountdownsUi())

    private val problemState = MutableStateFlow<ErrorCode?>(null)

    /** The last write that failed, as a code for calm copy; cleared by [dismissProblem] or the next success. */
    val problem: StateFlow<ErrorCode?> = problemState.asStateFlow()

    /**
     * Saves a new countdown ([isNew], under the editor session's [id] from [newId], so a retry never adds it twice)
     * or an edit of [id]; [onDone] runs only when it was saved.
     */
    fun save(id: MessageId, isNew: Boolean, countdown: Countdown, onDone: () -> Unit = {}) {
        viewModelScope.launch {
            val outcome = if (isNew) store.add(id, countdown) else store.update(id, countdown)
            settle(outcome, onDone)
        }
    }

    /** A fresh identifier for one new-countdown editing session. */
    fun newId(): MessageId = store.newId()

    fun delete(id: MessageId, onDone: () -> Unit = {}) {
        viewModelScope.launch { settle(store.remove(id), onDone) }
    }

    fun dismissProblem() {
        problemState.value = null
    }

    /** The global controls allow the time zone to be shared now (ADR-092). */
    fun zoneSharingAllowed(): Boolean = zoneSharing.allowed()

    /** This phone's zone now, for the editor's defaults. */
    fun zoneNow(): ZoneId = zones.current()

    fun nowMillis(): Long = clock.nowEpochMillis()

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
        /** Minutes are the finest unit shown, so a tick every 20 seconds keeps them right without busy work. */
        const val TICK_MILLIS = 20_000L
        private const val STOP_TIMEOUT_MILLIS = 5_000L
    }
}
