# MapLibre uses JNI callbacks into Java classes.
-keep class org.maplibre.** { *; }
-dontwarn org.maplibre.**
# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keep,includedescriptorclasses class app.caro.**$$serializer { *; }
-keepclassmembers class app.caro.** { *** Companion; kotlinx.serialization.KSerializer serializer(...); }
# OkHttp
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
