package nook.feature.planner.story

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
import java.time.LocalDate

/** Our story's shared collection (ADR-110, PROTOCOL.md section 12.5). Item-type set frozen at {1}. */
object StoryCollections {
    /** Our story (COUPLE_FEATURES.md D3, FR-LD-18). */
    const val STORY = 0x0205

    /** A milestone: [StoryCodec]'s bytes. */
    const val ITEM_MILESTONE = 1

    val story: CollectionId = CollectionId.singleton(STORY)

    val type: SharedType = SharedType(STORY, setOf(ITEM_MILESTONE))
}

/** The timeline, newest first, and every present milestone counted (unreadable ones too) for the bound. */
class StoryListing(val entries: List<Entry<Milestone>>, val present: Int) {
    val canAdd: Boolean get() = present < StoryLimits.MAX_ITEMS

    /** The suggested sources already in the story (on either phone), so neither phone offers them again. */
    val taken: Set<MilestoneSource> get() = entries.mapTo(HashSet()) { it.value.source } - MilestoneSource.Person
}

/** Where a page of the timeline ends: a milestone's day and identifier (keyset, never an offset). */
data class StoryCursor(val day: LocalDate, val id: MessageId) {
    override fun toString(): String = "StoryCursor(redacted)"
}

/**
 * Newest-first order and pagination of the timeline (ADR-110 item 6). Pages end at a key, not an index, so a
 * milestone added or removed above the end never shifts what is loaded: everything up to the cursor stays, and the
 * next page starts right after it.
 */
object StoryPages {
    /** Newest day first; on one day, the newer identifier first (identifiers start with their creation time). */
    val ORDER: Comparator<Entry<Milestone>> =
        compareByDescending<Entry<Milestone>> { it.value.day }.thenByDescending { it.id }

    /** O(n log n). */
    fun sorted(entries: List<Entry<Milestone>>): List<Entry<Milestone>> = entries.sortedWith(ORDER)

    /**
     * What is shown of [sorted] when pages were loaded up to [through] (null: only the first page): every milestone
     * up to and including the cursor's key, and at least [size]. O(log n + shown): a binary search for the cursor.
     */
    fun shown(sorted: List<Entry<Milestone>>, through: StoryCursor?, size: Int = StoryLimits.PAGE_SIZE): StoryPage {
        val end = if (through == null) 0 else upperBound(sorted, through)
        val count = maxOf(end, minOf(size, sorted.size))
        return StoryPage(sorted.subList(0, count), more = count < sorted.size)
    }

    /** The cursor that loads one more page after [page]: the key of the last milestone it would show. O(1). */
    fun nextCursor(sorted: List<Entry<Milestone>>, page: StoryPage, size: Int = StoryLimits.PAGE_SIZE): StoryCursor? {
        if (!page.more) return null
        val last = sorted[minOf(sorted.size, page.entries.size + size) - 1]
        return StoryCursor(last.value.day, last.id)
    }

    /** The number of milestones at or before [cursor] in [ORDER]. O(log n). */
    private fun upperBound(sorted: List<Entry<Milestone>>, cursor: StoryCursor): Int {
        var low = 0
        var high = sorted.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (atOrBefore(sorted[middle], cursor)) low = middle + 1 else high = middle
        }
        return low
    }

    private fun atOrBefore(entry: Entry<Milestone>, cursor: StoryCursor): Boolean {
        val byDay = entry.value.day.compareTo(cursor.day)
        return byDay > 0 || (byDay == 0 && entry.id >= cursor.id)
    }
}

/** One page of the timeline as shown, newest first; [more] when older milestones remain. */
class StoryPage(val entries: List<Entry<Milestone>>, val more: Boolean)

/**
 * Our story over core:shared (CLAUDE.md rule 12, ADR-110): an add-wins set of milestones, each one last-writer-wins
 * register (concurrent edits keep the later; an edit concurrent with a deletion keeps the milestone). Operations ride
 * the chat ratchet (rule 19). A read is one bounded query of at most [StoryLimits.MAX_SHOWN] items, O(n log n) to
 * decode and sort; a write is one engine transaction. Local writes are serialized.
 */
class StoryStore(private val engine: SharedEngine) {
    private val writes = Mutex()

    val listing: Flow<StoryListing> = engine.items(StoryCollections.story, StoryLimits.MAX_SHOWN).map { items ->
        val entries = items.mapNotNull { item ->
            item.value?.let(StoryCodec::decode)?.let { Entry(item.id, it) }
        }
        StoryListing(StoryPages.sorted(entries), items.size)
    }

    fun newId(): MessageId = engine.newItemId()

    /** Adds [milestone] as [id]; idempotent; PLATFORM_RESOURCE_EXHAUSTED at [StoryLimits.MAX_ITEMS] present. */
    suspend fun add(id: MessageId, milestone: Milestone): Outcome<MessageId> = bounded {
        val present = engine.items(StoryCollections.story, StoryLimits.MAX_SHOWN).first().size
        val bytes = StoryCodec.encode(milestone)
        var refused = false
        val written = engine.change(StoryCollections.story) {
            when {
                item(id) != null -> Unit
                present >= StoryLimits.MAX_ITEMS -> refused = true
                else -> {
                    add(id, StoryCollections.ITEM_MILESTONE)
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

    /** Replaces a present milestone, re-asserting presence. STORAGE_NOT_FOUND when it is gone. */
    suspend fun update(id: MessageId, milestone: Milestone): Outcome<Unit> = bounded {
        val bytes = StoryCodec.encode(milestone)
        var missing = false
        val written = engine.change(StoryCollections.story) {
            if (item(id) == null) {
                missing = true
            } else {
                add(id, StoryCollections.ITEM_MILESTONE)
                setValue(id, bytes)
            }
        }
        if (missing && written is Outcome.Success) failure(ErrorCode.STORAGE_NOT_FOUND) else written
    }

    suspend fun remove(id: MessageId): Outcome<Unit> = bounded {
        engine.change(StoryCollections.story) { remove(id) }
    }

    private suspend fun <T> bounded(block: suspend () -> Outcome<T>): Outcome<T> =
        withTimeoutOrNull(WRITE_TIMEOUT_MILLIS) { writes.withLock { block() } } ?: failure(ErrorCode.STORAGE_IO)

    companion object {
        const val WRITE_TIMEOUT_MILLIS = 10_000L
    }
}
