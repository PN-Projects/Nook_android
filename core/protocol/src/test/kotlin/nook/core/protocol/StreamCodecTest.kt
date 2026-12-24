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
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.map
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.error.ErrorFamily
import nook.core.common.result.Outcome
import nook.core.protocol.watch.StreamCodec
import nook.core.protocol.watch.StreamMessage
import nook.core.protocol.watch.StreamPriority
import nook.core.protocol.watch.StreamRefusal
import nook.core.protocol.watch.WatchId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Stream wire (PROTOCOL.md section 8, ADR-076): round trips, a frozen golden corpus and strict bounds. */
class StreamCodecTest {

    /** A 16 KiB stream frame less its 12-byte header, 24-byte nonce and 16-byte tag. */
    private val streamPayloadMax = 16 * 1024 - 12 - 24 - 16

    @Test
    fun `stream messages round trip and fit a stream frame`() = runTest {
        checkAll(PropTestConfig(iterations = 1_000), StreamGenerators.message) { message ->
            val bytes = (StreamCodec.encode(message) as Outcome.Success).value
            assertTrue(bytes.size <= streamPayloadMax)
            assertEquals(message, (StreamCodec.decode(bytes) as Outcome.Success).value)
        }
        val id = WatchId(ByteArray(WatchId.SIZE))
        val largest = StreamMessage.Data(id, StreamCodec.MAX_REQUEST, 0, false, ByteArray(StreamCodec.MAX_CHUNK))
        assertTrue((StreamCodec.encode(largest) as Outcome.Success).value.size <= streamPayloadMax)
    }

    /**
     * Computed independently with Python's struct module from the PROTOCOL.md section 8 table, not by this code.
     * Never edit an entry: a later format takes a new feature bit and new entries.
     */
    @Test
    fun `golden frames decode and encode exactly`() {
        val id = WatchId(ByteArray(WatchId.SIZE) { (it + 1).toByte() })
        val golden = mapOf(
            "0101020304050607080000000700000000000c00000004000000" to
                StreamMessage.Request(id, 7, 786_432, 262_144, StreamPriority.Urgent),
            "020102030405060708ffffffff" to StreamMessage.Cancel(id, 0xFFFF_FFFFL),
            "0301020304050607080000000900003e8001dead" to
                StreamMessage.Data(id, 9, 16_000, true, byteArrayOf(0xDE.toByte(), 0xAD.toByte())),
            "0401020304050607080000000503" to StreamMessage.Refused(id, 5, StreamRefusal.Throttled),
        )
        golden.forEach { (hex, message) ->
            assertEquals(hex, (StreamCodec.encode(message) as Outcome.Success).value.toHex())
            assertEquals(message, (StreamCodec.decode(hex.fromHex()) as Outcome.Success).value)
        }
    }

    @Test
    fun `out of range fields are refused both ways`() {
        val id = WatchId(ByteArray(WatchId.SIZE))
        val bad = listOf(
            StreamMessage.Request(id, -1, 0, 1, StreamPriority.Normal),
            StreamMessage.Request(id, StreamCodec.MAX_REQUEST + 1, 0, 1, StreamPriority.Normal),
            StreamMessage.Request(id, 0, -1, 1, StreamPriority.Normal),
            StreamMessage.Request(id, 0, StreamCodec.MAX_OFFSET, 1, StreamPriority.Normal),
            StreamMessage.Request(id, 0, 0, 0, StreamPriority.Normal),
            StreamMessage.Request(id, 0, 0, StreamCodec.MAX_RANGE + 1, StreamPriority.Normal),
            StreamMessage.Cancel(id, -1),
            StreamMessage.Data(id, 0, 0, false, ByteArray(0)),
            StreamMessage.Data(id, 0, 0, false, ByteArray(StreamCodec.MAX_CHUNK + 1)),
            StreamMessage.Data(id, 0, -1, false, ByteArray(1)),
            StreamMessage.Data(id, 0, StreamCodec.MAX_RANGE - 1, false, ByteArray(2)),
            StreamMessage.Refused(id, StreamCodec.MAX_REQUEST + 1, StreamRefusal.OutOfBounds),
        )
        bad.forEach { message ->
            val outcome = StreamCodec.encode(message)
            assertTrue("$message encoded", outcome is Outcome.Failure)
            assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, (outcome as Outcome.Failure).error.code)
        }
        val refused = listOf(
            // Length 0, length over 256 KiB, an offset of 1 TiB, an unknown priority.
            "0101020304050607080000000700000000000c00000000000000",
            "0101020304050607080000000700000000000c00000004000100",
            "0101020304050607080000000700000100000000000000000100",
            "0101020304050607080000000700000000000c00000004000003",
            // Data: empty, past the range's end, a bad last flag; an unknown refusal; trailing byte; unknown types.
            "0301020304050607080000000900003e8001",
            "03010203040506070800000009" + "0003ffff" + "00" + "dead",
            "0301020304050607080000000900003e8002dead",
            "0401020304050607080000000509",
            "020102030405060708ffffffff00",
            "00",
            "05",
        )
        refused.forEach { hex ->
            val outcome = StreamCodec.decode(hex.fromHex())
            assertTrue(hex, outcome is Outcome.Failure)
            assertEquals(ErrorFamily.Protocol, (outcome as Outcome.Failure).error.code.family)
        }
    }
}

/** Generators for the stream wire, shared with the fuzz suite. */
internal object StreamGenerators {
    private val id = Arb.byteArray(Arb.constant(WatchId.SIZE), Arb.byte()).map { WatchId(it) }
    private val request = Arb.long(0..StreamCodec.MAX_REQUEST)

    val message: Arb<StreamMessage> = Arb.choice(
        arbitrary {
            StreamMessage.Request(
                id.bind(),
                request.bind(),
                Arb.long(0 until StreamCodec.MAX_OFFSET).bind(),
                Arb.int(1..StreamCodec.MAX_RANGE).bind(),
                Arb.enum<StreamPriority>().bind(),
            )
        },
        arbitrary { StreamMessage.Cancel(id.bind(), request.bind()) },
        arbitrary {
            val size = Arb.int(1..StreamCodec.MAX_CHUNK).bind()
            val at = Arb.int(0..StreamCodec.MAX_RANGE - size).bind()
            StreamMessage.Data(
                id.bind(),
                request.bind(),
                at,
                Arb.boolean().bind(),
                Arb.byteArray(Arb.constant(size), Arb.byte()).bind(),
            )
        },
        arbitrary { StreamMessage.Refused(id.bind(), request.bind(), Arb.enum<StreamRefusal>().bind()) },
    )

    fun seeds(seed: Long, count: Int): List<ByteArray> {
        val random = RandomSource.seeded(seed)
        return List(count) { (StreamCodec.encode(message.sample(random).value) as Outcome.Success).value }
    }
}
