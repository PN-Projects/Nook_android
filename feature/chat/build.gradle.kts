plugins {
    alias(libs.plugins.nook.android.feature)
}

dependencies {
    // Core modules only (ARCHITECTURE.md section 3): the chat pipe comes from core:rtc's ChatTransport.
    implementation(project(":core:crypto"))
    implementation(project(":core:history"))
    implementation(project(":core:media"))
    implementation(project(":core:protocol"))
    implementation(project(":core:ratchet"))
    implementation(project(":core:rtc"))
    implementation(project(":core:shared"))
    implementation(project(":core:signaling"))
    implementation(project(":core:stickers"))
    implementation(project(":core:storage"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.activity.compose)

    // The desktop build of the same libsignal release, so the engine's tests run the real ratchet on the JVM.
    testImplementation(libs.libsignal.client)
}
