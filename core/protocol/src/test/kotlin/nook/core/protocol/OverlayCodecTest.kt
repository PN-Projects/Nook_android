package nook.core.protocol

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.int
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.error.ErrorFamily
import nook.core.common.result.Outcome
import nook.core.protocol.overlay.OverlayCodec
import nook.core.protocol.overlay.OverlayMessage
import nook.core.protocol.overlay.ReactionKind
import nook.core.protocol.shared.ProtocolFeatures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Overlay wire (PROTOCOL.md section 9, ADR-090): round trips, frozen bytes, and every mutation refused or exact. */
class OverlayCodecTest {

    @Test
    fun `reactions round trip at their fixed size`() = runTest {
        checkAll(
            PropTestConfig(iterations = 1_000),
            Arb.enum<ReactionKind>(),
            Arb.int(OverlayCodec.NO_POSITION..OverlayCodec.MAX_POSITION),
        ) { kind, position ->
            val message = OverlayMessage.Reaction(kind, position)
            val bytes = (OverlayCodec.encode(message) as Outcome.Success).value
            assertEquals(OverlayCodec.REACTION_SIZE, bytes.size)
            assertEquals(message, (OverlayCodec.decode(bytes) as Outcome.Success).value)
        }
    }

    /**
     * Written by hand from the PROTOCOL.md section 9 table, not by this code. Never edit an entry: a later format
     * takes a new feature bit and new entries.
     */
    @Test
    fun `golden reactions decode and encode exactly`() {
        val golden = mapOf(
            "010100" to OverlayMessage.Reaction(ReactionKind.Heart, 0),
            "010232" to OverlayMessage.Reaction(ReactionKind.Kiss, 50),
            "010301" to OverlayMessage.Reaction(ReactionKind.Laugh, 1),
            "010464" to OverlayMessage.Reaction(ReactionKind.Fire, 100),
            "01050a" to OverlayMessage.Reaction(ReactionKind.Tear, 10),
            "010663" to OverlayMessage.Reaction(ReactionKind.Blush, 99),
        )
        golden.forEach { (hex, message) ->
            assertEquals(hex, (OverlayCodec.encode(message) as Outcome.Success).value.hex())
            assertEquals(message, (OverlayCodec.decode(hex.unhex()) as Outcome.Success).value)
        }
        assertEquals("the feature bit is frozen", 1L shl 27, ProtocolFeatures.OVERLAY)
    }

    @Test
    fun `every single byte mutation is refused or decodes to exactly what it encodes`() {
        // Exhaustive over all 256 values of each of the 3 bytes of every reaction: 6 x 101 x 3 x 256 inputs.
        for (kind in ReactionKind.entries) {
            for (position in OverlayCodec.NO_POSITION..OverlayCodec.MAX_POSITION) {
                val valid = (OverlayCodec.encode(OverlayMessage.Reaction(kind, position)) as Outcome.Success).value
                for (index in valid.indices) {
                    for (value in 0..BYTE_MAX) {
                        val mutated = valid.copyOf().also { it[index] = value.toByte() }
                        assertRefusedOrExact(mutated)
                    }
                }
            }
        }
    }

    @Test
    fun `truncated, extended and oversized input is refused with its typed error`() {
        val valid = (OverlayCodec.encode(OverlayMessage.Reaction(ReactionKind.Heart, 7)) as Outcome.Success).value
        for (length in 0 until valid.size) {
            assertEquals(ErrorCode.PROTOCOL_TRUNCATED, OverlayCodec.decode(valid.copyOf(length)).code())
        }
        assertEquals(ErrorCode.PROTOCOL_TRAILING_BYTES, OverlayCodec.decode(valid + 0).code())
        // Type 2 is on-screen text since ADR-113; 3 is the first unassigned type.
        assertEquals(ErrorCode.PROTOCOL_UNKNOWN_TYPE, OverlayCodec.decode(byteArrayOf(3, 1, 0)).code())
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, OverlayCodec.decode(byteArrayOf(1, 7, 0)).code())
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, OverlayCodec.decode(byteArrayOf(1, 0, 0)).code())
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, OverlayCodec.decode(byteArrayOf(1, 1, 101)).code())
        assertEquals(ErrorCode.PROTOCOL_OVERSIZE, OverlayCodec.decode(ByteArray(OverlayCodec.MAX_PAYLOAD + 1)).code())
    }

    @Test
    fun `the encoder refuses positions outside the range`() {
        listOf(-1, OverlayCodec.MAX_POSITION + 1, Int.MAX_VALUE).forEach { position ->
            val outcome = OverlayCodec.encode(OverlayMessage.Reaction(ReactionKind.Heart, position))
            assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, outcome.code())
        }
    }

    @Test
    fun `random input never escapes the protocol error family`() = runTest {
        checkAll(PropTestConfig(iterations = 5_000), Arb.byteArray(Arb.int(0..16), Arb.byte())) { bytes ->
            assertRefusedOrExact(bytes)
        }
    }

    private fun assertRefusedOrExact(bytes: ByteArray) {
        when (val outcome = OverlayCodec.decode(bytes)) {
            is Outcome.Success -> {
                val again = (OverlayCodec.encode(outcome.value) as Outcome.Success).value
                assertTrue("a decoded message re-encodes to its input", again.contentEquals(bytes))
            }
            is Outcome.Failure -> assertEquals(ErrorFamily.Protocol, outcome.error.code.family)
        }
    }

    private fun Outcome<*>.code(): ErrorCode? = (this as? Outcome.Failure)?.error?.code

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and BYTE_MAX) }

    private fun String.unhex(): ByteArray = chunked(2).map { it.toInt(HEX).toByte() }.toByteArray()

    private companion object {
        const val BYTE_MAX = 0xFF
        const val HEX = 16
    }
}
