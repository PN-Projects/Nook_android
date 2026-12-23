package nook.core.media.strip

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32
import javax.imageio.ImageIO
import kotlin.random.Random

/**
 * FR-MEDIA-2 (INTIMATE_MEDIA_PROTECTION.md section 7 test 2): files carrying location, device and time metadata come
 * out without it, and the pixels or samples are untouched.
 */
class MetadataStripperTest {
    private val location = "GPSLatitude=37.7749;GPSLongitude=-122.4194"
    private val device = "Pixel 9 Pro;Software=camera 1.2"

    @Test
    fun `jpeg loses exif xmp icc comments and trailers but decodes to the same pixels`() {
        val clean = encode(image(), "jpg")
        val exif = segment(0xE1, "Exif\u0000\u0000$location;$device".toByteArray())
        val xmp = segment(0xE1, "http://ns.adobe.com/xap/1.0/\u0000<x:xmpmeta>$location</x:xmpmeta>".toByteArray())
        val icc = segment(0xE2, "ICC_PROFILE\u0000$device".toByteArray())
        val comment = segment(0xFE, location.toByteArray())
        val adobe = segment(0xEE, "Adobe\u0000\u0064\u0000\u0000\u0000\u0000\u0001".toByteArray())
        val trailer = "MotionPhoto_Data$location".toByteArray()
        val dirty = clean.copyOfRange(0, 2) + exif + xmp + icc + comment + adobe + clean.copyOfRange(2, clean.size) +
            trailer
        val (out, report) = strip(StripFormat.Jpeg, dirty)
        assertNoMetadata(out)
        assertTrue("Adobe colour information is kept", out.indexOf("Adobe".toByteArray()) >= 0)
        assertTrue(report.removedBlocks >= 5)
        assertPixelsEqual(decode(clean), decode(out))
        // A second pass changes nothing: the output is already clean.
        assertArrayEquals(out, strip(StripFormat.Jpeg, out).first)
    }

    @Test
    fun `png keeps only drawing chunks`() {
        val clean = encode(image(), "png")
        val text = chunk("tEXt", "Comment\u0000$location".toByteArray())
        val exif = chunk("eXIf", "MM\u0000*$device".toByteArray())
        val time = chunk("tIME", byteArrayOf(7, 0xE9.toByte(), 12, 23, 10, 30, 0))
        val dirty = clean.copyOfRange(0, 33) + text + exif + time + clean.copyOfRange(33, clean.size) +
            location.toByteArray()
        val (out, report) = strip(StripFormat.Png, dirty)
        assertNoMetadata(out)
        assertTrue(report.removedBlocks >= 4)
        assertPixelsEqual(decode(clean), decode(out))
    }

    @Test
    fun `gif drops comments and application data but keeps looping`() {
        val clean = encode(image(), "gif")
        val comment = byteArrayOf(0x21, 0xFE.toByte()) + blocks(location.toByteArray())
        val xmp = byteArrayOf(0x21, 0xFF.toByte(), 11) + "XMP DataXMP".toByteArray() + blocks(device.toByteArray())
        val loop = byteArrayOf(0x21, 0xFF.toByte(), 11) + "NETSCAPE2.0".toByteArray() + byteArrayOf(3, 1, 0, 0, 0)
        val split = 13 + paletteSize(clean)
        val dirty = clean.copyOfRange(0, split) + loop + comment + xmp + clean.copyOfRange(split, clean.size)
        val (out, report) = strip(StripFormat.Gif, dirty)
        assertNoMetadata(out)
        assertTrue(out.indexOf("NETSCAPE2.0".toByteArray()) >= 0)
        assertTrue(report.removedBlocks >= 2)
        assertPixelsEqual(decode(clean), decode(out))
    }

    @Test
    fun `webp drops exif xmp and icc chunks and clears their flags`() {
        val vp8x = riffChunk("VP8X", byteArrayOf(0x2C, 0, 0, 0, 9, 0, 0, 9, 0, 0))
        val iccp = riffChunk("ICCP", device.toByteArray())
        val image = riffChunk("VP8L", ByteArray(21) { it.toByte() })
        val exif = riffChunk("EXIF", location.toByteArray())
        val xmp = riffChunk("XMP ", location.toByteArray())
        val body = "WEBP".toByteArray() + vp8x + iccp + image + exif + xmp
        val dirty = "RIFF".toByteArray() + le32(body.size) + body
        val (out, report) = strip(StripFormat.WebP, dirty)
        assertNoMetadata(out)
        assertEquals(3, report.removedBlocks)
        val expectedBody = "WEBP".toByteArray() + riffChunk("VP8X", byteArrayOf(0, 0, 0, 0, 9, 0, 0, 9, 0, 0)) + image
        assertArrayEquals("RIFF".toByteArray() + le32(expectedBody.size) + expectedBody, out)
    }

    @Test
    fun `mp4 metadata boxes become free boxes of the same size and times are zeroed`() {
        val payload = ByteArray(5000) { (it * 7).toByte() }
        val mvhd = fullBox("mvhd", 0, ByteArray(8) { 0x55 } + ByteArray(88))
        val tkhd = fullBox("tkhd", 1, ByteArray(16) { 0x66 } + ByteArray(72))
        val mdhd = fullBox("mdhd", 0, ByteArray(8) { 0x77 } + ByteArray(12))
        val stbl = box("stbl", box("stco", ByteArray(12) { 1 }))
        val udta = box("udta", box("\u00a9xyz", location.toByteArray()) + box("\u00a9mod", device.toByteArray()))
        val meta = fullBox("meta", 0, box("ilst", "com.android.version$device".toByteArray()))
        // The handler name can carry the recording app or device: zeroed, the handler type kept.
        val hdlr = fullBox("hdlr", 0, ByteArray(4) + "vide".toByteArray() + ByteArray(12) + device.toByteArray())
        val vendor = box("sefd", location.toByteArray())
        val trak = box("trak", tkhd + box("mdia", mdhd + hdlr + box("minf", stbl + vendor)) + udta + vendor)
        val moov = box("moov", mvhd + trak + meta + udta)
        val dirty = box("ftyp", "isom".toByteArray() + ByteArray(4) + "isommp42".toByteArray()) + moov +
            box("mdat", payload) + box("uuid", ByteArray(16) + device.toByteArray())
        val (out, report) = strip(StripFormat.IsoMedia, dirty)
        assertEquals("no offset moves", dirty.size, out.size)
        assertNoMetadata(out)
        assertTrue(report.removedBlocks >= 4)
        assertEquals("sample data untouched", dirty.indexOf(payload), out.indexOf(payload))
        listOf(0x55, 0x66, 0x77).forEach { mark ->
            assertFalse("times zeroed", out.indexOf(ByteArray(8) { mark.toByte() }) >= 0)
        }
        assertTrue("the sample table is kept", out.indexOf(box("stco", ByteArray(12) { 1 })) >= 0)
        assertTrue("the handler type is kept", out.indexOf("vide".toByteArray()) >= 0)
    }

    @Test
    fun `mp4 top level keeps only structural boxes and refuses timed metadata tracks`() {
        val ftyp = box("ftyp", "isom".toByteArray() + ByteArray(4) + "isommp42".toByteArray())
        val mvhd = fullBox("mvhd", 0, ByteArray(96))
        val payload = ByteArray(300) { (it * 3).toByte() }
        // A vendor box the stripper has never heard of, carrying a location: neutralized by the allowlist. Padding
        // keeps its size but not its contents.
        val vendor = box("sefd", location.toByteArray() + device.toByteArray())
        val padding = box("free", device.toByteArray()) + box("skip", location.toByteArray())
        val clean = ftyp + box("moov", mvhd) + padding + box("mdat", payload) + vendor
        val (out, _) = strip(StripFormat.IsoMedia, clean)
        assertEquals(clean.size, out.size)
        assertNoMetadata(out)
        assertTrue(out.indexOf(payload) >= 0)

        // Timed metadata (GoPro GPMF, camm), text, subtitles and timecode keep their samples (a GPS track, a reel
        // name) in mdat: such a file is refused outright, as is a track with no handler.
        for (handler in listOf("meta", "camm", "text", "sbtl", "subt", "tmcd", "hint")) {
            val hdlr = fullBox("hdlr", 0, ByteArray(4) + handler.toByteArray() + ByteArray(12))
            val trak = box("trak", fullBox("tkhd", 0, ByteArray(80)) + box("mdia", hdlr))
            val gps = ftyp + box("moov", mvhd + trak) + box("mdat", payload)
            assertEquals(ErrorCode.MEDIA_UNSUPPORTED_FORMAT, fail(StripFormat.IsoMedia, gps))
        }
        val bare = box("trak", fullBox("tkhd", 0, ByteArray(80)))
        assertEquals(ErrorCode.MEDIA_UNSUPPORTED_FORMAT, fail(StripFormat.IsoMedia, ftyp + box("moov", mvhd + bare)))
        // Fragmented files keep per-fragment boxes that are not walked: refused.
        for (fragment in listOf("moof", "sidx", "styp", "mfra")) {
            val fragmented = ftyp + box("moov", mvhd) + box(fragment, ByteArray(8)) + box("mdat", payload)
            assertEquals(ErrorCode.MEDIA_UNSUPPORTED_FORMAT, fail(StripFormat.IsoMedia, fragmented))
        }
        val mvex = ftyp + box("moov", mvhd + box("mvex", ByteArray(8))) + box("mdat", payload)
        assertEquals(ErrorCode.MEDIA_UNSUPPORTED_FORMAT, fail(StripFormat.IsoMedia, mvex))
        val video = box("trak", box("mdia", fullBox("hdlr", 0, ByteArray(4) + "vide".toByteArray() + ByteArray(12))))
        val (kept, _) = strip(StripFormat.IsoMedia, ftyp + box("moov", mvhd + video) + box("mdat", payload))
        assertTrue("an ordinary video track is kept", kept.indexOf("vide".toByteArray()) >= 0)
    }

    @Test
    fun `mp4 sample entries lose the compressor name and vendor boxes and only self-contained data is accepted`() {
        val ftyp = box("ftyp", "isom".toByteArray() + ByteArray(4) + "isommp42".toByteArray())
        val mvhd = fullBox("mvhd", 0, ByteArray(96))
        val avcC = box("avcC", ByteArray(12) { 0x42 })
        // A video sample entry: 8 bytes of SampleEntry, then VisualSampleEntry; the 32-byte compressor name is at 42.
        val fields = ByteArray(78).also { device.take(32).toByteArray().copyInto(it, 42) }
        val avc1 = box("avc1", fields + avcC + box("Xvnd", location.toByteArray()) + ByteArray(4))
        val stsd = fullBox("stsd", 0, byteArrayOf(0, 0, 0, 1) + avc1)
        val stbl = box("stbl", stsd + box("stco", ByteArray(12) { 1 }) + box("Xtbl", location.toByteArray()))
        fun dref(entry: ByteArray) = box("dinf", fullBox("dref", 0, byteArrayOf(0, 0, 0, 1) + entry))
        fun movie(entry: ByteArray, mdias: Int = 1): ByteArray {
            val hdlr = fullBox("hdlr", 0, ByteArray(4) + "vide".toByteArray() + ByteArray(12))
            val minf = box("minf", fullBox("vmhd", 0, ByteArray(8)) + dref(entry) + stbl)
            val mdia = box("mdia", fullBox("mdhd", 0, ByteArray(20)) + hdlr + minf)
            val trak = box("trak", fullBox("tkhd", 0, ByteArray(80)) + List(mdias) { mdia }.reduce(ByteArray::plus))
            return ftyp + box("moov", mvhd + trak) + box("mdat", ByteArray(64) { 9 })
        }
        // A self-contained reference (flag 1) whose payload is a desktop path: kept, the payload zeroed.
        val selfContained = box("url ", byteArrayOf(0, 0, 0, 1) + location.toByteArray())
        val dirty = movie(selfContained)
        val (out, _) = strip(StripFormat.IsoMedia, dirty)
        assertEquals(dirty.size, out.size)
        assertNoMetadata(out)
        assertTrue("codec configuration is kept", out.indexOf(avcC) >= 0)
        assertTrue("the sample table is kept", out.indexOf(box("stco", ByteArray(12) { 1 })) >= 0)
        // An external reference (an alias to a file elsewhere) names a path: refused.
        val external = box("alis", byteArrayOf(0, 0, 0, 0) + device.toByteArray())
        assertEquals(ErrorCode.MEDIA_UNSUPPORTED_FORMAT, fail(StripFormat.IsoMedia, movie(external)))
        assertEquals(ErrorCode.MEDIA_UNSUPPORTED_FORMAT, fail(StripFormat.IsoMedia, movie(box("urn ", ByteArray(8)))))
        // A second mdia could hide a metadata track behind the video handler that was checked.
        assertEquals(ErrorCode.MEDIA_UNSUPPORTED_FORMAT, fail(StripFormat.IsoMedia, movie(selfContained, mdias = 2)))
    }

    @Test
    fun `formats are detected by magic bytes and image brands of iso media are refused`() {
        assertEquals(StripFormat.Jpeg, MetadataStripper.detect(encode(image(), "jpg")))
        assertEquals(StripFormat.Png, MetadataStripper.detect(encode(image(), "png")))
        assertEquals(StripFormat.Gif, MetadataStripper.detect(encode(image(), "gif")))
        val brands = "heic".toByteArray() + ByteArray(4) + "mif1heic".toByteArray()
        val heic = box("ftyp", brands) + box("meta", ByteArray(8))
        assertEquals(null, MetadataStripper.detect(heic))
        assertEquals(ErrorCode.MEDIA_UNSUPPORTED_FORMAT, fail(StripFormat.IsoMedia, heic))
        assertEquals(null, MetadataStripper.detect("plain text".toByteArray()))
    }

    @Test
    fun `size limits hold whatever the input claims`() {
        val jpeg = encode(image(), "jpg")
        val result = MetadataStripper.strip(
            StripFormat.Jpeg,
            ByteArrayInputStream(jpeg),
            ByteArrayOutputStream(),
            maxBytes = 100,
        )
        assertEquals(ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED, (result as Outcome.Failure).error.code)
        val hugeMoov = box("ftyp", "isom".toByteArray() + ByteArray(4)) +
            ByteBuffer.allocate(8).putInt(Int.MAX_VALUE).put("moov".toByteArray()).array()
        val claimed = MetadataStripper.strip(
            StripFormat.IsoMedia,
            ByteArrayInputStream(hugeMoov),
            ByteArrayOutputStream(),
            maxBytes = Long.MAX_VALUE,
            maxBuffered = 1024,
        )
        assertEquals(ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED, (claimed as Outcome.Failure).error.code)
    }

    @Test
    fun `mutated inputs never crash and always give a typed result`() {
        val random = Random(SEED)
        val seeds = mapOf(
            StripFormat.Jpeg to encode(image(), "jpg"),
            StripFormat.Png to encode(image(), "png"),
            StripFormat.Gif to encode(image(), "gif"),
            StripFormat.IsoMedia to box("ftyp", "isom".toByteArray() + ByteArray(4)) +
                box("moov", fullBox("mvhd", 0, ByteArray(96))) + box("mdat", ByteArray(64)),
            StripFormat.WebP to "RIFF".toByteArray() + le32(4 + 30) + "WEBP".toByteArray() +
                riffChunk("VP8L", ByteArray(21)),
        )
        seeds.forEach { (format, seed) ->
            repeat(MUTATIONS) {
                val input = mutate(seed, random)
                val result = MetadataStripper.strip(
                    format,
                    ByteArrayInputStream(input),
                    ByteArrayOutputStream(),
                    maxBytes = 1L shl 20,
                    maxBuffered = 1L shl 20,
                )
                assertTrue(result is Outcome.Success || result is Outcome.Failure)
            }
        }
    }

    // ---- helpers --------------------------------------------------------------------------------------------------

    private fun strip(format: StripFormat, input: ByteArray): Pair<ByteArray, StripReport> {
        val out = ByteArrayOutputStream()
        val result = MetadataStripper.strip(format, ByteArrayInputStream(input), out, maxBytes = input.size + 1L)
        return out.toByteArray() to (result as Outcome.Success).value
    }

    private fun fail(format: StripFormat, input: ByteArray): ErrorCode {
        val result = MetadataStripper.strip(format, ByteArrayInputStream(input), ByteArrayOutputStream(), 1L shl 20)
        return (result as Outcome.Failure).error.code
    }

    private fun assertNoMetadata(out: ByteArray) {
        listOf("GPS", "37.7749", "Pixel", "Software", "xmpmeta", "ICC_PROFILE", "MotionPhoto", "android.version")
            .forEach { assertFalse("'$it' is gone", out.indexOf(it.toByteArray()) >= 0) }
    }

    private fun image(): BufferedImage = BufferedImage(48, 32, BufferedImage.TYPE_INT_RGB).also { img ->
        for (x in 0 until 48) for (y in 0 until 32) img.setRGB(x, y, (x * 5 shl 16) or (y * 7 shl 8) or 90)
    }

    private fun encode(image: BufferedImage, format: String): ByteArray =
        ByteArrayOutputStream().also { ImageIO.write(image, format, it) }.toByteArray()

    private fun decode(bytes: ByteArray): BufferedImage = checkNotNull(ImageIO.read(ByteArrayInputStream(bytes)))

    private fun assertPixelsEqual(a: BufferedImage, b: BufferedImage) {
        assertEquals(a.width, b.width)
        assertEquals(a.height, b.height)
        for (x in 0 until a.width) for (y in 0 until a.height) assertEquals(a.getRGB(x, y), b.getRGB(x, y))
    }

    private fun segment(marker: Int, body: ByteArray): ByteArray =
        byteArrayOf(0xFF.toByte(), marker.toByte(), (body.size + 2 shr 8).toByte(), (body.size + 2).toByte()) + body

    private fun chunk(type: String, data: ByteArray): ByteArray {
        val crc = CRC32().apply {
            update(type.toByteArray())
            update(data)
        }.value
        return ByteBuffer.allocate(12 + data.size).putInt(data.size).put(type.toByteArray()).put(data)
            .putInt(crc.toInt()).array()
    }

    private fun blocks(data: ByteArray): ByteArray = data.toList().chunked(255)
        .flatMap { listOf(it.size.toByte()) + it }.toByteArray() + byteArrayOf(0)

    private fun paletteSize(gif: ByteArray): Int {
        val flags = gif[10].toInt()
        return if (flags and 0x80 != 0) 3 * (2 shl (flags and 7)) else 0
    }

    private fun riffChunk(type: String, data: ByteArray): ByteArray =
        type.toByteArray() + le32(data.size) + data + (if (data.size % 2 == 1) byteArrayOf(0) else byteArrayOf())

    private fun le32(value: Int): ByteArray = ByteArray(4) { (value shr (8 * it)).toByte() }

    private fun box(type: String, body: ByteArray): ByteArray =
        ByteBuffer.allocate(8 + body.size).putInt(8 + body.size).put(type.toByteArray(Charsets.ISO_8859_1)).put(body)
            .array()

    private fun fullBox(type: String, version: Int, body: ByteArray): ByteArray =
        box(type, byteArrayOf(version.toByte(), 0, 0, 0) + body)

    private fun mutate(seed: ByteArray, random: Random): ByteArray {
        val bytes = seed.copyOf(if (random.nextInt(4) == 0) random.nextInt(1, seed.size + 1) else seed.size)
        repeat(random.nextInt(1, 8)) { bytes[random.nextInt(bytes.size)] = random.nextInt(256).toByte() }
        return bytes
    }

    private fun ByteArray.indexOf(needle: ByteArray): Int {
        outer@ for (i in 0..size - needle.size) {
            for (j in needle.indices) if (this[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    private companion object {
        const val SEED = 68L
        const val MUTATIONS = 400
    }
}
