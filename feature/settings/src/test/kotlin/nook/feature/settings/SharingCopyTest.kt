package nook.feature.settings

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The sharing copy says exactly what is withdrawn (CLAUDE.md rule 20, ADR-092 Consequences): turning local time off or
 * pausing takes the shared time zone off the partner's phone, but countdowns saved with "Show my time zone" keep it
 * until they are edited, and removing the partner ends both opt-ins (ADR-092 item 10). If the behaviour changes, the
 * ADR and this copy change together.
 */
class SharingCopyTest {
    private val strings: Map<String, String> by lazy {
        val xml = File("src/main/res/values/strings.xml").readText(Charsets.UTF_8)
        STRING.findAll(xml).associate { it.groupValues[1] to it.groupValues[2] }
    }

    private fun copy(name: String): String = checkNotNull(strings[name]) { "missing string $name" }

    @Test
    fun `turning local time off says that saved countdowns keep the zone`() {
        val help = copy("settings_sharing_local_time_help")
        assertTrue(help.contains("Show my time zone") && help.contains("until you edit them"))
        assertTrue(help.contains("Removing your partner turns this off"))
    }

    @Test
    fun `pausing says that saved countdowns keep the zone and that the choices come back`() {
        val help = copy("settings_sharing_pause_help")
        assertTrue(help.contains("Show my time zone") && help.contains("until you edit them"))
        assertTrue(help.contains("start sharing again when you turn this off"))
    }

    @Test
    fun `sleep hours say that removing the partner turns them off`() {
        assertTrue(copy("settings_sharing_sleep_help").contains("Removing your partner turns this off"))
    }

    private companion object {
        val STRING = Regex("""<string name="([a-z_]+)">(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
    }
}
