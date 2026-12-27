package nook.core.media

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.Build
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.theme.Nook
import java.io.File

/** The camera's words, from the feature that shows it. */
class CameraTexts(
    val photo: String,
    val video: String,
    val shutter: String,
    val record: String,
    val stop: String,
    val flip: String,
    val close: String,
    val failed: String,
)

/**
 * The in-app camera (FR-MEDIA-1): the system camera app is never launched, nothing is written to shared storage or
 * the media index. A photo is handed over as JPEG bytes in memory with its rotation; a video is recorded into
 * [newVideoFile] (the private no-backup temporary directory) and handed over when it is finalized, for stripping
 * into the vault. The caller holds the camera permission (and, for sound, the microphone permission).
 */
@Composable
fun InAppCamera(
    texts: CameraTexts,
    newVideoFile: () -> File?,
    onPhoto: (jpeg: ByteArray, rotationDegrees: Int) -> Unit,
    onVideo: (File) -> Unit,
    onDiscardVideo: (File) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    /** False for photos only (the Just us gallery, ADR-121): the video switch is not offered. */
    allowVideo: Boolean = true,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val previewView = remember { PreviewView(context) }
    val imageCapture =
        remember { ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build() }
    val recorder = remember { Recorder.Builder().setQualitySelector(QualitySelector.from(Quality.HD)).build() }
    val videoCapture = remember { VideoCapture.withOutput(recorder) }
    var videoMode by remember { mutableStateOf(false) }
    var front by remember { mutableStateOf(false) }
    var recording by remember { mutableStateOf<Recording?>(null) }
    var failed by remember { mutableStateOf(false) }
    // Photo and video are bound one at a time: many phones cannot run preview, still and video use cases together.
    DisposableEffect(videoMode, front) {
        val future = ProcessCameraProvider.getInstance(context)
        var provider: ProcessCameraProvider? = null
        future.addListener(
            {
                try {
                    val bound = future.get()
                    provider = bound
                    bound.unbindAll()
                    val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                    val lens = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                    bound.bindToLifecycle(owner, lens, preview, if (videoMode) videoCapture else imageCapture)
                } catch (_: Exception) {
                    failed = true
                }
            },
            ContextCompat.getMainExecutor(context),
        )
        onDispose {
            recording?.stop()
            recording = null
            provider?.unbindAll()
        }
    }
    Box(modifier.background(Color.Black)) {
        AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(Nook.spacing.md),
            verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (failed) Text(texts.failed, style = Nook.type.body, color = Color.White)
            Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
                if (recording == null) {
                    if (allowVideo) {
                        NookQuietButton(
                            text = if (videoMode) texts.photo else texts.video,
                            onClick = { videoMode = !videoMode }
                        )
                    }
                    NookQuietButton(text = texts.flip, onClick = { front = !front })
                }
                NookQuietButton(text = texts.close, onClick = onClose)
            }
            when {
                !videoMode -> NookPrimaryButton(
                    text = texts.shutter,
                    onClick = { takePhoto(context, imageCapture, onPhoto) { failed = true } },
                )
                recording == null -> NookPrimaryButton(
                    text = texts.record,
                    onClick = {
                        val file = newVideoFile()
                        if (file == null) {
                            failed = true
                        } else {
                            recording = startRecording(context, recorder, file) { ok ->
                                recording = null
                                if (ok) {
                                    onVideo(file)
                                } else {
                                    // A failed recording is plaintext with no use: shredded at once (rule 10).
                                    onDiscardVideo(file)
                                    failed = true
                                }
                            }
                        }
                    },
                )
                else -> NookPrimaryButton(text = texts.stop, onClick = { recording?.stop() })
            }
        }
    }
}

private fun takePhoto(
    context: Context,
    capture: ImageCapture,
    onPhoto: (ByteArray, Int) -> Unit,
    onFailed: () -> Unit,
) {
    capture.takePicture(
        ContextCompat.getMainExecutor(context),
        object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                // In memory only: the JPEG goes straight to the stripper and the vault (FR-MEDIA-1).
                val bytes = image.use { proxy ->
                    val buffer = proxy.planes[0].buffer
                    ByteArray(buffer.remaining()).also(buffer::get) to proxy.imageInfo.rotationDegrees
                }
                onPhoto(bytes.first, bytes.second)
            }

            override fun onError(exception: ImageCaptureException) = onFailed()
        },
    )
}

// Sound is recorded only with the microphone permission, checked just above the call.
@SuppressLint("MissingPermission")
private fun startRecording(context: Context, recorder: Recorder, file: File, onDone: (Boolean) -> Unit): Recording {
    // Bounded (security review L): a recording stops by itself at the limits and is kept as recorded.
    val options = FileOutputOptions.Builder(file)
        .setFileSizeLimit(MAX_VIDEO_BYTES)
        .setDurationLimitMillis(MAX_VIDEO_MILLIS)
        .build()
    val pending = recorder.prepareRecording(context, options)
    val microphone = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
    if (microphone == PackageManager.PERMISSION_GRANTED) pending.withAudioEnabled()
    return pending.start(ContextCompat.getMainExecutor(context)) { event ->
        if (event is VideoRecordEvent.Finalize) onDone(!event.hasError() || event.error in LIMIT_REACHED)
    }
}

/** Below the 2 GiB a transfer may carry (PROTOCOL.md section 7), with room for the container. */
private const val MAX_VIDEO_BYTES = 1536L * 1024 * 1024
private const val MAX_VIDEO_MILLIS = 30L * 60 * 1000
private val LIMIT_REACHED = setOf(
    VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED,
    VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED,
)

/**
 * Voice notes (M6): AAC in an MP4 container, recorded into a temporary file that the importer strips into the vault
 * and shreds. One recording at a time; at most [MAX_DURATION_MILLIS].
 */
class VoiceRecorder(private val context: Context) {
    private var recorder: MediaRecorder? = null

    val isRecording: Boolean get() = recorder != null

    /** The caller holds the microphone permission. False when the recorder could not start (the file stays empty). */
    fun start(file: File): Boolean {
        cancel()
        val created = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else legacy()
        return try {
            created.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioEncodingBitRate(BIT_RATE)
                setAudioSamplingRate(SAMPLE_RATE)
                setMaxDuration(MAX_DURATION_MILLIS)
                setOutputFile(file.path)
                prepare()
                start()
            }
            recorder = created
            true
        } catch (_: Exception) {
            created.release()
            false
        }
    }

    /** True when a usable recording was written. */
    fun stop(): Boolean {
        val current = recorder ?: return false
        recorder = null
        return try {
            current.stop()
            true
        } catch (_: RuntimeException) {
            // Stopped before any sound was captured: nothing usable.
            false
        } finally {
            current.release()
        }
    }

    fun cancel() {
        recorder?.let {
            try {
                it.stop()
            } catch (_: RuntimeException) {
                // Nothing captured; released below either way.
            }
            it.release()
        }
        recorder = null
    }

    @Suppress("DEPRECATION") // The context constructor exists from API 31 only.
    private fun legacy(): MediaRecorder = MediaRecorder()

    private companion object {
        const val BIT_RATE = 64_000
        const val SAMPLE_RATE = 44_100
        const val MAX_DURATION_MILLIS = 15 * 60 * 1000
    }
}
