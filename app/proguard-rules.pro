# Native code calls back into these classes by name.
-keep class org.signal.libsignal.** { *; }
-keep class org.webrtc.** { *; }
-keep class net.zetetic.database.** { *; }

# Optional annotations referenced by dependencies.
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**
-dontwarn org.slf4j.**

# Crash traces keep line numbers; they contain no message content or keys.
-keepattributes SourceFile,LineNumberTable
