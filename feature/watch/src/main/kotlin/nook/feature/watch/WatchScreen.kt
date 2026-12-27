package nook.feature.watch

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.view.SurfaceView
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import nook.core.designsystem.component.NookConfirmDialog
import nook.core.designsystem.component.NookIcon
import nook.core.designsystem.component.NookIconButton
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.pip.LocalPictureInPicture
import nook.core.designsystem.reaction.ReactionTray
import nook.core.designsystem.secure.ScreenCapture
import nook.core.designsystem.theme.Nook
import nook.core.media.watch.WatchEnd
import nook.core.media.watch.WatchPhase
import nook.core.media.watch.WatchRole
import nook.core.media.watch.WatchWait
import kotlin.math.abs
import kotlin.math.ceil

/** Picture sizes, cycled by the aspect button. */
internal enum class PictureSize(val label: Int) { Fit(
    R.string.watch_aspect_fit
), Fill(R.string.watch_aspect_fill), Stretch(R.string.watch_aspect_stretch) }

/**
 * The full-screen player (UX_SPEC.md 3.5): video edge to edge, controls that fade after three seconds, and the
 * gestures people already know from media players: tap to show or hide, double-tap a side to skip ten seconds,
 * drag sideways to seek with a preview, drag up or down on the left for brightness and on the right for volume, and
 * a lock that ignores everything but itself. Transport actions go through the shared session, so both phones follow.
 * [overlay] is the app's slot for a call pill when a call is running. [callVideo] and [partnerVideo] are the app's
 * slot for the partner's camera bubble during a video call (ADR-113): the call's state and its renderer, so this
 * feature never imports feature:call. Null when no call runs.
 */
@OptIn(UnstableApi::class)
@Composable
@Suppress("LongMethod", "CyclomaticComplexMethod")
fun WatchScreen(
    viewModel: WatchViewModel,
    callVideo: WatchCallVideo? = null,
    partnerVideo: @Composable (Modifier) -> Unit = {},
    overlay: @Composable BoxScope.() -> Unit = {},
) {
    val coordinator = viewModel.coordinator
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    var confirmLeave by remember { mutableStateOf(false) }
    // ADR-097: a dialog is a window of its own and would show in the small window over the film, so it closes there.
    val pip = LocalPictureInPicture.current
    LaunchedEffect(pip) { if (pip) confirmLeave = false }
    ImmersiveLandscape()
    // Awake only while the film runs: a paused or ended session lets the screen time out and the phone lock (review).
    KeepAwake(ui.phase == WatchPhase.Playing || ui.phase is WatchPhase.Countdown)
    BackHandler {
        if (ui.phase is WatchPhase.Ended) coordinator.dismiss() else confirmLeave = true
    }
    if (confirmLeave && !pip) {
        NookConfirmDialog(
            title = stringResource(R.string.watch_leave_title),
            body = stringResource(R.string.watch_leave_body),
            confirmText = stringResource(R.string.watch_leave),
            dismissText = stringResource(R.string.watch_keep),
            onConfirm = {
                confirmLeave = false
                coordinator.leave()
            },
            onDismiss = { confirmLeave = false },
            danger = true,
        )
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        when (val phase = ui.phase) {
            is WatchPhase.Inviting -> Waiting(
                text = stringResource(
                    if (ui.streamed) R.string.watch_inviting_stream else R.string.watch_inviting,
                    ui.title
                ),
                action = stringResource(R.string.watch_cancel),
                onAction = coordinator::leave,
            )
            is WatchPhase.Ended -> Waiting(
                text = stringResource(phase.why.text()),
                action = stringResource(R.string.watch_close),
                onAction = coordinator::dismiss,
                busy = false,
            )
            else -> {
                val call = remember(callVideo, partnerVideo) { CallBubble(callVideo, partnerVideo) }
                Player(viewModel, ui, call, onLeave = { confirmLeave = true })
            }
        }
        // ADR-097: picture in picture shows the film alone; the call pill stays on the full screen.
        if (!pip) overlay()
    }
}

@OptIn(UnstableApi::class)
@Composable
@Suppress("LongMethod", "CyclomaticComplexMethod")
private fun Player(viewModel: WatchViewModel, ui: WatchUi, call: CallBubble, onLeave: () -> Unit) {
    val coordinator = viewModel.coordinator
    val context = LocalContext.current
    val player = coordinator.currentPlayer
    // ADR-097: in picture in picture only the film shows; the same video view stays, so its secure flag holds.
    val pip = LocalPictureInPicture.current
    var controls by remember { mutableStateOf(true) }
    var locked by remember { mutableStateOf(false) }
    var picture by remember { mutableStateOf(PictureSize.Fit) }
    var tracks by remember { mutableStateOf(false) }
    var speeds by remember { mutableStateOf(false) }
    var touchedAt by remember { mutableLongStateOf(0L) }
    var seekPreview by remember { mutableStateOf<Long?>(null) }
    var hud by remember { mutableStateOf<Hud?>(null) }
    var skipChain by remember { mutableStateOf(SkipChain()) }
    var volume by remember { mutableFloatStateOf(player?.volume ?: 1f) }
    var brightness by remember { mutableFloatStateOf(currentBrightness(context)) }
    var landscape by remember { mutableStateOf(true) }
    // ADR-111: the playhead is polled only while the controls show, and read only inside the time row (a deferred
    // read through a lambda), so the 4 Hz tick recomposes that row instead of this whole player.
    val position = produceState(player?.positionMillis ?: 0L, player, controls) {
        while (controls) {
            value = player?.positionMillis ?: 0
            delay(POSITION_REFRESH_MILLIS)
        }
    }
    val playing = player?.playing == true
    val duration = ui.durationMillis
    // ADR-105: the person's own subtitle file, for this session only.
    val own by coordinator.subtitleUi.collectAsStateWithLifecycle()
    val addSubtitleFile = rememberSubtitlePicker(viewModel)
    val volumeLabel = stringResource(R.string.watch_volume, (volume * PERCENT).toInt())
    val brightnessLabel = stringResource(R.string.watch_brightness, (brightness * PERCENT).toInt())

    // Controls fade three seconds after the last touch while playing.
    LaunchedEffect(controls, touchedAt, playing) {
        if (controls && playing) {
            delay(HIDE_AFTER_MILLIS)
            controls = false
        }
    }
    LaunchedEffect(hud) {
        if (hud != null && seekPreview == null) {
            delay(GESTURE_LABEL_MILLIS)
            hud = null
        }
    }
    val touch = { touchedAt = System.nanoTime() }
    // Live reactions (ADR-090): the tray belongs to the controls, closing when they fade or nobody could see it.
    val reactions by viewModel.reactionsAvailable.collectAsStateWithLifecycle()
    var tray by remember { mutableStateOf(false) }
    LaunchedEffect(controls, locked, reactions) { if (!controls || locked || !reactions) tray = false }
    // On-screen text (ADR-113): the field closes with picture in picture, the lock, or a partner who cannot see it.
    val textAvailable by viewModel.textAvailable.collectAsStateWithLifecycle()
    var composing by remember { mutableStateOf(false) }
    LaunchedEffect(pip, locked, textAvailable) { if (pip || locked || !textAvailable) composing = false }
    var board by remember { mutableStateOf(TextBoard()) }
    LaunchedEffect(viewModel) { viewModel.texts.collect { board = board.add(it.text, it.mine, uiNowMillis()) } }
    LaunchedEffect(board.nextExpiryMillis) {
        val next = board.nextExpiryMillis ?: return@LaunchedEffect
        delay((next - uiNowMillis()).coerceAtLeast(0))
        board = board.prune(uiNowMillis())
    }
    // The partner's camera bubble (ADR-113): its rules are one pure function; a swipe hides it until reopened.
    var bubbleHidden by rememberSaveable { mutableStateOf(false) }
    val bubbleShown = PartnerBubbleRules.shown(call.state, pip, bubbleHidden)
    val bubbleReopen = PartnerBubbleRules.reopenOffered(call.state, pip, bubbleHidden)
    LaunchedEffect(pip) {
        if (pip) {
            controls = false
            tray = false
            hud = null
            seekPreview = null
            tracks = false
            speeds = false
        }
    }

    Box(Modifier.fillMaxSize()) {
        if (player != null) {
            // ADR-059: the film follows the person's screenshot choice. A SurfaceView is not reliably covered by the
            // window's secure flag, and its own flag takes effect only before it is attached: a change recreates it.
            val blocked by ScreenCapture.blocked.collectAsStateWithLifecycle()
            key(blocked) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { viewContext ->
                        PlayerView(viewContext).apply {
                            (videoSurfaceView as? SurfaceView)?.setSecure(blocked)
                            useController = false
                            setShutterBackgroundColor(android.graphics.Color.BLACK)
                            this.player = player.exo
                        }
                    },
                    update = { view ->
                        if (view.player !== player.exo) view.player = player.exo
                        view.resizeMode = when (picture) {
                            PictureSize.Fit -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                            PictureSize.Fill -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                            PictureSize.Stretch -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                        }
                    },
                    onRelease = { view -> view.player = null },
                )
            }
        }

        // Gestures: one layer over the video, below the controls.
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(locked) {
                    detectTapGestures(
                        onTap = {
                            controls = !controls
                            touch()
                        },
                        onDoubleTap = { offset ->
                            if (locked) return@detectTapGestures
                            val third = size.width / SIDES
                            val forward = offset.x > size.width - third
                            if (offset.x < third || forward) {
                                coordinator.skip(if (forward) WatchPlayer.SKIP_MILLIS else -WatchPlayer.SKIP_MILLIS)
                                // Repeated double taps on one side add up on screen: "+10 s", "+20 s"...
                                skipChain = skipChain.next(forward, System.currentTimeMillis())
                                hud = Hud.Skip(forward, skipChain.millis)
                            } else {
                                coordinator.togglePlay()
                            }
                            touch()
                        },
                    )
                }
                .pointerInput(locked, duration) {
                    if (locked) return@pointerInput
                    var start = 0L
                    var moved = 0f
                    detectHorizontalDragGestures(
                        onDragStart = {
                            start = player?.positionMillis ?: 0
                            moved = 0f
                        },
                        onDragEnd = {
                            seekPreview?.let(coordinator::seekTo)
                            seekPreview = null
                            hud = null
                        },
                        onDragCancel = {
                            seekPreview = null
                            hud = null
                        },
                        onHorizontalDrag = { change, amount ->
                            change.consume()
                            moved += amount
                            val delta = (moved / size.width * SEEK_SPAN_MILLIS).toLong()
                            val target = (start + delta).coerceIn(0, duration.takeIf { it > 0 } ?: Long.MAX_VALUE)
                            seekPreview = target
                            val sign = if (target >= start) "+" else "−"
                            hud = Hud.Seek("${formatTime(target)}  [$sign${formatTime(abs(target - start))}]")
                        },
                    )
                }
                .pointerInput(locked) {
                    if (locked) return@pointerInput
                    var left = false
                    detectVerticalDragGestures(
                        onDragStart = { offset -> left = offset.x < size.width / 2 },
                        onVerticalDrag = { change, amount ->
                            change.consume()
                            val step = -amount / size.height * DRAG_SENSITIVITY
                            if (left) {
                                brightness = (brightness + step).coerceIn(MIN_BRIGHTNESS, 1f)
                                setBrightness(context, brightness)
                                hud = Hud.Level(volume = false, fraction = brightness)
                            } else {
                                volume = (volume + step).coerceIn(0f, 1f)
                                player?.volume = volume
                                hud = Hud.Level(volume = true, fraction = volume)
                            }
                        },
                    )
                },
        )

        // Gesture feedback (ADR-085): a level meter on the side being swiped, a ripple on the side skipped, or the seek
        // target in the centre.
        when (val shown = hud.takeUnless { pip }) {
            is Hud.Level -> LevelMeter(
                shown,
                label = if (shown.volume) volumeLabel else brightnessLabel,
                modifier = Modifier
                    .align(if (shown.volume) Alignment.CenterEnd else Alignment.CenterStart)
                    .safeDrawingPadding()
                    .padding(horizontal = Nook.spacing.xl),
            )
            is Hud.Skip -> SkipRipple(
                shown,
                Modifier.align(if (shown.forward) Alignment.CenterEnd else Alignment.CenterStart),
            )
            is Hud.Seek -> Text(
                text = shown.text,
                style = Nook.type.title,
                color = Nook.colors.onMedia,
                modifier = Modifier
                    .align(Alignment.Center)
                    .background(Nook.colors.scrim, Nook.shapes.pill)
                    .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xs),
            )
            null -> Unit
        }

        // Over the picture, under the controls; takes no touches.
        if (!pip) WatchReactionLayer(viewModel)

        val ownTrack = own.track
        if (player != null && own.shown && ownTrack != null) {
            OwnSubtitleText(
                player = player,
                track = ownTrack,
                delayMillis = own.delayMillis,
                raised = controls && !pip && !locked,
                small = pip,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }

        StatusCenter(ui, Modifier.align(Alignment.Center))

        if (bubbleShown) PartnerBubble(interactive = !locked, onHide = { bubbleHidden = true }, video = call.video)
        if (!pip) OnScreenTextLayer(board)

        // Stream mode, as the guest: the link is slower than the film (ARCHITECTURE.md section 6.2).
        AnimatedVisibility(
            ui.tooSlow && !pip,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter).safeDrawingPadding().padding(top = 64.dp),
        ) {
            Text(
                text = stringResource(R.string.watch_too_slow),
                style = Nook.type.caption,
                color = Nook.colors.onMedia,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .padding(horizontal = Nook.spacing.lg)
                    .background(Nook.colors.scrim, Nook.shapes.card)
                    .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.sm)
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }

        if (locked) {
            AnimatedVisibility(
                controls && !pip,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.align(Alignment.CenterStart)
            ) {
                NookIconButton(
                    icon = NookIcons.Lock,
                    label = stringResource(R.string.watch_unlock),
                    onClick = {
                        locked = false
                        touch()
                    },
                    tint = Nook.colors.onMedia,
                    container = Nook.colors.scrim,
                    modifier = Modifier.safeDrawingPadding().padding(Nook.spacing.md),
                )
            }
        } else {
            // Faded by alpha rather than AnimatedVisibility, whose exiting content takes no touches: a tap on a
            // button as the controls fade still presses it, instead of falling through and bringing them back.
            // ADR-111: the fade's alpha is read in the layer only (draw phase), and whether anything is left to draw
            // through derivedStateOf, so the fade recomposes nothing per frame.
            val fade = animateFloatAsState(if (controls && !pip) 1f else 0f, label = "controls")
            val fading by remember(fade) { derivedStateOf { fade.value > 0f } }
            if (!pip && (controls || fading)) {
                Box(Modifier.fillMaxSize().graphicsLayer { alpha = fade.value }) {
                    Controls(
                        ui = ui,
                        playing = playing,
                        position = { seekPreview ?: position.value },
                        buffered = { player?.bufferedMillis ?: 0 },
                        picture = picture,
                        onLeave = onLeave,
                        onPlay = {
                            coordinator.togglePlay()
                            touch()
                        },
                        onSkip = { delta ->
                            coordinator.skip(delta)
                            touch()
                        },
                        onScrub = { target ->
                            seekPreview = target
                            touch()
                        },
                        onScrubEnd = {
                            seekPreview?.let(coordinator::seekTo)
                            seekPreview = null
                        },
                        onLock = {
                            locked = true
                            touch()
                        },
                        onPicture = {
                            picture = PictureSize.entries[(picture.ordinal + 1) % PictureSize.entries.size]
                            hud = null
                            touch()
                        },
                        onTracks = { tracks = true },
                        onSpeed = { speeds = true },
                        reactionsToggle = if (reactions) {
                            {
                                WatchReactionToggle(open = tray) {
                                    tray = !tray
                                    touch()
                                }
                            }
                        } else {
                            null
                        },
                        extras = {
                            if (bubbleReopen) {
                                NookIconButton(
                                    NookIcons.Video,
                                    stringResource(R.string.watch_bubble_show),
                                    {
                                        bubbleHidden = false
                                        touch()
                                    },
                                    tint = Nook.colors.onMedia,
                                )
                            }
                            if (textAvailable) {
                                NookIconButton(
                                    NookIcons.Chat,
                                    stringResource(R.string.watch_text_open),
                                    {
                                        composing = true
                                        controls = false
                                    },
                                    tint = Nook.colors.onMedia,
                                )
                            }
                        },
                        onRotate = {
                            landscape = !landscape
                            context.findActivity()?.requestedOrientation = if (landscape) {
                                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                            } else {
                                ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                            }
                            touch()
                        },
                    )
                    // Under the top bar, away from the centre transport buttons in either orientation.
                    if (tray) {
                        ReactionTray(
                            onReact = { code ->
                                viewModel.react(code)
                                touch()
                            },
                            onStream = { code ->
                                viewModel.reactStream(code)
                                touch()
                            },
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .safeDrawingPadding()
                                .padding(top = TRAY_TOP, end = Nook.spacing.md),
                        )
                    }
                }
            }
        }
    }
    if (!pip) TextComposer(open = composing, onSend = viewModel::sendText, onClose = { composing = false })
    if (tracks && player != null && !pip) {
        val choices = OwnSubtitleChoices(
            ui = own,
            onAddFile = addSubtitleFile,
            onShow = coordinator::showOwnSubtitles,
            onShift = coordinator::shiftSubtitles,
        )
        TracksDialog(player, choices) {
            tracks = false
            coordinator.clearSubtitleProblem()
        }
    }
    if (speeds && !pip) {
        SpeedDialog(
            current = ui.speedPermille,
            onPick = { permille ->
                speeds = false
                coordinator.setSpeed(permille)
            },
            onDismiss = { speeds = false },
        )
    }
}

/** The app's slot for the partner's camera bubble (ADR-113): the call's state (null without a call) and renderer. */
private class CallBubble(val state: WatchCallVideo?, val video: @Composable (Modifier) -> Unit)

/** What the player shows while a gesture runs (ADR-085). */
private sealed interface Hud {
    data class Level(val volume: Boolean, val fraction: Float) : Hud

    data class Skip(val forward: Boolean, val millis: Long) : Hud

    data class Seek(val text: String) : Hud
}

/** Double taps on one side within [SKIP_CHAIN_MILLIS] add up; another side or a pause starts again. O(1). */
private data class SkipChain(val forward: Boolean = true, val millis: Long = 0, val at: Long = 0) {
    fun next(side: Boolean, now: Long): SkipChain = if (side == forward && now - at <= SKIP_CHAIN_MILLIS) {
        copy(millis = millis + WatchPlayer.SKIP_MILLIS, at = now)
    } else {
        SkipChain(side, WatchPlayer.SKIP_MILLIS, now)
    }
}

/** A vertical meter with its icon, for the volume (right) and brightness (left) swipes. */
@Composable
private fun LevelMeter(level: Hud.Level, label: String, modifier: Modifier) {
    Column(
        modifier
            .background(Nook.colors.scrim, Nook.shapes.pill)
            .padding(horizontal = Nook.spacing.xs, vertical = Nook.spacing.sm)
            .clearAndSetSemantics { contentDescription = label },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
    ) {
        NookIcon(
            icon = if (level.volume) NookIcons.Volume else NookIcons.Brightness,
            tint = Nook.colors.onMedia,
            size = 22.dp,
        )
        val fill = Nook.colors.onMedia
        Canvas(Modifier.size(width = METER_WIDTH, height = METER_HEIGHT)) {
            val radius = CornerRadius(size.width / 2)
            drawRoundRect(fill.copy(alpha = TRACK_ALPHA), cornerRadius = radius)
            val filled = size.height * level.fraction.coerceIn(0f, 1f)
            drawRoundRect(fill, Offset(0f, size.height - filled), Size(size.width, filled), radius)
        }
        Text(
            text = "${(level.fraction * PERCENT).toInt()}",
            style = Nook.type.caption,
            color = Nook.colors.onMedia,
        )
    }
}

/** A half-ellipse from the skipped side with the running total, as video players show a double-tap skip. */
@Composable
private fun SkipRipple(skip: Hud.Skip, modifier: Modifier) {
    val seconds = (skip.millis / MILLIS_PER_SECOND).toInt()
    val text = stringResource(
        if (skip.forward) R.string.watch_skipped_forward else R.string.watch_skipped_back,
        seconds,
    )
    val shape = if (skip.forward) {
        RoundedCornerShape(topStartPercent = 50, bottomStartPercent = 50)
    } else {
        RoundedCornerShape(topEndPercent = 50, bottomEndPercent = 50)
    }
    Box(
        modifier
            .fillMaxHeight(RIPPLE_HEIGHT)
            .fillMaxWidth(RIPPLE_WIDTH)
            .background(Nook.colors.onMedia.copy(alpha = RIPPLE_ALPHA), shape)
            .clearAndSetSemantics { contentDescription = text },
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            NookIcon(
                icon = if (skip.forward) NookIcons.Forward else NookIcons.Replay,
                tint = Nook.colors.onMedia,
                size = 32.dp,
            )
            Text(text = text, style = Nook.type.label, color = Nook.colors.onMedia)
        }
    }
}

/** Countdown, waits and loading, centred over the video. */
@Composable
private fun StatusCenter(ui: WatchUi, modifier: Modifier) {
    when (val phase = ui.phase) {
        is WatchPhase.Countdown -> {
            val left by produceState(0, phase.atNanos) {
                while (true) {
                    value = ceil((phase.atNanos - System.nanoTime()) / NANOS_PER_SECOND).toInt().coerceAtLeast(1)
                    delay(COUNTDOWN_REFRESH_MILLIS)
                }
            }
            Text(
                text = left.toString(),
                fontSize = COUNTDOWN_SIZE.sp,
                style = Nook.type.display,
                color = Nook.colors.onMedia,
                modifier = modifier.semantics { contentDescription = left.toString() },
            )
        }
        WatchPhase.Preparing -> Pill(stringResource(R.string.watch_preparing), modifier, busy = true)
        is WatchPhase.Waiting -> Pill(
            text = stringResource(
                when (phase.why) {
                    WatchWait.MyBuffering -> R.string.watch_wait_me
                    WatchWait.PartnerBuffering -> R.string.watch_wait_partner
                    WatchWait.Connection -> R.string.watch_wait_connection
                },
            ),
            modifier = modifier,
            busy = true,
        )
        else -> Unit
    }
}

@Composable
private fun Pill(text: String, modifier: Modifier, busy: Boolean) {
    Row(
        modifier = modifier
            .background(Nook.colors.scrim, Nook.shapes.pill)
            .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
    ) {
        if (busy) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                color = Nook.colors.onMedia,
                strokeWidth = 2.dp
            )
        }
        Text(text, style = Nook.type.body, color = Nook.colors.onMedia)
    }
}

@Composable
@Suppress("LongParameterList", "LongMethod")
private fun Controls(
    ui: WatchUi,
    playing: Boolean,
    position: () -> Long,
    buffered: () -> Long,
    picture: PictureSize,
    onLeave: () -> Unit,
    onPlay: () -> Unit,
    onSkip: (Long) -> Unit,
    onScrub: (Long) -> Unit,
    onScrubEnd: () -> Unit,
    onLock: () -> Unit,
    onPicture: () -> Unit,
    onTracks: () -> Unit,
    onSpeed: () -> Unit,
    onRotate: () -> Unit,
    reactionsToggle: (@Composable () -> Unit)? = null,
    extras: @Composable () -> Unit = {},
) {
    Box(Modifier.fillMaxSize()) {
        // Top: leave, title and sync state, tracks.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Nook.colors.scrim, Color.Transparent)))
                .safeDrawingPadding()
                .padding(horizontal = Nook.spacing.xs, vertical = Nook.spacing.xxs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            NookIconButton(NookIcons.Back, stringResource(R.string.watch_exit), onLeave, tint = Nook.colors.onMedia)
            Column(Modifier.weight(1f).padding(horizontal = Nook.spacing.xs)) {
                Text(
                    ui.title,
                    style = Nook.type.title,
                    color = Nook.colors.onMedia,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                SyncLine(ui)
            }
            reactionsToggle?.invoke()
            NookIconButton(
                NookIcons.Subtitles,
                stringResource(R.string.watch_tracks),
                onTracks,
                tint = Nook.colors.onMedia
            )
            NookIconButton(NookIcons.Speed, stringResource(R.string.watch_speed), onSpeed, tint = Nook.colors.onMedia)
        }

        // Centre: back ten, play or pause, forward ten.
        Row(
            modifier = Modifier.align(Alignment.Center),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xl),
        ) {
            NookIconButton(
                NookIcons.Replay,
                stringResource(R.string.watch_back10),
                { onSkip(-WatchPlayer.SKIP_MILLIS) },
                tint = Nook.colors.onMedia,
                container = Nook.colors.scrim.copy(alpha = SOFT_SCRIM),
                size = 56.dp,
                iconSize = 28.dp,
            )
            NookIconButton(
                if (playing) NookIcons.Pause else NookIcons.Play,
                stringResource(if (playing) R.string.watch_pause else R.string.watch_play),
                onPlay,
                tint = Nook.colors.onMedia,
                container = Nook.colors.scrim.copy(alpha = SOFT_SCRIM),
                size = 76.dp,
                iconSize = 40.dp,
            )
            NookIconButton(
                NookIcons.Forward,
                stringResource(R.string.watch_forward10),
                { onSkip(WatchPlayer.SKIP_MILLIS) },
                tint = Nook.colors.onMedia,
                container = Nook.colors.scrim.copy(alpha = SOFT_SCRIM),
                size = 56.dp,
                iconSize = 28.dp,
            )
        }

        // Bottom: time, scrubber, total; then lock, picture size, speed and rotation.
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Transparent, Nook.colors.scrim)))
                .safeDrawingPadding()
                .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xs),
        ) {
            TimeRow(ui, position, buffered, onScrub, onScrubEnd)
            Row(verticalAlignment = Alignment.CenterVertically) {
                NookIconButton(NookIcons.Lock, stringResource(R.string.watch_lock), onLock, tint = Nook.colors.onMedia)
                NookIconButton(
                    NookIcons.AspectRatio,
                    stringResource(R.string.watch_aspect) + ": " + stringResource(picture.label),
                    onPicture,
                    tint = Nook.colors.onMedia,
                )
                Text(
                    stringResource(picture.label),
                    style = Nook.type.caption,
                    color = Nook.colors.onMedia.copy(alpha = DIM),
                )
                Spacer(Modifier.weight(1f))
                extras()
                Text(
                    stringResource(R.string.watch_speed_value, speedText(ui.speedPermille)),
                    style = Nook.type.label,
                    color = Nook.colors.onMedia,
                    modifier = Modifier.padding(horizontal = Nook.spacing.xs),
                )
                NookIconButton(
                    NookIcons.Fullscreen,
                    stringResource(R.string.watch_rotate),
                    onRotate,
                    tint = Nook.colors.onMedia
                )
            }
        }
    }
}

/**
 * The time, the scrubber and the total (or the time left, on a tap). ADR-111: the only part of the player that reads
 * the playhead, so its 4 Hz tick recomposes this row alone; each time text is formatted once per shown second.
 */
@Composable
private fun TimeRow(
    ui: WatchUi,
    position: () -> Long,
    buffered: () -> Long,
    onScrub: (Long) -> Unit,
    onScrubEnd: () -> Unit,
) {
    var remaining by remember { mutableStateOf(false) }
    val now = position()
    val duration = ui.durationMillis
    val elapsedText = remember(now / MILLIS_PER_SECOND_WATCH) { formatTime(now) }
    val total = remember(duration) { formatTime(duration) }
    val leftText = remember(remaining, (duration - now) / MILLIS_PER_SECOND_WATCH) {
        if (remaining) "−" + formatTime(duration - now) else null
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            elapsedText,
            style = Nook.type.label,
            color = Nook.colors.onMedia,
            modifier = Modifier.widthIn(min = 56.dp)
        )
        Scrubber(
            position = now,
            buffered = buffered(),
            duration = duration,
            partner = ui.partnerPositionMillis,
            onScrub = onScrub,
            onScrubEnd = onScrubEnd,
            modifier = Modifier.weight(1f).padding(horizontal = Nook.spacing.xs),
        )
        Text(
            text = leftText ?: total,
            style = Nook.type.label,
            color = Nook.colors.onMedia,
            textAlign = TextAlign.End,
            modifier = Modifier
                .widthIn(min = 56.dp)
                .pointerInput(Unit) { detectTapGestures { remaining = !remaining } },
        )
    }
}

/** "Both in sync" or "Syncing…", from the partner's reported playhead; nothing before the first report. */
@Composable
private fun SyncLine(ui: WatchUi) {
    val gap = ui.partnerGapMillis ?: return
    val synced = abs(gap) <= IN_SYNC_MILLIS || ui.phase !is WatchPhase.Playing
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xxs)
    ) {
        // ADR-122: the status tokens, not raw greens and ambers.
        val dot = if (synced) Nook.colors.success else Nook.colors.warning
        Canvas(Modifier.size(8.dp)) { drawCircle(dot) }
        Text(
            stringResource(if (synced) R.string.watch_in_sync else R.string.watch_syncing),
            style = Nook.type.caption,
            color = Nook.colors.onMedia.copy(alpha = DIM),
        )
        if (ui.role == WatchRole.Follower) Unit
    }
}

/**
 * The scrubber: played, buffered and the partner's playhead as a small rose marker (UX_SPEC.md 3.5). Drag or tap to
 * preview, release to seek both phones. TalkBack sees a slider it can set.
 */
@Composable
@Suppress("LongParameterList")
private fun Scrubber(
    position: Long,
    buffered: Long,
    duration: Long,
    partner: Long?,
    onScrub: (Long) -> Unit,
    onScrubEnd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val partnerColor = Nook.colors.partner
    val accent = Nook.colors.us
    val label = stringResource(R.string.watch_position)
    val total = duration.coerceAtLeast(1)
    val ink = Nook.colors.onMedia
    // The track and thumb grow under the finger (ADR-085), so the person sees what they hold.
    var dragging by remember { mutableStateOf(false) }
    val grow by animateFloatAsState(if (dragging) 1f else 0f, label = "scrub")
    Canvas(
        modifier = modifier
            .height(SCRUB_HEIGHT)
            .semantics {
                contentDescription = label
                progressBarRangeInfo = ProgressBarRangeInfo(position.toFloat(), 0f..total.toFloat())
                setProgress { target ->
                    onScrub(target.toLong())
                    onScrubEnd()
                    true
                }
            }
            .pointerInput(total) {
                detectTapGestures { offset ->
                    onScrub((offset.x / size.width * total).toLong().coerceIn(0, total))
                    onScrubEnd()
                }
            }
            .pointerInput(total) {
                detectHorizontalDragGestures(
                    onDragStart = { dragging = true },
                    onDragEnd = {
                        dragging = false
                        onScrubEnd()
                    },
                    onDragCancel = {
                        dragging = false
                        onScrubEnd()
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        onScrub((change.position.x / size.width * total).toLong().coerceIn(0, total))
                    },
                )
            },
    ) {
        val y = size.height / 2
        val track = (TRACK_DP + TRACK_GROW_DP * grow).dp.toPx()
        val radius = CornerRadius(track / 2)
        fun x(millis: Long) = (millis.coerceIn(0, total).toFloat() / total) * size.width
        drawRoundRect(ink.copy(alpha = UNPLAYED_ALPHA), Offset(0f, y - track / 2), Size(size.width, track), radius)
        drawRoundRect(ink.copy(alpha = BUFFERED_ALPHA), Offset(0f, y - track / 2), Size(x(buffered), track), radius)
        drawRoundRect(accent, Offset(0f, y - track / 2), Size(x(position), track), radius)
        partner?.let { drawCircle(partnerColor, radius = 4.dp.toPx(), center = Offset(x(it), y - 10.dp.toPx())) }
        drawCircle(ink, radius = (7 + 3 * grow).dp.toPx(), center = Offset(x(position), y))
    }
}

/** Speeds people use: half to double. */
@Composable
private fun SpeedDialog(current: Int, onPick: (Int) -> Unit, onDismiss: () -> Unit) {
    ChoiceDialog(
        title = stringResource(R.string.watch_speed),
        sections = listOf(
            null to SPEEDS.map { permille ->
                Choice(stringResource(R.string.watch_speed_value, speedText(permille)), permille == current) {
                    onPick(permille)
                }
            },
        ),
        onDismiss = onDismiss,
    )
}

@Composable
private fun Waiting(text: String, action: String, onAction: () -> Unit, busy: Boolean = true) {
    Column(
        modifier = Modifier.fillMaxSize().safeDrawingPadding().padding(Nook.spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.lg, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (busy) CircularProgressIndicator(color = Nook.colors.us)
        Text(
            text,
            style = Nook.type.title,
            color = Nook.colors.onMedia,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 480.dp)
        )
        if (busy) {
            NookQuietButton(action, onAction)
        } else {
            NookPrimaryButton(action, onAction, modifier = Modifier.width(200.dp))
        }
    }
}

/** Landscape, edge to edge; everything restored when the player goes away. */
@Composable
private fun ImmersiveLandscape() {
    val view = LocalView.current
    val context = LocalContext.current
    DisposableEffect(Unit) {
        val activity = context.findActivity()
        val window = activity?.window
        val previousOrientation = activity?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        val insets = window?.let { WindowCompat.getInsetsController(it, view) }
        insets?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        insets?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            insets?.show(WindowInsetsCompat.Type.systemBars())
            window?.let { shown ->
                shown.attributes = shown.attributes.apply {
                    screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                }
            }
            activity?.requestedOrientation = previousOrientation
        }
    }
}

private fun currentBrightness(context: Context): Float {
    val value = context.findActivity()?.window?.attributes?.screenBrightness ?: -1f
    return if (value < 0) DEFAULT_BRIGHTNESS else value
}

private fun setBrightness(context: Context, value: Float) {
    val window = context.findActivity()?.window ?: return
    window.attributes = window.attributes.apply { screenBrightness = value }
}

internal fun Context.findActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}

/** Keeps the screen on while [active], and only then; the window's own timeout applies otherwise. */
@Composable
private fun KeepAwake(active: Boolean) {
    val view = LocalView.current
    DisposableEffect(view, active) {
        view.keepScreenOn = active
        onDispose { view.keepScreenOn = false }
    }
}

private fun WatchEnd.text(): Int = when (this) {
    WatchEnd.Left -> R.string.watch_end_left
    WatchEnd.PartnerLeft -> R.string.watch_end_partner_left
    WatchEnd.Finished -> R.string.watch_end_finished
    WatchEnd.FileLost -> R.string.watch_end_file_lost
    WatchEnd.Declined -> R.string.watch_end_declined
    WatchEnd.DifferentFile -> R.string.watch_end_different
    WatchEnd.Busy -> R.string.watch_end_busy
    WatchEnd.PartnerFileLost -> R.string.watch_end_partner_file_lost
    WatchEnd.NoAnswer -> R.string.watch_end_no_answer
    WatchEnd.ConnectionLost -> R.string.watch_end_connection_lost
    WatchEnd.Broken -> R.string.watch_end_broken
}

private fun speedText(permille: Int): String {
    val whole = permille / PERMILLE
    val fraction = permille % PERMILLE
    // 1, 1.5, 1.25, 0.75: per mille shown with as few decimals as it needs.
    val decimals = fraction.toString().padStart(DECIMALS, '0').trimEnd('0')
    return if (decimals.isEmpty()) "$whole" else "$whole.$decimals"
}

private val SPEEDS = listOf(500, 750, 1_000, 1_250, 1_500, 2_000)

/** The top bar's height: the reactions tray opens just below it. */
private val TRAY_TOP = 60.dp
private const val DECIMALS = 3
private const val SOFT_SCRIM = 0.35f
private const val DIM = 0.8f
private const val PERCENT = 100
private const val PERMILLE = 1_000
private const val SIDES = 3
private const val HIDE_AFTER_MILLIS = 3_000L

/** The scrubber's track: thin at rest, thicker while dragged. */
private const val TRACK_DP = 4f
private const val TRACK_GROW_DP = 2f
private const val GESTURE_LABEL_MILLIS = 900L
private const val SKIP_CHAIN_MILLIS = 1_000L
private val SCRUB_HEIGHT = 48.dp
private const val UNPLAYED_ALPHA = 0.25f
private const val BUFFERED_ALPHA = 0.45f
private const val MILLIS_PER_SECOND = 1_000L
private const val RIPPLE_HEIGHT = 0.7f
private const val RIPPLE_WIDTH = 0.32f
private const val RIPPLE_ALPHA = 0.14f
private const val TRACK_ALPHA = 0.3f
private val METER_WIDTH = 6.dp
private val METER_HEIGHT = 120.dp
private const val POSITION_REFRESH_MILLIS = 250L
private const val MILLIS_PER_SECOND_WATCH = 1_000L
private const val COUNTDOWN_REFRESH_MILLIS = 100L
private const val COUNTDOWN_SIZE = 120
private const val NANOS_PER_SECOND = 1_000_000_000.0
private const val SEEK_SPAN_MILLIS = 120_000f
private const val DRAG_SENSITIVITY = 1.2f
private const val MIN_BRIGHTNESS = 0.02f
private const val DEFAULT_BRIGHTNESS = 0.5f
private const val IN_SYNC_MILLIS = 250L
