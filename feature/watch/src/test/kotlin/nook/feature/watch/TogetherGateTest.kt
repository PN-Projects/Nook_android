package nook.feature.watch

import nook.core.protocol.shared.ProtocolFeatures
import nook.core.protocol.watch.EndReason
import nook.core.protocol.watch.ListenSkip
import nook.core.protocol.watch.ListenStep
import nook.core.protocol.watch.ListenTrack
import nook.core.protocol.watch.ViewEnd
import nook.core.protocol.watch.WatchId
import nook.core.protocol.watch.WatchMessage
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bit-34 gate before every watch send (ADR-118 item 6, security review M): after a reconnect to a partner that no
 * longer announces bit 34, a playlist's next track (type 12) or a skip (type 13) never reaches the transport, while
 * the ordinary messages that end a session still do.
 */
class TogetherGateTest {

    @Test
    fun `a listen track goes only to a partner that announced bit 34 on this link`() {
        assertTrue(TogetherGate.mayGo(TRACK, BOTH))
        assertFalse(TogetherGate.mayGo(TRACK, ProtocolFeatures.WATCH))
        assertFalse(TogetherGate.mayGo(TRACK, ProtocolFeatures.WATCH or ProtocolFeatures.WATCH_STREAM))
        assertFalse(TogetherGate.mayGo(TRACK, null))
        assertFalse(TogetherGate.mayGo(ListenSkip(ID, ListenStep.Next), ProtocolFeatures.WATCH))
        assertFalse(TogetherGate.mayGo(ViewEnd(ID), ProtocolFeatures.WATCH))
        assertTrue(TogetherGate.mayGo(ListenSkip(ID, ListenStep.Next), BOTH))
    }

    @Test
    fun `a streamed listen track also needs Stream mode`() {
        assertFalse(TogetherGate.mayGo(STREAMED, BOTH))
        assertTrue(TogetherGate.mayGo(STREAMED, BOTH or ProtocolFeatures.WATCH_STREAM))
    }

    @Test
    fun `films and the messages that end a session are not gated here`() {
        assertTrue(TogetherGate.mayGo(FILM, ProtocolFeatures.WATCH))
        assertTrue(TogetherGate.mayGo(WatchMessage.End(ID, EndReason.Left), ProtocolFeatures.WATCH))
    }

    private companion object {
        val ID = WatchId(ByteArray(WatchId.SIZE) { 3 })
        val BOTH = ProtocolFeatures.WATCH or ProtocolFeatures.LISTEN_VIEW
        val FILM = WatchMessage.Propose(ID, 10, ByteArray(32), 1_000, "Film")
        val TRACK = WatchMessage.Propose(ID, 10, ByteArray(32), 1_000, "One", listen = ListenTrack(ID, 0, 2))
        val STREAMED = WatchMessage.Propose(ID, 10, ByteArray(32), 1_000, "One", true, ListenTrack(ID, 0, 2))
    }
}
