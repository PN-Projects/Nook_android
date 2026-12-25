plugins {
    alias(libs.plugins.nook.android.feature)
}

dependencies {
    // Core modules only (ARCHITECTURE.md section 3). The daily question is a typed layer over the shared collections
    // engine (CLAUDE.md rule 12, ADR-095); core:games holds the commit-reveal primitive, seeded orders and the deck
    // schema; core:storage the encrypted records row and the identity keys the pairing seed comes from.
    implementation(project(":core:games"))
    implementation(project(":core:shared"))
    implementation(project(":core:protocol"))
    implementation(project(":core:storage"))
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(project(":core:testing"))
}
