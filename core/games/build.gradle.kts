plugins {
    alias(libs.plugins.nook.android.library)
}

dependencies {
    implementation(project(":core:common"))
    implementation(project(":core:shared"))
    // SHA-256 and the frozen domain labels for the commit-reveal primitive and seeded orders (ADR-095).
    implementation(project(":core:crypto"))
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(project(":core:testing"))
}
