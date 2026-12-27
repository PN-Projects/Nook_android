package nook.core.media.watch

import nook.core.common.result.Outcome
import nook.core.protocol.watch.TogetherWire
import nook.core.protocol.watch.ViewEnd
import nook.core.protocol.watch.ViewFrame
import nook.core.protocol.watch.ViewPhotos
import nook.core.protocol.watch.WatchCodec
import nook.core.protocol.watch.WatchId
import nook.core.protocol.watch.WatchMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Looking at photos together (ADR-118): the mirroring state machine between two phones, every message through the
 * real padded codec with Caps bit 34.
 */
class PhotoMirrorTest {

    @Test
    fun `an offer of 30 photos arrives in two pieces and the partner joins and follows the leader`() {
        val pair = Pair()
        pair.a.send(pair.leader.offer(photos(30), pair.now))
        pair.deliver()
        val invited = pair.follower.phase as LookPhase.Invited
        assertEquals(30, invited.photos.size)
        assertTrue(invited.photos.indices.all { invited.photos[it].contentEquals(photos(30)[it]) })
        pair.b.send(pair.follower.join(pair.now))
        pair.deliver()
        assertEquals(LookPhase.Open(leading = true), pair.leader.phase)
        assertEquals(LookPhase.Open(leading = false), pair.follower.phase)
        pair.advance(100)
        pair.a.send(pair.leader.moved(PhotoFrame(4, 2_500, 3_000, -1_000), pair.now))
        pair.deliver()
        assertEquals(PhotoFrame(4, 2_500, 3_000, -1_000), pair.follower.shown)
    }

    @Test
    fun `look on my own keeps the partner's own frame, and follow snaps back to the leader`() {
        val pair = Pair().opened(10)
        pair.b.send(pair.follower.moved(PhotoFrame(7, 1_000, 0, 0), pair.now))
        assertFalse(pair.follower.following)
        pair.advance(100)
        pair.a.send(pair.leader.moved(PhotoFrame(2, 3_000, 0, 0), pair.now))
        pair.deliver()
        assertEquals(PhotoFrame(7, 1_000, 0, 0), pair.follower.shown)
        pair.follower.setFollowing(true)
        assertEquals(PhotoFrame(2, 3_000, 0, 0), pair.follower.shown)
        // "Look on my own" starts from where the leader is.
        pair.follower.setFollowing(false)
        assertEquals(PhotoFrame(2, 3_000, 0, 0), pair.follower.shown)
        // The leader never stops leading.
        pair.leader.setFollowing(false)
        assertTrue(pair.leader.following)
    }

    @Test
    fun `a pinch never queues frames, at most one every 66 ms, the latest wins`() {
        val pair = Pair().opened(5)
        val sent = mutableListOf<WatchMessage>()
        repeat(100) { step ->
            pair.advance(5)
            sent += pair.leader.moved(PhotoFrame(1, 1_000 + step * 30, step, -step), pair.now)
            sent += pair.leader.tick(pair.now)
        }
        // 500 ms of gestures: about 8 frames, never 100.
        assertTrue("${sent.size} frames", sent.size in 6..9)
        pair.advance(100)
        val last = pair.leader.tick(pair.now)
        val frame = last.single() as ViewFrame
        assertEquals(1_000 + 99 * 30, frame.zoomPermille)
    }

    @Test
    fun `a stale or out of order frame is ignored, a frame outside the set ends it as broken`() {
        val pair = Pair().opened(3)
        val view = pair.viewId
        pair.follower.receive(ViewFrame(view, 10, 2, 1_000, 0, 0), pair.now)
        pair.follower.receive(ViewFrame(view, 9, 0, 1_000, 0, 0), pair.now)
        assertEquals(2, pair.follower.shown.index)
        val ended = pair.follower.receive(ViewFrame(view, 11, 3, 1_000, 0, 0), pair.now)
        assertEquals(LookPhase.Ended(LookEnd.Broken), pair.follower.phase)
        assertTrue(ended.single() is ViewEnd)
    }

    @Test
    fun `a frame from the follower is never obeyed by the leader`() {
        val pair = Pair().opened(3)
        pair.leader.receive(ViewFrame(pair.viewId, 50, 1, 1_000, 0, 0), pair.now)
        assertEquals(LookPhase.Ended(LookEnd.Broken), pair.leader.phase)
    }

    @Test
    fun `either phone closing closes the other's viewer`() {
        val pair = Pair().opened(3)
        pair.b.send(pair.follower.leave())
        pair.deliver()
        assertEquals(LookPhase.Ended(LookEnd.PartnerLeft), pair.leader.phase)
        assertEquals(LookPhase.Ended(LookEnd.Left), pair.follower.phase)
    }

    @Test
    fun `not now, no answer, silence and a lost link all end it`() {
        val declined = Pair()
        declined.a.send(declined.leader.offer(photos(2), declined.now))
        declined.deliver()
        declined.b.send(declined.follower.notNow())
        declined.deliver()
        assertEquals(LookPhase.Ended(LookEnd.Declined), declined.leader.phase)
        assertEquals(LookPhase.Idle, declined.follower.phase)

        val unanswered = Pair()
        unanswered.a.send(unanswered.leader.offer(photos(2), unanswered.now))
        unanswered.deliver()
        unanswered.advance(PhotoMirror.ANSWER_TIMEOUT_NANOS / MILLI)
        unanswered.a.send(unanswered.leader.tick(unanswered.now))
        unanswered.b.send(unanswered.follower.tick(unanswered.now))
        assertEquals(LookPhase.Ended(LookEnd.NoAnswer), unanswered.leader.phase)
        assertEquals(LookPhase.Idle, unanswered.follower.phase)

        val silent = Pair().opened(2)
        silent.advance(PhotoMirror.SILENCE_NANOS / MILLI + 1)
        silent.follower.tick(silent.now)
        assertEquals(LookPhase.Ended(LookEnd.ConnectionLost), silent.follower.phase)

        val lost = Pair().opened(2)
        lost.leader.linkLost()
        assertEquals(LookPhase.Ended(LookEnd.ConnectionLost), lost.leader.phase)
    }

    @Test
    fun `the leader's heartbeat keeps a still viewer alive`() {
        val pair = Pair().opened(2)
        repeat(30) {
            pair.advance(1_000)
            pair.a.send(pair.leader.tick(pair.now))
            pair.deliver()
            pair.follower.tick(pair.now)
        }
        assertEquals(LookPhase.Open(leading = false), pair.follower.phase)
    }

    @Test
    fun `a second offer while one is open is answered not now, and crossed offers leave one standing`() {
        val pair = Pair().opened(2)
        val busy = pair.follower.receive(ViewPhotos(WatchId(ByteArray(8) { 9 }), 1, 0, photos(1)), pair.now)
        assertEquals(1, busy.size)
        assertEquals(LookPhase.Open(leading = false), pair.follower.phase)

        val crossed = Pair()
        crossed.a.send(crossed.leader.offer(photos(2), crossed.now))
        crossed.b.send(crossed.follower.offer(photos(3), crossed.now))
        crossed.deliver()
        crossed.deliver()
        // Phone a's id (bytes of 1) is smaller than b's (bytes of 2): a's offer stands on both.
        assertTrue(crossed.leader.phase is LookPhase.Offering)
        assertTrue(crossed.follower.phase is LookPhase.Invited)
    }

    @Test
    fun `pieces out of order or of another set never complete an offer`() {
        val mirror = PhotoMirror { WatchId(ByteArray(8)) }
        val id = WatchId(ByteArray(8) { 4 })
        mirror.receive(ViewPhotos(id, 20, 16, photos(4)), 0)
        assertEquals(LookPhase.Idle, mirror.phase)
        mirror.receive(ViewPhotos(id, 20, 0, photos(16)), 0)
        mirror.receive(ViewPhotos(WatchId(ByteArray(8) { 5 }), 20, 16, photos(4)), 0)
        assertEquals(LookPhase.Idle, mirror.phase)
        // A piece that never comes lets the partial set lapse.
        mirror.receive(ViewPhotos(id, 20, 0, photos(16)), 0)
        mirror.tick(PhotoMirror.ASSEMBLY_NANOS)
        mirror.receive(ViewPhotos(id, 20, 16, photos(4)), PhotoMirror.ASSEMBLY_NANOS)
        assertEquals(LookPhase.Idle, mirror.phase)
    }

    @Test
    fun `offers outside the bounds are refused before anything is sent`() {
        val mirror = PhotoMirror { WatchId(ByteArray(8)) }
        assertTrue(mirror.offer(emptyList(), 0).isEmpty())
        assertTrue(mirror.offer(photos(TogetherWire.MAX_PHOTOS + 1), 0).isEmpty())
        assertTrue(mirror.offer(listOf(ByteArray(15)), 0).isEmpty())
        assertEquals(LookPhase.Idle, mirror.phase)
    }

    @Test
    fun `random interleavings never leave the follower showing a photo outside the set`() {
        val random = Random(SEED)
        repeat(100) {
            val count = random.nextInt(1, TogetherWire.MAX_PHOTOS + 1)
            val pair = Pair().opened(count)
            repeat(200) {
                pair.advance(random.nextLong(1, 200))
                when (random.nextInt(5)) {
                    0 -> pair.a.send(
                        pair.leader.moved(
                            PhotoFrame(random.nextInt(-5, 40), random.nextInt(0, 9_000), random.nextInt(), 0),
                            pair.now,
                        ),
                    )
                    1 -> pair.follower.setFollowing(random.nextBoolean())
                    2 -> pair.b.send(pair.follower.moved(PhotoFrame(random.nextInt(-5, 40)), pair.now))
                    3 -> pair.a.send(pair.leader.tick(pair.now))
                    else -> pair.deliver()
                }
                assertTrue(pair.follower.shown.index in 0 until count)
                assertTrue(pair.leader.shown.zoomPermille in TogetherWire.MIN_ZOOM..TogetherWire.MAX_ZOOM)
            }
            assertTrue(pair.follower.phase is LookPhase.Open)
        }
    }

    /** Two phones and an in-order link carrying padded frames; [now] is shared simulation time. */
    private class Pair {
        var now = 0L
        val leader = PhotoMirror { WatchId(ByteArray(WatchId.SIZE) { 1 }) }
        val follower = PhotoMirror { WatchId(ByteArray(WatchId.SIZE) { 2 }) }
        val a = Side(this, follower)
        val b = Side(this, leader)
        val viewId: WatchId get() = WatchId(ByteArray(WatchId.SIZE) { 1 })

        fun advance(millis: Long) {
            now += millis * MILLI
        }

        fun deliver() {
            a.flush()
            b.flush()
        }

        fun opened(count: Int): Pair {
            a.send(leader.offer(photos(count), now))
            deliver()
            b.send(follower.join(now))
            deliver()
            return this
        }
    }

    /** The messages one phone sent, waiting to reach [to]. */
    private class Side(val pair: Pair, val to: PhotoMirror) {
        private val queue = ArrayDeque<ByteArray>()

        fun send(messages: List<WatchMessage>) {
            messages.forEach { queue.addLast((WatchCodec.encodePadded(it) as Outcome.Success).value) }
        }

        fun flush() {
            while (queue.isNotEmpty()) {
                val message = (WatchCodec.decodePadded(queue.removeFirst(), together = true) as Outcome.Success).value
                val replies = to.receive(message, pair.now)
                // Replies go the other way.
                (if (this === pair.a) pair.b else pair.a).send(replies)
            }
        }
    }

    private companion object {
        const val MILLI = 1_000_000L
        const val SEED = 34

        fun photos(count: Int): List<ByteArray> = List(count) { index -> ByteArray(16) { (index * 7 + it).toByte() } }
    }
}
