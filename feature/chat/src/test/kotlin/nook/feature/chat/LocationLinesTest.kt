package nook.feature.chat

import nook.core.storage.db.SystemLines
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

/** Live location lines (ADR-106, LOCATION_SHARING.md section 10): own rows only, and never a coordinate. */
class LocationLinesTest {
    private val codes = listOf(
        SystemLines.LOCATION_STARTED,
        SystemLines.LOCATION_ENDED,
        SystemLines.LOCATION_PARTNER_STARTED,
        SystemLines.LOCATION_PARTNER_ENDED,
        SystemLines.LOCATION_SENT_ONCE,
        SystemLines.LOCATION_PARTNER_ONCE,
        SystemLines.LOCATION_ASKED,
        SystemLines.LOCATION_PARTNER_ASKED,
    )

    @Test
    fun `a location line shows only as this phone's own row`() {
        codes.forEach { code ->
            assertNotNull(code, systemLineText(code, mine = true))
            assertNull("an incoming $code shows nothing", systemLineText(code, mine = false))
        }
    }

    @Test
    fun `the lines hold no number, so no coordinate, time or duration can appear`() {
        val xml = File("src/main/res/values/strings.xml").readText(Charsets.UTF_8)
        val lines = Regex("""<string name="chat_line_location_[a-z_]+">(.*?)</string>""").findAll(xml).toList()
        assertFalse(lines.isEmpty())
        lines.forEach { assertFalse(it.value, it.groupValues[1].any(Char::isDigit) || it.groupValues[1].contains("%")) }
    }
}
