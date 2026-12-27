package nook.feature.call

import android.Manifest
import android.content.pm.PackageManager
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import nook.core.designsystem.component.NookIcon
import nook.core.designsystem.component.NookIconButton
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.component.UsMotif
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.pip.LocalPictureInPicture
import nook.core.designsystem.secure.ScreenCapture
import nook.core.designsystem.theme.Nook
import nook.core.designsystem.theme.inkOn
import nook.core.rtc.CallView
import nook.core.rtc.PathKind
import nook.core.rtc.PeerState
import nook.core.rtc.webrtc.CallVideo
import nook.core.rtc.webrtc.CallVideoViews
import nook.feature.call.byhand.ByHandPanel
import nook.feature.call.byhand.MeetingPointCard
import nook.feature.call.byhand.showsByHand
import nook.feature.call.extras.CallExtrasControls
import nook.feature.call.extras.CallExtrasLayer
import nook.feature.call.mode.CallMode
import nook.feature.call.notes.CallNoteEditor
import nook.feature.call.ringlight.RingLightControl
import nook.feature.call.ringlight.RingLightGlow
import nook.feature.call.ringlight.rememberRingLight
import nook.feature.call.ringlight.ringLightRing
import kotlin.math.roundToInt

/**
 * Asks for the microphone (required) and the camera (optional) before [onReady]; the answer for the camera decides
 * whether the call starts with it. Only what a call needs, only when the person starts or joins one.
 */
@Composable
fun rememberCallPermissions(onReady: (cameraGranted: Boolean) -> Unit, onDenied: () -> Unit): () -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val granted = { permission: String ->
            result[permission] == true ||
                ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        }
        if (granted(Manifest.permission.RECORD_AUDIO)) onReady(granted(Manifest.permission.CAMERA)) else onDenied()
    }
    return { launcher.launch(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)) }
}

/**
 * The room's call area (UX_SPEC.md 3.3): the Call button, "More ways to call" (the call modes, ADR-096), a ringing
 * call, or how the last call ended. [onMovieNight], from the app, adds Movie night to the modes.
 */
@Composable
fun RoomCallPanel(viewModel: CallViewModel, enabled: Boolean, onMovieNight: (() -> Unit)? = null) {
    val view by viewModel.view.collectAsStateWithLifecycle()
    val notice by viewModel.notice.collectAsStateWithLifecycle()
    var microphoneDenied by remember { mutableStateOf(false) }
    val start = rememberCallPermissions(
        onReady = { camera ->
            microphoneDenied = false
            viewModel.callOrJoin(camera)
        },
        onDenied = { microphoneDenied = true },
    )
    val byHand = rememberCallPermissions(
        onReady = { camera ->
            microphoneDenied = false
            viewModel.connectByHand(camera)
        },
        onDenied = { microphoneDenied = true },
    )
    val modes = rememberCallModes(
        viewModel,
        onMovieNight,
        onMicrophoneDenied = { microphoneDenied = true },
        onStarted = { microphoneDenied = false },
    )
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
        if (view.incomingCall && !view.state.isActive()) {
            IncomingCall(onJoin = start, onDecline = viewModel::decline)
        } else {
            NookPrimaryButton(
                text = stringResource(R.string.call_start),
                onClick = start,
                enabled = enabled && !view.state.isActive(),
            )
            NookQuietButton(
                text = stringResource(R.string.call_modes),
                onClick = modes,
                enabled = enabled && !view.state.isActive(),
            )
            Spacer(Modifier.height(Nook.spacing.xs))
            Text(
                text = stringResource(R.string.call_waiting_room),
                style = Nook.type.caption,
                color = Nook.colors.textSecondary,
                textAlign = TextAlign.Center,
            )
        }
        if (microphoneDenied) Message(stringResource(R.string.call_permission_microphone), Nook.colors.warning)
        notice?.let { CallNoticeCard(it, onClose = viewModel::dismissNotice) }
        // ADR-116: with no broker in reach, the codes by hand are the way to connect.
        val unreachable by viewModel.meetingPointUnreachable.collectAsStateWithLifecycle()
        if (showsMeetingPoint(enabled, unreachable, notice, view)) {
            Spacer(Modifier.height(Nook.spacing.md))
            MeetingPointCard(onConnectByHand = { if (enabled) byHand() })
        }
    }
}

/**
 * Whether the room's call area offers "Connect by hand" (ADR-116): only where a call could be placed now ([enabled]:
 * unlocked, a verified partner who may call; review round 2, L-4), with no broker in reach or the last call ended
 * unreachable, and nothing ringing or under way.
 */
internal fun showsMeetingPoint(enabled: Boolean, unreachable: Boolean, notice: CallNotice?, view: CallView): Boolean =
    enabled && (unreachable || notice == CallNotice.Unreachable) && !view.state.isActive() && !view.incomingCall

@Composable
internal fun IncomingCall(onJoin: () -> Unit, onDecline: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .fillMaxWidth()
            .clip(Nook.shapes.card)
            .background(Nook.colors.surfaceRaised)
            .padding(Nook.spacing.lg)
            .semantics { liveRegion = LiveRegionMode.Assertive },
    ) {
        Text(stringResource(R.string.call_incoming_title), style = Nook.type.title, color = Nook.colors.textPrimary)
        Spacer(Modifier.height(Nook.spacing.md))
        Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.sm)) {
            NookQuietButton(text = stringResource(R.string.call_decline), onClick = onDecline)
            NookPrimaryButton(text = stringResource(R.string.call_join), onClick = onJoin)
        }
    }
}

@Composable
internal fun CallNoticeCard(notice: CallNotice, onClose: () -> Unit) {
    val security = notice == CallNotice.Security || notice == CallNotice.MediaSecurity
    Spacer(Modifier.height(Nook.spacing.md))
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(Nook.shapes.card)
            .background(Nook.colors.surface)
            .border(1.dp, if (security) Nook.colors.danger else Nook.colors.hairline, Nook.shapes.card)
            .padding(Nook.spacing.md),
    ) {
        if (security) {
            Text(stringResource(R.string.call_security_title), style = Nook.type.title, color = Nook.colors.danger)
            Spacer(Modifier.height(Nook.spacing.xs))
        }
        Text(stringResource(notice.text()), style = Nook.type.body, color = Nook.colors.textPrimary)
        Spacer(Modifier.height(Nook.spacing.xs))
        NookQuietButton(text = stringResource(R.string.call_close), onClick = onClose)
    }
}

private fun CallNotice.text(): Int = when (this) {
    CallNotice.NoAnswer -> R.string.call_end_no_answer
    CallNotice.Declined -> R.string.call_end_declined
    CallNotice.Busy -> R.string.call_end_busy
    CallNotice.Ended -> R.string.call_end_partner_hung_up
    CallNotice.TimeLimit -> R.string.call_end_time_limit
    CallNotice.Incompatible -> R.string.call_end_incompatible
    CallNotice.Unreachable -> R.string.call_failed_unreachable
    CallNotice.NoPath -> R.string.call_failed_path
    CallNotice.Unverified -> R.string.call_failed_unverified
    CallNotice.Security -> R.string.call_security_body
    CallNotice.MediaSecurity -> R.string.call_security_media_body
    CallNotice.Generic -> R.string.call_failed_generic
}

@Composable
internal fun Message(text: String, color: Color) {
    Spacer(Modifier.height(Nook.spacing.sm))
    Text(text, style = Nook.type.caption, color = color, textAlign = TextAlign.Center)
}

/**
 * The call (UX_SPEC.md 3.4): the partner's video full screen (or a calm placeholder when their camera is off or
 * they covered), this phone's camera as a draggable bubble, the duration and path pill, and the controls. The
 * screen stays on for the whole call (FR-CALL-3).
 */
@Composable
fun CallScreen(viewModel: CallViewModel, quality: (@Composable (onClose: () -> Unit) -> Unit)? = null) {
    val mode by viewModel.mode.collectAsStateWithLifecycle()
    // ADR-096: a Sleep call has its own dark, minimal screen, which is allowed to turn off.
    if (mode.active == CallMode.Sleep) {
        SleepCallScreen(viewModel)
        return
    }
    val privateCall = mode.active == CallMode.Private
    val view by viewModel.view.collectAsStateWithLifecycle()
    var showQuality by rememberSaveable { mutableStateOf(false) }
    KeepScreenOn()
    // ADR-116: until a call by hand connects, the screen is the code exchange (it has its own Cancel).
    if (view.showsByHand() && !LocalPictureInPicture.current) {
        ByHandPanel(view)
        return
    }
    // ADR-121: while a consent hold veils the call (an Intimacy call paused), the partner's picture is not drawn here,
    // whatever their phone sends, and this phone's camera is off.
    val veiled by viewModel.veiled.collectAsStateWithLifecycle()
    val partnerVideo = view.state == PeerState.Connected && view.partner?.cameraOn == true && !veiled
    val hold by viewModel.extras.hold.collectAsStateWithLifecycle()
    // Over the partner's video the controls step aside after a few quiet seconds (ADR-085); never while covered, with
    // the Quality Lab open, without video, for a TalkBack user, or while a finger holds the heart (ADR-119). Cover
    // itself never hides (FR-CALL-4: one tap).
    val chrome = rememberCallChrome(
        canHide = partnerVideo && !view.covered && !showQuality && !touchExploring() && !hold.mine,
    )
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(chrome) { detectTapGestures { chrome.toggle() } },
    ) {
        if (partnerVideo) {
            VideoSurface(viewModel.video, local = false, Modifier.fillMaxSize(), R.string.call_partner_video)
        } else {
            PartnerPlaceholder(view)
        }
        // ADR-097: in picture in picture only the partner shows. The video view above stays the same one, so its
        // secure flag holds and no frame is lost; everything over it is left out.
        if (!LocalPictureInPicture.current) {
            CallOverVideo(
                view,
                viewModel,
                chrome,
                privateCall,
                onQuality = quality?.let { { showQuality = true } },
            )
            MeetingPointOverCall(view, viewModel)
            // The Quality Lab (feature:qualitylab, provided by the app) over the call; End stays one tap away.
            if (showQuality && quality != null) {
                Box(
                    Modifier.fillMaxSize().safeDrawingPadding().padding(Nook.spacing.md),
                    contentAlignment = Alignment.BottomCenter,
                ) { quality { showQuality = false } }
            }
        }
    }
}

/**
 * ADR-116: a call still waiting for the partner while no broker can be reached offers Connect by hand, which ends this
 * attempt and starts the code exchange. The permissions were granted when this call started.
 */
@Composable
private fun BoxScope.MeetingPointOverCall(view: CallView, viewModel: CallViewModel) {
    val unreachable by viewModel.meetingPointUnreachable.collectAsStateWithLifecycle()
    if (!unreachable || view.byHand || view.state != PeerState.Signaling) return
    val context = LocalContext.current
    MeetingPointCard(
        onConnectByHand = {
            val camera = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
            viewModel.connectByHand(camera)
        },
        modifier = Modifier
            .align(Alignment.Center)
            .safeDrawingPadding()
            .padding(Nook.spacing.md),
    )
}

/** Everything over the partner's video: the self bubble, reactions, the status pill and the controls. */
@Composable
private fun BoxScope.CallOverVideo(
    view: CallView,
    viewModel: CallViewModel,
    chrome: CallChrome,
    privateCall: Boolean,
    onQuality: (() -> Unit)?,
) {
    // ADR-121: a veiled Intimacy call shows no self video either.
    val veiled by viewModel.veiled.collectAsStateWithLifecycle()
    val selfVideo = view.state == PeerState.Connected && view.local.cameraOn && !view.covered && !veiled
    // ADR-123: the optional ring light, off at the start of every call, never in a Private call.
    val mode by viewModel.mode.collectAsStateWithLifecycle()
    val ringLight = rememberRingLight(viewModel.video, mode, selfVideo, view.connectedAtMillis)
    RingLightGlow(ringLight.lit)
    if (selfVideo) SelfBubble(viewModel.video, ringLight.lit)
    // Live reactions float over the video and under the controls, taking no touches (ADR-090).
    CallReactionLayer(viewModel)
    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(Nook.spacing.md)
            .pointerInput(chrome) {
                // Watches touches without taking them: a touch while the controls show restarts the quiet time.
                awaitEachGesture { awaitFirstDown(requireUnconsumed = false).also { chrome.touched() } }
            },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        AnimatedVisibility(chrome.shown, enter = fadeIn(tween(FADE_MILLIS)), exit = fadeOut(tween(FADE_MILLIS))) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatusPill(view)
                if (privateCall) PrivateChip()
            }
        }
        Spacer(Modifier.weight(1f))
        if (view.covered) Message(stringResource(R.string.call_covered), Nook.colors.onMedia)
        val veiled by viewModel.veiled.collectAsStateWithLifecycle()
        if (veiled && !view.covered) Message(stringResource(R.string.call_veiled), Nook.colors.onMedia)
        Spacer(Modifier.height(Nook.spacing.md))
        // ADR-114: "Note" only in a running Standard call; the editor closes itself if the call stops offering it.
        val notes by viewModel.noteActions.notesAvailable.collectAsStateWithLifecycle()
        var noting by rememberSaveable { mutableStateOf(false) }
        Controls(
            view,
            viewModel,
            chrome.shown,
            onQuality = onQuality,
            onMakePrivate = if (privateCall) null else viewModel::makePrivate,
            onNote = if (notes) ({ noting = true }) else null,
            ringLight = ringLight,
        )
        if (noting) CallNoteEditor(viewModel.noteActions, onClose = { noting = false })
    }
    // ADR-119: stickers, the hold-hands glow and the snapshot's status and dialogs, over the controls (they take no
    // touches but their own buttons).
    CallExtrasLayer(viewModel.extras, viewModel.stickerCache)
}

@Composable
internal fun KeepScreenOn() {
    val host = LocalView.current
    DisposableEffect(host) {
        host.keepScreenOn = true
        onDispose { host.keepScreenOn = false }
    }
}

@Composable
private fun VideoSurface(video: CallVideo, local: Boolean, modifier: Modifier, description: Int) {
    val label = stringResource(description)
    val blocked by ScreenCapture.blocked.collectAsState()
    // ADR-059/061: call video follows the person's screenshot choice, and stays secure while protected content is
    // open, a Private call included (ADR-096: it can turn private mid-call). A SurfaceView's secure flag only takes
    // effect before it is attached, so any change of the decision recreates the view.
    key(blocked) {
        AndroidView(
            factory = { context ->
                CallVideoViews.create(context, video, local, secure = ScreenCapture.isBlockedNow())
            },
            onRelease = { CallVideoViews.release(it, video, local) },
            modifier = modifier.semantics { contentDescription = label },
        )
    }
}

/**
 * This phone's camera as a bubble that starts in the top end corner, follows a drag within the screen and settles in
 * the nearest corner when let go, as video calls usually do (ADR-085).
 */
@Composable
private fun SelfBubble(video: CallVideo, ringLight: Boolean) {
    BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().padding(Nook.spacing.md)) {
        val density = LocalDensity.current
        val maxX = with(density) { (maxWidth - BUBBLE_WIDTH).toPx() }.coerceAtLeast(0f)
        val maxY = with(density) { (maxHeight - BUBBLE_HEIGHT).toPx() }.coerceAtLeast(0f)
        val offset = remember(maxX, maxY) { Animatable(Offset(maxX, 0f), Offset.VectorConverter) }
        val scope = rememberCoroutineScope()
        Box(
            Modifier
                .offset { IntOffset(offset.value.x.roundToInt(), offset.value.y.roundToInt()) }
                .size(width = BUBBLE_WIDTH, height = BUBBLE_HEIGHT)
                .ringLightRing(ringLight, Nook.colors.onMedia, Nook.shapes.card)
                .clip(Nook.shapes.card)
                .pointerInput(maxX, maxY) {
                    detectDragGestures(
                        onDragEnd = {
                            val corner = Offset(
                                if (offset.value.x > maxX / 2) maxX else 0f,
                                if (offset.value.y > maxY / 2) maxY else 0f,
                            )
                            scope.launch { offset.animateTo(corner) }
                        },
                    ) { change, drag ->
                        change.consume()
                        val next = offset.value + drag
                        scope.launch { offset.snapTo(Offset(next.x.coerceIn(0f, maxX), next.y.coerceIn(0f, maxY))) }
                    }
                },
        ) {
            VideoSurface(video, local = true, Modifier.fillMaxSize(), R.string.call_self_video)
        }
    }
}

/**
 * Whether the call's controls show now. [touched] on any touch only restarts the quiet time while they show: it must
 * not show them, or the same tap's [toggle] (which runs after it, on release) would hide them again at once.
 */
@Stable
private class CallChrome {
    var shown by mutableStateOf(true)
    var touchedAt by mutableLongStateOf(0L)

    fun touched() {
        if (shown) touchedAt = System.nanoTime()
    }

    fun toggle() {
        shown = !shown
        touchedAt = System.nanoTime()
    }
}

@Composable
private fun rememberCallChrome(canHide: Boolean): CallChrome {
    val chrome = remember { CallChrome() }
    LaunchedEffect(canHide, chrome.shown, chrome.touchedAt) {
        if (!canHide) {
            chrome.shown = true
        } else if (chrome.shown) {
            delay(HIDE_AFTER_MILLIS)
            chrome.shown = false
        }
    }
    return chrome
}

/** TalkBack and other touch-exploration services: controls that vanish on a timer would strand their users. */
@Composable
private fun touchExploring(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        context.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true
    }
}

@Composable
private fun PartnerPlaceholder(view: CallView) {
    Column(
        Modifier.fillMaxSize().background(Nook.colors.background),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        UsMotif(
            closeness = if (view.state == PeerState.Connected) 1f else HALF,
            contentDescription = stringResource(R.string.call_partner_video),
        )
        Spacer(Modifier.height(Nook.spacing.lg))
        val status = statusText(view)
        Text(
            text = status,
            style = Nook.type.title,
            color = Nook.colors.textPrimary,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

@Composable
internal fun statusText(view: CallView): String = when (view.state) {
    PeerState.Preparing -> stringResource(R.string.call_state_preparing)
    PeerState.Signaling -> stringResource(R.string.call_state_calling)
    PeerState.Connecting -> stringResource(R.string.call_state_connecting)
    PeerState.Degraded -> stringResource(R.string.call_state_degraded)
    PeerState.Reconnecting -> stringResource(R.string.call_state_reconnecting)
    PeerState.Connected -> listOfNotNull(
        stringResource(R.string.call_partner_camera_off).takeIf { view.partner?.cameraOn == false },
        stringResource(R.string.call_partner_muted).takeIf { view.partner?.microphoneOn == false },
    ).joinToString(" · ")
    PeerState.Idle, PeerState.Closing, PeerState.Failed -> ""
}

@Composable
private fun StatusPill(view: CallView) {
    val since = view.connectedAtMillis
    // ADR-111: the clock wakes on each whole second of the call (CallClock), so the shown time turns over on time and
    // the pill recomposes once a second, not on an unaligned timer; the text is formatted once per shown second.
    val seconds by produceState(since?.let { CallClock.elapsedSeconds(System.currentTimeMillis() - it) }, since) {
        while (since != null) {
            val elapsed = System.currentTimeMillis() - since
            value = CallClock.elapsedSeconds(elapsed)
            delay(CallClock.untilNextSecond(elapsed))
        }
    }
    val clock = remember(seconds) { seconds?.let { duration(it * MILLIS_PER_SECOND) } }
    val parts = buildList {
        clock?.let(::add)
        when (view.path) {
            PathKind.Direct -> add(stringResource(R.string.call_path_direct))
            PathKind.Relayed -> add(stringResource(R.string.call_path_relayed))
            PathKind.Unknown -> Unit
        }
        // Claimed only once a partner frame has passed end-to-end decryption under this call's keys (ADR-062).
        if (view.state == PeerState.Connected && view.mediaVerified) add(stringResource(R.string.call_encrypted))
        if (view.state != PeerState.Connected) add(statusText(view))
    }.filter { it.isNotEmpty() }
    if (parts.isEmpty()) return
    Text(
        text = parts.joinToString(" · "),
        style = Nook.type.label,
        color = Nook.colors.onMedia,
        modifier = Modifier
            .clip(Nook.shapes.pill)
            .background(Nook.colors.scrim)
            .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xs),
    )
}

private fun duration(millis: Long): String {
    val seconds = (millis / MILLIS_PER_SECOND).coerceAtLeast(0)
    val hours = seconds / SECONDS_PER_HOUR
    val minutes = (seconds % SECONDS_PER_HOUR) / SECONDS_PER_MINUTE
    val rest = seconds % SECONDS_PER_MINUTE
    return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, rest) else "%d:%02d".format(minutes, rest)
}

/**
 * The call controls (UX_SPEC.md 3.4, ADR-074): low data, quality and Cover as chips above a translucent bar of round
 * icon buttons (speaker, camera, flip, microphone) with End, red and larger, at its end. A control that is "on" in
 * the sense the person must notice (muted, camera off, earpiece) is drawn filled.
 */
@Composable
private fun Controls(
    view: CallView,
    viewModel: CallViewModel,
    shown: Boolean,
    onQuality: (() -> Unit)?,
    onMakePrivate: (() -> Unit)?,
    onNote: (() -> Unit)?,
    ringLight: RingLightControl,
) {
    val reactions by viewModel.reactionsAvailable.collectAsStateWithLifecycle()
    var tray by rememberSaveable { mutableStateOf(false) }
    // The tray belongs to the controls (ADR-090): it closes when they hide or when the partner could not see it.
    LaunchedEffect(shown, reactions) { if (!shown || !reactions) tray = false }
    // ADR-119: hold hands, stickers over video and the consented snapshot fade with the controls too.
    AnimatedVisibility(shown, enter = fadeIn(tween(FADE_MILLIS)), exit = fadeOut(tween(FADE_MILLIS))) {
        CallExtrasControls(
            viewModel.extras,
            viewModel.stickerCache,
            Modifier.widthIn(max = CONTROLS_MAX_WIDTH),
        )
    }
    AnimatedVisibility(shown && reactions, enter = fadeIn(tween(FADE_MILLIS)), exit = fadeOut(tween(FADE_MILLIS))) {
        CallReactionControls(
            open = tray,
            onToggle = { tray = !tray },
            onReact = viewModel::react,
            onStream = viewModel::reactStream,
            modifier = Modifier.widthIn(max = CONTROLS_MAX_WIDTH),
        )
    }
    Row(
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().widthIn(max = CONTROLS_MAX_WIDTH),
    ) {
        AnimatedVisibility(shown, enter = fadeIn(tween(FADE_MILLIS)), exit = fadeOut(tween(FADE_MILLIS))) {
            Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
                Chip(
                    if (view.lowData) R.string.call_low_data_on else R.string.call_low_data_off,
                    active = view.lowData,
                    onClick = viewModel::toggleLowData,
                )
                onQuality?.let { Chip(R.string.call_quality, active = false, onClick = it) }
                onMakePrivate?.let { Chip(R.string.call_make_private, active = false, onClick = it) }
                onNote?.let { Chip(R.string.call_notepad_open, active = false, onClick = it) }
                if (ringLight.offered) {
                    Chip(
                        if (ringLight.on) R.string.call_ring_light_on else R.string.call_ring_light_off,
                        active = ringLight.on,
                        onClick = ringLight.onToggle,
                    )
                }
            }
        }
        // Cover is large and unmistakable (UX_SPEC.md 3.4), and never hides with the rest (FR-CALL-4: one tap).
        Chip(
            if (view.covered) R.string.call_uncover else R.string.call_cover,
            active = view.covered,
            onClick = viewModel::toggleCover,
        )
    }
    AnimatedVisibility(shown, enter = fadeIn(tween(FADE_MILLIS)), exit = fadeOut(tween(FADE_MILLIS))) {
        ControlBar(view, viewModel)
    }
}

@Composable
private fun ControlBar(view: CallView, viewModel: CallViewModel) {
    val local = view.local
    Column {
        Spacer(Modifier.height(Nook.spacing.md))
        Row(
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = CONTROLS_MAX_WIDTH)
                .clip(Nook.shapes.pill)
                .background(Nook.colors.scrim)
                .padding(horizontal = Nook.spacing.sm, vertical = Nook.spacing.sm),
        ) {
            RoundControl(
                icon = if (view.speakerphone) NookIcons.Speaker else NookIcons.SpeakerOff,
                label = if (view.speakerphone) R.string.call_earpiece else R.string.call_speaker,
                active = !view.speakerphone,
                onClick = viewModel::toggleSpeaker,
            )
            RoundControl(
                icon = if (local.cameraOn) NookIcons.Video else NookIcons.VideoOff,
                label = if (local.cameraOn) R.string.call_camera_off else R.string.call_camera_on,
                active = !local.cameraOn,
                onClick = viewModel::toggleCamera,
            )
            RoundControl(NookIcons.FlipCamera, R.string.call_flip, active = false, onClick = viewModel::switchCamera)
            RoundControl(
                icon = if (local.microphoneOn) NookIcons.Mic else NookIcons.MicOff,
                label = if (local.microphoneOn) R.string.call_mute else R.string.call_unmute,
                active = !local.microphoneOn,
                onClick = viewModel::toggleMicrophone,
            )
            NookIconButton(
                icon = NookIcons.CallEnd,
                label = stringResource(R.string.call_end),
                onClick = viewModel::hangup,
                tint = inkOn(Nook.colors.danger),
                container = Nook.colors.danger,
                size = END_SIZE,
                iconSize = END_ICON,
            )
        }
    }
}

@Composable
private fun RoundControl(icon: ImageVector, label: Int, active: Boolean, onClick: () -> Unit) {
    NookIconButton(
        icon = icon,
        label = stringResource(label),
        onClick = onClick,
        tint = if (active) inkOn(Nook.colors.onMedia) else Nook.colors.onMedia,
        container = if (active) Nook.colors.onMedia else Nook.colors.onMedia.copy(alpha = CONTROL_ALPHA),
        size = CONTROL_SIZE,
    )
}

@Composable
private fun Chip(label: Int, active: Boolean, onClick: () -> Unit) {
    Text(
        text = stringResource(label),
        style = Nook.type.label,
        color = if (active) inkOn(Nook.colors.onMedia) else Nook.colors.onMedia,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .sizeIn(minHeight = Nook.spacing.minTouchTarget)
            .clip(Nook.shapes.pill)
            .background(if (active) Nook.colors.onMedia else Nook.colors.scrim)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.sm),
    )
}

/**
 * The subtle mark of a Private call (ADR-096): a lock and "Private" on the scrim, read by TalkBack as the full
 * sentence of what it means.
 */
@Composable
private fun PrivateChip() {
    val meaning = stringResource(R.string.call_private_on)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xxs),
        modifier = Modifier
            .clip(Nook.shapes.pill)
            .background(Nook.colors.scrim)
            .padding(horizontal = Nook.spacing.sm, vertical = Nook.spacing.xs)
            .clearAndSetSemantics { contentDescription = meaning },
    ) {
        NookIcon(NookIcons.Lock, tint = Nook.colors.onMedia, size = PRIVATE_ICON)
        Text(stringResource(R.string.call_private_chip), style = Nook.type.label, color = Nook.colors.onMedia)
    }
}

private val PRIVATE_ICON = 14.dp
private val BUBBLE_WIDTH = 108.dp
private val BUBBLE_HEIGHT = 156.dp
private val CONTROLS_MAX_WIDTH = 520.dp
private val CONTROL_SIZE = 52.dp
private val END_SIZE = 64.dp
private val END_ICON = 30.dp
private const val HALF = 0.5f
private const val HIDE_AFTER_MILLIS = 4_000L
private const val FADE_MILLIS = 220
private const val CONTROL_ALPHA = 0.18f
private const val MILLIS_PER_SECOND = 1_000L
private const val SECONDS_PER_MINUTE = 60L
private const val SECONDS_PER_HOUR = 3_600L
