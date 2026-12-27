package nook.feature.call.byhand

import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.concurrent.Executors

/**
 * Nook's own QR scanner for codes by hand (ADR-116): CameraX preview and analysis inside Nook, never the system
 * camera app (CLAUDE.md rule 10), and nothing is written anywhere. Frames are read from the luminance plane in memory
 * into one reused buffer, decoded with ZXing on one background thread, and dropped. Bounded: the analysis keeps only
 * the latest frame (a slow decode skips frames, it never queues them), at about 1280 by 720, and a frame larger than
 * [MAX_FRAME_BYTES] is skipped. [onText] runs on the main thread with each QR text read; repeats of the same text
 * in a row are reported once. The caller holds the camera permission. When the camera cannot start, [onFailed] runs.
 */
@Composable
internal fun CodeScanner(onText: (String) -> Unit, onFailed: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val previewView = remember { PreviewView(context) }
    val latestOnText = rememberUpdatedState(onText)
    val latestOnFailed = rememberUpdatedState(onFailed)
    DisposableEffect(owner) {
        val executor = Executors.newSingleThreadExecutor()
        val main = ContextCompat.getMainExecutor(context)
        val future = ProcessCameraProvider.getInstance(context)
        var provider: ProcessCameraProvider? = null
        var disposed = false
        future.addListener(
            {
                // Deliberately broad: whatever keeps the camera from starting ends in the same calm message.
                try {
                    if (disposed) return@addListener
                    val bound = future.get()
                    provider = bound
                    bound.unbindAll()
                    val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .setResolutionSelector(
                            ResolutionSelector.Builder().setResolutionStrategy(
                                ResolutionStrategy(
                                    Size(TARGET_WIDTH, TARGET_HEIGHT),
                                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                                ),
                            ).build(),
                        )
                        .build()
                    analysis.setAnalyzer(executor, QrAnalyzer { text -> main.execute { latestOnText.value(text) } })
                    bound.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                } catch (_: Exception) {
                    latestOnFailed.value()
                }
            },
            main,
        )
        onDispose {
            disposed = true
            provider?.unbindAll()
            executor.shutdown()
        }
    }
    Box(modifier.background(Color.Black)) {
        AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
    }
}

/**
 * Decodes QR codes from the luminance plane of each frame. One instance per scanner, used on its one analysis
 * thread. O(pixels) per frame; one buffer of at most [MAX_FRAME_BYTES] is reused.
 */
private class QrAnalyzer(private val onText: (String) -> Unit) : ImageAnalysis.Analyzer {
    private val reader = QRCodeReader()
    private val hints = mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE))
    private var buffer = ByteArray(0)
    private var last: String? = null

    override fun analyze(image: ImageProxy) {
        image.use { frame ->
            val plane = frame.planes.firstOrNull() ?: return
            val width = frame.width
            val height = frame.height
            val stride = plane.rowStride
            val needed = stride.toLong() * height
            if (width <= 0 || height <= 0) return
            if (stride < width || needed > MAX_FRAME_BYTES) return
            if (buffer.size != needed.toInt()) buffer = ByteArray(needed.toInt())
            val data = plane.buffer
            data.rewind()
            data.get(buffer, 0, minOf(data.remaining(), buffer.size))
            val source = PlanarYUVLuminanceSource(buffer, stride, height, 0, 0, width, height, false)
            val text = try {
                reader.decode(BinaryBitmap(HybridBinarizer(source)), hints).text
            } catch (_: ReaderException) {
                null
            } finally {
                reader.reset()
            }
            if (text != null && text != last) {
                last = text
                onText(text)
            }
        }
    }
}

private const val TARGET_WIDTH = 1280
private const val TARGET_HEIGHT = 720

/** About 3 MP of luminance: a bound on the reused buffer, far above the 1280 by 720 asked for. */
private const val MAX_FRAME_BYTES = 4L * 1024 * 1024
