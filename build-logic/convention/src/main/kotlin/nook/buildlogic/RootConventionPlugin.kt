package nook.buildlogic

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.ProjectDependency

/**
 * Root project gates and the single "verify" task that runs every milestone gate:
 * build debug and release, unit tests, lint, Detekt with formatting, manifest hardening, forbidden dependencies,
 * module boundaries, hard-coded endpoints and asset licenses. Dependency checksums are verified on every resolution
 * through gradle/verification-metadata.xml.
 */
class RootConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit = with(target) {
        val boundaries = tasks.register("checkModuleBoundaries", ModuleBoundaryTask::class.java) {
            group = "verification"
            description = "Fails when a feature imports another feature or a core module imports a feature."
            edges.set(provider { collectProjectEdges() })
            report.set(layout.buildDirectory.file("reports/nook/module-boundaries.txt"))
        }

        val endpoints = tasks.register("checkHardcodedEndpoints", HardcodedEndpointTask::class.java) {
            group = "verification"
            description = "Fails when production sources contain a host name outside the egress allowlist."
            sources.from(
                fileTree(rootDir) {
                    include("app/src/main/**/*.kt", "app/src/main/**/*.xml")
                    include("core/*/src/main/**/*.kt", "core/*/src/main/**/*.xml")
                    include("feature/*/src/main/**/*.kt", "feature/*/src/main/**/*.xml")
                    exclude("**/build/**")
                },
            )
            allowList.set(layout.projectDirectory.file("config/egress/allowlist.txt"))
            report.set(layout.buildDirectory.file("reports/nook/hardcoded-endpoints.txt"))
        }

        val assetsRoot = layout.projectDirectory.dir("core/assets/src/main")
        val licenses = tasks.register("verifyAssetLicenses", AssetLicenseTask::class.java) {
            group = "verification"
            description = "Fails when a shipped asset lacks an approved license entry or a budget is exceeded."
            val tree = fileTree(assetsRoot) {
                include("res/font/**", "res/raw/**", "res/drawable*/**", "res/mipmap*/**", "assets/**")
            }
            assetFiles.from(tree)
            assetRelativePaths.set(
                provider { tree.files.map { it.relativeTo(assetsRoot.asFile).invariantSeparatorsPath }.sorted() },
            )
            licenseManifest.set(layout.projectDirectory.file("assets/LICENSES.tsv"))
            report.set(layout.buildDirectory.file("reports/nook/asset-licenses.txt"))
        }

        tasks.register("verify") {
            group = "verification"
            description = "The milestone gate: every build, test, lint, static analysis and policy check."
            dependsOn(boundaries, endpoints, licenses)
            dependsOn(":app:assembleDebug", ":app:assembleRelease")
            // Container projects such as ":core" have no build file and no gates.
            dependsOn(subprojects.filter { it.buildFile.exists() }.map { "${it.path}:nookVerify" })
        }
    }

    private fun Project.collectProjectEdges(): List<String> = subprojects.flatMap { project ->
        project.configurations
            .filter { it.name in BOUNDARY_CONFIGURATIONS || it.name.endsWith("Implementation") || it.name.endsWith("Api") }
            .flatMap { configuration ->
                configuration.dependencies.withType(ProjectDependency::class.java).map { "${project.path}->${it.path}" }
            }
    }.distinct().sorted()

    private companion object {
        val BOUNDARY_CONFIGURATIONS = setOf("api", "implementation", "compileOnly", "runtimeOnly")
    }
}
