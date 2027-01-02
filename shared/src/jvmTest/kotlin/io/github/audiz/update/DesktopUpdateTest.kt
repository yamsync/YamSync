package io.github.audiz.update

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopUpdateTest {

    @Test
    fun detectsPackagedWindowsMacAndLinuxAndDisablesDevRuns() {
        val winPackaged = DesktopUpdateEnvironment.detect(
            osName = "Windows 11",
            osArch = "amd64",
            jpackageAppPath = "C:\\Program Files\\yamsync\\yamsync.exe",
            conveyorAppDir = null,
            processCommand = "C:\\Program Files\\yamsync\\yamsync.exe",
            codeSourcePath = null,
        )
        val winTarget = assertIs<DesktopUpdateTarget.Windows>(winPackaged)
        assertEquals(DesktopArch.X64, winTarget.arch)

        val winDev = DesktopUpdateEnvironment.detect(
            osName = "Windows 11",
            osArch = "amd64",
            jpackageAppPath = null,
            conveyorAppDir = null,
            processCommand = "C:\\Program Files\\Java\\jdk-21\\bin\\java.exe",
            codeSourcePath = "C:\\repo\\desktopApp\\build\\libs\\desktopApp.jar",
        )
        assertNull(winDev)

        val macConveyor = DesktopUpdateEnvironment.detect(
            osName = "Mac OS X",
            osArch = "aarch64",
            jpackageAppPath = null,
            conveyorAppDir = "/Applications/yamsync.app/Contents/MacOS",
            processCommand = "/Applications/yamsync.app/Contents/MacOS/yamsync",
            codeSourcePath = "/Applications/yamsync.app/Contents/Resources/app/desktopApp.jar",
        )
        val macTarget = assertIs<DesktopUpdateTarget.MacOs>(macConveyor)
        assertEquals(DesktopArch.ARM64, macTarget.arch)
        assertEquals("/Applications/yamsync.app", macTarget.appBundlePath)

        val macDev = DesktopUpdateEnvironment.detect(
            osName = "Mac OS X",
            osArch = "aarch64",
            jpackageAppPath = null,
            conveyorAppDir = null,
            processCommand = "/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home/bin/java",
            codeSourcePath = "/Users/dev/YamSync/desktopApp/build/libs/desktopApp.jar",
        )
        assertNull(macDev)

        val linuxDeb = DesktopUpdateEnvironment.detect(
            osName = "Linux",
            osArch = "amd64",
            jpackageAppPath = "/opt/yamsync/bin/yamsync",
            conveyorAppDir = null,
            processCommand = "/opt/yamsync/bin/yamsync",
            codeSourcePath = null,
            hasCommand = { it == "dpkg" || it == "dpkg-deb" },
        )
        val linuxTarget = assertIs<DesktopUpdateTarget.LinuxDeb>(linuxDeb)
        assertEquals(DesktopArch.X64, linuxTarget.arch)
        assertEquals("/opt/yamsync/bin/yamsync", linuxTarget.executablePath)

        val linuxArchDistro = DesktopUpdateEnvironment.detect(
            osName = "Linux",
            osArch = "amd64",
            jpackageAppPath = "/opt/yamsync/bin/yamsync",
            conveyorAppDir = null,
            processCommand = "/opt/yamsync/bin/yamsync",
            codeSourcePath = null,
            hasCommand = { false },
        )
        assertNull(linuxArchDistro)

        val linuxDev = DesktopUpdateEnvironment.detect(
            osName = "Linux",
            osArch = "amd64",
            jpackageAppPath = null,
            conveyorAppDir = null,
            processCommand = "/usr/lib/jvm/java-21/bin/java",
            codeSourcePath = null,
            hasCommand = { true },
        )
        assertNull(linuxDev)
    }

    @Test
    fun detectsMacAppTranslocationAndReadOnlyVolumes() {
        assertTrue(
            DesktopUpdateEnvironment.isMacAppTranslocatedOrReadOnlyVolume(
                "/private/var/folders/ab/cd/T/AppTranslocation/1234/d/yamsync.app"
            )
        )
        assertTrue(
            DesktopUpdateEnvironment.isMacAppTranslocatedOrReadOnlyVolume("/Volumes/YamSync/yamsync.app")
        )
        assertFalse(
            DesktopUpdateEnvironment.isMacAppTranslocatedOrReadOnlyVolume("/Applications/yamsync.app")
        )
    }

    @Test
    fun parsesMacXmlInfoPlistAndLinuxDpkgDebMetadata() {
        val plist = """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
            <plist version="1.0">
            <dict>
                <key>CFBundleIdentifier</key>
                <string>io.github.audiz.yamsync</string>
                <key>CFBundleShortVersionString</key>
                <string>1.4.2</string>
            </dict>
            </plist>
        """.trimIndent()

        assertEquals("io.github.audiz.yamsync", DesktopPackageVerifiers.parseXmlPlistString(plist, "CFBundleIdentifier"))
        assertEquals("1.4.2", DesktopPackageVerifiers.parseXmlPlistString(plist, "CFBundleShortVersionString"))
        assertNull(DesktopPackageVerifiers.parseXmlPlistString(plist, "MissingKey"))

        val dpkgOutput = """
            Package: yamsync
            Version: 1:1.4.2-1
            Architecture: amd64
        """.trimIndent()
        val fields = DesktopPackageVerifiers.parseDpkgDebFields(dpkgOutput)
        assertEquals("yamsync", fields["Package"])
        assertEquals("1.4.2", DesktopPackageVerifiers.normalizeDebianVersion(fields["Version"]!!))
        assertTrue(DesktopPackageVerifiers.matchesLinuxArchitecture(fields["Architecture"]!!, DesktopArch.X64))
        assertFalse(DesktopPackageVerifiers.matchesLinuxArchitecture(fields["Architecture"]!!, DesktopArch.ARM64))
        assertTrue(DesktopPackageVerifiers.matchesLinuxArchitecture("all", DesktopArch.ARM64))
    }

    @Test
    fun validatesMagicHeadersForMsiExeZipAndDeb() {
        val tempDir = Files.createTempDirectory("yamsync-verify-test").toFile()
        try {
            val msi = File(tempDir, "yamsync-1.4.2.msi").apply {
                writeBytes(byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(), 0xA1.toByte(), 0xB1.toByte(), 0x1A, 0xE1.toByte(), 0x00))
            }
            val badMsi = File(tempDir, "bad.msi").apply { writeBytes("<html>error</html>".encodeToByteArray()) }
            val exe = File(tempDir, "yamsync-1.4.2.exe").apply { writeBytes(byteArrayOf(0x4D, 0x5A, 0x90.toByte(), 0x00)) }
            val zip = File(tempDir, "yamsync-1.4.2-mac-aarch64.zip").apply { writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14)) }
            val deb = File(tempDir, "yamsync_1.4.2_amd64.deb").apply { writeBytes("!<arch>\ndebian-binary".encodeToByteArray()) }

            assertTrue(DesktopPackageVerifiers.verifyWindowsPackage(msi, msi.name).isSuccess)
            assertTrue(DesktopPackageVerifiers.verifyWindowsPackage(badMsi, badMsi.name).isFailure)
            assertTrue(DesktopPackageVerifiers.verifyWindowsPackage(exe, exe.name).isSuccess)
            assertTrue(DesktopPackageVerifiers.verifyZipHeader(zip).isSuccess)
            assertTrue(DesktopPackageVerifiers.verifyZipHeader(badMsi).isFailure)
            assertTrue(DesktopPackageVerifiers.verifyDebHeader(deb).isSuccess)
            assertTrue(DesktopPackageVerifiers.verifyDebHeader(zip).isFailure)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun cleansUpStaleDesktopUpdatesWhileKeepingCurrentTargetVersion() {
        val tempDir = Files.createTempDirectory("yamsync-cleanup-test").toFile()
        try {
            val staleDeb = File(tempDir, "yamsync_1.4.1_amd64.deb").apply { writeText("old") }
            val sameDeb = File(tempDir, "yamsync_1.4.2_amd64.deb").apply { writeText("current") }
            val newerDeb = File(tempDir, "yamsync_1.4.3_amd64.deb").apply { writeText("newer") }
            val otherNewerMsi = File(tempDir, "yamsync-1.4.4.msi").apply { writeText("other") }
            val partFile = File(tempDir, "yamsync_1.4.3_amd64.deb.part").apply { writeText("partial") }
            val script = File(tempDir, MacOsUpdateStrategy.APPLY_SCRIPT_NAME).apply { writeText("#!/bin/sh") }
            val staleStaging = File(tempDir, "${MacOsUpdateStrategy.STAGING_DIR_PREFIX}1.4.2").apply {
                mkdirs()
                File(this, "dummy").writeText("x")
            }
            val keepStaging = File(tempDir, "${MacOsUpdateStrategy.STAGING_DIR_PREFIX}1.4.3").apply {
                mkdirs()
                File(this, "dummy").writeText("x")
            }

            cleanupStaleDesktopUpdates(
                updatesDir = tempDir,
                currentVersion = "1.4.2",
                keepVersion = "1.4.3",
            )

            assertFalse(staleDeb.exists())
            assertFalse(sameDeb.exists())
            assertTrue(newerDeb.exists())
            assertFalse(otherNewerMsi.exists())
            assertFalse(partFile.exists())
            assertFalse(script.exists())
            assertFalse(staleStaging.exists())
            assertTrue(keepStaging.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
