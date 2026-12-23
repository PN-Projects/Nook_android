package nook.feature.chat

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import nook.core.common.error.ErrorCode
import nook.core.designsystem.component.NookMessageField
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.secure.ProtectFromCapture
import nook.core.designsystem.secure.SensitiveClipboard
import nook.core.designsystem.theme.Nook
import nook.core.media.LockFreshness
import nook.core.media.freshEnough
import nook.core.protocol.chat.ChatCodec
import nook.core.storage.db.MessageState
import java.text.DateFormat
import java.util.Date

/** The way into chat from the room (UX_SPEC.md section 3.6). */
@Composable
fun ChatEntry(onOpen: () -> Unit, modifier: Modifier = Modifier) {
    NookPrimaryButton(text = stringResource(R.string.chat_open), onClick = onOpen, modifier = modifier)
}

/**
 * The conversation: presence on top, messages newest at the bottom, the composer below (UX_SPEC.md section 3.6).
 * Long-press a message for reply, react, copy, edit and delete.
 */
@Composable
fun ChatScreen(
    viewModel: ChatViewModel,
    freshness: LockFreshness,
    onBack: () -> Unit,
    media: ChatMediaViewModel = hiltViewModel(),
) {
    val items by viewModel.items.collectAsStateWithLifecycle()
    val waiting by viewModel.waiting.collectAsStateWithLifecycle()
    val presence by viewModel.presence.collectAsStateWithLifecycle()
    val typing by viewModel.partnerTyping.collectAsStateWithLifecycle()
    val alert by viewModel.securityAlert.collectAsStateWithLifecycle()
    val hidden by viewModel.notificationsHidden.collectAsStateWithLifecycle()
    val draft by media.draft.collectAsStateWithLifecycle()
    val busy by media.busy.collectAsStateWithLifecycle()
    val problem by media.problem.collectAsStateWithLifecycle()
    val partnerName by media.partnerName.collectAsStateWithLifecycle()
    val deleteOffer by media.deleteOffer.collectAsStateWithLifecycle()
    var viewing by remember { mutableStateOf<ChatItem?>(null) }
    val opener = rememberViewerOpener(freshness, media) { viewing = it }
    var camera by rememberSaveable { mutableStateOf(false) }
    var voice by rememberSaveable { mutableStateOf(false) }
    VisibleWhileResumed(viewModel)
    // The partner may have changed the disappearing timer while the chat was away.
    LifecycleResumeEffect(media) {
        media.reloadSettings()
        onPauseOrDispose { }
    }
    AskForNotifications(hidden)
    // ADR-059: a message its sender protected keeps the window secure while it can be on screen.
    if (items.any { it.protectsWindow }) ProtectFromCapture()
    var replyTo by remember { mutableStateOf<ChatItem?>(null) }
    var editing by remember { mutableStateOf<ChatItem?>(null) }
    Column(
        Modifier
            .fillMaxSize()
            .background(Nook.colors.background)
            .safeDrawingPadding()
            .imePadding(),
    ) {
        Header(presence, typing, onBack, media)
        if (alert) Notice(stringResource(R.string.chat_security_alert))
        if (busy) Notice(stringResource(R.string.media_preparing))
        problem?.let { code ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { Notice(stringResource(problemText(code))) }
                NookQuietButton(text = stringResource(R.string.media_close), onClick = media::dismissProblem)
            }
        }
        Messages(
            items = items,
            viewModel = viewModel,
            media = media,
            onView = opener,
            onReply = {
                editing = null
                replyTo = it
            },
            onEdit = {
                replyTo = null
                editing = it
            },
            modifier = Modifier.weight(1f),
        )
        if (waiting > 0) Notice(pluralStringResource(R.plurals.chat_waiting, waiting, waiting))
        if (voice) VoiceBar(media, onDone = { voice = false })
        Composer(
            viewModel = viewModel,
            replyTo = replyTo,
            editing = editing,
            onDone = {
                replyTo = null
                editing = null
            },
            media = media,
            onCamera = { camera = true },
            onVoice = { voice = true },
        )
    }
    viewing?.let { opened ->
        // A partner's view-once item is consumed as it opens, so the viewer keeps what it opened with; anything else
        // follows the list and closes when it is deleted.
        val shown = if (opened.viewOnceHere) opened else items.firstOrNull { it.id == opened.id }
        shown?.let { MediaViewer(it, media, onClose = { viewing = null }) }
    }
    if (camera) CameraOverlay(media, onClose = { camera = false })
    draft?.let { SendPreview(it, partnerName, replyTo?.id, media) }
    deleteOffer?.let { DeleteOriginalOffer(it, media) }
}

private fun problemText(code: ErrorCode): Int = when (code) {
    ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED -> R.string.media_problem_size
    ErrorCode.MEDIA_UNSUPPORTED_FORMAT, ErrorCode.MEDIA_DECODER_FAILURE -> R.string.media_problem_format
    ErrorCode.CRYPTO_IDENTITY_CHANGED, ErrorCode.PEER_NO_PARTNER -> R.string.media_problem_unverified
    ErrorCode.STORAGE_LOCKED -> R.string.media_problem_locked
    else -> R.string.media_problem_other
}

@Composable
private fun VisibleWhileResumed(viewModel: ChatViewModel) {
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> viewModel.setVisible(true)
                Lifecycle.Event.ON_PAUSE -> viewModel.setVisible(false)
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) viewModel.setVisible(true)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            viewModel.setVisible(false)
        }
    }
}

/** Android 13+: asked once, when chat first opens, unless the person turned message notifications off. */
@Composable
private fun AskForNotifications(hidden: Boolean) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || hidden) return
    var asked by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(Unit) {
        if (!asked) {
            asked = true
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

@Composable
private fun Header(presence: Presence, typing: Boolean, onBack: () -> Unit, media: ChatMediaViewModel) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Nook.spacing.sm, vertical = Nook.spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
    ) {
        NookQuietButton(text = stringResource(R.string.chat_back), onClick = onBack)
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(R.string.chat_title),
                style = Nook.type.title,
                color = Nook.colors.textPrimary,
                modifier = Modifier.semantics { heading() },
            )
            val status = if (typing) R.string.chat_typing else presence.label()
            Text(
                stringResource(status),
                style = Nook.type.caption,
                color = Nook.colors.textSecondary,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        MediaSettingsButton(media)
    }
}

private fun Presence.label(): Int = when (this) {
    Presence.Here -> R.string.chat_presence_here
    Presence.InCall -> R.string.chat_presence_call
    Presence.Connecting -> R.string.chat_presence_connecting
    Presence.Offline -> R.string.chat_presence_offline
}

@Composable
private fun Notice(text: String) {
    Text(
        text,
        style = Nook.type.caption,
        color = Nook.colors.textSecondary,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xxs)
            .semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
private fun Messages(
    items: List<ChatItem>,
    viewModel: ChatViewModel,
    media: ChatMediaViewModel,
    onView: (ChatItem) -> Unit,
    onReply: (ChatItem) -> Unit,
    onEdit: (ChatItem) -> Unit,
    modifier: Modifier,
) {
    val list = rememberLazyListState()
    // Newest first with a reversed layout: the newest message sits at the bottom, next to the composer.
    LaunchedEffect(list, items.size) {
        snapshotFlow { list.firstVisibleItemIndex == 0 }.collect { atNewest -> if (atNewest) viewModel.markRead() }
    }
    LaunchedEffect(list, items.size) {
        snapshotFlow { list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }.collect { last ->
            if (items.isNotEmpty() && last >= items.size - LOAD_MORE_MARGIN && viewModel.canLoadMore) {
                viewModel.loadMore()
            }
        }
    }
    if (items.isEmpty()) {
        Box(modifier.fillMaxWidth().padding(Nook.spacing.lg), contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.chat_empty), style = Nook.type.body, color = Nook.colors.textSecondary)
        }
        return
    }
    LazyColumn(
        state = list,
        reverseLayout = true,
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
    ) {
        items(items, key = { it.id }) { item ->
            Bubble(
                item = item,
                viewModel = viewModel,
                media = media,
                onView = { onView(item) },
                onReply = { onReply(item) },
                onEdit = { onEdit(item) },
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Bubble(
    item: ChatItem,
    viewModel: ChatViewModel,
    media: ChatMediaViewModel,
    onView: () -> Unit,
    onReply: () -> Unit,
    onEdit: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val alignment = if (item.mine) Alignment.CenterEnd else Alignment.CenterStart
    Box(Modifier.fillMaxWidth().padding(horizontal = Nook.spacing.sm), contentAlignment = alignment) {
        Column(
            Modifier
                .widthIn(max = BUBBLE_MAX_WIDTH)
                .background(if (item.mine) Nook.colors.surfaceRaised else Nook.colors.surface, Nook.shapes.card)
                .combinedClickable(
                    onClickLabel = stringResource(R.string.chat_actions),
                    onLongClick = { menu = true },
                    onClick = { menu = true },
                )
                .padding(Nook.spacing.sm),
        ) {
            item.reply?.let { ReplyStrip(it) }
            val attachment = item.attachment
            if (attachment != null && !item.deleted) AttachmentContent(item, attachment, media, onOpen = onView)
            if (attachment == null || item.deleted || !item.body.isNullOrEmpty()) {
                Text(
                    if (item.deleted) stringResource(R.string.chat_deleted) else item.body.orEmpty(),
                    style = Nook.type.body,
                    color = if (item.deleted) Nook.colors.textSecondary else Nook.colors.textPrimary,
                )
            }
            Meta(item)
            Menu(item, menu, viewModel, onDismiss = { menu = false }, onReply = onReply, onEdit = onEdit)
        }
    }
}

@Composable
private fun ReplyStrip(reply: ReplyPreview) {
    val text = if (reply.deleted || reply.body == null) stringResource(R.string.chat_deleted) else reply.body
    Text(
        text,
        style = Nook.type.caption,
        color = Nook.colors.textSecondary,
        maxLines = 2,
        modifier = Modifier.padding(bottom = Nook.spacing.xxs),
    )
}

@Composable
private fun Meta(item: ChatItem) {
    val parts = buildList {
        add(DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(item.timeMillis)))
        if (item.edited && !item.deleted) add(stringResource(R.string.chat_edited))
        if (item.mine) add(stringResource(item.state.label()))
        listOfNotNull(item.myReaction, item.partnerReaction).forEach(::add)
    }
    Text(parts.joinToString(" · "), style = Nook.type.caption, color = Nook.colors.textSecondary)
}

private fun MessageState.label(): Int = when (this) {
    MessageState.Queued, MessageState.Sending -> R.string.chat_state_waiting
    MessageState.Sent -> R.string.chat_state_sent
    MessageState.Delivered -> R.string.chat_state_delivered
    MessageState.Read -> R.string.chat_state_read
    MessageState.Failed -> R.string.chat_state_failed
}

@Composable
private fun Menu(
    item: ChatItem,
    expanded: Boolean,
    viewModel: ChatViewModel,
    onDismiss: () -> Unit,
    onReply: () -> Unit,
    onEdit: () -> Unit,
) {
    val context = LocalContext.current
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        if (item.deleted) {
            Action(R.string.chat_delete) { viewModel.delete(item.id).also { onDismiss() } }
            return@DropdownMenu
        }
        Row(Modifier.padding(horizontal = Nook.spacing.xs)) {
            REACTIONS.forEach { emoji ->
                val chosen = item.myReaction == emoji
                Text(
                    emoji,
                    style = Nook.type.title,
                    modifier = Modifier
                        .sizeIn(minWidth = Nook.spacing.minTouchTarget, minHeight = Nook.spacing.minTouchTarget)
                        .combinedClickable(onClick = {
                            viewModel.react(item.id, if (chosen) "" else emoji)
                            onDismiss()
                        })
                        .padding(Nook.spacing.xs),
                )
            }
        }
        Action(R.string.chat_reply) { onReply().also { onDismiss() } }
        // A protected message is never copied out of Nook (security review L6, ADR-059).
        if (!item.captureProtected) {
            Action(R.string.chat_copy) { SensitiveClipboard.copy(context, item.body.orEmpty()).also { onDismiss() } }
        }
        if (item.mine && item.attachment == null) Action(R.string.chat_edit) { onEdit().also { onDismiss() } }
        Action(if (item.mine) R.string.chat_delete_both else R.string.chat_delete) {
            viewModel.delete(item.id)
            onDismiss()
        }
    }
}

@Composable
private fun Action(label: Int, onClick: () -> Unit) {
    DropdownMenuItem(text = { Text(stringResource(label), style = Nook.type.body) }, onClick = onClick)
}

@Composable
private fun Composer(
    viewModel: ChatViewModel,
    replyTo: ChatItem?,
    editing: ChatItem?,
    onDone: () -> Unit,
    media: ChatMediaViewModel,
    onCamera: () -> Unit,
    onVoice: () -> Unit,
) {
    val state = rememberTextFieldState()
    var protect by rememberSaveable { mutableStateOf(false) }
    // What is typed into a protected message is protected before it is sent too (security review L7).
    if (protect || editing?.protectsWindow == true) ProtectFromCapture()
    LaunchedEffect(editing) { editing?.body?.let { state.setTextAndPlaceCursorAtEnd(it) } }
    LaunchedEffect(state) {
        snapshotFlow { state.text.isNotEmpty() }.collect { typing -> viewModel.typing(typing) }
    }
    Column(Modifier.fillMaxWidth().padding(Nook.spacing.sm)) {
        val context = when {
            editing != null -> stringResource(R.string.chat_editing)
            replyTo != null -> stringResource(R.string.chat_replying)
            else -> null
        }
        if (context != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    context,
                    style = Nook.type.caption,
                    color = Nook.colors.textSecondary,
                    modifier = Modifier.weight(1f),
                )
                NookQuietButton(text = stringResource(R.string.chat_cancel), onClick = {
                    state.clearText()
                    onDone()
                })
            }
        }
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
            if (editing == null) AttachButton(media, onCamera = onCamera, onVoice = onVoice)
            NookMessageField(
                state = state,
                label = stringResource(R.string.chat_composer),
                maxLength = ChatCodec.MAX_TEXT_BYTES / MAX_BYTES_PER_CHAR,
                modifier = Modifier.weight(1f),
            )
            NookPrimaryButton(text = stringResource(R.string.chat_send), onClick = {
                val text = state.text.toString()
                if (text.isNotBlank()) {
                    if (editing != null) {
                        viewModel.edit(editing.id, text)
                    } else {
                        viewModel.send(text, replyTo?.id, protect)
                    }
                    state.clearText()
                    onDone()
                }
            })
        }
        if (editing == null) {
            NookQuietButton(
                text = stringResource(if (protect) R.string.chat_protect_on else R.string.chat_protect_off),
                onClick = { protect = !protect },
            )
        }
        Spacer(Modifier.padding(bottom = Nook.spacing.xxs))
    }
}

private val BUBBLE_MAX_WIDTH = 320.dp
private const val LOAD_MORE_MARGIN = 20

/** Characters bounded so the body always fits the wire limit in UTF-8 (at most 4 bytes per code point). */
private const val MAX_BYTES_PER_CHAR = 4

/** Heart, laughing, surprised, crying, thumbs up, folded hands: the system emoji font draws them (no downloads). */
private val REACTIONS = listOf(
    "\u2764\uFE0F",
    "\uD83D\uDE02",
    "\uD83D\uDE2E",
    "\uD83D\uDE22",
    "\uD83D\uDC4D",
    "\uD83D\uDE4F",
)

/** A partner's view-once item, which opening consumes on this phone. */
internal val ChatItem.viewOnceHere: Boolean get() = !mine && attachment?.viewOnce == true

/**
 * Opens an item in the viewer: a protected or view-once one only with a fresh lock or a new authentication (UX_SPEC.md
 * 3.7, security review M6), and a partner's view-once item only once it is consumed (security review H2).
 */
@Composable
private fun rememberViewerOpener(
    freshness: LockFreshness,
    media: ChatMediaViewModel,
    show: (ChatItem) -> Unit,
): (ChatItem) -> Unit {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val title = stringResource(R.string.media_reauth_title)
    return remember(freshness, media, scope, context, title) {
        // One opening at a time: a second tap while the prompt is up must not consume or show anything twice.
        var opening = false
        val open: (ChatItem) -> Unit = { item ->
            val attachment = item.attachment
            if (!opening && attachment?.ref != null) {
                opening = true
                scope.launch {
                    var consumed = false
                    var shown = false
                    try {
                        val guarded = item.captureProtected || attachment.viewOnce
                        if (guarded && !freshEnough(freshness, context, title)) return@launch
                        if (item.viewOnceHere) {
                            consumed = media.openViewOnce(item.id)
                            if (!consumed) return@launch
                        }
                        show(item)
                        shown = true
                    } finally {
                        opening = false
                        // Used up but never shown (the screen went away): the copy still goes (security re-review L2).
                        if (consumed && !shown) media.shredViewOnce(item.id)
                    }
                }
            }
        }
        open
    }
}
