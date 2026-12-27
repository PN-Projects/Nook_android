package nook.feature.call.ringlight

import nook.core.rtc.webrtc.LocalScene
import nook.feature.call.mode.CallMode
import nook.feature.call.mode.CallModeState

/**
 * What the ring light's rules read (ADR-123, CALL_QUALITY.md section 4.1, FR-QUAL-9), all on this phone.
 * [selfVideo]: connected, this phone's camera on and not covered; [onScreen]: the full call screen shows (not picture
 * in picture, not another screen).
 */
data class RingLightInputs(
    val mode: CallModeState,
    val selfVideo: Boolean,
    val onScreen: Boolean,
    val scene: LocalScene?,
)

/**
 * The ring light's rules (ADR-123). Pure, O(1).
 *
 * - **Off by default.** It lights only after the person turns it on during this call ([lit] needs `on`); every call
 *   starts with it off.
 * - **Never in a Private call** (a Private call still being placed or joined counts too, fail closed), and never in
 *   a Sleep call. A bright screen and a white frame light the room and the person's face for anyone nearby, which is
 *   exactly what a Private call is chosen to avoid, so in a Private call the light goes out at once and the camera is
 *   not even metered.
 * - **Only for the front camera's own picture** on the full call screen: the back camera, a covered call, the camera
 *   off, picture in picture or an unknown facing ([LocalScene] is null) never light it.
 * - **Offered in the dark.** The control shows only while the scene is dim ([DimScene]) or the light is on, so it
 *   never clutters a bright call. Once on, the light's own glow never turns it off: only the person does, or one of
 *   the rules above. So it cannot flicker by lighting the scene it measures.
 */
object RingLightPolicy {
    /** Whether the private-mode rules allow the ring light at all; a Private call armed but not running counts. */
    fun allowedIn(mode: CallModeState): Boolean {
        val privateCall = mode.active == CallMode.Private || (mode as? CallModeState.Armed)?.mode == CallMode.Private
        return !privateCall && mode.active != CallMode.Sleep
    }

    /** Whether the camera is metered at all: only where the light could run (the facing is learnt from the meter). */
    fun meters(inputs: RingLightInputs): Boolean = allowedIn(inputs.mode) && inputs.selfVideo && inputs.onScreen

    /** Whether the light could run now: the metering rules and a camera known to face the person. */
    fun available(inputs: RingLightInputs): Boolean = meters(inputs) && inputs.scene?.front == true

    /** Whether the ring light control shows: available, and the scene dim or the light already on. */
    fun offered(inputs: RingLightInputs, dim: Boolean, on: Boolean): Boolean = available(inputs) && (dim || on)

    /** Whether the screen is brightened and the white frame shown. */
    fun lit(inputs: RingLightInputs, on: Boolean): Boolean = on && available(inputs)
}

/**
 * Whether the scene is dim, from the scene meter's readings, with hysteresis (ADR-123): it becomes dim after
 * [READINGS] readings in a row under [DIM_LUMA] and bright again after [READINGS] in a row over [BRIGHT_LUMA], so a
 * scene near a threshold changes the answer at most once per [READINGS] readings. An unknown reading (null) restarts
 * the count and changes nothing. The luma is the picture after the camera's own auto exposure, which lifts a dim
 * room; the thresholds are unmeasured on real phones.
 *
 * O(1) per reading and O(1) memory. Not thread-safe: the call screen feeds it on the main thread.
 */
class DimScene {
    var dim: Boolean = false
        private set
    private var run = 0

    fun onScene(scene: LocalScene?): Boolean {
        if (scene == null) {
            run = 0
            return dim
        }
        val crossing = if (dim) scene.luma > BRIGHT_LUMA else scene.luma < DIM_LUMA
        run = if (crossing) run + 1 else 0
        if (run >= READINGS) {
            dim = !dim
            run = 0
        }
        return dim
    }

    companion object {
        const val DIM_LUMA = 60
        const val BRIGHT_LUMA = 90
        const val READINGS = 3
    }
}
