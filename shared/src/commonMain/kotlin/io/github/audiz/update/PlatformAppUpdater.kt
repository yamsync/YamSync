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

sealed interface UpdateInstallResult {
    data object LaunchedExternalInstaller : UpdateInstallResult
    data object RestartRequired : UpdateInstallResult
    data object ExitingForUpdate : UpdateInstallResult
    data object CancelledByUser : UpdateInstallResult
}

class InAppUpdateException(
    override val message: String,
    val canRetry: Boolean = true,
    val fallbackToBrowser: Boolean = true,
    cause: Throwable? = null,
) : Exception(message, cause)

interface PlatformAppUpdater {
    val isInAppUpdateSupported: Boolean

    val installingHint: String?
        get() = null

    val isInstallCancellable: Boolean
        get() = false

    fun canInstallPackages(): Boolean

    suspend fun downloadAndVerifyPackage(
        releaseApiUrl: String,
        currentVersion: String,
        onStage: (UpdateDownloadProgress) -> Unit,
    ): Result<DownloadedUpdate>

    suspend fun installPackage(update: DownloadedUpdate): Result<UpdateInstallResult>

    fun restartApplication(): Result<Unit> = Result.failure(
        InAppUpdateException(
            message = "Перезапуск не поддерживается на этой платформе.",
            canRetry = false,
            fallbackToBrowser = false,
        )
    )

    fun cleanupStaleUpdates(keepVersion: String? = null)
}

expect fun createPlatformAppUpdater(
    proxyProvider: () -> ProxySettings? = { null },
): PlatformAppUpdater

internal object UnsupportedPlatformAppUpdater : PlatformAppUpdater {
    override val isInAppUpdateSupported: Boolean = false

    override fun canInstallPackages(): Boolean = false

    override suspend fun downloadAndVerifyPackage(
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

    override suspend fun installPackage(update: DownloadedUpdate): Result<UpdateInstallResult> = Result.failure(
        InAppUpdateException(
            message = "Обновление внутри приложения не поддерживается на этой платформе.",
            canRetry = false,
            fallbackToBrowser = true,
        )
    )

    override fun cleanupStaleUpdates(keepVersion: String?) = Unit
}
