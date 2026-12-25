package nook.feature.planner.countdown

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.chat.MessageId
import nook.core.protocol.shared.CollectionId
import nook.core.shared.Entry
import nook.core.shared.SharedEngine
import nook.core.shared.SharedType

/**
 * The planner's shared collection types (COUPLE_FEATURES.md section 2, PROTOCOL.md section 12.5). Identifiers are
 * stable forever: a phone that does not list a type is never sent its operations, so an older partner simply does
 * not see countdowns until it updates.
 */
object PlannerCollections {
    /** Countdowns and special dates: one collection per pairing. */
    const val COUNTDOWNS = 0x0201

    /** The one item type of [COUNTDOWNS]: a countdown, whose value is [CountdownCodec]'s bytes. */
    const val ITEM_COUNTDOWN = 1

    val countdowns: CollectionId = CollectionId.singleton(COUNTDOWNS)

    val countdownType: SharedType = SharedType(COUNTDOWNS, setOf(ITEM_COUNTDOWN))
}

/**
 * What the countdown list reads: the readable [entries], and [present], every present item counted (both phones'
 * and unreadable ones too), which is what [CountdownStore.add] checks against [CountdownLimits.MAX_COUNTDOWNS].
 */
class CountdownListing(val entries: List<Entry<Countdown>>, val present: Int) {
    /** True when [CountdownStore.add] would not refuse for the count. */
    val canAdd: Boolean get() = present < CountdownLimits.MAX_COUNTDOWNS
}

/**
 * Countdowns as an add-wins set of last-writer-wins registers over core:shared (CLAUDE.md rule 12, ADR-088): each
 * countdown is one item whose whole value is one register, so concurrent edits of one countdown resolve to the later
 * write (ties by author rank, PROTOCOL.md section 12.4), and an edit concurrent with a deletion keeps the countdown.
 * Operations ride the chat ratchet (rule 19); nothing here talks to the partner directly.
 *
 * Cost: reading is one bounded query of at most [CountdownLimits.MAX_SHOWN] items, O(n) to decode; a write is one
 * engine transaction. Local writes are serialized, so the count check before an add holds.
 */
class CountdownStore(private val engine: SharedEngine) {
    private val writes = Mutex()

    /** Readable countdowns and the present count; unreadable values (a newer version) are skipped, but counted. */
    val listing: Flow<CountdownListing> =
        engine.items(PlannerCollections.countdowns, CountdownLimits.MAX_SHOWN).map { items ->
            CountdownListing(
                entries = items.mapNotNull { item ->
                    item.value?.let(CountdownCodec::decode)?.let { Entry(item.id, it) }
                },
                present = items.size,
            )
        }

    /** Readable countdowns with their identifiers; unreadable values (a newer version) are skipped. */
    val countdowns: Flow<List<Entry<Countdown>>> = listing.map { it.entries }

    /**
     * A fresh identifier for a countdown not yet added. The editor takes one per editing session and passes it to
     * every attempt to [add], so a retry after a write that committed but was reported failed adds nothing twice.
     */
    fun newId(): MessageId = engine.newItemId()

    /** Adds a countdown under a fresh identifier; see the other [add]. */
    suspend fun add(countdown: Countdown): Outcome<MessageId> = add(newId(), countdown)

    /**
     * Adds a countdown as [id] and returns [id]. Idempotent: when [id] is already present (an earlier attempt that
     * committed although it was reported failed) nothing is written and the add succeeds. The limit counts every
     * present countdown, both phones' together (ADR-088 item 7): PLATFORM_RESOURCE_EXHAUSTED at
     * [CountdownLimits.MAX_COUNTDOWNS], STORAGE_LOCKED while locked, STORAGE_IO when storage does not answer within
     * [WRITE_TIMEOUT_MILLIS] (the write may still have committed; a retry with the same [id] is safe).
     */
    suspend fun add(id: MessageId, countdown: Countdown): Outcome<MessageId> = bounded {
        writes.withLock {
            val full =
                engine.items(PlannerCollections.countdowns, CountdownLimits.MAX_COUNTDOWNS).first().size >=
                    CountdownLimits.MAX_COUNTDOWNS
            val bytes = CountdownCodec.encode(countdown)
            var refused = false
            val written = engine.change(PlannerCollections.countdowns) {
                when {
                    item(id) != null -> Unit
                    full -> refused = true
                    else -> {
                        add(id, PlannerCollections.ITEM_COUNTDOWN)
                        setValue(id, bytes)
                    }
                }
            }
            when {
                written is Outcome.Failure -> written
                refused -> failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
                else -> Outcome.Success(id)
            }
        }
    }

    /**
     * Replaces a present countdown's value. Re-asserts presence, so an edit concurrent with the partner's deletion
     * keeps the countdown (add-wins). STORAGE_NOT_FOUND when it is no longer here.
     */
    suspend fun update(id: MessageId, countdown: Countdown): Outcome<Unit> = bounded {
        writes.withLock {
            val bytes = CountdownCodec.encode(countdown)
            var missing = false
            val written = engine.change(PlannerCollections.countdowns) {
                if (item(id) == null) {
                    missing = true
                } else {
                    add(id, PlannerCollections.ITEM_COUNTDOWN)
                    setValue(id, bytes)
                }
            }
            if (missing && written is Outcome.Success) failure(ErrorCode.STORAGE_NOT_FOUND) else written
        }
    }

    suspend fun remove(id: MessageId): Outcome<Unit> = bounded {
        writes.withLock { engine.change(PlannerCollections.countdowns) { remove(id) } }
    }

    private suspend fun <T> bounded(block: suspend () -> Outcome<T>): Outcome<T> =
        withTimeoutOrNull(WRITE_TIMEOUT_MILLIS) { block() } ?: failure(ErrorCode.STORAGE_IO)

    companion object {
        /** A write waits at most this long for the lock and storage. */
        const val WRITE_TIMEOUT_MILLIS = 10_000L
    }
}
