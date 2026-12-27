package nook.feature.location

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import nook.core.common.result.Outcome
import nook.core.storage.location.LocationKeys

/**
 * Location's own switches (LOCATION_SHARING.md section 10), kept in the encrypted database and all off by default:
 *
 * - **Pause location features:** no own share runs or starts, and requests are declined. "Pause all sharing"
 *   (ADR-092) pauses location too ([sharingPaused]).
 * - **Never accept location requests:** every request is declined at once.
 * - **Use my position:** the Location screen may read this phone's own position to show distance and direction to
 *   the partner. That position never leaves the phone.
 *
 * Until storage unlocks and the rows are read ([ready]) the pause reads as on and requests as never accepted: nothing
 * starts and nothing is accepted before the person's choice is known (the more private default). O(1) state; a
 * change is one row.
 */
class LocationSettings(
    private val rows: LocationRows,
    unlocked: Flow<Boolean>,
    /** "Pause all sharing" (ADR-092), read from core:storage's SharingSettings. */
    private val sharingPaused: StateFlow<Boolean>,
    scope: CoroutineScope,
) {
    private val io = Mutex()
    private val pausedState = MutableStateFlow(false)
    private val neverAcceptState = MutableStateFlow(false)
    private val ownPositionState = MutableStateFlow(false)
    private val readyState = MutableStateFlow(false)

    init {
        scope.launch { unlocked.collectLatest { open -> if (open) load() else forget() } }
    }

    /** The person's own "Pause location features" choice (what the switch shows). */
    val paused: StateFlow<Boolean> = pausedState.asStateFlow()
    val neverAccept: StateFlow<Boolean> = neverAcceptState.asStateFlow()
    val ownPosition: StateFlow<Boolean> = ownPositionState.asStateFlow()
    val ready: StateFlow<Boolean> = readyState.asStateFlow()

    /**
     * The person turned a pause on: "Pause location features" (once read) or "Pause all sharing". Locking storage
     * alone never reads as a pause here, so a running share is not ended by the app lock.
     */
    val pauseRequested: Flow<Boolean> = combine(pausedState, readyState, sharingPaused) { paused, ready, all ->
        (paused && ready) || all
    }.distinctUntilChanged()

    /** Whether location must not run now: not read yet, paused here, or all sharing paused. */
    fun pausedNow(): Boolean = !readyState.value || pausedState.value || sharingPaused.value

    /** Whether a request must be declined without asking: [pausedNow], or never accepted. */
    fun declineRequests(): Boolean = pausedNow() || neverAcceptState.value

    suspend fun load() {
        io.withLock {
            val paused = rows.read(LocationKeys.PAUSED)
            val never = rows.read(LocationKeys.NEVER_ACCEPT)
            val own = rows.read(LocationKeys.OWN_POSITION)
            pausedState.value = (paused as? Outcome.Success)?.value == ON
            neverAcceptState.value = (never as? Outcome.Success)?.value == ON
            ownPositionState.value = (own as? Outcome.Success)?.value == ON
            readyState.value = listOf(paused, never, own).all { it is Outcome.Success }
        }
    }

    fun forget() {
        readyState.value = false
        pausedState.value = false
        neverAcceptState.value = false
        ownPositionState.value = false
    }

    suspend fun setPaused(on: Boolean): Outcome<Unit> = save(LocationKeys.PAUSED, on, pausedState)

    suspend fun setNeverAccept(on: Boolean): Outcome<Unit> = save(LocationKeys.NEVER_ACCEPT, on, neverAcceptState)

    suspend fun setOwnPosition(on: Boolean): Outcome<Unit> = save(LocationKeys.OWN_POSITION, on, ownPositionState)

    private suspend fun save(key: String, on: Boolean, state: MutableStateFlow<Boolean>): Outcome<Unit> =
        io.withLock {
            val saved = rows.write(key, if (on) ON else OFF)
            if (saved is Outcome.Success) state.value = on
            saved
        }

    private companion object {
        const val ON = "on"
        const val OFF = "off"
    }
}
