package nook.feature.planner.dates

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.shared.SharedEngine
import nook.core.shared.SharedStore
import nook.core.shared.SharedTx
import nook.core.shared.SharedTypes
import nook.core.storage.db.SharedItemEntity
import nook.core.testing.FakeKeyWrapper
import nook.core.testing.MemorySharedStore
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import nook.feature.planner.story.StoryCollections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

/**
 * Reminders (ADR-110 item 3): the plan is the soonest instants over every date, re-armed after any edit (this
 * phone's or the partner's), nothing planned while locked, and the mirror's text form is total.
 */
class ReminderTest {
    private class RecordingScheduler : ReminderScheduler {
        val plans = mutableListOf<List<Long>>()

        override fun plan(upcoming: List<Long>, now: Long) {
            plans += upcoming
        }
    }

    /**
     * The store as the app has it (RoomSharedStore): the change feed reads as empty while [shown] is false or after
     * a fault ([faulted]); a transaction fails STORAGE_LOCKED once [inner] is locked (the database closed).
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private class AppLikeStore(
        val inner: MemorySharedStore,
        private val shown: StateFlow<Boolean>,
        val faulted: MutableStateFlow<Boolean> = MutableStateFlow(false),
    ) : SharedStore {
        override suspend fun <T> transaction(block: (SharedTx) -> T): Outcome<T> =
            if (inner.locked) failure(ErrorCode.STORAGE_LOCKED) else inner.transaction(block)

        override fun visibleItems(collection: String, limit: Int): Flow<List<SharedItemEntity>> =
            gated(inner.visibleItems(collection, limit))

        override fun latestItems(collection: String, limit: Int): Flow<List<SharedItemEntity>> =
            gated(inner.latestItems(collection, limit))

        private fun gated(rows: Flow<List<SharedItemEntity>>) = shown.flatMapLatest { unlocked ->
            if (unlocked) {
                combine(rows, faulted) { list, fault -> if (fault) emptyList() else list }
            } else {
                flowOf(emptyList())
            }
        }
    }

    private fun TestScope.datesOver(store: SharedStore): DateStore = DateStore(
        SharedEngine(
            store,
            SharedTypes(listOf(DateCollections.type, StoryCollections.type)),
            SeededRandomSource(7),
            SchedulerClock(testScheduler),
            backgroundScope,
        ).also { it.start() },
    )

    private fun date(start: Long, weekly: Boolean = false, reminder: DateReminder = DateReminder.QuarterHour) =
        (
            PlanDate.of("Call", DateKind.JustTalk, start, weekly, reminder, ZoneId.of("UTC").takeIf { weekly })
                as DateCheck.Valid
            ).date

    @Test
    fun `the plan keeps the soonest reminders over every date, bounded`() {
        val now = 1_800_000_000_000L
        val dates = (1..40).map { date(now + it * HOUR) } + date(now + 30 * MINUTE, weekly = true)
        val plan = ReminderPlan.upcoming(dates, now)
        assertEquals(ReminderPlan.MAX_UPCOMING, plan.size)
        assertEquals(plan.sorted(), plan)
        assertEquals(now + 15 * MINUTE, plan.first())
        assertTrue(plan.all { it > now })
    }

    @Test
    fun `an edit on either phone re-arms the reminder, and nothing is planned while locked`() = runTest {
        val a = PlanPhone(rank = 0, test = this, seed = 1)
        val b = PlanPhone(rank = 1, test = this, seed = 2)
        val wire = PlanWire(a, b)
        wire.connect()
        val clock = SchedulerClock(testScheduler)
        val shown = MutableStateFlow(true)
        val scheduler = RecordingScheduler()
        PlanReminders(a.dates, shown, clock, scheduler, backgroundScope).start()
        settlePlans()
        assertEquals(emptyList<Long>(), scheduler.plans.last())
        val start = clock.nowEpochMillis() + 2 * HOUR
        val id = (a.dates.add(a.dates.newId(), date(start)) as Outcome.Success).value
        settlePlans()
        assertEquals(listOf(start - 15 * MINUTE), scheduler.plans.last())
        // The partner moves it: this phone's alarm follows.
        val moved = b.listing().entries.single().date.movedTo(start + HOUR, null)
        assertTrue(b.dates.update(id, moved).isSuccess)
        settlePlans()
        assertEquals(listOf(start + HOUR - 15 * MINUTE), scheduler.plans.last())
        // Locked: no plan at all (the collection reads empty then; the armed alarm keeps its instants).
        shown.value = false
        settlePlans()
        val count = scheduler.plans.size
        assertTrue(a.dates.remove(id).isSuccess)
        settlePlans()
        assertEquals(count, scheduler.plans.size)
        // Unlocked again: the removal cancels the reminder.
        shown.value = true
        settlePlans()
        assertEquals(emptyList<Long>(), scheduler.plans.last())
    }

    @Test
    fun `a lock never erases the armed reminders, though the feed and the lock change together`() = runTest {
        // One flow drives both the feed and the reminders, as StorageSession.contentShown does in the app.
        val shown = MutableStateFlow(true)
        val store = AppLikeStore(MemorySharedStore(), shown)
        val dates = datesOver(store)
        val clock = SchedulerClock(testScheduler)
        val scheduler = RecordingScheduler()
        PlanReminders(dates, shown, clock, scheduler, backgroundScope).start()
        val start = clock.nowEpochMillis() + 2 * HOUR
        assertTrue(dates.add(dates.newId(), date(start)).isSuccess)
        settlePlans()
        assertEquals(listOf(start - 15 * MINUTE), scheduler.plans.last())
        val count = scheduler.plans.size
        // StorageSession.lockLocked: publish(false), then close the database.
        shown.value = false
        store.inner.locked = true
        settlePlans()
        settlePlans()
        assertEquals(count, scheduler.plans.size)
        assertFalse(scheduler.plans.drop(count - 1).any { it.isEmpty() })
        // The delivery-hold veil: content hidden, storage open. Still nothing planned.
        store.inner.locked = false
        settlePlans()
        assertEquals(count, scheduler.plans.size)
        // Unlocked: the date is still there and is planned again.
        shown.value = true
        settlePlans()
        assertEquals(listOf(start - 15 * MINUTE), scheduler.plans.last())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a feed that reads empty after a fault never cancels a reminder the storage still holds`() = runTest {
        val shown = MutableStateFlow(true)
        val store = AppLikeStore(MemorySharedStore(), shown)
        val dates = datesOver(store)
        val clock = SchedulerClock(testScheduler)
        val scheduler = RecordingScheduler()
        PlanReminders(dates, shown, clock, scheduler, backgroundScope).start()
        val start = clock.nowEpochMillis() + 2 * HOUR
        assertTrue(dates.add(dates.newId(), date(start)).isSuccess)
        settlePlans()
        val count = scheduler.plans.size
        // The query failed and the feed emitted an empty list while content is still shown: the read still sees it.
        store.faulted.value = true
        settlePlans()
        assertTrue(scheduler.plans.drop(count).all { it == listOf(start - 15 * MINUTE) })
        // A wake while the database cannot be read (shown, but closed under the pass) plans nothing.
        val before = scheduler.plans.size
        store.inner.locked = true
        store.faulted.value = false
        settlePlans()
        settlePlans()
        assertEquals(before, scheduler.plans.size)
        // Once it reads again, the hourly tick plans from storage.
        store.inner.locked = false
        testScheduler.advanceTimeBy(PlanReminders.TICK_MILLIS)
        settlePlans()
        assertEquals(before + 1, scheduler.plans.size)
        assertEquals(listOf(start - 15 * MINUTE), scheduler.plans.last())
    }

    @Test
    fun `a fault in a pass is retried and never ends the reminders`() = runTest {
        val a = PlanPhone(rank = 0, test = this, seed = 3)
        val clock = SchedulerClock(testScheduler)
        val shown = MutableStateFlow(true)
        var failures = 1
        val plans = mutableListOf<List<Long>>()
        val scheduler = ReminderScheduler { upcoming, _ ->
            if (failures-- > 0) error("alarm service")
            plans += upcoming
        }
        PlanReminders(a.dates, shown, clock, scheduler, backgroundScope).start()
        settlePlans()
        assertEquals(emptyList<Long>(), plans.last())
        val start = clock.nowEpochMillis() + 3 * HOUR
        failures = 1
        assertTrue(a.dates.add(a.dates.newId(), date(start)).isSuccess)
        settlePlans()
        assertEquals(listOf(start - 15 * MINUTE), plans.last())
        // Still running: a later edit is planned too.
        assertTrue(a.dates.add(a.dates.newId(), date(start - HOUR)).isSuccess)
        settlePlans()
        assertEquals(listOf(start - HOUR - 15 * MINUTE, start - 15 * MINUTE), plans.last())
    }

    @Test
    fun `the mirror text is total and normalized`() {
        val now = 1_800_000_000_000L
        assertEquals(listOf(now, now + 1), PlanDues.decode("${now + 1},$now,$now,x,-5"))
        assertEquals(emptyList<Long>(), PlanDues.decode("9".repeat(600)))
        assertEquals(emptyList<Long>(), PlanDues.decode(null))
        assertEquals(ReminderPlan.MAX_UPCOMING, PlanDues.decode((0 until 30).joinToString(",") { "${now + it}" }).size)
    }

    @Test
    fun `the mirror is sealed, never written in the clear, and opens only with its own label`() {
        val now = 1_800_000_000_000L
        val wrapper = FakeKeyWrapper()
        val sealed = PlanDues.seal(listOf(now, now + 1), wrapper)
        assertTrue(sealed != null && !sealed.contains(now.toString()))
        assertEquals(listOf(now, now + 1), PlanDues.open(sealed, wrapper))
        assertEquals(emptyList<Long>(), PlanDues.open("not base64!", wrapper))
        assertEquals(null, PlanDues.seal(emptyList(), wrapper))
        // A key that cannot be used means nothing is kept, never the instants in the clear.
        wrapper.unavailable = true
        assertEquals(null, PlanDues.seal(listOf(now), wrapper))
        assertEquals(emptyList<Long>(), PlanDues.open(sealed, wrapper))
    }

    private companion object {
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
    }
}
