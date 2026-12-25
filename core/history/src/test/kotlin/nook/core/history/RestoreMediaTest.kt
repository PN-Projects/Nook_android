package nook.core.history

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.crypto.SecretBytes
import nook.core.crypto.restore.RestoreTransferKeys
import nook.core.protocol.chat.MessageId
import nook.core.protocol.history.RestoreCodec
import nook.core.protocol.history.RestoreMessage
import nook.core.protocol.history.RestoreScope
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.storage.db.AttachmentEntity
import nook.core.storage.db.AttachmentSource
import nook.core.storage.db.Direction
import nook.core.storage.db.MessageEntity
import nook.core.storage.db.MessageKind
import nook.core.storage.db.MessageState
import nook.core.storage.db.RestoreKeys
import nook.core.storage.db.StickerEntity
import nook.core.storage.db.StickerSource
import nook.core.storage.db.TransferState
import nook.core.testing.FakeClock
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Restored attachments and stickers (ADR-073): each item the source holds arrives with the key derived for it alone,
 * waits for the person's choice, and is served only while the grant lives; nothing else is described or served.
 */
@OptIn(ExperimentalCoroutinesApi::class) // advanceTimeBy, runCurrent
class RestoreMediaTest {
    private val now = FakeClock.DEFAULT_START_MILLIS
    private val ids = Ids()
    private var at = now - 1_000_000

    private class Phones(val source: RestorePhone, val requester: RestorePhone, val wire: RestoreWire)

    private fun TestScope.restore(media: Boolean = true): Phones {
        val source = RestorePhone("s", this, 1)
        val requester = RestorePhone("r", this, 2)
        source.dao.partner = "new"
        requester.dao.partner = "src"
        source.dao.settings[RestoreKeys.SOURCE] = "new"
        source.dao.settings[RestoreKeys.SOURCE_SWAPPED_AT] = now.toString()
        requester.dao.settings[RestoreKeys.REQUESTER] = "src"
        val wire = RestoreWire(source, requester)
        wire.features = if (media) ProtocolFeatures.RESTORE_MEDIA else 0L
        return Phones(source, requester, wire)
    }

    private fun TestScope.settle(rounds: Int = 6) = repeat(rounds) {
        advanceTimeBy(SETTLE_MILLIS)
        runCurrent()
    }

    private fun message(direction: Direction, kind: MessageKind, attachment: String?, body: String? = null) =
        MessageEntity(
            id = ids.at(at++),
            direction = direction,
            kind = kind,
            body = body,
            replyTo = null,
            state = MessageState.Delivered,
            failureCode = null,
            createdAt = at,
            sentAt = null,
            deliveredAt = null,
            readAt = null,
            disappearAfterSeconds = null,
            disappearDeadline = null,
            viewOnce = false,
            viewOnceConsumed = false,
            edited = false,
            deleted = false,
            attachmentId = attachment,
            retryCount = 0,
            nextAttemptAt = null,
        )

    private fun hash(seed: Int) = ByteArray(HASH) { (seed + it).toByte() }

    private fun attachment(
        id: String,
        kind: MessageKind,
        source: AttachmentSource,
        state: TransferState,
        held: Boolean = true,
        seed: Int = 1,
        size: Long = 4_000,
        type: String = "image/jpeg",
        name: String? = null,
        transferKey: ByteArray? = null,
    ) = AttachmentEntity(
        id = id,
        messageId = id,
        kind = kind,
        vaultFileName = if (held) "v-$id" else null,
        displayName = name,
        byteSize = size,
        mimeType = type,
        contentHash = hash(seed),
        wrappedFileKey = if (held) ByteArray(WRAPPED) else null,
        thumbnail = byteArrayOf(1, 2, 3),
        width = 64,
        height = 48,
        durationMs = null,
        transferState = state,
        bytesTransferred = 0,
        source = source,
        savedToVault = held,
        exported = false,
        createdAt = at,
        transferKey = transferKey,
    )

    private fun libraryRow(seed: Int, sensitive: Boolean, held: Boolean = true) = StickerEntity(
        hash = hash(seed),
        fileId = if (held) "f$seed" else null,
        vaultFileName = if (held) "s$seed" else null,
        wrappedFileKey = if (held) ByteArray(WRAPPED) else null,
        animated = false,
        width = 256,
        height = 256,
        frames = 1,
        durationMs = 0,
        byteSize = STICKER_SIZE,
        sensitive = sensitive,
        source = StickerSource.Received,
        createdAt = now,
    )

    /** One of each: held media both ways, one never fetched, a file, a live own offer, and two stickers. */
    @Suppress("LongParameterList") // One name per fixture item.
    private class Fixture(
        val sentPhoto: String,
        val receivedVideo: String,
        val neverFetched: String,
        val file: String,
        val liveOffer: String,
        val liveKey: ByteArray,
        val sticker: String,
        val sensitiveSticker: String,
        val text: String,
    )

    private fun RestorePhone.mediaHistory(): Fixture {
        fun put(direction: Direction, kind: MessageKind, make: (String) -> AttachmentEntity?): String {
            val draft = message(direction, kind, attachment = "pending")
            val row = make(draft.id)
            dao.put(draft.copy(attachmentId = row?.id ?: draft.id))
            row?.let(dao::attach)
            return draft.id
        }
        val text = message(Direction.Incoming, MessageKind.Text, null, body = "hi").also(dao::put).id
        val sentPhoto = put(Direction.Outgoing, MessageKind.Photo) {
            attachment(it, MessageKind.Photo, AttachmentSource.Sent, TransferState.Complete, seed = 10)
        }
        val receivedVideo = put(Direction.Incoming, MessageKind.Video) {
            attachment(
                it,
                MessageKind.Video,
                AttachmentSource.Received,
                TransferState.Complete,
                seed = 20,
                type = "video/mp4"
            )
        }
        val neverFetched = put(Direction.Incoming, MessageKind.Photo) {
            attachment(it, MessageKind.Photo, AttachmentSource.Received, TransferState.Pending, held = false, seed = 30)
        }
        val file = put(Direction.Outgoing, MessageKind.File) {
            attachment(
                it,
                MessageKind.File,
                AttachmentSource.Sent,
                TransferState.Complete,
                seed = 40,
                type = "application/pdf",
                name = "trip\u202Efdp.exe/../plan.pdf",
            )
        }
        val liveKey = ByteArray(KEY) { 7 }
        val liveOffer = put(Direction.Outgoing, MessageKind.Photo) {
            attachment(
                it,
                MessageKind.Photo,
                AttachmentSource.Sent,
                TransferState.Pending,
                seed = 50,
                transferKey = liveKey
            )
        }
        val sticker = put(Direction.Incoming, MessageKind.Sticker) {
            attachment(
                it,
                MessageKind.Sticker,
                AttachmentSource.Received,
                TransferState.Complete,
                held = false,
                seed = 60,
                size = STICKER_SIZE.toLong(),
                type = "image/webp",
            )
        }
        dao.sticker(libraryRow(60, sensitive = false))
        val sensitiveSticker = put(Direction.Outgoing, MessageKind.Sticker) {
            attachment(
                it,
                MessageKind.Sticker,
                AttachmentSource.Sent,
                TransferState.Complete,
                held = false,
                seed = 70,
                size = STICKER_SIZE.toLong(),
                type = "image/webp",
            )
        }
        dao.sticker(libraryRow(70, sensitive = true))
        return Fixture(
            sentPhoto, receivedVideo, neverFetched, file, liveOffer, liveKey, sticker, sensitiveSticker, text,
        )
    }

    /** The key the source derives for [id], read from its own sealed restore secret. */
    private suspend fun RestorePhone.derived(id: String): ByteArray {
        val sealed = dao.settings.getValue(RestoreKeys.MEDIA_SECRET).chunked(2).map { it.toInt(16).toByte() }
        val secret = store.openSecret("new", sealed.toByteArray())!!
        val key = secret.use { RestoreTransferKeys.derive(it, MessageId.parse(id)!!.bytes) }
        return (key as Outcome.Success<SecretBytes>).value.use { k -> k.read { it.copyOf() } }
    }

    private suspend fun RestoreEngine.served(id: String): RestoreServe? = (serve(id) as? RestoreAnswer.Serve)?.serve

    @Test
    fun `restored files arrive described, keyed per item, and wait for the person`() = runTest {
        val phones = restore()
        val fixture = phones.source.mediaHistory()
        phones.wire.connect()
        settle()
        val requester = phones.requester.dao
        assertTrue(phones.wire.trace.any { it == "s:MediaPlan6" })
        // Every media message arrived, turned around, with an attachment row named by the message.
        listOf(
            fixture.sentPhoto,
            fixture.receivedVideo,
            fixture.neverFetched,
            fixture.file,
            fixture.liveOffer,
            fixture.sticker,
            fixture.sensitiveSticker,
        ).forEach { id ->
            val row = requester.attachments.getValue(id)
            assertEquals(AttachmentSource.Restored, row.source)
            assertFalse("nothing is fetched before the person chooses", row.accepted)
            assertEquals(id, requester.messages.getValue(id).attachmentId)
        }
        // Held items carry the key derived for them alone; a live offer keeps its own key.
        val photoKey = requester.attachments.getValue(fixture.sentPhoto).transferKey!!
        assertArrayEquals(phones.source.derived(fixture.sentPhoto), photoKey)
        val videoKey = requester.attachments.getValue(fixture.receivedVideo).transferKey!!
        assertFalse(photoKey.contentEquals(videoKey))
        assertArrayEquals(fixture.liveKey, requester.attachments.getValue(fixture.liveOffer).transferKey)
        // An item the source never held fails at once and says why.
        val missing = requester.attachments.getValue(fixture.neverFetched)
        assertEquals(TransferState.Failed, missing.transferState)
        assertEquals(ErrorCode.MEDIA_FILE_UNAVAILABLE.stableId, missing.failureCode)
        assertNull(missing.transferKey)
        // A file name loses its path separators and direction controls.
        val name = requester.attachments.getValue(fixture.file).displayName!!
        assertFalse(name.contains('/') || name.contains('\u202E'))
        // Stickers reach the library as offers, sensitivity included, and stay protected.
        assertTrue(requester.stickers.getValue(hex(hash(70))).sensitive)
        assertFalse(requester.stickers.getValue(hex(hash(60))).sensitive)
        assertTrue(requester.messages.getValue(fixture.sensitiveSticker).captureProtected)
        // The text restore ended; the files wait, counted for the prompt.
        assertNull(requester.settings[RestoreKeys.REQUESTER])
        val status = phones.requester.engine.status.value as RestoreStatus.MediaWaiting
        assertEquals(6L, status.unaccepted)
        assertEquals(6L, status.waiting)
        // The source serves until its grant ends.
        assertTrue(phones.source.engine.status.value is RestoreStatus.Serving)
        assertEquals("hi", requester.messages.getValue(fixture.text).body)
    }

    @Test
    fun `MediaPlan and Plan describe only what the scope gives, and a scope without files opens no grant`() = runTest {
        // Stickers only: the photos, video and file are neither sent nor counted (security review L3).
        val stickers = restore()
        val fixture = stickers.source.mediaHistory()
        stickers.source.dao.settings[RestoreKeys.SOURCE_SCOPE] =
            RestoreScopes.encode(RestoreScope(media = false, stickers = true, collections = false))
        var planned: Long? = null
        stickers.wire.after = { _, message -> if (message is RestoreMessage.Plan) planned = message.messages }
        stickers.wire.connect()
        settle()
        assertTrue(stickers.wire.trace.contains("s:MediaPlan2"))
        assertTrue(stickers.wire.trace.none { it.startsWith("s:MediaPlan") && it != "s:MediaPlan2" })
        assertEquals("the text and two stickers", 3L, planned)
        val requester = stickers.requester.dao
        assertEquals(setOf(fixture.sticker, fixture.sensitiveSticker), requester.attachments.keys)
        assertEquals("2", requester.settings[RestoreKeys.REQUESTER_MEDIA_ITEMS])

        // Chat only: no MediaPlan, and no grant or restore secret at all.
        val chat = restore()
        chat.source.mediaHistory()
        chat.source.dao.settings[RestoreKeys.SOURCE_SCOPE] = RestoreScopes.encode(RestoreScope.CHAT_ONLY)
        chat.wire.connect()
        settle()
        assertTrue(chat.wire.trace.none { it.startsWith("s:MediaPlan") })
        assertNull(chat.source.dao.settings[RestoreKeys.MEDIA_SECRET])
        assertTrue(chat.requester.dao.attachments.isEmpty())
    }

    @Test
    fun `the source serves only restorable items it holds, and only while the grant lives`() = runTest {
        val phones = restore()
        val fixture = phones.source.mediaHistory()
        phones.wire.connect()
        settle()
        val engine = phones.source.engine
        val served = engine.served(fixture.receivedVideo)
        assertNotNull(served)
        served!!
        assertArrayEquals(phones.source.derived(fixture.receivedVideo), served.key.read { it.copyOf() })
        assertEquals(fixture.receivedVideo, served.attachmentId)
        assertFalse(served.sticker)
        served.key.close()
        val sticker = engine.served(fixture.sticker)!!
        assertTrue(sticker.sticker)
        assertArrayEquals(hash(60), sticker.contentHash)
        sticker.key.close()
        assertEquals("never held", RestoreAnswer.Refused, engine.serve(fixture.neverFetched))
        assertEquals("text is not a file", RestoreAnswer.Refused, engine.serve(fixture.text))
        assertEquals("not a message", RestoreAnswer.Refused, engine.serve("0".repeat(MessageId.TEXT_LENGTH)))
        // Fourteen days after the swap the grant is gone, and with it every key.
        advanceTimeBy(RestoreLimits.MEDIA_GRANT_MILLIS)
        runCurrent()
        assertEquals(RestoreAnswer.Refused, engine.serve(fixture.receivedVideo))
    }

    @Test
    fun `the grant serves only what the fixed scope gave, kept past the text restore (re-review L-5)`() = runTest {
        // Stickers only: a request for a photo or video the scope kept back is refused, a sticker is served.
        val stickers = restore()
        val fixture = stickers.source.mediaHistory()
        stickers.source.dao.settings[RestoreKeys.SOURCE_SCOPE] =
            RestoreScopes.encode(RestoreScope(media = false, stickers = true, collections = false))
        stickers.wire.connect()
        settle()
        val engine = stickers.source.engine
        // The text restore ended and its settings went; the grant keeps the scope it was opened for.
        assertNull(stickers.source.dao.settings[RestoreKeys.SOURCE])
        assertNotNull(stickers.source.dao.settings[RestoreKeys.MEDIA_SCOPE])
        assertEquals(RestoreAnswer.Refused, engine.serve(fixture.sentPhoto))
        assertEquals(RestoreAnswer.Refused, engine.serve(fixture.receivedVideo))
        assertEquals(RestoreAnswer.Refused, engine.serve(fixture.file))
        engine.served(fixture.sticker)!!.key.close()

        // A date range: a file created before its first day is refused, one inside it is served.
        val dated = restore()
        val inside = dated.source.mediaHistory()
        val from = dated.source.dao.messages.getValue(inside.receivedVideo).createdAt
        dated.source.dao.settings[RestoreKeys.SOURCE_SCOPE] = RestoreScopes.encode(RestoreScope(from = from))
        dated.wire.connect()
        settle()
        assertEquals(RestoreAnswer.Refused, dated.source.engine.serve(inside.sentPhoto))
        dated.source.engine.served(inside.receivedVideo)!!.key.close()

        // A stored scope that does not read serves nothing.
        dated.source.dao.settings[RestoreKeys.MEDIA_SCOPE] = "not a scope"
        assertEquals(RestoreAnswer.Refused, dated.source.engine.serve(inside.receivedVideo))
    }

    @Test
    fun `Cancel stops a file being served at once and serves nothing until it settles (re-review L-5)`() = runTest {
        val phones = restore()
        val fixture = phones.source.mediaHistory()
        phones.wire.connect()
        settle()
        val engine = phones.source.engine
        engine.served(fixture.sentPhoto)!!.key.close()
        val generation = engine.generation
        // Pressed while Nook is locked: the request waits for storage, and nothing is served meanwhile.
        phones.source.store.locked = true
        engine.cancel()
        assertTrue("a file being served stops", engine.generation != generation)
        phones.source.store.locked = false
        assertEquals("fail closed", RestoreAnswer.Refused, engine.serve(fixture.sentPhoto))
    }

    @Test
    fun `stop ends the grant at once`() = runTest {
        val phones = restore()
        val fixture = phones.source.mediaHistory()
        phones.wire.connect()
        settle()
        val generation = phones.source.engine.generation
        phones.source.engine.stopServing()
        runCurrent()
        assertEquals(RestoreAnswer.Refused, phones.source.engine.serve(fixture.sentPhoto))
        assertTrue("a file being served stops", phones.source.engine.generation != generation)
        assertNull(phones.source.dao.settings[RestoreKeys.MEDIA_SECRET])
        assertEquals(RestoreStatus.None, phones.source.engine.status.value)
    }

    @Test
    fun `restore photos and files accepts every waiting item and wakes transfers`() = runTest {
        val phones = restore()
        phones.source.mediaHistory()
        phones.wire.connect()
        settle()
        val woke = backgroundScope.launch { phones.requester.engine.mediaChanged.first() }
        runCurrent()
        phones.requester.engine.acceptAllMedia()
        runCurrent()
        assertTrue(woke.isCompleted)
        val restored = phones.requester.dao.attachments.values.filter { it.transferState != TransferState.Failed }
        assertTrue(restored.all { it.accepted })
        val status = phones.requester.engine.status.value as RestoreStatus.MediaWaiting
        assertEquals(0L, status.unaccepted)
    }

    @Test
    fun `once every file is fetched or given up, MediaDone ends the source's grant`() = runTest {
        val phones = restore()
        val fixture = phones.source.mediaHistory()
        phones.wire.connect()
        settle()
        assertNotNull(phones.source.dao.settings[RestoreKeys.MEDIA_SECRET])
        // The transfer engine fetched everything.
        val requester = phones.requester.dao
        requester.attachments.replaceAll { _, row ->
            if (row.transferState == TransferState.Failed) row else row.copy(transferState = TransferState.Complete)
        }
        advanceTimeBy(RestoreLimits.MEDIA_CHECK_MILLIS + 1)
        runCurrent()
        assertTrue(phones.wire.trace.contains("r:MediaDone6"))
        assertNull(phones.source.dao.settings[RestoreKeys.MEDIA_SECRET])
        assertEquals(RestoreAnswer.Refused, phones.source.engine.serve(fixture.sentPhoto))
        // Sent once in this session; it may go again in the next two, in case this one was lost.
        assertEquals("1", requester.settings[RestoreKeys.MEDIA_DONE_SENT])
        assertEquals(RestoreStatus.None, phones.requester.engine.status.value)
        assertEquals(RestoreStatus.None, phones.source.engine.status.value)
    }

    @Test
    fun `MediaDone waits for the text restore`() = runTest {
        val phones = restore()
        phones.source.mediaHistory()
        // Pages are lost: the requester has no files yet, so nothing waits, yet MediaDone must not go.
        phones.wire.lose = { from, message -> from == "s" && message is nook.core.protocol.history.RestoreMessage.Page }
        phones.wire.connect()
        settle()
        advanceTimeBy(RestoreLimits.MEDIA_CHECK_MILLIS * 2)
        runCurrent()
        assertFalse(phones.wire.trace.any { it.startsWith("r:MediaDone") })
        assertNotNull(phones.source.dao.settings[RestoreKeys.MEDIA_SECRET])
    }

    @Test
    fun `cancel ends the grant and the files owed`() = runTest {
        val phones = restore()
        val fixture = phones.source.mediaHistory()
        phones.wire.lose = { from, message -> from == "r" && message is nook.core.protocol.history.RestoreMessage.Done }
        phones.wire.connect()
        settle()
        // The source still restores (the answer to its Done was lost): cancel now.
        phones.source.engine.cancel()
        settle(rounds = 2)
        assertEquals(RestoreAnswer.Refused, phones.source.engine.serve(fixture.sentPhoto))
        assertNull(phones.source.dao.settings[RestoreKeys.MEDIA_SECRET])
    }

    @Test
    fun `a partner without restored media gets text only and no grant opens`() = runTest {
        val phones = restore(media = false)
        val fixture = phones.source.mediaHistory()
        phones.wire.connect()
        settle()
        assertTrue(phones.requester.dao.attachments.isEmpty())
        assertNotNull(phones.requester.dao.messages[fixture.text])
        assertNull(phones.requester.dao.messages[fixture.sentPhoto])
        assertNull(phones.source.dao.settings[RestoreKeys.MEDIA_SECRET])
        assertFalse(phones.wire.trace.any { it.startsWith("s:MediaPlan") })
        assertEquals(RestoreStatus.None, phones.source.engine.status.value)
    }

    @Test
    fun `a history without files opens no grant`() = runTest {
        val phones = restore()
        phones.source.dao.put(message(Direction.Incoming, MessageKind.Text, null, body = "only text"))
        phones.wire.connect()
        settle()
        assertNull(phones.source.dao.settings[RestoreKeys.MEDIA_SECRET])
        assertFalse(phones.wire.trace.any { it.startsWith("s:MediaPlan") })
        assertEquals(RestoreStatus.None, phones.source.engine.status.value)
    }

    @Test
    fun `a sticker already in the library becomes sensitive, never less so`() = runTest {
        val phones = restore()
        phones.source.mediaHistory()
        phones.requester.dao.sticker(libraryRow(70, sensitive = false, held = true))
        phones.requester.dao.sticker(libraryRow(60, sensitive = true, held = true))
        phones.wire.connect()
        settle()
        assertTrue(phones.requester.dao.stickers.getValue(hex(hash(70))).sensitive)
        assertTrue(phones.requester.dao.stickers.getValue(hex(hash(60))).sensitive)
    }

    @Test
    fun `a text-only cursor starts again from the newest when files can come`() = runTest {
        val phones = restore()
        val fixture = phones.source.mediaHistory()
        // An older round sent everything above the oldest message as text only.
        phones.source.dao.settings[RestoreKeys.SOURCE_CURSOR] = phones.source.dao.messages.firstKey()
        phones.wire.connect()
        settle()
        assertNotNull(phones.requester.dao.attachments[fixture.sentPhoto])
        assertTrue(phones.source.dao.settings[RestoreKeys.SOURCE_CURSOR] == null)
    }

    @Test
    fun `unchosen files are given up after the grant's time`() = runTest {
        val phones = restore()
        phones.source.mediaHistory()
        phones.wire.connect()
        settle()
        advanceTimeBy(RestoreLimits.MEDIA_GRANT_MILLIS + RestoreLimits.MEDIA_CHECK_MILLIS)
        runCurrent()
        val restored = phones.requester.dao.attachments.values
        assertTrue(restored.all { it.transferState == TransferState.Failed })
        assertTrue(restored.all { it.failureCode == ErrorCode.MEDIA_FILE_UNAVAILABLE.stableId })
        assertTrue(phones.wire.trace.contains("r:MediaDone6"))
    }

    @Test
    fun `a partner's file name is shown without invisible formatting`() {
        assertEquals("photogpj.exe", RestoreItems.shownName("photo\u202Egpj.exe"))
        assertEquals("a b", RestoreItems.shownName("a\u200B \u2028b"))
        assertNull(RestoreItems.shownName("\u202E\u2066"))
    }

    @Test
    fun `a lost MediaPlan loses nothing, stored files start the media phase`() = runTest {
        val phones = restore()
        phones.source.mediaHistory()
        phones.wire.lose = { from, message -> from == "s" && message is RestoreMessage.MediaPlan }
        phones.wire.connect()
        settle()
        val requester = phones.requester.dao
        assertEquals("1", requester.settings[RestoreKeys.MEDIA_PENDING])
        assertNotNull(requester.settings[RestoreKeys.REQUESTER_MEDIA_UNTIL])
        assertTrue(phones.requester.engine.status.value is RestoreStatus.MediaWaiting)
        phones.requester.fetchedAll()
        advanceTimeBy(RestoreLimits.MEDIA_CHECK_MILLIS + 1)
        runCurrent()
        assertTrue(phones.wire.trace.any { it.startsWith("r:MediaDone") })
        assertNull(phones.source.dao.settings[RestoreKeys.MEDIA_SECRET])
    }

    @Test
    fun `stop while storage is locked serves nothing and ends the grant once it opens`() = runTest {
        val phones = restore()
        val fixture = phones.source.mediaHistory()
        phones.wire.connect()
        settle()
        val generation = phones.source.engine.generation
        phones.source.store.locked = true
        phones.source.engine.stopServing()
        runCurrent()
        assertTrue("a file being served stops", phones.source.engine.generation != generation)
        phones.source.store.locked = false
        assertEquals("fail closed", RestoreAnswer.Refused, phones.source.engine.serve(fixture.sentPhoto))
        phones.source.engine.refresh()
        runCurrent()
        assertNull(phones.source.dao.settings[RestoreKeys.MEDIA_SECRET])
        assertEquals(RestoreAnswer.Refused, phones.source.engine.serve(fixture.sentPhoto))
    }

    /** Fetches everything the new phone was given, as its transfer engine would. */
    private fun RestorePhone.fetchedAll() = dao.attachments.replaceAll { _, row ->
        if (row.transferState == TransferState.Failed) row else row.copy(transferState = TransferState.Complete)
    }

    @Test
    fun `a grant that ended is never opened again for the same restore`() = runTest {
        val phones = restore()
        val fixture = phones.source.mediaHistory()
        // The answer to the source's Done is lost: it still restores when the new phone says MediaDone.
        phones.wire.lose = { from, message -> from == "r" && message is RestoreMessage.Done }
        phones.wire.connect()
        settle()
        phones.requester.fetchedAll()
        advanceTimeBy(RestoreLimits.MEDIA_CHECK_MILLIS + 1)
        runCurrent()
        assertNull(phones.source.dao.settings[RestoreKeys.MEDIA_SECRET])
        // A later session, with pages left to send again (a cursor moved back): no fresh grant, and keyless items.
        phones.source.dao.settings.remove(RestoreKeys.SOURCE_CURSOR)
        phones.wire.lose = { _, _ -> false }
        phones.wire.disconnect()
        phones.wire.connect()
        settle()
        assertNull("no grant opens again", phones.source.dao.settings[RestoreKeys.MEDIA_SECRET])
        assertEquals(RestoreAnswer.Refused, phones.source.engine.serve(fixture.sentPhoto))
        assertEquals(1, phones.wire.trace.count { it.startsWith("s:MediaPlan") })
    }

    @Test
    fun `a lost MediaDone goes again in the next session, then the request ends`() = runTest {
        val phones = restore()
        phones.source.mediaHistory()
        phones.wire.lose = { from, message -> from == "r" && message is RestoreMessage.MediaDone }
        phones.wire.connect()
        settle()
        phones.requester.fetchedAll()
        advanceTimeBy(RestoreLimits.MEDIA_CHECK_MILLIS + 1)
        runCurrent()
        assertNotNull("lost: the grant still serves", phones.source.dao.settings[RestoreKeys.MEDIA_SECRET])

        phones.wire.lose = { _, _ -> false }
        phones.wire.disconnect()
        phones.wire.connect()
        settle()
        assertEquals(2, phones.wire.trace.count { it.startsWith("r:MediaDone") })
        assertNull(phones.source.dao.settings[RestoreKeys.MEDIA_SECRET])
        // Once a session at most, and at most three sessions in all.
        repeat(RestoreLimits.MEDIA_DONE_SESSIONS) {
            phones.wire.disconnect()
            phones.wire.connect()
            settle()
        }
        assertEquals(RestoreLimits.MEDIA_DONE_SESSIONS, phones.wire.trace.count { it.startsWith("r:MediaDone") })
        assertNull(phones.requester.dao.settings[RestoreKeys.MEDIA_PENDING])
    }

    @Test
    fun `restored media messages from a partner that did not announce them are ignored`() = runTest {
        val phones = restore(media = false)
        phones.source.dao.settings[RestoreKeys.MEDIA_SECRET] = "00"
        phones.source.dao.settings[RestoreKeys.MEDIA_PARTNER] = "new"
        phones.source.dao.settings[RestoreKeys.MEDIA_UNTIL] = Long.MAX_VALUE.toString()
        phones.wire.connect()
        runCurrent()
        phones.wire.inject(phones.requester, RestoreCodec.encode(RestoreMessage.MediaPlan(1, 1)))
        phones.wire.inject(phones.source, RestoreCodec.encode(RestoreMessage.MediaDone(1)))
        settle()
        assertNull(phones.requester.dao.settings[RestoreKeys.MEDIA_PENDING])
        assertNotNull(phones.source.dao.settings[RestoreKeys.MEDIA_SECRET])
    }

    @Test
    fun `cancel on the new phone gives up every restored file and drops its key`() = runTest {
        val phones = restore()
        phones.source.mediaHistory()
        // The source's Done is lost: the new phone still restores, with files imported.
        phones.wire.lose = { from, message -> from == "s" && message is RestoreMessage.Done }
        phones.wire.connect()
        settle()
        val requester = phones.requester.dao
        requester.attachments.replaceAll { _, row -> row.copy(accepted = row.transferState != TransferState.Failed) }
        val woke = backgroundScope.launch { phones.requester.engine.mediaChanged.first() }
        runCurrent()
        phones.requester.engine.cancel()
        settle(rounds = 2)
        assertTrue(woke.isCompleted)
        assertTrue(requester.attachments.values.all { it.transferState == TransferState.Failed })
        assertTrue(requester.attachments.values.all { it.transferKey == null && !it.accepted })
        assertEquals(RestoreStatus.None, phones.requester.engine.status.value)
    }

    @Test
    fun `a restored sticker the library holds already is complete at once`() = runTest {
        val phones = restore()
        val fixture = phones.source.mediaHistory()
        phones.requester.dao.sticker(libraryRow(60, sensitive = false, held = true))
        phones.wire.connect()
        settle()
        val row = phones.requester.dao.attachments.getValue(fixture.sticker)
        assertEquals(TransferState.Complete, row.transferState)
        assertNull(row.transferKey)
        assertEquals("settled by its message, turned around", AttachmentSource.Sent, row.source)
        val status = phones.requester.engine.status.value as RestoreStatus.MediaWaiting
        assertEquals(5L, status.unaccepted)
    }

    private companion object {
        const val SETTLE_MILLIS = 5_000L
        const val HASH = 32
        const val KEY = 32
        const val WRAPPED = 60
        const val STICKER_SIZE = 9_000
    }
}
