package nook.baselineprofile

import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.Until

/**
 * The hot paths the baseline profile covers (ADR-111): launch, the lock screen, the conversation (Nook's home),
 * Our space, scrolling the messages and the call screen. Each step looks for what a person would tap and skips
 * itself when it is not there (an unpaired phone, a locked app, no partner online), so the journey never fails on a
 * phone in another state; it simply covers less. Finding elements by their visible text or TalkBack label keeps the
 * app free of test-only tags.
 *
 * Device set-up for full coverage: the measurement build (its own application id, ending in the measurement suffix)
 * paired with a second test phone that is online, the app lock off, and a conversation with enough messages to
 * scroll. Every wait is bounded by [STEP_TIMEOUT_MILLIS].
 *
 * The call step rings the paired partner, so it runs only when asked (`-Pandroid.testInstrumentationRunnerArguments.
 * nook.journey.call=true`) and only against a measurement build: never a person's real partner by surprise, about
 * twenty times per benchmark run (security review of ADR-111).
 */
internal object NookJourney {
    private const val STEP_TIMEOUT_MILLIS = 5_000L
    private const val SCROLLS = 3

    /** The application id under test, from the runner arguments the build passes (one source: gradle.properties). */
    val targetPackage: String
        get() = requireNotNull(InstrumentationRegistry.getArguments().getString("targetAppId")) {
            "targetAppId runner argument missing"
        }

    /** Cold start to the first screen, then the whole journey. */
    fun MacrobenchmarkScope.startAndWalk() {
        pressHome()
        startActivityAndWait()
        walk()
    }

    /**
     * Whether the journey may place a call: asked for with the `nook.journey.call` runner argument, and the target
     * is a measurement build (its id ends with the measurement suffix the build passes). Anything else: no call.
     */
    private val callAllowed: Boolean
        get() {
            val arguments = InstrumentationRegistry.getArguments()
            val suffix = arguments.getString("measurementIdSuffix").orEmpty()
            return arguments.getString("nook.journey.call") == "true" && suffix.startsWith(".") &&
                targetPackage.endsWith(suffix)
        }

    /** The journey from a started app. */
    fun MacrobenchmarkScope.walk() {
        // A locked app shows only the lock screen: its start-up path is covered; nothing else can be reached.
        if (device.hasObject(By.text("Unlock"))) return
        openOurSpaceAndBack()
        scrollMessages()
        if (callAllowed) openCallScreenAndEnd()
    }

    private fun MacrobenchmarkScope.openOurSpaceAndBack() {
        val more = device.wait(Until.findObject(By.desc("More options")), STEP_TIMEOUT_MILLIS) ?: return
        more.click()
        val space = device.wait(Until.findObject(By.text("Our space")), STEP_TIMEOUT_MILLIS) ?: return
        space.click()
        device.waitForIdle()
        device.pressBack()
        device.waitForIdle()
    }

    private fun MacrobenchmarkScope.scrollMessages() {
        val list = device.wait(Until.findObject(By.scrollable(true)), STEP_TIMEOUT_MILLIS) ?: return
        // Margins keep the fling off the system gesture areas.
        list.setGestureMargin(device.displayWidth / GESTURE_MARGIN_DIVISOR)
        // The newest message is at the bottom (reversed list): flinging down moves back in time.
        repeat(SCROLLS) {
            list.fling(Direction.UP)
            device.waitForIdle()
        }
        repeat(SCROLLS) {
            list.fling(Direction.DOWN)
            device.waitForIdle()
        }
    }

    private fun MacrobenchmarkScope.openCallScreenAndEnd() {
        val call = device.wait(Until.findObject(By.desc("Voice call")), STEP_TIMEOUT_MILLIS) ?: return
        if (!call.isEnabled) return
        call.click()
        val end = device.wait(Until.findObject(By.desc("End")), STEP_TIMEOUT_MILLIS) ?: return
        device.waitForIdle()
        end.click()
        device.waitForIdle()
    }

    private const val GESTURE_MARGIN_DIVISOR = 5
}
