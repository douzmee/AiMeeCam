# ProGuard / R8 keep rules for OmniCam Hub Android
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt

# Keep kotlinx.serialization DTOs matching docs/protocol_spec.md
-keep class com.omnicam.hub.protocol.** { *; }

# Keep srtdroid JNI native callbacks & models
-keep class io.github.thibaultbee.srtdroid.** { *; }
