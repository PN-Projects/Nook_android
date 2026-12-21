package nook.app

import android.Manifest
import android.content.pm.PackageManager
import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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
 * Egress (SECURITY_AND_THREAT_MODEL.md section 7): the app's UID must move zero bytes while it starts and idles,
 * because nothing connects before the person starts a pairing (M3) or a session (M4). Since ADR-048 the app holds
 * INTERNET, so this check now has teeth. The recording-proxy run that fails on any host outside
 * config/egress/allowlist.txt is still open (TEST_REPORT.md).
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

        assertEquals(
            "app sent bytes while idle, before any pairing or session",
            txBefore,
            TrafficStats.getUidTxBytes(uid)
        )
        assertEquals(
            "app received bytes while idle, before any pairing or session",
            rxBefore,
            TrafficStats.getUidRxBytes(uid)
        )
    }

    @Test
    fun requestsExactlyTheAllowListedPermissionsAndHoldsInternet() {
        // Regression (ADR-048): the M3 build shipped without INTERNET, so every socket failed with EACCES and two
        // phones could never pair; JVM tests cannot see this. The set must match config/manifest exactly.
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        val expected = setOf(
            Manifest.permission.INTERNET,
            Manifest.permission.USE_BIOMETRIC,
            @Suppress("DEPRECATION") Manifest.permission.USE_FINGERPRINT,
            "${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
        )
        assertEquals(expected, info.requestedPermissions.orEmpty().toSet())
        assertEquals(
            PackageManager.PERMISSION_GRANTED,
            context.checkSelfPermission(Manifest.permission.INTERNET),
        )
    }

    private companion object {
        const val IDLE_OBSERVATION_MILLIS = 5_000L
    }
}
