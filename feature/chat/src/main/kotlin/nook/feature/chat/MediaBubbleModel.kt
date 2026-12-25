package nook.feature.chat

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.transform
import nook.core.common.error.ErrorCode
import nook.core.protocol.transfer.AbortReason
import nook.core.storage.db.MessageKind
import nook.core.storage.db.TransferState
import java.util.Locale

/*
 * The pure half of the media bubbles (ADR-100): what a bubble shows, how big it is, and how often its progress moves.
 * Everything here is O(1) and touches no Android type, so it is checked on the JVM.
 */

/** What a media bubble shows, worked out from the attachment row alone (ADR-100). */
internal sealed interface MediaPhase {
    /** The row is gone: consumed, shredded or deleted from the vault. [opened]: it was a view-once item. */
    data class Gone(val opened: Boolean) : MediaPhase

    /**
     * The transfer ended without the file; [text] says why. A failed transfer is terminal in TransferEngine (no
     * protocol message restarts it), so the bubble offers no retry here; see [Offered.retry] for the one that exists.
     */
    data class Failed(val text: Int) : MediaPhase

    /**
     * Offered by the partner (or restorable) and not accepted yet: the download arrow and the size. [retry]: an
     * earlier accept stopped because this phone was full; accepting again is the retry.
     */
    data class Offered(val restored: Boolean, val retry: Boolean) : MediaPhase

    /** Moving on the transfer channel, or accepted and queued: the ring and the cancel. [sending]: this phone sends. */
    data class Moving(val sending: Boolean) : MediaPhase

    /** Held on this phone: tap to view, or play inline for a voice note. */
    data object Ready : MediaPhase
}

/**
 * The phase of [attachment] in a bubble written by this phone when [mine]. The same rules the conversation always
 * used (an offer waits for the tap, FR-MEDIA-6; a restored item is fetched like an offer, ADR-073), now as one total
 * function: every row maps to exactly one phase. O(1).
 */
internal fun mediaPhase(mine: Boolean, attachment: AttachmentView): MediaPhase {
    val state = attachment.state ?: return MediaPhase.Gone(opened = attachment.consumed || attachment.viewOnce)
    // Fetched from the partner's phone: an offer, or a restored item of either side.
    val fetched = !mine || attachment.restored
    return when {
        state == TransferState.Failed -> MediaPhase.Failed(failureText(attachment, mine))
        state == TransferState.Complete -> MediaPhase.Ready
        fetched && !attachment.accepted -> MediaPhase.Offered(
            restored = attachment.restored,
            retry = attachment.failure == ErrorCode.STORAGE_FULL.stableId,
        )
        fetched || state == TransferState.Transferring -> MediaPhase.Moving(sending = !fetched)
        // My own item the partner has not started fetching: it is here already, so it opens.
        else -> MediaPhase.Ready
    }
}

/** Photos and videos are drawn as a picture tile; everything else as a file row (ADR-100). */
internal fun isVisual(kind: MessageKind): Boolean = kind == MessageKind.Photo || kind == MessageKind.Video

/**
 * How a media message's row is laid out (ADR-100). [metaOnMedia]: the time and ticks sit on a scrim in the tile's
 * bottom corner, because nothing follows the tile; [surface]: the bubble keeps its tonal background (a bare picture
 * with no quote above it drops it, as messengers do).
 */
internal data class MediaLayout(val surface: Boolean, val metaOnMedia: Boolean)

/**
 * The layout of [item]'s row: a sticker stands bare as before (ADR-070); anything that is not a picture tile keeps
 * the plain bubble. O(1).
 */
internal fun mediaLayout(item: ChatItem): MediaLayout {
    if (item.sticker != null && !item.deleted) return STICKER
    val attachment = item.attachment
    if (attachment == null || item.deleted || !isVisual(attachment.kind)) return PLAIN
    val phase = mediaPhase(item.mine, attachment)
    val tileOnly = item.body.isNullOrEmpty() && !attachment.viewOnce &&
        (phase == MediaPhase.Ready || phase is MediaPhase.Moving)
    return if (tileOnly) MediaLayout(surface = item.reply != null, metaOnMedia = true) else PLAIN
}

private val PLAIN = MediaLayout(surface = true, metaOnMedia = false)
private val STICKER = MediaLayout(surface = false, metaOnMedia = false)

/** A tile's size in dp. */
internal data class TileSize(val width: Float, val height: Float)

/**
 * The tile for a picture of [width] x [height] pixels, sized before any byte of it arrives (ADR-100): as wide as
 * [maxWidth] allows, no taller than [maxHeight], neither side under [minSide]. The aspect ratio is clamped to
 * [MIN_ASPECT]..[MAX_ASPECT] so a forged or extreme size can never make a sliver or a wall; an unknown size (0, or a
 * view-once item, which shows nothing of itself) is square. Total for any input, O(1).
 */
internal fun mediaTileSize(width: Int, height: Int, maxWidth: Float, maxHeight: Float, minSide: Float): TileSize {
    val widest = maxWidth.takeIf { it.isFinite() && it > 0f } ?: return TileSize(0f, 0f)
    val tallest = maxHeight.takeIf { it.isFinite() && it > 0f } ?: widest
    val floor = minSide.takeIf { it.isFinite() && it > 0f }?.coerceAtMost(minOf(widest, tallest)) ?: 0f
    val aspect = if (width > 0 && height > 0) {
        (width.toFloat() / height).coerceIn(MIN_ASPECT, MAX_ASPECT)
    } else {
        1f
    }
    var w = widest
    var h = w / aspect
    if (h > tallest) {
        h = tallest
        w = h * aspect
    }
    return TileSize(w.coerceIn(floor, widest), h.coerceIn(floor, tallest))
}

/** Tall pictures are shown no narrower than 9:16; wide ones no flatter than 2:1. */
internal const val MIN_ASPECT = 9f / 16f
internal const val MAX_ASPECT = 2f

/**
 * A byte count as a short size label: "512 B", "12 KB", "2.4 MB", "1.1 GB" (binary units, as the conversation has
 * always shown them). Negative counts read as 0 B. O(1).
 */
internal fun sizeLabel(bytes: Long, locale: Locale = Locale.getDefault()): String {
    val count = bytes.coerceAtLeast(0)
    return when {
        count >= GIB -> String.format(locale, "%.1f GB", count / GIB.toDouble())
        count >= MIB -> String.format(locale, "%.1f MB", count / MIB.toDouble())
        count >= KIB -> "${count / KIB} KB"
        else -> "$count B"
    }
}

/** A length as "0:07", "12:34" or "1:02:03"; negative lengths read as 0:00. O(1). */
internal fun durationLabel(millis: Long): String {
    val seconds = millis.coerceAtLeast(0) / MILLIS_PER_SECOND
    val hours = seconds / SECONDS_PER_HOUR
    val minutes = seconds % SECONDS_PER_HOUR / SECONDS_PER_MINUTE
    val rest = seconds % SECONDS_PER_MINUTE
    return if (hours > 0) {
        "%d:%02d:%02d".format(Locale.ROOT, hours, minutes, rest)
    } else {
        "%d:%02d".format(Locale.ROOT, minutes, rest)
    }
}

/** [done] of [total] as 0..1; 0 when the total is unknown, never NaN. O(1). */
internal fun progressFraction(done: Long, total: Long): Float =
    if (total > 0) (done.toDouble() / total).toFloat().coerceIn(0f, 1f) else 0f

/**
 * The live progress of message [messageId], from whichever direction moves it now, as 0..1; null when neither
 * running transfer is this message's. O(1).
 */
internal fun liveFraction(messageId: String, incoming: TransferProgress?, outgoing: TransferProgress?): Float? {
    val mine = incoming?.takeIf { it.messageId == messageId } ?: outgoing?.takeIf { it.messageId == messageId }
    return mine?.let { progressFraction(it.done, it.total) }
}

/**
 * At most one value per [periodMillis] (ADR-100: a bubble's progress moves at most 10 times a second), always the
 * latest: values arriving in between are conflated, and the last one is never lost. The first value goes at once.
 * O(1) memory: the conflated buffer holds one value.
 */
internal fun <T> Flow<T>.throttleLatest(periodMillis: Long): Flow<T> = conflate().transform {
    emit(it)
    delay(periodMillis)
}

/** 10 Hz: smooth enough for an eased ring, far below a frame per chunk. */
internal const val PROGRESS_PERIOD_MILLIS = 100L

private fun failureText(attachment: AttachmentView, mine: Boolean): Int =
    if (attachment.restored) restoreFailureText(attachment.failure) else failureText(attachment.failure, mine)

/** A restored item that did not come: the partner's phone no longer holds it, or stopped sharing it (ADR-073). */
private fun restoreFailureText(failure: Int?): Int = when (failure) {
    ErrorCode.MEDIA_FILE_UNAVAILABLE.stableId -> R.string.media_restore_unavailable
    TransferEngine.abortCode(AbortReason.Declined) -> R.string.media_restore_skipped
    else -> R.string.media_restore_failed
}

private fun failureText(failure: Int?, mine: Boolean): Int = when (failure) {
    TransferEngine.abortCode(AbortReason.Declined) ->
        if (mine) R.string.media_declined_by_partner else R.string.media_declined
    TransferEngine.abortCode(AbortReason.Cancelled) -> R.string.media_cancelled
    else -> if (mine) R.string.media_send_failed else R.string.media_receive_failed
}

private const val KIB = 1024L
private const val MIB = KIB * 1024
private const val GIB = MIB * 1024
private const val MILLIS_PER_SECOND = 1000L
private const val SECONDS_PER_MINUTE = 60L
private const val SECONDS_PER_HOUR = 3600L
