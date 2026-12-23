package nook.core.stickers.convert

import nook.core.stickers.StickerLimits

/** How an animated sticker plays its trimmed clip (STICKERS.md section 1.3). */
enum class PlayMode { Loop, Reverse, Boomerang }

/**
 * The timeline settings of the editor: [trimStartMs] to [trimEndMs] of the source, played [speed] times as fast, at
 * most [fps] frames per second. Values outside the limits are clamped by [FramePlan.of], never trusted.
 */
data class Timeline(
    val trimStartMs: Int = 0,
    val trimEndMs: Int = Int.MAX_VALUE,
    val speed: Float = 1f,
    val fps: Int = StickerLimits.MAX_FPS,
    val mode: PlayMode = PlayMode.Loop,
) {
    companion object {
        const val MIN_SPEED = 0.25f
        const val MAX_SPEED = 4f
        const val MIN_FPS = 5
    }
}

/**
 * Which source frames an animated sticker keeps and how long each shows (STICKERS.md section 3, animated step 2).
 * [keep] lists source frames in increasing order (the order a GIF must be decoded in); [sequence] plays them as
 * positions into [keep] with durations, so Reverse and Boomerang reuse frames already encoded instead of decoding
 * twice.
 */
class FramePlan private constructor(val keep: IntArray, val sequence: List<Shown>, val durationMs: Int) {
    class Shown(val keepIndex: Int, val durationMs: Int)

    val frameCount: Int get() = sequence.size

    companion object {
        /**
         * The plan for a source whose frame i shows for [delaysMs]`[i]`. Output frames are sampled every 1000 / fps ms
         * of sticker time; samples that land on the same source frame merge into one longer frame. At most
         * [StickerLimits.MAX_DURATION_MS] in all (a longer trim is cut at its end; a boomerang counts both ways) and so
         * at most [StickerLimits.MAX_FRAMES] frames. O(samples × log frames). Null when nothing remains to play.
         */
        private const val MILLIS_PER_SECOND = 1_000

        fun of(delaysMs: IntArray, timeline: Timeline): FramePlan? {
            if (delaysMs.isEmpty()) return null
            val starts = LongArray(delaysMs.size + 1)
            for (i in delaysMs.indices) starts[i + 1] = starts[i] + delaysMs[i].coerceAtLeast(1)
            val length = starts.last()
            val speed = timeline.speed.takeIf { it.isFinite() }?.coerceIn(Timeline.MIN_SPEED, Timeline.MAX_SPEED) ?: 1f
            val fps = timeline.fps.coerceIn(Timeline.MIN_FPS, StickerLimits.MAX_FPS)
            val start = timeline.trimStartMs.toLong().coerceIn(0, length - 1)
            var end = timeline.trimEndMs.toLong().coerceIn(start + 1, length)
            val ways = if (timeline.mode == PlayMode.Boomerang) 2 else 1
            val maxSource = (StickerLimits.MAX_DURATION_MS.toLong() / ways * speed).toLong()
            if (end - start > maxSource) end = start + maxSource
            val playMs = ((end - start) / speed).toLong()
            val step = MILLIS_PER_SECOND / fps
            val samples = (playMs / step).toInt().coerceAtLeast(1)
            val frames = ArrayList<Pair<Int, Int>>(samples)
            for (k in 0 until samples) {
                val at = start + (k.toLong() * step * speed).toLong()
                val frame = frameAt(starts, at.coerceAtMost(end - 1))
                if (frames.isNotEmpty() && frames.last().first == frame) {
                    frames[frames.lastIndex] = frame to frames.last().second + step
                } else {
                    frames += frame to step
                }
            }
            return build(frames, timeline.mode)
        }

        private fun build(forward: List<Pair<Int, Int>>, mode: PlayMode): FramePlan {
            val keep = forward.map { it.first }.distinct().sorted().toIntArray()
            fun shown(pair: Pair<Int, Int>) = Shown(keep.binarySearch(pair.first), pair.second)
            val played = when (mode) {
                PlayMode.Loop -> forward.map(::shown)
                PlayMode.Reverse -> forward.asReversed().map(::shown)
                // Forward, then back without repeating either end frame.
                PlayMode.Boomerang -> forward.map(::shown) + forward.subList(0, forward.size).asReversed()
                    .drop(1).dropLast(1).map(::shown)
            }
            return FramePlan(keep, played, played.sumOf { it.durationMs })
        }

        /** The source frame showing at [timeMs]: the last start at or before it. O(log frames). */
        private fun frameAt(starts: LongArray, timeMs: Long): Int {
            var low = 0
            var high = starts.size - 2
            while (low < high) {
                val mid = (low + high + 1) ushr 1
                if (starts[mid] <= timeMs) low = mid else high = mid - 1
            }
            return low
        }
    }
}
