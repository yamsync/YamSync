package io.github.audiz.update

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
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

internal class ReleasePackageDownloader(
    private val proxyProvider: () -> ProxySettings?,
    private val moveFile: (source: File, target: File) -> Unit,
    private val loggerTag: String,
) {
    suspend fun downloadAndVerify(
        releaseApiUrl: String,
        currentVersion: String,
        updatesDir: File,
        selectAsset: (UpdateReleaseDetails) -> Result<UpdateAssetInfo>,
        targetFileName: (version: String, asset: UpdateAssetInfo) -> String,
        verifyPackage: suspend (file: File, release: UpdateReleaseDetails, asset: UpdateAssetInfo) -> Result<Unit>,
        preflightCheck: suspend () -> Result<Unit> = { Result.success(Unit) },
        onStage: (UpdateDownloadProgress) -> Unit,
    ): Result<DownloadedUpdate> {
        val callerContext = coroutineContext.minusKey(Job)
        suspend fun notifyStage(stage: UpdateDownloadProgress) {
            withContext(callerContext) { onStage(stage) }
        }

        notifyStage(UpdateDownloadProgress.Checking)

        return withContext(DispatcherIO) {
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

                val asset = selectAsset(release).getOrElse { error ->
                    return@withContext Result.failure(error)
                }
                val expectedSha256 = asset.sha256Hex?.lowercase()
                    ?: return@withContext Result.failure(
                        InAppUpdateException(
                            message = "В описании релиза отсутствует контрольная сумма SHA-256.",
                            canRetry = false,
                            fallbackToBrowser = true,
                        )
                    )

                preflightCheck().getOrElse { error ->
                    return@withContext Result.failure(error)
                }

                if (!updatesDir.exists() && !updatesDir.mkdirs() && !updatesDir.isDirectory) {
                    return@withContext Result.failure(
                        InAppUpdateException(
                            message = "Не удалось подготовить каталог кэша обновлений.",
                            canRetry = true,
                            fallbackToBrowser = true,
                        )
                    )
                }

                val fileName = sanitizeFileName(targetFileName(release.version, asset))
                val finalFile = File(updatesDir, fileName)

                if (finalFile.isFile && finalFile.length() == asset.sizeBytes) {
                    notifyStage(UpdateDownloadProgress.Verifying(release.version))
                    val cachedSha = computeFileSha256(finalFile)
                    if (cachedSha.equals(expectedSha256, ignoreCase = true)) {
                        val verifyResult = verifyPackage(finalFile, release, asset)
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

                val tempFile = File(updatesDir, "$fileName$PART_SUFFIX")
                partFile = tempFile
                runCatching { tempFile.delete() }

                val downloadedSha = client.prepareGet(asset.downloadUrl) {
                    header("User-Agent", USER_AGENT)
                }.execute { response ->
                    if (!response.status.isSuccess()) {
                        throw InAppUpdateException("Ошибка загрузки обновления (HTTP ${response.status.value}).")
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
                                throw InAppUpdateException("Размер загружаемого файла превысил ожидаемый.")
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
                    throw InAppUpdateException("Контрольная сумма файла не совпала. Попробуйте загрузить ещё раз.")
                }

                verifyPackage(tempFile, release, asset).getOrThrow()
                moveFile(tempFile, finalFile)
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
                AppLogger.w(loggerTag, "Ошибка обновления: ${e.message}")
                Result.failure(e)
            } catch (e: Exception) {
                AppLogger.e(loggerTag, "Ошибка загрузки обновления: ${e.message}", e)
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

    private fun sanitizeFileName(raw: String): String =
        raw.replace(Regex("[^0-9A-Za-z._-]"), "_")

    private fun ByteArray.toHexLower(): String = buildString(size * 2) {
        for (b in this@toHexLower) {
            val v = b.toInt() and 0xFF
            append(HEX_CHARS[v ushr 4])
            append(HEX_CHARS[v and 0x0F])
        }
    }

    internal companion object {
        const val PART_SUFFIX = ".part"
        private const val USER_AGENT = "YamSync"
        private const val STREAM_BUFFER_SIZE = 64 * 1024
        private const val METADATA_TIMEOUT_MS = 12_000L
        private const val CONNECT_TIMEOUT_MS = 15_000L
        private const val SOCKET_TIMEOUT_MS = 30_000L
        private const val PROGRESS_THROTTLE_MS = 150L
        private const val HEX_CHARS = "0123456789abcdef"
    }
}
