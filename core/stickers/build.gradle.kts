plugins {
    alias(libs.plugins.nook.android.library)
    alias(libs.plugins.nook.android.compose)
    alias(libs.plugins.nook.android.hilt)
}

dependencies {
    implementation(project(":core:common"))
    implementation(project(":core:crypto"))
    implementation(project(":core:designsystem"))
    // Fractional position keys for pack and sticker order (PROTOCOL.md section 12.1).
    implementation(project(":core:protocol"))
    implementation(project(":core:storage"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.core.ktx)
    testImplementation(project(":core:testing"))
}
