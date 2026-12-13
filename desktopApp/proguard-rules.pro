# Keep entry point
-keep class io.github.audiz.MainKt { public static void main(java.lang.String[]); }

# JNA native bridge
-keep class com.sun.jna.** { *; }
-keep class * extends com.sun.jna.Structure { *; }
-keep interface * extends com.sun.jna.Callback { *; }
-keep class * implements com.sun.jna.Callback { *; }
-keep interface io.github.audiz.core.JnaYandexLib {
    <methods>;
}

# Kotlinx Serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class io.github.audiz.**$$serializer { *; }
-keepclassmembers class io.github.audiz.** {
    *** Companion;
}
-keepclasseswithmembers class io.github.audiz.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Compose / Skiko / Coroutines
-keep class org.jetbrains.skia.** { *; }
-keep class org.jetbrains.skiko.** { *; }
-keepclassmembers class kotlinx.coroutines.** {
    volatile <fields>;
}

# JavaFX / Audio codecs (reflection and native hooks)
-keep class javafx.** { *; }
-keep class com.sun.javafx.** { *; }
-keep class com.sun.prism.** { *; }
-keep class com.sun.glass.** { *; }
-keep class com.sun.scenario.** { *; }
-keep class com.sun.media.** { *; }
-keep class javazoom.jl.** { *; }
-keep class org.jflac.** { *; }

# Ktor / Netty / OkHttp / SLF4J
-keep class io.ktor.** { *; }
-keep class okhttp3.** { *; }
-keep class okio.** { *; }

# QuickJS JNI bridge
-keep class com.dokar.quickjs.** { *; }

# Suppress benign warnings from optional / cross-platform classes
-dontwarn java.awt.**
-dontwarn javax.swing.**
-dontwarn org.slf4j.**
-dontwarn io.ktor.**
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn kotlin.**
-dontwarn kotlinx.**
-dontwarn com.sun.**
-dontwarn javafx.**
-dontwarn sun.**
-dontwarn org.jetbrains.skiko.**
-dontwarn org.jetbrains.skia.**
-dontwarn androidx.**
-dontwarn org.xmlpull.**
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
