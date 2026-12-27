package nook.core.shared

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import nook.core.common.error.ErrorCode
import nook.core.common.log.LogEvent
import nook.core.common.log.LogField
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.debug
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.chat.MessageId
import nook.core.protocol.shared.CollectionId
import nook.core.protocol.shared.OpKind
import nook.core.protocol.shared.PositionKeys
import nook.core.protocol.shared.SharedCodec
import nook.core.protocol.shared.SharedMessage
import nook.core.protocol.shared.SummaryEntry
import nook.core.protocol.shared.WireOp
import nook.core.storage.db.RestoreKeys
import nook.core.storage.db.SharedAuthor
import nook.core.storage.db.SharedItemEntity
import nook.core.storage.db.SharedOpEntity
import nook.core.storage.db.SharedSettingKeys
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** What one send over the chat link did. Busy: try again shortly. Closed: the link is gone. */
enum class LinkSend { Sent, Busy, Closed }

/**
 * The chat ratchet as a transport for shared sync (ADR-066) and history checks (ADR-071), for one Nook session.
 * Implemented by feature:chat: payloads are sealed by the Double Ratchet inside the session's own channel encryption,
 * never under a static key.
 */
interface SharedLink {
    val epoch: Int

    /** This phone's author rank: 0 for the phone whose identity sorts lower (the session's offerer), else 1. */
    val rank: Int

    /** The partner's Caps feature bits in this session as known when the link came up; 0 when unknown. */
    val partnerFeatures: Long get() = 0L

    suspend fun send(payload: ByteArray): LinkSend

    /**
     * The partner's shared messages cannot be accepted ([security]: they can only come from a broken or hostile
     * peer).
     */
    fun abort(security: Boolean)

    /**
     * Own messages were put back in the outbox (a history repair, ADR-071): chat reads its outbox again from the
     * first identifier after [after]. Never blocks.
     */
    fun outboxChanged(after: String) {}

    /** Chat sends what waits now (a restore rewound its changes, ADR-072 amendment item 17). Never blocks. */
    fun flushNow() {}
}

/** What feature:chat hands to shared sync and history checks. Calls never block and never throw. */
interface SharedSyncPort {
    /** The ratchet is ready in a session where the partner speaks shared sync. Once per session. */
    fun linkUp(link: SharedLink)

    fun linkDown(epoch: Int)

    /** One authenticated Shared payload; false when too many wait (a sender ignoring the window: end the session). */
    fun receive(epoch: Int, payload: ByteArray): Boolean

    /**
     * Shared messages of this session may have been lost (a frame the chat could not open while storage was locked,
     * or a restarted ratchet): sync restarts from fresh summaries.
     */
    fun resync(epoch: Int)
}

/**
 * One present item as a feature sees it. [value] may be personal: never printed. [valueByPartner]: the current value
 * was written by the partner's phone (it arrived over the ratchet), not by this one; features that deliver from one
 * partner to the other (sealed letters, ADR-089) tell sent from received by it.
 */
class CollectionItem(
    val id: MessageId,
    val type: Int,
    value: ByteArray?,
    val position: String?,
    val valueByPartner: Boolean = false,
) {
    private val bytes: ByteArray? = value?.copyOf()

    val value: ByteArray? get() = bytes?.copyOf()

    override fun toString(): String = "CollectionItem($type, redacted)"
}

/** One item as [SharedEngine.lookup] found it by identifier. */
sealed interface ItemLookup {
    /** The item is present. */
    class Present(val item: CollectionItem) : ItemLookup {
        override fun toString(): String = "Present(redacted)"
    }

    /** The item was removed (by either phone) and its tombstone is still kept. */
    data object Removed : ItemLookup
}

/** The operations one local change may write; read [item] to see the effect of the ones before. */
interface SharedWriter {
    /** The item if present, else null. */
    fun item(id: MessageId): CollectionItem?

    fun add(id: MessageId, type: Int)

    fun remove(id: MessageId)

    fun setValue(id: MessageId, value: ByteArray)

    fun setPosition(id: MessageId, key: String)

    /** The smallest position key after [key] among present items, or null. O(log n). */
    fun positionAfter(key: String): String?
}

/**
 * The shared collections engine (M5A, PROTOCOL.md section 12, ADR-066). Local changes are written as operations and
 * materialized in one transaction ([change]); while a link is up, a single actor exchanges summaries, streams the
 * partner's missing operations in bounded, acknowledged batches, applies the partner's, and collects tombstones.
 *
 * Cost: a summary is O(c) for c collections; catching up is O(d + log n) for d missed operations (primary-key range
 * reads); applying one operation is O(k + log n) for the k operations its item keeps after compaction. Everything is
 * bounded by [SharedLimits].
 */
// The engine is the one place shared sync lives (rule 12): its protocol steps belong together.
@Suppress("TooManyFunctions", "LargeClass")
class SharedEngine(
    private val store: SharedStore,
    private val types: SharedTypes,
    private val random: SecureRandomSource,
    private val clock: NookClock,
    private val scope: CoroutineScope,
    private val logger: NookLogger? = null,
) : SharedSyncPort {
    private sealed interface Event {
        class Up(val link: SharedLink) : Event

        class Down(val epoch: Int) : Event

        class Inbound(val epoch: Int, val payload: ByteArray) : Event

        /** [request]: the request's number; a run opened after it already covers it. */
        class Resync(val epoch: Int, val request: Long) : Event

        /** A restore released the shared hold (ADR-103): a run halted by it starts again. */
        data object Released : Event

        /** The watchdog's heartbeat: restarts a stalled sync (see [SharedLimits.STALL_MILLIS]). */
        class Tick(val epoch: Int) : Event
    }

    /**
     * One run of sync over a session; actor-confined. A restart replaces it with a new run on the same link, which
     * carries over from [previous] the batch numbering (so a late acknowledgment never matches a new batch), the
     * partner's token bucket (so a restart never refills it) and the restart count ([counted]: this restart counts).
     */
    private inner class Sync(
        val link: SharedLink,
        previous: Sync? = null,
        counted: Boolean = true,
        stalled: Boolean = false,
    ) {
        /** The last resync request made before this run opened. */
        val opened = resyncRequests.get()
        var nextBatch: Long = previous?.nextBatch ?: 0
        var restarts: Int = previous?.let { it.restarts + if (counted) 1 else 0 } ?: 0

        /** Watchdog restarts in a row without progress: each doubles the wait before the next (up to 16 minutes). */
        var stalls: Int = previous?.let { it.stalls + if (stalled) 1 else 0 } ?: 0

        /** Bytes of operations sent on this link, across runs: bounded so restarts cannot multiply egress. */
        var sentBytes: Long = previous?.sentBytes ?: 0

        /** True once this run sent a summary flagged as an answer: it never sends a second. */
        var answered = false

        /** True while a summary of the partner's is being collected (its first part arrived, not yet its last). */
        var collecting = false

        var halted = false
        var haltCode: ErrorCode? = null

        /** Halted only by a restore's shared hold, so its release starts the run again (ADR-103). */
        var held = false
        var progressAt = clock.monotonicNanos()

        /** The partner's collection types: set when its summary is complete; nothing is sent before. */
        var partnerTypes: Set<Int>? = null
        val partnerEntries = HashMap<String, SummaryEntry>()
        var summaryParts = 0
        val sentThrough = HashMap<String, Long>()
        val dirty = LinkedHashSet<String>()

        /** Collections that stopped syncing in this session (divergence or a bound); the next session tries again. */
        val stopped = HashSet<String>()

        /** Batches sent and not yet acknowledged, with their operation counts: at most [SharedLimits.WINDOW]. */
        val inFlight = HashMap<Long, Int>()
        var tokens: Double = previous?.tokens ?: SharedLimits.OPS_BURST.toDouble()
        var refilledAt: Long = previous?.refilledAt ?: clock.monotonicNanos()
        var retry: Job? = null
        var watchdog: Job? = null
    }

    /** What a run sends first: a plain summary, a summary answering the partner's restart, or nothing. */
    private enum class Opening { SUMMARY, ANSWER, SILENT }

    /** A local change refused: the transaction rolls back. */
    private class Refused(val code: ErrorCode) : RuntimeException(null, null, false, false)

    private val events = Channel<Event>(SharedLimits.INBOX * 2)
    private val wakes = Channel<Unit>(Channel.CONFLATED)
    private val inboundPending = AtomicInteger(0)
    private val resyncRequests = AtomicLong(0)
    private val pendingResync = AtomicInteger(NO_EPOCH)

    /** The link whose first complete summary queued every collection for compaction (once per link, not per run). */
    private var swept: SharedLink? = null
    private val localDirty: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val gcQueue = LinkedHashSet<String>()
    private val gcCursor = HashMap<String, String>()
    private var sync: Sync? = null
    private var started = false

    private val releasesState = MutableStateFlow(0L)

    /**
     * Counts the restore releases of the shared hold in this process (ADR-103 amendment, security re-review M-1), and
     * the restores this phone starts giving (amendment C8): a feature whose write the hold refused decides again when
     * this changes, since writes (or its withdrawal) may be taken now.
     */
    val holdReleases: StateFlow<Long> = releasesState.asStateFlow()

    /** False once the actor has ended (it never should): the port then drops input rather than failing chat. */
    @Volatile
    private var alive = true

    /** Starts the actor. Call once. */
    fun start() {
        check(!started) { "Invariant: started once" }
        started = true
        scope.launch {
            try {
                while (true) {
                    select {
                        events.onReceive { safely { handle(it) } }
                        wakes.onReceive { safely { onWake() } }
                    }
                }
            } finally {
                // An Error escaped (security review L2): shared sync stops, chat must not be taken down with it.
                alive = false
            }
        }
    }

    private suspend fun safely(block: suspend () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // ENGINEERING_STANDARDS 2.10: a fault is logged by code only; the session's sync stops, the next one
            // starts from a fresh summary.
            logger?.debug(TAG, FAULT)
            sync?.halted = true
        }
    }

    // ---- Port (called by feature:chat) ------------------------------------------------------------------------------

    override fun linkUp(link: SharedLink) {
        if (events.trySend(Event.Up(link)).isFailure && alive) link.abort(security = false)
    }

    override fun linkDown(epoch: Int) {
        events.trySend(Event.Down(epoch))
    }

    override fun receive(epoch: Int, payload: ByteArray): Boolean {
        // Never answered by an acknowledgment, so the partner sends it again in a later session.
        if (!alive) return true
        if (inboundPending.incrementAndGet() > SharedLimits.INBOX) {
            inboundPending.decrementAndGet()
            return false
        }
        if (events.trySend(Event.Inbound(epoch, payload.copyOf())).isFailure) {
            inboundPending.decrementAndGet()
            return false
        }
        return true
    }

    /**
     * A restore released the shared hold (ADR-103): a run halted by it starts again in this session, counted as a
     * restart so the partner's summary is answered. Never blocks.
     */
    fun holdReleased() {
        events.trySend(Event.Released)
        releasesState.update { it + 1 }
    }

    /**
     * This phone starts giving a restore (ADR-103 amendment C8): owner-written features decide again, so a share
     * withdrawn while an earlier hold refused it is withdrawn before the export. Never blocks.
     */
    fun restoreStarted() {
        releasesState.update { it + 1 }
    }

    override fun resync(epoch: Int) {
        val request = resyncRequests.incrementAndGet()
        // Coalesced at the door (security review, second round, L1): one waiting request per session at a time.
        if (pendingResync.getAndSet(epoch) != epoch) events.trySend(Event.Resync(epoch, request))
    }

    // ---- Local changes ----------------------------------------------------------------------------------------------

    /** A new item identifier: sortable by creation time, 80 random bits. */
    fun newItemId(): MessageId = MessageId.of(clock.nowEpochMillis(), random.nextBytes(MessageId.SIZE - TIME_BYTES))

    /** A position key between two neighbours (null: list end); null at the key length limit. */
    fun positionBetween(before: String?, after: String?): String? =
        PositionKeys.between(before, after) { bound -> random.nextLong(bound.toLong()).toInt() }

    /**
     * Writes the operations [block] makes to [collection] in one transaction: all or none. PROTOCOL_UNKNOWN_TYPE for
     * an unregistered collection type, PROTOCOL_INVALID_FIELD for an item type the collection does not have or a
     * different type for an existing item, PROTOCOL_OVERSIZE for a value too large, PLATFORM_RESOURCE_EXHAUSTED at a
     * bound, STORAGE_LOCKED while locked. PEER_STATE_DIVERGED while a restore's shared hold stands, unless the change
     * only withdraws what this phone itself shared (see [LocalWriter]). On success the partner receives the operations
     * at once when a link is up, otherwise at the next session.
     *
     * PEER_NO_PARTNER without a verified partner (ADR-108 amendment 2): an operation written then would wait in the
     * log, which a new pairing does not clear, and go to whoever is paired next. [guard], when given, runs first inside
     * the same transaction and a false answer refuses the change with PROTOCOL_INVALID_FIELD, so a feature's check of
     * what it is about to write cannot go stale between its read and the write (for example the pairing a message
     * belongs to, compared with [pairingStamp]).
     */
    suspend fun change(
        collection: CollectionId,
        guard: ((SharedTx) -> Boolean)? = null,
        block: SharedWriter.() -> Unit,
    ): Outcome<Unit> {
        val type = types[collection.type] ?: return failure(ErrorCode.PROTOCOL_UNKNOWN_TYPE)
        val result = try {
            store.transaction { tx ->
                if (tx.pairingStamp() == null) throw Refused(ErrorCode.PEER_NO_PARTNER)
                if (guard != null && !guard(tx)) throw Refused(ErrorCode.PROTOCOL_INVALID_FIELD)
                val writer = LocalWriter(tx, collection, type)
                writer.block()
                writer.finish()
            }
        } catch (refused: Refused) {
            return failure(refused.code)
        }
        if (result is Outcome.Success && result.value) {
            localDirty += collection.text
            wakes.trySend(Unit)
        }
        return when (result) {
            is Outcome.Failure -> result
            is Outcome.Success -> Outcome.Success(Unit)
        }
    }

    /**
     * The verified partner's pairing as an opaque stamp ([SharedTx.pairingStamp]); null without one. A feature that
     * checks something of this pairing reads it first and passes `{ it.pairingStamp() == stamp }` to [change], so the
     * write is refused if the pairing changed in between. O(1).
     */
    suspend fun pairingStamp(): Outcome<String?> = store.transaction { it.pairingStamp() }

    /** Present items of [collection] in list order (position, then identifier), at most [limit]. */
    fun items(collection: CollectionId, limit: Int = SharedLimits.MAX_ITEMS): Flow<List<CollectionItem>> =
        store.visibleItems(collection.text, limit.coerceIn(1, SharedLimits.MAX_ITEMS)).map { rows ->
            rows.mapNotNull { it.toItem() }
        }

    /**
     * Present items of [collection] in list order, at most [limit], read once in a transaction (ADR-110 amendment).
     * Where [items] reads as empty behind the lock screen or after a database fault, this fails typed
     * (STORAGE_LOCKED, STORAGE_IO), so a caller that acts on the absence of an item (cancelling a reminder) never
     * mistakes a locked store for an empty collection. O(limit + log n). Writes nothing.
     */
    suspend fun readItems(
        collection: CollectionId,
        limit: Int = SharedLimits.MAX_ITEMS,
    ): Outcome<List<CollectionItem>> {
        val bounded = limit.coerceIn(1, SharedLimits.MAX_ITEMS)
        return store.transaction { tx -> tx.presentItems(collection.text, bounded).mapNotNull { it.toItem() } }
    }

    /**
     * Present items of [collection] in reverse list order, at most [limit]: for a collection without position keys,
     * the most recently created first (identifiers start with their creation time).
     */
    fun latestItems(collection: CollectionId, limit: Int = SharedLimits.MAX_ITEMS): Flow<List<CollectionItem>> =
        store.latestItems(collection.text, limit.coerceIn(1, SharedLimits.MAX_ITEMS)).map { rows ->
            rows.mapNotNull { it.toItem() }
        }

    /**
     * Items of [collection] by identifier, removed ones included while their tombstone is kept, so a feature can tell
     * "never here" (absent from the result, or a tombstone already collected) from "removed" without scanning a
     * capped list. One primary-key read per identifier: O(k log n) for k ≤ [SharedLimits.MAX_LOOKUP]. Writes nothing.
     * PLATFORM_RESOURCE_EXHAUSTED above the bound, STORAGE_LOCKED while locked.
     */
    suspend fun lookup(collection: CollectionId, ids: Collection<MessageId>): Outcome<Map<MessageId, ItemLookup>> {
        if (ids.size > SharedLimits.MAX_LOOKUP) return failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
        val text = collection.text
        return store.transaction { tx ->
            buildMap {
                ids.forEach { id ->
                    val row = tx.item(text, id.text) ?: return@forEach
                    put(id, if (row.deleted) ItemLookup.Removed else ItemLookup.Present(row.toItem(id)))
                }
            }
        }
    }

    private inner class LocalWriter(
        private val tx: SharedTx,
        private val collection: CollectionId,
        private val type: SharedType,
    ) : SharedWriter {
        private val text = collection.text

        /**
         * While a restore's shared hold stands, neither phone writes shared state (ADR-103 amendment, security review
         * M5): the halted sync would never send it, and on the new phone a later restore's import wipes it. The write
         * is refused, so the feature says it did not save instead of keeping it in silence. One kind of write is
         * taken, and only on the source of the restore: in an owner-written type ([SharedType.ownerWritten]),
         * removing an item only this phone added and whose current value this phone wrote, which only narrows what
         * this person shares (CLAUDE.md rule 11, ADR-103 amendments B1 and C). On the source a restore's export sends
         * the changed collection again (its fingerprint changed) or, once past it, live sync sends the removal after
         * the release. The requester takes nothing: its owners re-decide once the hold is released. "The source" is
         * the role the hold itself names, which outlives the restore's session, so a source that kept its hold can
         * still withdraw before a later restore exports again (ADR-103 amendment C8). A hold of an earlier build
         * ("1") names no role: it counts as the source's only with a positive marker (the restore's source key or its
         * swap time), so a held phone that is neither never qualifies (amendment C7).
         */
        private val hold = tx.setting(RestoreKeys.SHARED_HOLD)
        private val held = hold != null
        private val withdrawing = held && type.ownerWritten && tx.setting(RestoreKeys.REQUESTER) == null &&
            when (hold) {
                RestoreKeys.HOLD_SOURCE -> true
                RestoreKeys.HOLD_REQUESTER -> false
                else -> tx.setting(RestoreKeys.SOURCE) != null || tx.setting(RestoreKeys.SOURCE_SWAPPED_AT) != null
            }

        private val state = tx.collection(text)?.let(::CollectionState) ?: run {
            // Nothing to withdraw in a collection this phone does not have.
            if (held) throw Refused(ErrorCode.PEER_STATE_DIVERGED)
            if (tx.collectionCount() >= SharedLimits.MAX_COLLECTIONS) {
                throw Refused(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
            }
            CollectionState.empty(text, collection.type, SharedAuthor.MINE)
        }
        private val materializer = Materializer(tx, rank(tx))
        private val room = SharedLimits.MAX_TOTAL_BYTES - (tx.totalBytes() - state.bytes)
        private var written = 0

        override fun item(id: MessageId): CollectionItem? = tx.item(text, id.text)?.takeIf { !it.deleted }?.toItem()

        override fun add(id: MessageId, type: Int) {
            if (type !in this.type.itemTypes) throw Refused(ErrorCode.PROTOCOL_INVALID_FIELD)
            write(OpKind.Add, id, itemType = type)
        }

        override fun remove(id: MessageId) = write(OpKind.Remove, id)

        override fun setValue(id: MessageId, value: ByteArray) {
            if (value.size > SharedCodec.MAX_VALUE) throw Refused(ErrorCode.PROTOCOL_OVERSIZE)
            write(OpKind.SetValue, id, value = value.copyOf())
        }

        override fun positionAfter(key: String): String? = tx.positionAfter(text, key)

        override fun setPosition(id: MessageId, key: String) {
            if (!PositionKeys.isValid(key)) throw Refused(ErrorCode.PROTOCOL_INVALID_FIELD)
            write(OpKind.SetPosition, id, position = key)
        }

        @Suppress("ThrowsCount") // Each bound is its own typed refusal, and the change rolls back.
        private fun write(
            kind: OpKind,
            id: MessageId,
            itemType: Int = 0,
            value: ByteArray? = null,
            position: String? = null,
        ) {
            if (held && !(kind == OpKind.Remove && withdrawable(id))) throw Refused(ErrorCode.PEER_STATE_DIVERGED)
            val full = ++written > SharedLimits.MAX_CHANGE_OPS || state.opCount >= SharedLimits.MAX_OPS ||
                state.ownCounter >= SharedCodec.MAX_COUNTER || state.clock >= SharedCodec.MAX_CLOCK
            if (full) throw Refused(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
            val op = SharedOpEntity(
                collection = text, author = SharedAuthor.MINE, counter = state.ownCounter + 1, seen = state.held,
                clock = state.clock + 1, kind = kind.id, item = id.text, itemType = itemType, value = value,
                position = position,
            )
            val itemFull = (tx.item(text, id.text)?.ops ?: 0) >= SharedLimits.MAX_ITEM_OPS
            if (itemFull || state.bytes + op.storedSize() > room) throw Refused(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
            check(tx.insertOp(op)) { "Invariant: own counters are fresh" }
            state.added(op)
            state.ownCounter = op.counter
            state.clock = op.clock
            when (materializer.apply(state, op)) {
                Materializer.Result.Applied -> Unit
                Materializer.Result.TypeConflict -> throw Refused(ErrorCode.PROTOCOL_INVALID_FIELD)
                Materializer.Result.ItemLimit -> throw Refused(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
            }
        }

        /**
         * A present item only this phone added and whose current value this phone wrote: removing it withdraws only
         * this person's own share. A Remove clears every Add it has seen, the partner's included (Materializer), so an
         * item with a surviving partner Add is not this phone's to remove; neither is a value never written (clock 0)
         * or written by the partner (ADR-103 amendment C, M-A). Only ever on the source, in an owner-written type
         * ([withdrawing]). O(log n).
         */
        private fun withdrawable(id: MessageId): Boolean {
            if (!withdrawing) return false
            val row = tx.item(text, id.text) ?: return false
            val onlyMine = row.addPartner <= row.clearedPartner && row.addMine > row.clearedMine
            return !row.deleted && onlyMine && row.value != null && row.valueClock > 0 &&
                row.valueAuthor == SharedAuthor.MINE
        }

        /** True when anything was written. */
        fun finish(): Boolean {
            if (written > 0) tx.putCollection(state.toEntity())
            return written > 0
        }
    }

    private fun rank(tx: SharedTx): Int = tx.setting(SharedSettingKeys.RANK)?.toIntOrNull()?.takeIf { it in 0..1 } ?: 0

    /**
     * The session rank this pairing's stored [rank] belongs with: the same, unless a restore found the new phone's
     * identity sorting the other way (ADR-103), when the tie-break rank stays and the session rank is its opposite.
     */
    private fun linkRankOf(stored: Int, tx: SharedTx): Int =
        if (tx.setting(SharedSettingKeys.RANK_FLIP) != null) 1 - stored else stored

    // ---- Actor ------------------------------------------------------------------------------------------------------

    private suspend fun handle(event: Event) {
        when (event) {
            is Event.Up -> onUp(event.link)
            is Event.Down -> if (sync?.link?.epoch == event.epoch) drop()
            is Event.Inbound -> {
                inboundPending.decrementAndGet()
                val current = sync?.takeIf { it.link.epoch == event.epoch && !it.halted } ?: return
                onInbound(current, event.payload)
                sync?.takeIf { it.link === current.link }?.let { pump(it) }
            }
            // Requests queued together restart once: a run opened after a request already answers it.
            is Event.Resync -> {
                pendingResync.compareAndSet(event.epoch, NO_EPOCH)
                sync?.takeIf { it.link.epoch == event.epoch && event.request > it.opened && !it.halted }?.let {
                    // The partner can cause these (a frame that does not open), so it pays for them like for a
                    // summary-caused restart (security review, second round, M2).
                    consume(it, SharedLimits.RESTART_COST)
                    restart(it)
                }
            }
            is Event.Tick -> sync?.takeIf { it.link.epoch == event.epoch }?.let { onTick(it) }
            Event.Released -> sync?.takeIf { it.halted && it.held }?.let {
                val next = Sync(it.link, it)
                drop()
                begin(next, fresh = false)
            }
        }
    }

    /**
     * Restarts a sync that stopped making progress: a summary or acknowledgment the partner sent was lost, or this
     * phone's storage was locked. An honest partner answers within seconds, so [SharedLimits.STALL_MILLIS] without
     * progress means something was lost, never slowness.
     */
    private suspend fun onTick(current: Sync) {
        val elapsed = clock.monotonicNanos() - current.progressAt
        val locked = current.halted && current.haltCode == ErrorCode.STORAGE_LOCKED
        if (locked && elapsed > SharedLimits.STALL_MILLIS * NANOS_PER_MILLI) return restart(current, counted = false)
        // A partner that stays silent (its storage locked, say) is asked again after 1, 2, 4, 8 and then every 16
        // minutes: never given up on within the session, never asked often (security review, second round, L4).
        // These restarts do not count towards the bound, which is for restarts that come fast.
        val wait = SharedLimits.STALL_MILLIS * NANOS_PER_MILLI shl minOf(current.stalls, MAX_STALL_DOUBLINGS)
        val waiting = current.partnerTypes == null || current.inFlight.isNotEmpty()
        if (!current.halted && waiting && elapsed > wait) restart(current, counted = false, stalled = true)
    }

    private suspend fun onWake() {
        sync?.let { pump(it) }
        collectQueued()
    }

    private fun drop() {
        sync?.retry?.cancel()
        sync?.watchdog?.cancel()
        sync = null
    }

    private suspend fun onUp(link: SharedLink) {
        drop()
        begin(Sync(link), fresh = true)
    }

    /**
     * A fresh run over the same link: both phones send summaries again and resend from what the other holds (repeats
     * are recognised by counter). At most [SharedLimits.MAX_RESTARTS] in a row without progress; restarts the partner
     * causes are paid for from its token bucket. A run halted because storage was locked restarts without counting,
     * so a long lock never ends sync for the session (protocol review H1).
     */
    private suspend fun restart(
        current: Sync,
        opening: Opening = Opening.SUMMARY,
        counted: Boolean = true,
        stalled: Boolean = false,
    ) {
        val locked = current.haltCode == ErrorCode.STORAGE_LOCKED
        // A halt is final for the session (fail closed), except a locked database, which unlocks (second round, M1).
        if (current.halted && !locked) return
        if (counted && !locked && current.restarts >= SharedLimits.MAX_RESTARTS) {
            return halt(current, ErrorCode.PEER_STATE_DIVERGED)
        }
        val next = Sync(current.link, current, counted = counted && !locked, stalled = stalled)
        drop()
        begin(next, fresh = false, opening)
    }

    /**
     * [fresh]: the session's first run, which may record the pairing's rank; a restart only checks it. [opening]: what
     * the run sends first.
     */
    private suspend fun begin(current: Sync, fresh: Boolean, opening: Opening = Opening.SUMMARY) {
        sync = current
        current.answered = opening == Opening.ANSWER
        current.watchdog = scope.launch {
            while (true) {
                delay(SharedLimits.STALL_MILLIS / 2)
                events.trySend(Event.Tick(current.link.epoch))
            }
        }
        val link = current.link
        // After a partner-assisted restore shared sync is held on both phones until shared restore exists (ADR-072
        // item 10): the restored phone's new counters would collide with its old operations, and its rank may differ.
        // Halted, the run sends nothing and drops what arrives, so nothing is lost or corrupted meanwhile.
        when (val held = store.transaction { tx -> tx.setting(RestoreKeys.SHARED_HOLD) != null }) {
            is Outcome.Failure -> return halt(current, held.error.code)
            is Outcome.Success -> if (held.value) {
                halt(current, ErrorCode.PEER_STATE_DIVERGED)
                current.held = true
                return
            }
        }
        // The rank is the pairing's (identity order): stored once, and it can never change within one pairing. A
        // restart never stores it: a rank wiped by a pairing reset under this session stays wiped (security review M2).
        val stored = store.transaction { tx ->
            tx.setting(SharedSettingKeys.RANK)?.toIntOrNull().also {
                if (it == null && fresh) tx.putSetting(SharedSettingKeys.RANK, link.rank.toString())
            }?.let { linkRankOf(it, tx) }
        }
        val known = when (stored) {
            is Outcome.Failure -> return halt(current, stored.error.code)
            is Outcome.Success -> stored.value ?: link.rank.takeIf { fresh }
        }
        if (known != link.rank) return halt(current, ErrorCode.PEER_STATE_DIVERGED)
        if (opening != Opening.SILENT) sendSummary(current, answer = opening == Opening.ANSWER)
    }

    private fun halt(current: Sync, code: ErrorCode) {
        // The first reason stands: a later lock must not turn a final halt into one the watchdog revives.
        if (current.halted) return
        current.halted = true
        current.haltCode = code
        logger?.debug(TAG, HALTED) { listOf(LogField.Code("code", code)) }
    }

    private fun stop(current: Sync, collection: String, code: ErrorCode) {
        current.dirty.remove(collection)
        // Bounded like everything a peer can grow (security review M1): past the collection limit, all sync stops.
        if (collection !in current.stopped && current.stopped.size >= SharedLimits.MAX_COLLECTIONS) {
            return halt(current, code)
        }
        // Logged for the first few only, so a run that stops many collections cannot flood the log.
        if (current.stopped.add(collection) && current.stopped.size <= LOGGED_STOPS) {
            logger?.debug(TAG, STOPPED) { listOf(LogField.Code("code", code)) }
        }
    }

    /** This phone's summary, in pages of [SharedCodec.MAX_SUMMARY_ENTRIES] collections. O(c). */
    private suspend fun sendSummary(current: Sync, answer: Boolean) {
        var after = ""
        while (sync === current && !current.halted) {
            val read = store.transaction { it.collectionsAfter(after, SharedCodec.MAX_SUMMARY_ENTRIES) }
            val page = when (read) {
                is Outcome.Failure -> return halt(current, read.error.code)
                is Outcome.Success -> read.value
            }
            val entries = page.mapNotNull { row ->
                CollectionId.parse(row.collection)?.let { SummaryEntry(it, row.held, row.ownCounter) }
            }
            val last = page.size < SharedCodec.MAX_SUMMARY_ENTRIES
            val message = SharedMessage.Summary(types.ids, entries, last, answer, first = after.isEmpty())
            val payload = SharedCodec.encode(message)
            // Summaries count towards the session's egress cap too.
            if (current.sentBytes + payload.size > SharedLimits.MAX_SESSION_SEND_BYTES) {
                return halt(current, ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
            }
            current.sentBytes += payload.size
            if (!sendPatiently(current, payload)) return
            if (last) return
            after = page.last().collection
        }
    }

    /** Sends, waiting out a full channel (the summary must arrive whole). False when the link is gone. */
    private suspend fun sendPatiently(current: Sync, payload: ByteArray): Boolean {
        var wait = BUSY_RETRY_MILLIS
        while (sync === current) {
            when (current.link.send(payload)) {
                LinkSend.Sent -> return true
                LinkSend.Closed -> return false
                LinkSend.Busy -> {
                    delay(wait)
                    wait = minOf(wait * 2, MAX_BUSY_WAIT_MILLIS)
                }
            }
        }
        return false
    }

    private suspend fun onInbound(current: Sync, payload: ByteArray) {
        val message = when (val decoded = SharedCodec.decode(payload)) {
            is Outcome.Failure -> {
                // Authenticated by the ratchet, yet malformed: only a broken or hostile peer sends this.
                halt(current, decoded.error.code)
                current.link.abort(security = true)
                return
            }
            is Outcome.Success -> decoded.value
        }
        when (message) {
            is SharedMessage.Summary -> {
                consume(current, 1 + message.entries.size)
                onSummaryMessage(current, message)
            }
            is SharedMessage.Ops -> onOps(current, message)
            is SharedMessage.Ack -> {
                consume(current, 1)
                onAck(current, message)
            }
        }
    }

    // ---- Summaries --------------------------------------------------------------------------------------------------

    /**
     * A summary after a complete one means the partner restarted its run: this phone restarts too and answers with its
     * own summary, or restarts silently when the summary is itself an answer (the partner has this phone's summary of
     * the new run already). A first plain summary in a run that is itself a restart is answered as well, since the
     * partner's run may have started after this phone's summary went out. An answer never draws an answer, so two
     * restarts that cross end after one exchange (no ping-pong).
     */
    private suspend fun onSummaryMessage(current: Sync, message: SharedMessage.Summary) {
        val target = if (current.partnerTypes != null) {
            // A stray later part of a summary this run already completed or never began: nothing to do.
            if (!message.first) return
            // The partner pays for the restart it causes (protocol review H2).
            consume(current, SharedLimits.RESTART_COST)
            restart(current, if (message.answer) Opening.SILENT else Opening.ANSWER)
            sync?.takeIf { it.link === current.link && !it.halted } ?: return
        } else {
            current
        }
        // Parts belong to one summary (protocol review M3): a first part drops what an earlier one left behind, and a
        // later part counts only after a first part in this run.
        if (message.first) {
            target.partnerEntries.clear()
            target.summaryParts = 0
            target.collecting = true
        } else if (!target.collecting) {
            return
        }
        val restarted = target.restarts > 0
        onSummary(target, message)
        val answer = target === current && restarted && !current.answered && !message.answer && message.last
        if (answer && sync === current && !current.halted) {
            current.answered = true
            sendSummary(current, answer = true)
        }
    }

    private suspend fun onSummary(current: Sync, summary: SharedMessage.Summary) {
        // At most enough pages for every collection.
        if (++current.summaryParts > MAX_SUMMARY_PARTS) {
            return halt(current, ErrorCode.PROTOCOL_INVALID_FIELD)
        }
        for (entry in summary.entries) {
            if (current.partnerEntries.put(entry.collection.text, entry) != null ||
                current.partnerEntries.size > SharedLimits.MAX_COLLECTIONS
            ) {
                return halt(current, ErrorCode.PROTOCOL_INVALID_FIELD)
            }
        }
        if (!summary.last) return
        current.collecting = false
        val partnerTypes = summary.types.toSet()
        current.partnerTypes = partnerTypes
        current.progressAt = clock.monotonicNanos()
        // Not the watchdog's backoff: only an advancing Ack resets that, so a partner that answers summaries but never
        // acknowledges is still asked ever more rarely.
        current.restarts = 0
        val advanced = ArrayList<String>()
        val sweep = swept !== current.link
        var after = ""
        while (true) {
            val page = when (val read = store.transaction { tx -> reconcile(tx, current, after, advanced, sweep) }) {
                is Outcome.Failure -> return halt(current, read.error.code)
                is Outcome.Success -> read.value
            }
            if (current.halted) return
            if (page.isEmpty()) break
            after = page.last()
        }
        // Only a sweep that went through every page counts for the session.
        swept = current.link
        // The partner has collections this phone has none of, yet holds operations of this phone's: lost data here.
        current.partnerEntries.values.filter { it.held > 0 && it.collection.text !in current.sentThrough }
            .forEach { stop(current, it.collection.text, ErrorCode.PEER_STATE_DIVERGED) }
        current.partnerEntries.clear()
        gcQueue += advanced
        advanced.forEach(gcCursor::remove)
        wakes.trySend(Unit)
    }

    /**
     * Compares one page of this phone's collections with the partner's summary: records what the partner holds,
     * marks what it lacks for sending, and stops collections whose two copies disagree (one phone lost data: a restore
     * matter, HISTORY_AND_RESTORE.md). Returns the page's keys.
     */
    private fun reconcile(
        tx: SharedTx,
        current: Sync,
        after: String,
        advanced: MutableList<String>,
        sweep: Boolean,
    ): List<String> {
        val page = tx.collectionsAfter(after, SharedCodec.MAX_SUMMARY_ENTRIES)
        val partnerTypes = current.partnerTypes.orEmpty()
        for (row in page) {
            val entry = current.partnerEntries[row.collection]
            val held = entry?.held ?: 0
            val own = entry?.own ?: 0
            // The partner holds what it wrote and at least what it had seen of this phone's when writing.
            val impossible = held > row.ownCounter || held < row.acked
            if (impossible || own < row.held || held < row.partnerSeen) {
                stop(current, row.collection, ErrorCode.PEER_STATE_DIVERGED)
                continue
            }
            current.sentThrough[row.collection] = held
            if (held > row.acked) tx.putCollection(row.copy(acked = held))
            // Every collection gets one compaction pass per session (queued passes do not survive a process death),
            // and later runs queue only what the partner newly holds (security review, second round, M3).
            if (sweep || held > row.acked) advanced += row.collection
            if (row.ownCounter > held && row.type in partnerTypes && types[row.type] != null) {
                current.dirty += row.collection
            }
        }
        return page.map { it.collection }
    }

    // ---- Operations -------------------------------------------------------------------------------------------------

    private class Applied(val entry: SummaryEntry, val error: ErrorCode?)

    private suspend fun onOps(current: Sync, message: SharedMessage.Ops) {
        val collection = message.collection
        val type = types[collection.type]
        consume(current, message.ops.size)
        // Before the partner's summary is complete: sent by the partner's previous run, before a restart this phone
        // began. Ignored without an acknowledgment (the partner sends it again from what this phone holds).
        if (current.partnerTypes == null) return
        // A type this phone never announced: an honest partner never sends it, so sync ends for the session without
        // recording anything per collection (security review M1).
        if (type == null) return halt(current, ErrorCode.PROTOCOL_INVALID_FIELD)
        if (collection.text in current.stopped) return acknowledge(current, message.batch, collection)
        val sent = current.sentThrough[collection.text] ?: 0
        val result = store.transaction { tx ->
            applyPartner(tx, current.link.rank, sent, collection, type, message.ops)
        }
        val applied = when (result) {
            is Outcome.Failure -> return halt(current, result.error.code)
            // The pairing was reset under this session: nothing from it may be stored (security review M2).
            is Outcome.Success -> result.value ?: return halt(current, ErrorCode.PEER_REVOKED)
        }
        applied.error?.let { stop(current, collection.text, it) }
        send(current, SharedMessage.Ack(message.batch, applied.entry))
    }

    private suspend fun acknowledge(current: Sync, batch: Long, collection: CollectionId) {
        val row = (store.transaction { it.collection(collection.text) } as? Outcome.Success)?.value
        send(current, SharedMessage.Ack(batch, SummaryEntry(collection, row?.held ?: 0, row?.ownCounter ?: 0)))
    }

    /**
     * Applies the partner's operations in counter order, each validated before it is stored (PROTOCOL.md section
     * 12.3). A repeat must be byte-identical to what was stored (else the partner equivocates); a gap, a causal
     * context naming operations this phone never sent, a clock that is impossible for an honest Lamport clock, an
     * unknown item type or a bound stops the collection for this session. What was applied before the problem
     * commits. Null when this session's pairing is gone (the rank it stored was wiped): nothing is written.
     */
    @Suppress("LongParameterList")
    private fun applyPartner(
        tx: SharedTx,
        linkRank: Int,
        sent: Long,
        collection: CollectionId,
        type: SharedType,
        ops: List<WireOp>,
    ): Applied? {
        if (tx.setting(SharedSettingKeys.RANK)?.toIntOrNull()?.let { linkRankOf(it, tx) } != linkRank) return null
        val text = collection.text
        // A batch is the sender's operations in counter order without gaps (repeats included).
        if (ops.zipWithNext().any { (a, b) -> b.counter != a.counter + 1 }) {
            return Applied(SummaryEntry(collection, 0, 0), ErrorCode.PEER_STATE_DIVERGED)
        }
        val existing = tx.collection(text)
        val state = existing?.let(::CollectionState) ?: run {
            val full = tx.collectionCount() >= SharedLimits.MAX_COLLECTIONS ||
                tx.partnerCollectionCount() >= SharedLimits.MAX_PARTNER_COLLECTIONS
            if (full) return Applied(SummaryEntry(collection, 0, 0), ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
            CollectionState.empty(text, collection.type, SharedAuthor.PARTNER)
        }
        val limits = Bounds(
            sent = maxOf(sent, state.acked),
            room = SharedLimits.MAX_TOTAL_BYTES - (tx.totalBytes() - state.bytes),
        )
        // The pairing's tie-break rank, which a restore may have kept apart from the session's (ADR-103).
        val materializer = Materializer(tx, rank(tx), SharedLimits.MAX_ITEMS * SharedLimits.PARTNER_HEADROOM)
        var error: ErrorCode? = null
        for (op in ops) {
            error = applyOne(tx, materializer, state, type, limits, op)
            if (error != null) break
        }
        // A collection is created only by an operation it accepted, so refused input leaves no row behind.
        if (existing != null || state.held > 0) tx.putCollection(state.toEntity())
        return Applied(SummaryEntry(collection, state.held, state.ownCounter), error)
    }

    /** What a partner batch may reach: this phone's operations the partner can have seen, and the storage left. */
    private class Bounds(val sent: Long, val room: Long)

    /** One partner operation: null when applied (or an identical repeat), else why the collection stops. */
    @Suppress("LongParameterList")
    private fun applyOne(
        tx: SharedTx,
        materializer: Materializer,
        state: CollectionState,
        type: SharedType,
        limits: Bounds,
        op: WireOp,
    ): ErrorCode? {
        val text = state.collection
        if (op.counter <= state.held) {
            val stored = tx.op(text, SharedAuthor.PARTNER, op.counter)
            return if (stored != null && !stored.toWire().sameAs(op)) ErrorCode.PEER_STATE_DIVERGED else null
        }
        validate(state, type, limits, op)?.let { return it }
        val entity = op.toEntity(text, SharedAuthor.PARTNER)
        val full = state.bytes + entity.storedSize() > limits.room ||
            (tx.item(text, entity.item)?.ops ?: 0) >= SharedLimits.MAX_ITEM_OPS * SharedLimits.PARTNER_HEADROOM
        if (full) return ErrorCode.PLATFORM_RESOURCE_EXHAUSTED
        check(tx.insertOp(entity)) { "Invariant: partner counters above held are fresh" }
        state.added(entity)
        val refused = when (materializer.apply(state, entity)) {
            Materializer.Result.Applied -> null
            Materializer.Result.TypeConflict -> ErrorCode.PROTOCOL_INVALID_FIELD
            Materializer.Result.ItemLimit -> ErrorCode.PLATFORM_RESOURCE_EXHAUSTED
        }
        if (refused != null) {
            tx.deleteOp(text, SharedAuthor.PARTNER, op.counter)
            state.removed(entity)
            return refused
        }
        state.held = op.counter
        state.partnerSeen = op.seen
        state.partnerClock = op.clock
        state.clock = maxOf(state.clock, op.clock)
        return null
    }

    private fun validate(state: CollectionState, type: SharedType, limits: Bounds, op: WireOp): ErrorCode? = when {
        op.counter != state.held + 1 -> ErrorCode.PEER_STATE_DIVERGED
        // The partner cannot have seen operations this phone never sent it, and what it has seen never shrinks.
        op.seen > limits.sent || op.seen < state.partnerSeen -> ErrorCode.PEER_STATE_DIVERGED
        // An honest author's clock rises with each of its operations, and is at most one above every clock it had
        // seen, all of which this phone holds (the partner's earlier operations, and this phone's own). So a clock is
        // never more than one ahead of this phone's: this keeps every clock far below its limit and compaction exact
        // (security review H1 and M3, protocol review M2).
        op.clock <= state.partnerClock || op.clock > state.clock + 1 -> ErrorCode.PEER_STATE_DIVERGED
        op.kind == OpKind.Add && op.itemType !in type.itemTypes -> ErrorCode.PROTOCOL_INVALID_FIELD
        state.opCount >= SharedLimits.MAX_OPS * SharedLimits.PARTNER_HEADROOM -> ErrorCode.PLATFORM_RESOURCE_EXHAUSTED
        else -> null
    }

    /** Token bucket over the partner's operations: a flood is paced here, and backs up into the bounded inbox. */
    private suspend fun consume(current: Sync, count: Int) {
        fun refill() {
            val now = clock.monotonicNanos()
            val earned = (now - current.refilledAt).coerceAtLeast(0) / NANOS_PER_SECOND * SharedLimits.OPS_PER_SECOND
            current.tokens = minOf(SharedLimits.OPS_BURST.toDouble(), current.tokens + earned)
            current.refilledAt = now
        }
        refill()
        if (current.tokens < count) {
            delay(((count - current.tokens) / SharedLimits.OPS_PER_SECOND * MILLIS_PER_SECOND).toLong() + 1)
            refill()
        }
        current.tokens -= count
    }

    private suspend fun onAck(current: Sync, ack: SharedMessage.Ack) {
        // Only an acknowledgment of a batch of this run counts, and once (protocol review H1).
        val ops = current.inFlight.remove(ack.batch) ?: return
        // The partner pays for what it makes this phone send (security review, second round, M4).
        consume(current, ops)
        val text = ack.entry.collection.text
        val outcome = store.transaction { tx ->
            val row = tx.collection(text) ?: return@transaction false
            when {
                ack.entry.held > row.ownCounter || ack.entry.own < row.held -> null
                ack.entry.held > row.acked -> {
                    tx.putCollection(row.copy(acked = ack.entry.held))
                    true
                }
                else -> false
            }
        }
        when ((outcome as? Outcome.Success)?.value) {
            null -> if (outcome is Outcome.Success) stop(current, text, ErrorCode.PEER_STATE_DIVERGED)
            true -> {
                // Progress only when the partner holds more than before: an Ack that advances nothing cannot keep a
                // run (and its resends) alive (security review, second round, M4).
                current.progressAt = clock.monotonicNanos()
                current.restarts = 0
                current.stalls = 0
                gcQueue += text
                gcCursor.remove(text)
                wakes.trySend(Unit)
            }
            false -> Unit
        }
    }

    // ---- Sending ----------------------------------------------------------------------------------------------------

    /** Streams this phone's operations the partner lacks, at most [SharedLimits.WINDOW] batches unacknowledged. */
    private suspend fun pump(current: Sync) {
        val partnerTypes = current.partnerTypes ?: return
        if (current.halted) return
        localDirty.toList().forEach { if (localDirty.remove(it)) current.dirty += it }
        while (sync === current && !current.halted && current.inFlight.size < SharedLimits.WINDOW) {
            val text = current.dirty.firstOrNull() ?: return
            val next = nextBatch(current, partnerTypes, text) ?: continue
            val message = SharedMessage.Ops(current.nextBatch, next.first, next.second)
            val payload = SharedCodec.encode(message)
            // Twice the whole shared store per session at most: restarts cannot multiply what goes out (M4).
            if (current.sentBytes + payload.size > SharedLimits.MAX_SESSION_SEND_BYTES) {
                return halt(current, ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
            }
            when (current.link.send(payload)) {
                LinkSend.Sent -> {
                    current.sentBytes += payload.size
                    current.inFlight[message.batch] = message.ops.size
                    if (current.inFlight.size == 1) current.progressAt = clock.monotonicNanos()
                    current.nextBatch = (current.nextBatch + 1) % (SharedCodec.MAX_COUNTER + 1)
                    current.sentThrough[text] = next.second.last().counter
                }
                LinkSend.Busy -> return retryLater(current)
                LinkSend.Closed -> return
            }
        }
    }

    /**
     * The next batch of [text]'s operations the partner lacks, or null when there is none to send now: the collection
     * then leaves the dirty set (or the sync halts on a storage failure, which [pump] checks).
     */
    private suspend fun nextBatch(
        current: Sync,
        partnerTypes: Set<Int>,
        text: String,
    ): Pair<CollectionId, List<WireOp>>? {
        val id = CollectionId.parse(text)?.takeIf { sendable(current, partnerTypes, it) }
        val after = current.sentThrough[text] ?: 0
        val ops = id?.let {
            when (val read = store.transaction { tx -> tx.ownOpsAfter(text, after, SharedCodec.MAX_BATCH_OPS) }) {
                is Outcome.Failure -> return null.also { halt(current, read.error.code) }
                is Outcome.Success -> read.value
            }
        }.orEmpty()
        return when {
            id == null || ops.isEmpty() -> null.also { current.dirty.remove(text) }
            ops.first().counter != after + 1 -> null.also { stop(current, text, ErrorCode.STORAGE_CORRUPT) }
            else -> id to pack(ops)
        }
    }

    private fun sendable(current: Sync, partnerTypes: Set<Int>, id: CollectionId): Boolean =
        id.text !in current.stopped && id.type in partnerTypes && types[id.type] != null

    /** As many operations as fit one message, in order. */
    private fun pack(ops: List<SharedOpEntity>): List<WireOp> {
        val out = ArrayList<WireOp>()
        var size = SharedCodec.opsOverhead()
        for (op in ops) {
            val wire = op.toWire()
            if (out.isNotEmpty() && size + wire.size > SharedCodec.MAX_MESSAGE) break
            out += wire
            size += wire.size
        }
        return out
    }

    private suspend fun send(current: Sync, message: SharedMessage) {
        if (current.link.send(SharedCodec.encode(message)) == LinkSend.Busy) {
            // An acknowledgment must not be lost (the partner's window waits on it).
            sendPatiently(current, SharedCodec.encode(message))
        }
    }

    private fun retryLater(current: Sync) {
        current.retry?.cancel()
        current.retry = scope.launch {
            delay(BUSY_RETRY_MILLIS)
            wakes.trySend(Unit)
        }
    }

    // ---- Compaction -------------------------------------------------------------------------------------------------

    /**
     * Collects tombstones of queued collections, one bounded pass per wake. A cursor walks each collection's flagged
     * items once, so items still waiting for an acknowledgment are not read again until the next queueing (protocol
     * review H2): one walk costs O(f + log n) for f flagged items.
     */
    private suspend fun collectQueued() {
        val text = gcQueue.firstOrNull() ?: return
        val after = gcCursor[text].orEmpty()
        val next = store.transaction { tx ->
            val row = tx.collection(text) ?: return@transaction null
            val state = CollectionState(row)
            val materializer = Materializer(tx, rank(tx))
            val pending = tx.gcPending(text, after, SharedLimits.GC_BATCH)
            pending.forEach { materializer.collect(state, it.item) }
            state.toEntity().takeIf { it != row }?.let(tx::putCollection)
            pending.takeIf { it.size == SharedLimits.GC_BATCH }?.last()?.item
        }
        val cursor = (next as? Outcome.Success)?.value
        if (cursor == null) {
            gcQueue.remove(text)
            gcCursor.remove(text)
        } else {
            gcCursor[text] = cursor
        }
        if (gcQueue.isNotEmpty()) wakes.trySend(Unit)
    }

    private companion object {
        val TAG = LogTag.of("Shared")
        val FAULT = LogEvent.of("shared.fault")
        val HALTED = LogEvent.of("shared.halted")
        val STOPPED = LogEvent.of("shared.collection_stopped")
        const val TIME_BYTES = 6
        const val BUSY_RETRY_MILLIS = 200L
        const val MAX_BUSY_WAIT_MILLIS = 5_000L
        const val NANOS_PER_SECOND = 1_000_000_000.0
        const val MILLIS_PER_SECOND = 1000.0
        const val NANOS_PER_MILLI = 1_000_000L
        const val MAX_SUMMARY_PARTS = SharedLimits.MAX_COLLECTIONS / SharedCodec.MAX_SUMMARY_ENTRIES + 1
        const val NO_EPOCH = Int.MIN_VALUE
        const val MAX_STALL_DOUBLINGS = 4
        const val LOGGED_STOPS = 8
    }
}

internal fun SharedItemEntity.toItem(): CollectionItem? = MessageId.parse(item)?.let(::toItem)

internal fun SharedItemEntity.toItem(id: MessageId): CollectionItem =
    CollectionItem(id, type, value, position, valueAuthor == SharedAuthor.PARTNER)

internal fun SharedOpEntity.toWire(): WireOp {
    val kind = OpKind.entries.first { it.id == kind }
    return WireOp(
        counter = counter,
        seen = seen,
        clock = clock,
        kind = kind,
        item = checkNotNull(MessageId.parse(item)) { "Invariant: stored item ids parse" }.bytes,
        itemType = if (kind == OpKind.Add) itemType else 0,
        value = if (kind == OpKind.SetValue) value ?: ByteArray(0) else null,
        position = if (kind == OpKind.SetPosition) position else null,
    )
}

internal fun WireOp.toEntity(collection: String, author: Int) = SharedOpEntity(
    collection = collection,
    author = author,
    counter = counter,
    seen = seen,
    clock = clock,
    kind = kind.id,
    item = checkNotNull(MessageId.fromBytes(item)).text,
    itemType = itemType,
    value = value,
    position = position,
)
