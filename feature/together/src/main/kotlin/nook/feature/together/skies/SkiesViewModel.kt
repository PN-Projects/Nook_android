package nook.feature.together.skies

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import nook.core.common.platform.NookClock
import nook.core.common.result.Outcome
import nook.core.protocol.skies.SleepWindow
import nook.core.storage.sharing.SharedItem
import nook.core.storage.sharing.SharingSettings
import javax.inject.Inject

/**
 * Our space's Two Skies card and the Settings sharing rows for it (ADR-092). No sharing logic: what leaves the phone is
 * decided by [SkyPublisher] alone, from the same [SharingSettings] these setters change.
 */
@HiltViewModel
class SkiesViewModel @Inject constructor(
    board: SkyBoard,
    private val sharing: SharingSettings,
    private val hours: SleepHours,
    clock: NookClock,
    zones: ZoneSource,
) : ViewModel() {
    private val failed = MutableStateFlow(false)

    /** The card; null until the first minute is read. Recomputed each minute and whenever an input changes. */
    val ui: StateFlow<SkiesUi?> = combine(
        minuteTicks(clock),
        zones.changes.onStart { emit(Unit) },
        board.view,
        hours.state,
        combine(sharing.shared(SharedItem.LocalTime), sharing.paused) { mine, paused -> mine to paused },
    ) { now, _, view, sleep, (sharingMine, paused) ->
        SkiesModel.build(
            now = now,
            myZone = zones.now(),
            mySleep = (sleep as? SleepState.Known)?.window,
            partner = view.partner,
            sharingMine = sharingMine,
            paused = paused,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), null)

    /** The last save of the sleep hours failed (storage locked or unavailable): one quiet line. */
    val saveFailed: StateFlow<Boolean> = failed.asStateFlow()

    /** The person's own choices, as Settings shows them: kept, and shown, while sharing is paused (ADR-092 item 4). */
    val localTimeChoice: StateFlow<Boolean> = sharing.choice(SharedItem.LocalTime)
    val sleepChoice: StateFlow<Boolean> = sharing.choice(SharedItem.SleepWindow)
    val paused: StateFlow<Boolean> = sharing.paused

    fun setLocalTimeShared(on: Boolean) = launchSave { sharing.set(SharedItem.LocalTime, on) }

    fun setSleepShared(on: Boolean) = launchSave { sharing.set(SharedItem.SleepWindow, on) }

    /** "Pause all sharing": every item at once, presence included (FR-LD-13). */
    fun setPaused(on: Boolean) = launchSave { sharing.setPaused(on) }

    /** Saves this person's sleep hours on this phone; null clears them. */
    fun saveSleep(window: SleepWindow?) = launchSave { hours.save(window) }

    private fun launchSave(save: suspend () -> Outcome<Unit>) {
        viewModelScope.launch { failed.value = save() is Outcome.Failure }
    }

    private companion object {
        const val STOP_TIMEOUT_MILLIS = 5_000L
    }
}
