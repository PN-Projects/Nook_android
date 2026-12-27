package nook.feature.planner.doodle

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** The stroke value codec (ADR-115 item 2): golden bytes, round trips, every refusal, and fuzzing for totality. */
class StrokeCodecTest {
    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

    private fun encode(stroke: Stroke): ByteArray = (StrokeCodec.encode(stroke) as Outcome.Success).value

    private fun code(bytes: ByteArray): ErrorCode? = (StrokeCodec.decode(bytes) as? Outcome.Failure)?.error?.code

    @Test
    fun `golden bytes`() {
        val stroke = Stroke(2, PenWidth.Medium, intArrayOf(100, 103, 90), intArrayOf(200, 198, 260))
        // version, style (ink 2, width 1), count 3, x0 100, y0 200 (two groups), then zigzag steps (+3, -2) and
        // (-13, +62).
        val golden = bytes(0x01, 0x0A, 0x03, 0x64, 0xC8, 0x01, 0x06, 0x03, 0x19, 0x7C)
        assertArrayEquals(golden, encode(stroke))
        assertEquals(golden.size, StrokeCodec.encodedSize(stroke))
        assertEquals(stroke, (StrokeCodec.decode(golden) as Outcome.Success).value)
    }

    @Test
    fun `a dot is one point, and the corners of the board are inside it`() {
        val dot = Stroke(0, PenWidth.Fine, intArrayOf(0), intArrayOf(0))
        assertArrayEquals(bytes(0x01, 0x00, 0x01, 0x00, 0x00), encode(dot))
        val corner = Stroke(7, PenWidth.Bold, intArrayOf(BoardSpace.WIDTH - 1, 0), intArrayOf(BoardSpace.HEIGHT - 1, 0))
        assertEquals(corner, (StrokeCodec.decode(encode(corner)) as Outcome.Success).value)
    }

    @Test
    fun `random strokes round trip, and the size is what encodedSize says`() {
        val random = Random(SEED)
        repeat(ROUNDS) {
            val stroke = randomStroke(random)
            val encoded = StrokeCodec.encode(stroke)
            if (encoded is Outcome.Success) {
                assertEquals(StrokeCodec.encodedSize(stroke), encoded.value.size)
                assertTrue(encoded.value.size <= StrokeCodec.MAX_BYTES)
                assertEquals(stroke, (StrokeCodec.decode(encoded.value) as Outcome.Success).value)
            } else {
                assertTrue(StrokeCodec.encodedSize(stroke) > StrokeCodec.MAX_BYTES)
            }
        }
    }

    @Test
    fun `a stroke too large to encode is refused, not cut`() {
        // 512 points jumping across the board: four bytes a point, more than 2 KiB.
        val xs = IntArray(StrokeCodec.MAX_POINTS) { if (it % 2 == 0) 0 else BoardSpace.WIDTH - 1 }
        val ys = IntArray(StrokeCodec.MAX_POINTS) { if (it % 2 == 0) 0 else BoardSpace.HEIGHT - 1 }
        val result = StrokeCodec.encode(Stroke(0, PenWidth.Fine, xs, ys))
        assertEquals(ErrorCode.PROTOCOL_OVERSIZE, (result as Outcome.Failure).error.code)
    }

    @Test
    fun `every malformed value is refused with its typed error`() {
        assertEquals(ErrorCode.PROTOCOL_TRUNCATED, code(ByteArray(0)))
        assertEquals(ErrorCode.PROTOCOL_TRUNCATED, code(bytes(0x01, 0x00, 0x01, 0x00)))
        assertEquals(ErrorCode.PROTOCOL_OVERSIZE, code(ByteArray(StrokeCodec.MAX_BYTES + 1) { 1 }))
        assertEquals(ErrorCode.PROTOCOL_UNSUPPORTED_VERSION, code(bytes(0x02, 0x00, 0x01, 0x00, 0x00)))
        // Reserved style bits, and the width index 3.
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, code(bytes(0x01, 0x20, 0x01, 0x00, 0x00)))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, code(bytes(0x01, 0x18, 0x01, 0x00, 0x00)))
        // No points, and more points than allowed (513).
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, code(bytes(0x01, 0x00, 0x00, 0x00, 0x00)))
        assertEquals(ErrorCode.PROTOCOL_OVERSIZE, code(bytes(0x01, 0x00, 0x81, 0x04, 0x00, 0x00)))
        // A count the bytes cannot hold.
        assertEquals(ErrorCode.PROTOCOL_TRUNCATED, code(bytes(0x01, 0x00, 0x05, 0x00, 0x00)))
        // A varint that ends early, and one with a needless zero group.
        assertEquals(ErrorCode.PROTOCOL_TRUNCATED, code(bytes(0x01, 0x00, 0x02, 0x00, 0x00, 0x02, 0x80)))
        assertEquals(ErrorCode.PROTOCOL_MALFORMED, code(bytes(0x01, 0x00, 0x01, 0x80, 0x00, 0x00)))
        // A varint longer than any field (three groups all continuing).
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, code(bytes(0x01, 0x00, 0x01, 0x80, 0x80, 0x80, 0x01, 0x00)))
        // x 3072 is just outside the board; a step below zero leaves it too.
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, code(bytes(0x01, 0x00, 0x01, 0x80, 0x18, 0x00)))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, code(bytes(0x01, 0x00, 0x02, 0x00, 0x00, 0x01, 0x00)))
        // Something after the last point.
        assertEquals(ErrorCode.PROTOCOL_TRAILING_BYTES, code(bytes(0x01, 0x00, 0x01, 0x00, 0x00, 0x00)))
    }

    @Test
    fun `fuzzing never throws, and whatever is accepted encodes back to the same bytes`() {
        val random = Random(SEED)
        val seeds = List(SEEDS) { encode(randomStroke(random, maxPoints = 40)) }
        var accepted = 0
        repeat(FUZZ_ROUNDS) { round ->
            val input = if (round % 2 == 0) {
                random.nextBytes(random.nextInt(0, FUZZ_LENGTH))
            } else {
                mutate(seeds[random.nextInt(seeds.size)], random)
            }
            when (val decoded = StrokeCodec.decode(input)) {
                is Outcome.Success -> {
                    accepted++
                    assertArrayEquals(input, encode(decoded.value))
                }
                is Outcome.Failure -> Unit
            }
        }
        // The mutations are not all refused: the accepting path is exercised too.
        assertTrue(accepted > FUZZ_ROUNDS / 100)
    }

    private fun mutate(bytes: ByteArray, random: Random): ByteArray {
        val out = bytes.copyOf()
        return when (random.nextInt(4)) {
            0 -> out.also { it[random.nextInt(it.size)] = random.nextInt(256).toByte() }
            1 -> out.copyOf(random.nextInt(out.size))
            2 -> out + random.nextBytes(random.nextInt(1, 4))
            else -> out.also { if (it.size > 4) it[2 + random.nextInt(it.size - 2)] = 0 }
        }
    }

    companion object {
        private const val SEED = 115L
        private const val ROUNDS = 2_000
        private const val SEEDS = 32
        private const val FUZZ_ROUNDS = 40_000
        private const val FUZZ_LENGTH = 64

        /** A random walk inside the board with steps of random reach, so some strokes are too large to encode. */
        fun randomStroke(random: Random, maxPoints: Int = StrokeCodec.MAX_POINTS): Stroke {
            val n = random.nextInt(1, maxPoints + 1)
            val reach = listOf(3, 60, 600, BoardSpace.WIDTH).random(random)
            val xs = IntArray(n)
            val ys = IntArray(n)
            xs[0] = random.nextInt(BoardSpace.WIDTH)
            ys[0] = random.nextInt(BoardSpace.HEIGHT)
            for (i in 1 until n) {
                xs[i] = (xs[i - 1] + random.nextInt(-reach, reach + 1)).coerceIn(0, BoardSpace.WIDTH - 1)
                ys[i] = (ys[i - 1] + random.nextInt(-reach, reach + 1)).coerceIn(0, BoardSpace.HEIGHT - 1)
            }
            return Stroke(random.nextInt(BoardSpace.PALETTE_SIZE), PenWidth.entries.random(random), xs, ys)
        }
    }
}
