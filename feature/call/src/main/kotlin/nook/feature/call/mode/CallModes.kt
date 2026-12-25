package nook.feature.call.mode

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import nook.core.common.platform.NookClock
import nook.core.rtc.quality.AudioProfile
import nook.feature.call.R
import java.time.Instant
import java.time.ZoneId

/** What a mode needs from the room connection; CallCoordinator in the app, a fake in tests. */
interface CallModeControls {
    /** Whether a call is active (placing, ringing out, connecting, connected or reconnecting). */
    val active: Flow<Boolean>

    fun audioProfile(): AudioProfile

    fun lowData(): Boolean

    fun setCamera(on: Boolean)

    fun setAudioProfile(profile: AudioProfile)

    /** Calls, or joins a ringing call. */
    fun call()

    fun hangup()
}

/**
 * The call's Date Mode on this phone (ADR-096): runs [CallModeMachine] and carries out what each state needs.
 *
 * - **Private:** holds one [protect] handle (ScreenCapture.protect, ADR-059) and one [quiet] handle
 *   (NotificationQuiet.hold) from the moment the call is active until it ends, so every window and every video
 *   surface is secure for the whole call, whatever the screenshot setting, and no notifier posts meanwhile.
 * - **Sleep:** replaces the Opus profile for that call only ([CallAudio]) and puts the person's own profile back when
 *   the call ends or the choice lapses, unless they changed it during the call (the Quality Lab). A timer ends the
 *   call by an ordinary hang-up; the call's partial wake lock (CallService) keeps the process awake for it.
 *
 * Confined to [scope], which must be the main thread (ScreenCapture is UI state): every public function is called
 * from the UI, and the call's state is collected there too. Nothing here is sent or stored. O(1) per event.
 */
// Each function is one entry point of the mode: the screen's choices and the call's own changes.
@Suppress("TooManyFunctions")
class CallModes(
    private val controls: CallModeControls,
    private val clock: NookClock,
    private val zone: () -> ZoneId,
    private val scope: CoroutineScope,
    private val protect: () -> AutoCloseable,
    private val quiet: () -> AutoCloseable,
) {
    private val stateFlow = MutableStateFlow<CallModeState>(CallModeState.Idle)
    val state: StateFlow<CallModeState> = stateFlow.asStateFlow()

    private var protection: AutoCloseable? = null
    private var quieting: AutoCloseable? = null
    private var timer: Job? = null
    private var timerEnd: Long? = null
    private var expiry: Job? = null

    /** The person's own profile before Sleep replaced it, and the profile Sleep set. */
    private var replaced: Pair<AudioProfile, AudioProfile>? = null
    private var started = false

    /** Starts following the call. Call once; later calls do nothing. */
    fun start() {
        if (started) return
        started = true
        scope.launch {
            controls.active.distinctUntilChanged().collect { active ->
                dispatch(if (active) CallModeEvent.CallActive(now()) else CallModeEvent.CallEnded)
            }
        }
    }

    /**
     * Places (or joins) a call in [option]'s mode. The camera starts on only for a video option with the camera
     * permission; Movie night is not a call and does nothing here (the app opens Watch Together).
     */
    fun place(option: CallModeOption, cameraGranted: Boolean) {
        val mode = option.mode ?: return
        dispatch(CallModeEvent.Choose(mode, now()))
        // A running call ignores a choice (CallModeMachine), so its profile is never touched from here either.
        val armed = (stateFlow.value as? CallModeState.Armed)?.mode == mode
        controls.setCamera(option.camera && cameraGranted)
        CallAudio.profileFor(mode, controls.lowData())?.takeIf { armed }?.let { profile ->
            val own = replaced?.first ?: controls.audioProfile()
            replaced = own to profile
            controls.setAudioProfile(profile)
        }
        controls.call()
    }

    /** Makes a standard call Private until it ends; nothing otherwise. */
    fun makePrivate() = dispatch(CallModeEvent.MakePrivate)

    /** Sets or clears the Sleep timer of a Sleep call; nothing otherwise. */
    fun setSleepTimer(option: SleepTimerOption) {
        val end = SleepTimer.endsAt(option, now(), Instant.ofEpochMilli(clock.nowEpochMillis()), zone())
        dispatch(CallModeEvent.SleepTimer(option, end))
    }

    /** Milliseconds left on the Sleep timer, or null without one. */
    fun sleepRemaining(): Long? = SleepTimer.remaining(stateFlow.value, now())

    private fun now(): Long = clock.bootElapsedMillis()

    private fun dispatch(event: CallModeEvent) {
        val next = CallModeMachine.reduce(stateFlow.value, event)
        stateFlow.value = next
        protectIfNeeded(next)
        restoreProfileIfNeeded(next)
        scheduleTimer(next)
        scheduleExpiry(next)
    }

    /**
     * Protection and quiet are taken in the same call that makes the call Private, before anything else runs on the
     * thread, and released together when it is no longer Private.
     */
    private fun protectIfNeeded(state: CallModeState) {
        val wanted = CallModePolicy.protectsWindow(state)
        if (wanted) {
            if (protection == null) protection = protect()
            if (quieting == null) quieting = quiet()
        } else {
            protection?.let { handle -> runCatching { handle.close() } }
            protection = null
            quieting?.let { handle -> runCatching { handle.close() } }
            quieting = null
        }
    }

    /** Sleep's profile lasts exactly as long as a Sleep choice or call. */
    private fun restoreProfileIfNeeded(state: CallModeState) {
        val sleeping = when (state) {
            is CallModeState.Armed -> state.mode == CallMode.Sleep
            is CallModeState.Running -> state.mode == CallMode.Sleep
            CallModeState.Idle -> false
        }
        val (own, set) = replaced ?: return
        if (sleeping) return
        replaced = null
        // A profile the person chose during the call (Quality Lab) is theirs to keep.
        if (controls.audioProfile() == set) controls.setAudioProfile(own)
    }

    private fun scheduleTimer(state: CallModeState) {
        val end = (state as? CallModeState.Running)?.takeIf { it.mode == CallMode.Sleep }?.sleepEndsAtMillis
        if (end == timerEnd && (end == null || timer?.isActive == true)) return
        timer?.cancel()
        timer = null
        timerEnd = end
        if (end == null) return
        timer = scope.launch {
            // A dispatcher's delay may run on a clock that pauses in deep sleep: wait again until the end has passed.
            while (true) {
                val left = end - now()
                if (left <= 0) break
                delay(left)
            }
            // The end of a Sleep timer is an ordinary hang-up: the partner sees the call end as with any other.
            if (SleepTimer.due(stateFlow.value, now())) controls.hangup()
        }
    }

    private fun scheduleExpiry(state: CallModeState) {
        expiry?.cancel()
        expiry = null
        // A Private choice never lapses (CallModeMachine): there is nothing to schedule, and no Expire loop.
        val armed = (state as? CallModeState.Armed)?.takeIf { CallModeMachine.lapses(it.mode) } ?: return
        expiry = scope.launch {
            delay((armed.armedAtMillis + CallModeMachine.ARM_WINDOW_MILLIS + 1 - now()).coerceAtLeast(0))
            dispatch(CallModeEvent.Expire(now()))
        }
    }
}

/** What the ongoing-call notification says (ADR-061, ADR-096). */
data class CallNotificationContent(val title: Int)

/**
 * The ongoing-call notification's words for each mode. Every mode, Private above all, uses the same neutral title
 * ("Call in progress"): no partner name, no content, no mode. The string has no format argument, so nothing can be
 * formatted into it (checked in tests against strings.xml).
 */
object CallNotification {
    fun contentFor(mode: CallMode?): CallNotificationContent = when (mode) {
        CallMode.Standard, CallMode.Private, CallMode.Sleep, null -> NEUTRAL
    }

    private val NEUTRAL = CallNotificationContent(R.string.call_notification_title)
}
