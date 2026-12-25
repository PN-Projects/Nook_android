package nook.feature.sealed

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import nook.core.common.error.ErrorCode
import nook.core.common.log.LogEvent
import nook.core.common.log.LogField
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.debug
import nook.core.common.platform.NookClock
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.chat.MessageId
import nook.core.protocol.sealed.RevealAt
import nook.core.protocol.sealed.SealedCodec
import nook.core.protocol.sealed.SealedLetter
import java.time.ZoneId

/** What the sealed screen says about the clock (calm, never alarming). */
enum class ClockNotice { None, Rewound, Ahead }

/** What the sealed screen shows. [loaded]: false while storage is locked or before the first pass. */
class SealedSnapshot(
    val loaded: Boolean,
    val received: List<ReceivedLetter>,
    val sent: List<SentLetter>,
    val clock: ClockNotice,
) {
    companion object {
        val EMPTY = SealedSnapshot(false, emptyList(), emptyList(), ClockNotice.None)
    }
}

/**
 * Arms the reveal alarm for the soonest of [upcoming] (wall instants), [now] being the trusted time. Called on every
 * pass; an implementation skips work when nothing changed.
 */
fun interface RevealScheduler {
    fun plan(upcoming: List<Long>, now: Long)
}

/** The content-neutral "Something for you" notification. */
interface RevealNotifier {
    fun announce()

    fun clear()

    /** Clears a posted notification once the person chose to hide Nook's notifications (security review L3). */
    fun clearIfHidden()
}

/**
 * The phone's sense of time for sealed letters: [clock] for wall and boot-elapsed time, Android's boot count (null
 * where unknown) and the current time zone (read on every pass, so a zone change shows within a minute).
 */
class PhoneTime(
    private val clock: NookClock,
    private val bootCount: () -> Int?,
    private val currentZone: () -> ZoneId,
) {
    fun read(): ClockReading = ClockReading(clock.nowEpochMillis(), clock.bootElapsedMillis(), bootCount())

    fun now(): Long = clock.nowEpochMillis()

    fun zone(): ZoneId = currentZone()
}

/** What may be sealed: the reveal time window (ADR-089). */
object SendWindow {
    /** At most about five years ahead. */
    const val MAX_AHEAD_MILLIS = 5L * 366 * 24 * 60 * 60 * 1000

    /** The widest zone offsets on Earth: UTC+14 and UTC-12. */
    private const val EAST_MILLIS = 14L * 60 * 60 * 1000
    private const val WEST_MILLIS = 12L * 60 * 60 * 1000
    private const val MILLIS_PER_MINUTE = 60_000L

    /**
     * A moment must be in the future. A local time must still be ahead somewhere on Earth, because the partner's zone
     * is not known here (if it has passed where they are, the letter opens as soon as it arrives). Both at most
     * [MAX_AHEAD_MILLIS] ahead. O(1).
     */
    fun accepts(at: RevealAt, now: Long): Boolean = when (at) {
        is RevealAt.Moment -> at.epochMillis > now && at.epochMillis - now <= MAX_AHEAD_MILLIS
        is RevealAt.LocalMinute ->
            at.minute in SealedCodec.MIN_LOCAL_MINUTE..SealedCodec.MAX_LOCAL_MINUTE &&
                at.minute * MILLIS_PER_MINUTE + WEST_MILLIS > now &&
                at.minute * MILLIS_PER_MINUTE - EAST_MILLIS - now <= MAX_AHEAD_MILLIS
    }
}

/**
 * Sealed letters on this phone (COUPLE_FEATURES.md C1, ADR-089). While content may be shown it re-evaluates the
 * letters whenever they change, at each letter's opening instant and at least once a minute: the clock guard's
 * verdict, the seal and reveal state machine, the records in the encrypted database, the reveal alarm and the
 * neutral notification. While storage is locked it does nothing, and the alarm armed last stays armed.
 *
 * One pass is O(n log n) for n ≤ [SealedCollection.MAX_LETTERS] letters, two setting reads and one write.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SealedReveals(
    private val box: LetterBox,
    private val store: SealedLocalStore,
    private val contentShown: StateFlow<Boolean>,
    private val time: PhoneTime,
    private val scheduler: RevealScheduler,
    private val notifier: RevealNotifier,
    private val scope: CoroutineScope,
    private val logger: NookLogger,
) {
    private val lock = Mutex()
    private val wakes = MutableStateFlow(0)
    private val snapshotState = MutableStateFlow(SealedSnapshot.EMPTY)

    /** The letters of the current pass; null while storage is locked. */
    @Volatile
    private var latest: List<Letter>? = null

    val state: StateFlow<SealedSnapshot> = snapshotState.asStateFlow()

    fun start() {
        scope.launch { run() }
    }

    /** Evaluates again now (the app came to the foreground, the screen opened). */
    fun refresh() {
        wakes.update { it + 1 }
    }

    /**
     * Seals [text] (trimmed) to open at [at]. PROTOCOL_INVALID_FIELD for empty text or a time outside
     * [SendWindow]; PROTOCOL_OVERSIZE for text over [SealedCodec.MAX_TEXT_BYTES]; PLATFORM_RESOURCE_EXHAUSTED with
     * [SealedCollection.MAX_OWN] letters already out; STORAGE_LOCKED while locked.
     */
    suspend fun send(text: String, at: RevealAt): Outcome<MessageId> {
        val body = text.trim()
        if (body.isEmpty() || !SendWindow.accepts(at, time.now())) {
            return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        }
        val letters = latest ?: return failure(ErrorCode.STORAGE_LOCKED)
        if (letters.count { !it.received } >= SealedCollection.MAX_OWN) {
            return failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
        }
        return box.put(SealedLetter(at, body))
    }

    /** Opens a ready letter: its text shows from now on. PROTOCOL_INVALID_FIELD for a letter that is not ready. */
    suspend fun open(id: MessageId): Outcome<Unit> = lock.withLock {
        val letters = latest ?: return@withLock failure(ErrorCode.STORAGE_LOCKED)
        // A letter whose moment has just come becomes ready first.
        evaluate(letters)
        val local = when (val loaded = store.load()) {
            is Outcome.Failure -> return@withLock loaded
            is Outcome.Success -> loaded.value
        }
        val opened = SealedLedger.open(local.records, id) ?: return@withLock failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        val saved = store.save(local.copy(records = opened))
        evaluate(letters)
        saved
    }

    /**
     * Removes a letter from this phone now and from the partner's at the next session: one this phone sent, at any
     * time (a take-back before its time; after it, the partner may already have read it, [SentLetter.mayBeOpen]), or
     * a received one once opened. STORAGE_NOT_FOUND for an unknown letter, PROTOCOL_INVALID_FIELD for a received
     * letter not opened yet.
     */
    suspend fun delete(id: MessageId): Outcome<Unit> {
        val letters = latest ?: return failure(ErrorCode.STORAGE_LOCKED)
        val letter = letters.firstOrNull { it.id == id } ?: return failure(ErrorCode.STORAGE_NOT_FOUND)
        if (letter.received) {
            val phase = snapshotState.value.received.firstOrNull { it.id == id }?.phase
            if (phase != LetterPhase.Opened) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        }
        return box.delete(id)
    }

    fun clearNotification() = notifier.clear()

    private suspend fun run() {
        contentShown.flatMapLatest { shown ->
            if (shown) combine(box.letters, wakes) { letters, _ -> letters } else flowOf(null)
        }.collectLatest { letters ->
            latest = letters
            if (letters == null) {
                snapshotState.value = SealedSnapshot.EMPTY
                return@collectLatest
            }
            while (true) {
                val wait = try {
                    lock.withLock { evaluate(letters) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (@Suppress("TooGenericExceptionCaught", "SwallowedException") fault: RuntimeException) {
                    // ENGINEERING_STANDARDS 2.10: logged by code only; the loop goes on rather than stop revealing.
                    logger.debug(TAG, FAULT) { listOf(LogField.Name("kind", Fault.Unexpected)) }
                    RETRY_MILLIS
                }
                delay(wait)
            }
        }
    }

    /** One pass over [letters]; how long to wait before the next. The caller holds [lock]. */
    private suspend fun evaluate(letters: List<Letter>): Long {
        // Content went away under this pass (a lock): touch nothing, so the armed alarm stays as it is.
        if (!contentShown.value) return MAX_WAIT_MILLIS
        val reading = time.read()
        val local = when (val loaded = store.load()) {
            is Outcome.Failure -> return retry(loaded)
            is Outcome.Success -> loaded.value
        }
        val (verdict, clockState) = ClockGuard.observe(local.clock, reading)
        val result = SealedLedger.evaluate(letters, local.records, verdict, time.zone())
        val saved = store.save(SealedLocalState(result.records, clockState))
        if (saved is Outcome.Failure) return retry(saved)
        val now = verdict.openBy ?: reading.wallMillis
        // Every pass: the alarm receiver rewrites the mirror while Nook is closed, so an in-memory "already planned"
        // could leave it wrong; the scheduler compares with the mirror itself (security review L2).
        scheduler.plan(result.upcoming, now)
        if (result.newlyReady > 0) notifier.announce()
        notifier.clearIfHidden()
        snapshotState.value = SealedSnapshot(true, result.received, result.sent, notice(verdict))
        val next = result.upcoming.firstOrNull()
        return if (next == null || verdict.openBy == null) {
            MAX_WAIT_MILLIS
        } else {
            (next - now).coerceIn(MIN_WAIT_MILLIS, MAX_WAIT_MILLIS)
        }
    }

    private fun retry(failed: Outcome.Failure): Long {
        logger.debug(TAG, STORE_FAILED) { listOf(LogField.Code("code", failed.error.code)) }
        return RETRY_MILLIS
    }

    private fun notice(verdict: ClockVerdict): ClockNotice = when (verdict) {
        is ClockVerdict.Trusted -> ClockNotice.None
        is ClockVerdict.Ahead -> ClockNotice.Ahead
        is ClockVerdict.Rewound -> ClockNotice.Rewound
    }

    private enum class Fault { Unexpected }

    private companion object {
        val TAG = LogTag.of("SealedReveals")
        val FAULT = LogEvent.of("sealed.fault")
        val STORE_FAILED = LogEvent.of("sealed.storeFailed")

        /** Passes run at least this often, so a clock change shows within a minute. */
        const val MAX_WAIT_MILLIS = 60_000L
        const val MIN_WAIT_MILLIS = 50L
        const val RETRY_MILLIS = 5_000L
    }
}
