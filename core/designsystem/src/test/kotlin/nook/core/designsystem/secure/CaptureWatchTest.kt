package nook.core.designsystem.secure

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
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
}
