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
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.chat.MessageId
import nook.core.protocol.history.DayItem
import nook.core.protocol.history.DayRange
import nook.core.protocol.history.HistoryCodec
import nook.core.protocol.history.HistoryMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** History mirror wire (PROTOCOL.md section 16, ADR-071): round trips, a frozen golden corpus and strict bounds. */
class HistoryCodecTest {

    @Test
    fun `history messages round trip within the message bound`() = runTest {
        checkAll(PropTestConfig(iterations = 500), HistoryGenerators.message) { message ->
            val bytes = HistoryCodec.encode(message)
            assertTrue(bytes.size <= HistoryCodec.MAX_MESSAGE)
            assertEquals(message, (HistoryCodec.decode(bytes) as Outcome.Success).value)
        }
    }

    /**
     * Computed independently with Python's struct module from the PROTOCOL.md section 16 tables, not by this code.
     * Never edit an entry: a later format takes a new feature bit and new entries.
     */
    @Test
    fun `golden frames decode and encode exactly`() {
        val golden = mapOf(
            "010000000102030405" to HistoryMessage.Start(0x0102030405L),
            "0200000000000003e80100004a3800004a4200000005" + "aa".repeat(16) to HistoryMessage.Digest(
                1000,
                listOf(DayRange(19000, 19010, 5, ByteArray(16) { 0xAA.toByte() })),
            ),
            "03000000000000000100004e2001010002" + "0102030405060708090a0b0c0d0e0f10" + "01" + "20".repeat(16) + "00"
                to HistoryMessage.DayItems(
                    since = 1,
                    day = 20000,
                    page = 1,
                    last = true,
                    answer = false,
                    items = listOf(
                        DayItem(MessageId.fromBytes(ByteArray(16) { (it + 1).toByte() })!!, mine = true),
                        DayItem(MessageId.fromBytes(ByteArray(16) { 0x20 })!!, mine = false),
                    ),
                ),
        )
        golden.forEach { (hex, message) ->
            assertEquals(hex, HistoryCodec.encode(message).toHex())
            assertEquals(message, (HistoryCodec.decode(hex.fromHex()) as Outcome.Success).value)
        }
    }

    @Test
    fun `out of bound fields are refused with typed errors`() {
        val refused = listOf(
            "09" to ErrorCode.PROTOCOL_UNKNOWN_TYPE,
            // A pairing time beyond 48 bits.
            "010001000000000000" to ErrorCode.PROTOCOL_INVALID_FIELD,
            // No ranges, then a range that ends before it starts, then a day beyond the year 2243.
            "0200000000000003e800" to ErrorCode.PROTOCOL_INVALID_FIELD,
            "0200000000000003e80100004a4200004a3800000005" + "aa".repeat(16) to ErrorCode.PROTOCOL_INVALID_FIELD,
            "0200000000000003e801000186a1000186a100000005" + "aa".repeat(16) to ErrorCode.PROTOCOL_INVALID_FIELD,
            // Page 16, unknown flags, an unknown item mark, and the same identifier twice.
            "03000000000000000100004e20100100" + "00" to ErrorCode.PROTOCOL_INVALID_FIELD,
            "03000000000000000100004e20000800" + "00" to ErrorCode.PROTOCOL_INVALID_FIELD,
            // Ranges out of order, and ranges sharing a day: a day is compared once per message.
            "0200000000000003e802" + range(5, 6) + range(1, 2) to ErrorCode.PROTOCOL_INVALID_FIELD,
            "0200000000000003e802" + range(1, 5) + range(5, 6) to ErrorCode.PROTOCOL_INVALID_FIELD,
            // Page 15 that is not the last, so its day would wait forever.
            "03000000000000000100004e200f000000" to ErrorCode.PROTOCOL_INVALID_FIELD,
            // "Not covered" is one empty last page: not with items, not later than page 0, not without last.
            "03000000000000000100004e2000050001" + "11".repeat(16) + "00" to ErrorCode.PROTOCOL_INVALID_FIELD,
            "03000000000000000100004e20010500" + "00" to ErrorCode.PROTOCOL_INVALID_FIELD,
            "03000000000000000100004e20000400" + "00" to ErrorCode.PROTOCOL_INVALID_FIELD,
            "03000000000000000100004e2000010001" + "11".repeat(16) + "02" to ErrorCode.PROTOCOL_INVALID_FIELD,
            "03000000000000000100004e2000010002" + ("11".repeat(16) + "00").repeat(2) to
                ErrorCode.PROTOCOL_INVALID_FIELD,
        )
        refused.forEach { (hex, code) ->
            val result = HistoryCodec.decode(hex.fromHex())
            assertTrue("$hex was accepted", result is Outcome.Failure)
            assertEquals(hex, code, (result as Outcome.Failure).error.code)
        }
    }

    @Test
    fun `truncated and padded frames are refused`() {
        val frame = HistoryCodec.encode(HistoryGenerators.message.sample(RandomSource.seeded(7)).value)
        for (cut in 0 until frame.size) {
            assertTrue(HistoryCodec.decode(frame.copyOf(cut)) is Outcome.Failure)
        }
        assertTrue(HistoryCodec.decode(frame + 0) is Outcome.Failure)
        assertEquals(
            ErrorCode.PROTOCOL_OVERSIZE,
            (HistoryCodec.decode(ByteArray(HistoryCodec.MAX_MESSAGE + 1)) as Outcome.Failure).error.code,
        )
    }

    @Test
    fun `a full page fits one message`() {
        val items = List(HistoryCodec.MAX_PAGE_ITEMS) { i ->
            // The first two bytes hold the index, so all 400 identifiers differ (the codec refuses repeats).
            val id = ByteArray(16) { b -> if (b < 2) (i shr (8 * (1 - b))).toByte() else 0x5A }
            DayItem(MessageId.fromBytes(id)!!, i % 2 == 0)
        }
        val page = HistoryMessage.DayItems(HistoryCodec.MAX_SINCE, HistoryCodec.MAX_DAY, 15, true, true, items)
        val bytes = HistoryCodec.encode(page)
        assertTrue(bytes.size <= HistoryCodec.MAX_MESSAGE)
        assertEquals(page, (HistoryCodec.decode(bytes) as Outcome.Success).value)
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun String.fromHex(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}

/** Generators for history messages, also the fuzz seeds. */
object HistoryGenerators {
    private val since = Arb.long(0L..HistoryCodec.MAX_SINCE)
    private val day = Arb.int(0..HistoryCodec.MAX_DAY)

    /** Sorted, disjoint ranges, as the codec requires: at most 50,000 + 32 × 1,101 days, under MAX_DAY. */
    private val ranges = arbitrary {
        var next = Arb.int(0..HistoryCodec.MAX_DAY / 2).bind()
        List(Arb.int(1..HistoryCodec.MAX_RANGES).bind()) {
            val from = next + Arb.int(0..100).bind()
            val to = from + Arb.int(0..1000).bind()
            next = to + 1
            val hash = Arb.byteArray(Arb.constant(16), Arb.byte()).bind()
            DayRange(from, to, Arb.long(0L..HistoryCodec.MAX_COUNT).bind(), hash)
        }
    }

    private val item = arbitrary {
        DayItem(MessageId.fromBytes(Arb.byteArray(Arb.constant(16), Arb.byte()).bind())!!, Arb.boolean().bind())
    }

    val message: Arb<HistoryMessage> = Arb.choice(
        arbitrary { HistoryMessage.Start(since.bind()) },
        arbitrary { HistoryMessage.Digest(since.bind(), ranges.bind()) },
        arbitrary {
            val items = Arb.list(item, 0..40).bind().distinctBy { it.id }
            val page = Arb.int(0 until HistoryCodec.MAX_PAGES).bind()
            HistoryMessage.DayItems(
                since.bind(),
                day.bind(),
                page,
                page == HistoryCodec.MAX_PAGES - 1 || Arb.boolean().bind(),
                Arb.boolean().bind(),
                items,
            )
        },
        arbitrary {
            HistoryMessage.DayItems(since.bind(), day.bind(), 0, true, Arb.boolean().bind(), emptyList(), true)
        },
    )

    fun seeds(seed: Long, count: Int): List<ByteArray> {
        val random = RandomSource.seeded(seed)
        return List(count) { HistoryCodec.encode(message.sample(random).value) }
    }
}

/** One range on the wire: from, to, count 0 and a zero hash. */
private fun range(from: Int, to: Int): String = "%08x%08x%08x".format(from, to, 0) + "00".repeat(16)
