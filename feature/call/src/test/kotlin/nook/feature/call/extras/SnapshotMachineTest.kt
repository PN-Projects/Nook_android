package nook.feature.call.extras

import nook.core.protocol.overlay.CallExtrasMessage
import nook.core.protocol.overlay.SnapshotReply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** ADR-119: "a consented snapshot never occurs without a fresh acceptance" (ROADMAP M9D), as a pure machine. */
class SnapshotMachineTest {
    private val second = 1_000_000_000L

    private fun List<SnapshotEffect>.sent(): List<CallExtrasMessage> = filterIsInstance<SnapshotEffect.Send>().map {
        it.message
    }

    private fun List<SnapshotEffect>.captures(): List<Long> = filterIsInstance<SnapshotEffect.Capture>().map {
        it.request
    }

    @Test
    fun theAskerCapturesOnlyAfterTheAcceptOfItsOwnRequestAndTheCountdown() {
        val machine = SnapshotMachine()
        assertEquals(listOf(CallExtrasMessage.SnapshotAsk(7)), machine.ask(7, allowed = true, nowNanos = 0).sent())
        assertTrue(
            "an answer to another request counts for nothing",
            machine.partnerAnswered(8, SnapshotReply.Accept, true, 1).isEmpty(),
        )
        assertEquals(SnapshotStage.Asking(7, 0, epoch = 0), machine.stage)
        assertTrue(machine.tick(true, 2 * second).captures().isEmpty())
        machine.partnerAnswered(7, SnapshotReply.Accept, true, 2 * second)
        assertTrue(machine.stage is SnapshotStage.Countdown)
        assertTrue("not before the countdown ends", machine.tick(true, 4 * second).captures().isEmpty())
        assertEquals(listOf(7L), machine.tick(true, 5 * second).captures())
        assertTrue("exactly once", machine.tick(true, 6 * second).captures().isEmpty())
        assertTrue(machine.captured(7, ok = true, allowed = true))
        assertEquals(SnapshotStage.Idle, machine.stage)
    }

    @Test
    fun theAskedPhoneCapturesOnlyAfterThePersonsOwnAcceptInThatDialog() {
        val machine = SnapshotMachine()
        assertTrue(machine.partnerAsked(3, allowed = true, nowNanos = 0).isEmpty())
        assertEquals(SnapshotStage.Asked(3, 0, epoch = 0), machine.stage)
        assertTrue("time alone never accepts", machine.tick(true, 29 * second).captures().isEmpty())
        assertTrue("an accept for another dialog does nothing", machine.accept(4, true, 29 * second).isEmpty())
        val accepted = machine.accept(3, true, 29 * second)
        assertEquals(listOf(CallExtrasMessage.SnapshotAnswer(3, SnapshotReply.Accept)), accepted.sent())
        assertEquals(listOf(3L), machine.tick(true, 32 * second).captures())
    }

    @Test
    fun anAcceptAfterThirtySecondsIsNotAnAcceptance() {
        val machine = SnapshotMachine()
        machine.partnerAsked(3, true, 0)
        val late = machine.accept(3, true, 31 * second)
        assertEquals(listOf(CallExtrasMessage.SnapshotAnswer(3, SnapshotReply.Unavailable)), late.sent())
        assertEquals(SnapshotStage.Idle, machine.stage)
        val asker = SnapshotMachine()
        asker.ask(9, true, 0)
        assertTrue(asker.partnerAnswered(9, SnapshotReply.Accept, true, 31 * second).isEmpty())
        assertTrue(asker.stage is SnapshotStage.Asking)
        val lapsed = asker.tick(true, 31 * second)
        assertEquals(listOf(CallExtrasMessage.SnapshotCancel(9)), lapsed.sent())
        assertTrue(SnapshotEffect.Notify(SnapshotNotice.NoAnswer) in lapsed)
    }

    @Test
    fun aDialogLeftOpenLapsesAsADecline() {
        val machine = SnapshotMachine()
        machine.partnerAsked(5, true, 0)
        val lapsed = machine.tick(true, SnapshotMachine.ANSWER_NANOS + 1)
        assertEquals(listOf(CallExtrasMessage.SnapshotAnswer(5, SnapshotReply.Decline)), lapsed.sent())
        assertTrue(
            "and it cannot be accepted after",
            machine.accept(5, true, SnapshotMachine.ANSWER_NANOS + 2).isEmpty(),
        )
    }

    @Test
    fun thereIsNoStandingPermissionAndRepeatsNeverReopenAnAnsweredQuestion() {
        val machine = SnapshotMachine()
        machine.partnerAsked(1, true, 0)
        machine.accept(1, true, second)
        machine.tick(true, 4 * second)
        machine.captured(1, ok = true, allowed = true)
        // The same Ask again (a repeat from the lossy channel, or a replay) opens nothing.
        assertTrue(machine.partnerAsked(1, true, 4 * second).isEmpty())
        assertEquals(SnapshotStage.Idle, machine.stage)
        // A new request needs its own dialog and its own Accept.
        machine.partnerAsked(2, true, 5 * second)
        assertEquals(SnapshotStage.Asked(2, 5 * second, epoch = 0), machine.stage)
        assertTrue(machine.tick(true, 10 * second).captures().isEmpty())
    }

    @Test
    fun anUnfitPhoneAnswersUnavailableWithoutADialogAndNeverAsks() {
        val machine = SnapshotMachine()
        val answer = machine.partnerAsked(6, allowed = false, nowNanos = 0)
        assertEquals(listOf(CallExtrasMessage.SnapshotAnswer(6, SnapshotReply.Unavailable)), answer.sent())
        assertEquals(SnapshotStage.Idle, machine.stage)
        val ask = machine.ask(7, allowed = false, nowNanos = 0)
        assertTrue(ask.sent().isEmpty())
        assertEquals(listOf(SnapshotEffect.Notify(SnapshotNotice.NotNow)), ask)
    }

    @Test
    fun becomingUnfitDuringTheCountdownMeansNoStill() {
        val machine = SnapshotMachine()
        machine.ask(4, true, 0)
        machine.partnerAnswered(4, SnapshotReply.Accept, true, 0)
        // Covered, or the call made Private, a moment before the end.
        val stopped = machine.restrict()
        assertEquals(listOf(CallExtrasMessage.SnapshotCancel(4)), stopped.sent())
        assertTrue(machine.tick(true, 10 * second).captures().isEmpty())
        // A tick that finds the phone unfit ends it too.
        val other = SnapshotMachine()
        other.ask(5, true, 0)
        other.partnerAnswered(5, SnapshotReply.Accept, true, 0)
        assertTrue(other.tick(false, 10 * second).captures().isEmpty())
        assertEquals(SnapshotStage.Idle, other.stage)
    }

    @Test
    fun aStillThatComesBackAfterTheRequestEndedIsNeverKept() {
        val machine = SnapshotMachine()
        machine.ask(4, true, 0)
        machine.partnerAnswered(4, SnapshotReply.Accept, true, 0)
        machine.tick(true, 3 * second)
        machine.restrict()
        assertFalse(machine.captured(4, ok = true, allowed = true))
        val unfit = SnapshotMachine()
        unfit.ask(4, true, 0)
        unfit.partnerAnswered(4, SnapshotReply.Accept, true, 0)
        unfit.tick(true, 3 * second)
        assertFalse("covered while the frame was taken", unfit.captured(4, ok = true, allowed = false))
    }

    @Test
    fun aPartnerCancelStopsTheDialogAndTheCountdown() {
        val machine = SnapshotMachine()
        machine.partnerAsked(1, true, 0)
        assertEquals(listOf(SnapshotEffect.Notify(SnapshotNotice.Cancelled)), machine.partnerCancelled(1))
        machine.partnerAsked(2, true, 0)
        machine.accept(2, true, second)
        machine.partnerCancelled(2)
        assertTrue(machine.tick(true, 10 * second).captures().isEmpty())
    }

    /** Security review L1: an Accept that lands as the dialog appears is a stray tap, not the acceptance. */
    @Test
    fun anImmediateAcceptDoesNothingAndTheDialogStays() {
        val machine = SnapshotMachine()
        machine.partnerAsked(8, true, 0)
        assertTrue(machine.accept(8, true, 0).isEmpty())
        assertTrue(machine.accept(8, true, SnapshotMachine.ARM_NANOS - 1).isEmpty())
        assertEquals("the question is still open", SnapshotStage.Asked(8, 0, epoch = 0), machine.stage)
        assertTrue(machine.tick(true, 10 * second).captures().isEmpty())
        val accepted = machine.accept(8, true, 10 * second)
        assertEquals(listOf(CallExtrasMessage.SnapshotAnswer(8, SnapshotReply.Accept)), accepted.sent())
    }

    /** Security review L2: a request never crosses into another session, at any stage. */
    @Test
    fun aRequestEndsWhenTheSessionChanges() {
        val asker = SnapshotMachine()
        asker.enter(1)
        asker.ask(4, true, 0)
        assertEquals(listOf(SnapshotEffect.Notify(SnapshotNotice.NotNow)), asker.enter(2))
        assertEquals(SnapshotStage.Idle, asker.stage)
        val late = asker.partnerAnswered(4, SnapshotReply.Accept, true, 1)
        assertTrue("an Accept in the new session matches nothing", late.isEmpty())
        assertEquals(SnapshotStage.Idle, asker.stage)
        val counting = SnapshotMachine()
        counting.enter(1)
        counting.partnerAsked(5, true, 0)
        counting.accept(5, true, second)
        assertTrue(counting.stage is SnapshotStage.Countdown)
        counting.enter(2)
        assertTrue("no still after the session changed", counting.tick(true, 10 * second).captures().isEmpty())
        val capturing = SnapshotMachine()
        capturing.enter(1)
        capturing.ask(6, true, 0)
        capturing.partnerAnswered(6, SnapshotReply.Accept, true, 0)
        capturing.tick(true, 4 * second)
        assertTrue(capturing.stage is SnapshotStage.Capturing)
        capturing.enter(2)
        assertFalse("a still from the old session is not kept", capturing.captured(6, ok = true, allowed = true))
        val same = SnapshotMachine()
        same.enter(3)
        same.ask(7, true, 0)
        assertTrue("the same session changes nothing", same.enter(3).isEmpty())
        assertEquals(SnapshotStage.Asking(7, 0, epoch = 3), same.stage)
    }

    /**
     * Property: over random event sequences, every capture follows an acceptance of that very request (the person's
     * own Accept of the dialog, or the partner's Accept of this phone's own ask), given after it was asked and within
     * the answer window, while the phone is fit, in the same session; and no request is captured twice.
     */
    @Test
    fun everyCaptureFollowsAFreshAcceptanceOfThatRequest() {
        repeat(SEQUENCES) { seed -> runSequence(seed) }
    }

    private fun runSequence(seed: Int) {
        val random = Random(seed)
        val machine = SnapshotMachine()
        val asked = HashMap<Long, Long>()
        val accepted = HashMap<Long, Long>()
        val captured = HashSet<Pair<Long, Long>>()
        val acceptedIn = HashMap<Long, Int>()
        var now = 0L
        var epoch = 0
        repeat(STEPS) {
            now += random.nextLong(0, 4 * second)
            val id = random.nextLong(1, IDS)
            val allowed = random.nextInt(5) != 0
            // Now and then a quick reconnect: the next events belong to another session.
            if (random.nextInt(SESSION_CHANGE) == 0) epoch++
            val before = machine.stage
            val effects = machine.enter(epoch) + step(machine, random.nextInt(9), id, allowed, now, random)
            val after = machine.stage
            if ((after is SnapshotStage.Asking || after is SnapshotStage.Asked) && after != before) {
                asked[id] = now
                accepted.remove(id)
            }
            if (after is SnapshotStage.Countdown && before !is SnapshotStage.Countdown) {
                accepted[after.request] = now
                acceptedIn[after.request] = epoch
            }
            effects.captures().forEach { request ->
                assertEquals("seed $seed: $request captured in another session", epoch, acceptedIn[request])
                val askedAt = asked[request]
                val acceptedAt = accepted[request]
                assertTrue("seed $seed: capture of $request without acceptance", askedAt != null && acceptedAt != null)
                assertTrue("seed $seed: accepted after asking", acceptedAt!! >= askedAt!!)
                assertTrue("seed $seed: in the window", acceptedAt - askedAt <= SnapshotMachine.ANSWER_NANOS)
                assertTrue("seed $seed: $request captured twice", captured.add(request to askedAt))
                assertTrue("seed $seed: captured while unfit", allowed)
            }
            val capturing = machine.stage as? SnapshotStage.Capturing
            if (capturing != null && random.nextInt(4) == 0) {
                machine.captured(capturing.request, random.nextBoolean(), allowed)
            }
        }
    }

    // One branch per event of the machine.
    @Suppress("CyclomaticComplexMethod", "LongParameterList")
    private fun step(
        machine: SnapshotMachine,
        event: Int,
        id: Long,
        allowed: Boolean,
        now: Long,
        random: Random,
    ): List<SnapshotEffect> = when (event) {
        0 -> machine.ask(id, allowed, now)
        1 -> machine.partnerAsked(id, allowed, now)
        2 -> machine.accept(id, allowed, now)
        3 -> machine.decline(id)
        4 -> machine.partnerAnswered(id, SnapshotReply.entries.random(random), allowed, now)
        5 -> machine.partnerCancelled(id)
        6 -> machine.restrict()
        7 -> machine.cancel()
        else -> machine.tick(allowed, now)
    }

    private companion object {
        const val SEQUENCES = 300
        const val STEPS = 200
        const val IDS = 40L
        const val SESSION_CHANGE = 25
    }
}
