package nook.feature.call.byhand

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.WriterException
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlinx.coroutines.delay
import nook.core.designsystem.theme.Nook

/** A QR code as a square grid of modules, row-major; true is a dark module. */
internal class CodeModules(val size: Int, private val dark: BooleanArray) {
    operator fun get(x: Int, y: Int): Boolean = dark[y * size + x]
}

/**
 * QR encoding for codes by hand (ADR-116), with ZXing core as pairing uses it (ADR-046): text in, modules out, nothing
 * written anywhere. A code's text is upper-case base32 with its prefix, all QR alphanumeric mode, at medium error
 * correction so a photo of a screen survives. O(n) in the module count; null when the text does not fit a QR code.
 */
internal object CodeQr {
    fun encode(text: String): CodeModules? {
        val matrix = try {
            QRCodeWriter().encode(
                text,
                BarcodeFormat.QR_CODE,
                0,
                0,
                mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 0),
            )
        } catch (_: WriterException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        val size = matrix.width
        return CodeModules(size, BooleanArray(size * size) { index -> matrix[index % size, index / size] })
    }

    /**
     * How long each part shows: under three changes a second, below the general flash threshold (WCAG 2.3.1), and
     * slower with reduced motion.
     */
    fun partMillis(reduceMotion: Boolean): Long = if (reduceMotion) SLOW_PART_MILLIS else PART_MILLIS

    private const val PART_MILLIS = 400L
    private const val SLOW_PART_MILLIS = 1_000L
}

/**
 * A code as QR: one image, or its parts in turn (ADR-116), so a scanner collects them in any order. A tap pauses or
 * resumes the turning (TalkBack: the part number is the state). Dark modules on a white plate in every theme, as for
 * pairing: readers expect dark on light. Each part's grid is computed once.
 */
@Composable
internal fun CyclingCodeQr(
    parts: List<String>,
    description: String,
    pausedLabel: String,
    modifier: Modifier = Modifier,
) {
    var index by remember(parts) { mutableIntStateOf(0) }
    var paused by remember(parts) { mutableStateOf(false) }
    val period = CodeQr.partMillis(Nook.motion.reduceMotion)
    LaunchedEffect(parts, paused, period) {
        while (!paused && parts.size > 1) {
            delay(period)
            index = (index + 1) % parts.size
        }
    }
    val text = parts.getOrNull(index) ?: return
    val modules = remember(text) { CodeQr.encode(text) } ?: return
    val state = if (parts.size > 1) "${index + 1} / ${parts.size}" + if (paused) " · $pausedLabel" else "" else ""
    Box(
        modifier = modifier
            .widthIn(max = MAX_SIZE)
            .aspectRatio(1f)
            .background(Color.White, Nook.shapes.card)
            .clickable(role = Role.Button, enabled = parts.size > 1) { paused = !paused }
            .padding(QUIET_ZONE)
            .semantics {
                contentDescription = description
                if (state.isNotEmpty()) stateDescription = state
            },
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

private val MAX_SIZE = 320.dp

/** Four modules is the standard quiet zone; 16 dp covers it at these sizes. */
private val QUIET_ZONE = 16.dp
