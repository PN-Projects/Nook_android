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
import nook.core.protocol.watch.ListenSkip
import nook.core.protocol.watch.ListenStep
import nook.core.protocol.watch.ListenTrack
import nook.core.protocol.watch.TogetherWire
import nook.core.protocol.watch.ViewAnswer
import nook.core.protocol.watch.ViewEnd
import nook.core.protocol.watch.ViewFrame
import nook.core.protocol.watch.ViewPhotos
import nook.core.protocol.watch.ViewReply
import nook.core.protocol.watch.WatchCodec
import nook.core.protocol.watch.WatchId
import nook.core.protocol.watch.WatchMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Listen together and look at photos together (PROTOCOL.md section 5.1, ADR-118): watch types 12 to 17 behind Caps
 * bit 34. Golden bytes, round trips, padding, strict bounds, totality, and the gate: without bit 34 every one of them
 * is an unknown type.
 */
class ListenViewCodecTest {

    @Test
    fun `bit 34 messages round trip and leave at the one padded size`() = runTest {
        checkAll(PropTestConfig(iterations = 1_000), ListenViewGenerators.message) { message ->
            val bytes = (WatchCodec.encode(message) as Outcome.Success).value
            assertEquals(message, (WatchCodec.decode(bytes, together = true) as Outcome.Success).value)
            val padded = (WatchCodec.encodePadded(message) as Outcome.Success).value
            assertEquals(WatchCodec.PADDED_SIZE, padded.size)
            assertEquals(message, (WatchCodec.decodePadded(padded, together = true) as Outcome.Success).value)
        }
    }

    @Test
    fun `without bit 34 every new type is unknown, never half-read`() = runTest {
        checkAll(PropTestConfig(iterations = 500), ListenViewGenerators.message) { message ->
            val bytes = (WatchCodec.encode(message) as Outcome.Success).value
            val outcome = WatchCodec.decode(bytes)
            assertTrue(outcome is Outcome.Failure)
            assertEquals(ErrorCode.PROTOCOL_UNKNOWN_TYPE, (outcome as Outcome.Failure).error.code)
            val padded = (WatchCodec.encodePadded(message) as Outcome.Success).value
            assertTrue(WatchCodec.decodePadded(padded) is Outcome.Failure)
        }
    }

    @Test
    fun `the older types read the same with or without bit 34`() = runTest {
        checkAll(PropTestConfig(iterations = 300), WatchGenerators.message) { message ->
            val bytes = (WatchCodec.encode(message) as Outcome.Success).value
            assertEquals(message, (WatchCodec.decode(bytes, together = true) as Outcome.Success).value)
        }
    }

    /**
     * Computed independently with Python's struct module from the PROTOCOL.md section 5.1 table, not by this code.
     * Never edit an entry.
     */
    @Test
    fun `golden frames decode and encode exactly`() {
        val id = WatchId(ByteArray(WatchId.SIZE) { (it + 1).toByte() })
        val set = WatchId(ByteArray(WatchId.SIZE) { 0x11 })
        val golden = mapOf(
            "0c010203040506070800000000003d0900" + "ab".repeat(32) + "00000000000347d804536f6e67011111111111111111020c"
                to WatchMessage.Propose(
                    id, 4_000_000, ByteArray(32) { 0xAB.toByte() }, 215_000, "Song", stream = true,
                    listen = ListenTrack(set, 2, 12),
                ),
            "0d010203040506070802" to ListenSkip(id, ListenStep.Previous),
            "0e01020304050607081e1002" + "01".repeat(16) + "02".repeat(16) to
                ViewPhotos(id, 30, 16, listOf(ByteArray(16) { 1 }, ByteArray(16) { 2 })),
            "0f010203040506070801" to ViewReply(id, ViewAnswer.Join),
            "1001020304050607080000002a0309c41d4c4e20" to ViewFrame(id, 42, 3, 2_500, -2_500, 10_000),
            "110102030405060708" to ViewEnd(id),
        )
        golden.forEach { (hex, message) ->
            assertEquals(hex, (WatchCodec.encode(message) as Outcome.Success).value.toHex())
            assertEquals(message, (WatchCodec.decode(hex.fromHex(), together = true) as Outcome.Success).value)
        }
    }

    @Test
    fun `out of range fields are refused both ways`() {
        val id = WatchId(ByteArray(WatchId.SIZE))
        val photo = ByteArray(TogetherWire.PHOTO_ID_SIZE)
        val bad = listOf(
            listen(ListenTrack(id, 0, 0)),
            listen(ListenTrack(id, 50, 50)),
            listen(ListenTrack(id, 0, TogetherWire.MAX_TRACKS + 1)),
            ViewPhotos(id, 0, 0, listOf(photo)),
            ViewPhotos(id, 31, 0, listOf(photo)),
            ViewPhotos(id, 2, 2, listOf(photo)),
            ViewPhotos(id, 2, 1, listOf(photo, photo)),
            ViewPhotos(id, 30, 0, List(17) { photo }),
            ViewPhotos(id, 1, 0, emptyList()),
            ViewPhotos(id, 1, 0, listOf(ByteArray(15))),
            ViewFrame(id, -1, 0, 1_000, 0, 0),
            ViewFrame(id, 0, 30, 1_000, 0, 0),
            ViewFrame(id, 0, 0, 999, 0, 0),
            ViewFrame(id, 0, 0, 5_001, 0, 0),
            ViewFrame(id, 0, 0, 1_000, 10_001, 0),
            ViewFrame(id, 0, 0, 1_000, 0, -10_001),
        )
        bad.forEach { message ->
            val outcome = WatchCodec.encode(message)
            assertTrue("$message encoded", outcome is Outcome.Failure)
            assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, (outcome as Outcome.Failure).error.code)
        }
        val refused = listOf(
            // A listen tail with mode 2, index equal to count, count 0 and 51; no tail at all.
            "0c010203040506070800000000003d0900" + "ab".repeat(32) + "00000000000347d804536f6e67021111111111111111020c",
            "0c010203040506070800000000003d0900" + "ab".repeat(32) + "00000000000347d804536f6e670011111111111111110c0c",
            "0c010203040506070800000000003d0900" + "ab".repeat(32) + "00000000000347d804536f6e67001111111111111111000" +
                "0",
            "0c010203040506070800000000003d0900" + "ab".repeat(32) + "00000000000347d804536f6e67001111111111111111003" +
                "3",
            "0c010203040506070800000000003d0900" + "ab".repeat(32) + "00000000000347d804536f6e67",
            // Skip direction 3; a reply 3; pieces past the total; zoom 0; pan past the bound; a trailing byte.
            "0d010203040506070803",
            "0f010203040506070803",
            "0e01020304050607080210" + "02" + "01".repeat(32),
            "1001020304050607080000002a0300004e204e20",
            "1001020304050607080000002a0303e84e214e20",
            "11010203040506070800",
            "12",
        )
        refused.forEach { hex ->
            val outcome = WatchCodec.decode(hex.fromHex(), together = true)
            assertTrue(hex, outcome is Outcome.Failure)
            assertEquals(ErrorFamily.Protocol, (outcome as Outcome.Failure).error.code.family)
        }
    }

    @Test
    fun `every truncation and random input is a typed failure, never a crash`() {
        val random = RandomSource.seeded(SEED)
        repeat(200) {
            val bytes = (WatchCodec.encode(ListenViewGenerators.message.sample(random).value) as Outcome.Success).value
            for (cut in 0 until bytes.size) {
                val outcome = WatchCodec.decode(bytes.copyOf(cut), together = true)
                assertTrue(outcome is Outcome.Failure)
            }
        }
        val noise = Random(SEED)
        repeat(20_000) {
            val bytes = ByteArray(noise.nextInt(0, 300)).also(noise::nextBytes)
            if (bytes.isNotEmpty()) bytes[0] = (12 + noise.nextInt(6)).toByte()
            // Total: a value or a typed error.
            WatchCodec.decode(bytes, together = true)
            WatchCodec.decodePadded(bytes, together = true)
        }
    }

    private fun listen(track: ListenTrack) =
        WatchMessage.Propose(WatchId(ByteArray(WatchId.SIZE)), 1, ByteArray(32), 0, "a", listen = track)

    private companion object {
        const val SEED = 118L
    }

    @Test
    fun `the type byte of a padded payload is read without decoding it, and only viewing types count as viewing`() =
        runTest {
            checkAll(PropTestConfig(iterations = 500), ListenViewGenerators.message) { message ->
                val padded = (WatchCodec.encodePadded(message) as Outcome.Success).value
                val type = WatchCodec.peekPaddedType(padded)
                assertEquals((WatchCodec.encode(message) as Outcome.Success).value[0].toInt() and 0xFF, type)
                val viewing = message is ViewPhotos || message is ViewReply ||
                    message is ViewFrame || message is ViewEnd
                assertEquals(viewing, TogetherWire.isViewing(type!!))
            }
            // A malformed ViewFrame (zoom far out of range) fails to decode, yet is still routed as viewing.
            val frame = ViewFrame(WatchId(ByteArray(WatchId.SIZE) { 7 }), 1, 0, TogetherWire.MIN_ZOOM, 0, 0)
            val body = (WatchCodec.encode(frame) as Outcome.Success).value
            body[WatchId.SIZE + 1 + Int.SIZE_BYTES + 1] = 0x7F
            val padded = (WatchCodec.padding.pad(body) as Outcome.Success).value
            assertTrue(WatchCodec.decodePadded(padded, together = true) is Outcome.Failure)
            assertTrue(TogetherWire.isViewing(WatchCodec.peekPaddedType(padded)!!))
            // Total on anything: never a crash, null when it is not a padded payload.
            val random = Random(34)
            repeat(2_000) {
                val any = ByteArray(random.nextInt(0, WatchCodec.PADDED_SIZE + 2)).also { random.nextBytes(it) }
                WatchCodec.peekPaddedType(any)
            }
            assertEquals(null, WatchCodec.peekPaddedType(ByteArray(3)))
        }
}

/** Generators for the bit-34 watch types (ADR-118). */
internal object ListenViewGenerators {
    private val id = Arb.byteArray(Arb.constant(WatchId.SIZE), Arb.byte()).map { WatchId(it) }
    private val photo = Arb.byteArray(Arb.constant(TogetherWire.PHOTO_ID_SIZE), Arb.byte())
    private val pan = Arb.int(-TogetherWire.MAX_PAN..TogetherWire.MAX_PAN)

    val message: Arb<WatchMessage> = Arb.choice(
        arbitrary {
            val count = Arb.int(1..TogetherWire.MAX_TRACKS).bind()
            WatchMessage.Propose(
                id.bind(),
                Arb.long(1..WatchCodec.MAX_SIZE).bind(),
                Arb.byteArray(Arb.constant(WatchCodec.FINGERPRINT_SIZE), Arb.byte()).bind(),
                Arb.long(0..WatchCodec.MAX_POSITION_MILLIS).bind(),
                "x".repeat(Arb.int(1..WatchCodec.MAX_NAME_BYTES).bind()),
                Arb.boolean().bind(),
                ListenTrack(id.bind(), Arb.int(0 until count).bind(), count),
            )
        },
        arbitrary { ListenSkip(id.bind(), Arb.enum<ListenStep>().bind()) },
        arbitrary {
            val total = Arb.int(1..TogetherWire.MAX_PHOTOS).bind()
            val offset = Arb.int(0 until total).bind()
            val count = Arb.int(1..minOf(TogetherWire.PHOTOS_PER_PIECE, total - offset)).bind()
            ViewPhotos(id.bind(), total, offset, List(count) { photo.bind() })
        },
        arbitrary { ViewReply(id.bind(), Arb.enum<ViewAnswer>().bind()) },
        arbitrary {
            ViewFrame(
                id.bind(),
                Arb.long(0..WatchCodec.MAX_SEQ).bind(),
                Arb.int(0 until TogetherWire.MAX_PHOTOS).bind(),
                Arb.int(TogetherWire.MIN_ZOOM..TogetherWire.MAX_ZOOM).bind(),
                pan.bind(),
                pan.bind(),
            )
        },
        arbitrary { ViewEnd(id.bind()) },
    )
}
