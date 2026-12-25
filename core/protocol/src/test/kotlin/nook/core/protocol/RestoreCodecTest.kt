package nook.core.protocol

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.RandomSource
import io.kotest.property.arbitrary.arbitrary
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.constant
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.orNull
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.chat.ChatCodec
import nook.core.protocol.chat.MessageId
import nook.core.protocol.history.RestoreCodec
import nook.core.protocol.history.RestoreItem
import nook.core.protocol.history.RestoreKind
import nook.core.protocol.history.RestoreMedia
import nook.core.protocol.history.RestoreMessage
import nook.core.protocol.history.RestoreSticker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Restore wire (PROTOCOL.md section 16.2, ADR-072): round trips, a frozen golden corpus and strict bounds. */
class RestoreCodecTest {

    @Test
    fun `restore messages round trip within the message bound`() = runTest {
        checkAll(PropTestConfig(iterations = 500), RestoreGenerators.message) { message ->
            val bytes = RestoreCodec.encode(message)
            assertTrue(bytes.size <= RestoreCodec.MAX_MESSAGE)
            assertEquals(message, (RestoreCodec.decode(bytes) as Outcome.Success).value)
            if (message is RestoreMessage.Page) {
                assertEquals(RestoreCodec.PAGE_OVERHEAD + message.items.sumOf(RestoreCodec::itemSize), bytes.size)
            }
        }
    }

    /**
     * Computed independently with Python's struct module from the PROTOCOL.md section 16.2 tables, not by this code.
     * Never edit an entry: a later format takes a new feature bit and new entries.
     */
    @Test
    fun `golden frames decode and encode exactly`() {
        val golden = mapOf(
            "010000000500000000" to RestoreMessage.Plan(5),
            "01000000050000000c" to RestoreMessage.Plan(5, 12),
            "03000000070102030405060708090a0b0c0d0e0f10" to RestoreMessage.Ack(7, id { (it + 1).toByte() }),
            "0400000003" to RestoreMessage.Done(3),
            "05" to RestoreMessage.Cancel,
            "0200000001000220202020202020202020202020202020150100000000000003e800000000000007d0" +
                "10101010101010101010101010101010000268691f1f1f1f1f1f1f1f1f1f1f1f1f1f1f1f0a0100000000000003e7" +
                "0003c3a921" to RestoreMessage.Page(
                    1,
                    listOf(
                        RestoreItem(
                            id { 0x20 }, mine = true, read = false, kind = RestoreKind.Text, createdAt = 1000,
                            editedAt = 2000, captureProtected = false, replyTo = id { 0x10 }, body = "hi",
                        ),
                        RestoreItem(
                            id { 0x1F }, mine = false, read = true, kind = RestoreKind.Text, createdAt = 999,
                            editedAt = null, captureProtected = true, replyTo = null, body = "\u00e9!",
                        ),
                    ),
                ),
            // Restored media (Caps bit 21, ADR-073).
            "06000000020000000000001800" to RestoreMessage.MediaPlan(2, 6144),
            "0700000001" to RestoreMessage.MediaDone(1),
            "0200000003000230303030303030303030303030303030210200000000000003e8000363617000000000000008000a69" +
                "6d6167652f77656270aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa028001e0000000" +
                "000002010200bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb2f2f2f2f2f2f2f2f2f2f" +
                "2f2f2f2f2f2f480600000000000003e700000200001000cccccccccccccccccccccccccccccccccccccccccccccccccc" +
                "cccccccccccccc02000200000a000003e8" to RestoreMessage.Page(
                    3,
                    listOf(
                        RestoreItem(
                            id { 0x30 }, mine = true, read = false, kind = RestoreKind.Photo, createdAt = 1000,
                            editedAt = null, captureProtected = false, replyTo = null, body = "cap",
                            media = RestoreMedia(
                                2048, "image/webp", ByteArray(32) { 0xAA.toByte() }, 640, 480, 0, byteArrayOf(1, 2), "",
                                ByteArray(32) { 0xBB.toByte() },
                            ),
                        ),
                        RestoreItem(
                            id { 0x2F }, mine = false, read = false, kind = RestoreKind.Sticker, createdAt = 999,
                            editedAt = null, captureProtected = true, replyTo = null, body = "",
                            sticker = RestoreSticker(
                                animated = true, sensitive = true, size = 4096,
                                contentHash = ByteArray(32) { 0xCC.toByte() },
                                width = 512, height = 512, frames = 10, durationMillis = 1000, key = null,
                            ),
                        ),
                    ),
                ),
        )
        golden.forEach { (hex, message) ->
            assertEquals(hex, RestoreCodec.encode(message).toHex())
            assertEquals(message, (RestoreCodec.decode(hex.fromHex()) as Outcome.Success).value)
        }
    }

    @Test
    fun `out of bound fields are refused with typed errors`() {
        val one = "20".repeat(16) + "0001" + "0000000000000001" + "0001" + "41"
        val refused = listOf(
            // Types 8 to 13 are the collection phase, scope and release word (Caps bit 29, ADR-103): 14 is the first
            // unknown one.
            "0e" to ErrorCode.PROTOCOL_UNKNOWN_TYPE,
            // A count beyond 2^31 - 1.
            "0180000000" to ErrorCode.PROTOCOL_INVALID_FIELD,
            // An empty page, and a page claiming 401 items.
            "02000000010000" to ErrorCode.PROTOCOL_INVALID_FIELD,
            "02000000010191" + one to ErrorCode.PROTOCOL_INVALID_FIELD,
            // Unknown flags, an unknown kind, an empty body, and a time beyond 48 bits.
            "02000000010001" + "20".repeat(16) + "2001" + "0000000000000001" + "000141" to
                ErrorCode.PROTOCOL_INVALID_FIELD,
            "02000000010001" + "20".repeat(16) + "0007" + "0000000000000001" + "000141" to
                ErrorCode.PROTOCOL_INVALID_FIELD,
            "02000000010001" + "20".repeat(16) + "0001" + "0000000000000001" + "0000" to
                ErrorCode.PROTOCOL_INVALID_FIELD,
            "02000000010001" + "20".repeat(16) + "0001" + "0001000000000000" + "000141" to
                ErrorCode.PROTOCOL_INVALID_FIELD,
            // Oldest first, and one identifier twice: pages are newest first and distinct.
            "02000000010002" + one.replaceFirst("20".repeat(16), "10".repeat(16)) + one to
                ErrorCode.PROTOCOL_INVALID_FIELD,
            "02000000010002" + one + one to ErrorCode.PROTOCOL_INVALID_FIELD,
            // A key on text, sensitivity on text, and a sensitive sticker without capture protection.
            "02000000010001" + "20".repeat(16) + "2101" + "0000000000000001" + "000141" to
                ErrorCode.PROTOCOL_INVALID_FIELD,
            "02000000010001" + "20".repeat(16) + "4801" + "0000000000000001" + "000141" to
                ErrorCode.PROTOCOL_INVALID_FIELD,
            "02000000010001" + "20".repeat(16) + "4006" + "0000000000000001" + "0000" + sticker to
                ErrorCode.PROTOCOL_INVALID_FIELD,
            // A sticker with a caption, a photo with a file name, and a media type outside the alphabet.
            "02000000010001" + "20".repeat(16) + "0006" + "0000000000000001" + "000141" + sticker to
                ErrorCode.PROTOCOL_INVALID_FIELD,
            "02000000010001" + "20".repeat(16) + "0002" + "0000000000000001" + "0000" + photo("01" + "61") to
                ErrorCode.PROTOCOL_INVALID_FIELD,
            "02000000010001" + "20".repeat(16) + "0002" + "0000000000000001" + "0000" +
                photo("00", type = "494d4147452f706e67") to ErrorCode.PROTOCOL_INVALID_FIELD,
            // An empty attachment, and a sticker beyond its byte cap.
            "02000000010001" + "20".repeat(16) + "0002" + "0000000000000001" + "0000" + photo("00", size = 0) to
                ErrorCode.PROTOCOL_INVALID_FIELD,
            "02000000010001" + "20".repeat(16) + "0006" + "0000000000000001" + "0000" +
                sticker.replaceRange(2, 10, "00180001") to ErrorCode.PROTOCOL_OVERSIZE,
            // A MediaPlan of no files that claims a size, and one with a negative size.
            "06000000000000000000000001" to ErrorCode.PROTOCOL_INVALID_FIELD,
            "060000000180000000000000" + "00" to ErrorCode.PROTOCOL_INVALID_FIELD,
        )
        refused.forEach { (hex, code) ->
            val result = RestoreCodec.decode(hex.fromHex())
            assertTrue("$hex was accepted", result is Outcome.Failure)
            assertEquals(hex, code, (result as Outcome.Failure).error.code)
        }
    }

    @Test
    fun `truncated and padded frames are refused`() {
        val frame = RestoreCodec.encode(RestoreGenerators.page.sample(RandomSource.seeded(7)).value)
        for (cut in 0 until frame.size) {
            assertTrue(RestoreCodec.decode(frame.copyOf(cut)) is Outcome.Failure)
        }
        assertTrue(RestoreCodec.decode(frame + 0) is Outcome.Failure)
        assertEquals(
            ErrorCode.PROTOCOL_OVERSIZE,
            (RestoreCodec.decode(ByteArray(RestoreCodec.MAX_MESSAGE + 1)) as Outcome.Failure).error.code,
        )
    }

    @Test
    fun `a page holding one maximum text with every field fits one message`() {
        val item = RestoreItem(
            id { 0x7F }, mine = true, read = true, kind = RestoreKind.Text, createdAt = RestoreCodec.MAX_TIME,
            editedAt = RestoreCodec.MAX_TIME, captureProtected = true, replyTo = id { 1 },
            body = "a".repeat(RestoreCodec.MAX_BODY_BYTES),
        )
        val page = RestoreMessage.Page(RestoreCodec.MAX_SEQ, listOf(item))
        val bytes = RestoreCodec.encode(page)
        assertTrue(bytes.size <= RestoreCodec.MAX_MESSAGE)
        assertEquals(page, (RestoreCodec.decode(bytes) as Outcome.Success).value)
    }

    private fun id(byte: (Int) -> Byte): MessageId = MessageId.fromBytes(ByteArray(16, byte))!!

    /** A static sticker's fields after the body: format 1, 100 bytes, a hash, 64 x 64, one frame, no duration. */
    private val sticker = "01" + "00000064" + "cc".repeat(32) + "0040" + "0040" + "0001" + "00000000"

    /** A photo's fields after the body, with [name] (length and bytes), a media [type] and a [size]. */
    private fun photo(name: String, type: String = "696d6167652f706e67", size: Long = 100): String =
        "%016x".format(size) + "%02x".format(type.length / 2) + type + "aa".repeat(32) + "0001" + "0001" +
            "00000000" + "0000" + name

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun String.fromHex(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}

/** Generators for restore messages, also the fuzz seeds. */
object RestoreGenerators {
    private val id = arbitrary { MessageId.fromBytes(Arb.byteArray(Arb.constant(16), Arb.byte()).bind())!! }
    private val time = Arb.long(0L..RestoreCodec.MAX_TIME)

    private val bytes32 = Arb.byteArray(Arb.constant(32), Arb.byte())

    private val text = arbitrary {
        RestoreItem(
            id = id.bind(),
            mine = Arb.boolean().bind(),
            read = Arb.boolean().bind(),
            kind = RestoreKind.Text,
            createdAt = time.bind(),
            editedAt = time.orNull().bind(),
            captureProtected = Arb.boolean().bind(),
            replyTo = id.orNull().bind(),
            body = Arb.string(1..60).bind().ifEmpty { "x" },
        )
    }

    private val attachment = arbitrary {
        val kind = Arb.choice(
            listOf(RestoreKind.Photo, RestoreKind.Video, RestoreKind.VoiceNote, RestoreKind.File)
                .map { Arb.constant(it) }
        ).bind()
        RestoreItem(
            id = id.bind(),
            mine = Arb.boolean().bind(),
            read = Arb.boolean().bind(),
            kind = kind,
            createdAt = time.bind(),
            editedAt = time.orNull().bind(),
            captureProtected = Arb.boolean().bind(),
            replyTo = id.orNull().bind(),
            body = Arb.string(0..40).bind(),
            media = RestoreMedia(
                size = Arb.long(1L..ChatCodec.MAX_ATTACHMENT_BYTES).bind(),
                mediaType = Arb.choice(
                    Arb.constant("image/webp"),
                    Arb.constant("video/mp4"),
                    Arb.constant("application/pdf")
                ).bind(),
                contentHash = bytes32.bind(),
                width = Arb.int(0..0xFFFF).bind(),
                height = Arb.int(0..0xFFFF).bind(),
                durationMillis = Arb.long(0L..ChatCodec.MAX_DURATION_MILLIS).bind(),
                thumbnail = Arb.byteArray(Arb.int(0..64), Arb.byte()).bind(),
                name = if (kind == RestoreKind.File) "note %d.pdf".format(Arb.int(0..99).bind()) else "",
                key = bytes32.orNull().bind(),
            ),
        )
    }

    private val sticker = arbitrary {
        val animated = Arb.boolean().bind()
        val sensitive = Arb.boolean().bind()
        RestoreItem(
            id = id.bind(),
            mine = Arb.boolean().bind(),
            read = Arb.boolean().bind(),
            kind = RestoreKind.Sticker,
            createdAt = time.bind(),
            editedAt = null,
            captureProtected = sensitive || Arb.boolean().bind(),
            replyTo = id.orNull().bind(),
            body = "",
            sticker = RestoreSticker(
                animated = animated,
                sensitive = sensitive,
                size = Arb.int(1..ChatCodec.MAX_STATIC_STICKER_BYTES).bind(),
                contentHash = bytes32.bind(),
                width = Arb.int(1..ChatCodec.MAX_STICKER_SIDE).bind(),
                height = Arb.int(1..ChatCodec.MAX_STICKER_SIDE).bind(),
                frames = if (animated) Arb.int(1..ChatCodec.MAX_STICKER_FRAMES).bind() else 1,
                durationMillis = if (animated) Arb.int(1..ChatCodec.MAX_STICKER_MILLIS).bind() else 0,
                key = bytes32.orNull().bind(),
            ),
        )
    }

    private val item = Arb.choice(text, text, attachment, sticker)

    val page: Arb<RestoreMessage.Page> = arbitrary {
        val items = Arb.list(item, 1..30).bind().distinctBy { it.id }.sortedByDescending { it.id }
        RestoreMessage.Page(Arb.long(0L..RestoreCodec.MAX_SEQ).bind(), items)
    }

    val message: Arb<RestoreMessage> = Arb.choice(
        arbitrary {
            RestoreMessage.Plan(Arb.long(0L..RestoreCodec.MAX_COUNT).bind(), Arb.long(0L..RestoreCodec.MAX_SEQ).bind())
        },
        page,
        arbitrary { RestoreMessage.Ack(Arb.long(0L..RestoreCodec.MAX_SEQ).bind(), id.bind()) },
        arbitrary { RestoreMessage.Done(Arb.long(0L..RestoreCodec.MAX_COUNT).bind()) },
        Arb.constant(RestoreMessage.Cancel),
        arbitrary {
            val items = Arb.long(0L..RestoreCodec.MAX_COUNT).bind()
            RestoreMessage.MediaPlan(items, if (items == 0L) 0L else Arb.long(0L..RestoreCodec.MAX_BYTES).bind())
        },
        arbitrary { RestoreMessage.MediaDone(Arb.long(0L..RestoreCodec.MAX_COUNT).bind()) },
        RestoreSharedGenerators.message,
        RestoreSharedGenerators.page,
    )

    fun seeds(seed: Long, count: Int): List<ByteArray> {
        val random = RandomSource.seeded(seed)
        return List(count) { RestoreCodec.encode(message.sample(random).value) }
    }
}
