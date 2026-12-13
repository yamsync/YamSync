import java.io.File
import java.util.Base64

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    kotlin("plugin.serialization") version "2.1.0"
    id("com.android.library")
}

val ejsDir = layout.projectDirectory.dir("src/commonMain/resources/ejs")

val generateEjsBundle = tasks.register("generateEjsBundle") {
    val libFile = ejsDir.file("yt.solver.lib.min.js").asFile
    val coreFile = ejsDir.file("yt.solver.core.min.js").asFile
    val outputDir = layout.buildDirectory.dir("generated/source/ejs/commonMain/kotlin")

    inputs.file(libFile)
    inputs.file(coreFile)
    outputs.dir(outputDir)

    doLast {
        fun encodeChunks(file: File): String {
            val b64 = Base64.getEncoder().encodeToString(file.readBytes())
            return b64.chunked(16_384).joinToString(",\n            ") { "\"$it\"" }
        }

        val libChunks = encodeChunks(libFile)
        val coreChunks = encodeChunks(coreFile)

        val targetFile = File(outputDir.get().asFile, "io/github/youtubeextractor/jsc/EmbeddedEjsBundle.kt")
        targetFile.parentFile.mkdirs()
        targetFile.writeText(
            """
            package io.github.youtubeextractor.jsc

            import kotlin.io.encoding.Base64
            import kotlin.io.encoding.ExperimentalEncodingApi

            @OptIn(ExperimentalEncodingApi::class)
            internal object EmbeddedEjsBundle {
                private val LIB_CHUNKS = listOf(
                    $libChunks
                )

                private val CORE_CHUNKS = listOf(
                    $coreChunks
                )

                val libScript: String by lazy {
                    Base64.decode(LIB_CHUNKS.joinToString("")).decodeToString()
                }

                val coreScript: String by lazy {
                    Base64.decode(CORE_CHUNKS.joinToString("")).decodeToString()
                }
            }
            """.trimIndent()
        )
    }
}

kotlin {
    applyDefaultHierarchyTemplate()
    jvm()
    androidTarget()
    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        commonMain {
            kotlin.srcDir(generateEjsBundle)
            dependencies {
                implementation("io.ktor:ktor-client-core:3.0.0")
                implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
                implementation("io.github.dokar3:quickjs-kt:1.1.3")
            }
        }

        commonTest {
            dependencies {
                implementation(libs.kotlin.test)
            }
        }

        val jvmAndAndroidMain by creating {
            dependsOn(commonMain.get())
            dependencies {
                implementation("io.ktor:ktor-client-okhttp:3.0.0")
            }
        }
        jvmMain.get().dependsOn(jvmAndAndroidMain)
        androidMain.get().dependsOn(jvmAndAndroidMain)

        val iosMain = maybeCreate("iosMain")
        iosMain.dependencies {
            implementation("io.ktor:ktor-client-darwin:3.0.0")
        }
    }
}

tasks.matching { it.name.startsWith("compile") }.configureEach {
    dependsOn(generateEjsBundle)
}

tasks.withType<Test>().configureEach {
    systemProperty("runLiveYouTubeTest", System.getProperty("runLiveYouTubeTest") ?: "false")
    testLogging {
        showStandardStreams = true
    }
}

android {
    namespace = "io.github.youtubeextractor"
    compileSdk = 35
    defaultConfig {
        minSdk = 24
    }
}
