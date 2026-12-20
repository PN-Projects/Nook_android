package nook.core.common.platform

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import java.security.SecureRandom
import javax.inject.Inject

/**
 * Coroutine dispatchers behind an interface so tests run on a deterministic scheduler
 * (ENGINEERING_STANDARDS.md section 6).
 */
interface DispatcherProvider {
    val main: CoroutineDispatcher
    val io: CoroutineDispatcher
    val default: CoroutineDispatcher

    /**
     * A single-threaded view used as the single writer for one aggregate (ARCHITECTURE.md section 7). Callers create
     * it once per aggregate and keep it; each call returns a new independent serial view.
     */
    fun serial(name: String): CoroutineDispatcher
}

/** Production dispatchers. The only place in the codebase that names [Dispatchers] directly. */
@Suppress("InjectDispatcher") // This class is the injection point itself.
class DefaultDispatcherProvider @Inject constructor() : DispatcherProvider {
    override val main: CoroutineDispatcher get() = Dispatchers.Main
    override val io: CoroutineDispatcher get() = Dispatchers.IO
    override val default: CoroutineDispatcher get() = Dispatchers.Default

    override fun serial(name: String): CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1, name)
}

/**
 * Time sources. Wall time is for display and protocol timestamps only; ordering and timeouts use [monotonicNanos];
 * tamper checks for sealed items compare wall time against [bootElapsedMillis], which keeps counting in deep sleep.
 */
interface NookClock {
    fun nowEpochMillis(): Long

    fun monotonicNanos(): Long

    fun bootElapsedMillis(): Long
}

/** JVM clock. Android replaces [bootElapsedMillis] with the platform elapsed-realtime clock. */
open class SystemNookClock @Inject constructor() : NookClock {
    override fun nowEpochMillis(): Long = System.currentTimeMillis()

    override fun monotonicNanos(): Long = System.nanoTime()

    override fun bootElapsedMillis(): Long = System.nanoTime() / NANOS_PER_MILLI

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
    }
}

/** The only source of randomness in the app (ENGINEERING_STANDARDS.md section 7). */
interface SecureRandomSource {
    fun nextBytes(size: Int): ByteArray

    fun fill(target: ByteArray)

    fun nextLong(): Long

    /** Uniform in [0, bound). */
    fun nextLong(bound: Long): Long
}

/** Platform CSPRNG. Never seeded manually: on Android it reads the kernel entropy pool. */
class JvmSecureRandomSource @Inject constructor() : SecureRandomSource {
    private val random = SecureRandom()

    override fun nextBytes(size: Int): ByteArray {
        require(size in 0..MAX_REQUEST) { "Invariant: random request size out of range" }
        return ByteArray(size).also(random::nextBytes)
    }

    override fun fill(target: ByteArray) = random.nextBytes(target)

    override fun nextLong(): Long = random.nextLong()

    override fun nextLong(bound: Long): Long {
        require(bound > 0) { "Invariant: bound must be positive" }
        return random.nextLong(bound)
    }

    private companion object {
        const val MAX_REQUEST = 1 shl 20
    }
}
