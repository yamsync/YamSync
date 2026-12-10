# JNA JNI dispatcher looks up classes and members by original names
-keep class com.sun.jna.** { *; }

# Native bridge interface methods resolved by name
-keep interface io.github.audiz.core.JnaYandexLib {
    <methods>;
}

# JNA desktop AWT helpers are not present on Android
-dontwarn java.awt.Component
-dontwarn java.awt.GraphicsEnvironment
-dontwarn java.awt.HeadlessException
-dontwarn java.awt.Window
