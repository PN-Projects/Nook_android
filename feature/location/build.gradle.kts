plugins {
    alias(libs.plugins.nook.android.feature)
}

dependencies {
    // Core modules only (ARCHITECTURE.md section 3): positions from core:location (platform location manager only),
    // the wire from core:protocol, the session's location channel from core:rtc (ADR-106), and the own share's state,
    // switches and chat lines in core:storage's encrypted database. No map tiles and no network client.
    // core:crypto for the Keystore wrapper that seals the stop ledger and HKDF for the grid (ADR-106 amendment).
    implementation(project(":core:crypto"))
    implementation(project(":core:location"))
    implementation(project(":core:protocol"))
    implementation(project(":core:rtc"))
    implementation(project(":core:storage"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.activity.compose)
    // NotificationCompat, ServiceCompat and ContextCompat for the foreground service and its notification.
    implementation(libs.androidx.core.ktx)
}
