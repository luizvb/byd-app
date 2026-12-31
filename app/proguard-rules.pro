# Song Plus Companion (:app) ProGuard / R8 rules
# Keep BYD SDK reflection entrypoints (DiLink 3.0 autoservice & AVM cameras)
-keep class android.hardware.bydauto.** { *; }
-keep class android.hardware.AVMCamera { *; }
-keep class android.hardware.AVMCamera$* { *; }

# Keep ADB local helper invoked via app_process
-keep public class br.com.songplus.companion.split.AdbWindowTool {
    public static void main(java.lang.String[]);
}

# Keep Kotlin coroutines / OkHttp / dadb / osmdroid annotations safe
-dontwarn okio.**
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-keepattributes Signature,InnerClasses,EnclosingMethod,AnnotationDefault
-keepattributes RuntimeVisibleAnnotations,RuntimeVisibleParameterAnnotations
