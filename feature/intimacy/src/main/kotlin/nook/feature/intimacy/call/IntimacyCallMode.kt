package nook.feature.intimacy.call

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Carries out [CallRules] on this phone (ADR-121 item 1): follows the Call activity and the call, holds the veil and
 * the unrecorded handles exactly while the rules ask, and starts, ends or stops once per decision. Every input is
 * handled in order on [scope]; each step is O(1). Nothing is stored: the choices and the track live in memory.
 */
internal class IntimacyCallMode(
    private val port: IntimacyCallPort,
    private val live: Flow<LiveCall?>,
    private val stopActivity: suspend () -> Unit,
    private val scope: CoroutineScope,
) {
    private val choiceState = MutableStateFlow(CallChoice())

    @Volatile
    private var track = CallTrack()

    /** The port's refusal count already handled; one seen before following started is not this session's. */
    private var refusalsSeen = port.refusals.value
    private var veil: AutoCloseable? = null
    private var unrecorded: AutoCloseable? = null

    /** This person's choices for the next call (or the running one, for lights low). */
    val choice: StateFlow<CallChoice> = choiceState.asStateFlow()

    /** Whether this phone's Intimacy call is active. */
    val inCall: StateFlow<Boolean> get() = port.inCall

    fun choose(choice: CallChoice) {
        val before = choiceState.value
        choiceState.value = choice
        if (before.lightsLow != choice.lightsLow && track.startedFor != null) port.lightsLow(choice.lightsLow)
    }

    /** "End and lock" (INTIMACY_MODE.md section 3.6): hangs up; the caller locks the section. */
    fun end() = port.end()

    /** Starts following. Call once. */
    fun start() {
        scope.launch {
            combine(live, port.inCall, port.refusals) { call, active, refused -> Triple(call, active, refused) }
                .collect { (call, active, refused) -> step(call, active, refused) }
        }
    }

    private fun step(call: LiveCall?, active: Boolean, refusals: Int) {
        if (refusals != refusalsSeen) {
            refusalsSeen = refusals
            // The call this phone started was hung up as not Private (fail closed): the activity stops for both and
            // this session is never started again.
            track.startedFor?.let { tag ->
                track = CallTrack(finished = tag)
                scope.launch { stopActivity() }
            }
        }
        val decision = CallRules.decide(track, call, active)
        track = decision.track
        // Holds first: a veil is in force before anything else happens on this step.
        veil = hold(decision.veil, veil, port::holdVeil)
        unrecorded = hold(decision.unrecorded, unrecorded, port::holdUnrecorded)
        for (effect in decision.effects) {
            when (effect) {
                CallEffect.Start -> choiceState.value.let { port.start(it.cameraOn, it.lightsLow) }
                CallEffect.End -> port.end()
                CallEffect.Stop -> scope.launch { stopActivity() }
            }
        }
    }

    private fun hold(wanted: Boolean, current: AutoCloseable?, open: () -> AutoCloseable): AutoCloseable? = when {
        wanted && current == null -> open()
        !wanted && current != null -> {
            runCatching { current.close() }
            null
        }
        else -> current
    }
}
