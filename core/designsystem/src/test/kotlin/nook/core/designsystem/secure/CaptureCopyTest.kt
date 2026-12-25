package nook.core.designsystem.secure

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * ADR-101, rule 20: the capture banner never promises that the partner hears of a capture. A notice is best effort:
 * over the rate limit nothing is queued, a partner on an older build never receives it, and a capture while one of
 * its kind waits adds nothing.
 */
class CaptureCopyTest {
    private val strings: Map<String, String> by lazy {
        val xml = File("src/main/res/values/strings.xml").readText(Charsets.UTF_8)
        STRING.findAll(xml).associate { it.groupValues[1] to it.groupValues[2] }
    }

    @Test
    fun `the banner says best effort and promises nothing`() {
        val copy = strings.filterKeys { it.startsWith("capture_notice") }
        assertTrue(copy.containsKey("capture_notice_told") && copy.containsKey("capture_notice_local"))
        assertTrue(copy.getValue("capture_notice_told").contains("Best effort"))
        copy.values.forEach { text ->
            val lower = text.lowercase()
            listOf("is told", "sees a note", "leaves a note", "impossible", "guarantee").forEach {
                assertFalse("\"$it\" in: $text", lower.contains(it))
            }
        }
    }

    private companion object {
        val STRING = Regex("""<string name="([a-z_]+)">(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
    }
}
