package nook.feature.watch.subtitle

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Properties of the own-subtitle parser and track (ADR-105): written cues read back exactly in both formats, and the
 * frame lookup agrees with a brute-force model at any position and delay.
 */
class SubtitlePropertyTest {
    private val config = PropTestConfig(seed = 20_261_225L, iterations = 300)

    private class Spec(val start: Long, val length: Long, val text: String)

    @Test
    fun `written SRT and WebVTT cues read back exactly`() = runTest {
        checkAll(config, Arb.long(0L..Long.MAX_VALUE), Arb.boolean()) { seed, vtt ->
            val random = Random(seed)
            val specs = (0 until 1 + random.nextInt(40)).map {
                val word = (0 until 1 + random.nextInt(12)).map { 'a' + random.nextInt(26) }.joinToString("")
                Spec(random.nextLong(0, 2_000_000), random.nextLong(1, 90_000), "$word$it")
            }
            val parsed = SubtitleParser.parseText(if (vtt) webVtt(specs) else srt(specs)) as SubtitleResult.Parsed
            assertEquals(0, parsed.skipped)
            assertEquals(specs.size, parsed.track.size)
            // Every cue shows at its start and is gone at its end, unless more cues than are shown cover the instant.
            specs.forEach { spec ->
                val atStart = parsed.track.textAt(spec.start, 0)?.lines().orEmpty()
                assertTrue(atStart.contains(spec.text) || crowded(specs, spec.start))
                val atEnd = parsed.track.textAt(spec.start + spec.length, 0)?.lines().orEmpty()
                assertTrue(!atEnd.contains(spec.text))
            }
        }
    }

    @Test
    fun `the frame lookup matches a brute-force model at any position and delay`() = runTest {
        checkAll(config, Arb.long(0L..1_000_000L), Arb.long(-5_000L..5_000L)) { seed, delay ->
            val random = Random(seed)
            val specs = (0 until 1 + random.nextInt(60)).map {
                Spec(random.nextLong(0, 120_000), random.nextLong(1, 20_000), "c$it")
            }
            val track = (SubtitleParser.parseText(srt(specs)) as SubtitleResult.Parsed).track
            repeat(50) {
                val position = random.nextLong(-6_000, 150_000)
                val at = position - delay
                val expected = specs.sortedWith(compareBy({ it.start }, { it.start + it.length }))
                    .filter { at >= it.start && at < it.start + it.length }
                    .takeLast(SubtitleTrack.MAX_ACTIVE)
                    .map { it.text }
                val shown = track.textAt(position, delay)?.lines() ?: emptyList()
                assertEquals(expected.toSet(), shown.toSet())
            }
        }
    }

    /** Whether more than [SubtitleTrack.MAX_ACTIVE] cues show at [at] (then the earliest started are left out). */
    private fun crowded(specs: List<Spec>, at: Long): Boolean =
        specs.count { at >= it.start && at < it.start + it.length } > SubtitleTrack.MAX_ACTIVE

    private fun srt(specs: List<Spec>): String = specs.mapIndexed { i, spec ->
        "${i + 1}\n${stamp(spec.start, ',')} --> ${stamp(spec.start + spec.length, ',')}\n${spec.text}\n"
    }.joinToString("\n")

    private fun webVtt(specs: List<Spec>): String = "WEBVTT\n\n" + specs.joinToString("\n") { spec ->
        "${stamp(spec.start, '.')} --> ${stamp(spec.start + spec.length, '.')} align:center\n${spec.text}\n"
    }

    private fun stamp(millis: Long, separator: Char): String = "%02d:%02d:%02d%c%03d".format(
        millis / 3_600_000,
        millis / 60_000 % 60,
        millis / 1_000 % 60,
        separator,
        millis % 1_000,
    )
}
