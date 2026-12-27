package nook.feature.call.mode

import nook.core.rtc.quality.AudioProfile
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

/**
 * Date Modes for a call (ADR-096, COUPLE_FEATURES.md section F, FR-LD-14). A mode lives on this phone only: it is
 * never sent, and the partner's phone follows its own settings.
 *
 * - [Standard]: a voice or video call as before.
 * - [Private]: the secure window flag for the whole call whatever the screenshot setting (ADR-059), video surfaces
 *   secure too, no snapshot affordance, the neutral call notification, and no other Nook notification posted while
 *   it runs (NotificationQuiet).
 * - [Sleep]: audio only, the Quiet Voice Opus profile (CALL_QUALITY.md section 3.2), a near-black, very dim minimal
 *   screen kept on like every call's (it goes dark only against a cheek on the earpiece), and an optional timer that
 *   ends the call.
 */
enum class CallMode { Standard, Private, Sleep }

/**
 * What the mode chooser offers. Movie night is not a call mode: it opens Watch Together (ADR-075), which the app
 * provides, so this feature never imports feature:watch.
 */
enum class CallModeOption(val mode: CallMode?, val camera: Boolean) {
    Voice(CallMode.Standard, camera = false),
    Video(CallMode.Standard, camera = true),
    PrivateVideo(CallMode.Private, camera = true),
    Sleep(CallMode.Sleep, camera = false),
    MovieNight(mode = null, camera = false),
}

/** Where the mode of the current (or next) call stands. Times are boot-elapsed milliseconds (immune to clock edits). */
sealed interface CallModeState {
    /** The mode in force now, or null when no call runs. */
    val active: CallMode? get() = null

    /** No call, nothing chosen. */
    data object Idle : CallModeState

    /** A mode was chosen and its call is being placed or joined; it takes effect when the call becomes active. */
    data class Armed(val mode: CallMode, val armedAtMillis: Long) : CallModeState

    /** A call is active in [mode]; a Sleep call may have a [sleepTimer] ending at [sleepEndsAtMillis]. */
    data class Running(
        val mode: CallMode,
        val sleepTimer: SleepTimerOption = SleepTimerOption.Off,
        val sleepEndsAtMillis: Long? = null,
    ) : CallModeState {
        override val active: CallMode get() = mode
    }
}

/** What happens to the mode. */
sealed interface CallModeEvent {
    data class Choose(val mode: CallMode, val atMillis: Long) : CallModeEvent

    data class CallActive(val atMillis: Long) : CallModeEvent

    data object CallEnded : CallModeEvent

    /** A chosen mode whose call never became active is dropped after [CallModeMachine.ARM_WINDOW_MILLIS]. */
    data class Expire(val atMillis: Long) : CallModeEvent

    /** Private can be switched on during a standard call, never off until the call ends (fail closed). */
    data object MakePrivate : CallModeEvent

    /** The Sleep timer's choice and end (boot-elapsed; null for Off). Only a Sleep call has a timer. */
    data class SleepTimer(val option: SleepTimerOption, val endsAtMillis: Long?) : CallModeEvent
}

/**
 * The mode state machine (ADR-096). Pure and total: every state and event gives a state, so it is tested directly.
 * O(1) per event.
 *
 * - A mode is chosen before its call starts ([CallModeState.Armed]) and takes effect when the call becomes active, if
 *   that happens within [ARM_WINDOW_MILLIS]; a call that becomes active otherwise (joined from the ringing strip, or
 *   after a stale choice) is [CallMode.Standard].
 * - Except Private, which is never downgraded (security review M-2): a Private choice holds until the next call
 *   becomes active or a new choice replaces it, however long the call takes to start. Private only adds
 *   restrictions, so a late one costs nothing; Sleep has side effects (a timer that hangs up, another audio profile),
 *   so only Sleep lapses with its window.
 * - A choice during a running call is ignored: the mode of a running call changes only by [CallModeEvent.MakePrivate].
 * - The end of a running call always returns to [CallModeState.Idle], so nothing of a mode outlives its call. A
 *   choice not yet in force survives a "no call"; a lapsing one ends by [CallModeEvent.Expire]: a Private choice is
 *   never silently dropped by the order in which the call's first state is seen, nor by a slow start.
 */
object CallModeMachine {
    /** The permission prompt comes before the choice, so the call starts at once; this bounds a call that never did. */
    const val ARM_WINDOW_MILLIS = 15_000L

    fun reduce(state: CallModeState, event: CallModeEvent): CallModeState = when (event) {
        is CallModeEvent.Choose ->
            if (state is CallModeState.Running) state else CallModeState.Armed(event.mode, event.atMillis)
        is CallModeEvent.CallActive -> when (state) {
            is CallModeState.Running -> state
            is CallModeState.Armed ->
                CallModeState.Running(
                    if (!lapses(state.mode) || fresh(state, event.atMillis)) state.mode else CallMode.Standard,
                )
            CallModeState.Idle -> CallModeState.Running(CallMode.Standard)
        }
        // A choice waits for its call even through a "no call" seen first (the call's state is collected
        // asynchronously, and its first value is no call); it lapses only by Expire.
        CallModeEvent.CallEnded -> if (state is CallModeState.Armed) state else CallModeState.Idle
        is CallModeEvent.Expire ->
            if (state is CallModeState.Armed && lapses(state.mode) && !fresh(state, event.atMillis)) {
                CallModeState.Idle
            } else {
                state
            }
        CallModeEvent.MakePrivate ->
            if (state is CallModeState.Running && state.mode == CallMode.Standard) {
                CallModeState.Running(CallMode.Private)
            } else {
                state
            }
        is CallModeEvent.SleepTimer ->
            if (state is CallModeState.Running && state.mode == CallMode.Sleep) {
                val end = event.endsAtMillis.takeIf { event.option != SleepTimerOption.Off }
                val option = if (end == null) SleepTimerOption.Off else event.option
                state.copy(sleepTimer = option, sleepEndsAtMillis = end)
            } else {
                state
            }
    }

    /** Whether a choice of [mode] lapses after [ARM_WINDOW_MILLIS]; a Private choice never does (fail closed). */
    fun lapses(mode: CallMode): Boolean = mode != CallMode.Private

    /** Within the window, measured forwards only (a boot-elapsed clock never goes back, but stay total anyway). */
    private fun fresh(armed: CallModeState.Armed, nowMillis: Long): Boolean =
        nowMillis - armed.armedAtMillis in 0..ARM_WINDOW_MILLIS
}

/**
 * The privacy decisions of a mode (ADR-096, ADR-059). Pure, so each rule is tested on its own.
 */
object CallModePolicy {
    /** Private holds the secure flag for the whole call: the person's screenshot choice cannot lift it. */
    fun protectsWindow(state: CallModeState): Boolean = state.active == CallMode.Private

    /**
     * Whether a call window carries the secure flag: always in a Private call, otherwise the person's choice and any
     * other protected content on screen decide (ScreenCapture.isBlocked's rule).
     */
    fun windowSecure(mode: CallMode?, screenshotsAllowed: Boolean, otherProtections: Int): Boolean =
        mode == CallMode.Private || !screenshotsAllowed || otherProtections > 0

    /**
     * A consented snapshot (COUPLE_FEATURES.md H1, ADR-119) is never offered in a Private call, nor in a Sleep call
     * (audio only, no camera). The call extras' gate (CallExtrasGate) applies the same rule.
     */
    fun snapshotAllowed(state: CallModeState): Boolean =
        state.active != CallMode.Private && state.active != CallMode.Sleep

    /**
     * Every call screen, Sleep included, keeps the screen on (security review H-1). A screen timeout stops the
     * activity; the app lock then locks storage and ADR-061 ends the call, which no mode may weaken. A Sleep call's
     * screen goes dark only by the proximity sensor on the earpiece, and is otherwise very dim.
     */
    fun keepsScreenOn(mode: CallMode): Boolean = when (mode) {
        CallMode.Standard, CallMode.Private, CallMode.Sleep -> true
    }

    /** Live reactions (ADR-090) are live-only and never stored, so a Private call keeps them; Sleep hides them. */
    fun showsReactions(state: CallModeState): Boolean = state.active != CallMode.Sleep
}

/**
 * The Opus profile of a mode (CALL_QUALITY.md section 3.2). Pure.
 *
 * Sleep uses Quiet Voice, the profile CALL_QUALITY.md names for sleep and night calls (gain lifted for whispers), or
 * Data Saver when the person asked for low data. Every profile keeps constant bitrate with DTX off (ADR-062,
 * ADR-063): silence suppression would show an observer when someone speaks, so Sleep does not turn DTX on, and
 * frame encryption is unchanged. Other modes keep the person's own profile (null: no change).
 */
object CallAudio {
    fun profileFor(mode: CallMode, lowData: Boolean): AudioProfile? = when (mode) {
        CallMode.Sleep -> if (lowData) AudioProfile.DataSaver else AudioProfile.QuietVoice
        CallMode.Standard, CallMode.Private -> null
    }
}

/** The Sleep timer's choices. */
enum class SleepTimerOption { Off, Minutes30, Hour1, Hours2, UntilMorning }

/**
 * When a Sleep timer ends (ADR-096). Pure; java.time handles daylight-saving gaps and overlaps.
 *
 * "Until morning" is the next [MORNING] on the phone's local clock strictly after now. Every end is capped at
 * [MAX_MILLIS], the call limit (ADR-062 caps a call at 12 hours), so a timer can never ask for more than a call may
 * last. The result is a boot-elapsed deadline: a later change of the wall clock or time zone does not move it.
 */
object SleepTimer {
    val MORNING: LocalTime = LocalTime.of(7, 0)
    const val MAX_MILLIS = 12 * 60 * 60 * 1_000L
    private const val MINUTE = 60_000L
    private const val HALF_HOUR = 30 * MINUTE
    private const val HOUR = 60 * MINUTE

    /** O(1). Null for [SleepTimerOption.Off]. */
    fun endsAt(option: SleepTimerOption, elapsedNow: Long, wallNow: Instant, zone: ZoneId): Long? {
        val length = when (option) {
            SleepTimerOption.Off -> return null
            SleepTimerOption.Minutes30 -> HALF_HOUR
            SleepTimerOption.Hour1 -> HOUR
            SleepTimerOption.Hours2 -> 2 * HOUR
            SleepTimerOption.UntilMorning -> untilMorning(wallNow, zone)
        }
        return elapsedNow + length.coerceIn(MINUTE, MAX_MILLIS)
    }

    /** Milliseconds from [wallNow] to the next [MORNING] in [zone]. */
    fun untilMorning(wallNow: Instant, zone: ZoneId): Long {
        val here = wallNow.atZone(zone)
        var morning = here.toLocalDate().atTime(MORNING).atZone(zone)
        if (!morning.toInstant().isAfter(wallNow)) {
            morning = here.toLocalDate().plusDays(1).atTime(MORNING).atZone(zone)
        }
        return morning.toInstant().toEpochMilli() - wallNow.toEpochMilli()
    }

    /** Whether the timer of [state] has run out at [elapsedNow]. */
    fun due(state: CallModeState, elapsedNow: Long): Boolean {
        val running = state as? CallModeState.Running ?: return false
        val end = running.sleepEndsAtMillis ?: return false
        return running.mode == CallMode.Sleep && elapsedNow >= end
    }

    /** What is left, never negative; null without a timer. */
    fun remaining(state: CallModeState, elapsedNow: Long): Long? {
        val running = state as? CallModeState.Running ?: return null
        val end = running.sleepEndsAtMillis ?: return null
        return (end - elapsedNow).coerceAtLeast(0)
    }
}
