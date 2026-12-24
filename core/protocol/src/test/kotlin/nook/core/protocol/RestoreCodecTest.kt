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
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.orNull
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.chat.MessageId
import nook.core.protocol.history.RestoreCodec
import nook.core.protocol.history.RestoreItem
import nook.core.protocol.history.RestoreKind
import nook.core.protocol.history.RestoreMessage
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
            "06" to ErrorCode.PROTOCOL_UNKNOWN_TYPE,
            // A count beyond 2^31 - 1.
            "0180000000" to ErrorCode.PROTOCOL_INVALID_FIELD,
            // An empty page, and a page claiming 401 items.
            "02000000010000" to ErrorCode.PROTOCOL_INVALID_FIELD,
            "02000000010191" + one to ErrorCode.PROTOCOL_INVALID_FIELD,
            // Unknown flags, an unknown kind, an empty body, and a time beyond 48 bits.
            "02000000010001" + "20".repeat(16) + "2001" + "0000000000000001" + "000141" to
                ErrorCode.PROTOCOL_INVALID_FIELD,
            "02000000010001" + "20".repeat(16) + "0002" + "0000000000000001" + "000141" to
                ErrorCode.PROTOCOL_INVALID_FIELD,
            "02000000010001" + "20".repeat(16) + "0001" + "0000000000000001" + "0000" to
                ErrorCode.PROTOCOL_INVALID_FIELD,
            "02000000010001" + "20".repeat(16) + "0001" + "0001000000000000" + "000141" to
                ErrorCode.PROTOCOL_INVALID_FIELD,
            // Oldest first, and one identifier twice: pages are newest first and distinct.
            "02000000010002" + one.replaceFirst("20".repeat(16), "10".repeat(16)) + one to
                ErrorCode.PROTOCOL_INVALID_FIELD,
            "02000000010002" + one + one to ErrorCode.PROTOCOL_INVALID_FIELD,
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

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun String.fromHex(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}

/** Generators for restore messages, also the fuzz seeds. */
object RestoreGenerators {
    private val id = arbitrary { MessageId.fromBytes(Arb.byteArray(Arb.constant(16), Arb.byte()).bind())!! }
    private val time = Arb.long(0L..RestoreCodec.MAX_TIME)

    private val item = arbitrary {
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
    )

    fun seeds(seed: Long, count: Int): List<ByteArray> {
        val random = RandomSource.seeded(seed)
        return List(count) { RestoreCodec.encode(message.sample(random).value) }
    }
}
