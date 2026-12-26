# Keep youtubedl-android & Jackson data-binding models intact under R8 optimization
-keep class com.yausername.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# Silence harmless optional JSR-310 / XML / JDK desktop references inside Jackson & Commons IO
-dontwarn com.fasterxml.jackson.**
-dontwarn org.apache.commons.io.**
-dontwarn java.nio.file.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
-dontwarn javax.xml.**
-dontwarn java.beans.**

# Strip verbose debug logging calls in release
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
    public static int i(...);
}
