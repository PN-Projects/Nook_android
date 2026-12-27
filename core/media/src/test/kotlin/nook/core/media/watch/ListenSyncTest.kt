package nook.core.media.watch

import nook.core.common.result.Outcome
import nook.core.protocol.watch.ListenStep
import nook.core.protocol.watch.WatchCodec
import nook.core.protocol.watch.WatchId
import nook.core.protocol.watch.WatchMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Listen together meets the Watch sync bounds (ROADMAP.md M9D acceptance, ADR-118): the deterministic two-phone
 * simulation of ADR-075 (skewed clocks, a delayed network carrying real encoded frames with Caps bit 34, players
 * modelled from the effects) runs a whole playlist, track after track, and the drift between the two phones meets
 * PRD.md's Watch sync bound: median under 150 ms and 95th percentile under 400 ms, over every sample taken while both
 * phones play the same track (track starts included), with clock offsets, skew and lost heartbeats. The leader's
 * [ListenPlaylist] picks each next track; the partner's [ListenFollow] takes it without asking again.
 */
class ListenSyncTest {

    @Test
    fun `a playlist plays in sync on both phones, track after track, within the Watch sync bound`() {
        val sim = Sim(offsetB = 3_100_000_000L, delayAtoB = 45.ms, delayBtoA = 60.ms, skewB = 1.003)
        sim.startPlaylist(TRACKS)
        sim.runFor(80_000.ms)
        assertEquals("every track opened on the partner's phone", TRACKS.size, sim.b.opened)
        assertEquals("the playlist ran to its end", ListenPlaylist.Move.End, sim.lastMove)
        assertTrue("drift was sampled (${sim.samples.size})", sim.samples.size > 300)
        val median = sim.samples.sorted()[sim.samples.size / 2]
        assertTrue("median drift $median ms", median < 150)
        assertTrue("95th percentile drift ${p95(sim.samples)} ms", p95(sim.samples) < 400)
        // Beyond the acceptance bound: Watch's own steady-state tolerance holds for music too.
        assertTrue("median drift $median ms within Watch's 40 ms band", median <= 40)
    }

    @Test
    fun `a lossy link still keeps the playlist in sync`() {
        val sim = Sim(offsetB = -900_000_000L, delayAtoB = 30.ms, delayBtoA = 30.ms, skewB = 0.998)
        var n = 0
        // Every seventh heartbeat is lost; commands and invitations arrive.
        sim.drop = { _, message -> message is WatchMessage.State && n++ % 7 == 0 }
        sim.startPlaylist(TRACKS)
        sim.runFor(80_000.ms)
        assertEquals(TRACKS.size, sim.b.opened)
        val median = sim.samples.sorted()[sim.samples.size / 2]
        assertTrue("median drift $median ms", median < 150)
        assertTrue("95th percentile drift ${p95(sim.samples)} ms", p95(sim.samples) < 400)
    }

    @Test
    fun `next from the partner moves both phones to the next track`() {
        val sim = Sim(offsetB = 0, delayAtoB = 20.ms, delayBtoA = 20.ms)
        sim.startPlaylist(TRACKS)
        sim.runFor(6_000.ms)
        assertEquals(WatchPhase.Playing, sim.b.session.phase)
        val first = sim.b.session.sessionId
        sim.skipFromPartner(ListenStep.Next)
        sim.runFor(6_000.ms)
        assertEquals(WatchPhase.Playing, sim.b.session.phase)
        assertTrue(first != sim.b.session.sessionId)
        assertEquals(1, sim.a.session.file?.listen?.index)
        assertEquals(1, sim.b.session.file?.listen?.index)
    }

    @Test
    fun `a partner without a copy skips the track and the playlist moves on`() {
        val sim = Sim(offsetB = 0, delayAtoB = 20.ms, delayBtoA = 20.ms)
        // The partner holds copies of tracks 0 and 2 only.
        sim.copiesOfB = listOf(TRACKS[0], TRACKS[2])
        sim.startPlaylist(TRACKS)
        sim.runFor(60_000.ms)
        assertEquals(2, sim.b.opened)
        assertEquals(ListenPlaylist.Move.End, sim.lastMove)
    }

    /** A modelled player on one phone; positions in media milliseconds, instants in simulation nanoseconds. */
    class Phone(val offsetNanos: Long, val skew: Double, id: Byte) {
        private var tokens = id * 1_000L
        private var ids = 0
        val session = WatchSession(
            newId = { WatchId(ByteArray(WatchId.SIZE) { id }.also { it[7] = (ids++).toByte() }) },
            newToken = { tokens++ },
        ).also { it.setVisible(true, 0) }
        var playing = false
        var anchorPos = 0.0
        var anchorAt = 0L
        var rate = 1.0
        var speed = 1_000
        var pending: WatchEffect.Schedule? = null
        var readyAt: Long? = null
        var open = false
        var ended = false
        var opened = 0
        var now = 0L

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
            anchorAt = maxOf(global, anchorAt)
        }
    }

    class Sim(offsetB: Long, val delayAtoB: Long, val delayBtoA: Long, skewB: Double = 1.0) {
        val a = Phone(0, 1.0, 1)
        val b = Phone(offsetB, skewB, 2)
        var drop: (Phone, WatchMessage) -> Boolean = { _, _ -> false }
        var copiesOfB: List<WatchFile>? = null
        var lastMove: ListenPlaylist.Move? = null
        val samples = mutableListOf<Long>()
        private var now = 0L
        private val network = mutableListOf<Triple<Long, Phone, ByteArray>>()
        private var playlist: ListenPlaylist<WatchFile>? = null
        private var follow: ListenFollow<WatchFile>? = null
        private var advanced: WatchId? = null

        fun startPlaylist(tracks: List<WatchFile>) {
            val list = ListenPlaylist(tracks, SET)
            playlist = list
            act(a) { now -> propose(list.current.withTrack(list), now) }
            runFor(100.ms)
            // The partner joins the playlist once, with its own copies.
            val copies = (copiesOfB ?: tracks).map { it to it }
            follow = ListenFollow(SET, stream = false, copies)
            answerInvitation()
        }

        /** The partner asks for the next or previous track: the leader moves, as the coordinator does. */
        fun skipFromPartner(step: ListenStep) {
            val list = playlist ?: return
            val move = list.step(step, a.position())
            advance(move)
        }

        fun act(phone: Phone, action: WatchSession.(Long) -> List<WatchEffect>) {
            phone.session.action(phone.local(now)).forEach { apply(phone, it) }
        }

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
                    endOfTrack(phone)
                    if (now % TICK == 0L) {
                        act(phone) { local -> tick(snapshot(phone), local) }
                    }
                }
                leaderNext()
                if (now % TICK == 0L) sample()
            }
        }

        private fun sample() {
            val both = a.session.phase == WatchPhase.Playing && b.session.phase == WatchPhase.Playing
            val same = a.session.sessionId == b.session.sessionId
            if (!both || !same) return
            if (!a.playing || !b.playing) return
            samples += abs(a.position() - b.position())
        }

        private fun snapshot(phone: Phone) = PlayerSnapshot(phone.position(), phone.playing, false)

        /** The modelled player reaches the end of its track once. */
        private fun endOfTrack(phone: Phone) {
            val duration = phone.session.file?.durationMillis ?: return
            if (!phone.open || phone.ended) return
            if (!phone.playing || phone.position() < duration) return
            phone.ended = true
            phone.rebase(now)
            phone.playing = false
            act(phone) { finished() }
        }

        /** The leader's coordinator: a finished track moves the playlist on; a declined one is skipped. */
        private fun leaderNext() {
            val list = playlist ?: return
            val phase = a.session.phase as? WatchPhase.Ended ?: return
            val id = a.session.sessionId ?: return
            if (advanced == id) return
            advanced = id
            val move = when (phase.why) {
                WatchEnd.Finished -> list.finished()
                WatchEnd.DifferentFile -> list.unplayable()
                else -> ListenPlaylist.Move.End
            }
            advance(move)
        }

        private fun advance(move: ListenPlaylist.Move) {
            val list = playlist ?: return
            lastMove = move
            when (move) {
                is ListenPlaylist.Move.Track -> {
                    // A skip mid-track ends the current session as finished, then the next track is offered.
                    act(a) { finished() }
                    advanced = a.session.sessionId
                    a.session.dismiss()
                    act(a) { now -> propose(list.current.withTrack(list), now) }
                }
                ListenPlaylist.Move.Restart -> act(a) { now -> seek(0, now) }
                ListenPlaylist.Move.End -> Unit
            }
        }

        private fun answerInvitation() {
            val invited = b.session.phase as? WatchPhase.Invited ?: return
            val joined = follow ?: return
            when (val decision = joined.decide(invited.file)) {
                is ListenFollow.Decision.Copy -> act(b) { now ->
                    accept(decision.copy.size, decision.copy.fingerprint, now)
                }
                is ListenFollow.Decision.NoCopy -> act(b) { now -> accept(0, ByteArray(32), now) }
                is ListenFollow.Decision.Stream, is ListenFollow.Decision.Ask -> Unit
            }
        }

        private fun deliver() {
            val due = network.filter { it.first <= now }
            network.removeAll(due)
            due.forEach { (_, to, bytes) ->
                val message = (WatchCodec.decode(bytes, together = true) as Outcome.Success).value
                val local = to.local(now)
                to.session.receive(message, local, snapshot(to), local).forEach { apply(to, it) }
                if (to === b && message is WatchMessage.Propose) answerInvitation()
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
            if (!phone.open) return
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
                    val other = if (phone === a) b else a
                    if (!drop(phone, effect.message)) {
                        val bytes = (WatchCodec.encode(effect.message) as Outcome.Success).value
                        network += Triple(now + if (phone === a) delayAtoB else delayBtoA, other, bytes)
                    }
                }
                is WatchEffect.Open -> {
                    phone.open = true
                    phone.ended = false
                    phone.opened++
                    phone.anchorPos = 0.0
                    phone.anchorAt = now
                    phone.playing = false
                    phone.rate = 1.0
                    phone.readyAt = now + 300.ms
                }
                is WatchEffect.Schedule -> schedule(phone, effect)
                is WatchEffect.Rate -> {
                    phone.rebase(now)
                    phone.rate = effect.factor
                }
                is WatchEffect.Seek -> phone.anchorPos = effect.positionMillis.toDouble()
                WatchEffect.Hold -> {
                    phone.rebase(now)
                    phone.playing = false
                    phone.pending = null
                }
                WatchEffect.Close -> {
                    phone.open = false
                    phone.playing = false
                    phone.pending = null
                    phone.readyAt = null
                }
            }
        }
    }

    private companion object {
        /** The 95th percentile (nearest rank) of [samples]. */
        fun p95(samples: List<Long>): Long {
            val sorted = samples.sorted()
            return sorted[((sorted.size * 95 + 99) / 100 - 1).coerceIn(0, sorted.lastIndex)]
        }

        val SET = WatchId(ByteArray(WatchId.SIZE) { 0x5A })
        val TRACKS = listOf(
            WatchFile("One", 4_000_000, ByteArray(32) { 1 }, 20_000),
            WatchFile("Two", 3_000_000, ByteArray(32) { 2 }, 15_000),
            WatchFile("Three", 5_000_000, ByteArray(32) { 3 }, 25_000),
        )
        const val STEP = 5_000_000L
        const val TICK = 100_000_000L
        val Int.ms: Long get() = this * 1_000_000L

        fun WatchFile.withTrack(list: ListenPlaylist<WatchFile>) =
            WatchFile(name, size, fingerprint, durationMillis, stream, list.track())
    }
}
