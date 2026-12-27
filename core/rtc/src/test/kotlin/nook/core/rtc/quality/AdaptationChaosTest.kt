package nook.core.rtc.quality

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ADR-123, ROADMAP M4A acceptance ("adaptation never oscillates under the chaos matrix"), CALL_QUALITY.md section 5:
 * across every chaos profile and many seeds, the controller's switches per minute stay within bounds derived from its
 * own rules, not tuned to the results:
 * - a down-step needs [AdaptationController.DOWN_SAMPLES] congested seconds and an up-step a hold of at least
 *   [AdaptationController.UP_HOLD_SECONDS] that doubles on each reversal, so a link at the edge can reverse direction
 *   at most a few times in its first minute ([MAX_FLIPS_PER_MINUTE]) and then about once per maximal hold;
 * - audio changes within its profile need [AdaptationController.AUDIO_UP_SECONDS] healthy seconds to rise.
 */
class AdaptationChaosTest {
    private fun runs(profile: ChaosProfile) = (0 until SEEDS).map { seed -> ChaosRun(profile, seed).run(SECONDS) }

    @Test
    fun noProfileOscillates() {
        ChaosProfile.entries.forEach { profile ->
            runs(profile).forEachIndexed { seed, trace ->
                val video = Switches.video(trace)
                val flips = Switches.flips(video)
                val audio = Switches.audio(trace)
                val where = "${profile.name} seed $seed"
                assertTrue("$where video changes/min", Switches.mostInWindow(video, MINUTE) <= MAX_CHANGES_PER_MINUTE)
                assertTrue("$where flips/min", Switches.mostInWindow(flips, MINUTE) <= MAX_FLIPS_PER_MINUTE)
                assertTrue("$where audio changes/min", Switches.mostInWindow(audio, MINUTE) <= MAX_AUDIO_PER_MINUTE)
                // Once the profile's own events are over and the holds have grown, reversals are rare.
                val settled = flips.filter { it.second > profile.lastEvent + SETTLE_SECONDS }
                val settledMost = Switches.mostInWindow(settled, TEN_MINUTES)
                assertTrue("$where settled flips $settledMost", settledMost <= MAX_SETTLED_FLIPS)
            }
        }
    }

    @Test
    fun audioIsNeverStarvedAndStaysInItsProfile() {
        ChaosProfile.entries.forEach { profile ->
            runs(profile).forEach { trace ->
                trace.forEach { second ->
                    val bps = second.target.audioBps
                    assertTrue(bps in AudioProfile.SpeechStandard.minBps..AudioProfile.SpeechStandard.maxBps)
                }
            }
        }
    }

    /** A steady link settles: after its events, the rung it ends on is the one it held most of the last minutes. */
    @Test
    fun steadyProfilesSettleOnOneRung() {
        val expected = mapOf(
            ChaosProfile.Normal to VideoStep.Fhd,
            ChaosProfile.Cap3 to VideoStep.Hd,
            ChaosProfile.Cap1 to VideoStep.Sd,
            ChaosProfile.AsymmetricUplink to VideoStep.Tiny,
            ChaosProfile.Outage20 to VideoStep.Fhd,
            ChaosProfile.Handover to VideoStep.Hd,
        )
        expected.forEach { (profile, rung) ->
            runs(profile).forEach { trace ->
                val tail = trace.takeLast(TAIL_SECONDS).map { it.target.videoStep }
                val share = tail.count { it == rung }.toDouble() / tail.size
                assertTrue("${profile.name}: ${tail.groupingBy { it }.eachCount()}", share >= SETTLED_SHARE)
            }
        }
    }

    /**
     * Found by this harness (ADR-123): after a 20 s outage on a fast link, video used to stay paused for good, because
     * a tried resume gave the estimate only the 6 s warm-up to climb from an echo of the audio at libwebrtc's ramp,
     * and each failed try doubled the wait. Video must now come back within a minute of the network returning, and
     * no try may fail on a link that has room.
     */
    @Test
    fun videoComesBackAfterAnOutage() {
        runs(ChaosProfile.Outage20).forEachIndexed { seed, trace ->
            val back = ChaosProfile.OUTAGE_START + ChaosProfile.OUTAGE_SECONDS
            val resumed = trace.firstOrNull { it.second > back && it.target.videoStep != VideoStep.Paused }?.second
            assertTrue("seed $seed resumed at $resumed", resumed != null && resumed - back <= MINUTE)
            val pausedAgain = trace.any { it.second > (resumed ?: 0) && it.target.videoStep == VideoStep.Paused }
            assertTrue("seed $seed paused again", !pausedAgain)
        }
    }

    @Test
    fun theWindowCounterCountsTheBusiestMinute() {
        val changes = listOf(1, 2, 30, 61, 62, 63, 200).map { Switches.Change(it, up = it % 2 == 0) }
        assertEquals(4, Switches.mostInWindow(changes, MINUTE)) // 30, 61, 62 and 63.
        assertEquals(0, Switches.mostInWindow(emptyList(), MINUTE))
        assertEquals(listOf(2, 61, 62, 63, 200), Switches.flips(changes).map { it.second })
    }

    private companion object {
        const val SEEDS = 24
        const val SECONDS = 900
        const val MINUTE = 60
        const val TEN_MINUTES = 600
        const val SETTLE_SECONDS = 240
        const val TAIL_SECONDS = 180
        const val SETTLED_SHARE = 0.9

        /** A fall straight to the fitting rung is one change; a climb is one rung per hold of 10 s or more. */
        const val MAX_CHANGES_PER_MINUTE = 7

        /** Up at 0 s, down at 2 s, up after a 20 s hold, down 2 s later, up after 40 s: four reversals at most. */
        const val MAX_FLIPS_PER_MINUTE = 4

        /** Audio rises only after 20 healthy seconds: at most three rises and three falls a minute. */
        const val MAX_AUDIO_PER_MINUTE = 6

        /** At the 120 s maximal hold, an up-step and its reversal at most every two minutes: ten flips in ten. */
        const val MAX_SETTLED_FLIPS = 10
    }
}
