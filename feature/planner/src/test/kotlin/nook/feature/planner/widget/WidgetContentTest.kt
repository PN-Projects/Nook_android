package nook.feature.planner.widget

import nook.core.protocol.chat.MessageId
import nook.core.shared.Entry
import nook.feature.planner.countdown.Countdown
import nook.feature.planner.countdown.CountdownCheck
import nook.feature.planner.countdown.CountdownWhen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.random.Random

/**
 * ADR-114: the widget's content rules as pure functions. Under any state the widget shows only "Nook", a number, or
 * (unlocked, discreet mode off) the next countdown's title with its days; it never shows a title while locked or in
 * discreet mode, and nothing else of anyone's data can reach it.
 */
class WidgetContentTest {
    private val zone: ZoneId = ZoneOffset.UTC
    private val today = LocalDate.of(2026, 12, 27)
    private val now = today.atStartOfDay(zone).toInstant().toEpochMilli() + HOUR
    private val todayDay = today.toEpochDay()

    private object Labels : WidgetLabels {
        override val brand = "Nook"
        override val today = "Today"

        override fun number(days: Long) = days.toString()

        override fun daysToGo(days: Long) = "$days days to go"
    }

    private fun entry(seed: Int, title: String, date: LocalDate): Entry<Countdown> {
        val countdown = (Countdown.of(title, CountdownWhen.OnDay(date)) as CountdownCheck.Valid).countdown
        return Entry(MessageId.of(seed.toLong(), ByteArray(10) { seed.toByte() }), countdown)
    }

    @Test
    fun `the next countdown is the nearest one ahead, today counting as zero days`() {
        val list = listOf(
            entry(1, "Passed", today.minusDays(3)),
            entry(2, "Later", today.plusDays(40)),
            entry(3, "Visit", today.plusDays(12)),
        )
        val next = WidgetRules.next(list, now, zone)
        assertEquals("Visit", next?.title)
        assertEquals(12L, next?.days)
        assertEquals(0L, WidgetRules.next(listOf(entry(4, "Now", today)), now, zone)?.days)
        val gone = listOf(entry(5, "Gone", today.minusDays(1)))
        assertNull("only passed ones: nothing ahead", WidgetRules.next(gone, now, zone))
        assertNull(WidgetRules.next(emptyList(), now, zone))
    }

    @Test
    fun `unlocked shows the title and days, discreet mode only the number`() {
        val next = NextUp("Visit", 12)
        assertEquals(WidgetFace.Titled("Visit", 12), WidgetRules.face(true, false, next, null, todayDay))
        assertEquals(WidgetFace.Days(12), WidgetRules.face(true, true, next, null, todayDay))
        assertEquals(WidgetFace.Brand, WidgetRules.face(true, false, null, LastDays(5, todayDay), todayDay))
        assertEquals(WidgetFace.Brand, WidgetRules.face(true, true, null, LastDays(5, todayDay), todayDay))
        val discreet = WidgetText.lines(WidgetFace.Days(12), Labels)
        assertEquals("12", discreet.large)
        assertNull(discreet.small)
        assertEquals("12", discreet.description)
    }

    @Test
    fun `locked shows the last number counted down, or Nook, and ignores anything read before`() {
        val stale = NextUp("Secret title", 3)
        assertEquals(WidgetFace.Brand, WidgetRules.face(false, false, stale, null, todayDay))
        assertEquals(WidgetFace.Days(9), WidgetRules.face(false, false, stale, LastDays(9, todayDay), todayDay))
        assertEquals(WidgetFace.Days(7), WidgetRules.face(false, true, stale, LastDays(9, todayDay - 2), todayDay))
        val passed = WidgetRules.face(false, false, stale, LastDays(1, todayDay - 2), todayDay)
        assertEquals("past its date", WidgetFace.Brand, passed)
        assertEquals("a clock set back counts no days", 9L, WidgetRules.remembered(LastDays(9, todayDay + 3), todayDay))
        assertNull("a corrupt number reads as none", WidgetRules.remembered(LastDays(-4, todayDay), todayDay))
        assertNull(WidgetRules.remembered(LastDays(WidgetRules.MAX_DAYS + 1, todayDay), todayDay))
    }

    @Test
    fun `what is kept is a number and a day only`() {
        assertEquals(LastDays(12, todayDay), WidgetRules.memory(NextUp("Visit", 12), todayDay))
        assertNull("nothing ahead clears it", WidgetRules.memory(null, todayDay))
    }

    @Test
    fun `property - a title appears only unlocked with discreet mode off, and nothing else personal ever appears`() {
        val random = Random(SEED)
        repeat(RUNS) {
            val title = "zq" + List(random.nextInt(1, 40)) { ALPHABET[random.nextInt(ALPHABET.length)] }
                .joinToString("")
            // Data the widget must never show, present in the same process: it has no way in.
            val partnerName = "name" + random.nextInt()
            val message = "message" + random.nextInt()
            val shown = random.nextBoolean()
            val discreet = random.nextBoolean()
            val next = if (random.nextInt(4) == 0) null else NextUp(title, random.nextLong(0, WidgetRules.MAX_DAYS))
            val last = if (random.nextBoolean()) {
                null
            } else {
                LastDays(random.nextLong(-5, 200), todayDay - random.nextLong(0, 300))
            }
            val face = WidgetRules.face(shown, discreet, next, last, todayDay)
            val lines = WidgetText.lines(face, Labels)
            val text = listOfNotNull(lines.large, lines.small, lines.description)
            val titled = text.any { it.contains(title) }
            assertEquals(shown && !discreet && next != null, titled)
            assertFalse(text.any { it.contains(partnerName) || it.contains(message) })
            when (face) {
                WidgetFace.Brand -> assertEquals(listOf("Nook", "Nook"), listOf(lines.large, lines.description))
                is WidgetFace.Days -> assertTrue(lines.large.all(Char::isDigit) && lines.small == null)
                is WidgetFace.Titled -> assertTrue(shown && !discreet)
            }
        }
    }

    @Test
    fun `the midnight tick is the next local midnight, also across a daylight-saving change`() {
        val paris = ZoneId.of("Europe/Paris")
        val beforeChange = LocalDate.of(2027, 3, 27).atTime(22, 0).atZone(paris).toInstant().toEpochMilli()
        val midnight = LocalDate.of(2027, 3, 28).atStartOfDay(paris).toInstant().toEpochMilli()
        assertEquals(midnight, WidgetRules.nextMidnight(beforeChange, paris))
        assertEquals(todayDay, WidgetRules.epochDay(now, zone))
    }

    private companion object {
        const val HOUR = 3_600_000L
        const val SEED = 114L
        const val RUNS = 2_000
        const val ALPHABET = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ "
    }
}
