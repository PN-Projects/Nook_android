package nook.baselineprofile

import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import nook.baselineprofile.NookJourney.startAndWalk
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Generates Nook's baseline profile (ADR-111), following the Android guide "Create Baseline Profiles"
 * (developer.android.com/topic/performance/baselineprofiles/create-baselineprofile). Run on a connected phone or
 * emulator (API 28+, or API 33+ without root) with `./gradlew :app:generateBaselineProfile`; the plugin writes the
 * result to app/src/main/generated/baselineProfiles, which ships with every build. Generation never runs as part
 * of an ordinary build. The journey is in [NookJourney].
 */
@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {
    @get:Rule
    val rule = BaselineProfileRule()

    @Test
    fun generate() = rule.collect(
        packageName = NookJourney.targetPackage,
        // Nook's own code and the libraries' hot paths together; the libraries ship their own profiles as well.
        includeInStartupProfile = true,
    ) {
        startAndWalk()
    }
}
