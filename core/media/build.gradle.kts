plugins {
    alias(libs.plugins.nook.android.library)
    alias(libs.plugins.nook.android.compose)
    alias(libs.plugins.nook.android.hilt)
}

dependencies {
    implementation(project(":core:common"))
    implementation(project(":core:designsystem"))
    implementation(project(":core:protocol"))
    implementation(project(":core:storage"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.lifecycle.runtime.compose)
    // In-app capture only (FR-MEDIA-1, ADR-068): the system camera app is never launched.
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.video)
    implementation(libs.androidx.camera.view)
    // The same version CameraX resolves (allow-listed with it, ADR-068): reads the Exif rotation of imported JPEGs.
    implementation(libs.androidx.exifinterface)
    implementation(libs.androidx.core.ktx)
    // Re-authentication before private media opens (UX_SPEC.md 3.7), shared by the chat and the vault.
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.fragment)
    testImplementation(project(":core:testing"))
}
