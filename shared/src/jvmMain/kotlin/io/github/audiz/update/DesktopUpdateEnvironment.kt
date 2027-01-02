package io.github.audiz.update

import java.io.File

internal sealed interface DesktopUpdateTarget {
    val os: DesktopOs
    val arch: DesktopArch

    data class Windows(
        override val arch: DesktopArch,
        val executablePath: String,
    ) : DesktopUpdateTarget {
        override val os: DesktopOs = DesktopOs.WINDOWS
    }

    data class MacOs(
        override val arch: DesktopArch,
        val appBundlePath: String,
    ) : DesktopUpdateTarget {
        override val os: DesktopOs = DesktopOs.MACOS
    }

    data class LinuxDeb(
        override val arch: DesktopArch,
        val executablePath: String,
    ) : DesktopUpdateTarget {
        override val os: DesktopOs = DesktopOs.LINUX
    }
}

internal object DesktopUpdateEnvironment {

    fun detect(
        osName: String = System.getProperty("os.name").orEmpty(),
        osArch: String = System.getProperty("os.arch").orEmpty(),
        jpackageAppPath: String? = System.getProperty("jpackage.app-path"),
        conveyorAppDir: String? = System.getProperty("app.dir"),
        processCommand: String? = runCatching { ProcessHandle.current().info().command().orElse(null) }.getOrNull(),
        codeSourcePath: String? = resolveOwnCodeSourcePath(),
        hasCommand: (String) -> Boolean = { findExecutable(it) != null },
    ): DesktopUpdateTarget? {
        val os = parseDesktopOs(osName) ?: return null
        val arch = parseDesktopArch(osArch) ?: return null
        return when (os) {
            DesktopOs.WINDOWS -> {
                val exePath = jpackageAppPath?.trim()?.takeIf { it.isNotEmpty() }
                    ?: processCommand?.trim()?.takeIf(::isWindowsAppExecutable)
                    ?: return null
                DesktopUpdateTarget.Windows(arch = arch, executablePath = exePath)
            }
            DesktopOs.MACOS -> {
                val bundlePath = resolveMacAppBundlePath(
                    listOfNotNull(jpackageAppPath, processCommand, conveyorAppDir, codeSourcePath)
                ) ?: return null
                DesktopUpdateTarget.MacOs(arch = arch, appBundlePath = bundlePath)
            }
            DesktopOs.LINUX -> {
                val execPath = jpackageAppPath?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                if (!hasCommand("dpkg") || !hasCommand("dpkg-deb")) return null
                DesktopUpdateTarget.LinuxDeb(arch = arch, executablePath = execPath)
            }
        }
    }

    fun resolveMacAppBundlePath(candidates: List<String>): String? {
        for (raw in candidates) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            val normalized = trimmed.replace('\\', '/').trimEnd('/')
            val contentsMarker = ".app/Contents/"
            val idx = normalized.indexOf(contentsMarker, ignoreCase = true)
            if (idx >= 0) {
                val bundle = normalized.substring(0, idx + 4)
                if (bundle.length > 4) return bundle
            }
            if (normalized.endsWith(".app/Contents", ignoreCase = true)) {
                val bundle = normalized.substring(0, normalized.length - "/Contents".length)
                if (bundle.length > 4) return bundle
            }
            if (normalized.endsWith(".app", ignoreCase = true) && normalized.length > 4) {
                return normalized
            }
        }
        return null
    }

    fun isMacAppTranslocatedOrReadOnlyVolume(appBundlePath: String): Boolean {
        val normalized = appBundlePath.replace('\\', '/')
        return normalized.contains("/AppTranslocation/", ignoreCase = true) ||
            normalized.startsWith("/Volumes/", ignoreCase = true)
    }

    fun resolveUpdatesDir(os: DesktopOs): File {
        val userHome = System.getProperty("user.home")?.takeIf { it.isNotBlank() } ?: "."
        return when (os) {
            DesktopOs.WINDOWS -> {
                val localAppData = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }
                if (localAppData != null) {
                    File(localAppData, "YamSync\\updates")
                } else {
                    File(userHome, ".yamsync\\updates")
                }
            }
            DesktopOs.MACOS -> {
                File(userHome, "Library/Caches/io.github.audiz.yamsync/updates")
            }
            DesktopOs.LINUX -> {
                val xdgCache = System.getenv("XDG_CACHE_HOME")?.takeIf { it.isNotBlank() }
                if (xdgCache != null) {
                    File(xdgCache, "yamsync/updates")
                } else {
                    File(userHome, ".cache/yamsync/updates")
                }
            }
        }
    }

    fun findExecutable(name: String, extraPaths: List<String> = emptyList()): String? {
        for (candidate in extraPaths) {
            val file = File(candidate)
            if (file.isFile && file.canExecute()) return file.absolutePath
        }
        val standardDirs = listOf("/usr/bin", "/bin", "/usr/local/bin", "/usr/sbin", "/sbin")
        for (dir in standardDirs) {
            val file = File(dir, name)
            if (file.isFile && file.canExecute()) return file.absolutePath
        }
        val pathEnv = System.getenv("PATH").orEmpty()
        for (entry in pathEnv.split(File.pathSeparatorChar)) {
            if (entry.isBlank()) continue
            val file = File(entry, name)
            if (file.isFile && file.canExecute()) return file.absolutePath
        }
        return null
    }

    private fun isWindowsAppExecutable(path: String): Boolean {
        val fileName = path.substringAfterLast('\\').substringAfterLast('/').lowercase()
        return fileName == "yamsync.exe"
    }

    private fun resolveOwnCodeSourcePath(): String? = runCatching {
        DesktopUpdateEnvironment::class.java.protectionDomain?.codeSource?.location?.toURI()?.let(::File)?.absolutePath
    }.getOrNull()
}
