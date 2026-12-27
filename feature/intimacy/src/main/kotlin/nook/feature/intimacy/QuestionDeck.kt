package nook.feature.intimacy

import android.content.Context
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import nook.core.games.Card
import nook.core.games.Deck
import nook.core.games.DeckFormat
import nook.core.games.DeckParse
import nook.core.games.SeededOrder
import nook.feature.intimacy.crypto.MutualMatch
import nook.feature.intimacy.wire.HeatLevel
import nook.feature.intimacy.wire.Session
import java.io.IOException

/** The boundaries map's topics: identifiers 1 to 24, frozen; names are string resources in the same order. */
internal object Topics {
    val ids: IntArray = IntArray(MutualMatch.MAX_TOPICS) { it + 1 }
}

/**
 * The bundled question cards (core:assets `decks/just_us.tsv`, licensed in assets/LICENSES.tsv, ADR-109 item 8):
 * original, non-graphic prompts whose category is a heat level. A session shows the cards at or below its level, in an
 * order both phones derive from the session seed ([SeededOrder]). Pure; O(n) for n cards.
 */
internal class QuestionDeck(private val deck: Deck) {
    /** The cards of [level] and below, in identifier order. */
    fun upTo(level: HeatLevel): List<Card> = deck.cards
        .filter { card -> HeatLevel.ofCategory(card.category)?.let { it.ordinal <= level.ordinal } == true }
        .sortedBy { it.id }

    /**
     * The card at [position] of [session]'s order, at the session's level capped at [cap]: the level both agree to now
     * ([HeatLevel.agreed]), checked on the phone that shows the card (security review). A session written above it,
     * or a heat level lowered during a session, never shows a card above what this person chose. Both phones compute
     * the same cap once their stances have arrived, so they show the same card. Null when no card fits.
     */
    fun cardAt(session: Session, position: Int, cap: HeatLevel = session.level): Card? {
        val level = if (cap.ordinal < session.level.ordinal) cap else session.level
        val cards = upTo(level)
        if (cards.isEmpty()) return null
        val order = SeededOrder.permutation(session.seed + level.code.toByte(), cards.size)
        return cards[order[Math.floorMod(position, cards.size)]]
    }

    companion object {
        const val ASSET = "decks/just_us.tsv"

        /** A deck whose every category is a heat level, or null (fail closed: no card shows). */
        fun from(text: String): QuestionDeck? {
            val parsed = DeckFormat.parse(text) as? DeckParse.Valid ?: return null
            if (parsed.deck.cards.any { HeatLevel.ofCategory(it.category) == null }) return null
            return QuestionDeck(parsed.deck)
        }
    }
}

/** Reads the bundled deck once (bounded at [DeckFormat.MAX_CHARS] bytes) and keeps it; null when unreadable. */
internal class AssetQuestionDeck(private val context: Context, private val io: CoroutineDispatcher) {
    private val lock = Mutex()
    private var cached: QuestionDeck? = null

    suspend fun deck(): QuestionDeck? = lock.withLock {
        cached ?: withContext(io) { read() }?.also { cached = it }
    }

    private fun read(): QuestionDeck? = try {
        context.applicationContext.assets.open(QuestionDeck.ASSET).use { input ->
            val buffer = ByteArray(DeckFormat.MAX_CHARS + 1)
            var filled = 0
            while (filled < buffer.size) {
                val read = input.read(buffer, filled, buffer.size - filled)
                if (read < 0) break
                filled += read
            }
            if (filled > DeckFormat.MAX_CHARS) null else QuestionDeck.from(String(buffer, 0, filled, Charsets.UTF_8))
        }
    } catch (_: IOException) {
        null
    }
}
