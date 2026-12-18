# Clumsy has no reflection, JNI or serialization by class name: the manifest entries (activities,
# VpnService, receivers, tile) are kept by AGP, and JSON goes through org.json by hand.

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
