# Add project specific ProGuard rules here.
# https://developer.android.com/studio/write/proguard-rules.html

-keeppackagename com.latens0x.silentcallai
-keepclasseswithmembernames class * {
    native <methods>;
}

# Keep models, serialization, Room, sherpa-onnx, llama-android, and Linphone JNI classes
-keep class com.latens0x.silentcallai.data.** { *; }
-keep class com.latens0x.silentcallai.models.** { *; }
-keep class com.latens0x.silentcallai.ai.** { *; }
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keep class dev.ffmpegkit.llama.** { *; }
-keep class org.linphone.core.** { *; }
-keepattributes *Annotation*, InnerClasses
-dontwarn org.linphone.**
-dontwarn com.k2fsa.sherpa.onnx.**
