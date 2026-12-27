package nook.core.protocol

import nook.core.protocol.shared.ProtocolFeatures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

/**
 * Caps feature bits (PROTOCOL.md section 5): one bit, one meaning, forever. Every constant of [ProtocolFeatures] is
 * found by reflection, so a merge that keeps two features on the same bit cannot pass, whatever each feature's own
 * golden test says.
 */
class ProtocolFeaturesTest {

    private val features: Map<String, Long> = ProtocolFeatures::class.java.declaredFields
        .filter { Modifier.isStatic(it.modifiers) && it.type == java.lang.Long.TYPE }
        .associate { it.name to it.getLong(null) }

    @Test
    fun `every feature is one protocol bit and no two features share it`() {
        assertTrue("constants were found", features.isNotEmpty())
        features.forEach { (name, value) ->
            assertEquals("$name is a single bit", 1, java.lang.Long.bitCount(value))
            val bit = java.lang.Long.numberOfTrailingZeros(value)
            assertTrue("$name is a protocol feature bit (16 to 63), not a codec bit", bit in FIRST_BIT..LAST_BIT)
        }
        val shared = features.entries.groupBy({ it.value }, { it.key }).filterValues { it.size > 1 }
        assertTrue("one bit, one meaning: $shared", shared.isEmpty())
    }

    /** Never edit an entry: a new feature adds one, on a bit no other entry uses. */
    @Test
    fun `the assigned bits are frozen`() {
        val frozen = mapOf(
            "SHARED_SYNC" to 16,
            "ATTACHMENTS" to 17,
            "STICKERS" to 18,
            "HISTORY" to 19,
            "RESTORE" to 20,
            "RESTORE_MEDIA" to 21,
            "WATCH" to 22,
            "WATCH_STREAM" to 23,
            "ALERTS" to 24,
            "SMALL_CHAT" to 25,
            "TOGETHER" to 26,
            "OVERLAY" to 27,
            "CAPTURE_NOTICE" to 28,
            "RESTORE_SHARED" to 29,
            "BUDDY" to 30,
            "LOCATION" to 31,
            "OVERLAY_TEXT" to 32,
            "LOCATION_MAILBOX" to 33,
            "LISTEN_VIEW" to 34,
            "CALL_EXTRAS" to 35,
        )
        assertEquals(frozen, features.mapValues { java.lang.Long.numberOfTrailingZeros(it.value) })
    }

    /**
     * ADR-107: the table covers bits 0 to 63. Bits 0 to 15 are codec bits, 16 to 31 travel in every Caps, 32 to 63
     * only in the minor-2 extension. A feature on 32 to 63 is added to the frozen table like any other (bit 32 is
     * on-screen text, ADR-113); the rest are reserved.
     */
    @Test
    fun `every bit from 0 to 63 has at most one meaning`() {
        val byBit = features.entries.groupBy({ java.lang.Long.numberOfTrailingZeros(it.value) }, { it.key })
        (0..LAST_BIT).forEach { bit ->
            val names = byBit[bit].orEmpty()
            assertTrue("bit $bit has one meaning at most: $names", names.size <= 1)
            if (bit < FIRST_BIT) assertTrue("bit $bit is a codec bit: $names", names.isEmpty())
        }
        assertEquals("the table has no bit outside 0 to 63", features.size, byBit.values.sumOf { it.size })
    }

    @Test
    fun `has works on every one of the 64 bits`() {
        (0..LAST_BIT).forEach { bit ->
            val feature = 1L shl bit
            assertTrue("bit $bit", ProtocolFeatures.has(feature or 1L, feature))
            assertTrue("bit $bit among all", ProtocolFeatures.has(-1L, feature))
            assertTrue("bit $bit absent", !ProtocolFeatures.has(feature.inv(), feature))
        }
    }

    private companion object {
        const val FIRST_BIT = 16
        const val LAST_BIT = 63
    }
}
