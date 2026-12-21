package nook.feature.pairing.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import nook.core.designsystem.theme.Nook

/**
 * Draws [text] as a QR code. Dark modules on a white plate in every theme: QR readers expect dark on light, and an
 * inverted code fails on many of them. This is the one place pure black and white are used, for scannability.
 * Drawing is O(n) in the module count; the grid is computed once per text.
 */
@Composable
fun QrImage(text: String, contentDescription: String, modifier: Modifier = Modifier) {
    val modules = remember(text) { QrCodes.encode(text) } ?: return
    Box(
        modifier = modifier
            .widthIn(max = MAX_SIZE)
            .aspectRatio(1f)
            .background(Color.White, Nook.shapes.card)
            .padding(QUIET_ZONE)
            .semantics { this.contentDescription = contentDescription },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val cell = size.minDimension / modules.size
            val square = Size(cell, cell)
            for (y in 0 until modules.size) {
                for (x in 0 until modules.size) {
                    if (modules[x, y]) drawRect(Color.Black, topLeft = Offset(x * cell, y * cell), size = square)
                }
            }
        }
    }
}

private val MAX_SIZE = 280.dp

/** Four modules is the standard quiet zone; 16 dp covers it at the sizes shown here. */
private val QUIET_ZONE = 16.dp
