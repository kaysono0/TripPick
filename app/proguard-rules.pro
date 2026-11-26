# R8 keep rules for the release build. The app is arm64-only and ships ML runtimes
# (MediaPipe Tasks, LiteRT/TFLite) plus a frozen JNI wrapper, so the conservative
# keeps here are intentional: a renamed JNI class/method or stripped reflective
# proto class breaks the analysis pipeline at runtime rather than at build time.

# Keep the JNI entry class name and members: liblargenative.so resolves
# Java_app_sweepphoto_nimaprobe_LargeNative_* symbols by class/method name.
-keep class app.sweepphoto.nimaprobe.LargeNative { *; }
-keepclasseswithmembernames class * { native <methods>; }

# MediaPipe Tasks / framework (native + protobuf-backed options).
-keep class com.google.mediapipe.** { *; }
-dontwarn com.google.mediapipe.**

# LiteRT / TensorFlow Lite interpreter + delegates.
-keep class org.tensorflow.lite.** { *; }
-dontwarn org.tensorflow.lite.**
-keep class com.google.ai.edge.litert.** { *; }
-dontwarn com.google.ai.edge.litert.**

# MediaPipe options are protobuf-generated and loaded reflectively.
-keep class com.google.protobuf.** { *; }
-dontwarn com.google.protobuf.**

# MediaPipe's Graph static initializer uses FluentLogger's caller detection;
# obfuscating/inlining this class makes it throw "no caller found on the stack".
-keep class com.google.common.flogger.** { *; }
-keep class com.google.common.base.** { *; }
-dontwarn com.google.common.**

# EMAS crash analysis (diagnostics only; must not break on minified builds).
-keep class com.aliyun.emas.apm.** { *; }
-dontwarn com.aliyun.emas.apm.**

# Diagnostics/export uses Android framework reflection at runtime.
-keep class androidx.core.app.** { *; }

# Keep annotations/metadata used by Room, Compose runtime and Kotlin reflection.
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,SourceFile,LineNumberTable
-keep class * extends androidx.room.RoomDatabase { *; }
-dontwarn kotlinx.coroutines.**
