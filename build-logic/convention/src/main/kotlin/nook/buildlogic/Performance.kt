package nook.buildlogic

import com.android.build.api.dsl.TestExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.tasks.PathSensitivity
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.dependencies
import org.gradle.kotlin.dsl.withType
import org.jetbrains.kotlin.compose.compiler.gradle.ComposeCompilerGradlePluginExtension
import org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask

/**
 * Compose stability (ADR-111, ENGINEERING_STANDARDS.md section 3.1).
 *
 * - Every Compose module reads config/compose/stability.conf, which lists the immutable library types (java.time
 *   values and the like) the compiler cannot infer, so parameters of those types do not defeat skipping.
 * - `-Pnook.composeReports` writes the compiler's stability report and metrics for each compilation of shipped
 *   code under build/reports/compose/<task>. It is a developer tool for debug compiles (`compileDebugKotlin`): it
 *   changes no bytecode, is off by default, and nothing of it reaches an APK.
 */
internal fun Project.configureComposeStability() {
    val stability = rootProject.layout.projectDirectory.file("config/compose/stability.conf")
    extensions.configure<ComposeCompilerGradlePluginExtension> {
        stabilityConfigurationFiles.add(stability)
    }
    // The file's content decides what the compiler may skip, so an edit must recompile: Gradle otherwise saw only
    // its path and kept every compilation up to date after a change (found while adding the call screen's types).
    tasks.withType<KotlinCompilationTask<*>>().configureEach {
        inputs.file(stability).withPathSensitivity(PathSensitivity.NONE).withPropertyName("composeStability")
    }
    if (!providers.gradleProperty("nook.composeReports").isPresent) return
    // One directory per compilation (build/reports/compose/<task>), so a test compilation never overwrites the report
    // of the code it tests. Shipped code only: test compilations get no report.
    tasks.withType<KotlinCompilationTask<*>>().configureEach {
        if (name.contains("Test")) return@configureEach
        val out = layout.buildDirectory.dir("reports/compose/$name").get().asFile.absolutePath
        compilerOptions.freeCompilerArgs.addAll(
            "-P", "plugin:$COMPOSE_PLUGIN:reportsDestination=$out",
            "-P", "plugin:$COMPOSE_PLUGIN:metricsDestination=$out",
        )
    }
}

private const val COMPOSE_PLUGIN = "androidx.compose.compiler.plugins.kotlin"

/**
 * The baseline profile generator (ADR-111): a com.android.test module that drives the app's hot paths on a device
 * with androidx.benchmark's BaselineProfileRule, and a startup benchmark that measures the profile's effect.
 * Nothing in it ships: the release APK only receives the profile text the generator writes into app/src/main.
 * Its gate compiles the generator and runs Detekt; it has no JVM unit tests and needs a device to run.
 */
class AndroidBaselineProfileConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit = with(target) {
        pluginManager.apply("com.android.test")
        pluginManager.apply("androidx.baselineprofile")
        extensions.configure<TestExtension> {
            namespace = nookNamespace()
            configureAndroidCommon(this)
            configureAndroidCoverage(this)
            defaultConfig.targetSdk = NookSdk.TARGET
            defaultConfig.testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
            // The generator finds the app by the one application id in gradle.properties (no copy in sources), with
            // the measurement suffix: the measured build is a separate install, never the production app (ADR-111).
            defaultConfig.testInstrumentationRunnerArguments["targetAppId"] =
                providers.gradleProperty("nook.applicationId").get() +
                providers.gradleProperty("nook.measurementIdSuffix").get()
            defaultConfig.testInstrumentationRunnerArguments["measurementIdSuffix"] =
                providers.gradleProperty("nook.measurementIdSuffix").get()
            targetProjectPath = ":app"
        }
        configureDetekt()
        dependencies {
            add("implementation", libs.lib("androidx-test-runner"))
            add("implementation", libs.lib("androidx-test-ext-junit"))
            add("implementation", libs.lib("androidx-test-uiautomator"))
            add("implementation", libs.lib("androidx-benchmark-macro-junit4"))
        }
        tasks.register("nookVerify") {
            group = "verification"
            description = "Compiles the baseline profile generator and runs Detekt (running it needs a device)."
            dependsOn("detekt", "compileNonMinifiedReleaseKotlin")
        }
        tasks.register("nookUnitTest") {
            group = "verification"
            description = "No JVM unit tests: the generator is instrumentation only."
        }
    }
}
