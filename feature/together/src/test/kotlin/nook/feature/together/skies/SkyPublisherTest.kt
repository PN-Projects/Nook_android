package nook.feature.together.skies

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.log.NoOpLogger
import nook.core.common.result.Outcome
import nook.core.protocol.shared.SharedCodec
import nook.core.protocol.shared.SharedMessage
import nook.core.protocol.skies.SkyCodec
import nook.core.protocol.skies.SkyShare
import nook.core.protocol.skies.SleepWindow
import nook.core.shared.LinkSend
import nook.core.shared.SharedEngine
import nook.core.shared.SharedLink
import nook.core.shared.SharedTypes
import nook.core.storage.db.RestoreKeys
import nook.core.storage.sharing.SharedItem
import nook.core.storage.sharing.SharingRows
import nook.core.storage.sharing.SharingSettings
import nook.core.testing.MemorySharedStore
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import kotlin.time.Duration.Companion.seconds

/**
 * What leaves the phone for Two Skies (CLAUDE.md rule 11, FR-LD-13, ADR-092), checked on the wire between two phones
 * running the real shared engine: nothing while a toggle is off, only the fields that are on, a withdrawal that the
 * partner's phone forgets (view and storage), pause all, and no withdrawal before the choices are read.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SkyPublisherTest {
    private val night = SleepWindow(sleepMinute = 23 * 60, wakeMinute = 7 * 60)

    @Test
    fun `with every toggle off by default nothing is sent at all`() = runTest {
        val (a, b, wire) = pair()
        a.hours.save(night)
        wire.connect()
        settle()
        assertTrue("no sky value crossed the wire", wire.valuesFromA.isEmpty())
        assertTrue(a.store.allOps(SkyCollections.skies.text).isEmpty())
        assertNull(b.view().partner)
    }

    @Test
    fun `sleep hours alone are never sent without the local time`() = runTest {
        val (a, b, wire) = pair()
        a.hours.save(night)
        a.sharing.set(SharedItem.SleepWindow, true)
        wire.connect()
        settle()
        assertTrue(wire.valuesFromA.isEmpty())
        assertNull(b.view().partner)
    }

    @Test
    fun `local time on sends the zone and nothing of the sleep hours while they are off`() = runTest {
        val (a, b, wire) = pair()
        a.hours.save(night)
        a.sharing.set(SharedItem.LocalTime, true)
        wire.connect()
        settle()
        assertEquals(SkyShare(KOLKATA, null), b.view().partner)
        assertTrue(wire.valuesFromA.isNotEmpty())
        wire.valuesFromA.forEach { bytes ->
            val sent = (SkyCodec.decode(bytes) as Outcome.Success).value
            assertNull("no sleep window in the bytes", sent.sleep)
            assertEquals(SkyCodec.FLAG_ZONE, bytes[1].toInt())
        }
    }

    @Test
    fun `both on send both, and turning sleep off withdraws it from the partner's phone`() = runTest {
        val (a, b, wire) = pair()
        a.hours.save(night)
        a.sharing.set(SharedItem.LocalTime, true)
        a.sharing.set(SharedItem.SleepWindow, true)
        wire.connect()
        settle()
        assertEquals(SkyShare(KOLKATA, night), b.view().partner)
        a.sharing.set(SharedItem.SleepWindow, false)
        settle()
        assertEquals(SkyShare(KOLKATA, null), b.view().partner)
        // The partner's phone keeps no copy of the old value, in its items or its operations.
        val old = SkyCodec.encode(SkyShare(KOLKATA, night))!!
        assertTrue(b.store.allItems(SkyCollections.skies.text).none { it.value?.contentEquals(old) == true })
        assertTrue(b.store.allOps(SkyCollections.skies.text).none { it.value?.contentEquals(old) == true })
    }

    @Test
    fun `turning local time off withdraws the zone and the partner forgets it`() = runTest {
        val (a, b, wire) = pair()
        a.sharing.set(SharedItem.LocalTime, true)
        wire.connect()
        settle()
        assertEquals(KOLKATA, b.view().partner?.zone)
        a.sharing.set(SharedItem.LocalTime, false)
        settle()
        assertNull(b.view().partner)
        assertNoTraceOf(b, KOLKATA)
    }

    @Test
    fun `pause all withdraws everything at once and resuming shares the kept choices again`() = runTest {
        val (a, b, wire) = pair()
        a.hours.save(night)
        a.sharing.set(SharedItem.LocalTime, true)
        a.sharing.set(SharedItem.SleepWindow, true)
        wire.connect()
        settle()
        assertEquals(SkyShare(KOLKATA, night), b.view().partner)
        a.sharing.setPaused(true)
        settle()
        assertNull(b.view().partner)
        assertNoTraceOf(b, KOLKATA)
        // Presence and the other items read off too while paused.
        assertTrue(SharedItem.entries.none { a.sharing.shared(it).value })
        val sentWhilePaused = wire.valuesFromA.size
        a.zone = ZoneId.of("Europe/London")
        a.zoneChanges.tryEmit(Unit)
        settle()
        assertEquals("a zone change while paused sends nothing", sentWhilePaused, wire.valuesFromA.size)
        a.sharing.setPaused(false)
        settle()
        assertEquals(SkyShare("Europe/London", night), b.view().partner)
    }

    @Test
    fun `sleep hours turned off during a restore withdraw the share, and it returns after the release`() = runTest {
        val (a, b, wire) = pair()
        a.hours.save(night)
        a.sharing.set(SharedItem.LocalTime, true)
        a.sharing.set(SharedItem.SleepWindow, true)
        wire.connect()
        settle()
        assertEquals(SkyShare(KOLKATA, night), b.view().partner)
        wire.disconnect()
        // A restore holds shared state (ADR-103): the narrower share cannot be written, so the old one is withdrawn
        // rather than left with the partner (security re-review M-1).
        // This phone is the restore's source (its key shares the settings table on a phone).
        a.store.transaction {
            it.putSetting(RestoreKeys.SHARED_HOLD, RestoreKeys.HOLD_SOURCE)
        }
        a.sharing.set(SharedItem.SleepWindow, false)
        settle()
        assertNull(a.view().mine)
        // Released: the publisher decides again and shares what the person chose.
        a.store.transaction { it.deleteSetting(RestoreKeys.SHARED_HOLD) }
        a.engine.holdReleased()
        settle()
        assertEquals(SkyShare(KOLKATA, null), a.view().mine)
        wire.connect()
        settle()
        assertEquals(SkyShare(KOLKATA, null), b.view().partner)
    }

    @Test
    fun `a zone change while sharing is sent once`() = runTest {
        val (a, b, wire) = pair()
        a.sharing.set(SharedItem.LocalTime, true)
        wire.connect()
        settle()
        val before = wire.valuesFromA.size
        a.zone = ZoneId.of("America/New_York")
        a.zoneChanges.tryEmit(Unit)
        a.zoneChanges.tryEmit(Unit)
        settle()
        assertEquals("America/New_York", b.view().partner?.zone)
        assertEquals(before + 1, wire.valuesFromA.size)
    }

    @Test
    fun `nothing is withdrawn while locked or hidden, when every toggle reads off`() = runTest {
        val (a, b, wire) = pair()
        a.sharing.set(SharedItem.LocalTime, true)
        wire.connect()
        settle()
        assertEquals(KOLKATA, b.view().partner?.zone)
        val ops = a.store.allOps(SkyCollections.skies.text).size
        a.visible.value = false
        settle()
        a.unlocked.value = false
        settle()
        a.unlocked.value = true
        settle()
        a.visible.value = true
        settle()
        assertEquals(KOLKATA, b.view().partner?.zone)
        assertEquals("no remove and re-add", ops, a.store.allOps(SkyCollections.skies.text).size)
    }

    @Test
    fun `each phone sees the other's share apart from its own`() = runTest {
        val (a, b, wire) = pair()
        a.sharing.set(SharedItem.LocalTime, true)
        b.sharing.set(SharedItem.LocalTime, true)
        b.sharing.set(SharedItem.SleepWindow, true)
        b.hours.save(SleepWindow(60, 9 * 60))
        wire.connect()
        settle()
        assertEquals(SkyShare(KOLKATA, null), a.view().mine)
        assertEquals(SkyShare(SYDNEY, SleepWindow(60, 9 * 60)), a.view().partner)
        assertEquals(SkyShare(KOLKATA, null), b.view().partner)
    }

    @Test
    fun `consent given to one partner is never carried to the next`() = runTest {
        val (a, b, wire) = pair()
        a.hours.save(night)
        a.sharing.set(SharedItem.LocalTime, true)
        a.sharing.set(SharedItem.SleepWindow, true)
        wire.connect()
        settle()
        assertEquals(SkyShare(KOLKATA, night), b.view().partner)
        wire.disconnect()
        // Remove partner: what PartnerRecords does, the shared tables and the pairing-scoped rows in one transaction.
        a.sharing.resettingPairing {
            a.store.wipe()
            a.rows.delete(SharedItem.PAIRING_SCOPED_KEYS)
        }
        settle()
        assertFalse(a.sharing.shared(SharedItem.LocalTime).value)
        assertFalse(a.sharing.shared(SharedItem.SleepWindow).value)
        // Pair again, with someone else.
        val c = SkyPhone(rank = 1, test = this, seed = 3, zone = ZoneId.of(SYDNEY))
        runCurrent()
        val next = SkyWire(a, c)
        next.connect()
        settle()
        assertTrue("no 0x0401 value left this phone for the new partner", next.valuesFromA.isEmpty())
        assertNull(c.view().partner)
        assertNoTraceOf(c, KOLKATA)
    }

    @Test
    fun `the plan follows the choices`() {
        val zone = ZoneId.of(KOLKATA)
        val known = SleepState.Known(night)
        assertEquals(SkyPublisher.Plan.Publish(null), SkyPublisher.plan(false, true, known, zone))
        assertEquals(SkyPublisher.Plan.Publish(SkyShare(KOLKATA, null)), SkyPublisher.plan(true, false, known, zone))
        assertEquals(SkyPublisher.Plan.Publish(SkyShare(KOLKATA, night)), SkyPublisher.plan(true, true, known, zone))
        assertEquals(SkyPublisher.Plan.Wait, SkyPublisher.plan(true, true, SleepState.Unknown, zone))
        assertEquals(
            SkyPublisher.Plan.Publish(SkyShare(KOLKATA, null)),
            SkyPublisher.plan(true, true, SleepState.Known(null), zone),
        )
    }

    private suspend fun SkyPhone.view() = board.view.first()

    private fun assertNoTraceOf(phone: SkyPhone, zone: String) {
        val bytes = zone.toByteArray(Charsets.US_ASCII)
        fun ByteArray.holds(): Boolean = (0..size - bytes.size).any { start ->
            bytes.indices.all { this[start + it] == bytes[it] }
        }
        assertTrue(phone.store.allItems(SkyCollections.skies.text).none { it.value?.holds() == true })
        assertTrue(phone.store.allOps(SkyCollections.skies.text).none { it.value?.holds() == true })
    }

    private fun TestScope.pair(): Triple<SkyPhone, SkyPhone, SkyWire> {
        val a = SkyPhone(rank = 0, test = this, seed = 1, zone = ZoneId.of(KOLKATA))
        val b = SkyPhone(rank = 1, test = this, seed = 2, zone = ZoneId.of(SYDNEY))
        runCurrent()
        return Triple(a, b, SkyWire(a, b))
    }

    private fun TestScope.settle() {
        advanceTimeBy(60.seconds)
        runCurrent()
    }

    private companion object {
        const val KOLKATA = "Asia/Kolkata"
        const val SYDNEY = "Australia/Sydney"
    }
}

/** One phone: its shared store and engine, its sharing choices, its sleep hours and its publisher. */
class SkyPhone(val rank: Int, test: TestScope, seed: Long, zone: ZoneId) {
    val store = MemorySharedStore()
    val engine = SharedEngine(
        store,
        SharedTypes(listOf(SkyCollections.type)),
        SeededRandomSource(seed),
        SchedulerClock(test.testScheduler),
        test.backgroundScope,
    ).also { it.start() }
    val unlocked = MutableStateFlow(true)
    val visible = MutableStateFlow(true)
    val rows = MemoryRows()
    val sharing = SharingSettings(rows, unlocked, test.backgroundScope)
    val hours = SleepHours(MemorySleepRow(), unlocked, test.backgroundScope)
    val board = SharedSkyBoard(engine)

    @Volatile
    var zone: ZoneId = zone
    val zoneChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 4)

    init {
        SkyPublisher(
            board = board,
            sharing = sharing,
            sleep = hours.state,
            visible = visible,
            zoneNow = { this.zone },
            zoneChanges = zoneChanges,
            scope = test.backgroundScope,
            logger = NoOpLogger(),
        ).start()
    }
}

class MemoryRows : SharingRows {
    private val rows = HashMap<String, String>()

    override suspend fun read(key: String): Outcome<String?> = Outcome.Success(rows[key])

    override suspend fun write(key: String, value: String): Outcome<Unit> {
        rows[key] = value
        return Outcome.Success(Unit)
    }

    fun delete(keys: List<String>) {
        keys.forEach(rows::remove)
    }
}

class MemorySleepRow : SleepRow {
    private var value: String? = null

    override suspend fun read(): Outcome<String?> = Outcome.Success(value)

    override suspend fun write(value: String): Outcome<Unit> {
        this.value = value
        return Outcome.Success(Unit)
    }
}

/**
 * The chat ratchet between two phones as shared sync sees it: ordered and reliable within a session. Records every
 * register value phone A sent, which is everything Two Skies ever transmits.
 */
class SkyWire(private val a: SkyPhone, private val b: SkyPhone) {
    private var epochs = 0
    private var live: Session? = null
    val valuesFromA = mutableListOf<ByteArray>()

    private inner class Session(val epoch: Int) {
        var closed = false
        val ends = listOf(End(this, a, b), End(this, b, a))
    }

    private inner class End(private val session: Session, private val from: SkyPhone, private val to: SkyPhone) :
        SharedLink {
        override val epoch: Int get() = session.epoch
        override val rank: Int get() = from.rank

        override suspend fun send(payload: ByteArray): LinkSend {
            if (session.closed) return LinkSend.Closed
            if (from === a) {
                val message = (SharedCodec.decode(payload) as? Outcome.Success)?.value
                if (message is SharedMessage.Ops) message.ops.mapNotNullTo(valuesFromA) { it.value }
            }
            to.engine.receive(session.epoch, payload)
            return LinkSend.Sent
        }

        override fun abort(security: Boolean) = disconnect()
    }

    fun connect() {
        disconnect()
        val session = Session(++epochs)
        live = session
        a.engine.linkUp(session.ends[0])
        b.engine.linkUp(session.ends[1])
    }

    fun disconnect() {
        val session = live ?: return
        live = null
        session.closed = true
        a.engine.linkDown(session.epoch)
        b.engine.linkDown(session.epoch)
    }
}
