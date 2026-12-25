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

    /** Readable countdowns with their identifiers; unreadable values (a newer version) are skipped. */
    val countdowns: Flow<List<Entry<Countdown>>> =
        engine.items(PlannerCollections.countdowns, CountdownLimits.MAX_SHOWN).map { items ->
            items.mapNotNull { item ->
                item.value?.let(CountdownCodec::decode)?.let { Entry(item.id, it) }
            }
        }

    /**
     * Adds a countdown and returns its identifier. PLATFORM_RESOURCE_EXHAUSTED at [CountdownLimits.MAX_COUNTDOWNS],
     * STORAGE_LOCKED while locked, STORAGE_IO when storage does not answer within [WRITE_TIMEOUT_MILLIS].
     */
    suspend fun add(countdown: Countdown): Outcome<MessageId> = bounded {
        writes.withLock {
            val present = engine.items(PlannerCollections.countdowns, CountdownLimits.MAX_COUNTDOWNS).first().size
            if (present >= CountdownLimits.MAX_COUNTDOWNS) {
                return@withLock failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
            }
            val id = engine.newItemId()
            val bytes = CountdownCodec.encode(countdown)
            when (
                val written = engine.change(PlannerCollections.countdowns) {
                    add(id, PlannerCollections.ITEM_COUNTDOWN)
                    setValue(id, bytes)
                }
            ) {
                is Outcome.Failure -> written
                is Outcome.Success -> Outcome.Success(id)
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
