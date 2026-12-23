plugins {
    alias(libs.plugins.nook.android.feature)
}

dependencies {
    // Core modules only (ARCHITECTURE.md section 3): the vault reads attachments through core:media.
    implementation(project(":core:media"))
    implementation(project(":core:storage"))
    // androidx.biometric (already allow-listed, ADR-037): re-authentication before export (FR-MEDIA-17) and before
    // opening an item once the lock is no longer fresh (UX_SPEC.md 3.7). No network access.
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.fragment)
    implementation(libs.androidx.activity.compose)
    implementation(libs.kotlinx.coroutines.android)
}
