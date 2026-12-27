package nook.core.protocol

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.bind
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
import nook.core.protocol.overlay.CallExtrasCodec
import nook.core.protocol.overlay.CallExtrasMessage
import nook.core.protocol.overlay.OverlayCodec
import nook.core.protocol.overlay.SnapshotReply
import nook.core.protocol.shared.ProtocolFeatures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Overlay types 3 and 4 (PROTOCOL.md section 9.3, ADR-119): round trips, frozen bytes, refusals and every mutation
 * refused or exact.
 */
class CallExtrasCodecTest {

    private val messages: Arb<CallExtrasMessage> = Arb.choice(
        Arb.long().map { CallExtrasMessage.SnapshotAsk(it) },
        Arb.bind(Arb.long(), Arb.enum<SnapshotReply>()) { id, reply -> CallExtrasMessage.SnapshotAnswer(id, reply) },
        Arb.long().map { CallExtrasMessage.SnapshotCancel(it) },
        Arb.boolean().map { CallExtrasMessage.Hold(it) },
        Arb.byteArray(Arb.constant(CallExtrasCodec.HASH_SIZE), Arb.byte()).map { CallExtrasMessage.Sticker(it) },
    )

    @Test
    fun `every message round trips padded to the one fixed size`() = runTest {
        checkAll(PropTestConfig(iterations = 2_000), messages) { message ->
            val bytes = CallExtrasCodec.encode(message)
            assertEquals("every type 3 and 4 payload has one length", CallExtrasCodec.PADDED_SIZE, bytes.size)
            assertTrue("the body fits", sizeOf(message) <= CallExtrasCodec.MAX_SIZE)
            assertTrue(
                "after the body, only zero padding",
                bytes.copyOfRange(sizeOf(message), bytes.size).all { it == 0.toByte() },
            )
            assertEquals(message, (CallExtrasCodec.decode(bytes) as Outcome.Success).value)
        }
    }

    /**
     * Security review (ADR-119 item 9): the size of a frame never tells an observer which call extra went. Every
     * message is the same length, the same as an on-screen text (ADR-113), and within the session's overlay bound.
     */
    @Test
    fun `an observer cannot tell one call extra from another by its size`() {
        val sizes = listOf(
            CallExtrasMessage.SnapshotAsk(1L),
            CallExtrasMessage.SnapshotAnswer(1L, SnapshotReply.Accept),
            CallExtrasMessage.SnapshotCancel(1L),
            CallExtrasMessage.Hold(true),
            CallExtrasMessage.Hold(false),
            CallExtrasMessage.Sticker(ByteArray(CallExtrasCodec.HASH_SIZE)),
        ).map { CallExtrasCodec.encode(it).size }.toSet()
        assertEquals(setOf(CallExtrasCodec.PADDED_SIZE), sizes)
        assertEquals("as long as a line of on-screen text", OverlayCodec.TEXT_MAX_SIZE, CallExtrasCodec.PADDED_SIZE)
        assertTrue("within the session's bound of 128", CallExtrasCodec.PADDED_SIZE <= SESSION_BOUND)
    }

    /**
     * Written by hand from the PROTOCOL.md section 9.3 table, not by this code; [pad] only appends the zero bytes the
     * table states. Never edit an entry once bit 35 ships: a later format takes a new feature bit and new entries.
     * (They were changed once before it shipped, when the padding was added after the security review.)
     */
    @Test
    fun `golden messages decode and encode exactly`() {
        val hash = ByteArray(CallExtrasCodec.HASH_SIZE) { it.toByte() }
        val golden = mapOf(
            "03010102030405060708" to CallExtrasMessage.SnapshotAsk(0x0102030405060708L),
            "0302ffffffffffffffff01" to CallExtrasMessage.SnapshotAnswer(-1L, SnapshotReply.Accept),
            "0302000000000000000102" to CallExtrasMessage.SnapshotAnswer(1L, SnapshotReply.Decline),
            "0302000000000000000203" to CallExtrasMessage.SnapshotAnswer(2L, SnapshotReply.Unavailable),
            "03030000000000000009" to CallExtrasMessage.SnapshotCancel(9L),
            "030401" to CallExtrasMessage.Hold(true),
            "030400" to CallExtrasMessage.Hold(false),
            "04" + (0 until CallExtrasCodec.HASH_SIZE).joinToString("") { "%02x".format(it) } to
                CallExtrasMessage.Sticker(hash),
        )
        golden.forEach { (body, message) ->
            val hex = pad(body)
            assertEquals(hex, CallExtrasCodec.encode(message).hex())
            assertEquals(message, (CallExtrasCodec.decode(hex.unhex()) as Outcome.Success).value)
        }
        assertEquals("the feature bit is frozen", 1L shl 35, ProtocolFeatures.CALL_EXTRAS)
        assertEquals("types 3 and 4 are this codec's", listOf(3, 4), (0..255).filter { CallExtrasCodec.owns(it) })
    }

    @Test
    fun `the reaction codec and this one never claim the same type`() {
        listOf(byteArrayOf(3, 4, 1), byteArrayOf(4, 1, 0)).forEach {
            assertEquals(ErrorCode.PROTOCOL_UNKNOWN_TYPE, OverlayCodec.decode(it).code())
        }
        assertEquals(ErrorCode.PROTOCOL_UNKNOWN_TYPE, CallExtrasCodec.decode(pad("010100").unhex()).code())
        assertTrue("type 1 is the reaction's", !CallExtrasCodec.owns(OverlayCodec.REACTION))
    }

    @Test
    fun `truncated, extended, unknown and oversized input is refused with its typed error`() {
        val samples = listOf(
            CallExtrasMessage.SnapshotAsk(7L),
            CallExtrasMessage.SnapshotAnswer(7L, SnapshotReply.Accept),
            CallExtrasMessage.SnapshotCancel(7L),
            CallExtrasMessage.Hold(true),
            CallExtrasMessage.Sticker(ByteArray(CallExtrasCodec.HASH_SIZE) { 5 }),
        )
        samples.forEach { message ->
            val valid = CallExtrasCodec.encode(message)
            for (length in 0 until valid.size) {
                assertEquals(ErrorCode.PROTOCOL_TRUNCATED, CallExtrasCodec.decode(valid.copyOf(length)).code())
            }
            assertEquals("longer than padded", ErrorCode.PROTOCOL_OVERSIZE, CallExtrasCodec.decode(valid + 0).code())
            // Security review: padding is zero or the payload is malformed, at every padding position.
            for (index in sizeOf(message) until valid.size) {
                val dirty = valid.copyOf().also { it[index] = 1 }
                assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, CallExtrasCodec.decode(dirty).code())
            }
        }
        assertEquals(ErrorCode.PROTOCOL_UNKNOWN_TYPE, CallExtrasCodec.decode(pad("0500").unhex()).code())
        assertEquals(ErrorCode.PROTOCOL_UNKNOWN_TYPE, CallExtrasCodec.decode(pad("030001").unhex()).code())
        assertEquals(ErrorCode.PROTOCOL_UNKNOWN_TYPE, CallExtrasCodec.decode(pad("030501").unhex()).code())
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, CallExtrasCodec.decode(pad("030402").unhex()).code())
        listOf("0302000000000000000100", "0302000000000000000104").forEach { reply ->
            assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, CallExtrasCodec.decode(pad(reply).unhex()).code())
        }
        assertEquals(ErrorCode.PROTOCOL_TRUNCATED, CallExtrasCodec.decode("030401".unhex()).code())
        assertEquals(
            ErrorCode.PROTOCOL_OVERSIZE,
            CallExtrasCodec.decode(ByteArray(CallExtrasCodec.PADDED_SIZE + 1) { 4 }).code(),
        )
    }

    @Test
    fun `every single byte mutation is refused or decodes to exactly what it encodes`() {
        val seeds = listOf(
            CallExtrasMessage.SnapshotAsk(0x1122334455667788L),
            CallExtrasMessage.SnapshotAnswer(-5L, SnapshotReply.Decline),
            CallExtrasMessage.SnapshotCancel(0L),
            CallExtrasMessage.Hold(false),
            CallExtrasMessage.Sticker(ByteArray(CallExtrasCodec.HASH_SIZE) { (it * 7).toByte() }),
        ).map(CallExtrasCodec::encode)
        // Exhaustive: all 256 values of every byte of every seed.
        for (valid in seeds) {
            for (index in valid.indices) {
                for (value in 0..BYTE_MAX) {
                    assertRefusedOrExact(valid.copyOf().also { it[index] = value.toByte() })
                }
            }
        }
    }

    @Test
    fun `random input never escapes the protocol error family`() = runTest {
        val padded = CallExtrasCodec.PADDED_SIZE
        checkAll(PropTestConfig(iterations = 5_000), Arb.byteArray(Arb.int(0..padded + 8), Arb.byte())) { bytes ->
            assertRefusedOrExact(bytes)
        }
        checkAll(PropTestConfig(iterations = 2_000), Arb.byteArray(Arb.int(0..12), Arb.byte())) { tail ->
            assertRefusedOrExact((byteArrayOf(CallExtrasCodec.MOMENT.toByte()) + tail).copyOf(padded))
        }
        checkAll(PropTestConfig(iterations = 2_000), Arb.byteArray(Arb.constant(padded), Arb.byte())) { bytes ->
            assertRefusedOrExact(bytes)
        }
    }

    private fun sizeOf(message: CallExtrasMessage): Int = when (message) {
        is CallExtrasMessage.SnapshotAsk -> CallExtrasCodec.ASK_SIZE
        is CallExtrasMessage.SnapshotAnswer -> CallExtrasCodec.ANSWER_SIZE
        is CallExtrasMessage.SnapshotCancel -> CallExtrasCodec.CANCEL_SIZE
        is CallExtrasMessage.Hold -> CallExtrasCodec.HOLD_SIZE
        is CallExtrasMessage.Sticker -> CallExtrasCodec.STICKER_SIZE
    }

    private fun assertRefusedOrExact(bytes: ByteArray) {
        when (val outcome = CallExtrasCodec.decode(bytes)) {
            is Outcome.Success -> assertTrue(
                "a decoded message re-encodes to its input",
                CallExtrasCodec.encode(outcome.value).contentEquals(bytes),
            )
            is Outcome.Failure -> assertEquals(ErrorFamily.Protocol, outcome.error.code.family)
        }
    }

    /** [body] in hex followed by zero bytes up to [CallExtrasCodec.PADDED_SIZE], as PROTOCOL.md section 9.3 states. */
    private fun pad(body: String): String = body + "00".repeat(CallExtrasCodec.PADDED_SIZE - body.length / 2)

    private fun Outcome<*>.code(): ErrorCode? = (this as? Outcome.Failure)?.error?.code

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and BYTE_MAX) }

    private fun String.unhex(): ByteArray = chunked(2).map { it.toInt(HEX).toByte() }.toByteArray()

    private companion object {
        const val BYTE_MAX = 0xFF
        const val HEX = 16
        const val SESSION_BOUND = 128
    }
}
