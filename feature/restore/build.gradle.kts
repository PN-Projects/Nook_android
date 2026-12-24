plugins {
    alias(libs.plugins.nook.android.feature)
}

dependencies {
    // Core modules only (ARCHITECTURE.md section 3): the restore's progress comes from core:history (ADR-072).
    implementation(project(":core:history"))
}
