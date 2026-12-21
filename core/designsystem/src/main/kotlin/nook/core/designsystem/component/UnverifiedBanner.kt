package nook.core.designsystem.component

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import nook.core.designsystem.theme.Nook

/**
 * The amber "not verified yet" banner (UX_SPEC.md 3.2: unverified state is visible everywhere). Amber appears as the
 * outline and the marker dot, both non-text elements at the guaranteed 3:1; the words stay in textPrimary on surface,
 * which meets AA. The banner never names the partner or shows any content.
 */
@Composable
fun UnverifiedBanner(
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(Nook.colors.surface, Nook.shapes.card)
            .border(BorderStroke(OUTLINE, Nook.colors.warning), Nook.shapes.card)
            .padding(Nook.spacing.md)
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(DOT).background(Nook.colors.warning, CircleShape))
            Text(
                text = title,
                style = Nook.type.label,
                color = Nook.colors.textPrimary,
                modifier = Modifier.padding(start = Nook.spacing.xs),
            )
        }
        Text(text = body, style = Nook.type.caption, color = Nook.colors.textPrimary)
        action?.invoke()
    }
}

private val OUTLINE = 1.5.dp
private val DOT = 10.dp
