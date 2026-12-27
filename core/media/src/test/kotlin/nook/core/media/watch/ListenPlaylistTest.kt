package nook.core.media.watch

import nook.core.protocol.watch.ListenStep
import nook.core.protocol.watch.ListenTrack
import nook.core.protocol.watch.TogetherWire
import nook.core.protocol.watch.WatchId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** The playlist bounds and steps of Listen together (ADR-118). */
class ListenPlaylistTest {

    @Test
    fun `a playlist holds 1 to 50 tracks, never more`() {
        ListenPlaylist(List(TogetherWire.MAX_TRACKS) { it }, SET)
        ListenPlaylist(listOf(1), SET)
        assertThrows(IllegalArgumentException::class.java) { ListenPlaylist(emptyList<Int>(), SET) }
        assertThrows(IllegalArgumentException::class.java) {
            ListenPlaylist(List(TogetherWire.MAX_TRACKS + 1) { it }, SET)
        }
    }

    @Test
    fun `the playlist copies its tracks, so a later change to the picked list changes nothing`() {
        val picked = mutableListOf(1, 2, 3)
        val list = ListenPlaylist(picked, SET)
        picked.clear()
        assertEquals(3, list.count)
    }

    @Test
    fun `next and previous move within the bounds, and previous late in a track restarts it`() {
        val list = ListenPlaylist(listOf("a", "b", "c"), SET)
        assertEquals(ListenTrack(SET, 0, 3), list.track())
        assertEquals(ListenPlaylist.Move.Restart, list.step(ListenStep.Previous, 0))
        assertEquals(ListenPlaylist.Move.Track(1), list.step(ListenStep.Next, 0))
        assertEquals(ListenPlaylist.Move.Track(2), list.step(ListenStep.Next, 0))
        assertEquals(ListenPlaylist.Move.End, list.step(ListenStep.Next, 0))
        assertEquals(2, list.index)
        assertEquals(ListenPlaylist.Move.Restart, list.step(ListenStep.Previous, 10_000))
        assertEquals(ListenPlaylist.Move.Track(1), list.step(ListenStep.Previous, 1_000))
        assertEquals("b", list.current)
    }

    @Test
    fun `unplayable tracks are skipped, and a partner with none of them never loops the leader`() {
        val list = ListenPlaylist(List(5) { it }, SET)
        var moves = 0
        var move: ListenPlaylist.Move = ListenPlaylist.Move.Track(0)
        while (move is ListenPlaylist.Move.Track) {
            move = list.unplayable()
            moves++
            assertTrue("bounded", moves <= list.count)
        }
        assertEquals(ListenPlaylist.Move.End, move)
    }

    @Test
    fun `a track that plays resets the skip count`() {
        val list = ListenPlaylist(List(4) { it }, SET)
        assertEquals(ListenPlaylist.Move.Track(1), list.unplayable())
        list.playing()
        assertEquals(ListenPlaylist.Move.Track(2), list.unplayable())
        assertEquals(ListenPlaylist.Move.Track(3), list.unplayable())
        assertEquals(ListenPlaylist.Move.End, list.unplayable())
    }

    @Test
    fun `random steps keep the index inside the playlist and always on the wire's bounds`() {
        val random = Random(SEED)
        repeat(200) {
            val list = ListenPlaylist(List(random.nextInt(1, TogetherWire.MAX_TRACKS + 1)) { it }, SET)
            repeat(300) {
                when (random.nextInt(4)) {
                    0 -> list.step(ListenStep.Next, random.nextLong(0, 10_000))
                    1 -> list.step(ListenStep.Previous, random.nextLong(0, 10_000))
                    2 -> list.finished()
                    else -> list.unplayable()
                }
                val track = list.track()
                assertTrue(track.index in 0 until track.count && track.count in 1..TogetherWire.MAX_TRACKS)
            }
        }
    }

    @Test
    fun `the partner takes only its joined playlist's tracks, by its own matching copy`() {
        val mine = WatchFile("x", 10, ByteArray(32) { 1 }, 1_000)
        val other = WatchFile("y", 10, ByteArray(32) { 2 }, 1_000)
        val follow = ListenFollow(SET, stream = false, listOf(mine to "uri-x"))
        val track = ListenTrack(SET, 0, 2)
        val copy = follow.decide(WatchFile("x", 10, ByteArray(32) { 1 }, 1_000, listen = track))
        assertEquals("uri-x", (copy as ListenFollow.Decision.Copy).copy)
        val missing = follow.decide(WatchFile("y", 10, other.fingerprint, 1_000, listen = track))
        assertTrue(missing is ListenFollow.Decision.NoCopy)
        // Another playlist, a film, or Stream mode for a Sync playlist: the person is asked.
        val another = ListenTrack(WatchId(ByteArray(WatchId.SIZE) { 9 }), 0, 2)
        val elsewhere = follow.decide(WatchFile("x", 10, mine.fingerprint, 1_000, listen = another))
        assertTrue(elsewhere is ListenFollow.Decision.Ask)
        assertTrue(follow.decide(mine) is ListenFollow.Decision.Ask)
        val wrongMode = follow.decide(WatchFile("x", 10, mine.fingerprint, 1_000, stream = true, listen = track))
        assertTrue(wrongMode is ListenFollow.Decision.Ask)
        val streamed = ListenFollow<String>(SET, stream = true, emptyList())
        val fromLeader = streamed.decide(WatchFile("z", 10, other.fingerprint, 1_000, stream = true, listen = track))
        assertTrue(fromLeader is ListenFollow.Decision.Stream)
    }

    @Test
    fun `the partner keeps at most 50 copies`() {
        val copies = List(80) { WatchFile("c$it", it + 1L, ByteArray(32) { _ -> it.toByte() }, 0) to it }
        val follow = ListenFollow(SET, stream = false, copies)
        val track = ListenTrack(SET, 0, 1)
        val last = copies[TogetherWire.MAX_TRACKS - 1].first
        val beyond = copies[TogetherWire.MAX_TRACKS].first
        val kept = follow.decide(WatchFile("a", last.size, last.fingerprint, 0, listen = track))
        assertTrue(kept is ListenFollow.Decision.Copy)
        val dropped = follow.decide(WatchFile("a", beyond.size, beyond.fingerprint, 0, listen = track))
        assertTrue(dropped is ListenFollow.Decision.NoCopy)
    }

    private companion object {
        val SET = WatchId(ByteArray(WatchId.SIZE) { 0x33 })
        const val SEED = 118
    }
}
