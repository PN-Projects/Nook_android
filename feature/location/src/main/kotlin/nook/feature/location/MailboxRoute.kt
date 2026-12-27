package nook.feature.location

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import nook.core.common.error.ErrorCode
import nook.core.common.platform.NookClock
import nook.core.common.result.Outcome
import nook.core.protocol.location.LocationCodec
import nook.core.protocol.location.LocationId
import nook.core.protocol.location.LocationMessage
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.rtc.LocationMailbox
import nook.core.rtc.RetainedClear
import kotlin.math.ceil

/**
 * What the partner's last session announced about location's mailbox path (ADR-117), as this phone remembers it in
 * the setting row `location.partnerMailbox`.
 */
enum class PartnerReach(val stored: String) {
    /** The partner's Nook does not speak it (no Caps bit 33, or no bit 31): nothing goes, nothing is taken. */
    None("0"),

    /** It speaks it (bits 31 and 33): its mailbox updates are taken; its Companion Link was off, so none are sent. */
    Speaks("1"),

    /** It speaks it and its Companion Link was on (bit 24): this phone's updates may go to its mailbox. */
    Listens("2"),
    ;

    val accepts: Boolean get() = this != None

    companion object {
        /** From the partner's announced Caps bits. O(1). */
        fun of(features: Long): PartnerReach {
            val speaks = ProtocolFeatures.has(features, ProtocolFeatures.LOCATION) &&
                ProtocolFeatures.has(features, ProtocolFeatures.LOCATION_MAILBOX)
            return when {
                !speaks -> None
                ProtocolFeatures.has(features, ProtocolFeatures.ALERTS) -> Listens
                else -> Speaks
            }
        }

        /** Total: an unknown or missing row is [None]. */
        fun parse(text: String?): PartnerReach = entries.firstOrNull { it.stored == text } ?: None
    }
}

/**
 * Where the mailbox route keeps the clears it owes across a process death (ADR-117 amendment 2, security re-review M1):
 * the location ledger. Never called under the engine's lock.
 */
internal interface ClearJournal {
    /** Before a retained send: every topic that may hold a retained message once it is out. False refuses the send. */
    suspend fun planned(clears: List<RetainedClear>): Boolean

    /** After a clear: what is still owed (an entry no longer listed was cleared everywhere, or expired). */
    suspend fun settled(clears: List<RetainedClear>)

    /** Keeps nothing (tests of the route alone). */
    object None : ClearJournal {
        override suspend fun planned(clears: List<RetainedClear>): Boolean = true

        override suspend fun settled(clears: List<RetainedClear>) = Unit
    }
}

/**
 * The sending half of location's mailbox path (ADR-117): publishes the own share's updates and its Stop to the
 * partner's mailbox through [port], counts the updates of each UTC day for the sampling plan's daily allowance, and
 * owes the clearing of the retained update until every broker that may hold it took it.
 *
 * - **Decided by the engine.** Whether anything may be sent (its own share runs and its indicator shows, the person's
 *   switch is on, there is no session, and the partner's last session announced [PartnerReach.Listens]); this class
 *   only refuses when [port] is missing or the update's [Ticket] is stale.
 * - **Fenced (security re-review L2).** One publish, Stop or clear is on the wire at a time ([wire]). Each update goes
 *   with a [Ticket] taken before it was built; [end] invalidates every ticket taken before it, then waits for an update
 *   already on the wire, so nothing published under the ended share or path can reach a broker after its clear.
 * - **Kept across a process death (re-review M1).** Before every retained send, the topics it may leave a message on
 *   go to [journal] (the ledger) or the send is refused; after every clear, what is still owed does. The engine owes
 *   them again ([owe], and the port's own list) when it starts.
 * - **Retried.** A clear that fails is tried again by [clearIfOwed], after 5 seconds doubling to 5 minutes, and given
 *   up after [CLEAR_GIVE_UP_MILLIS]: by then every retained update has expired on its broker anyway (each is kept for
 *   at most the share's time left, a day at most). No clear is sent under a share that is publishing through the
 *   mailbox (it would remove its own latest update; the mailbox clears topics a send no longer uses before each send).
 *
 * O(1) state. Thread-safe (synchronized state; port calls under [wire], never under the engine's lock).
 */
internal class MailboxRoute(
    private val port: LocationMailbox?,
    private val clock: NookClock,
    private val journal: ClearJournal = ClearJournal.None,
) {
    /** One update, Stop or clear on the wire at a time (re-review L2). */
    private val wire = Mutex()

    /** Moves at every [end]: a [Ticket] taken before it is refused. */
    private var generation = 0L
    private var day = -1L
    private var sentToday = 0
    private var clearSince: Long? = null

    /** An update was published since the last [end]: one may be retained on a broker. */
    private var published = false

    /** Wall-clock end of the longest-kept update this process published; 0 when none. */
    private var retainedUntil = 0L
    private var clearAt = 0L
    private var clearBackoff = CLEAR_RETRY_MIN_MILLIS

    /** Leave to publish one update of [share], valid until the next [end]. */
    class Ticket internal constructor(val share: LocationId, internal val generation: Long) {
        override fun toString(): String = "Ticket(redacted)"
    }

    val present: Boolean get() = port != null

    private val changed = MutableStateFlow(0L)

    /** Moves whenever a clear becomes owed, so an idle engine wakes for it (re-review L-c). */
    val changes: StateFlow<Long> = changed.asStateFlow()

    /** Milliseconds until the owed clear's next attempt is due (0: now); null when none is owed. */
    @Synchronized
    fun nextClearIn(): Long? {
        if (clearSince == null) return null
        return (clearAt - clock.bootElapsedMillis()).coerceAtLeast(0L)
    }

    /** Mailbox updates sent so far in the current UTC day. */
    @Synchronized
    fun sentToday(): Int {
        roll()
        return sentToday
    }

    /** A ticket for one update of [share]: take it before the checks and the update, so an [end] in between wins. */
    @Synchronized
    fun open(share: LocationId): Ticket = Ticket(share, generation)

    /**
     * Seals and publishes [update], retained for its time left, under [ticket]. True when a broker took it. Refused
     * (false, nothing sent) when the ticket is for another share or an [end] came after it was taken. Counts as
     * published from the attempt on, whatever its outcome (a broker may have kept it even if the answer was lost), so
     * [end] clears.
     */
    suspend fun publish(update: LocationMessage.Update, ticket: Ticket): Boolean {
        val target = port ?: return false
        if (update.share != ticket.share) return false
        val payload = (LocationCodec.encode(update) as? Outcome.Success)?.value ?: return false
        val retain = ceil(update.remainingMillis / MILLIS_PER_SECOND).toLong().coerceAtLeast(1L)
        return try {
            wire.withLock {
                synchronized(this) {
                    // The share ended, or its path was turned off, after the ticket was taken: nothing more goes.
                    if (ticket.generation != generation) return@withLock false
                    published = true
                    retainedUntil = maxOf(retainedUntil, clock.nowEpochMillis() + retain * MILLIS_PER_SECOND.toLong())
                }
                // Once started, the publish runs to its answer (or the mailbox's own timeout) even if sampling stops:
                // an [end] waiting behind it then clears after it, never before (re-review L2).
                val sent = withContext(NonCancellable) {
                    retained(target) { keep -> target.publishUpdate(payload, clock.nowEpochMillis(), retain, keep) }
                }
                val taken = sent is Outcome.Success
                if (taken) {
                    synchronized(this) {
                        roll()
                        sentToday++
                    }
                }
                taken
            }
        } finally {
            payload.fill(0)
        }
    }

    /**
     * The share ended, or its mailbox path was turned off. Every ticket taken before now is refused, and an update
     * already on the wire is waited for (re-review L2). Then [stop], when given, is published once as the retained
     * message in place of the update (security review: a broker that misses the clear then hands out the Stop, never a
     * stale position), kept as long as the update it replaces could be: a day when this process published none (one
     * from an earlier process may be there). Best effort: the owed Stop of the live path and the deadline remain.
     * Finally whatever may be retained is owed a clear, tried now. True when nothing is owed afterwards.
     */
    suspend fun end(stop: LocationMessage.Stop? = null): Boolean {
        val target = port ?: return true
        synchronized(this) { generation++ }
        wire.withLock {
            if (stop != null) {
                owe()
                sendStop(target, stop)
            }
            synchronized(this) {
                if (published) {
                    published = false
                    retainedUntil = 0L
                    owe()
                }
            }
        }
        return clearIfOwed(now = true)
    }

    private suspend fun sendStop(target: LocationMailbox, stop: LocationMessage.Stop): Boolean {
        val payload = (LocationCodec.encode(stop) as? Outcome.Success)?.value ?: return false
        val now = clock.nowEpochMillis()
        val until = synchronized(this) { retainedUntil }
        val retain = if (until == 0L) {
            STOP_RETAIN_UNKNOWN_SECONDS
        } else {
            ceil((until - now) / MILLIS_PER_SECOND).toLong().coerceIn(1L, STOP_RETAIN_UNKNOWN_SECONDS)
        }
        return try {
            val sent = retained(target) { keep -> target.publishStop(payload, now, retain, keep) }
            if (sent is Outcome.Failure && sent.error.code in RETENTION_REFUSED) {
                // Its clear could not be kept for after a restart, so it is not retained; it still goes once, plain, so
                // a partner listening now hears it (security re-review N4).
                target.publishStop(payload, now, retainSeconds = null) { false } is Outcome.Success
            } else {
                sent is Outcome.Success
            }
        } finally {
            payload.fill(0)
        }
    }

    /**
     * One retained send through [send], whose topics go to [journal] first; then, if the mailbox owes a different set
     * of topics than the send planned (it clears those a send no longer uses before sending), the ledger is told what
     * is owed now, so it never keeps what was cleared nor misses what is owed (security re-review N2). Under [wire].
     */
    private suspend fun retained(
        target: LocationMailbox,
        send: suspend (keep: suspend (List<RetainedClear>) -> Boolean) -> Outcome<Unit>,
    ): Outcome<Unit> {
        var planned: Set<String>? = null
        val sent = send { clears ->
            planned = clears.mapTo(HashSet()) { it.topic }
            journal.planned(clears)
        }
        val owed = target.owedClears()
        if (planned != null && owed.mapTo(HashSet()) { it.topic } != planned) journal.settled(owed)
        return sent
    }

    /** A retained message may be on a broker (one from an earlier process, say): [clearIfOwed] clears it. */
    @Synchronized
    fun owe() {
        if (clearSince == null) clearSince = clock.bootElapsedMillis()
        clearAt = 0L
        clearBackoff = CLEAR_RETRY_MIN_MILLIS
        changed.value++
    }

    /** Whether a clear is owed now. */
    @Synchronized
    fun owed(): Boolean = clearSince != null

    /**
     * Clears the retained message if one is owed, no share is publishing through the mailbox, and its next attempt is
     * due ([now] forces it); what is still owed afterwards goes to the ledger. True when nothing is owed any more.
     */
    suspend fun clearIfOwed(now: Boolean = false): Boolean {
        val target = port ?: return true
        val boot = clock.bootElapsedMillis()
        val due = synchronized(this) {
            val since = clearSince ?: return true
            if (boot - since > CLEAR_GIVE_UP_MILLIS) {
                clearSince = null
                return true
            }
            !published && (now || boot >= clearAt)
        }
        if (!due) return false
        return wire.withLock {
            val cleared = target.clearRetained() is Outcome.Success
            journal.settled(target.owedClears())
            synchronized(this) {
                if (cleared) {
                    clearSince = null
                } else {
                    clearAt = boot + clearBackoff
                    clearBackoff = (clearBackoff * 2).coerceAtMost(CLEAR_RETRY_MAX_MILLIS)
                }
                clearSince == null
            }
        }
    }

    private fun roll() {
        val today = Math.floorDiv(clock.nowEpochMillis(), MILLIS_PER_DAY)
        if (today != day) {
            day = today
            sentToday = 0
        }
    }

    private companion object {
        const val MILLIS_PER_SECOND = 1_000.0
        const val MILLIS_PER_DAY = 24L * 60 * 60 * 1_000
        const val CLEAR_RETRY_MIN_MILLIS = 5_000L
        const val CLEAR_RETRY_MAX_MILLIS = 5 * 60_000L

        /** A retained Stop's life when this process published no update: as long as any broker keeps one (a day). */
        const val STOP_RETAIN_UNKNOWN_SECONDS = 24L * 60 * 60

        /** The mailbox refused to retain (the ledger could not keep the clear, or no room): sent plain instead. */
        val RETENTION_REFUSED = setOf(ErrorCode.STORAGE_IO, ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)

        /** Longer than any retained update lives on a broker (a day, HiveMqTransport's cap). */
        const val CLEAR_GIVE_UP_MILLIS = 25L * 60 * 60 * 1_000
    }
}
