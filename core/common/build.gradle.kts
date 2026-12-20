plugins {
    alias(libs.plugins.nook.jvm.library)
}

// Pure Kotlin: error taxonomy, result type, dispatchers, clock, random, ids, bounded collections, logger, retry.
dependencies {
    api(libs.kotlinx.coroutines.core)
    api(libs.javax.inject)
}
