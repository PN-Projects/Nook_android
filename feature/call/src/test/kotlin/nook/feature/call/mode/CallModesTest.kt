package nook.feature.call.mode

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.platform.NookClock
import nook.core.rtc.quality.AudioProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

/** ADR-096: what each mode does to the call, the window protection and the audio profile, with a fake call. */
@OptIn(ExperimentalCoroutinesApi::class)
class CallModesTest {
    private class FakeControls : CallModeControls {
        override val active = MutableStateFlow(false)
        var profile = AudioProfile.HighFidelity
        var camera: Boolean? = null
        var calls = 0
        var hangups = 0
        var low = false

        override fun audioProfile() = profile

        override fun lowData() = low

        override fun setCamera(on: Boolean) {
            camera = on
        }

        override fun setAudioProfile(profile: AudioProfile) {
            this.profile = profile
        }

        override fun call() {
            calls++
        }

        override fun hangup() {
            hangups++
            active.value = false
        }
    }

    /** Boot time is the test scheduler's virtual time; the wall clock starts at 2026-12-25 22:00 UTC. */
    private class SchedulerClock(private val scheduler: TestCoroutineScheduler) : NookClock {
        override fun nowEpochMillis() = WALL_START + scheduler.currentTime

        override fun monotonicNanos() = scheduler.currentTime * 1_000_000

        override fun bootElapsedMillis() = scheduler.currentTime
    }

    private class Protections {
        var open = 0
        var taken = 0

        fun protect(): AutoCloseable {
            open++
            taken++
            var closed = false
            return AutoCloseable {
                if (!closed) {
                    closed = true
                    open--
                }
            }
        }
    }

    private class Fixture(scope: TestScope) {
        val controls = FakeControls()
        val protections = Protections()
        val quiets = Protections()
        val modes = CallModes(
            controls,
            SchedulerClock(scope.testScheduler),
            { ZoneOffset.UTC },
            scope.backgroundScope,
            protections::protect,
            quiets::protect,
        ).also {
            it.start()
            // As in the app: the call's first state (no call) is seen before anything is chosen.
            scope.runCurrent()
        }
    }

    @Test
    fun aPrivateCallIsProtectedFromStartToEnd() = runTest {
        val f = Fixture(this)
        runCurrent()
        f.modes.place(CallModeOption.PrivateVideo, cameraGranted = true)
        assertEquals(1, f.controls.calls)
        assertEquals(true, f.controls.camera)
        assertEquals("not before the call is active", 0, f.protections.open)
        f.controls.active.value = true
        runCurrent()
        assertEquals(CallMode.Private, f.modes.state.value.active)
        assertEquals(1, f.protections.open)
        assertEquals("notifications are quiet for the whole call", 1, f.quiets.open)
        f.controls.active.value = false
        runCurrent()
        assertEquals(CallModeState.Idle, f.modes.state.value)
        assertEquals("released when the call ends", 0, f.protections.open)
        assertEquals("notifications come back when the call ends", 0, f.quiets.open)
        assertEquals("the person's profile is untouched", AudioProfile.HighFidelity, f.controls.profile)
    }

    @Test
    fun makingACallPrivateProtectsAtOnceAndOnlyOnce() = runTest {
        val f = Fixture(this)
        f.controls.active.value = true
        runCurrent()
        assertEquals(CallMode.Standard, f.modes.state.value.active)
        assertEquals("a standard call does not quiet notifications", 0, f.quiets.open)
        f.modes.makePrivate()
        assertEquals("synchronously, in the same call", 1, f.protections.open)
        assertEquals(1, f.quiets.open)
        f.modes.makePrivate()
        assertEquals(1, f.protections.taken)
        assertEquals(1, f.quiets.taken)
        f.modes.place(CallModeOption.Voice, cameraGranted = true)
        assertEquals("a choice mid-call keeps it private", 1, f.protections.open)
        f.controls.active.value = false
        runCurrent()
        assertEquals(0, f.protections.open)
        assertEquals(0, f.quiets.open)
    }

    /** Security review M-2: a slow start never turns a Private choice into a standard call. */
    @Test
    fun aPrivateChoiceSurvivesASlowStart() = runTest {
        val f = Fixture(this)
        f.modes.place(CallModeOption.PrivateVideo, cameraGranted = true)
        advanceTimeBy(10 * CallModeMachine.ARM_WINDOW_MILLIS)
        runCurrent()
        assertEquals(CallModeState.Armed(CallMode.Private, 0), f.modes.state.value)
        f.controls.active.value = true
        runCurrent()
        assertEquals(CallMode.Private, f.modes.state.value.active)
        assertEquals(1, f.protections.open)
        assertEquals(1, f.quiets.open)
    }

    @Test
    fun aSleepCallQuietsNothing() = runTest {
        val f = Fixture(this)
        f.modes.place(CallModeOption.Sleep, cameraGranted = false)
        f.controls.active.value = true
        runCurrent()
        assertEquals(0, f.quiets.open)
    }

    @Test
    fun voiceAndVideoAreTheFastPathsAsBefore() = runTest {
        val f = Fixture(this)
        f.modes.place(CallModeOption.Voice, cameraGranted = true)
        assertEquals(false, f.controls.camera)
        f.modes.place(CallModeOption.Video, cameraGranted = false)
        assertEquals("no camera without its permission", false, f.controls.camera)
        f.modes.place(CallModeOption.Video, cameraGranted = true)
        assertEquals(true, f.controls.camera)
        assertEquals(3, f.controls.calls)
        f.modes.place(CallModeOption.MovieNight, cameraGranted = true)
        assertEquals("Movie night is not a call", 3, f.controls.calls)
    }

    @Test
    fun aSleepCallIsAudioOnlyWithQuietVoiceAndPutsTheProfileBack() = runTest {
        val f = Fixture(this)
        f.modes.place(CallModeOption.Sleep, cameraGranted = true)
        assertEquals(false, f.controls.camera)
        assertEquals(AudioProfile.QuietVoice, f.controls.profile)
        f.controls.active.value = true
        runCurrent()
        assertEquals(CallMode.Sleep, f.modes.state.value.active)
        assertEquals(0, f.protections.open)
        f.controls.active.value = false
        runCurrent()
        assertEquals(AudioProfile.HighFidelity, f.controls.profile)
    }

    @Test
    fun aSleepCallWithLowDataUsesDataSaver() = runTest {
        val f = Fixture(this)
        f.controls.low = true
        f.modes.place(CallModeOption.Sleep, cameraGranted = false)
        assertEquals(AudioProfile.DataSaver, f.controls.profile)
    }

    @Test
    fun aProfileChosenDuringTheCallIsKept() = runTest {
        val f = Fixture(this)
        f.modes.place(CallModeOption.Sleep, cameraGranted = false)
        f.controls.active.value = true
        runCurrent()
        f.controls.profile = AudioProfile.SpeechHd
        f.controls.active.value = false
        runCurrent()
        assertEquals(AudioProfile.SpeechHd, f.controls.profile)
    }

    @Test
    fun aSleepChoiceWhoseCallNeverStartsLapsesAndPutsTheProfileBack() = runTest {
        val f = Fixture(this)
        f.modes.place(CallModeOption.Sleep, cameraGranted = false)
        advanceTimeBy(CallModeMachine.ARM_WINDOW_MILLIS)
        runCurrent()
        assertTrue(f.modes.state.value is CallModeState.Armed)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(CallModeState.Idle, f.modes.state.value)
        assertEquals(AudioProfile.HighFidelity, f.controls.profile)
    }

    @Test
    fun aSleepChoiceDuringARunningCallChangesNothing() = runTest {
        val f = Fixture(this)
        f.controls.active.value = true
        runCurrent()
        f.modes.place(CallModeOption.Sleep, cameraGranted = false)
        assertEquals(CallMode.Standard, f.modes.state.value.active)
        assertEquals(AudioProfile.HighFidelity, f.controls.profile)
    }

    @Test
    fun choosingSleepTwiceRemembersTheOwnProfile() = runTest {
        val f = Fixture(this)
        f.modes.place(CallModeOption.Sleep, cameraGranted = false)
        f.modes.place(CallModeOption.Sleep, cameraGranted = false)
        f.modes.place(CallModeOption.Voice, cameraGranted = false)
        assertEquals(AudioProfile.HighFidelity, f.controls.profile)
    }

    @Test
    fun theSleepTimerEndsTheCallAtItsTimeAndNotBefore() = runTest {
        val f = Fixture(this)
        f.modes.place(CallModeOption.Sleep, cameraGranted = false)
        f.controls.active.value = true
        runCurrent()
        f.modes.setSleepTimer(SleepTimerOption.Minutes30)
        assertEquals(30 * MINUTE, f.modes.sleepRemaining())
        advanceTimeBy(30 * MINUTE - 1)
        runCurrent()
        assertEquals(0, f.controls.hangups)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(1, f.controls.hangups)
        assertEquals(CallModeState.Idle, f.modes.state.value)
        assertNull(f.modes.sleepRemaining())
    }

    @Test
    fun aTimerTurnedOffOrChangedNeverFiresEarly() = runTest {
        val f = Fixture(this)
        f.modes.place(CallModeOption.Sleep, cameraGranted = false)
        f.controls.active.value = true
        runCurrent()
        f.modes.setSleepTimer(SleepTimerOption.Minutes30)
        advanceTimeBy(10 * MINUTE)
        f.modes.setSleepTimer(SleepTimerOption.Off)
        advanceTimeBy(60 * MINUTE)
        runCurrent()
        assertEquals(0, f.controls.hangups)
        f.modes.setSleepTimer(SleepTimerOption.Hours2)
        advanceTimeBy(2 * 60 * MINUTE - 1)
        runCurrent()
        assertEquals(0, f.controls.hangups)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(1, f.controls.hangups)
    }

    @Test
    fun untilMorningUsesTheWallClockOnce() = runTest {
        val f = Fixture(this)
        f.modes.place(CallModeOption.Sleep, cameraGranted = false)
        f.controls.active.value = true
        runCurrent()
        // 22:00 UTC: morning is at 07:00, nine hours on.
        f.modes.setSleepTimer(SleepTimerOption.UntilMorning)
        assertEquals(9 * 60 * MINUTE, f.modes.sleepRemaining())
    }

    @Test
    fun aTimerOutsideASleepCallDoesNothing() = runTest {
        val f = Fixture(this)
        f.controls.active.value = true
        runCurrent()
        f.modes.setSleepTimer(SleepTimerOption.Minutes30)
        assertNull(f.modes.sleepRemaining())
        advanceTimeBy(60 * MINUTE)
        runCurrent()
        assertEquals(0, f.controls.hangups)
    }

    private companion object {
        const val MINUTE = 60_000L

        /** 2026-12-25T22:00:00Z. */
        const val WALL_START = 1_798_236_000_000L
    }
}
