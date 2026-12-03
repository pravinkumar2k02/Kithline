# Native code calls back into these classes by name.
-keep class org.signal.libsignal.** { *; }
-keep class org.webrtc.** { *; }
# WebRTC's JNI glue lives in a second package and the library ships no rules of its own. Without
# this, loading the native library traps with SIGILL and every call kills a release build.
-keep class org.jni_zero.** { *; }
-keep class net.zetetic.database.** { *; }
# The secp256k1 binding finds its Android loader by name.
-keep class fr.acinq.secp256k1.** { *; }

# Optional annotations referenced by dependencies.
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**
-dontwarn org.slf4j.**

# Crash traces keep line numbers; they contain no message content or keys.
-keepattributes SourceFile,LineNumberTable
