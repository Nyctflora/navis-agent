# Keep kotlinx.serialization serializers for Action Protocol v1 models
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class dev.navis.agent.protocol.**$$serializer { *; }
-keepclassmembers class dev.navis.agent.protocol.** {
    *** Companion;
}
-keepclasseswithmembers class dev.navis.agent.protocol.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class dev.navis.agent.providers.**$$serializer { *; }
-keepclassmembers class dev.navis.agent.providers.** {
    *** Companion;
}
-keepclasseswithmembers class dev.navis.agent.providers.** {
    kotlinx.serialization.KSerializer serializer(...);
}
# Keep native JNI bindings for V0.4 ARM64 NEON INT8 edge engine
-keep class dev.navis.agent.edge.NavisEdgeNative {
    *;
}
