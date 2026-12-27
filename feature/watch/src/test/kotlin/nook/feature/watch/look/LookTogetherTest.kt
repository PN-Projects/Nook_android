package nook.feature.watch.look

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import nook.core.common.result.Outcome
import nook.core.media.VaultCursor
import nook.core.media.VaultEntry
import nook.core.media.VaultKind
import nook.core.media.VaultPage
import nook.core.media.VaultRef
import nook.core.media.watch.LookEnd
import nook.core.media.watch.LookPhase
import nook.core.protocol.chat.MessageId
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.protocol.watch.ViewEnd
import nook.core.protocol.watch.ViewPhotos
import nook.core.protocol.watch.WatchCodec
import nook.core.protocol.watch.WatchId
import nook.core.rtc.ChatLink
import nook.core.rtc.ChatSend
import nook.core.rtc.PartnerFeatures
import nook.core.rtc.StreamInbound
import nook.core.rtc.WatchInbound
import nook.core.rtc.WatchTransport
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import nook.core.testing.TestDispatcherProvider
import nook.feature.watch.TogetherGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Looking at photos together on one phone (ADR-118): view-once, protected and disappearing media never enter the
 * viewer on either side, and a partner without Caps bit 34 is never sent a viewing message.
 */
class LookTogetherTest {

    @Test
    fun `protected, disappearing and non-photo items are refused before anything is offered`() = runTest {
        val rig = Rig(this, ProtocolFeatures.WATCH or ProtocolFeatures.LISTEN_VIEW)
        rig.look.offer(listOf(PLAIN, PROTECTED, DISAPPEARING, VIDEO, MISSING))
        rig.settle()
        val offered = rig.sent.map { decode(it) }.filterIsInstance<ViewPhotos>()
        assertEquals(1, offered.size)
        assertEquals(listOf(PLAIN), offered.single().ids.map { MessageId.fromBytes(it)!!.text })
        assertTrue(rig.look.ui.value.phase is LookPhase.Offering)
        assertEquals(1, rig.look.ui.value.slots.size)
    }

    @Test
    fun `an offer of only refused media sends nothing and says so`() = runTest {
        val rig = Rig(this, ProtocolFeatures.WATCH or ProtocolFeatures.LISTEN_VIEW)
        rig.look.offer(listOf(PROTECTED, DISAPPEARING))
        rig.settle()
        assertTrue(rig.sent.isEmpty())
        assertEquals(LookNotice.NothingToShow, rig.look.ui.value.notice)
        assertEquals(LookPhase.Idle, rig.look.ui.value.phase)
    }

    @Test
    fun `on the partner's phone an offered protected photo is a gap, never shown`() = runTest {
        val rig = Rig(this, ProtocolFeatures.WATCH or ProtocolFeatures.LISTEN_VIEW)
        val ids = listOf(PLAIN, PROTECTED, MISSING).map { MessageId.parse(it)!!.bytes }
        rig.look.receive(ViewPhotos(WatchId(ByteArray(WatchId.SIZE) { 3 }), 3, 0, ids), EPOCH)
        rig.settle()
        val slots = rig.look.ui.value.slots
        assertTrue(rig.look.ui.value.phase is LookPhase.Invited)
        assertEquals(3, slots.size)
        assertEquals(PLAIN, slots[0].photo?.id)
        assertNull(slots[1].photo)
        assertNull(slots[2].photo)
    }

    @Test
    fun `a partner without bit 34 is never sent a viewing message`() = runTest {
        val rig = Rig(this, ProtocolFeatures.WATCH or ProtocolFeatures.WATCH_STREAM)
        rig.look.offer(listOf(PLAIN))
        rig.settle()
        assertTrue(rig.sent.isEmpty())
        assertFalse(rig.look.ui.value.available)
        assertEquals(LookNotice.NeedsUpdate, rig.look.ui.value.notice)
        // And messages from such a session are never read.
        val stray = ViewPhotos(WatchId(ByteArray(WatchId.SIZE)), 1, 0, listOf(MessageId.parse(PLAIN)!!.bytes))
        rig.look.receive(stray, EPOCH)
        rig.settle()
        assertEquals(LookPhase.Idle, rig.look.ui.value.phase)
    }

    @Test
    fun `bit 34 dropped by a new link stops the viewer and further sends`() = runTest {
        val rig = Rig(this, ProtocolFeatures.WATCH or ProtocolFeatures.LISTEN_VIEW)
        rig.look.offer(listOf(PLAIN))
        rig.settle()
        val before = rig.sent.size
        rig.transport.link.value = ChatLink(EPOCH + 1, offerer = true, partnerMinor = 2, call = false)
        rig.transport.partnerFeatures.value = PartnerFeatures(EPOCH + 1, ProtocolFeatures.WATCH)
        rig.settle()
        assertEquals(LookPhase.Ended(LookEnd.ConnectionLost), rig.look.ui.value.phase)
        rig.look.leave()
        rig.settle()
        assertEquals(before, rig.sent.size)
    }

    @Test
    fun `a viewing message that cannot be read ends the set as broken, and the partner is told`() = runTest {
        val rig = Rig(this, ProtocolFeatures.WATCH or ProtocolFeatures.LISTEN_VIEW)
        rig.look.offer(listOf(PLAIN))
        rig.settle()
        assertTrue(rig.look.ui.value.phase is LookPhase.Offering)
        val before = rig.sent.size
        rig.look.broken()
        rig.settle()
        assertEquals(LookPhase.Ended(LookEnd.Broken), rig.look.ui.value.phase)
        assertTrue(rig.sent.drop(before).map { decode(it) }.any { it is ViewEnd })
    }

    @Test
    fun `the gate needs both Watch and bit 34`() {
        assertFalse(TogetherGate.allows(null))
        assertFalse(TogetherGate.allows(ProtocolFeatures.WATCH))
        assertFalse(TogetherGate.allows(ProtocolFeatures.LISTEN_VIEW))
        assertTrue(TogetherGate.allows(ProtocolFeatures.WATCH or ProtocolFeatures.LISTEN_VIEW))
    }

    @Test
    fun `the rules admit ordinary photos only`() {
        assertTrue(LookRules.admits(entry(PLAIN)))
        assertFalse(LookRules.admits(entry(PROTECTED, captureProtected = true)))
        assertFalse(LookRules.admits(entry(DISAPPEARING, disappears = true)))
        assertFalse(LookRules.admits(entry(VIDEO, kind = VaultKind.Videos)))
        // Only message identifiers cross the wire; a sticker's hex identifier does not.
        assertNull(LookRules.wireId("00112233445566778899aabbccddeeff"))
        assertEquals(PLAIN, LookRules.idOf(LookRules.wireId(PLAIN)!!))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private class Rig(scope: TestScope, partner: Long) {
        val dispatcher = StandardTestDispatcher(scope.testScheduler)
        val transport = FakeTransport(partner)

        // The scheduler's own time, so the viewer's deadlines pass as the tick's delays do.
        val clock = SchedulerClock(scope.testScheduler)
        val look = LookTogether(transport, clock, SeededRandomSource(), TestDispatcherProvider(dispatcher), PHOTOS)
        private val scheduler = scope.testScheduler
        val sent: List<ByteArray> get() = transport.sent

        init {
            settle()
        }

        fun settle() {
            scheduler.runCurrent()
            scheduler.advanceTimeBy(1)
            scheduler.runCurrent()
        }
    }

    private class FakeTransport(features: Long) : WatchTransport {
        override val link = MutableStateFlow<ChatLink?>(ChatLink(EPOCH, offerer = true, partnerMinor = 2, call = false))
        override val partnerFeatures = MutableStateFlow<PartnerFeatures?>(PartnerFeatures(EPOCH, features))
        override val watchInbound: Flow<WatchInbound> = emptyFlow()
        override val streamInbound: Flow<StreamInbound> = emptyFlow()
        override val streamClosed: StateFlow<Int?> = MutableStateFlow(null)
        val sent = mutableListOf<ByteArray>()

        override suspend fun sendWatch(epoch: Int, payload: ByteArray): ChatSend {
            sent += payload.copyOf()
            return ChatSend.Sent
        }

        override fun setWatching(active: Boolean) = Unit

        override fun setPicking(active: Boolean) = Unit

        override suspend fun sendStream(epoch: Int, payload: ByteArray): ChatSend = ChatSend.Closed

        override fun setStreaming(active: Boolean) = Unit
    }

    private companion object {
        const val EPOCH = 1
        val PLAIN = MessageId.of(1_700_000_000_000, ByteArray(10) { 1 }).text
        val PROTECTED = MessageId.of(1_700_000_000_001, ByteArray(10) { 2 }).text
        val DISAPPEARING = MessageId.of(1_700_000_000_002, ByteArray(10) { 3 }).text
        val VIDEO = MessageId.of(1_700_000_000_003, ByteArray(10) { 4 }).text
        val MISSING = MessageId.of(1_700_000_000_004, ByteArray(10) { 5 }).text

        fun entry(
            id: String,
            captureProtected: Boolean = false,
            disappears: Boolean = false,
            kind: VaultKind = VaultKind.Photos,
        ) = VaultEntry(
            VaultRef(id, "file-$id", ByteArray(8)), kind, true, "", "image/jpeg", 1, 0, 0, captureProtected, false,
            null, disappears,
        )

        /** The vault as the library would return it, view-once rows never among them; the rules apply on top. */
        val VAULT = mapOf(
            PLAIN to entry(PLAIN),
            PROTECTED to entry(PROTECTED, captureProtected = true),
            DISAPPEARING to entry(DISAPPEARING, disappears = true),
            VIDEO to entry(VIDEO, kind = VaultKind.Videos),
        )
        val PHOTOS = VaultLookPhotos(
            { id -> VAULT[id] },
            { _: VaultCursor -> VaultPage(VAULT.values.toList(), null) },
        )

        fun decode(bytes: ByteArray) = (WatchCodec.decodePadded(bytes, together = true) as Outcome.Success).value
    }
}
