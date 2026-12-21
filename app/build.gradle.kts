plugins {
    alias(libs.plugins.nook.android.application)
    alias(libs.plugins.nook.android.compose)
    alias(libs.plugins.nook.android.hilt)
}

// Build identity comes from gradle.properties only (ARCHITECTURE.md section 11). The discreet-mode label
// (nook.discreetLabel) is wired with the launcher alias in M10.
val identityApplicationId = providers.gradleProperty("nook.applicationId").get()
val identityDisplayName = providers.gradleProperty("nook.displayName").get()

// Release signing (ADR-052). Secrets come only from the environment, e.g. injected by CI from a secret store such as
// AWS Secrets Manager; nothing is read from a file in the repository and nothing is printed. With any variable
// missing the release APK stays unsigned (it cannot be installed), so a build never falls back to a debug key.
val releaseSigning = listOf(
    "NOOK_RELEASE_KEYSTORE",
    "NOOK_RELEASE_KEYSTORE_PASSWORD",
    "NOOK_RELEASE_KEY_ALIAS",
    "NOOK_RELEASE_KEY_PASSWORD",
).associateWith { providers.environmentVariable(it).orNull }

val releaseSigningSet = releaseSigning.values.count { !it.isNullOrBlank() }
// Fail closed on a half-configured environment instead of silently producing an unsigned APK.
check(releaseSigningSet == 0 || releaseSigningSet == releaseSigning.size) {
    "Release signing: set all of ${releaseSigning.keys} or none (ADR-052)."
}

android {
    namespace = "nook.app"

    if (releaseSigningSet == releaseSigning.size) {
        signingConfigs {
            create("release") {
                val keystore = File(releaseSigning.getValue("NOOK_RELEASE_KEYSTORE")!!)
                // The keystore must live outside the repository, so it can never be committed by accident.
                check(keystore.isAbsolute && !keystore.canonicalPath.startsWith(rootDir.canonicalPath)) {
                    "NOOK_RELEASE_KEYSTORE must be an absolute path outside the repository (ADR-052)."
                }
                storeFile = keystore
                storePassword = releaseSigning.getValue("NOOK_RELEASE_KEYSTORE_PASSWORD")
                keyAlias = releaseSigning.getValue("NOOK_RELEASE_KEY_ALIAS")
                keyPassword = releaseSigning.getValue("NOOK_RELEASE_KEY_PASSWORD")
                // APK signature schemes v2+ cover the whole file; v1 (JAR) is only for API < 24, below minSdk.
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    defaultConfig {
        applicationId = identityApplicationId
        versionCode = providers.gradleProperty("nook.versionCode").get().toInt()
        versionName = providers.gradleProperty("nook.versionName").get()
        resValue("string", "app_name", identityDisplayName)
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            resValue("string", "app_name", "$identityDisplayName Debug")
        }
        release {
            // R8 shrinking and obfuscation; release logging is compiled out (NookLogger is a no-op in release).
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Signing (ADR-052): from the environment only; unsigned when the variables are absent.
            signingConfig = signingConfigs.findByName("release")
        }
    }

    buildFeatures {
        buildConfig = true
        resValues = true
    }

    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module", "META-INF/AL2.0", "META-INF/LGPL2.1", "DebugProbesKt.bin")
        // Netty jar indexes and version stamps (ADR-041): duplicated across its jars and unused at runtime.
        resources.excludes += setOf("META-INF/INDEX.LIST", "META-INF/io.netty.versions.properties")
    }

    dependenciesInfo {
        // Do not embed the dependency metadata block (it is only useful to app stores).
        includeInApk = false
        includeInBundle = false
    }
}

dependencies {
    implementation(project(":core:common"))
    implementation(project(":core:designsystem"))
    implementation(project(":core:storage"))
    implementation(project(":core:signaling"))
    implementation(project(":feature:lock"))
    implementation(project(":feature:onboarding"))
    implementation(project(":feature:pairing"))
    implementation(project(":feature:room"))
    implementation(project(":feature:settings"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.hilt.navigation.compose)
    // Not used directly: aligns the navigation version hilt-navigation-compose brings with the verified 2.10.2.
    implementation(libs.androidx.navigation.compose)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(project(":core:testing"))

    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
}
