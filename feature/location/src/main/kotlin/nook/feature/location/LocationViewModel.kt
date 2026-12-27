package nook.feature.location

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import nook.core.common.platform.NookClock
import nook.core.common.result.Outcome
import nook.core.location.GeoPoint
import nook.core.location.LocationSource
import nook.core.location.SourceAccess
import nook.core.location.SourceEvent
import nook.core.protocol.location.SharePrecision
import java.time.ZoneId
import javax.inject.Inject

/** The location screens' handle on the app-wide [LocationEngine]. No rules here: every rule lives in the engine. */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
// One handle per screen action on the engine; splitting it would only scatter the location screens' entry points.
@Suppress("TooManyFunctions")
class LocationViewModel @Inject constructor(
    private val engine: LocationEngine,
    private val settings: LocationSettings,
    private val source: LocationSource,
    private val presence: LocationPresence,
    private val clock: NookClock,
) : ViewModel() {
    private val problemState = MutableStateFlow<LocationProblem?>(null)
    private val accessChecks = MutableStateFlow(0)
    private var onceJob: Job? = null

    val state: StateFlow<LocationState> get() = engine.state
    val paused: StateFlow<Boolean> get() = settings.paused
    val neverAccept: StateFlow<Boolean> get() = settings.neverAccept
    val ownPosition: StateFlow<Boolean> get() = settings.ownPosition
    val mailbox: StateFlow<Boolean> get() = settings.mailbox

    /** The last action's problem, for one calm banner; null when there is nothing to say. */
    val problem: StateFlow<LocationProblem?> = problemState.asStateFlow()

    /**
     * This phone's own position for the radar: read only while a screen collects it (and five seconds after),
     * only with "Use my position for distance" on, and never sent or stored. Null otherwise.
     */
    val myPoint: StateFlow<GeoPoint?> = combine(settings.ownPosition, accessChecks) { on, _ -> on }
        .flatMapLatest { on ->
            val access = source.access()
            if (!on || access == SourceAccess.Denied || access == SourceAccess.Off) {
                emptyFlow()
            } else {
                source.updates(OWN_INTERVAL_MILLIS).filterIsInstance<SourceEvent.Fix>().map { it.fix.point }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), null)

    fun now(): Long = clock.nowEpochMillis()

    fun access(): SourceAccess = source.access().also { accessChecks.value++ }

    /** What this phone allows Nook now, read when a screen needs it (the engine no longer reads it every second). */
    fun accessNow(): SourceAccess = source.access()

    fun startShare(durationMillis: Long, precision: SharePrecision) =
        act { engine.startShare(durationMillis, precision) }

    /** The length of [preset] if started now, in this phone's time zone. */
    fun presetMillis(preset: DurationPreset): Long =
        preset.durationMillis(clock.nowEpochMillis(), ZoneId.systemDefault())

    fun extend(byMillis: Long) = act { engine.extend(byMillis) }

    /** The daily confirmation tap on a share longer than a day (ADR-117). */
    fun confirmShare() = act { engine.confirmShare() }

    /** Find each other (ADR-117): this person's consent, then the partner's. */
    fun inviteFind() = act { engine.inviteFind() }

    fun answerFind(accept: Boolean) = act { engine.answerFind(accept) }

    fun stopFind() = act {
        engine.stopFind()
        null
    }

    fun dismissFind() = act {
        engine.dismissFind()
        null
    }

    fun setPrecision(precision: SharePrecision) = act { engine.setPrecision(precision) }

    fun stop() = act {
        engine.stop()
        null
    }

    /** Reads positions only while the Location screen is in front: [screenStopped] cancels it (re-review L-F). */
    fun shareOnce(precision: SharePrecision) {
        onceJob?.cancel()
        onceJob = viewModelScope.launch { problemState.value = engine.shareOnce(precision) }
    }

    /** The Location screen left the foreground: a Share once still looking for a fix stops reading at once. */
    fun screenStopped() {
        onceJob?.cancel()
        onceJob = null
    }

    /** The person's tap on "Resume sharing" for an interrupted share (re-review M-B). */
    fun resumeInterrupted() = act { engine.resumeInterrupted() }

    fun stopInterrupted() = act {
        engine.stopInterrupted()
        null
    }

    fun stopViewing() = act {
        engine.stopViewing()
        null
    }

    fun dismissEnded() = act {
        engine.dismissEnded()
        null
    }

    fun dismissNotice() = act {
        engine.dismissNotice()
        null
    }

    fun request(durationMillis: Long, precision: SharePrecision) = act { engine.request(durationMillis, precision) }

    fun answer(accept: Boolean, durationMillis: Long, precision: SharePrecision) =
        act { engine.answer(accept, durationMillis, precision) }

    fun setPaused(on: Boolean) = save { settings.setPaused(on) }

    fun setNeverAccept(on: Boolean) = save { settings.setNeverAccept(on) }

    fun setOwnPosition(on: Boolean) = save { settings.setOwnPosition(on) }

    fun setMailbox(on: Boolean) = save { settings.setMailbox(on) }

    /** A screen tells of a problem it found itself (notifications off, permission refused). */
    fun report(problem: LocationProblem) {
        problemState.value = problem
    }

    fun dismissProblem() {
        problemState.value = null
    }

    /**
     * Called while a Nook screen shows a running own share: starts the notice again if it is not showing (after a
     * process death, or a refused start). Android allows this only from a visible screen, which this is.
     */
    fun keepVisible() {
        // A share whose notification cannot be shown is ended by the engine (checked every second), never started here.
        if (engine.state.value.own == null || presence.shown.value || !presence.canShow()) return
        if (!presence.show()) problemState.value = LocationProblem.Service
    }

    private fun act(action: suspend () -> LocationProblem?) {
        viewModelScope.launch { problemState.value = action() }
    }

    private fun save(action: suspend () -> Outcome<Unit>) {
        viewModelScope.launch {
            if (action() !is Outcome.Success) problemState.value = LocationProblem.StorageLocked
        }
    }

    private companion object {
        const val OWN_INTERVAL_MILLIS = 5_000L
        const val STOP_TIMEOUT_MILLIS = 5_000L
    }
}
