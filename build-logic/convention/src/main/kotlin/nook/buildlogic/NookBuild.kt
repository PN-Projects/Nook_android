package nook.buildlogic

import com.android.build.api.dsl.CommonExtension
import com.android.build.api.dsl.Lint
import io.gitlab.arturbosch.detekt.Detekt
import io.gitlab.arturbosch.detekt.extensions.DetektExtension
import org.gradle.api.JavaVersion
import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalog
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.dependencies
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.withType
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask
import java.time.Duration

/** Single place for SDK levels. See ADR-013 (minimum API) and ADR-030 (target API). */
internal object NookSdk {
    /** Current AndroidX releases require compiling against API 37.1; this does not change runtime behavior. */
    const val COMPILE = 37
    const val COMPILE_MINOR = 1
    const val TARGET = 36
    const val MIN = 26
}

internal val Project.libs: VersionCatalog
    get() = extensions.getByType<VersionCatalogsExtension>().named("libs")

internal fun VersionCatalog.lib(alias: String) = findLibrary(alias).orElseThrow {
    IllegalStateException("Missing library alias '$alias' in gradle/libs.versions.toml")
}

/** Namespace derived from the project path so modules never collide: ":core:common" -> "nook.core.common". */
internal fun Project.nookNamespace(): String = "nook" + path.replace(':', '.').replace('-', '_')

/** Applies the Android settings shared by application and library modules. */
internal fun Project.configureAndroidCommon(extension: CommonExtension) {
    extension.apply {
        compileSdk = NookSdk.COMPILE
        compileSdkMinor = NookSdk.COMPILE_MINOR
        defaultConfig.minSdk = NookSdk.MIN
        compileOptions.sourceCompatibility = JavaVersion.VERSION_17
        compileOptions.targetCompatibility = JavaVersion.VERSION_17
        lint.configureNookLint(this@configureAndroidCommon)
        testOptions.unitTests.isReturnDefaultValues = false
        testOptions.unitTests.isIncludeAndroidResources = true
    }
    configureKotlinCompilerStrictness()
}

/** Lint warnings are errors (ENGINEERING_STANDARDS.md section 9). */
internal fun Lint.configureNookLint(project: Project) {
    warningsAsErrors = true
    abortOnError = true
    checkReleaseBuilds = true
    checkDependencies = false
    lintConfig = project.rootProject.file("config/lint/lint.xml")
}

/**
 * A hung test must fail its task, not stall a build until the CI job's own limit (the v0.46.0 release sat silent for
 * 75 minutes). A module's whole JVM test task normally finishes in well under 5 minutes; 20 is the bound.
 */
private val TEST_TASK_LIMIT: Duration = Duration.ofMinutes(20)

/** Kotlin compiler warnings are errors in every module, and every test task is time-bounded. */
internal fun Project.configureKotlinCompilerStrictness() {
    tasks.withType<Test>().configureEach { timeout.set(TEST_TASK_LIMIT) }
    tasks.withType<KotlinCompilationTask<*>>().configureEach {
        // JVM unit-test compilations only (compileTestKotlin, compileDebugUnitTestKotlin); androidTest has no Kotest.
        val isUnitTestCompilation = name.contains("Test") && !name.contains("AndroidTest")
        compilerOptions {
            allWarningsAsErrors.set(true)
            // Seeded, reproducible property tests use Kotest's PropTestConfig(seed), which is opt-in.
            if (isUnitTestCompilation) optIn.add("io.kotest.common.ExperimentalKotest")
            if (this is org.jetbrains.kotlin.gradle.dsl.KotlinJvmCompilerOptions) {
                jvmTarget.set(JvmTarget.JVM_17)
            }
        }
    }
}

/** Static analysis plus ktlint formatting rules through the detekt formatting plugin. */
internal fun Project.configureDetekt() {
    pluginManager.apply("io.gitlab.arturbosch.detekt")
    extensions.configure<DetektExtension> {
        buildUponDefaultConfig = true
        // `./gradlew detekt -Pnook.detektAutoCorrect` applies the formatting rules' fixes in place.
        autoCorrect = providers.gradleProperty("nook.detektAutoCorrect").isPresent
        allRules = false
        parallel = true
        config.setFrom(rootProject.file("config/detekt/detekt.yml"))
        source.setFrom(
            files(
                "src/main/kotlin", "src/main/java", "src/debug/kotlin", "src/release/kotlin",
                "src/test/kotlin", "src/test/java", "src/androidTest/kotlin",
            ),
        )
    }
    tasks.withType<Detekt>().configureEach {
        jvmTarget = "17"
        reports {
            html.required.set(true)
            xml.required.set(false)
            sarif.required.set(false)
            txt.required.set(false)
            md.required.set(false)
        }
    }
    dependencies {
        add("detektPlugins", libs.lib("detekt-formatting"))
    }
}

/** Common unit-test dependencies for every module. */
internal fun Project.addUnitTestDependencies(configuration: String = "testImplementation") {
    // Gradle fails a test task that discovers no tests. Keep that protection wherever tests exist; modules that do
    // not have a test source set yet (empty skeletons) are allowed to run zero tests.
    if (!file("src/test").exists()) {
        tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach { failOnNoDiscoveredTests.set(false) }
    }
    // Opt-in test knobs passed from `-P` to the test JVM: fuzz budget and seed, and the live public-broker test.
    tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
        listOf("nook.fuzzSeconds", "nook.fuzzSeed", "nook.liveBrokers").forEach { key ->
            providers.gradleProperty(key).orNull?.let { systemProperty(key, it) }
        }
    }
    dependencies {
        add(configuration, libs.lib("junit4"))
        add(configuration, libs.lib("kotest-property"))
        add(configuration, libs.lib("kotlinx-coroutines-test"))
        add(configuration, libs.lib("turbine"))
    }
}

/**
 * Registers the per-module gate that the root "verify" task aggregates, so a milestone gate is one command.
 */
internal fun Project.registerModuleVerify(vararg taskNames: String) {
    tasks.register("nookVerify") {
        group = "verification"
        description = "Runs every quality gate for this module (tests, lint, static analysis)."
        dependsOn(taskNames.toList() + "detekt")
    }
    // The first gate is always the module's JVM unit-test task; the root "unitTest" task aggregates it for CI.
    tasks.register("nookUnitTest") {
        group = "verification"
        description = "Runs this module's JVM unit tests."
        dependsOn(taskNames.first())
    }
}
