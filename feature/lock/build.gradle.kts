plugins {
    alias(libs.plugins.nook.android.feature)
}

dependencies {
    implementation(project(":core:storage"))
    // androidx.biometric: BiometricPrompt with the device-credential fallback on every supported API level
    // (system prompt on API 28+, fingerprint dialog plus keyguard confirmation below). No network access.
    implementation(libs.androidx.biometric)
    api(libs.androidx.fragment)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.kotlinx.coroutines.android)
}
