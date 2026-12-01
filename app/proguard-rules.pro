# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers @kotlinx.serialization.Serializable class com.pfmap.app.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.pfmap.app.**$$serializer { *; }
# MapLibre uses JNI + reflection
-keep class org.maplibre.** { *; }
-dontwarn org.maplibre.**

# LiteRT-LM (on-device model runtime): JNI callbacks, reflection-based tools, Gson.
-keep class com.google.ai.edge.litertlm.** { *; }
-keep class com.google.ai.edge.litert.** { *; }
-dontwarn com.google.ai.edge.**
-keep class com.google.gson.** { *; }
-dontwarn com.google.gson.**
# WorkManager workers are created by class name.
-keep class * extends androidx.work.ListenableWorker { <init>(...); }
