pluginManagement {
    includeBuild("build-logic")
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    // Modules may not declare their own repositories: every artifact comes from these and is checksum-verified.
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // Security (ADR-064): Signal's own repository, the only publisher of current libsignal builds. Exclusive in
        // both directions: only org.signal artifacts are taken from it, and org.signal artifacts come from nowhere
        // else, so neither repository can substitute the other's artifacts. HTTPS only; checksums still verified.
        exclusiveContent {
            forRepository {
                maven {
                    name = "signal"
                    url = uri("https://build-artifacts.signal.org/libraries/maven/")
                }
            }
            filter { includeGroup("org.signal") }
        }
    }
}

rootProject.name = "nook"

// Module layout from docs/ARCHITECTURE.md section 3. Features never depend on each other (checkModuleBoundaries).
include(":app")

// ADR-111: the baseline profile generator (instrumentation only, runs on a device; nothing in it ships).
include(":baselineprofile")

include(
    ":core:common",
    ":core:crypto",
    ":core:storage",
    ":core:protocol",
    ":core:signaling",
    ":core:rtc",
    ":core:media",
    ":core:designsystem",
    ":core:testing",
    ":core:shared",
    ":core:stickers",
    ":core:assets",
    ":core:ratchet",
    ":core:location",
    ":core:history",
    ":core:games",
    ":core:update",
)

include(
    ":feature:onboarding",
    ":feature:pairing",
    ":feature:room",
    ":feature:call",
    ":feature:chat",
    ":feature:vault",
    ":feature:watch",
    ":feature:settings",
    ":feature:lock",
    ":feature:stickers",
    ":feature:together",
    ":feature:planner",
    ":feature:sealed",
    ":feature:play",
    ":feature:location",
    ":feature:restore",
    ":feature:intimacy",
    ":feature:qualitylab",
)
