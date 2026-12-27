package nook.feature.intimacy.gallery

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.random.Random

/**
 * The size a JPEG declares, read before any decoder allocates (ADR-121 item 2, security review L): real JPEGs, a
 * crafted header that declares huge dimensions (refused by [PhotoClean]), golden refusals, every truncation and random
 * bytes (total: a size or null, never an exception).
 */
class JpegSizeTest {
    @Test
    fun `a real JPEG's size is read from its frame header`() {
        val size = requireNotNull(JpegSize.of(jpeg(160, 120)))
        assertEquals(160, size.width)
        assertEquals(120, size.height)
        assertEquals(160, size.longer)
    }

    @Test
    fun `a small JPEG that declares a huge picture is refused before anything decodes it`() {
        val crafted = jpeg(64, 48).also { declare(it, 30_000, 20_000) }
        assertEquals(30_000, JpegSize.of(crafted)?.width)
        val cleaned = PhotoClean.clean(crafted)
        assertEquals(ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED, (cleaned as Outcome.Failure).error.code)
        // Just past the bound is refused; the bound itself is kept.
        val over = jpeg(64, 48).also { declare(it, PhotoPrep.MAX_SIDE + 1, 10) }
        assertEquals(ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED, (PhotoClean.clean(over) as Outcome.Failure).error.code)
        assertTrue(PhotoClean.clean(jpeg(PhotoPrep.MAX_SIDE, 8)).isSuccess)
    }

    @Test
    fun `golden refusals and every truncation give null`() {
        assertNull(JpegSize.of(ByteArray(0)))
        assertNull(JpegSize.of(byteArrayOf(0xFF.toByte(), 0xD8.toByte())))
        // Scan data before any frame header.
        assertNull(JpegSize.of(bytes(0xFF, 0xD8, 0xFF, 0xDA, 0x00, 0x02)))
        // A segment length past the end, and a length below 2.
        assertNull(JpegSize.of(bytes(0xFF, 0xD8, 0xFF, 0xE0, 0x10, 0x00)))
        assertNull(JpegSize.of(bytes(0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x01)))
        // A zero side.
        assertNull(JpegSize.of(bytes(0xFF, 0xD8, 0xFF, 0xC0, 0x00, 0x0B, 8, 0, 0, 0, 10, 1, 1, 0x11, 0)))
        val real = jpeg(32, 32)
        val frame = frameOffset(real)
        for (cut in 0 until frame + 9) assertNull("cut $cut", JpegSize.of(real.copyOf(cut)))
    }

    @Test
    fun `fuzz - random and mutated bytes never break the reader`() {
        val random = Random(1211)
        val real = jpeg(40, 30)
        repeat(RUNS) {
            val bytes = if (random.nextBoolean()) {
                random.nextBytes(random.nextInt(0, 600)).also { if (it.size >= 2) it[0] = -1 }
            } else {
                real.copyOf().also { m -> repeat(4) { m[random.nextInt(m.size)] = random.nextInt(256).toByte() } }
            }
            JpegSize.of(bytes)?.let { assertTrue(it.width > 0 && it.height > 0) }
        }
    }

    private fun jpeg(width: Int, height: Int): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        return ByteArrayOutputStream().also { ImageIO.write(image, "jpg", it) }.toByteArray()
    }

    private fun frameOffset(jpeg: ByteArray): Int {
        var at = 2
        while (at + 3 < jpeg.size) {
            if (jpeg[at + 1].toInt() and 0xFF == 0xC0) return at
            at += 2 + (((jpeg[at + 2].toInt() and 0xFF) shl 8) or (jpeg[at + 3].toInt() and 0xFF))
        }
        error("no SOF0")
    }

    private fun declare(jpeg: ByteArray, width: Int, height: Int) {
        val at = frameOffset(jpeg)
        jpeg[at + 5] = (height shr 8).toByte()
        jpeg[at + 6] = height.toByte()
        jpeg[at + 7] = (width shr 8).toByte()
        jpeg[at + 8] = width.toByte()
    }

    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

    private companion object {
        const val RUNS = 3_000
    }
}
