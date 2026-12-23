plugins {
    alias(libs.plugins.nook.android.feature)
}

dependencies {
    implementation(project(":core:crypto"))
    implementation(project(":core:protocol"))
    // ADR-067: the mailbox state's stored size bound, for the mailbox key tier's file.
    implementation(project(":core:ratchet"))
    implementation(project(":core:rtc"))
    implementation(project(":core:signaling"))
    implementation(project(":core:storage"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.process)
}
