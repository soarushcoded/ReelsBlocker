# ---- kotlinx.serialization: keep generated serializers for our vault schema ----
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt

-keepclassmembers @kotlinx.serialization.Serializable class com.reelsblocker.** {
    *** Companion;
}
-keepclasseswithmembers class com.reelsblocker.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.reelsblocker.**$$serializer { *; }

# ---- Zero secret leakage: strip every android.util.Log call from release builds ----
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
    public static int w(...);
    public static int e(...);
    public static int wtf(...);
    public static boolean isLoggable(java.lang.String, int);
}
