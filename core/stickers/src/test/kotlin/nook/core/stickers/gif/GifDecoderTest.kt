package nook.core.stickers.gif

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.lang.management.ManagementFactory
import kotlin.random.Random

/**
 * The streaming GIF decoder (STICKERS.md section 3 and acceptance test 1): known answers against Pillow's decoding,
 * disposal and transparency, memory that does not grow with the frame count, and total parsing.
 */
class GifDecoderTest {
    @Test
    fun `frames match pillow's decoding through code growth and table resets`() {
        val gif = resource("noise.gif")
        val expected = resource("noise.rgba")
        val animation = ok(GifDecoder.probe(gif))
        assertEquals(64, animation.width)
        assertEquals(48, animation.height)
        assertEquals(4, animation.frameCount)
        assertEquals(listOf(40, 120, 70, 200), (0 until 4).map(animation::delayMs))
        val reader = animation.reader()
        val frameBytes = 64 * 48 * 4
        for (i in 0 until 4) {
            assertArrayEquals(
                "frame $i",
                expected.copyOfRange(i * frameBytes, (i + 1) * frameBytes),
                rgba(reader.next())
            )
        }
        assertTrue(!reader.hasNext)
    }

    @Test
    fun `interlaced rows land where pillow puts them`() {
        val animation = ok(GifDecoder.probe(resource("interlaced.gif")))
        assertArrayEquals(resource("interlaced.rgba"), rgba(animation.reader().next()))
    }

    @Test
    fun `disposal to background and to previous and transparency composite correctly`() {
        val red = 0xFFFF0000.toInt()
        val green = 0xFF00FF00.toInt()
        val blue = 0xFF0000FF.toInt()
        val gif = TestGif(4, 4, intArrayOf(red, green, blue, 0xFF000000.toInt()))
            .frame(0, 0, 4, 4, IntArray(16) { 0 }, disposal = 1)
            .frame(1, 1, 2, 2, intArrayOf(1, 1, 3, 1), disposal = 3, transparent = 3)
            .frame(0, 0, 1, 1, intArrayOf(2), disposal = 2)
            .frame(3, 3, 1, 1, intArrayOf(1))
            .bytes()
        val reader = ok(GifDecoder.probe(gif)).reader()
        val first = reader.next().copyOf()
        assertTrue(first.all { it == red })
        val second = reader.next().copyOf()
        assertEquals(green, second[1 * 4 + 1])
        assertEquals("transparent index keeps what was below", red, second[2 * 4 + 1])
        // Frame 2 restores frame 1's area to before it (all red), then draws blue at 0,0.
        val third = reader.next().copyOf()
        assertEquals(red, third[1 * 4 + 1])
        assertEquals(blue, third[0])
        // Frame 3 clears frame 2's area to transparent.
        val fourth = reader.next()
        assertEquals(0, fourth[0])
        assertEquals(green, fourth[15])
    }

    @Test
    fun `reading many frames allocates nothing per frame`() {
        val many = TestGif(200, 200, IntArray(4) { 0xFF000000.toInt() or it * 0x404040 })
        repeat(300) { f -> many.frame(0, 0, 200, 200, IntArray(200 * 200) { (it + f) % 4 }) }
        val animation = ok(GifDecoder.probe(many.bytes()))
        assertEquals(300, animation.frameCount)
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val reader = animation.reader()
        val canvas = reader.next()
        val before = threads.getThreadAllocatedBytes(Thread.currentThread().threadId())
        while (reader.hasNext) assertSame(canvas, reader.next())
        val allocated = threads.getThreadAllocatedBytes(Thread.currentThread().threadId()) - before
        // 299 frames of 160 KB each decode into the same canvas: far below one frame's worth of allocation.
        assertTrue("allocated $allocated bytes", allocated < 64 * 1024)
    }

    @Test
    fun `broken and hostile inputs give typed errors or fewer frames, never exceptions`() {
        assertEquals(ErrorCode.MEDIA_UNSUPPORTED_FORMAT, (GifDecoder.probe(ByteArray(3)) as Outcome.Failure).error.code)
        val huge = TestGif(4000, 4000, intArrayOf(0, 0)).bytes()
        assertEquals(ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED, (GifDecoder.probe(huge) as Outcome.Failure).error.code)
        val seeds = listOf(resource("noise.gif"), resource("interlaced.gif"))
        val random = Random(3)
        repeat(3_000) {
            val base = seeds[it % 2]
            val bytes = if (it % 2 == 0) {
                base.copyOf(random.nextInt(base.size + 1))
            } else {
                mutate(base, random, 1 + random.nextInt(6))
            }
            try {
                val probed = GifDecoder.probe(bytes)
                if (probed is Outcome.Success) {
                    val reader = probed.value.reader()
                    while (reader.hasNext) reader.next()
                }
            } catch (error: RuntimeException) {
                fail("threw $error on case $it")
            }
        }
    }

    private fun mutate(base: ByteArray, random: Random, times: Int): ByteArray = base.copyOf().also { b ->
        repeat(times) { b[random.nextInt(b.size)] = random.nextInt().toByte() }
    }

    private fun rgba(argb: IntArray): ByteArray = ByteArray(argb.size * 4).also { out ->
        argb.forEachIndexed { i, p ->
            out[4 * i] = (p shr 16).toByte()
            out[4 * i + 1] = (p shr 8).toByte()
            out[4 * i + 2] = p.toByte()
            out[4 * i + 3] = (p ushr 24).toByte()
        }
    }

    private fun resource(name: String): ByteArray =
        checkNotNull(javaClass.getResourceAsStream("/gif/$name")) { name }.use { it.readBytes() }

    private fun <T> ok(result: Outcome<T>): T = when (result) {
        is Outcome.Success -> result.value
        is Outcome.Failure -> throw AssertionError("unexpected ${result.error.code}")
    }
}

/**
 * Writes GIF89a test files with an uncompressed LZW stream: a clear code before every run of literals short enough
 * that the code width never grows, which every decoder must read.
 */
class TestGif(private val width: Int, private val height: Int, private val palette: IntArray) {
    private val body = ByteArrayOutputStream()

    fun frame(
        left: Int,
        top: Int,
        w: Int,
        h: Int,
        indexes: IntArray,
        disposal: Int = 0,
        transparent: Int = -1,
        delayCs: Int = 5,
    ): TestGif {
        val flags = (disposal shl 2) or (if (transparent >= 0) 1 else 0)
        body.write(
            byteArrayOf(0x21, 0xF9.toByte(), 4, flags.toByte(), delayCs.toByte(), 0, maxOf(transparent, 0).toByte(), 0)
        )
        body.write(0x2C)
        listOf(left, top, w, h).forEach {
            body.write(it and 0xFF)
            body.write(it shr 8)
        }
        body.write(0)
        val codeSize = tableBits()
        body.write(codeSize)
        val stream = lzw(indexes, codeSize)
        stream.toList().chunked(255).forEach { block ->
            body.write(block.size)
            body.write(block.toByteArray())
        }
        body.write(0)
        return this
    }

    fun bytes(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("GIF89a".toByteArray())
        listOf(width, height).forEach {
            out.write(it and 0xFF)
            out.write(it shr 8)
        }
        val bits = tableBits()
        out.write(0x80 or (bits - 1))
        out.write(0)
        out.write(0)
        for (i in 0 until (1 shl bits)) {
            val c = palette.getOrElse(i) { 0 }
            out.write(c shr 16 and 0xFF)
            out.write(c shr 8 and 0xFF)
            out.write(c and 0xFF)
        }
        out.write(body.toByteArray())
        out.write(0x3B)
        return out.toByteArray()
    }

    private fun tableBits(): Int = maxOf(2, 32 - Integer.numberOfLeadingZeros(maxOf(palette.size - 1, 1)))

    private fun lzw(indexes: IntArray, minSize: Int): ByteArray {
        val clear = 1 shl minSize
        val width = minSize + 1
        val run = clear - 2
        val out = ByteArrayOutputStream()
        var buffer = 0L
        var bits = 0
        fun put(code: Int) {
            buffer = buffer or (code.toLong() shl bits)
            bits += width
            while (bits >= 8) {
                out.write((buffer and 0xFF).toInt())
                buffer = buffer ushr 8
                bits -= 8
            }
        }
        indexes.toList().chunked(maxOf(run, 1)).forEach { part ->
            put(clear)
            part.forEach(::put)
        }
        put(clear + 1)
        if (bits > 0) out.write((buffer and 0xFF).toInt())
        return out.toByteArray()
    }
}
