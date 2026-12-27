package nook.core.protocol

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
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
import nook.core.protocol.mailbox.MailboxCodec
import nook.core.protocol.mailbox.MailboxMessage
import nook.core.protocol.shared.ProtocolFeatures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Live location, part 2 on the wire (ADR-117, PROTOCOL.md sections 15.2 and 17.1): the Find each other messages and
 * mode, and the mailbox's Location kind. Golden bytes, round-trip properties, refusals and single-byte mutation.
 */
class LocationPartTwoWireTest {

    /**
     * Computed independently with Python's struct module from the PROTOCOL.md tables, not by this code. Never edit an
     * entry: a later format takes a new feature bit and new entries.
     */
    @Test
    fun `find messages match the frozen corpus`() {
        val share = id("0102030405060708")
        val find = id("b1b2b3b4b5b6b7b8")
        val golden = mapOf(
            "05b1b2b3b4b5b6b7b8000dbba0" to LocationMessage.FindInvite(find, 900_000),
            "06b1b2b3b4b5b6b7b8010102030405060708" to LocationMessage.FindAnswer(find, RequestAnswer.Accepted, share),
            "06b1b2b3b4b5b6b7b8020000000000000000" to
                LocationMessage.FindAnswer(find, RequestAnswer.Declined, LocationId.ZERO),
            "010102030405060708000000030301000dbba0000000fa00011eb26218ffed29790000000800" to findUpdate(),
        )
        golden.forEach { (hex, message) ->
            val body = hex.unhex()
            val zeros = ByteArray(LocationCodec.PADDED_SIZE - 2 - body.size)
            val padded = byteArrayOf(0, body.size.toByte()) + body + zeros
            assertEquals(padded.hex(), (LocationCodec.encode(message) as Outcome.Success).value.hex())
            assertEquals(message, (LocationCodec.decode(padded) as Outcome.Success).value)
        }
        assertEquals("the feature bit is frozen", 1L shl 33, ProtocolFeatures.LOCATION_MAILBOX)
    }

    @Test
    fun `the mailbox location message matches the frozen corpus`() {
        val stop = LocationMessage.Stop(id("0102030405060708"), StopReason.Stopped)
        val payload = (LocationCodec.encode(stop) as Outcome.Success).value
        val bytes = MailboxCodec.encodeMessage(MailboxMessage.Location(1_700_000_000_000, payload))
        assertEquals(MailboxCodec.PLAINTEXT_SIZE, bytes.size)
        assertEquals("0e0000018bcfe568000040", bytes.copyOf(11).hex())
        assertEquals("000a04010203040506070801", bytes.copyOfRange(11, 23).hex())
        assertTrue("then zeros", bytes.copyOfRange(23, bytes.size).all { it.toInt() == 0 })
        assertEquals(MailboxMessage.Location(1_700_000_000_000, payload), MailboxCodec.decodeMessage(bytes).value())
        assertEquals(14, MailboxCodec.LOCATION)
        assertFalse("Location is not a reserved kind", MailboxCodec.LOCATION in MailboxCodec.RESERVED)
    }

    @Test
    fun `find messages are refused out of range by the encoder and the decoder alike`() {
        val find = id("b1b2b3b4b5b6b7b8")
        val bad = listOf(
            LocationMessage.FindInvite(LocationId.ZERO, 60_000),
            LocationMessage.FindInvite(find, 0),
            LocationMessage.FindInvite(find, LocationCodec.MAX_FIND_MILLIS + 1),
            LocationMessage.FindAnswer(LocationId.ZERO, RequestAnswer.Declined, LocationId.ZERO),
            LocationMessage.FindAnswer(find, RequestAnswer.Accepted, LocationId.ZERO),
            LocationMessage.FindAnswer(find, RequestAnswer.Declined, id("0102030405060708")),
            findUpdate().copy(precision = SharePrecision.Approximate),
            findUpdate().copy(precision = SharePrecision.City),
            findUpdate().copy(remainingMillis = LocationCodec.MAX_FIND_MILLIS + 1),
        )
        bad.forEach { message ->
            assertFalse("$message", LocationCodec.valid(message))
            assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, LocationCodec.encode(message).code())
        }
        // Written by hand: a Find invite of 15 minutes and one millisecond, and an answer with an unknown verdict.
        assertEquals(
            ErrorCode.PROTOCOL_INVALID_FIELD,
            LocationCodec.decodeBody("05b1b2b3b4b5b6b7b8000dbba1".unhex()).code(),
        )
        assertEquals(
            ErrorCode.PROTOCOL_INVALID_FIELD,
            LocationCodec.decodeBody("06b1b2b3b4b5b6b7b8030102030405060708".unhex()).code(),
        )
        assertEquals(
            ErrorCode.PROTOCOL_TRUNCATED,
            LocationCodec.decodeBody("05b1b2b3b4b5b6b7b8000dbb".unhex()).code(),
        )
        assertEquals(
            ErrorCode.PROTOCOL_TRAILING_BYTES,
            LocationCodec.decodeBody("05b1b2b3b4b5b6b7b8000dbba000".unhex()).code(),
        )
    }

    @Test
    fun `only a live update or a stop travels in the mailbox`() {
        val share = id("0102030405060708")
        val allowed = listOf(
            LocationMessage.Stop(share, StopReason.Expired),
            findUpdate().copy(mode = ShareMode.Live, precision = SharePrecision.City, remainingMillis = 86_400_000),
        )
        val refused = listOf(
            findUpdate(),
            findUpdate().copy(mode = ShareMode.Once),
            LocationMessage.Request(share, 60_000, SharePrecision.Exact),
            LocationMessage.Answer(share, RequestAnswer.Declined, LocationId.ZERO),
            LocationMessage.FindInvite(share, 60_000),
            LocationMessage.FindAnswer(share, RequestAnswer.Declined, LocationId.ZERO),
        )
        allowed.forEach { message -> assertTrue("$message", MailboxCodec.locationAllowed(encoded(message))) }
        refused.forEach { message ->
            val payload = encoded(message)
            assertFalse("$message", MailboxCodec.locationAllowed(payload))
            assertThrows(IllegalArgumentException::class.java) { MailboxMessage.Location(1, payload) }
            // The same bytes written into a mailbox message by hand are a typed refusal, never a crash.
            val bytes = MailboxCodec.encodeMessage(MailboxMessage.Location(1, encoded(allowed[0])))
            payload.copyInto(bytes, MESSAGE_HEADER)
            assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, MailboxCodec.decodeMessage(bytes).code())
        }
    }

    @Test
    fun `a mailbox location body of any other length or with a damaged payload is refused`() {
        val valid = MailboxCodec.encodeMessage(MailboxMessage.Location(5, mailboxPayload(5)))
        listOf(0, 1, 63, 65, MailboxCodec.MAX_BODY).forEach { length ->
            val bytes = valid.copyOf().also {
                it[LENGTH_AT] = (length shr 8).toByte()
                it[LENGTH_AT + 1] = length.toByte()
            }
            val code = MailboxCodec.decodeMessage(bytes).code()
            assertEquals("length $length", ErrorCode.PROTOCOL_INVALID_FIELD, code)
        }
        // A nonzero byte in the location payload's own padding.
        val damaged = valid.copyOf().also { it[MESSAGE_HEADER + LocationCodec.PADDED_SIZE - 1] = 1 }
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, MailboxCodec.decodeMessage(damaged).code())
    }

    @Test
    fun `mailbox location messages round trip in one bucket`() = runTest {
        checkAll(PropTestConfig(iterations = 500), Arb.long()) { seed ->
            val message = MailboxMessage.Location(seed, mailboxPayload(seed))
            val bytes = MailboxCodec.encodeMessage(message)
            assertEquals(MailboxCodec.PLAINTEXT_SIZE, bytes.size)
            assertEquals(message, MailboxCodec.decodeMessage(bytes).value())
            assertEquals("Location(redacted)", message.toString())
        }
    }

    @Test
    fun `every single byte mutation of a find message is refused or decodes to exactly what it encodes`() {
        val samples = seeds()
        for (valid in samples) {
            for (index in valid.indices) {
                for (value in 0..BYTE_MAX) {
                    val mutated = valid.copyOf().also { it[index] = value.toByte() }
                    when (val outcome = LocationCodec.decode(mutated)) {
                        is Outcome.Success -> assertTrue(
                            "a decoded message re-encodes to its input",
                            (LocationCodec.encode(outcome.value) as Outcome.Success).value.contentEquals(mutated),
                        )
                        is Outcome.Failure -> assertEquals(ErrorFamily.Protocol, outcome.error.code.family)
                    }
                }
            }
        }
    }

    @Test
    fun `random mailbox location bodies never escape the protocol error family`() = runTest {
        val valid = MailboxCodec.encodeMessage(MailboxMessage.Location(5, mailboxPayload(5)))
        checkAll(PropTestConfig(iterations = 3_000), Arb.byteArray(Arb.int(64..64), Arb.byte())) { body ->
            val bytes = valid.copyOf().also { body.copyInto(it, MESSAGE_HEADER) }
            when (val outcome = MailboxCodec.decodeMessage(bytes)) {
                is Outcome.Success -> {
                    val payload = (outcome.value as MailboxMessage.Location).payload
                    assertTrue(MailboxCodec.locationAllowed(payload))
                }
                is Outcome.Failure -> assertEquals(ErrorFamily.Protocol, outcome.error.code.family)
            }
        }
    }

    private fun encoded(message: LocationMessage): ByteArray = (LocationCodec.encode(message) as Outcome.Success).value

    private fun Outcome<*>.code(): ErrorCode? = (this as? Outcome.Failure)?.error?.code

    private fun <T> Outcome<T>.value(): T = (this as Outcome.Success).value

    companion object {
        private const val BYTE_MAX = 0xFF
        private const val HEX = 16

        /** Kind, sent at and body length come before the body. */
        private const val MESSAGE_HEADER = 11
        private const val LENGTH_AT = 9

        private fun id(hex: String): LocationId = LocationId.of(hex.unhex())!!

        private fun findUpdate() = LocationMessage.Update(
            share = id("0102030405060708"),
            sequence = 3,
            mode = ShareMode.Find,
            precision = SharePrecision.Exact,
            remainingMillis = 900_000,
            ageMillis = 250,
            windowSeconds = 1,
            latitudeE7 = 515_007_000,
            longitudeE7 = -1_234_567,
            accuracyMeters = 8,
            lowBattery = false,
        )

        /** A valid mailbox location payload from [seed]: a Live update at any precision, or a Stop. */
        fun mailboxPayload(seed: Long): ByteArray {
            val random = Random(seed)
            val share = LocationId.of(random.nextBytes(LocationId.SIZE).also { it[0] = 1 })!!
            val message = if (random.nextInt(4) == 0) {
                LocationMessage.Stop(share, StopReason.entries[random.nextInt(StopReason.entries.size)])
            } else {
                LocationMessage.Update(
                    share = share,
                    sequence = random.nextLong(1, LocationCodec.MAX_SEQUENCE + 1),
                    mode = ShareMode.Live,
                    precision = SharePrecision.entries[random.nextInt(SharePrecision.entries.size)],
                    remainingMillis = random.nextLong(1, LocationCodec.MAX_SHARE_MILLIS + 1),
                    ageMillis = random.nextLong(0, LocationCodec.MAX_FIX_AGE_MILLIS + 1),
                    windowSeconds = random.nextInt(1, LocationCodec.MAX_WINDOW_SECONDS + 1),
                    latitudeE7 = random.nextInt(-LocationCodec.MAX_LATITUDE_E7, LocationCodec.MAX_LATITUDE_E7 + 1),
                    longitudeE7 = random.nextInt(-LocationCodec.MAX_LONGITUDE_E7, LocationCodec.MAX_LONGITUDE_E7 + 1),
                    accuracyMeters = random.nextInt(1, LocationCodec.MAX_ACCURACY_METERS + 1),
                    lowBattery = random.nextBoolean(),
                )
            }
            return (LocationCodec.encode(message) as Outcome.Success).value
        }

        /** One padded payload of every location type, the Find messages and a Find update included. */
        fun seeds(): List<ByteArray> {
            val share = id("0102030405060708")
            val find = id("b1b2b3b4b5b6b7b8")
            return listOf(
                findUpdate(),
                findUpdate().copy(mode = ShareMode.Live, precision = SharePrecision.City, remainingMillis = 86_400_000),
                LocationMessage.Request(find, 3_600_000, SharePrecision.Approximate),
                LocationMessage.Answer(find, RequestAnswer.Accepted, share),
                LocationMessage.Stop(share, StopReason.Stopped),
                LocationMessage.FindInvite(find, 900_000),
                LocationMessage.FindAnswer(find, RequestAnswer.Accepted, share),
                LocationMessage.FindAnswer(find, RequestAnswer.Declined, LocationId.ZERO),
            ).map { (LocationCodec.encode(it) as Outcome.Success).value }
        }

        private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and BYTE_MAX) }

        private fun String.unhex(): ByteArray = chunked(2).map { it.toInt(HEX).toByte() }.toByteArray()
    }
}
