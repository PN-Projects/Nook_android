package nook.feature.intimacy.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nook.core.common.error.ErrorCode
import nook.core.common.platform.DispatcherProvider
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.chat.MessageId
import nook.feature.intimacy.CardView
import nook.feature.intimacy.GalleryView
import nook.feature.intimacy.IntimacySpace
import nook.feature.intimacy.SpaceState
import nook.feature.intimacy.call.CallChoice
import nook.feature.intimacy.cards.DeckImport
import nook.feature.intimacy.cards.DeckImportResult
import nook.feature.intimacy.gallery.HideStyle
import nook.feature.intimacy.gallery.PhotoPrep
import nook.feature.intimacy.gallery.Region
import nook.feature.intimacy.wire.ActivityKind
import nook.feature.intimacy.wire.HeatLevel
import java.io.IOException
import java.io.InputStream
import javax.inject.Inject

/**
 * Runs one action at a time for a page ([busy]) and keeps a failure as a code for calm copy, never as text from the
 * error (ADR-109 item 9's rule, shared by the part 2 pages).
 */
internal class PageActions(private val scope: CoroutineScope) {
    private val busyState = MutableStateFlow(false)
    private val problemState = MutableStateFlow<ErrorCode?>(null)
    val busy: StateFlow<Boolean> = busyState.asStateFlow()
    val problem: StateFlow<ErrorCode?> = problemState.asStateFlow()

    fun launch(action: suspend () -> Outcome<Unit>, onDone: () -> Unit = {}) {
        scope.launch {
            busyState.value = true
            try {
                when (val outcome = action()) {
                    is Outcome.Success -> {
                        problemState.value = null
                        onDone()
                    }
                    is Outcome.Failure -> problemState.value = outcome.error.code
                }
            } finally {
                busyState.value = false
            }
        }
    }

    fun dismiss() {
        problemState.value = null
    }
}

/**
 * Intimacy Call Mode's page and consent bar (ADR-121 item 1). Consent writes (Join, Pause, Resume, Stop) are the
 * person's own stance and never wait behind another action ([nook.feature.intimacy.SpaceCore.writeStance]).
 */
@HiltViewModel
class JustUsCallViewModel @Inject constructor(private val space: IntimacySpace) : ViewModel() {
    private val actions = PageActions(viewModelScope)
    val state: StateFlow<SpaceState> = space.state
    val choice: StateFlow<CallChoice> get() = space.call.choice
    val inCall: StateFlow<Boolean> get() = space.call.inCall
    val busy: StateFlow<Boolean> = actions.busy
    val problem: StateFlow<ErrorCode?> = actions.problem

    fun choose(choice: CallChoice) = space.call.choose(choice)

    /** Asks the partner for an Intimacy call; nothing starts until they join. */
    internal fun propose(level: HeatLevel) = actions.launch({ space.activities.propose(level, ActivityKind.Call) })

    fun consent(action: Consent) = actions.launch({
        when (action) {
            Consent.Join -> space.activities.join()
            Consent.Decline -> space.activities.decline()
            Consent.Pause -> space.activities.pause()
            Consent.Resume -> space.activities.resume()
            Consent.Stop -> space.activities.stop()
        }
    })

    /** "End and lock" (INTIMACY_MODE.md section 3.6): hangs up and locks the section in one gesture. */
    fun endAndLock() {
        space.call.end()
        space.lockNow()
    }
}

/** The couple's own cards and deck import (ADR-121 item 3). */
@HiltViewModel
class JustUsCardsViewModel @Inject constructor(
    private val space: IntimacySpace,
    @ApplicationContext private val context: Context,
    dispatchers: DispatcherProvider,
) : ViewModel() {
    private val io: CoroutineDispatcher = dispatchers.io
    private val actions = PageActions(viewModelScope)
    private val importState = MutableStateFlow<DeckImportResult.Invalid?>(null)
    internal val cards: StateFlow<List<CardView>> get() = space.cardsView
    val busy: StateFlow<Boolean> = actions.busy
    val problem: StateFlow<ErrorCode?> = actions.problem

    /** Why the last deck file was refused, with its line; null after a success or a dismissal. */
    internal val importProblem: StateFlow<DeckImportResult.Invalid?> = importState.asStateFlow()

    internal fun add(level: HeatLevel, text: String, onDone: () -> Unit) =
        actions.launch({ space.cards.add(level, text) }, onDone)

    fun remove(id: MessageId) = actions.launch({ space.cards.remove(id) })

    /** Proposes a session of our own cards at [level]. */
    internal fun propose(level: HeatLevel) = actions.launch({ space.activities.propose(level, ActivityKind.OurCards) })

    /** Reads the picked deck file (bounded, in memory, never copied), checks it whole, then writes its cards. */
    fun import(uri: Uri) = actions.launch({
        importState.value = null
        val bytes = withContext(io) { readBounded(uri) } ?: return@launch failure(ErrorCode.STORAGE_IO)
        val parsed = DeckImport.parse(bytes)
        bytes.fill(0)
        when (parsed) {
            is DeckImportResult.Invalid -> Outcome.Unit.also { importState.value = parsed }
            is DeckImportResult.Valid -> space.cards.addAll(parsed.cards)
        }
    })

    fun dismissImport() {
        importState.value = null
        actions.dismiss()
    }

    /** At most [DeckImport.MAX_BYTES] + 1 bytes, so a larger file is refused as too large without reading it all. */
    private fun readBounded(uri: Uri): ByteArray? = try {
        context.contentResolver.openInputStream(uri)?.use { input -> readUpTo(input, DeckImport.MAX_BYTES + 1) }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    private fun readUpTo(input: InputStream, limit: Int): ByteArray {
        val buffer = ByteArray(limit)
        var filled = 0
        while (filled < limit) {
            val read = input.read(buffer, filled, limit - filled)
            if (read < 0) break
            filled += read
        }
        return buffer.copyOf(filled).also { buffer.fill(0) }
    }
}

/** The photo being edited before it is kept or sent: the working copy and the untouched one for "Start over". */
internal class PhotoEdit(val working: Bitmap, val original: Bitmap, val version: Int) {
    override fun toString(): String = "PhotoEdit(redacted)"
}

/**
 * The Just us gallery (ADR-121 item 2): picking or taking a photo, the identity-protection editor, keeping or sending,
 * the partner's photos to accept or decline, the hold-to-view viewer and crypto-shred delete. Every decoded photo lives
 * in memory only and is dropped the moment the section is not open or the viewer is let go. A Bitmap cannot be zeroed
 * while the screen may still draw it, so its pixels are left to the platform's collector once nothing refers to them
 * (never written anywhere); one decoded too late to be shown is recycled at once.
 *
 * Every decode carries a generation ([viewGeneration], [editGeneration]): letting go of the viewer, opening another
 * photo, discarding, or the section closing moves it on, and a decode that finishes for an older generation, or after
 * the section closed, is dropped instead of shown (nothing decoded outlives the open section).
 */
@HiltViewModel
class JustUsGalleryViewModel @Inject constructor(
    private val space: IntimacySpace,
    @ApplicationContext private val context: Context,
    dispatchers: DispatcherProvider,
) : ViewModel() {
    private val work: CoroutineDispatcher = dispatchers.default
    private val actions = PageActions(viewModelScope)
    private val editState = MutableStateFlow<PhotoEdit?>(null)
    private val viewState = MutableStateFlow<ImageBitmap?>(null)
    private val originalState = MutableStateFlow<Uri?>(null)

    /** Main thread only (the view model's scope): moved on by every open, close and lock. */
    private var viewGeneration = 0L
    private var editGeneration = 0L

    /** The picker address the photo being edited came from; null for one taken with the in-app camera. */
    private var editingFrom: Uri? = null

    internal val gallery: StateFlow<GalleryView> get() = space.galleryView
    internal val editing: StateFlow<PhotoEdit?> = editState.asStateFlow()

    /** The photo open in the viewer, decoded in memory only while it is held. */
    val shown: StateFlow<ImageBitmap?> = viewState.asStateFlow()

    /** A picked photo was kept or sent: offer to delete its original from the phone's gallery (FR-MEDIA-9). */
    val original: StateFlow<Uri?> = originalState.asStateFlow()
    val busy: StateFlow<Boolean> = actions.busy
    val problem: StateFlow<ErrorCode?> = actions.problem

    init {
        // Locked means unreadable: nothing decoded outlives the open section.
        viewModelScope.launch { space.state.filter { it !is SpaceState.Open }.collect { dropAll() } }
    }

    /** The page came on screen: the partner's photos are looked at again (the pause may have been lifted). */
    fun refresh() = space.gallery.refresh()

    fun pick(uri: Uri) {
        val generation = ++editGeneration
        actions.launch({
            val bitmap = withContext(work) { PhotoPrep.fromUri(context.contentResolver, uri) }
            startEdit(bitmap, generation, from = uri)
        })
    }

    fun captured(jpeg: ByteArray, rotationDegrees: Int) {
        val generation = ++editGeneration
        actions.launch({
            val bitmap = withContext(work) { PhotoPrep.fromJpeg(jpeg, rotationDegrees) }
            jpeg.fill(0)
            startEdit(bitmap, generation, from = null)
        })
    }

    /** Hides every face Android's on-device detector finds, with the heavy blur. */
    fun hideFaces(onNone: () -> Unit) = actions.launch({
        val edit = editState.value ?: return@launch failure(ErrorCode.PEER_ILLEGAL_TRANSITION)
        val found = withContext(work) {
            PhotoPrep.findFaces(edit.working).onEach { PhotoPrep.hide(edit.working, it, HideStyle.Blur, 0) }
        }
        if (found.isEmpty()) onNone() else bump()
        Outcome.Unit
    })

    /** One touch of the brush at ([x], [y]) in the photo's pixels. O(radius²). */
    internal fun brush(x: Float, y: Float, radius: Float, style: HideStyle, coverColor: Int) {
        val edit = editState.value ?: return
        PhotoPrep.hide(edit.working, Region.around(x, y, radius), style, coverColor)
        bump()
    }

    fun startOver() {
        val edit = editState.value ?: return
        val copy = edit.original.copy(Bitmap.Config.ARGB_8888, true) ?: return
        editState.value = PhotoEdit(copy, edit.original, edit.version + 1)
    }

    fun discard() = dropEdit()

    /** Keeps the edited photo here only, or ([send]) sends it into the partner's gallery too. */
    fun save(send: Boolean) = actions.launch({
        val edit = editState.value ?: return@launch failure(ErrorCode.PEER_ILLEGAL_TRANSITION)
        val from = editingFrom
        val jpeg = withContext(work) { PhotoPrep.encode(edit.working) }
            ?: return@launch failure(ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED)
        val saved = try {
            if (send) space.gallery.send(jpeg) else space.gallery.keep(jpeg)
        } finally {
            jpeg.fill(0)
        }
        if (saved is Outcome.Success) {
            dropEdit()
            // FR-MEDIA-9: the original is still in the phone's gallery (and maybe a cloud backup).
            if (from != null) originalState.value = from
        }
        saved
    })

    /** The delete-original offer was answered or dismissed. */
    fun dismissOriginal() {
        originalState.value = null
    }

    /** Accepts the partner's photo [id] into this phone's gallery (FR-MEDIA-6). */
    fun accept(id: ByteArray) = actions.launch({ space.gallery.accept(id) })

    /** Declines the partner's photo [id]: it is removed unopened. */
    fun decline(id: ByteArray) = actions.launch({ space.gallery.decline(id) })

    /** Opens photo [id] for the hold-to-view viewer; a decode that ends after the viewer closed is dropped. */
    fun open(id: ByteArray) {
        val generation = ++viewGeneration
        viewState.value = null
        actions.launch({
            when (val read = space.gallery.read(id)) {
                is Outcome.Failure -> read
                is Outcome.Success -> {
                    val bytes = read.value
                    val decoded = try {
                        if (current(generation, viewGeneration)) withContext(work) { decodeBounded(bytes) } else null
                    } finally {
                        bytes.fill(0)
                    }
                    show(decoded, generation)
                }
            }
        })
    }

    /** Letting go closes the viewer: the decoded photo leaves memory, and a decode still running is dropped. */
    fun closeViewer() {
        viewGeneration++
        viewState.value = null
    }

    fun delete(id: ByteArray) = actions.launch({ space.gallery.delete(id) })

    fun dismissProblem() = actions.dismiss()

    override fun onCleared() = dropAll()

    private fun show(decoded: Decoded?, generation: Long): Outcome<Unit> {
        decoded ?: return Outcome.Unit
        val bitmap = decoded.bitmap ?: return failure(decoded.code)
        // Too late (let go, another photo opened, or the section closed): never shown, freed now.
        if (!current(generation, viewGeneration)) return Outcome.Unit.also { bitmap.recycle() }
        viewState.value = bitmap.asImageBitmap()
        return Outcome.Unit
    }

    private fun startEdit(bitmap: Bitmap?, generation: Long, from: Uri?): Outcome<Unit> {
        if (bitmap == null) return failure(ErrorCode.MEDIA_UNSUPPORTED_FORMAT)
        // Too late (discarded, another photo chosen, or the section closed): never shown, freed now.
        if (!current(generation, editGeneration)) return Outcome.Unit.also { bitmap.recycle() }
        val original = bitmap.copy(Bitmap.Config.ARGB_8888, false)
        if (original == null) {
            bitmap.recycle()
            return failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
        }
        editState.value = PhotoEdit(bitmap, original, 0)
        editingFrom = from
        return Outcome.Unit
    }

    /** Still the latest request of its kind, and the section still open. */
    private fun current(generation: Long, latest: Long): Boolean =
        generation == latest && space.state.value is SpaceState.Open

    private fun bump() {
        val edit = editState.value ?: return
        editState.value = PhotoEdit(edit.working, edit.original, edit.version + 1)
    }

    private fun dropEdit() {
        editGeneration++
        editState.value = null
        editingFrom = null
    }

    private fun dropAll() {
        dropEdit()
        closeViewer()
        originalState.value = null
    }

    /** A decoded photo, or why not. */
    private class Decoded(val bitmap: Bitmap?, val code: ErrorCode)

    /**
     * Decodes a stored photo only after a bounds pass: a side above [PhotoPrep.MAX_SIDE] (possible only for a photo
     * stored before receipt-time checks existed) is refused before any pixel memory is allocated.
     */
    private fun decodeBounded(bytes: ByteArray): Decoded {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) return Decoded(null, ErrorCode.MEDIA_UNSUPPORTED_FORMAT)
        if (maxOf(width, height) > PhotoPrep.MAX_SIDE) return Decoded(null, ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED)
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        return Decoded(bitmap, ErrorCode.MEDIA_UNSUPPORTED_FORMAT)
    }
}
