# R8 rules for libsignal (ADR-064), shipped to the app as consumer rules.
#
# libsignal's native library (libsignal_jni.so) reaches Java by name through JNI: it constructs libsignal's
# exception and record classes, reads their fields, and calls the store callbacks (loadSession, storeSession,
# getIdentityKeyPair and the rest) on Nook's store object. libsignal ships no R8 rules of its own. When R8 renamed or
# removed those names, the release build's first chat session failed inside native code, which surfaced as a refused
# message and a safety notice; debug and JVM builds are not shrunk and could not show it (found by the release
# end-to-end run). Signal's own app keeps the whole package, and so does Nook.
#
# These rules keep names and members only. They add no entry point that Nook's code calls: references to
# org.signal.libsignal.net (Signal's server client) stay forbidden by checkForbiddenApis, and its code is already
# present in the native library whatever R8 does.
-keep class org.signal.libsignal.** { *; }
-keep interface org.signal.libsignal.** { *; }

# Nook's store implements libsignal's store interfaces; native code calls its methods by their interface names.
-keepclassmembers class * implements org.signal.libsignal.protocol.state.SignalProtocolStore { *; }
