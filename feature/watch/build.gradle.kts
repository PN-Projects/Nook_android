plugins {
    alias(libs.plugins.nook.android.feature)
}

dependencies {
    // Core modules only (ARCHITECTURE.md section 3): the pipe is core:rtc's WatchTransport, the timeline core:media's.
    implementation(project(":core:media"))
    implementation(project(":core:protocol"))
    implementation(project(":core:rtc"))
    // Remembered watch positions (ADR-105): the encrypted database's watch_progress table and the Keystore HMAC key.
    implementation(project(":core:storage"))
    implementation(project(":core:crypto"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.process)
    // Watch Together playback (ADR-075). Pinned to the Media3 release CameraX already brings (1.9.0), so one version
    // of media3-common is on the classpath. Only content:// sources are built (WatchPlayer): no network data source.
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.ui)
    // Listen together (ADR-118): the MediaSession behind its foreground-service notification, the same Media3 release.
    // The session's player is Nook's own SimpleBasePlayer, which names no file and routes every control through the
    // shared timeline; no MediaSessionService or MediaLibraryService is declared, so nothing is exported.
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.core.ktx)
}
