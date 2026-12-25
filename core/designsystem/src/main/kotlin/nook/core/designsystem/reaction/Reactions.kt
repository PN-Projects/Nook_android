package nook.core.designsystem.reaction

import android.content.Context
import android.provider.Settings
import android.view.HapticFeedbackConstants
import androidx.annotation.StringRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.collectLatest
import nook.core.designsystem.R
import nook.core.designsystem.theme.Nook

/**
 * The six live reactions (UX_SPEC.md 3.5: heart, kiss, laugh, fire, tear, blush), by the wire codes of PROTOCOL.md
 * section 9. The system emoji font draws them: nothing is downloaded.
 */
enum class ReactionGlyph(val code: Int, val emoji: String, @StringRes val send: Int, @StringRes val partner: Int) {
    Heart(1, "\u2764\uFE0F", R.string.reaction_send_heart, R.string.reaction_partner_heart),
    Kiss(2, "\uD83D\uDE18", R.string.reaction_send_kiss, R.string.reaction_partner_kiss),
    Laugh(3, "\uD83D\uDE02", R.string.reaction_send_laugh, R.string.reaction_partner_laugh),
    Fire(4, "\uD83D\uDD25", R.string.reaction_send_fire, R.string.reaction_partner_fire),
    Tear(5, "\uD83D\uDE22", R.string.reaction_send_tear, R.string.reaction_partner_tear),
    Blush(6, "\uD83D\uDE0A", R.string.reaction_send_blush, R.string.reaction_partner_blush),
    ;

    companion object {
        /** O(k) over six; an unknown code shows as a heart (never crashes a screen). */
        fun of(code: Int): ReactionGlyph = entries.firstOrNull { it.code == code } ?: Heart
    }
}

/**
 * A screen's floating reactions: the bounded [ReactionStage] plus what Compose observes. Main thread only. Each
 * screen remembers its own; the reactions themselves come from the shared live source (core:rtc LiveReactions).
 */
@Stable
class ReactionStageState internal constructor(private val stage: ReactionStage) {
    var sprites: List<ReactionSprite> by mutableStateOf(emptyList())
        private set

    /** The partner's reaction to speak now, by code; null until one arrives. */
    var announcement: Int? by mutableStateOf(null)
        private set

    /** Grows by one for every haptic due; the screen ticks once per change. */
    var haptics: Int by mutableIntStateOf(0)
        private set

    /** O(1) plus a copy of at most [ReactionStage.MAX_ON_SCREEN] items. */
    fun add(code: Int, mine: Boolean, positionPercent: Int, nowNanos: Long = System.nanoTime()) {
        val cue = stage.add(code, mine, positionPercent, nowNanos)
        sprites = stage.snapshot()
        if (cue.haptic) haptics++
        if (cue.announce) announcement = code
    }

    internal fun prune(nowNanos: Long) {
        if (stage.prune(nowNanos)) sprites = stage.snapshot()
    }
}

@Composable
fun rememberReactionStage(): ReactionStageState = remember { ReactionStageState(ReactionStage()) }

/**
 * The reactions tray (UX_SPEC.md 3.5): six round targets of at least 48 dp on a scrim pill. Tap sends one; press and
 * hold sends a short stream ([onStream]), offered to TalkBack as a second action. Labels come from resources.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ReactionTray(onReact: (Int) -> Unit, onStream: (Int) -> Unit, modifier: Modifier = Modifier) {
    val streamLabel = stringResource(R.string.reaction_stream)
    Row(
        modifier = modifier
            .clip(Nook.shapes.pill)
            .background(Nook.colors.scrim)
            .padding(horizontal = Nook.spacing.xxs, vertical = Nook.spacing.xxs),
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xxs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ReactionGlyph.entries.forEach { glyph ->
            val label = stringResource(glyph.send)
            Box(
                modifier = Modifier
                    .size(Nook.spacing.minTouchTarget)
                    .clip(CircleShape)
                    .combinedClickable(
                        role = Role.Button,
                        onLongClickLabel = streamLabel,
                        onLongClick = { onStream(glyph.code) },
                        onClick = { onReact(glyph.code) },
                    )
                    .semantics { contentDescription = label },
                contentAlignment = Alignment.Center,
            ) {
                Text(glyph.emoji, fontSize = TRAY_EMOJI.sp, modifier = Modifier.clearAndSetSemantics { })
            }
        }
    }
}

/**
 * Floats [state]'s reactions up from the bottom with a gentle wobble, mine in my accent and the partner's in theirs
 * (UX_SPEC.md 3.5), or fades them in place when motion is reduced. Takes no touches. A partner's reaction ticks the
 * haptics (at most every 250 ms) and is spoken politely (at most every 2 seconds). One frame loop runs only while
 * something is on screen; each frame touches at most [ReactionStage.MAX_ON_SCREEN] layers and recomposes nothing.
 */
@Composable
fun FloatingReactions(state: ReactionStageState, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val motion = ReactionMotion.select(Nook.motion.reduceMotion, remember(context) { animatorScale(context) })
    var frame by remember { mutableLongStateOf(System.nanoTime()) }
    LaunchedEffect(state) {
        // The frame loop runs only while something shows, and restarts the moment something new does.
        snapshotFlow { state.sprites.isNotEmpty() }.collectLatest { showing ->
            while (showing) {
                withFrameNanos { now -> frame = now }
                state.prune(frame)
            }
        }
    }
    val view = LocalView.current
    LaunchedEffect(state.haptics) {
        if (state.haptics > 0) view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }
    Box(modifier) {
        BoxWithConstraints(Modifier.matchParentSize().clearAndSetSemantics { }) {
            val density = LocalDensity.current
            val travel = with(density) { (maxHeight * TRAVEL).toPx() }
            val sway = with(density) { SWAY.toPx() }
            val bottom = maxHeight - BUBBLE - BOTTOM_GAP
            state.sprites.forEach { sprite ->
                key(sprite.id) {
                    val accent = if (sprite.mine) Nook.colors.mine else Nook.colors.partner
                    Box(
                        modifier = Modifier
                            .offset(x = maxWidth * sprite.position - BUBBLE / 2, y = bottom)
                            .size(BUBBLE)
                            .graphicsLayer {
                                val progress = ReactionPath.progress(sprite, frame)
                                translationY = -travel * ReactionPath.rise(motion, progress)
                                translationX = sway * ReactionPath.wobble(motion, sprite, progress)
                                alpha = ReactionPath.alpha(motion, progress)
                                val scale = ReactionPath.scale(motion, progress)
                                scaleX = scale
                                scaleY = scale
                            }
                            .clip(CircleShape)
                            .background(accent.copy(alpha = HALO_ALPHA)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(ReactionGlyph.of(sprite.code).emoji, fontSize = FLOAT_EMOJI.sp)
                    }
                }
            }
        }
        state.announcement?.let { code ->
            val text = stringResource(ReactionGlyph.of(code).partner)
            Box(
                Modifier
                    .align(Alignment.TopCenter)
                    .size(1.dp)
                    .semantics {
                        liveRegion = LiveRegionMode.Polite
                        contentDescription = text
                    },
            )
        }
    }
}

/** The system's animator duration scale (developer options or accessibility "Remove animations"); 1 if unreadable. */
private fun animatorScale(context: Context): Float =
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)

private val BUBBLE = 52.dp
private val BOTTOM_GAP = 96.dp
private val SWAY = 14.dp
private const val TRAVEL = 0.55f
private const val HALO_ALPHA = 0.28f
private const val TRAY_EMOJI = 26
private const val FLOAT_EMOJI = 30
