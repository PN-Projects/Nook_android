package nook.feature.planner.countdown

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.shared.OpKind
import nook.core.storage.db.SharedAuthor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import kotlin.random.Random

/**
 * Countdowns over core:shared between two phones (ADR-088): materialization from shared operations, last writer wins
 * with the rank tie-break, add-wins on an edit concurrent with a deletion, the count bound, and convergence over
 * random interleavings of offline edits, partitions and reconnects.
 */
class CountdownSyncTest {
    private fun TestScope.phones(seed: Long): Triple<PlannerPhone, PlannerPhone, PlannerWire> {
        val a = PlannerPhone(rank = 0, test = this, seed = seed)
        val b = PlannerPhone(rank = 1, test = this, seed = seed + 1)
        return Triple(a, b, PlannerWire(a, b))
    }

    private fun countdown(title: String, whenever: CountdownWhen = CountdownWhen.OnDay(VISIT)): Countdown =
        (Countdown.of(title, whenever) as CountdownCheck.Valid).countdown

    private fun <T> Outcome<T>.value(): T = (this as Outcome.Success).value

    private fun Outcome<*>.code(): ErrorCode? = (this as? Outcome.Failure)?.error?.code

    @Test
    fun `a countdown is materialized from its shared operations on both phones`() = runTest {
        val (a, b, wire) = phones(SEED)
        wire.connect()
        settle()
        val id = a.countdowns.add(countdown("Visit")).value()
        // On the writing phone: one Add and one SetValue, the value being the codec's bytes.
        val ops = a.store.allOps(PlannerCollections.countdowns.text)
        assertEquals(listOf(OpKind.Add.id, OpKind.SetValue.id), ops.map { it.kind })
        assertTrue(ops.all { it.author == SharedAuthor.MINE && it.item == id.text })
        assertEquals(PlannerCollections.ITEM_COUNTDOWN, ops.first().itemType)
        assertTrue(CountdownCodec.encode(countdown("Visit")).contentEquals(ops.last().value))
        settle()
        // On the partner's phone: the same item, decoded to the same countdown.
        val seen = b.countdowns.countdowns.first().single()
        assertEquals(id, seen.id)
        assertEquals("Visit", seen.value.title)
        assertEquals(a.snapshot(), b.snapshot())
        assertTrue(wire.aborts.isEmpty())
    }

    @Test
    fun `either partner edits and removes, and the change reaches the other`() = runTest {
        val (a, b, wire) = phones(SEED)
        wire.connect()
        val id = a.countdowns.add(countdown("Visit")).value()
        settle()
        assertTrue(b.countdowns.update(id, countdown("Visit, moved")).isSuccess)
        settle()
        assertEquals("Visit, moved", a.countdowns.countdowns.first().single().value.title)
        assertTrue(b.countdowns.remove(id).isSuccess)
        settle()
        assertTrue(a.countdowns.countdowns.first().isEmpty())
        assertEquals(ErrorCode.STORAGE_NOT_FOUND, a.countdowns.update(id, countdown("Too late")).code())
        assertTrue(a.countdowns.countdowns.first().isEmpty())
    }

    @Test
    fun `concurrent edits of one countdown resolve to the same winner on both phones`() = runTest {
        val (a, b, wire) = phones(SEED)
        wire.connect()
        val id = a.countdowns.add(countdown("Visit")).value()
        settle()
        wire.disconnect()
        // Concurrent (neither saw the other's): equal logical clocks, so the higher author rank (b) wins.
        a.countdowns.update(id, countdown("From a"))
        b.countdowns.update(id, countdown("From b"))
        wire.connect()
        settle()
        assertEquals("From b", a.countdowns.countdowns.first().single().value.title)
        assertEquals(a.snapshot(), b.snapshot())
        // A later edit (made after seeing b's) wins whatever the rank.
        a.countdowns.update(id, countdown("Later from a"))
        settle()
        assertEquals("Later from a", b.countdowns.countdowns.first().single().value.title)
    }

    @Test
    fun `an edit concurrent with the partner's deletion keeps the countdown`() = runTest {
        val (a, b, wire) = phones(SEED)
        wire.connect()
        val id = a.countdowns.add(countdown("Visit")).value()
        settle()
        wire.disconnect()
        a.countdowns.remove(id)
        b.countdowns.update(id, countdown("Still on"))
        wire.connect()
        settle()
        assertEquals(listOf("Still on"), a.countdowns.countdowns.first().map { it.value.title })
        assertEquals(a.snapshot(), b.snapshot())
    }

    @Test
    fun `this phone keeps at most the countdown limit and reads at most twice it`() = runTest {
        val (a, b, wire) = phones(SEED)
        repeat(CountdownLimits.MAX_COUNTDOWNS) { assertTrue(a.countdowns.add(countdown("A $it")).isSuccess) }
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, a.countdowns.add(countdown("One more")).code())
        // The partner filled its own while apart: the merged list is read up to MAX_SHOWN, never more.
        repeat(CountdownLimits.MAX_COUNTDOWNS) { assertTrue(b.countdowns.add(countdown("B $it")).isSuccess) }
        wire.connect()
        settle()
        assertEquals(CountdownLimits.MAX_SHOWN, a.countdowns.countdowns.first().size)
        assertEquals(a.snapshot(), b.snapshot())
        // Removing one makes room again locally only once below the limit, which two hundred are not.
        val first = a.countdowns.countdowns.first().first().id
        a.countdowns.remove(first)
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, a.countdowns.add(countdown("Still full")).code())
    }

    @Test
    fun `a value this phone cannot read is skipped, not shown wrong`() = runTest {
        val (a, _, _) = phones(SEED)
        val id = a.engine.newItemId()
        val newer = CountdownCodec.encode(countdown("Future")).also { it[0] = 2 }
        a.engine.change(PlannerCollections.countdowns) {
            add(id, PlannerCollections.ITEM_COUNTDOWN)
            setValue(id, newer)
        }
        a.countdowns.add(countdown("Readable"))
        assertEquals(listOf("Readable"), a.countdowns.countdowns.first().map { it.value.title })
    }

    @Test
    fun `random interleavings of offline and live edits always converge`() {
        var nonEmpty = 0
        repeat(SEEDS) { seed ->
            runTest {
                val random = Random(seed)
                val (a, b, wire) = phones(seed.toLong() * 2)
                wire.connect()
                settle()
                repeat(ROUNDS) {
                    repeat(random.nextInt(EDITS)) { edit(random, if (random.nextBoolean()) a else b) }
                    if (random.nextBoolean()) wire.connect() else wire.disconnect()
                    // Edits land while connected too, and messages may still be in flight when the link drops.
                    repeat(random.nextInt(3)) { edit(random, if (random.nextBoolean()) a else b) }
                    if (random.nextBoolean()) settle()
                }
                wire.connect()
                settle()
                val converged = a.snapshot()
                assertEquals("seed $seed", converged, b.snapshot())
                assertTrue("seed $seed: ${wire.aborts}", wire.aborts.isEmpty())
                // Idempotent: another session changes nothing.
                wire.connect()
                settle()
                assertEquals("seed $seed again", converged, a.snapshot())
                assertEquals("seed $seed again", converged, b.snapshot())
                if (converged.isNotEmpty()) nonEmpty++
            }
        }
        assertTrue("not vacuous: $nonEmpty", nonEmpty > SEEDS / 2)
    }

    private suspend fun edit(random: Random, phone: PlannerPhone) {
        val present = phone.countdowns.countdowns.first()
        val title = "T${random.nextInt(VALUES)}"
        val whenever = when (random.nextInt(3)) {
            0 -> CountdownWhen.At(NOW + random.nextLong(YEAR_MILLIS))
            1 -> CountdownWhen.OnDay(VISIT.plusDays(random.nextLong(DAYS)))
            else -> CountdownWhen.Yearly(2, 1 + random.nextInt(29), null)
        }
        when {
            present.isEmpty() || random.nextInt(3) == 0 -> phone.countdowns.add(countdown(title, whenever))
            random.nextInt(4) == 0 -> phone.countdowns.remove(present.random(random).id)
            else -> phone.countdowns.update(present.random(random).id, countdown(title, whenever))
        }
    }

    @Test
    fun `nothing is read while storage is locked and writes fail typed`() = runTest {
        val (a, _, _) = phones(SEED)
        a.store.locked = true
        assertEquals(ErrorCode.STORAGE_LOCKED, a.countdowns.add(countdown("Locked")).code())
        a.store.locked = false
        assertNull(a.countdowns.add(countdown("Open")).code())
    }

    private companion object {
        const val SEED = 7L
        const val SEEDS = 25
        const val ROUNDS = 6
        const val EDITS = 5
        const val VALUES = 1000
        const val DAYS = 400L
        const val YEAR_MILLIS = 365L * 86_400_000L
        const val NOW = 1_800_000_000_000L
        val VISIT: LocalDate = LocalDate.of(2027, 3, 3)
    }
}
