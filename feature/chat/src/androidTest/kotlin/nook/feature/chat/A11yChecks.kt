package nook.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import nook.core.designsystem.theme.NookTheme
import org.junit.Assert.assertTrue

/**
 * The accessibility checks of ADR-122 for a rendered screen (WCAG 2.1 success criteria 4.1.2 name, 2.5.5 target size
 * as UX_SPEC.md section 5 sets it at 48 dp, and 1.4.4 resize text to 200 percent). The same checks as the app's
 * androidTest `A11yChecks`: instrumented test sources cannot be shared between modules without a fixtures module.
 */
internal object A11yChecks {
    private const val MIN_TARGET_DP = 48
    private const val ROUNDING_PX = 0.5f

    /** Sets [content] in the Nook theme at [fontScale] (1 normally, 2 for the 200 percent check). */
    fun ComposeContentTestRule.setNookContent(fontScale: Float = 1f, content: @Composable () -> Unit) {
        setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                NookTheme(content = content)
            }
        }
    }

    /** Every control (anything with a click action) has a name TalkBack can read and a target of at least 48 dp. */
    fun ComposeContentTestRule.assertControlsLabelledAndLarge(expectAtLeast: Int = 1) {
        val controls = onAllNodes(hasClickAction()).fetchSemanticsNodes()
        assertTrue("expected at least $expectAtLeast controls, found ${controls.size}", controls.size >= expectAtLeast)
        val minimum = with(density) { MIN_TARGET_DP.dp.toPx() } - ROUNDING_PX
        controls.forEach { node ->
            assertTrue("a control has no label: ${node.config}", name(node).isNotBlank())
            val touch = node.touchBoundsInRoot
            assertTrue(
                "'${name(node)}' is ${touch.width} x ${touch.height} px, under 48 dp ($minimum px)",
                touch.width >= minimum && touch.height >= minimum,
            )
        }
    }

    /** No text that may wrap is cut off vertically (text that ends in an ellipsis on purpose is not counted). */
    fun ComposeContentTestRule.assertNoClippedText() {
        val matcher = SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult)
        val texts = onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes()
        runOnIdle {
            texts.forEach { node ->
                val results = mutableListOf<TextLayoutResult>()
                node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
                results.filter { it.layoutInput.maxLines == Int.MAX_VALUE }.forEach { layout ->
                    assertTrue("text '${layout.layoutInput.text}' is clipped", !layout.didOverflowHeight)
                }
            }
        }
    }

    private fun name(node: SemanticsNode): String {
        val description = node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().joinToString(" ")
        val text = node.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString(" ") { it.text }
        return "$description $text".trim()
    }
}
