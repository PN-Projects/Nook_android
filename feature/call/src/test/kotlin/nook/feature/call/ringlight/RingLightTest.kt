package nook.feature.call.ringlight

import nook.core.rtc.webrtc.LocalScene
import nook.feature.call.mode.CallMode
import nook.feature.call.mode.CallModeState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** ADR-123, FR-QUAL-9: the ring light's state rules. */
class RingLightTest {
    private val standard = CallModeState.Running(CallMode.Standard)
    private val dark = LocalScene(luma = 20, front = true, atMillis = 0L)

    private fun inputs(
        mode: CallModeState = standard,
        selfVideo: Boolean = true,
        onScreen: Boolean = true,
        scene: LocalScene? = dark,
    ) = RingLightInputs(mode, selfVideo, onScreen, scene)

    @Test
    fun itIsOffByDefaultAndLightsOnlyWhenTurnedOn() {
        val ready = inputs()
        assertTrue(RingLightPolicy.available(ready))
        assertFalse(RingLightPolicy.lit(ready, on = false))
        assertTrue(RingLightPolicy.lit(ready, on = true))
    }

    @Test
    fun neverInAPrivateCallEvenWhileItIsBeingPlaced() {
        val privateCall = inputs(mode = CallModeState.Running(CallMode.Private))
        val armed = inputs(mode = CallModeState.Armed(CallMode.Private, armedAtMillis = 0L))
        listOf(privateCall, armed).forEach { blocked ->
            assertFalse(RingLightPolicy.meters(blocked))
            assertFalse(RingLightPolicy.available(blocked))
            assertFalse(RingLightPolicy.offered(blocked, dim = true, on = true))
            assertFalse(RingLightPolicy.lit(blocked, on = true))
        }
        // An armed Standard call is not private.
        assertTrue(RingLightPolicy.lit(inputs(mode = CallModeState.Armed(CallMode.Standard, 0L)), on = true))
    }

    @Test
    fun neverInASleepCall() {
        val sleep = inputs(mode = CallModeState.Running(CallMode.Sleep))
        assertFalse(RingLightPolicy.meters(sleep))
        assertFalse(RingLightPolicy.lit(sleep, on = true))
    }

    @Test
    fun onlyForTheFrontCamerasOwnPictureOnTheCallScreen() {
        val back = inputs(scene = dark.copy(front = false))
        val unknown = inputs(scene = null)
        val noVideo = inputs(selfVideo = false)
        val hidden = inputs(onScreen = false)
        listOf(back, unknown, noVideo, hidden).forEach { assertFalse(RingLightPolicy.lit(it, on = true)) }
        // The back camera and an unknown facing still meter (that is how the facing is learnt); the others do not.
        assertTrue(RingLightPolicy.meters(back))
        assertTrue(RingLightPolicy.meters(unknown))
        assertFalse(RingLightPolicy.meters(noVideo))
        assertFalse(RingLightPolicy.meters(hidden))
    }

    @Test
    fun offeredOnlyInTheDarkOrWhileOn() {
        val ready = inputs()
        assertFalse(RingLightPolicy.offered(ready, dim = false, on = false))
        assertTrue(RingLightPolicy.offered(ready, dim = true, on = false))
        // Its own glow can brighten the scene: once on, it stays offered (and lit) until the person turns it off.
        assertTrue(RingLightPolicy.offered(ready, dim = false, on = true))
        assertTrue(RingLightPolicy.lit(ready, on = true))
    }

    @Test
    fun theSceneTurnsDimAndBrightOnlyAfterReadingsInARow() {
        val scene = DimScene()
        var at = 0L
        fun read(luma: Int) = scene.onScene(LocalScene(luma, front = true, atMillis = at++))
        assertFalse(read(20))
        assertFalse(read(20))
        assertFalse(read(70)) // Between the thresholds: the run restarts.
        assertFalse(read(20))
        assertFalse(read(20))
        assertTrue(read(20))
        assertTrue(read(80)) // Not over the bright threshold.
        assertTrue(read(100))
        assertTrue(scene.onScene(null)) // Unknown: nothing changes and the run restarts.
        assertTrue(read(100))
        assertTrue(read(100))
        assertFalse(read(100))
    }

    /** Property: whatever the readings, the answer changes at most once per [DimScene.READINGS] readings. */
    @Test
    fun theDimAnswerNeverFlickers() {
        val random = Random(SEED)
        repeat(RUNS) {
            val scene = DimScene()
            var last = scene.dim
            var since = Int.MAX_VALUE / 2
            repeat(READS) { index ->
                val reading = if (random.nextInt(10) == 0) {
                    null
                } else {
                    LocalScene(random.nextInt(0, 256), front = true, atMillis = index.toLong())
                }
                val now = scene.onScene(reading)
                since++
                if (now != last) {
                    assertTrue("changed after $since readings", since >= DimScene.READINGS)
                    since = 0
                    last = now
                }
            }
        }
    }

    @Test
    fun theThresholdsLeaveAGap() {
        assertTrue(DimScene.DIM_LUMA < DimScene.BRIGHT_LUMA)
        assertEquals(3, DimScene.READINGS)
    }

    private companion object {
        const val SEED = 123
        const val RUNS = 300
        const val READS = 600
    }
}
