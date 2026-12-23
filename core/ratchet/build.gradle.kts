plugins {
    alias(libs.plugins.nook.android.library)
}

android {
    // R8 rules for libsignal's JNI, which finds classes, members and store callbacks by name (see the file).
    defaultConfig.consumerProguardFiles("consumer-rules.pro")
}

dependencies {
    implementation(project(":core:common"))
    implementation(project(":core:crypto"))
    api(project(":core:protocol"))
    implementation(libs.kotlinx.coroutines.core)
    // ADR-020/ADR-064: the Signal protocol library (Double Ratchet with PQXDH). The Android artifact carries the
    // native library for phones; JVM unit tests load the desktop one from libsignal-client.
    implementation(libs.libsignal.android)
    testImplementation(project(":core:testing"))
    testImplementation(libs.libsignal.client)
}
