package io.github.audiz.tracklist

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.audiz.DispatcherIO
import io.github.audiz.TrackPlaySource
import io.github.audiz.TracksListOrigin
import io.github.audiz.api.MusicRepository
import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.likes.toLikedTrackEntry
import io.github.audiz.loadPlaylistTracksCache
import io.github.audiz.local.LocalMediaManager
import io.github.audiz.models.ChartCollection
import io.github.audiz.models.ChartPositionInfo
import io.github.audiz.models.CustomMediaSource
import io.github.audiz.models.FolderListing
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LastPlaybackSession
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.models.PlaylistInfo
import io.github.audiz.player.PlaybackManager
import io.github.audiz.player.PlaybackSessionManager
import io.github.audiz.playlist.PlaylistManager
import io.github.audiz.savePlaylistTracksCache
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

class TrackListCoordinator(
    private val scope: CoroutineScope,
    private val repository: MusicRepository,
    private val playbackManager: PlaybackManager,
    private val playbackSessionManager: PlaybackSessionManager,
    private val playlistManager: PlaylistManager,
    private val localMediaManager: LocalMediaManager,
    private val getMusicStoragePath: () -> String,
    private val hasActiveSearch: () -> Boolean,
    private val onPlayTrack: (
        trackId: String,
        trackTitle: String,
        artistName: String,
        albumId: Long?,
        isManualSelection: Boolean,
        isWave: Boolean,
        source: TrackPlaySource,
    ) -> Unit,
    private val onSetTracksListVisible: (Boolean) -> Unit,
    private val onLoadingChanged: (Boolean) -> Unit,
    private val onError: (String?) -> Unit,
    private val getLocalHistoryTracks: suspend () -> List<FullTrackInfo> = { emptyList() },
    private val getAccessToken: () -> String = { "" },
    private val onPlaylistCacheSaved: (() -> Unit)? = null,
) {
    private val coordinatorScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))

    private val localLoader = LocalTrackListLoader(
        coordinator = this,
        localMediaManager = localMediaManager,
        playlistManager = playlistManager,
        playbackManager = playbackManager,
        getMusicStoragePath = getMusicStoragePath,
        onPlayTrack = onPlayTrack,
        onSetTracksListVisible = onSetTracksListVisible,
        onError = onError,
    )

    private val remoteLoader = RemoteTrackListLoader(
        coordinator = this,
        repository = repository,
        playlistManager = playlistManager,
        hasActiveSearch = hasActiveSearch,
        getLocalHistoryTracks = getLocalHistoryTracks,
        getAccessToken = getAccessToken,
        onPlayTrack = onPlayTrack,
        onError = onError,
    )

    private val sessionRestorer = TrackListSessionRestorer(
        coordinator = this,
        playlistManager = playlistManager,
        localMediaManager = localMediaManager,
        getMusicStoragePath = getMusicStoragePath,
        onSetTracksListVisible = onSetTracksListVisible,
    )

    fun dispose() {
        coordinatorScope.cancel()
    }

    val loadedTracks = mutableStateListOf<FullTrackInfo>()

    var loadedTracksSnapshot by mutableStateOf<List<FullTrackInfo>>(emptyList())
        private set

    var sortOrder by mutableStateOf(TrackListSort())
        private set

    private val originalLoadedTracks = mutableListOf<FullTrackInfo>()
    private val loadedTracksById = HashMap<String, FullTrackInfo>()
    private val loadedTrackIndexById = HashMap<String, Int>()
    private var sortJob: Job? = null

    fun findTrackById(trackId: String): FullTrackInfo? {
        loadedTracksById[trackId]?.let { return it }
        val clean = trackId.removePrefix("local:")
        return loadedTracksById[clean]
    }

    fun findTrackIndexById(trackId: String): Int {
        loadedTrackIndexById[trackId]?.let { return it }
        val clean = trackId.removePrefix("local:")
        return loadedTrackIndexById[clean] ?: -1
    }

    private fun applyTracksToUiState(tracks: List<FullTrackInfo>) {
        val snapshot = if (tracks.isEmpty()) emptyList() else ArrayList(tracks)
        loadedTracks.clear()
        if (snapshot.isNotEmpty()) {
            loadedTracks.addAll(snapshot)
        }
        loadedTracksSnapshot = snapshot
        rebuildTrackIndices(snapshot)
    }

    private fun rebuildTrackIndices(tracks: List<FullTrackInfo>) {
        loadedTracksById.clear()
        loadedTrackIndexById.clear()
        for (i in tracks.indices) {
            val track = tracks[i]
            val id = track.id
            if (id !in loadedTracksById) {
                loadedTracksById[id] = track
                loadedTrackIndexById[id] = i
            }
            val cleanId = id.removePrefix("local:")
            if (cleanId != id && cleanId !in loadedTracksById) {
                loadedTracksById[cleanId] = track
                loadedTrackIndexById[cleanId] = i
            }
            val realId = track.realId
            if (!realId.isNullOrEmpty()) {
                if (realId !in loadedTracksById) {
                    loadedTracksById[realId] = track
                    loadedTrackIndexById[realId] = i
                }
                val cleanReal = realId.removePrefix("local:")
                if (cleanReal != realId && cleanReal !in loadedTracksById) {
                    loadedTracksById[cleanReal] = track
                    loadedTrackIndexById[cleanReal] = i
                }
            }
        }
    }

    private fun syncLoadedTracksFromOriginal() {
        sortJob?.cancel()
        sortJob = null
        val targetSort = sortOrder
        if (targetSort.field == TrackListSortField.DEFAULT || originalLoadedTracks.size <= ASYNC_SORT_THRESHOLD) {
            val sorted = targetSort.applyTo(originalLoadedTracks)
            applyTracksToUiState(sorted)
            return
        }
        val sourceSnapshot = originalLoadedTracks.toList()
        sortJob = launchCoordinatorJob {
            val sorted = withContext(Dispatchers.Default) {
                targetSort.applyTo(sourceSnapshot)
            }
            if (sortOrder == targetSort) {
                applyTracksToUiState(sorted)
            }
        }
    }

    private fun replaceTracks(tracks: List<FullTrackInfo>) {
        sortJob?.cancel()
        sortJob = null
        originalLoadedTracks.clear()
        originalLoadedTracks.addAll(tracks)
        syncLoadedTracksFromOriginal()
    }

    private fun appendTracks(newTracks: List<FullTrackInfo>) {
        if (newTracks.isEmpty()) return
        originalLoadedTracks.addAll(newTracks)
        syncLoadedTracksFromOriginal()
    }

    fun applySortOrder(newSort: TrackListSort) {
        if (originalLoadedTracks.isEmpty() && loadedTracks.isNotEmpty()) {
            originalLoadedTracks.addAll(loadedTracks)
        }
        sortOrder = newSort
        syncLoadedTracksFromOriginal()
    }

    fun selectSortField(field: TrackListSortField) {
        applySortOrder(sortOrder.selectField(field))
    }

    var allTrackIds by mutableStateOf(listOf<String>())
        private set

    val totalTracksCount: Int
        get() = allTrackIds.size.coerceAtLeast(loadedTracks.size)

    var canLoadMore by mutableStateOf(false)
        private set

    var isLoadingAllPages by mutableStateOf(false)
        private set

    var isDownloadedTracksScreen by mutableStateOf(false)

    var isBrowsingPreview = false
    var viewedUserPlaylist by mutableStateOf<PlaylistInfo?>(null)
        private set
    var chartTrackPositions by mutableStateOf<Map<String, ChartPositionInfo>>(emptyMap())
        private set

    internal fun recordSession(session: LastPlaybackSession) {
        if (!isBrowsingPreview) playbackSessionManager.recordSession(session)
    }

    internal fun updateChartTrackPositions(positions: Map<String, ChartPositionInfo>) {
        chartTrackPositions = positions
    }

    internal fun setLocalTrackList(tracks: List<FullTrackInfo>) {
        replaceTracks(tracks)
        allTrackIds = tracks.map { it.id }
        canLoadMore = false
    }

    internal fun installPreparedTrackList(
        tracks: List<FullTrackInfo>,
        allIds: List<String> = tracks.map { it.id },
        title: String,
        cacheKey: String? = null,
        isDownloaded: Boolean = false,
        userPlaylist: PlaylistInfo? = null,
        queueSource: CustomMediaSource? = null,
        queueFolderPath: String? = null,
        session: LastPlaybackSession? = null,
    ) {
        paginationJob?.cancel()
        setLoadingState(false, notifyUi = false)
        resetPagination()
        isDownloadedTracksScreen = isDownloaded
        currentScreenTitle = title
        currentArtistId = null
        currentArtistName = null
        viewedUserPlaylist = userPlaylist
        if (!isBrowsingPreview) {
            playlistManager.currentOpenUserPlaylist = userPlaylist
        }
        currentCacheKey = cacheKey
        activeBrowsedFolderSource = queueSource
        activeBrowsedFolderPath = queueFolderPath
        activeQueueSource = queueSource
        activeQueueFolderPath = queueFolderPath
        activeQueueFolderName = title
        replaceTracks(tracks)
        val resolvedIds = if (allIds.size >= tracks.size) allIds else tracks.map { it.id }
        allTrackIds = resolvedIds
        currentOffset = tracks.size
        canLoadMore = currentOffset < allTrackIds.size
        if (session != null) {
            recordSession(session)
        }
    }

    internal fun prependTrackIfMissing(trackInfo: FullTrackInfo) {
        if (findTrackById(trackInfo.id) == null) {
            originalLoadedTracks.add(0, trackInfo)
            val updated = ArrayList<FullTrackInfo>(loadedTracks.size + 1)
            updated.add(trackInfo)
            updated.addAll(loadedTracks)
            applyTracksToUiState(updated)
        }
        if (!allTrackIds.contains(trackInfo.id)) {
            allTrackIds = listOf(trackInfo.id) + allTrackIds
        }
    }

    var currentScreenTitle by mutableStateOf("Загружено треков")

    var currentArtistId by mutableStateOf<String?>(null)
        private set

    var currentArtistName by mutableStateOf<String?>(null)
        private set

    var tracksListOrigin by mutableStateOf(TracksListOrigin.HOME)

    var activeBrowsedFolderSource by mutableStateOf<CustomMediaSource?>(null)
    var activeBrowsedFolderPath by mutableStateOf<String?>(null)

    var activeQueueSource by mutableStateOf<CustomMediaSource?>(null)
    var activeQueueFolderPath by mutableStateOf<String?>(null)
    var activeQueueFolderName by mutableStateOf<String?>(null)

    internal val pageChunkSize = 100
    private var currentOffset = 0
    private var isChunkLoading = false
    var currentCacheKey: String? by mutableStateOf(null)
        private set
    private var paginationJob: Job? = null
    private var isCoordinatorLoading = false

    internal val isLoadingNow: Boolean
        get() = isCoordinatorLoading

    internal fun setLoadingState(loading: Boolean, notifyUi: Boolean = true) {
        isCoordinatorLoading = loading
        if (notifyUi) onLoadingChanged(loading)
    }

    internal fun launchCoordinatorJob(block: suspend CoroutineScope.() -> Unit): Job {
        return coordinatorScope.launch(Dispatchers.Main.immediate) {
            try {
                block()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                AppLogger.e("TrackListCoordinator", "❌ Ошибка в корутине: ${t.message}")
            }
        }
    }

    fun resetBrowsedFolder() {
        activeBrowsedFolderSource = null
        activeBrowsedFolderPath = null
        tracksListOrigin = TracksListOrigin.HOME
    }

    fun resetPagination() {
        sortJob?.cancel()
        sortJob = null
        originalLoadedTracks.clear()
        applyTracksToUiState(emptyList())
        sortOrder = TrackListSort()
        allTrackIds = emptyList()
        chartTrackPositions = emptyMap()
        currentOffset = 0
        canLoadMore = false
        isLoadingAllPages = false
    }

    fun clearAll() {
        sortJob?.cancel()
        sortJob = null
        originalLoadedTracks.clear()
        applyTracksToUiState(emptyList())
        sortOrder = TrackListSort()
        allTrackIds = emptyList()
    }

    fun replaceTrackById(oldTrackId: String, newTrack: FullTrackInfo) {
        val cleanOld = oldTrackId.removePrefix("local:")
        var changed = false
        for (i in originalLoadedTracks.indices) {
            val cur = originalLoadedTracks[i]
            if (cur.id == oldTrackId || cur.realId == oldTrackId ||
                cur.id.removePrefix("local:") == cleanOld ||
                cur.realId?.removePrefix("local:") == cleanOld
            ) {
                originalLoadedTracks[i] = newTrack
                changed = true
            }
        }
        if (changed) {
            allTrackIds = allTrackIds.map { id ->
                if (id == oldTrackId || id.removePrefix("local:") == cleanOld) newTrack.id else id
            }
            syncLoadedTracksFromOriginal()
        }
    }

    fun removeTrack(trackId: String) {
        val cleanId = trackId.removePrefix("local:")
        val matcher: (FullTrackInfo) -> Boolean = {
            it.id == trackId || it.realId == trackId ||
                it.id.removePrefix("local:") == cleanId ||
                it.realId?.removePrefix("local:") == cleanId
        }
        originalLoadedTracks.removeAll(matcher)
        val remaining = loadedTracks.filterNot(matcher)
        applyTracksToUiState(remaining)
        allTrackIds = allTrackIds.filter {
            it != trackId && it.removePrefix("local:") != cleanId
        }
    }

    fun removeTrackFromLoaded(predicate: (FullTrackInfo) -> Boolean) {
        originalLoadedTracks.removeAll(predicate)
        val remaining = loadedTracks.filterNot(predicate)
        applyTracksToUiState(remaining)
        allTrackIds = if (originalLoadedTracks.isNotEmpty()) {
            originalLoadedTracks.map { it.id }
        } else {
            remaining.map { it.id }
        }
    }

    suspend fun loadNextPageChunk(): Boolean {
        if (isChunkLoading) return false
        isChunkLoading = true
        return try {
            val nextChunk = allTrackIds.drop(currentOffset).take(pageChunkSize)
            if (nextChunk.isNotEmpty()) {
                val details = withContext(DispatcherIO) {
                    repository.getTracksDetails(nextChunk)
                }
                val existingIds = originalLoadedTracks.mapTo(HashSet()) { it.id }
                val uniqueNewTracks = details.result.filter { it.id !in existingIds }
                appendTracks(uniqueNewTracks)
                currentOffset += nextChunk.size

                val cleanTitle = currentScreenTitle.removeSuffix(" [Офлайн-кеш]").trim()
                val resolvedCacheKey = currentCacheKey ?: cleanTitle
                if (!isDownloadedTracksScreen && resolvedCacheKey.isNotBlank() && resolvedCacheKey != "Поиск" && resolvedCacheKey != "Результаты поиска") {
                    withContext(DispatcherIO) {
                        savePlaylistTracksCache(getMusicStoragePath(), resolvedCacheKey, originalLoadedTracks.toList())
                    }
                    if (resolvedCacheKey.startsWith("playlist_")) {
                        onPlaylistCacheSaved?.invoke()
                    }
                }
                canLoadMore = currentOffset < allTrackIds.size
                true
            } else {
                canLoadMore = false
                false
            }
        } finally {
            isChunkLoading = false
        }
    }

    fun startPagination(
        title: String = "Загружено треков",
        userPlaylist: PlaylistInfo? = null,
        artistId: String? = null,
        artistName: String? = null,
        restoreTrackId: String? = null,
        origin: TracksListOrigin? = null,
        cacheKey: String? = null,
        updatePlaylistContext: Boolean = true,
        openScreen: Boolean = true,
        initialChartPositions: Map<String, ChartPositionInfo> = emptyMap(),
        onTracksLoaded: (() -> Unit)? = null,
        fetchIdsAndTracksBlock: (suspend () -> Pair<List<String>, List<FullTrackInfo>>)? = null,
        fetchIdsBlock: (suspend () -> List<String>)? = null,
    ) {
        paginationJob?.cancel()
        isDownloadedTracksScreen = false
        if (openScreen) onSetTracksListVisible(true)
        tracksListOrigin = origin ?: if (hasActiveSearch()) TracksListOrigin.SEARCH else TracksListOrigin.HOME
        viewedUserPlaylist = userPlaylist
        if (updatePlaylistContext && !isBrowsingPreview) playlistManager.currentOpenUserPlaylist = userPlaylist
        currentScreenTitle = title
        currentArtistId = artistId
        currentArtistName = artistName
        val cleanTitle = title.removeSuffix(" [Офлайн-кеш]").trim()
        val resolvedCacheKey = cacheKey ?: cleanTitle
        currentCacheKey = resolvedCacheKey
        activeBrowsedFolderSource = null
        activeBrowsedFolderPath = null
        activeQueueSource = null
        activeQueueFolderPath = null
        activeQueueFolderName = title

        resetPagination()
        chartTrackPositions = initialChartPositions
        setLoadingState(true, notifyUi = openScreen)

        paginationJob = launchCoordinatorJob {
            if (openScreen) onError(null)
            yield()
            try {
                if (fetchIdsAndTracksBlock != null) {
                    val (ids, richTracks) = fetchIdsAndTracksBlock()
                    allTrackIds = ids
                    if (title == "Мне нравится") {
                        playlistManager.likedTrackIds.addAll(ids.map { normalizeCanonicalTrackId(it) })
                        if (richTracks.isNotEmpty()) {
                            playlistManager.likedTracksStore.mergeSyncedEntries(richTracks.map { it.toLikedTrackEntry() })
                        }
                    }
                    if (richTracks.isNotEmpty()) {
                        replaceTracks(richTracks)
                        currentOffset = richTracks.size
                        canLoadMore = currentOffset < allTrackIds.size
                        if (resolvedCacheKey.isNotBlank() && resolvedCacheKey != "Поиск" && resolvedCacheKey != "Результаты поиска") {
                            withContext(DispatcherIO) {
                                savePlaylistTracksCache(getMusicStoragePath(), resolvedCacheKey, originalLoadedTracks.toList())
                            }
                            if (resolvedCacheKey.startsWith("playlist_")) {
                                onPlaylistCacheSaved?.invoke()
                            }
                        }
                        onTracksLoaded?.invoke()
                    } else if (allTrackIds.isNotEmpty()) {
                        replaceTracks(emptyList())
                        currentOffset = 0
                        loadNextPageChunk()
                        canLoadMore = currentOffset < allTrackIds.size
                        onTracksLoaded?.invoke()
                    } else {
                        if (loadedTracks.isEmpty() && openScreen) {
                            onError("Треков не найдено.")
                        }
                    }
                } else if (fetchIdsBlock != null) {
                    allTrackIds = fetchIdsBlock()
                    if (allTrackIds.isNotEmpty()) {
                        replaceTracks(emptyList())
                        currentOffset = 0
                        loadNextPageChunk()
                        canLoadMore = currentOffset < allTrackIds.size
                        onTracksLoaded?.invoke()
                    } else {
                        if (loadedTracks.isEmpty() && openScreen) {
                            onError("Треков не найдено.")
                        }
                    }
                }

                if (restoreTrackId != null && loadedTracks.isNotEmpty()) {
                    val target = findTrackById(restoreTrackId)
                    if (target != null) {
                        playbackManager.setInitialTrack(target)
                    } else {
                        try {
                            val detail = withContext(DispatcherIO) {
                                repository.getTracksDetails(listOf(restoreTrackId)).result.firstOrNull()
                            }
                            if (detail != null) {
                                playbackManager.setInitialTrack(detail)
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                AppLogger.e("TrackListCoordinator", "Ошибка загрузки плейлиста '$cleanTitle': ${e.message}", e)
                if (loadedTracks.isEmpty()) {
                    val fallbackCached = withContext(DispatcherIO) {
                        try {
                            loadPlaylistTracksCache(getMusicStoragePath(), resolvedCacheKey)
                        } catch (e: Throwable) {
                            if (e is CancellationException) throw e
                            emptyList()
                        }
                    }
                    if (fallbackCached.isNotEmpty()) {
                        replaceTracks(fallbackCached)
                        allTrackIds = fallbackCached.map { it.id }
                        if (resolvedCacheKey.startsWith("chart_") && chartTrackPositions.isEmpty()) {
                            chartTrackPositions = buildMap {
                                fallbackCached.forEachIndexed { idx, track ->
                                    put(track.id, ChartPositionInfo(position = idx + 1))
                                }
                            }
                        }
                        currentOffset = fallbackCached.size
                        canLoadMore = false
                        currentScreenTitle = "$cleanTitle [Офлайн-кеш]"
                        onError(null)
                        if (restoreTrackId != null) {
                            val target = fallbackCached.firstOrNull { it.id == restoreTrackId || it.realId == restoreTrackId }
                                ?: fallbackCached.firstOrNull()
                            if (target != null) {
                                playbackManager.setInitialTrack(target)
                            }
                        }
                    } else {
                        if (openScreen) onError("Не удалось подключиться к интернету и нет сохранённого кеша для '$cleanTitle'")
                    }
                }
            } finally {
                setLoadingState(false, notifyUi = openScreen)
            }
        }
    }

    fun loadNextPage() {
        if (!canLoadMore || isCoordinatorLoading || isChunkLoading) return

        launchCoordinatorJob {
            setLoadingState(true)
            try {
                loadNextPageChunk()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                val cleanTitle = currentScreenTitle.removeSuffix(" [Офлайн-кеш]").trim()
                val resolvedCacheKey = currentCacheKey ?: cleanTitle
                if (loadedTracks.isEmpty()) {
                    val cached = withContext(DispatcherIO) {
                        loadPlaylistTracksCache(getMusicStoragePath(), resolvedCacheKey)
                    }
                    if (cached.isNotEmpty()) {
                        replaceTracks(cached)
                        allTrackIds = cached.map { it.id }
                        currentOffset = cached.size
                        canLoadMore = false
                        currentScreenTitle = "$cleanTitle [Офлайн-кеш]"
                        onError(null)
                        return@launchCoordinatorJob
                    }
                }
                onError(e.message ?: e.toString())
            } finally {
                setLoadingState(false)
            }
        }
    }

    fun loadAllRemainingPages() {
        if (isLoadingAllPages || !canLoadMore) return

        launchCoordinatorJob {
            isLoadingAllPages = true
            try {
                while (canLoadMore) {
                    loadNextPage()
                    while (isCoordinatorLoading) {
                        delay(60)
                    }
                    delay(50)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                onError("Ошибка при загрузке треков: ${e.message}")
            } finally {
                isLoadingAllPages = false
            }
        }
    }

    fun loadDownloadedTracksPlaylist(restoreTrackId: String? = null, previewOnly: Boolean = false) =
        localLoader.loadDownloadedTracksPlaylist(restoreTrackId, previewOnly)

    fun loadArtistTracks(
        artistId: String,
        artistName: String? = null,
        restoreTrackId: String? = null,
        recordPlaybackSession: Boolean = true,
    ) = remoteLoader.loadArtistTracks(artistId, artistName, restoreTrackId, recordPlaybackSession)

    fun loadPlaylist(
        playlist: PlaylistInfo,
        restoreTrackId: String? = null,
        origin: TracksListOrigin? = null,
        openScreen: Boolean = true,
        onTracksLoaded: (() -> Unit)? = null,
    ) = remoteLoader.loadPlaylist(playlist, restoreTrackId, origin, openScreen, onTracksLoaded)

    fun loadAlbumTracks(
        albumId: Long,
        albumTitle: String,
        restoreTrackId: String? = null,
        origin: TracksListOrigin? = null,
    ) = remoteLoader.loadAlbumTracks(albumId, albumTitle, restoreTrackId, origin)

    fun loadChart(
        chartId: String,
        chartTitle: String? = null,
        preloadedChart: ChartCollection? = null,
        origin: TracksListOrigin? = null,
        restoreTrackId: String? = null,
        openScreen: Boolean = true,
        onTracksLoaded: (() -> Unit)? = null,
    ) = remoteLoader.loadChart(chartId, chartTitle, preloadedChart, origin, restoreTrackId, openScreen, onTracksLoaded)

    fun loadPlaylistTracks(
        uid: Long,
        kind: Long,
        playlistTitle: String? = null,
        restoreTrackId: String? = null,
        origin: TracksListOrigin? = null,
    ) = remoteLoader.loadPlaylistTracks(uid, kind, playlistTitle, restoreTrackId, origin)

    fun loadPlaylistByUuid(
        uuid: String,
        playlistTitle: String? = null,
        restoreTrackId: String? = null,
        origin: TracksListOrigin? = null,
    ) = remoteLoader.loadPlaylistByUuid(uuid, playlistTitle, restoreTrackId, origin)

    fun loadLikesPlaylist(restoreTrackId: String? = null) = remoteLoader.loadLikesPlaylist(restoreTrackId)

    fun loadHistory(restoreTrackId: String? = null) = remoteLoader.loadHistory(restoreTrackId)

    fun openLocalPlaylist(
        playlist: LocalPlaylist,
        restoreTrackId: String? = null,
        autoPlayFirst: Boolean = false,
        previewOnly: Boolean = false,
    ) = localLoader.openLocalPlaylist(playlist, restoreTrackId, autoPlayFirst, previewOnly)

    fun openCustomSource(source: CustomMediaSource, restoreTrackId: String? = null, previewOnly: Boolean = false) =
        localLoader.openCustomSource(source, restoreTrackId, previewOnly)

    fun browseFolder(folderPath: String, rootPath: String? = null): FolderListing =
        localLoader.browseFolder(folderPath, rootPath)

    fun playFolder(
        folderPath: String,
        folderName: String,
        source: CustomMediaSource? = null,
        isRecursive: Boolean = true,
    ) = localLoader.playFolder(folderPath, folderName, source, isRecursive)

    fun openFolderPlaylist(
        folderPath: String,
        folderName: String,
        source: CustomMediaSource? = null,
        restoreTrackId: String? = null,
        isRecursive: Boolean = true,
        previewOnly: Boolean = false,
        origin: TracksListOrigin = if (source != null) TracksListOrigin.FOLDER_BROWSER else TracksListOrigin.HOME,
    ) = localLoader.openFolderPlaylist(folderPath, folderName, source, restoreTrackId, isRecursive, previewOnly, origin)

    fun playSingleLocalTrack(
        track: FullTrackInfo,
        folderTracks: List<FullTrackInfo> = listOf(track),
        folderName: String? = null,
        folderPath: String? = null,
        source: CustomMediaSource? = null,
    ) = localLoader.playSingleLocalTrack(track, folderTracks, folderName, folderPath, source)

    fun playTrackByExternalId(trackId: String) = remoteLoader.playTrackByExternalId(trackId)

    fun restorePlaylistSession(session: LastPlaybackSession, wasTracksListVisible: Boolean = true) =
        sessionRestorer.restorePlaylistSession(session, wasTracksListVisible)

    fun openQueueView(
        origin: TracksListOrigin = TracksListOrigin.HOME,
        isWaveMode: Boolean = false,
        waveTracks: List<FullTrackInfo> = emptyList(),
        waveTitle: String? = null,
    ) {
        if (isWaveMode && waveTracks.isNotEmpty()) {
            // Очередь Волны отображается напрямую из waveTracks через displayedTracks;
            // не копируем её в loadedTracks, чтобы при выходе из Волны не остался статичный клон.
            sortJob?.cancel()
            sortJob = null
            originalLoadedTracks.clear()
            applyTracksToUiState(emptyList())
            chartTrackPositions = emptyMap()
            currentScreenTitle = if (!waveTitle.isNullOrBlank()) {
                waveTitle
            } else {
                "Очередь Моей Волны"
            }
            activeBrowsedFolderSource = null
            activeBrowsedFolderPath = null
            playlistManager.currentOpenUserPlaylist = null
            tracksListOrigin = origin
            onSetTracksListVisible(true)
        } else if (loadedTracks.isNotEmpty()) {
            if (activeQueueFolderName != null && (currentScreenTitle.isBlank() || currentScreenTitle == "Загружено треков")) {
                currentScreenTitle = activeQueueFolderName ?: "Очередь воспроизведения"
            }
            tracksListOrigin = origin
            onSetTracksListVisible(true)
        }
    }

    fun toggleQueueView(
        isWaveMode: Boolean = false,
        waveTracks: List<FullTrackInfo> = emptyList(),
        waveTitle: String? = null,
        isTracksListVisible: Boolean,
        setTracksListVisible: (Boolean) -> Unit,
    ) {
        if (isTracksListVisible) {
            setTracksListVisible(false)
            tracksListOrigin = TracksListOrigin.HOME
        } else if (isWaveMode && waveTracks.isNotEmpty()) {
            openQueueView(TracksListOrigin.HOME, isWaveMode = true, waveTracks = waveTracks, waveTitle = waveTitle)
        } else if (loadedTracks.isNotEmpty()) {
            if (activeQueueFolderName != null && (currentScreenTitle.isBlank() || currentScreenTitle == "Загружено треков")) {
                currentScreenTitle = activeQueueFolderName ?: "Очередь воспроизведения"
            }
            tracksListOrigin = TracksListOrigin.HOME
            setTracksListVisible(true)
        }
    }

    companion object {
        private const val ASYNC_SORT_THRESHOLD = 500
    }
}
