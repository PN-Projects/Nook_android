package nook.feature.planner.dates

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.common.result.map
import nook.core.protocol.chat.MessageId
import nook.core.protocol.shared.CollectionId
import nook.core.shared.CollectionItem
import nook.core.shared.SharedEngine
import nook.core.shared.SharedType
import java.time.ZoneId

/**
 * The date planner's shared collection (ADR-110, PROTOCOL.md section 12.5). One singleton collection per pairing:
 * a date item per date, and a proposal register per date that ever had another time proposed. The item-type set is
 * frozen at {1, 2}, as ADR-089 explains for sealed letters.
 */
object DateCollections {
    /** Dates (COUPLE_FEATURES.md D2, FR-LD-10). */
    const val DATES = 0x0204

    /** A date: [DateCodec]'s bytes. */
    const val ITEM_DATE = 1

    /** Another time proposed for a date: [ProposalCodec]; its identifier is [proposalIdOf] the date's. */
    const val ITEM_PROPOSAL = 2

    val dates: CollectionId = CollectionId.singleton(DATES)

    val type: SharedType = SharedType(DATES, setOf(ITEM_DATE, ITEM_PROPOSAL))

    private const val LAST = MessageId.SIZE - 1
    private const val FLIP = 0x80

    /** The date's identifier with the top bit of its last byte flipped: an involution, as ADR-094's checks. O(1). */
    fun proposalIdOf(id: MessageId): MessageId {
        val bytes = id.bytes
        bytes[LAST] = (bytes[LAST].toInt() xor FLIP).toByte()
        return checkNotNull(MessageId.fromBytes(bytes))
    }
}

/** Where a date stands for this person (ADR-110 item 2). */
sealed interface DateStatus {
    /** Both said yes to the current time. */
    data object Planned : DateStatus

    /** The partner saved this time and waits for this person's answer. */
    data object NeedsAnswer : DateStatus

    /** This person saved this time and waits for the partner's answer. */
    data object Waiting : DateStatus

    /** The partner proposed another time: accept it or propose another. */
    data class PartnerProposed(val startMillis: Long) : DateStatus

    /** This person proposed another time and waits. */
    data class Proposed(val startMillis: Long) : DateStatus
}

/** One readable date with its status as this phone sees it. */
data class DateEntry(val id: MessageId, val date: PlanDate, val status: DateStatus) {
    override fun toString(): String = "DateEntry(redacted)"
}

/** What the planner reads: readable dates, and every present date counted (unreadable ones too) for the bound. */
class DateListing(val entries: List<DateEntry>, val present: Int, val orphans: List<MessageId>) {
    val canAdd: Boolean get() = present < DateLimits.MAX_DATES
}

/**
 * The status rule (ADR-110 item 2), a pure function of the converged registers, so both phones agree. A proposal
 * counts only while it answers the date's current round and names another time: an acceptance moves the round on, so
 * it wins over a proposal made concurrently. O(1).
 */
object DateRules {
    fun status(
        date: PlanDate,
        dateByPartner: Boolean,
        proposal: DateProposal?,
        proposalByPartner: Boolean,
    ): DateStatus {
        val live = proposal?.takeIf { it.round == date.round && it.startMillis != date.startMillis }
        return when {
            live != null && proposalByPartner -> DateStatus.PartnerProposed(live.startMillis)
            live != null -> DateStatus.Proposed(live.startMillis)
            date.confirmed -> DateStatus.Planned
            dateByPartner -> DateStatus.NeedsAnswer
            else -> DateStatus.Waiting
        }
    }

    /**
     * The listing of [items] (dates and proposals in identifier order): readable dates with their status, the count
     * of present dates, and proposals whose date is gone (orphans, swept later). O(n) with a hash map.
     */
    fun listing(items: List<CollectionItem>): DateListing {
        val proposals = HashMap<MessageId, CollectionItem>()
        val dates = ArrayList<CollectionItem>()
        for (item in items) {
            when (item.type) {
                DateCollections.ITEM_DATE -> dates += item
                DateCollections.ITEM_PROPOSAL -> proposals[item.id] = item
            }
        }
        val dateIds = dates.mapTo(HashSet()) { it.id }
        val entries = dates.mapNotNull { item ->
            val date = item.value?.let(DateCodec::decode) ?: return@mapNotNull null
            val register = proposals[DateCollections.proposalIdOf(item.id)]
            val proposal = register?.value?.let(ProposalCodec::decode)
            DateEntry(
                item.id,
                date,
                status(date, item.valueByPartner, proposal, register?.valueByPartner == true),
            )
        }
        val orphans = proposals.keys.filter { DateCollections.proposalIdOf(it) !in dateIds }
        return DateListing(entries, dates.size, orphans)
    }
}

/**
 * Dates over core:shared (CLAUDE.md rule 12, ADR-110): each date is an add-wins member whose whole value is one
 * last-writer-wins register, and its proposal is a second register. Operations ride the chat ratchet (rule 19).
 *
 * Cost: a read is one bounded query of at most [DateLimits.MAX_ITEMS_READ] items, O(n) to decode; a write is one
 * engine transaction after at most one bounded read. Local writes are serialized, so the count check holds.
 */
class DateStore(private val engine: SharedEngine) {
    private val writes = Mutex()

    val listing: Flow<DateListing> =
        engine.items(DateCollections.dates, DateLimits.MAX_ITEMS_READ).map(DateRules::listing)

    /**
     * The listing read once from storage (ADR-110 amendment): a typed failure while locked or on a database fault,
     * where [listing] reads as empty. What acts on a date's absence (the reminder plan) reads this, never [listing].
     * One bounded query, O(n) to decode.
     */
    suspend fun read(): Outcome<DateListing> =
        engine.readItems(DateCollections.dates, DateLimits.MAX_ITEMS_READ).map(DateRules::listing)

    /** A fresh identifier for a date not yet added: one per editing session, so a retried Save never adds twice. */
    fun newId(): MessageId = engine.newItemId()

    /**
     * Adds [date] as [id]. Idempotent for an [id] already present. PLATFORM_RESOURCE_EXHAUSTED at
     * [DateLimits.MAX_DATES] present dates, STORAGE_LOCKED while locked, STORAGE_IO after [WRITE_TIMEOUT_MILLIS].
     */
    suspend fun add(id: MessageId, date: PlanDate): Outcome<MessageId> = bounded {
        val present = engine.items(DateCollections.dates, DateLimits.MAX_ITEMS_READ).first()
            .count { it.type == DateCollections.ITEM_DATE }
        val bytes = DateCodec.encode(date)
        var refused = false
        val written = engine.change(DateCollections.dates) {
            when {
                item(id) != null -> Unit
                present >= DateLimits.MAX_DATES -> refused = true
                else -> {
                    add(id, DateCollections.ITEM_DATE)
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

    /**
     * Replaces a present date's value, re-asserting presence (an edit concurrent with a deletion keeps the date).
     * STORAGE_NOT_FOUND when it is gone. The caller decides the round ([PlanDate.movedTo] when the time changed).
     */
    suspend fun update(id: MessageId, date: PlanDate): Outcome<Unit> = bounded {
        val bytes = DateCodec.encode(date)
        var missing = false
        val written = engine.change(DateCollections.dates) {
            if (item(id)?.type != DateCollections.ITEM_DATE) {
                missing = true
            } else {
                add(id, DateCollections.ITEM_DATE)
                setValue(id, bytes)
            }
        }
        if (missing && written is Outcome.Success) failure(ErrorCode.STORAGE_NOT_FOUND) else written
    }

    /**
     * Proposes [startMillis] for the date's current round ([current] as this phone reads it now): one register op.
     * STORAGE_NOT_FOUND when the date is gone.
     */
    suspend fun propose(id: MessageId, current: PlanDate, startMillis: Long): Outcome<Unit> = bounded {
        val proposalId = DateCollections.proposalIdOf(id)
        val bytes = ProposalCodec.encode(DateProposal(current.round, startMillis))
        var missing = false
        val written = engine.change(DateCollections.dates) {
            if (item(id)?.type != DateCollections.ITEM_DATE) {
                missing = true
            } else {
                add(proposalId, DateCollections.ITEM_PROPOSAL)
                setValue(proposalId, bytes)
            }
        }
        if (missing && written is Outcome.Success) failure(ErrorCode.STORAGE_NOT_FOUND) else written
    }

    /**
     * Accepts [startMillis] (the date's own time, or the partner's proposal): a new round, confirmed, and the proposal
     * register withdrawn, in one change. The new round makes any proposal made concurrently stale (ADR-110 item 2).
     * [anchor] is this phone's zone only when the sharing controls allow it now (rule 11, ADR-110 item 4): an accept
     * is a write like any other and never re-sends the stored zone.
     */
    suspend fun accept(id: MessageId, current: PlanDate, startMillis: Long, anchor: ZoneId?): Outcome<Unit> = bounded {
        val proposalId = DateCollections.proposalIdOf(id)
        val bytes = DateCodec.encode(current.acceptedAt(startMillis, anchor))
        var missing = false
        val written = engine.change(DateCollections.dates) {
            if (item(id)?.type != DateCollections.ITEM_DATE) {
                missing = true
            } else {
                add(id, DateCollections.ITEM_DATE)
                setValue(id, bytes)
                if (item(proposalId)?.type == DateCollections.ITEM_PROPOSAL) remove(proposalId)
            }
        }
        if (missing && written is Outcome.Success) failure(ErrorCode.STORAGE_NOT_FOUND) else written
    }

    /**
     * Removes the date and its proposal register in one change. Only a proposal is removed at the proposal's
     * identifier: a date a misbehaving partner placed there is never taken along (security review).
     */
    suspend fun remove(id: MessageId): Outcome<Unit> = bounded {
        val proposalId = DateCollections.proposalIdOf(id)
        engine.change(DateCollections.dates) {
            remove(id)
            if (item(proposalId)?.type == DateCollections.ITEM_PROPOSAL) remove(proposalId)
        }
    }

    /**
     * Removes proposal registers whose date is gone (a proposal concurrent with the partner's deletion), at most
     * [SWEEP_BATCH] per change and [SWEEP_BATCHES] changes per call, each re-checked inside its transaction.
     */
    suspend fun sweep(): Outcome<Unit> = bounded {
        var outcome: Outcome<Unit> = Outcome.Success(Unit)
        repeat(SWEEP_BATCHES) {
            val orphans = engine.items(DateCollections.dates, DateLimits.MAX_ITEMS_READ).first()
                .let(DateRules::listing).orphans.take(SWEEP_BATCH)
            if (orphans.isEmpty()) return@bounded outcome
            outcome = engine.change(DateCollections.dates) {
                orphans.forEach { orphan ->
                    if (item(DateCollections.proposalIdOf(orphan)) == null && item(orphan) != null) remove(orphan)
                }
            }
            if (outcome is Outcome.Failure) return@bounded outcome
        }
        outcome
    }

    private suspend fun <T> bounded(block: suspend () -> Outcome<T>): Outcome<T> =
        withTimeoutOrNull(WRITE_TIMEOUT_MILLIS) { writes.withLock { block() } } ?: failure(ErrorCode.STORAGE_IO)

    companion object {
        const val WRITE_TIMEOUT_MILLIS = 10_000L
        const val SWEEP_BATCH = 32
        const val SWEEP_BATCHES = 64
    }
}
