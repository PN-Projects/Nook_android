plugins {
    alias(libs.plugins.nook.android.library)
}

// Fakes and harnesses shared by tests: deterministic clock, seeded random, in-memory signaling hub, loopback link.
dependencies {
    api(project(":core:common"))
    api(project(":core:protocol"))
    api(project(":core:crypto"))
    api(project(":core:signaling"))
    api(project(":core:shared"))
    api(project(":core:storage"))
    // FakeLocationSource (ADR-106): core:location has no Android-free fake of its own.
    api(project(":core:location"))
    api(libs.kotlinx.coroutines.test)
    api(libs.junit4)
}
