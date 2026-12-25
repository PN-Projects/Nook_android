package nook.feature.chat

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.media.ImportedMedia
import nook.core.media.MediaImporter
import nook.core.media.VaultMedia
import nook.core.protocol.chat.AttachmentKind
import nook.core.storage.db.ChatSettingKeys
import nook.core.storage.partner.PartnerRecords
import java.io.File
import javax.inject.Inject

/**
 * The chat screen's attachments (M6): importing into the vault, the send preview, offers, downloads, view-once and
 * the media settings. Every message change still goes through the chat engine's single writer, and every transfer
 * through the transfer engine's.
 */
// One small action per thing the attachment screens can do; each delegates to an engine or the importer.
@Suppress("TooManyFunctions")
@HiltViewModel
class ChatMediaViewModel @Inject constructor(
    private val engine: ChatEngine,
    private val transfers: TransferEngine,
    private val importer: MediaImporter,
    /** Decrypts vault files for the viewer, in memory only (FR-MEDIA-4). */
    val media: VaultMedia,
    private val store: ChatStore,
    private val records: PartnerRecords,
) : ViewModel() {
    private val draftState = MutableStateFlow<ImportedMedia?>(null)
    private val importing = MutableStateFlow(false)
    private val mediaProblem = MutableStateFlow<ErrorCode?>(null)
    private val settingsState = MutableStateFlow(MediaSettings())
    private val partner = MutableStateFlow("")
    private val deleteOfferState = MutableStateFlow<Uri?>(null)

    /** Where the current draft came from (picker or document), to offer deleting the original after it is sent. */
    private var draftOrigin: Uri? = null

    /** An item imported into the vault and waiting for the send preview (FR-MEDIA-5, FR-MEDIA-19). */
    val draft: StateFlow<ImportedMedia?> = draftState
    val busy: StateFlow<Boolean> = importing
    val problem: StateFlow<ErrorCode?> = mediaProblem
    val mediaSettings: StateFlow<MediaSettings> = settingsState

    /** The verified partner's name, for "Encrypted for ..." on the send screen. */
    val partnerName: StateFlow<String> = partner

    /** A sent item that came from the gallery or files: offer to delete the original there (FR-MEDIA-9). */
    val deleteOffer: StateFlow<Uri?> = deleteOfferState

    init {
        reloadSettings()
    }

    /** A photo, video or document from the system picker; [asFile] sends media as a document. */
    fun import(uri: Uri, asFile: Boolean) = importWith(origin = uri) { importer.fromUri(uri, asFile) }

    /** Takes [jpeg] over: it is zeroed once the import is done with it (security review M8). */
    fun importPhoto(jpeg: ByteArray, rotationDegrees: Int) =
        importWith(origin = null, cleanup = { jpeg.fill(0) }) { importer.fromCameraJpeg(jpeg, rotationDegrees) }

    /** Takes [file] over: it is shredded whatever happens, even if this screen goes first (security review M7). */
    fun importRecording(file: File, kind: AttachmentKind) =
        importWith(origin = null, cleanup = { importer.discardRecording(file) }) { importer.fromRecording(file, kind) }

    /** A file for a recording in the private no-backup temporary directory; null while locked. */
    fun newRecording(suffix: String): File? = (importer.newRecording(suffix) as? Outcome.Success)?.value

    /** A recording that will not be offered: shredded at once. */
    fun discardRecording(file: File) {
        importer.discardRecording(file)
    }

    // ATOMIC is delicate because a cancelled job still runs its body: exactly what a cleanup that must happen needs.
    @OptIn(DelicateCoroutinesApi::class)
    private fun importWith(
        origin: Uri?,
        cleanup: () -> Unit = {},
        block: suspend () -> Outcome<ImportedMedia>,
    ) {
        // Atomic: the body starts even if the screen was already cleared, so [cleanup] always runs.
        viewModelScope.launch(start = CoroutineStart.ATOMIC) {
            try {
                importOnce(origin, block)
            } finally {
                cleanup()
            }
        }
    }

    private suspend fun importOnce(origin: Uri?, block: suspend () -> Outcome<ImportedMedia>) {
        importing.value = true
        mediaProblem.value = null
        when (val imported = block()) {
            is Outcome.Success -> {
                draftState.value?.let { importer.discard(it) }
                draftOrigin = origin
                draftState.value = imported.value
            }
            is Outcome.Failure -> mediaProblem.value = imported.error.code
        }
        importing.value = false
    }

    /**
     * A voice note recorded by holding the microphone goes as soon as the finger lifts (ADR-091), with no preview:
     * the same import, stripping and offer as any recording. Until the first-media notice was seen it opens the send
     * preview instead, so that notice still comes first (INTIMATE_MEDIA_PROTECTION.md section 6). Takes [file] over:
     * it is shredded whatever happens.
     */
    // ATOMIC: the cleanup that shreds the recording must run even if the screen was already cleared.
    @OptIn(DelicateCoroutinesApi::class)
    fun sendVoiceNote(file: File, replyTo: String?, protect: Boolean) {
        if (!settingsState.value.introSeen) {
            importRecording(file, AttachmentKind.VoiceNote)
            return
        }
        viewModelScope.launch(start = CoroutineStart.ATOMIC) {
            try {
                importing.value = true
                mediaProblem.value = null
                when (val imported = importer.fromRecording(file, AttachmentKind.VoiceNote)) {
                    is Outcome.Failure -> mediaProblem.value = imported.error.code
                    is Outcome.Success -> offer(imported.value, "", protect, viewOnce = false, replyTo, origin = null)
                }
            } finally {
                importing.value = false
                importer.discardRecording(file)
            }
        }
    }

    /** Offers the draft; a refused send shreds it (nothing waits that the person did not see go). */
    fun sendDraft(caption: String, protect: Boolean, viewOnce: Boolean, replyTo: String?) {
        val item = draftState.value ?: return
        draftState.value = null
        val origin = draftOrigin.also { draftOrigin = null }
        viewModelScope.launch { offer(item, caption, protect, viewOnce, replyTo, origin) }
    }

    // One value per choice of the send preview.
    @Suppress("LongParameterList")
    private suspend fun offer(
        item: ImportedMedia,
        caption: String,
        protect: Boolean,
        viewOnce: Boolean,
        replyTo: String?,
        origin: Uri?,
    ) {
        val once = viewOnce && item.kind in VIEW_ONCE_KINDS
        val offer = AttachmentDraft(
            attachmentId = item.attachmentId,
            kind = item.kind,
            file = with(item.file) { StoredAttachment(fileName, byteSize, contentHash, wrappedFileKey) },
            mediaType = item.mediaType,
            width = item.width,
            height = item.height,
            durationMillis = item.durationMillis,
            thumbnail = item.thumbnail,
            caption = caption.trim(),
            name = item.displayName,
            // View-once always asks for capture protection (ADR-068 decision 1).
            captureProtected = protect || once,
            viewOnce = once,
            replyTo = replyTo,
        )
        when (val sent = engine.sendAttachment(offer)) {
            is Outcome.Failure -> {
                importer.discard(item)
                mediaProblem.value = sent.error.code
            }
            is Outcome.Success -> deleteOfferState.value = origin
        }
    }

    fun discardDraft() {
        val item = draftState.value ?: return
        draftState.value = null
        draftOrigin = null
        viewModelScope.launch { importer.discard(item) }
    }

    fun dismissDeleteOffer() {
        deleteOfferState.value = null
    }

    fun markIntroSeen() = putSetting(ChatSettingKeys.MEDIA_INTRO_SEEN, true)

    fun markGalleryNoticeSeen() = putSetting(ChatSettingKeys.GALLERY_NOTICE_SEEN, true)

    fun dismissProblem() {
        mediaProblem.value = null
    }

    fun accept(id: String) {
        viewModelScope.launch { transfers.accept(id) }
    }

    fun decline(id: String) {
        viewModelScope.launch { transfers.decline(id) }
    }

    fun cancelSending(id: String) {
        viewModelScope.launch { transfers.cancel(id) }
    }

    /**
     * The live progress of message [id] as 0..1 (ADR-100), at most one value per [PROGRESS_PERIOD_MILLIS] and always
     * the latest; null while neither running transfer is its own. Cold: a bubble collects it only while it is on
     * screen. O(1) per transfer update.
     */
    fun progress(id: String): Flow<Float?> =
        combine(transfers.incoming, transfers.outgoing) { incoming, outgoing -> liveFraction(id, incoming, outgoing) }
            .distinctUntilChanged()
            .throttleLatest(PROGRESS_PERIOD_MILLIS)

    /** Consumes a partner's view-once item as it opens; true when it may be shown now (FR-MEDIA-7). */
    suspend fun openViewOnce(id: String): Boolean = engine.consumeViewOnce(id) is Outcome.Success

    /** The viewer of a consumed view-once item closed or went away: its file is crypto-shredded (FR-MEDIA-7). */
    fun shredViewOnce(id: String) {
        viewModelScope.launch { engine.shredViewOnce(id) }
    }

    fun setDisappearSeconds(seconds: Int) {
        viewModelScope.launch {
            engine.setDisappearTimer(seconds)
            reloadSettings()
        }
    }

    fun setAutoAccept(on: Boolean) = putSetting(ChatSettingKeys.AUTO_ACCEPT_MEDIA, on)

    fun setMediaPaused(on: Boolean) {
        viewModelScope.launch {
            val stored = store.transaction { it.putSetting(ChatSettingKeys.MEDIA_PAUSED, if (on) "1" else "0") }
            // The running transfer sees the change on its next chunk, not after queued input (security re-review M1).
            if (stored is Outcome.Success) transfers.mediaPaused(on)
            reloadSettings()
        }
    }

    private fun putSetting(key: String, on: Boolean) {
        viewModelScope.launch {
            store.transaction { it.putSetting(key, if (on) "1" else "0") }
            transfers.wake()
            reloadSettings()
        }
    }

    /** Re-read when the chat comes on screen: the partner may have changed the disappearing timer meanwhile. */
    fun reloadSettings() {
        viewModelScope.launch {
            val loaded = store.transaction { tx ->
                MediaSettings(
                    autoAccept = tx.setting(ChatSettingKeys.AUTO_ACCEPT_MEDIA) == "1",
                    paused = tx.setting(ChatSettingKeys.MEDIA_PAUSED) == "1",
                    disappearSeconds = tx.setting(ChatSettingKeys.DISAPPEAR_SECONDS)?.toIntOrNull() ?: 0,
                    introSeen = tx.setting(ChatSettingKeys.MEDIA_INTRO_SEEN) == "1",
                    galleryNoticeSeen = tx.setting(ChatSettingKeys.GALLERY_NOTICE_SEEN) == "1",
                )
            }
            (loaded as? Outcome.Success)?.value?.let { settingsState.value = it }
            partner.value = ((records.partner() as? Outcome.Success)?.value?.nickname).orEmpty()
        }
    }

    private companion object {
        val VIEW_ONCE_KINDS = setOf(AttachmentKind.Photo, AttachmentKind.Video)
    }
}
