package nook.feature.pairing.ui

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.feature.pairing.PairingProblem
import nook.feature.pairing.PairingViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QrCodesTest {
    // Shape of a real invitation: the prefix plus 180 base32 characters (ADR-044).
    private val invitation = "NOOK1:" + "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".repeat(6).take(180)

    @Test
    fun `an encoded invitation reads back from rendered pixels, dark on light and inverted`() {
        val modules = checkNotNull(QrCodes.encode(invitation))
        listOf(false, true).forEach { inverted ->
            val (side, pixels) = render(modules, scale = 6, inverted = inverted)
            val read = QrCodes.readPixels(side, side, pixels)
            assertEquals(Outcome.Success(invitation), read)
        }
    }

    @Test
    fun `the invitation fits a small alphanumeric-mode code`() {
        val modules = checkNotNull(QrCodes.encode(invitation))
        // Version 8 (49 modules) or smaller: easy to photograph from another screen.
        assertTrue("size ${modules.size}", modules.size <= 49)
    }

    @Test
    fun `a picture without a code is a typed error`() {
        val side = 64
        val read = QrCodes.readPixels(side, side, IntArray(side * side) { if (it % 3 == 0) BLACK else WHITE })
        assertEquals(ErrorCode.SIGNALING_INVITATION_INVALID, (read as Outcome.Failure).error.code)
    }

    @Test
    fun `sample size brings the longer side within the decode bound`() {
        assertEquals(1, QrCodes.sampleSizeFor(1, 1))
        assertEquals(1, QrCodes.sampleSizeFor(QrCodes.MAX_DECODE_SIDE, 10))
        assertEquals(2, QrCodes.sampleSizeFor(QrCodes.MAX_DECODE_SIDE + 1, 10))
        assertEquals(8, QrCodes.sampleSizeFor(10, 12_000))
        listOf(1, 999, 1_600, 1_601, 4_032, 9_000, QrCodes.MAX_SOURCE_SIDE).forEach { side ->
            assertTrue(side / QrCodes.sampleSizeFor(side, side) <= QrCodes.MAX_DECODE_SIDE)
        }
    }

    @Test
    fun `every error code maps to a sentence`() {
        ErrorCode.entries.forEach { code ->
            PairingViewModel.problemFor(code)
            PairingViewModel.imageProblemFor(code)
        }
        assertEquals(
            PairingProblem.NoCodeInImage,
            PairingViewModel.imageProblemFor(ErrorCode.SIGNALING_INVITATION_INVALID)
        )
        assertEquals(PairingProblem.Unexpected, PairingViewModel.problemFor(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED))
        assertEquals(PairingProblem.Used, PairingViewModel.problemFor(ErrorCode.SIGNALING_INVITATION_USED))
    }

    private fun render(modules: QrModules, scale: Int, inverted: Boolean): Pair<Int, IntArray> {
        val quiet = 4
        val side = (modules.size + 2 * quiet) * scale
        val dark = if (inverted) WHITE else BLACK
        val light = if (inverted) BLACK else WHITE
        val pixels = IntArray(side * side) { index ->
            val x = index % side / scale - quiet
            val y = index / side / scale - quiet
            val inside = x in 0 until modules.size && y in 0 until modules.size
            if (inside && modules[x, y]) dark else light
        }
        return side to pixels
    }

    private companion object {
        const val BLACK = 0xFF000000.toInt()
        const val WHITE = 0xFFFFFFFF.toInt()
    }
}
