package nook.core.shared

import nook.core.protocol.shared.CollectionId
import nook.core.protocol.shared.SharedCodec

/**
 * A collection type a feature registers (COUPLE_FEATURES.md section 2): its identifier, which is stable forever, and
 * the item types its operations may carry. Built-in, read-only content is never a shared collection, so every
 * registered type is editable by both partners (PROTOCOL.md section 12.3).
 *
 * [ownerWritten] marks a type whose items each phone writes only for its own person (a [PersonalRegister], such as
 * Two Skies): no item there is ever co-owned, so under a restore's shared hold this phone may still withdraw its own
 * share (ADR-103 amendment C). Every other type is co-edited and takes no write at all under the hold.
 */
class SharedType(val id: Int, itemTypes: Set<Int>, val ownerWritten: Boolean = false) {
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

    /** Collections the partner may create, so it can never take this phone's whole quota. */
    const val MAX_PARTNER_COLLECTIONS = MAX_COLLECTIONS / 2

    /** Stored size of every shared operation together: the shared tables can never fill the phone. */
    const val MAX_TOTAL_BYTES = 32L * 1024 * 1024

    /** Row overhead counted for each operation besides its value and position (keys, counters, index entries). */
    const val OP_OVERHEAD_BYTES = 96L

    /** Items of one collection, tombstones waiting for collection included. */
    const val MAX_ITEMS = 10_000

    /** Operations kept for one collection (compaction keeps this near the item count). */
    const val MAX_OPS = 50_000

    /**
     * Operations one item may keep after compaction from this phone's own writes (its unacknowledged ones cannot be
     * compacted yet: offline edits to one item stop here with a typed error). Bounds the work of applying one
     * operation.
     */
    const val MAX_ITEM_OPS = 256

    /**
     * The partner's operations are accepted up to this multiple of this phone's own limits. The two phones count
     * differently (each keeps its own unacknowledged operations and tombstones), so equal limits could refuse an
     * honest partner's operation, and the contiguous counters would then block the collection for good.
     */
    const val PARTNER_HEADROOM = 2

    /** Identifiers one [SharedEngine.lookup] may read. */
    const val MAX_LOOKUP = 256

    /** Operations one local change may write (an insert is three). */
    const val MAX_CHANGE_OPS = 64

    /** Batches in flight to the partner before an acknowledgment is needed. */
    const val WINDOW = 4

    /** Partner operations applied per second at most (with a burst): a flood is paced, then fails the session. */
    const val OPS_PER_SECOND = 1000
    const val OPS_BURST = 2000

    /** Shared messages waiting to be processed; more means a sender ignoring the window (the session closes). */
    const val INBOX = 32

    /** Tombstoned items collected per pass, so one transaction stays short. */
    const val GC_BATCH = 64

    /**
     * A session's sync restarts from fresh summaries when the partner's acknowledgments or summary stop for this long
     * (a message lost to a locked database or a restarted ratchet). Such watchdog restarts back off (1, 2, 4, 8, then
     * every 16 minutes) and are not counted. Restarts that come fast (asked for by the chat layer or caused by the
     * partner's summary) are at most [MAX_RESTARTS] in a row without progress: a complete summary, or an
     * acknowledgment that advances. Restarts while storage is locked are not counted: sync resumes once it unlocks.
     */
    const val STALL_MILLIS = 60_000L
    const val MAX_RESTARTS = 16

    /**
     * Tokens a restart the partner causes costs it, from the bucket its operations draw on (which a restart carries
     * over, never refills): about one a second at the steady rate (protocol review H2). A summary part costs one
     * token plus one per entry.
     */
    const val RESTART_COST = 1000

    /** Bytes of operations one session may send: twice the whole store, so restarts cannot multiply egress. */
    const val MAX_SESSION_SEND_BYTES = 2 * MAX_TOTAL_BYTES
}
