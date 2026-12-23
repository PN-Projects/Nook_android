package nook.core.shared

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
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
import nook.core.storage.db.SharedAuthor
import nook.core.storage.db.SharedCollectionEntity
import nook.core.storage.db.SharedSettingKeys
import nook.core.testing.MemorySharedStore
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

        /** The phone's chat layer asks its sync to start again (a frame that did not open). */
        fun resyncPhone() = phone.engine.resync(EPOCH)

        fun summary(vararg entries: SummaryEntry) = say(
            SharedMessage.Summary(TestTypes.ALL.ids, entries.toList(), true)
        )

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

    private fun row(id: CollectionId, origin: Int, bytes: Long = 0) =
        SharedCollectionEntity(id.text, id.type, 0, 0, 0, 0, 0, 0, 0, origin, bytes, 0)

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
    fun `a gap, an impossible causal context or clock, or an unknown item type is not applied`() = runTest {
        val cases = listOf(
            ops(0, add(2)),
            ops(0, add(1, seen = 1)),
            // More than one ahead of every clock this phone holds: impossible for an honest Lamport clock.
            ops(0, add(1, clock = 3)),
            ops(0, WireOp(1, 0, 1, OpKind.Add, item.bytes, itemType = UNKNOWN_ITEM_TYPE)),
            // Out of counter order within a batch.
            ops(0, add(1), value(3, "x"), value(2, "y")),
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
    fun `a partner clock that does not rise stops the collection, so register writes cannot pile up`() = runTest {
        val (phone, partner) = linked()
        partner.summary()
        partner.say(ops(0, add(1), value(2, "high", clock = 2)))
        partner.say(ops(1, value(3, "lower", clock = 2)))
        settle()
        assertEquals(listOf("high"), phone.values())
        assertEquals(2L, partner.acks().last().entry.held)
    }

    @Test
    fun `an item keeps one write per author and register however many arrive`() = runTest {
        val (phone, partner) = linked()
        partner.summary()
        partner.say(ops(0, add(1)))
        var counter = 2L
        repeat(4) { batch ->
            val writes = List(SharedCodec.MAX_BATCH_OPS) { value(counter + it, "v${counter + it}") }
            counter += writes.size
            partner.say(SharedMessage.Ops(batch + 1L, list, writes))
        }
        settle()
        assertEquals(listOf("v${counter - 1}"), phone.values())
        assertEquals(2, phone.store.allOps(list.text).size) // The Add and the newest write.
        assertEquals(2, phone.store.visible(list.text).single().ops)
    }

    @Test
    fun `operations before the partner's summary are ignored, a type never announced ends sync`() = runTest {
        val (phone, partner) = linked()
        partner.say(ops(0, add(1)))
        settle()
        assertEquals(emptyList<String?>(), phone.values())
        assertTrue(partner.acks().isEmpty())
        partner.summary()
        repeat(3) { partner.say(ops(it + 1L, add(1), collection = collection(UNKNOWN_TYPE, it))) }
        partner.say(ops(9, add(1)))
        settle()
        assertEquals(0, phone.store.allOps(CollectionId.singleton(UNKNOWN_TYPE).text).size)
        assertNull(phone.store.row(collection(UNKNOWN_TYPE, 0).text))
        assertTrue(partner.acks().isEmpty())
        assertEquals(emptyList<String?>(), phone.values())
    }

    @Test
    fun `a summary after a complete one restarts sync on this phone too`() = runTest {
        val (phone, partner) = linked()
        partner.summary()
        partner.say(ops(0, add(1)))
        settle()
        partner.summary(SummaryEntry(list, held = 0, own = 1))
        partner.say(ops(1, add(1), value(2, "after restart")))
        settle()
        val summaries = partner.received.filterIsInstance<SharedMessage.Summary>()
        assertEquals(listOf(false, true), summaries.map { it.answer })
        assertEquals(listOf("after restart"), phone.values())
        assertTrue(partner.aborts.isEmpty())
    }

    @Test
    fun `an answer restarts sync silently, so crossing restarts end after one exchange`() = runTest {
        val (phone, partner) = linked()
        partner.summary()
        settle()
        partner.say(SharedMessage.Summary(TestTypes.ALL.ids, emptyList(), last = true, answer = true))
        partner.say(ops(0, add(1), value(2, "after answer")))
        settle()
        assertEquals(1, partner.received.count { it is SharedMessage.Summary })
        assertEquals(listOf("after answer"), phone.values())
    }

    @Test
    fun `a burst of resync requests restarts sync once`() = runTest {
        // Security review, second round, L1 and M2: coalesced as they arrive, and paid for.
        val (_, partner) = linked()
        partner.summary()
        settle()
        repeat(RESYNC_BURST) { partner.resyncPhone() }
        settle()
        assertEquals(2, partner.received.count { it is SharedMessage.Summary })
    }

    @Test
    fun `a halted run stays halted for the session, whatever the chat layer asks`() = runTest {
        // Security review, second round, M1: fail closed means a resync never revives a halted run.
        val (phone, partner) = linked()
        partner.summary()
        partner.say(ops(0, add(1), collection = collection(UNKNOWN_TYPE, 0)))
        settle()
        val summaries = partner.received.count { it is SharedMessage.Summary }
        repeat(MAX_RESYNCS) {
            phone.engine.resync(EPOCH)
            settle()
        }
        partner.summary()
        partner.say(ops(1, add(1), value(2, "after halt")))
        settle()
        assertEquals(summaries, partner.received.count { it is SharedMessage.Summary })
        assertTrue(phone.values().isEmpty())
    }

    @Test
    fun `a lock that outlasts many restarts never ends sync for the session`() = runTest {
        // Protocol review H1: restarts while storage is locked do not count towards the bound.
        val (phone, partner) = linked()
        partner.summary()
        settle()
        phone.store.locked = true
        repeat(SharedLimits.MAX_RESTARTS * 2) {
            phone.engine.resync(EPOCH)
            settle()
        }
        phone.store.locked = false
        settle()
        settle()
        partner.summary()
        settle()
        SharedList(phone.engine, list, TestTypes.ENTRY, StringCodec).insert("after unlock", null, null)
        settle()
        assertTrue(partner.received.any { it is SharedMessage.Ops })
    }

    @Test
    fun `a summary in several parts draws one answer, and a summary started again replaces the partial one`() =
        runTest {
            val (phone, partner) = linked()
            val entries = List(SharedCodec.MAX_SUMMARY_ENTRIES) { SummaryEntry(collection(TestTypes.SET, it), 0, 0) }
            // A summary that breaks off after its first part, then starts again (protocol review M3).
            partner.say(SharedMessage.Summary(TestTypes.ALL.ids, entries, last = false))
            partner.say(SharedMessage.Summary(TestTypes.ALL.ids, entries, last = false))
            partner.say(SharedMessage.Summary(TestTypes.ALL.ids, emptyList(), last = true, first = false))
            partner.say(ops(0, add(1), value(2, "accepted")))
            settle()
            assertEquals(listOf("accepted"), phone.values())
            assertTrue(partner.aborts.isEmpty())
            // The partner restarts with a two-part plain summary: exactly one answer (protocol review L4).
            partner.say(SharedMessage.Summary(TestTypes.ALL.ids, entries, last = false))
            partner.say(SharedMessage.Summary(TestTypes.ALL.ids, emptyList(), last = true, first = false))
            // A stray part with no first part in this run changes nothing.
            partner.say(SharedMessage.Summary(TestTypes.ALL.ids, emptyList(), last = true, first = false))
            settle()
            val summaries = partner.received.filterIsInstance<SharedMessage.Summary>()
            assertEquals(listOf(false, true), summaries.map { it.answer })
        }

    @Test
    fun `restarts a partner causes are paid from its token bucket, which a restart never refills`() = runTest {
        // Protocol review H2.
        val (_, partner) = linked()
        partner.summary()
        settle()
        repeat(FLOOD) { partner.summary() }
        advanceTimeBy(FLOOD_WINDOW_MILLIS)
        runCurrent()
        val answers = partner.received.count { it is SharedMessage.Summary } - 1
        val affordable = (SharedLimits.OPS_BURST + SharedLimits.OPS_PER_SECOND * FLOOD_WINDOW_MILLIS / 1000) /
            SharedLimits.RESTART_COST
        assertTrue("answers $answers", answers in 1..affordable)
        settle()
        assertEquals(FLOOD, partner.received.count { it is SharedMessage.Summary } - 1)
    }

    @Test
    fun `a partner that stays silent is asked again ever more rarely, and never given up on`() = runTest {
        val phone = Phone("a", rank = 0, test = this, seed = 3)
        val partner = Partner(phone)
        phone.engine.linkUp(partner)
        // Two hours of silence: asked again after 1, 2, 4, 8 and then every 16 minutes, never given up on.
        repeat(SILENT_MINUTES) { settle() }
        val sent = partner.received.count { it is SharedMessage.Summary }
        assertTrue("summaries $sent", sent in SILENT_MIN_SUMMARIES..SILENT_MAX_SUMMARIES)
        partner.summary()
        SharedList(phone.engine, list, TestTypes.ENTRY, StringCodec).insert("at last", null, null)
        settle()
        assertTrue(partner.received.any { it is SharedMessage.Ops })
    }

    @Test
    fun `only acknowledgments of batches in flight open the window, once each`() = runTest {
        val phone = Phone("a", rank = 0, test = this, seed = 3)
        val writer = SharedList(phone.engine, list, TestTypes.ENTRY, StringCodec)
        repeat(SharedCodec.MAX_BATCH_OPS * 3) { writer.insert("i$it", null, null) } // Three operations each.
        val partner = Partner(phone)
        phone.engine.linkUp(partner)
        partner.summary()
        settle()
        val sent = partner.received.filterIsInstance<SharedMessage.Ops>()
        assertEquals(SharedLimits.WINDOW, sent.size)
        val entry = SummaryEntry(list, held = sent.first().ops.last().counter, own = 0)
        partner.say(SharedMessage.Ack(UNKNOWN_BATCH, entry))
        partner.say(SharedMessage.Ack(sent.first().batch, entry))
        partner.say(SharedMessage.Ack(sent.first().batch, entry))
        settle()
        assertEquals(SharedLimits.WINDOW + 1, partner.received.count { it is SharedMessage.Ops })
    }

    @Test
    fun `a sync whose acknowledgments stop restarts from fresh summaries`() = runTest {
        val phone = Phone("a", rank = 0, test = this, seed = 3)
        SharedList(phone.engine, list, TestTypes.ENTRY, StringCodec).insert("mine", null, null)
        val partner = Partner(phone)
        phone.engine.linkUp(partner)
        partner.summary()
        settle()
        assertEquals(1, partner.received.count { it is SharedMessage.Summary })
        settle()
        assertEquals(2, partner.received.count { it is SharedMessage.Summary })
    }

    @Test
    fun `a pairing reset under a live session keeps the old partner's operations out`() = runTest {
        val (phone, partner) = linked()
        partner.summary()
        phone.store.wipe()
        partner.say(ops(0, add(1), value(2, "old partner")))
        settle()
        assertTrue(phone.store.allItems(list.text).isEmpty())
        assertNull(phone.store.row(list.text))
        assertNull(phone.store.setting(SharedSettingKeys.RANK))
    }

    @Test
    fun `the storage budget and the partner's collection quota hold`() = runTest {
        val (phone, partner) = linked()
        val big = collection(TestTypes.LIST, 200)
        phone.store.seed(row(big, SharedAuthor.MINE, bytes = SharedLimits.MAX_TOTAL_BYTES - SMALLER_THAN_AN_OP))
        partner.summary()
        partner.say(ops(0, add(1), value(2, "x".repeat(SharedCodec.MAX_VALUE))))
        settle()
        assertTrue(phone.values().isEmpty())
        assertEquals(0L, partner.acks().single().entry.held)

        repeat(SharedLimits.MAX_PARTNER_COLLECTIONS) {
            val id = collection(TestTypes.SET, it)
            phone.store.seed(row(id, SharedAuthor.PARTNER))
        }
        val extra = collection(TestTypes.REGISTER, 1)
        partner.say(ops(1, add(1), collection = extra))
        settle()
        assertNull(phone.store.row(extra.text))
    }

    @Test
    fun `a malformed message from the authenticated partner ends the session as a security failure`() = runTest {
        val (_, partner) = linked()
        partner.sayRaw(byteArrayOf(SUMMARY, BAD_FLAGS, 0, 0, 0))
        settle()
        assertEquals(listOf(true), partner.aborts)
    }

    @Test
    fun `more waiting messages than the window allows are refused`() = runTest {
        // An engine that is not running: nothing drains its inbox.
        val idle = SharedEngine(
            MemorySharedStore(),
            TestTypes.ALL,
            SeededRandomSource(1),
            SchedulerClock(testScheduler),
            backgroundScope,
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
        const val FLOOD = 30
        const val MAX_RESYNCS = 5
        const val RESYNC_BURST = 100
        const val SILENT_MINUTES = 120
        const val SILENT_MIN_SUMMARIES = 8
        const val SILENT_MAX_SUMMARIES = 13
        const val FLOOD_WINDOW_MILLIS = 5_000L
        const val UNKNOWN_TYPE = 99
        const val UNKNOWN_ITEM_TYPE = 9
        const val OWN_OPS = 3L
        const val FLOOD_BATCHES = 32
        const val SUMMARY: Byte = 1
        const val BAD_FLAGS: Byte = 8
        const val UNKNOWN_BATCH = 999L
        const val SMALLER_THAN_AN_OP = 50L
    }
}
