# Keep kotlinx.serialization runtime & generated serializers for our DTOs
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt

-if @kotlinx.serialization.Serializable class com.reelgrab.app.resolve.model.**
-keepclassmembers class <1> {
    static <1>$Companion Companion;
    kotlinx.serialization.KSerializer serializer(...);
}

-keepclassmembers class com.reelgrab.app.resolve.model.**$$serializer {
    *;
}

# Preserve ReelGrab structured stage-timing logs in release builds for `adb logcat`
-keepclassmembers class com.reelgrab.app.util.ReelLog { *; }
