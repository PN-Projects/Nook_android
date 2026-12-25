plugins {
    alias(libs.plugins.nook.android.feature)
}

dependencies {
    // Core modules only (ARCHITECTURE.md section 3). Countdowns are a typed layer over the shared collections engine
    // (CLAUDE.md rule 12, ADR-088): core:shared carries and merges them, core:protocol names the collection and items.
    implementation(project(":core:shared"))
    implementation(project(":core:protocol"))
    implementation(libs.kotlinx.coroutines.core)
    // BackHandler: Back closes the editor before it leaves the screen.
    implementation(libs.androidx.activity.compose)
    testImplementation(project(":core:testing"))
}
