package nook.feature.stickers

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.createBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nook.core.common.error.ErrorCode
import nook.core.common.platform.DispatcherProvider
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.media.MediaImporter
import nook.core.media.VaultMedia
import nook.core.media.VaultRef
import nook.core.protocol.chat.AttachmentKind
import nook.core.stickers.StickerHash
import nook.core.stickers.StickerLibrary
import nook.core.stickers.StickerTags
import nook.core.stickers.convert.ConvertedSticker
import nook.core.stickers.convert.StickerConverter
import nook.core.stickers.convert.StickerInput
import nook.core.stickers.convert.Timeline
import nook.core.stickers.edit.EditHistory
import nook.core.stickers.edit.StickerEdit
import nook.core.stickers.gif.GifDecoder
import nook.core.stickers.render.StickerFonts
import nook.core.stickers.render.StickerRenderer
import nook.core.storage.db.StickerSource
import javax.inject.Inject

/** Where a new sticker starts (STICKERS.md section 1.1). */
sealed interface EditorRequest {
    /** A photo or GIF already in the vault (chat, vault, or the send preview); [sensitive] starts the flag on. */
    class FromVault(val ref: VaultRef, val gif: Boolean, val sensitive: Boolean) : EditorRequest {
        override fun toString(): String = "FromVault(gif=$gif)"
    }

    /** A file the person picks now: imported through the stripper into the vault first, discarded afterwards. */
    class FromPicker(val uri: Uri) : EditorRequest {
        override fun toString(): String = "FromPicker"
    }

    data object Words : EditorRequest

    data object Drawing : EditorRequest
}

/** The editor's phase. */
sealed interface EditorPhase {
    data object Loading : EditorPhase

    data object Editing : EditorPhase

    data object Converting : EditorPhase

    class Result(val sticker: ConvertedSticker) : EditorPhase

    /** Saved into the library: [hash] is what the person sends or files into a pack. */
    class Saved(val hash: StickerHash, val send: Boolean, val file: Boolean) : EditorPhase

    class Failed(val code: ErrorCode) : EditorPhase
}

/**
 * The sticker editor (FR-STK-1, FR-STK-3): an immutable edit with bounded undo, a live preview rendered off the main
 * thread (conflated: only the latest edit renders), and for GIFs a timeline with a size estimate. Nothing touches
 * disk until the person saves, and then only the canonical sticker, through the vault (STICKERS.md section 3).
 * Decoded pictures live in this view model only and are dropped when it clears.
 */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
@HiltViewModel
class StickerEditorViewModel @Inject constructor(
    private val library: StickerLibrary,
    private val converter: StickerConverter,
    private val vaultMedia: VaultMedia,
    private val importer: MediaImporter,
    private val dispatchers: DispatcherProvider,
    fonts: StickerFonts,
) : ViewModel() {
    private val phaseState = MutableStateFlow<EditorPhase>(EditorPhase.Loading)
    val phase: StateFlow<EditorPhase> = phaseState.asStateFlow()

    private var history = EditHistory()
    private val editState = MutableStateFlow(StickerEdit())
    val edit: StateFlow<StickerEdit> = editState.asStateFlow()
    private val undoState = MutableStateFlow(false to false)
    val canUndoRedo: StateFlow<Pair<Boolean, Boolean>> = undoState.asStateFlow()

    private val timelineState = MutableStateFlow(Timeline())
    val timeline: StateFlow<Timeline> = timelineState.asStateFlow()
    private val estimateState = MutableStateFlow<Int?>(null)
    val estimate: StateFlow<Int?> = estimateState.asStateFlow()
    private val previewState = MutableStateFlow<ImageBitmap?>(null)
    val preview: StateFlow<ImageBitmap?> = previewState.asStateFlow()

    private val sensitiveState = MutableStateFlow(false)
    val sensitive: StateFlow<Boolean> = sensitiveState.asStateFlow()
    private val gifState = MutableStateFlow<StickerInput.Gif?>(null)
    val gif: StateFlow<StickerInput.Gif?> = gifState.asStateFlow()
    var gifDurationMillis: Int = 0
        private set

    private var input: StickerInput = StickerInput.Blank
    private var still: Bitmap? = null
    private var source = StickerSource.Drawing
    private var started: EditorRequest? = null
    private val renderer = StickerRenderer(fonts::typeface)
    private var job: Job? = null

    @Volatile
    private var released = false

    /** One editing session's coroutines (a child of the model's scope), cancelled by [close]. */
    private var session = Job(viewModelScope.coroutineContext[Job])
    private val scope: CoroutineScope get() = CoroutineScope(viewModelScope.coroutineContext + session)

    /** Starts a session for [request]; the same request again (recomposition) does nothing, a new one starts over. */
    fun start(request: EditorRequest) {
        if (started === request) return
        if (started != null) close()
        started = request
        scope.launch {
            val loaded = load(request)
            phaseState.value = when (loaded) {
                is Outcome.Failure -> EditorPhase.Failed(loaded.error.code)
                is Outcome.Success -> EditorPhase.Editing
            }
            if (loaded is Outcome.Success) watch()
        }
    }

    /** A step that goes into undo history (one per finished gesture, never per pointer move). */
    fun push(next: StickerEdit) {
        history.push(next)
        publish()
    }

    /** A change shown while a gesture runs, not yet in history. */
    fun preview(live: StickerEdit) {
        editState.value = live
    }

    fun undo() {
        history.undo()
        publish()
    }

    fun redo() {
        history.redo()
        publish()
    }

    fun setTimeline(next: Timeline) {
        timelineState.value = next
    }

    fun setSensitive(on: Boolean) {
        sensitiveState.value = on
    }

    fun convert() {
        if (job?.isActive == true) return
        phaseState.value = EditorPhase.Converting
        job = scope.launch {
            val gif = gifState.value
            val made = if (gif != null) {
                converter.animated(gif.animation, history.current, timelineState.value)
            } else {
                converter.still(input, history.current)
            }
            phaseState.value = when (made) {
                is Outcome.Success -> EditorPhase.Result(made.value)
                is Outcome.Failure -> EditorPhase.Failed(made.error.code)
            }
        }
    }

    /** Back from the result (or a failed conversion) to editing; the result's bytes are wiped. */
    fun backToEditing() {
        job?.cancel()
        (phaseState.value as? EditorPhase.Result)?.sticker?.bytes?.fill(0)
        phaseState.value = EditorPhase.Editing
    }

    /** Saves the result into the library; [send] and [file] say what happens next (Send, Save to pack, both). */
    fun save(tagsText: String, send: Boolean, file: Boolean) {
        val result = phaseState.value as? EditorPhase.Result ?: return
        val tags = StickerTags.normalize(tagsText.split(',', '\uFF0C').map { it.trim() }.filter { it.isNotEmpty() })
        scope.launch {
            val saved = library.save(result.sticker.bytes, source, tags, sensitiveState.value, result.sticker.thumbnail)
            result.sticker.bytes.fill(0)
            phaseState.value = when (saved) {
                is Outcome.Success -> EditorPhase.Saved(saved.value.hash, send, file)
                is Outcome.Failure -> EditorPhase.Failed(saved.error.code)
            }
        }
    }

    private fun publish() {
        editState.value = history.current
        undoState.value = history.canUndo to history.canRedo
    }

    private suspend fun load(request: EditorRequest): Outcome<Unit> = when (request) {
        EditorRequest.Words -> Outcome.Unit.also { source = StickerSource.Text }
        EditorRequest.Drawing -> Outcome.Unit.also { source = StickerSource.Drawing }
        is EditorRequest.FromVault -> {
            sensitiveState.value = request.sensitive
            fromVault(request.ref, request.gif)
        }
        is EditorRequest.FromPicker -> when (val media = importer.fromUri(request.uri)) {
            is Outcome.Failure -> media
            is Outcome.Success -> {
                val picked = media.value
                val loaded = if (picked.kind != AttachmentKind.Photo) {
                    // Video clips become stickers in a later release (FR-STK-11, ADR-070).
                    failure(ErrorCode.MEDIA_UNSUPPORTED_FORMAT)
                } else {
                    val ref = VaultRef(picked.attachmentId, picked.file.fileName, picked.file.wrappedFileKey)
                    fromVault(ref, gif = picked.mediaType == GIF_TYPE)
                }
                // The source is in memory now: the picked file leaves the vault at once (crypto-shredded).
                importer.discard(picked)
                loaded
            }
        }
    }

    private suspend fun fromVault(ref: VaultRef, gif: Boolean): Outcome<Unit> {
        if (gif) {
            val bytes = (vaultMedia.bytes(ref, MAX_GIF_BYTES) as? Outcome.Success)?.value
            val animation = bytes?.let { withContext(dispatchers.default) { GifDecoder.probe(it) } }
            if (animation is Outcome.Success && animation.value.frameCount > 1) {
                val input = StickerInput.Gif(animation.value)
                gifState.value = input
                this.input = input
                gifDurationMillis = (0 until animation.value.frameCount).sumOf { animation.value.delayMs(it) }
                source = StickerSource.Gif
                still = withContext(dispatchers.default) { firstFrame(animation.value) }
                return Outcome.Unit
            }
        }
        return when (val image = vaultMedia.image(ref, MAX_SOURCE_SIDE)) {
            is Outcome.Failure -> image
            is Outcome.Success -> {
                still = image.value
                input = StickerInput.Still(image.value)
                source = StickerSource.Image
                Outcome.Unit
            }
        }
    }

    private fun firstFrame(gif: nook.core.stickers.gif.GifAnimation): Bitmap {
        val bitmap = createBitmap(gif.width, gif.height)
        bitmap.setPixels(gif.reader().next(), 0, gif.width, 0, 0, gif.width, gif.height)
        return bitmap
    }

    /** Re-renders the preview for every edit (latest only) and re-estimates a GIF's size when anything changes. */
    private fun watch() {
        scope.launch(dispatchers.default) {
            editState.collectLatest { edit ->
                // The lock keeps onCleared from freeing the renderer or the source mid-render.
                val shown = synchronized(renderer) {
                    if (released) {
                        null
                    } else {
                        renderer.render(
                            still,
                            edit,
                            PREVIEW_SIDE
                        ).copy(Bitmap.Config.ARGB_8888, false)
                    }
                }
                shown?.let { previewState.value = it.asImageBitmap() }
            }
        }
        val gif = gifState.value ?: return
        scope.launch {
            combine(editState, timelineState) { edit, timeline -> edit to timeline }
                .debounce(ESTIMATE_DEBOUNCE_MILLIS)
                .collectLatest { (edit, timeline) ->
                    estimateState.value = (converter.estimate(gif.animation, edit, timeline) as? Outcome.Success)?.value
                }
        }
    }

    /**
     * Ends the session when the editor leaves the screen: work stops, the result's bytes are wiped and every
     * decoded picture is let go, so nothing of a private source stays in memory between sessions.
     */
    fun close() {
        session.cancel()
        session = Job(viewModelScope.coroutineContext[Job])
        (phaseState.value as? EditorPhase.Result)?.sticker?.bytes?.fill(0)
        synchronized(renderer) {
            renderer.release()
            still = null
        }
        history = EditHistory()
        editState.value = StickerEdit()
        undoState.value = false to false
        timelineState.value = Timeline()
        estimateState.value = null
        previewState.value = null
        sensitiveState.value = false
        gifState.value = null
        input = StickerInput.Blank
        source = StickerSource.Drawing
        started = null
        phaseState.value = EditorPhase.Loading
    }

    override fun onCleared() {
        job?.cancel()
        (phaseState.value as? EditorPhase.Result)?.sticker?.bytes?.fill(0)
        synchronized(renderer) {
            released = true
            renderer.release()
            // Not recycled: a conversion still unwinding may read it; the collector frees it with this model.
            still = null
        }
    }

    private companion object {
        const val PREVIEW_SIDE = 384
        const val MAX_SOURCE_SIDE = 1_536
        const val MAX_GIF_BYTES = 20 * 1024 * 1024
        const val ESTIMATE_DEBOUNCE_MILLIS = 400L
        const val GIF_TYPE = "image/gif"
    }
}
