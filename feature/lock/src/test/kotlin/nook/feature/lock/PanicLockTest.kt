package nook.feature.lock

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-098 acceptance: the panic sequence order, idempotency and failing closed. */
@OptIn(ExperimentalCoroutinesApi::class)
class PanicLockTest {
    private val steps = mutableListOf<String>()

    private inner class FakeTarget : PanicTarget {
        var showing = true
        var hides = 0
        var locks = 0
        var lockJob: Job = CompletableDeferred(Unit)
        var failHide = false

        override fun hideNow() {
            steps += "hide"
            hides++
            if (failHide) error("hide failed")
            showing = false
        }

        override fun lockInOrder(): Job {
            steps += "lock"
            locks++
            return lockJob
        }

        override fun contentMayShow(): Boolean = showing
    }

    private inner class Step(override val stage: PanicStage, private val name: String, val fail: Boolean = false) :
        PanicParticipant {
        var runs = 0

        override fun onPanic() {
            steps += name
            runs++
            if (fail) error("participant failed")
        }
    }

    private val target = FakeTarget()

    private fun TestScope.panic(participants: () -> Collection<PanicParticipant>) =
        PanicLock(target, participants, backgroundScope).also { lock ->
            lock.bindLeave { steps += "leave" }
        }

    @Test
    fun `cover runs before anything else, then media, memory, the lock and the leave`() = runTest {
        // Registered in the worst order on purpose: the panic sorts by stage, not by registration.
        val participants = listOf(
            Step(PanicStage.Memory, "memory"),
            Step(PanicStage.Media, "media"),
            Step(PanicStage.Cover, "cover"),
        )
        assertTrue(panic { participants }.trigger(PanicTrigger.LongPress))
        assertEquals(listOf("cover", "media", "memory", "hide", "lock", "leave"), steps)
    }

    @Test
    fun `every shuffled registration still covers first and leaves last`() = runTest {
        val random = kotlin.random.Random(SEED)
        repeat(RUNS) {
            steps.clear()
            target.showing = true
            val participants = PanicStage.entries.flatMap { stage ->
                List(random.nextInt(1, 3)) { Step(stage, stage.name) }
            }.shuffled(random)
            panic { participants }.trigger(PanicTrigger.Shake)
            runCurrent()
            val stages = steps.takeWhile { it != "hide" }.map(PanicStage::valueOf)
            assertEquals(stages.sortedBy { it.ordinal }, stages)
            assertEquals(PanicStage.Cover, stages.first())
            assertEquals(listOf("hide", "lock", "leave"), steps.takeLast(3))
        }
    }

    @Test
    fun `a trigger while one runs is coalesced, so every step runs once`() = runTest {
        val gate = CompletableDeferred<Unit>()
        target.lockJob = gate
        val cover = Step(PanicStage.Cover, "cover")
        val lock = panic { listOf(cover) }
        assertTrue(lock.trigger(PanicTrigger.Tile))
        assertTrue(lock.inProgress)
        assertFalse("coalesced", lock.trigger(PanicTrigger.Shake))
        assertFalse("coalesced", lock.trigger(PanicTrigger.LongPress))
        assertEquals(1, cover.runs)
        assertEquals(1, target.hides)
        assertEquals(1, target.locks)
        gate.complete(Unit)
        runCurrent()
        assertFalse(lock.inProgress)
    }

    @Test
    fun `a trigger once locked only locks and leaves again, which changes nothing`() = runTest {
        val cover = Step(PanicStage.Cover, "cover")
        val lock = panic { listOf(cover) }
        lock.trigger(PanicTrigger.LongPress)
        runCurrent()
        steps.clear()
        assertTrue(lock.trigger(PanicTrigger.Tile))
        assertEquals("nothing left on screen to cover", 1, cover.runs)
        assertEquals(listOf("hide", "lock", "leave"), steps)
    }

    @Test
    fun `a failing participant, a failing provider or a failing hide never stop the lock`() = runTest {
        val after = Step(PanicStage.Memory, "memory")
        panic { listOf(Step(PanicStage.Cover, "cover", fail = true), after) }.trigger(PanicTrigger.Shake)
        assertEquals(listOf("cover", "memory", "hide", "lock", "leave"), steps)

        runCurrent()
        steps.clear()
        target.showing = true
        panic { error("graph failed") }.trigger(PanicTrigger.Shake)
        assertEquals(listOf("hide", "lock", "leave"), steps)

        runCurrent()
        steps.clear()
        target.showing = true
        target.failHide = true
        panic { emptyList() }.trigger(PanicTrigger.Tile)
        assertEquals(listOf("hide", "lock", "leave"), steps)
    }

    @Test
    fun `a slow lock frees the panic after the bound without cancelling the lock`() = runTest {
        val gate = CompletableDeferred<Unit>()
        target.lockJob = gate
        val lock = panic { emptyList() }
        lock.trigger(PanicTrigger.Tile)
        advanceTimeBy(PanicLock.LOCK_WAIT_MILLIS + 1)
        runCurrent()
        assertFalse(lock.inProgress)
        assertFalse("the lock itself carries on", gate.isCancelled)
    }

    @Test
    fun `an old leave binding closed late never unbinds the newer one`() = runTest {
        val lock = PanicLock(target, { emptyList() }, backgroundScope)
        val first = lock.bindLeave { steps += "first" }
        lock.bindLeave { steps += "second" }
        first.close()
        lock.trigger(PanicTrigger.Tile)
        assertEquals("second", steps.last())
    }

    private companion object {
        const val SEED = 98L
        const val RUNS = 200
    }
}
