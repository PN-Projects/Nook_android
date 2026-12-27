plugins {
    alias(libs.plugins.nook.android.feature)
}

dependencies {
    implementation(project(":core:crypto"))
    implementation(project(":core:protocol"))
    // ADR-067: the mailbox state's stored size bound, for the mailbox key tier's file.
    implementation(project(":core:ratchet"))
    implementation(project(":core:rtc"))
    implementation(project(":core:signaling"))
    implementation(project(":core:storage"))
    // ADR-119: the person's own stickers float over the call (never sensitive or locked-pack ones).
    implementation(project(":core:stickers"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.process)
    // ADR-116: codes by hand. QR encoding and decoding with ZXing core, as pairing (ADR-046); Nook's own scanner on
    // CameraX, as the in-app camera (ADR-068), so the system camera app is never launched. Pure Java and on-device.
    implementation(libs.zxing.core)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
}
