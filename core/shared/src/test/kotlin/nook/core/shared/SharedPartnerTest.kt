package nook.core.shared

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.result.Outcome
import nook.core.protocol.chat.MessageId
import nook.core.protocol.shared.CollectionId
import nook.core.protocol.shared.OpKind
import nook.core.protocol.shared.SharedCodec
import nook.core.protocol.shared.SharedMessage
import nook.core.protocol.shared.SummaryEntry
import nook.core.protocol.shared.WireOp
import nook.core.storage.db.SharedSettingKeys
import nook.core.testing.MemorySharedStore
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * One phone against a scripted partner (PROTOCOL.md section 12.3): malformed, out-of-order, equivocating, flooding
 * or lying input is refused without corrupting state, and never ends chat except where the spec says so.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SharedPartnerTest {
    private val list = collection(TestTypes.LIST)

    /** The partner's side of the link: records what the phone sends, and injects what the partner says. */
    private class Partner(private val phone: Phone, override val rank: Int = 1) : SharedLink {
        override val epoch = EPOCH
        val received = mutableListOf<SharedMessage>()
        val aborts = mutableListOf<Boolean>()

        override suspend fun send(payload: ByteArray): LinkSend {
            received += (SharedCodec.decode(payload) as Outcome.Success).value
            return LinkSend.Sent
        }

        override fun abort(security: Boolean) {
            aborts += security
        }

        fun say(message: SharedMessage) = check(phone.engine.receive(EPOCH, SharedCodec.encode(message)))

        fun sayRaw(payload: ByteArray) = check(phone.engine.receive(EPOCH, payload))

        fun summary(vararg entries: SummaryEntry) = say(SharedMessage.Summary(TestTypes.ALL.ids, entries.toList(), true))

        fun acks(): List<SharedMessage.Ack> = received.filterIsInstance<SharedMessage.Ack>()
    }

    private fun TestScope.linked(): Pair<Phone, Partner> {
        val phone = Phone("a", rank = 0, test = this, seed = 3)
        val partner = Partner(phone)
        phone.engine.linkUp(partner)
        settle()
        return phone to partner
    }

    private val item = checkNotNull(MessageId.fromBytes(ByteArray(MessageId.SIZE) { 1 }))

    private fun add(counter: Long, seen: Long = 0, clock: Long = counter) =
        WireOp(counter, seen, clock, OpKind.Add, item.bytes, itemType = TestTypes.ENTRY)

    private fun value(counter: Long, text: String, seen: Long = 0, clock: Long = counter) =
        WireOp(counter, seen, clock, OpKind.SetValue, item.bytes, value = text.toByteArray())

    private fun ops(batch: Long, vararg ops: WireOp, collection: CollectionId = list) =
        SharedMessage.Ops(batch, collection, ops.toList())

    private fun Phone.values(): List<String?> = store.visible(list.text).map { it.value?.toString(Charsets.UTF_8) }

    @Test
    fun `a session starts with this phone's summary`() = runTest {
        val (_, partner) = linked()
        val summary = partner.received.single() as SharedMessage.Summary
        assertTrue(summary.last)
        assertEquals(TestTypes.ALL.ids, summary.types)
    }

    @Test
    fun `operations are applied in order and acknowledged with the new progress`() = runTest {
        val (phone, partner) = linked()
        partner.summary()
        partner.say(ops(0, add(1), value(2, "hello")))
        settle()
        assertEquals(listOf("hello"), phone.values())
        assertEquals(SummaryEntry(list, held = 2, own = 0), partner.acks().single().entry)
    }

    @Test
    fun `a repeated batch changes nothing and does not stop the collection`() = runTest {
        val (phone, partner) = linked()
        partner.summary()
        partner.say(ops(0, add(1), value(2, "hello")))
        partner.say(ops(1, add(1), value(2, "hello")))
        partner.say(ops(2, value(3, "again")))
        settle()
        assertEquals(listOf("again"), phone.values())
        assertEquals(listOf(2L, 2L, 3L), partner.acks().map { it.entry.held })
    }

    @Test
    fun `a different operation under a known identity stops the collection`() = runTest {
        val (phone, partner) = linked()
        partner.summary()
        partner.say(ops(0, add(1), value(2, "hello")))
        partner.say(ops(1, value(2, "rewritten")))
        partner.say(ops(2, value(3, "after")))
        settle()
        assertEquals(listOf("hello"), phone.values())
        assertTrue(partner.aborts.isEmpty())
    }

    @Test
    fun `a gap, an impossible causal context, a clock leap or an unknown item type is not applied`() = runTest {
        val cases = listOf(
            ops(0, add(2)),
            ops(0, add(1, seen = 1)),
            ops(0, add(1, clock = SharedLimits.MAX_CLOCK_STEP + 2)),
            ops(0, WireOp(1, 0, 1, OpKind.Add, item.bytes, itemType = UNKNOWN_ITEM_TYPE)),
        )
        for (case in cases) {
            val (phone, partner) = linked()
            partner.summary()
            partner.say(case)
            partner.say(ops(1, add(1)))
            settle()
            assertEquals(emptyList<String?>(), phone.values())
            assertEquals(0L, partner.acks().first().entry.held)
            assertTrue(partner.aborts.isEmpty())
        }
    }

    @Test
    fun `operations before the partner's summary, or of a type never announced, are not applied`() = runTest {
        val (phone, partner) = linked()
        partner.say(ops(0, add(1)))
        settle()
        assertEquals(emptyList<String?>(), phone.values())
        partner.summary()
        partner.say(ops(1, add(1), collection = CollectionId.singleton(UNKNOWN_TYPE)))
        settle()
        assertEquals(0, phone.store.allOps(CollectionId.singleton(UNKNOWN_TYPE).text).size)
        assertEquals(2, partner.acks().size)
    }

    @Test
    fun `a malformed message from the authenticated partner ends the session as a security failure`() = runTest {
        val (_, partner) = linked()
        partner.sayRaw(byteArrayOf(SUMMARY_WITH_BAD_FLAGS, 2, 0, 0, 0))
        settle()
        assertEquals(listOf(true), partner.aborts)
    }

    @Test
    fun `more waiting messages than the window allows are refused`() = runTest {
        // An engine that is not running: nothing drains its inbox.
        val idle = SharedEngine(
            MemorySharedStore(), TestTypes.ALL, SeededRandomSource(1), SchedulerClock(testScheduler), backgroundScope,
        )
        val payload = SharedCodec.encode(SharedMessage.Summary(emptyList(), emptyList(), true))
        repeat(SharedLimits.INBOX) { assertTrue(idle.receive(EPOCH, payload)) }
        assertFalse(idle.receive(EPOCH, payload))
    }

    @Test
    fun `a partner that claims this phone's operations it never wrote stops that collection`() = runTest {
        val phone = Phone("a", rank = 0, test = this, seed = 3)
        SharedList(phone.engine, list, TestTypes.ENTRY, StringCodec).insert("mine", null, null)
        val partner = Partner(phone)
        phone.engine.linkUp(partner)
        partner.summary(SummaryEntry(list, held = OWN_OPS + 1, own = 0))
        settle()
        assertTrue(partner.received.none { it is SharedMessage.Ops })
    }

    @Test
    fun `a session whose rank contradicts the stored one syncs nothing`() = runTest {
        val phone = Phone("a", rank = 0, test = this, seed = 3)
        phone.store.transaction { it.putSetting(SharedSettingKeys.RANK, "1") }
        val partner = Partner(phone, rank = 0)
        phone.engine.linkUp(partner)
        settle()
        assertTrue(partner.received.isEmpty())
    }

    @Test
    fun `a flood is paced, not dropped`() = runTest {
        val (phone, partner) = linked()
        partner.summary()
        partner.say(ops(0, add(1)))
        settle()
        var counter = 2L
        // More operations than the burst allows, within the inbox bound.
        repeat(FLOOD_BATCHES) { batch ->
            val batchOps = List(SharedCodec.MAX_BATCH_OPS) { value(counter + it, "v", clock = counter + it) }
            counter += batchOps.size
            partner.say(SharedMessage.Ops(batch + 1L, list, batchOps))
        }
        runCurrent()
        val early = partner.acks().size
        assertTrue("paced: $early acks at once", early < FLOOD_BATCHES + 1)
        assertTrue(partner.aborts.isEmpty())
        settle()
        assertEquals(FLOOD_BATCHES + 1, partner.acks().size)
        assertEquals(counter - 1, phone.store.row(list.text)?.held)
    }

    private companion object {
        const val EPOCH = 7
        const val UNKNOWN_TYPE = 99
        const val UNKNOWN_ITEM_TYPE = 9
        const val OWN_OPS = 3L
        const val FLOOD_BATCHES = 32
        const val SUMMARY_WITH_BAD_FLAGS: Byte = 1
    }
}
