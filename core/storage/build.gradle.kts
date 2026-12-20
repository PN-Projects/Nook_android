plugins {
    alias(libs.plugins.nook.android.library)
    alias(libs.plugins.ksp)
    alias(libs.plugins.room)
}

room {
    // Exported schemas are the input to migration tests (DATA_MODEL.md section 4); they are reviewed in every change.
    schemaDirectory("$projectDir/schemas")
}

dependencies {
    api(project(":core:common"))
    api(project(":core:crypto"))
    implementation(libs.kotlinx.coroutines.core)
    // api: UnlockedStorage exposes NookDatabase (a RoomDatabase) to features.
    api(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    // SQLCipher community edition: encrypted SQLite engine (SECURITY_AND_THREAT_MODEL.md section 4.5).
    implementation(libs.sqlcipher.android)
    implementation(libs.androidx.sqlite.ktx)

    testImplementation(project(":core:testing"))
    androidTestImplementation(libs.androidx.room.testing)
    androidTestImplementation(libs.kotlinx.coroutines.test)
}
