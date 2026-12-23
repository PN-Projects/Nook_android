package nook.feature.chat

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
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import nook.core.rtc.ChatLink
import nook.core.rtc.ChatTransport
import nook.core.rtc.PeerState
import nook.core.rtc.RoomView
import nook.core.storage.db.ChatRow
import nook.core.storage.db.Direction
import nook.core.storage.db.MessageState
import nook.core.storage.sharing.SharedItem
import nook.core.storage.sharing.SharingSettings
import javax.inject.Inject

/** Where the partner is, from the session alone (M5 presence): nothing else about them is read or sent. */
enum class Presence { Offline, Connecting, Here, InCall }

/** What the reply strip of a message shows. */
class ReplyPreview(val body: String?, val mine: Boolean, val deleted: Boolean, val captureProtected: Boolean) {
    override fun toString(): String = "ReplyPreview(redacted)"
}

/** One row of the conversation, newest first. Bodies never appear in toString. */
// A flat row model: one value per thing the bubble shows.
@Suppress("LongParameterList")
class ChatItem(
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
    /** The photo, video, voice note or file this message offers (M6); null for text. */
    val attachment: AttachmentView? = null,
) {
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
                attachment = AttachmentView.of(row),
            )
        }
    }
}

/** The chat screen's state and actions; every change goes through the chat engine's single writer. */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class ChatViewModel @Inject constructor(
    private val engine: ChatEngine,
    private val notifier: ChatNotifier,
    history: ChatHistory,
    private val transport: ChatTransport,
    private val sharing: SharingSettings,
) : ViewModel() {
    private val cap = MutableStateFlow(FIRST_WINDOW)

    val items: StateFlow<List<ChatItem>> = cap
        .flatMapLatest { history.window(it) }
        .map { rows -> rows.map(ChatItem::of) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_AFTER_MILLIS), emptyList())

    val waiting: StateFlow<Int> =
        history.waiting().stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_AFTER_MILLIS), 0)

    val presence: StateFlow<Presence> = combine(transport.link, transport.room, ::presenceOf)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_AFTER_MILLIS), Presence.Offline)

    val partnerTyping: StateFlow<Boolean> = engine.partnerTyping

    /** A safety notice from the ratchet (a changed identity) or from the session (input only an attacker sends). */
    val securityAlert: StateFlow<Boolean> = combine(engine.securityAlert, transport.room) { ratchet, room ->
        ratchet || room.securityAlert
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_AFTER_MILLIS), false)
    val notificationsHidden: StateFlow<Boolean> = notifier.hidden
    val typingAndReadShared: StateFlow<Boolean> = sharing.shared(SharedItem.TypingAndRead)
    val presenceShared: StateFlow<Boolean> = sharing.shared(SharedItem.Presence)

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

    fun send(body: String, replyTo: String?, captureProtected: Boolean) {
        viewModelScope.launch { engine.send(body, replyTo, captureProtected) }
    }

    fun edit(id: String, body: String) {
        viewModelScope.launch { engine.edit(id, body) }
    }

    fun delete(id: String) {
        viewModelScope.launch { engine.delete(id) }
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
