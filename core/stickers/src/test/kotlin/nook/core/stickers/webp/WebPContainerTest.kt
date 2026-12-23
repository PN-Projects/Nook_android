package nook.core.stickers.webp

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.stickers.StickerLimits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.random.Random

/**
 * The sticker container (STICKERS.md section 2, ADR-070): encoder output loses its metadata (acceptance test 10),
 * canonical files pass [WebPContainer.inspect], and no input makes it throw.
 */
class WebPContainerTest {
    @Test
    fun `an encoder's still image loses exif xmp and icc and comes back canonical`() {
        val location = "GPSLatitude=37.7749;GPSLongitude=-122.4194;Model=Pixel 9".toByteArray()
        val dirty = riff(
            chunk("VP8X", vp8x(flags = 0x10 or 0x20 or 0x08 or 0x04, width = 300, height = 200)),
            chunk("ICCP", location),
            chunk("ALPH", byteArrayOf(0x01) + ByteArray(40) { 7 }),
            chunk("VP8 ", vp8(300, 200, extra = 101)),
            chunk("EXIF", location),
            chunk("XMP ", location),
        )
        val image = ok(WebPContainer.image(dirty))
        assertEquals(300, image.width)
        assertEquals(200, image.height)
        val still = WebPContainer.still(image)
        assertFalse("no metadata survives", contains(still, location))
        listOf("ICCP", "EXIF", "XMP ").forEach { assertFalse(it, contains(still, it.toByteArray())) }
        val info = ok(WebPContainer.inspect(still))
        assertEquals(WebPInfo(300, 200, animated = false, frames = 1, durationMs = 0, hasAlpha = true), info)
    }

    @Test
    fun `lossless and opaque lossy stills are single chunk files`() {
        val lossless = ok(WebPContainer.image(riff(chunk("VP8L", vp8l(512, 512, alpha = true)))))
        val file = WebPContainer.still(lossless)
        assertEquals(WebPInfo(512, 512, false, 1, 0, true), ok(WebPContainer.inspect(file)))
        val opaque = ok(WebPContainer.image(riff(chunk("VP8 ", vp8(64, 32, extra = 20)))))
        assertEquals(WebPInfo(64, 32, false, 1, 0, false), ok(WebPContainer.inspect(WebPContainer.still(opaque))))
    }

    @Test
    fun `an animation round trips with its frame count and duration`() {
        val writer = AnimationWriter(256, 256, StickerLimits.ANIMATED_CAP_BYTES)
        val frame = ok(WebPContainer.image(riff(chunk("ALPH", byteArrayOf(0, 1, 2)), chunk("VP8 ", vp8(256, 256, 33)))))
        val lossless = ok(WebPContainer.image(riff(chunk("VP8L", vp8l(256, 256, alpha = true)))))
        repeat(10) { assertTrue(writer.add(if (it % 2 == 0) frame else lossless, 100)) }
        val file = writer.finish()
        assertEquals(writer.byteSize, file.size)
        assertEquals(
            WebPInfo(256, 256, animated = true, frames = 10, durationMs = 1000, hasAlpha = true),
            ok(WebPContainer.inspect(file))
        )
    }

    @Test
    fun `the writer refuses frames past the frame duration and byte caps`() {
        val frame = ok(WebPContainer.image(riff(chunk("VP8 ", vp8(64, 64, 1000)))))
        val frames = AnimationWriter(64, 64, StickerLimits.ANIMATED_CAP_BYTES)
        repeat(StickerLimits.MAX_FRAMES) { assertTrue(frames.add(frame, StickerLimits.MIN_FRAME_MS)) }
        assertFalse(frames.add(frame, StickerLimits.MIN_FRAME_MS))
        val long = AnimationWriter(64, 64, StickerLimits.ANIMATED_CAP_BYTES)
        assertTrue(long.add(frame, StickerLimits.MAX_DURATION_MS))
        assertFalse(long.add(frame, StickerLimits.MIN_FRAME_MS))
        // One frame is about 1 KB: a 1.5 KB cap takes one and refuses the second.
        val small = AnimationWriter(64, 64, 1500)
        assertTrue(small.add(frame, 100))
        assertFalse(small.add(frame, 100))
        assertTrue(small.byteSize <= 1500)
    }

    @Test
    fun `inspect refuses metadata unknown chunks oversize canvases and bad structure`() {
        val good = WebPContainer.still(
            ok(WebPContainer.image(riff(chunk("ALPH", byteArrayOf(0, 9)), chunk("VP8 ", vp8(10, 10, 4)))))
        )
        ok(WebPContainer.inspect(good))
        refused(
            riff(
                chunk("VP8X", vp8x(0x10 or 0x08, 10, 10)),
                chunk("ALPH", byteArrayOf(0, 9)),
                chunk("VP8 ", vp8(10, 10, 4))
            )
        )
        refused(riff(chunk("VP8 ", vp8(10, 10, 4)), chunk("EXIF", byteArrayOf(1, 2))))
        refused(riff(chunk("VP8 ", vp8(513, 10, 4))))
        refused(riff(chunk("VP8L", vp8l(600, 10, alpha = false))))
        refused(
            riff(chunk("VP8X", vp8x(0x10, 10, 10)), chunk("ALPH", byteArrayOf(0, 9)), chunk("VP8 ", vp8(11, 10, 4)))
        )
        refused(good.copyOf(good.size - 1))
        refused(good + byteArrayOf(0, 0))
        refused(ByteArray(0))
        val tooBig = ByteArray(StickerLimits.ANIMATED_CAP_BYTES + 1)
        assertEquals(ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED, (WebPContainer.inspect(tooBig) as Outcome.Failure).error.code)
    }

    @Test
    fun `a static file over the static cap is refused`() {
        val big = ok(WebPContainer.image(riff(chunk("VP8 ", vp8(512, 512, StickerLimits.STATIC_CAP_BYTES)))))
        val file = WebPContainer.still(big)
        assertEquals(ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED, (WebPContainer.inspect(file) as Outcome.Failure).error.code)
    }

    @Test
    fun `no mutation or truncation of valid files makes inspect or image throw`() {
        val writer = AnimationWriter(128, 96, StickerLimits.ANIMATED_CAP_BYTES)
        val frame = ok(WebPContainer.image(riff(chunk("ALPH", byteArrayOf(1, 1, 1)), chunk("VP8 ", vp8(128, 96, 50)))))
        repeat(5) { writer.add(frame, 60) }
        val seeds = listOf(writer.finish(), WebPContainer.still(frame))
        val random = Random(42)
        repeat(20_000) {
            val base = seeds[it % seeds.size]
            val bytes = when (it % 3) {
                0 -> base.copyOf(random.nextInt(base.size + 1))
                1 -> mutate(base, random)
                else -> base.copyOf().also { b ->
                    val at = 4 + 4 * random.nextInt(b.size / 4 - 1)
                    b[at] = 0xFF.toByte()
                }
            }
            try {
                WebPContainer.inspect(bytes)
                WebPContainer.image(bytes)
            } catch (error: RuntimeException) {
                fail("threw $error on case $it")
            }
        }
    }

    private fun mutate(base: ByteArray, random: Random): ByteArray = base.copyOf().also { b ->
        repeat(1 + random.nextInt(4)) { b[random.nextInt(b.size)] = random.nextInt().toByte() }
    }

    private fun refused(bytes: ByteArray) {
        val result = WebPContainer.inspect(bytes)
        assertTrue("expected refusal, got $result", result is Outcome.Failure)
    }

    private fun <T> ok(result: Outcome<T>): T = when (result) {
        is Outcome.Success -> result.value
        is Outcome.Failure -> throw AssertionError("unexpected ${result.error.code}")
    }

    companion object {
        fun riff(vararg chunks: ByteArray): ByteArray {
            val body = chunks.fold("WEBP".toByteArray()) { acc, c -> acc + c }
            return "RIFF".toByteArray() + le32(body.size) + body
        }

        fun chunk(fourCc: String, payload: ByteArray): ByteArray {
            val pad = if (payload.size % 2 == 1) byteArrayOf(0) else ByteArray(0)
            return fourCc.toByteArray() + le32(payload.size) + payload + pad
        }

        fun vp8x(flags: Int, width: Int, height: Int): ByteArray =
            byteArrayOf(flags.toByte(), 0, 0, 0) + le24(width - 1) + le24(height - 1)

        /** A VP8 key-frame header (RFC 6386 9.1) and filler: enough for the container checks. */
        fun vp8(width: Int, height: Int, extra: Int): ByteArray {
            val header = byteArrayOf(0x10, 0x02, 0x00, 0x9D.toByte(), 0x01, 0x2A)
            return header + le16(width) + le16(height) + ByteArray(extra) { 0x55 }
        }

        fun vp8l(width: Int, height: Int, alpha: Boolean): ByteArray {
            val bits = (width - 1) or ((height - 1) shl 14) or ((if (alpha) 1 else 0) shl 28)
            return byteArrayOf(0x2F) + le32(bits) + ByteArray(12) { 0x11 }
        }

        fun contains(haystack: ByteArray, needle: ByteArray): Boolean =
            (0..haystack.size - needle.size).any { i -> needle.indices.all { haystack[i + it] == needle[it] } }

        private fun le16(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())

        private fun le24(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte())

        private fun le32(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
    }
}
