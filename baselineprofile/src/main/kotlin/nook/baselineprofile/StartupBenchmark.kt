package nook.baselineprofile

import androidx.benchmark.macro.BaselineProfileMode
import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import nook.baselineprofile.NookJourney.walk
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Measures what the baseline profile buys (ADR-111), the comparison the Android guide recommends: cold start and
 * the journey's frame timing with no ahead-of-time compilation against the shipped profile. Device only:
 * `./gradlew :baselineprofile:connectedBenchmarkReleaseAndroidTest`. Results go to docs/perf with the device named;
 * no number is recorded without a device run.
 */
@RunWith(AndroidJUnit4::class)
class StartupBenchmark {
    @get:Rule
    val rule = MacrobenchmarkRule()

    @Test
    fun startupWithoutProfile() = startup(CompilationMode.None())

    @Test
    fun startupWithProfile() = startup(CompilationMode.Partial(BaselineProfileMode.Require))

    @Test
    fun journeyWithoutProfile() = journey(CompilationMode.None())

    @Test
    fun journeyWithProfile() = journey(CompilationMode.Partial(BaselineProfileMode.Require))

    private fun startup(mode: CompilationMode) = rule.measureRepeated(
        packageName = NookJourney.targetPackage,
        metrics = listOf(StartupTimingMetric()),
        compilationMode = mode,
        startupMode = StartupMode.COLD,
        iterations = ITERATIONS,
        setupBlock = { pressHome() },
    ) {
        startActivityAndWait()
    }

    private fun journey(mode: CompilationMode) = rule.measureRepeated(
        packageName = NookJourney.targetPackage,
        metrics = listOf(FrameTimingMetric()),
        compilationMode = mode,
        startupMode = StartupMode.WARM,
        iterations = ITERATIONS,
        setupBlock = {
            pressHome()
            startActivityAndWait()
        },
    ) {
        walk()
    }

    private companion object {
        const val ITERATIONS = 10
    }
}
