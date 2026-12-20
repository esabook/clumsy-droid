# Clumsy's own code has no reflection or serialization by class name: the manifest entries
# (activities, VpnService, receivers, tile) are kept by AGP, and JSON goes through org.json by hand.
# The Rust engine is the exception: UniFFI's bindings reach it through JNA, which maps Kotlin
# classes, fields and methods to native ones by name.
-keep class com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.** { public *; }
-keep class uniffi.clumsy_core.** { *; }
-dontwarn java.awt.**

# Keep readable stack traces in crash reports and logcat.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Drop debug and verbose logging from the release build.
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}

# ACRA creates its plugins, senders and config builders by reflection (ServiceLoader and
# Class.newInstance): keep their no-argument constructors.
-keep class * implements org.acra.plugins.Plugin { <init>(); }
-keep class * implements org.acra.sender.ReportSenderFactory { <init>(); }
-keepclassmembers class org.acra.** { <init>(); }
