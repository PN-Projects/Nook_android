package nook.feature.intimacy

import nook.core.testing.SeededRandomSource
import nook.feature.intimacy.store.Answer
import nook.feature.intimacy.store.LocalRecord
import nook.feature.intimacy.wire.BoundaryReply
import nook.feature.intimacy.wire.BoundaryShare
import nook.feature.intimacy.wire.HeatLevel
import nook.feature.intimacy.wire.IntimacyWire
import nook.feature.intimacy.wire.Session
import nook.feature.intimacy.wire.Stance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The boundaries exchange as pure steps (ADR-109 item 6) and the activity phase table (item 5): nothing is written
 * before sharing, both phones reach the same mutual set, a partner who changes their values within one run is caught
 * (INTIMACY_MODE.md section 6 test 3), and the phase follows both stances.
 */
class BoundaryLedgerTest {
    private val random = SeededRandomSource(109)

    private fun record(yes: Set<Int>): LocalRecord = LocalRecord.fresh(random.nextBytes(32)).copy(
        answers = List(LocalRecord.TOPICS) { if (it in yes) Answer.Yes else Answer.No },
    )

    /** Two phones: A and B with their records and published registers. */
    private class Side(var record: LocalRecord, var share: BoundaryShare?)

    private fun publish(phone: Side, step: BoundaryLedger.Step?) {
        if (step == null) return
        phone.record = step.record
        step.publish?.let { phone.share = it }
    }

    private fun exchange(a: Side, b: Side) {
        repeat(3) {
            publish(a, BoundaryLedger.step(a.record, a.share, b.share, random))
            publish(b, BoundaryLedger.step(b.record, b.share, a.share, random))
        }
    }

    private fun status(me: Side, partner: Side): BoundaryStatus = SpaceModel.boundaries(
        Content(null, null, null, null, me.share, partner.share, emptyList(), emptyList()),
        me.record,
        Topics.ids,
    )

    @Test
    fun `nothing is written before the person shares`() {
        assertNull(BoundaryLedger.step(record(setOf(1)), null, null, random))
    }

    @Test
    fun `both phones reach the same mutual set`() {
        val a = Side(record(setOf(0, 1, 2)), null)
        val b = Side(record(setOf(2, 3)), null)
        publish(a, BoundaryLedger.start(a.record, a.record.answers, Topics.ids, random))
        assertEquals(BoundaryStatus.Waiting, status(a, b))
        publish(b, BoundaryLedger.start(b.record, b.record.answers, Topics.ids, random))
        exchange(a, b)
        assertEquals(listOf(3), (status(a, b) as BoundaryStatus.Ready).mutual)
        assertEquals(listOf(3), (status(b, a) as BoundaryStatus.Ready).mutual)
        // Settled: another step writes nothing.
        assertNull(BoundaryLedger.step(a.record, a.share, b.share, random))
    }

    @Test
    fun `a partner changing round one within a run is detected`() {
        val a = Side(record(setOf(0, 1)), null)
        val b = Side(record(setOf(1)), null)
        publish(a, BoundaryLedger.start(a.record, a.record.answers, Topics.ids, random))
        publish(b, BoundaryLedger.start(b.record, b.record.answers, Topics.ids, random))
        exchange(a, b)
        assertTrue(status(b, a) is BoundaryStatus.Ready)
        val shared = assertNotNullShare(a.share)
        a.share = BoundaryShare(shared.runId, shared.round1.reversed(), shared.reply)
        publish(b, BoundaryLedger.step(b.record, b.share, a.share, random))
        assertEquals(BoundaryStatus.CouldNotVerify, status(b, a))
        // Changing back does not clear it: the pin stays void for that run.
        a.share = shared
        publish(b, BoundaryLedger.step(b.record, b.share, a.share, random))
        assertEquals(BoundaryStatus.CouldNotVerify, status(b, a))
    }

    @Test
    fun `a partner run with a value off the curve is never answered`() {
        // Security review: only points of the curve are ever answered; a twist value voids the run (fail closed).
        val a = Side(record(setOf(0, 1)), null)
        val b = Side(record(setOf(1)), null)
        publish(a, BoundaryLedger.start(a.record, a.record.answers, Topics.ids, random))
        publish(b, BoundaryLedger.start(b.record, b.record.answers, Topics.ids, random))
        val shared = assertNotNullShare(a.share)
        val twist = ByteArray(32).also { it[0] = 2 }
        a.share = BoundaryShare(shared.runId, shared.round1.toMutableList().also { it[3] = twist }, shared.reply)
        publish(b, BoundaryLedger.step(b.record, b.share, a.share, random))
        assertEquals(BoundaryStatus.CouldNotVerify, status(b, a))
        assertNull(assertNotNullShare(b.share).reply)
        assertTrue(requireNotNull(b.record.pin).void)
    }

    @Test
    fun `a topic this person no longer marks is dropped from the mutual set at once`() {
        val a = Side(record(setOf(0, 1)), null)
        val b = Side(record(setOf(0, 1)), null)
        publish(a, BoundaryLedger.start(a.record, a.record.answers, Topics.ids, random))
        publish(b, BoundaryLedger.start(b.record, b.record.answers, Topics.ids, random))
        exchange(a, b)
        assertEquals(listOf(1, 2), (status(a, b) as BoundaryStatus.Ready).mutual)
        a.record = a.record.copy(answers = a.record.answers.toMutableList().also { it[1] = Answer.No })
        assertEquals(listOf(1), (status(a, b) as BoundaryStatus.Ready).mutual)
    }

    @Test
    fun `a second, different reply to the same run is detected`() {
        val a = Side(record(setOf(0, 1)), null)
        val b = Side(record(setOf(1)), null)
        publish(a, BoundaryLedger.start(a.record, a.record.answers, Topics.ids, random))
        publish(b, BoundaryLedger.start(b.record, b.record.answers, Topics.ids, random))
        exchange(a, b)
        val shared = assertNotNullShare(a.share)
        val reply = requireNotNull(shared.reply)
        a.share = BoundaryShare(shared.runId, shared.round1, BoundaryReply(reply.forRun, reply.values.reversed()))
        publish(b, BoundaryLedger.step(b.record, b.share, a.share, random))
        assertEquals(BoundaryStatus.CouldNotVerify, status(b, a))
    }

    @Test
    fun `a new run from the partner is answered again`() {
        val a = Side(record(setOf(0)), null)
        val b = Side(record(setOf(0, 4)), null)
        publish(a, BoundaryLedger.start(a.record, a.record.answers, Topics.ids, random))
        publish(b, BoundaryLedger.start(b.record, b.record.answers, Topics.ids, random))
        exchange(a, b)
        assertEquals(listOf(1), (status(a, b) as BoundaryStatus.Ready).mutual)
        // A edits and shares again: a new run; B answers it and both see the new mutual set.
        val edited = List(LocalRecord.TOPICS) { if (it == 0 || it == 4) Answer.Maybe else Answer.No }
        a.record = a.record.copy(answers = edited)
        publish(a, BoundaryLedger.start(a.record, a.record.answers, Topics.ids, random))
        exchange(a, b)
        assertEquals(listOf(1, 5), (status(a, b) as BoundaryStatus.Ready).mutual)
        assertEquals(listOf(1, 5), (status(b, a) as BoundaryStatus.Ready).mutual)
    }

    @Test
    fun `the phase follows both stances`() {
        val id = ByteArray(IntimacyWire.ID_SIZE) { 1 }
        val other = ByteArray(IntimacyWire.ID_SIZE) { 2 }
        val session = Session(id, nook.feature.intimacy.wire.ActivityKind.QuestionCards, HeatLevel.Romantic, id)
        fun stance(flags: Int, about: ByteArray = session.tag) = Stance(HeatLevel.Romantic, about, flags)
        assertEquals(Phase.Idle, SpaceModel.phase(null, stance(Stance.JOINED), stance(Stance.JOINED)))
        assertEquals(Phase.Idle, SpaceModel.phase(session, null, null))
        assertEquals(Phase.Proposed(byMe = true), SpaceModel.phase(session, stance(Stance.JOINED), null))
        // A stance about another session does not count.
        assertEquals(
            Phase.Proposed(byMe = true),
            SpaceModel.phase(session, stance(Stance.JOINED), stance(Stance.JOINED, other)),
        )
        assertEquals(Phase.Running, SpaceModel.phase(session, stance(Stance.JOINED), stance(Stance.JOINED)))
        assertEquals(
            Phase.Paused(byMe = false, byPartner = true),
            SpaceModel.phase(session, stance(Stance.JOINED), stance(Stance.JOINED or Stance.PAUSED)),
        )
        assertEquals(
            Phase.Ended(byMe = false),
            SpaceModel.phase(session, stance(Stance.JOINED or Stance.PAUSED), stance(Stance.JOINED or Stance.STOPPED)),
        )
        // A decline before joining ends it too.
        assertEquals(Phase.Ended(byMe = true), SpaceModel.phase(session, stance(Stance.STOPPED), stance(Stance.JOINED)))
    }

    @Test
    fun `a session rewritten under the same id needs a new join`() {
        // Security review: consent binds to the exact session (its level included), not to its id.
        val id = ByteArray(IntimacyWire.ID_SIZE) { 1 }
        val kind = nook.feature.intimacy.wire.ActivityKind.QuestionCards
        val joined = Session(id, kind, HeatLevel.Romantic, id)
        val raised = Session(id, kind, HeatLevel.Spicy, id)
        val mine = Stance(HeatLevel.Romantic, joined.tag, Stance.JOINED)
        // The partner's build rewrites the session at a higher level and joins it: this person's join does not count.
        val theirs = Stance(HeatLevel.Spicy, raised.tag, Stance.JOINED)
        assertEquals(Phase.Proposed(byMe = false), SpaceModel.phase(raised, mine, theirs))
        // A stance naming the bare id never counts either.
        assertEquals(Phase.Idle, SpaceModel.phase(joined, Stance(HeatLevel.Romantic, id, Stance.JOINED), null))
    }

    private fun assertNotNullShare(share: BoundaryShare?): BoundaryShare {
        assertNotNull(share)
        return requireNotNull(share)
    }
}
