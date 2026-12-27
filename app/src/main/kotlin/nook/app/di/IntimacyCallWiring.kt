package nook.app.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.log.LogEvent
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.debug
import nook.core.rtc.quality.VideoPreset
import nook.feature.call.CallCoordinator
import nook.feature.call.CallPresence
import nook.feature.call.mode.CallConsentGate
import nook.feature.call.mode.CallMode
import nook.feature.call.mode.CallModeOption
import nook.feature.call.mode.CallModeState
import nook.feature.call.mode.CallModes
import nook.feature.call.presence
import nook.feature.intimacy.call.IntimacyCallPort
import javax.inject.Singleton

/**
 * Intimacy Call Mode's call (ADR-121 item 1): feature:intimacy asks through [IntimacyCallPort] and the app answers with
 * feature:call's Private call (ADR-096) and its consent gate, so neither feature imports the other.
 */
@Module
@InstallIn(SingletonComponent::class)
object IntimacyCallWiring {
    @Provides
    @Singleton
    fun intimacyCallPort(
        coordinator: CallCoordinator,
        modes: CallModes,
        gate: CallConsentGate,
        logger: NookLogger,
    ): IntimacyCallPort {
        // CallModes is confined to the main thread (ScreenCapture is UI state); faults are logged by name only.
        val faults = CoroutineExceptionHandler { _, _ -> logger.debug(TAG, FAULT) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + faults)
        return IntimacyCallBridge(coordinator, modes, gate, scope)
    }

    private val TAG = LogTag.of("IntimacyCall")
    private val FAULT = LogEvent.of("intimacyCall.fault")
}

/**
 * The bridge: a Private video call placed or joined (or a running call made Private), the veil and the unrecorded
 * hold from [CallConsentGate], and "lights low": data saver off and the video preset raised from Data Saver to
 * Balanced, only once the call is active, the person's own settings given back when it ends (never lowered).
 *
 * Each [start] begins one [PrivateCallSession]: it fails closed if the call is ever active without being Private
 * (hangs up), and it ends, giving the settings back, when the call ends, never became active, or a new start replaces
 * it. A placing that CallModes did not arm as Private (it ignores a choice while another call runs, re-review L3) is
 * hung up at once. Every such hang-up counts in [refusals], which stops the Intimacy activity. Main thread only.
 */
internal class IntimacyCallBridge(
    private val coordinator: CallCoordinator,
    private val modes: CallModes,
    private val gate: CallConsentGate,
    private val scope: CoroutineScope,
) : IntimacyCallPort {
    /** The person's own data saver and preset before lights low changed them; null when unchanged. Main thread. */
    private var saved: Pair<Boolean, VideoPreset>? = null
    private var session: Job? = null

    /** Lights low wanted for the current session, and whether its call became active. Main thread. */
    private var low = false
    private var connected = false
    private val refused = MutableStateFlow(0)

    override val refusals: StateFlow<Int> = refused.asStateFlow()

    override val inCall: StateFlow<Boolean> = coordinator.view
        .map { it.presence() == CallPresence.InCall }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, false)

    override fun start(cameraOn: Boolean, lightsLow: Boolean) {
        scope.launch {
            session?.cancelAndJoin()
            low = lightsLow
            if (inCall.value) {
                // CallModes may not have seen the call become active yet; MakePrivate applies only once it has.
                withTimeoutOrNull(SETTLE_MILLIS) { modes.state.first { it !is CallModeState.Idle } }
                modes.makePrivate()
            } else {
                modes.place(CallModeOption.PrivateVideo, cameraOn)
                // Re-review L3: CallModes ignores the choice while a call already runs, which then stays Standard.
                if (!PrivateCallSession.placedPrivately(modes.state.value)) {
                    refuse()
                    return@launch
                }
            }
            session = scope.launch {
                try {
                    PrivateCallSession.follow(
                        inCall,
                        modes.state,
                        onActive = {
                            connected = true
                            if (low) lower()
                        },
                        hangUp = ::refuse,
                    )
                } finally {
                    connected = false
                    restore()
                }
            }
        }
    }

    override fun lightsLow(on: Boolean) {
        scope.launch {
            low = on
            // Settings change only while the call is active; before it, the choice waits for the call.
            if (!connected) return@launch
            if (on) lower() else restore()
        }
    }

    override fun holdVeil(): AutoCloseable = gate.holdVeil()

    override fun holdUnrecorded(): AutoCloseable = gate.holdUnrecorded()

    override fun end() {
        scope.launch { coordinator.hangup() }
    }

    /** Hangs up a call that is not Private (fail closed) and stops the Intimacy activity through [refusals]. */
    private fun refuse() {
        coordinator.hangup()
        refused.update { it + 1 }
    }

    private fun lower() {
        if (saved != null) return
        val view = coordinator.view.value
        saved = view.lowData to view.preset
        if (view.lowData) coordinator.setLowData(false)
        if (view.preset == VideoPreset.DataSaver) coordinator.setPreset(VideoPreset.Balanced)
    }

    private fun restore() {
        val (lowData, preset) = saved ?: return
        saved = null
        if (lowData) coordinator.setLowData(true)
        if (preset == VideoPreset.DataSaver) coordinator.setPreset(preset)
    }

    private companion object {
        /** How long a start on an active call waits for CallModes to see it active before asking for Private. */
        const val SETTLE_MILLIS = 2_000L
    }
}

/**
 * One Intimacy call, followed from its start (ADR-121 item 1, security review): fail closed on the call's mode.
 *
 * 1. Until the call is active it is watched whatever its mode (re-review L3: a Private choice CallModes ignored leaves
 *    a Standard call that may become active later). Only once there is no call at all (Idle, not active: the arm
 *    was dropped, the call never connected, was refused or hung up) does the session end without [onActive]:
 *    nothing was changed.
 * 2. Once active, the call must be Private (Armed Private only until CallModes sees it active). If it is anything
 *    else (a Standard call the choice did not reach, MakePrivate ignored from Sleep or before CallModes saw the call)
 *    it is hung up rather than carried on without the Private protections, at the start or at any later change.
 *    Otherwise [onActive] runs once, and the session ends with the call.
 *
 * O(1) per state change; suspends until the call ends.
 */
internal object PrivateCallSession {
    suspend fun follow(
        inCall: Flow<Boolean>,
        mode: Flow<CallModeState>,
        onActive: () -> Unit,
        hangUp: () -> Unit,
    ) {
        val both = combine(inCall, mode) { active, state -> active to state }
        val (active, state) = both.first { (active, state) -> active || state == CallModeState.Idle }
        if (!active) return
        if (isPrivate(state)) {
            onActive()
            val (still, _) = both.first { (active, state) -> !active || !isPrivate(state) }
            if (still) hangUp()
        } else {
            hangUp()
        }
    }

    /**
     * Whether a call just placed with a Private choice is Private: armed (or already running) as Private. Anything
     * else means the choice was ignored, and the caller hangs up (fail closed). O(1).
     */
    fun placedPrivately(state: CallModeState): Boolean = isPrivate(state)

    /** Placed or running as a Private call. */
    fun isPrivate(state: CallModeState): Boolean = when (state) {
        is CallModeState.Armed -> state.mode == CallMode.Private
        is CallModeState.Running -> state.mode == CallMode.Private
        CallModeState.Idle -> false
    }
}
