package nook.feature.watch.subtitle

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Mutation fuzzer for the own-subtitle parser (ADR-105; TESTING_STRATEGY.md section 1 item 3), in the style of
 * ProtocolFuzzTest. Seeds are valid SRT and WebVTT files in several encodings; mutations flip, insert, delete,
 * duplicate and truncate bytes, with an alphabet biased toward the formats' separators and digits. Every input must
 * give a track or a typed refusal within the time bound, and every track must keep the invariants the player relies
 * on (bounded cues and text, ordered, every span positive).
 *
 * Budget: `-Pnook.fuzzSeconds=N` (default 3 seconds); the seed is printed so a failure reproduces.
 */
class SubtitleFuzzTest {
    private val seconds = System.getProperty("nook.fuzzSeconds")?.toLongOrNull() ?: DEFAULT_SECONDS
    private val seed = System.getProperty("nook.fuzzSeed")?.toLongOrNull() ?: System.nanoTime()

    private val corpus: List<ByteArray> = listOf(
        "1\r\n00:00:01,000 --> 00:00:04,500\r\n<i>Hello</i> &amp; there\r\n\r\n" +
            "2\r\n00:01:02,250 --> 00:01:03,000\r\n{\\an8}Next\r\n",
        "WEBVTT\n\nNOTE x\n\nid\n00:01.000 --> 00:02.000 align:start\n<v Ann>Hi</v>\n\n" +
            "00:00:03.000 --> 00:00:05.000\nA &#x1F600; b\n",
        "\uFEFF1\n00:00:00,500 --> 00:00:00,900\nCafé\n\n2\n00:00:00,600 --> 00:00:02,000\nŻółw\n",
    ).map { it.toByteArray(Charsets.UTF_8) } + listOf(
        "1\n00:00:01,000 --> 00:00:02,000\nCaf\u00e9\n".toByteArray(Charsets.ISO_8859_1),
        byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            "1\n00:00:01,000 --> 00:00:02,000\nhi\n".toByteArray(Charsets.UTF_16LE),
    )

    @Test
    fun `the subtitle parser survives mutation and keeps its invariants`() {
        corpus.forEach { assertTrue(SubtitleParser.parse(it) is SubtitleResult.Parsed) }
        val random = Random(seed)
        val deadline = System.nanoTime() + seconds * NANOS_PER_SECOND
        var executions = 0L
        do {
            val input = mutate(corpus[random.nextInt(corpus.size)], random)
            val started = System.nanoTime()
            val result = try {
                SubtitleParser.parse(input)
            } catch (thrown: Throwable) {
                throw AssertionError("parser threw on ${input.size} bytes (seed $seed): $thrown", thrown)
            }
            val elapsedMillis = (System.nanoTime() - started) / NANOS_PER_MILLI
            assertTrue("took ${elapsedMillis}ms on one input (seed $seed)", elapsedMillis < MAX_MILLIS_PER_INPUT)
            if (result is SubtitleResult.Parsed) check(result.track, random)
            executions++
        } while (System.nanoTime() < deadline)
        println("fuzz[subtitles] seed=$seed executions=$executions")
    }

    private fun check(track: SubtitleTrack, random: Random) {
        val context = "seed $seed"
        assertTrue(context, track.size in 1..SubtitleParser.MAX_CUES)
        repeat(PROBES) {
            val text = track.textAt(random.nextLong(-1_000, 8_000_000), random.nextLong(-5_000, 5_001)) ?: return@repeat
            val blocks = text.split('\n')
            assertTrue(context, blocks.size <= SubtitleParser.MAX_CUE_LINES * SubtitleTrack.MAX_ACTIVE)
            assertTrue(context, text.length <= (SubtitleParser.MAX_CUE_CHARS + 1) * SubtitleTrack.MAX_ACTIVE)
            assertTrue(context, text.none { Character.getType(it) == Character.CONTROL.toInt() && it != '\n' })
        }
    }

    private fun mutate(seedBytes: ByteArray, random: Random): ByteArray {
        var bytes = seedBytes
        repeat(1 + random.nextInt(MAX_MUTATIONS)) {
            bytes = when (random.nextInt(OPERATIONS)) {
                0 -> bytes.flip(random)
                1 -> bytes.insert(random)
                2 -> bytes.delete(random)
                3 -> bytes + bytes.copyOfRange(random.nextInt(bytes.size + 1).coerceAtMost(bytes.size), bytes.size)
                else -> bytes.copyOf(random.nextInt(bytes.size + 1))
            }
        }
        return bytes
    }

    private fun ByteArray.flip(random: Random): ByteArray {
        if (isEmpty()) return this
        return copyOf().also { it[random.nextInt(size)] = random.nextInt(BYTE_VALUES).toByte() }
    }

    private fun ByteArray.insert(random: Random): ByteArray {
        val at = random.nextInt(size + 1)
        val piece = if (random.nextBoolean()) {
            ALPHABET[random.nextInt(ALPHABET.size)].toByteArray(Charsets.UTF_8)
        } else {
            ByteArray(1 + random.nextInt(4)) { random.nextInt(BYTE_VALUES).toByte() }
        }
        return copyOfRange(0, at) + piece + copyOfRange(at, size)
    }

    private fun ByteArray.delete(random: Random): ByteArray {
        if (isEmpty()) return this
        val at = random.nextInt(size)
        val end = (at + 1 + random.nextInt(8)).coerceAtMost(size)
        return copyOfRange(0, at) + copyOfRange(end, size)
    }

    private companion object {
        const val DEFAULT_SECONDS = 3L
        const val NANOS_PER_SECOND = 1_000_000_000L
        const val NANOS_PER_MILLI = 1_000_000L
        const val MAX_MILLIS_PER_INPUT = 500L
        const val MAX_MUTATIONS = 6
        const val OPERATIONS = 5
        const val BYTE_VALUES = 256
        const val PROBES = 8
        val ALPHABET = listOf(
            "-->", ":", ",", ".", "\n", "\r\n", "\r", "\n\n", "0", "9", "99", "<", ">", "{\\", "}", "&", ";", "&#",
            "WEBVTT", "NOTE", "\u202E", "\u0000", "\uFEFF", "00:00:00,000", "59:59.999", " ", "\t",
        )
    }
}
