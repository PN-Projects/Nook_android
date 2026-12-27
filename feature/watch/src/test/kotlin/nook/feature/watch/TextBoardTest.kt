package nook.feature.watch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-113: at most three lines show, each for six seconds; the partner's are spoken at most every two seconds. */
class TextBoardTest {

    @Test
    fun aLineShowsForSixSecondsThenLeaves() {
        val board = TextBoard().add("hello", mine = false, nowMillis = 1_000)
        assertEquals(listOf("hello"), board.items.map { it.text })
        assertEquals(7_000L, board.nextExpiryMillis)
        assertEquals(1, board.prune(6_999).items.size)
        val gone = board.prune(7_000)
        assertTrue(gone.items.isEmpty())
        assertNull(gone.nextExpiryMillis)
        assertNull("nothing is spoken once it left", gone.announcement)
    }

    @Test
    fun aFourthLinePushesOutTheOldest() {
        var board = TextBoard()
        listOf("one", "two", "three", "four").forEachIndexed { index, text ->
            board = board.add(text, mine = index % 2 == 0, nowMillis = 100L * index)
        }
        assertEquals(listOf("two", "three", "four"), board.items.map { it.text })
        assertEquals("ids stay unique", 3, board.items.map { it.id }.toSet().size)
        repeat(100) { board = board.add("flood $it", mine = false, nowMillis = 500) }
        assertEquals(TextBoard.VISIBLE, board.items.size)
    }

    @Test
    fun expiredLinesDoNotCountAgainstTheThree() {
        var board = TextBoard()
        board = board.add("a", mine = true, nowMillis = 0)
        board = board.add("b", mine = true, nowMillis = 0)
        board = board.add("c", mine = true, nowMillis = 10_000)
        assertEquals("the first two had their time", listOf("c"), board.items.map { it.text })
    }

    @Test
    fun thePartnersLinesAreSpokenAtMostEveryTwoSecondsAndMineNever() {
        var board = TextBoard().add("mine", mine = true, nowMillis = 0)
        assertNull(board.announcement)
        board = board.add("first", mine = false, nowMillis = 100)
        assertEquals("first", board.announcement?.text)
        board = board.add("too soon", mine = false, nowMillis = 1_500)
        assertEquals("the earlier one stays; no new speech", "first", board.announcement?.text)
        board = board.add("later", mine = false, nowMillis = 2_100)
        assertEquals("later", board.announcement?.text)
    }

    @Test
    fun pruningWithNothingToDropKeepsTheSameValue() {
        val board = TextBoard().add("x", mine = false, nowMillis = 0)
        assertSame(board, board.prune(10))
    }

    @Test
    fun aLineNeverShowsItsTextInALogLine() {
        val board = TextBoard().add("our secret", mine = false, nowMillis = 0)
        assertTrue(!board.items.single().toString().contains("secret"))
    }
}
