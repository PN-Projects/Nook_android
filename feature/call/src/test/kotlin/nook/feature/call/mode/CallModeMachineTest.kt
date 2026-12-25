package nook.feature.call.mode

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.constant
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.map
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.feature.call.mode.CallModeMachine.ARM_WINDOW_MILLIS
import nook.feature.call.mode.CallModeMachine.reduce
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-096: the call mode state machine, by example and as properties over random event sequences. */
class CallModeMachineTest {
    private val idle: CallModeState = CallModeState.Idle

    @Test
    fun aChosenModeTakesEffectWhenItsCallBecomesActive() {
        for (mode in CallMode.entries) {
            val armed = reduce(idle, CallModeEvent.Choose(mode, atMillis = 1_000))
            assertEquals(CallModeState.Armed(mode, 1_000), armed)
            assertNull("nothing is in force before the call", armed.active)
            val running = reduce(armed, CallModeEvent.CallActive(atMillis = 1_500))
            assertEquals(mode, running.active)
        }
    }

    @Test
    fun aCallWithoutAFreshSleepChoiceIsStandard() {
        assertEquals(CallMode.Standard, reduce(idle, CallModeEvent.CallActive(0)).active)
        val stale = CallModeState.Armed(CallMode.Sleep, armedAtMillis = 0)
        assertEquals(CallMode.Standard, reduce(stale, CallModeEvent.CallActive(ARM_WINDOW_MILLIS + 1)).active)
        assertEquals(CallMode.Sleep, reduce(stale, CallModeEvent.CallActive(ARM_WINDOW_MILLIS)).active)
        // A clock that went backwards (never with boot time) is not trusted either.
        assertEquals(CallMode.Standard, reduce(stale, CallModeEvent.CallActive(-1)).active)
    }

    /** Security review M-2: a Private choice is never downgraded by a slow start, a stale clock or an Expire. */
    @Test
    fun aPrivateChoiceIsNeverDowngraded() {
        val armed = CallModeState.Armed(CallMode.Private, armedAtMillis = 0)
        for (at in listOf(-1L, 0L, ARM_WINDOW_MILLIS, ARM_WINDOW_MILLIS + 1, Long.MAX_VALUE)) {
            assertEquals(CallMode.Private, reduce(armed, CallModeEvent.CallActive(at)).active)
            assertEquals("a Private choice does not lapse", armed, reduce(armed, CallModeEvent.Expire(at)))
        }
        val expiredFirst = reduce(armed, CallModeEvent.Expire(ARM_WINDOW_MILLIS + 1))
        assertEquals(CallMode.Private, reduce(expiredFirst, CallModeEvent.CallActive(ARM_WINDOW_MILLIS + 2)).active)
        // Only a new choice replaces it.
        val replaced = reduce(armed, CallModeEvent.Choose(CallMode.Standard, 5))
        assertEquals(CallMode.Standard, reduce(replaced, CallModeEvent.CallActive(6)).active)
    }

    @Test
    fun aChoiceLapsesAfterTheWindowAndOnlyThen() {
        val armed = CallModeState.Armed(CallMode.Sleep, armedAtMillis = 100)
        assertEquals(armed, reduce(armed, CallModeEvent.Expire(100 + ARM_WINDOW_MILLIS)))
        assertEquals(idle, reduce(armed, CallModeEvent.Expire(101 + ARM_WINDOW_MILLIS)))
        val standard = CallModeState.Armed(CallMode.Standard, armedAtMillis = 100)
        assertEquals(idle, reduce(standard, CallModeEvent.Expire(101 + ARM_WINDOW_MILLIS)))
        val running = CallModeState.Running(CallMode.Sleep)
        assertEquals("a running call never expires", running, reduce(running, CallModeEvent.Expire(Long.MAX_VALUE)))
    }

    @Test
    fun aRunningCallIgnoresANewChoice() {
        val running = CallModeState.Running(CallMode.Private)
        for (mode in CallMode.entries) assertEquals(running, reduce(running, CallModeEvent.Choose(mode, 5)))
    }

    @Test
    fun privateIsOneWayDuringACall() {
        val standard = CallModeState.Running(CallMode.Standard)
        val made = reduce(standard, CallModeEvent.MakePrivate)
        assertEquals(CallMode.Private, made.active)
        assertEquals(made, reduce(made, CallModeEvent.MakePrivate))
        val sleep = CallModeState.Running(CallMode.Sleep)
        assertEquals("Sleep stays Sleep", sleep, reduce(sleep, CallModeEvent.MakePrivate))
        assertEquals("no call, nothing to make private", idle, reduce(idle, CallModeEvent.MakePrivate))
    }

    @Test
    fun onlyASleepCallHasATimer() {
        val sleep = CallModeState.Running(CallMode.Sleep)
        val timed = reduce(sleep, CallModeEvent.SleepTimer(SleepTimerOption.Hour1, 3_600_000))
        assertEquals(CallModeState.Running(CallMode.Sleep, SleepTimerOption.Hour1, 3_600_000), timed)
        assertEquals(sleep, reduce(timed, CallModeEvent.SleepTimer(SleepTimerOption.Off, null)))
        // An end without a choice, or a choice without an end, is no timer.
        assertEquals(sleep, reduce(timed, CallModeEvent.SleepTimer(SleepTimerOption.Hour1, null)))
        assertEquals(sleep, reduce(timed, CallModeEvent.SleepTimer(SleepTimerOption.Off, 9)))
        for (mode in listOf(CallMode.Standard, CallMode.Private)) {
            val other = CallModeState.Running(mode)
            assertEquals(other, reduce(other, CallModeEvent.SleepTimer(SleepTimerOption.Hours2, 1)))
        }
    }

    @Test
    fun theEndOfACallAlwaysReturnsToIdle() {
        val states = listOf(
            idle,
            CallModeState.Running(CallMode.Standard),
            CallModeState.Running(CallMode.Private),
            CallModeState.Running(CallMode.Sleep, SleepTimerOption.UntilMorning, 10),
        )
        for (state in states) assertEquals(idle, reduce(state, CallModeEvent.CallEnded))
    }

    /** The call's first state (no call) may be seen after a choice: the choice must not be lost (fail closed). */
    @Test
    fun aChoiceSurvivesANoCallSeenBeforeItsCall() {
        val armed = CallModeState.Armed(CallMode.Private, 0)
        val still = reduce(armed, CallModeEvent.CallEnded)
        assertEquals(armed, still)
        assertEquals(CallMode.Private, reduce(still, CallModeEvent.CallActive(10)).active)
    }

    /**
     * Invariants over any sequence: total, no mode survives an end, Private never lifts mid-call, and a Private choice
     * is never downgraded before its call (security review M-2).
     */
    @Test
    fun randomSequencesKeepTheInvariants() = runTest {
        checkAll(PropTestConfig(seed = SEED, iterations = PROPERTY_RUNS), Arb.list(events, 0..40)) { sequence ->
            var state = idle
            for (event in sequence) {
                val next = reduce(state, event)
                if (event == CallModeEvent.CallEnded) {
                    assertEquals(if (state is CallModeState.Armed) state else idle, next)
                }
                if (state is CallModeState.Armed && state.mode == CallMode.Private && event !is CallModeEvent.Choose) {
                    val kept = next == state || next == CallModeState.Running(CallMode.Private)
                    assertTrue("a Private choice is kept until its call or a new choice", kept)
                }
                if (state is CallModeState.Running && next is CallModeState.Running) {
                    if (state.mode == CallMode.Private) assertEquals(CallMode.Private, next.mode)
                    if (state.mode != next.mode) {
                        assertTrue(state.mode == CallMode.Standard && next.mode == CallMode.Private)
                    }
                }
                if (next is CallModeState.Running && next.mode != CallMode.Sleep) {
                    assertNull("only Sleep has a timer", next.sleepEndsAtMillis)
                }
                if (next is CallModeState.Running) {
                    assertEquals(next.sleepEndsAtMillis == null, next.sleepTimer == SleepTimerOption.Off)
                }
                state = next
            }
        }
    }

    private val times = Arb.long(-10L..100_000L)
    private val events: Arb<CallModeEvent> = Arb.choice(
        Arb.enum<CallMode>().map { CallModeEvent.Choose(it, 0) },
        times.map { CallModeEvent.CallActive(it) },
        Arb.constant(CallModeEvent.CallEnded),
        times.map { CallModeEvent.Expire(it) },
        Arb.constant(CallModeEvent.MakePrivate),
        Arb.enum<SleepTimerOption>().map { option ->
            CallModeEvent.SleepTimer(option, if (option == SleepTimerOption.Off) null else 5L)
        },
    )

    private companion object {
        const val PROPERTY_RUNS = 2_000
        const val SEED = 20_261_225L
    }
}
