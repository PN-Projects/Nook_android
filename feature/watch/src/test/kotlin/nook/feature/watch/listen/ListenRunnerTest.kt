package nook.feature.watch.listen

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import nook.core.media.watch.PlayerSnapshot
import nook.core.media.watch.WatchEffect
import nook.core.media.watch.WatchPhase
import nook.core.media.watch.WatchSession
import nook.core.protocol.watch.ListenTrack
import nook.core.protocol.watch.WatchId
import nook.core.protocol.watch.WatchMessage
import nook.feature.watch.PickProblem
import nook.feature.watch.PickedFile
import nook.feature.watch.WatchFiles
import nook.feature.watch.WatchUi
import nook.feature.watch.fullScreen
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Listen together inside the coordinator (ADR-118, security review M): the out-of-sight exception belongs to a track
 * of the running playlist only. A film (or another playlist) offered between two tracks ends the playlist, so the
 * film never plays while Nook is out of sight and gets the full-screen player.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ListenRunnerTest {

    @Test
    fun `a film offered between two tracks ends the playlist and never plays out of sight`() {
        val rig = Rig()
        rig.receive(track(1, index = 0))
        rig.runner.joinStream()
        assertTrue(rig.runner.driver.active)
        assertTrue("a track of the joined playlist, its notification shown", rig.runner.playsUnseen)
        // The track ends; the partner's phone offers a film instead of the next track.
        rig.host.run(rig.session.finished())
        assertTrue("waiting for the next track", rig.runner.driver.active)
        rig.receive(film(2))
        assertTrue(rig.session.phase is WatchPhase.Invited)
        assertFalse(rig.runner.driver.active)
        assertFalse(rig.runner.playsUnseen)
        assertFalse("the listening notification went", rig.showing.shown.value)
        // A film is a film: once it plays, the full-screen player belongs on screen, not the compact bar.
        assertTrue(WatchUi(phase = WatchPhase.Playing, listening = rig.session.file?.listen != null).fullScreen)
    }

    @Test
    fun `the next track of the joined playlist keeps it running`() {
        val rig = Rig()
        rig.receive(track(1, index = 0))
        rig.runner.joinStream()
        rig.host.run(rig.session.finished())
        rig.receive(track(2, index = 1))
        assertTrue(rig.runner.driver.active)
        assertTrue("taken at once", rig.session.phase !is WatchPhase.Invited)
        assertTrue(rig.runner.playsUnseen)
    }

    @Test
    fun `without the notification verified on screen nothing plays out of sight`() {
        val rig = Rig()
        rig.receive(track(1, index = 0))
        rig.runner.joinStream()
        rig.showing.state.value = false
        assertTrue(rig.runner.driver.active)
        assertFalse(rig.runner.playsUnseen)
    }

    private class FakeShowing : ListenShowing {
        val state = MutableStateFlow(false)
        override val shown = state

        override fun show(): Boolean {
            state.value = true
            return true
        }

        override fun hide() {
            state.value = false
        }
    }

    /** What the watch coordinator lends Listen together, run synchronously the same way. */
    private class FakeHost(override val session: WatchSession) : ListenHost {
        lateinit var runner: ListenRunner
        val sent = mutableListOf<WatchMessage>()
        var nanos = 1_000_000_000L

        override fun run(effects: List<WatchEffect>) {
            effects.filterIsInstance<WatchEffect.Send>().forEach { sent += it.message }
            runner.afterRun()
        }

        override fun adopt(file: PickedFile) = Unit

        override fun acceptStream() {
            val invited = session.phase as? WatchPhase.Invited ?: return
            run(session.accept(invited.file.size, invited.file.fingerprint, now()))
        }

        override fun send(message: WatchMessage) {
            sent += message
        }

        override fun streamUsable(): Boolean = true

        override fun positionMillis(): Long = 0

        override fun now(): Long = nanos

        override fun publish() = Unit
    }

    private class Rig {
        private var ids = 0
        val session = WatchSession(
            newId = { WatchId(ByteArray(WatchId.SIZE) { 9 }.also { it[7] = (ids++).toByte() }) },
            newToken = { 1L },
        ).also { it.setVisible(true, 0) }
        val host = FakeHost(session)
        val showing = FakeShowing()
        val runner = ListenRunner(
            host,
            showing,
            { WatchFiles.Result.Failed(PickProblem.Unreadable) },
            TestScope(),
            StandardTestDispatcher(),
        ) { WatchId(ByteArray(WatchId.SIZE) { 4 }) }

        init {
            host.runner = runner
        }

        /** As the coordinator does with a partner's message. */
        fun receive(message: WatchMessage) {
            host.nanos += 1_000_000
            host.run(session.receive(message, host.nanos, PlayerSnapshot(0, false), host.nanos))
            if (message is WatchMessage.Propose) runner.onInvited()
        }
    }

    private companion object {
        val SET = WatchId(ByteArray(WatchId.SIZE) { 0x5A })

        fun id(n: Int) = WatchId(ByteArray(WatchId.SIZE) { 1 }.also { it[7] = n.toByte() })

        fun track(n: Int, index: Int) = WatchMessage.Propose(
            id(n),
            3_000_000L + n,
            ByteArray(32) { n.toByte() },
            20_000,
            "Track $n",
            stream = true,
            listen = ListenTrack(SET, index, 3),
        )

        fun film(n: Int) = WatchMessage.Propose(id(n), 900_000_000L, ByteArray(32) { 7 }, 5_400_000, "Film")
    }
}
