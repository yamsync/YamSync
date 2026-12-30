package io.github.audiz.update

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class InAppUpdateControllerTest {

    private class FakePlatformAppUpdater(
        override val isInAppUpdateSupported: Boolean = true,
        var installPermissionGranted: Boolean = true,
        var downloadBlock: suspend (onStage: (UpdateDownloadProgress) -> Unit) -> Result<DownloadedUpdate> = {
            Result.success(DownloadedUpdate("1.2.10", "/cache/updates/yamsync-1.2.10.apk", 13_000_000L))
        },
        var launchResult: Result<Unit> = Result.success(Unit),
    ) : PlatformAppUpdater {
        var downloadCalls = 0
        val launchedPaths = mutableListOf<String>()
        var cleanupCalls = 0

        override fun canInstallPackages(): Boolean = installPermissionGranted

        override suspend fun downloadAndVerifyApk(
            releaseApiUrl: String,
            currentVersion: String,
            onStage: (UpdateDownloadProgress) -> Unit,
        ): Result<DownloadedUpdate> {
            downloadCalls++
            return downloadBlock(onStage)
        }

        override fun launchInstaller(filePath: String): Result<Unit> {
            launchedPaths.add(filePath)
            return launchResult
        }

        override fun cleanupStaleUpdates(keepVersion: String?) {
            cleanupCalls++
        }
    }

    private fun createUpdateManager(latestVersion: String = "1.2.10"): UpdateManager =
        UpdateManager(
            currentVersion = "1.2.9",
            now = { 10_000L },
            readConfig = { null },
            writeConfig = { _, _ -> },
            fetchRelease = { UpdateInfo(latestVersion, "https://github.com/yamsync/YamSync/releases/tag/v$latestVersion") },
        )

    @Test
    fun transitionsThroughCheckingDownloadingVerifyingAndReadyToInstall() = runBlocking {
        val observed = mutableListOf<InAppUpdateState>()
        lateinit var controller: InAppUpdateController
        val updater = FakePlatformAppUpdater(
            installPermissionGranted = true,
            downloadBlock = { onStage ->
                onStage(UpdateDownloadProgress.Checking)
                observed.add(controller.state)
                onStage(UpdateDownloadProgress.Downloading("1.2.10", 42, 5_400_000L, 12_900_000L))
                observed.add(controller.state)
                onStage(UpdateDownloadProgress.Verifying("1.2.10"))
                observed.add(controller.state)
                Result.success(DownloadedUpdate("1.2.10", "/cache/updates/yamsync-1.2.10.apk", 12_900_000L))
            },
        )
        val manager = createUpdateManager()
        manager.checkForUpdates()
        controller = InAppUpdateController(manager, updater, this, currentVersion = "1.2.9")

        observed.add(controller.state)
        controller.startUpdate()
        yield()
        yield()
        observed.add(controller.state)

        assertEquals(
            listOf(
                InAppUpdateState.Idle,
                InAppUpdateState.Checking,
                InAppUpdateState.Downloading(42, 5_400_000L, 12_900_000L),
                InAppUpdateState.Verifying,
                InAppUpdateState.ReadyToInstall("1.2.10"),
            ),
            observed,
        )
        assertEquals(listOf("/cache/updates/yamsync-1.2.10.apk"), updater.launchedPaths)
        assertEquals(1, updater.downloadCalls)

        // Repeated start for the same verified version reuses cache without re-downloading.
        controller.startUpdate()
        assertEquals(1, updater.downloadCalls)
        assertEquals(2, updater.launchedPaths.size)
    }

    @Test
    fun requestsInstallPermissionThenAutoInstallsUponGrant() = runBlocking {
        val updater = FakePlatformAppUpdater(installPermissionGranted = false)
        val manager = createUpdateManager()
        manager.checkForUpdates()
        val controller = InAppUpdateController(manager, updater, this, currentVersion = "1.2.9")

        controller.startUpdate()
        yield()
        yield()

        assertEquals(InAppUpdateState.PermissionRequired, controller.state)
        assertTrue(updater.launchedPaths.isEmpty())

        // Returned without granting permission: state remains PermissionRequired.
        controller.onInstallPermissionResult()
        assertEquals(InAppUpdateState.PermissionRequired, controller.state)
        assertTrue(updater.launchedPaths.isEmpty())

        // Permission granted: installs cached APK immediately without downloading again.
        updater.installPermissionGranted = true
        controller.onInstallPermissionResult()
        assertEquals(InAppUpdateState.ReadyToInstall("1.2.10"), controller.state)
        assertEquals(1, updater.downloadCalls)
        assertEquals(listOf("/cache/updates/yamsync-1.2.10.apk"), updater.launchedPaths)
    }

    @Test
    fun cancelResetsToIdleAndPropagatesCancellationException() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Boolean>()
        val updater = FakePlatformAppUpdater(
            downloadBlock = { onStage ->
                onStage(UpdateDownloadProgress.Downloading("1.2.10", 15, 1_000_000L, 10_000_000L))
                started.complete(Unit)
                try {
                    CompletableDeferred<Unit>().await()
                    Result.success(DownloadedUpdate("1.2.10", "/cache/updates/yamsync-1.2.10.apk", 10_000_000L))
                } catch (e: CancellationException) {
                    cancelled.complete(true)
                    throw e
                }
            },
        )
        val manager = createUpdateManager()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val controller = InAppUpdateController(manager, updater, scope, currentVersion = "1.2.9")
            controller.startUpdate()
            started.await()
            assertIs<InAppUpdateState.Downloading>(controller.state)

            controller.cancel()

            assertEquals(InAppUpdateState.Idle, controller.state)
            assertTrue(cancelled.await())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cancellationExceptionFromUpdaterIsNotSwallowedIntoErrorState() = runBlocking {
        val updater = FakePlatformAppUpdater(
            downloadBlock = { throw CancellationException("cancelled externally") },
        )
        val manager = createUpdateManager()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val controller = InAppUpdateController(manager, updater, scope, currentVersion = "1.2.9")
            controller.startUpdate()
            assertEquals(InAppUpdateState.Idle, controller.state)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun duplicateStartUpdateWhileActiveIsIgnored() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val updater = FakePlatformAppUpdater(
            downloadBlock = { onStage ->
                onStage(UpdateDownloadProgress.Downloading("1.2.10", 10, 1_000_000L, 10_000_000L))
                started.complete(Unit)
                gate.await()
                Result.success(DownloadedUpdate("1.2.10", "/cache/updates/yamsync-1.2.10.apk", 10_000_000L))
            },
        )
        val manager = createUpdateManager()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val controller = InAppUpdateController(manager, updater, scope, currentVersion = "1.2.9")
            controller.startUpdate()
            started.await()

            controller.startUpdate()
            controller.startUpdate()
            assertEquals(1, updater.downloadCalls)

            gate.complete(Unit)
            assertEquals(InAppUpdateState.ReadyToInstall("1.2.10"), controller.state)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun signatureAndNetworkErrorsTransitionToErrorWithBrowserFallback() = runBlocking {
        val signatureError = InAppUpdateException(
            message = "Подпись установленной сборки отличается от релиза.",
            canRetry = false,
            fallbackToBrowser = true,
        )
        val updater = FakePlatformAppUpdater(
            downloadBlock = { Result.failure(signatureError) },
        )
        val manager = createUpdateManager()
        val controller = InAppUpdateController(manager, updater, this, currentVersion = "1.2.9")

        controller.startUpdate()
        yield()
        yield()

        val sigState = assertIs<InAppUpdateState.Error>(controller.state)
        assertEquals(signatureError.message, sigState.message)
        assertFalse(sigState.canRetry)
        assertTrue(sigState.fallbackToBrowser)

        controller.dismissError()
        assertEquals(InAppUpdateState.Idle, controller.state)

        updater.downloadBlock = { Result.failure(RuntimeException("Connection reset")) }
        controller.retry()
        yield()
        yield()

        val netState = assertIs<InAppUpdateState.Error>(controller.state)
        assertEquals("Connection reset", netState.message)
        assertTrue(netState.canRetry)
        assertTrue(netState.fallbackToBrowser)
    }

    @Test
    fun manualCheckNowRefreshesEvenAfterBannerDismiss() = runBlocking {
        val manager = createUpdateManager("1.2.10")
        manager.checkForUpdates()
        assertEquals("1.2.10", manager.availableUpdate?.version)
        assertEquals("1.2.10", manager.latestUpdate?.version)

        manager.dismiss()
        assertEquals(null, manager.availableUpdate)
        assertEquals("1.2.10", manager.latestUpdate?.version)

        manager.checkNow()
        assertEquals("1.2.10", manager.availableUpdate?.version)
        assertEquals("1.2.10", manager.latestUpdate?.version)
        assertFalse(manager.isChecking)
    }
}
