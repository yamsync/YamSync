package io.github.audiz.update

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.audiz.DispatcherIO
import io.github.audiz.core.BuildInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class InAppUpdateController(
    private val updateManager: UpdateManager,
    private val installer: PlatformAppUpdater,
    private val scope: CoroutineScope,
    private val currentVersion: String = BuildInfo.APP_VERSION,
) {
    private var activeJob: Job? = null
    private var activeRunId: Long = 0L
    private var verifiedUpdate: DownloadedUpdate? = null
    private var installedVersionPendingRestart: String? = null

    val isSupported: Boolean
        get() = installer.isInAppUpdateSupported

    var state by mutableStateOf<InAppUpdateState>(InAppUpdateState.Idle)
        private set

    var targetVersion by mutableStateOf<String?>(null)
        private set

    fun startUpdate() {
        if (!installer.isInAppUpdateSupported) return
        if (activeJob?.isActive == true) return

        val knownVersion = updateManager.latestUpdate?.version ?: updateManager.availableUpdate?.version
        val pendingRestart = installedVersionPendingRestart
        if (pendingRestart != null && (knownVersion == null || pendingRestart == knownVersion)) {
            targetVersion = pendingRestart
            state = InAppUpdateState.RestartRequired(pendingRestart)
            return
        }

        val ready = verifiedUpdate
        if (ready != null && (knownVersion == null || ready.version == knownVersion)) {
            targetVersion = ready.version
            launchInstall(ready)
            return
        }

        val runId = ++activeRunId
        targetVersion = knownVersion
        state = InAppUpdateState.Checking

        // CoroutineStart.LAZY ensures activeJob is assigned before an immediate/unconfined body can finish.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = installer.downloadAndVerifyPackage(
                    releaseApiUrl = UpdateManager.LATEST_RELEASE_API,
                    currentVersion = currentVersion,
                    onStage = { stage ->
                        if (activeRunId != runId) return@downloadAndVerifyPackage
                        state = when (stage) {
                            UpdateDownloadProgress.Checking -> InAppUpdateState.Checking
                            is UpdateDownloadProgress.Downloading -> {
                                targetVersion = stage.version
                                InAppUpdateState.Downloading(
                                    percent = stage.percent,
                                    bytesDownloaded = stage.bytesDownloaded,
                                    totalBytes = stage.totalBytes,
                                )
                            }
                            is UpdateDownloadProgress.Verifying -> {
                                targetVersion = stage.version
                                InAppUpdateState.Verifying
                            }
                        }
                    },
                )
                if (activeRunId != runId) return@launch
                result.fold(
                    onSuccess = { downloaded ->
                        verifiedUpdate = downloaded
                        targetVersion = downloaded.version
                        executeInstall(downloaded, runId)
                    },
                    onFailure = { error ->
                        if (error is CancellationException) throw error
                        state = error.toUpdateErrorState()
                    },
                )
            } catch (e: CancellationException) {
                if (activeRunId == runId) {
                    state = InAppUpdateState.Idle
                }
                throw e
            } catch (e: Exception) {
                if (activeRunId == runId) {
                    state = e.toUpdateErrorState()
                }
            } finally {
                if (activeRunId == runId) {
                    activeJob = null
                }
            }
        }
        activeJob = job
        job.start()
    }

    fun cancel() {
        activeRunId++
        val job = activeJob
        activeJob = null
        job?.cancel()
        state = InAppUpdateState.Idle
    }

    fun retry() {
        verifiedUpdate = null
        startUpdate()
    }

    fun installReady() {
        if (!installer.isInAppUpdateSupported) return
        if (activeJob?.isActive == true) return
        val ready = verifiedUpdate
        if (ready != null) {
            launchInstall(ready)
        } else {
            startUpdate()
        }
    }

    fun restartApplication() {
        if (!installer.isInAppUpdateSupported) return
        val version = (state as? InAppUpdateState.RestartRequired)?.version
            ?: installedVersionPendingRestart
            ?: targetVersion
            ?: ""
        state = InAppUpdateState.Installing(
            version = version,
            message = "Перезапуск приложения…",
            cancellable = false,
        )
        installer.restartApplication().onFailure { error ->
            state = InAppUpdateState.Error(
                message = error.message?.takeIf { it.isNotBlank() }
                    ?: "Обновление установлено, но не удалось перезапустить приложение автоматически. Перезапустите YamSync вручную.",
                canRetry = false,
                fallbackToBrowser = false,
            )
        }
    }

    fun onInstallPermissionResult() {
        if (state !is InAppUpdateState.PermissionRequired) return
        if (!installer.canInstallPackages()) return
        val ready = verifiedUpdate
        if (ready != null) {
            launchInstall(ready)
        } else {
            startUpdate()
        }
    }

    fun onPermissionSettingsUnavailable() {
        if (state !is InAppUpdateState.PermissionRequired) return
        state = InAppUpdateState.Error(
            message = "Не удалось открыть системные настройки установки. Разрешите установку вручную или скачайте обновление с GitHub.",
            canRetry = false,
            fallbackToBrowser = true,
        )
    }

    fun dismissError() {
        if (state is InAppUpdateState.Error) {
            state = InAppUpdateState.Idle
        }
    }

    fun dismiss() {
        if (state is InAppUpdateState.Error ||
            state is InAppUpdateState.ReadyToInstall ||
            state is InAppUpdateState.RestartRequired ||
            state is InAppUpdateState.PermissionRequired
        ) {
            state = InAppUpdateState.Idle
        }
    }

    fun cleanupStaleUpdates() {
        if (!installer.isInAppUpdateSupported) return
        scope.launch {
            try {
                val keepVersion = updateManager.latestUpdate?.version ?: updateManager.availableUpdate?.version
                withContext(DispatcherIO) {
                    installer.cleanupStaleUpdates(keepVersion = keepVersion)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    private fun launchInstall(downloaded: DownloadedUpdate) {
        if (!installer.canInstallPackages()) {
            state = InAppUpdateState.PermissionRequired
            return
        }
        val runId = ++activeRunId
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                executeInstall(downloaded, runId)
            } catch (e: CancellationException) {
                if (activeRunId == runId) {
                    state = InAppUpdateState.Idle
                }
                throw e
            } catch (e: Exception) {
                if (activeRunId == runId) {
                    state = e.toUpdateErrorState()
                }
            } finally {
                if (activeRunId == runId) {
                    activeJob = null
                }
            }
        }
        activeJob = job
        job.start()
    }

    private suspend fun executeInstall(downloaded: DownloadedUpdate, runId: Long) {
        if (!installer.canInstallPackages()) {
            state = InAppUpdateState.PermissionRequired
            return
        }
        state = InAppUpdateState.Installing(
            version = downloaded.version,
            message = installer.installingHint,
            cancellable = installer.isInstallCancellable,
        )
        val result = installer.installPackage(downloaded)
        if (activeRunId != runId) return
        result.fold(
            onSuccess = { outcome ->
                state = when (outcome) {
                    UpdateInstallResult.LaunchedExternalInstaller,
                    UpdateInstallResult.CancelledByUser -> InAppUpdateState.ReadyToInstall(downloaded.version)
                    UpdateInstallResult.RestartRequired -> {
                        installedVersionPendingRestart = downloaded.version
                        InAppUpdateState.RestartRequired(downloaded.version)
                    }
                    UpdateInstallResult.ExitingForUpdate -> InAppUpdateState.Installing(
                        version = downloaded.version,
                        message = "Запуск установщика… Приложение закроется автоматически.",
                        cancellable = false,
                    )
                }
            },
            onFailure = { error ->
                if (error is CancellationException) throw error
                val typed = error as? InAppUpdateException
                if (typed == null || typed.canRetry) {
                    verifiedUpdate = null
                }
                state = error.toUpdateErrorState()
            },
        )
    }

    private fun Throwable.toUpdateErrorState(): InAppUpdateState.Error {
        val typed = this as? InAppUpdateException
        return InAppUpdateState.Error(
            message = message?.takeIf { it.isNotBlank() } ?: "Не удалось загрузить обновление.",
            canRetry = typed?.canRetry ?: true,
            fallbackToBrowser = typed?.fallbackToBrowser ?: true,
        )
    }
}
