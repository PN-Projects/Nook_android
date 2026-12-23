package nook.core.stickers.convert

import kotlinx.coroutines.test.runTest
import nook.core.stickers.StickerLimits
import nook.core.stickers.edit.EditHistory
import nook.core.stickers.edit.MaskOp
import nook.core.stickers.edit.StickerEdit
import nook.core.stickers.edit.Stroke
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Frame selection, size fitting and editor history (STICKERS.md sections 1.3 and 3). */
class ConvertPlanTest {
    @Test
    fun `a 300 frame gif fits the frame duration and rate limits`() {
        val plan = checkNotNull(FramePlan.of(IntArray(300) { 40 }, Timeline()))
        assertTrue(plan.frameCount <= StickerLimits.MAX_FRAMES)
        assertTrue(plan.durationMs <= StickerLimits.MAX_DURATION_MS)
        assertTrue(plan.sequence.all { it.durationMs >= StickerLimits.MIN_FRAME_MS })
        assertTrue("decoded in order", plan.keep.toList() == plan.keep.sorted())
        assertEquals(6000, plan.durationMs)
    }

    @Test
    fun `trim speed and fps pick the right source frames`() {
        // Ten 100 ms frames; keep 200..600 ms at double speed and 10 fps: 200 ms of sticker, two 100 ms samples.
        val plan = checkNotNull(
            FramePlan.of(IntArray(10) { 100 }, Timeline(trimStartMs = 200, trimEndMs = 600, speed = 2f, fps = 10))
        )
        assertEquals(listOf(2, 4), plan.keep.toList())
        assertEquals(listOf(100, 100), plan.sequence.map { it.durationMs })
    }

    @Test
    fun `samples on one long source frame merge`() {
        val plan = checkNotNull(FramePlan.of(intArrayOf(1000, 1000), Timeline(fps = 20)))
        assertEquals(2, plan.frameCount)
        assertEquals(listOf(1000, 1000), plan.sequence.map { it.durationMs })
    }

    @Test
    fun `reverse and boomerang reuse the decoded frames and stay within limits`() {
        val delays = IntArray(100) { 50 }
        val reverse = checkNotNull(FramePlan.of(delays, Timeline(mode = PlayMode.Reverse)))
        assertEquals(reverse.keep.size - 1, reverse.sequence.first().keepIndex)
        val boomerang = checkNotNull(FramePlan.of(delays, Timeline(mode = PlayMode.Boomerang)))
        assertTrue(boomerang.durationMs <= StickerLimits.MAX_DURATION_MS)
        assertTrue(boomerang.frameCount <= StickerLimits.MAX_FRAMES)
        val order = boomerang.sequence.map { it.keepIndex }
        val peak = order.indexOf(order.max())
        assertEquals(0, order.first())
        assertEquals(boomerang.keep.size - 1, order.max())
        assertEquals("rises to the peak", order.subList(0, peak + 1).sorted(), order.subList(0, peak + 1))
        assertEquals("then falls", order.subList(peak, order.size).sortedDescending(), order.subList(peak, order.size))
    }

    @Test
    fun `hostile timelines are clamped`() {
        val plan = checkNotNull(
            FramePlan.of(
                IntArray(5) { 0 },
                Timeline(trimStartMs = -5, trimEndMs = Int.MAX_VALUE, speed = Float.NaN, fps = 1000)
            ),
        )
        assertTrue(plan.frameCount >= 1)
        assertNull(FramePlan.of(IntArray(0), Timeline()))
        val random = Random(9)
        repeat(2_000) {
            val delays = IntArray(1 + random.nextInt(400)) { random.nextInt(-10, 3000) }
            val timeline = Timeline(
                trimStartMs = random.nextInt(-100, 20_000),
                trimEndMs = random.nextInt(-100, 20_000),
                speed = random.nextFloat() * 10 - 1,
                fps = random.nextInt(-5, 60),
                mode = PlayMode.entries[random.nextInt(3)],
            )
            val p = checkNotNull(FramePlan.of(delays, timeline))
            assertTrue(p.frameCount in 1..StickerLimits.MAX_FRAMES)
            assertTrue(p.durationMs <= StickerLimits.MAX_DURATION_MS)
            assertTrue(p.keep.all { it in delays.indices })
        }
    }

    @Test
    fun `the fitter finds the best quality within the target in at most the allowed passes`() = runTest {
        var passes = 0
        // Size grows with quality: 1 KB per quality point.
        val fitter = SizeFitter(target = 50_000, cap = 90_000, maxPasses = 6)
        val chosen = fitter.fit({ q ->
            passes++
            q * 1000
        }, { it })
        assertTrue("passes $passes", passes <= 6)
        assertTrue(chosen!! <= 50_000)
        assertTrue("near the best quality, got $chosen", chosen >= 46_000)
    }

    @Test
    fun `the fitter takes the first quality when it already fits and gives up beyond the cap`() = runTest {
        var passes = 0
        val counted: suspend (Int) -> Int = { q ->
            passes++
            q
        }
        assertEquals(80, SizeFitter(100, 100, 6).fit(counted) { it })
        assertEquals(1, passes)
        assertNull(SizeFitter(10, 20, 5).fit<Int>({ null }, { size -> size }))
        // Nothing reaches the target, the smallest within the cap is kept.
        assertEquals(15, SizeFitter(10, 20, 5).fit({ q -> if (q < 30) 15 else 25 }, { it }))
    }

    @Test
    fun `history undoes and redoes within its bound`() {
        val history = EditHistory(capacity = 3)
        val stroke = Stroke(floatArrayOf(0f, 0f, 1f, 1f), 0.05f, 0)
        val edits = (1..5).map { n -> (1..n).fold(StickerEdit()) { e, _ -> e.withMask(MaskOp.Erase(stroke)) } }
        edits.forEach(history::push)
        assertEquals(5, history.current.mask.size)
        repeat(10) { history.undo() }
        assertEquals("only three steps kept", 2, history.current.mask.size)
        assertEquals(3, history.redo().mask.size)
        history.push(StickerEdit())
        assertTrue(!history.canRedo)
    }

    @Test
    fun `strokes and edits are bounded`() {
        var stroke = Stroke(floatArrayOf(), 0.1f, 0)
        repeat(Stroke.MAX_POINTS + 10) { stroke = stroke.plus(0.1f, 0.2f) }
        assertEquals(Stroke.MAX_POINTS, stroke.pointCount)
        var edit = StickerEdit()
        repeat(StickerEdit.MAX_DOODLES + 5) { edit = edit.withDoodle(stroke) }
        assertEquals(StickerEdit.MAX_DOODLES, edit.doodles.size)
    }
}
