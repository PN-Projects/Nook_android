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
    testImplementation(project(":core:testing"))
}
