plugins {
    alias(libs.plugins.nook.android.library)
}

// Signaling Transport, MQTT transport, broker fan-out, topic derivation, signed sealed envelopes (PROTOCOL.md 2).
android {
    // R8 rules for the optional HiveMQ and Netty classes Nook never loads (see the file for each reason).
    defaultConfig.consumerProguardFiles("consumer-rules.pro")
}

dependencies {
    api(project(":core:common"))
    api(project(":core:protocol"))
    api(project(":core:crypto"))
    // ADR-067: the mailbox symmetric ratchet, under the mailbox engine in this module.
    implementation(project(":core:ratchet"))
    implementation(libs.kotlinx.coroutines.core)
    // ADR-041: HiveMQ MQTT client. Its optional Netty modules (HTTP codec for WebSockets, proxy, epoll) are not
    // used and are excluded so they never reach the release classpath.
    implementation(libs.hivemq.mqtt.client) {
        exclude(group = "io.netty", module = "netty-codec-http")
        exclude(group = "io.netty", module = "netty-handler-proxy")
        exclude(group = "io.netty", module = "netty-transport-native-epoll")
    }
    testImplementation(project(":core:testing"))
}
