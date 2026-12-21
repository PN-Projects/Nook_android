plugins {
    alias(libs.plugins.nook.android.library)
}

// In-app updates from this project's GitHub Releases (ADR-057). The only module allowed an HTTP client, and only in
// internal/HttpsFetcher.kt (config/forbidden-apis.txt). No new dependency: the platform's HttpsURLConnection is used.
// No Hilt here: the app's dependency graph builds the updater through AppUpdatesFactory.
dependencies {
    api(project(":core:common"))
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(project(":core:testing"))
}
