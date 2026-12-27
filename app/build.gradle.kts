plugins {
    alias(libs.plugins.nook.android.application)
    alias(libs.plugins.nook.android.compose)
    alias(libs.plugins.nook.android.hilt)
    // ADR-111: merges the baseline profile the :baselineprofile generator writes; adds no library to the APK.
    alias(libs.plugins.androidx.baselineprofile)
}

// Build identity comes from gradle.properties only (ARCHITECTURE.md section 11). The discreet launcher label
// (nook.discreetLabel) names the optional neutral launcher alias (ADR-112).
val identityApplicationId = providers.gradleProperty("nook.applicationId").get()
val identityDisplayName = providers.gradleProperty("nook.displayName").get()
val identityDiscreetLabel = providers.gradleProperty("nook.discreetLabel").get().also { label ->
    // Plain words only: it becomes a string resource, and it must not imitate another app (ADR-098 item 8, ADR-112).
    check(Regex("[A-Za-z][A-Za-z ]{0,23}").matches(label)) { "nook.discreetLabel must be 1 to 24 letters or spaces" }
}

// The official release signer's certificate SHA-256 (public, ADR-058), so Settings > About can say whether the running
// copy carries it (ADR-112, threat model section 5). Empty when the pin file holds no value: About then says so.
val pinnedSignerSha256: String = rootProject.file("config/release/signing-cert-sha256.txt").readLines()
    .map { it.trim() }.filterNot { it.isEmpty() || it.startsWith("#") }.singleOrNull()
    ?.takeIf { Regex("[0-9a-f]{64}").matches(it) }.orEmpty()

// ABI split APKs (ADR-112): the release pipeline passes -PnookAbiSplits=true and publishes one APK per ABI next to the
// universal APK, all signed by the same key. AGP splits apply to every variant and rename the outputs
// (app-universal-release.apk, app-arm64-v8a-release.apk, ...), so local, debug and E2E builds leave them off and keep
// the single app-<type>.apk they expect.
val abiSplits = providers.gradleProperty("nookAbiSplits").orNull == "true"
// Only the ABIs real phones (and x86_64 emulators) use: the WebRTC native library is the largest part of the APK, and
// a 32-bit x86 copy would only add size. Written out as literals below (lint's ChromeOS ABI check reads only literals);
// the release pipeline checks the same three.

// Versioning (ADR-056). Inputs: version.properties (the major line, required) and -PnookVersionName=X.Y.Z, which CI
// computes from the release tags. Nothing is hard-coded: CI's version guard fails a build file that writes a literal
// version. The version code is 10000 * major + 100 * minor + patch, with minor and patch 0..99.
val majorLine: Int = rootProject.file("version.properties").let { file ->
    check(file.exists()) { "version.properties is missing (required by the versioning policy, ADR-056)" }
    file.readLines().map { it.trim() }.filterNot { it.isEmpty() || it.startsWith("#") }
        .singleOrNull { it.startsWith("major") }?.substringAfter("=")?.trim()?.toIntOrNull()?.takeIf { it >= 0 }
        ?: error("version.properties: exactly one 'major=<integer >= 0>' is required")
}
val nookVersionName: String = providers.gradleProperty("nookVersionName").orNull?.trim() ?: "$majorLine.0.0-local"
val nookVersionCode: Int = run {
    val match = Regex("""(\d+)\.(\d+)\.(\d+)(-[0-9A-Za-z.]+)?""").matchEntire(nookVersionName)
        ?: error("nookVersionName must be MAJOR.MINOR.PATCH[-suffix], got '$nookVersionName'")
    val (major, minor, patch) = match.destructured.toList().take(3).map { it.toInt() }
    check(major == majorLine) { "Version $nookVersionName is not in major line $majorLine (version.properties)" }
    check(minor in 0..99 && patch in 0..99) { "minor and patch must be 0..99, got $nookVersionName" }
    // Android needs a positive code; local builds of line 0 (0.0.0-local) get 1, below every release.
    maxOf(1, major * 10_000 + minor * 100 + patch)
}

// In-app updates (ADR-057) are on only in official builds: CI's release pipeline passes -PnookOfficialBuild=true
// together with a released version. Debug, local and forked builds never make an update request.
val officialBuild = providers.gradleProperty("nookOfficialBuild").orNull == "true"
check(!officialBuild || providers.gradleProperty("nookVersionName").isPresent) {
    "nookOfficialBuild requires nookVersionName (ADR-056)"
}
val releasesRepo = providers.gradleProperty("nook.releasesRepo").get()
val releaseArtifact = providers.gradleProperty("nook.releaseArtifact").get()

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
// CI's release job and `build-release.ps1 -Official` sign official builds here with the release key (ADR-058); the
// key is then present while Gradle runs, a trade-off recorded in ADR-058. An unsigned APK cannot be installed.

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
        versionCode = nookVersionCode
        versionName = nookVersionName
        resValue("string", "app_name", identityDisplayName)
        // Public repository and asset prefix of the release channel (not secrets; ADR-057).
        buildConfigField("String", "RELEASES_REPO", "\"$releasesRepo\"")
        buildConfigField("String", "RELEASE_ARTIFACT", "\"$releaseArtifact\"")
        // AGP refuses ndk.abiFilters together with ABI splits; with splits on, the packaging excludes below keep the
        // same set of ABIs in every APK, the universal one included.
        if (!abiSplits) {
            ndk {
                abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
            }
        }
        resValue("string", "discreet_launcher_label", identityDiscreetLabel)
        buildConfigField("String", "SIGNING_CERT_SHA256", "\"$pinnedSignerSha256\"")
    }

    if (abiSplits) {
        splits {
            abi {
                isEnable = true
                reset()
                include("arm64-v8a", "armeabi-v7a", "x86_64")
                isUniversalApk = true
            }
        }
        // The universal APK would otherwise carry every ABI the prebuilt libraries ship. The release pipeline also
        // checks that each APK holds only shipped ABIs.
        packaging.jniLibs.excludes += listOf("armeabi", "x86", "mips", "mips64", "riscv64").map { "lib/$it/**" }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            resValue("string", "app_name", "$identityDisplayName Debug")
            buildConfigField("boolean", "UPDATES_ENABLED", "false")
        }
        release {
            // R8 shrinking and obfuscation; release logging is compiled out (NookLogger is a no-op in release).
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Signing (ADR-052): from the environment only; unsigned when the variables are absent.
            signingConfig = signingConfigs.findByName("release")
            buildConfigField("boolean", "UPDATES_ENABLED", officialBuild.toString())
        }
    }

    buildFeatures {
        buildConfig = true
        resValues = true
    }

    // Only for stripping prebuilt native libraries; Nook compiles no native code of its own.
    ndkVersion = libs.versions.ndk.get()

    compileOptions {
        // libsignal-android (ADR-064) is built against newer Java library APIs; desugaring backports them at build
        // time (Google's desugar_jdk_libs, Apache-2.0). No runtime downloads, no network.
        isCoreLibraryDesugaringEnabled = true
    }

    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module", "META-INF/AL2.0", "META-INF/LGPL2.1", "DebugProbesKt.bin")
        // Netty jar indexes and version stamps (ADR-041): duplicated across its jars and unused at runtime.
        resources.excludes += setOf("META-INF/INDEX.LIST", "META-INF/io.netty.versions.properties")
        // libsignal (ADR-064): its desktop natives (Windows, macOS, Linux) are for JVM tests only, and its testing
        // library exposes test-only hooks; neither ships. The Android library itself stays, stripped by AGP.
        resources.excludes += setOf("libsignal_jni*.dylib", "signal_jni*.dll", "libsignal_jni*.so")
        jniLibs.excludes += setOf("**/libsignal_jni_testing.so")
    }

    dependenciesInfo {
        // Do not embed the dependency metadata block (it is only useful to app stores).
        includeInApk = false
        includeInBundle = false
    }
}

// ADR-111: baseline profiles. The generator (:baselineprofile) runs on a device only when asked
// (`:app:generateBaselineProfile`), never as part of an ordinary build, and writes into src/main so the profile ships
// with every variant. A hand-written starter profile (src/main/baseline-prof.txt) covers Nook's own code until then.
baselineProfile {
    mergeIntoMain = true
    automaticGenerationDuringBuild = false
}

androidComponents {
    // ADR-111: the plugin's nonMinifiedRelease and benchmarkRelease build types are local measurement builds, never
    // shipped or published. They are signed with the debug key so they install on a test device without the release
    // key ever being present; the release build type keeps its environment-only signing (ADR-052).
    // They also compile the release source set (the no-op logger, crash policy and frame watch), as release does.
    val measurementTypes = setOf("nonMinifiedRelease", "benchmarkRelease")
    val measurementSuffix = providers.gradleProperty("nook.measurementIdSuffix").get()
    check(measurementSuffix.startsWith(".") && measurementSuffix.length > 1) {
        "nook.measurementIdSuffix must be a non-empty application id suffix starting with '.'"
    }
    finalizeDsl { extension ->
        extension.buildTypes.matching { it.name in measurementTypes }
            .configureEach { signingConfig = extension.signingConfigs.getByName("debug") }
        extension.sourceSets.matching { it.name in measurementTypes }
            .configureEach { kotlin.srcDir("src/release/kotlin") }
    }
    // Security (security review of ADR-111): set on the variant, after every plugin's DSL changes, so the copy of
    // release the baselineprofile plugin makes cannot carry the production identity or the updater. A measurement
    // build is a separate install (its own application id, its own empty data) with the updater compiled off, and the
    // build fails if it would ever be signed with the release key.
    onVariants { variant ->
        val type = variant.buildType
        if (type == null || type !in measurementTypes) return@onVariants
        variant.applicationId.set(identityApplicationId + measurementSuffix)
        variant.buildConfigFields?.put(
            "UPDATES_ENABLED",
            com.android.build.api.variant.BuildConfigField("boolean", "false", "Measurement build: never updates"),
        )
        val signing = android.buildTypes.getByName(type).signingConfig?.name
        check(signing == "debug") {
            "Measurement build type $type must be signed with the debug key only (ADR-111), found ${signing ?: "none"}"
        }
    }
}

dependencies {
    coreLibraryDesugaring(libs.desugar.jdk.libs)
    baselineProfile(project(":baselineprofile"))
    // ADR-111: JankStats in debug builds only; frame counts reach logcat, never content. Not in the release APK.
    debugImplementation(libs.androidx.metrics.performance)
    implementation(project(":core:common"))
    implementation(project(":core:designsystem"))
    implementation(project(":core:history"))
    // ADR-103: the restore scope the helping phone chooses is a wire type (RestoreScope).
    implementation(project(":core:protocol"))
    implementation(project(":core:media"))
    implementation(project(":core:storage"))
    implementation(project(":core:signaling"))
    implementation(project(":core:rtc"))
    implementation(project(":core:shared"))
    implementation(project(":core:stickers"))
    implementation(project(":core:update"))
    implementation(project(":feature:call"))
    implementation(project(":feature:chat"))
    implementation(project(":feature:intimacy"))
    implementation(project(":feature:location"))
    implementation(project(":feature:lock"))
    implementation(project(":feature:onboarding"))
    implementation(project(":feature:pairing"))
    implementation(project(":feature:planner"))
    implementation(project(":feature:play"))
    implementation(project(":feature:qualitylab"))
    implementation(project(":feature:room"))
    implementation(project(":feature:sealed"))
    implementation(project(":feature:settings"))
    implementation(project(":feature:stickers"))
    implementation(project(":feature:together"))
    implementation(project(":feature:vault"))
    implementation(project(":feature:restore"))
    implementation(project(":feature:watch"))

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

// A release build without the pinned NDK cannot strip the prebuilt native libraries (WebRTC, libsignal, SQLCipher):
// AGP only warns and packages them with full symbol tables, which made the v0.4.0 APK about 430 MB. Symbols also
// make reverse engineering easier, so a release build without the NDK fails here instead of shipping that APK.
val requireNdkForRelease = tasks.register("requireNdkForRelease") {
    val wanted = libs.versions.ndk.get()
    // A plain File (not AGP's NDK provider, which throws when the NDK is absent and cannot be configuration-cached).
    val marker = androidComponents.sdkComponents.sdkDirectory.get().asFile.resolve("ndk/$wanted/source.properties")
    doLast {
        check(marker.isFile) {
            "NDK $wanted is not installed: install it with sdkmanager \"ndk;$wanted\" (needed to strip native libraries)"
        }
    }
}
tasks.matching { it.name == "stripReleaseDebugSymbols" }.configureEach { dependsOn(requireNdkForRelease) }
