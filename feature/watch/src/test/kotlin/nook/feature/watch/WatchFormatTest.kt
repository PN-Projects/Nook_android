package nook.feature.watch

import nook.core.protocol.watch.WatchCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Names that cross to the partner's screen, and the player's time and size labels. */
class WatchFormatTest {

    @Test
    fun `names lose control and direction override characters`() {
        assertEquals("Film.mp4", WatchNames.clean("\u202EFilm\u0000.mp4\u200F"))
        assertEquals("a b", WatchNames.clean("  a\u2066 b\uFEFF "))
        assertEquals("", WatchNames.clean("\u0007\u202A"))
    }

    @Test
    fun `names are bounded in UTF-8 bytes without splitting a character`() {
        val emoji = "\uD83C\uDFAC" // Four bytes, two chars.
        val long = "é".repeat(150) + emoji.repeat(10)
        val cleaned = WatchNames.clean(long)
        assertTrue(cleaned.encodeToByteArray().size <= WatchCodec.MAX_NAME_BYTES)
        assertEquals("é".repeat(100), cleaned)
        val pairs = WatchNames.clean("x" + emoji.repeat(60))
        assertTrue(pairs.encodeToByteArray().size <= WatchCodec.MAX_NAME_BYTES)
        assertTrue(!Character.isHighSurrogate(pairs.last()))
        assertEquals("x" + emoji.repeat(49), pairs)
    }

    @Test
    fun `time size and duration labels`() {
        assertEquals("0:00", formatTime(-5))
        assertEquals("4:05", formatTime(245_400))
        assertEquals("1:42:05", formatTime(6_125_000))
        assertEquals("—", formatDuration(0))
        assertEquals("4 min", formatDuration(240_000))
        assertEquals("1 h 42 min", formatDuration(6_125_000))
        assertEquals("700 MB", formatSize(700_000_000))
        assertTrue(formatSize(1_400_000_000).startsWith("1"))
    }
}
