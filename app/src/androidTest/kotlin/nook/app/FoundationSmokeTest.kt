package nook.app

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.net.TrafficStats
import android.os.Build
import android.os.Process
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import nook.core.designsystem.secure.ScreenCapture
import nook.core.designsystem.secure.SecureWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * INTERNET, so this check now has teeth. The egress gate in tools/e2e (ADR-054) covers the connected phases and fails
 * on any endpoint other than the configured brokers.
 */
@RunWith(AndroidJUnit4::class)
class FoundationSmokeTest {

    @get:Rule
    val activityRule = ActivityScenarioRule(MainActivity::class.java)

    @Test
    fun launchesToResumedThemedScreen() {
        assertEquals(Lifecycle.State.RESUMED, activityRule.scenario.state)
    }

    /** ADR-059: the secure flag follows the person's choice, and protected content overrides "allowed". */
    @Test
    fun windowFollowsTheScreenshotChoiceAndProtection() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val original = ScreenCapture.allowed.value
        fun secure(): Boolean {
            instrumentation.waitForIdleSync()
            var secure = false
            activityRule.scenario.onActivity { secure = SecureWindow.isSecure(it.window) }
            return secure
        }
        try {
            activityRule.scenario.onActivity { ScreenCapture.setAllowed(context, false) }
            assertTrue("blocked when the person turned screenshots off", secure())
            activityRule.scenario.onActivity { ScreenCapture.setAllowed(context, true) }
            assertFalse("capturable when allowed and nothing is protected", secure())
            var handle: AutoCloseable? = null
            activityRule.scenario.onActivity { handle = ScreenCapture.protect() }
            assertTrue("protected content is never capturable", secure())
            activityRule.scenario.onActivity { handle?.close() }
            assertFalse(secure())
        } finally {
            activityRule.scenario.onActivity { ScreenCapture.setAllowed(context, original) }
        }
    }

    /** With screenshots turned off, a new window is secure from its creation, not after a later update. */
    @Test
    fun windowIsSecureFromCreationWhenScreenshotsAreOff() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val original = ScreenCapture.allowed.value
        try {
            activityRule.scenario.onActivity { ScreenCapture.setAllowed(context, false) }
            activityRule.scenario.recreate()
            activityRule.scenario.onActivity { activity ->
                assertTrue("FLAG_SECURE must be set when screenshots are off", SecureWindow.isSecure(activity.window))
            }
        } finally {
            activityRule.scenario.onActivity { ScreenCapture.setAllowed(context, original) }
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
            Manifest.permission.ACCESS_NETWORK_STATE,
            Manifest.permission.USE_BIOMETRIC,
            @Suppress("DEPRECATION") Manifest.permission.USE_FINGERPRINT,
            // In-app updates (ADR-057); a special-access permission the person grants in system settings.
            Manifest.permission.REQUEST_INSTALL_PACKAGES,
            // Calls (M4, ADR-061): microphone and camera are runtime permissions asked at the first call.
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CAMERA,
            Manifest.permission.MODIFY_AUDIO_SETTINGS,
            Manifest.permission.FOREGROUND_SERVICE,
            Manifest.permission.FOREGROUND_SERVICE_MICROPHONE,
            Manifest.permission.FOREGROUND_SERVICE_CAMERA,
            // Call quality (M4A, ADR-063): Wi-Fi and CPU locks held only during a call.
            Manifest.permission.WAKE_LOCK,
            // Live location, part 1 (ADR-106): while-in-use location asked at the first share, and the typed
            // permission of the visible location service. This list predates several later permissions (it is
            // stale against config/manifest/permission-allowlist.txt); refreshing it needs a device run.
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            "android.permission.FOREGROUND_SERVICE_LOCATION",
            "${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
        )
        assertEquals(expected, info.requestedPermissions.orEmpty().toSet())
        assertEquals(
            PackageManager.PERMISSION_GRANTED,
            context.checkSelfPermission(Manifest.permission.INTERNET),
        )
    }

    @Test
    fun otherAppsCannotCaptureNookPlayback() {
        // TEST_REPORT F4: the platform default lets screen recorders and capture apps record playback.
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        // The manifest flag is checked by the hardening task and the E2E run (dumpsys); AudioManager reports only the
        // runtime policy, which NookApplication sets to the same value.
        val audio = InstrumentationRegistry.getInstrumentation().targetContext.getSystemService(
            AudioManager::class.java
        )
        assertEquals(
            "only system components may capture playback",
            AudioAttributes.ALLOW_CAPTURE_BY_SYSTEM,
            audio.allowedCapturePolicy,
        )
    }

    private companion object {
        const val IDLE_OBSERVATION_MILLIS = 5_000L
    }
}
