plugins {
    alias(libs.plugins.nook.android.feature)
}

dependencies {
    implementation(project(":core:storage"))
    implementation(project(":core:signaling"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.activity.compose)
    // ADR-046: QR encoding for the invite screen and decoding of an imported image. Pure Java, no network.
    implementation(libs.zxing.core)
}
