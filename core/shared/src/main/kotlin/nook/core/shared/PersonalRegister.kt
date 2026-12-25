package nook.core.shared

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.shared.CollectionId

/** What a [PersonalRegister] holds as this phone sees it. Values may be personal: never printed. */
class PersonalView<T>(
    /** This person's own published value; null when nothing is published (or it is unreadable). */
    val mine: T?,
    /** The partner's published value; null when they share nothing, withdrew it, or it is unreadable here. */
    val partner: T?,
    /**
     * More items than any honest pair of phones writes ([PersonalRegister.MAX_ITEMS]): only the first are read and
     * this phone publishes nothing new until the extra items are gone.
     */
    val crowded: Boolean,
) {
    override fun toString(): String = "PersonalView(redacted)"
}

/**
 * State that only its owner writes and the partner only reads (ADR-092): one register per author in one collection,
 * for example the time zone and sleep window each person chooses to share. Each phone keeps at most one item of its
 * own; the engine's authenticated author ([CollectionItem.valueByPartner]) tells whose an item is, so the value
 * carries no "who" field that could be forged or go stale after a restore.
 *
 * Publishing null removes this phone's item: once the operations reach the partner's phone the value is gone there
 * (the remove clears the item's value, and compaction drops the partner's copy of the write at once), which is how a
 * person withdraws something they shared. It rides the shared engine, so the chat ratchet (CLAUDE.md rule 19), the
 * outbox while apart and acknowledged delivery (rule 17) all apply unchanged (rule 12).
 *
 * Cost: every read and publish looks at no more than [MAX_ITEMS] items, O(1); a publish is one engine transaction and
 * writes nothing when the published value is already the one present.
 */
class PersonalRegister<T>(
    private val engine: SharedEngine,
    private val collection: CollectionId,
    private val itemType: Int,
    private val codec: ValueCodec<T>,
) {
    private val writes = Mutex()

    val view: Flow<PersonalView<T>> = engine.items(collection, MAX_ITEMS).map { items -> viewOf(items) }

    /**
     * Changes when a restore released the shared hold (ADR-103 amendment): a publisher whose write the hold refused
     * publishes again then.
     */
    val writable: Flow<Long> = engine.holdReleases

    /**
     * Makes this phone's value [value], or withdraws it when null. Idempotent: publishing what is already present
     * writes nothing. PLATFORM_RESOURCE_EXHAUSTED when the collection is crowded (see [PersonalView.crowded]) and a
     * new item would be needed; otherwise the engine's errors (STORAGE_LOCKED while locked, PROTOCOL_OVERSIZE).
     *
     * While a restore's shared hold stands (ADR-103) only a withdrawal is written, and only on the source of the
     * restore in an owner-written type (amendment C). A different value is refused, and the value published before is
     * withdrawn instead, so nothing the person no longer chose stays shared (CLAUDE.md rule 11). The caller publishes
     * again once [writable] changes. The failure code says what is shared now (security review L-E):
     * - PEER_STATE_DIVERGED: held, and nothing of this phone's stays shared (the old value was withdrawn, or there
     *   was none).
     * - PEER_ILLEGAL_TRANSITION: held, and the hold refused the withdrawal too (the requester of a restore, or an item
     *   the partner also added): the old value is still shared until the release.
     * - any other code: the withdrawal itself failed (STORAGE_LOCKED, for example) and the old value is still shared.
     *
     * Known limits (security review, ADR-092 item 1): the decision reads at most [MAX_ITEMS] items in identifier
     * order, outside the write transaction. A partner build that crowds the collection with lower identifiers can
     * push this phone's item out of that window, and a read that comes back empty (the shared state hidden, a query
     * error) looks like "nothing of mine"; a withdrawal then writes nothing until the next change of input.
     */
    suspend fun publish(value: T?): Outcome<Unit> = writes.withLock {
        val items = engine.items(collection, MAX_ITEMS).first()
        val mine = items.filter(::isMine)
        val bytes = value?.let(codec::encode)
        val keep = mine.firstOrNull()
        when {
            bytes == null && mine.isEmpty() -> Outcome.Success(Unit)
            bytes != null && mine.size == 1 && keep?.value?.contentEquals(bytes) == true -> Outcome.Success(Unit)
            bytes != null && keep == null && items.size >= MAX_ITEMS -> failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
            else -> {
                val written = engine.change(collection) {
                    // Extra items of this phone (none in normal use) are removed, so exactly one or none remains.
                    mine.forEach { if (bytes == null || it !== keep) remove(it.id) }
                    if (bytes != null) {
                        val id = keep?.id ?: engine.newItemId()
                        // Re-asserts presence, so a write concurrent with a stray remove keeps the value (add-wins).
                        add(id, itemType)
                        setValue(id, bytes)
                    }
                }
                val held = (written as? Outcome.Failure)?.error?.code == ErrorCode.PEER_STATE_DIVERGED
                when {
                    !held || mine.isEmpty() -> written
                    // A withdrawal the hold refused: the old value stays shared until the release.
                    bytes == null -> failure(ErrorCode.PEER_ILLEGAL_TRANSITION)
                    // Held by a restore: the new value cannot be written, but the old one must not stay shared.
                    else -> withdrawHeld(mine)
                }
            }
        }
    }

    /** Withdraws [mine] under the hold; the outcome follows the codes [publish] documents. */
    private suspend fun withdrawHeld(mine: List<CollectionItem>): Outcome<Unit> {
        val withdrawn = engine.change(collection) { mine.forEach { remove(it.id) } }
        return when {
            withdrawn is Outcome.Success -> failure(ErrorCode.PEER_STATE_DIVERGED)
            (withdrawn as Outcome.Failure).error.code == ErrorCode.PEER_STATE_DIVERGED ->
                failure(ErrorCode.PEER_ILLEGAL_TRANSITION)
            else -> withdrawn
        }
    }

    /**
     * The partner's item is the one whose value the partner wrote; if a partner build ever kept several, the newest
     * identifier wins, the same choice on every read. Unreadable values count as nothing shared.
     */
    private fun viewOf(items: List<CollectionItem>): PersonalView<T> {
        var mine: CollectionItem? = null
        var partner: CollectionItem? = null
        for (item in items) {
            if (item.valueByPartner) {
                if (partner == null || item.id.text > partner.id.text) partner = item
            } else if (mine == null && isMine(item)) {
                mine = item
            }
        }
        return PersonalView(
            mine = mine?.value?.let(codec::decode),
            partner = partner?.value?.let(codec::decode),
            crowded = items.size >= MAX_ITEMS,
        )
    }

    /**
     * This phone's own item: one whose value this phone wrote. An item without a value is neither person's (its value
     * author reads as this phone's by default, but a partner build may have added it): it is never chosen to carry
     * this phone's value and never removed by a withdrawal.
     */
    private fun isMine(item: CollectionItem): Boolean = !item.valueByPartner && item.value != null

    companion object {
        /** Items read at most: one per phone, with room for a stray one while a fix travels. */
        const val MAX_ITEMS = 8
    }
}
