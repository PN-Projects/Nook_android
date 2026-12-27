package nook.feature.intimacy.call

import nook.feature.intimacy.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Intimacy Call Mode's rules (ADR-121 item 1), by example over every phase and as a property over random sequences of
 * inputs: a call starts only once both joined, a pause always veils, an ended activity hangs up, a call that ended
 * stops the activity once and is never started again for the same session, and the section closing ends the call.
 */
class CallRulesTest {
    private val tag = ByteArray(16) { 1 }
    private val other = ByteArray(16) { 2 }

    @Test
    fun `nothing starts before both joined, and the proposal is already unrecorded`() {
        val proposed = CallRules.decide(CallTrack(), LiveCall(tag, Phase.Proposed(byMe = true)), inCall = false)
        assertTrue(proposed.effects.isEmpty())
        assertTrue(proposed.unrecorded)
        assertFalse(proposed.veil)
        val idle = CallRules.decide(CallTrack(), null, inCall = false)
        assertTrue(idle.effects.isEmpty())
        assertFalse(idle.unrecorded)
    }

    @Test
    fun `both joined starts the call once, and pause veils it`() {
        val started = CallRules.decide(CallTrack(), LiveCall(tag, Phase.Running), inCall = false)
        assertEquals(listOf(CallEffect.Start), started.effects)
        val connected = CallRules.decide(started.track, LiveCall(tag, Phase.Running), inCall = true)
        assertTrue(connected.effects.isEmpty())
        assertTrue(connected.unrecorded)
        val paused = CallRules.decide(connected.track, LiveCall(tag, Phase.Paused(false, true)), inCall = true)
        assertTrue(paused.veil)
        assertTrue(paused.effects.isEmpty())
        val resumed = CallRules.decide(paused.track, LiveCall(tag, Phase.Running), inCall = true)
        assertFalse(resumed.veil)
        assertTrue(resumed.effects.isEmpty())
    }

    @Test
    fun `stop hangs up, and the ended call is not started again`() {
        var track = CallRules.decide(CallTrack(), LiveCall(tag, Phase.Running), inCall = true).track
        val stopped = CallRules.decide(track, LiveCall(tag, Phase.Ended(byMe = false)), inCall = true)
        assertEquals(listOf(CallEffect.End), stopped.effects)
        assertTrue("the camera stays off until the call is gone", stopped.veil)
        track = CallRules.decide(stopped.track, LiveCall(tag, Phase.Ended(byMe = false)), inCall = true).track
        val gone = CallRules.decide(track, LiveCall(tag, Phase.Ended(byMe = false)), inCall = false)
        assertTrue(gone.effects.isEmpty())
        assertFalse(gone.unrecorded)
    }

    @Test
    fun `a call that ends while the activity runs stops it once, and never restarts for that session`() {
        val on = CallRules.decide(CallTrack(), LiveCall(tag, Phase.Running), inCall = true)
        val dropped = CallRules.decide(on.track, LiveCall(tag, Phase.Running), inCall = false)
        assertEquals(listOf(CallEffect.Stop), dropped.effects)
        val again = CallRules.decide(dropped.track, LiveCall(tag, Phase.Running), inCall = false)
        assertTrue("never a second call for the same session", again.effects.isEmpty())
        // A new session is a new call.
        val next = CallRules.decide(again.track, LiveCall(other, Phase.Running), inCall = false)
        assertEquals(listOf(CallEffect.Start), next.effects)
    }

    @Test
    fun `the section closing during the call veils it and hangs up`() {
        val on = CallRules.decide(CallTrack(), LiveCall(tag, Phase.Running), inCall = true)
        val closed = CallRules.decide(on.track, null, inCall = true)
        assertEquals(listOf(CallEffect.End), closed.effects)
        assertTrue(closed.veil)
        assertTrue(closed.unrecorded)
        // Asked once.
        assertTrue(CallRules.decide(closed.track, null, inCall = true).effects.isEmpty())
    }

    @Test
    fun `another call while Just us is open is left alone`() {
        val decision = CallRules.decide(CallTrack(), null, inCall = true)
        assertTrue(decision.effects.isEmpty())
        assertFalse(decision.veil)
        assertFalse(decision.unrecorded)
    }

    @Test
    fun `property - over random inputs a pause always veils and a session starts at most once`() {
        val random = Random(121)
        val phases = listOf(
            Phase.Idle,
            Phase.Proposed(true),
            Phase.Proposed(false),
            Phase.Running,
            Phase.Paused(true, false),
            Phase.Paused(false, true),
            Phase.Ended(true),
        )
        val tags = listOf(tag, other, ByteArray(16) { 3 })
        repeat(RUNS) {
            var track = CallTrack()
            var lastStart = -1
            var inCall = false
            repeat(STEPS) {
                val live = if (random.nextInt(6) == 0) {
                    null
                } else {
                    LiveCall(tags[random.nextInt(tags.size)], phases[random.nextInt(phases.size)])
                }
                inCall = if (random.nextInt(3) == 0) !inCall else inCall
                val decision = CallRules.decide(track, live, inCall)
                if (live?.phase is Phase.Paused) assertTrue(decision.veil)
                if (live?.phase is Phase.Proposed || live?.phase == Phase.Running) assertTrue(decision.unrecorded)
                if (CallEffect.Start in decision.effects) {
                    assertEquals(Phase.Running, live?.phase)
                    val index = tags.indexOfFirst { it.contentEquals(live?.tag) }
                    assertTrue("a session never starts twice in a row", index != lastStart)
                    lastStart = index
                }
                assertTrue(decision.effects.size <= 2)
                track = decision.track
            }
        }
    }

    private companion object {
        const val RUNS = 200
        const val STEPS = 60
    }
}
