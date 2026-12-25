package nook.core.designsystem.secure

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-059: capture is possible only when the person allows it and nothing protected is on screen. */
class ScreenCaptureTest {

    @Test
    fun blockedUnlessAllowedAndNothingProtected() {
        assertFalse(ScreenCapture.isBlocked(allowed = true, openProtectors = 0))
        assertTrue(ScreenCapture.isBlocked(allowed = false, openProtectors = 0))
        assertTrue(ScreenCapture.isBlocked(allowed = true, openProtectors = 1))
        assertTrue(ScreenCapture.isBlocked(allowed = false, openProtectors = 3))
    }

    @Test
    fun blockedUntilTheChoiceIsLoaded() {
        // load() never runs in a JVM test: the policy must fail closed.
        assertFalse(ScreenCapture.allowed.value)
        assertTrue(ScreenCapture.isBlockedNow())
    }

    @Test
    fun protectionsAreCountedAndClosingTwiceIsHarmless() {
        val before = ScreenCapture.openProtections
        val a = ScreenCapture.protect()
        val b = ScreenCapture.protect()
        assertEquals(before + 2, ScreenCapture.openProtections)
        a.close()
        a.close()
        assertEquals(before + 1, ScreenCapture.openProtections)
        b.close()
        assertEquals(before, ScreenCapture.openProtections)
    }

    @Test
    fun protectingFollowsTheOpenHandles() {
        // ADR-097: picture in picture is refused exactly while a protect handle is open.
        assertEquals(ScreenCapture.openProtections > 0, ScreenCapture.protecting.value)
        val handle = ScreenCapture.protect()
        assertTrue(ScreenCapture.protecting.value)
        handle.close()
        assertEquals(ScreenCapture.openProtections > 0, ScreenCapture.protecting.value)
    }
}
