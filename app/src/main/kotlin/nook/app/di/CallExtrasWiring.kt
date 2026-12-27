package nook.app.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import nook.core.common.result.Outcome
import nook.core.media.MediaImporter
import nook.core.storage.db.ChatSettingKeys
import nook.feature.call.extras.SnapshotOutbox
import nook.feature.chat.AttachmentDraft
import nook.feature.chat.ChatEngine
import nook.feature.chat.ChatStore
import nook.feature.chat.StoredAttachment

/**
 * ADR-119: a consented snapshot leaves through the chat's own attachment path, exactly as a photo taken with Nook's
 * camera does: re-encoded with its metadata stripped into the vault only (MediaImporter.fromCameraJpeg), then offered
 * to the partner capture-protected under the chat ratchet. Wired here because feature:call never imports feature:chat.
 */
@Module
@InstallIn(SingletonComponent::class)
object CallExtrasWiring {
    @Provides
    fun snapshotOutbox(engine: ChatEngine, importer: MediaImporter, store: ChatStore): SnapshotOutbox =
        ChatSnapshotOutbox(engine, importer, store)
}

/** O(size of the still) per send; nothing is written outside the vault, and the still's bytes are zeroed. */
private class ChatSnapshotOutbox(
    private val engine: ChatEngine,
    private val importer: MediaImporter,
    private val store: ChatStore,
) : SnapshotOutbox {
    override suspend fun introSeen(): Boolean =
        (store.transaction { it.setting(ChatSettingKeys.MEDIA_INTRO_SEEN) == ON } as? Outcome.Success)?.value == true

    override suspend fun markIntroSeen() {
        store.transaction { it.putSetting(ChatSettingKeys.MEDIA_INTRO_SEEN, ON) }
    }

    override suspend fun send(jpeg: ByteArray, rotationDegrees: Int): Outcome<Unit> {
        val imported = try {
            importer.fromCameraJpeg(jpeg, rotationDegrees)
        } finally {
            jpeg.fill(0)
        }
        val item = when (imported) {
            is Outcome.Failure -> return imported
            is Outcome.Success -> imported.value
        }
        val draft = AttachmentDraft(
            attachmentId = item.attachmentId,
            kind = item.kind,
            file = with(item.file) { StoredAttachment(fileName, byteSize, contentHash, wrappedFileKey) },
            mediaType = item.mediaType,
            width = item.width,
            height = item.height,
            durationMillis = item.durationMillis,
            thumbnail = item.thumbnail,
            caption = "",
            name = item.displayName,
            // Always protected (FR-MEDIA-19): the partner's phone shows it only under the secure flag.
            captureProtected = true,
            viewOnce = false,
            replyTo = null,
        )
        return when (val sent = engine.sendAttachment(draft)) {
            is Outcome.Failure -> {
                // Refused: the vault file is shredded, nothing waits that was not offered.
                importer.discard(item)
                sent
            }
            is Outcome.Success -> Outcome.Unit
        }
    }

    private companion object {
        const val ON = "1"
    }
}
