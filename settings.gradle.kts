pluginManagement {
    includeBuild("build-logic")
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    // Modules may not declare their own repositories: every artifact comes from these two and is checksum-verified.
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "nook"

// Module layout from docs/ARCHITECTURE.md section 3. Features never depend on each other (checkModuleBoundaries).
include(":app")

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
