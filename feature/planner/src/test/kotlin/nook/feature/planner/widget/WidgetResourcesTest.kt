package nook.feature.planner.widget

import nook.core.designsystem.color.NookThemes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.File
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * ADR-114: the widget's manifest entry, resources and colours. The receiver is not exported and listens only for the
 * AppWidget update; the layout's default words are "Nook" only (what a launcher shows before Nook draws it); the
 * picker label is neutral; and the colours are exactly the Ember Night tokens.
 */
class WidgetResourcesTest {
    @Test
    fun theReceiverIsNotExportedAndListensOnlyForTheAppWidgetUpdate() {
        val receivers = elements(parse("src/main/AndroidManifest.xml"), "receiver")
            .filter { it.attr("name") == "nook.feature.planner.widget.CountdownWidgetProvider" }
        assertEquals(1, receivers.size)
        val receiver = receivers.single()
        assertEquals("false", receiver.attr("exported"))
        assertEquals(null, receiver.attr("permission"))
        val actions = elements(receiver, "action").map { it.attr("name") }
        assertEquals(listOf("android.appwidget.action.APPWIDGET_UPDATE"), actions)
        val meta = elements(receiver, "meta-data").single()
        assertEquals("android.appwidget.provider", meta.attr("name"))
        assertEquals("@xml/countdown_widget_info", meta.attr("resource"))
    }

    @Test
    fun theDefaultLayoutSaysNookAndNothingElse() {
        val texts = elements(parse("src/main/res/layout/widget_countdown.xml"), "TextView")
            .mapNotNull { it.attr("text") }
        assertEquals(listOf("@string/widget_brand"), texts)
        val strings = parse("src/main/res/values/widget_strings.xml")
        val values = elements(strings, "string").associate { it.getAttribute("name") to it.textContent }
        assertEquals("Nook", values["widget_brand"])
        assertEquals("Countdown", values["widget_label"])
    }

    @Test
    fun bothWidgetInfosStayOnTheHomeScreenWithTheGeneratedPreview() {
        listOf("xml", "xml-v31").forEach { folder ->
            val info = parse("src/main/res/$folder/countdown_widget_info.xml").documentElement
            assertEquals("home_screen", info.attr("widgetCategory"))
            assertEquals("@drawable/widget_preview_countdown", info.attr("previewImage"))
            assertEquals("@layout/widget_countdown", info.attr("initialLayout"))
            assertTrue("no faster than 30 minutes", (info.attr("updatePeriodMillis")?.toLong() ?: 0L) >= THIRTY_MINUTES)
        }
    }

    @Test
    fun theColoursAreTheEmberNightTokens() {
        val colors = elements(parse("src/main/res/values/widget_colors.xml"), "color")
            .associate { it.getAttribute("name") to it.textContent.trim().removePrefix("#FF").uppercase() }
        val tokens = NookThemes.EmberNight
        assertEquals(hex(tokens.surface), colors["nook_widget_surface"])
        assertEquals(hex(tokens.hairline), colors["nook_widget_hairline"])
        assertEquals(hex(tokens.textPrimary), colors["nook_widget_text"])
        assertEquals(hex(tokens.textSecondary), colors["nook_widget_text_secondary"])
    }

    private fun hex(rgb: Int) = "%06X".format(rgb)

    private fun parse(path: String): Document {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }
        return factory.newDocumentBuilder().parse(File(path))
    }

    private fun elements(document: Document, tag: String): List<Element> =
        document.getElementsByTagName(tag).let { nodes -> (0 until nodes.length).map { nodes.item(it) as Element } }

    private fun elements(parent: Element, tag: String): List<Element> =
        parent.getElementsByTagName(tag).let { nodes -> (0 until nodes.length).map { nodes.item(it) as Element } }

    private fun Element.attr(name: String): String? =
        getAttributeNS(ANDROID_NS, name).takeIf { hasAttributeNS(ANDROID_NS, name) }

    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
        const val THIRTY_MINUTES = 1_800_000L
    }
}
