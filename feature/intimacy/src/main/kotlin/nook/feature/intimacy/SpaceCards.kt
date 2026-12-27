package nook.feature.intimacy

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.common.result.getOrNull
import nook.core.games.SeededOrder
import nook.core.protocol.chat.MessageId
import nook.core.shared.SharedLimits
import nook.feature.intimacy.wire.CardWire
import nook.feature.intimacy.wire.CustomCard
import nook.feature.intimacy.wire.HeatLevel
import nook.feature.intimacy.wire.IntimacyWire
import nook.feature.intimacy.wire.Session

/** One of the couple's own cards as the page shows it. */
internal class CardView(val id: MessageId, val mine: Boolean, val level: HeatLevel, val text: String) {
    override fun toString(): String = "CardView(redacted)"
}

/**
 * The couple's own question cards (INTIMACY_MODE.md section 3.4, FR-INT-9, ADR-121 item 3): an add-wins set over
 * collection 0x0606, each card sealed under the pair key and padded to one size, so no module outside feature:intimacy
 * can read a card and none can tell a level or a length from the sealed size. Either person writes cards, imports a
 * deck ([nook.feature.intimacy.cards.DeckImport]) and removes cards; the app never inspects the text.
 *
 * Bounds: each phone keeps at most [MY_CARDS] of its own; [READ] are read. A write is O(n) for n ≤ [READ] items read
 * plus one seal per new card, in changes of at most [PER_CHANGE] cards.
 */
internal class SpaceCards(private val core: SpaceCore) {
    /** The cards, oldest first, while open and together; empty otherwise. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun view(): Flow<List<CardView>> = core.mode.flatMapLatest { m ->
        val u = (m as? Mode.Open)?.unlocked ?: return@flatMapLatest flowOf(emptyList())
        combine(core.keys.view, core.engine.items(IntimacyCollections.cards, READ)) { k, items ->
            val partner = k.partner?.let(IntimacyWire::decodeKey)
            val seal = partner?.takeIf { core.mineIs(k, u.publicKey) }?.let(u::sealFor)
            if (seal == null || u.closed) {
                emptyList()
            } else {
                items.filter { it.type == IntimacyCollections.ITEM_CARD }.mapNotNull { item ->
                    val value = item.value ?: return@mapNotNull null
                    val plain = seal.open(IntimacyCollections.CARDS, item.type, value, item.valueByPartner).getOrNull()
                        ?: return@mapNotNull null
                    val card = CardWire.decode(plain).also { plain.fill(0) } ?: return@mapNotNull null
                    CardView(item.id, !item.valueByPartner, card.level, card.text)
                }.sortedBy { it.id }
            }
        }
    }

    /** Writes one card. */
    suspend fun add(level: HeatLevel, text: String): Outcome<Unit> = addAll(listOf(CustomCard(level, text.trim())))

    /**
     * Writes [cards] (an imported deck, or one card), all or none: PROTOCOL_INVALID_FIELD for a card that breaks the
     * text rules, PLATFORM_RESOURCE_EXHAUSTED when this phone would keep more than [MY_CARDS]. A change that fails
     * part-way removes the cards it already wrote.
     */
    suspend fun addAll(cards: List<CustomCard>): Outcome<Unit> = core.withTogether { _, seal, _ ->
        if (cards.isEmpty() || cards.any { !it.isValid() }) {
            return@withTogether failure(
                ErrorCode.PROTOCOL_INVALID_FIELD
            )
        }
        val own = core.engine.items(IntimacyCollections.cards, READ).first().count { !it.valueByPartner }
        if (own + cards.size > MY_CARDS) return@withTogether failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
        val written = ArrayList<MessageId>(cards.size)
        for (batch in cards.chunked(PER_CHANGE)) {
            val values = batch.map { card ->
                val sealed = core.sealValue(seal, IntimacyCollections.CARDS, IntimacyCollections.ITEM_CARD) {
                    CardWire.encode(card)
                } ?: return@withTogether undo(written, failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE))
                core.engine.newItemId() to sealed
            }
            val changed = core.engine.change(IntimacyCollections.cards) {
                values.forEach { (id, value) ->
                    add(id, IntimacyCollections.ITEM_CARD)
                    setValue(id, value)
                }
            }
            if (changed is Outcome.Failure) return@withTogether undo(written, changed)
            written += values.map { it.first }
        }
        Outcome.Unit
    }

    /** Removes card [id] for both phones (either person may). */
    suspend fun remove(id: MessageId): Outcome<Unit> = core.withTogether { _, _, _ ->
        core.engine.change(IntimacyCollections.cards) { if (item(id) != null) remove(id) }
    }

    private suspend fun undo(written: List<MessageId>, outcome: Outcome<Unit>): Outcome<Unit> {
        for (batch in written.chunked(SharedLimits.MAX_CHANGE_OPS)) {
            core.engine.change(IntimacyCollections.cards) { batch.forEach { remove(it) } }
        }
        return outcome
    }

    companion object {
        /** This phone's own cards kept at most. */
        const val MY_CARDS = 200

        /** Cards read at most: both phones' own, with room for the partner's headroom. */
        const val READ = 2 * MY_CARDS + 16

        /** Cards per engine change: an add and a value each. */
        const val PER_CHANGE = SharedLimits.MAX_CHANGE_OPS / 2
    }
}

/**
 * The card a session of the couple's own cards shows (ADR-121 item 3): the cards at or below the session's level,
 * capped at the level both agree to now (as the bundled deck, ADR-109 item 8), in identifier order, permuted by the
 * session seed with a byte of its own, so both phones holding the same cards show the same one. Pure; O(n log n).
 */
internal object OurDeck {
    private const val OURS: Byte = 0x4F

    fun cardAt(session: Session, position: Int, cap: HeatLevel, cards: List<CardView>): CardView? {
        val level = if (cap.ordinal < session.level.ordinal) cap else session.level
        val allowed = cards.filter { it.level.ordinal <= level.ordinal }.sortedBy { it.id }
        if (allowed.isEmpty()) return null
        val order = SeededOrder.permutation(session.seed + level.code.toByte() + OURS, allowed.size)
        return allowed[order[Math.floorMod(position, allowed.size)]]
    }
}
