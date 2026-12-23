package nook.core.shared

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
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
import nook.core.storage.db.SharedAuthor
import nook.core.storage.db.SharedItemEntity
import nook.core.storage.db.SharedOpEntity
import nook.core.storage.db.SharedSettingKeys
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** What one send over the chat link did. Busy: try again shortly. Closed: the link is gone. */
enum class LinkSend { Sent, Busy, Closed }

/**
 * The chat ratchet as shared sync's transport (ADR-066), for one Nook session. Implemented by feature:chat: payloads
 * are sealed by the Double Ratchet inside the session's own channel encryption, never under a static key.
 */
interface SharedLink {
    val epoch: Int

    /** This phone's author rank: 0 for the phone whose identity sorts lower (the session's offerer), else 1. */
    val rank: Int

    suspend fun send(payload: ByteArray): LinkSend

    /** The partner's shared messages cannot be accepted ([security]: they can only come from a broken or hostile peer). */
    fun abort(security: Boolean)
}

/** What feature:chat hands to shared sync. Calls never block and never throw. */
interface SharedSyncPort {
    /** The ratchet is ready in a session where the partner speaks shared sync. Once per session. */
    fun linkUp(link: SharedLink)

    fun linkDown(epoch: Int)

    /** One authenticated Shared payload; false when too many wait (a sender ignoring the window: end the session). */
    fun receive(epoch: Int, payload: ByteArray): Boolean
}

/** One present item as a feature sees it. [value] may be personal: never printed. */
class CollectionItem(val id: MessageId, val type: Int, value: ByteArray?, val position: String?) {
    private val bytes: ByteArray? = value?.copyOf()

    val value: ByteArray? get() = bytes?.copyOf()

    override fun toString(): String = "CollectionItem($type, redacted)"
}

/** The operations one local change may write; read [item] to see the effect of the ones before. */
interface SharedWriter {
    /** The item if present, else null. */
    fun item(id: MessageId): CollectionItem?

    fun add(id: MessageId, type: Int)

    fun remove(id: MessageId)

    fun setValue(id: MessageId, value: ByteArray)

    fun setPosition(id: MessageId, key: String)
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
    }

    /** One session's sync state; actor-confined. */
    private inner class Sync(val link: SharedLink) {
        var halted = false

        /** The partner's collection types: set when its summary is complete; nothing is sent before. */
        var partnerTypes: Set<Int>? = null
        val partnerEntries = HashMap<String, SummaryEntry>()
        var summaryParts = 0
        val sentThrough = HashMap<String, Long>()
        val dirty = LinkedHashSet<String>()

        /** Collections that stopped syncing in this session (divergence or a bound); the next session tries again. */
        val stopped = HashSet<String>()
        var inFlight = 0
        var nextBatch = 0L
        var tokens = SharedLimits.OPS_BURST.toDouble()
        var refilledAt = clock.monotonicNanos()
        var retry: Job? = null
    }

    /** A local change refused: the transaction rolls back. */
    private class Refused(val code: ErrorCode) : RuntimeException(null, null, false, false)

    private val events = Channel<Event>(SharedLimits.INBOX * 2)
    private val wakes = Channel<Unit>(Channel.CONFLATED)
    private val inboundPending = AtomicInteger(0)
    private val localDirty: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val gcQueue = LinkedHashSet<String>()
    private var sync: Sync? = null
    private var started = false

    /** Starts the actor. Call once. */
    fun start() {
        check(!started) { "Invariant: started once" }
        started = true
        scope.launch {
            while (true) {
                select {
                    events.onReceive { safely { handle(it) } }
                    wakes.onReceive { safely { onWake() } }
                }
            }
        }
    }

    private suspend fun safely(block: suspend () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") fault: Exception) {
            // ENGINEERING_STANDARDS 2.10: a fault is logged by code only; the session's sync stops, the next one
            // starts from a fresh summary.
            logger?.debug(TAG, FAULT)
            sync?.halted = true
        }
    }

    // ---- Port (called by feature:chat) ------------------------------------------------------------------------------

    override fun linkUp(link: SharedLink) {
        if (events.trySend(Event.Up(link)).isFailure) link.abort(security = false)
    }

    override fun linkDown(epoch: Int) {
        events.trySend(Event.Down(epoch))
    }

    override fun receive(epoch: Int, payload: ByteArray): Boolean {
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
     * bound, STORAGE_LOCKED while locked. On success the partner receives the operations at once when a link is up,
     * otherwise at the next session.
     */
    suspend fun change(collection: CollectionId, block: SharedWriter.() -> Unit): Outcome<Unit> {
        val type = types[collection.type] ?: return failure(ErrorCode.PROTOCOL_UNKNOWN_TYPE)
        val result = try {
            store.transaction { tx ->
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

    /** Present items of [collection] in list order (position, then identifier), at most [limit]. */
    fun items(collection: CollectionId, limit: Int = SharedLimits.MAX_ITEMS): Flow<List<CollectionItem>> =
        store.visibleItems(collection.text, limit.coerceIn(1, SharedLimits.MAX_ITEMS)).map { rows ->
            rows.mapNotNull { it.toItem() }
        }

    private inner class LocalWriter(
        private val tx: SharedTx,
        private val collection: CollectionId,
        private val type: SharedType,
    ) : SharedWriter {
        private val text = collection.text
        private val state = tx.collection(text)?.let(::CollectionState) ?: run {
            if (tx.collectionCount() >= SharedLimits.MAX_COLLECTIONS) throw Refused(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
            CollectionState.empty(text, collection.type)
        }
        private val materializer = Materializer(tx, rank(tx))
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

        override fun setPosition(id: MessageId, key: String) {
            if (!PositionKeys.isValid(key)) throw Refused(ErrorCode.PROTOCOL_INVALID_FIELD)
            write(OpKind.SetPosition, id, position = key)
        }

        private fun write(kind: OpKind, id: MessageId, itemType: Int = 0, value: ByteArray? = null, position: String? = null) {
            val full = ++written > SharedLimits.MAX_CHANGE_OPS || state.opCount >= SharedLimits.MAX_OPS ||
                state.ownCounter >= SharedCodec.MAX_COUNTER || state.clock >= SharedCodec.MAX_CLOCK
            if (full) throw Refused(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
            val op = SharedOpEntity(
                collection = text, author = SharedAuthor.MINE, counter = state.ownCounter + 1, seen = state.held,
                clock = state.clock + 1, kind = kind.id, item = id.text, itemType = itemType, value = value,
                position = position,
            )
            check(tx.insertOp(op)) { "Invariant: own counters are fresh" }
            state.opCount++
            state.ownCounter = op.counter
            state.clock = op.clock
            when (materializer.apply(state, op)) {
                Materializer.Result.Applied -> Unit
                Materializer.Result.TypeConflict -> throw Refused(ErrorCode.PROTOCOL_INVALID_FIELD)
                Materializer.Result.ItemLimit -> throw Refused(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
            }
        }

        /** True when anything was written. */
        fun finish(): Boolean {
            if (written > 0) tx.putCollection(state.toEntity())
            return written > 0
        }
    }

    private fun rank(tx: SharedTx): Int = tx.setting(SharedSettingKeys.RANK)?.toIntOrNull()?.takeIf { it in 0..1 } ?: 0

    // ---- Actor ------------------------------------------------------------------------------------------------------

    private suspend fun handle(event: Event) {
        when (event) {
            is Event.Up -> onUp(event.link)
            is Event.Down -> if (sync?.link?.epoch == event.epoch) drop()
            is Event.Inbound -> {
                inboundPending.decrementAndGet()
                val current = sync?.takeIf { it.link.epoch == event.epoch && !it.halted } ?: return
                onInbound(current, event.payload)
                if (sync === current) pump(current)
            }
        }
    }

    private suspend fun onWake() {
        sync?.let { pump(it) }
        collectQueued()
    }

    private fun drop() {
        sync?.retry?.cancel()
        sync = null
    }

    private suspend fun onUp(link: SharedLink) {
        drop()
        val current = Sync(link)
        sync = current
        // The rank is the pairing's (identity order): stored once, and it can never change within one pairing.
        val stored = store.transaction { tx ->
            tx.setting(SharedSettingKeys.RANK)?.toIntOrNull().also {
                if (it == null) tx.putSetting(SharedSettingKeys.RANK, link.rank.toString())
            }
        }
        val known = when (stored) {
            is Outcome.Failure -> return halt(current, stored.error.code)
            is Outcome.Success -> stored.value
        }
        if (known != null && known != link.rank) return halt(current, ErrorCode.PEER_STATE_DIVERGED)
        sendSummary(current)
    }

    private fun halt(current: Sync, code: ErrorCode) {
        current.halted = true
        logger?.debug(TAG, HALTED) { listOf(LogField.Code("code", code)) }
    }

    private fun stop(current: Sync, collection: String, code: ErrorCode) {
        if (current.stopped.add(collection)) logger?.debug(TAG, STOPPED) { listOf(LogField.Code("code", code)) }
        current.dirty.remove(collection)
    }

    /** This phone's summary, in pages of [SharedCodec.MAX_SUMMARY_ENTRIES] collections. O(c). */
    private suspend fun sendSummary(current: Sync) {
        var after = ""
        while (sync === current && !current.halted) {
            val page = when (val read = store.transaction { it.collectionsAfter(after, SharedCodec.MAX_SUMMARY_ENTRIES) }) {
                is Outcome.Failure -> return halt(current, read.error.code)
                is Outcome.Success -> read.value
            }
            val entries = page.mapNotNull { row ->
                CollectionId.parse(row.collection)?.let { SummaryEntry(it, row.held, row.ownCounter) }
            }
            val last = page.size < SharedCodec.MAX_SUMMARY_ENTRIES
            val message = SharedMessage.Summary(types.ids, entries, last)
            if (!sendPatiently(current, SharedCodec.encode(message))) return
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
            is SharedMessage.Summary -> onSummary(current, message)
            is SharedMessage.Ops -> onOps(current, message)
            is SharedMessage.Ack -> onAck(current, message)
        }
    }

    // ---- Summaries --------------------------------------------------------------------------------------------------

    private suspend fun onSummary(current: Sync, summary: SharedMessage.Summary) {
        // One summary per session, at most enough pages for every collection.
        if (current.partnerTypes != null || ++current.summaryParts > MAX_SUMMARY_PARTS) {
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
        val partnerTypes = summary.types.toSet()
        current.partnerTypes = partnerTypes
        val advanced = ArrayList<String>()
        var after = ""
        while (true) {
            val page = when (val read = store.transaction { tx -> reconcile(tx, current, after, advanced) }) {
                is Outcome.Failure -> return halt(current, read.error.code)
                is Outcome.Success -> read.value
            }
            if (page.isEmpty()) break
            after = page.last()
        }
        // The partner has collections this phone has none of, yet holds operations of this phone's: lost data here.
        current.partnerEntries.values.filter { it.held > 0 && it.collection.text !in current.sentThrough }
            .forEach { stop(current, it.collection.text, ErrorCode.PEER_STATE_DIVERGED) }
        current.partnerEntries.clear()
        gcQueue += advanced
        wakes.trySend(Unit)
    }

    /**
     * Compares one page of this phone's collections with the partner's summary: records what the partner holds,
     * marks what it lacks for sending, and stops collections whose two copies disagree (one phone lost data: a restore
     * matter, HISTORY_AND_RESTORE.md). Returns the page's keys.
     */
    private fun reconcile(tx: SharedTx, current: Sync, after: String, advanced: MutableList<String>): List<String> {
        val page = tx.collectionsAfter(after, SharedCodec.MAX_SUMMARY_ENTRIES)
        val partnerTypes = current.partnerTypes.orEmpty()
        for (row in page) {
            val entry = current.partnerEntries[row.collection]
            val held = entry?.held ?: 0
            val own = entry?.own ?: 0
            if (held > row.ownCounter || held < row.acked || own < row.held) {
                stop(current, row.collection, ErrorCode.PEER_STATE_DIVERGED)
                continue
            }
            current.sentThrough[row.collection] = held
            if (held > row.acked) {
                tx.putCollection(row.copy(acked = held))
                advanced += row.collection
            }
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
        if (current.partnerTypes == null || type == null || collection.text in current.stopped) {
            // Before its summary was complete, or a type this phone never announced: the partner broke the order.
            if (type == null || current.partnerTypes == null) stop(current, collection.text, ErrorCode.PROTOCOL_INVALID_FIELD)
            return acknowledge(current, message.batch, collection)
        }
        consume(current, message.ops.size)
        val applied = when (val result = store.transaction { tx -> applyPartner(tx, collection, type, message.ops) }) {
            is Outcome.Failure -> return halt(current, result.error.code)
            is Outcome.Success -> result.value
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
     * context naming operations this phone never wrote, a clock leap, an unknown item type or a bound stops the
     * collection for this session. What was applied before the problem commits.
     */
    private fun applyPartner(tx: SharedTx, collection: CollectionId, type: SharedType, ops: List<WireOp>): Applied {
        val text = collection.text
        val state = tx.collection(text)?.let(::CollectionState) ?: run {
            if (tx.collectionCount() >= SharedLimits.MAX_COLLECTIONS) {
                return Applied(SummaryEntry(collection, 0, 0), ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
            }
            CollectionState.empty(text, collection.type)
        }
        val materializer = Materializer(tx, rank(tx))
        var error: ErrorCode? = null
        for (op in ops) {
            if (op.counter <= state.held) {
                val stored = tx.op(text, SharedAuthor.PARTNER, op.counter)
                if (stored != null && !stored.toWire().sameAs(op)) {
                    error = ErrorCode.PEER_STATE_DIVERGED
                    break
                }
                continue
            }
            error = validate(state, type, op)
            if (error != null) break
            val entity = op.toEntity(text, SharedAuthor.PARTNER)
            check(tx.insertOp(entity)) { "Invariant: partner counters above held are fresh" }
            state.opCount++
            when (materializer.apply(state, entity)) {
                Materializer.Result.Applied -> Unit
                Materializer.Result.TypeConflict -> error = ErrorCode.PROTOCOL_INVALID_FIELD
                Materializer.Result.ItemLimit -> error = ErrorCode.PLATFORM_RESOURCE_EXHAUSTED
            }
            if (error != null) {
                tx.deleteOp(text, SharedAuthor.PARTNER, op.counter)
                state.opCount--
                break
            }
            state.held = op.counter
            state.partnerSeen = op.seen
            state.clock = maxOf(state.clock, op.clock)
        }
        tx.putCollection(state.toEntity())
        return Applied(SummaryEntry(collection, state.held, state.ownCounter), error)
    }

    private fun validate(state: CollectionState, type: SharedType, op: WireOp): ErrorCode? = when {
        op.counter != state.held + 1 -> ErrorCode.PEER_STATE_DIVERGED
        // The partner cannot have seen operations this phone never wrote, and what it has seen never shrinks.
        op.seen > state.ownCounter -> ErrorCode.PEER_STATE_DIVERGED
        op.seen < state.partnerSeen -> ErrorCode.PROTOCOL_INVALID_FIELD
        op.clock > state.clock + SharedLimits.MAX_CLOCK_STEP -> ErrorCode.PROTOCOL_INVALID_FIELD
        op.kind == OpKind.Add && op.itemType !in type.itemTypes -> ErrorCode.PROTOCOL_INVALID_FIELD
        state.opCount >= SharedLimits.MAX_OPS -> ErrorCode.PLATFORM_RESOURCE_EXHAUSTED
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
        if (current.inFlight > 0) current.inFlight--
        val text = ack.entry.collection.text
        val outcome = store.transaction { tx ->
            val row = tx.collection(text) ?: return@transaction false
            when {
                ack.entry.held > row.ownCounter -> null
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
                gcQueue += text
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
        while (sync === current && !current.halted && current.inFlight < SharedLimits.WINDOW) {
            val text = current.dirty.firstOrNull() ?: return
            val id = CollectionId.parse(text)
            if (id == null || text in current.stopped || id.type !in partnerTypes || types[id.type] == null) {
                current.dirty.remove(text)
                continue
            }
            val after = current.sentThrough[text] ?: 0
            val read = store.transaction { it.ownOpsAfter(text, after, SharedCodec.MAX_BATCH_OPS) }
            val ops = when (read) {
                is Outcome.Failure -> return halt(current, read.error.code)
                is Outcome.Success -> read.value
            }
            if (ops.isEmpty()) {
                current.dirty.remove(text)
                continue
            }
            if (ops.first().counter != after + 1) {
                stop(current, text, ErrorCode.STORAGE_CORRUPT)
                continue
            }
            val batch = pack(ops)
            when (current.link.send(SharedCodec.encode(SharedMessage.Ops(current.nextBatch, id, batch)))) {
                LinkSend.Sent -> {
                    current.nextBatch = (current.nextBatch + 1) % (SharedCodec.MAX_COUNTER + 1)
                    current.sentThrough[text] = batch.last().counter
                    current.inFlight++
                }
                LinkSend.Busy -> return retryLater(current)
                LinkSend.Closed -> return
            }
        }
    }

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

    /** Collects tombstones of collections whose acknowledgments advanced, one bounded pass per wake. */
    private suspend fun collectQueued() {
        val text = gcQueue.firstOrNull() ?: return
        val more = store.transaction { tx ->
            val row = tx.collection(text) ?: return@transaction false
            val state = CollectionState(row)
            val materializer = Materializer(tx, rank(tx))
            val pending = tx.gcPending(text, SharedLimits.GC_BATCH)
            pending.forEach { materializer.collect(state, it.item) }
            tx.putCollection(state.toEntity())
            // Items still waiting for an acknowledgment stay flagged, so only a full page means there may be more.
            pending.size == SharedLimits.GC_BATCH && tx.gcPending(text, 1).isNotEmpty()
        }
        if ((more as? Outcome.Success)?.value != true) gcQueue.remove(text)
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
        const val MAX_SUMMARY_PARTS = SharedLimits.MAX_COLLECTIONS / SharedCodec.MAX_SUMMARY_ENTRIES + 1
    }
}

internal fun SharedItemEntity.toItem(): CollectionItem? =
    MessageId.parse(item)?.let { CollectionItem(it, type, value, position) }

internal fun SharedOpEntity.toWire(): WireOp {
    val kind = OpKind.entries.first { it.id == kind }
    return WireOp(
        counter = counter, seen = seen, clock = clock, kind = kind,
        item = checkNotNull(MessageId.parse(item)) { "Invariant: stored item ids parse" }.bytes,
        itemType = if (kind == OpKind.Add) itemType else 0,
        value = if (kind == OpKind.SetValue) value ?: ByteArray(0) else null,
        position = if (kind == OpKind.SetPosition) position else null,
    )
}

internal fun WireOp.toEntity(collection: String, author: Int) = SharedOpEntity(
    collection = collection, author = author, counter = counter, seen = seen, clock = clock, kind = kind.id,
    item = checkNotNull(MessageId.fromBytes(item)).text, itemType = itemType, value = value, position = position,
)
