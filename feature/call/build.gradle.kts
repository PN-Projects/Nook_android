plugins {
    alias(libs.plugins.nook.android.feature)
}

dependencies {
    implementation(project(":core:crypto"))
    implementation(project(":core:protocol"))
    implementation(project(":core:rtc"))
    implementation(project(":core:signaling"))
    implementation(project(":core:storage"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.process)
}
