package nook.feature.call.extras

import android.provider.Settings
import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import nook.core.designsystem.component.NookAlertDialog
import nook.core.designsystem.component.NookIcon
import nook.core.designsystem.component.NookIconButton
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.pip.LocalPictureInPicture
import nook.core.designsystem.theme.Nook
import nook.core.designsystem.theme.inkOn
import nook.core.stickers.OverlaySticker
import nook.core.stickers.ui.StickerCache
import nook.core.stickers.ui.StickerImage
import nook.feature.call.R

/** Nook's reduce motion, or the system's animator scale at 0 (ADR-091 item 5). */
@Composable
private fun reduceMotion(): Boolean {
    val themed = Nook.motion.reduceMotion
    val context = LocalContext.current
    val system = remember(context) {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }
    return themed || system
}

/**
 * Everything the call extras draw over the partner's video (ADR-119): floating stickers, the hold-hands glow and
 * heartbeat, the snapshot's status and countdown, its dialogs and its one-line notices. Takes no touches except its
 * own chips and dialogs. Collects only while the call screen is composed: what arrives meanwhile is missed.
 */
@Composable
internal fun BoxScope.CallExtrasLayer(extras: CallExtras, cache: StickerCache) {
    val reduce = reduceMotion()
    val hold by extras.hold.collectAsState()
    HoldGlow(hold.joined, reduce)
    HoldHeartbeat(hold.joined)
    FloatingStickers(extras, cache, reduce)
    SnapshotStatus(extras, Modifier.align(Alignment.Center))
    SnapshotNotices(extras, Modifier.align(Alignment.TopCenter))
    SnapshotDialogs(extras)
    ScreenVisibility(extras)
    // Leaving the call screen lets go of the heart at once.
    DisposableEffect(extras) { onDispose { extras.releaseHeart() } }
}

/**
 * Security review M1: a snapshot runs only while the person can see its countdown and Stop. This layer tells the
 * extras the call screen is in front only while its lifecycle is RESUMED and the phone is not in picture in picture.
 * Pausing (Home, another app, the lock screen), picture in picture (where this layer is not composed at all) and
 * leaving the call screen each end a snapshot under way at once: an ask is withdrawn, a question on screen is answered
 * Unavailable, a countdown stops before any still.
 */
@Composable
private fun ScreenVisibility(extras: CallExtras) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val pip = LocalPictureInPicture.current
    DisposableEffect(extras, lifecycle, pip) {
        fun update() = extras.screenVisible(!pip && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        val observer = LifecycleEventObserver { _, _ -> update() }
        lifecycle.addObserver(observer)
        update()
        onDispose {
            lifecycle.removeObserver(observer)
            extras.screenVisible(false)
        }
    }
}

/**
 * The extras' controls (ADR-119), beside the reactions among the call's controls (they fade with them): the heart to
 * hold, the sticker tray and "Take a photo together". Shown only while the partner's phone can receive them.
 */
@Composable
internal fun CallExtrasControls(extras: CallExtras, cache: StickerCache, modifier: Modifier = Modifier) {
    val available by extras.available.collectAsState()
    val gate by extras.conditions.collectAsState()
    val hold by extras.hold.collectAsState()
    var tray by remember { mutableStateOf(false) }
    LaunchedEffect(available, gate.liveAllowed) { if (!available || !gate.liveAllowed) tray = false }
    if (!available || !gate.liveAllowed) return
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.Start) {
        if (tray) {
            StickerTray(extras, cache)
            Spacer(Modifier.height(Nook.spacing.xs))
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HoldHeart(hold, onPress = extras::pressHeart, onRelease = extras::releaseHeart)
            NookIconButton(
                icon = NookIcons.Sticker,
                label = stringResource(if (tray) R.string.call_stickers_close else R.string.call_stickers_open),
                onClick = { tray = !tray },
                tint = if (tray) inkOn(Nook.colors.onMedia) else Nook.colors.onMedia,
                container = if (tray) Nook.colors.onMedia else Nook.colors.scrim,
            )
            // ADR-096, ADR-119: never in a Private or Sleep call, and not while covered.
            if (gate.snapshotOffered) {
                NookIconButton(
                    icon = NookIcons.Camera,
                    label = stringResource(R.string.call_snapshot_take),
                    onClick = extras::ask,
                    tint = Nook.colors.onMedia,
                    container = Nook.colors.scrim,
                )
            }
        }
        Spacer(Modifier.height(Nook.spacing.xs))
    }
}

/**
 * Press and hold (each touch goes down and comes up here, consumed, so the video's tap never sees it). TalkBack
 * cannot hold, so its activation toggles the hold instead; leaving the screen lets go.
 */
@Composable
private fun HoldHeart(hold: HoldView, onPress: () -> Unit, onRelease: () -> Unit) {
    val press by rememberUpdatedState(onPress)
    val release by rememberUpdatedState(onRelease)
    val mine by rememberUpdatedState(hold.mine)
    val label = stringResource(if (hold.mine) R.string.call_hold_let_go else R.string.call_hold_hands)
    val state = when {
        hold.joined -> stringResource(R.string.call_hold_joined)
        hold.partner -> stringResource(R.string.call_hold_partner_waiting)
        else -> null
    }
    val fill = when {
        hold.joined -> Nook.colors.us
        hold.partner -> Nook.colors.partner
        hold.mine -> Nook.colors.mine
        else -> Nook.colors.scrim
    }
    Box(
        modifier = Modifier
            .sizeIn(minWidth = Nook.spacing.minTouchTarget, minHeight = Nook.spacing.minTouchTarget)
            .size(Nook.spacing.minTouchTarget)
            .clip(CircleShape)
            .background(fill)
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown().consume()
                    press()
                    try {
                        waitForUpOrCancellation()?.consume()
                    } finally {
                        release()
                    }
                }
            }
            .semantics {
                role = Role.Button
                contentDescription = listOfNotNull(label, state).joinToString(". ")
                liveRegion = LiveRegionMode.Polite
                onClick(label) {
                    if (mine) release() else press()
                    true
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        NookIcon(NookIcons.Heart, tint = if (fill == Nook.colors.scrim) Nook.colors.onMedia else inkOn(fill))
    }
}

/** The person's own floatable stickers (never sensitive, never in a locked pack), loaded when the tray opens. */
@Composable
private fun StickerTray(extras: CallExtras, cache: StickerCache) {
    val stickers by produceState<List<OverlaySticker>?>(null, extras) { value = extras.pickable() }
    val scope = rememberCoroutineScope()
    val shown = stickers ?: return
    if (shown.isEmpty()) {
        Text(
            stringResource(R.string.call_stickers_empty),
            style = Nook.type.caption,
            color = Nook.colors.onMedia,
            modifier = Modifier.clip(Nook.shapes.pill).background(Nook.colors.scrim)
                .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xs),
        )
        return
    }
    LazyRow(
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xxs),
        modifier = Modifier.clip(Nook.shapes.pill).background(Nook.colors.scrim).padding(Nook.spacing.xxs),
    ) {
        itemsIndexed(shown, key = { _, sticker -> sticker.hash.hex }) { index, sticker ->
            val label = stringResource(R.string.call_stickers_send, index + 1)
            Box(
                Modifier
                    .size(TRAY_ITEM)
                    .clip(Nook.shapes.card)
                    .clickable(role = Role.Button, onClickLabel = label) {
                        scope.launch { extras.sendSticker(sticker) }
                    }
                    .semantics { contentDescription = label },
                contentAlignment = Alignment.Center,
            ) {
                StickerImage(
                    hash = sticker.hash,
                    cache = cache,
                    budget = cache.trayBudget,
                    animated = false,
                    size = TRAY_STICKER,
                    description = label,
                )
            }
        }
    }
}

/** At most [StickerStage.MAX_ON_SCREEN], each rising and fading for its lifetime; in place and fading when reduced. */
@Composable
private fun BoxScope.FloatingStickers(extras: CallExtras, cache: StickerCache, reduce: Boolean) {
    val stage = remember { StickerStage() }
    var sprites by remember { mutableStateOf(emptyList<StickerSprite>()) }
    LaunchedEffect(extras) {
        extras.stickers.collect {
            stage.add(it, System.nanoTime())
            sprites = stage.snapshot()
        }
    }
    LaunchedEffect(sprites) {
        val first = sprites.firstOrNull() ?: return@LaunchedEffect
        val left = StickerStage.LIFETIME_MILLIS - (System.nanoTime() - first.bornNanos) / NANOS_PER_MILLI
        delay(left.coerceAtLeast(0L))
        if (stage.prune(System.nanoTime())) sprites = stage.snapshot()
    }
    BoxWithConstraints(Modifier.matchParentSize()) {
        val width = maxWidth
        val height = maxHeight
        sprites.forEach { sprite ->
            key(sprite.sticker.serial) {
                val progress = remember { Animatable(0f) }
                LaunchedEffect(Unit) {
                    progress.animateTo(1f, tween(StickerStage.LIFETIME_MILLIS.toInt(), easing = LinearEasing))
                }
                val description = stringResource(
                    if (sprite.sticker.mine) R.string.call_sticker_mine else R.string.call_sticker_partner,
                )
                val x = width * (sprite.sticker.position / PERCENT) - FLOAT_SIZE / 2
                val rise = if (reduce) 0f else progress.value * RISE_FRACTION
                Box(
                    Modifier
                        .offset(x = x, y = height * (START_FRACTION - rise))
                        .graphicsLayer { alpha = fadeOut(progress.value) }
                        .semantics { if (!sprite.sticker.mine) liveRegion = LiveRegionMode.Polite },
                ) {
                    StickerImage(
                        hash = sprite.sticker.sticker.hash,
                        cache = cache,
                        budget = cache.chatBudget,
                        animated = sprite.sticker.sticker.animated && !reduce,
                        size = FLOAT_SIZE,
                        description = description,
                    )
                }
            }
        }
    }
}

/** Fully there for most of its life, then fading out over the last part. */
private fun fadeOut(progress: Float): Float =
    if (progress < FADE_FROM) 1f else ((1f - progress) / (1f - FADE_FROM)).coerceIn(0f, 1f)

/** Both holding: a soft warm glow at the edges, beating with the heart unless motion is reduced. Gone at release. */
@Composable
private fun HoldGlow(joined: Boolean, reduce: Boolean) {
    if (!joined) return
    val glow = Nook.colors.us
    val beat = if (reduce) {
        1f
    } else {
        val transition = rememberInfiniteTransition(label = "hold")
        val value by transition.animateFloat(
            initialValue = GLOW_LOW,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(BEAT_MILLIS.toInt() / 2), RepeatMode.Reverse),
            label = "beat",
        )
        value
    }
    Box(
        Modifier
            .fillMaxSize()
            .graphicsLayer { alpha = beat }
            .drawBehind {
                drawRect(
                    Brush.radialGradient(
                        colors = listOf(Color.Transparent, glow.copy(alpha = GLOW_ALPHA)),
                        center = Offset(size.width / 2, size.height / 2),
                        radius = size.maxDimension * GLOW_RADIUS,
                    ),
                )
            },
    )
}

/**
 * A gentle lub-dub every second while both hold, through the view's haptic feedback, which follows the system's
 * touch feedback setting (off there, off here). Cancelled the moment either lets go.
 */
@Composable
private fun HoldHeartbeat(joined: Boolean) {
    val view = LocalView.current
    LaunchedEffect(joined) {
        if (!joined) return@LaunchedEffect
        while (true) {
            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            delay(DUB_AFTER_MILLIS)
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            delay(BEAT_MILLIS - DUB_AFTER_MILLIS)
        }
    }
}

/** "Asking your partner…", the countdown, "Taking the photo…", each with a way to stop it where one exists. */
@Composable
private fun SnapshotStatus(extras: CallExtras, modifier: Modifier) {
    val stage by extras.snapshot.collectAsState()
    val text = when (val current = stage) {
        is SnapshotStage.Asking -> stringResource(R.string.call_snapshot_asking)
        is SnapshotStage.Countdown -> {
            val seconds by produceState(secondsLeft(current.endsAtNanos), current) {
                while (true) {
                    value = secondsLeft(current.endsAtNanos)
                    delay(COUNTDOWN_REFRESH_MILLIS)
                }
            }
            stringResource(R.string.call_snapshot_countdown, seconds)
        }
        is SnapshotStage.Capturing -> stringResource(R.string.call_snapshot_capturing)
        SnapshotStage.Idle, is SnapshotStage.Asked -> return
    }
    val stop = when (stage) {
        is SnapshotStage.Asking -> R.string.call_snapshot_cancel
        is SnapshotStage.Countdown -> R.string.call_snapshot_stop
        else -> null
    }
    Column(
        modifier
            .safeDrawingPadding()
            .clip(Nook.shapes.card)
            .background(Nook.colors.scrim)
            .padding(Nook.spacing.md),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text,
            style = Nook.type.title,
            color = Nook.colors.onMedia,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        stop?.let {
            Spacer(Modifier.height(Nook.spacing.xs))
            NookQuietButton(text = stringResource(it), onClick = extras::cancelSnapshot)
        }
    }
}

private fun secondsLeft(endsAtNanos: Long): Int =
    ((endsAtNanos - System.nanoTime() + NANOS_PER_SECOND - 1) / NANOS_PER_SECOND).toInt().coerceAtLeast(1)

/** One calm sentence at a time, for a few seconds, read politely by TalkBack. */
@Composable
private fun SnapshotNotices(extras: CallExtras, modifier: Modifier) {
    var notice by remember { mutableStateOf<SnapshotNotice?>(null) }
    LaunchedEffect(extras) { extras.notices.collect { notice = it } }
    LaunchedEffect(notice) {
        if (notice != null) {
            delay(NOTICE_MILLIS)
            notice = null
        }
    }
    val shown = notice ?: return
    Text(
        stringResource(shown.text()),
        style = Nook.type.body,
        color = Nook.colors.onMedia,
        textAlign = TextAlign.Center,
        modifier = modifier
            .safeDrawingPadding()
            .padding(top = NOTICE_TOP, start = Nook.spacing.md, end = Nook.spacing.md)
            .clip(Nook.shapes.card)
            .background(Nook.colors.scrim)
            .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.sm)
            .semantics { liveRegion = LiveRegionMode.Polite },
    )
}

private fun SnapshotNotice.text(): Int = when (this) {
    SnapshotNotice.Declined -> R.string.call_snapshot_declined
    SnapshotNotice.NoAnswer -> R.string.call_snapshot_no_answer
    SnapshotNotice.PartnerUnavailable -> R.string.call_snapshot_partner_unavailable
    SnapshotNotice.Cancelled -> R.string.call_snapshot_cancelled
    SnapshotNotice.NotNow -> R.string.call_snapshot_not_now
    SnapshotNotice.Saved -> R.string.call_snapshot_saved
    SnapshotNotice.Failed -> R.string.call_snapshot_failed
}

/**
 * The first-media notice when it was never seen, else the partner's question: a fresh dialog for exactly that
 * request, with Accept and Not now. Closing it is Not now. Both are windows of the call's own activity, so they carry
 * its secure flag (NookAlertDialog, ADR-059).
 */
@Composable
private fun SnapshotDialogs(extras: CallExtras) {
    val intro by extras.intro.collectAsState()
    val stage by extras.snapshot.collectAsState()
    if (intro != null) {
        NookAlertDialog(
            onDismissRequest = extras::introDismissed,
            icon = { NookIcon(NookIcons.Shield, tint = Nook.colors.us) },
            title = { Text(stringResource(R.string.call_snapshot_intro_title)) },
            text = { Text(stringResource(R.string.call_snapshot_intro_body)) },
            confirmButton = {
                NookPrimaryButton(stringResource(R.string.call_snapshot_intro_ok), extras::introAcknowledged)
            },
            dismissButton = { NookQuietButton(stringResource(R.string.call_snapshot_decline), extras::introDismissed) },
        )
        return
    }
    val asked = stage as? SnapshotStage.Asked ?: return
    // Security review L1: Accept is live only after a moment, so a tap meant for the call screen (a reaction, the
    // heart) never lands on it. The machine refuses an early Accept as well; Not now and closing work at once.
    var armed by remember(asked.request) { mutableStateOf(false) }
    LaunchedEffect(asked.request) {
        delay(SnapshotMachine.ARM_MILLIS)
        armed = true
    }
    NookAlertDialog(
        onDismissRequest = { extras.declineSnapshot(asked.request) },
        icon = { NookIcon(NookIcons.Camera, tint = Nook.colors.us) },
        title = { Text(stringResource(R.string.call_snapshot_asked_title)) },
        text = { Text(stringResource(R.string.call_snapshot_asked_body)) },
        confirmButton = {
            NookPrimaryButton(
                stringResource(R.string.call_snapshot_accept),
                { if (armed) extras.acceptSnapshot(asked.request) },
                enabled = armed,
            )
        },
        dismissButton = {
            NookQuietButton(stringResource(R.string.call_snapshot_decline), { extras.declineSnapshot(asked.request) })
        },
    )
}

private val TRAY_ITEM = 56.dp
private val TRAY_STICKER = 48.dp
private val FLOAT_SIZE = 112.dp
private val NOTICE_TOP = 56.dp
private const val PERCENT = 100f
private const val START_FRACTION = 0.62f
private const val RISE_FRACTION = 0.3f
private const val FADE_FROM = 0.7f
private const val GLOW_LOW = 0.55f
private const val GLOW_ALPHA = 0.42f
private const val GLOW_RADIUS = 0.72f
private const val BEAT_MILLIS = 1_000L
private const val DUB_AFTER_MILLIS = 160L
private const val COUNTDOWN_REFRESH_MILLIS = 100L
private const val NOTICE_MILLIS = 4_000L
private const val NANOS_PER_MILLI = 1_000_000L
private const val NANOS_PER_SECOND = 1_000_000_000L
