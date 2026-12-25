package nook.feature.settings

import nook.core.designsystem.secure.CaptureSupport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * ADR-101: Settings says, per Android version, what Nook can notice, honestly (CLAUDE.md rule 20): below Android 14
 * that Android does not tell apps, and otherwise that the partner gets a note and that it is best effort. No copy
 * claims a capture is impossible.
 */
class CaptureCopyTest {
    private val strings: Map<String, String> by lazy {
        val xml = File("src/main/res/values/strings.xml").readText(Charsets.UTF_8)
        STRING.findAll(xml).associate { it.groupValues[1] to it.groupValues[2] }
    }

    @Test
    fun `each Android version has its own plain sentence`() {
        assertEquals(R.string.settings_privacy_capture_notice_none, captureNoticeHelp(CaptureSupport.None))
        assertEquals(
            R.string.settings_privacy_capture_notice_screenshots,
            captureNoticeHelp(CaptureSupport.Screenshots),
        )
        assertEquals(
            R.string.settings_privacy_capture_notice_all,
            captureNoticeHelp(CaptureSupport.ScreenshotsAndRecordings),
        )
        val none = strings.getValue("settings_privacy_capture_notice_none")
        assertTrue(none.contains("Android does not tell apps about screenshots on this version"))
        listOf("settings_privacy_capture_notice_screenshots", "settings_privacy_capture_notice_all").forEach {
            val text = strings.getValue(it)
            assertTrue(text.contains("partner") && text.contains("Best effort"))
        }
    }

    @Test
    fun `no capture copy claims more than it can keep`() {
        strings.filterKeys { it.startsWith("settings_privacy_capture") }.values.forEach { text ->
            val lower = text.lowercase()
            // Nor that the partner surely hears of it: a notice can be rate limited, wait for an older build, or
            // be folded into one already waiting (security review).
            listOf(
                "impossible",
                "unhackable",
                "can't be captured",
                "cannot be captured",
                "guarantee",
                "is told",
                "sees a note",
                "leaves a note",
            ).forEach {
                assertFalse("\"$it\" in: $text", lower.contains(it))
            }
        }
    }

    private companion object {
        val STRING = Regex("""<string name="([a-z_]+)">(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
    }
}
