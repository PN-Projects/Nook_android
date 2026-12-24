plugins {
    alias(libs.plugins.nook.android.library)
}

dependencies {
    implementation(project(":core:common"))
    implementation(project(":core:crypto"))
    implementation(project(":core:protocol"))
    implementation(project(":core:storage"))
    implementation(project(":core:shared"))
    // ADR-082: an imported sticker's bytes pass the same WebP inspection as a received one.
    implementation(project(":core:stickers"))
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(project(":core:testing"))
}
