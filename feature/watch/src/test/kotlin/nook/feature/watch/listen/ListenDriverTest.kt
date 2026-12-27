package nook.feature.watch.listen

import nook.core.media.watch.WatchEnd
import nook.core.media.watch.WatchFile
import nook.core.media.watch.WatchRole
import nook.core.protocol.watch.ListenSkip
import nook.core.protocol.watch.ListenStep
import nook.core.protocol.watch.ListenTrack
import nook.core.protocol.watch.TogetherWire
import nook.core.protocol.watch.WatchId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Listen together's decisions on both phones (ADR-118), without Android, a player or a network. */
class ListenDriverTest {

    @Test
    fun `the leader offers each track in turn and the playlist ends after the last`() {
        val leader = ListenDriver<WatchFile> { it }
        val first = leader.start(TRACKS, stream = false, SET).single() as ListenAction.Propose
        assertEquals(ListenTrack(SET, 0, 3), first.track)
        val second = leader.onEnded(id(1), WatchEnd.Finished, 0).single() as ListenAction.Propose
        assertEquals(1, second.track.index)
        assertEquals(TRACKS[1], second.file)
        val third = leader.onEnded(id(2), WatchEnd.Finished, 0).single() as ListenAction.Propose
        assertEquals(2, third.track.index)
        assertTrue(leader.onEnded(id(3), WatchEnd.Finished, 0).isEmpty())
        assertFalse("the playlist is over", leader.active)
    }

    @Test
    fun `one end is handled once, and leaving ends the playlist`() {
        val leader = ListenDriver<WatchFile> { it }
        leader.start(TRACKS, stream = true, SET)
        assertEquals(1, leader.onEnded(id(1), WatchEnd.Finished, 0).size)
        assertTrue("the same session again", leader.onEnded(id(1), WatchEnd.Finished, 0).isEmpty())
        assertTrue(leader.onEnded(id(2), WatchEnd.Left, 0).isEmpty())
        assertFalse(leader.active)
    }

    @Test
    fun `next ends the current track for both, then offers the next, and is not handled again`() {
        val leader = ListenDriver<WatchFile> { it }
        leader.start(TRACKS, stream = false, SET)
        val actions = leader.step(ListenStep.Next, id(1), 12_000, WatchRole.Leader)
        assertEquals(ListenAction.Finish, actions[0])
        assertEquals(1, (actions[1] as ListenAction.Propose).track.index)
        assertTrue(leader.onEnded(id(1), WatchEnd.Finished, 0).isEmpty())
        // Previous late in a track restarts it; early, it goes back.
        assertEquals(listOf(ListenAction.Restart), leader.step(ListenStep.Previous, id(2), 10_000, WatchRole.Leader))
        val back = leader.step(ListenStep.Previous, id(2), 1_000, WatchRole.Leader)
        assertEquals(0, (back[1] as ListenAction.Propose).track.index)
    }

    @Test
    fun `the partner's skip is obeyed for the current track only, at most once a second`() {
        val leader = ListenDriver<WatchFile> { it }
        leader.start(TRACKS, stream = false, SET)
        assertTrue(leader.onSkip(ListenSkip(id(9), ListenStep.Next), id(1), 0, 0).isEmpty())
        assertEquals(2, leader.onSkip(ListenSkip(id(1), ListenStep.Next), id(1), 0, 0).size)
        assertTrue(leader.onSkip(ListenSkip(id(2), ListenStep.Next), id(2), 0, 500_000_000).isEmpty())
        assertEquals(2, leader.onSkip(ListenSkip(id(2), ListenStep.Next), id(2), 0, 1_000_000_000).size)
    }

    @Test
    fun `the partner joins once, then takes later tracks by its own copies, and asks the leader to skip`() {
        val partner = ListenDriver<WatchFile> { it }
        val invited = TRACKS[0].on(0)
        assertEquals(ListenAction.AcceptCopy(TRACKS[0]), partner.join(invited, listOf(TRACKS[0], TRACKS[2])).single())
        partner.onEnded(id(1), WatchEnd.Finished, 0)
        assertTrue(partner.active)
        assertEquals(ListenAction.NoCopy, partner.onInvited(TRACKS[1].on(1)).single())
        partner.onEnded(id(2), WatchEnd.DifferentFile, 0)
        assertEquals(ListenAction.AcceptCopy(TRACKS[2]), partner.onInvited(TRACKS[2].on(2)).single())
        val skip = partner.step(ListenStep.Next, id(3), 0, WatchRole.Follower).single() as ListenAction.Send
        assertEquals(ListenSkip(id(3), ListenStep.Next), skip.message)
    }

    @Test
    fun `in Stream mode the partner takes every track from the leader`() {
        val partner = ListenDriver<WatchFile> { it }
        val streamed = WatchFile("a", 1, ByteArray(32), 0, stream = true, listen = ListenTrack(SET, 0, 3))
        assertEquals(ListenAction.AcceptStream, partner.join(streamed, emptyList()).single())
        val next = WatchFile("b", 2, ByteArray(32) { 1 }, 0, stream = true, listen = ListenTrack(SET, 1, 3))
        assertEquals(ListenAction.AcceptStream, partner.onInvited(next).single())
    }

    @Test
    fun `another playlist or a film is the person's to answer, and ends the joined playlist`() {
        val partner = ListenDriver<WatchFile> { it }
        partner.join(TRACKS[0].on(0), TRACKS)
        val other = WatchFile("x", 1, ByteArray(32), 0, listen = ListenTrack(WatchId(ByteArray(8) { 7 }), 0, 1))
        assertTrue(partner.onInvited(other).isEmpty())
        assertFalse(partner.active)
    }

    @Test
    fun `a partner waiting too long for the next track leaves the playlist, and a lost link ends it`() {
        val partner = ListenDriver<WatchFile> { it }
        partner.join(TRACKS[0].on(0), TRACKS)
        partner.onEnded(id(1), WatchEnd.Finished, 0)
        partner.tick(ListenDriver.NEXT_TRACK_WAIT_NANOS - 1)
        assertTrue(partner.active)
        partner.tick(ListenDriver.NEXT_TRACK_WAIT_NANOS)
        assertFalse(partner.active)

        val again = ListenDriver<WatchFile> { it }
        again.join(TRACKS[0].on(0), TRACKS)
        again.onEnded(id(1), WatchEnd.ConnectionLost, 0)
        assertFalse(again.active)
    }

    @Test
    fun `only a track of the running playlist belongs to it, never a film or another set`() {
        val leader = ListenDriver<WatchFile> { it }
        assertFalse("outside a playlist", leader.owns(TRACKS[0].on(0)))
        leader.start(TRACKS, stream = false, SET)
        assertTrue(leader.owns(TRACKS[1].on(1)))
        // A film the partner offered and that won a crossed invitation, or one offered between two tracks.
        assertFalse(leader.owns(TRACKS[0]))
        assertFalse(leader.owns(null))
        val other = WatchFile("x", 1, ByteArray(32), 0, listen = ListenTrack(WatchId(ByteArray(8) { 7 }), 0, 1))
        assertFalse(leader.owns(other))

        val partner = ListenDriver<WatchFile> { it }
        partner.join(TRACKS[0].on(0), TRACKS)
        assertTrue(partner.owns(TRACKS[2].on(2)))
        assertTrue("a film is the person's to answer", partner.onInvited(TRACKS[0]).isEmpty())
        assertFalse(partner.active)
        assertFalse(partner.owns(TRACKS[2].on(2)))
    }

    @Test
    fun `a playlist takes at most 50 tracks`() {
        val leader = ListenDriver<WatchFile> { it }
        val many = List(80) { WatchFile("t$it", it + 1L, ByteArray(32), 0) }
        val first = leader.start(many, stream = false, SET).single() as ListenAction.Propose
        assertEquals(TogetherWire.MAX_TRACKS, first.track.count)
        assertTrue(leader.start(emptyList(), stream = false, SET).isEmpty())
    }

    private fun WatchFile.on(index: Int) =
        WatchFile(name, size, fingerprint, durationMillis, listen = ListenTrack(SET, index, TRACKS.size))

    private companion object {
        val SET = WatchId(ByteArray(WatchId.SIZE) { 0x42 })
        val TRACKS = listOf(
            WatchFile("One", 10, ByteArray(32) { 1 }, 1_000),
            WatchFile("Two", 20, ByteArray(32) { 2 }, 1_000),
            WatchFile("Three", 30, ByteArray(32) { 3 }, 1_000),
        )

        fun id(n: Int) = WatchId(ByteArray(WatchId.SIZE) { n.toByte() })
    }
}
