package nook.core.shared

import nook.core.common.result.Outcome
import nook.core.protocol.chat.MessageId
import nook.core.protocol.history.CollectionRecord
import nook.core.protocol.history.ItemRecord
import nook.core.protocol.history.OpRecord
import nook.core.protocol.history.RestoreCodec
import nook.core.protocol.history.SharedRecord
import nook.core.protocol.shared.CollectionId
import nook.core.protocol.shared.OpKind
import nook.core.storage.db.RestoreKeys
import nook.core.storage.db.SharedAuthor
import nook.core.storage.db.SharedCollectionEntity
import nook.core.storage.db.SharedItemEntity
import nook.core.storage.db.SharedSettingKeys

/** One page of a restore's export (ADR-103): [records] in order, the cursor after them, and whether nothing follows. */
class SharedExport(val records: List<SharedRecord>, val next: String, val done: Boolean) {
    override fun toString(): String = "SharedExport(${records.size}, done=$done)"
}

/**
 * Partner-assisted restore of shared collections (HISTORY_AND_RESTORE.md section 3 step 7, ADR-103), the one place it
 * lives (rule 12): core:history carries the pages, this reads and writes the shared tables.
 *
 * - **Source ([export]).** Every collection of a registered type (the `Set<SharedType>` multibinding, never a list
 *   of features) goes as a snapshot of its compacted state: its counters, then its item rows, then the operations it
 *   still keeps, each turned round to the requester's point of view (MINE becomes PARTNER and back; counters, causal
 *   contexts and clocks are kept). A collection that changes while it is being sent (a local write, a compaction)
 *   is sent again from its start, so the requester always ends with one consistent snapshot of it; later writes reach
 *   it through live sync once the hold is released, from the counters the snapshot named. Co-edited collections go
 *   first and owner-written ones last, each in key order, so the order is the same on every resume (amendment C9).
 * - **Requester ([import]).** Idempotent: a collection record starts that collection afresh; items are upserted and
 *   operations inserted once. Every bound of the engine holds (with the partner's headroom, since this phone's own
 *   operations were the partner's on the source); a record that does not fit marks the import incomplete, which keeps
 *   the hold (nothing is lost, nothing half-restored syncs).
 * - **Both ([release]).** After the Done handshake: the pairing's tie-break rank is stored (the requester's is the
 *   source's opposite), with a flip when the session's offerer rank no longer matches it, and the hold goes.
 *
 * Cost: an export page reads at most [READ_ROWS] rows per query and O(1) queries per record kind, O(k + log n) for k
 * records; an import page is O(k log n). Memory: one page.
 */
class SharedRestore(
    private val store: SharedStore,
    private val types: SharedTypes,
    /** Called after a release committed, so the engine can start the run the hold halted. */
    private val onReleased: () -> Unit = {},
    /** Called when this phone starts giving a restore, so owner-written features decide again (amendment C8). */
    private val onStarted: () -> Unit = {},
) {
    /** This phone starts giving a restore (a session opened as its source). O(1), never blocks. */
    fun started() = onStarted()

    /** The collections an export gives: those of registered types. O(c), c bounded by the collection limit. */
    suspend fun collections(): Outcome<Long> = store.transaction { tx ->
        var after = ""
        var count = 0L
        while (true) {
            val page = tx.collectionsAfter(after, READ_ROWS)
            count += page.count { types[it.type] != null }
            if (page.size < READ_ROWS) break
            after = page.last().collection
        }
        count
    }

    /**
     * Whether this phone still holds shared state after a restore: what a requester that finished tells the source,
     * which releases its own hold only on that word (ADR-103 amendment, security re-review L-2). O(1).
     */
    suspend fun held(): Outcome<Boolean> = store.transaction { tx -> tx.setting(RestoreKeys.SHARED_HOLD) != null }

    /** This phone's tie-break rank in the pairing (0 until one was stored, as the engine applies it). O(1). */
    suspend fun rank(): Outcome<Int> = store.transaction { tx ->
        tx.setting(SharedSettingKeys.RANK)?.toIntOrNull()?.takeIf { it in 0..1 } ?: 0
    }

    /**
     * The next page after [cursor] (null: the start), at most [budget] encoded bytes and [maxRecords] records. Writes
     * nothing. A cursor this build cannot read starts again from the beginning (the requester takes repeats).
     */
    suspend fun export(
        cursor: String?,
        budget: Int = RestoreCodec.MAX_MESSAGE - RestoreCodec.SHARED_PAGE_OVERHEAD,
        maxRecords: Int = RestoreCodec.MAX_SHARED_RECORDS,
    ): Outcome<SharedExport> = store.transaction { tx -> Exporter(tx, budget, maxRecords).run(Cursor.parse(cursor)) }

    /** Imports one page in one transaction; returns how many collections it started. Idempotent. */
    suspend fun import(records: List<SharedRecord>): Outcome<Int> =
        store.transaction { tx -> Importer(tx).run(records) }

    /**
     * Ends the hold after a completed collection phase: [rank] is this phone's tie-break rank in the pairing and
     * [linkRank] the session's offerer rank. False, changing nothing, when an import was incomplete.
     */
    suspend fun release(rank: Int, linkRank: Int): Outcome<Boolean> {
        require(rank in 0..1 && linkRank in 0..1) { "Invariant: ranks" }
        val result = store.transaction { tx ->
            if (tx.setting(RestoreKeys.SHARED_INCOMPLETE) != null) return@transaction false
            tx.putSetting(SharedSettingKeys.RANK, rank.toString())
            if (rank != linkRank) {
                tx.putSetting(SharedSettingKeys.RANK_FLIP, "1")
            } else {
                tx.deleteSetting(SharedSettingKeys.RANK_FLIP)
            }
            tx.deleteSetting(RestoreKeys.SHARED_HOLD)
            true
        }
        if ((result as? Outcome.Success)?.value == true) onReleased()
        return result
    }

    /**
     * A requester that keeps its hold (an incomplete import, or no rank named) drops every collection of an
     * owner-written type ([SharedType.ownerWritten]): such a phone never syncs until a later restore, which imports
     * them afresh, so this loses nothing; yet a share the source withdrew after its export had passed the collection
     * would otherwise stay here until then (ADR-103 amendment C, security review L-B). Returns how many it dropped.
     * O(c) for c collections, c bounded by the collection limit.
     */
    suspend fun keep(): Outcome<Int> = store.transaction { tx ->
        var after = ""
        var dropped = 0
        while (true) {
            val page = tx.collectionsAfter(after, READ_ROWS)
            page.filter { types[it.type]?.ownerWritten == true }.forEach {
                tx.deleteCollection(it.collection)
                dropped++
            }
            if (page.size < READ_ROWS) break
            after = page.last().collection
        }
        dropped
    }

    // ---- Export -----------------------------------------------------------------------------------------------------

    /** Where an export stands; its text form is what the restore stores, acknowledged, with its cursor. */
    private sealed interface Cursor {
        /**
         * The next collection after [after] starts with its record: co-edited collections first, in key order, then
         * ([owned]) the owner-written ones, in key order (ADR-103 amendment C9).
         */
        data class Next(val after: String, val owned: Boolean = false) : Cursor

        /** Inside [collection], whose snapshot started at [fingerprint]: [phase] rows after [after]. */
        data class At(val collection: String, val phase: Phase, val after: String, val fingerprint: String) : Cursor

        data object End : Cursor

        fun text(): String = when (this) {
            End -> END
            is Next -> "${if (owned) "o" else "n"}$SEP$after"
            is At -> listOf("a", collection, phase.code, after, fingerprint).joinToString(SEP)
        }

        companion object {
            /** Strict; anything else is the start. O(length). */
            fun parse(text: String?): Cursor {
                if (text == null || text.length > MAX_CURSOR) return Next("")
                if (text == END) return End
                val parts = text.split(SEP)
                if (parts.size == 2 && parts[0] == "n") return Next(parts[1])
                if (parts.size == 2 && parts[0] == "o") return Next(parts[1], owned = true)
                if (parts.size != ATTRIBUTES) return Next("")
                val collection = parts[COLLECTION]
                val phase = Phase.entries.firstOrNull { it.code == parts[PHASE] }
                return if (parts[0] == "a" && phase != null && CollectionId.parse(collection) != null) {
                    At(collection, phase, parts[AFTER], parts[FINGERPRINT])
                } else {
                    Next("")
                }
            }
        }
    }

    /** What a collection sends after its record, in this order. */
    private enum class Phase(val code: String) { Items("i"), Mine("m"), Partner("p") }

    private inner class Exporter(private val tx: SharedTx, private val budget: Int, private val maxRecords: Int) {
        private val records = ArrayList<SharedRecord>()
        private var size = 0
        private var full = false

        private fun add(record: SharedRecord): Boolean {
            val bytes = RestoreCodec.recordSize(record)
            if (records.size >= maxRecords || size + bytes > budget) {
                full = true
                return false
            }
            records += record
            size += bytes
            return true
        }

        fun run(start: Cursor): SharedExport {
            var cursor = start
            // A step returns null only when its record did not fit, which marks the page full.
            while (!full && cursor != Cursor.End) {
                cursor = when (val at = cursor) {
                    Cursor.End -> Cursor.End
                    is Cursor.Next -> next(at) ?: at
                    is Cursor.At -> within(at) ?: at
                }
            }
            return SharedExport(records, cursor.text(), done = cursor == Cursor.End)
        }

        /**
         * The next registered collection's record in this pass; null when it did not fit. Owner-written collections
         * go in a second pass after every co-edited one, so a withdrawal their publisher makes once the restore
         * started has the whole co-edited export to land before they are read (ADR-103 amendment C9).
         */
        private fun next(at: Cursor.Next): Cursor? {
            var after = at.after
            while (true) {
                val page = tx.collectionsAfter(after, READ_ROWS)
                val row = page.firstOrNull { inPass(it, at.owned) }
                if (row != null) return start(row)
                if (page.size < READ_ROWS) return if (at.owned) Cursor.End else Cursor.Next("", owned = true)
                after = page.last().collection
            }
        }

        private fun inPass(row: SharedCollectionEntity, owned: Boolean): Boolean =
            types[row.type]?.ownerWritten == owned && CollectionId.parse(row.collection) != null

        /** Where the export goes after [collection]: the next collection of the same pass. */
        private fun after(collection: String): Cursor.Next =
            Cursor.Next(collection, owned = types[CollectionId.parse(collection)?.type ?: 0]?.ownerWritten == true)

        /** [row]'s record and the cursor to its items; null when it did not fit. */
        private fun start(row: SharedCollectionEntity): Cursor? {
            if (!add(header(row))) return null
            return Cursor.At(row.collection, Phase.Items, "", fingerprint(row))
        }

        private fun within(at: Cursor.At): Cursor? {
            val row = tx.collection(at.collection) ?: return after(at.collection)
            // Changed since its record went: the collection is sent again from its start (one consistent snapshot).
            if (fingerprint(row) != at.fingerprint) return start(row)
            return when (at.phase) {
                Phase.Items -> items(at)
                Phase.Mine -> ops(at, SharedAuthor.MINE, Phase.Partner)
                Phase.Partner -> ops(at, SharedAuthor.PARTNER, null)
            }
        }

        /**
         * The collection's counters as the requester will hold them: its own are the source's partner operations, it
         * holds the source's own, the source holds all of its own ([CollectionRecord.acked]), and the causal context
         * and clock of the source's latest operation (0 when compaction removed it, which only loosens two checks).
         */
        private fun header(row: SharedCollectionEntity): CollectionRecord {
            val latest = if (row.ownCounter > 0) tx.op(row.collection, SharedAuthor.MINE, row.ownCounter) else null
            return CollectionRecord(
                collection = checkNotNull(CollectionId.parse(row.collection)),
                originMine = row.origin == SharedAuthor.PARTNER,
                ownCounter = row.held,
                held = row.ownCounter,
                partnerSeen = (latest?.seen ?: 0L).coerceAtMost(row.held),
                acked = row.held,
                clock = row.clock,
                partnerClock = (latest?.clock ?: 0L).coerceAtMost(row.clock),
            )
        }

        private fun items(at: Cursor.At): Cursor? {
            val rows = tx.itemsAfter(at.collection, at.after, READ_ROWS)
            val id = checkNotNull(CollectionId.parse(at.collection))
            var after = at.after
            for (row in rows) {
                val record = itemRecord(id, row)
                if (record != null && !add(record)) return at.copy(after = after).takeIf { after != at.after }
                after = row.item
            }
            return if (rows.size < READ_ROWS) at.copy(phase = Phase.Mine, after = "0") else at.copy(after = after)
        }

        private fun ops(at: Cursor.At, author: Int, then: Phase?): Cursor? {
            val from = at.after.toLongOrNull() ?: 0L
            val rows = tx.opsAfter(at.collection, author, from, READ_ROWS)
            val id = checkNotNull(CollectionId.parse(at.collection))
            var after = from
            for (op in rows) {
                if (!add(OpRecord(id, mine = op.author == SharedAuthor.PARTNER, op = op.toWire()))) {
                    return at.copy(after = after.toString()).takeIf { after != from }
                }
                after = op.counter
            }
            if (rows.size == READ_ROWS) return at.copy(after = after.toString())
            return then?.let { at.copy(phase = it, after = "0") } ?: after(at.collection)
        }
    }

    // ---- Import -----------------------------------------------------------------------------------------------------

    private inner class Importer(private val tx: SharedTx) {
        private val rows = HashMap<String, SharedCollectionEntity>()
        private var total = tx.totalBytes()
        private var incomplete = false

        fun run(records: List<SharedRecord>): Int {
            var started = 0
            for (record in records) {
                when (record) {
                    is CollectionRecord -> if (begin(record)) started++
                    is ItemRecord -> item(record)
                    is OpRecord -> op(record)
                }
            }
            rows.values.forEach(tx::putCollection)
            if (incomplete) tx.putSetting(RestoreKeys.SHARED_INCOMPLETE, "1")
            return started
        }

        private fun row(collection: String): SharedCollectionEntity? =
            rows[collection] ?: tx.collection(collection)?.also { rows[collection] = it }

        private fun begin(record: CollectionRecord): Boolean {
            val text = record.collection.text
            // Only collections of a type this phone registers, as live sync takes (security review L1).
            if (types[record.collection.type] == null) {
                incomplete = true
                return false
            }
            val existing = row(text)
            if (existing == null && tx.collectionCount() + rows.count { tx.collection(it.key) == null } >=
                SharedLimits.MAX_COLLECTIONS
            ) {
                incomplete = true
                return false
            }
            if (existing != null) {
                total -= existing.bytes
                tx.deleteCollection(text)
            }
            rows[text] = SharedCollectionEntity(
                collection = text, type = record.collection.type, ownCounter = record.ownCounter, held = record.held,
                partnerSeen = record.partnerSeen, acked = record.acked, clock = record.clock, opCount = 0,
                itemCount = 0, origin = if (record.originMine) SharedAuthor.MINE else SharedAuthor.PARTNER, bytes = 0,
                partnerClock = record.partnerClock,
            )
            return true
        }

        private fun item(record: ItemRecord) {
            val text = record.collection.text
            val row = row(text) ?: return missing()
            // An item of an item type its collection has, as an Add of live sync must name (security review L1).
            if (record.type !in types[row.type]?.itemTypes.orEmpty()) return missing()
            val existing = tx.item(text, record.item.text)
            if (existing == null && row.itemCount >= SharedLimits.MAX_ITEMS * SharedLimits.PARTNER_HEADROOM) {
                return missing()
            }
            tx.putItem(record.toEntity(text))
            if (existing == null) rows[text] = row.copy(itemCount = row.itemCount + 1)
        }

        private fun op(record: OpRecord) {
            val text = record.collection.text
            val row = row(text) ?: return missing()
            val op = record.op
            // Within the counters its collection record named, and of an item type the collection has.
            val within = if (record.mine) op.counter <= row.ownCounter else op.counter <= row.held
            val type = types[row.type] ?: return missing()
            val typed = op.kind != OpKind.Add || op.itemType in type.itemTypes
            if (!within || !typed) return missing()
            val entity = op.toEntity(text, if (record.mine) SharedAuthor.MINE else SharedAuthor.PARTNER)
            val bytes = entity.storedSize()
            val full = row.opCount >= SharedLimits.MAX_OPS * SharedLimits.PARTNER_HEADROOM ||
                total + bytes > SharedLimits.MAX_TOTAL_BYTES
            if (full) return missing()
            if (tx.insertOp(entity)) {
                total += bytes
                rows[text] = row.copy(opCount = row.opCount + 1, bytes = row.bytes + bytes)
            }
        }

        private fun missing() {
            incomplete = true
        }
    }

    private fun ItemRecord.toEntity(collection: String) = SharedItemEntity(
        collection = collection, item = item.text, type = type, value = value, valueClock = valueClock,
        valueAuthor = if (valueMine) SharedAuthor.MINE else SharedAuthor.PARTNER, position = position,
        positionClock = positionClock, positionAuthor = if (positionMine) SharedAuthor.MINE else SharedAuthor.PARTNER,
        addMine = addMine, addPartner = addPartner, clearedMine = clearedMine, clearedPartner = clearedPartner,
        deleted = deleted, gcPending = gcPending, ops = ops,
    )

    private companion object {
        const val READ_ROWS = 64
        const val END = "end"
        const val COLLECTION = 1
        const val PHASE = 2
        const val AFTER = 3
        const val FINGERPRINT = 4
        const val SEP = "|"
        const val ATTRIBUTES = 5
        const val MAX_CURSOR = 256
    }
}

/**
 * The source's item row as the requester will hold it: each author's counters swap, and so does a register's writer.
 * A register never written (clock 0) keeps the stored default writer, so the requester's row is the source's, mirrored.
 * Null for a row whose identifier does not parse (Nook never writes one).
 */
internal fun itemRecord(collection: CollectionId, row: SharedItemEntity): ItemRecord? {
    val id = MessageId.parse(row.item) ?: return null
    return ItemRecord(
        collection = collection,
        item = id,
        type = row.type,
        value = row.value,
        valueClock = row.valueClock,
        valueMine = row.valueClock == 0L || row.valueAuthor == SharedAuthor.PARTNER,
        position = row.position,
        positionClock = row.positionClock,
        positionMine = row.positionClock == 0L || row.positionAuthor == SharedAuthor.PARTNER,
        addMine = row.addPartner,
        addPartner = row.addMine,
        clearedMine = row.clearedPartner,
        clearedPartner = row.clearedMine,
        deleted = row.deleted,
        gcPending = row.gcPending,
        ops = row.ops.coerceIn(0, MAX_RECORD_OPS),
    )
}

/** The wire bound of an item's operation count (twice this phone's own). */
private const val MAX_RECORD_OPS = SharedLimits.MAX_ITEM_OPS * SharedLimits.PARTNER_HEADROOM

/** A cheap change detector for one collection (ADR-103): any write, compaction or acknowledgment changes it. O(1). */
internal fun fingerprint(row: SharedCollectionEntity): String =
    listOf(row.ownCounter, row.held, row.acked, row.clock, row.opCount, row.itemCount, row.bytes).joinToString(".")
