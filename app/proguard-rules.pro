# sherpa-onnx JNI looks up Kotlin API classes and their members by name.
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keepclasseswithmembernames class * { native <methods>; }

# Dastur's llama.cpp JNI bridge.
-keep class com.shenava.offlineasr.assistant.ai.LlmNative { *; }

# AndroidX Media3 session service is referenced from the manifest.
-keep class com.shenava.offlineasr.assistant.MusicService { *; }

# Google Play services geofencing receivers are resolved from the manifest.
-keep class com.shenava.offlineasr.assistant.GeofenceReceiver { *; }
-dontwarn org.conscrypt.**
-keep class org.drinkless.tdlib.** { *; }
