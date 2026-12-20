plugins {
    alias(libs.plugins.nook.android.library)
}

dependencies {
    api(project(":core:common"))
    implementation(libs.kotlinx.coroutines.core)
    // ADR-029: Tink for Ed25519, X25519, HKDF, XChaCha20-Poly1305 and streaming AEAD (pure Java, JVM-testable);
    // BouncyCastle only for Argon2id. No native crypto libraries ship.
    implementation(libs.tink.android)
    implementation(libs.bouncycastle.prov)
    testImplementation(project(":core:testing"))
}
