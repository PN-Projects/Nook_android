plugins {
    alias(libs.plugins.nook.android.feature)
}

dependencies {
    // Core modules only (ARCHITECTURE.md section 3): the restore's progress comes from core:history (ADR-072).
    implementation(project(":core:history"))
    // ADR-103: the restore's scope (RestoreScope) is a wire type the banner shows and the source chooses.
    implementation(project(":core:protocol"))
    // ADR-082: the archive screen's passphrase bounds, error codes and the device-credential check.
    implementation(project(":core:crypto"))
    implementation(project(":core:media"))
    // The checked archive's key is closed when storage locks (security review M3).
    implementation(project(":core:storage"))
    // ADR-104: BuddyEngine is a core:shared sync port; the compiler needs its supertype.
    implementation(project(":core:shared"))
}
