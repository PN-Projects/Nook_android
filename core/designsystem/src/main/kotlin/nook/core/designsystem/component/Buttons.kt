package nook.core.designsystem.component

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import nook.core.designsystem.theme.Nook

/**
 * The three button styles of the pairing and settings screens. Every text and container pair is one the contrast
 * test guarantees at AA for body text (textPrimary against background and surfaceRaised); the danger style carries
 * its color in the outline (status colors are guaranteed at 3:1, the WCAG 1.4.11 minimum for component boundaries)
 * and keeps its label in textPrimary. Every button is at least the 48 dp touch target.
 */
@Composable
fun NookPrimaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = Nook.shapes.pill,
        colors = ButtonDefaults.buttonColors(
            containerColor = Nook.colors.textPrimary,
            contentColor = Nook.colors.background,
            disabledContainerColor = Nook.colors.surfaceRaised,
            disabledContentColor = Nook.colors.textSecondary,
        ),
        modifier = modifier.sizeIn(minHeight = Nook.spacing.minTouchTarget, minWidth = MIN_WIDTH),
    ) { Label(text) }
}

@Composable
fun NookQuietButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = Nook.shapes.pill,
        colors = ButtonDefaults.buttonColors(
            containerColor = Nook.colors.surfaceRaised,
            contentColor = Nook.colors.textPrimary,
            disabledContainerColor = Nook.colors.surface,
            disabledContentColor = Nook.colors.textSecondary,
        ),
        modifier = modifier.sizeIn(minHeight = Nook.spacing.minTouchTarget, minWidth = MIN_WIDTH),
    ) { Label(text) }
}

@Composable
fun NookDangerButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        shape = Nook.shapes.pill,
        border = BorderStroke(DANGER_OUTLINE, if (enabled) Nook.colors.danger else Nook.colors.hairline),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = Nook.colors.surfaceRaised,
            contentColor = Nook.colors.textPrimary,
            disabledContainerColor = Nook.colors.surface,
            disabledContentColor = Nook.colors.textSecondary,
        ),
        modifier = modifier.sizeIn(minHeight = Nook.spacing.minTouchTarget, minWidth = MIN_WIDTH),
    ) { Label(text) }
}

/**
 * A quiet button sized to its label, for rows that also hold a text field (the composer, the sticker tray): the
 * 160 dp minimum of the other styles would squeeze the field. Still at least the 48 dp touch target both ways.
 */
@Composable
fun NookCompactButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = Nook.shapes.pill,
        contentPadding = PaddingValues(horizontal = Nook.spacing.sm),
        colors = ButtonDefaults.buttonColors(
            containerColor = Nook.colors.surfaceRaised,
            contentColor = Nook.colors.textPrimary,
            disabledContainerColor = Nook.colors.surface,
            disabledContentColor = Nook.colors.textSecondary,
        ),
        modifier = modifier.sizeIn(minHeight = Nook.spacing.minTouchTarget, minWidth = Nook.spacing.minTouchTarget),
    ) { Label(text) }
}

@Composable
private fun Label(text: String) {
    Text(text = text, style = Nook.type.label)
}

private val MIN_WIDTH = 160.dp
private val DANGER_OUTLINE = 2.dp
