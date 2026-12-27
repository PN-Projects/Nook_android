package nook.feature.chat.pins

import nook.core.storage.db.MarkedMessage
import nook.core.storage.db.MessageKind

/** What a pin or a star may show of its message (ADR-108 item 4). */
sealed interface MarkPreview {
    /** One line of the message's own text, at most [MarkRules.MAX_PREVIEW] characters. */
    class Text(val text: String) : MarkPreview {
        override fun toString(): String = "Text(redacted)"
    }

    /** A photo, video, voice note, file or sticker: only its kind ("Photo"), never a caption or a thumbnail. */
    class Media(val kind: MessageKind) : MarkPreview

    /** Protected, view-once or disappearing: nothing of it, only "Pinned message". */
    data object Hidden : MarkPreview

    /** Deleted for both: nothing, and the pin goes. */
    data object Deleted : MarkPreview

    /**
     * Not on this phone (not arrived yet, removed, or never a chat message here), or not of this pairing (an earlier
     * partner's message or an imported archive row): nothing of it.
     */
    data object Missing : MarkPreview
}

/**
 * Which messages may be pinned or starred, and what their pins and stars may show (ADR-108). Pure and total.
 *
 * Only messages of the chat's own table qualify, by construction: Intimacy Mode keeps its content in its own store
 * under its own key tier (CLAUDE.md rule 18), so nothing of it can ever be pinned, starred or previewed here.
 */
object MarkRules {
    const val MAX_PREVIEW = 160

    /**
     * Pinnable: a message of the live chat of this pairing, not a system line, not deleted, not an imported archive
     * row. Never one kept from an earlier partner: a pin sends the message's identifier, which carries the time it
     * was written (as replies, ChatEngine.replyOf, security review H1; ADR-108 item 5).
     */
    fun pinnable(message: MarkedMessage?): Boolean =
        message != null && message.thisPairing && message.kind != MessageKind.System && !message.deleted &&
            !message.archived

    /**
     * Starrable: pinnable, and neither protected by its sender, view-once, nor disappearing. A star is a way back to a
     * message kept for later, so it is never offered where the sender asked for the message not to be kept.
     */
    fun starrable(message: MarkedMessage?): Boolean =
        pinnable(message) && message != null && !message.captureProtected && !message.viewOnce &&
            message.disappearAfterSeconds == null

    /** O(b) for a body of b characters (bodies are bounded by the chat codec). */
    fun preview(message: MarkedMessage?): MarkPreview = when {
        message == null || !message.thisPairing || message.kind == MessageKind.System || message.archived ->
            MarkPreview.Missing
        message.deleted -> MarkPreview.Deleted
        message.captureProtected || message.viewOnce || message.disappearAfterSeconds != null -> MarkPreview.Hidden
        message.kind == MessageKind.Text -> oneLine(message.body)?.let(MarkPreview::Text) ?: MarkPreview.Hidden
        else -> MarkPreview.Media(message.kind)
    }

    /** Whitespace runs become one space, trimmed, cut at [MAX_PREVIEW] without splitting a surrogate pair. */
    internal fun oneLine(body: String?): String? {
        if (body.isNullOrBlank()) return null
        val out = StringBuilder(minOf(body.length, MAX_PREVIEW))
        var space = false
        for (char in body) {
            if (out.length >= MAX_PREVIEW) break
            if (char.isWhitespace()) {
                space = out.isNotEmpty()
            } else {
                if (space) out.append(' ')
                space = false
                out.append(char)
            }
        }
        if (out.length > MAX_PREVIEW) out.setLength(MAX_PREVIEW)
        if (out.isNotEmpty() && Character.isHighSurrogate(out[out.length - 1])) out.setLength(out.length - 1)
        return out.toString().takeIf { it.isNotEmpty() }
    }
}
