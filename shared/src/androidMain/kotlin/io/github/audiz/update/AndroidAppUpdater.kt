package io.github.audiz.update

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import io.github.audiz.AppContextHolder
import io.github.audiz.network.ProxySettings
import io.github.audiz.util.AppLogger
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal class AndroidAppUpdater(
    proxyProvider: () -> ProxySettings? = { null },
) : PlatformAppUpdater {

    private val downloader = ReleasePackageDownloader(
        proxyProvider = proxyProvider,
        moveFile = ::moveFileAtomically,
        loggerTag = TAG,
    )

    override val isInAppUpdateSupported: Boolean = true

    override fun canInstallPackages(): Boolean {
        val context = runCatching { AppContextHolder.appContext }.getOrNull() ?: return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            context.packageManager.canRequestPackageInstalls()
    }

    override suspend fun downloadAndVerifyPackage(
        releaseApiUrl: String,
        currentVersion: String,
        onStage: (UpdateDownloadProgress) -> Unit,
    ): Result<DownloadedUpdate> {
        val context = runCatching { AppContextHolder.appContext }.getOrNull()
            ?: return Result.failure(
                InAppUpdateException("Контекст приложения недоступен.", canRetry = false)
            )
        val verifier = AndroidApkVerifier(context)
        val updatesDir = File(context.cacheDir, UPDATES_DIR_NAME)

        return downloader.downloadAndVerify(
            releaseApiUrl = releaseApiUrl,
            currentVersion = currentVersion,
            updatesDir = updatesDir,
            selectAsset = { release ->
                val asset = selectAndroidApkAsset(
                    assets = release.assets,
                    supportedAbis = Build.SUPPORTED_ABIS?.toList().orEmpty(),
                )
                if (asset != null) {
                    Result.success(asset)
                } else {
                    Result.failure(
                        InAppUpdateException(
                            message = "В релизе v${release.version} не найден проверенный APK для этого устройства.",
                            canRetry = false,
                            fallbackToBrowser = true,
                        )
                    )
                }
            },
            targetFileName = { version, _ -> apkFileName(version) },
            verifyPackage = { file, _, _ -> verifier.verify(file) },
            onStage = onStage,
        )
    }

    override suspend fun installPackage(update: DownloadedUpdate): Result<UpdateInstallResult> {
        val context = runCatching { AppContextHolder.appContext }.getOrNull()
            ?: return Result.failure(InAppUpdateException("Контекст приложения недоступен.", canRetry = false))
        val apkFile = File(update.filePath)
        if (!apkFile.isFile) {
            return Result.failure(InAppUpdateException("Файл обновления не найден. Попробуйте скачать ещё раз."))
        }
        if (!canInstallPackages()) {
            return Result.failure(InAppUpdateException("Не выдано разрешение на установку обновлений."))
        }

        return try {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile,
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, APK_MIME_TYPE)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            Result.success(UpdateInstallResult.LaunchedExternalInstaller)
        } catch (e: ActivityNotFoundException) {
            AppLogger.e(TAG, "Системный установщик не найден: ${e.message}", e)
            Result.failure(
                InAppUpdateException(
                    message = "На устройстве не найден установщик пакетов. Скачайте APK с GitHub вручную.",
                    canRetry = false,
                    fallbackToBrowser = true,
                    cause = e,
                )
            )
        } catch (e: Exception) {
            AppLogger.e(TAG, "Не удалось запустить установщик: ${e.message}", e)
            Result.failure(
                InAppUpdateException(
                    message = "Не удалось открыть установщик: ${e.message ?: "неизвестная ошибка"}",
                    canRetry = true,
                    fallbackToBrowser = true,
                    cause = e,
                )
            )
        }
    }

    override fun cleanupStaleUpdates(keepVersion: String?) {
        val context = runCatching { AppContextHolder.appContext }.getOrNull() ?: return
        val updatesDir = File(context.cacheDir, UPDATES_DIR_NAME)
        if (!updatesDir.isDirectory) return

        val verifier = AndroidApkVerifier(context)
        val installedVersionCode = verifier.getInstalledVersionCode()
        val keepFileName = keepVersion?.takeIf { it.isNotBlank() }?.let(::apkFileName)

        updatesDir.listFiles().orEmpty().forEach { file ->
            if (!file.isFile) return@forEach
            if (file.name.endsWith(ReleasePackageDownloader.PART_SUFFIX)) {
                runCatching { file.delete() }
                return@forEach
            }
            if (!file.name.endsWith(".apk")) return@forEach

            val archiveVersionCode = verifier.getArchiveVersionCode(file)
            val isStaleVersion = archiveVersionCode == null ||
                (installedVersionCode != null && archiveVersionCode <= installedVersionCode)
            val isOtherVersion = keepFileName != null && file.name != keepFileName
            if (isStaleVersion || isOtherVersion) {
                runCatching { file.delete() }
            }
        }
    }

    private fun moveFileAtomically(source: File, target: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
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
        }
        if (target.exists() && !target.delete()) {
            throw InAppUpdateException("Не удалось заменить временный файл обновления.")
        }
        if (!source.renameTo(target)) {
            throw InAppUpdateException("Не удалось сохранить проверенный файл обновления.")
        }
    }

    private fun apkFileName(version: String): String {
        val sanitized = version.replace(Regex("[^0-9A-Za-z._-]"), "_")
        return "yamsync-$sanitized.apk"
    }

    private companion object {
        const val TAG = "AndroidAppUpdater"
        const val UPDATES_DIR_NAME = "updates"
        const val APK_MIME_TYPE = "application/vnd.android.package-archive"
    }
}
