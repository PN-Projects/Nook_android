plugins {
    alias(libs.plugins.nook.android.feature)
}

dependencies {
    // Core modules only (ARCHITECTURE.md section 3): signals ride the chat ratchet through core:shared's
    // TogetherSyncPort, which feature:chat links (ADR-087); state is kept in core:storage's encrypted database.
    implementation(project(":core:protocol"))
    implementation(project(":core:shared"))
    implementation(project(":core:storage"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.lifecycle.process)
    // Two Skies (ADR-092): ContextCompat registers the non-exported time-zone receiver.
    implementation(libs.androidx.core.ktx)
}
