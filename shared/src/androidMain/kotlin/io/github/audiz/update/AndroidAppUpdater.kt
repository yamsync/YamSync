package io.github.audiz.update

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import io.github.audiz.AppContextHolder
import io.github.audiz.DispatcherIO
import io.github.audiz.currentTimeMillis
import io.github.audiz.network.ProxySettings
import io.github.audiz.network.createPlatformHttpClient
import io.github.audiz.util.AppLogger
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.contentLength
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

internal class AndroidAppUpdater(
    private val proxyProvider: () -> ProxySettings? = { null },
) : PlatformAppUpdater {

    override val isInAppUpdateSupported: Boolean = true

    override fun canInstallPackages(): Boolean {
        val context = runCatching { AppContextHolder.appContext }.getOrNull() ?: return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            context.packageManager.canRequestPackageInstalls()
    }

    override suspend fun downloadAndVerifyApk(
        releaseApiUrl: String,
        currentVersion: String,
        onStage: (UpdateDownloadProgress) -> Unit,
    ): Result<DownloadedUpdate> {
        val callerContext = coroutineContext.minusKey(Job)
        suspend fun notifyStage(stage: UpdateDownloadProgress) {
            withContext(callerContext) { onStage(stage) }
        }

        notifyStage(UpdateDownloadProgress.Checking)

        return withContext(DispatcherIO) {
            val context = runCatching { AppContextHolder.appContext }.getOrNull()
                ?: return@withContext Result.failure(
                    InAppUpdateException("Контекст приложения недоступен.", canRetry = false)
                )
            val verifier = AndroidApkVerifier(context)
            val activeProxy = proxyProvider()?.takeIf { it.appliesToExternal() }
            val client = createPlatformHttpClient(activeProxy) {
                followRedirects = true
                expectSuccess = false
                install(HttpTimeout) {
                    connectTimeoutMillis = CONNECT_TIMEOUT_MS
                    socketTimeoutMillis = SOCKET_TIMEOUT_MS
                }
            }

            var partFile: File? = null
            var finalized = false
            try {
                val releaseResponse = client.get(releaseApiUrl) {
                    header("Accept", "application/vnd.github+json")
                    header("User-Agent", USER_AGENT)
                    timeout { requestTimeoutMillis = METADATA_TIMEOUT_MS }
                }
                if (!releaseResponse.status.isSuccess()) {
                    return@withContext Result.failure(
                        InAppUpdateException("GitHub вернул ошибку (HTTP ${releaseResponse.status.value}).")
                    )
                }

                val release = parseGitHubReleaseDetails(releaseResponse.bodyAsText())
                    ?: return@withContext Result.failure(
                        InAppUpdateException("Не удалось разобрать описание релиза GitHub.")
                    )

                if (!UpdateManager.isNewer(release.version, currentVersion)) {
                    return@withContext Result.failure(
                        InAppUpdateException(
                            message = "Установлена актуальная версия приложения.",
                            canRetry = false,
                            fallbackToBrowser = false,
                        )
                    )
                }

                val asset = selectAndroidApkAsset(
                    assets = release.assets,
                    supportedAbis = Build.SUPPORTED_ABIS?.toList().orEmpty(),
                ) ?: return@withContext Result.failure(
                    InAppUpdateException(
                        message = "В релизе v${release.version} не найден проверенный APK для этого устройства.",
                        canRetry = false,
                        fallbackToBrowser = true,
                    )
                )
                val expectedSha256 = asset.sha256Hex?.lowercase()
                    ?: return@withContext Result.failure(
                        InAppUpdateException(
                            message = "В описании релиза отсутствует контрольная сумма SHA-256.",
                            canRetry = false,
                            fallbackToBrowser = true,
                        )
                    )

                val updatesDir = File(context.cacheDir, UPDATES_DIR_NAME).apply { mkdirs() }
                val finalFile = File(updatesDir, apkFileName(release.version))

                if (finalFile.isFile && finalFile.length() == asset.sizeBytes) {
                    notifyStage(UpdateDownloadProgress.Verifying(release.version))
                    val cachedSha = computeFileSha256(finalFile)
                    if (cachedSha.equals(expectedSha256, ignoreCase = true)) {
                        val verifyResult = verifier.verify(finalFile)
                        if (verifyResult.isSuccess) {
                            return@withContext Result.success(
                                DownloadedUpdate(
                                    version = release.version,
                                    filePath = finalFile.absolutePath,
                                    sizeBytes = asset.sizeBytes,
                                )
                            )
                        }
                        runCatching { finalFile.delete() }
                        val typedError = verifyResult.exceptionOrNull() as? InAppUpdateException
                        if (typedError != null && !typedError.canRetry) {
                            return@withContext Result.failure(typedError)
                        }
                    } else {
                        runCatching { finalFile.delete() }
                    }
                }

                val tempFile = File(updatesDir, "${apkFileName(release.version)}$PART_SUFFIX")
                partFile = tempFile
                runCatching { tempFile.delete() }

                val downloadedSha = client.prepareGet(asset.downloadUrl) {
                    header("User-Agent", USER_AGENT)
                }.execute { response ->
                    if (!response.status.isSuccess()) {
                        throw InAppUpdateException("Ошибка загрузки APK (HTTP ${response.status.value}).")
                    }
                    if (!response.call.request.url.protocol.name.equals("https", ignoreCase = true)) {
                        throw InAppUpdateException("Загрузка отклонена: небезопасное соединение.")
                    }
                    val reportedLength = response.contentLength()
                    if (reportedLength != null && reportedLength > 0L && reportedLength != asset.sizeBytes) {
                        throw InAppUpdateException("Размер файла на сервере не совпадает с релизом.")
                    }

                    notifyStage(
                        UpdateDownloadProgress.Downloading(
                            version = release.version,
                            percent = 0,
                            bytesDownloaded = 0L,
                            totalBytes = asset.sizeBytes,
                        )
                    )

                    val channel = response.bodyAsChannel()
                    val digest = MessageDigest.getInstance("SHA-256")
                    val buffer = ByteArray(STREAM_BUFFER_SIZE)
                    var bytesRead = 0L
                    var lastPercent = 0
                    var lastProgressAt = currentTimeMillis()

                    FileOutputStream(tempFile).use { output ->
                        while (!channel.isClosedForRead) {
                            coroutineContext.ensureActive()
                            val read = channel.readAvailable(buffer, 0, buffer.size)
                            if (read < 0) break
                            if (read == 0) continue

                            bytesRead += read
                            if (bytesRead > asset.sizeBytes) {
                                throw InAppUpdateException("Размер загружаемого APK превысил ожидаемый.")
                            }

                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)

                            val percent = ((bytesRead * 100L) / asset.sizeBytes).toInt().coerceIn(0, 100)
                            val now = currentTimeMillis()
                            if (percent != lastPercent || now - lastProgressAt >= PROGRESS_THROTTLE_MS) {
                                lastPercent = percent
                                lastProgressAt = now
                                notifyStage(
                                    UpdateDownloadProgress.Downloading(
                                        version = release.version,
                                        percent = percent,
                                        bytesDownloaded = bytesRead,
                                        totalBytes = asset.sizeBytes,
                                    )
                                )
                            }
                        }
                        output.flush()
                    }

                    if (bytesRead != asset.sizeBytes) {
                        throw InAppUpdateException("Загрузка прервалась не полностью. Попробуйте ещё раз.")
                    }
                    digest.digest().toHexLower()
                }

                notifyStage(UpdateDownloadProgress.Verifying(release.version))
                if (!downloadedSha.equals(expectedSha256, ignoreCase = true)) {
                    throw InAppUpdateException("Контрольная сумма APK не совпала. Попробуйте загрузить ещё раз.")
                }

                verifier.verify(tempFile).getOrThrow()
                moveFileAtomically(tempFile, finalFile)
                finalized = true
                pruneOtherCachedFiles(updatesDir, keepFileName = finalFile.name)

                Result.success(
                    DownloadedUpdate(
                        version = release.version,
                        filePath = finalFile.absolutePath,
                        sizeBytes = asset.sizeBytes,
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: InAppUpdateException) {
                AppLogger.w(TAG, "Ошибка обновления: ${e.message}")
                Result.failure(e)
            } catch (e: Exception) {
                AppLogger.e(TAG, "Ошибка загрузки обновления: ${e.message}", e)
                Result.failure(
                    InAppUpdateException(
                        message = "Не удалось загрузить обновление: ${e.message ?: "ошибка сети"}",
                        canRetry = true,
                        fallbackToBrowser = true,
                        cause = e,
                    )
                )
            } finally {
                if (!finalized) {
                    runCatching { partFile?.delete() }
                }
                client.close()
            }
        }
    }

    override fun launchInstaller(filePath: String): Result<Unit> {
        val context = runCatching { AppContextHolder.appContext }.getOrNull()
            ?: return Result.failure(InAppUpdateException("Контекст приложения недоступен.", canRetry = false))
        val apkFile = File(filePath)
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
            Result.success(Unit)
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
            if (file.name.endsWith(PART_SUFFIX)) {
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

    private fun pruneOtherCachedFiles(updatesDir: File, keepFileName: String) {
        updatesDir.listFiles().orEmpty().forEach { file ->
            if (file.isFile && file.name != keepFileName) {
                runCatching { file.delete() }
            }
        }
    }

    private suspend fun computeFileSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(STREAM_BUFFER_SIZE)
        FileInputStream(file).use { input ->
            while (true) {
                coroutineContext.ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHexLower()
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

    private fun ByteArray.toHexLower(): String = buildString(size * 2) {
        for (b in this@toHexLower) {
            val v = b.toInt() and 0xFF
            append(HEX_CHARS[v ushr 4])
            append(HEX_CHARS[v and 0x0F])
        }
    }

    private companion object {
        const val TAG = "AndroidAppUpdater"
        const val USER_AGENT = "YamSync"
        const val UPDATES_DIR_NAME = "updates"
        const val PART_SUFFIX = ".part"
        const val APK_MIME_TYPE = "application/vnd.android.package-archive"
        const val STREAM_BUFFER_SIZE = 64 * 1024
        const val METADATA_TIMEOUT_MS = 12_000L
        const val CONNECT_TIMEOUT_MS = 15_000L
        const val SOCKET_TIMEOUT_MS = 30_000L
        const val PROGRESS_THROTTLE_MS = 150L
        const val HEX_CHARS = "0123456789abcdef"
    }
}
