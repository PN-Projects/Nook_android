plugins {
    alias(libs.plugins.nook.android.feature)
}

dependencies {
    // Core modules only (ARCHITECTURE.md section 3): stickers live in core:stickers, sources come from the vault
    // through core:media (imports are stripped there, FR-MEDIA-1), and pack rows come from core:storage.
    implementation(project(":core:media"))
    implementation(project(":core:protocol"))
    implementation(project(":core:stickers"))
    implementation(project(":core:storage"))
    implementation(libs.androidx.activity.compose)
    implementation(libs.kotlinx.coroutines.android)
}
