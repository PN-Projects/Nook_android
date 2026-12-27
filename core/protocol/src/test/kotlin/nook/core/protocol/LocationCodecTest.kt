package nook.core.protocol

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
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
import nook.core.protocol.location.LocationCodec
import nook.core.protocol.location.LocationId
import nook.core.protocol.location.LocationMessage
import nook.core.protocol.location.RequestAnswer
import nook.core.protocol.location.ShareMode
import nook.core.protocol.location.SharePrecision
import nook.core.protocol.location.StopReason
import nook.core.protocol.shared.ProtocolFeatures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Location wire (PROTOCOL.md section 15.1, ADR-106): round trips, frozen bytes, refusals and mutation fuzzing. */
class LocationCodecTest {

    @Test
    fun `every message round trips at exactly the padded size`() = runTest {
        checkAll(PropTestConfig(iterations = 2_000), messages) { message ->
            val bytes = (LocationCodec.encode(message) as Outcome.Success).value
            assertEquals(LocationCodec.PADDED_SIZE, bytes.size)
            assertEquals(message, (LocationCodec.decode(bytes) as Outcome.Success).value)
        }
    }

    /**
     * Written from the PROTOCOL.md section 15.1 tables with an independent calculation, not by this code. Never edit an
     * entry: a later format takes a new feature bit and new entries.
     */
    @Test
    fun `golden messages decode and encode exactly`() {
        val share = id("0102030405060708")
        val request = id("a1a2a3a4a5a6a7a8")
        val golden = mapOf(
            "0101020304050607080000000101020036ee80000005dc00051eb26218ff439eb2000002c601" to LocationMessage.Update(
                share = share,
                sequence = 1,
                mode = ShareMode.Live,
                precision = SharePrecision.Approximate,
                remainingMillis = 3_600_000,
                ageMillis = 1_500,
                windowSeconds = 5,
                latitudeE7 = 515_007_000,
                longitudeE7 = -12_345_678,
                accuracyMeters = 710,
                lowBattery = true,
            ),
            "02a1a2a3a4a5a6a7a80036ee8003" to LocationMessage.Request(request, 3_600_000, SharePrecision.City),
            "03a1a2a3a4a5a6a7a8010102030405060708" to LocationMessage.Answer(request, RequestAnswer.Accepted, share),
            "03a1a2a3a4a5a6a7a8020000000000000000" to
                LocationMessage.Answer(request, RequestAnswer.Declined, LocationId.ZERO),
            "04010203040506070802" to LocationMessage.Stop(share, StopReason.Expired),
        )
        golden.forEach { (hex, message) ->
            val body = hex.unhex()
            val zeros = ByteArray(LocationCodec.PADDED_SIZE - 2 - body.size)
            val padded = byteArrayOf(0, body.size.toByte()) + body + zeros
            assertEquals(padded.hex(), (LocationCodec.encode(message) as Outcome.Success).value.hex())
            assertEquals(message, (LocationCodec.decode(padded) as Outcome.Success).value)
            assertEquals(message, (LocationCodec.decodeBody(body) as Outcome.Success).value)
        }
        assertEquals("the feature bit is frozen", 1L shl 31, ProtocolFeatures.LOCATION)
    }

    @Test
    fun `every single byte mutation is refused or decodes to exactly what it encodes`() {
        val samples = listOf(update(), request(), answer(), stop())
        for (message in samples) {
            val valid = (LocationCodec.encode(message) as Outcome.Success).value
            for (index in valid.indices) {
                for (value in 0..BYTE_MAX) {
                    assertRefusedOrExact(valid.copyOf().also { it[index] = value.toByte() })
                }
            }
        }
    }

    @Test
    fun `wrong sizes, padding and lengths are refused with their typed error`() {
        val valid = (LocationCodec.encode(stop()) as Outcome.Success).value
        assertEquals(ErrorCode.PROTOCOL_MALFORMED, LocationCodec.decode(valid.copyOf(63)).code())
        assertEquals(ErrorCode.PROTOCOL_MALFORMED, LocationCodec.decode(valid + 0).code())
        assertEquals(ErrorCode.PROTOCOL_MALFORMED, LocationCodec.decode(ByteArray(0)).code())
        assertEquals(
            "non-zero padding",
            ErrorCode.PROTOCOL_MALFORMED,
            LocationCodec.decode(valid.copyOf().also { it[63] = 1 }).code(),
        )
        assertEquals(
            "a length past the payload",
            ErrorCode.PROTOCOL_INVALID_FIELD,
            LocationCodec.decode(valid.copyOf().also { it[1] = 63 }).code(),
        )
        val body = "04010203040506070802".unhex()
        for (length in 0 until body.size) {
            assertEquals(ErrorCode.PROTOCOL_TRUNCATED, LocationCodec.decodeBody(body.copyOf(length)).code())
        }
        assertEquals(ErrorCode.PROTOCOL_TRAILING_BYTES, LocationCodec.decodeBody(body + 0).code())
        assertEquals(ErrorCode.PROTOCOL_UNKNOWN_TYPE, LocationCodec.decodeBody(byteArrayOf(9)).code())
    }

    @Test
    fun `out of range fields are refused by the encoder and the decoder alike`() {
        val bad = listOf(
            update().copy(share = LocationId.ZERO),
            update().copy(sequence = 0),
            update().copy(remainingMillis = 0),
            update().copy(remainingMillis = LocationCodec.MAX_SHARE_MILLIS + 1),
            update().copy(ageMillis = LocationCodec.MAX_FIX_AGE_MILLIS + 1),
            update().copy(windowSeconds = 0),
            update().copy(windowSeconds = LocationCodec.MAX_WINDOW_SECONDS + 1),
            update().copy(latitudeE7 = LocationCodec.MAX_LATITUDE_E7 + 1),
            update().copy(longitudeE7 = -LocationCodec.MAX_LONGITUDE_E7 - 1),
            update().copy(accuracyMeters = 0),
            update().copy(accuracyMeters = LocationCodec.MAX_ACCURACY_METERS + 1),
            request().copy(durationMillis = 0),
            request().copy(request = LocationId.ZERO),
            LocationMessage.Answer(id("a1a2a3a4a5a6a7a8"), RequestAnswer.Declined, id("0102030405060708")),
            LocationMessage.Answer(id("a1a2a3a4a5a6a7a8"), RequestAnswer.Accepted, LocationId.ZERO),
            LocationMessage.Stop(LocationId.ZERO, StopReason.Stopped),
        )
        bad.forEach { message ->
            assertFalse(LocationCodec.valid(message))
            assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, LocationCodec.encode(message).code())
        }
        // Flags other than low battery, an unknown mode and an unknown precision, written by hand.
        val body = "0101020304050607080000000101020036ee80000005dc00051eb26218ff439eb2000002c601".unhex()
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, LocationCodec.decodeBody(body.with(37, 3)).code())
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, LocationCodec.decodeBody(body.with(13, 4)).code())
        // Mode 3 is Find each other since ADR-117: never Approximate, never an hour long.
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, LocationCodec.decodeBody(body.with(13, 3)).code())
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, LocationCodec.decodeBody(body.with(14, 4)).code())
    }

    @Test
    fun `random input never escapes the protocol error family`() = runTest {
        checkAll(PropTestConfig(iterations = 5_000), Arb.byteArray(Arb.int(0..80), Arb.byte())) { bytes ->
            assertRefusedOrExact(bytes)
            when (val outcome = LocationCodec.decodeBody(bytes)) {
                is Outcome.Success -> assertTrue(LocationCodec.valid(outcome.value))
                is Outcome.Failure -> assertEquals(ErrorFamily.Protocol, outcome.error.code.family)
            }
        }
    }

    @Test
    fun `identifiers are redacted and parse their own hex only`() {
        val share = id("0102030405060708")
        assertEquals("LocationId(redacted)", share.toString())
        assertEquals(share, LocationId.parseHex(share.hex()))
        assertNull(LocationId.parseHex("01020304050607"))
        assertNull(LocationId.parseHex("010203040506070g"))
        assertFalse("an update's string form holds no coordinate", update().toString().contains("515007000"))
    }

    private fun assertRefusedOrExact(bytes: ByteArray) {
        when (val outcome = LocationCodec.decode(bytes)) {
            is Outcome.Success -> {
                val again = (LocationCodec.encode(outcome.value) as Outcome.Success).value
                assertTrue("a decoded message re-encodes to its input", again.contentEquals(bytes))
            }
            is Outcome.Failure -> assertEquals(ErrorFamily.Protocol, outcome.error.code.family)
        }
    }

    private fun update() = LocationMessage.Update(
        share = id("0102030405060708"),
        sequence = 7,
        mode = ShareMode.Live,
        precision = SharePrecision.Exact,
        remainingMillis = 60_000,
        ageMillis = 10,
        windowSeconds = 5,
        latitudeE7 = 515_007_000,
        longitudeE7 = -1_234_567,
        accuracyMeters = 12,
        lowBattery = false,
    )

    private fun request() = LocationMessage.Request(id("a1a2a3a4a5a6a7a8"), 900_000, SharePrecision.Approximate)

    private fun answer() =
        LocationMessage.Answer(id("a1a2a3a4a5a6a7a8"), RequestAnswer.Accepted, id("0102030405060708"))

    private fun stop() = LocationMessage.Stop(id("0102030405060708"), StopReason.Stopped)

    private val ids = Arb.byteArray(Arb.constant(LocationId.SIZE), Arb.byte())
        .map { LocationId.of(it.also { bytes -> bytes[0] = 1 })!! }

    private val messages: Arb<LocationMessage> = Arb.choice(
        arbitrary {
            val mode = Arb.enum<ShareMode>().bind()
            val find = mode == ShareMode.Find
            LocationMessage.Update(
                share = ids.bind(),
                sequence = Arb.long(1..LocationCodec.MAX_SEQUENCE).bind(),
                mode = mode,
                // A Find update is always Exact and at most 15 minutes long (ADR-117).
                precision = if (find) SharePrecision.Exact else Arb.enum<SharePrecision>().bind(),
                remainingMillis = Arb.long(
                    1..if (find) LocationCodec.MAX_FIND_MILLIS else LocationCodec.MAX_SHARE_MILLIS,
                ).bind(),
                ageMillis = Arb.long(0..LocationCodec.MAX_FIX_AGE_MILLIS).bind(),
                windowSeconds = Arb.int(1..LocationCodec.MAX_WINDOW_SECONDS).bind(),
                latitudeE7 = Arb.int(-LocationCodec.MAX_LATITUDE_E7..LocationCodec.MAX_LATITUDE_E7).bind(),
                longitudeE7 = Arb.int(-LocationCodec.MAX_LONGITUDE_E7..LocationCodec.MAX_LONGITUDE_E7).bind(),
                accuracyMeters = Arb.int(1..LocationCodec.MAX_ACCURACY_METERS).bind(),
                lowBattery = Arb.boolean().bind(),
            )
        },
        arbitrary {
            LocationMessage.Request(
                ids.bind(),
                Arb.long(1..LocationCodec.MAX_SHARE_MILLIS).bind(),
                Arb.enum<SharePrecision>().bind(),
            )
        },
        arbitrary {
            val answer = Arb.enum<RequestAnswer>().bind()
            val share = if (answer == RequestAnswer.Accepted) ids.bind() else LocationId.ZERO
            LocationMessage.Answer(ids.bind(), answer, share)
        },
        arbitrary { LocationMessage.Stop(ids.bind(), Arb.enum<StopReason>().bind()) },
        arbitrary { LocationMessage.FindInvite(ids.bind(), Arb.long(1..LocationCodec.MAX_FIND_MILLIS).bind()) },
        arbitrary {
            val answer = Arb.enum<RequestAnswer>().bind()
            val share = if (answer == RequestAnswer.Accepted) ids.bind() else LocationId.ZERO
            LocationMessage.FindAnswer(ids.bind(), answer, share)
        },
    )

    private fun id(hex: String): LocationId = LocationId.of(hex.unhex())!!

    private fun ByteArray.with(index: Int, value: Int): ByteArray = copyOf().also { it[index] = value.toByte() }

    private fun Outcome<*>.code(): ErrorCode? = (this as? Outcome.Failure)?.error?.code

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and BYTE_MAX) }

    private fun String.unhex(): ByteArray = chunked(2).map { it.toInt(HEX).toByte() }.toByteArray()

    private companion object {
        const val BYTE_MAX = 0xFF
        const val HEX = 16
    }
}
