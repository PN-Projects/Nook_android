@file:OptIn(ExperimentalCoroutinesApi::class) // TestDispatcher APIs are marked experimental upstream.

package nook.core.testing

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestDispatcher
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource

/**
 * Deterministic clock (TESTING_STRATEGY.md section 2). Wall time and monotonic time advance only when the test says
 * so; [setWallClock] simulates the user changing the system clock without moving monotonic time.
 */
class FakeClock(
    private var wallMillis: Long = DEFAULT_START_MILLIS,
    private var monoNanos: Long = 0L,
) : NookClock {
    override fun nowEpochMillis(): Long = wallMillis

    override fun monotonicNanos(): Long = monoNanos

    override fun bootElapsedMillis(): Long = monoNanos / NANOS_PER_MILLI

    /** Moves wall and monotonic time forward together. */
    fun advanceMillis(millis: Long) {
        require(millis >= 0) { "Invariant: time only moves forward; use setWallClock to simulate tampering" }
        wallMillis += millis
        monoNanos += millis * NANOS_PER_MILLI
    }

    /** Changes only the wall clock, as a user editing the system time would. */
    fun setWallClock(epochMillis: Long) {
        wallMillis = epochMillis
    }

    companion object {
        /** 2026-01-01T00:00:00Z, a fixed, readable starting instant. */
        const val DEFAULT_START_MILLIS = 1_767_225_600_000L
        private const val NANOS_PER_MILLI = 1_000_000L
    }
}

/** A clock that reads time from a coroutine test scheduler, so delays and timeouts drive it. */
class SchedulerClock(
    private val scheduler: TestCoroutineScheduler,
    private val wallStartMillis: Long = FakeClock.DEFAULT_START_MILLIS,
) : NookClock {
    override fun nowEpochMillis(): Long = wallStartMillis + scheduler.currentTime

    override fun monotonicNanos(): Long = scheduler.currentTime * NANOS_PER_MILLI

    override fun bootElapsedMillis(): Long = scheduler.currentTime

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
    }
}

/**
 * Seeded, reproducible random source for tests. Never use outside tests: it is predictable by design.
 */
class SeededRandomSource(seed: Long = DEFAULT_SEED) : SecureRandomSource {
    private val random = java.util.Random(seed)

    override fun nextBytes(size: Int): ByteArray = ByteArray(size).also(random::nextBytes)

    override fun fill(target: ByteArray) = random.nextBytes(target)

    override fun nextLong(): Long = random.nextLong()

    override fun nextLong(bound: Long): Long {
        require(bound > 0) { "Invariant: bound must be positive" }
        return Math.floorMod(random.nextLong(), bound)
    }

    companion object {
        const val DEFAULT_SEED = 0x6E6F6F6BL
    }
}

/** Routes every dispatcher to one test dispatcher so virtual time controls all work. */
class TestDispatcherProvider(
    val testDispatcher: TestDispatcher = StandardTestDispatcher(),
) : DispatcherProvider {
    override val main: CoroutineDispatcher get() = testDispatcher
    override val io: CoroutineDispatcher get() = testDispatcher
    override val default: CoroutineDispatcher get() = testDispatcher

    override fun serial(name: String): CoroutineDispatcher = testDispatcher
}
