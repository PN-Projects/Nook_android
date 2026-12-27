package nook.feature.watch

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/**
 * Listen and look together's line icons (ADR-118), drawn in Nook's own icon style (24 dp grid, 1.75 dp stroke, rounded
 * caps and joins; license entry "nook-icons"): a music note, next and previous track, and two overlapping photos.
 * Built once, on first use; tint comes from the caller.
 */
object TogetherIcons {
    val Music: ImageVector by lazy {
        line(
            "Music",
            "M9 17.5V6l10-2v11.5M9 17.5a2.5 2.5 0 1 1-5 0a2.5 2.5 0 1 1 5 0" +
                "M19 15.5a2.5 2.5 0 1 1-5 0a2.5 2.5 0 1 1 5 0",
        )
    }
    val Next: ImageVector by lazy { line("Next", "M6 6l8 6-8 6zM18 6v12") }
    val Previous: ImageVector by lazy { line("Previous", "M18 6l-8 6 8 6zM6 6v12") }
    val Photos: ImageVector by lazy {
        line("Photos", "M7.5 7.5V5h12v10h-2.5M4.5 9h12v10h-12zM4.5 16.5l3.5-3.5 3 3 2-2 3.5 3.5")
    }

    private fun line(name: String, path: String): ImageVector =
        ImageVector.Builder(name = name, defaultWidth = SIZE.dp, defaultHeight = SIZE.dp, SIZE, SIZE)
            .addPath(
                pathData = addPathNodes(path),
                stroke = SolidColor(Color.Black),
                strokeLineWidth = STROKE,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ).build()

    private const val SIZE = 24f
    private const val STROKE = 1.75f
}
