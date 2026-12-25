package nook.feature.watch.resume

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.NookClock
import nook.core.common.result.Outcome
import nook.core.crypto.DomainLabel
import nook.core.crypto.keystore.KeyedHash

/**
 * What names a film for its remembered position (ADR-105): its size and its content fingerprint (PROTOCOL.md section
 * 8.1), the same on both phones for the same file whatever it is called. The name is never part of it.
 */
class FilmIdentity(val sizeBytes: Long, fingerprint: ByteArray) {
    private val fingerprint = fingerprint.copyOf()

    init {
        require(this.fingerprint.size in 1..MAX_FINGERPRINT) { "Invariant: fingerprint size" }
    }

    /** size (u64, big-endian) || fingerprint length (u8) || fingerprint: unambiguous. */
    internal fun encoded(): ByteArray {
        val out = ByteArray(Long.SIZE_BYTES + 1 + fingerprint.size)
        for (i in 0 until Long.SIZE_BYTES) {
            out[i] = (sizeBytes ushr ((Long.SIZE_BYTES - 1 - i) * Byte.SIZE_BITS)).toByte()
        }
        out[Long.SIZE_BYTES] = fingerprint.size.toByte()
        fingerprint.copyInto(out, Long.SIZE_BYTES + 1)
        return out
    }

    override fun toString(): String = "FilmIdentity(redacted)"

    private companion object {
        const val MAX_FINGERPRINT = 255
    }
}

/** When a remembered position is worth offering (ADR-105). Pure. */
object ResumeRules {
    /** Under a minute in, starting over loses nothing. */
    const val MIN_POSITION_MILLIS = 60_000L

    /** In the last three minutes the film is as good as finished (credits). */
    const val END_MARGIN_MILLIS = 180_000L

    /** At most this many films are remembered; the least recently watched leaves first. */
    const val CAP = 50

    /** Whether [positionMillis] of a film [durationMillis] long is offered. An unknown duration is never offered. */
    fun offerable(positionMillis: Long, durationMillis: Long): Boolean =
        durationMillis > 0 && positionMillis >= MIN_POSITION_MILLIS &&
            positionMillis <= durationMillis - END_MARGIN_MILLIS
}

/**
 * One remembered position. [key] is the keyed name (`w1.` and 64 hex digits), never the film's name. No duration: a
 * film's exact length would name it next to the key (security review), and the offer rule was applied when it was
 * written ([ResumeRules.offerable]).
 */
class ResumeRow(val key: String, val positionMillis: Long, val watchedAtMillis: Long) {
    override fun toString(): String = "ResumeRow(redacted)"
}

/** Where rows live: the encrypted database's watch_progress table in the app, a map in tests. */
interface ResumeRows {
    suspend fun read(key: String): Outcome<ResumeRow?>

    /** Saves [row] and keeps only the [cap] most recently watched rows, in one transaction. */
    suspend fun save(row: ResumeRow, cap: Int): Outcome<Unit>

    suspend fun delete(key: String): Outcome<Unit>

    suspend fun clear(): Outcome<Unit>
}

/**
 * Resume where you left off (ADR-105): this phone remembers where films watched together stopped, locally only, in
 * the encrypted database. A film is named by a keyed hash ([KeyedHash], a non-exportable Keystore HMAC key) of its
 * [FilmIdentity], so the table holds no names, URIs, fingerprints or durations: a row is the keyed name, a position
 * and when it was watched. At most [ResumeRules.CAP] rows; the offer rule is applied when a position is written, and a
 * position that would not be offered (under a minute, or in the last three minutes) removes the film's row instead of
 * being stored, so the film's length is never kept. "Forget watch positions" deletes every row and the key, and drops
 * any write still to come from a session started before it ([generation]). Every operation is serialized, runs off the
 * main thread and fails soft (nothing offered, nothing saved): a remembered position is a convenience, never a reason
 * to stop a film.
 */
class WatchResume(
    private val hash: KeyedHash,
    private val rows: ResumeRows,
    private val clock: NookClock,
    private val dispatchers: DispatcherProvider,
) {
    private val lock = Mutex()

    /**
     * Bumped by every [forget], even one that fails: a write carrying an older value comes from a session started
     * before the Forget and is dropped, so a film still playing cannot quietly undo it. Written under [lock].
     */
    @Volatile
    var generation: Long = 0
        private set

    /**
     * The position to offer for [film], or null. The offer rule held when the row was written, so the row needs no
     * duration; a position under a minute (a row this phone never wrote) is never offered. O(1) database work.
     */
    suspend fun offerFor(film: FilmIdentity): Long? = lock.withLock {
        val key = keyOf(film) ?: return@withLock null
        val row = (rows.read(key) as? Outcome.Success)?.value ?: return@withLock null
        row.positionMillis.takeIf { it >= ResumeRules.MIN_POSITION_MILLIS }
    }

    /**
     * Remembers [positionMillis] of [film] ([durationMillis] long, checked here and never stored) as watched now; a
     * position that would not be offered forgets the film instead. A write from before the last [forget] ([since] older
     * than [generation]) does nothing. True when stored or removed. O(cap log cap) database work.
     */
    suspend fun remember(
        film: FilmIdentity,
        positionMillis: Long,
        durationMillis: Long,
        since: Long = generation,
    ): Boolean = lock.withLock {
        if (since != generation) return@withLock false
        val key = keyOf(film) ?: return@withLock false
        val outcome = if (ResumeRules.offerable(positionMillis, durationMillis)) {
            rows.save(ResumeRow(key, positionMillis, clock.nowEpochMillis()), ResumeRules.CAP)
        } else {
            rows.delete(key)
        }
        outcome is Outcome.Success
    }

    /** Deletes every remembered position, then the key that named them. True when both are gone. */
    suspend fun forget(): Boolean = lock.withLock {
        generation++
        if (rows.clear() !is Outcome.Success) return@withLock false
        withContext(dispatchers.io) { hash.destroy() } is Outcome.Success
    }

    private suspend fun keyOf(film: FilmIdentity): String? {
        val tag = withContext(dispatchers.io) { hash.tag(DomainLabel.WatchResume, film.encoded()) }
        val bytes = (tag as? Outcome.Success)?.value ?: return null
        return KEY_PREFIX + bytes.joinToString("") { HEX_FORMAT.format(it.toInt() and BYTE_MASK) }
    }

    companion object {
        /** Version of the keyed name; printable ASCII, as the archive's Watch record requires. */
        const val KEY_PREFIX = "w1."
        private const val HEX_FORMAT = "%02x"
        private const val BYTE_MASK = 0xFF
    }
}
