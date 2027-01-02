package io.github.audiz.update

sealed interface InAppUpdateState {
    data object Idle : InAppUpdateState
    data object Checking : InAppUpdateState
    data class Downloading(
        val percent: Int,
        val bytesDownloaded: Long,
        val totalBytes: Long,
    ) : InAppUpdateState
    data object Verifying : InAppUpdateState
    data class Installing(
        val version: String,
        val message: String? = null,
        val cancellable: Boolean = false,
    ) : InAppUpdateState
    data class ReadyToInstall(val version: String) : InAppUpdateState
    data class RestartRequired(val version: String) : InAppUpdateState
    data object PermissionRequired : InAppUpdateState
    data class Error(
        val message: String,
        val canRetry: Boolean = true,
        val fallbackToBrowser: Boolean = true,
    ) : InAppUpdateState
}
