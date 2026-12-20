package nook.app

import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import nook.core.designsystem.secure.SecureWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * M0 instrumented smoke test: launch, secure window, and the egress harness.
 *
 * Egress (SECURITY_AND_THREAT_MODEL.md section 7): until M2 adds brokers and STUN, the allowed egress set is empty,
 * so the strongest check is that the app's UID moves zero bytes while it starts and idles. From M2 this budget is
 * replaced by a recording-proxy run that fails on any host outside config/egress/allowlist.txt.
 */
@RunWith(AndroidJUnit4::class)
class FoundationSmokeTest {

    @get:Rule
    val activityRule = ActivityScenarioRule(MainActivity::class.java)

    @Test
    fun launchesToResumedThemedScreen() {
        assertEquals(Lifecycle.State.RESUMED, activityRule.scenario.state)
    }

    @Test
    fun launcherWindowIsSecure() {
        activityRule.scenario.onActivity { activity ->
            assertTrue("FLAG_SECURE must be set before content", SecureWindow.isSecure(activity.window))
        }
    }

    @Test
    fun appMakesNoNetworkTrafficAtStartupAndIdle() {
        val uid = Process.myUid()
        val txBefore = TrafficStats.getUidTxBytes(uid)
        val rxBefore = TrafficStats.getUidRxBytes(uid)
        // Some emulator kernels do not account per-UID traffic; skip rather than pass vacuously.
        assumeTrue("per-UID traffic accounting unsupported", txBefore != TrafficStats.UNSUPPORTED.toLong())

        activityRule.scenario.recreate()
        SystemClock.sleep(IDLE_OBSERVATION_MILLIS)

        assertEquals("app sent bytes with an empty egress allowlist", txBefore, TrafficStats.getUidTxBytes(uid))
        assertEquals("app received bytes with an empty egress allowlist", rxBefore, TrafficStats.getUidRxBytes(uid))
    }

    private companion object {
        const val IDLE_OBSERVATION_MILLIS = 5_000L
    }
}
