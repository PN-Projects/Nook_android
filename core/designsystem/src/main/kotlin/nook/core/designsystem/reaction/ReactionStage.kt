package nook.core.designsystem.reaction

import androidx.compose.runtime.Immutable
import kotlin.math.PI
import kotlin.math.sin

/**
 * One reaction floating on screen (ADR-090). [position] is 0 to 1 across the width; [durationMillis] is fixed when it
 * appears (1.2 to 2 seconds, UX_SPEC.md 1.3); [phase] sets its wobble so two reactions never move in lockstep.
 */
@Immutable
data class ReactionSprite(
    val id: Long,
    val code: Int,
    val mine: Boolean,
    val position: Float,
    val startNanos: Long,
    val durationMillis: Int,
    val phase: Float,
) {
    fun endNanos(): Long = startNanos + durationMillis * NANOS_PER_MILLI
}

/** What a reaction just added asks of the screen: a haptic tick, a spoken announcement. Both throttled. */
data class ReactionCue(val haptic: Boolean, val announce: Boolean)

/**
 * The reactions on screen now (ADR-090): at most [capacity], oldest dropped first, so a flood can never grow memory
 * or frame time. Plain state, not thread-safe: one screen owns it on the main thread.
 *
 * Cost: [add] is O(1) (one removal from the front when full, one append); [prune] is O(capacity) per frame, a
 * constant; [snapshot] copies at most [capacity] items. [work] counts every element this stage touched, so tests can
 * prove a flood costs O(1) amortised per reaction.
 */
class ReactionStage(private val capacity: Int = MAX_ON_SCREEN) {
    init {
        require(capacity > 0) { "Invariant: a stage shows at least one reaction" }
    }

    private val sprites = ArrayDeque<ReactionSprite>(capacity)
    private var nextId = 0L
    private var lastHapticNanos: Long? = null
    private var lastAnnounceNanos: Long? = null

    /** Elements appended, dropped or visited since this stage was made. */
    var work: Long = 0
        private set

    val size: Int get() = sprites.size

    /**
     * Shows a reaction from [nowNanos]. [positionPercent] 1 to 100 places it across the screen; anything else lets
     * the stage choose. A partner's reaction asks for a haptic at most every [HAPTIC_GAP_MILLIS] and an announcement
     * at most every [ANNOUNCE_GAP_MILLIS]; this phone's own never does (the tap was its feedback).
     */
    fun add(code: Int, mine: Boolean, positionPercent: Int, nowNanos: Long): ReactionCue {
        if (sprites.size >= capacity) {
            sprites.removeFirst()
            work++
        }
        val id = nextId++
        val mix = mix(id)
        val position = if (positionPercent in 1..PERCENT) {
            positionPercent / PERCENT.toFloat()
        } else {
            FALLBACK_LEFT + (mix ushr 1).rem(FALLBACK_SPAN_STEPS) / FALLBACK_SPAN_STEPS.toFloat() * FALLBACK_SPAN
        }
        val duration = MIN_DURATION_MILLIS + ((mix ushr DURATION_SHIFT).rem(DURATION_SPREAD + 1L)).toInt()
        val phase = ((mix ushr PHASE_SHIFT).rem(PHASE_STEPS)) / PHASE_STEPS.toFloat()
        sprites.addLast(ReactionSprite(id, code, mine, position, nowNanos, duration, phase))
        work++
        val haptic = !mine && due(lastHapticNanos, nowNanos, HAPTIC_GAP_MILLIS)
        if (haptic) lastHapticNanos = nowNanos
        val announce = !mine && due(lastAnnounceNanos, nowNanos, ANNOUNCE_GAP_MILLIS)
        if (announce) lastAnnounceNanos = nowNanos
        return ReactionCue(haptic, announce)
    }

    /** Removes every reaction that has finished by [nowNanos]; true when any did. O(capacity). */
    fun prune(nowNanos: Long): Boolean {
        work += sprites.size
        return sprites.removeAll { it.endNanos() <= nowNanos }
    }

    /** The reactions on screen, oldest first. */
    fun snapshot(): List<ReactionSprite> = sprites.toList()

    private fun due(last: Long?, now: Long, gapMillis: Long): Boolean =
        last == null || now - last >= gapMillis * NANOS_PER_MILLI

    companion object {
        /** UX_SPEC.md 1.3: bounded particle counts. Twelve is plenty to read as a shower, few enough to stay cheap. */
        const val MAX_ON_SCREEN = 12
        const val MIN_DURATION_MILLIS = 1_200
        const val MAX_DURATION_MILLIS = 2_000
        const val HAPTIC_GAP_MILLIS = 250L
        const val ANNOUNCE_GAP_MILLIS = 2_000L
        private const val DURATION_SPREAD = MAX_DURATION_MILLIS - MIN_DURATION_MILLIS
        private const val PERCENT = 100
        private const val FALLBACK_LEFT = 0.15f
        private const val FALLBACK_SPAN = 0.7f
        private const val FALLBACK_SPAN_STEPS = 64L
        private const val DURATION_SHIFT = 13
        private const val PHASE_SHIFT = 29
        private const val PHASE_STEPS = 360L

        /** SplitMix64's finaliser: decoration only, deterministic per reaction (no randomness source needed). */
        private fun mix(seed: Long): Long {
            var z = seed + GOLDEN
            z = (z xor (z ushr SHIFT_1)) * MIX_1
            z = (z xor (z ushr SHIFT_2)) * MIX_2
            return (z xor (z ushr SHIFT_3)) and Long.MAX_VALUE
        }

        private const val SHIFT_1 = 30
        private const val SHIFT_2 = 27
        private const val SHIFT_3 = 31

        private const val GOLDEN = -0x61c8864680b583ebL
        private const val MIX_1 = -0x40a7b892e31b1a47L
        private const val MIX_2 = -0x6b2fb644ecceee15L
    }
}

/**
 * How reactions move (ADR-090). [Rise] floats up with a gentle wobble; [Fade] appears in place and fades, for people
 * who turned motion down (Nook's reduce-motion setting, or the system's animator scale set to off).
 */
enum class ReactionMotion {
    Rise,
    Fade,
    ;

    companion object {
        /** A scale of 0, negative or unreadable (NaN) means the system has animations off. */
        fun select(reduceMotion: Boolean, animatorScale: Float): ReactionMotion =
            if (reduceMotion || !(animatorScale > 0f)) Fade else Rise
    }
}

/** Where a reaction is at [progress] 0 to 1 of its life. Pure, so it is tested without a screen. O(1). */
object ReactionPath {
    /** 0 to 1 of the sprite's life at [nowNanos]. */
    fun progress(sprite: ReactionSprite, nowNanos: Long): Float {
        val elapsed = (nowNanos - sprite.startNanos).coerceAtLeast(0) / NANOS_PER_MILLI.toFloat()
        return (elapsed / sprite.durationMillis).coerceIn(0f, 1f)
    }

    /** How far up its travel, 0 to 1: ease-out for [ReactionMotion.Rise], always 0 for [ReactionMotion.Fade]. */
    fun rise(motion: ReactionMotion, progress: Float): Float = when (motion) {
        ReactionMotion.Rise -> 1f - (1f - progress) * (1f - progress)
        ReactionMotion.Fade -> 0f
    }

    /** Sideways sway, -1 to 1 of the amplitude; none when motion is reduced. */
    fun wobble(motion: ReactionMotion, sprite: ReactionSprite, progress: Float): Float = when (motion) {
        ReactionMotion.Rise -> sin((progress * WOBBLES + sprite.phase) * 2 * PI).toFloat()
        ReactionMotion.Fade -> 0f
    }

    /** In quickly, out over the last part of its life. */
    fun alpha(motion: ReactionMotion, progress: Float): Float {
        val fadeIn = if (motion == ReactionMotion.Rise) RISE_IN else FADE_IN
        return when {
            progress < fadeIn -> progress / fadeIn
            progress > 1f - FADE_OUT -> ((1f - progress) / FADE_OUT).coerceAtLeast(0f)
            else -> 1f
        }
    }

    /** A small pop as it appears when rising; a constant size when motion is reduced. */
    fun scale(motion: ReactionMotion, progress: Float): Float = when (motion) {
        ReactionMotion.Rise -> if (progress < POP) POP_FROM + (1f - POP_FROM) * progress / POP else 1f
        ReactionMotion.Fade -> 1f
    }

    private const val WOBBLES = 1.5f
    private const val RISE_IN = 0.1f
    private const val FADE_IN = 0.15f
    private const val FADE_OUT = 0.35f
    private const val POP = 0.15f
    private const val POP_FROM = 0.6f
}

private const val NANOS_PER_MILLI = 1_000_000L
