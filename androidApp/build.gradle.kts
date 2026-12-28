import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    alias(libs.plugins.composeCompiler)
}

// Версия приложения: тег релиза из CI (APP_VERSION, вида v1.2.3 или v1.2.3-beta) либо appVersion из gradle.properties
val appVersion: String = providers.environmentVariable("APP_VERSION").orNull
    ?.removePrefix("v")?.substringBefore("-")?.takeIf { Regex("""\d+(\.\d+){1,2}""").matches(it) }
    ?: providers.gradleProperty("appVersion").get()

val appVersionCode: Int = appVersion.split(".")
    .mapNotNull { it.toIntOrNull() }
    .let { parts ->
        val major = parts.getOrElse(0) { 1 }
        val minor = parts.getOrElse(1) { 0 }
        val patch = parts.getOrElse(2) { 0 }
        (major * 10000 + minor * 100 + patch).coerceAtLeast(1)
    }

val releaseKeystoreFile = providers.environmentVariable("ANDROID_KEYSTORE_PATH").orNull
    ?.takeIf { it.isNotBlank() }
    ?.let { file(it) }
    ?.takeIf { it.exists() }
    ?: file("release.jks").takeIf { it.exists() }
val releaseStorePassword = providers.environmentVariable("ANDROID_KEYSTORE_PASSWORD").orNull
val releaseKeyAlias = providers.environmentVariable("ANDROID_KEY_ALIAS").orNull
val releaseKeyPassword = providers.environmentVariable("ANDROID_KEY_PASSWORD").orNull
val hasReleaseSigning = releaseKeystoreFile != null &&
    !releaseStorePassword.isNullOrBlank() &&
    !releaseKeyAlias.isNullOrBlank() &&
    !releaseKeyPassword.isNullOrBlank()

android {
    namespace = "io.github.audiz.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.audiz.yandexdownloader"
        minSdk = 24
        targetSdk = 34
        versionCode = appVersionCode
        versionName = appVersion
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = releaseKeystoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            val hasArmv7NativeLib = rootProject
                .file("shared/src/androidMain/jniLibs/armeabi-v7a/libYandexPdfLib.so")
                .exists()
            ndk {
                abiFilters += if (hasArmv7NativeLib) {
                    listOf("arm64-v8a", "armeabi-v7a")
                } else {
                    listOf("arm64-v8a")
                }
            }
            signingConfig = if (hasReleaseSigning) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    applicationVariants.all {
        val variant = this
        outputs.all {
            val output = this as? com.android.build.gradle.internal.api.BaseVariantOutputImpl
            val baseName = "yamsync"
            output?.outputFileName = if (variant.buildType.name == "release") {
                "$baseName-$appVersion.apk"
            } else {
                "$baseName-$appVersion-debug.apk"
            }
        }
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
        resources {
            excludes += "META-INF/AL2.0"
            excludes += "META-INF/LGPL2.1"
        }
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
    }
}

// quickjs-kt-android:1.1.3 declares minCompileSdk=37 in metadata while using minSdk=23 and no API 36/37 calls,
// whereas AGP 8.6.0 builds against compileSdk=35.
tasks.withType<com.android.build.gradle.internal.tasks.CheckAarMetadataTask>().configureEach {
    enabled = false
}

dependencies {
    implementation(project(":shared")) {
        exclude(group = "net.java.dev.jna", module = "jna")
    }
    implementation("androidx.activity:activity-compose:1.9.0")
    implementation("net.java.dev.jna:jna:5.16.0@aar")
}
