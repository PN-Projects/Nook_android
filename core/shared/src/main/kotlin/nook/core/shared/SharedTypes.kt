package nook.core.shared

import nook.core.protocol.shared.CollectionId
import nook.core.protocol.shared.SharedCodec

/**
 * A collection type a feature registers (COUPLE_FEATURES.md section 2): its identifier, which is stable forever, and
 * the item types its operations may carry. Built-in, read-only content is never a shared collection, so every
 * registered type is editable by both partners (PROTOCOL.md section 12.3).
 */
class SharedType(val id: Int, itemTypes: Set<Int>) {
    val itemTypes: Set<Int> = itemTypes.toSet()

    init {
        require(id in 1..CollectionId.MAX_TYPE) { "Invariant: collection type" }
        require(itemTypes.isNotEmpty() && itemTypes.all { it in 1..SharedCodec.MAX_ITEM_TYPE }) { "Invariant: types" }
    }
}

/** The collection types this build knows. The partner is sent only the types both phones know (summary). */
class SharedTypes(types: List<SharedType>) {
    private val byId: Map<Int, SharedType> = types.associateBy { it.id }

    init {
        require(byId.size == types.size) { "Invariant: one registration per type" }
        require(types.size <= SharedCodec.MAX_TYPES) { "Invariant: type count" }
    }

    val ids: List<Int> = byId.keys.sorted()

    operator fun get(id: Int): SharedType? = byId[id]
}

/**
 * Bounds of shared state (PROTOCOL.md section 12.3, ENGINEERING_STANDARDS: nothing unbounded). A partner that goes
 * past one stops syncing that collection for the session; this phone's own writes past one fail with
 * PLATFORM_RESOURCE_EXHAUSTED.
 */
object SharedLimits {
    /** Collections of both partners together. */
    const val MAX_COLLECTIONS = 1024

    /** Items of one collection, tombstones waiting for collection included. */
    const val MAX_ITEMS = 10_000

    /** Operations kept for one collection (compaction keeps this near the item count). */
    const val MAX_OPS = 50_000

    /** Operations one local change may write (an insert is three). */
    const val MAX_CHANGE_OPS = 64

    /** A partner's clock may run ahead of this phone's by this much in one step (honest use is far below it). */
    const val MAX_CLOCK_STEP = 1L shl 32

    /** Batches in flight to the partner before an acknowledgment is needed. */
    const val WINDOW = 4

    /** Partner operations applied per second at most (with a burst): a flood is paced, then fails the session. */
    const val OPS_PER_SECOND = 1000
    const val OPS_BURST = 2000

    /** Shared messages waiting to be processed; more means a sender ignoring the window (the session closes). */
    const val INBOX = 32

    /** Tombstoned items collected per pass, so one transaction stays short. */
    const val GC_BATCH = 64
}
