plugins {
    alias(libs.plugins.nook.android.feature)
}

dependencies {
    // Core modules only (ARCHITECTURE.md section 3): letters live in the shared collections engine (ADR-089), which
    // the chat ratchet carries; the letter value codec is in core:protocol.
    implementation(project(":core:protocol"))
    implementation(project(":core:shared"))
    implementation(project(":core:storage"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.activity.compose)
}
