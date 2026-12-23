package nook.core.protocol

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.RandomSource
import io.kotest.property.arbitrary.arbitrary
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.chat.ChatCodec
import nook.core.protocol.chat.ChatMessage
import nook.core.protocol.chat.DecodedChat
import nook.core.protocol.chat.MessageId
import nook.core.protocol.shared.CollectionId
import nook.core.protocol.shared.OpKind
import nook.core.protocol.shared.PositionKeys
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.protocol.shared.SharedCodec
import nook.core.protocol.shared.SharedMessage
import nook.core.protocol.shared.SummaryEntry
import nook.core.protocol.shared.WireOp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Shared sync wire (PROTOCOL.md section 12.4, ADR-066): round trips, a frozen golden corpus, strict bounds, collection
 * identifiers and fractional position keys.
 */
class SharedCodecTest {
    private val item = ByteArray(16) { 0x11 }
    private val first = CollectionId(1, ByteArray(16) { (it + 1).toByte() })
    private val second = CollectionId(2, ByteArray(16) { 0x22 })

    @Test
    fun `shared messages round trip within the message bound`() = runTest {
        checkAll(PropTestConfig(iterations = 500), SharedGenerators.message) { message ->
            val bytes = SharedCodec.encode(message)
            assertTrue(bytes.size <= SharedCodec.MAX_MESSAGE)
            assertEquals(message, SharedCodec.decode(bytes).value())
        }
    }

    /**
     * The hex strings were computed independently with Python's struct module from the PROTOCOL.md section 12.4
     * tables, not by this code. Never edit an entry: a later format takes a new feature bit and new entries.
     */
    @Test
    fun `shared messages match the frozen corpus in both directions`() {
        val corpus = listOf(
            SharedMessage.Summary(listOf(1, 2), listOf(SummaryEntry(first, 3, 5)), last = true) to
                "01050200010002000100010102030405060708090a0b0c0d0e0f100000000300000005",
            SharedMessage.Summary(emptyList(), emptyList(), last = false, first = false) to "0100000000",
            SharedMessage.Summary(emptyList(), emptyList(), last = true, answer = true) to "0107000000",
            SharedMessage.Summary(emptyList(), emptyList(), last = false) to "0104000000",
            SharedMessage.Ops(
                7,
                second,
                listOf(
                    WireOp(1, 0, 1, OpKind.Add, item, itemType = 1),
                    WireOp(2, 0, 2, OpKind.SetValue, item, value = "hi".toByteArray()),
                    WireOp(3, 1, 5, OpKind.SetPosition, item, position = "V"),
                    WireOp(4, 2, 9, OpKind.Remove, item),
                ),
            ) to
                "020000000700022222222222222222222222222222222204000000010000000000000000000000010111111111111111" +
                "111111111111111111010000000200000000000000000000000203111111111111111111111111111111110002686900" +
                "000003000000010000000000000005041111111111111111111111111111111101560000000400000002000000000000" +
                "00090211111111111111111111111111111111",
            SharedMessage.Ack(7, SummaryEntry(second, 2, 4)) to
                "03000000070002222222222222222222222222222222220000000200000004",
        )
        corpus.forEach { (message, hex) ->
            assertEquals(hex, SharedCodec.encode(message).toHex())
            assertEquals(message, SharedCodec.decode(hex.fromHex()).value())
        }
    }

    @Test
    fun `the Shared chat message round trips and matches its frozen bytes`() {
        val message = ChatMessage.Shared(byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte()))
        val padded = ChatCodec.encode(message).value()
        assertEquals("070003aabbcc", padded.copyOfRange(2, 8).toHex())
        assertEquals(DecodedChat.Message(message), ChatCodec.decode(padded, ProtocolVersion.MINOR).value())
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, ChatCodec.encode(ChatMessage.Shared(ByteArray(0))).code())
        val full = ChatMessage.Shared(ByteArray(ChatCodec.MAX_SHARED_BYTES) { 7 })
        assertEquals(DecodedChat.Message(full), ChatCodec.decode(ChatCodec.encode(full).value(), 1).value())
    }

    @Test
    fun `malformed shared messages are refused with typed errors`() {
        val ops = SharedCodec.encode(
            SharedMessage.Ops(1, second, listOf(WireOp(1, 0, 1, OpKind.Add, item, itemType = 1))),
        )
        val bad = ErrorCode.PROTOCOL_INVALID_FIELD
        val cases = mapOf(
            "empty" to (ByteArray(0) to ErrorCode.PROTOCOL_TRUNCATED),
            "unknown type" to (byteArrayOf(9) to ErrorCode.PROTOCOL_UNKNOWN_TYPE),
            "trailing byte" to (ops + 0 to ErrorCode.PROTOCOL_TRAILING_BYTES),
            "truncated" to (ops.copyOf(ops.size - 1) to ErrorCode.PROTOCOL_TRUNCATED),
            "oversize" to (ByteArray(SharedCodec.MAX_MESSAGE + 1) to ErrorCode.PROTOCOL_OVERSIZE),
            "summary flags" to ("0108000000".fromHex() to ErrorCode.PROTOCOL_INVALID_FIELD),
            "type zero" to ("010001" + "0000" + "0000").fromHex().let { it to bad },
            "duplicate types" to ("010002" + "00010001" + "0000").fromHex().let { it to bad },
            "too many types" to (("0100" + "41") + "0001".repeat(65) + "0000").fromHex()
                .let { it to bad },
            "zero ops" to ops.copyOf().also { it[OPS_COUNT] = 0 }.let { it to bad },
            "zero counter" to ops.patch(OPS_FIRST, 0, 0, 0, 0).let { it to bad },
            "counter above 31 bits" to ops.patch(OPS_FIRST, 0x80, 0, 0, 1).let { it to bad },
            "zero clock" to ops.patch(OPS_FIRST + 15, 0).let { it to bad },
            "clock above 48 bits" to ops.patch(OPS_FIRST + 9, 1).let { it to bad },
            "unknown kind" to ops.patch(OPS_FIRST + 16, 9).let { it to bad },
            "item type zero" to ops.patch(ops.size - 1, 0).let { it to bad },
            "collection type zero" to ops.patch(5, 0, 0).let { it to bad },
        )
        cases.forEach { (name, case) ->
            assertEquals(name, case.second, SharedCodec.decode(case.first).code())
        }
    }

    @Test
    fun `position keys and values are validated on the wire`() {
        fun withPosition(key: String): ByteArray {
            val valid = SharedCodec.encode(
                SharedMessage.Ops(1, second, listOf(WireOp(1, 0, 1, OpKind.SetPosition, item, position = "V"))),
            )
            val encoded = key.toByteArray(Charsets.ISO_8859_1)
            return valid.copyOf(valid.size - 2) + byteArrayOf(key.length.toByte()) + encoded
        }
        listOf("", "V0", "V-", "\u00e9", "V".repeat(PositionKeys.MAX_LENGTH + 1)).forEach { key ->
            assertEquals(key, ErrorCode.PROTOCOL_INVALID_FIELD, SharedCodec.decode(withPosition(key)).code())
        }
        assertTrue(SharedCodec.decode(withPosition("z".repeat(PositionKeys.MAX_LENGTH))) is Outcome.Success)

        val value = SharedCodec.encode(
            SharedMessage.Ops(1, second, listOf(WireOp(1, 0, 1, OpKind.SetValue, item, value = ByteArray(0)))),
        )
        val tooLong = value.copyOf(value.size - 2) + byteArrayOf(0x08, 0x01) + ByteArray(SharedCodec.MAX_VALUE + 1)
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, SharedCodec.decode(tooLong).code())
    }

    @Test
    fun `a full batch of the largest operations fits one message`() {
        val big = WireOp(1, 0, 1, OpKind.SetValue, item, value = ByteArray(SharedCodec.MAX_VALUE))
        val perMessage = (SharedCodec.MAX_MESSAGE - SharedCodec.opsOverhead()) / big.size
        assertTrue("at least three full values fit", perMessage >= 3)
        val ops = List(perMessage) { WireOp(it + 1L, 0, it + 1L, OpKind.SetValue, item, value = ByteArray(2048)) }
        val bytes = SharedCodec.encode(SharedMessage.Ops(1, second, ops))
        assertEquals(SharedCodec.opsOverhead() + ops.sumOf { it.size }, bytes.size)
        val small = List(SharedCodec.MAX_BATCH_OPS) { WireOp(it + 1L, 0, 1, OpKind.SetPosition, item, position = "zz") }
        assertTrue(SharedCodec.encode(SharedMessage.Ops(1, second, small)).size <= SharedCodec.MAX_MESSAGE)
    }

    @Test
    fun `collection identifiers have a strict text form in byte order`() = runTest {
        checkAll(PropTestConfig(iterations = 300), SharedGenerators.collection, SharedGenerators.collection) { a, b ->
            assertEquals(a, CollectionId.parse(a.text))
            assertEquals(a.text.length, 4 + 1 + MessageId.TEXT_LENGTH)
            val bytes = Integer.signum(compareBytes(a.wire(), b.wire()))
            assertEquals(bytes, Integer.signum(a.compareTo(b)))
        }
        val text = first.text
        assertEquals("0001.", text.substring(0, 5))
        listOf(
            "",
            CollectionId(10, ByteArray(16)).text.uppercase(),
            text.replaceFirst('.', '-'),
            "0000" + text.substring(4),
            text + "0",
            "g001" + text.substring(4),
            text.dropLast(1),
        ).forEach { assertNull(it, CollectionId.parse(it)) }
        assertEquals(CollectionId(3, ByteArray(16)), CollectionId.singleton(3))
    }

    @Test
    fun `position keys always fit strictly between their neighbours`() {
        val random = Random(SEED)
        repeat(2000) {
            val a = randomKey(random)
            val b = randomKey(random)
            if (a == b) return@repeat
            val (low, high) = if (a < b) a to b else b to a
            val key = PositionKeys.between(low, high) { random.nextInt(it) }
            if (key != null) {
                assertTrue("$low < $key < $high", PositionKeys.isValid(key) && low < key && key < high)
            } else {
                assertTrue(
                    "only refused near the length limit",
                    maxOf(low.length, high.length) + 2 >= PositionKeys.MAX_LENGTH
                )
            }
            assertNull(PositionKeys.between(high, low) { 1 })
            assertNull(PositionKeys.between(low, low) { 1 })
            listOf(PositionKeys.between(null, low) { 1 }, PositionKeys.between(high, null) { 1 }).forEach {
                assertNotNull(it)
                assertTrue(PositionKeys.isValid(it!!))
            }
            assertTrue(PositionKeys.between(null, low) { 1 }!! < low)
            assertTrue(PositionKeys.between(high, null) { 1 }!! > high)
        }
    }

    @Test
    fun `position keys stay short for appends and prepends and run out gracefully at one spot`() {
        val random = Random(SEED)
        listOf(true, false).forEach { append ->
            var last = PositionKeys.first { random.nextInt(it) }
            repeat(20_000) {
                val next = checkNotNull(
                    PositionKeys.between(last.takeIf { append }, last.takeUnless { append }) { random.nextInt(it) },
                )
                assertTrue(PositionKeys.isValid(next) && if (append) next > last else next < last)
                last = next
            }
            assertTrue("keys grow slowly: ${last.length}", last.length <= 16)
        }

        // Always inserting just after the same key halves the gap each time: it must end with null, not a crash.
        val low = "V"
        var high = "W"
        var inserts = 0
        while (true) {
            val key = PositionKeys.between(low, high) { 1 } ?: break
            assertTrue(low < key && key < high && PositionKeys.isValid(key))
            high = key
            inserts++
        }
        assertTrue("many inserts before the limit: $inserts", inserts >= PositionKeys.MAX_LENGTH)
    }

    @Test
    fun `the shared feature bit sits above the codec bits`() {
        assertEquals(1L shl 16, ProtocolFeatures.SHARED_SYNC)
        assertTrue(ProtocolFeatures.has(0xFFFFFL, ProtocolFeatures.SHARED_SYNC))
        assertFalse(ProtocolFeatures.has(0xFFFFL, ProtocolFeatures.SHARED_SYNC))
    }

    private fun randomKey(random: Random): String {
        val digits = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
        val length = random.nextInt(1, if (random.nextInt(10) == 0) PositionKeys.MAX_LENGTH + 1 else 6)
        val body = String(CharArray(length - 1) { digits[random.nextInt(digits.length)] })
        return body + digits[random.nextInt(1, digits.length)]
    }

    private fun CollectionId.wire(): ByteArray = byteArrayOf((type shr 8).toByte(), type.toByte()) + instance

    private fun compareBytes(a: ByteArray, b: ByteArray): Int {
        for (i in a.indices) {
            val d = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (d != 0) return d
        }
        return 0
    }

    private fun ByteArray.patch(at: Int, vararg bytes: Int): ByteArray =
        copyOf().also { copy -> bytes.forEachIndexed { i, b -> copy[at + i] = b.toByte() } }

    private fun <T> Outcome<T>.value(): T = (this as Outcome.Success).value

    private fun Outcome<*>.code(): ErrorCode = (this as Outcome.Failure).error.code

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun String.fromHex() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private companion object {
        const val SEED = 20_261_223L

        /** Ops message layout: type, batch (4), collection (18), count, then the first operation. */
        const val OPS_COUNT = 1 + 4 + 18
        const val OPS_FIRST = OPS_COUNT + 1
    }
}

/** Generators for shared sync values. */
object SharedGenerators {
    private val instance = Arb.choice(
        Arb.byteArray(Arb.int(16..16), Arb.byte()),
        arbitrary { ByteArray(16) },
    )

    val collection: Arb<CollectionId> = arbitrary {
        CollectionId(Arb.choice(Arb.int(1..4), Arb.int(1..CollectionId.MAX_TYPE)).bind(), instance.bind())
    }

    private val position: Arb<String> = arbitrary { rs ->
        val digits = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
        val length = rs.random.nextInt(1, PositionKeys.MAX_LENGTH + 1)
        String(CharArray(length - 1) { digits[rs.random.nextInt(62)] }) + digits[rs.random.nextInt(1, 62)]
    }

    private val counter = Arb.choice(Arb.long(1L..100L), Arb.long(1L..SharedCodec.MAX_COUNTER))

    val op: Arb<WireOp> = arbitrary { rs ->
        val counter = counter.bind()
        val seen = Arb.long(0L..SharedCodec.MAX_COUNTER).bind()
        val clock = Arb.long(1L..SharedCodec.MAX_CLOCK).bind()
        val item = ByteArray(16).also { rs.random.nextBytes(it) }
        when (OpKind.entries[rs.random.nextInt(OpKind.entries.size)]) {
            OpKind.Add -> WireOp(counter, seen, clock, OpKind.Add, item, itemType = Arb.int(1..255).bind())
            OpKind.Remove -> WireOp(counter, seen, clock, OpKind.Remove, item)
            OpKind.SetValue -> WireOp(
                counter,
                seen,
                clock,
                OpKind.SetValue,
                item,
                value = ByteArray(rs.random.nextInt(0, 300)).also { rs.random.nextBytes(it) },
            )
            OpKind.SetPosition -> WireOp(counter, seen, clock, OpKind.SetPosition, item, position = position.bind())
        }
    }

    private val entry: Arb<SummaryEntry> = arbitrary {
        SummaryEntry(collection.bind(), Arb.long(0L..SharedCodec.MAX_COUNTER).bind(), counter.bind() - 1)
    }

    val message: Arb<SharedMessage> = Arb.choice(
        arbitrary {
            SharedMessage.Summary(
                Arb.list(Arb.int(1..CollectionId.MAX_TYPE), 0..SharedCodec.MAX_TYPES).bind().distinct(),
                Arb.list(entry, 0..40).bind().distinctBy { it.collection },
                Arb.boolean().bind(),
                Arb.boolean().bind(),
                Arb.boolean().bind(),
            )
        },
        arbitrary {
            val ops = Arb.list(op, 1..SharedCodec.MAX_BATCH_OPS).bind()
            var size = SharedCodec.opsOverhead()
            val fitting = ops.takeWhile {
                size += it.size
                size <= SharedCodec.MAX_MESSAGE
            }.ifEmpty { ops.take(1) }
            SharedMessage.Ops(Arb.long(0L..SharedCodec.MAX_COUNTER).bind(), collection.bind(), fitting)
        },
        arbitrary {
            SharedMessage.Ack(Arb.long(0L..SharedCodec.MAX_COUNTER).bind(), entry.bind())
        },
    )

    /** Valid encoded messages, for the fuzzer's corpus. */
    fun seeds(seed: Long, count: Int): List<ByteArray> =
        (0 until count).map { SharedCodec.encode(message.sample(RandomSource.seeded(seed + it)).value) }
}
