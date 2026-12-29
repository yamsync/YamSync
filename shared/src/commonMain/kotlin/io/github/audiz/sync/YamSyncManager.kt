package io.github.audiz.sync

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import io.github.audiz.AppConfigKeys
import io.github.audiz.DispatcherIO
import io.github.audiz.currentTimeMillis
import io.github.audiz.generateRandomSessionToken
import io.github.audiz.getDeviceName
import io.github.audiz.getLocalIpAddress
import io.github.audiz.getPlatform
import io.github.audiz.loadAppConfig
import io.github.audiz.models.YamSyncDevice
import io.github.audiz.models.YamSyncDiffState
import io.github.audiz.models.YamSyncManifest
import io.github.audiz.models.YamSyncMergePayload
import io.github.audiz.models.YamSyncPlaylistDiff
import io.github.audiz.models.YamSyncResolution
import io.github.audiz.models.YamSyncTrack
import io.github.audiz.models.YamSyncTransferProgress
import io.github.audiz.saveAppConfig
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlin.concurrent.Volatile

sealed interface YamSyncConnectionState {
    data object Disconnected : YamSyncConnectionState
    data class Hosting(val pairInfo: YamSyncPairInfo, val qrMatrix: Array<BooleanArray>) : YamSyncConnectionState
    data class Connecting(val message: String) : YamSyncConnectionState
    data class Connected(val peer: YamSyncDevice, val pairInfo: YamSyncPairInfo) : YamSyncConnectionState
    data class Syncing(val message: String, val progress: Float) : YamSyncConnectionState
}

data class YamSyncPlaylistTrackEntry(
    val track: YamSyncTrack,
    val isLocal: Boolean,
    val isDownloadable: Boolean,
)

data class YamSyncPlaylistProgress(
    val isQueued: Boolean = false,
    val done: Int = 0,
    val total: Int = 0,
)

class YamSyncManager(
    private val scope: CoroutineScope,
    private val getMusicStoragePath: () -> String,
    private val onPlaylistsUpdated: () -> Unit,
) {
    internal var trackLoudnessStore: io.github.audiz.player.TrackLoudnessStore? = null
    internal var artistSimilarityStore: io.github.audiz.wave.ArtistSimilarityStore? = null
    internal var trackPlayStatsStore: io.github.audiz.player.TrackPlayStatsStore? = null
    internal var tasteModelStore: io.github.audiz.wave.microai.TasteModelStore? = null
    internal var getLocalAccountFingerprint: (() -> String?)? = null

    var connectionState by mutableStateOf<YamSyncConnectionState>(YamSyncConnectionState.Disconnected)
        private set

    var statusMessage by mutableStateOf<String?>(null)
    var errorMessage by mutableStateOf<String?>(null)
    var isDownloadingFiles by mutableStateOf(false)
        private set

    private val client = YamSyncClient()

    private val manifestBuilder = YamSyncManifestBuilder(
        getMusicStoragePath = getMusicStoragePath,
        getTrackLoudnessStore = { trackLoudnessStore },
        getLocalAccountFingerprint = { getLocalAccountFingerprint?.invoke() },
    )

    private val transferExecutor = YamSyncTransferExecutor(
        scope = scope,
        client = client,
        getMusicStoragePath = getMusicStoragePath,
        getTrackLoudnessStore = { trackLoudnessStore },
        onTransferProgress = { key, progress -> fileTransfers[key] = progress },
    )

    private val profileSync = YamSyncProfileSync(
        scope = scope,
        client = client,
        getArtistSimilarityStore = { artistSimilarityStore },
        getTrackPlayStatsStore = { trackPlayStatsStore },
        getTasteModelStore = { tasteModelStore },
        onStatusMessage = { statusMessage = it },
        onErrorMessage = { errorMessage = it },
    )

    val isSyncingWaveProfile: Boolean
        get() = profileSync.isSyncingWaveProfile

    val waveProfileSyncMessage: String?
        get() = profileSync.waveProfileSyncMessage

    val isDifferentAccountPeer: Boolean
        get() {
            val peerFp = (connectionState as? YamSyncConnectionState.Connected)?.peer?.accountFingerprint
                ?.takeIf { it.isNotBlank() } ?: return false
            val localFp = getLocalAccountFingerprint?.invoke()?.takeIf { it.isNotBlank() } ?: return false
            return peerFp != localFp
        }

    val localWaveGraphArtistCount: Int
        get() = artistSimilarityStore?.artistCount() ?: 0

    val playlistDiffs = mutableStateListOf<YamSyncPlaylistDiff>()
    val missingFiles = mutableStateListOf<YamSyncTrack>()
    val selectedFiles = mutableStateSetOf<String>()
    val fileTransfers = mutableStateMapOf<String, YamSyncTransferProgress>()
    val knownDevices = mutableStateListOf<YamSyncKnownDevice>()

    val playlistSyncProgress = mutableStateMapOf<String, YamSyncPlaylistProgress>()
    val playlistMissingCounts = mutableStateMapOf<String, Int>()
    val queuedTrackKeys = mutableStateSetOf<String>()
    var diffVersion by mutableStateOf(0)
        private set

    private class PlaylistSyncRequest(val playlistId: String, val tracks: List<YamSyncTrack>?)

    private val playlistSyncQueue = Channel<PlaylistSyncRequest>(Channel.UNLIMITED)
    private var playlistSyncWorker: Job? = null
    private var activePlaylistSyncId: String? = null
    private var activePlaylistSyncJob: Job? = null

    private val userResolutions = mutableMapOf<String, YamSyncResolution>()
    private val userExplicitlyUnselectedFiles = mutableSetOf<String>()

    private var activeServer: YamSyncServer? = null
    private var activePairInfo: YamSyncPairInfo? = null
    @Volatile private var localManifestCache: YamSyncManifest? = null
    @Volatile private var localManifestBuiltAtMs: Long = 0L
    @Volatile private var remoteManifestCache: YamSyncManifest? = null
    @Volatile private var localFilePathsByMatchKey: Map<String, String> = emptyMap()
    private var pollingJob: Job? = null
    private var isHostingMode = false
    private var hostPairInfo: YamSyncPairInfo? = null
    private var hostQrMatrix: Array<BooleanArray>? = null
    private var consecutivePollFailures = 0

    private val syncJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
    }

    init {
        loadKnownDevices()
    }

    private fun loadKnownDevices() {
        try {
            val jsonStr = loadAppConfig(AppConfigKeys.YAMSYNC_KNOWN_DEVICES)
            if (!jsonStr.isNullOrBlank()) {
                val list = syncJson.decodeFromString(
                    ListSerializer(YamSyncKnownDevice.serializer()),
                    jsonStr,
                )
                knownDevices.clear()
                knownDevices.addAll(list.sortedByDescending { it.lastSeenMs })
            }
        } catch (e: Exception) {
            AppLogger.e("YamSyncManager", "YamSync: Ошибка загрузки известных устройств: ${e.message}", e)
        }
    }

    private fun persistKnownDevices() {
        try {
            val jsonStr = syncJson.encodeToString(
                ListSerializer(YamSyncKnownDevice.serializer()),
                knownDevices.toList(),
            )
            saveAppConfig(AppConfigKeys.YAMSYNC_KNOWN_DEVICES, jsonStr)
        } catch (e: Exception) {
            AppLogger.e("YamSyncManager", "YamSync: Ошибка сохранения известных устройств: ${e.message}", e)
        }
    }

    fun saveKnownDevice(pairInfo: YamSyncPairInfo) {
        val existingIdx = knownDevices.indexOfFirst {
            it.name.equals(pairInfo.name, ignoreCase = true) || (it.ip == pairInfo.ip && it.port == pairInfo.port)
        }
        val item = YamSyncKnownDevice(
            name = pairInfo.name,
            ip = pairInfo.ip,
            port = pairInfo.port,
            token = pairInfo.token,
            platform = pairInfo.platform,
            lastSeenMs = currentTimeMillis(),
        )
        if (existingIdx >= 0) {
            knownDevices[existingIdx] = item
        } else {
            knownDevices.add(0, item)
        }
        persistKnownDevices()
    }

    fun removeKnownDevice(device: YamSyncKnownDevice) {
        knownDevices.removeAll { it.name == device.name && it.ip == device.ip }
        persistKnownDevices()
    }

    fun connectToKnownDevice(device: YamSyncKnownDevice) {
        connectToPairInfo(device.toPairInfo())
    }

    fun getOrCreateDeviceSyncToken(): String {
        val saved = loadAppConfig(AppConfigKeys.YAMSYNC_DEVICE_TOKEN)
        if (!saved.isNullOrBlank()) return saved
        val newToken = generateRandomSessionToken()
        saveAppConfig(AppConfigKeys.YAMSYNC_DEVICE_TOKEN, newToken)
        return newToken
    }

    private fun handleRemotePeerDisconnected(reason: String) {
        stopBackgroundSyncPolling()
        activePairInfo = null
        remoteManifestCache = null
        userResolutions.clear()
        userExplicitlyUnselectedFiles.clear()
        playlistDiffs.clear()
        missingFiles.clear()
        selectedFiles.clear()
        fileTransfers.clear()

        val hostInfo = hostPairInfo
        val hostQr = hostQrMatrix
        if (isHostingMode && activeServer != null && hostInfo != null && hostQr != null) {
            connectionState = YamSyncConnectionState.Hosting(hostInfo, hostQr)
            statusMessage = "$reason. Ожидание подключения партнёра..."
            AppLogger.d("YamSyncManager", "YamSync: Сервер вернулся в режим ожидания (Hosting): $reason")
        } else {
            stopHosting()
            connectionState = YamSyncConnectionState.Disconnected
            statusMessage = reason
            AppLogger.d("YamSyncManager", "YamSync: Соединение разорвано: $reason")
        }
    }

    private fun startBackgroundSyncPolling() {
        pollingJob?.cancel()
        consecutivePollFailures = 0
        pollingJob = scope.launch(Dispatchers.Main) {
            while (isActive && isConnected) {
                delay(12000)
                if (!isConnected) break
                if (!isDownloadingFiles) {
                    refreshManifestAndDiffSilently()
                }
            }
        }
    }

    private fun stopBackgroundSyncPolling() {
        pollingJob?.cancel()
        pollingJob = null
        consecutivePollFailures = 0
    }

    private fun hasManifestChanged(old: YamSyncManifest?, fresh: YamSyncManifest): Boolean {
        if (old == null) return true
        // Игнорируем generatedAt и device.id, иначе каждый ответ сервера считается новым манифестом.
        return old.playlists.size != fresh.playlists.size ||
            old.availableFiles.size != fresh.availableFiles.size ||
            old.playlists != fresh.playlists ||
            old.availableFiles != fresh.availableFiles
    }

    private fun getOrBuildLocalManifest(forceRefresh: Boolean = false): YamSyncManifest {
        if (!forceRefresh) {
            val cached = localManifestCache
            if (cached != null && currentTimeMillis() - localManifestBuiltAtMs < LOCAL_MANIFEST_TTL_MS) {
                return cached
            }
        }
        return buildLocalManifest()
    }

    private fun refreshManifestAndDiffSilently() {
        val pair = activePairInfo ?: return
        scope.launch(DispatcherIO) {
            val localMan = getOrBuildLocalManifest()
            if (pair.port <= 0) {
                val cached = remoteManifestCache
                if (cached != null) {
                    applyDiffsAsync(localMan, cached)
                }
                return@launch
            }
            val remoteRes = client.exchangeManifests(pair.ip, pair.port, pair.token, localMan)
            remoteRes.fold(
                onSuccess = { remoteMan ->
                    consecutivePollFailures = 0
                    if (hasManifestChanged(remoteManifestCache, remoteMan)) {
                        remoteManifestCache = remoteMan
                        applyDiffsAsync(localMan, remoteMan)
                    }
                },
                onFailure = {
                    val getRes = client.fetchManifest(pair.ip, pair.port, pair.token)
                    getRes.fold(
                        onSuccess = { remoteMan ->
                            consecutivePollFailures = 0
                            if (hasManifestChanged(remoteManifestCache, remoteMan)) {
                                remoteManifestCache = remoteMan
                                applyDiffsAsync(localMan, remoteMan)
                            }
                        },
                        onFailure = { err ->
                            consecutivePollFailures++
                            AppLogger.w("YamSyncManager", "YamSync: Сбой фонового опроса ($consecutivePollFailures/2): ${err.message}")
                            if (consecutivePollFailures >= 2) {
                                withContext(Dispatchers.Main) {
                                    handleRemotePeerDisconnected("Связь с устройством потеряна")
                                }
                            }
                        },
                    )
                },
            )
        }
    }

    fun invalidateLocalManifestAndRefresh() {
        localManifestCache = null
        localManifestBuiltAtMs = 0L
        if (isConnected) {
            refreshManifestAndDiff()
        }
    }

    val isConnected: Boolean
        get() = connectionState is YamSyncConnectionState.Connected || connectionState is YamSyncConnectionState.Syncing

    val connectedDevice: YamSyncDevice?
        get() = (connectionState as? YamSyncConnectionState.Connected)?.peer

    fun buildLocalManifest(): YamSyncManifest {
        val built = manifestBuilder.buildLocalManifest(activeServer?.port ?: 43594)
        localFilePathsByMatchKey = built.pathsByMatchKey
        localManifestCache = built.manifest
        localManifestBuiltAtMs = built.manifest.generatedAt
        return built.manifest
    }

    private class DiffSnapshot(
        val localMan: YamSyncManifest,
        val remoteMan: YamSyncManifest,
        val resolvedDiffs: List<YamSyncPlaylistDiff>,
        val missingFiles: List<YamSyncTrack>,
        val playlistMissingCounts: Map<String, Int>,
    )

    private fun handleRemoteManifest(remoteMan: YamSyncManifest) {
        if (!hasManifestChanged(remoteManifestCache, remoteMan) && localManifestCache != null) {
            return
        }
        remoteManifestCache = remoteMan
        scope.launch(DispatcherIO) {
            val localMan = getOrBuildLocalManifest()
            applyDiffsAsync(localMan, remoteMan)
        }
    }

    private suspend fun applyDiffsAsync(localMan: YamSyncManifest, remoteMan: YamSyncManifest) {
        val (savedResolutions, existingById, existingByTitle) = withContext(Dispatchers.Main) {
            val byId = HashMap<String, YamSyncResolution>(playlistDiffs.size)
            val byTitle = HashMap<String, YamSyncResolution>(playlistDiffs.size)
            for (d in playlistDiffs) {
                byId[d.playlistId] = d.resolution
                byTitle[YamSyncDiffEngine.normalizeTitle(d.title)] = d.resolution
            }
            Triple(HashMap(userResolutions), byId, byTitle)
        }

        val snapshot = withContext(Dispatchers.Default) {
            computeDiffSnapshot(localMan, remoteMan, savedResolutions, existingById, existingByTitle)
        }

        withContext(Dispatchers.Main) {
            commitDiffSnapshot(snapshot)
        }
    }

    internal fun applyDiffs(localMan: YamSyncManifest, remoteMan: YamSyncManifest) {
        val byId = HashMap<String, YamSyncResolution>(playlistDiffs.size)
        val byTitle = HashMap<String, YamSyncResolution>(playlistDiffs.size)
        for (d in playlistDiffs) {
            byId[d.playlistId] = d.resolution
            byTitle[YamSyncDiffEngine.normalizeTitle(d.title)] = d.resolution
        }
        val snapshot = computeDiffSnapshot(localMan, remoteMan, userResolutions, byId, byTitle)
        commitDiffSnapshot(snapshot)
    }

    private fun computeDiffSnapshot(
        localMan: YamSyncManifest,
        remoteMan: YamSyncManifest,
        savedResolutions: Map<String, YamSyncResolution>,
        existingById: Map<String, YamSyncResolution>,
        existingByTitle: Map<String, YamSyncResolution>,
    ): DiffSnapshot {
        val rawDiffs = YamSyncDiffEngine.calculateDiff(localMan, remoteMan)

        val resolvedDiffs = rawDiffs.map { diff ->
            val normTitle = YamSyncDiffEngine.normalizeTitle(diff.title)
            val savedRes = savedResolutions[diff.playlistId]
                ?: savedResolutions[normTitle]
                ?: existingById[diff.playlistId]
                ?: existingByTitle[normTitle]

            if (savedRes != null) diff.copy(resolution = savedRes) else diff
        }

        val localIndex = YamSyncDiffEngine.TrackLookupIndex(localMan.availableFiles)
        val remoteIndex = YamSyncDiffEngine.TrackLookupIndex(remoteMan.availableFiles)
        val merged = YamSyncDiffEngine.mergePlaylists(resolvedDiffs)
        val missing = YamSyncDiffEngine.findMissingFilesIndexed(merged, localIndex, remoteIndex)

        val counts = resolvedDiffs.associate { diff ->
            val single = YamSyncDiffEngine.mergePlaylists(listOf(diff.copy(resolution = effectiveResolution(diff))))
            diff.playlistId to YamSyncDiffEngine.findMissingFilesIndexed(single, localIndex, remoteIndex).size
        }

        return DiffSnapshot(
            localMan = localMan,
            remoteMan = remoteMan,
            resolvedDiffs = resolvedDiffs,
            missingFiles = missing,
            playlistMissingCounts = counts,
        )
    }

    private fun commitDiffSnapshot(snapshot: DiffSnapshot) {
        localManifestCache = snapshot.localMan
        remoteManifestCache = snapshot.remoteMan

        // Обновляем список плейлистов точечно без .clear() во избежание мерцания UI.
        val newMap = snapshot.resolvedDiffs.associateBy { it.playlistId }
        playlistDiffs.removeAll { it.playlistId !in newMap }
        snapshot.resolvedDiffs.forEachIndexed { index, diff ->
            val existingIndex = playlistDiffs.indexOfFirst { it.playlistId == diff.playlistId }
            if (existingIndex >= 0) {
                if (playlistDiffs[existingIndex] != diff) {
                    playlistDiffs[existingIndex] = diff
                }
            } else {
                if (index <= playlistDiffs.size) {
                    playlistDiffs.add(index, diff)
                } else {
                    playlistDiffs.add(diff)
                }
            }
        }

        applyMissingFilesToState(snapshot.missingFiles, snapshot.playlistMissingCounts)
        diffVersion++
    }

    private fun applyMissingFilesToState(
        missing: List<YamSyncTrack>,
        counts: Map<String, Int>,
    ) {
        val newMissingKeys = missing.mapTo(HashSet(missing.size)) { it.matchKey }
        missingFiles.clear()
        missingFiles.addAll(missing)

        selectedFiles.retainAll(newMissingKeys)
        missing.forEach { track ->
            if (track.matchKey !in userExplicitlyUnselectedFiles) {
                selectedFiles.add(track.matchKey)
            }
        }

        playlistMissingCounts.keys.retainAll(counts.keys)
        playlistMissingCounts.putAll(counts)
    }

    private fun recomputeMissingFilesInternal() {
        val localMan = localManifestCache ?: return
        val remoteMan = remoteManifestCache ?: return

        val localIndex = YamSyncDiffEngine.TrackLookupIndex(localMan.availableFiles)
        val remoteIndex = YamSyncDiffEngine.TrackLookupIndex(remoteMan.availableFiles)
        val merged = YamSyncDiffEngine.mergePlaylists(playlistDiffs)
        val missing = YamSyncDiffEngine.findMissingFilesIndexed(merged, localIndex, remoteIndex)

        val counts = playlistDiffs.associate { diff ->
            val single = YamSyncDiffEngine.mergePlaylists(listOf(diff.copy(resolution = effectiveResolution(diff))))
            diff.playlistId to YamSyncDiffEngine.findMissingFilesIndexed(single, localIndex, remoteIndex).size
        }
        applyMissingFilesToState(missing, counts)
    }

    fun effectiveResolution(diff: YamSyncPlaylistDiff): YamSyncResolution =
        if (diff.state == YamSyncDiffState.NEW_REMOTE) YamSyncResolution.TAKE_REMOTE else diff.resolution

    private fun resolveFilePathInternal(fileName: String, checksum: String): String? =
        manifestBuilder.resolveFilePath(
            fileName = fileName,
            checksum = checksum,
            cachedManifest = localManifestCache,
            pathsByMatchKey = localFilePathsByMatchKey,
        )

    fun startHosting() {
        stopHosting()
        errorMessage = null
        statusMessage = "Запуск сервера YamSync..."

        val token = getOrCreateDeviceSyncToken()
        val ip = getLocalIpAddress()
        val localDevice = YamSyncDevice(
            id = "host_${currentTimeMillis()}",
            name = getDeviceName(),
            platform = getPlatform().name,
            ip = ip,
            port = 43594,
            accountFingerprint = getLocalAccountFingerprint?.invoke(),
        )

        val server = YamSyncServer(
            initialPort = 43594,
            token = token,
            localDevice = localDevice,
            getManifest = { getOrBuildLocalManifest() },
            resolveFilePath = { fileName, checksum -> resolveFilePathInternal(fileName, checksum) },
            onMergeReceived = { payload -> transferExecutor.applyRemoteMergedPlaylists(payload.playlists) },
            onClientConnected = { clientDevice ->
                scope.launch(Dispatchers.Main) {
                    val pairInfo = YamSyncPairInfo(
                        ip = clientDevice.ip,
                        port = clientDevice.port,
                        token = token,
                        name = clientDevice.name,
                        platform = clientDevice.platform,
                    )
                    activePairInfo = pairInfo
                    consecutivePollFailures = 0
                    saveKnownDevice(pairInfo)
                    startBackgroundSyncPolling()
                    connectionState = YamSyncConnectionState.Connected(clientDevice, pairInfo)
                    statusMessage = "Устройство подключено: ${clientDevice.name}"
                    val cachedRemote = remoteManifestCache
                    if (cachedRemote == null && clientDevice.port > 0) {
                        refreshManifestAndDiff()
                    } else if (cachedRemote != null) {
                        scope.launch(DispatcherIO) {
                            val localMan = getOrBuildLocalManifest()
                            applyDiffsAsync(localMan, cachedRemote)
                        }
                    }
                }
            },
            onManifestReceived = { remoteMan -> handleRemoteManifest(remoteMan) },
            onClientDisconnected = {
                scope.launch(Dispatchers.Main) {
                    handleRemotePeerDisconnected("Клиент отключился")
                }
            },
            onWaveProfileExchange = profileSync::handleIncomingWaveProfile,
        )

        val assignedPort = server.start()
        activeServer = server
        isHostingMode = true

        val pairInfo = YamSyncPairInfo(
            ip = ip,
            port = assignedPort,
            token = token,
            name = getDeviceName(),
            platform = getPlatform().name,
        )
        hostPairInfo = pairInfo

        val qrMatrix = QrCodeGenerator.encode(pairInfo.toHttpUrl(), QrCodeGenerator.EccLevel.L)
        hostQrMatrix = qrMatrix
        connectionState = YamSyncConnectionState.Hosting(pairInfo, qrMatrix)
        statusMessage = "Ожидание подключения партнёра..."
    }

    fun stopHosting() {
        isHostingMode = false
        hostPairInfo = null
        hostQrMatrix = null
        stopBackgroundSyncPolling()
        activeServer?.stop()
        activeServer = null
        if (connectionState is YamSyncConnectionState.Hosting) {
            connectionState = YamSyncConnectionState.Disconnected
        }
    }

    fun connectToPeer(uriString: String) {
        val pairInfo = YamSyncPairInfo.parse(uriString)
        if (pairInfo == null) {
            errorMessage = "Неверный формат ссылки YamSync"
            return
        }
        connectToPairInfo(pairInfo)
    }

    fun connectToPairInfo(pairInfo: YamSyncPairInfo) {
        stopHosting()
        isHostingMode = false
        errorMessage = null
        activePairInfo = pairInfo
        connectionState = YamSyncConnectionState.Connecting("Подключение к ${pairInfo.name} (${pairInfo.ip})...")

        scope.launch(Dispatchers.Main) {
            val token = pairInfo.token
            val clientDev = YamSyncDevice(
                id = "client_${currentTimeMillis()}",
                name = getDeviceName(),
                platform = getPlatform().name,
                ip = getLocalIpAddress(),
                port = 0,
                accountFingerprint = getLocalAccountFingerprint?.invoke(),
            )

            // Поднимаем сервер на динамическом порту, чтобы хост мог запрашивать файлы обратно.
            val clientServer = YamSyncServer(
                initialPort = 0,
                token = token,
                localDevice = clientDev,
                getManifest = { getOrBuildLocalManifest() },
                resolveFilePath = { fileName, checksum -> resolveFilePathInternal(fileName, checksum) },
                onMergeReceived = { payload -> transferExecutor.applyRemoteMergedPlaylists(payload.playlists) },
                onClientConnected = { },
                onManifestReceived = { remoteMan -> handleRemoteManifest(remoteMan) },
                onClientDisconnected = {
                    scope.launch(Dispatchers.Main) {
                        handleRemotePeerDisconnected("Сервер разорвал соединение")
                    }
                },
                onWaveProfileExchange = profileSync::handleIncomingWaveProfile,
            )
            val assignedPort = clientServer.start()
            activeServer = clientServer

            val devWithPort = clientDev.copy(port = assignedPort)

            val pairRes = withContext(DispatcherIO) {
                client.pair(pairInfo.ip, pairInfo.port, pairInfo.token, devWithPort)
            }

            pairRes.fold(
                onSuccess = { remoteDev ->
                    consecutivePollFailures = 0
                    saveKnownDevice(pairInfo.copy(name = remoteDev.name, platform = remoteDev.platform))
                    startBackgroundSyncPolling()
                    connectionState = YamSyncConnectionState.Connected(remoteDev, pairInfo)
                    statusMessage = "Связано с ${remoteDev.name}"
                    refreshManifestAndDiff()
                },
                onFailure = { err ->
                    stopHosting()
                    stopBackgroundSyncPolling()
                    connectionState = YamSyncConnectionState.Disconnected
                    errorMessage = "Не удалось подключиться: ${err.message}"
                },
            )
        }
    }

    fun disconnect() {
        val pair = activePairInfo
        val token = pair?.token ?: hostPairInfo?.token
        if (pair != null && token != null) {
            scope.launch(DispatcherIO) {
                try {
                    client.notifyDisconnect(pair.ip, pair.port, token)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                }
            }
        }
        handleRemotePeerDisconnected("Связь разорвана")
    }

    fun refreshManifestAndDiff() {
        val pair = activePairInfo ?: return
        scope.launch(DispatcherIO) {
            val localMan = buildLocalManifest()

            // Если удаленный порт <= 0, хост полагается на полученный кэш манифеста без сетевых вызовов в несуществующий порт.
            if (pair.port <= 0) {
                val cached = remoteManifestCache
                if (cached != null) {
                    applyDiffsAsync(localMan, cached)
                }
                return@launch
            }

            val remoteRes = client.exchangeManifests(pair.ip, pair.port, pair.token, localMan)

            remoteRes.fold(
                onSuccess = { remoteMan ->
                    remoteManifestCache = remoteMan
                    applyDiffsAsync(localMan, remoteMan)
                },
                onFailure = {
                    val getRes = client.fetchManifest(pair.ip, pair.port, pair.token)
                    getRes.fold(
                        onSuccess = { remoteMan ->
                            remoteManifestCache = remoteMan
                            applyDiffsAsync(localMan, remoteMan)
                        },
                        onFailure = { getErr ->
                            val cached = remoteManifestCache
                            if (cached != null) {
                                applyDiffsAsync(localMan, cached)
                            } else {
                                withContext(Dispatchers.Main) {
                                    errorMessage = "Ошибка получения манифеста: ${getErr.message}"
                                }
                            }
                        },
                    )
                },
            )
        }
    }

    fun setResolution(playlistId: String, resolution: YamSyncResolution) {
        userResolutions[playlistId] = resolution
        val idx = playlistDiffs.indexOfFirst { it.playlistId == playlistId }
        if (idx >= 0) {
            val cur = playlistDiffs[idx]
            userResolutions[YamSyncDiffEngine.normalizeTitle(cur.title)] = resolution
            playlistDiffs[idx] = cur.copy(resolution = resolution)
            recomputeMissingFilesInternal()
        }
    }

    fun toggleFileSelection(trackKey: String) {
        if (selectedFiles.contains(trackKey)) {
            selectedFiles.remove(trackKey)
            userExplicitlyUnselectedFiles.add(trackKey)
        } else {
            selectedFiles.add(trackKey)
            userExplicitlyUnselectedFiles.remove(trackKey)
        }
    }

    fun toggleSelectAllFiles() {
        if (selectedFiles.size == missingFiles.size) {
            selectedFiles.clear()
            userExplicitlyUnselectedFiles.addAll(missingFiles.map { it.matchKey })
        } else {
            userExplicitlyUnselectedFiles.clear()
            selectedFiles.clear()
            selectedFiles.addAll(missingFiles.map { it.matchKey })
        }
    }

    fun syncPlaylist(playlistId: String, resolution: YamSyncResolution? = null) {
        if (resolution != null) setResolution(playlistId, resolution)
        if (playlistSyncProgress.containsKey(playlistId)) return
        playlistSyncProgress[playlistId] = YamSyncPlaylistProgress(isQueued = true)
        ensurePlaylistSyncWorker()
        playlistSyncQueue.trySend(PlaylistSyncRequest(playlistId, null))
    }

    fun downloadPlaylistTracks(playlistId: String, tracks: List<YamSyncTrack>) {
        val fresh = tracks.filter { queuedTrackKeys.add(it.matchKey) }
        if (fresh.isEmpty()) return
        ensurePlaylistSyncWorker()
        playlistSyncQueue.trySend(PlaylistSyncRequest(playlistId, fresh))
    }

    fun cancelTrackDownload(matchKey: String) {
        queuedTrackKeys.remove(matchKey)
    }

    suspend fun loadPlaylistTracks(playlistId: String): List<YamSyncPlaylistTrackEntry> {
        val diff = playlistDiffs.firstOrNull { it.playlistId == playlistId } ?: return emptyList()
        val localMan = localManifestCache ?: return emptyList()
        val remoteMan = remoteManifestCache ?: return emptyList()
        val listing = if (diff.state == YamSyncDiffState.MODIFIED) YamSyncResolution.MERGE_ALL else effectiveResolution(diff)
        return withContext(DispatcherIO) {
            val merged = YamSyncDiffEngine.mergePlaylists(listOf(diff.copy(resolution = listing))).firstOrNull()
                ?: return@withContext emptyList()
            val localIndex = YamSyncDiffEngine.TrackLookupIndex(localMan.availableFiles)
            val remoteIndex = YamSyncDiffEngine.TrackLookupIndex(remoteMan.availableFiles)
            val entries = merged.tracks.map { track ->
                val isLocal = localIndex.hasMatch(track)
                val remoteFile = if (isLocal) null else remoteIndex.findFirstMatch(track)
                YamSyncPlaylistTrackEntry(track = remoteFile ?: track, isLocal = isLocal, isDownloadable = remoteFile != null)
            }
            YamSyncDiagnostics.record(
                "playlist_tracks_inspected", "title" to diff.title, "tracks" to entries.size,
                "local" to entries.count { it.isLocal }, "downloadable" to entries.count { it.isDownloadable },
                "missingFiles" to entries.filter { !it.isLocal }.joinToString(" | ") { it.track.fileName },
            )
            entries
        }
    }

    fun syncAllPlaylists() {
        playlistDiffs.filter { it.state != YamSyncDiffState.IDENTICAL }.forEach { syncPlaylist(it.playlistId) }
    }

    fun cancelPlaylistSync(playlistId: String) {
        if (activePlaylistSyncId == playlistId) {
            activePlaylistSyncJob?.cancel()
        } else {
            playlistSyncProgress.remove(playlistId)
        }
    }

    private fun ensurePlaylistSyncWorker() {
        if (playlistSyncWorker?.isActive == true) return
        playlistSyncWorker = scope.launch(Dispatchers.Main) {
            for (request in playlistSyncQueue) {
                val playlistId = request.playlistId
                val tracks = request.tracks?.filter { it.matchKey in queuedTrackKeys }
                if (tracks == null && playlistSyncProgress[playlistId]?.isQueued != true) continue
                if (tracks != null && tracks.isEmpty()) continue
                snapshotFlow { isDownloadingFiles }.first { !it }

                val job = launch {
                    if (tracks == null) runPlaylistSync(playlistId) else runTracksDownload(playlistId, tracks)
                }
                activePlaylistSyncId = playlistId.takeIf { tracks == null }
                activePlaylistSyncJob = job
                job.join()
                activePlaylistSyncId = null
                activePlaylistSyncJob = null
                if (tracks == null) playlistSyncProgress.remove(playlistId)
                tracks?.forEach { queuedTrackKeys.remove(it.matchKey) }
            }
        }
    }

    private suspend fun runTracksDownload(playlistId: String, tracks: List<YamSyncTrack>) {
        YamSyncDiagnostics.record("selected_tracks_start", "playlistId" to playlistId, "selected" to tracks.size)
        val diff = playlistDiffs.firstOrNull { it.playlistId == playlistId }
        val pair = activePairInfo
        if (diff == null || pair == null) {
            YamSyncDiagnostics.record("selected_tracks_skipped", "playlistId" to playlistId, "hasDiff" to (diff != null), "hasPeer" to (pair != null))
            return
        }
        val base = diff.localPlaylist ?: diff.remotePlaylist?.copy(tracks = emptyList()) ?: return

        isDownloadingFiles = true
        errorMessage = null
        try {
            val toAdd = tracks.filter { t -> base.tracks.none { YamSyncDiffEngine.areTracksMatching(it, t) } }
            if (toAdd.isNotEmpty()) {
                val updated = base.copy(tracks = base.tracks + toAdd, updatedAt = currentTimeMillis())
                withContext(DispatcherIO) { transferExecutor.applyRemoteMergedPlaylists(listOf(updated)) }
            }
            val result = transferExecutor.downloadTracks(
                pair = pair,
                toDownload = tracks,
                shouldSkip = { it.matchKey !in queuedTrackKeys },
            ) { _, _, track -> queuedTrackKeys.remove(track.matchKey) }
            reportDownloadResult(result)
        } finally {
            isDownloadingFiles = false
            onPlaylistsUpdated()
            refreshManifestAndDiff()
        }
    }

    private suspend fun runPlaylistSync(playlistId: String) {
        YamSyncDiagnostics.record("playlist_sync_requested", "playlistId" to playlistId)
        val diff = playlistDiffs.firstOrNull { it.playlistId == playlistId }
        val pair = activePairInfo
        val localMan = localManifestCache
        val remoteMan = remoteManifestCache
        if (diff == null || pair == null || localMan == null || remoteMan == null) {
            YamSyncDiagnostics.record(
                "playlist_sync_skipped", "playlistId" to playlistId, "hasDiff" to (diff != null),
                "hasPeer" to (pair != null), "hasLocalManifest" to (localMan != null),
                "hasRemoteManifest" to (remoteMan != null),
            )
            return
        }
        val resolution = effectiveResolution(diff)
        val merged = YamSyncDiffEngine.mergePlaylists(listOf(diff.copy(resolution = resolution))).firstOrNull()
        if (merged == null) {
            YamSyncDiagnostics.record("playlist_sync_skipped", "playlistId" to playlistId, "reason" to "no_merged_playlist")
            return
        }
        YamSyncDiagnostics.record(
            "playlist_sync_start", "playlistId" to playlistId, "title" to diff.title,
            "state" to diff.state, "resolution" to resolution, "tracks" to merged.tracks.size,
            "localFiles" to localMan.availableFiles.size, "remoteFiles" to remoteMan.availableFiles.size,
        )

        isDownloadingFiles = true
        errorMessage = null
        playlistSyncProgress[playlistId] = YamSyncPlaylistProgress()
        try {
            if (resolution != YamSyncResolution.KEEP_LOCAL) {
                val localCopy = merged.copy(id = diff.localPlaylist?.id ?: merged.id)
                withContext(DispatcherIO) { transferExecutor.applyRemoteMergedPlaylists(listOf(localCopy)) }
            }

            if (resolution != YamSyncResolution.TAKE_REMOTE && pair.port > 0) {
                val remoteCopy = merged.copy(id = diff.remotePlaylist?.id ?: merged.id)
                withContext(DispatcherIO) {
                    client.sendMerge(pair.ip, pair.port, pair.token, YamSyncMergePayload(listOf(remoteCopy)))
                }.onFailure { err -> errorMessage = "Не удалось отправить «${diff.title}»: ${err.message}" }
            }

            val missingOnDisk = withContext(DispatcherIO) {
                YamSyncDiffEngine.findMissingFiles(listOf(merged), localMan.availableFiles, remoteMan.availableFiles)
            }
            val missing = if (resolution == YamSyncResolution.KEEP_LOCAL) emptyList() else missingOnDisk
            YamSyncDiagnostics.record(
                "playlist_download_plan", "title" to diff.title,
                "missingFiles" to missingOnDisk.size, "requestedFiles" to missing.size,
                "skippedByResolution" to (resolution == YamSyncResolution.KEEP_LOCAL),
            )
            if (missing.isEmpty() && missingOnDisk.isNotEmpty()) {
                YamSyncDiagnostics.record(
                    "playlist_missing_files_not_requested", "title" to diff.title,
                    "files" to missingOnDisk.joinToString(" | ") { it.fileName },
                )
            }
            if (missing.isNotEmpty()) {
                playlistSyncProgress[playlistId] = YamSyncPlaylistProgress(done = 0, total = missing.size)
                val result = transferExecutor.downloadTracks(pair, missing) { index, total, _ ->
                    playlistSyncProgress[playlistId] = YamSyncPlaylistProgress(done = index - 1, total = total)
                }
                reportDownloadResult(result)
            } else {
                statusMessage = "«${diff.title}» синхронизирован"
            }
        } catch (e: CancellationException) {
            statusMessage = "Синхронизация «${diff.title}» остановлена"
            throw e
        } finally {
            YamSyncDiagnostics.record("playlist_sync_finished", "playlistId" to playlistId, "hasError" to (errorMessage != null))
            isDownloadingFiles = false
            userResolutions.remove(playlistId)
            userResolutions.remove(YamSyncDiffEngine.normalizeTitle(diff.title))
            onPlaylistsUpdated()
            refreshManifestAndDiff()
        }
    }

    fun downloadSelectedFiles() {
        if (isDownloadingFiles) return
        val pair = activePairInfo ?: return
        val toDownload = missingFiles.filter { it.matchKey in selectedFiles }
        if (toDownload.isEmpty()) return

        isDownloadingFiles = true
        errorMessage = null
        scope.launch(Dispatchers.Main) {
            try {
                val result = transferExecutor.downloadTracks(pair, toDownload) { index, total, track ->
                    statusMessage = "Загрузка: $index/$total (${track.title})"
                }
                reportDownloadResult(result)
                refreshManifestAndDiff()
                onPlaylistsUpdated()
            } finally {
                isDownloadingFiles = false
            }
        }
    }

    private fun reportDownloadResult(result: YamSyncDownloadResult) {
        when {
            result.failed == 0 -> statusMessage = "Скачано треков: ${result.success}"
            result.success > 0 -> {
                statusMessage = "Скачано ${result.success} из ${result.total}"
                errorMessage = "Не удалось скачать некоторые файлы:\n" + result.errors.take(3).joinToString("\n")
            }
            else -> {
                statusMessage = null
                errorMessage = "Ошибки загрузки файлов:\n" + result.errors.take(3).joinToString("\n")
            }
        }
    }

    fun syncWaveProfile(mode: String = WAVE_SYNC_MERGE) {
        val connected = connectionState as? YamSyncConnectionState.Connected ?: return
        profileSync.syncWaveProfile(connected, mode)
    }

    internal companion object {
        const val WAVE_SYNC_MERGE = "merge"
        const val WAVE_SYNC_PUSH_ONLY = "replace_remote"
        const val WAVE_SYNC_PULL_ONLY = "pull_only"
        private const val LOCAL_MANIFEST_TTL_MS = 30_000L

        internal fun detectSourceFolder(path: String): String? =
            YamSyncManifestBuilder.detectSourceFolder(path)

        internal fun resolveTargetSyncFolder(sourceFolder: String?): String =
            YamSyncManifestBuilder.resolveTargetSyncFolder(sourceFolder)
    }
}
