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
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.error.ErrorFamily
import nook.core.common.result.Outcome
import nook.core.protocol.session.ControlCodec
import nook.core.protocol.session.ControlMessage
import nook.core.protocol.session.DecodedControl
import nook.core.protocol.watch.DeclineReason
import nook.core.protocol.watch.EndReason
import nook.core.protocol.watch.WatchAction
import nook.core.protocol.watch.WatchCodec
import nook.core.protocol.watch.WatchId
import nook.core.protocol.watch.WatchMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Watch wire (PROTOCOL.md section 5.1, ADR-075): round trips, a frozen golden corpus and strict bounds. */
class WatchCodecTest {

    @Test
    fun `watch messages round trip and fit a control frame`() = runTest {
        checkAll(PropTestConfig(iterations = 1_000), WatchGenerators.message) { message ->
            val bytes = (WatchCodec.encode(message) as Outcome.Success).value
            assertTrue(bytes.size <= ControlCodec.MAX_WATCH_PAYLOAD)
            assertEquals(message, (WatchCodec.decode(bytes) as Outcome.Success).value)
            val control = ControlCodec.encode(ControlMessage.Watch(bytes), ProtocolVersion.MINOR)
            val decoded = (ControlCodec.decode(control, ProtocolVersion.MINOR) as Outcome.Success).value
            val back = (decoded as DecodedControl.Message).message as ControlMessage.Watch
            assertTrue(back.payload.contentEquals(bytes))
        }
    }

    @Test
    fun `every watch payload leaves at one size and unpadding is strict`() = runTest {
        checkAll(PropTestConfig(iterations = 500), WatchGenerators.message) { message ->
            val padded = (WatchCodec.encodePadded(message) as Outcome.Success).value
            assertEquals(WatchCodec.PADDED_SIZE, padded.size)
            assertEquals(message, (WatchCodec.decodePadded(padded) as Outcome.Success).value)
        }
        val id = WatchId(ByteArray(WatchId.SIZE))
        val largest = WatchMessage.Propose(id, 1, ByteArray(32), 0, "x".repeat(WatchCodec.MAX_NAME_BYTES))
        val padded = (WatchCodec.encodePadded(largest) as Outcome.Success).value
        assertEquals(WatchCodec.PADDED_SIZE, padded.size)
        val dirty = padded.copyOf().also { it[it.size - 1] = 1 }
        assertTrue(WatchCodec.decodePadded(dirty) is Outcome.Failure)
        assertTrue(WatchCodec.decodePadded(padded.copyOf(padded.size - 1)) is Outcome.Failure)
        assertTrue(WatchCodec.decodePadded(padded + 0) is Outcome.Failure)
        val long = padded.copyOf().also { it[0] = 0x7F }
        assertTrue(WatchCodec.decodePadded(long) is Outcome.Failure)
    }

    /**
     * Computed independently with Python's struct module from the PROTOCOL.md section 5.1 table, not by this code.
     * Never edit an entry: a later format takes a new feature bit and new entries.
     */
    @Test
    fun `golden frames decode and encode exactly`() {
        val id = WatchId(ByteArray(WatchId.SIZE) { (it + 1).toByte() })
        val golden = mapOf(
            "0101020304050607080000000059682f00" + "ab".repeat(32) + "00000000005265c00746696c6d20c3a9" to
                WatchMessage.Propose(id, 1_500_000_000, ByteArray(32) { 0xAB.toByte() }, 5_400_000, "Film \u00e9"),
            // Stream mode (M8, ADR-076): the same body under type 11.
            "0b0102030405060708000000005968" + "2f00" + "ab".repeat(32) + "00000000005265c00746696c6d20c3a9" to
                WatchMessage.Propose(
                    id, 1_500_000_000, ByteArray(32) { 0xAB.toByte() }, 5_400_000, "Film \u00e9", stream = true,
                ),
            "020102030405060708" to WatchMessage.Accept(id),
            "03010203040506070802" to WatchMessage.Decline(id, DeclineReason.DifferentFile),
            "0401020304050607080000000000000000" to WatchMessage.Ready(id, 0),
            "0501020304050607080000000703000000000000ee480000001cbe991a0803e8" to
                WatchMessage.Command(id, 7, WatchAction.Seek, 61_000, 123_456_789_000, 1000),
            "0601020304050607080000000701000000000000f230fffffffffffffffb04e2" to
                WatchMessage.State(id, 7, true, 62_000, -5, 1250),
            "070102030405060708000000000000270f" to WatchMessage.Buffering(id, 9_999),
            "08010203040506070802" to WatchMessage.End(id, EndReason.Finished),
            "09ffffffffffffffff000000000000002a" to WatchMessage.ClockPing(-1, 42),
            "0a0000000000000005000000000000000100000000000000020000000000000003" to WatchMessage.ClockPong(5, 1, 2, 3),
        )
        golden.forEach { (hex, message) ->
            assertEquals(hex, (WatchCodec.encode(message) as Outcome.Success).value.toHex())
            assertEquals(message, (WatchCodec.decode(hex.fromHex()) as Outcome.Success).value)
        }
    }

    @Test
    fun `out of range fields are refused both ways`() {
        val id = WatchId(ByteArray(WatchId.SIZE))
        val bad = listOf(
            WatchMessage.Propose(id, 0, ByteArray(32), 0, "a"),
            WatchMessage.Propose(id, WatchCodec.MAX_SIZE + 1, ByteArray(32), 0, "a"),
            WatchMessage.Propose(id, 1, ByteArray(31), 0, "a"),
            WatchMessage.Propose(id, 1, ByteArray(32), 0, ""),
            WatchMessage.Propose(id, 1, ByteArray(32), 0, "x".repeat(WatchCodec.MAX_NAME_BYTES + 1)),
            WatchMessage.Propose(id, 1, ByteArray(32), -1, "a"),
            WatchMessage.Ready(id, -1),
            WatchMessage.Buffering(id, WatchCodec.MAX_POSITION_MILLIS + 1),
            WatchMessage.Command(id, -1, WatchAction.Play, 0, 0, 1000),
            WatchMessage.Command(id, WatchCodec.MAX_SEQ + 1, WatchAction.Play, 0, 0, 1000),
            WatchMessage.Command(id, 0, WatchAction.Play, 0, 0, WatchCodec.MIN_SPEED - 1),
            WatchMessage.State(id, 0, true, 0, 0, WatchCodec.MAX_SPEED + 1),
        )
        bad.forEach { message ->
            val outcome = WatchCodec.encode(message)
            assertTrue("$message encoded", outcome is Outcome.Failure)
            assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, (outcome as Outcome.Failure).error.code)
        }
        val refused = listOf(
            // Unknown action, reason and playing flag; speed below the bound; a trailing byte; an unknown type.
            "0501020304050607080000000709000000000000ee480000001cbe991a0803e8",
            "03010203040506070809",
            "0601020304050607080000000702000000000000f230fffffffffffffffb04e2",
            "0501020304050607080000000703000000000000ee480000001cbe991a0800f9",
            "02010203040506070800",
            "0b",
            "0c",
        )
        refused.forEach { hex ->
            val outcome = WatchCodec.decode(hex.fromHex())
            assertTrue(hex, outcome is Outcome.Failure)
            assertEquals(ErrorFamily.Protocol, (outcome as Outcome.Failure).error.code.family)
        }
    }
}

/** Generators for the watch wire, shared with the fuzz suite. */
internal object WatchGenerators {
    private val id = Arb.byteArray(Arb.constant(WatchId.SIZE), Arb.byte()).map { WatchId(it) }
    private val position = Arb.long(0..WatchCodec.MAX_POSITION_MILLIS)
    private val speed = Arb.int(WatchCodec.MIN_SPEED..WatchCodec.MAX_SPEED)
    private val seq = Arb.long(0..WatchCodec.MAX_SEQ)

    val message: Arb<WatchMessage> = Arb.choice(
        arbitrary {
            val name = Arb.string(1..60).bind().ifEmpty { "a" }
            val trimmed = if (name.encodeToByteArray().size > WatchCodec.MAX_NAME_BYTES) "film" else name
            WatchMessage.Propose(
                id.bind(),
                Arb.long(1..WatchCodec.MAX_SIZE).bind(),
                Arb.byteArray(Arb.constant(WatchCodec.FINGERPRINT_SIZE), Arb.byte()).bind(),
                position.bind(),
                trimmed,
                Arb.boolean().bind(),
            )
        },
        arbitrary { WatchMessage.Accept(id.bind()) },
        arbitrary { WatchMessage.Decline(id.bind(), Arb.enum<DeclineReason>().bind()) },
        arbitrary { WatchMessage.Ready(id.bind(), position.bind()) },
        arbitrary {
            WatchMessage.Command(
                id.bind(),
                seq.bind(),
                Arb.enum<WatchAction>().bind(),
                position.bind(),
                Arb.long().bind(),
                speed.bind(),
            )
        },
        arbitrary {
            WatchMessage.State(
                id.bind(),
                seq.bind(),
                Arb.boolean().bind(),
                position.bind(),
                Arb.long().bind(),
                speed.bind(),
            )
        },
        arbitrary { WatchMessage.Buffering(id.bind(), position.bind()) },
        arbitrary { WatchMessage.End(id.bind(), Arb.enum<EndReason>().bind()) },
        arbitrary { WatchMessage.ClockPing(Arb.long().bind(), Arb.long().bind()) },
        arbitrary {
            WatchMessage.ClockPong(Arb.long().bind(), Arb.long().bind(), Arb.long().bind(), Arb.long().bind())
        },
    )

    fun seeds(seed: Long, count: Int): List<ByteArray> {
        val random = RandomSource.seeded(seed)
        return List(count) { (WatchCodec.encode(message.sample(random).value) as Outcome.Success).value }
    }
}
