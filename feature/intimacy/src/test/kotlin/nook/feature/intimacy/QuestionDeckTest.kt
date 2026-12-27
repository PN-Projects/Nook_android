package nook.feature.intimacy

import nook.feature.intimacy.wire.ActivityKind
import nook.feature.intimacy.wire.HeatLevel
import nook.feature.intimacy.wire.Session
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The bundled question cards (ADR-109 item 8): the shipped file parses, every heat level has cards, a session shows
 * only cards at or below its level in an order both phones derive alike, and the built-in content stays non-graphic
 * (a word screen over every card, INTIMACY_MODE.md principle 6).
 */
class QuestionDeckTest {
    private val text: String by lazy {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        File(requireNotNull(dir), "core/assets/src/main/assets/${QuestionDeck.ASSET}").readText(Charsets.UTF_8)
    }

    private val deck: QuestionDeck by lazy { requireNotNull(QuestionDeck.from(text)) }

    @Test
    fun `the shipped deck parses with every level present`() {
        for (level in HeatLevel.entries) assertTrue(deck.upTo(level).isNotEmpty())
        assertEquals(CARDS, deck.upTo(HeatLevel.Spicy).size)
        assertTrue(deck.upTo(HeatLevel.Romantic).size < deck.upTo(HeatLevel.Flirty).size)
    }

    @Test
    fun `a session shows only cards at or below its level, in the same order on both phones`() {
        val seed = ByteArray(16) { it.toByte() }
        val session = Session(ByteArray(16), ActivityKind.QuestionCards, HeatLevel.Flirty, seed)
        val allowed = deck.upTo(HeatLevel.Flirty).map { it.id }.toSet()
        val first = (0 until 30).map { requireNotNull(deck.cardAt(session, it)).id }
        assertTrue(first.all { it in allowed })
        val again = (0 until 30).map { requireNotNull(QuestionDeck.from(text)?.cardAt(session, it)).id }
        assertEquals(first, again)
        // One full cycle shows every allowed card once.
        assertEquals(allowed, first.take(allowed.size).toSet())
        assertNotNull(deck.cardAt(session, -1))
    }

    @Test
    fun `a card never shows above the agreed level, whatever the session says`() {
        // Security review: the phone that shows the card caps it at the level both agree to now.
        val session = Session(ByteArray(16), ActivityKind.QuestionCards, HeatLevel.Spicy, ByteArray(16) { 7 })
        val gentle = deck.upTo(HeatLevel.Romantic).map { it.id }.toSet()
        val shown = (0 until 30).map { requireNotNull(deck.cardAt(session, it, HeatLevel.Romantic)).id }
        assertTrue(shown.all { it in gentle })
        // A cap above the session's own level changes nothing.
        assertEquals(
            (0 until 10).map { deck.cardAt(session, it)?.id },
            (0 until 10).map { deck.cardAt(session, it, HeatLevel.Spicy)?.id },
        )
    }

    @Test
    fun `a deck with an unknown level is refused`() {
        assertNull(QuestionDeck.from("1\tromantic\tHello\n2\texplicit\tNo"))
        assertNull(QuestionDeck.from(""))
    }

    @Test
    fun `built-in cards stay non-graphic`() {
        val screen = listOf(
            "sex", "nude", "naked", "genital", "orgasm", "penis", "vagina", "breast", "porn", "explicit", "fetish",
            "bdsm", "kink", "strip",
        )
        val cards = deck.upTo(HeatLevel.Spicy)
        for (card in cards) {
            val words = card.text.lowercase().split(Regex("[^a-z]+"))
            for (word in screen) assertTrue("card ${card.id} uses $word", word !in words)
        }
    }

    private companion object {
        const val CARDS = 48
    }
}
