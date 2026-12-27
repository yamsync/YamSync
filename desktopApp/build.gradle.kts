import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

val macosArm64Runtime by configurations.creating
val macosX64Runtime by configurations.creating

dependencies {
    implementation(project(":shared"))
    implementation(compose.desktop.currentOs)
    implementation(libs.kotlinx.coroutinesSwing)
    implementation(libs.compose.uiToolingPreview)

    val javafxVersion = "21.0.6"
    macosArm64Runtime(compose.desktop.macos_arm64)
    macosArm64Runtime("org.openjfx:javafx-base:$javafxVersion:mac-aarch64")
    macosArm64Runtime("org.openjfx:javafx-graphics:$javafxVersion:mac-aarch64")
    macosArm64Runtime("org.openjfx:javafx-media:$javafxVersion:mac-aarch64")

    macosX64Runtime(compose.desktop.macos_x64)
    macosX64Runtime("org.openjfx:javafx-base:$javafxVersion:mac")
    macosX64Runtime("org.openjfx:javafx-graphics:$javafxVersion:mac")
    macosX64Runtime("org.openjfx:javafx-media:$javafxVersion:mac")
}

tasks.register("prepareConveyorMacInputs") {
    dependsOn(tasks.named("jar"))
    val outDir = layout.buildDirectory.dir("conveyor-inputs")
    val appJar = tasks.named<Jar>("jar").flatMap { it.archiveFile }
    val runtimeFiles = configurations.named("runtimeClasspath")
    val arm64Files = configurations.named("macosArm64Runtime")
    val x64Files = configurations.named("macosX64Runtime")

    inputs.file(appJar)
    inputs.files(runtimeFiles)
    inputs.files(arm64Files)
    inputs.files(x64Files)
    outputs.dir(outDir)

    doLast {
        val base = outDir.get().asFile
        base.deleteRecursively()
        val commonDir = base.resolve("common").apply { mkdirs() }
        val arm64Dir = base.resolve("mac-aarch64").apply { mkdirs() }
        val x64Dir = base.resolve("mac-amd64").apply { mkdirs() }

        val platformNativeJar = Regex(
            """^(skiko-awt-runtime-.*|javafx-(base|graphics|media)-.*-(linux|linux-aarch64|win|mac|mac-aarch64))\.jar$"""
        )

        appJar.get().asFile.copyTo(commonDir.resolve(appJar.get().asFile.name), overwrite = true)
        runtimeFiles.get().files
            .filter { it.isFile && it.extension == "jar" && !platformNativeJar.matches(it.name) }
            .forEach { it.copyTo(commonDir.resolve(it.name), overwrite = true) }

        arm64Files.get().files
            .filter { it.isFile && platformNativeJar.matches(it.name) }
            .forEach { it.copyTo(arm64Dir.resolve(it.name), overwrite = true) }

        x64Files.get().files
            .filter { it.isFile && platformNativeJar.matches(it.name) }
            .forEach { it.copyTo(x64Dir.resolve(it.name), overwrite = true) }
    }
}

// Версия приложения: тег релиза из CI (APP_VERSION, вида v1.2.3 или v1.2.3-beta) либо appVersion из gradle.properties
val appVersion: String = providers.environmentVariable("APP_VERSION").orNull
    ?.removePrefix("v")?.substringBefore("-")?.takeIf { Regex("""\d+(\.\d+){1,2}""").matches(it) }
    ?: providers.gradleProperty("appVersion").get()

compose.desktop {
    application {
        mainClass = "io.github.audiz.MainKt"

        buildTypes.release.proguard {
            isEnabled.set(true)
            obfuscate.set(false)
            optimize.set(false)
            configurationFiles.from(project.file("proguard-rules.pro"))
        }

        nativeDistributions {
            targetFormats(TargetFormat.Msi, TargetFormat.Exe, TargetFormat.Deb, TargetFormat.Dmg)
            modules("java.instrument", "java.management", "java.prefs", "jdk.crypto.ec", "jdk.unsupported")

            packageName = "yamsync"
            packageVersion = appVersion.let { if (it.count { c -> c == '.' } == 1) "$it.0" else it }

            windows {
                iconFile.set(project.file("icon.ico")) // Для Windows нужна иконка в формате .ico
                shortcut = true
                menu = true
                upgradeUuid = "3f3b9c8a-4d2e-4b1a-8c3f-9d8e7f6a5b4c"
            }

            linux {
                iconFile.set(project.file("icon.png"))
                shortcut = true
                menuGroup = "AudioVideo"
                debMaintainer = "github.com/yamsync"
            }

            macOS {
                iconFile.set(project.file("icon.png"))
                bundleID = "io.github.audiz.yamsync"
                infoPlist {
                    extraKeysRawXml = """
                        <key>NSRequiresAquaSystemAppearance</key>
                        <false/>
                    """.trimIndent()
                }
            }

            appResourcesRootDir.set(project.file("src/jvmMain/resources"))
        }
    }
}
