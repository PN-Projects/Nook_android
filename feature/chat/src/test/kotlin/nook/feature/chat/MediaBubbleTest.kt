package nook.feature.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.protocol.transfer.AbortReason
import nook.core.stickers.StickerHash
import nook.core.storage.db.ChatRow
import nook.core.storage.db.Direction
import nook.core.storage.db.MessageEntity
import nook.core.storage.db.MessageKind
import nook.core.storage.db.MessageState
import nook.core.storage.db.TransferState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import kotlin.math.abs
import kotlin.random.Random

/** ADR-100: the pure half of the media bubbles: labels, sizing, the phase mapping, the layout and the throttle. */
class MediaBubbleTest {
    private fun view(
        kind: MessageKind = MessageKind.Photo,
        state: TransferState? = TransferState.Complete,
        size: Long = 2_516_582,
        done: Long = 0,
        accepted: Boolean = false,
        failure: Int? = null,
        viewOnce: Boolean = false,
        consumed: Boolean = false,
        restored: Boolean = false,
        width: Int = 0,
        height: Int = 0,
    ) = AttachmentView(
        kind = kind,
        state = state,
        size = size,
        done = done,
        thumbnail = null,
        accepted = accepted,
        failure = failure,
        name = null,
        ref = null,
        viewOnce = viewOnce,
        consumed = consumed,
        restored = restored,
        width = width,
        height = height,
    )

    private fun item(
        attachment: AttachmentView?,
        mine: Boolean = false,
        body: String? = null,
        deleted: Boolean = false,
        reply: ReplyPreview? = null,
    ) = ChatItem(
        id = "m1",
        mine = mine,
        body = body,
        deleted = deleted,
        edited = false,
        state = MessageState.Delivered,
        timeMillis = 0,
        reply = reply,
        myReaction = null,
        partnerReaction = null,
        captureProtected = false,
        attachment = attachment,
    )

    // --- Size and length labels -------------------------------------------------------------------------------

    @Test
    fun `sizes read in binary units with one decimal from a megabyte`() {
        assertEquals("0 B", sizeLabel(0, Locale.US))
        assertEquals("1023 B", sizeLabel(1023, Locale.US))
        assertEquals("1 KB", sizeLabel(1024, Locale.US))
        assertEquals("138 KB", sizeLabel(138 * 1024 + 700, Locale.US))
        assertEquals("1.0 MB", sizeLabel(1024L * 1024, Locale.US))
        assertEquals("2.4 MB", sizeLabel(2_516_582, Locale.US))
        assertEquals("1.5 GB", sizeLabel(3L * 1024 * 1024 * 1024 / 2, Locale.US))
    }

    @Test
    fun `a negative size reads as nothing and the locale picks the decimal mark`() {
        assertEquals("0 B", sizeLabel(-5, Locale.US))
        assertEquals("2,4 MB", sizeLabel(2_516_582, Locale.GERMANY))
    }

    @Test
    fun `lengths read as minutes and seconds, with hours only when there are some`() {
        assertEquals("0:00", durationLabel(0))
        assertEquals("0:00", durationLabel(-1_000))
        assertEquals("0:07", durationLabel(7_999))
        assertEquals("12:34", durationLabel((12 * 60 + 34) * 1000L))
        assertEquals("1:02:03", durationLabel((3600 + 2 * 60 + 3) * 1000L))
    }

    // --- Progress ----------------------------------------------------------------------------------------------

    @Test
    fun `progress is a clamped fraction and never NaN`() {
        assertEquals(0f, progressFraction(10, 0))
        assertEquals(0f, progressFraction(10, -1))
        assertEquals(0.5f, progressFraction(5, 10))
        assertEquals(1f, progressFraction(20, 10))
        assertEquals(0f, progressFraction(-3, 10))
    }

    @Test
    fun `live progress comes only from a transfer of this message, either direction`() {
        val incoming = TransferProgress("a", done = 1, total = 4)
        val outgoing = TransferProgress("b", done = 3, total = 4)
        assertEquals(0.25f, liveFraction("a", incoming, outgoing))
        assertEquals(0.75f, liveFraction("b", incoming, outgoing))
        assertNull(liveFraction("c", incoming, outgoing))
        assertNull(liveFraction("a", null, null))
    }

    @OptIn(ExperimentalCoroutinesApi::class) // currentTime: the virtual clock the throttle is measured against.
    @Test
    fun `the throttle passes at most one value per period and never loses the last`() = runTest {
        val source = flow {
            repeat(1_000) {
                emit(it)
                delay(1)
            }
        }
        val seen = mutableListOf<Pair<Long, Int>>()
        source.throttleLatest(PROGRESS_PERIOD_MILLIS).collect { seen += currentTime to it }
        assertEquals(0, seen.first().second)
        assertEquals(999, seen.last().second)
        // 1,000 values over about a second: about 10 a second get through, never two inside one period.
        assertTrue("${seen.size} values", seen.size <= 1_000 / PROGRESS_PERIOD_MILLIS.toInt() + 2)
        seen.zipWithNext().forEach { (a, b) -> assertTrue(b.first - a.first >= PROGRESS_PERIOD_MILLIS) }
        // Always the newest at the time, so the values only go up.
        assertEquals(seen.map { it.second }.sorted(), seen.map { it.second })
    }

    @Test
    fun `a slow source goes through unchanged`() = runTest {
        val source = flow {
            listOf(1, 2, 3).forEach {
                emit(it)
                delay(PROGRESS_PERIOD_MILLIS * 2)
            }
        }
        val seen = mutableListOf<Int>()
        source.throttleLatest(PROGRESS_PERIOD_MILLIS).collect { seen += it }
        assertEquals(listOf(1, 2, 3), seen)
    }

    // --- Sizing ------------------------------------------------------------------------------------------------

    @Test
    fun `an unknown size is a square as wide as allowed`() {
        assertEquals(TileSize(240f, 240f), mediaTileSize(0, 0, 240f, 320f, 120f))
        assertEquals(TileSize(240f, 240f), mediaTileSize(100, 0, 240f, 320f, 120f))
    }

    @Test
    fun `a landscape picture keeps its aspect at full width`() {
        val tile = mediaTileSize(4000, 3000, 240f, 320f, 120f)
        assertEquals(240f, tile.width)
        assertEquals(180f, tile.height, 0.01f)
    }

    @Test
    fun `a portrait picture is capped by the height and narrows to keep its aspect`() {
        val tile = mediaTileSize(3000, 4000, 240f, 320f, 120f)
        assertEquals(320f, tile.height)
        assertEquals(240f, tile.width, 0.01f)
        val tall = mediaTileSize(1080, 1920, 240f, 320f, 120f)
        assertEquals(320f, tall.height)
        assertEquals(180f, tall.width, 0.01f)
    }

    @Test
    fun `extreme aspects are clamped so a forged size makes no sliver or wall`() {
        val sliver = mediaTileSize(1, 65_535, 240f, 320f, 120f)
        assertEquals(320f * MIN_ASPECT, sliver.width, 0.01f)
        val wall = mediaTileSize(65_535, 1, 240f, 320f, 120f)
        assertEquals(240f / MAX_ASPECT, wall.height, 0.01f)
    }

    @Test
    fun `invalid bounds give an empty tile instead of a crash`() {
        assertEquals(TileSize(0f, 0f), mediaTileSize(10, 10, 0f, 320f, 120f))
        assertEquals(TileSize(0f, 0f), mediaTileSize(10, 10, Float.NaN, 320f, 120f))
        assertEquals(TileSize(100f, 100f), mediaTileSize(10, 10, 100f, Float.NaN, 120f))
    }

    @Test
    fun `property - every size fits its bounds and keeps the clamped aspect`() {
        val random = Random(seed = 100)
        repeat(10_000) {
            val width = random.nextInt(-10, 65_536)
            val height = random.nextInt(-10, 65_536)
            val maxWidth = random.nextInt(130, 400).toFloat()
            val maxHeight = random.nextInt(130, 500).toFloat()
            val tile = mediaTileSize(width, height, maxWidth, maxHeight, 120f)
            assertTrue(tile.width in 120f..maxWidth)
            assertTrue(tile.height in 120f..maxHeight)
            val known = width > 0 && height > 0
            val aspect = if (known) (width.toFloat() / height).coerceIn(MIN_ASPECT, MAX_ASPECT) else 1f
            // Exact unless the minimum side had to win; then never off by more than the floor allows.
            val shown = tile.width / tile.height
            val floored = tile.width == 120f || tile.height == 120f
            assertTrue("$width x $height -> $tile", floored || abs(shown - aspect) < 0.01f)
        }
    }

    // --- The phase of a bubble ---------------------------------------------------------------------------------

    @Test
    fun `a partner's offer waits for the tap, and a full phone makes the arrow a retry`() {
        val offer = view(state = TransferState.Pending)
        assertEquals(MediaPhase.Offered(restored = false, retry = false), mediaPhase(mine = false, offer))
        val full = view(state = TransferState.Pending, failure = ErrorCode.STORAGE_FULL.stableId)
        assertEquals(MediaPhase.Offered(restored = false, retry = true), mediaPhase(mine = false, full))
    }

    @Test
    fun `an accepted item moves with a ring, received or sent`() {
        val queued = view(state = TransferState.Pending, accepted = true)
        assertEquals(MediaPhase.Moving(sending = false), mediaPhase(mine = false, queued))
        val receiving = view(state = TransferState.Transferring, accepted = true)
        assertEquals(MediaPhase.Moving(sending = false), mediaPhase(mine = false, receiving))
        val sending = view(state = TransferState.Transferring)
        assertEquals(MediaPhase.Moving(sending = true), mediaPhase(mine = true, sending))
    }

    @Test
    fun `my own item the partner has not started is ready here`() {
        assertEquals(MediaPhase.Ready, mediaPhase(mine = true, view(state = TransferState.Pending)))
        assertEquals(MediaPhase.Ready, mediaPhase(mine = true, view()))
        assertEquals(MediaPhase.Ready, mediaPhase(mine = false, view()))
    }

    @Test
    fun `a restored item of mine is fetched like an offer`() {
        val restored = view(state = TransferState.Pending, restored = true)
        assertEquals(MediaPhase.Offered(restored = true, retry = false), mediaPhase(mine = true, restored))
        val fetching = view(state = TransferState.Transferring, restored = true, accepted = true)
        assertEquals(MediaPhase.Moving(sending = false), mediaPhase(mine = true, fetching))
    }

    @Test
    fun `a gone row says whether it was opened`() {
        assertEquals(MediaPhase.Gone(opened = true), mediaPhase(false, view(state = null, viewOnce = true)))
        assertEquals(MediaPhase.Gone(opened = true), mediaPhase(false, view(state = null, consumed = true)))
        assertEquals(MediaPhase.Gone(opened = false), mediaPhase(false, view(state = null)))
    }

    @Test
    fun `a failure names its reason from either side`() {
        val declined = TransferEngine.abortCode(AbortReason.Declined)
        val cancelled = TransferEngine.abortCode(AbortReason.Cancelled)
        fun failed(code: Int?, restored: Boolean = false) =
            view(state = TransferState.Failed, failure = code, restored = restored)
        assertEquals(MediaPhase.Failed(R.string.media_declined_by_partner), mediaPhase(true, failed(declined)))
        assertEquals(MediaPhase.Failed(R.string.media_declined), mediaPhase(false, failed(declined)))
        assertEquals(MediaPhase.Failed(R.string.media_cancelled), mediaPhase(false, failed(cancelled)))
        assertEquals(MediaPhase.Failed(R.string.media_send_failed), mediaPhase(true, failed(null)))
        assertEquals(MediaPhase.Failed(R.string.media_receive_failed), mediaPhase(false, failed(null)))
        assertEquals(
            MediaPhase.Failed(R.string.media_restore_unavailable),
            mediaPhase(false, failed(ErrorCode.MEDIA_FILE_UNAVAILABLE.stableId, restored = true)),
        )
        assertEquals(MediaPhase.Failed(R.string.media_restore_skipped), mediaPhase(true, failed(declined, true)))
        assertEquals(MediaPhase.Failed(R.string.media_restore_failed), mediaPhase(true, failed(null, true)))
    }

    @Test
    fun `property - every row maps to exactly one phase without throwing`() {
        val random = Random(seed = 7)
        val states = listOf(null) + TransferState.entries
        val failures = listOf(null, ErrorCode.STORAGE_FULL.stableId, TransferEngine.abortCode(AbortReason.Declined))
        repeat(5_000) {
            val attachment = view(
                kind = MessageKind.entries.random(random),
                state = states.random(random),
                accepted = random.nextBoolean(),
                failure = failures.random(random),
                viewOnce = random.nextBoolean(),
                consumed = random.nextBoolean(),
                restored = random.nextBoolean(),
            )
            val mine = random.nextBoolean()
            val phase = mediaPhase(mine, attachment)
            // The offer is only ever shown for something fetched and not yet accepted (FR-MEDIA-6).
            if (phase is MediaPhase.Offered) assertTrue((!mine || attachment.restored) && !attachment.accepted)
            if (attachment.state == null) assertTrue(phase is MediaPhase.Gone)
            if (attachment.state == TransferState.Complete) assertEquals(MediaPhase.Ready, phase)
        }
    }

    // --- Layout ------------------------------------------------------------------------------------------------

    @Test
    fun `a bare ready picture drops the bubble and carries its time`() {
        assertEquals(MediaLayout(surface = false, metaOnMedia = true), mediaLayout(item(view())))
        val sending = view(state = TransferState.Transferring)
        assertEquals(MediaLayout(surface = false, metaOnMedia = true), mediaLayout(item(sending, mine = true)))
    }

    @Test
    fun `a quoted picture keeps the bubble for the quote but still carries its time`() {
        val quote = ReplyPreview(body = "x", mine = true, deleted = false, captureProtected = false)
        assertEquals(MediaLayout(surface = true, metaOnMedia = true), mediaLayout(item(view(), reply = quote)))
    }

    @Test
    fun `anything with words or buttons under the tile keeps the plain bubble`() {
        val plain = MediaLayout(surface = true, metaOnMedia = false)
        assertEquals(plain, mediaLayout(item(view(), body = "caption")))
        assertEquals(plain, mediaLayout(item(view(viewOnce = true))))
        assertEquals(plain, mediaLayout(item(view(state = TransferState.Pending))))
        assertEquals(plain, mediaLayout(item(view(state = TransferState.Failed))))
        assertEquals(plain, mediaLayout(item(view(state = null))))
        assertEquals(plain, mediaLayout(item(view(kind = MessageKind.File))))
        assertEquals(plain, mediaLayout(item(view(kind = MessageKind.VoiceNote))))
        assertEquals(plain, mediaLayout(item(view(), deleted = true)))
        assertEquals(plain, mediaLayout(item(null)))
    }

    @Test
    fun `a sticker stands bare unless it was deleted`() {
        val hash = StickerHash.of(ByteArray(StickerHash.SIZE) { 1 })
        val sticker = StickerView(hash, animated = false, sensitive = false, ready = true, failed = false)
        fun stickerItem(deleted: Boolean) = ChatItem(
            id = "s1",
            mine = true,
            body = null,
            deleted = deleted,
            edited = false,
            state = MessageState.Delivered,
            timeMillis = 0,
            reply = null,
            myReaction = null,
            partnerReaction = null,
            captureProtected = false,
            sticker = sticker,
        )
        assertEquals(MediaLayout(surface = false, metaOnMedia = false), mediaLayout(stickerItem(deleted = false)))
        assertEquals(MediaLayout(surface = true, metaOnMedia = false), mediaLayout(stickerItem(deleted = true)))
    }

    @Test
    fun `only photos and videos are picture tiles`() {
        assertTrue(isVisual(MessageKind.Photo))
        assertTrue(isVisual(MessageKind.Video))
        MessageKind.entries.filter { it != MessageKind.Photo && it != MessageKind.Video }
            .forEach { assertFalse(isVisual(it)) }
    }

    // --- From the row ------------------------------------------------------------------------------------------

    @Test
    fun `only a message of this pairing offers Pin or Star`() {
        // ADR-108 amendment (security review H1): an earlier partner's message is shown but never pinned or starred.
        val earlier = ChatItem.of(row(viewOnce = false))
        assertFalse(earlier.pinnable)
        assertFalse(earlier.starrable)
        val current = ChatItem.of(row(viewOnce = false).copy(thisPairing = true))
        assertTrue(current.pinnable)
        assertTrue(current.starrable)
    }

    private fun row(viewOnce: Boolean) = ChatRow(
        message = MessageEntity(
            id = "m1",
            direction = Direction.Incoming,
            kind = MessageKind.Photo,
            body = null,
            replyTo = null,
            state = MessageState.Delivered,
            failureCode = null,
            createdAt = 0,
            sentAt = null,
            deliveredAt = null,
            readAt = null,
            disappearAfterSeconds = null,
            disappearDeadline = null,
            viewOnce = viewOnce,
            viewOnceConsumed = false,
            edited = false,
            deleted = false,
            attachmentId = "a1",
            retryCount = 0,
            nextAttemptAt = null,
        ),
        myReaction = null,
        partnerReaction = null,
        replyBody = null,
        replyDirection = null,
        replyDeleted = null,
        replyCaptureProtected = null,
        attachmentState = TransferState.Pending,
        attachmentSize = 10,
        attachmentWidth = 4000,
        attachmentHeight = 3000,
    )

    @Test
    fun `the offer's pixel size reaches the bubble, but never for a view-once item`() {
        val shown = checkNotNull(AttachmentView.of(row(viewOnce = false)))
        assertEquals(4000 to 3000, shown.width to shown.height)
        val sealed = checkNotNull(AttachmentView.of(row(viewOnce = true)))
        assertEquals(0 to 0, sealed.width to sealed.height)
    }
}
