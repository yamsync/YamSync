package io.github.audiz.update

import io.github.audiz.core.BuildInfo
import io.github.audiz.network.ProxySettings
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal class DesktopAppUpdater(
    proxyProvider: () -> ProxySettings? = { null },
    private val strategy: DesktopUpdateStrategy? = createStrategy(DesktopUpdateEnvironment.detect()),
    private val updatesDirProvider: (DesktopOs) -> File = DesktopUpdateEnvironment::resolveUpdatesDir,
    private val currentVersion: String = BuildInfo.APP_VERSION,
) : PlatformAppUpdater {

    private val downloader = ReleasePackageDownloader(
        proxyProvider = proxyProvider,
        moveFile = ::moveFileAtomically,
        loggerTag = TAG,
    )

    override val isInAppUpdateSupported: Boolean
        get() = strategy != null

    override val installingHint: String?
        get() = strategy?.installingHint

    override val isInstallCancellable: Boolean
        get() = strategy?.isInstallCancellable ?: false

    override fun canInstallPackages(): Boolean = strategy != null

    override suspend fun downloadAndVerifyPackage(
        releaseApiUrl: String,
        currentVersion: String,
        onStage: (UpdateDownloadProgress) -> Unit,
    ): Result<DownloadedUpdate> {
        val activeStrategy = strategy ?: return UnsupportedPlatformAppUpdater.downloadAndVerifyPackage(
            releaseApiUrl = releaseApiUrl,
            currentVersion = currentVersion,
            onStage = onStage,
        )
        val updatesDir = updatesDirProvider(activeStrategy.target.os)
        return downloader.downloadAndVerify(
            releaseApiUrl = releaseApiUrl,
            currentVersion = currentVersion,
            updatesDir = updatesDir,
            selectAsset = { release ->
                val asset = selectDesktopPackageAsset(
                    assets = release.assets,
                    os = activeStrategy.target.os,
                    arch = activeStrategy.target.arch,
                )
                if (asset != null) {
                    Result.success(asset)
                } else {
                    Result.failure(
                        InAppUpdateException(
                            message = "В релизе v${release.version} не найден проверенный установочный пакет для этой платформы.",
                            canRetry = false,
                            fallbackToBrowser = true,
                        )
                    )
                }
            },
            targetFileName = { _, asset -> asset.name },
            verifyPackage = { file, release, asset ->
                activeStrategy.verifyPackage(file, release, asset, currentVersion, updatesDir)
            },
            preflightCheck = activeStrategy::preflightCheck,
            onStage = onStage,
        )
    }

    override suspend fun installPackage(update: DownloadedUpdate): Result<UpdateInstallResult> {
        val activeStrategy = strategy ?: return UnsupportedPlatformAppUpdater.installPackage(update)
        val updatesDir = updatesDirProvider(activeStrategy.target.os)
        return activeStrategy.installPackage(update, updatesDir)
    }

    override fun restartApplication(): Result<Unit> {
        val activeStrategy = strategy ?: return super.restartApplication()
        return activeStrategy.restartApplication()
    }

    override fun cleanupStaleUpdates(keepVersion: String?) {
        val activeStrategy = strategy ?: return
        val updatesDir = updatesDirProvider(activeStrategy.target.os)
        cleanupStaleDesktopUpdates(
            updatesDir = updatesDir,
            currentVersion = currentVersion,
            keepVersion = keepVersion,
        )
    }

    private fun moveFileAtomically(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
            return
        } catch (_: Exception) {
            try {
                Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                return
            } catch (_: Exception) {
            }
        }
        if (target.exists() && !target.delete()) {
            throw InAppUpdateException("Не удалось заменить временный файл обновления.")
        }
        if (!source.renameTo(target)) {
            throw InAppUpdateException("Не удалось сохранить проверенный файл обновления.")
        }
    }

    internal companion object {
        private const val TAG = "DesktopAppUpdater"

        fun createStrategy(target: DesktopUpdateTarget?): DesktopUpdateStrategy? = when (target) {
            null -> null
            is DesktopUpdateTarget.Windows -> WindowsUpdateStrategy(target)
            is DesktopUpdateTarget.MacOs -> MacOsUpdateStrategy(target)
            is DesktopUpdateTarget.LinuxDeb -> LinuxDebUpdateStrategy(target)
        }
    }
}

internal fun cleanupStaleDesktopUpdates(
    updatesDir: File,
    currentVersion: String,
    keepVersion: String? = null,
) {
    if (!updatesDir.isDirectory) return
    val normalizedKeep = keepVersion?.trim()?.removePrefix("v")?.removePrefix("V")?.takeIf { it.isNotEmpty() }

    updatesDir.listFiles().orEmpty().forEach { entry ->
        if (entry.isDirectory) {
            if (entry.name.startsWith(MacOsUpdateStrategy.STAGING_DIR_PREFIX)) {
                val stagedVersion = entry.name.removePrefix(MacOsUpdateStrategy.STAGING_DIR_PREFIX)
                val shouldKeep = normalizedKeep != null &&
                    stagedVersion == normalizedKeep &&
                    UpdateManager.isNewer(stagedVersion, currentVersion)
                if (!shouldKeep) {
                    runCatching { entry.deleteRecursively() }
                }
            }
            return@forEach
        }
        if (!entry.isFile) return@forEach

        val name = entry.name
        if (name.endsWith(ReleasePackageDownloader.PART_SUFFIX) ||
            name == MacOsUpdateStrategy.APPLY_SCRIPT_NAME
        ) {
            runCatching { entry.delete() }
            return@forEach
        }

        val lower = name.lowercase()
        val isPackageFile = lower.endsWith(".msi") ||
            lower.endsWith(".exe") ||
            lower.endsWith(".deb") ||
            lower.endsWith(".zip")
        if (!isPackageFile) return@forEach

        val fileVersion = extractVersionFromPackageName(name)
        val isStale = fileVersion == null || !UpdateManager.isNewer(fileVersion, currentVersion)
        val isOtherVersion = normalizedKeep != null && fileVersion != normalizedKeep
        if (isStale || isOtherVersion) {
            runCatching { entry.delete() }
        }
    }
}
