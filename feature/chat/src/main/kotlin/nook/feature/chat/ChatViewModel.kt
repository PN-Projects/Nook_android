package nook.feature.chat

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import nook.core.common.error.ErrorCode
import nook.core.rtc.ChatLink
import nook.core.rtc.ChatTransport
import nook.core.rtc.PeerState
import nook.core.rtc.RoomView
import nook.core.stickers.StickerHash
import nook.core.stickers.ui.StickerCache
import nook.core.storage.db.AttachmentSource
import nook.core.storage.db.ChatRow
import nook.core.storage.db.Direction
import nook.core.storage.db.MessageKind
import nook.core.storage.db.MessageState
import nook.core.storage.db.TransferState
import nook.core.storage.sharing.SharedItem
import nook.core.storage.sharing.SharingSettings
import javax.inject.Inject

/** Where the partner is, from the session alone (M5 presence): nothing else about them is read or sent. */
enum class Presence { Offline, Connecting, Here, InCall }

/**
 * What the reply strip of a message shows. Compared by value (ADR-111), so an unchanged quote never recomposes its
 * bubble.
 */
@Immutable
data class ReplyPreview(
    val body: String?,
    val mine: Boolean,
    val deleted: Boolean,
    val captureProtected: Boolean,
    /** The quoted message's id, so a tap can show it (ADR-085). */
    val id: String? = null,
) {
    override fun toString(): String = "ReplyPreview(redacted)"
}

/**
 * One row of the conversation, newest first. Bodies never appear in toString.
 *
 * ADR-111: an immutable value, compared by its fields, so Compose skips every bubble whose row did not change when the
 * window is read again, and [ChatViewModel.items] does not emit a window equal to the last one.
 */
// A flat row model: one value per thing the bubble shows.
@Suppress("LongParameterList")
@Immutable
data class ChatItem(
    val id: String,
    val mine: Boolean,
    val body: String?,
    val deleted: Boolean,
    val edited: Boolean,
    val state: MessageState,
    val timeMillis: Long,
    val reply: ReplyPreview?,
    val myReaction: String?,
    val partnerReaction: String?,
    val captureProtected: Boolean,
    /** The photo, video, voice note or file this message offers (M6); null for text and stickers. */
    val attachment: AttachmentView? = null,
    /** The sticker this message carries (M6A); null for anything else. */
    val sticker: StickerView? = null,
    /** The message has a disappearing timer. */
    val disappears: Boolean = false,
    /** A local line (ADR-072): [body] is a stable code, shown in the reader's language, never as a bubble. */
    val system: Boolean = false,
    /** The message belongs to the current pairing, not one kept from an earlier partner (ADR-108 item 5). */
    val ofThisPairing: Boolean = false,
) {
    /**
     * Whether what this message shows may be kept as a sticker (Make sticker, Save to pack): never when its sender
     * protected it or it disappears, since a sticker would outlive both (security review M6A H1, M3; ADR-070).
     */
    val keepable: Boolean get() = !captureProtected && !disappears && !deleted

    /**
     * ADR-108: may be pinned (both phones see the pin): a message of this pairing that is not deleted and not a system
     * line. Never an earlier partner's: the pin would send its identifier, which tells when it was written (item 5).
     */
    val pinnable: Boolean get() = !deleted && !system && ofThisPairing

    /**
     * ADR-108: may be starred (this phone only): never a message its sender protected, one that disappears, or a
     * view-once item, since a star is a way back to something kept.
     */
    val starrable: Boolean get() = pinnable && keepable && attachment?.viewOnce != true

    override fun toString(): String = "ChatItem($state)"

    /**
     * While this row can be on screen the window must be secure (ADR-059): its own text is protected, or it quotes
     * a protected message, whose text the reply strip shows (security review M4).
     */
    val protectsWindow: Boolean get() = (captureProtected && !deleted) || reply?.captureProtected == true

    companion object {
        fun of(row: ChatRow): ChatItem {
            val message = row.message
            val reply = message.replyTo?.let {
                ReplyPreview(
                    body = row.replyBody,
                    mine = row.replyDirection == Direction.Outgoing,
                    deleted = row.replyDeleted == true,
                    captureProtected = row.replyCaptureProtected == true && row.replyDeleted != true,
                    id = it,
                )
            }
            return ChatItem(
                id = message.id,
                mine = message.direction == Direction.Outgoing,
                body = message.body,
                deleted = message.deleted,
                edited = message.edited,
                state = message.state,
                timeMillis = message.createdAt,
                reply = reply,
                myReaction = row.myReaction?.takeIf { it.isNotEmpty() },
                partnerReaction = row.partnerReaction?.takeIf { it.isNotEmpty() },
                captureProtected = message.captureProtected,
                attachment = if (message.kind == MessageKind.Sticker) null else AttachmentView.of(row),
                sticker = StickerView.of(row),
                disappears = message.disappearAfterSeconds != null,
                system = message.kind == MessageKind.System,
                ofThisPairing = row.thisPairing,
            )
        }
    }
}

/**
 * A sticker in the conversation (ADR-070): shown from the sticker library by hash, once its bytes are there. A
 * protected message's sticker counts as sensitive: it stays a plain card until tapped. Compared by value (ADR-111).
 */
@Immutable
data class StickerView(
    val hash: StickerHash,
    val animated: Boolean,
    val sensitive: Boolean,
    val ready: Boolean,
    val failed: Boolean,
    /** A restored sticker nobody chose to fetch yet (ADR-073 item 4). */
    val restorable: Boolean = false,
    /** A restored sticker the partner's phone no longer holds. */
    val unavailable: Boolean = false,
) {
    override fun toString(): String = "StickerView(ready=$ready)"

    companion object {
        fun of(row: ChatRow): StickerView? {
            val message = row.message
            if (message.kind != MessageKind.Sticker) return null
            val hash = row.attachmentHash?.takeIf { it.size == StickerHash.SIZE } ?: return null
            return StickerView(
                hash = StickerHash(hash),
                animated = row.stickerAnimated == true,
                sensitive = row.stickerSensitive == true || message.captureProtected,
                ready = row.stickerReady == true,
                failed = row.attachmentState == TransferState.Failed && row.stickerReady != true,
                restorable = row.attachmentSource == AttachmentSource.Restored && row.attachmentAccepted != true &&
                    row.attachmentState in WAITING,
                unavailable = row.attachmentSource == AttachmentSource.Restored &&
                    row.attachmentFailure == ErrorCode.MEDIA_FILE_UNAVAILABLE.stableId,
            )
        }

        private val WAITING = setOf(TransferState.Pending, TransferState.Transferring)
    }
}

/** The chat screen's state and actions; every change goes through the chat engine's single writer. */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class ChatViewModel @Inject constructor(
    private val engine: ChatEngine,
    private val notifier: ChatNotifier,
    private val history: ChatHistory,
    private val transport: ChatTransport,
    private val sharing: SharingSettings,
    /** Decrypted stickers in bounded memory, for the conversation's sticker messages. */
    val stickerCache: StickerCache,
) : ViewModel() {
    private val cap = MutableStateFlow(FIRST_WINDOW)
    private val windowReadState = MutableStateFlow(false)

    /** ADR-111: the first window was read from storage (empty or not); the "fully drawn" marker waits on it. */
    val windowRead: StateFlow<Boolean> = windowReadState

    /** The last window [items] produced, kept across upstream restarts (see [ReusedWindows]). */
    private val windows = ReusedWindows<ChatItem> { rows, previous -> rows.reuseUnchanged(previous) }

    /**
     * The loaded window. ADR-111: rows that did not change keep their instance from the previous window
     * ([reuseUnchanged], O(n)), so Compose skips their bubbles by a reference check and a decoded thumbnail keyed by
     * the row stays valid; an unchanged window is not emitted again (StateFlow compares by value). The previous
     * window survives a restart of the upstream, so returning to the conversation never shows an empty window first.
     */
    val items: StateFlow<List<ChatItem>> = cap
        .flatMapLatest { history.window(it) }
        .onEach { windowReadState.value = true }
        .map { rows -> windows.next(rows.map(ChatItem::of)) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_AFTER_MILLIS), emptyList())

    val waiting: StateFlow<Int> =
        history.waiting().stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_AFTER_MILLIS), 0)

    val presence: StateFlow<Presence> = combine(transport.link, transport.room, ::presenceOf)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_AFTER_MILLIS), Presence.Offline)

    val partnerTyping: StateFlow<Boolean> = engine.partnerTyping

    /** Something the partner wrote apart did not come early and arrives at the next session (ADR-086). */
    val moreWaiting: StateFlow<Boolean> = engine.moreWaiting

    /** A safety notice from the ratchet (a changed identity) or from the session (input only an attacker sends). */
    val securityAlert: StateFlow<Boolean> = combine(engine.securityAlert, transport.room) { ratchet, room ->
        ratchet || room.securityAlert
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_AFTER_MILLIS), false)
    val notificationsHidden: StateFlow<Boolean> = notifier.hidden

    // The person's own choices, as Settings shows them: kept, and shown, while sharing is paused (ADR-092 item 4).
    val typingAndReadChoice: StateFlow<Boolean> = sharing.choice(SharedItem.TypingAndRead)
    val presenceChoice: StateFlow<Boolean> = sharing.choice(SharedItem.Presence)
    val writeAlertsChoice: StateFlow<Boolean> = sharing.choice(SharedItem.WriteAlerts)
    val earlyTextsChoice: StateFlow<Boolean> = sharing.choice(SharedItem.EarlyTexts)

    /** Applied at once: the next typing, receipt or quiet session follows the new choice. */
    fun setShared(item: SharedItem, on: Boolean) {
        viewModelScope.launch {
            sharing.set(item, on)
            // A "typing" already shown on the partner's phone is cleared at once rather than left to time out.
            if (item == SharedItem.TypingAndRead && !on) engine.stopTyping()
        }
    }

    /** The person scrolled near the oldest loaded message: load more, up to [MAX_WINDOW]. */
    fun loadMore() = cap.update { (it + WINDOW_STEP).coerceAtMost(MAX_WINDOW) }

    val canLoadMore: Boolean get() = cap.value < MAX_WINDOW

    /**
     * ADR-108: grows the loaded window until it holds message [id] (a pin or a star to jump to), when the message is
     * within [MAX_WINDOW] of the newest. False when it is further back, not in the live chat, or storage is locked.
     * O(min(k, MAX_WINDOW) + log n).
     */
    suspend fun reveal(id: String): Boolean {
        val newer = history.newerThan(id, MAX_WINDOW) ?: return false
        if (newer >= MAX_WINDOW) return false
        cap.update { maxOf(it, (newer + 1 + WINDOW_STEP).coerceAtMost(MAX_WINDOW)) }
        return true
    }

    fun send(body: String, replyTo: String?, captureProtected: Boolean) {
        viewModelScope.launch { engine.send(body, replyTo, captureProtected) }
    }

    fun edit(id: String, body: String) {
        viewModelScope.launch { engine.edit(id, body) }
    }

    fun delete(id: String) {
        viewModelScope.launch { engine.delete(id) }
    }

    /** Sends a sticker from the library (hash first: nothing moves if the partner holds it already). */
    fun sendSticker(hash: StickerHash, replyTo: String?) {
        viewModelScope.launch { engine.sendSticker(hash.bytes, replyTo) }
    }

    fun react(id: String, emoji: String) {
        viewModelScope.launch { engine.react(id, emoji) }
    }

    fun typing(active: Boolean) {
        viewModelScope.launch { engine.typing(active) }
    }

    /** The chat is on screen at the newest message (or left): read state and the notification follow. */
    fun setVisible(visible: Boolean) {
        notifier.chatVisible = visible
        // An open chat is a wish to talk: a quiet session is kept for it even when presence is not shared.
        transport.setChatOpen(visible)
        if (visible) {
            notifier.clear()
            viewModelScope.launch { engine.markRead() }
        }
    }

    fun markRead() {
        if (notifier.chatVisible) viewModelScope.launch { engine.markRead() }
    }

    fun setNotificationsHidden(hidden: Boolean) {
        viewModelScope.launch { notifier.setHidden(hidden) }
    }

    override fun onCleared() {
        notifier.chatVisible = false
        transport.setChatOpen(false)
    }

    private companion object {
        const val FIRST_WINDOW = 200
        const val WINDOW_STEP = 200
        const val MAX_WINDOW = 5_000
        const val STOP_AFTER_MILLIS = 5_000L

        fun presenceOf(link: ChatLink?, room: RoomView): Presence = when {
            link?.call == true -> Presence.InCall
            link != null -> Presence.Here
            room.state == PeerState.Connecting -> Presence.Connecting
            else -> Presence.Offline
        }
    }
}
