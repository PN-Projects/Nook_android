package nook.feature.watch.subtitle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

/** Golden files and refusals for the own-subtitle parser (ADR-105). */
class SubtitleParserTest {

    private fun parsed(text: String): SubtitleResult.Parsed = SubtitleParser.parseText(text) as SubtitleResult.Parsed

    private fun parsedBytes(bytes: ByteArray): SubtitleResult.Parsed =
        SubtitleParser.parse(bytes) as SubtitleResult.Parsed

    private fun refused(bytes: ByteArray): SubtitleProblem {
        val result = SubtitleParser.parse(bytes) as SubtitleResult.Refused
        return result.problem
    }

    @Test
    fun `golden SRT`() {
        val srt = "1\r\n00:00:01,000 --> 00:00:04,500\r\n<i>Hello</i> there\r\nsecond line\r\n\r\n" +
            "2\r\n00:01:02,250 --> 00:01:03,000 X1:10 X2:20 Y1:5 Y2:9\r\n{\\an8}Tom &amp; Jerry &lt;3\r\n\r\n" +
            "3\n01:59:59,999 --> 02:00:00,000\nThe end\n"
        val result = parsed(srt)
        assertEquals(0, result.skipped)
        assertEquals(3, result.track.size)
        assertEquals("Hello there\nsecond line", result.track.textAt(1_000, 0))
        assertEquals("Hello there\nsecond line", result.track.textAt(4_499, 0))
        assertNull(result.track.textAt(4_500, 0))
        assertEquals("Tom & Jerry <3", result.track.textAt(62_500, 0))
        assertEquals("The end", result.track.textAt(7_199_999, 0))
        assertNull(result.track.textAt(999, 0))
    }

    @Test
    fun `golden WebVTT with header, notes, styles, identifiers, settings and short timestamps`() {
        val vtt = "WEBVTT - a film\nKind: captions\n\nNOTE this is a comment\nspanning lines\n\n" +
            "STYLE\n::cue { color: lime }\n\nintro\n00:01.000 --> 00:02.000 line:0 align:start\n" +
            "<v Ann>Hi <c.yellow>you</c></v>\n\n00:00:03.000 --> 00:00:05.000\nA <00:00:04.000>karaoke &#x1F600; line\n"
        val result = parsed(vtt)
        assertEquals(0, result.skipped)
        assertEquals(2, result.track.size)
        assertEquals("Hi you", result.track.textAt(1_500, 0))
        assertEquals("A karaoke \uD83D\uDE00 line", result.track.textAt(3_000, 0))
    }

    @Test
    fun `overlapping cues show together in start order and a long cue is found behind short ones`() {
        val builder = StringBuilder("00:00:00,000 --> 00:10:00,000\nSong\n\n")
        for (i in 0 until 100) {
            val start = 1_000L + i * 2_000
            builder.append("${stamp(start)} --> ${stamp(start + 1_000)}\nLine $i\n\n")
        }
        val track = parsed(builder.toString()).track
        assertEquals("Song\nLine 10", track.textAt(21_500, 0))
        assertEquals("Song", track.textAt(22_500, 0))
        assertNull(track.textAt(600_000, 0))
    }

    @Test
    fun `the delay shifts when cues show, both ways`() {
        val track = parsed("00:00:10,000 --> 00:00:12,000\nNow\n").track
        assertNull(track.textAt(10_000, 300))
        assertEquals("Now", track.textAt(10_300, 300))
        assertEquals("Now", track.textAt(9_500, -500))
        assertNull(track.textAt(11_500, -500))
        assertEquals("Now", track.textAt(15_000, SubtitleDelay.MAX_MILLIS))
    }

    @Test
    fun `delay steps are 100 ms within plus and minus five seconds`() {
        assertEquals(100, SubtitleDelay.step(0, later = true))
        assertEquals(-100, SubtitleDelay.step(0, later = false))
        assertEquals(5_000, SubtitleDelay.step(5_000, later = true))
        assertEquals(-5_000, SubtitleDelay.step(-5_000, later = false))
        assertEquals(-300, SubtitleDelay.step(-350, later = true))
        var delay = 0L
        repeat(80) { delay = SubtitleDelay.step(delay, later = true) }
        assertEquals(SubtitleDelay.MAX_MILLIS, delay)
        assertEquals("+0.3 s", SubtitleDelay.label(300))
        assertEquals("−1.2 s", SubtitleDelay.label(-1_200))
        assertEquals("0.0 s", SubtitleDelay.label(0))
    }

    @Test
    fun `invalid timings are skipped and counted, never accepted`() {
        val srt = "1\n00:00:01,000 --> 00:00:00,500\nbackwards\n\n" +
            "2\n00:61:00,000 --> 00:62:00,000\nbad minutes\n\n" +
            "3\n00:00:01,00 --> 00:00:02,000\ntwo-digit millis\n\n" +
            "4\n00:00:01,000 --> 00:00:01,000\nempty span\n\n" +
            "just text with no timing\n\n" +
            "5\n100:00:00,000 --> 100:00:01,000\nhours past 99\n\n" +
            "6\n00:00:05,000 --> 00:00:06,000\nkept\n"
        val result = parsed(srt)
        assertEquals(1, result.track.size)
        assertEquals(6, result.skipped)
        assertEquals("kept", result.track.textAt(5_000, 0))
    }

    @Test
    fun `a UTF-8 byte order mark is dropped`() {
        val bytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            "WEBVTT\n\n00:01.000 --> 00:02.000\nCafé\n".toByteArray(Charsets.UTF_8)
        assertEquals("Café", parsedBytes(bytes).track.textAt(1_000, 0))
    }

    @Test
    fun `invalid UTF-8 falls back to ISO-8859-1`() {
        val bytes = "1\n00:00:01,000 --> 00:00:02,000\nCaf\u00e9 cr\u00e8me\n".toByteArray(Charsets.ISO_8859_1)
        assertEquals("Café crème", parsedBytes(bytes).track.textAt(1_000, 0))
    }

    @Test
    fun `UTF-16 with a byte order mark is read`() {
        val bytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            "1\r\n00:00:01,000 --> 00:00:02,000\r\nŻółw\r\n".toByteArray(Charsets.UTF_16LE)
        assertEquals("Żółw", parsedBytes(bytes).track.textAt(1_500, 0))
    }

    @Test
    fun `refusals are typed`() {
        assertEquals(SubtitleProblem.Empty, refused(ByteArray(0)))
        assertEquals(SubtitleProblem.Empty, refused("  \n\r\n ".toByteArray()))
        assertEquals(SubtitleProblem.TooLarge, refused(ByteArray(SubtitleParser.MAX_BYTES + 1) { 'a'.code.toByte() }))
        assertEquals(SubtitleProblem.NotText, refused(byteArrayOf(0, 0, 1, 0x18, 'f'.code.toByte())))
        assertEquals(SubtitleProblem.LineTooLong, refused("x".repeat(SubtitleParser.MAX_LINE_CHARS + 1).toByteArray()))
        assertEquals(SubtitleProblem.NoCues, refused("hello\nworld\n\nno timings here\n".toByteArray()))
        assertEquals(SubtitleProblem.NoCues, refused("WEBVTT\n\nNOTE only a note\n".toByteArray()))
        val many = buildString {
            for (i in 0..SubtitleParser.MAX_CUES) append("${stamp(i * 10L)} --> ${stamp(i * 10L + 5)}\nx\n\n")
        }
        assertEquals(SubtitleProblem.TooManyCues, refused(many.toByteArray()))
    }

    @Test
    fun `a line of exactly the bound is accepted`() {
        val line = "y".repeat(SubtitleParser.MAX_LINE_CHARS)
        val result = parsed("00:00:01,000 --> 00:00:02,000\n$line\n")
        assertEquals(SubtitleParser.MAX_CUE_CHARS, result.track.textAt(1_000, 0)!!.length)
    }

    @Test
    fun `shown text is bounded in lines and characters and keeps surrogate pairs whole`() {
        val lines = (1..10).joinToString("\n") { "line $it" }
        val track = parsed("00:00:01,000 --> 00:00:02,000\n$lines\n").track
        assertEquals(SubtitleParser.MAX_CUE_LINES, track.textAt(1_000, 0)!!.lines().size)
        val emoji = "\uD83D\uDE00".repeat(SubtitleParser.MAX_CUE_CHARS)
        val shown = parsed("00:00:01,000 --> 00:00:02,000\n$emoji\n").track.textAt(1_000, 0)!!
        assertTrue(shown.length <= SubtitleParser.MAX_CUE_CHARS)
        assertTrue(!Character.isHighSurrogate(shown.last()))
    }

    @Test
    fun `markup that is not markup is kept, control characters are dropped`() {
        assertEquals("a < b and {c}", SubtitleMarkup.plain("a < b and {c}"))
        assertEquals("tab here", SubtitleMarkup.plain("tab\there"))
        assertEquals("bell", SubtitleMarkup.plain("be\u0007ll"))
        assertEquals("&unknown; &#xZZ;", SubtitleMarkup.plain("&unknown; &#xZZ;"))
        assertEquals("nul", SubtitleMarkup.plain("nu&#0;l"))
        assertEquals("x", SubtitleMarkup.plain("<b><i>x</i></b>"))
    }

    @Test
    fun `the bounded reader refuses one byte past the bound and nothing more is read`() {
        val exact = ByteArray(1_000) { 1 }
        assertEquals(1_000, readAtMost(ByteArrayInputStream(exact), 1_000)!!.size)
        val counting = object : java.io.InputStream() {
            var served = 0
            override fun read(): Int = if (served++ < 10_000) 1 else -1
        }
        assertNull(readAtMost(counting, 1_000))
        assertTrue(counting.served <= 1_001)
        assertEquals(0, readAtMost(ByteArrayInputStream(ByteArray(0)), 10)!!.size)
    }

    private fun stamp(millis: Long): String =
        "%02d:%02d:%02d,%03d".format(millis / 3_600_000, millis / 60_000 % 60, millis / 1_000 % 60, millis % 1_000)
}
