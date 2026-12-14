# ML Kit, OkHttp, ZXing and AndroidX ship their own R8 rules; nothing extra is needed for them.

# Keep readable class names and line numbers in error reports and stack traces
# (the app shows them to you), at almost no size cost.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
-keepnames class * extends java.lang.Throwable

# OkHttp optional dependencies that aren't on Android.
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
