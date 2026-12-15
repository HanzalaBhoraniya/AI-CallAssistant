# Add project specific ProGuard rules here.
# You can control the set of applied rules in the gradle build file.
# https://developer.android.com/studio/write/proguard-rules.html

# Keep JNI native methods
-keeppackagename com.latens0x.silentcallai
-keepclasseswithmembernames class * {
    native <methods>;
}

# Keep models and data classes
-keep class com.latens0x.silentcallai.data.** { *; }
-keep class com.latens0x.silentcallai.models.** { *; }
