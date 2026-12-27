package nook.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * ADR-112: the launcher entry is one of exactly two aliases of the main activity, the ordinary one enabled and the
 * neutral one disabled by default, both allow-listed as exported, and the neutral one uses its own icon and the
 * discreet label from gradle.properties. LauncherIcon (feature:lock) switches exactly these two names.
 */
class LauncherManifestTest {
    private val document by lazy {
        DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
    }

    private fun components(): List<Element> = listOf("activity", "activity-alias").flatMap { tag ->
        val nodes = document.getElementsByTagName(tag)
        (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun Element.attr(name: String): String = getAttributeNS(ANDROID_NS, name)

    private fun Element.isLauncher(): Boolean {
        val categories = getElementsByTagName("category")
        return (0 until categories.length).any { (categories.item(it) as Element).attr("name") == LAUNCHER }
    }

    @Test
    fun `exactly two launcher entries, both aliases of the main activity`() {
        val launchers = components().filter { it.isLauncher() }.associateBy { it.attr("name") }
        assertEquals(setOf(STANDARD, DISCREET), launchers.keys)
        launchers.values.forEach { alias ->
            assertEquals("activity-alias", alias.tagName)
            assertEquals(".MainActivity", alias.attr("targetActivity"))
            assertEquals("true", alias.attr("exported"))
            // Nothing but MAIN and LAUNCHER: no data, scheme or other action reaches the app through an alias.
            assertEquals(0, alias.getElementsByTagName("data").length)
            assertEquals(1, alias.getElementsByTagName("action").length)
        }
        assertEquals("true", launchers.getValue(STANDARD).attr("enabled"))
        assertEquals("false", launchers.getValue(DISCREET).attr("enabled"))
        assertEquals("@mipmap/ic_launcher_discreet", launchers.getValue(DISCREET).attr("icon"))
        assertEquals("@string/discreet_launcher_label", launchers.getValue(DISCREET).attr("label"))
    }

    @Test
    fun `the main activity itself is no launcher entry and is not exported`() {
        val main = components().single { it.attr("name") == ".MainActivity" }
        assertTrue(!main.isLauncher())
        // Security review (ADR-112): only the launcher aliases are reachable from other apps.
        assertEquals("false", main.attr("exported"))
    }

    @Test
    fun `both aliases are allow-listed as exported`() {
        val allowed = File("../config/manifest/exported-allowlist.txt").readLines()
            .map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }.toSet()
        listOf(STANDARD, DISCREET).forEach { name -> assertTrue(name, "nook.app$name" in allowed) }
        assertTrue("nook.app.MainActivity" !in allowed)
    }

    @Test
    fun `the discreet label names no common app`() {
        val label = File("../gradle.properties").readLines()
            .single { it.startsWith("nook.discreetLabel=") }.substringAfter('=').trim()
        assertTrue(label.isNotEmpty())
        assertTrue("'$label' imitates another app (ADR-098 item 8)", label.lowercase() !in IMITATING)
    }

    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
        const val LAUNCHER = "android.intent.category.LAUNCHER"
        const val STANDARD = ".Launcher"
        const val DISCREET = ".DiscreetLauncher"

        /** Names of apps phones ship or that are widely installed; the neutral label must not be one of them. */
        val IMITATING = setOf(
            "notes", "calculator", "clock", "calendar", "gallery", "photos", "camera", "files", "file manager",
            "settings", "messages", "phone", "contacts", "weather", "music", "keep", "memo", "compass", "recorder",
        )
    }
}
