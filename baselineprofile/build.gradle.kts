// ADR-111: generates app/src/main/generated/baselineProfiles/baseline-prof.txt on a connected device:
//   ./gradlew :app:generateBaselineProfile
// and measures cold start with and without it (StartupBenchmark). Instrumentation only; nothing here ships.
plugins {
    alias(libs.plugins.nook.android.baselineprofile)
}
