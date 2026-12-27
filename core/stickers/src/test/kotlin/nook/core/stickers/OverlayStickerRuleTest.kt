package nook.core.stickers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** ADR-119, CLAUDE.md rule 13: only a held, non-sensitive sticker outside every locked pack floats over a call. */
class OverlayStickerRuleTest {
    @Test
    fun onlyAHeldNonSensitiveStickerOutsideLockedPacksMayFloat() {
        for (sensitive in listOf(false, true)) {
            for (hasFile in listOf(false, true)) {
                for (locked in listOf(false, true)) {
                    val expected = !sensitive && hasFile && !locked
                    val allowed = OverlayStickerRule.allowed(sensitive, hasFile, locked)
                    assertEquals("$sensitive $hasFile $locked", expected, allowed)
                }
            }
        }
    }

    @Test
    fun anOverlayStickerIsKnownByItsHashAndNeverPrintsIt() {
        val hash = StickerHash(ByteArray(StickerHash.SIZE) { 3 })
        assertEquals(OverlaySticker(hash, animated = false), OverlaySticker(hash, animated = true))
        assertNotEquals(OverlaySticker(hash, false), OverlaySticker(StickerHash(ByteArray(StickerHash.SIZE)), false))
        assertEquals("OverlaySticker(animated=false)", OverlaySticker(hash, false).toString())
        assertEquals(24, OverlayStickerSource.MAX_PICKS)
    }
}
