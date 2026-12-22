plugins {
    alias(libs.plugins.nook.android.library)
}

dependencies {
    implementation(project(":core:common"))
    implementation(project(":core:crypto"))
    implementation(project(":core:protocol"))
    implementation(project(":core:signaling"))
    implementation(libs.kotlinx.coroutines.core)
    // Native WebRTC (ADR-002, ADR-011): the only code that talks to the network for calls and data channels.
    implementation(libs.stream.webrtc.android)
    testImplementation(project(":core:testing"))
}
