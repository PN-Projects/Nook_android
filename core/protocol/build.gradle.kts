plugins {
    alias(libs.plugins.nook.jvm.library)
}

// Pure Kotlin wire protocol: framing, codecs, validation, fuzz-safe parsing (PROTOCOL.md).
dependencies {
    api(project(":core:common"))
}
