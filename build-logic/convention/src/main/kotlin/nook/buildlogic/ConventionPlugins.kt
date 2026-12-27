package nook.buildlogic

import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import com.android.build.api.dsl.LibraryExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.dependencies

/** Pure Kotlin modules (core:common, core:protocol): fastest tests, no Android types allowed. */
class JvmLibraryConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit = with(target) {
        pluginManager.apply("org.jetbrains.kotlin.jvm")
        extensions.configure<JavaPluginExtension> {
            sourceCompatibility = org.gradle.api.JavaVersion.VERSION_17
            targetCompatibility = org.gradle.api.JavaVersion.VERSION_17
        }
        configureKotlinCompilerStrictness()
        configureDetekt()
        addUnitTestDependencies()
        configureJvmCoverage()
        registerModuleVerify("test")
    }
}

/** Android library modules (most core modules and every feature). */
class AndroidLibraryConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit = with(target) {
        pluginManager.apply("com.android.library")
        extensions.configure<LibraryExtension> {
            namespace = nookNamespace()
            configureAndroidCommon(this)
            configureAndroidCoverage(this)
            defaultConfig.testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
            // Netty jar indexes and version stamps (ADR-041), as in :app: duplicated across its jars and unused at
            // runtime. This only shapes library test APKs; nothing in them ships.
            packaging.resources.excludes += setOf("META-INF/INDEX.LIST", "META-INF/io.netty.versions.properties")
        }
        configureDetekt()
        addUnitTestDependencies()
        dependencies {
            add("androidTestImplementation", libs.lib("androidx-test-runner"))
            add("androidTestImplementation", libs.lib("androidx-test-ext-junit"))
        }
        registerModuleVerify("testDebugUnitTest", "lintDebug")
    }
}

/** Adds Jetpack Compose to an Android module (library or application). */
class AndroidComposeConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit = with(target) {
        pluginManager.apply("org.jetbrains.kotlin.plugin.compose")
        configureComposeStability()
        pluginManager.withPlugin("com.android.library") {
            extensions.configure<LibraryExtension> { buildFeatures.compose = true }
        }
        pluginManager.withPlugin("com.android.application") {
            extensions.configure<ApplicationExtension> { buildFeatures.compose = true }
        }
        dependencies {
            val bom = platform(libs.lib("androidx-compose-bom"))
            add("implementation", bom)
            add("androidTestImplementation", bom)
            add("implementation", libs.lib("androidx-compose-ui"))
            add("implementation", libs.lib("androidx-compose-ui-graphics"))
            add("implementation", libs.lib("androidx-compose-foundation"))
            add("implementation", libs.lib("androidx-compose-material3"))
            add("implementation", libs.lib("androidx-compose-ui-tooling-preview"))
            add("debugImplementation", libs.lib("androidx-compose-ui-tooling"))
            add("debugImplementation", libs.lib("androidx-compose-ui-test-manifest"))
            add("androidTestImplementation", libs.lib("androidx-compose-ui-test-junit4"))
        }
    }
}

/** Hilt dependency injection with KSP. */
class AndroidHiltConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit = with(target) {
        pluginManager.apply("com.google.devtools.ksp")
        pluginManager.apply("com.google.dagger.hilt.android")
        dependencies {
            add("implementation", libs.lib("hilt-android"))
            add("ksp", libs.lib("hilt-compiler"))
        }
    }
}

/**
 * Feature modules: presentation, domain and data layers for one area. Features depend on core modules only and
 * never on another feature (ARCHITECTURE.md section 3); the root build enforces that rule.
 */
class AndroidFeatureConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit = with(target) {
        pluginManager.apply("nook.android.library")
        pluginManager.apply("nook.android.compose")
        pluginManager.apply("nook.android.hilt")
        dependencies {
            add("implementation", project(":core:common"))
            add("implementation", project(":core:designsystem"))
            add("implementation", libs.lib("androidx-lifecycle-runtime-compose"))
            add("implementation", libs.lib("androidx-lifecycle-viewmodel-compose"))
            add("implementation", libs.lib("androidx-hilt-navigation-compose"))
            add("implementation", libs.lib("androidx-navigation-compose"))
            add("testImplementation", project(":core:testing"))
        }
    }
}

/** The single application module: build identity, manifest, dependency graph assembly. */
class AndroidApplicationConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit = with(target) {
        pluginManager.apply("com.android.application")
        extensions.configure<ApplicationExtension> {
            configureAndroidCommon(this)
            configureAndroidCoverage(this)
            defaultConfig.targetSdk = NookSdk.TARGET
            defaultConfig.testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        }
        configureDetekt()
        addUnitTestDependencies()
        dependencies {
            add("androidTestImplementation", libs.lib("androidx-test-runner"))
            add("androidTestImplementation", libs.lib("androidx-test-ext-junit"))
        }
        registerHardeningChecks()
        registerReleaseSbom()
        requireReleaseHardening()
        registerModuleVerify(
            "testDebugUnitTest",
            "lintDebug",
            "checkReleaseManifestHardening",
            "checkDebugManifestHardening",
            "checkForbiddenDependencies",
            "releaseSbom",
        )
    }

    /**
     * Release hardening (ADR-112, threat model section 10 item 1): the release build type must shrink and obfuscate
     * code (R8), shrink resources and not be debuggable. Checked once the build script's DSL is final, so a later edit
     * that turns one off fails configuration instead of shipping quietly. Debuggable is also checked on the merged
     * manifest by checkReleaseManifestHardening.
     */
    private fun Project.requireReleaseHardening() {
        extensions.getByType(ApplicationAndroidComponentsExtension::class.java).finalizeDsl { android ->
            val release = android.buildTypes.getByName("release")
            val gaps = buildList {
                if (!release.isMinifyEnabled) add("isMinifyEnabled (R8) must be true")
                if (!release.isShrinkResources) add("isShrinkResources must be true")
                if (release.isDebuggable) add("isDebuggable must be false")
            }
            check(gaps.isEmpty()) { "Release build type is not hardened (ADR-112): ${gaps.joinToString("; ")}" }
        }
    }

    /**
     * `releaseSbom` (ADR-112): CycloneDX JSON of the release runtime classpath at build/outputs/sbom/sbom.cdx.json.
     * Part of the module gate, so every pull request builds it; the release pipeline attaches it to the release.
     */
    private fun Project.registerReleaseSbom() {
        val android = extensions.getByType(ApplicationExtension::class.java)
        tasks.register("releaseSbom", CycloneDxSbomTask::class.java) {
            group = "verification"
            description = "Writes the CycloneDX SBOM of the release runtime classpath."
            val runtime = configurations.named("releaseRuntimeClasspath")
            // D8 compiles the desugaring library into the APK although it is not on the runtime classpath.
            val desugaring = configurations.matching { it.name == "coreLibraryDesugaring" }
            graph.set(
                runtime.flatMap { configuration ->
                    configuration.incoming.resolutionResult.rootComponent.map { root -> sbomGraph(root) }
                }.map { lines ->
                    val declared = desugaring.flatMap { bucket ->
                        bucket.dependencies.filter { it.group != null && it.version != null }
                            .map { "${it.group}:${it.name}:${it.version}" }
                    }
                    (lines + declared.flatMap { listOf("C $it", "D ${CycloneDxSbomTask.ROOT_REF} $it") })
                        .distinct().sorted()
                },
            )
            verificationMetadata.set(rootProject.layout.projectDirectory.file("gradle/verification-metadata.xml"))
            applicationName.set(providers.gradleProperty("nook.displayName"))
            applicationVersion.set(provider { android.defaultConfig.versionName ?: "unknown" })
            output.set(layout.buildDirectory.file("outputs/sbom/sbom.cdx.json"))
        }
    }

    private fun Project.registerHardeningChecks() {
        val components = extensions.getByType(ApplicationAndroidComponentsExtension::class.java)
        components.onVariants { variant ->
            val variantName = variant.name.replaceFirstChar { it.uppercase() }
            val check = tasks.register("check${variantName}ManifestHardening", ManifestHardeningTask::class.java) {
                group = "verification"
                description = "Asserts the hardened manifest rules on the merged ${variant.name} manifest."
                mergedManifest.set(variant.artifacts.get(SingleArtifact.MERGED_MANIFEST))
                // The app's own resource layers for this variant; security XML must resolve here (fail closed).
                variant.sources.res?.all?.let { layers -> resourceDirectories.from(layers.map { it.flatten() }) }
                permissionAllowList.set(rootProject.layout.projectDirectory.file("config/manifest/permission-allowlist.txt"))
                val manifestConfig = rootProject.layout.projectDirectory.dir("config/manifest")
                exportedAllowLists.from(manifestConfig.file("exported-allowlist.txt"))
                if (variant.buildType != "release") {
                    exportedAllowLists.from(manifestConfig.file("exported-allowlist-debug.txt"))
                }
                applicationId.set(variant.applicationId)
                releaseVariant.set(variant.buildType == "release")
                report.set(layout.buildDirectory.file("reports/nook/manifest-hardening-${variant.name}.txt"))
            }
            // Security: every APK or bundle produced, including by install tasks, runs the hardening gate first.
            val gated = setOf("assemble$variantName", "bundle$variantName", "package$variantName")
            tasks.matching { it.name in gated }.configureEach { dependsOn(check) }
        }
        tasks.register("checkForbiddenDependencies", ForbiddenDependencyTask::class.java) {
            group = "verification"
            description = "Fails on any release dependency not allow-listed, and on tracking or Play Services libraries."
            val runtime = configurations.named("releaseRuntimeClasspath")
            // Security: desugaring libraries are compiled into the APK by D8 although they are not on the runtime
            // classpath, so they are held to the same allowlist (security review L8). That bucket only declares.
            val desugaring = configurations.matching { it.name == "coreLibraryDesugaring" }
            // Walk the resolved module graph (coordinates only), which avoids selecting Android artifact variants.
            resolvedComponents.set(
                runtime.flatMap { configuration ->
                    configuration.incoming.resolutionResult.rootComponent.map { root -> collectModules(root) }
                }.map { modules ->
                    modules + desugaring.flatMap { bucket ->
                        bucket.dependencies.map { "${it.group}:${it.name}:${it.version}" }
                    }
                },
            )
            allowList.set(rootProject.layout.projectDirectory.file("config/dependencies/allowlist.txt"))
            denyList.set(rootProject.layout.projectDirectory.file("config/dependencies/denylist.txt"))
            report.set(layout.buildDirectory.file("reports/nook/forbidden-dependencies.txt"))
        }
    }
}

/** Breadth-first walk of the resolved graph, returning "group:name:version" for every external module. */
private fun collectModules(root: ResolvedComponentResult): List<String> {
    val seen = HashSet<ResolvedComponentResult>()
    val queue = ArrayDeque(listOf(root))
    val modules = ArrayList<String>()
    while (queue.isNotEmpty()) {
        val component = queue.removeFirst()
        if (!seen.add(component)) continue
        (component.id as? ModuleComponentIdentifier)?.let { modules += "${it.group}:${it.module}:${it.version}" }
        component.dependencies.filterIsInstance<ResolvedDependencyResult>().forEach { queue.addLast(it.selected) }
    }
    return modules.sorted()
}
