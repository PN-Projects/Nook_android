plugins {
    alias(libs.plugins.nook.android.library)
}

dependencies {
    implementation(project(":core:common"))
    implementation(project(":core:crypto"))
    implementation(project(":core:protocol"))
    implementation(project(":core:signaling"))
    implementation(libs.kotlinx.coroutines.core)
    // Native WebRTC (ADR-002, ADR-011): the only code that talks to the network for calls and data channels.
    implementation(libs.stream.webrtc.android)
    testImplementation(project(":core:testing"))
}

// ADR-123: the offline objective-metric harness (CALL_QUALITY.md section 7) on its built-in fixtures, and on recordings
// with -Pnook.qualityRecordings=<folder>. It reuses the debug unit-test classes, runs only the report, and writes
// docs/perf/call-quality-metrics.md and docs/perf/call-quality/*.tsv. Nothing of it ships.
tasks.register<Test>("callQualityMetrics") {
    group = "verification"
    description = "Computes PSNR, SSIM, segmental SNR, E-model MOS and chaos-matrix adaptation into docs/perf."
    val unitTests = tasks.named<Test>("testDebugUnitTest").get()
    testClassesDirs = unitTests.testClassesDirs
    classpath = unitTests.classpath
    filter { includeTestsMatching("nook.core.rtc.quality.lab.CallQualityReport") }
    systemProperty("nook.qualityReport", rootProject.file("docs/perf").absolutePath)
    providers.gradleProperty("nook.qualityRecordings").orNull?.let { systemProperty("nook.qualityRecordings", it) }
    maxHeapSize = "2g"
    // The report is the output: always run, never cached.
    outputs.upToDateWhen { false }
}
