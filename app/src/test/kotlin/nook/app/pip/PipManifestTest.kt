package nook.app.pip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Security review (Medium, ADR-097 item 6): an activity recreated inside a picture-in-picture window started with no
 * idea it was in one (window buttons ignored, the lock prompt in the small window, chrome drawn). Every configuration
 * change a person can make in Settings while the window floats must therefore be handled without recreating it.
 */
class PipManifestTest {
    @Test
    fun thePictureInPictureActivityHandlesEveryChangeMadeWhileItFloats() {
        val activities = activities().filter { it.attr("supportsPictureInPicture") == "true" }
        assertEquals("exactly one activity supports picture in picture", 1, activities.size)
        val handled = activities.single().attr("configChanges").orEmpty().split('|').map(String::trim).toSet()
        val missing = REQUIRED - handled
        assertTrue("configChanges must also list $missing", missing.isEmpty())
    }

    private fun activities(): List<Element> {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }
        val document = factory.newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        val nodes = document.getElementsByTagName("activity")
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun Element.attr(name: String): String? =
        getAttributeNS(ANDROID_NS, name).takeIf { hasAttributeNS(ANDROID_NS, name) }

    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"

        /** The window's own resizes, and what Settings can change meanwhile (language, text size, input, theme). */
        val REQUIRED = setOf(
            "orientation",
            "screenSize",
            "screenLayout",
            "smallestScreenSize",
            "density",
            "uiMode",
            "locale",
            "layoutDirection",
            "fontScale",
            "keyboard",
            "keyboardHidden",
            "navigation",
        )
    }
}
