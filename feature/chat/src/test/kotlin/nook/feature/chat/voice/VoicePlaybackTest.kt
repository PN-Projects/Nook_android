package nook.feature.chat.voice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.media.VaultRef
import nook.core.media.voice.VoiceTrack
import nook.core.media.voice.VoiceTrackEvents
import nook.core.media.voice.VoiceTrackOpener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The single voice note player (ADR-091): one note at a time, pauses, speed, seeking, ends and failures. */
@OptIn(ExperimentalCoroutinesApi::class)
class VoicePlaybackTest {

    private class FakeTrack(override val durationMillis: Long = 10_000) : VoiceTrack {
        var playing = false
        var released = false
        var rate = 1f
        var playRefused = false
        val seeks = mutableListOf<Long>()
        override var positionMillis: Long = 0

        override fun play(speed: Float): Boolean {
            if (playRefused) return false
            playing = true
            rate = speed
            return true
        }

        override fun pause() {
            playing = false
        }

        override fun seekTo(millis: Long) {
            seeks += millis
            positionMillis = millis
        }

        override fun setSpeed(speed: Float) {
            rate = speed
        }

        override fun release() {
            playing = false
            released = true
        }
    }

    /** Opens a fresh track per note; [hold] keeps a note's open waiting until completed by the test. */
    private class FakeOpener : VoiceTrackOpener {
        val tracks = mutableMapOf<String, FakeTrack>()
        val events = mutableMapOf<String, VoiceTrackEvents>()
        val hold = mutableMapOf<String, CompletableDeferred<Outcome<VoiceTrack>>>()
        val failing = mutableSetOf<String>()
        val hanging = mutableSetOf<String>()
        var opens = 0

        override suspend fun open(ref: VaultRef, events: VoiceTrackEvents): Outcome<VoiceTrack> {
            opens++
            val id = ref.attachmentId
            this.events[id] = events
            if (id in hanging) awaitCancellation()
            hold[id]?.let { return it.await() }
            if (id in failing) return failure(ErrorCode.MEDIA_DECODER_FAILURE)
            return Outcome.Success(FakeTrack().also { tracks[id] = it })
        }
    }

    private fun ref(id: String) = VaultRef(id, "file-$id", ByteArray(4))

    private fun TestScope.coordinator(opener: VoiceTrackOpener) =
        VoicePlaybackCoordinator(opener, backgroundScope, tickMillis = 100, openTimeoutMillis = 5_000)

    @Test
    fun `a tap loads and plays, the next pauses, the next resumes`() = runTest {
        val opener = FakeOpener()
        val player = coordinator(opener)
        player.toggle("a", ref("a"))
        assertEquals(VoicePhase.Loading, player.state.value.phase)
        runCurrent()
        val track = opener.tracks.getValue("a")
        assertTrue(track.playing)
        assertTrue(player.state.value.isPlaying("a"))
        assertEquals(10_000, player.state.value.durationMillis)
        player.toggle("a", ref("a"))
        assertEquals(VoicePhase.Paused, player.state.value.phase)
        assertFalse(track.playing)
        player.toggle("a", ref("a"))
        assertEquals(VoicePhase.Playing, player.state.value.phase)
        assertTrue(track.playing)
        assertEquals(1, opener.opens)
    }

    @Test
    fun `only one note plays, starting another releases the first`() = runTest {
        val opener = FakeOpener()
        val player = coordinator(opener)
        player.toggle("a", ref("a"))
        runCurrent()
        player.toggle("b", ref("b"))
        runCurrent()
        assertTrue(opener.tracks.getValue("a").released)
        assertTrue(opener.tracks.getValue("b").playing)
        assertEquals("b", player.state.value.id)
        assertFalse(player.state.value.isPlaying("a"))
        assertEquals(0f, player.state.value.progressOf("a"), 0f)
    }

    @Test
    fun `a note that opens after another was chosen is released at once`() = runTest {
        val opener = FakeOpener()
        val late = CompletableDeferred<Outcome<VoiceTrack>>()
        opener.hold["a"] = late
        val player = coordinator(opener)
        player.toggle("a", ref("a"))
        runCurrent()
        player.toggle("b", ref("b"))
        runCurrent()
        val stale = FakeTrack()
        late.complete(Outcome.Success(stale))
        runCurrent()
        assertTrue(stale.released)
        assertFalse(stale.playing)
        assertEquals("b", player.state.value.id)
        assertTrue(opener.tracks.getValue("b").playing)
    }

    @Test
    fun `speed cycles 1x, 1_5x, 2x, 1x and carries to the next note`() = runTest {
        assertEquals(VoiceSpeed.Faster, VoiceSpeed.Normal.next())
        assertEquals(VoiceSpeed.Double, VoiceSpeed.Faster.next())
        assertEquals(VoiceSpeed.Normal, VoiceSpeed.Double.next())
        val opener = FakeOpener()
        val player = coordinator(opener)
        player.toggle("a", ref("a"))
        runCurrent()
        val track = opener.tracks.getValue("a")
        player.cycleSpeed()
        assertEquals(1.5f, track.rate, 0f)
        player.cycleSpeed()
        assertEquals(2f, track.rate, 0f)
        assertEquals(VoiceSpeed.Double, player.state.value.speed)
        player.toggle("b", ref("b"))
        runCurrent()
        assertEquals(2f, opener.tracks.getValue("b").rate, 0f)
        player.cycleSpeed()
        assertEquals(VoiceSpeed.Normal, player.state.value.speed)
        assertEquals(1f, opener.tracks.getValue("b").rate, 0f)
    }

    @Test
    fun `pause stops a playing note, drops a loading one, and is a no-op when idle`() = runTest {
        val opener = FakeOpener()
        val player = coordinator(opener)
        player.pause()
        assertEquals(VoicePlaybackState(), player.state.value)
        player.toggle("a", ref("a"))
        runCurrent()
        player.pause()
        assertEquals(VoicePhase.Paused, player.state.value.phase)
        assertFalse(opener.tracks.getValue("a").playing)
        opener.hanging += "b"
        player.toggle("b", ref("b"))
        runCurrent()
        player.pause()
        assertEquals(VoicePhase.Idle, player.state.value.phase)
        assertNull(player.state.value.id)
    }

    @Test
    fun `the end of a note frees it and returns to the start`() = runTest {
        val opener = FakeOpener()
        val player = coordinator(opener)
        player.toggle("a", ref("a"))
        runCurrent()
        opener.events.getValue("a").onEnded()
        runCurrent()
        assertTrue(opener.tracks.getValue("a").released)
        assertEquals(VoicePhase.Idle, player.state.value.phase)
        assertEquals(0f, player.state.value.progressOf("a"), 0f)
    }

    @Test
    fun `losing the audio to a call pauses`() = runTest {
        val opener = FakeOpener()
        val player = coordinator(opener)
        player.toggle("a", ref("a"))
        runCurrent()
        opener.events.getValue("a").onInterrupted()
        runCurrent()
        assertEquals(VoicePhase.Paused, player.state.value.phase)
        assertFalse(opener.tracks.getValue("a").playing)
    }

    @Test
    fun `events from a released note are ignored`() = runTest {
        val opener = FakeOpener()
        val player = coordinator(opener)
        player.toggle("a", ref("a"))
        runCurrent()
        val oldEvents = opener.events.getValue("a")
        player.toggle("b", ref("b"))
        runCurrent()
        oldEvents.onEnded()
        oldEvents.onFailed()
        runCurrent()
        assertTrue(player.state.value.isPlaying("b"))
    }

    @Test
    fun `a note that cannot open fails, and a tap tries again`() = runTest {
        val opener = FakeOpener()
        opener.failing += "a"
        val player = coordinator(opener)
        player.toggle("a", ref("a"))
        runCurrent()
        assertEquals(VoicePhase.Failed, player.state.value.phase)
        assertEquals("a", player.state.value.id)
        opener.failing.clear()
        player.toggle("a", ref("a"))
        runCurrent()
        assertTrue(player.state.value.isPlaying("a"))
        assertEquals(2, opener.opens)
    }

    @Test
    fun `a player that refuses to start fails and is freed`() = runTest {
        val refusing = FakeTrack().apply { playRefused = true }
        val player = coordinator { _, _ -> Outcome.Success(refusing) }
        player.toggle("a", ref("a"))
        runCurrent()
        assertEquals(VoicePhase.Failed, player.state.value.phase)
        assertTrue(refusing.released)
    }

    @Test
    fun `an open that hangs times out as a failure`() = runTest {
        val opener = FakeOpener()
        opener.hanging += "a"
        val player = coordinator(opener)
        player.toggle("a", ref("a"))
        advanceTimeBy(5_001)
        runCurrent()
        assertEquals(VoicePhase.Failed, player.state.value.phase)
    }

    @Test
    fun `seeking a loaded note moves it, seeking another starts that one there`() = runTest {
        val opener = FakeOpener()
        val player = coordinator(opener)
        player.seek("a", ref("a"), 0.25f)
        runCurrent()
        val a = opener.tracks.getValue("a")
        assertEquals(listOf(2_500L), a.seeks)
        assertTrue(a.playing)
        assertEquals(0.25f, player.state.value.progressOf("a"), 0.0001f)
        player.seek("a", ref("a"), 2f)
        assertEquals(10_000L, a.seeks.last())
        assertEquals(1f, player.state.value.progressOf("a"), 0f)
        player.seek("a", ref("a"), 0.5f)
        assertEquals(5_000L, a.seeks.last())
        assertEquals(1, opener.opens)
    }

    @Test
    fun `progress follows the player while it plays, and stops with it`() = runTest {
        val opener = FakeOpener()
        val player = coordinator(opener)
        player.toggle("a", ref("a"))
        runCurrent()
        val track = opener.tracks.getValue("a")
        track.positionMillis = 4_000
        advanceTimeBy(101)
        assertEquals(0.4f, player.state.value.progressOf("a"), 0.0001f)
        track.positionMillis = 9_000
        player.pause()
        assertEquals(0.9f, player.state.value.progressOf("a"), 0.0001f)
        // Paused at 9 s: no poll runs any more.
        track.positionMillis = 1_000
        advanceTimeBy(500)
        assertEquals(0.9f, player.state.value.progressOf("a"), 0.0001f)
    }

    @Test
    fun `release frees everything and keeps the chosen speed`() = runTest {
        val opener = FakeOpener()
        val player = coordinator(opener)
        player.toggle("a", ref("a"))
        runCurrent()
        player.cycleSpeed()
        player.release()
        assertTrue(opener.tracks.getValue("a").released)
        assertEquals(VoicePlaybackState(speed = VoiceSpeed.Faster), player.state.value)
    }

    @Test
    fun `a loaded note that leaves the conversation is freed, any other is left alone`() = runTest {
        val opener = FakeOpener()
        val player = coordinator(opener)
        player.toggle("a", ref("a"))
        runCurrent()
        assertFalse(player.releaseIf("b"))
        assertTrue(opener.tracks.getValue("a").playing)
        assertTrue(player.releaseIf("a"))
        assertTrue(opener.tracks.getValue("a").released)
        assertEquals(VoicePlaybackState(), player.state.value)
        assertFalse(player.releaseIf("a"))
    }

    @Test
    fun `a note removed while it opens is freed as the open ends`() = runTest {
        val opener = FakeOpener()
        val player = coordinator(opener)
        opener.hold["a"] = CompletableDeferred()
        player.toggle("a", ref("a"))
        runCurrent()
        assertTrue(player.releaseIf("a"))
        val late = FakeTrack()
        opener.hold.getValue("a").complete(Outcome.Success(late))
        runCurrent()
        assertTrue(late.released)
        assertNull(player.state.value.id)
    }

    @Test
    fun `a seek that would open the note again goes through the fresh-lock gate`() {
        // Another note loaded, or this one ended or failed: the seek opens it, so the gate asks first.
        assertTrue(seekOpens(active = false, phase = VoicePhase.Playing))
        assertTrue(seekOpens(active = true, phase = VoicePhase.Idle))
        assertTrue(seekOpens(active = true, phase = VoicePhase.Failed))
        // A track already open only moves.
        assertFalse(seekOpens(active = true, phase = VoicePhase.Playing))
        assertFalse(seekOpens(active = true, phase = VoicePhase.Paused))
        assertFalse(seekOpens(active = true, phase = VoicePhase.Loading))
    }

    @Test
    fun `times read as minutes and seconds, hours when long`() {
        assertEquals("0:00", voiceTime(-5))
        assertEquals("0:07", voiceTime(7_999))
        assertEquals("12:34", voiceTime((12 * 60 + 34) * 1000L))
        assertEquals("1:02:03", voiceTime((3600 + 2 * 60 + 3) * 1000L))
    }
}
