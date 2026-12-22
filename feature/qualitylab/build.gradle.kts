plugins {
    alias(libs.plugins.nook.android.feature)
}

dependencies {
    // Only core:rtc's QualityControls: the Quality Lab reads the call through it and imports no other feature.
    implementation(project(":core:rtc"))
    implementation(libs.kotlinx.coroutines.android)
}
