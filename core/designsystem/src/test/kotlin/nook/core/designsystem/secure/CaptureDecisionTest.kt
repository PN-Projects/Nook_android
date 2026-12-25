package nook.core.designsystem.secure

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ADR-101's decision table: which screens are secure (ADR-059) and which captures become a notice. Every row of the
 * table is checked: the person's choice, protected content open or not, the Android version and the kind of capture.
 */
class CaptureDecisionTest {

    private data class Row(
        val allowed: Boolean,
        val protectedOpen: Boolean,
        val sdk: Int,
        val kind: ScreenCaptureKind,
        val secure: Boolean,
        val notice: Boolean,
    )

    private val table = listOf(
        // Screenshots allowed, nothing protected: Android 14+ reports screenshots, 15+ recordings too.
        Row(true, false, 33, ScreenCaptureKind.Screenshot, secure = false, notice = false),
        Row(true, false, 33, ScreenCaptureKind.Recording, secure = false, notice = false),
        Row(true, false, 34, ScreenCaptureKind.Screenshot, secure = false, notice = true),
        Row(true, false, 34, ScreenCaptureKind.Recording, secure = false, notice = false),
        Row(true, false, 35, ScreenCaptureKind.Screenshot, secure = false, notice = true),
        Row(true, false, 35, ScreenCaptureKind.Recording, secure = false, notice = true),
        Row(true, false, 36, ScreenCaptureKind.Recording, secure = false, notice = true),
        // Protected content open (view-once, sender-protected, Intimacy Mode, Private call, secrets): secure, and a
        // secure window is left out of the capture, so nothing is told.
        Row(true, true, 34, ScreenCaptureKind.Screenshot, secure = true, notice = false),
        Row(true, true, 35, ScreenCaptureKind.Recording, secure = true, notice = false),
        // The person turned screenshots off: every screen is secure, nothing is told (and none can be taken).
        Row(false, false, 35, ScreenCaptureKind.Screenshot, secure = true, notice = false),
        Row(false, false, 35, ScreenCaptureKind.Recording, secure = true, notice = false),
        Row(false, true, 26, ScreenCaptureKind.Screenshot, secure = true, notice = false),
    )

    @Test
    fun `the decision table holds row by row`() {
        table.forEach { row ->
            val secure = ScreenCapture.isBlocked(row.allowed, if (row.protectedOpen) 1 else 0)
            assertEquals("secure: $row", row.secure, secure)
            val notice = CaptureDecision.notice(row.kind, CaptureSupport.of(row.sdk), secure)
            assertEquals("notice: $row", row.notice, notice)
        }
    }

    @Test
    fun `support follows the Android version`() {
        assertEquals(CaptureSupport.None, CaptureSupport.of(26))
        assertEquals(CaptureSupport.None, CaptureSupport.of(33))
        assertEquals(CaptureSupport.Screenshots, CaptureSupport.of(34))
        assertEquals(CaptureSupport.ScreenshotsAndRecordings, CaptureSupport.of(35))
        assertFalse(CaptureSupport.None.detects(ScreenCaptureKind.Screenshot))
        assertTrue(CaptureSupport.Screenshots.detects(ScreenCaptureKind.Screenshot))
        assertFalse(CaptureSupport.Screenshots.detects(ScreenCaptureKind.Recording))
    }

    @Test
    fun `a secure screen never leads to a notice whatever the version`() {
        (26..40).forEach { sdk ->
            ScreenCaptureKind.entries.forEach { kind ->
                assertFalse(CaptureDecision.notice(kind, CaptureSupport.of(sdk), secure = true))
            }
        }
    }
}
