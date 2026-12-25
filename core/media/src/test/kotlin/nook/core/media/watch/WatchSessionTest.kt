package nook.core.media.watch

import nook.core.common.result.Outcome
import nook.core.protocol.watch.WatchAction
import nook.core.protocol.watch.WatchCodec
import nook.core.protocol.watch.WatchId
import nook.core.protocol.watch.WatchMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Two phones in one deterministic simulation (TESTING_STRATEGY.md, ADR-075): skewed clocks, a delayed and lossy
 * network carrying real encoded frames, and players modelled from the effects the sessions emit.
 */
class WatchSessionTest {

    @Test
    fun `both phones start together after the countdown despite a clock offset`() {
        val sim = Sim(offsetB = 5_000_000_000L, delayAtoB = 40.ms, delayBtoA = 40.ms)
        sim.start()
        assertTrue(sim.a.session.phase is WatchPhase.Countdown)
        sim.runFor(3_000.ms)
        assertEquals(WatchPhase.Playing, sim.a.session.phase)
        assertEquals(WatchPhase.Playing, sim.b.session.phase)
        sim.runFor(10_000.ms)
        assertTrue(sim.a.position() > 9_000)
        assertAligned(sim, 5)
    }

    @Test
    fun `a remembered position starts both phones there with the first Play, no new message`() {
        val sim = Sim(offsetB = 1_300_000_000L, delayAtoB = 40.ms, delayBtoA = 40.ms)
        val commands = mutableListOf<WatchMessage.Command>()
        sim.drop = { _, message ->
            if (message is WatchMessage.Command) commands += message
            false
        }
        sim.start(startAt = 2_530_000)
        sim.runFor(3_000.ms)
        assertEquals(WatchPhase.Playing, sim.b.session.phase)
        val first = commands.first()
        assertEquals(WatchAction.Play, first.action)
        assertEquals(2_530_000, first.positionMillis)
        sim.runFor(5_000.ms)
        assertTrue(sim.a.position() in 2_534_000..2_540_000)
        assertAligned(sim, 5)
    }

    @Test
    fun `a start position is held inside the film`() {
        val sim = Sim(offsetB = 0, delayAtoB = 10.ms, delayBtoA = 10.ms)
        val commands = mutableListOf<WatchMessage.Command>()
        sim.drop = { _, message ->
            if (message is WatchMessage.Command) commands += message
            false
        }
        sim.start(startAt = Long.MAX_VALUE)
        assertEquals(FILE.durationMillis, commands.first().positionMillis)
    }

    @Test
    fun `asymmetric delay costs at most half the asymmetry`() {
        val sim = Sim(offsetB = -2_700_000_000L, delayAtoB = 20.ms, delayBtoA = 80.ms)
        sim.start()
        sim.runFor(12_000.ms)
        assertAligned(sim, 35)
    }

    @Test
    fun `a follower whose player runs fast is held in step by speed nudges`() {
        val sim = Sim(offsetB = 123_456_789L, delayAtoB = 30.ms, delayBtoA = 30.ms, skewB = 1.004)
        sim.start()
        var worst = 0L
        repeat(60) {
            sim.runFor(1_000.ms)
            worst = maxOf(worst, abs(sim.a.position() - sim.b.position()))
        }
        // Uncorrected this would be 240 ms after a minute.
        assertTrue("worst drift $worst ms", worst < 60)
        assertAligned(sim, 40)
    }

    @Test
    fun `a large jump is repaired by a seek`() {
        val sim = Sim(offsetB = 0, delayAtoB = 25.ms, delayBtoA = 25.ms)
        sim.start()
        sim.runFor(5_000.ms)
        sim.b.anchorPos += 2_000.0
        sim.runFor(4_000.ms)
        assertAligned(sim, 40)
    }

    @Test
    fun `a follower whose seeks take time is not seeked again while one lands and converges`() {
        val sim = Sim(offsetB = 0, delayAtoB = 25.ms, delayBtoA = 25.ms)
        // Slower than the seek cooldown: without the buffering guard a second seek lands on top of the first.
        sim.b.seekLatency = 2_500.ms
        sim.start()
        sim.runFor(5_000.ms)
        sim.b.anchorPos -= 2_000.0
        sim.runFor(60_000.ms)
        assertEquals(0, sim.b.seeksWhileLanding)
        // The learned lead and the backoff bound the seeks; speed closes the rest.
        assertTrue("seeks ${sim.b.seeks}", sim.b.seeks <= 5)
        assertAligned(sim, 40)
    }

    @Test
    fun `either phone pauses, seeks and resumes both`() {
        val sim = Sim(offsetB = 1_000_000_000L, delayAtoB = 50.ms, delayBtoA = 50.ms)
        sim.start()
        sim.runFor(5_000.ms)
        sim.act(sim.b) { now -> pause(PlayerSnapshot(sim.b.position(), true), now) }
        sim.runFor(1_000.ms)
        assertFalse(sim.a.playing)
        assertFalse(sim.b.playing)
        assertAligned(sim, 5)

        sim.act(sim.a) { now -> seek(60_000, now) }
        sim.runFor(1_000.ms)
        assertEquals(60_000L, sim.a.position())
        assertEquals(60_000L, sim.b.position())

        sim.act(sim.b) { now -> play(PlayerSnapshot(sim.b.position(), false), now) }
        sim.runFor(3_000.ms)
        assertTrue(sim.a.playing && sim.b.playing)
        assertAligned(sim, 5)
        assertTrue(sim.a.position() in 62_000..63_100)
    }

    @Test
    fun `a race between two seeks converges on the leader's`() {
        val sim = Sim(offsetB = 0, delayAtoB = 60.ms, delayBtoA = 60.ms)
        sim.start()
        sim.runFor(5_000.ms)
        sim.act(sim.a) { now -> seek(100_000, now) }
        sim.act(sim.b) { now -> seek(200_000, now) }
        sim.runFor(1_500.ms)
        assertAligned(sim, 10)
        assertTrue(sim.a.position() in 100_000..102_000)
    }

    @Test
    fun `a lost command is repaired by the next heartbeat`() {
        val sim = Sim(offsetB = 0, delayAtoB = 30.ms, delayBtoA = 30.ms)
        sim.start()
        sim.runFor(5_000.ms)
        sim.drop = { from, message -> from === sim.b && message is WatchMessage.Command }
        sim.act(sim.b) { now -> pause(PlayerSnapshot(sim.b.position(), true), now) }
        sim.runFor(200.ms)
        sim.drop = { _, _ -> false }
        assertTrue(sim.a.playing)
        sim.runFor(2_500.ms)
        assertFalse(sim.a.playing)
        assertAligned(sim, 5)
    }

    @Test
    fun `a stall pauses both and recovery resumes both from the stall`() {
        val sim = Sim(offsetB = 0, delayAtoB = 30.ms, delayBtoA = 30.ms)
        sim.start()
        sim.runFor(5_000.ms)
        val at = sim.b.position()
        sim.act(sim.b) { now -> playerStalled(at, now) }
        sim.runFor(500.ms)
        assertEquals(WatchPhase.Waiting(WatchWait.PartnerBuffering), sim.a.session.phase)
        assertFalse(sim.a.playing)
        sim.runFor(2_000.ms)
        sim.act(sim.b) { now -> playerReady(at, now) }
        sim.runFor(2_000.ms)
        assertTrue(sim.a.playing && sim.b.playing)
        assertAligned(sim, 5)
    }

    @Test
    fun `a different file ends the session on both phones`() {
        val sim = Sim(offsetB = 0, delayAtoB = 30.ms, delayBtoA = 30.ms)
        sim.act(sim.a) { now -> propose(FILE, now) }
        sim.runFor(100.ms)
        assertTrue(sim.b.session.phase is WatchPhase.Invited)
        sim.act(sim.b) { now -> accept(FILE.size, ByteArray(32) { 9 }, now) }
        sim.runFor(100.ms)
        assertEquals(WatchPhase.Ended(WatchEnd.DifferentFile), sim.a.session.phase)
        assertEquals(WatchPhase.Ended(WatchEnd.DifferentFile), sim.b.session.phase)
        assertTrue(sim.a.closed && sim.b.closed)
    }

    @Test
    fun `leaving ends the partner's session and a second proposal is declined as busy`() {
        val sim = Sim(offsetB = 0, delayAtoB = 30.ms, delayBtoA = 30.ms)
        sim.start()
        sim.runFor(4_000.ms)
        val busy = sim.b.session.receive(
            WatchMessage.Propose(WatchId(ByteArray(8) { 7 }), 10, ByteArray(32), 0, "x"),
            0,
            PlayerSnapshot(0, true),
            0,
        )
        assertTrue(busy.single().let { it is WatchEffect.Send && it.message is WatchMessage.Decline })
        sim.act(sim.b) { leave() }
        sim.runFor(100.ms)
        assertEquals(WatchPhase.Ended(WatchEnd.PartnerLeft), sim.a.session.phase)
        assertEquals(WatchPhase.Ended(WatchEnd.Left), sim.b.session.phase)
        assertTrue(sim.a.closed && sim.b.closed)
    }

    @Test
    fun `a link loss pauses and the session survives the reconnect`() {
        val sim = Sim(offsetB = 0, delayAtoB = 30.ms, delayBtoA = 30.ms)
        sim.start()
        sim.runFor(5_000.ms)
        sim.act(sim.a) { now -> linkLost(now) }
        sim.act(sim.b) { now -> linkLost(now) }
        assertFalse(sim.a.playing || sim.b.playing)
        sim.runFor(1_000.ms)
        sim.act(sim.a) { now -> linkBack(PlayerSnapshot(sim.a.position(), false), now) }
        sim.act(sim.b) { now -> linkBack(PlayerSnapshot(sim.b.position(), false), now) }
        sim.runFor(1_000.ms)
        sim.act(sim.a) { now -> play(PlayerSnapshot(sim.a.position(), false), now) }
        sim.runFor(3_000.ms)
        assertTrue(sim.a.playing && sim.b.playing)
        assertAligned(sim, 10)
    }

    @Test
    fun `a lost Ready is resent and both phones still start`() {
        val sim = Sim(offsetB = 0, delayAtoB = 30.ms, delayBtoA = 30.ms)
        var dropped = 0
        sim.drop = { from, message -> from === sim.b && message is WatchMessage.Ready && dropped++ == 0 }
        sim.start()
        sim.runFor(6_000.ms)
        assertEquals(1, minOf(dropped, 1))
        assertEquals(WatchPhase.Playing, sim.a.session.phase)
        assertEquals(WatchPhase.Playing, sim.b.session.phase)
        assertAligned(sim, 10)
    }

    @Test
    fun `a lost start command is repaired from the leader's heartbeat`() {
        val sim = Sim(offsetB = 0, delayAtoB = 30.ms, delayBtoA = 30.ms)
        sim.drop = { from, message -> from === sim.a && message is WatchMessage.Command }
        sim.start()
        sim.runFor(8_000.ms)
        assertEquals(WatchPhase.Playing, sim.b.session.phase)
        assertTrue(sim.b.playing)
        assertAligned(sim, 40)
    }

    @Test
    fun `a command reaching a phone that already left does not revive the session`() {
        val sim = Sim(offsetB = 0, delayAtoB = 90.ms, delayBtoA = 90.ms)
        sim.start()
        sim.runFor(5_000.ms)
        sim.act(sim.b) { now -> seek(90_000, now) }
        sim.act(sim.a) { leave() }
        sim.runFor(1_000.ms)
        assertEquals(WatchPhase.Ended(WatchEnd.Left), sim.a.session.phase)
        assertEquals(WatchPhase.Ended(WatchEnd.PartnerLeft), sim.b.session.phase)
        assertFalse(sim.a.session.wantsSession)
    }

    @Test
    fun `no heartbeat sent inside a command's lead makes the follower seek back`() {
        // The leader's heartbeat falls at every phase of the 2-second cycle relative to the seek.
        for (shift in 0 until 20) {
            val sim = Sim(offsetB = 0, delayAtoB = 50.ms, delayBtoA = 50.ms)
            sim.start()
            sim.runFor(5_000.ms + shift * 100.ms)
            sim.act(sim.a) { now -> seek(100_000, now) }
            sim.runFor(600.ms)
            val after = sim.b.position()
            sim.runFor(2_500.ms)
            assertTrue("shift $shift: b at ${sim.b.position()}", sim.b.position() in 100_000..103_200)
            assertTrue("shift $shift: b at $after", after in 100_000..100_600)
            assertAligned(sim, 40)
        }
    }

    @Test
    fun `a stall recovery does not undo a newer seek`() {
        val sim = Sim(offsetB = 0, delayAtoB = 30.ms, delayBtoA = 30.ms)
        sim.start()
        sim.runFor(5_000.ms)
        val at = sim.b.position()
        sim.act(sim.b) { now -> playerStalled(at, now) }
        sim.runFor(500.ms)
        sim.act(sim.a) { now -> seek(60_000, now) }
        sim.runFor(1_000.ms)
        sim.act(sim.b) { now -> playerReady(at, now) }
        sim.runFor(2_000.ms)
        assertEquals(60_000L, sim.a.position())
        assertEquals(60_000L, sim.b.position())
        assertEquals(WatchPhase.Paused, sim.b.session.phase)
    }

    @Test
    fun `a lost speed change in a tie still converges on one speed`() {
        val sim = Sim(offsetB = 0, delayAtoB = 60.ms, delayBtoA = 60.ms)
        sim.start()
        sim.runFor(5_000.ms)
        var dropped = false
        sim.drop = { from, message ->
            (from === sim.a && message is WatchMessage.Command && !dropped).also { if (it) dropped = true }
        }
        sim.act(sim.a) { now -> speed(1_500, PlayerSnapshot(sim.a.position(), true), now) }
        sim.act(sim.b) { now -> seek(200_000, now) }
        sim.runFor(8_000.ms)
        assertEquals(sim.a.session.speedPermille, sim.b.session.speedPermille)
        assertAligned(sim, 60)
    }

    @Test
    fun `two invitations at once leave exactly one standing`() {
        val sim = Sim(offsetB = 0, delayAtoB = 80.ms, delayBtoA = 80.ms)
        sim.act(sim.a) { now -> propose(FILE, now) }
        sim.act(sim.b) { now -> propose(FILE, now) }
        sim.runFor(500.ms)
        assertTrue(sim.a.session.phase is WatchPhase.Inviting)
        assertTrue(sim.b.session.phase is WatchPhase.Invited)
        sim.act(sim.b) { now -> accept(FILE.size, FILE.fingerprint, now) }
        sim.runFor(6_000.ms)
        assertEquals(WatchPhase.Playing, sim.a.session.phase)
        assertEquals(WatchPhase.Playing, sim.b.session.phase)
    }

    @Test
    fun `an End lost while apart is repeated after the reconnect`() {
        val sim = Sim(offsetB = 0, delayAtoB = 30.ms, delayBtoA = 30.ms)
        sim.start()
        sim.runFor(5_000.ms)
        sim.act(sim.a) { now -> linkLost(now) }
        sim.act(sim.b) { now -> linkLost(now) }
        sim.drop = { _, _ -> true }
        sim.act(sim.a) { leave() }
        sim.drop = { _, _ -> false }
        sim.act(sim.b) { now -> linkBack(PlayerSnapshot(sim.b.position(), false), now) }
        sim.runFor(3_000.ms)
        assertEquals(WatchPhase.Ended(WatchEnd.PartnerLeft), sim.b.session.phase)
    }

    @Test
    fun `a partner that falls silent ends the session`() {
        val sim = Sim(offsetB = 0, delayAtoB = 30.ms, delayBtoA = 30.ms)
        sim.start()
        sim.runFor(5_000.ms)
        sim.drop = { from, _ -> from === sim.a }
        sim.runFor(12_000.ms)
        assertEquals(WatchPhase.Ended(WatchEnd.ConnectionLost), sim.b.session.phase)
        assertTrue(sim.b.closed)
    }

    @Test
    fun `a degraded path does not end the session on silence, and its return gives a fresh grace`() {
        // ADR-081: ICE takes several seconds to notice an outage and restart; the film must outlive that.
        val sim = Sim(offsetB = 0, delayAtoB = 30.ms, delayBtoA = 30.ms)
        sim.start()
        sim.runFor(5_000.ms)
        sim.drop = { _, _ -> true }
        for (phone in listOf(sim.a, sim.b)) sim.degrade(phone, true)
        sim.runFor(15_000.ms)
        assertEquals("plays on through the outage", WatchPhase.Playing, sim.b.session.phase)
        assertEquals(WatchPhase.Playing, sim.a.session.phase)
        for (phone in listOf(sim.a, sim.b)) sim.degrade(phone, false)
        sim.runFor(8_000.ms)
        assertEquals("the grace starts again when the path is back", WatchPhase.Playing, sim.b.session.phase)
        sim.drop = { _, _ -> false }
        sim.runFor(15_000.ms)
        assertEquals("heard again: it goes on", WatchPhase.Playing, sim.b.session.phase)
        sim.drop = { from, _ -> from === sim.a }
        sim.runFor(12_000.ms)
        assertEquals(
            "silence on a healthy path still ends it",
            WatchPhase.Ended(WatchEnd.ConnectionLost),
            sim.b.session.phase,
        )
    }

    @Test
    fun `outages one after another cannot keep a silent partner's session alive`() {
        // Security review M1: each recovery gives a grace, but silence still ends it after the absolute bound.
        val sim = Sim(offsetB = 0, delayAtoB = 30.ms, delayBtoA = 30.ms)
        sim.start()
        sim.runFor(5_000.ms)
        sim.drop = { from, _ -> from === sim.a }
        var elapsed = 0L
        while (sim.b.session.phase == WatchPhase.Playing && elapsed < 2 * WatchSession.MAX_SILENCE_NANOS) {
            sim.degrade(sim.b, true)
            sim.runFor(5_000.ms)
            sim.degrade(sim.b, false)
            sim.runFor(3_000.ms)
            elapsed += 8_000.ms
        }
        assertEquals(WatchPhase.Ended(WatchEnd.ConnectionLost), sim.b.session.phase)
        assertTrue(
            "ended near the bound: ${elapsed / 1_000_000} ms",
            elapsed <= WatchSession.MAX_SILENCE_NANOS + 8_000.ms,
        )
    }

    @Test
    fun `a degraded path sends only slow heartbeats behind the restart`() {
        // Review L2 and re-review 1: no pings or Ready resends pile up while ICE restarts; heartbeats at half rate.
        val sim = Sim(offsetB = 0, delayAtoB = 30.ms, delayBtoA = 30.ms)
        sim.start()
        sim.runFor(5_000.ms)
        // An outage is seen on both phones.
        for (phone in listOf(sim.a, sim.b)) sim.degrade(phone, true)
        val before = listOf(sim.a, sim.b).map(sim::sentBy)
        sim.runFor(10_000.ms)
        val during = sim.sentBy(sim.a) - before[0]
        assertTrue("a heartbeat every 4 s, nothing else: $during", during in 1..3)
        for (phone in listOf(sim.a, sim.b)) sim.degrade(phone, false)
        sim.runFor(1_000.ms)
        assertTrue("speaks again once the path is back", sim.sentBy(sim.a) > before[0])
        assertEquals(WatchPhase.Playing, sim.b.session.phase)
    }

    @Test
    fun `a phone that alone sees its path degraded does not lose its partner`() {
        // Protocol re-review 1: the partner may already be Connected; it must keep hearing heartbeats.
        val sim = Sim(offsetB = 0, delayAtoB = 30.ms, delayBtoA = 30.ms)
        sim.start()
        sim.runFor(5_000.ms)
        sim.degrade(sim.a, true)
        sim.runFor(30_000.ms)
        assertEquals(WatchPhase.Playing, sim.b.session.phase)
        assertEquals(WatchPhase.Playing, sim.a.session.phase)
    }

    @Test
    fun `an unanswered invitation expires`() {
        val sim = Sim(offsetB = 0, delayAtoB = 30.ms, delayBtoA = 30.ms)
        sim.drop = { _, _ -> true }
        sim.act(sim.a) { now -> propose(FILE, now) }
        sim.runFor(WatchSession.INVITE_TIMEOUT_NANOS + 200.ms)
        assertEquals(WatchPhase.Ended(WatchEnd.NoAnswer), sim.a.session.phase)
        assertFalse(sim.a.session.wantsSession)
    }

    @Test
    fun `an invitation alone never keeps a session up and running traffic before consent is refused`() {
        val sim = Sim(offsetB = 0, delayAtoB = 30.ms, delayBtoA = 30.ms)
        sim.act(sim.a) { now -> propose(FILE, now) }
        sim.runFor(100.ms)
        assertTrue(sim.b.session.active)
        assertFalse(sim.b.session.wantsSession)
        val id = WatchId(ByteArray(WatchId.SIZE) { 1 })
        val forced = sim.b.session.receive(
            WatchMessage.Command(id, 1, nook.core.protocol.watch.WatchAction.Play, 0, 0, 1_000),
            0,
            PlayerSnapshot(0, false),
            0,
        )
        assertEquals(WatchPhase.Idle, sim.b.session.phase)
        assertTrue(forced.none { it is WatchEffect.Schedule || it is WatchEffect.Open })
    }

    @Test
    fun `an absurd instant or sequence jump is never obeyed as given`() {
        val sim = Sim(offsetB = 0, delayAtoB = 30.ms, delayBtoA = 30.ms)
        sim.start()
        sim.runFor(5_000.ms)
        val id = WatchId(ByteArray(WatchId.SIZE) { 1 })
        val now = sim.b.local(sim.nowNanos)
        val far = sim.b.session.receive(
            WatchMessage.Command(id, 50, nook.core.protocol.watch.WatchAction.Seek, 1_000, Long.MAX_VALUE, 1_000),
            now,
            PlayerSnapshot(sim.b.position(), true),
            now,
        )
        val scheduled = far.filterIsInstance<WatchEffect.Schedule>().single()
        assertEquals(now, scheduled.atNanos)
        val jump = sim.b.session.receive(
            WatchMessage.Command(id, 50 + 5_000, nook.core.protocol.watch.WatchAction.Seek, 1_000, now, 1_000),
            now,
            PlayerSnapshot(sim.b.position(), true),
            now,
        )
        assertEquals(WatchPhase.Ended(WatchEnd.Broken), sim.b.session.phase)
        assertTrue(jump.any { it == WatchEffect.Close })
    }

    @Test
    fun `an unseen leader does not start the countdown until it is seen`() {
        val sim = Sim(offsetB = 0, delayAtoB = 30.ms, delayBtoA = 30.ms)
        sim.act(sim.a) { now -> setVisible(false, now) }
        sim.start()
        sim.runFor(5_000.ms)
        assertEquals(WatchPhase.Preparing, sim.a.session.phase)
        assertFalse(sim.a.playing || sim.b.playing)
        sim.act(sim.a) { now -> setVisible(true, now) }
        sim.runFor(4_000.ms)
        assertEquals(WatchPhase.Playing, sim.a.session.phase)
        assertEquals(WatchPhase.Playing, sim.b.session.phase)
    }

    @Test
    fun `an unseen phone does not resume both after its own stall`() {
        val sim = Sim(offsetB = 0, delayAtoB = 30.ms, delayBtoA = 30.ms)
        sim.start()
        sim.runFor(5_000.ms)
        val at = sim.b.position()
        sim.act(sim.b) { now -> playerStalled(at, now) }
        sim.runFor(500.ms)
        sim.act(sim.b) { now -> setVisible(false, now) }
        sim.act(sim.b) { now -> playerReady(at, now) }
        sim.runFor(2_000.ms)
        assertFalse(sim.a.playing || sim.b.playing)
        assertEquals(WatchPhase.Paused, sim.b.session.phase)
        // The partner stops waiting for this phone: it is plainly paused, and can press Play.
        assertEquals(WatchPhase.Paused, sim.a.session.phase)
    }

    @Test
    fun `a failure while only invited lets the invitation lapse`() {
        val sim = Sim(offsetB = 0, delayAtoB = 30.ms, delayBtoA = 30.ms)
        sim.act(sim.a) { now -> propose(FILE, now) }
        sim.runFor(100.ms)
        val effects = sim.b.session.fail()
        assertEquals(WatchPhase.Idle, sim.b.session.phase)
        assertTrue(effects.none { it == WatchEffect.Close })
    }

    @Test
    fun `an idle phone does not answer clock pings`() {
        val idle = WatchSession(newId = { WatchId(ByteArray(WatchId.SIZE)) }, newToken = { 1 })
        assertTrue(idle.receive(WatchMessage.ClockPing(5, 10), 20, PlayerSnapshot(0, false), 30).isEmpty())
    }

    private fun assertAligned(sim: Sim, toleranceMillis: Long) {
        val gap = abs(sim.a.position() - sim.b.position())
        assertTrue("gap $gap ms > $toleranceMillis ms", gap <= toleranceMillis)
    }

    /** A modelled player on one phone; positions in media milliseconds, instants in simulation nanoseconds. */
    private class Phone(val offsetNanos: Long, val skew: Double, id: Byte) {
        private var tokens = id * 1_000L
        val session = WatchSession(newId = { WatchId(ByteArray(WatchId.SIZE) { id }) }, newToken = { tokens++ })
            .also { it.setVisible(true, 0) }
        var playing = false
        var sent = 0
        var anchorPos = 0.0
        var anchorAt = 0L
        var rate = 1.0
        var speed = 1_000
        var pending: WatchEffect.Schedule? = null
        var readyAt: Long? = null
        var closed = false
        var now = 0L

        /** How long a seek takes to land; the position stands still and the player reports buffering meanwhile. */
        var seekLatency = 0L
        var seeks = 0
        var seeksWhileLanding = 0

        val buffering: Boolean get() = playing && now < anchorAt

        fun local(global: Long) = global + offsetNanos

        fun exact(global: Long = now): Double =
            if (playing && global > anchorAt) {
                anchorPos + (global - anchorAt) / 1e6 * rate * skew * speed / 1_000
            } else {
                anchorPos
            }

        fun position(): Long = exact().toLong()

        fun rebase(global: Long) {
            anchorPos = exact(global)
            // A seek still landing keeps its landing instant.
            anchorAt = maxOf(global, anchorAt)
        }
    }

    private class Sim(offsetB: Long, val delayAtoB: Long, val delayBtoA: Long, skewB: Double = 1.0) {
        val a = Phone(0, 1.0, 1)
        val b = Phone(offsetB, skewB, 2)
        var drop: (Phone, WatchMessage) -> Boolean = { _, _ -> false }
        private var now = 0L
        val nowNanos: Long get() = now
        private val network = mutableListOf<Triple<Long, Phone, ByteArray>>()

        fun start(startAt: Long = 0) {
            act(a) { now -> propose(FILE, now, startAt) }
            runFor(100.ms)
            act(b) { now -> accept(FILE.size, FILE.fingerprint, now) }
            runFor(1_500.ms)
        }

        fun act(phone: Phone, action: WatchSession.(Long) -> List<WatchEffect>) {
            phone.session.action(phone.local(now)).forEach { apply(phone, it) }
        }

        fun degrade(phone: Phone, degraded: Boolean) = phone.session.linkDegraded(degraded, phone.local(now))

        fun sentBy(phone: Phone): Int = phone.sent

        fun runFor(nanos: Long) {
            val end = now + nanos
            while (now < end) {
                now += STEP
                a.now = now
                b.now = now
                deliver()
                for (phone in listOf(a, b)) {
                    fire(phone)
                    val ready = phone.readyAt
                    if (ready != null && now >= ready) {
                        phone.readyAt = null
                        act(phone) { local -> playerReady(0, local) }
                    }
                    if (now % TICK == 0L) {
                        val snapshot = PlayerSnapshot(phone.position(), phone.playing, phone.buffering)
                        act(phone) { local -> tick(snapshot, local) }
                    }
                }
            }
        }

        private fun deliver() {
            val due = network.filter { it.first <= now }
            network.removeAll(due)
            due.forEach { (_, to, bytes) ->
                val message = (WatchCodec.decode(bytes) as Outcome.Success).value
                val local = to.local(now)
                val snapshot = PlayerSnapshot(to.position(), to.playing, to.buffering)
                to.session.receive(message, local, snapshot, local).forEach { apply(to, it) }
            }
        }

        private fun fire(phone: Phone) {
            val scheduled = phone.pending ?: return
            if (scheduled.atNanos - phone.offsetNanos <= now) {
                phone.pending = null
                schedule(phone, scheduled)
            }
        }

        private fun schedule(phone: Phone, effect: WatchEffect.Schedule) {
            val atGlobal = effect.atNanos - phone.offsetNanos
            if (atGlobal > now) {
                phone.pending = effect
                return
            }
            phone.speed = effect.speedPermille
            val late = if (effect.play) (now - atGlobal) / 1e6 * effect.speedPermille / 1_000 else 0.0
            phone.anchorPos = effect.positionMillis + late
            phone.anchorAt = now
            phone.playing = effect.play
        }

        private fun apply(phone: Phone, effect: WatchEffect) {
            when (effect) {
                is WatchEffect.Send -> {
                    phone.sent++
                    val other = if (phone === a) b else a
                    if (!drop(phone, effect.message)) {
                        val bytes = (WatchCodec.encode(effect.message) as Outcome.Success).value
                        network += Triple(now + if (phone === a) delayAtoB else delayBtoA, other, bytes)
                    }
                }
                is WatchEffect.Open -> phone.readyAt = now + 400.ms
                is WatchEffect.Schedule -> schedule(phone, effect)
                is WatchEffect.Rate -> {
                    phone.rebase(now)
                    phone.rate = effect.factor
                }
                is WatchEffect.Seek -> {
                    phone.seeks++
                    if (phone.buffering) phone.seeksWhileLanding++
                    phone.anchorPos = effect.positionMillis.toDouble()
                    phone.anchorAt = now + phone.seekLatency
                }
                WatchEffect.Hold -> {
                    phone.rebase(now)
                    phone.playing = false
                    phone.pending = null
                }
                WatchEffect.Close -> phone.closed = true
            }
        }
    }

    private companion object {
        val FILE = WatchFile("Film", 1_000_000, ByteArray(32) { 3 }, 7_200_000)
        const val STEP = 5_000_000L
        const val TICK = 100_000_000L
        val Int.ms: Long get() = this * 1_000_000L
    }
}
