package nook.core.designsystem.secure

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ADR-101, rule 11: what CaptureWatch hands on. A capture of a secure screen (screenshots turned off, or protected
 * content open) is never emitted, so the chat never sends anything about it; a capture of an allowed screen is.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CaptureWatchTest {

    @Test
    fun `only captures of screens that are not secure are handed on`() = runTest {
        val seen = mutableListOf<ScreenCaptureKind>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { CaptureWatch.events.collect { seen += it } }
        CaptureWatch.onScreenshot(secure = true, on = CaptureSupport.ScreenshotsAndRecordings)
        CaptureWatch.onScreenshot(secure = false, on = CaptureSupport.None)
        CaptureWatch.onRecording(visible = true, secure = true)
        CaptureWatch.onRecording(visible = false, secure = true)
        assertEquals(emptyList<ScreenCaptureKind>(), seen)

        CaptureWatch.onScreenshot(secure = false, on = CaptureSupport.Screenshots)
        CaptureWatch.onRecording(visible = true, secure = false)
        CaptureWatch.onRecording(visible = true, secure = false)
        CaptureWatch.onRecording(visible = false, secure = false)
        assertEquals(listOf(ScreenCaptureKind.Screenshot, ScreenCaptureKind.Recording), seen)
    }

    @Test
    fun `nothing is noticed once Nook stops listening, and a new recording after returning is`() = runTest {
        val seen = mutableListOf<ScreenCaptureKind>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { CaptureWatch.events.collect { seen += it } }
        val first = CaptureWatch.listen()
        // A protected viewer is open while the screen is recorded.
        CaptureWatch.onRecording(visible = true, secure = true)
        // onStop, then the viewer is disposed: the policy turns not secure while Nook is not listening.
        first.close()
        CaptureWatch.onPolicy(secure = false)
        assertEquals("no notice for a recording that only ever showed a secure window", emptyList<Any>(), seen)

        // Back on screen with a recording that shows Nook: noticed.
        val second = CaptureWatch.listen()
        CaptureWatch.onRecording(visible = true, secure = false)
        assertEquals(listOf(ScreenCaptureKind.Recording), seen)
        second.close()
        second.close()
        // Closing forgot it: after returning, a policy change before Android reports again notices nothing, and a
        // recording Android reports is judged afresh (bounded by the chat's own limits).
        val third = CaptureWatch.listen()
        CaptureWatch.onPolicy(secure = false)
        assertEquals(listOf(ScreenCaptureKind.Recording), seen)
        CaptureWatch.onRecording(visible = true, secure = false)
        third.close()
        assertEquals(listOf(ScreenCaptureKind.Recording, ScreenCaptureKind.Recording), seen)
    }

    @Test
    fun `with screenshots off or protected content open, Android's callbacks hand nothing on`() = runTest {
        val seen = mutableListOf<ScreenCaptureKind>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { CaptureWatch.events.collect { seen += it } }
        val listening = CaptureWatch.listen()
        // In a JVM test ScreenCapture.load never ran, so capture is not allowed: as with the Settings switch off.
        assertTrue(ScreenCapture.isBlockedNow())
        // Exactly what the Android 14 and 15 callbacks pass.
        CaptureWatch.onScreenshot(ScreenCapture.isBlockedNow(), CaptureSupport.ScreenshotsAndRecordings)
        CaptureWatch.onRecording(visible = true, secure = ScreenCapture.isBlockedNow())
        val viewer = ScreenCapture.protect()
        CaptureWatch.onScreenshot(ScreenCapture.isBlockedNow(), CaptureSupport.ScreenshotsAndRecordings)
        viewer.close()
        CaptureWatch.onRecording(visible = false, secure = ScreenCapture.isBlockedNow())
        listening.close()
        assertEquals(emptyList<ScreenCaptureKind>(), seen)
    }

    @Test
    fun `a capture noticed while the banner is away waits for it, and only the newest is kept`() {
        // ADR-097 amendment L3: in picture in picture the banner is not composed; the capture must still reach it.
        CaptureWatch.undisplayed.value?.let(CaptureWatch::displayed)
        assertNull(CaptureWatch.undisplayed.value)
        CaptureWatch.onScreenshot(secure = true, on = CaptureSupport.Screenshots)
        assertNull("a secure screen notices nothing", CaptureWatch.undisplayed.value)

        CaptureWatch.onScreenshot(secure = false, on = CaptureSupport.Screenshots)
        val first = requireNotNull(CaptureWatch.undisplayed.value)
        assertEquals(ScreenCaptureKind.Screenshot, first.kind)
        // No collector meanwhile (the window is open): it is still there when the banner composes again.
        assertEquals(first, CaptureWatch.undisplayed.value)

        // A second capture of the same kind before the banner showed the first: the newest is kept, apart.
        CaptureWatch.onScreenshot(secure = false, on = CaptureSupport.Screenshots)
        val second = requireNotNull(CaptureWatch.undisplayed.value)
        assertNotEquals(first, second)
        // The banner reports the first one shown late: the newer one is not cleared by it.
        CaptureWatch.displayed(first)
        assertEquals(second, CaptureWatch.undisplayed.value)
        CaptureWatch.displayed(second)
        assertNull(CaptureWatch.undisplayed.value)
    }
}
