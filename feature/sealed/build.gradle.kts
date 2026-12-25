plugins {
    alias(libs.plugins.nook.android.feature)
}

dependencies {
    // Core modules only (ARCHITECTURE.md section 3): letters live in the shared collections engine (ADR-089), which
    // the chat ratchet carries; the letter value codec is in core:protocol.
    // core:crypto only for the Keystore wrapper that seals the alarm mirror (ADR-089 item 7).
    implementation(project(":core:crypto"))
    implementation(project(":core:protocol"))
    implementation(project(":core:shared"))
    implementation(project(":core:storage"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.activity.compose)
}
