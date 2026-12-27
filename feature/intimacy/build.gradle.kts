plugins {
    alias(libs.plugins.nook.android.feature)
}

dependencies {
    // Core modules only (ARCHITECTURE.md section 3). Intimacy Mode keeps its own key tier and store (ADR-109):
    // core:crypto wraps the Intimacy key and seals its values; mutual state is a typed layer over the shared
    // collections engine (CLAUDE.md rule 12); core:games holds the deck schema and seeded orders; core:storage only
    // tells whether content may be shown; core:media holds the fresh-credential prompt used by the vault too.
    implementation(project(":core:crypto"))
    implementation(project(":core:shared"))
    implementation(project(":core:protocol"))
    implementation(project(":core:storage"))
    implementation(project(":core:games"))
    implementation(project(":core:media"))
    implementation(libs.kotlinx.coroutines.android)
    // BackHandler for the section's own page stack.
    implementation(libs.androidx.activity.compose)
    testImplementation(project(":core:testing"))
}
