# Song Plus Mobile (:mobile) ProGuard / R8 rules
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-keepattributes Signature,InnerClasses,EnclosingMethod
-keepattributes RuntimeVisibleAnnotations,RuntimeVisibleParameterAnnotations

# Keep osmdroid classes referenced via XML/reflection
-keep class org.osmdroid.** { *; }
