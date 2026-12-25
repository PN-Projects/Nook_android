package nook.core.history

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.history.CollectionRecord
import nook.core.protocol.history.RestoreMessage
import nook.core.protocol.history.RestoreScope
import nook.core.protocol.shared.CollectionId
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.shared.LinkSend
import nook.core.shared.PersonalRegister
import nook.core.shared.SharedEngine
import nook.core.shared.SharedLink
import nook.core.shared.ValueCodec
import nook.core.storage.db.Direction
import nook.core.storage.db.MessageEntity
import nook.core.storage.db.MessageKind
import nook.core.storage.db.MessageState
import nook.core.storage.db.RestoreKeys
import nook.core.storage.db.SharedSettingKeys
import nook.core.storage.db.SystemLines
import nook.core.testing.FakeClock
import nook.core.testing.MemorySharedStore
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Restore of shared collections, scope and security delay (HISTORY_AND_RESTORE.md section 3 steps 5 to 7, ADR-103):
 * collections follow the messages in acknowledged pages; the shared hold ends on both phones only after the Done
 * handshake of a completed collection phase; Cancel, an older partner or a scope without collections keep it.
 */
@OptIn(ExperimentalCoroutinesApi::class) // advanceTimeBy, runCurrent
@Suppress("LargeClass") // One two-phone restore fixture (restore, seed, SharedSide) serves every scenario.
class RestoreCollectionsTest {
    private val now = FakeClock.DEFAULT_START_MILLIS
    private val ids = Ids()
    private val letters = CollectionId.singleton(LETTERS)
    private val lists = List(LISTS) {
        CollectionId(LIST, ByteArray(CollectionId.INSTANCE_SIZE) { b -> if (b == 0) it.toByte() else 0 })
    }

    private class Pair(val source: RestorePhone, val requester: RestorePhone, val wire: RestoreWire)

    private fun TestScope.settle(rounds: Int = 6) = repeat(rounds) {
        advanceTimeBy(SETTLE_MILLIS)
        runCurrent()
    }

    /** A restore between phones whose builds both announce restored collections, or not ([shared] false). */
    private suspend fun TestScope.restore(shared: Boolean = true, seedState: Boolean = true): Pair {
        val source = RestorePhone("s", this, 1)
        val requester = RestorePhone("r", this, 2)
        source.dao.partner = "new"
        requester.dao.partner = "src"
        source.dao.settings[RestoreKeys.SOURCE] = "new"
        requester.dao.settings[RestoreKeys.REQUESTER] = "src"
        if (seedState) seed(source)
        // On a phone the restore's keys share the settings table with the shared tables.
        source.shared.transaction { it.putSetting(RestoreKeys.SHARED_HOLD, RestoreKeys.HOLD_SOURCE) }
        requester.shared.transaction {
            it.putSetting(RestoreKeys.SHARED_HOLD, RestoreKeys.HOLD_REQUESTER)
            it.putSetting(RestoreKeys.REQUESTER, "src")
        }
        val wire = RestoreWire(source, requester)
        wire.features = ProtocolFeatures.RESTORE or (if (shared) ProtocolFeatures.RESTORE_SHARED else 0L)
        return Pair(source, requester, wire)
    }

    /**
     * The source's history before the restore: text messages, and collections both partners wrote over shared sync
     * (the old phone had rank 0, the source rank 1), including a sealed letter each way.
     */
    private suspend fun TestScope.seed(source: RestorePhone) {
        repeat(MESSAGES) { i ->
            source.dao.put(text(if (i % 2 == 0) Direction.Incoming else Direction.Outgoing, now - 1_000_000L * (i + 1)))
        }
        val old = SharedSide(this, MemorySharedStore(), 0, seed = 7)
        val mine = SharedSide(this, source.shared, 1, seed = 8)
        val random = Random(3)
        for ((index, list) in lists.withIndex()) {
            repeat(1 + random.nextInt(ITEMS)) { item ->
                val writer = if ((index + item) % 2 == 0) old else mine
                val id = writer.engine.newItemId()
                writer.engine.change(list) {
                    add(id, 1)
                    setValue(id, "item $index.$item".toByteArray())
                }
            }
        }
        for (writer in listOf(old, mine)) {
            val id = writer.engine.newItemId()
            writer.engine.change(letters) {
                add(id, 1)
                setValue(id, "letter from ${writer.rank}".toByteArray())
            }
        }
        val epoch = SharedSide.sync(old, mine)
        settle()
        SharedSide.down(epoch, old, mine)
        // The source's own sealed-letter ledger is this phone's and never travels (ADR-089 item 5).
        source.shared.transaction { it.putSetting(SharedSettingKeys.SEALED_RECORDS, "source-ledger") }
    }

    @Test
    fun `collections follow the messages, mirrored, and the hold ends on both phones only after Done`() = runTest {
        val phones = restore()
        var heldAtSharedDone: Boolean? = null
        phones.wire.after = { _, message ->
            // The first SharedDone; the round after the lost answer sends one again, when both have released.
            if (message is RestoreMessage.SharedDone && heldAtSharedDone == null) {
                heldAtSharedDone = phones.source.shared.setting(RestoreKeys.SHARED_HOLD) != null &&
                    phones.requester.shared.setting(RestoreKeys.SHARED_HOLD) != null
            }
        }
        // The requester's answer to Done is lost once: at that moment the requester has released, the source not.
        var heldWhenLost: kotlin.Pair<String?, String?>? = null
        phones.wire.lose = { from, message ->
            (from == "r" && message is RestoreMessage.Done && heldWhenLost == null).also {
                if (it) {
                    heldWhenLost = phones.source.shared.setting(RestoreKeys.SHARED_HOLD) to
                        phones.requester.shared.setting(RestoreKeys.SHARED_HOLD)
                }
            }
        }
        phones.wire.connect()
        settle()
        assertEquals("held until SharedDone", true, heldAtSharedDone)
        assertEquals(RestoreKeys.HOLD_SOURCE to null, heldWhenLost)
        // The source's Ack watch started another round, and the answer to its Done ended the hold there too.
        assertNull(phones.requester.shared.setting(RestoreKeys.SHARED_HOLD))
        assertNull(phones.source.shared.setting(RestoreKeys.SHARED_HOLD))
        assertEquals(1, phones.source.releases)
        assertEquals(1, phones.requester.releases)
        // Order: scope, the messages, then the collections, then SharedDone and Done.
        val sent = phones.wire.trace.filter { it.startsWith("s:") }
        val kinds = sent.map { it.removePrefix("s:").takeWhile(Char::isLetter) }
        assertEquals(
            listOf("Scope", "Plan", "Page", "SharedPlan", "SharedPage", "SharedDone", "Done"),
            kinds.distinct()
        )
        // The new phone shows exactly what the source shows, with the writers turned round.
        for (c in lists + letters) assertEquals(visible(phones.source.shared, c), visible(phones.requester.shared, c))
        val sourceLetters = SharedSide(this, phones.source.shared, 0, seed = 9).engine.items(letters).first()
        val newLetters = SharedSide(this, phones.requester.shared, 1, seed = 10).engine.items(letters).first()
        assertEquals(sourceLetters.map { !it.valueByPartner }, newLetters.map { it.valueByPartner })
        assertEquals(sourceLetters.map { it.value?.toList() }, newLetters.map { it.value?.toList() })
        assertNull(phones.requester.shared.setting(SharedSettingKeys.SEALED_RECORDS))
        // Tie-break ranks are opposite and kept; both session ranks differ from them here, so both flip.
        assertEquals("1", phones.source.shared.setting(SharedSettingKeys.RANK))
        assertEquals("0", phones.requester.shared.setting(SharedSettingKeys.RANK))
        assertEquals("1", phones.source.shared.setting(SharedSettingKeys.RANK_FLIP))
        assertEquals("1", phones.requester.shared.setting(SharedSettingKeys.RANK_FLIP))
        assertEquals(listOf(SystemLines.RESTORE_DONE), phones.requester.lines())
        assertTrue(phones.wire.aborts.isEmpty())
    }

    @Test
    fun `after the release both phones sync live and converge`() = runTest {
        val phones = restore()
        phones.wire.connect()
        settle()
        assertNull(phones.source.shared.setting(RestoreKeys.SHARED_HOLD))
        phones.requester.shared.transaction { it.deleteSetting(RestoreKeys.REQUESTER) }
        val source = SharedSide(this, phones.source.shared, 0, seed = 11)
        val requester = SharedSide(this, phones.requester.shared, 1, seed = 12)
        repeat(3) { i ->
            for (side in listOf(source, requester)) {
                val id = side.engine.newItemId()
                side.engine.change(lists[i]) {
                    add(id, 1)
                    setValue(id, "after ${side.rank}.$i".toByteArray())
                }
            }
        }
        SharedSide.sync(source, requester)
        settle()
        for (c in lists + letters) assertEquals(visible(phones.source.shared, c), visible(phones.requester.shared, c))
        assertTrue(source.stopped.isEmpty() && requester.stopped.isEmpty())
        assertTrue(visible(phones.requester.shared, lists[0]).any { it.contains("after 0.0") })
    }

    @Test
    fun `Cancel in the collection phase keeps the hold on both phones and what was imported`() = runTest {
        val phones = restore()
        var cancelled = false
        phones.wire.after = { from, message ->
            if (from == "s" && message is RestoreMessage.SharedPage && !cancelled) {
                cancelled = true
                phones.requester.engine.cancel()
            }
        }
        phones.wire.connect()
        settle()
        assertTrue(cancelled)
        for (phone in listOf(phones.source, phones.requester)) {
            assertNotNull(phone.shared.setting(RestoreKeys.SHARED_HOLD))
            assertEquals(listOf(SystemLines.RESTORE_CANCELLED), phone.lines().filter { it != SystemLines.RESTORE_DONE })
            assertEquals(0, phone.releases)
        }
        assertNull(phones.source.dao.settings[RestoreKeys.SOURCE_SHARED_CURSOR])
        assertTrue(lists.any { visible(phones.requester.shared, it).isNotEmpty() })
    }

    @Test
    fun `randomized interruption and resume of the collection phase converges`() {
        repeat(SEEDS) { seed ->
            runTest {
                val random = Random(seed)
                val phones = restore()
                phones.wire.after = { _, message ->
                    if (message !is RestoreMessage.Done && random.nextInt(5) == 0) phones.wire.disconnect()
                }
                var sessions = 0
                while (phones.source.dao.settings[RestoreKeys.SOURCE] != null && sessions < MAX_SESSIONS) {
                    sessions++
                    phones.wire.connect()
                    settle(rounds = 2)
                    phones.wire.disconnect()
                    if (random.nextInt(4) == 0) phones.source.restart()
                    if (random.nextInt(4) == 0) phones.requester.restart()
                }
                phones.wire.after = { _, _ -> }
                phones.wire.connect()
                settle()
                assertNull("seed $seed ended", phones.source.dao.settings[RestoreKeys.SOURCE])
                for (c in lists + letters) {
                    assertEquals("seed $seed", visible(phones.source.shared, c), visible(phones.requester.shared, c))
                }
                assertNull("seed $seed released", phones.requester.shared.setting(RestoreKeys.SHARED_HOLD))
                assertNull("seed $seed released", phones.source.shared.setting(RestoreKeys.SHARED_HOLD))
            }
        }
    }

    @Test
    fun `an older partner never receives the new kinds, and both keep the hold`() = runTest {
        val phones = restore(shared = false)
        phones.wire.connect()
        settle()
        assertTrue(phones.wire.trace.none { it.contains("Shared") || it.contains("Scope") })
        assertNull(phones.source.dao.settings[RestoreKeys.SOURCE])
        assertEquals(listOf(SystemLines.RESTORE_DONE), phones.requester.lines())
        assertEquals(RestoreKeys.HOLD_SOURCE, phones.source.shared.setting(RestoreKeys.SHARED_HOLD))
        assertEquals(RestoreKeys.HOLD_REQUESTER, phones.requester.shared.setting(RestoreKeys.SHARED_HOLD))
        assertTrue(lists.all { visible(phones.requester.shared, it).isEmpty() })
    }

    @Test
    fun `a scope keeps to its dates and kinds across a process death, and the requester is told`() = runTest {
        val phones = restore()
        val from = now - 1_000_000L * 30
        val to = now - 1_000_000L * 10
        val scope = RestoreScope(media = false, stickers = false, collections = false, from = from, to = to)
        phones.source.engine.chooseScope(scope)
        settle(rounds = 1)
        // Cut after the requester acknowledged the first page: the scope is fixed from then on.
        phones.wire.after = { sender, message ->
            if (sender == "r" && message is RestoreMessage.Ack) phones.wire.disconnect()
        }
        phones.wire.connect()
        settle(rounds = 1)
        val told = phones.requester.dao.settings[RestoreKeys.REQUESTER_SCOPE]
        assertNotNull(phones.source.dao.settings[RestoreKeys.SOURCE_CURSOR])
        phones.source.restart()
        phones.source.engine.chooseScope(RestoreScope.EVERYTHING)
        settle(rounds = 1)
        assertEquals(RestoreScopes.encode(scope), phones.source.dao.settings[RestoreKeys.SOURCE_SCOPE])
        phones.wire.after = { _, _ -> }
        phones.wire.connect()
        settle()
        assertEquals(RestoreScopes.encode(scope), told)
        assertNull(phones.source.dao.settings[RestoreKeys.SOURCE])
        val got = phones.requester.dao.messages.values.filter { it.kind != MessageKind.System }
        assertTrue(got.all { it.createdAt in from..to })
        assertEquals(phones.source.dao.messages.values.count { it.createdAt in from..to }, got.size)
        assertEquals(IN_RANGE, got.size)
        // Collections were not given: no collection phase, and the hold stays on both phones.
        assertTrue(phones.wire.trace.none { it.contains("SharedPage") })
        assertEquals(RestoreKeys.HOLD_REQUESTER, phones.requester.shared.setting(RestoreKeys.SHARED_HOLD))
        assertEquals(RestoreKeys.HOLD_SOURCE, phones.source.shared.setting(RestoreKeys.SHARED_HOLD))
        assertEquals(0, phones.source.releases + phones.requester.releases)
    }

    @Test
    fun `the security delay is a stored deadline that survives a restart, and Cancel works while it runs`() = runTest {
        val phones = restore()
        phones.source.dao.settings[RestoreKeys.DELAY] = RestoreDelay.OneHour.name
        phones.source.dao.settings[RestoreKeys.SOURCE_SWAPPED_AT] = phones.source.clock.nowEpochMillis().toString()
        val startsAt = phones.source.clock.nowEpochMillis() + RestoreDelay.OneHour.millis
        phones.wire.connect()
        settle()
        assertTrue(phones.wire.trace.none { it.startsWith("s:") })
        assertEquals(startsAt.toString(), phones.source.dao.settings[RestoreKeys.SOURCE_START_AT])
        assertEquals(RestoreStatus.Waiting(startsAt), phones.source.engine.status.value)
        // A process death, and a changed setting, move nothing: the stored deadline counts.
        phones.wire.disconnect()
        phones.source.restart()
        phones.source.dao.settings[RestoreKeys.DELAY] = RestoreDelay.None.name
        phones.wire.connect()
        settle()
        assertTrue(phones.wire.trace.none { it.startsWith("s:") })
        advanceTimeBy(RestoreDelay.OneHour.millis)
        settle()
        assertTrue(phones.wire.trace.contains("s:Plan"))
        assertNull(phones.source.dao.settings[RestoreKeys.SOURCE])

        val second = restore()
        second.source.dao.settings[RestoreKeys.DELAY] = RestoreDelay.OneDay.name
        second.wire.connect()
        settle()
        second.source.engine.cancel()
        settle()
        assertTrue(second.wire.trace.contains("s:Cancel"))
        assertTrue(second.wire.trace.none { it == "s:Plan" })
        assertNull(second.source.dao.settings[RestoreKeys.SOURCE])
        assertNull(second.requester.dao.settings[RestoreKeys.REQUESTER])
        assertEquals(RestoreKeys.HOLD_SOURCE, second.source.shared.setting(RestoreKeys.SHARED_HOLD))
        assertEquals(RestoreStatus.None, second.source.engine.status.value)
        // The Settings choice is kept, outside the pairing scope, and published. A shorter one (a day to four hours)
        // waits for the day to pass first, across a process death (security review M4).
        second.source.engine.chooseDelay(RestoreDelay.FourHours)
        settle(rounds = 1)
        assertEquals(RestoreDelay.OneDay.name, second.source.dao.settings[RestoreKeys.DELAY])
        assertEquals(RestoreDelay.OneDay, second.source.engine.delay.value)
        assertEquals(RestoreDelay.FourHours, second.source.engine.delayChange.value?.to)
        second.source.restart()
        settle(rounds = 1)
        second.source.engine.refresh()
        settle(rounds = 1)
        assertEquals(RestoreDelay.OneDay, second.source.engine.delay.value)
        advanceTimeBy(RestoreDelay.OneDay.millis)
        second.source.engine.refresh()
        settle(rounds = 1)
        assertEquals(RestoreDelay.FourHours.name, second.source.dao.settings[RestoreKeys.DELAY])
        assertEquals(RestoreDelay.FourHours, second.source.engine.delay.value)
        assertNull(second.source.engine.delayChange.value)
        // A longer one counts at once.
        second.source.engine.chooseDelay(RestoreDelay.OneDay)
        settle(rounds = 1)
        assertEquals(RestoreDelay.OneDay, second.source.engine.delay.value)
    }

    @Test
    fun `a scope cannot change once the round sent anything, even before the first Ack`() = runTest {
        val phones = restore()
        var asked = false
        val told = mutableListOf<RestoreScope>()
        var openWhenTold: Boolean? = null
        phones.wire.after = { from, message ->
            if (message is RestoreMessage.Scope) told += message.scope
            // Fixed before the round's first message, and the banner says so at once (security re-review L-4).
            if (message is RestoreMessage.Scope && openWhenTold == null) {
                openWhenTold = (phones.source.engine.status.value as? RestoreStatus.Giving)?.scopeOpen
            }
            // The first page went and nothing was acknowledged: the person narrows the scope, then the link drops.
            if (from == "s" && message is RestoreMessage.Page && !asked) {
                asked = true
                phones.source.engine.chooseScope(RestoreScope.CHAT_ONLY)
                phones.wire.disconnect()
            }
        }
        phones.wire.connect()
        settle(rounds = 1)
        assertTrue(asked)
        assertNull(phones.source.dao.settings[RestoreKeys.SOURCE_CURSOR])
        // Refused: what was sent under stays what goes, and the banner says so and offers no change.
        assertNull(phones.source.dao.settings[RestoreKeys.SOURCE_SCOPE])
        assertEquals("1", phones.source.dao.settings[RestoreKeys.SOURCE_SCOPE_LOCKED])
        val giving = phones.source.engine.status.value as RestoreStatus.Giving
        assertEquals(RestoreScope.EVERYTHING, giving.scope)
        assertEquals(false, giving.scopeOpen)
        assertEquals(false, openWhenTold)
        // The refused choice is not dropped in silence: the banner says it was not applied.
        assertTrue(giving.scopeRefused)
        phones.wire.connect()
        settle()
        assertNull(phones.source.dao.settings[RestoreKeys.SOURCE])
        assertTrue(told.isNotEmpty() && told.all { it == RestoreScope.EVERYTHING })
        assertTrue(phones.wire.trace.any { it.startsWith("s:SharedPage") })
    }

    @Test
    fun `a scope chosen while the delay runs is what the round gives`() = runTest {
        val phones = restore()
        phones.source.dao.settings[RestoreKeys.DELAY] = RestoreDelay.OneHour.name
        phones.wire.connect()
        settle()
        assertTrue(phones.source.engine.status.value is RestoreStatus.Waiting)
        phones.source.engine.chooseScope(RestoreScope.CHAT_ONLY)
        settle(rounds = 1)
        assertEquals(RestoreScope.CHAT_ONLY, (phones.source.engine.status.value as RestoreStatus.Waiting).scope)
        var told: RestoreScope? = null
        phones.wire.after = { _, message -> if (message is RestoreMessage.Scope) told = message.scope }
        advanceTimeBy(RestoreDelay.OneHour.millis)
        settle()
        assertEquals(RestoreScope.CHAT_ONLY, told)
        assertNull(phones.source.dao.settings[RestoreKeys.SOURCE])
        assertTrue(phones.wire.trace.none { it.startsWith("s:Shared") })
        assertEquals(RestoreKeys.HOLD_REQUESTER, phones.requester.shared.setting(RestoreKeys.SHARED_HOLD))
    }

    @Test
    fun `a stored scope that does not read gives the chat only, never everything`() = runTest {
        val phones = restore()
        phones.source.dao.settings[RestoreKeys.SOURCE_SCOPE] = "1,1,1,not-a-time,"
        var told: RestoreScope? = null
        phones.wire.after = { _, message -> if (message is RestoreMessage.Scope) told = message.scope }
        phones.wire.connect()
        settle()
        assertEquals(RestoreScopes.NARROWEST, told)
        assertTrue(phones.wire.trace.none { it.startsWith("s:Shared") })
        assertEquals(RestoreKeys.HOLD_SOURCE, phones.source.shared.setting(RestoreKeys.SHARED_HOLD))
    }

    @Test
    fun `Cancel pressed while storage is locked holds everything back until the unlock ends the restore`() = runTest {
        val phones = restore()
        phones.source.dao.settings[RestoreKeys.DELAY] = RestoreDelay.OneHour.name
        phones.wire.connect()
        settle()
        assertTrue(phones.source.engine.status.value is RestoreStatus.Waiting)
        // Nook locks; the notice's Cancel is pressed; the engine cannot write, so it keeps the request.
        phones.source.store.locked = true
        phones.source.engine.cancel()
        settle()
        assertTrue(phones.source.engine.cancelPending.value)
        assertEquals("new", phones.source.dao.settings[RestoreKeys.SOURCE])
        // A process death keeps the request too, and the deadline passes while still locked.
        phones.wire.disconnect()
        phones.source.restart()
        assertTrue(phones.source.engine.cancelPending.value)
        phones.wire.connect()
        advanceTimeBy(RestoreDelay.OneHour.millis * 2)
        settle()
        assertTrue(phones.wire.trace.none { it.startsWith("s:") })
        // Unlocked after the deadline: the restore ends first, and nothing of it goes.
        phones.source.store.locked = false
        phones.source.engine.refresh()
        settle()
        assertEquals(listOf("s:Cancel"), phones.wire.trace.filter { it.startsWith("s:") })
        assertNull(phones.source.dao.settings[RestoreKeys.SOURCE])
        assertNull(phones.requester.dao.settings[RestoreKeys.REQUESTER])
        assertEquals(false, phones.source.engine.cancelPending.value)
        assertEquals(false, phones.source.cancelRequest.requested())
        assertEquals(RestoreStatus.None, phones.source.engine.status.value)
    }

    @Test
    fun `the delay counts real time, so a clock moved forward or a delay lowered just before shortens nothing`() =
        runTest {
            val phones = restore()
            phones.source.dao.settings[RestoreKeys.DELAY] = RestoreDelay.OneDay.name
            // Lowered just before the restore: it counts only after a day, so this restore still waits a day.
            phones.source.engine.chooseDelay(RestoreDelay.None)
            settle(rounds = 1)
            assertEquals(RestoreDelay.OneDay, phones.source.engine.delay.value)
            assertEquals(RestoreDelay.None, phones.source.engine.delayChange.value?.to)
            phones.wire.connect()
            settle()
            assertTrue(phones.source.engine.status.value is RestoreStatus.Waiting)
            // The wall clock is moved two days forward: nothing goes, and the start shown moves with it.
            phones.source.clock.wallShift = 2 * RestoreDelay.OneDay.millis
            phones.source.engine.refresh()
            settle()
            assertTrue(phones.source.engine.status.value is RestoreStatus.Waiting)
            assertTrue(phones.wire.trace.none { it.startsWith("s:") })
            // A reboot loses the time since the last look, never adds any.
            phones.source.clock.reboot()
            phones.source.engine.refresh()
            settle()
            assertTrue(phones.wire.trace.none { it.startsWith("s:") })
            // A day of real time later the restore starts, and the lowered delay counts from now on.
            advanceTimeBy(RestoreDelay.OneDay.millis)
            settle()
            assertTrue(phones.wire.trace.contains("s:Plan"))
            phones.source.engine.refresh()
            settle(rounds = 1)
            assertEquals(RestoreDelay.None, phones.source.engine.delay.value)
            assertNull(phones.source.engine.delayChange.value)
        }

    @Test
    fun `a lost SharedDone comes again before Done`() = runTest {
        val phones = restore()
        var lost = false
        phones.wire.lose = { _, message ->
            (message is RestoreMessage.SharedDone && !lost).also { if (it) lost = true }
        }
        phones.wire.connect()
        settle(rounds = 8)
        assertTrue(lost)
        assertEquals(2, phones.wire.trace.count { it.startsWith("s:SharedDone") })
        assertNull(phones.requester.shared.setting(RestoreKeys.SHARED_HOLD))
        assertNull(phones.source.shared.setting(RestoreKeys.SHARED_HOLD))
    }

    @Test
    fun `a share withdrawn while the hold stands never reaches the new phone (security re-review M-1)`() = runTest {
        val phones = restore()
        val skies = CollectionId.singleton(SKIES)
        val source = SharedSide(this, phones.source.shared, 1, seed = 21)
        val board = PersonalRegister(source.engine, skies, 1, Utf8)
        // Shared before the swap, as Two Skies does while Local time is on.
        phones.source.shared.transaction { it.deleteSetting(RestoreKeys.SHARED_HOLD) }
        assertEquals(Outcome.Success(Unit), board.publish("Asia/Kolkata"))
        phones.source.shared.transaction { it.putSetting(RestoreKeys.SHARED_HOLD, RestoreKeys.HOLD_SOURCE) }
        phones.source.dao.settings[RestoreKeys.DELAY] = RestoreDelay.OneHour.name
        phones.wire.connect()
        settle()
        assertTrue(phones.source.engine.status.value is RestoreStatus.Waiting)
        // Local time turned off while the security delay runs: the withdrawal is taken under the hold.
        assertEquals(Outcome.Success(Unit), board.publish(null))
        assertNull(board.view.first().mine)
        // Nothing else is: a new share, a list entry.
        val again = board.publish("Europe/London")
        assertEquals(ErrorCode.PEER_STATE_DIVERGED, (again as Outcome.Failure).error.code)
        val listed = source.engine.change(lists[0]) {
            val id = source.engine.newItemId()
            add(id, 1)
            setValue(id, "while held".toByteArray())
        }
        assertEquals(ErrorCode.PEER_STATE_DIVERGED, (listed as Outcome.Failure).error.code)
        advanceTimeBy(RestoreDelay.OneHour.millis)
        settle()
        assertNull(phones.source.dao.settings[RestoreKeys.SOURCE])
        assertNull(phones.requester.shared.setting(RestoreKeys.SHARED_HOLD))
        assertNull(phones.source.shared.setting(RestoreKeys.SHARED_HOLD))
        // The new phone holds no share of the person's, and no trace of the withdrawn value.
        val newPhone = SharedSide(this, phones.requester.shared, 0, seed = 22)
        val view = PersonalRegister(newPhone.engine, skies, 1, Utf8).view.first()
        assertNull(view.partner)
        assertNull(view.mine)
        assertTrue(visible(phones.requester.shared, skies).isEmpty())
        val withdrawn = "Asia/Kolkata".toByteArray()
        assertTrue(phones.requester.shared.allItems(skies.text).none { it.value?.contentEquals(withdrawn) == true })
        assertTrue(visible(phones.requester.shared, lists[0]).none { it.contains("while held") })
    }

    @Test
    fun `a requester that kept its hold keeps the source's too, and a lost word comes again (re-review L-2)`() =
        runTest {
            val kept = restore()
            // The import was incomplete: the requester keeps its hold, and says so.
            kept.requester.shared.transaction { it.putSetting(RestoreKeys.SHARED_INCOMPLETE, "1") }
            kept.wire.connect()
            settle()
            assertTrue(kept.wire.trace.contains("r:SharedReleasedfalse"))
            assertNull(kept.source.dao.settings[RestoreKeys.SOURCE])
            assertEquals(RestoreKeys.HOLD_SOURCE, kept.source.shared.setting(RestoreKeys.SHARED_HOLD))
            assertEquals(RestoreKeys.HOLD_REQUESTER, kept.requester.shared.setting(RestoreKeys.SHARED_HOLD))
            assertEquals(0, kept.source.releases + kept.requester.releases)

            // The word is lost: the source waits rather than release on Done alone, and the next round's Done is
            // answered with the word again.
            val lost = restore()
            var dropped = false
            lost.wire.lose = { from, message ->
                (from == "r" && message is RestoreMessage.SharedReleased && !dropped).also { if (it) dropped = true }
            }
            var sourceHoldAtFirstDone: String? = null
            var answers = 0
            lost.wire.after = { from, message ->
                if (from == "r" && message is RestoreMessage.Done && answers++ == 0) {
                    sourceHoldAtFirstDone = lost.source.shared.setting(RestoreKeys.SHARED_HOLD)
                }
            }
            lost.wire.connect()
            settle()
            assertTrue(dropped)
            assertEquals("held on Done without the word", RestoreKeys.HOLD_SOURCE, sourceHoldAtFirstDone)
            assertEquals(2, lost.wire.trace.count { it == "r:SharedReleasedtrue" })
            assertNull(lost.source.dao.settings[RestoreKeys.SOURCE])
            assertNull(lost.source.shared.setting(RestoreKeys.SHARED_HOLD))
            assertNull(lost.requester.shared.setting(RestoreKeys.SHARED_HOLD))
        }

    @Test
    fun `a requester that keeps its hold drops what owners wrote, so no withdrawn share stays (review L-B)`() =
        runTest {
            val kept = restore()
            val skies = CollectionId.singleton(SKIES)
            val board = PersonalRegister(SharedSide(this, kept.source.shared, 1, seed = 23).engine, skies, 1, Utf8)
            kept.source.shared.transaction { it.deleteSetting(RestoreKeys.SHARED_HOLD) }
            assertEquals(Outcome.Success(Unit), board.publish("Asia/Kolkata"))
            kept.source.shared.transaction { it.putSetting(RestoreKeys.SHARED_HOLD, RestoreKeys.HOLD_SOURCE) }
            // The import is incomplete, and the person withdraws the share once the export passed the collection.
            kept.requester.shared.transaction { it.putSetting(RestoreKeys.SHARED_INCOMPLETE, "1") }
            var withdrawn = false
            kept.wire.after = { from, message ->
                val imported = from == "r" && message is RestoreMessage.SharedAck &&
                    kept.requester.shared.row(skies.text) != null
                if (imported && !withdrawn) {
                    withdrawn = true
                    backgroundScope.launch { board.publish(null) }
                }
            }
            kept.wire.connect()
            settle()
            assertTrue(withdrawn)
            assertNull(board.view.first().mine)
            assertTrue(kept.wire.trace.contains("r:SharedReleasedfalse"))
            assertNull(kept.source.dao.settings[RestoreKeys.SOURCE])
            assertEquals(RestoreKeys.HOLD_REQUESTER, kept.requester.shared.setting(RestoreKeys.SHARED_HOLD))
            assertEquals(RestoreKeys.HOLD_SOURCE, kept.source.shared.setting(RestoreKeys.SHARED_HOLD))
            // The kept hold never syncs, so the withdrawal could not reach the new phone: the share is gone there.
            assertNull(kept.requester.shared.row(skies.text))
            assertTrue(kept.requester.shared.allItems(skies.text).isEmpty())
            // Co-edited collections stay as imported.
            assertEquals(visible(kept.source.shared, lists[0]), visible(kept.requester.shared, lists[0]))
        }

    @Test
    fun `a cancelled requester drops what owners wrote, whoever cancels (security review L-B, amendment C7)`() =
        runTest {
            for (local in listOf(false, true)) {
                val phones = restore()
                val skies = shareSkies(phones, seed = 31)
                var cancelled = false
                phones.wire.after = { from, message ->
                    if (!cancelled && phones.imported(from, message, skies)) {
                        cancelled = true
                        if (local) phones.requester.engine.cancel() else phones.source.engine.cancel()
                    }
                }
                phones.wire.connect()
                settle()
                assertTrue(cancelled)
                assertNull(phones.requester.dao.settings[RestoreKeys.REQUESTER])
                assertEquals(RestoreKeys.HOLD_REQUESTER, phones.requester.shared.setting(RestoreKeys.SHARED_HOLD))
                assertNull("local=$local", phones.requester.shared.row(skies.text))
                assertTrue(phones.requester.shared.allItems(skies.text).isEmpty())
                assertNull(phones.requester.dao.settings[RestoreKeys.SHARED_KEEP_OWED])
                // As on a phone, where the cancel deleted the requester key from the one settings table: still held,
                // and no removal is taken.
                phones.requester.shared.transaction { it.deleteSetting(RestoreKeys.REQUESTER) }
                val side = SharedSide(this, phones.requester.shared, 0, seed = 32)
                val removed = side.engine.change(skies) { remove(side.engine.newItemId()) }
                assertEquals(ErrorCode.PEER_STATE_DIVERGED, (removed as Outcome.Failure).error.code)
            }
        }

    @Test
    fun `a drop that storage refused at the cancel is owed and done after the unlock (amendment C7)`() = runTest {
        val phones = restore()
        val skies = shareSkies(phones, seed = 33)
        var cancelled = false
        phones.wire.after = { from, message ->
            if (!cancelled && phones.imported(from, message, skies)) {
                cancelled = true
                phones.requester.shared.locked = true
                phones.requester.engine.cancel()
            }
        }
        phones.wire.connect()
        settle()
        assertTrue(cancelled)
        assertNull(phones.requester.dao.settings[RestoreKeys.REQUESTER])
        assertEquals("1", phones.requester.dao.settings[RestoreKeys.SHARED_KEEP_OWED])
        assertNotNull(phones.requester.shared.row(skies.text))
        phones.requester.shared.locked = false
        phones.requester.engine.refresh()
        settle(rounds = 1)
        assertNull(phones.requester.shared.row(skies.text))
        assertNull(phones.requester.dao.settings[RestoreKeys.SHARED_KEEP_OWED])
    }

    @Test
    fun `a source that kept its hold withdraws, and the next restore never gives the share (amendment C8)`() =
        runTest {
            val kept = restore()
            val skies = shareSkies(kept, seed = 35)
            kept.requester.shared.transaction { it.putSetting(RestoreKeys.SHARED_INCOMPLETE, "1") }
            kept.wire.connect()
            settle()
            assertTrue(kept.wire.trace.contains("r:SharedReleasedfalse"))
            assertNull(kept.source.dao.settings[RestoreKeys.SOURCE])
            assertEquals(RestoreKeys.HOLD_SOURCE, kept.source.shared.setting(RestoreKeys.SHARED_HOLD))
            assertEquals(1, kept.source.starts)
            kept.wire.disconnect()
            // Local time turned off after that restore ended: the kept hold still names the source, so it is taken.
            val board = PersonalRegister(SharedSide(this, kept.source.shared, 1, seed = 36).engine, skies, 1, Utf8)
            assertEquals(Outcome.Success(Unit), board.publish(null))
            assertNull(board.view.first().mine)
            // The partner's next new phone: the swap and a complete export.
            val next = RestorePhone("n", this, 3)
            kept.source.dao.partner = "newer"
            kept.source.dao.settings[RestoreKeys.SOURCE] = "newer"
            next.dao.partner = "src"
            next.dao.settings[RestoreKeys.REQUESTER] = "src"
            next.shared.transaction {
                it.putSetting(RestoreKeys.SHARED_HOLD, RestoreKeys.HOLD_REQUESTER)
                it.putSetting(RestoreKeys.REQUESTER, "src")
            }
            val wire = RestoreWire(kept.source, next)
            wire.features = ProtocolFeatures.RESTORE or ProtocolFeatures.RESTORE_SHARED
            wire.connect()
            settle()
            assertNull(kept.source.dao.settings[RestoreKeys.SOURCE])
            assertTrue(wire.trace.any { it.startsWith("s:SharedDone") })
            assertEquals(2, kept.source.starts)
            val withdrawn = "Asia/Kolkata".toByteArray()
            assertTrue(next.shared.allItems(skies.text).none { it.value?.contentEquals(withdrawn) == true })
            val onNext = PersonalRegister(SharedSide(this, next.shared, 0, seed = 37).engine, skies, 1, Utf8)
            assertNull(onNext.view.first().partner)
        }

    @Test
    fun `owner-written collections go last, so a withdrawal made once the restore started is never given (C9)`() =
        runTest {
            val phones = restore()
            val skies = shareSkies(phones, seed = 41)
            val board = PersonalRegister(SharedSide(this, phones.source.shared, 1, seed = 42).engine, skies, 1, Utf8)
            // An earlier build's hold with no marker: the withdrawal is refused, and the publisher gives up.
            phones.source.shared.transaction { it.putSetting(RestoreKeys.SHARED_HOLD, "1") }
            val refused = board.publish(null)
            assertEquals(ErrorCode.PEER_ILLEGAL_TRANSITION, (refused as Outcome.Failure).error.code)
            // The swap writes the source's hold (no delay). The publisher decides again once the restore started; its
            // withdrawal commits while the co-edited collections are being given.
            phones.source.shared.transaction { it.putSetting(RestoreKeys.SHARED_HOLD, RestoreKeys.HOLD_SOURCE) }
            val order = mutableListOf<Int>()
            var firstPage = -1
            phones.wire.after = { from, message ->
                if (from == "s" && message is RestoreMessage.SharedPage) {
                    order += message.records.filterIsInstance<CollectionRecord>().map { it.collection.type }
                    if (firstPage < 0) {
                        firstPage = order.size
                        runBlocking { assertEquals(Outcome.Success(Unit), board.publish(null)) }
                    }
                }
            }
            phones.wire.connect()
            settle()
            assertNull(phones.source.dao.settings[RestoreKeys.SOURCE])
            // Every co-edited collection went before the owner-written one, which was in a later page.
            assertEquals(listOf(SKIES), order.filter { it == SKIES })
            assertEquals(SKIES, order.last())
            assertTrue(order.indexOf(SKIES) >= firstPage)
            assertTrue(order.dropLast(1).containsAll(listOf(LIST, LETTERS)))
            val withdrawn = "Asia/Kolkata".toByteArray()
            assertTrue(phones.requester.shared.allItems(skies.text).none { it.value?.contentEquals(withdrawn) == true })
            val onNew = PersonalRegister(SharedSide(this, phones.requester.shared, 0, seed = 43).engine, skies, 1, Utf8)
            assertNull(onNew.view.first().partner)
        }

    /** The source shares a Two Skies value before the restore starts; returns the collection. */
    private suspend fun TestScope.shareSkies(phones: Pair, seed: Long): CollectionId {
        val skies = CollectionId.singleton(SKIES)
        val board = PersonalRegister(SharedSide(this, phones.source.shared, 1, seed).engine, skies, 1, Utf8)
        phones.source.shared.transaction { it.deleteSetting(RestoreKeys.SHARED_HOLD) }
        assertEquals(Outcome.Success(Unit), board.publish("Asia/Kolkata"))
        phones.source.shared.transaction { it.putSetting(RestoreKeys.SHARED_HOLD, RestoreKeys.HOLD_SOURCE) }
        return skies
    }

    /** The requester acknowledged a shared page after it had imported [skies]. */
    private fun Pair.imported(from: String, message: RestoreMessage, skies: CollectionId): Boolean =
        from == "r" && message is RestoreMessage.SharedAck && requester.shared.row(skies.text) != null

    @Test
    fun `a Done answered while the hold's word cannot be read waits for it (security review L-C)`() = runTest {
        val phones = restore()
        var dropped = false
        phones.wire.lose = { from, message ->
            (from == "r" && message is RestoreMessage.SharedReleased && !dropped).also { if (it) dropped = true }
        }
        var dones = 0
        phones.wire.after = { from, message ->
            // The requester's restore ended; its shared tables lock before the source asks again.
            if (from == "r" && message is RestoreMessage.Done && dones++ == 0) phones.requester.shared.locked = true
        }
        phones.wire.connect()
        settle(rounds = 2)
        assertTrue(dropped)
        // Locked: neither the word nor a bare Done goes, and the source keeps its hold.
        assertEquals(1, phones.wire.trace.count { it == "r:Done" })
        assertEquals(1, phones.wire.trace.count { it == "r:SharedReleasedtrue" })
        assertEquals(RestoreKeys.HOLD_SOURCE, phones.source.shared.setting(RestoreKeys.SHARED_HOLD))
        assertNotNull(phones.source.dao.settings[RestoreKeys.SOURCE])
        // Unlocked: the next Done is answered with the word, and the source releases.
        phones.requester.shared.locked = false
        settle()
        assertEquals(2, phones.wire.trace.count { it == "r:SharedReleasedtrue" })
        assertEquals(2, phones.wire.trace.count { it == "r:Done" })
        assertNull(phones.source.dao.settings[RestoreKeys.SOURCE])
        assertNull(phones.source.shared.setting(RestoreKeys.SHARED_HOLD))
    }

    @Test
    fun `a watch that runs out while locked re-arms a bounded number of times (security review L-D)`() = runTest {
        val phones = restore()
        var locked = false
        phones.wire.after = { from, message ->
            if (from == "s" && message is RestoreMessage.Page && !locked) {
                locked = true
                phones.source.store.locked = true
            }
        }
        phones.wire.connect()
        runCurrent()
        assertTrue(locked)
        advanceTimeBy(RestoreLimits.ACK_TIMEOUT_MILLIS * (RestoreLimits.OPEN_ATTEMPTS + 2))
        runCurrent()
        phones.source.store.locked = false
        val sent = phones.wire.trace.count { it.startsWith("s:") }
        // Past the cap the watch is no longer armed: nothing goes until the unlock's refresh.
        settle(rounds = 2)
        assertEquals(sent, phones.wire.trace.count { it.startsWith("s:") })
        phones.source.engine.refresh()
        settle()
        assertNull(phones.source.dao.settings[RestoreKeys.SOURCE])

        // The partner changed while a round waited for its Ack: the session ends, even if the change is undone.
        val moved = restore()
        var changed = false
        moved.wire.after = { from, message ->
            if (from == "s" && message is RestoreMessage.Page && !changed) {
                changed = true
                moved.source.dao.partner = "someone else"
            }
        }
        moved.wire.connect()
        runCurrent()
        assertTrue(changed)
        advanceTimeBy(RestoreLimits.ACK_TIMEOUT_MILLIS + 1)
        runCurrent()
        moved.source.dao.partner = "new"
        val before = moved.wire.trace.count { it.startsWith("s:") }
        settle()
        assertEquals(before, moved.wire.trace.count { it.startsWith("s:") })
        assertNotNull(moved.source.dao.settings[RestoreKeys.SOURCE])
    }

    @Test
    fun `Plan never counts what a later scope keeps back (security re-review L-1)`() = runTest {
        val phones = restore()
        // The banner counted everything before the person chose.
        phones.source.engine.refresh()
        settle(rounds = 1)
        assertEquals(MESSAGES.toLong(), (phones.source.engine.status.value as RestoreStatus.Giving).total)
        val scope = RestoreScope(
            media = false,
            stickers = false,
            collections = false,
            from = now - 1_000_000L * 30,
            to = now - 1_000_000L * 10,
        )
        phones.source.engine.chooseScope(scope)
        settle(rounds = 1)
        assertEquals(IN_RANGE.toLong(), (phones.source.engine.status.value as RestoreStatus.Giving).total)
        var planned: Long? = null
        phones.wire.after = { _, message ->
            if (message is RestoreMessage.Plan && planned == null) planned = message.messages
        }
        phones.wire.connect()
        settle()
        assertEquals(IN_RANGE.toLong(), planned)
    }

    @Test
    fun `a start refused by locked storage is tried again, and at the unlock (security re-review L-3)`() = runTest {
        val phones = restore()
        phones.source.dao.settings[RestoreKeys.DELAY] = RestoreDelay.OneHour.name
        phones.wire.connect()
        settle()
        val startsAt = (phones.source.engine.status.value as RestoreStatus.Waiting).startsAt
        // Locked when the delay ends: nothing goes, and the start is tried again shortly.
        phones.source.store.locked = true
        advanceTimeBy(startsAt - phones.source.clock.nowEpochMillis() + 1)
        runCurrent()
        assertTrue(phones.wire.trace.none { it.startsWith("s:") })
        phones.source.store.locked = false
        settle()
        assertTrue(phones.wire.trace.contains("s:Plan"))
        assertNull(phones.source.dao.settings[RestoreKeys.SOURCE])

        // Locked for longer than the retries: the unlock's refresh starts it.
        val second = restore()
        second.source.dao.settings[RestoreKeys.DELAY] = RestoreDelay.OneHour.name
        second.wire.connect()
        settle()
        second.source.store.locked = true
        advanceTimeBy(RestoreDelay.OneHour.millis + RestoreLimits.OPEN_RETRY_MILLIS * (RestoreLimits.OPEN_ATTEMPTS + 2))
        runCurrent()
        second.source.store.locked = false
        settle(rounds = 1)
        assertTrue(second.wire.trace.none { it == "s:Plan" })
        second.source.engine.refresh()
        settle()
        assertTrue(second.wire.trace.contains("s:Plan"))
        assertNull(second.source.dao.settings[RestoreKeys.SOURCE])
    }

    // ---- Helpers ----------------------------------------------------------------------------------------------------

    private object Utf8 : ValueCodec<String> {
        override fun encode(value: String): ByteArray = value.toByteArray(Charsets.UTF_8)

        override fun decode(bytes: ByteArray): String = bytes.toString(Charsets.UTF_8)
    }

    private fun visible(store: MemorySharedStore, c: CollectionId): List<String> =
        store.visible(c.text).map { "${it.item}/${it.type}/${it.value?.toString(Charsets.UTF_8)}/${it.position}" }

    private fun text(direction: Direction, at: Long) = MessageEntity(
        id = ids.at(at),
        direction = direction,
        kind = MessageKind.Text,
        body = "hello $at",
        replyTo = null,
        state = MessageState.Delivered,
        failureCode = null,
        createdAt = at,
        sentAt = null,
        deliveredAt = null,
        readAt = null,
        disappearAfterSeconds = null,
        disappearDeadline = null,
        viewOnce = false,
        viewOnceConsumed = false,
        edited = false,
        deleted = false,
        attachmentId = null,
        retryCount = 0,
        nextAttemptAt = null,
    )

    /** One phone's shared engine over its shared tables, with the session [rank] its links carry. */
    private class SharedSide(test: TestScope, store: MemorySharedStore, val rank: Int, seed: Long) {
        val stopped = mutableListOf<String>()
        val engine = SharedEngine(
            store,
            RESTORE_TEST_TYPES,
            SeededRandomSource(seed),
            SchedulerClock(test.testScheduler),
            test.backgroundScope,
        ).also { it.start() }

        private class Link(override val epoch: Int, override val rank: Int, val to: () -> SharedEngine) : SharedLink {
            override suspend fun send(payload: ByteArray): LinkSend {
                to().receive(epoch, payload)
                return LinkSend.Sent
            }

            override fun abort(security: Boolean) = Unit
        }

        companion object {
            private var epochs = 100

            /** Links [a] and [b] in one session over a reliable, ordered channel. */
            fun sync(a: SharedSide, b: SharedSide): Int {
                val epoch = ++epochs
                a.engine.linkUp(Link(epoch, a.rank) { b.engine })
                b.engine.linkUp(Link(epoch, b.rank) { a.engine })
                return epoch
            }

            fun down(epoch: Int, a: SharedSide, b: SharedSide) {
                a.engine.linkDown(epoch)
                b.engine.linkDown(epoch)
            }
        }
    }

    private companion object {
        const val SETTLE_MILLIS = 70_000L
        const val MESSAGES = 40
        const val LISTS = 30
        const val ITEMS = 6
        const val LIST = 1
        const val LETTERS = 0x5E01
        const val SEEDS = 25
        const val IN_RANGE = 21
        const val MAX_SESSIONS = 200
        const val SKIES = 0x0401
    }
}
