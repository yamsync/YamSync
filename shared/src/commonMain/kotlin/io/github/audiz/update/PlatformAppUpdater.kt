package io.github.audiz.update

import io.github.audiz.network.ProxySettings

data class DownloadedUpdate(
    val version: String,
    val filePath: String,
    val sizeBytes: Long,
)

sealed interface UpdateDownloadProgress {
    data object Checking : UpdateDownloadProgress
    data class Downloading(
        val version: String,
        val percent: Int,
        val bytesDownloaded: Long,
        val totalBytes: Long,
    ) : UpdateDownloadProgress
    data class Verifying(val version: String) : UpdateDownloadProgress
}

class InAppUpdateException(
    override val message: String,
    val canRetry: Boolean = true,
    val fallbackToBrowser: Boolean = true,
    cause: Throwable? = null,
) : Exception(message, cause)

interface PlatformAppUpdater {
    val isInAppUpdateSupported: Boolean

    fun canInstallPackages(): Boolean

    suspend fun downloadAndVerifyApk(
        releaseApiUrl: String,
        currentVersion: String,
        onStage: (UpdateDownloadProgress) -> Unit,
    ): Result<DownloadedUpdate>

    fun launchInstaller(filePath: String): Result<Unit>

    fun cleanupStaleUpdates(keepVersion: String? = null)
}

expect fun createPlatformAppUpdater(
    proxyProvider: () -> ProxySettings? = { null },
): PlatformAppUpdater

internal object UnsupportedPlatformAppUpdater : PlatformAppUpdater {
    override val isInAppUpdateSupported: Boolean = false

    override fun canInstallPackages(): Boolean = false

    override suspend fun downloadAndVerifyApk(
        releaseApiUrl: String,
        currentVersion: String,
        onStage: (UpdateDownloadProgress) -> Unit,
    ): Result<DownloadedUpdate> = Result.failure(
        InAppUpdateException(
            message = "Обновление внутри приложения не поддерживается на этой платформе.",
            canRetry = false,
            fallbackToBrowser = true,
        )
    )

    override fun launchInstaller(filePath: String): Result<Unit> = Result.failure(
        InAppUpdateException(
            message = "Обновление внутри приложения не поддерживается на этой платформе.",
            canRetry = false,
            fallbackToBrowser = true,
        )
    )

    override fun cleanupStaleUpdates(keepVersion: String?) = Unit
}
