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
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.chat.MessageId
import nook.core.protocol.history.CollectionRecord
import nook.core.protocol.history.ItemRecord
import nook.core.protocol.history.OpRecord
import nook.core.protocol.history.RestoreCodec
import nook.core.protocol.history.RestoreMessage
import nook.core.protocol.history.RestoreScope
import nook.core.protocol.history.SharedRecord
import nook.core.protocol.shared.CollectionId
import nook.core.protocol.shared.OpKind
import nook.core.protocol.shared.PositionKeys
import nook.core.protocol.shared.SharedCodec
import nook.core.protocol.shared.WireOp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The collection phase and scope of a restore (PROTOCOL.md section 16.4, ADR-103): round trips, golden frames computed
 * independently with Python's struct module, refusals with typed errors, truncation and the worst-case page bound.
 */
class RestoreSharedCodecTest {

    @Test
    fun `collection phase messages round trip within the message bound`() = runTest {
        val messages = Arb.choice(RestoreSharedGenerators.message, RestoreSharedGenerators.page)
        checkAll(PropTestConfig(iterations = 500), messages) {
            val bytes = RestoreCodec.encode(it)
            assertTrue(bytes.size <= RestoreCodec.MAX_MESSAGE)
            assertEquals(it, (RestoreCodec.decode(bytes) as Outcome.Success).value)
            if (it is RestoreMessage.SharedPage) {
                assertTrue(RestoreCodec.isPage(bytes.first()))
                assertEquals(
                    RestoreCodec.SHARED_PAGE_OVERHEAD + it.records.sumOf(RestoreCodec::recordSize),
                    bytes.size,
                )
            }
        }
    }

    /**
     * Computed with Python's struct module from the PROTOCOL.md section 16.4 tables (tools: `struct.pack(">BIBI", 8, 3,
     * 1, 7)` and so on), not by this code. Never edit an entry: a later format takes a new feature bit.
     */
    @Test
    fun `golden frames decode and encode exactly`() {
        val coll = CollectionId(0x5E01, ByteArray(CollectionId.INSTANCE_SIZE))
        val item = MessageId.fromBytes(ByteArray(MessageId.SIZE) { 0x41 })!!
        val golden = mapOf(
            "08000000030100000007" to RestoreMessage.SharedPlan(3, 1, 7),
            "0a00000005" to RestoreMessage.SharedAck(5),
            "0b00000002" to RestoreMessage.SharedDone(2),
            "0c1e00000000000003e800000000000007d0" to
                RestoreMessage.Scope(RestoreScope(media = false, from = 1000, to = 2000)),
            "0c07" to RestoreMessage.Scope(RestoreScope.EVERYTHING),
            "0c00" to RestoreMessage.Scope(RestoreScope.CHAT_ONLY),
            // struct.pack(">BB", 13, 1) and (13, 0): the requester's word on its hold (amendment, re-review L-2).
            "0d01" to RestoreMessage.SharedReleased(true),
            "0d00" to RestoreMessage.SharedReleased(false),
            "09000000010004015e010000000000000000000000000000000001000000030000000200000001000000030000000000" +
                "0000090000000000000008025e010000000000000000000000000000000041414141414141414141414141414141011c" +
                "0000000000000005000000000000000400000003000000020000000000000001000200026869026131035e0100000000" +
                "000000000000000000000000000000000200000003000000000000000503414141414141414141414141414141410002" +
                "6869035e0100000000000000000000000000000000010000000100000000000000000000000101414141414141414141" +
                "4141414141414101" to RestoreMessage.SharedPage(
                    1,
                    listOf(
                        CollectionRecord(coll, true, 3, 2, 1, 3, 9, 8),
                        ItemRecord(
                            coll, item, type = 1, value = "hi".toByteArray(), valueClock = 5, valueMine = true,
                            position = "a1", positionClock = 4, positionMine = false, addMine = 3, addPartner = 2,
                            clearedMine = 0, clearedPartner = 1, deleted = false, gcPending = false, ops = 2,
                        ),
                        OpRecord(coll, false, WireOp(2, 3, 5, OpKind.SetValue, item.bytes, value = "hi".toByteArray())),
                        OpRecord(coll, true, WireOp(1, 0, 1, OpKind.Add, item.bytes, itemType = 1)),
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
        val coll = "5e01" + "00".repeat(16)
        val header = "01" + coll + "01" + "00000003" + "00000002" + "00000001" + "00000003" + "0000000000000009" +
            "0000000000000008"
        val refused = listOf(
            // A rank that is neither 0 nor 1, and a count beyond 2^31 - 1.
            "08000000030200000007" to ErrorCode.PROTOCOL_INVALID_FIELD,
            "08800000000100000007" to ErrorCode.PROTOCOL_INVALID_FIELD,
            // An empty shared page, one claiming too many records, and an unknown record kind.
            "090000000100" + "00" to ErrorCode.PROTOCOL_INVALID_FIELD,
            "0900000001ffff" + header to ErrorCode.PROTOCOL_INVALID_FIELD,
            "0900000001000104" + coll to ErrorCode.PROTOCOL_INVALID_FIELD,
            // Collection type 0, unknown origin flags, acked above the own counter, a partner clock above the clock.
            "090000000100010100000000000000000000000000000000000000" to ErrorCode.PROTOCOL_INVALID_FIELD,
            "0900000001000101" + coll + "02" + "00".repeat(32) to ErrorCode.PROTOCOL_INVALID_FIELD,
            "0900000001000101" + coll + "00" + "00000001" + "00000000" + "00000000" + "00000002" + "00".repeat(16) to
                ErrorCode.PROTOCOL_INVALID_FIELD,
            "0900000001000101" + coll + "00" + "00".repeat(16) + "0000000000000001" + "0000000000000002" to
                ErrorCode.PROTOCOL_INVALID_FIELD,
            // An operation with counter 0, and one with an Add of item type 0.
            "0900000001000103" + coll + "00" + "00000000" + "00000000" + "0000000000000001" + "01" + "41".repeat(16) +
                "01" to ErrorCode.PROTOCOL_INVALID_FIELD,
            "0900000001000103" + coll + "00" + "00000001" + "00000000" + "0000000000000001" + "01" + "41".repeat(16) +
                "00" to ErrorCode.PROTOCOL_INVALID_FIELD,
            // An item with an unknown flag, and one with an invalid position key.
            "0900000001000102" + coll + "41".repeat(16) + "01" + "40" + "00".repeat(34) to
                ErrorCode.PROTOCOL_INVALID_FIELD,
            "0900000001000102" + coll + "41".repeat(16) + "01" + "08" + "00".repeat(34) + "01" + "30" to
                ErrorCode.PROTOCOL_INVALID_FIELD,
            // A scope with an unknown flag, and one whose range runs backwards.
            "0c20" to ErrorCode.PROTOCOL_INVALID_FIELD,
            "0c1800000000000007d000000000000003e8" to ErrorCode.PROTOCOL_INVALID_FIELD,
            // A release flag that is neither 0 nor 1.
            "0d02" to ErrorCode.PROTOCOL_INVALID_FIELD,
            "0dff" to ErrorCode.PROTOCOL_INVALID_FIELD,
        )
        refused.forEach { (hex, code) ->
            val result = RestoreCodec.decode(hex.fromHex())
            assertTrue("$hex was accepted", result is Outcome.Failure)
            assertEquals(hex, code, (result as Outcome.Failure).error.code)
        }
    }

    @Test
    fun `truncated and padded shared pages are refused`() {
        val page = RestoreSharedGenerators.page.sample(RandomSource.seeded(11)).value
        val frame = RestoreCodec.encode(page)
        for (cut in 0 until frame.size) assertTrue(RestoreCodec.decode(frame.copyOf(cut)) is Outcome.Failure)
        assertTrue(RestoreCodec.decode(frame + 0) is Outcome.Failure)
        assertFalse(RestoreCodec.isPage(RestoreCodec.encode(RestoreMessage.SharedAck(1)).first()))
    }

    @Test
    fun `a truncated or padded release word is refused, and it is no page`() {
        for (released in listOf(true, false)) {
            val frame = RestoreCodec.encode(RestoreMessage.SharedReleased(released))
            assertEquals(2, frame.size)
            for (cut in 0 until frame.size) assertTrue(RestoreCodec.decode(frame.copyOf(cut)) is Outcome.Failure)
            assertTrue(RestoreCodec.decode(frame + 0) is Outcome.Failure)
            assertFalse(RestoreCodec.isPage(frame.first()))
        }
    }

    @Test
    fun `a shared page always holds at least the largest item and the largest operation`() {
        val coll = CollectionId(CollectionId.MAX_TYPE, ByteArray(CollectionId.INSTANCE_SIZE) { -1 })
        val id = MessageId.fromBytes(ByteArray(MessageId.SIZE) { 0x7F })!!
        val key = "z".repeat(PositionKeys.MAX_LENGTH)
        val value = ByteArray(SharedCodec.MAX_VALUE) { 7 }
        val records = listOf<SharedRecord>(
            CollectionRecord(coll, true, MAX, MAX, MAX, MAX, SharedCodec.MAX_CLOCK, SharedCodec.MAX_CLOCK),
            ItemRecord(
                coll, id, SharedCodec.MAX_ITEM_TYPE, value, SharedCodec.MAX_CLOCK, true, key, SharedCodec.MAX_CLOCK,
                true, MAX, MAX, MAX, MAX, deleted = true, gcPending = true, ops = 512,
            ),
            OpRecord(coll, true, WireOp(MAX, MAX, SharedCodec.MAX_CLOCK, OpKind.SetValue, id.bytes, value = value)),
            OpRecord(
                coll,
                false,
                WireOp(MAX, MAX, SharedCodec.MAX_CLOCK, OpKind.SetPosition, id.bytes, position = key),
            ),
        )
        val page = RestoreMessage.SharedPage(RestoreCodec.MAX_SEQ, records)
        val bytes = RestoreCodec.encode(page)
        assertTrue(bytes.size <= RestoreCodec.MAX_MESSAGE)
        assertEquals(page, (RestoreCodec.decode(bytes) as Outcome.Success).value)
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun String.fromHex(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private companion object {
        const val MAX = SharedCodec.MAX_COUNTER
    }
}

/** Generators for the collection phase and scope, also fuzz seeds through [RestoreGenerators.message]. */
object RestoreSharedGenerators {
    private val counter = Arb.long(0L..SharedCodec.MAX_COUNTER)
    private val clock = Arb.long(0L..SharedCodec.MAX_CLOCK)
    private val id = arbitrary { MessageId.fromBytes(Arb.byteArray(Arb.constant(MessageId.SIZE), Arb.byte()).bind())!! }
    private val collection = arbitrary {
        CollectionId(Arb.int(1..CollectionId.MAX_TYPE).bind(), Arb.byteArray(Arb.constant(16), Arb.byte()).bind())
    }
    private val key = Arb.choice(Arb.constant("a1"), Arb.constant("V"), Arb.constant("0001"), Arb.constant("zzz9"))
    private val value = Arb.byteArray(Arb.int(0..64), Arb.byte())

    private val header = arbitrary {
        val own = counter.bind()
        val clockValue = clock.bind()
        CollectionRecord(
            collection.bind(),
            Arb.boolean().bind(),
            own,
            counter.bind(),
            Arb.long(0L..own).bind(),
            Arb.long(0L..own).bind(),
            clockValue,
            Arb.long(0L..clockValue).bind(),
        )
    }

    private val item = arbitrary {
        ItemRecord(
            collection.bind(), id.bind(), Arb.int(0..SharedCodec.MAX_ITEM_TYPE).bind(), value.orNull().bind(),
            clock.bind(), Arb.boolean().bind(), key.orNull().bind(), clock.bind(), Arb.boolean().bind(),
            counter.bind(), counter.bind(), counter.bind(), counter.bind(), Arb.boolean().bind(), Arb.boolean().bind(),
            Arb.int(0..512).bind(),
        )
    }

    private val op = arbitrary {
        val kind = Arb.choice(OpKind.entries.map { Arb.constant(it) }).bind()
        val wire = WireOp(
            counter = Arb.long(1L..SharedCodec.MAX_COUNTER).bind(),
            seen = counter.bind(),
            clock = Arb.long(1L..SharedCodec.MAX_CLOCK).bind(),
            kind = kind,
            item = id.bind().bytes,
            itemType = if (kind == OpKind.Add) Arb.int(1..SharedCodec.MAX_ITEM_TYPE).bind() else 0,
            value = if (kind == OpKind.SetValue) value.bind() else null,
            position = if (kind == OpKind.SetPosition) key.bind() else null,
        )
        OpRecord(collection.bind(), Arb.boolean().bind(), wire)
    }

    private val record: Arb<SharedRecord> = Arb.choice(header, item, op)

    val page: Arb<RestoreMessage> = arbitrary {
        RestoreMessage.SharedPage(Arb.long(0L..RestoreCodec.MAX_SEQ).bind(), Arb.list(record, 1..20).bind())
    }

    private val scope = arbitrary {
        val from = Arb.long(0L..RestoreCodec.MAX_TIME).orNull().bind()
        val to = Arb.long((from ?: 0L)..RestoreCodec.MAX_TIME).orNull().bind()
        RestoreScope(Arb.boolean().bind(), Arb.boolean().bind(), Arb.boolean().bind(), from, to)
    }

    val message: Arb<RestoreMessage> = Arb.choice(
        arbitrary {
            RestoreMessage.SharedPlan(
                Arb.long(0L..RestoreCodec.MAX_COUNT).bind(),
                Arb.int(0..1).bind(),
                Arb.long(0L..RestoreCodec.MAX_SEQ).bind(),
            )
        },
        arbitrary { RestoreMessage.SharedAck(Arb.long(0L..RestoreCodec.MAX_SEQ).bind()) },
        arbitrary { RestoreMessage.SharedDone(Arb.long(0L..RestoreCodec.MAX_COUNT).bind()) },
        arbitrary { RestoreMessage.Scope(scope.bind()) },
        arbitrary { RestoreMessage.SharedReleased(Arb.boolean().bind()) },
    )
}
