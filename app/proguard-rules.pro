# Retain enum constants persisted in Room, DataStore, and plaintext JSON backups.
-keepclassmembers enum com.evenau25.qingjian.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
    public static <fields>;
}

# Retain Kotlinx Serialization metadata and serializers.
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.evenau25.qingjian.**$$serializer { *; }
-keepclassmembers class com.evenau25.qingjian.** {
    *** Companion;
}
-keepclasseswithmembers class com.evenau25.qingjian.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Retain line mappings for offline crash.log deobfuscation against archived mapping.txt.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# PaddleOCR V6 ONNX Runtime & minimal OpenCV JNI entry points.
-keep class ai.onnxruntime.** { *; }
-keep class org.opencv.** { *; }
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
