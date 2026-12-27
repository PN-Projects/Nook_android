package nook.feature.chat

import android.Manifest
import android.os.Build
import androidx.activity.compose.ReportDrawnWhen
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import nook.core.common.error.ErrorCode
import nook.core.designsystem.component.NookAvatar
import nook.core.designsystem.component.NookBadge
import nook.core.designsystem.component.NookDropdownMenu
import nook.core.designsystem.component.NookEmptyState
import nook.core.designsystem.component.NookIcon
import nook.core.designsystem.component.NookIconButton
import nook.core.designsystem.component.NookMessageField
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.component.NookSkeletonBubbles
import nook.core.designsystem.component.UsMotif
import nook.core.designsystem.component.nookWallpaper
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.secure.ProtectFromCapture
import nook.core.designsystem.secure.SensitiveClipboard
import nook.core.designsystem.theme.Nook
import nook.core.media.LocalThumbnailMemory
import nook.core.media.LockFreshness
import nook.core.media.freshEnough
import nook.core.media.rememberThumbnailMemory
import nook.core.protocol.chat.ChatCodec
import nook.core.stickers.StickerHash
import nook.core.stickers.ui.StickerCache
import nook.core.stickers.ui.StickerImage
import nook.core.storage.db.MessageKind
import nook.core.storage.db.SystemLines
import nook.feature.chat.callnote.CallNoteDialog
import nook.feature.chat.callnote.CallNoteViewModel
import nook.feature.chat.callnote.LocalCallNoteOpener
import nook.feature.chat.pins.ChatMarksViewModel
import nook.feature.chat.pins.MarkMenu
import nook.feature.chat.pins.MarkProblem
import nook.feature.chat.pins.MarkProblemLine
import nook.feature.chat.pins.MarksPage
import nook.feature.chat.pins.PinActions
import nook.feature.chat.pins.PinnedBar
import nook.feature.chat.pins.PinnedPage
import nook.feature.chat.pins.PinnedRow
import nook.feature.chat.pins.StarredPage
import nook.feature.chat.voice.HoldToRecordHint
import nook.feature.chat.voice.HoldToRecordMic
import nook.feature.chat.voice.LocalVoiceNotes
import nook.feature.chat.voice.RecordingDisclosure
import nook.feature.chat.voice.RecordingStrip
import nook.feature.chat.voice.VoiceComposer
import nook.feature.chat.voice.VoiceGesture
import nook.feature.chat.voice.VoiceNoteViewModel
import nook.feature.chat.voice.VoiceNotes
import nook.feature.chat.voice.VoiceSink
import nook.feature.chat.voice.rememberVoiceComposer
import nook.feature.chat.voice.voiceDisclosure
import java.time.Instant
import java.time.ZoneId

/** One entry of the conversation header's overflow menu, added by the app. */
class ChatMenuEntry(val label: String, val icon: ImageVector, val onClick: () -> Unit)

/**
 * What the app puts into the conversation from features chat may not import (ARCHITECTURE.md section 3): the call
 * buttons of the header, the banners under it (a ringing call, a restore), overflow entries, and extra choices at
 * the end of the attach sheet (ADR-100: a sealed letter).
 */
class ChatChrome(
    val calls: @Composable RowScope.() -> Unit = {},
    val banners: @Composable () -> Unit = {},
    val menu: List<ChatMenuEntry> = emptyList(),
    val attach: List<ChatMenuEntry> = emptyList(),
) {
    /** The same chrome with chat's own [entry] first in the overflow (ADR-108: Starred messages). */
    fun withMenuEntry(entry: ChatMenuEntry): ChatChrome = ChatChrome(calls, banners, listOf(entry) + menu, attach)
}

/**
 * The conversation, the app's home (ADR-074, UX_SPEC.md section 3.6): the header with the partner, presence and
 * calls, messages newest at the bottom in grouped bubbles, the composer below. Long-press or tap a message for
 * reply, react, copy, edit and delete; swipe it right to reply.
 */
@Composable
fun ChatScreen(
    viewModel: ChatViewModel,
    freshness: LockFreshness,
    onOpenSpace: () -> Unit,
    media: ChatMediaViewModel = hiltViewModel(),
    stickers: ChatStickers? = null,
    chrome: ChatChrome = ChatChrome(),
    voiceNotes: VoiceNoteViewModel = hiltViewModel(),
    marks: ChatMarksViewModel = hiltViewModel(),
    callNotes: CallNoteViewModel = hiltViewModel(),
) {
    val items by viewModel.items.collectAsStateWithLifecycle()
    // ADR-111: an unlocked start is fully drawn once the first window of messages is on screen (reportFullyDrawn).
    val windowRead by viewModel.windowRead.collectAsStateWithLifecycle()
    ReportDrawnWhen { windowRead }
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
    VisibleWhileResumed(viewModel)
    val voice = rememberVoiceNotes(voiceNotes, items, freshness, presence)
    // The partner may have changed the disappearing timer while the chat was away.
    LifecycleResumeEffect(media) {
        media.reloadSettings()
        onPauseOrDispose { }
    }
    AskForNotifications(hidden)
    // ADR-059: a message its sender protected keeps the window secure while it can be on screen. O(n), once per window
    // read (ADR-111), not on every recomposition.
    val protects = remember(items) { items.any { it.protectsWindow } }
    if (protects) ProtectFromCapture()
    // ADR-108: pins (both phones) and stars (this phone), the pages over the conversation, and jumps to a message.
    val pinned by marks.pinned.collectAsStateWithLifecycle()
    val starredIds by marks.starredIds.collectAsStateWithLifecycle()
    val markProblem by marks.problem.collectAsStateWithLifecycle()
    var page by rememberSaveable { mutableStateOf<MarksPage?>(null) }
    val jump = rememberJump(viewModel)
    val pinActions = PinActions(
        onJump = { id ->
            page = null
            jump.go(id)
        },
        onUnpin = marks::unpin,
        onShowAll = { page = MarksPage.Pinned },
    )
    if (page != null) {
        MarksPages(page, pinned, pinActions, marks, partnerName) { page = null }
        return
    }
    val markMenu = rememberMarkMenu(pinned, starredIds, marks)
    val starredEntry = ChatMenuEntry(stringResource(R.string.chat_starred_title), NookIcons.Star) {
        page = MarksPage.Starred
    }
    var replyTo by remember { mutableStateOf<ChatItem?>(null) }
    var editing by remember { mutableStateOf<ChatItem?>(null) }
    // ADR-114: the call note behind a "Call note" line, by the line's id.
    var openNote by rememberSaveable { mutableStateOf<String?>(null) }
    val flow = remember { StickerFlow() }
    val sticker = StickerActions(
        cache = viewModel.stickerCache,
        onSave = { hash: StickerHash -> flow.saving = hash }.takeIf { stickers != null },
        onMake = { source: MakeStickerSource -> flow.making = source }.takeIf { stickers != null },
    )
    val sendSticker = { hash: StickerHash ->
        viewModel.sendSticker(hash, replyTo?.id)
        replyTo = null
        flow.tray = false
    }
    Column(
        Modifier
            .fillMaxSize()
            .background(Nook.colors.background)
            .safeDrawingPadding()
            .imePadding(),
    ) {
        val headerChrome = chrome.withMenuEntry(starredEntry)
        Header(presence, typing, partnerName, onOpenSpace, headerChrome.calls) { Overflow(media, headerChrome.menu) }
        Pinned {
            PinnedRegion(pinned, pinActions, markProblem, jump.missed, marks::dismissProblem)
            chrome.banners()
            if (alert) Notice(stringResource(R.string.chat_security_alert))
            if (busy) Notice(stringResource(R.string.media_preparing))
            MoreWaitingNotice(viewModel)
            problem?.let { ProblemNotice(it, media) }
        }
        // ADR-111: decoded thumbnails stay in bounded memory while the conversation is composed (never on disk), and
        // only for the rows the window still holds: a deleted, disappeared or shredded message's picture leaves with
        // its row. O(n) once per window read.
        val thumbnails = rememberThumbnailMemory()
        LaunchedEffect(thumbnails, items) { thumbnails.retainOnly(items.mapNotNull { it.attachment?.thumbnail }) }
        CompositionLocalProvider(
            LocalVoiceNotes provides voice,
            LocalThumbnailMemory provides thumbnails,
            LocalCallNoteOpener provides { line: String -> openNote = line },
        ) {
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
                sticker = sticker,
                modifier = Modifier.weight(1f),
                marks = markMenu,
                jump = jump,
                partnerName = partnerName,
                loading = !windowRead,
            )
        }
        if (waiting > 0) Notice(pluralStringResource(R.plurals.chat_waiting, waiting, waiting))
        // The tray sits above the composer, inside this window, so the chat's capture protection covers it.
        if (editing == null) stickers?.let { Tray(it, flow, sendSticker) }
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
            voice = voiceNotes,
            onStickers = { flow.tray = !flow.tray }.takeIf { stickers != null },
            extras = chrome.attach,
        )
    }
    viewing?.let { opened ->
        // A partner's view-once item is consumed as it opens, so the viewer keeps what it opened with; anything else
        // follows the list and closes when it is deleted.
        val shown = if (opened.viewOnceHere) opened else items.firstOrNull { it.id == opened.id }
        shown?.let { MediaViewer(it, media, onClose = { viewing = null }) }
    }
    if (camera) CameraOverlay(media, onClose = { camera = false })
    draft?.let { pending ->
        if (flow.making == null) {
            SendPreview(
                pending,
                partnerName,
                replyTo?.id,
                media,
                onMakeSticker = { source: MakeStickerSource ->
                    flow.fromDraft = true
                    flow.making = source
                }.takeIf { stickers != null }
            )
        }
    }
    stickers?.let { StickerOverlays(it, flow, media, sendSticker) }
    deleteOffer?.let { DeleteOriginalOffer(it, media) }
    CallNoteDialog(openNote, callNotes, onClose = { openNote = null })
}

/** The page open over the conversation (ADR-108): all pins, or the starred messages. */
@Composable
private fun MarksPages(
    page: MarksPage?,
    pinned: List<PinnedRow>,
    actions: PinActions,
    marks: ChatMarksViewModel,
    partnerName: String,
    onBack: () -> Unit,
) {
    when (page) {
        MarksPage.Pinned -> PinnedPage(pinned, actions, onBack)
        MarksPage.Starred -> {
            val starred by marks.starred.collectAsStateWithLifecycle()
            StarredPage(starred, partnerName, actions.onJump, { marks.unstar(it) }, onBack)
        }
        null -> Unit
    }
}

/**
 * A request to show one message (ADR-108): it is made part of the loaded window when it is close enough, then the list
 * scrolls to it ([Messages]). When it is further back than the window can grow, no longer here, or does not appear
 * within [JUMP_WAIT_MILLIS], [missed] shows a calm line for a few seconds.
 */
@Stable
internal class JumpState {
    var target by mutableStateOf<String?>(null)
        private set
    var missed by mutableStateOf(false)

    fun go(id: String) {
        missed = false
        target = id
    }

    fun done() {
        target = null
    }

    fun miss() {
        target = null
        missed = true
    }
}

@Composable
private fun rememberJump(viewModel: ChatViewModel): JumpState {
    val jump = remember { JumpState() }
    LaunchedEffect(jump.target) {
        val id = jump.target ?: return@LaunchedEffect
        if (viewModel.items.value.none { it.id == id } && !viewModel.reveal(id)) return@LaunchedEffect jump.miss()
        delay(JUMP_WAIT_MILLIS)
        if (jump.target == id) jump.miss()
    }
    LaunchedEffect(jump.missed) {
        if (jump.missed) {
            delay(MISSED_LINGER_MILLIS)
            jump.missed = false
        }
    }
    return jump
}

/** ADR-086: something the partner wrote apart arrives at the next session. */
@Composable
private fun MoreWaitingNotice(viewModel: ChatViewModel) {
    val more by viewModel.moreWaiting.collectAsStateWithLifecycle()
    if (more) Notice(stringResource(R.string.chat_more_waiting))
}

@Composable
private fun ProblemNotice(code: ErrorCode, media: ChatMediaViewModel) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { Notice(stringResource(problemText(code))) }
        NookQuietButton(text = stringResource(R.string.media_close), onClick = media::dismissProblem)
    }
}

/** Which sticker surface is open over the chat. */
@Stable
private class StickerFlow {
    var tray by mutableStateOf(false)
    var saving by mutableStateOf<StickerHash?>(null)
    var making by mutableStateOf<MakeStickerSource?>(null)

    /** The source was a draft imported only for this sticker. */
    var fromDraft by mutableStateOf(false)
}

@Composable
private fun Tray(stickers: ChatStickers, flow: StickerFlow, onSend: (StickerHash) -> Unit) {
    if (flow.tray) stickers.tray(onSend) { flow.tray = false }
}

@Composable
private fun StickerOverlays(
    stickers: ChatStickers,
    flow: StickerFlow,
    media: ChatMediaViewModel,
    onSend: (StickerHash) -> Unit,
) {
    flow.saving?.let { hash -> stickers.saveToPack(hash) { flow.saving = null } }
    flow.making?.let { source ->
        stickers.make(source, onSend) {
            flow.making = null
            // A file imported only to make this sticker leaves the vault again.
            if (flow.fromDraft) media.discardDraft()
            flow.fromDraft = false
        }
    }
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

/**
 * The conversation header (ADR-074 item 2): the Us motif and the partner's name, with presence or typing under it,
 * open Our space; then the call buttons the app adds and the overflow menu.
 */
@Composable
internal fun Header(
    presence: Presence,
    typing: Boolean,
    partnerName: String,
    onOpenSpace: () -> Unit,
    calls: @Composable RowScope.() -> Unit,
    overflow: @Composable () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(Nook.colors.surface)
            .padding(Nook.spacing.xxs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val spaceLabel = stringResource(R.string.chat_open_space)
        Row(
            Modifier
                .weight(1f)
                .clip(Nook.shapes.pill)
                .clickable(onClickLabel = spaceLabel, role = Role.Button, onClick = onOpenSpace)
                .padding(horizontal = Nook.spacing.xs, vertical = Nook.spacing.xxs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
        ) {
            PartnerAvatar(partnerName, here = presence == Presence.Here)
            Column(Modifier.weight(1f)) {
                Text(
                    partnerName.ifBlank { stringResource(R.string.chat_title) },
                    style = Nook.type.title,
                    color = Nook.colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { heading() },
                )
                val status = if (typing) R.string.chat_typing else presence.label()
                Text(
                    stringResource(status),
                    style = Nook.type.caption,
                    color = if (typing || presence == Presence.Here) Nook.colors.us else Nook.colors.textSecondary,
                    maxLines = 1,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
        calls(this)
        overflow()
    }
}

/**
 * The partner's initial on their accent with a small "here now" dot (ADR-085), or the couple motif before a name is
 * known. Decorative: the name and status beside it are what TalkBack reads.
 */
@Composable
private fun PartnerAvatar(name: String, here: Boolean) {
    Box(Modifier.size(AVATAR_SIZE)) {
        if (name.isBlank()) {
            UsMotif(closeness = 1f, contentDescription = "", size = AVATAR_SIZE)
        } else {
            NookAvatar(initial = name.trim(), size = AVATAR_SIZE)
        }
        if (here) {
            Box(
                Modifier
                    .align(Alignment.BottomEnd)
                    .size(PRESENCE_DOT)
                    .clip(CircleShape)
                    .background(Nook.colors.surface)
                    .padding(PRESENCE_RING)
                    .clip(CircleShape)
                    .background(Nook.colors.success),
            )
        }
    }
}

/** The header's overflow: media and disappearing settings, then what the app adds (Our space, the vault, Settings). */
@Composable
private fun Overflow(media: ChatMediaViewModel, entries: List<ChatMenuEntry>) {
    var open by remember { mutableStateOf(false) }
    var mediaSettings by remember { mutableStateOf(false) }
    Box {
        NookIconButton(NookIcons.More, stringResource(R.string.chat_more), onClick = { open = true })
        NookDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.chat_media_settings), style = Nook.type.body) },
                leadingIcon = { NookIcon(NookIcons.Timer) },
                onClick = {
                    open = false
                    mediaSettings = true
                },
            )
            entries.forEach { entry ->
                DropdownMenuItem(
                    text = { Text(entry.label, style = Nook.type.body) },
                    leadingIcon = { NookIcon(entry.icon) },
                    onClick = {
                        open = false
                        entry.onClick()
                    },
                )
            }
        }
        MediaSettingsMenu(media, expanded = mediaSettings, onDismiss = { mediaSettings = false })
    }
}

private fun Presence.label(): Int = when (this) {
    Presence.Here -> R.string.chat_presence_here
    Presence.InCall -> R.string.chat_presence_call
    Presence.Connecting -> R.string.chat_presence_connecting
    Presence.Offline -> R.string.chat_presence_offline
}

/** A quiet status line under the header or above the composer, as a centred pill (ADR-085). */
@Composable
private fun Notice(text: String) {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xxs),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = Nook.type.caption,
            color = Nook.colors.textSecondary,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .background(Nook.colors.surfaceRaised, Nook.shapes.pill)
                .padding(horizontal = Nook.spacing.sm, vertical = Nook.spacing.xxs)
                .semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

/**
 * ADR-108: a pin or a star asked for a message: once it is loaded, [arrive] scrolls to it and lights it as a quote
 * does. O(n) per window change while a request waits.
 */
@Composable
private fun FollowJump(jump: JumpState, items: List<ChatItem>, arrive: (Int, String) -> Unit) {
    LaunchedEffect(jump.target, items) {
        val id = jump.target ?: return@LaunchedEffect
        val index = items.indexOfFirst { it.id == id }
        if (index < 0) return@LaunchedEffect
        jump.done()
        arrive(index, id)
    }
}

/** ADR-108: the pinned bar, a pin or star refusal, and a jump that could not reach its message. */
@Composable
private fun PinnedRegion(
    pinned: List<PinnedRow>,
    actions: PinActions,
    problem: MarkProblem?,
    missed: Boolean,
    onDismiss: () -> Unit,
) {
    PinnedBar(pinned, actions)
    problem?.let { MarkProblemLine(it, onDismiss) }
    if (missed) Notice(stringResource(R.string.chat_jump_unavailable))
}

/** ADR-108: what the action card needs to offer Pin or Unpin and Star or Unstar. O(p) once per pin change. */
@Composable
private fun rememberMarkMenu(pinned: List<PinnedRow>, starred: Set<String>, marks: ChatMarksViewModel): MarkMenu =
    MarkMenu(
        pinned = remember(pinned) { pinned.mapTo(HashSet()) { it.messageId } },
        starred = starred,
        onPin = { id, pin -> if (pin) marks.pin(id) else marks.unpin(id) },
        onStar = { id, star -> if (star) marks.star(id) else marks.unstar(id) },
    )

/** Rows of one kind share composition slots as the list scrolls (ADR-085). */
private fun ChatItem.rowType(): Int = when {
    system -> ROW_SYSTEM
    sticker != null -> ROW_STICKER
    attachment != null -> ROW_MEDIA
    else -> ROW_TEXT
}

@Composable
private fun Messages(
    items: List<ChatItem>,
    viewModel: ChatViewModel,
    media: ChatMediaViewModel,
    onView: (ChatItem) -> Unit,
    onReply: (ChatItem) -> Unit,
    onEdit: (ChatItem) -> Unit,
    sticker: StickerActions,
    modifier: Modifier,
    marks: MarkMenu,
    jump: JumpState,
    partnerName: String,
    loading: Boolean = false,
) {
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    // ADR-122: with reduced motion every jump in the list is instant.
    val reduceMotion = Nook.motion.reduceMotion
    // A tapped quote scrolls to its original when it is loaded and lights it up briefly. O(n) once, on the tap.
    var flash by remember { mutableStateOf<String?>(null) }
    // Runs in the screen's scope, so clearing a jump request does not cancel the scroll.
    val goTo: (Int, String, Boolean) -> Unit = { index, id, animate ->
        scope.launch {
            if (animate) list.animateScrollToItem(index) else list.scrollToItem(index)
            flash = id
            delay(FLASH_MILLIS)
            if (flash == id) flash = null
        }
    }
    val showQuoted: (String) -> Unit = { id ->
        val index = items.indexOfFirst { it.id == id }
        if (index >= 0) goTo(index, id, !reduceMotion)
    }
    FollowJump(jump, items) { index, id -> goTo(index, id, !reduceMotion) }
    // Newest first with a reversed layout: the newest message sits at the bottom, next to the composer.
    LaunchedEffect(list, items.size) {
        snapshotFlow { list.firstVisibleItemIndex == 0 }.collect { atNewest -> if (atNewest) viewModel.markRead() }
    }
    // ADR-122: the "New messages" divider. Stepped before the follow below, so it sees where the list was.
    val divider = rememberUnreadDivider(items, list)
    FollowNewest(items, list, reduceMotion)
    LaunchedEffect(list, items.size) {
        snapshotFlow { list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }.collect { last ->
            if (items.isNotEmpty() && last >= items.size - LOAD_MORE_MARGIN && viewModel.canLoadMore) {
                viewModel.loadMore()
            }
        }
    }
    if (items.isEmpty()) return NoMessages(loading, modifier)
    // O(n) over the loaded window, again only when the window changes.
    val shapes = remember(items) { rowShapes(items, ZoneId.systemDefault()) }
    val unread = remember(items) { unreadCount(items) }
    Box(modifier.fillMaxWidth().nookWallpaper()) {
        LazyColumn(
            state = list,
            reverseLayout = true,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = Nook.spacing.xs),
        ) {
            itemsIndexed(
                items,
                key = { _, item -> item.id },
                contentType = { _, item -> item.rowType() },
            ) { index, item ->
                val shape = shapes.getOrNull(index) ?: RowShape(tail = true, runTop = true, day = null)
                Column {
                    shape.day?.let { DatePill(it) }
                    if (item.id == divider.anchor) UnreadDividerLine()
                    if (item.system) {
                        SystemLine(item, partnerName)
                    } else {
                        Bubble(
                            item = item,
                            shape = shape,
                            viewModel = viewModel,
                            media = media,
                            onView = { onView(item) },
                            onReply = { onReply(item) },
                            onEdit = { onEdit(item) },
                            sticker = sticker,
                            highlighted = flash == item.id,
                            onQuote = showQuoted,
                            marks = marks,
                        )
                    }
                }
            }
        }
        FloatingDate(list, items, Modifier.align(Alignment.TopCenter))
        val away by remember { derivedStateOf { list.firstVisibleItemIndex > JUMP_AFTER } }
        // ADR-122: with reduced motion the button appears and the list jumps, without fades or scrolling.
        val fade = Nook.motion.duration(Nook.motion.shortMillis)
        AnimatedVisibility(
            visible = away,
            enter = fadeIn(tween(fade)) + scaleIn(tween(fade), JUMP_SCALE),
            exit = fadeOut(tween(fade)) + scaleOut(tween(fade), JUMP_SCALE),
            modifier = Modifier.align(Alignment.BottomEnd).padding(Nook.spacing.sm),
        ) {
            JumpToNewest(
                unread = unread,
                onClick = { scope.launch { list.jumpToNewest(reduceMotion) } },
                modifier = Modifier,
            )
        }
    }
}

/**
 * Back to the newest message: a long way back jumps most of it at once, then animates the rest (no slow crawl); with
 * reduced motion it jumps all the way (ADR-122).
 */
private suspend fun LazyListState.jumpToNewest(reduceMotion: Boolean) {
    if (reduceMotion) {
        scrollToItem(0)
        return
    }
    if (firstVisibleItemIndex > FAR) scrollToItem(NEAR)
    animateScrollToItem(0)
}

/** ADR-122: while the first window is read, placeholder bubbles, not "Say hello"; then the empty state. */
@Composable
private fun NoMessages(loading: Boolean, modifier: Modifier) {
    Box(modifier.fillMaxWidth().nookWallpaper(), contentAlignment = Alignment.Center) {
        if (loading) {
            NookSkeletonBubbles(Modifier.align(Alignment.BottomCenter))
        } else {
            NookEmptyState(
                headline = stringResource(R.string.chat_empty_title),
                caption = stringResource(R.string.chat_empty),
            )
        }
    }
}

/**
 * ADR-122: the "New messages" divider for the loaded window ([UnreadDivider]); stepped when the window changes, O(1)
 * unless the newest message changed (then O(n) at most once, to seed or to place it).
 */
@Composable
private fun rememberUnreadDivider(items: List<ChatItem>, list: LazyListState): UnreadDivider {
    var divider by remember { mutableStateOf(UnreadDivider()) }
    LaunchedEffect(items) { divider = divider.step(items, away = list.firstVisibleItemIndex > FOLLOW_WITHIN) }
    return divider
}

/**
 * A keyed list keeps the item that was newest in place when a newer one arrives, which leaves the new one just below
 * the screen. Follow it when the person was at the newest message, and always after their own send; without
 * animation when motion is reduced (ADR-122).
 */
@Composable
private fun FollowNewest(items: List<ChatItem>, list: LazyListState, reduceMotion: Boolean) {
    val newest = items.firstOrNull()
    LaunchedEffect(newest?.id) {
        if (newest != null && (newest.mine || list.firstVisibleItemIndex <= FOLLOW_WITHIN)) {
            if (reduceMotion) list.scrollToItem(0) else list.animateScrollToItem(0)
        }
    }
}

/**
 * The day of the oldest message on screen, floating at the top while the list moves and for a moment after, as
 * messengers show it (ADR-085). Reading it is O(1) per frame: the top row's time, converted only when it changes.
 */
@Composable
private fun FloatingDate(list: LazyListState, items: List<ChatItem>, modifier: Modifier) {
    val zone = remember { ZoneId.systemDefault() }
    val top by remember(items) {
        derivedStateOf { list.layoutInfo.visibleItemsInfo.lastOrNull()?.index?.let(items::getOrNull)?.timeMillis }
    }
    val day = remember(top) { top?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() } }
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(list.isScrollInProgress) {
        if (list.isScrollInProgress) {
            shown = true
        } else {
            delay(DATE_LINGER_MILLIS)
            shown = false
        }
    }
    val fade = Nook.motion.duration(Nook.motion.shortMillis)
    AnimatedVisibility(
        visible = shown && day != null,
        enter = fadeIn(tween(fade)),
        exit = fadeOut(tween(fade)),
        modifier = modifier,
    ) {
        day?.let { DatePill(it) }
    }
}

/**
 * The round jump-to-newest button, with the count of unread partner messages when there are any. TalkBack hears the
 * count with the label ("Jump to the newest message, 3 unread"), since the badge itself is silent.
 */
@Composable
internal fun JumpToNewest(unread: Int, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val badge = jumpBadgeText(unread)
    val label = stringResource(R.string.chat_jump_newest)
    Box(modifier) {
        NookIconButton(
            NookIcons.ArrowDown,
            if (badge == null) label else pluralStringResource(R.plurals.chat_jump_newest_unread, unread, label, badge),
            onClick = onClick,
            container = Nook.colors.surfaceRaised,
        )
        if (badge != null) {
            NookBadge(
                badge,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .offset(y = -Nook.spacing.xs)
                    .clearAndSetSemantics {},
            )
        }
    }
}

/**
 * A line, centred and quiet (ADR-072): no actions, no reply, no reactions. An unknown code shows nothing. Capture
 * notices (ADR-101) say whose phone noticed the capture.
 */
@Composable
private fun SystemLine(item: ChatItem, partnerName: String) {
    val text = when (val line = systemLineText(item.body, item.mine)) {
        null -> return
        // ADR-108: the partner's name when it is known, never anything of the message.
        R.string.chat_line_pin_partner -> partnerName.trim().takeIf { it.isNotEmpty() }
            ?.let { stringResource(line, it) } ?: stringResource(R.string.chat_line_pin_partner_unnamed)
        else -> stringResource(line)
    }
    // ADR-114: a "Call note" line opens its note; it is a button of at least the minimum touch target.
    val opener = LocalCallNoteOpener.current?.takeIf { opensCallNote(item.body, item.mine) }
    val openLabel = stringResource(R.string.call_note_open)
    Box(Modifier.fillMaxWidth().padding(vertical = Nook.spacing.xs), contentAlignment = Alignment.Center) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .clip(Nook.shapes.card)
                .background(Nook.colors.surface)
                .then(
                    if (opener == null) {
                        Modifier
                    } else {
                        Modifier
                            .heightIn(min = Nook.spacing.minTouchTarget)
                            .clickable(role = Role.Button, onClickLabel = openLabel) { opener(item.id) }
                    },
                )
                .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xs),
        ) {
            Text(
                text = text,
                style = Nook.type.caption,
                color = if (opener != null) Nook.colors.textPrimary else Nook.colors.textSecondary,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** ADR-114: whether a line opens a call note: only an own "Call note" line (a partner can never make one). */
internal fun opensCallNote(body: String?, mine: Boolean): Boolean = mine && body == SystemLines.CALL_NOTE

/**
 * The text of a System line, or null to show nothing. Restore lines are only ever written by this phone (own rows):
 * an incoming row with a restore code, which only a partner could have made, shows nothing, so a partner can never
 * show a safety-code or restore line here (fail closed, rule 3). Capture lines come from either phone (ADR-101).
 * Location lines (ADR-106) are own rows too, and carry no coordinate.
 */
internal fun systemLineText(body: String?, mine: Boolean): Int? = when (body) {
    SystemLines.RESTORE_IDENTITY_CHANGED -> R.string.chat_line_restore_identity_changed.takeIf { mine }
    SystemLines.RESTORE_DONE -> R.string.chat_line_restore_done.takeIf { mine }
    SystemLines.RESTORE_CANCELLED -> R.string.chat_line_restore_cancelled.takeIf { mine }
    SystemLines.CAPTURE_SCREENSHOT -> captureLine(mine, recording = false)
    SystemLines.CAPTURE_RECORDING -> captureLine(mine, recording = true)
    // ADR-108: local lines, only ever written by this phone (own rows); an incoming one shows nothing.
    SystemLines.PIN_MINE -> R.string.chat_line_pin_mine.takeIf { mine }
    SystemLines.PIN_PARTNER -> R.string.chat_line_pin_partner.takeIf { mine }
    // ADR-106: location lines are own rows only, like the restore lines: a partner can never show one here.
    SystemLines.LOCATION_STARTED -> R.string.chat_line_location_started.takeIf { mine }
    SystemLines.LOCATION_ENDED -> R.string.chat_line_location_ended.takeIf { mine }
    SystemLines.LOCATION_PARTNER_STARTED -> R.string.chat_line_location_partner_started.takeIf { mine }
    SystemLines.LOCATION_PARTNER_ENDED -> R.string.chat_line_location_partner_ended.takeIf { mine }
    SystemLines.LOCATION_SENT_ONCE -> R.string.chat_line_location_sent_once.takeIf { mine }
    SystemLines.LOCATION_PARTNER_ONCE -> R.string.chat_line_location_partner_once.takeIf { mine }
    SystemLines.LOCATION_ASKED -> R.string.chat_line_location_asked.takeIf { mine }
    SystemLines.LOCATION_PARTNER_ASKED -> R.string.chat_line_location_partner_asked.takeIf { mine }
    // ADR-114: a local line, only ever written by this phone; it never shows the note's text.
    SystemLines.CALL_NOTE -> R.string.chat_line_call_note.takeIf { mine }
    else -> null
}

/** The capture line (ADR-101) for whose phone noticed it and what. */
private fun captureLine(mine: Boolean, recording: Boolean): Int = when {
    mine && recording -> R.string.chat_line_capture_recording_mine
    mine -> R.string.chat_line_capture_screenshot_mine
    recording -> R.string.chat_line_capture_recording_partner
    else -> R.string.chat_line_capture_screenshot_partner
}

/** What a bubble can do with stickers: show them, file a received one, or make one from a photo. */
internal class StickerActions(
    val cache: StickerCache,
    val onSave: ((StickerHash) -> Unit)?,
    val onMake: ((MakeStickerSource) -> Unit)?,
)

@Composable
private fun Bubble(
    item: ChatItem,
    shape: RowShape,
    viewModel: ChatViewModel,
    media: ChatMediaViewModel,
    onView: () -> Unit,
    onReply: () -> Unit,
    onEdit: () -> Unit,
    sticker: StickerActions,
    highlighted: Boolean = false,
    onQuote: (String) -> Unit = {},
    marks: MarkMenu? = null,
) {
    var menu by remember { mutableStateOf(false) }
    var revealed by remember(item.id) { mutableStateOf(false) }
    val shownSticker = item.sticker?.takeIf { !item.deleted }
    // ADR-100: a bare picture keeps its time on the picture and drops the tonal bubble. O(1).
    val layout = mediaLayout(item)
    BubbleRow(
        item = item,
        shape = shape,
        onReply = onReply,
        onTap = { if (shownSticker?.sensitive == true && !revealed) revealed = true else menu = true },
        onLongPress = { menu = true },
        highlighted = highlighted,
        surface = layout.surface,
    ) {
        item.reply?.let { reply -> ReplyQuote(reply, onShow = { reply.id?.let(onQuote) }) }
        val attachment = item.attachment
        MediaPart(item, layout, media, onView)
        if (shownSticker != null) {
            StickerContent(shownSticker, sticker.cache, revealed, onRestore = { media.accept(item.id) })
        }
        val bare = attachment == null && shownSticker == null
        if (bare || item.deleted || !item.body.isNullOrEmpty()) {
            val text = if (item.deleted) stringResource(R.string.chat_deleted) else item.body.orEmpty()
            TextWithMeta(
                text = { onLayout ->
                    Text(
                        text,
                        style = Nook.type.body,
                        color = if (item.deleted) Nook.colors.textSecondary else Nook.colors.textPrimary,
                        fontStyle = if (item.deleted) FontStyle.Italic else null,
                        onTextLayout = onLayout,
                    )
                },
                meta = { BubbleMeta(item) },
            )
        } else if (!layout.metaOnMedia) {
            // A bare sticker keeps its time on its author's side; a media bubble at the bubble's end.
            val side = if (shownSticker != null && !item.mine) Alignment.Start else Alignment.End
            Box(Modifier.align(side).padding(top = Nook.spacing.xxs)) {
                BubbleMeta(item, onBubble = shownSticker == null)
            }
        }
        Menu(
            item,
            menu,
            viewModel,
            onDismiss = { menu = false },
            onReply = onReply,
            onEdit = onEdit,
            sticker = sticker,
            marks = marks,
        )
    }
}

/** The attachment of a message that was not deleted; its time rides on the picture when [layout] says so. */
@Composable
private fun MediaPart(item: ChatItem, layout: MediaLayout, media: ChatMediaViewModel, onView: () -> Unit) {
    val attachment = item.attachment
    if (attachment == null || item.deleted) return
    AttachmentContent(
        item,
        attachment,
        media,
        onOpen = onView,
        meta = if (layout.metaOnMedia) ({ BubbleMeta(item, overMedia = true) }) else null,
    )
}

@Composable
private fun StickerContent(view: StickerView, cache: StickerCache, revealed: Boolean, onRestore: () -> Unit) {
    if (view.restorable) {
        // A restored sticker is fetched only when the person chooses (ADR-073 item 4); nothing of it shows before.
        NookQuietButton(text = stringResource(R.string.chat_sticker_restore), onClick = onRestore)
        return
    }
    if (!view.ready) {
        val text = when {
            view.unavailable -> R.string.media_restore_unavailable
            view.failed -> R.string.chat_sticker_failed
            else -> R.string.chat_sticker_arriving
        }
        Box(Modifier.size(STICKER_SIZE), contentAlignment = Alignment.Center) {
            Text(stringResource(text), style = Nook.type.caption, color = Nook.colors.textSecondary)
        }
        return
    }
    StickerImage(
        hash = view.hash,
        cache = cache,
        budget = cache.chatBudget,
        animated = view.animated,
        size = STICKER_SIZE,
        sensitive = view.sensitive,
        revealed = revealed,
        description = stringResource(if (view.sensitive) R.string.chat_sticker_sensitive else R.string.chat_sticker),
    )
}

@Composable
private fun Menu(
    item: ChatItem,
    expanded: Boolean,
    viewModel: ChatViewModel,
    onDismiss: () -> Unit,
    onReply: () -> Unit,
    onEdit: () -> Unit,
    sticker: StickerActions,
    marks: MarkMenu? = null,
) {
    val context = LocalContext.current
    // A card in Nook's surface: the reactions as one pill row, then the actions with icons, delete last in the
    // danger colour (ADR-085). The popup inherits the window's secure flag, as before.
    NookDropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        shape = Nook.shapes.card,
        containerColor = Nook.colors.surfaceRaised,
    ) {
        if (item.deleted) {
            Action(R.string.chat_delete, NookIcons.Delete, danger = true) {
                viewModel.delete(item.id).also { onDismiss() }
            }
            return@NookDropdownMenu
        }
        ReactionBar(item.myReaction) { emoji ->
            viewModel.react(item.id, emoji)
            onDismiss()
        }
        Action(R.string.chat_reply, NookIcons.Reply) { onReply().also { onDismiss() } }
        // A protected message is never copied out of Nook (security review L6, ADR-059).
        if (!item.captureProtected && item.sticker == null) {
            Action(R.string.chat_copy, NookIcons.Copy) {
                SensitiveClipboard.copy(context, item.body.orEmpty()).also { onDismiss() }
            }
        }
        marks?.let { MarkMenuActions(item, it, onDismiss) }
        StickerMenuActions(item, sticker, onDismiss)
        if (item.mine && item.attachment == null && item.sticker == null) {
            Action(R.string.chat_edit, NookIcons.Edit) { onEdit().also { onDismiss() } }
        }
        Action(if (item.mine) R.string.chat_delete_both else R.string.chat_delete, NookIcons.Delete, danger = true) {
            viewModel.delete(item.id)
            onDismiss()
        }
    }
}

/** The six quick reactions in a pill; the one already chosen sits in a filled circle and a tap on it removes it. */
@Composable
private fun ReactionBar(chosen: String?, onReact: (String) -> Unit) {
    Row(
        Modifier
            .padding(horizontal = Nook.spacing.xs, vertical = Nook.spacing.xxs)
            .background(Nook.colors.surface, Nook.shapes.pill)
            .padding(horizontal = Nook.spacing.xxs),
    ) {
        REACTIONS.forEach { emoji ->
            val mine = chosen == emoji
            Box(
                Modifier
                    .sizeIn(minWidth = Nook.spacing.minTouchTarget, minHeight = Nook.spacing.minTouchTarget)
                    .then(if (mine) Modifier.background(Nook.colors.surfaceRaised, CircleShape) else Modifier)
                    // ADR-122: a button for TalkBack, and the chosen one read as selected.
                    .clickable(role = Role.Button, onClick = { onReact(if (mine) "" else emoji) })
                    .semantics { selected = mine },
                contentAlignment = Alignment.Center,
            ) {
                Text(emoji, style = Nook.type.title)
            }
        }
    }
}

/**
 * ADR-108: Pin or Unpin (a message of the current pairing that is not deleted and not a system line,
 * [ChatItem.pinnable]; both phones see it), then Star or Unstar (this phone only; never a protected, view-once or
 * disappearing message, nor one outside the current pairing, [ChatItem.starrable]).
 */
@Composable
private fun MarkMenuActions(item: ChatItem, marks: MarkMenu, onDismiss: () -> Unit) {
    if (!item.pinnable) return
    val pinned = item.id in marks.pinned
    Action(if (pinned) R.string.chat_unpin else R.string.chat_pin, NookIcons.Pin) {
        marks.onPin(item.id, !pinned)
        onDismiss()
    }
    if (!item.starrable) return
    val starred = item.id in marks.starred
    Action(
        if (starred) R.string.chat_unstar else R.string.chat_star,
        if (starred) NookIcons.StarFilled else NookIcons.Star,
    ) {
        marks.onStar(item.id, !starred)
        onDismiss()
    }
}

/** Save to pack for a sticker that arrived; Make sticker for a photo or GIF (FR-STK-2, FR-STK-7). */
@Composable
private fun StickerMenuActions(item: ChatItem, sticker: StickerActions, onDismiss: () -> Unit) {
    if (!item.keepable) return
    val ready = item.sticker?.takeIf { it.ready }
    val save = sticker.onSave
    if (ready != null && save != null) {
        Action(R.string.chat_save_to_pack, NookIcons.Sticker) { save(ready.hash).also { onDismiss() } }
    }
    val source = makeSource(item)
    val make = sticker.onMake
    if (source != null && make != null) {
        Action(R.string.chat_make_sticker, NookIcons.Sticker) { make(source).also { onDismiss() } }
    }
}

@Composable
private fun Action(label: Int, icon: ImageVector, danger: Boolean = false, onClick: () -> Unit) {
    val tint = if (danger) Nook.colors.danger else Nook.colors.textPrimary
    DropdownMenuItem(
        text = { Text(stringResource(label), style = Nook.type.body) },
        leadingIcon = { NookIcon(icon, tint = tint) },
        colors = MenuDefaults.itemColors(textColor = tint),
        onClick = onClick,
    )
}

@Composable
private fun Composer(
    viewModel: ChatViewModel,
    replyTo: ChatItem?,
    editing: ChatItem?,
    onDone: () -> Unit,
    media: ChatMediaViewModel,
    onCamera: () -> Unit,
    voice: VoiceNoteViewModel,
    onStickers: (() -> Unit)?,
    extras: List<ChatMenuEntry> = emptyList(),
) {
    val state = rememberTextFieldState()
    var sheet by remember { mutableStateOf(false) }
    val attach = rememberAttachActions(media, onCamera)
    // Editing a message closes the attach sheet; it does not come back by itself afterwards.
    LaunchedEffect(editing) { if (editing != null) sheet = false }
    var protect by rememberSaveable { mutableStateOf(false) }
    // What is typed into a protected message is protected before it is sent too (security review L7).
    if (protect || editing?.protectsWindow == true) ProtectFromCapture()
    LaunchedEffect(editing) { editing?.body?.let { state.setTextAndPlaceCursorAtEnd(it) } }
    LaunchedEffect(state) {
        snapshotFlow { state.text.isNotEmpty() }.collect { typing -> viewModel.typing(typing) }
    }
    val typed by remember { derivedStateOf { state.text.isNotBlank() } }
    val send = {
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
    }
    Column(
        Modifier
            .fillMaxWidth()
            .background(Nook.colors.surface)
            .padding(horizontal = Nook.spacing.xxs, vertical = Nook.spacing.xxs),
    ) {
        ComposerContext(replyTo, editing, onCancel = {
            state.clearText()
            onDone()
        })
        // ADR-091: hold the microphone to record, release to send; the reply and protection go with the note.
        val recorder = rememberVoiceRecorder(media, voice, replyTo, protect, onDone)
        val partnerName by media.partnerName.collectAsStateWithLifecycle()
        val shown = voiceDisclosure(editing = editing != null, recording = recorder.recording, protect = protect)
        // Shown whenever a new message can be written or recorded, so protection can be chosen before the first
        // word goes in (security review L7) and before a held voice note is released (FR-MEDIA-19).
        if (shown.protectChip) ProtectChip(protect, onToggle = { protect = !protect })
        // A held note skips the send preview, so what it said is on screen before the release (FR-MEDIA-5).
        if (shown.verified) RecordingDisclosure(partnerName, bestEffort = shown.bestEffort)
        if (recorder.hint) HoldToRecordHint()
        AttachSheet(
            visible = sheet && editing == null && !recorder.recording,
            options = attachOptions(attach, onCamera, { recorder.startLocked() }, onStickers, extras),
            onDismiss = { sheet = false },
        )
        Row(verticalAlignment = Alignment.Bottom) {
            if (recorder.recording) {
                RecordingStrip(recorder, Modifier.weight(1f))
            } else {
                if (editing == null) {
                    NookIconButton(
                        NookIcons.Attach,
                        stringResource(R.string.media_attach),
                        onClick = { sheet = !sheet },
                    )
                }
                NookMessageField(
                    state = state,
                    label = stringResource(R.string.chat_composer),
                    maxLength = ChatCodec.MAX_TEXT_BYTES / MAX_BYTES_PER_CHAR,
                    modifier = Modifier.weight(1f),
                    filled = true,
                    trailing = if (editing == null && onStickers != null) {
                        {
                            NookIconButton(
                                NookIcons.Sticker,
                                stringResource(R.string.chat_stickers),
                                onClick = onStickers,
                            )
                        }
                    } else {
                        null
                    },
                )
            }
            SendOrMic(
                sendable = typed || editing != null,
                editing = editing != null,
                recorder = recorder,
                onSend = send
            )
        }
    }
}

/**
 * The attach sheet's choices (ADR-100): Nook's camera, the gallery, a voice note, a sticker when the app provides
 * the tray, a file, then what the app adds (a sealed letter).
 */
@Composable
private fun attachOptions(
    attach: AttachActions,
    onCamera: () -> Unit,
    onVoice: () -> Unit,
    onStickers: (() -> Unit)?,
    extras: List<ChatMenuEntry>,
): List<AttachOption> {
    val camera = stringResource(R.string.media_camera)
    val gallery = stringResource(R.string.media_gallery)
    val voice = stringResource(R.string.media_record_voice)
    val sticker = stringResource(R.string.media_sticker)
    val file = stringResource(R.string.media_document)
    // A handful of entries, rebuilt only when the composer recomposes: O(entries).
    return buildList {
        add(AttachOption(camera, NookIcons.Camera, onCamera))
        add(AttachOption(gallery, NookIcons.Image, attach.gallery))
        add(AttachOption(voice, NookIcons.Mic, onVoice))
        onStickers?.let { add(AttachOption(sticker, NookIcons.Sticker, it)) }
        add(AttachOption(file, NookIcons.File, attach.document))
        extras.forEach { add(AttachOption(it.label, it.icon, it.onClick)) }
    }
}

/** The microphone becomes send as soon as there is something to send (ADR-074 item 1); none while locked. */
@Composable
private fun SendOrMic(sendable: Boolean, editing: Boolean, recorder: VoiceComposer, onSend: () -> Unit) {
    if (sendable) {
        NookIconButton(
            icon = if (editing) NookIcons.Check else NookIcons.Send,
            label = stringResource(R.string.chat_send),
            onClick = onSend,
            tint = Nook.colors.background,
            container = Nook.colors.us,
        )
    } else if (recorder.state !is VoiceGesture.State.Locked) {
        HoldToRecordMic(recorder)
    }
}

/** The composer's recorder: a held note goes to [media] with the reply and protection chosen in the composer. */
@Composable
private fun rememberVoiceRecorder(
    media: ChatMediaViewModel,
    voice: VoiceNoteViewModel,
    replyTo: ChatItem?,
    protect: Boolean,
    onDone: () -> Unit,
): VoiceComposer {
    val shown by voice.contentShown.collectAsStateWithLifecycle()
    return rememberVoiceComposer(
        sink = VoiceSink(
            newFile = { media.newRecording("m4a") },
            discard = media::discardRecording,
            send = { file ->
                media.sendVoiceNote(file, replyTo?.id, protect)
                onDone()
            },
        ),
        contentShown = shown,
        beforeRecording = voice::pause,
    )
}

/**
 * The bubbles' voice notes: a protected note plays only with a fresh lock (UX_SPEC.md 3.7, as the viewer). Whatever
 * plays pauses when the screen pauses or a call starts, and is released (its decrypting channel and file key freed)
 * when the app goes to the background, when the conversation leaves the screen, and when the note itself leaves
 * [items]: deleted for both, disappeared or shredded (ADR-091 item 3).
 */
@Composable
private fun rememberVoiceNotes(
    voice: VoiceNoteViewModel,
    items: List<ChatItem>,
    freshness: LockFreshness,
    presence: Presence,
): VoiceNotes {
    val context = LocalContext.current
    val title = stringResource(R.string.media_reauth_title)
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner, voice) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> voice.pause()
                Lifecycle.Event.ON_STOP -> voice.release()
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            voice.release()
        }
    }
    LaunchedEffect(presence) { if (presence == Presence.InCall) voice.pause() }
    val loaded by voice.playback.collectAsStateWithLifecycle()
    val loadedId = loaded.id
    LaunchedEffect(items, loadedId) {
        if (loadedId != null && !stillPlayable(items, loadedId)) voice.releaseIf(loadedId)
    }
    return remember(voice, freshness, context, title) {
        VoiceNotes(voice) { protected -> !protected || freshEnough(freshness, context, title) }
    }
}

/** The strip above the field while replying or editing: what it is about, and a close button. */
@Composable
private fun ComposerContext(replyTo: ChatItem?, editing: ChatItem?, onCancel: () -> Unit) {
    val (title, quoted) = when {
        editing != null -> stringResource(R.string.chat_editing) to editing.body
        replyTo != null -> stringResource(R.string.chat_replying) to replyQuoteText(replyTo)
        else -> return
    }
    Row(
        Modifier.fillMaxWidth().padding(start = Nook.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NookIcon(if (editing != null) NookIcons.Edit else NookIcons.Reply, tint = Nook.colors.us)
        Column(
            Modifier
                .weight(1f)
                .padding(horizontal = Nook.spacing.sm)
                .semantics(mergeDescendants = true) {},
        ) {
            Text(title, style = Nook.type.label, color = Nook.colors.us)
            quoted?.let {
                Text(
                    it,
                    style = Nook.type.caption,
                    color = Nook.colors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        NookIconButton(NookIcons.Close, stringResource(R.string.chat_cancel), onClick = onCancel)
    }
}

/**
 * What the reply strip quotes: the text, or what kind of item it is. A protected message is not quoted here; the
 * composer is not inside the bubble's capture protection (ADR-059).
 */
@Composable
private fun replyQuoteText(item: ChatItem): String? = when {
    item.captureProtected -> null
    item.sticker != null -> stringResource(R.string.chat_sticker)
    item.attachment != null && item.body.isNullOrEmpty() -> stringResource(R.string.media_file)
    else -> item.body
}

/** The per-message screenshot choice, as a chip over the field (ADR-059). */
@Composable
private fun ProtectChip(protect: Boolean, onToggle: () -> Unit) {
    Row(
        Modifier
            .padding(start = Nook.spacing.sm, bottom = Nook.spacing.xxs)
            .clip(Nook.shapes.pill)
            .toggleable(value = protect, role = Role.Switch, onValueChange = { onToggle() })
            .sizeIn(minHeight = Nook.spacing.minTouchTarget)
            .padding(horizontal = Nook.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
    ) {
        NookIcon(
            if (protect) NookIcons.Shield else NookIcons.EyeOff,
            tint = if (protect) Nook.colors.us else Nook.colors.textSecondary,
            size = 18.dp,
        )
        Text(
            stringResource(if (protect) R.string.chat_protect_on else R.string.chat_protect_off),
            style = Nook.type.caption,
            color = if (protect) Nook.colors.textPrimary else Nook.colors.textSecondary,
        )
    }
}

/** A photo or GIF that can become a sticker: openable now and not view-once (that would keep a copy). */
private fun makeSource(item: ChatItem): MakeStickerSource? {
    val attachment = item.attachment ?: return null
    if (!item.keepable || attachment.kind != MessageKind.Photo || attachment.viewOnce) return null
    val ref = attachment.ref ?: return null
    return MakeStickerSource(ref, gif = attachment.mediaType == GIF_TYPE, sensitive = false)
}

private const val GIF_TYPE = "image/gif"
private val STICKER_SIZE = 160.dp
private const val LOAD_MORE_MARGIN = 20
private const val JUMP_AFTER = 3

/** The list follows a new newest message when it is within this many rows of it. */
private const val FOLLOW_WITHIN = 1
private const val JUMP_SCALE = 0.6f
private val PRESENCE_DOT = 12.dp
private val PRESENCE_RING = 2.dp

/** Further than [FAR] rows back, the jump goes to [NEAR] at once and animates only the last rows. */
private const val FAR = 50
private const val NEAR = 10
private const val ROW_TEXT = 0
private const val ROW_MEDIA = 1
private const val ROW_STICKER = 2
private const val ROW_SYSTEM = 3
private val AVATAR_SIZE = 40.dp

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

/**
 * Banners and notices pinned under the header (ADR-085): together they take at most [PINNED_SHARE] of the window and
 * scroll beyond it, so however many are showing, the conversation keeps room for its messages.
 */
@Composable
private fun Pinned(content: @Composable () -> Unit) {
    val maxHeight = with(LocalDensity.current) { (LocalWindowInfo.current.containerSize.height * PINNED_SHARE).toDp() }
    Column(Modifier.heightIn(max = maxHeight).verticalScroll(rememberScrollState())) { content() }
}

private const val PINNED_SHARE = 0.4f

private const val FLASH_MILLIS = 1_200L
private const val JUMP_WAIT_MILLIS = 3_000L
private const val MISSED_LINGER_MILLIS = 4_000L
private const val DATE_LINGER_MILLIS = 1_000L
