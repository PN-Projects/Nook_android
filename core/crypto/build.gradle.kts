plugins {
    alias(libs.plugins.nook.android.library)
}

dependencies {
    implementation(project(":core:common"))
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(project(":core:testing"))
}
