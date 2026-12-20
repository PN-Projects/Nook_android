plugins {
    alias(libs.plugins.nook.android.library)
    alias(libs.plugins.nook.android.compose)
}

dependencies {
    api(project(":core:assets"))
    implementation(project(":core:common"))
    implementation(libs.androidx.core.ktx)
}
