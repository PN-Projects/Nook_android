package nook.feature.location

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/**
 * Location's line icon, drawn in Nook's own icon style (24 dp grid, 1.75 dp stroke, rounded caps and joins; license
 * entry "nook-icons"): a pin. Built once, on first use; tint comes from the caller.
 */
object LocationIcons {
    val Pin: ImageVector by lazy {
        ImageVector.Builder(name = "Pin", defaultWidth = SIZE.dp, defaultHeight = SIZE.dp, SIZE, SIZE)
            .addPath(
                pathData = addPathNodes(
                    "M12 21s-6.5-5.6-6.5-11a6.5 6.5 0 1 1 13 0c0 5.4-6.5 11-6.5 11z " +
                        "M12 7.5a2.5 2.5 0 1 1 0 5a2.5 2.5 0 1 1 0-5",
                ),
                stroke = SolidColor(Color.Black),
                strokeLineWidth = STROKE,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ).build()
    }

    private const val SIZE = 24f
    private const val STROKE = 1.75f
}
