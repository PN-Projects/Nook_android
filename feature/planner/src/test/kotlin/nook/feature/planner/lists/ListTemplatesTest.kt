package nook.feature.planner.lists

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The bundled templates (ADR-094 item 6), read from the resource file itself: every template has its strings, at most
 * [ListStore.MAX_TEMPLATE_ITEMS] items (one change), and names and items that [ListText] accepts as they are.
 */
class ListTemplatesTest {
    private val document = DocumentBuilderFactory.newInstance().apply {
        // Local file, but parse it as untrusted input anyway: no external entities or DTDs.
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    }.newDocumentBuilder().parse(File("src/main/res/values/lists_strings.xml"))

    private fun named(tag: String): Map<String, Element> {
        val nodes = document.getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }.associateBy { it.getAttribute("name") }
    }

    @Test
    fun `every template is bundled, small enough for one change, and valid text`() {
        val strings = named("string")
        val arrays = named("string-array")
        val templates = arrays.keys.filter { it.startsWith("lists_template_") && it.endsWith("_items") }
        assertEquals(ListTemplate.entries.size, templates.size)
        for (array in templates) {
            val stem = array.removeSuffix("_items")
            val title = checkNotNull(strings[stem]) { "title of $stem" }.textContent
            assertTrue("hint of $stem", strings.containsKey(stem + "_hint"))
            assertNull(stem, ListText.nameProblem(title))
            val items = arrays.getValue(array).getElementsByTagName("item")
            val texts = (0 until items.length).map { items.item(it).textContent }
            assertTrue("$stem has items", texts.isNotEmpty())
            assertTrue("$stem fits one change", texts.size <= ListStore.MAX_TEMPLATE_ITEMS)
            texts.forEach { assertNull("$stem: $it", ListText.itemProblem(it)) }
            assertEquals("$stem has no repeats", texts.size, texts.toSet().size)
        }
    }
}
