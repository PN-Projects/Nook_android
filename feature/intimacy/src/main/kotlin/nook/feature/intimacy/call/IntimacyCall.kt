package nook.feature.intimacy.call

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import nook.feature.intimacy.Phase

/**
 * What Intimacy Call Mode needs from the call (INTIMACY_MODE.md section 3.6, ADR-121 item 1). The app supplies it from
 * feature:call (a Private call, ADR-096, and its consent gate), so feature:intimacy never imports another feature.
 */
interface IntimacyCallPort {
    /** Whether a call is active on this phone: placing, ringing out, connecting, connected or reconnecting. */
    val inCall: StateFlow<Boolean>

    /**
     * Places or joins the call as a Private call (secure window, notifications quiet, no snapshot or note), or makes a
     * running call Private. The camera starts on only when [cameraOn]; [lightsLow] applies the low-light preset.
     */
    fun start(cameraOn: Boolean, lightsLow: Boolean)

    /** The "lights low" preset on or off during the call (data saver off and the balanced ladder while on). */
    fun lightsLow(on: Boolean)

    /** While held: this phone's camera off and refused, the partner's picture not drawn here. */
    fun holdVeil(): AutoCloseable

    /** While held: the call keeps no session-log row and offers no call note. */
    fun holdUnrecorded(): AutoCloseable

    /** Hangs up. */
    fun end()

    /**
     * How many calls were hung up because they could not be made, or stay, Private (re-review L3: CallModes ignores a
     * Private choice while another call runs). It only grows. Each new value stops the activity this phone started the
     * call for, so an Intimacy activity never goes on beside a call that is not Private.
     */
    val refusals: StateFlow<Int>
}

/** No call wired (a build or test without feature:call): never in a call, every request ignored. */
object NoIntimacyCall : IntimacyCallPort {
    override val inCall: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()

    override fun start(cameraOn: Boolean, lightsLow: Boolean) = Unit

    override fun lightsLow(on: Boolean) = Unit

    override fun holdVeil(): AutoCloseable = AutoCloseable { }

    override fun holdUnrecorded(): AutoCloseable = AutoCloseable { }

    override fun end() = Unit

    override val refusals: StateFlow<Int> = MutableStateFlow(0).asStateFlow()
}

/** The current Call activity as this phone sees it, or null when there is none (or the section is not open). */
internal class LiveCall(val tag: ByteArray, val phase: Phase) {
    override fun toString(): String = "LiveCall(redacted)"
}

/** What [CallRules] asks the controller to do. */
internal sealed interface CallEffect {
    /** Place or join the call (or make the running one Private). */
    data object Start : CallEffect

    data object End : CallEffect

    /** The call ended while the activity still ran: this person stops the activity for both. */
    data object Stop : CallEffect
}

/** The controller's memory between inputs. Immutable; [startedFor] and [finished] are never handed out. */
internal class CallTrack(
    /** The session (tag) this phone started or joined the call for. */
    val startedFor: ByteArray? = null,
    /** A call was active at least once since [startedFor] was set. */
    val connected: Boolean = false,
    /** An End was asked and the call has not ended yet (asked once). */
    val ending: Boolean = false,
    /** The last session whose call has ended here: never started again (its activity is being stopped). */
    val finished: ByteArray? = null,
) {
    fun with(connected: Boolean = this.connected, ending: Boolean = this.ending): CallTrack =
        CallTrack(startedFor, connected, ending, finished)

    override fun toString(): String = "CallTrack(started=${startedFor != null}, connected=$connected, ending=$ending)"
}

/** The holds the call needs now, and what to do once. */
internal class CallDecision(
    val track: CallTrack,
    val veil: Boolean,
    val unrecorded: Boolean,
    val effects: List<CallEffect>,
)

/**
 * Intimacy Call Mode's rules (ADR-121 item 1). Pure and total, O(1) per input, tested over every phase and as a
 * property over random input sequences.
 *
 * - **Start:** the call starts on both phones only when both joined the Call activity (the mutual consent check):
 *   on entering Running for a session this phone has not started a call for. Each phone places or joins it (the
 *   glare rule merges two placings into one call).
 * - **Pause:** while the activity is Paused (either person) the call is veiled on this phone: its camera off and
 *   refused, the partner's picture not drawn. Both phones apply it, so both cameras are off at once.
 * - **Stop:** an Ended activity hangs up a call this phone started for it.
 * - **The call ending** while the activity still runs (either hung up, the link failed) stops the activity, once.
 * - **Fail closed:** the section closing (locked, off, no Call activity any more) while this phone's Intimacy call is
 *   active veils it and hangs up.
 * - **Unrecorded** from the proposal until the call this phone started has ended.
 */
internal object CallRules {
    fun decide(track: CallTrack, live: LiveCall?, inCall: Boolean): CallDecision {
        val effects = ArrayList<CallEffect>(2)
        val phase = live?.phase
        val ongoing = phase == Phase.Running || phase is Phase.Paused
        val tag = live?.tag
        var next = started(track, phase, tag, effects)
        val mine = next.startedFor != null
        if (mine && inCall) next = next.with(connected = true)
        val gone = tag == null || !ongoing || !tag.contentEquals(next.startedFor)
        val hangUp = mine && inCall && gone
        if (hangUp && !next.ending) {
            next = next.with(ending = true)
            effects += CallEffect.End
        }
        if (mine && !inCall) next = ended(next, ongoing && tag.contentEquals(next.startedFor), effects)
        val proposedOrOn = phase is Phase.Proposed || ongoing
        return CallDecision(
            next,
            veil = phase is Phase.Paused || hangUp,
            unrecorded = proposedOrOn || next.startedFor != null,
            effects = effects,
        )
    }

    /** The call this phone started has ended: the activity is stopped once if it still runs ([stillOn]). */
    private fun ended(track: CallTrack, stillOn: Boolean, effects: MutableList<CallEffect>): CallTrack {
        if (!track.connected) return track
        if (stillOn) effects += CallEffect.Stop
        return CallTrack(finished = track.startedFor)
    }

    /** Both joined a session this phone has not had a call for: start one. */
    private fun started(track: CallTrack, phase: Phase?, tag: ByteArray?, effects: MutableList<CallEffect>): CallTrack {
        if (phase != Phase.Running || tag == null) return track
        if (tag.contentEquals(track.startedFor) || tag.contentEquals(track.finished)) return track
        effects += CallEffect.Start
        return CallTrack(startedFor = tag.copyOf(), finished = track.finished)
    }
}

/** This person's call choices, in memory only: the camera starts off unless they choose, lights low on. */
data class CallChoice(val cameraOn: Boolean = false, val lightsLow: Boolean = true)
