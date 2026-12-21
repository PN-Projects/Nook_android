# R8 rules for the MQTT transport (ADR-041), shipped to the app as consumer rules.
#
# Two keep rules (ADR-049) are required for the transport to work at all; the rest only silence warnings about
# optional classes that HiveMQ and Netty refer to but Nook never loads. None of them weakens a control: if any such path were ever reached, the class would be missing and the call would fail closed
# with NoClassDefFoundError. TLS always runs on the platform's own provider with platform certificate and hostname
# verification (ADR-041); nothing here replaces or extends it.

# ADR-049: Netty and JCTools look up their own members by name through reflection (for example ResourceLeakDetector
# excludes AbstractByteBufAllocator.toLeakAwareBuffer, and JCTools reads field offsets by field name). When R8 renamed
# them, a Netty static initializer threw ExceptionInInitializerError on the first broker connection and the release
# app died; debug and JVM builds are not shrunk and could not show it (found by the release end-to-end run). These are
# HiveMQ's documented Android rules. They keep names only: no class, member or entry point is added or exposed.
-keepclassmembernames class io.netty.** { *; }
-keepclassmembers class org.jctools.** { *; }

# Excluded on purpose in build.gradle.kts: WebSocket transport (HTTP codec), proxies and the Linux epoll transport.
-dontwarn io.netty.handler.codec.http.**
-dontwarn io.netty.handler.proxy.**
-dontwarn io.netty.channel.epoll.**

# Netty's optional TLS engines: OpenSSL (tcnative), Conscrypt and the Jetty ALPN/NPN boot shims. Nook uses the JDK
# SSLEngine backed by the Android platform provider.
-dontwarn io.netty.internal.tcnative.**
-dontwarn org.conscrypt.**
-dontwarn org.eclipse.jetty.alpn.**
-dontwarn org.eclipse.jetty.npn.**

# Netty's optional PEM key loading through Bouncy Castle; Nook loads no keys from files.
-dontwarn org.bouncycastle.**

# Netty's optional logging back ends. Without them Netty falls back to java.util.logging, which HiveMqRuntime
# switches off, so nothing reaches logcat (CLAUDE.md rule 2).
-dontwarn org.apache.log4j.**
-dontwarn org.apache.logging.log4j.**
-dontwarn org.slf4j.**

# Netty's optional BlockHound integration (a test-time blocking detector) is listed as a service but never loaded.
-dontwarn reactor.blockhound.**
