package io.github.audiz

import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.audiz.api.MusicRepository
import io.github.audiz.addons.AiBlacklist
import io.github.audiz.addons.AiFilterMode
import io.github.audiz.ui.BackgroundPattern
import io.github.audiz.addons.loadBundledAiBlacklist
import io.github.audiz.wave.WaveRuntimeGraph
import io.github.audiz.wave.remote.RemoteWaveConnectionUiState
import io.github.audiz.wave.telemetry.WaveTelemetryPreview
import io.github.audiz.models.SearchResults
import io.github.audiz.models.TypedResult
import io.github.audiz.models.toTrackInfo
import io.github.audiz.models.ArtistAlbumInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.PlaylistInfo
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.models.LrcParser
import io.github.audiz.models.LyricsSource
import io.github.audiz.models.TrackChartEntrySummary
import io.github.audiz.models.TrackExtendedInfo
import io.github.audiz.models.TrackLyrics
import io.github.audiz.models.ThematicWavePreset
import io.github.audiz.models.WaveThemeCategory
import io.github.audiz.models.WaveThemeOption
import io.github.audiz.models.isLocal
import io.github.audiz.models.isLocalTrackId
import io.github.audiz.api.generatePlayUuid
import io.github.audiz.download.DownloadManager
import io.github.audiz.player.LocalTrackResolver
import io.github.audiz.player.PlaybackManager
import io.github.audiz.player.RecentPlaybackHistory
import io.github.audiz.player.PlaybackQueueSource
import io.github.audiz.player.PlaybackQueueManager
import io.github.audiz.player.PlayerUiState
import io.github.audiz.player.PlayerTrackRemoval
import io.github.audiz.player.TrackRemovalSelection
import io.github.audiz.player.resolvePlayerArtist
import io.github.audiz.playlist.PlaylistManager
import io.github.audiz.playlist.PlaylistDownloadProgress
import io.github.audiz.playlist.PlaylistDownloadReport
import io.github.audiz.settings.SettingsManager
import io.github.audiz.wave.WaveDisplayInfo
import io.github.audiz.wave.WaveManager
import io.github.audiz.wave.WaveTitleFormatter
import io.github.audiz.local.LocalMediaManager
import io.github.audiz.models.CustomMediaSource
import io.github.audiz.models.FolderListing
import io.github.audiz.models.LocalSourceType
import io.github.audiz.models.LastPlaybackSession
import io.github.audiz.models.LastPlaybackType
import io.github.audiz.player.PlaybackSessionManager
import io.github.audiz.tracklist.ArtistAlbumsCoordinator
import io.github.audiz.tracklist.TrackListCoordinator
import io.github.audiz.tracklist.TrackListNavigation
import io.github.audiz.tracklist.TrackListScrollRequest
import io.github.audiz.tracklist.TrackListSort
import io.github.audiz.tracklist.TrackListSortField
import io.github.audiz.util.AppLogger
import io.github.audiz.search.PlaylistTrackIndex
import io.github.audiz.search.SearchSuggestion
import io.github.audiz.search.SearchSuggestionType
import io.github.audiz.search.SuggestionPlaylistRef
import io.github.audiz.search.buildSearchSuggestions
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

enum class TrackPlaySource {
    PLAY,
    NEXT,
    PREV
}

enum class TracksListOrigin {
    HOME,
    SEARCH,
    COLLECTIONS,
    ARTIST_ALBUMS,
    FOLDER_BROWSER,
    MEDIA_LIBRARY,
    MOBILE_PLAYER
}

class SearchViewModel(private val repository: MusicRepository = MusicRepository()) : ViewModel() {

    private val coroutineExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        AppLogger.e("SearchViewModel", "❌ Uncaught coroutine exception: ${throwable.message}")
    }

    private fun launchSafe(block: suspend CoroutineScope.() -> Unit): Job {
        return viewModelScope.launch(Dispatchers.Main.immediate + coroutineExceptionHandler) {
            try {
                block()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                AppLogger.e("SearchViewModel", "❌ Error in safe coroutine: ${t.message}")
            }
        }
    }

    var searchQuery: String
        get() = searchCoordinator.searchQuery
        set(value) { searchCoordinator.searchQuery = value }
    val activeSearchQuery: String?
        get() = searchCoordinator.activeSearchQuery
    var isLoading by mutableStateOf(false)
        private set
    var errorMessage by mutableStateOf<String?>(null)
    val searchResult: SearchResults?
        get() = searchCoordinator.searchResult

    val searchSource: io.github.audiz.search.SearchSource
        get() = searchCoordinator.searchSource

    fun selectSearchSource(source: io.github.audiz.search.SearchSource) =
        searchCoordinator.selectSearchSource(source)

    val loadedTracks: androidx.compose.runtime.snapshots.SnapshotStateList<FullTrackInfo>
        get() = trackListCoordinator.loadedTracks

    var isDownloadedTracksScreen: Boolean
        get() = trackListCoordinator.isDownloadedTracksScreen
        set(value) { trackListCoordinator.isDownloadedTracksScreen = value }

    private var _isTracksListVisible = mutableStateOf(loadAppConfig(AppConfigKeys.TRACKS_LIST_VISIBLE) == "true")
    var isTracksListVisible: Boolean
        get() = _isTracksListVisible.value
        set(value) {
            _isTracksListVisible.value = value
            saveAppConfig(AppConfigKeys.TRACKS_LIST_VISIBLE, value.toString())
        }

    var activeBrowsedFolderSource: CustomMediaSource?
        get() = trackListCoordinator.activeBrowsedFolderSource
        set(value) { trackListCoordinator.activeBrowsedFolderSource = value }
    var activeBrowsedFolderPath: String?
        get() = trackListCoordinator.activeBrowsedFolderPath
        set(value) { trackListCoordinator.activeBrowsedFolderPath = value }
    var tracksListOrigin: TracksListOrigin
        get() = trackListCoordinator.tracksListOrigin
        set(value) { trackListCoordinator.tracksListOrigin = value }

    fun resetBrowsedFolder() = trackListCoordinator.resetBrowsedFolder()

    var activeQueueSource: CustomMediaSource?
        get() = trackListCoordinator.activeQueueSource
        set(value) { trackListCoordinator.activeQueueSource = value }
    var activeQueueFolderPath: String?
        get() = trackListCoordinator.activeQueueFolderPath
        set(value) { trackListCoordinator.activeQueueFolderPath = value }
    var activeQueueFolderName: String?
        get() = trackListCoordinator.activeQueueFolderName
        set(value) { trackListCoordinator.activeQueueFolderName = value }

    val personalPlaylists: androidx.compose.runtime.snapshots.SnapshotStateList<io.github.audiz.models.PersonalPlaylistItemData>
        get() = playlistManager.personalPlaylists
    val isPersonalPlaylistsLoading: Boolean
        get() = playlistManager.isPersonalPlaylistsLoading

    val editorialCharts: androidx.compose.runtime.snapshots.SnapshotStateList<io.github.audiz.models.ChartCollection>
        get() = playlistManager.editorialCharts
    val editorialPlaylists: androidx.compose.runtime.snapshots.SnapshotStateList<PlaylistInfo>
        get() = playlistManager.editorialPlaylists
    val editorialNewReleases: androidx.compose.runtime.snapshots.SnapshotStateList<io.github.audiz.models.NewReleaseAlbum>
        get() = playlistManager.editorialNewReleases
    val isEditorialShowcaseLoading: Boolean
        get() = playlistManager.isEditorialShowcaseLoading
    val chartTrackPositions: Map<String, io.github.audiz.models.ChartPositionInfo>
        get() = trackListCoordinator.chartTrackPositions

    val localPlaylists: androidx.compose.runtime.snapshots.SnapshotStateList<LocalPlaylist>
        get() = playlistManager.localPlaylists
    val isLocalPlaylistsLoading: Boolean
        get() = playlistManager.isLocalPlaylistsLoading

    val userPlaylists: androidx.compose.runtime.snapshots.SnapshotStateList<PlaylistInfo>
        get() = playlistManager.userPlaylists
    val isUserPlaylistsLoading: Boolean
        get() = playlistManager.isUserPlaylistsLoading
    var currentOpenUserPlaylist: PlaylistInfo?
        get() = if (trackListNavigation.isPreview) trackListCoordinator.viewedUserPlaylist else playlistManager.currentOpenUserPlaylist
        set(value) { playlistManager.currentOpenUserPlaylist = value }

    val userPlaylistsTrackIds: androidx.compose.runtime.snapshots.SnapshotStateMap<Long, Set<String>>
        get() = playlistManager.userPlaylistsTrackIds

    var currentScreenTitle: String
        get() = trackListCoordinator.currentScreenTitle
        set(value) { trackListCoordinator.currentScreenTitle = value }

    val currentListArtistId: String?
        get() = trackListCoordinator.currentArtistId

    val currentListArtistName: String?
        get() = trackListCoordinator.currentArtistName

    val artistAlbumsCoordinator = ArtistAlbumsCoordinator(
        scope = viewModelScope,
        repository = repository,
    )

    val isShuffleEnabled: Boolean
        get() = playbackManager.isShuffleEnabled

    fun toggleShuffle() {
        playbackManager.toggleShuffle()
    }

    val allTrackIds: List<String>
        get() = trackListCoordinator.allTrackIds
    val totalTracksCount: Int
        get() = trackListCoordinator.totalTracksCount

    val isLoadingAllPages: Boolean
        get() = trackListCoordinator.isLoadingAllPages

    val canLoadMore: Boolean
        get() = trackListCoordinator.canLoadMore

    val currentTrackListSort: TrackListSort
        get() = trackListCoordinator.sortOrder

    fun selectTrackListSort(field: TrackListSortField) {
        trackListCoordinator.selectSortField(field)
    }

    val downloadingTrackId: String? get() = downloadManager.downloadingTrackId
    val isTrackDownloading: Boolean get() = downloadManager.isTrackDownloading
    val downloadVersion: Int get() = downloadManager.downloadVersion

    val currentAccessToken: String
        get() = settingsManager.currentAccessToken

    var currentSessionCookie: String
        get() = settingsManager.currentSessionCookie
        set(value) { settingsManager.currentSessionCookie = value }

    val ynisonWaveSessionId: String? get() = waveManager.ynisonWaveSessionId
    val isFetchingYnison: Boolean get() = waveManager.isFetchingYnison
    val ynisonHost: String? get() = waveManager.ynisonHost
    val ynisonError: String? get() = waveManager.ynisonError
    val waveRadioSessionId: String? get() = waveManager.waveRadioSessionId
    val waveBatchId: String? get() = waveManager.waveBatchId
    val waveTracks: androidx.compose.runtime.snapshots.SnapshotStateList<FullTrackInfo> get() = waveManager.waveTracks
    val waveCurrentIndex: Int get() = waveManager.waveCurrentIndex
    val isWaveMode: Boolean get() = waveManager.isWaveMode
    val isWaveLoading: Boolean get() = waveManager.isWaveLoading
    val activeWaveTrack: FullTrackInfo? get() = waveManager.activeWaveTrack
    val currentWaveTrack: FullTrackInfo? get() = waveManager.currentWaveTrack
    val wavePastTracks: androidx.compose.runtime.snapshots.SnapshotStateList<FullTrackInfo> get() = waveManager.wavePastTracks
    val waveFutureTracks: androidx.compose.runtime.snapshots.SnapshotStateList<FullTrackInfo> get() = waveManager.waveFutureTracks
    val currentWaveTitle: String? get() = waveManager.currentWaveTitle
    val currentWaveSeeds: List<String> get() = waveManager.currentWaveSeeds
    val activeWaveSource: io.github.audiz.wave.WaveEngineSource get() = waveManager.activeWaveSource
    val recentThematicWaves: List<ThematicWavePreset> get() = waveManager.recentThematicWaves
    val defaultThematicWaves: List<ThematicWavePreset> get() = waveManager.defaultThematicWaves
    val thematicWavePresets: List<ThematicWavePreset> get() = WaveManager.ALL_STYLE_PRESETS
    val personalWaveStations: List<WaveThemeOption> get() = waveManager.personalWaveStations
    val waveCategories: List<WaveThemeCategory> get() = waveManager.waveCategories
    val isWaveCatalogLoading: Boolean get() = waveManager.isWaveCatalogLoading
    val suggestedWaveArtists: List<WaveThemeOption>
        get() = buildSuggestedWaveArtists()
    val quickWaveChips: List<ThematicWavePreset>
        get() = waveManager.buildQuickWaveChips(
            artistWaves = suggestedWaveArtists,
            limit = 4,
            includeOnlineOurWave = isYouTubeEnabled || settingsManager.currentAccessToken.isNotBlank(),
        )
    val currentWaveTrackCandidate: WaveThemeOption?
        get() = buildCurrentTrackWaveCandidate()
    val currentWaveDisplay: WaveDisplayInfo?
        get() {
            val title = currentWaveTitle
            val seeds = currentWaveSeeds
            if (seeds.isEmpty() && (title.isNullOrBlank() || title.equals("Моя Волна", ignoreCase = true))) {
                return null
            }
            return WaveTitleFormatter.format(title, seeds, waveCategories)
        }

    fun formatWavePresetDisplay(title: String?, seeds: List<String>): WaveDisplayInfo =
        WaveTitleFormatter.format(title, seeds, waveCategories)

    val cookieService: YandexCookieService get() = settingsManager.cookieService
    val isExchangingToken: Boolean get() = settingsManager.isExchangingToken
    var authStatusMessage: String?
        get() = settingsManager.authStatusMessage
        set(value) { settingsManager.authStatusMessage = value }
    private val messageEvents = Channel<String>(Channel.CONFLATED)
    val messages = messageEvents.receiveAsFlow()

    private fun showMessage(message: String) {
        messageEvents.trySend(message)
    }

    private val playbackErrorEvents = Channel<String>(Channel.CONFLATED)
    /** Ошибки воспроизведения/загрузки трека: показываются поверх плеера закрываемым уведомлением. */
    val playbackErrors = playbackErrorEvents.receiveAsFlow()

    private val externalExclusiveLikePromptEvents = Channel<FullTrackInfo>(Channel.CONFLATED)
    val externalExclusiveLikePrompts = externalExclusiveLikePromptEvents.receiveAsFlow()

    var storageStatusMessage: String?
        get() = settingsManager.storageStatusMessage
        set(value) { settingsManager.storageStatusMessage = value }

    val plusStatus get() = settingsManager.plusStatus
    fun refreshPlusSubscription() {
        launchSafe { settingsManager.checkPlusSubscription() }
    }

    // 🎚️ Качество скачивания ("1" = low, "2" = high)
    val selectedQuality: String
        get() = settingsManager.selectedQuality

    // 🎨 Тема (Dark, Light, System)
    val appTheme: String
        get() = settingsManager.appTheme

    val accentColor: String
        get() = settingsManager.accentColor

    val accentShade: Float
        get() = settingsManager.accentShade

    val accentTone: Float
        get() = settingsManager.accentTone

    val wallpaperCoordinator = io.github.audiz.settings.WallpaperCoordinator(launchSafe = ::launchSafe)

    fun saveQuality(quality: String) {
        settingsManager.saveQuality(quality)
    }

    fun saveTheme(theme: String) {
        settingsManager.saveTheme(theme)
    }

    fun saveAccentColor(color: String) {
        settingsManager.saveAccentColor(color)
    }

    fun updateAccentShade(shade: Float, persist: Boolean) {
        settingsManager.updateAccentShade(shade, persist)
    }

    fun updateAccentTone(tone: Float, persist: Boolean) {
        settingsManager.updateAccentTone(tone, persist)
    }

    // 📱 Режим интерфейса (Auto, Mobile, Desktop)
    val uiMode: String
        get() = settingsManager.uiMode

    fun saveUiMode(mode: String) {
        settingsManager.saveUiMode(mode)
    }

    val isMobileUi: Boolean
        get() = settingsManager.isMobileUi

    val autoSaveToDiskMode: io.github.audiz.download.AutoSaveToDiskMode
        get() = downloadManager.autoSaveMode
    fun setAutoSaveToDiskMode(mode: io.github.audiz.download.AutoSaveToDiskMode) =
        downloadManager.updateAutoSaveMode(mode)

    val isRecordToDiskActive: Boolean get() = downloadManager.isRecordToDiskActive
    fun toggleRecordToDisk(active: Boolean = !isRecordToDiskActive) = downloadManager.toggleRecordToDisk(active)

    val isRecordOnlyListenedActive: Boolean get() = downloadManager.isRecordOnlyListenedActive
    fun toggleRecordOnlyListened(active: Boolean = !isRecordOnlyListenedActive) = downloadManager.toggleRecordOnlyListened(active)

    fun saveExternalTrackFromPrompt(track: FullTrackInfo) =
        externalLikeSyncCoordinator.saveExternalTrackFromPrompt(track)

    fun enableAutoSaveExternalLikesAndSave(track: FullTrackInfo) {
        downloadManager.updateAutoSaveMode(io.github.audiz.download.AutoSaveToDiskMode.EXTERNAL_LIKES_ONLY)
        externalLikeSyncCoordinator.saveExternalTrackFromPrompt(track)
    }

    val isUiWatchdogActive: Boolean get() = settingsManager.isUiWatchdogEnabled
    fun toggleUiWatchdog(active: Boolean = !isUiWatchdogActive) = settingsManager.toggleUiWatchdog(active)

    val isSpectrumVisualizerEnabled: Boolean get() = settingsManager.isSpectrumVisualizerEnabled
    fun toggleSpectrumVisualizer(enabled: Boolean = !isSpectrumVisualizerEnabled) =
        settingsManager.toggleSpectrumVisualizer(enabled)

    val isLyricsTranslationEnabled: Boolean get() = settingsManager.isLyricsTranslationEnabled
    fun toggleLyricsTranslation(enabled: Boolean = !isLyricsTranslationEnabled) =
        settingsManager.toggleLyricsTranslation(enabled)

    val homeMediaCoordinator: io.github.audiz.settings.HomeMediaCoordinator by lazy {
        io.github.audiz.settings.HomeMediaCoordinator(
            repository = repository,
            settingsManager = settingsManager,
            launchSafe = ::launchSafe,
            getAccessToken = { currentAccessToken },
            getPlayerCoverUri = { playerCoverUri },
            isCurrentTrackLiked = { isCurrentTrackLiked },
            getFirstLikedTrackId = { likedTrackIds.firstOrNull() },
            getLatestHistoryCoverUri = { latestHistoryCoverUri },
        )
    }

    val isHomeHeroBackdropEnabled: Boolean get() = settingsManager.isHomeHeroBackdropEnabled
    fun toggleHomeHeroBackdrop(enabled: Boolean) = settingsManager.toggleHomeHeroBackdrop(enabled)

    val pinnedHomeHeroCoverUri: String? get() = settingsManager.pinnedHomeHeroCoverUri
    val isHomeHeroCoverPinned: Boolean get() = pinnedHomeHeroCoverUri != null

    val isHomeRowCoversEnabled: Boolean get() = settingsManager.isHomeRowCoversEnabled
    fun toggleHomeRowCovers(enabled: Boolean) = settingsManager.toggleHomeRowCovers(enabled)

    val isHomeRowCoversPinned: Boolean get() = settingsManager.isHomeRowCoversPinned
    val pinnedHomeQuickCoverUri: String? get() = settingsManager.pinnedHomeQuickCoverUri
    val pinnedHomeSecondaryCoverUri: String? get() = settingsManager.pinnedHomeSecondaryCoverUri

    val homeLayout: io.github.audiz.ui.HomeLayout get() = settingsManager.homeLayout
    fun saveHomeLayout(layout: io.github.audiz.ui.HomeLayout) = settingsManager.saveHomeLayout(layout)

    val homeFreshSourceKey: String? get() = settingsManager.homeFreshSourceKey
    fun saveHomeFreshSource(key: String?) = settingsManager.saveHomeFreshSource(key)

    val proxySettings: io.github.audiz.network.ProxySettings get() = settingsManager.proxySettings
    val isYouTubeEnabled: Boolean get() = settingsManager.isYouTubeEnabled
    val isSoundCloudEnabled: Boolean get() = settingsManager.isSoundCloudEnabled
    val isTestingProxy: Boolean get() = settingsManager.isTestingProxy
    val proxyTestResult: io.github.audiz.network.ProxyTestResult? get() = settingsManager.proxyTestResult
    private var proxyTestJob: Job? = null

    fun saveProxySettings(settings: io.github.audiz.network.ProxySettings) {
        proxyTestJob?.cancel()
        settingsManager.saveProxySettings(settings)
        youTubeAvailabilityMonitor.invalidate()
        homeFreshTracksCoordinator.clearYouTubePool()
        waveManager.onNetworkOrProxyChanged()
        if (settingsManager.isYouTubeEnabled) {
            refreshYouTubeNewReleases(force = true)
        }
    }

    fun setYouTubeEnabled(enabled: Boolean) {
        if (settingsManager.isYouTubeEnabled == enabled) return
        settingsManager.toggleYouTubeEnabled(enabled)
        youTubeAvailabilityMonitor.invalidate()
        homeFreshTracksCoordinator.clearYouTubePool()
        if (!enabled) {
            youtubeReleasesJob?.cancel()
            youtubeNewReleases.clear()
            if (searchCoordinator.searchSource == io.github.audiz.search.SearchSource.YOUTUBE) {
                searchCoordinator.selectSearchSource(io.github.audiz.search.SearchSource.YANDEX)
            }
            if (latestHistoryCoverUri?.let { !repository.isImageUrlAllowed(it) } == true) {
                latestHistoryCoverUri = null
                refreshLatestHistoryCover()
            }
            refreshHomeFreshTracks()
        } else {
            waveManager.onNetworkOrProxyChanged()
            refreshYouTubeNewReleases(force = true)
        }
        refreshLikesListIfOpen()
    }

    fun setSoundCloudEnabled(enabled: Boolean) {
        if (settingsManager.isSoundCloudEnabled == enabled) return
        settingsManager.toggleSoundCloudEnabled(enabled)
        if (!enabled) {
            if (searchCoordinator.searchSource == io.github.audiz.search.SearchSource.SOUNDCLOUD) {
                searchCoordinator.selectSearchSource(io.github.audiz.search.SearchSource.YANDEX)
            }
            if (latestHistoryCoverUri?.let { !repository.isImageUrlAllowed(it) } == true) {
                latestHistoryCoverUri = null
                refreshLatestHistoryCover()
            }
        }
        refreshLikesListIfOpen()
    }

    private fun refreshLikesListIfOpen() {
        if (trackListNavigation.active.currentCacheKey == "likes") {
            trackListNavigation.active.loadLikesPlaylist()
        }
        if (trackListNavigation.isPreview && trackListCoordinator.currentCacheKey == "likes") {
            trackListCoordinator.loadLikesPlaylist()
        }
    }

    fun testProxyConnection(settings: io.github.audiz.network.ProxySettings) {
        proxyTestJob?.cancel()
        proxyTestJob = viewModelScope.launch {
            settingsManager.testProxyConnection(settings)
            if (settingsManager.proxyTestResult is io.github.audiz.network.ProxyTestResult.Success) {
                if (settings.normalized() == repository.externalHttpClientHolder.currentProxy) {
                    repository.resetExternalSession()
                }
                youTubeAvailabilityMonitor.invalidate()
                waveManager.onNetworkOrProxyChanged()
            }
        }
    }

    val trackTitleMarqueeMode: io.github.audiz.ui.TrackTitleMarqueeMode
        get() = settingsManager.trackTitleMarqueeMode

    fun saveTrackTitleMarqueeMode(mode: io.github.audiz.ui.TrackTitleMarqueeMode) =
        settingsManager.saveTrackTitleMarqueeMode(mode)

    val isCurrentTrackSavingToDisk: Boolean get() = downloadManager.isCurrentTrackSavingToDisk

    val isCurrentTrackLocal: Boolean
        get() {
            val id = playerTrackId ?: currentWaveTrack?.id ?: return false
            return isLocalTrackId(id)
        }

    internal fun saveOrManagePlayerTrack(onManage: (FullTrackInfo) -> Unit) {
        val id = playerTrackId ?: return
        if (isLocalTrackId(id) || isCurrentTrackSavingToDisk) return
        val track = playerActionTrack() ?: return
        val title = playerTrackTitle
        val artist = playerArtistName
        launchSafe {
            val saved = withContext(DispatcherIO) {
                downloadManager.isTrackDownloaded(artist, title)
            }
            if (playerTrackId != id || isCurrentTrackSavingToDisk) return@launchSafe
            if (saved) onManage(track) else downloadManager.downloadTrack(id, title, artist)
        }
    }

    var isSharingTrack by mutableStateOf(false)
        private set

    /** Поделиться текущим воспроизводимым треком через мессенджер (без скачивания на диск) */
    fun shareCurrentTrack() {
        val trackId = playerTrackId ?: currentWaveTrack?.id ?: return
        val title = playerTrackTitle.ifBlank { currentWaveTrack?.title ?: "" }
        val artist = playerArtistName.ifBlank { currentWaveTrack?.artists?.joinToString { it.name } ?: "" }
        val albumId = playerAlbumId ?: currentWaveTrack?.albums?.firstOrNull()?.id

        // Если файл уже скачан или играет с диска — передаем его путь.
        // Иначе трек НЕ скачиваем на диск, передаем пустую строку (отправляется текстовая ссылка).
        val existingFilePath = currentPlayingFilePath?.takeIf { localFileExists(it) }
            ?: downloadManager.getDownloadedTrackPath(artist, title)

        try {
            shareTrackFile(
                filePath = existingFilePath ?: "",
                title = title,
                artist = artist,
                trackId = trackId,
                albumId = albumId
            )
            showMessage("📋 Ссылка на трек скопирована в буфер обмена")
        } catch (e: Exception) {
            errorMessage = "Ошибка при отправке трека: ${e.message}"
        }
    }

    val musicStoragePath: String
        get() = settingsManager.musicStoragePath

    val likedTrackIds: androidx.compose.runtime.snapshots.SnapshotStateSet<String> get() = playlistManager.likedTrackIds

    val dislikedTrackIds: androidx.compose.runtime.snapshots.SnapshotStateSet<String> get() = playlistManager.dislikedTrackIds

    val likesRevision: Long get() = playlistManager.likesRevision

    val likedTracksCount: Int get() = playlistManager.totalLikedCount

    fun isTrackLiked(track: FullTrackInfo): Boolean = playlistManager.isTrackLiked(track)

    val isCurrentTrackLiked: Boolean
        get() {
            playlistManager.likesRevision
            val actionTrack = playerActionTrack()
            if (actionTrack != null && playlistManager.isTrackLiked(actionTrack)) return true
            val id = playerTrackId ?: currentWaveTrack?.id
            val title = playerTrackTitle.ifBlank { currentWaveTrack?.title.orEmpty() }
            val artist = playerArtistName.ifBlank { currentWaveTrack?.artists?.joinToString { it.name }.orEmpty() }
            val artistNames = playerTrackArtists.map { it.name }.ifEmpty { currentWaveTrack?.artists?.map { it.name }.orEmpty() }
            return playlistManager.isTrackLiked(
                trackId = id,
                title = title,
                artist = artist,
                artists = artistNames,
                version = actionTrack?.version ?: currentWaveTrack?.version,
            )
        }

    val isCurrentTrackDisliked: Boolean
        get() {
            val id = playerTrackId ?: currentWaveTrack?.id
            return playlistManager.isTrackDisliked(id)
        }

    /** 🔄 Версия состояния плейлистов (для реактивного обновления UI при добавлении/удалении треков) */
    val playlistsVersion: Long get() = playlistManager.playlistsVersion

    fun toggleLikeCurrentTrack() {
        val trackId = playerTrackId ?: currentWaveTrack?.id ?: return
        val actionTrack = playerActionTrack()
        if (actionTrack != null) {
            playlistManager.toggleLikeTrack(actionTrack)
        } else {
            val title = playerTrackTitle.ifBlank { currentWaveTrack?.title.orEmpty() }
            val artist = playerArtistName.ifBlank { currentWaveTrack?.artists?.joinToString { it.name }.orEmpty() }
            val artists = playerTrackArtists.map { it.name }.ifEmpty { currentWaveTrack?.artists?.map { it.name }.orEmpty() }
            val albumId = playerAlbumId ?: currentWaveTrack?.albums?.firstOrNull()?.id
            playlistManager.toggleLike(
                trackId = trackId,
                albumId = albumId,
                title = title,
                artist = artist,
                artists = artists,
                coverUri = playerCoverUri ?: currentWaveTrack?.coverUri,
                durationMs = playerDurationMs,
                version = currentWaveTrack?.version,
            )
        }
        playbackManager.systemMediaControls.updateLikedState(isCurrentTrackLiked)
        if (actionTrack != null) {
            waveManager.onOurWaveTrackLikeChanged(actionTrack, liked = isCurrentTrackLiked)
        }
    }

    fun toggleLikeTrack(track: FullTrackInfo) {
        playlistManager.toggleLikeTrack(track)
        val likedNow = playlistManager.isTrackLiked(track)
        waveManager.onOurWaveTrackLikeChanged(track, liked = likedNow)
        val currentId = playerTrackId ?: currentWaveTrack?.id
        if (currentId != null && PlaybackQueueManager.isSameTrack(track, currentId)) {
            playbackManager.systemMediaControls.updateLikedState(likedNow)
        }
    }

    /** Всегда поставить дизлайк текущему треку и переключить на следующий */
    fun dislikeCurrentTrackAndSkip() {
        if (isCurrentTrackLocal) {
            playNextTrack(source = TrackPlaySource.PLAY)
            return
        }
        val trackId = playerTrackId ?: currentWaveTrack?.id ?: run {
            playNextTrack(source = TrackPlaySource.PLAY)
            return
        }
        val albumId = playerAlbumId ?: currentWaveTrack?.albums?.firstOrNull()?.id
        playlistManager.dislikeTrack(trackId, albumId) {
            waveManager.markActiveTrackDisliked(trackId)
            playNextTrack(source = TrackPlaySource.PLAY)
        }
        playbackManager.systemMediaControls.updateLikedState(false)
    }

    fun toggleDislikeCurrentTrack() {
        if (isCurrentTrackLocal) return
        val trackId = playerTrackId ?: currentWaveTrack?.id ?: return
        val albumId = playerAlbumId ?: currentWaveTrack?.albums?.firstOrNull()?.id
        playlistManager.toggleDislike(trackId, albumId) {
            waveManager.markActiveTrackDisliked(trackId)
            playNextTrack(source = TrackPlaySource.PLAY)
        }
        val isLikedNow = playlistManager.isTrackLiked(trackId)
        playbackManager.systemMediaControls.updateLikedState(isLikedNow)
    }

    internal val playerTrackRemovalCoordinator: io.github.audiz.player.PlayerTrackRemovalCoordinator by lazy {
        io.github.audiz.player.PlayerTrackRemovalCoordinator(
            playlistManager = playlistManager,
            downloadManager = downloadManager,
            localTrackResolver = localTrackResolver,
            playbackManager = playbackManager,
            playbackSessionManager = playbackSessionManager,
            trackListNavigation = trackListNavigation,
            launchSafe = ::launchSafe,
            getCurrentPlayingFilePath = { currentPlayingFilePath },
            getPlayerTrackId = { playerTrackId },
            getCurrentWaveTrackId = { currentWaveTrack?.id },
            getCurrentOpenUserPlaylist = { currentOpenUserPlaylist },
            isTracksListVisible = { isTracksListVisible },
            getDisplayedCoordinator = { trackListCoordinator },
            onRemoveTrackFromYandexPlaylist = { playlist, track -> removeTrackFromYandexPlaylist(playlist, track) },
            onPlayNextTrack = { source -> playNextTrack(source = source) },
            onRecommendationHidden = { track, artist -> waveManager.onRecommendationHidden(track, artist) },
        )
    }

    fun syncLikedTrackIds() {
        playlistManager.syncLikedTrackIds()
    }

    val settingsManager: SettingsManager = SettingsManager(
        repository = repository,
        onTokenUpdated = { _ ->
            aiFilterCoordinator.resetLikedArtists()
            playlistManager.syncLikedTrackIds()
            aiFilterCoordinator.syncLikedArtists()
            playlistManager.loadPersonalPlaylists()
            playlistManager.loadEditorialShowcase(forceRefresh = true)
            playlistManager.loadUserPlaylists()
            refreshLatestHistoryCover()
            waveManager.loadWaveCatalog(forceRefresh = true)
            loadInitialWave(autoPlay = false)
            refreshPlusSubscription()
        },
        onStoragePathUpdated = { _ ->
            playlistManager.loadPersonalPlaylists()
            playlistManager.loadEditorialShowcase()
            playlistManager.loadUserPlaylists()
            playlistManager.loadLocalPlaylistsFromDisk()
            waveManager.loadWaveCatalog()
        }
    )

    val aiFilterCoordinator: io.github.audiz.addons.AiFilterCoordinator by lazy {
        io.github.audiz.addons.AiFilterCoordinator(
            scope = viewModelScope,
            repository = repository,
            getAccessToken = { settingsManager.currentAccessToken },
            onLikedArtistsUpdated = {
                if (waveManager.isWaveMode && playerIsPlaying) playbackManager.onQueueUpdated()
            },
        )
    }

    val trackOverrideCoordinator: io.github.audiz.addons.TrackOverrideCoordinator by lazy {
        io.github.audiz.addons.TrackOverrideCoordinator(
            scope = viewModelScope,
            getHttpClient = { repository.externalHttpClientHolder.client },
            getStorageBasePath = { settingsManager.musicStoragePath },
            onCatalogChanged = {
                io.github.audiz.stream.LocalStreamProxy.invalidateAllSessions()
                playbackManager.clearResolvedStreamMetaCache()
            },
        )
    }

    private val recentPlaybackHistory = RecentPlaybackHistory(viewModelScope)

    private val waveLoopProtectionStore: io.github.audiz.wave.WaveLoopProtectionStore = io.github.audiz.wave.WaveLoopProtectionStore(
        scope = viewModelScope,
        recentPlaybackHistory = recentPlaybackHistory,
        onQueueRefreshNeeded = {
            if (waveManager.isWaveMode && playerIsPlaying) playbackManager.onQueueUpdated()
        },
    )

    val waveLoopProtectionEnabled: Boolean
        get() = waveLoopProtectionStore.enabled

    val waveLoopHistoryLimit: Int
        get() = waveLoopProtectionStore.historyLimit

    fun setWaveLoopProtection(enabled: Boolean) {
        waveLoopProtectionStore.updateEnabled(enabled)
    }

    fun saveWaveLoopHistoryLimit(limit: Int) {
        waveLoopProtectionStore.updateHistoryLimit(limit)
    }

    private var trackStatsVersion by mutableStateOf(0)

    private val trackPlayStatsStore = io.github.audiz.player.TrackPlayStatsStore(
        scope = viewModelScope,
        getMusicStoragePath = { settingsManager.musicStoragePath },
        onStatsChanged = { trackStatsVersion++ },
    ).also { store ->
        viewModelScope.launch {
            store.loadFromDisk()
            recentPlaybackHistory.awaitLoaded()
            store.bootstrapFromHistoryIfEmpty(recentPlaybackHistory.allEntriesSnapshot())
        }
    }

    private val listeningDailyStore = io.github.audiz.player.ListeningDailyStore(
        scope = viewModelScope,
        getMusicStoragePath = { settingsManager.musicStoragePath },
    ).also { store ->
        viewModelScope.launch { store.loadFromDisk() }
    }

    private val trackLoudnessStore = io.github.audiz.player.TrackLoudnessStore(
        scope = viewModelScope,
        getMusicStoragePath = { settingsManager.musicStoragePath },
    ).also { store ->
        viewModelScope.launch { store.loadFromDisk() }
    }

    private val youTubeAvailabilityMonitor = io.github.audiz.releases.YouTubeAvailabilityMonitor(
        probe = { repository.probeYouTubeReachable() },
        isEnabled = { settingsManager.isYouTubeEnabled },
    )

    private val waveRuntime = WaveRuntimeGraph(
        scope = viewModelScope,
        repository = repository,
        recentPlaybackHistory = recentPlaybackHistory,
        trackPlayStatsStore = trackPlayStatsStore,
        launchSafe = ::launchSafe,
        getMusicStoragePath = { settingsManager.musicStoragePath },
        isWaveTelemetryOptIn = { settingsManager.isWaveTelemetryOptIn },
        proxyHttpClientProvider = {
            if (settingsManager.proxySettings.appliesToExternal()) {
                repository.externalHttpClientHolder.client
            } else {
                null
            }
        },
        getLikedTracksStore = { playlistManager.likedTracksStore },
        getHiddenRecommendationsStore = { playlistManager.hiddenRecommendationsStore },
        isTrackLiked = { track -> playlistManager.isTrackLiked(track) },
        isTrackOrArtistHidden = { track -> playlistManager.isTrackOrArtistHidden(track) },
        awaitLikedStoreLoaded = { playlistManager.awaitLikedStoreLoaded() },
        awaitHiddenStoreLoaded = { playlistManager.awaitHiddenStoreLoaded() },
        getPlaylistsVersion = { playlistManager.playlistsVersion },
        getDownloadVersion = { downloadManager.downloadVersion },
        getLocalPlaylists = { localPlaylists.toList() },
        getUserPlaylists = { userPlaylists.toList() },
        getUserPlaylistTrackIds = { userPlaylistsTrackIds.toMap() },
        getCustomMediaSources = { localMediaManager.customSources.toList() },
        getCustomSourceTracks = { source -> localMediaManager.getTracksForSource(source) },
        getDownloadedTracks = { scanDownloadedTracks(settingsManager.musicStoragePath) },
        hasYandexAccessToken = { settingsManager.currentAccessToken.isNotBlank() },
        isYouTubeEnabled = { settingsManager.isYouTubeEnabled },
        checkYouTubeAvailable = { youTubeAvailabilityMonitor.checkAvailability() },
        getAiFilterMode = { aiFilterCoordinator.aiFilterMode },
        getLikedArtists = { aiFilterCoordinator.likedArtists },
        shouldSkipInAiFilter = { track, likedCheck -> aiFilterCoordinator.shouldSkipInWave(track, likedCheck) },
        isArtistIdLikedInAiFilter = { artists -> aiFilterCoordinator.isArtistIdLiked(artists) },
        getAudioFeaturesByTaste = { trackLoudnessStore.featuresByTasteSnapshot() },
        getSessionRepulsionRing = { waveManager.sessionRepulsionRing },
        isRecentRepeat = waveLoopProtectionStore::isRecentRepeat,
        getLoopProtectionExcludedEntries = waveLoopProtectionStore::excludedEntries,
    )

    private val youTubeNewReleasesCoordinator by lazy {
        io.github.audiz.releases.YouTubeNewReleasesCoordinator(
            repository = repository,
            availability = youTubeAvailabilityMonitor,
            likedTracksStore = playlistManager.likedTracksStore,
            recentPlaybackHistory = recentPlaybackHistory,
            artistSimilarityStore = waveRuntime.artistSimilarityStore,
            isArtistHidden = { artist -> playlistManager.hiddenRecommendationsStore.isArtistHidden(artist) },
            getMusicStoragePath = { settingsManager.musicStoragePath },
        )
    }

    private val youtubeNewReleases = mutableStateListOf<io.github.audiz.models.NewReleaseAlbum>()
    private var youtubeReleasesJob: Job? = null

    private val homeFreshTracksCoordinator by lazy {
        io.github.audiz.releases.HomeFreshTracksCoordinator(
            repository = repository,
            availability = youTubeAvailabilityMonitor,
            fetchEditorialTracks = homeMediaCoordinator::fetchPlaylistTracksForHome,
            isTrackExcluded = { track ->
                playlistManager.isTrackOrArtistHidden(track) ||
                    aiFilterCoordinator.shouldSkipInWave(track) { playlistManager.isTrackLiked(track) }
            },
        )
    }

    val homeFreshTracks = mutableStateListOf<FullTrackInfo>()
    var canReshuffleHomeFreshTracks by mutableStateOf(false)
        private set
    private var homeFreshTracksJob: Job? = null

    val combinedNewReleases: List<io.github.audiz.models.NewReleaseAlbum> by derivedStateOf {
        io.github.audiz.releases.mergeNewReleases(
            yandexReleases = editorialNewReleases.toList(),
            youtubeReleases = youtubeNewReleases.toList(),
        )
    }

    fun refreshYouTubeNewReleases(force: Boolean = false) {
        youtubeReleasesJob?.cancel()
        if (!settingsManager.isYouTubeEnabled) {
            youtubeNewReleases.clear()
            refreshHomeFreshTracks()
            return
        }
        youtubeReleasesJob = viewModelScope.launch {
            val loaded = try {
                youTubeNewReleasesCoordinator.loadPersonalizedReleases(force = force)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w("SearchViewModel", "Не удалось загрузить релизы YouTube: ${e.message}")
                emptyList()
            }
            youtubeNewReleases.clear()
            youtubeNewReleases.addAll(loaded)
            refreshHomeFreshTracks()
        }
    }

    fun refreshHomeFreshTracks() {
        homeFreshTracksJob?.cancel()
        homeFreshTracksJob = viewModelScope.launch {
            val trio = try {
                homeFreshTracksCoordinator.loadTrio(
                    editorialPlaylists = editorialPlaylists.toList(),
                    youtubeReleases = youtubeNewReleases.toList(),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w("SearchViewModel", "Не удалось обновить свежие треки: ${e.message}")
                emptyList()
            }
            if (trio.isNotEmpty()) {
                homeFreshTracks.clear()
                homeFreshTracks.addAll(trio)
            }
            canReshuffleHomeFreshTracks = homeFreshTracksCoordinator.hasEnoughForReshuffle
        }
    }

    fun reshuffleHomeFreshTracks() {
        val currentIds = homeFreshTracks.mapTo(HashSet()) { it.id }
        val next = homeFreshTracksCoordinator.reshuffle(currentIds)
        if (next.isNotEmpty()) {
            homeFreshTracks.clear()
            homeFreshTracks.addAll(next)
        }
        canReshuffleHomeFreshTracks = homeFreshTracksCoordinator.hasEnoughForReshuffle
    }

    val remoteWaveConnectionState: RemoteWaveConnectionUiState
        get() = waveRuntime.remoteConnectionState

    val isWaveTelemetryOptIn: Boolean
        get() = settingsManager.isWaveTelemetryOptIn

    val waveTelemetryQueuedCount: Int
        get() = waveRuntime.telemetryQueueStore.queuedEventsCount

    suspend fun loadWaveTelemetryPreview(): WaveTelemetryPreview =
        waveRuntime.loadWaveTelemetryPreview()

    fun activateRemoteWaveTicket(
        rawTicketOrUri: String,
        onComplete: ((Boolean, String) -> Unit)? = null,
    ) = waveRuntime.activateRemoteWaveTicket(rawTicketOrUri, onComplete)

    fun toggleRemoteWaveEnabled(enabled: Boolean) =
        waveRuntime.toggleRemoteWaveEnabled(enabled, waveManager)

    fun toggleRemoteWaveAbTestEnabled(enabled: Boolean) =
        waveRuntime.toggleRemoteWaveAbTestEnabled(enabled, waveManager)

    fun toggleWaveTelemetryOptIn(enabled: Boolean) =
        waveRuntime.toggleWaveTelemetryOptIn(enabled, settingsManager::toggleWaveTelemetryOptIn)

    fun disconnectRemoteWave() = waveRuntime.disconnectRemoteWave()

    fun refreshRemoteWavePersonalPack(force: Boolean = true) =
        waveRuntime.refreshRemotePersonalPack(force = force)

    val dailyTasteScenes: List<io.github.audiz.wave.TasteSceneWave>
        get() = waveRuntime.homeScenesCoordinator.dailyTasteScenes

    fun refreshDailyTasteScenes() = waveRuntime.refreshDailyTasteScenes()

    fun startTasteSceneWave(scene: io.github.audiz.wave.TasteSceneWave) {
        if (scene.kind == io.github.audiz.wave.TasteSceneKind.LIBRARY_ONLY ||
            scene.kind == io.github.audiz.wave.TasteSceneKind.LIBRARY_PLUS_ONE
        ) {
            waveManager.startTasteSceneWave(scene, emptyList())
            return
        }
        launchSafe {
            val anchors = waveRuntime.homeScenesCoordinator.resolveSceneAnchors(scene)
            waveManager.startTasteSceneWave(scene, anchors)
        }
    }

    val waveManager: WaveManager = WaveManager(
        scope = viewModelScope,
        repository = repository,
        getAccessToken = { settingsManager.currentAccessToken },
        shouldSkipRecommendedTrack = { track ->
            playlistManager.isTrackOrArtistHidden(track) || waveRuntime.shouldSkipTrackByAi(track)
        },
        isRecentRepeat = waveLoopProtectionStore::isRecentRepeat,
        awaitRecentHistory = {
            waveLoopProtectionStore.awaitLoaded()
            recentPlaybackHistory.awaitLoaded()
        },
        onTrackLiked = { trackId -> playlistManager.likedTrackIds.add(trackId.removePrefix("local:").substringBefore(":")) },
        onError = { playbackErrorEvents.trySend(it) },
        getMusicStoragePath = { settingsManager.musicStoragePath },
        ourWaveEngineProvider = { waveRuntime.ourWaveEngine },
        onStationArtistsLoaded = { artists ->
            viewModelScope.launch(DispatcherIO) {
                waveRuntime.artistSimilarityStore.recordStationBatch(artists)
            }
        },
        onWaveAnchorSkip = { anchorArtists, skippedArtist ->
            viewModelScope.launch(DispatcherIO) {
                waveRuntime.artistSimilarityStore.weakenAnchorEdges(anchorArtists, skippedArtist)
            }
        },
        onWaveAnchorPositive = { anchorTracks, targetTrack, liked ->
            viewModelScope.launch(DispatcherIO) {
                waveRuntime.tasteGraphHelper.reinforceWaveVibeInGraph(anchorTracks, targetTrack, liked)
            }
        },
        onResetYouTubeAvailability = { youTubeAvailabilityMonitor.invalidate() },
    ).also { manager ->
        manager.attachOurWaveTraceLogger(waveRuntime.traceLogger)
    }

    val localMediaManager = LocalMediaManager()

    val customMediaSources: androidx.compose.runtime.snapshots.SnapshotStateList<CustomMediaSource>
        get() = localMediaManager.customSources

    val localMediaStatusMessage: String?
        get() = localMediaManager.statusMessage

    val localTrackResolver = LocalTrackResolver { settingsManager.musicStoragePath }

    val downloadManager = DownloadManager(
        scope = viewModelScope,
        repository = repository,
        localTrackResolver = localTrackResolver,
        getSelectedQuality = { settingsManager.selectedQuality },
        getPlayingTrackId = { playerTrackId },
        getPlayingTrackTitle = { playerTrackTitle },
        getPlayingArtistName = { playerArtistName },
        getPlayingFilePath = { currentPlayingFilePath },
        onUpdatePlayingFilePath = { playbackManager.updateCurrentPlayingFilePath(it) },
        onStopPlayback = { playbackManager.stopPlayback() },
        onTrackDeleted = { trackId, wasPlaying, removePlaylistEntries ->
            val cleanId = trackId.removePrefix("local:")
            val queueTracks = trackListNavigation.active.loadedTracks
            val removedIndex = queueTracks.indexOfFirst {
                it.id == trackId || it.realId == trackId ||
                it.id.removePrefix("local:") == cleanId ||
                it.realId?.removePrefix("local:") == cleanId
            }

            trackListNavigation.active.removeTrack(trackId)
            if (trackListNavigation.isPreview) trackListCoordinator.removeTrack(trackId)

            if (removePlaylistEntries) playlistManager.removeTrackFileFromAllPlaylists(cleanId)

            if (isWaveMode) {
                if (wasPlaying && playbackManager.isPlayingUpNextTrack) {
                    waveManager.removeTrackFromQueue(trackId, playNextIfCurrent = false)
                    playNextTrack(source = TrackPlaySource.PLAY)
                } else {
                    waveManager.removeTrackFromQueue(trackId, playNextIfCurrent = wasPlaying)
                }
            } else if (wasPlaying) {
                if (queueTracks.isNotEmpty()) {
                    val nextIndex = if (removedIndex != -1) removedIndex.coerceIn(0, queueTracks.size - 1) else 0
                    val nextTrack = queueTracks[nextIndex]
                    playTrack(
                        trackId = nextTrack.id,
                        trackTitle = nextTrack.title,
                        artistName = nextTrack.artists.joinToString { it.name },
                        albumId = nextTrack.albums.firstOrNull()?.id,
                        isManualSelection = false
                    )
                } else {
                    stopPlayback()
                }
            }
        },
        onAllTracksCleared = {
            trackListNavigation.active.clearAll()
            if (trackListNavigation.isPreview) trackListCoordinator.clearAll()
            stopPlayback()
        },
        onError = { errorMessage = it },
        onStatusMessage = ::showMessage,
        onStorageStatusMessage = { storageStatusMessage = it },
        findTrackInfo = { playbackManager.findTrackInfo(it) },
        getPlayingTrackCoverUrl = { playerCoverUri }
    ).also { it.trackLoudnessStore = trackLoudnessStore }

    val playbackSessionManager = PlaybackSessionManager(viewModelScope)

    private val playbackAnalyticsRecorder = io.github.audiz.player.PlaybackAnalyticsRecorder(
        recentPlaybackHistory = recentPlaybackHistory,
        trackPlayStatsStore = trackPlayStatsStore,
        listeningDailyStore = listeningDailyStore,
        deadTrackIdsStore = waveRuntime.deadTrackIdsStore,
        tasteModelStore = waveRuntime.tasteModelStore,
        waveManager = waveManager,
        getLikedTracksStore = { playlistManager.likedTracksStore },
        findTrackInfo = { playbackManager.findTrackInfo(it) },
        isPlayingUpNextTrack = { playbackManager.isPlayingUpNextTrack },
        isCoverAllowed = repository::isImageUrlAllowed,
        getPlayerTrackTitle = { playerTrackTitle },
        getPlayerArtistName = { playerArtistName },
        getPlayerCoverUri = { playerCoverUri },
        getPlayerDurationMs = { playerDurationMs },
        getLatestHistoryCoverUri = { latestHistoryCoverUri },
        setLatestHistoryCoverUri = { latestHistoryCoverUri = it },
    )

    val playbackManager: PlaybackManager = PlaybackManager(
        scope = viewModelScope,
        repository = repository,
        localTrackResolver = localTrackResolver,
        queueSource = object : PlaybackQueueSource {
            override fun getLoadedTracks(): List<FullTrackInfo> = trackListNavigation.active.loadedTracks
            override fun getSearchTracks(): List<FullTrackInfo> =
                searchResult?.items?.filter { it.type == "track" }?.mapNotNull { it.track?.toFullTrackInfo() } ?: emptyList()
            override suspend fun loadMoreTracks(): Boolean = trackListNavigation.active.loadNextPageChunk()
        },
        waveBridge = waveManager,
        getSelectedQuality = { settingsManager.selectedQuality },
        isRecordToDisk = { downloadManager.isRecordToDiskActive },
        onTrackSavedToDisk = { downloadManager.incrementDownloadVersion() },
        onPlaybackConfirmed = playbackAnalyticsRecorder::onPlaybackConfirmed,
        onPlaybackOutcomeDetails = playbackAnalyticsRecorder::onPlaybackOutcomeDetails,
        onTrackStarted = { trackId, title, artist, cover, isWave, source ->
            if (source == TrackPlaySource.NEXT && isTracksListVisible && !isPreviewingTrackList) {
                requestScrollToPlayingTrack(trackId)
            }
            if (playbackManager.upNextQueue.state.current?.inserted != true) {
                if (isWave) {
                    playbackSessionManager.recordWave(waveManager.currentWaveTitle, waveManager.currentWaveSeeds)
                }
                playbackSessionManager.updateLastTrack(
                    trackId = trackId,
                    trackTitle = title,
                    artistName = artist,
                    coverUri = cover,
                    durationMs = playbackManager.durationMs,
                    trackInfo = playbackManager.findTrackInfo(trackId)
                )
            }
        },
        onError = { playbackErrorEvents.trySend(it) },
        onTrackMetadataChanged = { track ->
            if (playbackManager.upNextQueue.state.current?.inserted != true) {
                playbackSessionManager.updateTrackMetadata(track)
            }
        }
    ).also {
        it.trackLoudnessStore = trackLoudnessStore
        it.checkYouTubeAvailable = { youTubeAvailabilityMonitor.checkAvailability() }
        it.onYouTubeAvailable = { youTubeAvailabilityMonitor.markAvailable() }
        it.isYouTubeEnabled = { settingsManager.isYouTubeEnabled }
        it.isSoundCloudEnabled = { settingsManager.isSoundCloudEnabled }
        it.resolveUnavailableExternalFallback = { track ->
            externalLikeSyncCoordinator.resolvePlaybackFallback(track)
        }
        it.onTrackFallbackResolved = { originalTrackId, resolvedTrack ->
            trackListNavigation.active.replaceTrackById(originalTrackId, resolvedTrack)
            if (trackListNavigation.isPreview) {
                trackListCoordinator.replaceTrackById(originalTrackId, resolvedTrack)
            }
        }
        it.isRecordOnlyListened = { downloadManager.isRecordOnlyListenedActive }
    }

    private val externalLikeSyncCoordinator: io.github.audiz.likes.ExternalLikeSyncCoordinator by lazy {
        io.github.audiz.likes.ExternalLikeSyncCoordinator(
            scope = viewModelScope,
            repository = repository,
            likedTracksStore = playlistManager.likedTracksStore,
            downloadManager = downloadManager,
            getAccessToken = { settingsManager.currentAccessToken },
            isTrackStillLiked = { track -> playlistManager.isTrackLiked(track) },
            onYandexLikeSynced = { yandexTrackId -> playlistManager.likedTrackIds.add(yandexTrackId) },
            onStatusMessage = ::showMessage,
            onPromptSaveExternalExclusive = { track -> externalExclusiveLikePromptEvents.trySend(track) },
        )
    }

    val playlistManager: PlaylistManager = PlaylistManager(
        scope = viewModelScope,
        repository = repository,
        getMusicStoragePath = { settingsManager.musicStoragePath },
        getAccessToken = { settingsManager.currentAccessToken },
        downloadManager = downloadManager,
        onStatusMessage = ::showMessage,
        onError = { errorMessage = it },
        isYouTubeEnabled = { settingsManager.isYouTubeEnabled },
        isSoundCloudEnabled = { settingsManager.isSoundCloudEnabled },
    ).also { manager ->
        manager.onExternalTrackLiked = { track ->
            externalLikeSyncCoordinator.onExternalTrackLiked(track)
        }
    }

    private val trackListNavigation = TrackListNavigation(createTrackListCoordinator())

    val trackListCoordinator: TrackListCoordinator
        get() = trackListNavigation.displayed

    private fun createTrackListCoordinator(): TrackListCoordinator {
        lateinit var coordinator: TrackListCoordinator
        coordinator = TrackListCoordinator(
            scope = viewModelScope,
            repository = repository,
            playbackManager = playbackManager,
            playbackSessionManager = playbackSessionManager,
            playlistManager = playlistManager,
            localMediaManager = localMediaManager,
            getMusicStoragePath = { settingsManager.musicStoragePath },
            hasActiveSearch = { searchResult != null },
            onPlayTrack = { trackId, trackTitle, artistName, albumId, isManual, isWave, source ->
                playTrack(trackId, trackTitle, artistName, albumId, isManual, isWave, source)
            },
            onSetTracksListVisible = { if (trackListCoordinator === coordinator) isTracksListVisible = it },
            onLoadingChanged = { if (trackListCoordinator === coordinator) isLoading = it },
            onError = {
                if (trackListCoordinator === coordinator) {
                    errorMessage = it
                    if (it != null) queueScrollRequest = null
                }
            },
            getLocalHistoryTracks = {
                recentPlaybackHistory.awaitLoaded()
                recentPlaybackHistory.toUniqueTracksNewestFirst(onlyMeaningfulListens = true)
            },
            getAccessToken = { settingsManager.currentAccessToken },
        )
        return coordinator
    }

    private fun closeTrackListPreview() {
        val preview = trackListNavigation.closePreview() ?: return
        preview.dispose()
        isLoading = false
    }

    private fun playbackListForNavigation(): TrackListCoordinator {
        queueScrollRequest = null
        closeTrackListPreview()
        return trackListNavigation.active
    }

    var queueScrollRequest by mutableStateOf<TrackListScrollRequest?>(null)
        private set
    private var queueScrollRequestId = 0L

    fun requestScrollToTrack(trackId: String) {
        queueScrollRequest = TrackListScrollRequest(++queueScrollRequestId, trackId)
    }

    private fun requestScrollToPlayingTrack(trackId: String? = playerTrackId ?: currentWaveTrack?.id) {
        if (trackId == null) return
        val isInQueue = displayedTracks.any { PlaybackQueueManager.isSameTrack(it, trackId) } ||
            (!isShowingWaveQueue && allTrackIds.any { PlaybackQueueManager.isSameTrackId(it, trackId) })
        if (isInQueue) {
            requestScrollToTrack(trackId)
        }
    }

    fun consumeQueueScrollRequest(request: TrackListScrollRequest) {
        if (queueScrollRequest == request) queueScrollRequest = null
    }

    val isPreviewingTrackList: Boolean
        get() = trackListNavigation.isPreview

    val isShowingWaveQueue: Boolean
        get() = isWaveMode && !isPreviewingTrackList

    val displayedTracks: List<FullTrackInfo>
        get() = if (isShowingWaveQueue) waveTracks.toList() else loadedTracks.toList()

    private fun browseTrackList(session: LastPlaybackSession, load: (TrackListCoordinator) -> Unit) {
        queueScrollRequest = null
        closeTrackListPreview()
        val coordinator = createTrackListCoordinator().apply { isBrowsingPreview = true }
        trackListNavigation.browse(coordinator, session)
        load(coordinator)
    }

    val hasPlaybackQueue: Boolean
        get() = trackListNavigation.active.loadedTracks.isNotEmpty() || (isWaveMode && waveTracks.isNotEmpty())

    val yamSyncManager: io.github.audiz.sync.YamSyncManager = io.github.audiz.sync.YamSyncManager(
        scope = viewModelScope,
        getMusicStoragePath = { settingsManager.musicStoragePath },
        onPlaylistsUpdated = { playlistManager.loadLocalPlaylistsFromDisk() }
    ).apply {
        trackLoudnessStore = this@SearchViewModel.trackLoudnessStore
        artistSimilarityStore = waveRuntime.artistSimilarityStore
        trackPlayStatsStore = this@SearchViewModel.trackPlayStatsStore
        tasteModelStore = waveRuntime.tasteModelStore
        getLocalAccountFingerprint = {
            playlistManager.userPlaylists.firstOrNull { it.uid > 0L }?.uid?.let { uid ->
                "uid:${uid.toString().hashCode().toUInt().toString(16)}"
            }
        }
        playlistManager.onLocalPlaylistsChanged = {
            invalidateLocalManifestAndRefresh()
            refreshDailyTasteScenes()
        }
    }

    val audioPlayer: AudioPlayer get() = playbackManager.audioPlayer
    val systemMediaControls: SystemMediaControls get() = playbackManager.systemMediaControls

    val playerVolume: Float get() = playbackManager.volume
    fun changeVolume(volume: Float) = playbackManager.changeVolume(volume)

    val playerCrossfadeSeconds: Int get() = playbackManager.crossfadeSeconds
    fun changeCrossfade(seconds: Int) = playbackManager.changeCrossfade(seconds)

    val isYouTubeVolumeNormalizationEnabled: Boolean get() = playbackManager.isYouTubeVolumeNormalizationEnabled
    fun toggleYouTubeVolumeNormalization(enabled: Boolean) = playbackManager.toggleYouTubeVolumeNormalization(enabled)

    val isYandexVolumeNormalizationEnabled: Boolean get() = playbackManager.isYandexVolumeNormalizationEnabled
    fun toggleYandexVolumeNormalization(enabled: Boolean) = playbackManager.toggleYandexVolumeNormalization(enabled)

    val youtubeLoudnessOffsetDb: Float get() = playbackManager.youtubeLoudnessOffsetDb
    fun setYouTubeLoudnessOffsetDb(offsetDb: Float) = playbackManager.updateYouTubeLoudnessOffsetDb(offsetDb)

    val yandexLoudnessOffsetDb: Float get() = playbackManager.yandexLoudnessOffsetDb
    fun setYandexLoudnessOffsetDb(offsetDb: Float) = playbackManager.updateYandexLoudnessOffsetDb(offsetDb)

    val playerTrackId: String? get() = playbackManager.trackId
    internal val playerTrackArtists by derivedStateOf {
        val id = playerTrackId
        if (id == null) {
            currentWaveTrack?.artists.orEmpty()
        } else {
            val waveTrack = currentWaveTrack
            if (waveTrack != null && PlaybackQueueManager.isSameTrack(waveTrack, id) && waveTrack.artists.isNotEmpty()) {
                waveTrack.artists
            } else {
                playbackManager.findTrackInfo(id)?.artists.orEmpty()
            }
        }
    }
    val playerAlbumId: Long? get() = playbackManager.albumId
    val playerIsPlaying: Boolean get() = playbackManager.isPlaying
    val playerIsPaused: Boolean get() = playbackManager.isPaused
    val playerTrackTitle: String get() = playbackManager.trackTitle
    val playerArtistName: String get() = playbackManager.artistName
    val playerDurationMs: Long get() = playbackManager.durationMs
    val playerPositionMs: Long get() = playbackManager.positionMs
    val playerBitrate: Int? get() = playbackManager.bitrate
    val currentPlayingFilePath: String? get() = playbackManager.currentPlayingFilePath
    val playerCoverUri: String?
        get() {
            val id = playerTrackId
            val isLocal = isLocalTrackId(id)
            if (isLocal) {
                return playbackManager.coverUri
                    ?: loadedTracks.firstOrNull { it.id == id }?.coverUri
                    ?: if (isWaveMode) currentWaveTrack?.takeIf { it.id == id }?.coverUri else null
            }
            return playbackManager.coverUri
                ?: getCurrentPlayingTrackInfo()?.coverUri
                ?: if (isWaveMode) currentWaveTrack?.coverUri else null
        }

    val isNextTrackLoading: Boolean get() = playbackManager.isNextLoading
    val isPrevTrackLoading: Boolean get() = playbackManager.isPrevLoading
    val isPlayTrackLoading: Boolean get() = playbackManager.isPlayLoading
    val plannedNextTrack: FullTrackInfo? get() = playbackManager.plannedNextTrack

    fun getCurrentPlayingTrackInfo(): FullTrackInfo? {
        val id = playerTrackId
        if (id != null) {
            val loaded = playbackManager.findTrackInfo(id)
                ?: loadedTracks.firstOrNull { it.id == id || it.realId == id }
            if (loaded != null) return loaded
            if (currentWaveTrack?.id == id) return currentWaveTrack
            val cleanArtist = playerArtistName.ifBlank { "Unknown Artist" }
            val cleanTitle = playerTrackTitle.ifBlank { "Unknown Track" }
            val filePath = currentPlayingFilePath
            val isLocal = isLocalTrackId(id)
            return FullTrackInfo(
                id = id,
                realId = if (isLocal) (filePath ?: id.removePrefix("local:")) else null,
                title = cleanTitle,
                available = true,
                durationMs = playerDurationMs,
                artists = listOf(FullArtistInfo(id = 0L, name = cleanArtist)),
                albums = listOf(FullAlbumInfo(id = playerAlbumId ?: 0L, title = ""))
            )
        }
        if (isWaveMode) {
            return currentWaveTrack ?: plannedNextTrack
        }
        return plannedNextTrack
    }

    internal fun playerActionTrack(): FullTrackInfo? = getCurrentPlayingTrackInfo() ?: currentWaveTrack

    private data class PlayerLibraryState(
        val trackId: String? = null,
        val savedToDisk: Boolean = false,
        val playlistCount: Int = 0,
    )

    private var playerLibraryState by mutableStateOf(PlayerLibraryState())

    private fun currentTrackSoftLikeLevel(track: FullTrackInfo?): Float {
        trackStatsVersion // Подписка Compose на обновления статистики прослушиваний
        val target = track ?: return 0f
        return trackPlayStatsStore.trackSoftLikeLevel(target)
    }

    internal fun playerUiState(showWavePreview: Boolean): PlayerUiState {
        val currentWave = currentWaveTrack
        val preview = currentWave.takeIf { showWavePreview }
        val trackId = playerTrackId
        val isLocal = isLocalTrackId(trackId ?: currentWave?.id)
        val isWave = isWaveMode || (trackId == null && preview != null)
        val wave = currentWaveDisplay.takeIf { isWave }
        val target = playerActionTrack()
        val library = playerLibraryState.takeIf { it.trackId == target?.id }
        return PlayerUiState(
            trackId = trackId ?: currentWave?.id,
            trackArtists = playerTrackArtists,
            trackTitle = playerTrackTitle.ifEmpty { preview?.title ?: "Выберите трек" },
            artistName = playerArtistName.ifEmpty { preview?.artists?.joinToString { it.name }.orEmpty() },
            coverUri = playerCoverUri ?: currentWave?.coverUri.takeIf { isWave },
            isPlaying = playerIsPlaying,
            isPaused = playerIsPaused,
            durationMs = playerDurationMs,
            volume = playerVolume,
            bitrate = playerBitrate,
            isShuffle = isShuffleEnabled,
            isNextLoading = isNextTrackLoading,
            isPrevLoading = isPrevTrackLoading,
            isPlayLoading = isPlayTrackLoading,
            isFavorite = isCurrentTrackLiked,
            softFavoriteLevel = if (isCurrentTrackLiked) 0f else currentTrackSoftLikeLevel(target),
            isDisliked = !isLocal && isCurrentTrackDisliked,
            isLocalTrack = isLocal,
            isOverriddenStream = !isLocal && playbackManager.isCurrentStreamOverridden,
            canSaveTrack = trackId != null && !isLocal,
            isSavedToDisk = !isLocal && library?.savedToDisk == true,
            isSavingToDisk = !isLocal && isCurrentTrackSavingToDisk,
            isSharing = isSharingTrack,
            hasTrackCandidate = target != null,
            playlistCount = library?.playlistCount ?: 0,
            isWave = isWave,
            waveSource = activeWaveSource,
            waveTitle = wave?.fullTitle,
            waveCompactTitle = wave?.compactTitle,
            waveTags = wave?.tags.orEmpty(),
            isMobile = isMobileUi,
            upNextCount = upNextState.pending.size,
            isSpectrumVisualizerEnabled = isSpectrumVisualizerEnabled,
        )
    }

    init {
        wallpaperCoordinator.loadInitial()
        viewModelScope.launch {
            snapshotFlow { Triple(playerActionTrack(), playlistsVersion, downloadManager.downloadVersion) }
                .collectLatest { (track) ->
                    playerLibraryState = if (track == null) PlayerLibraryState() else withContext(DispatcherIO) {
                        PlayerLibraryState(
                            trackId = track.id,
                            savedToDisk = !track.isLocal && downloadManager.isTrackDownloaded(
                                track.artists.joinToString { it.name }, track.title
                            ),
                            playlistCount = getTrackPlaylistsCount(track),
                        )
                    }
                }
        }
        waveLoopProtectionStore.loadInitialConfig()
        aiFilterCoordinator.loadBundledBlacklist()
        repository.updateTrackOverrideProvider(trackOverrideCoordinator)
        trackOverrideCoordinator.initialize()
        waveRuntime.attachAndStart(
            waveManager = waveManager,
            trackLoudnessStore = trackLoudnessStore,
            isWavePlaybackActiveFlow = snapshotFlow {
                waveManager.isWaveMode &&
                    waveManager.isOurWaveActive &&
                    playbackManager.isPlaying &&
                    !playbackManager.isPaused
            },
        )
        io.github.audiz.ui.CoverImageLoader.repository = repository
        waveManager.attachPlayback(playbackManager)
        playbackManager.isTrackLiked = { id ->
            if (id != null) playlistManager.isTrackLiked(id) else false
        }
        playbackManager.systemMediaControls.setCustomActions(
            onToggleLike = { toggleLikeCurrentTrack() },
            onDislike = { dislikeCurrentTrackAndSkip() }
        )

        loadLocalPlaylistsFromDisk()
        if (currentAccessToken.isNotBlank()) {
            syncLikedTrackIds()
            aiFilterCoordinator.syncLikedArtists()
            loadPersonalPlaylists()
            loadEditorialShowcase()
            loadUserPlaylists()
            refreshLatestHistoryCover()
            loadWaveCatalog()
            launchSafe { settingsManager.checkPlusSubscription() }
        } else {
            loadPersonalPlaylists()
            loadEditorialShowcase()
            loadUserPlaylists()
            loadWaveCatalog()
        }
        viewModelScope.launch {
            playbackManager.restoreUpNextQueue()
            waveLoopProtectionStore.awaitLoaded()
            recentPlaybackHistory.awaitLoaded()
            restoreLastPlaybackSession()
        }
    }

    private fun restoreLastPlaybackSession() {
        try {
            val session = playbackSessionManager.loadSession()
            val wasTracksListVisible = loadAppConfig(AppConfigKeys.TRACKS_LIST_VISIBLE) == "true"
            val savedWaveStyle = waveManager.loadSavedWaveStyle()

            if (session == null || session.type == LastPlaybackType.WAVE) {
                isTracksListVisible = false
                if (currentAccessToken.isNotBlank() || !session?.lastTrackId.isNullOrBlank()) {
                    val seeds = session?.waveSeeds?.takeIf { it.isNotEmpty() } ?: savedWaveStyle?.seeds ?: emptyList()
                    val title = session?.waveTitle ?: savedWaveStyle?.title
                    waveManager.restoreSession(
                        (session ?: LastPlaybackSession(type = LastPlaybackType.WAVE)).copy(
                            waveTitle = title,
                            waveSeeds = seeds
                        )
                    )
                }
                return
            }

            // Если перед закрытием играл плейлист/диск, но у пользователя сохранен стиль Волны,
            // фоном инициализируем этот стиль (без автоплея), чтобы на Главном экране чип и карточка Волны
            // показывали выбранный стиль, а не сбрасывались на «Главное»
            if (currentAccessToken.isNotBlank() && savedWaveStyle != null && savedWaveStyle.seeds.isNotEmpty()) {
                startThematicWave(savedWaveStyle.title, savedWaveStyle.seeds, autoPlay = false)
            }

            restorePlaylistSession(session, wasTracksListVisible)
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            println("SearchViewModel: ⚠️ Ошибка восстановления последней сессии: ${e.message}")
            isTracksListVisible = false
        }
    }

    fun resumeLastSession(session: LastPlaybackSession) {
        if (session.type == LastPlaybackType.WAVE) {
            if (waveManager.waveTracks.isNotEmpty()) {
                playWaveTrack(waveManager.waveCurrentIndex)
            } else if (session.waveSeeds.isNotEmpty()) {
                startThematicWave(session.waveTitle, session.waveSeeds, autoPlay = true)
            } else {
                loadInitialWave(autoPlay = true)
            }
        } else {
            playbackListForNavigation().restorePlaylistSession(session, wasTracksListVisible = true)
        }
    }

    private fun restorePlaylistSession(session: LastPlaybackSession, wasTracksListVisible: Boolean = true) {
        if (session.type == LastPlaybackType.WAVE) {
            resumeLastSession(session)
        } else {
            playbackListForNavigation().restorePlaylistSession(session, wasTracksListVisible)
        }
    }

    fun fetchYnisonSession() {
        waveManager.loadInitialWave(autoPlay = false)
    }

    fun loadInitialWave(autoPlay: Boolean = false, source: TrackPlaySource = TrackPlaySource.PLAY) {
        aiFilterCoordinator.syncLikedArtists()
        if (autoPlay) playbackManager.clearUpNextForSelection()
        waveManager.loadInitialWave(autoPlay, source)
    }

    fun playWaveTrack(
        index: Int = waveCurrentIndex,
        source: TrackPlaySource = TrackPlaySource.PLAY,
        manualPick: Boolean = false,
    ) {
        playbackManager.clearUpNextForSelection()
        playbackSessionManager.recordWave(waveManager.currentWaveTitle, waveManager.currentWaveSeeds)
        if (manualPick) {
            waveManager.playWaveTrackManually(index, source)
        } else {
            waveManager.playWaveTrack(index, source)
        }
    }

    fun playPrevWaveTrack() {
        playbackSessionManager.recordWave(waveManager.currentWaveTitle, waveManager.currentWaveSeeds)
        waveManager.playPrevWaveTrack()
    }

    fun playNextWaveTrack() {
        playbackSessionManager.recordWave(waveManager.currentWaveTitle, waveManager.currentWaveSeeds)
        waveManager.playNextWaveTrack()
    }

    fun togglePlayPauseWave() {
        waveManager.togglePlayPauseWave()
    }

    fun skipWaveTrack() {
        waveManager.skipWaveTrack()
    }

    fun startThematicWave(
        title: String?,
        seeds: List<String>,
        autoPlay: Boolean = true,
        anchorTrack: FullTrackInfo? = null,
    ) {
        aiFilterCoordinator.syncLikedArtists()
        if (autoPlay) playbackManager.clearUpNextForSelection()
        playbackSessionManager.recordWave(title, seeds)
        val resolvedAnchor = anchorTrack
            ?: io.github.audiz.wave.OurWaveSeeds.extractAnchorTrackId(seeds)?.let { anchorId ->
                playbackManager.findTrackInfo(anchorId)
                    ?: getCurrentPlayingTrackInfo()?.takeIf { it.id == anchorId || it.realId == anchorId }
            }
        waveManager.startThematicWave(title, seeds, autoPlay = autoPlay, anchorTrack = resolvedAnchor)
    }

    fun selectWaveTheme(theme: ThematicWavePreset? = null) {
        if (isWaveLoading) return
        if (isWaveMode && currentWaveSeeds == theme?.seeds.orEmpty()) {
            if (playerIsPaused || !playerIsPlaying) togglePlayPauseWave()
            return
        }
        if (theme == null) resetToDefaultWave() else startThematicWave(theme.title, theme.seeds)
    }

    fun loadWaveCatalog(forceRefresh: Boolean = false) {
        waveManager.loadWaveCatalog(forceRefresh = forceRefresh)
    }

    fun startArtistWave(artistId: String, artistName: String) {
        val cleanId = artistId.trim()
        if (cleanId.isBlank() || cleanId == "0") return
        val title = artistName.trim().ifBlank { "Волна по артисту" }
        startThematicWave(title, listOf("artist:$cleanId"))
    }

    fun refreshDefaultThematicWaves() {
        waveManager.refreshDefaultThematicWaves()
    }

    private fun buildCurrentTrackWaveCandidate(): WaveThemeOption? =
        waveRuntime.homeScenesCoordinator.buildCurrentTrackWaveCandidate(
            track = getCurrentPlayingTrackInfo(),
            hasYandexAccessToken = currentAccessToken.isNotBlank(),
        )

    private fun buildSuggestedWaveArtists(): List<WaveThemeOption> =
        waveRuntime.homeScenesCoordinator.buildSuggestedWaveArtists(
            likedArtists = aiFilterCoordinator.likedArtists,
            wavePastTracks = wavePastTracks,
            loadedTracks = loadedTracks,
        )

    fun collectGenreAffinityWeights(): Map<String, Int> =
        waveRuntime.homeScenesCoordinator.collectGenreAffinityWeights(
            recentThematicWaves = recentThematicWaves,
            personalWaveStations = personalWaveStations,
            currentTrack = getCurrentPlayingTrackInfo(),
            wavePastTracks = wavePastTracks,
            loadedTracks = loadedTracks,
            likedTrackIds = likedTrackIds,
        )

    fun resetToDefaultWave() {
        playbackManager.clearUpNextForSelection()
        playbackSessionManager.recordWave(null, emptyList())
        waveManager.resetToDefaultWave()
    }

    fun saveNewToken(tokenOrUrl: String, onComplete: ((Boolean) -> Unit)? = null) {
        settingsManager.saveNewToken(tokenOrUrl, onComplete)
    }

    fun saveNewSession(tokenOrCookie: String) {
        settingsManager.saveNewSession(tokenOrCookie)
    }

    fun exchangeTokenForSession(tokenOrUrl: String, onComplete: ((Boolean) -> Unit)? = null) {
        settingsManager.exchangeTokenForSession(tokenOrUrl, onComplete)
    }

    fun saveMusicPath(newPath: String) {
        settingsManager.saveMusicPath(newPath)
    }

    var highlightedTrackId by mutableStateOf<String?>(null)
        private set

    fun highlightTrack(trackId: String) {
        highlightedTrackId = trackId
        viewModelScope.launch {
            delay(4000)
            if (highlightedTrackId == trackId) {
                highlightedTrackId = null
            }
        }
    }

    private val searchCoordinator: io.github.audiz.search.SearchCoordinator by lazy {
        io.github.audiz.search.SearchCoordinator(
            repository = repository,
            localMediaManager = localMediaManager,
            launchSafe = ::launchSafe,
            getMusicStoragePath = { settingsManager.musicStoragePath },
            getAccessToken = { currentAccessToken },
            getLocalPlaylistsSnapshot = { localPlaylists.toList() },
            getUserPlaylistsSnapshot = { userPlaylists.toList() },
            getUserPlaylistTrackIdsSnapshot = { userPlaylistsTrackIds.toMap() },
            onPlayExternalTrackId = ::playTrackByExternalId,
            onError = { errorMessage = it },
            onSearchCleared = {
                if (!trackListNavigation.isPreview) currentOpenUserPlaylist = null
            },
            isYouTubeEnabled = { settingsManager.isYouTubeEnabled },
            isSoundCloudEnabled = { settingsManager.isSoundCloudEnabled },
        )
    }

    fun getCachedLocalTracks(): List<FullTrackInfo> = searchCoordinator.getCachedLocalTracks()

    fun getSearchSuggestions(query: String): Flow<List<SearchSuggestion>> =
        searchCoordinator.getSearchSuggestions(query)

    fun selectSearchSuggestion(suggestion: SearchSuggestion) {
        searchCoordinator.cancelSearch()
        searchQuery = suggestion.title
        val playlistRef = suggestion.playlist
        when {
            playlistRef != null -> {
                val targetTrackId = suggestion.localTrack?.id ?: suggestion.track?.id
                openTrackInPlaylist(playlistRef, targetTrackId, suggestion.title)
            }
            suggestion.type == SearchSuggestionType.LOCAL_TRACK -> suggestion.localTrack?.let {
                openLocalTrackInDownloadedList(it)
            } ?: performSearch()
            suggestion.type == SearchSuggestionType.ARTIST -> suggestion.artist?.let {
                loadArtistTracks(it.id, it.name)
            } ?: performSearch()
            else -> performSearch()
        }
    }

    private fun openTrackInPlaylist(
        playlistRef: SuggestionPlaylistRef,
        trackId: String?,
        trackTitle: String,
    ) {
        searchQuery = trackTitle
        clearSearch()
        closeArtistTracks()

        when (playlistRef) {
            is SuggestionPlaylistRef.Local -> openLocalPlaylist(playlistRef.playlist)
            is SuggestionPlaylistRef.Yandex -> loadPlaylist(playlistRef.playlist)
        }

        if (!trackId.isNullOrBlank()) {
            requestScrollToTrack(trackId)
            highlightTrack(trackId)
        }
    }

    fun openLocalTrackInDownloadedList(track: FullTrackInfo) {
        searchQuery = track.title
        clearSearch()
        closeArtistTracks()

        val filePath = (track.realId ?: track.id.removePrefix("local:")).replace('\\', '/')
        val storagePath = settingsManager.musicStoragePath.trim().replace('\\', '/')

        val matchingCustomSource = localMediaManager.customSources.firstOrNull { src ->
            val srcPath = src.path.trim().replace('\\', '/')
            when (src.type) {
                LocalSourceType.FOLDER -> filePath == srcPath || filePath.startsWith(srcPath.trimEnd('/') + "/")
                LocalSourceType.SINGLE_FILE -> filePath.equals(srcPath, ignoreCase = true)
                LocalSourceType.PLAYLIST_FILE -> {
                    localMediaManager.parseM3uFile(src.path).any { it.replace('\\', '/').equals(filePath, ignoreCase = true) }
                }
            }
        }

        val inStoragePath = storagePath.isNotBlank() && (
            filePath == storagePath || filePath.startsWith(storagePath.trimEnd('/') + "/")
        )

        if (matchingCustomSource != null && (!inStoragePath || matchingCustomSource.path.length >= storagePath.length)) {
            when (matchingCustomSource.type) {
                LocalSourceType.FOLDER -> {
                    openFolderPlaylist(
                        folderPath = matchingCustomSource.path,
                        folderName = matchingCustomSource.name,
                        source = matchingCustomSource,
                        restoreTrackId = null,
                        isRecursive = true,
                        origin = TracksListOrigin.HOME
                    )
                }
                else -> {
                    openCustomSource(matchingCustomSource)
                }
            }
        } else {
            loadDownloadedTracksPlaylist()
        }

        requestScrollToTrack(track.id)
        highlightTrack(track.id)
    }

    fun performSearch() = searchCoordinator.performSearch()

    fun clearSearch() = searchCoordinator.clearSearch()

    fun loadDownloadedTracksPlaylist(restoreTrackId: String? = null) {
        if (restoreTrackId == null) {
            browseTrackList(LastPlaybackSession(type = LastPlaybackType.DOWNLOADED, title = "Загруженная музыка")) {
                it.loadDownloadedTracksPlaylist(previewOnly = true)
            }
        } else {
            playbackListForNavigation().loadDownloadedTracksPlaylist(restoreTrackId)
        }
    }

    fun loadArtistTracks(artistId: String, artistName: String? = null, restoreTrackId: String? = null) {
        queueScrollRequest = null
        val origin = tracksListOrigin
        if (restoreTrackId != null) {
            playbackListForNavigation().loadArtistTracks(artistId, artistName, restoreTrackId)
            return
        }
        closeTrackListPreview()
        val coordinator = createTrackListCoordinator().apply { isBrowsingPreview = true }
        trackListNavigation.browse(
            coordinator,
            LastPlaybackSession(
                type = LastPlaybackType.ARTIST,
                artistId = artistId,
                artistName = artistName,
                title = if (!artistName.isNullOrBlank()) "Треки: $artistName" else "Треки исполнителя"
            )
        )
        coordinator.loadArtistTracks(artistId, artistName, recordPlaybackSession = false)
        coordinator.tracksListOrigin = if (searchResult != null) TracksListOrigin.SEARCH else origin
    }

    fun playTrackFromDisplayedList(trackId: String, trackTitle: String, artistName: String) {
        if (trackListNavigation.isPreview) {
            val previousQueue = trackListNavigation.active
            val session = trackListNavigation.selectTrack()
            previousQueue.dispose()
            if (session != null) playbackSessionManager.recordSession(session)
            trackListCoordinator.isBrowsingPreview = false
            playlistManager.currentOpenUserPlaylist = trackListCoordinator.viewedUserPlaylist
            playTrack(trackId, trackTitle, artistName)
        } else {
            val waveIndex = if (isWaveMode) waveTracks.indexOfFirst { PlaybackQueueManager.isSameTrack(it, trackId) } else -1
            if (waveIndex >= 0) playWaveTrack(waveIndex, manualPick = true)
            else if (!isShowingWaveQueue) playTrack(trackId, trackTitle, artistName)
        }
    }

    private var artistLookupJob: Job? = null

    fun openCurrentTrackArtist(
        artist: FullArtistInfo? = null,
        onOpened: () -> Unit = {},
    ) {
        val track = getCurrentPlayingTrackInfo() ?: return
        val artistName = artist?.name?.takeIf { it.isNotBlank() } ?: playerArtistName
        artistLookupJob?.cancel()
        artistLookupJob = launchSafe {
            try {
                val resolved = withContext(DispatcherIO) {
                    resolvePlayerArtist(
                        track = track,
                        fallbackName = artistName,
                        getTrackDetails = { repository.getTracksDetails(listOf(it)).result.firstOrNull() },
                        searchArtists = { name ->
                            repository.searchInstant(name).items.mapNotNull { it.artist }
                        },
                        preferredArtist = artist,
                    )
                }
                if (resolved == null) {
                    errorMessage = "Не удалось найти исполнителя «$artistName» в каталоге Яндекс Музыки."
                    return@launchSafe
                }
                loadArtistTracks(resolved.id.toString(), resolved.name)
                tracksListOrigin = TracksListOrigin.MOBILE_PLAYER
                onOpened()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errorMessage = "Не удалось открыть треки исполнителя: ${e.message}"
            }
        }
    }

    private fun browseOrRestore(
        session: LastPlaybackSession,
        restoreTrackId: String?,
        load: (TrackListCoordinator) -> Unit
    ) {
        if (restoreTrackId == null) browseTrackList(session, load) else load(playbackListForNavigation())
    }

    fun loadPlaylist(playlist: PlaylistInfo, restoreTrackId: String? = null, origin: TracksListOrigin? = null) = browseOrRestore(
        LastPlaybackSession(type = LastPlaybackType.YANDEX_USER_PLAYLIST, uid = playlist.uid,
            kind = playlist.kind, uuid = playlist.playlistUuid, title = playlist.title), restoreTrackId
    ) { it.loadPlaylist(playlist, restoreTrackId, origin) }

    fun loadAlbumTracks(
        albumId: Long,
        albumTitle: String,
        restoreTrackId: String? = null,
        origin: TracksListOrigin? = null
    ) = browseOrRestore(
        LastPlaybackSession(type = LastPlaybackType.ALBUM, albumId = albumId, title = albumTitle), restoreTrackId
    ) { it.loadAlbumTracks(albumId, albumTitle, restoreTrackId, origin) }

    fun openArtistAlbums(artistId: String, artistName: String) {
        closeArtistTracks()
        artistAlbumsCoordinator.open(artistId, artistName)
    }

    fun closeArtistAlbums(returnToArtistTracks: Boolean = true) {
        val targetId = artistAlbumsCoordinator.artistId
        val targetName = artistAlbumsCoordinator.artistName
        artistAlbumsCoordinator.close()
        if (returnToArtistTracks && !targetId.isNullOrBlank()) {
            loadArtistTracks(targetId, targetName.takeIf { it.isNotBlank() })
        }
    }

    fun openArtistAlbum(album: ArtistAlbumInfo) {
        val browseId = album.externalBrowseId
        if (!browseId.isNullOrBlank()) {
            loadPlaylistByUuid(browseId, album.displayTitle, origin = TracksListOrigin.ARTIST_ALBUMS)
        } else {
            loadAlbumTracks(album.id, album.displayTitle, origin = TracksListOrigin.ARTIST_ALBUMS)
        }
    }

    fun loadChart(
        chart: io.github.audiz.models.ChartCollection,
        origin: TracksListOrigin? = null,
        restoreTrackId: String? = null
    ) = browseOrRestore(
        LastPlaybackSession(type = LastPlaybackType.YANDEX_CHART, chartId = chart.chartId, title = chart.title),
        restoreTrackId
    ) { it.loadChart(chart.chartId, chart.title, preloadedChart = chart, origin = origin, restoreTrackId = restoreTrackId) }

    fun loadPlaylistTracks(
        uid: Long,
        kind: Long,
        playlistTitle: String? = null,
        restoreTrackId: String? = null,
        origin: TracksListOrigin? = null
    ) = browseOrRestore(
        LastPlaybackSession(type = LastPlaybackType.YANDEX_USER_PLAYLIST, uid = uid, kind = kind, title = playlistTitle), restoreTrackId
    ) { it.loadPlaylistTracks(uid, kind, playlistTitle, restoreTrackId, origin) }

    fun loadPlaylistByUuid(
        uuid: String,
        playlistTitle: String? = null,
        restoreTrackId: String? = null,
        origin: TracksListOrigin? = null
    ) = browseOrRestore(
        LastPlaybackSession(type = LastPlaybackType.YANDEX_UUID, uuid = uuid, title = playlistTitle), restoreTrackId
    ) { it.loadPlaylistByUuid(uuid, playlistTitle, restoreTrackId, origin) }

    fun loadLikesPlaylist(restoreTrackId: String? = null) = browseOrRestore(
        LastPlaybackSession(type = LastPlaybackType.YANDEX_LIKES, title = "Мне нравится"), restoreTrackId
    ) { it.loadLikesPlaylist(restoreTrackId) }

    fun loadHistory(restoreTrackId: String? = null) = browseOrRestore(
        LastPlaybackSession(type = LastPlaybackType.YANDEX_HISTORY, title = "История прослушиваний"), restoreTrackId
    ) { it.loadHistory(restoreTrackId) }

    var latestHistoryCoverUri by mutableStateOf<String?>(null)
        private set

    fun refreshLatestHistoryCover() {
        launchSafe {
            recentPlaybackHistory.awaitLoaded()
            val localCover = recentPlaybackHistory.latestCoverUri(
                onlyMeaningfulListens = true,
                isCoverAllowed = repository::isImageUrlAllowed,
            )
            if (!localCover.isNullOrBlank()) {
                latestHistoryCoverUri = localCover
            }
            if (currentAccessToken.isBlank()) return@launchSafe
            val cover = withContext(DispatcherIO) {
                try {
                    repository.getLatestHistoryCoverUri()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
            if (!cover.isNullOrBlank() && latestHistoryCoverUri.isNullOrBlank()) {
                latestHistoryCoverUri = cover
            }
        }
    }

    fun loadPersonalPlaylists() {
        playlistManager.loadPersonalPlaylists()
    }

    fun loadEditorialShowcase(forceRefresh: Boolean = false) {
        playlistManager.loadEditorialShowcase(forceRefresh = forceRefresh)
        refreshYouTubeNewReleases(force = forceRefresh)
        refreshHomeFreshTracks()
        refreshDailyTasteScenes()
    }

    fun openNewRelease(
        release: io.github.audiz.models.NewReleaseAlbum,
        origin: TracksListOrigin = TracksListOrigin.HOME,
    ) {
        val browseId = release.externalBrowseId
        if (!browseId.isNullOrBlank()) {
            loadPlaylistByUuid(browseId, release.title, origin = origin)
        } else {
            loadAlbumTracks(release.id, release.title, origin = origin)
        }
    }

    fun loadUserPlaylists() {
        playlistManager.loadUserPlaylists()
    }

    fun loadLocalPlaylistsFromDisk() {
        playlistManager.loadLocalPlaylistsFromDisk()
    }

    fun createLocalPlaylist(title: String, description: String = ""): LocalPlaylist {
        return playlistManager.createLocalPlaylist(title, description)
    }

    fun renameLocalPlaylist(playlistId: String, newTitle: String) {
        playlistManager.renameLocalPlaylist(playlistId, newTitle)
    }

    fun deleteLocalPlaylist(playlistId: String, deleteDownloadedTracks: Boolean = false) {
        playlistManager.deleteLocalPlaylist(playlistId, deleteDownloadedTracks)
    }

    fun applyLocalPlaylistRemoval(
        playlistId: String,
        deletePlaylist: Boolean,
        deleteDownloadedTracks: Boolean
    ) {
        playlistManager.applyLocalPlaylistRemoval(playlistId, deletePlaylist, deleteDownloadedTracks)
    }

    /**
     * 🎵 Добавить трек в локальный плейлист.
     * ⚡ Если трек еще не скачан на диск — автоматически скачивает его!
     */
    fun addTrackToLocalPlaylist(playlistId: String, track: FullTrackInfo, onComplete: ((Boolean) -> Unit)? = null) {
        playlistManager.addTrackToLocalPlaylist(playlistId, track, onComplete)
    }

    fun addTrackToYandexPlaylist(playlist: PlaylistInfo, track: FullTrackInfo, onComplete: ((Boolean) -> Unit)? = null) {
        playlistManager.addTrackToYandexPlaylist(playlist, track, onComplete)
    }

    fun removeTrackFromYandexPlaylist(
        playlist: PlaylistInfo,
        track: FullTrackInfo,
        onComplete: ((Boolean) -> Unit)? = null
    ): Job? =
        playlistManager.removeTrackFromYandexPlaylist(
            playlist = playlist,
            track = track,
            onTrackRemoved = { cleanTrackId ->
                if (currentOpenUserPlaylist?.kind == playlist.kind) {
                    trackListCoordinator.removeTrack(cleanTrackId)
                    trackListCoordinator.removeTrack(track.id)
                }
            },
            onComplete = onComplete
        )

    suspend fun loadYandexPlaylistDetails(playlist: PlaylistInfo): io.github.audiz.models.YandexPlaylistDetails? {
        return playlistManager.loadYandexPlaylistDetails(playlist)
    }

    fun isTrackInLocalPlaylist(playlist: LocalPlaylist, track: FullTrackInfo): Boolean {
        return playlistManager.isTrackInLocalPlaylist(playlist, track)
    }

    fun isTrackInAnyPlaylist(track: FullTrackInfo): Boolean {
        return playlistManager.isTrackInAnyPlaylist(track)
    }

    fun getTrackPlaylistsCount(track: FullTrackInfo): Int {
        return playlistManager.getTrackPlaylistsCount(track)
    }

    fun removeTrackFromLocalPlaylist(playlistId: String, track: FullTrackInfo) {
        playlistManager.removeTrackFromLocalPlaylist(
            playlistId = playlistId,
            track = track,
            onTrackRemoved = { cleanPath ->
                val playlist = localPlaylists.firstOrNull { it.id == playlistId }
                if (isDownloadedTracksScreen && currentScreenTitle == playlist?.title) {
                    trackListCoordinator.removeTrackFromLoaded { it.realId == cleanPath || it.id == track.id }
                }
            }
        )
    }

    fun createYandexPlaylist(title: String, onComplete: ((PlaylistInfo?) -> Unit)? = null) {
        playlistManager.createYandexPlaylist(title, onComplete)
    }

    fun renameYandexPlaylist(playlist: PlaylistInfo, newTitle: String, onComplete: ((Boolean) -> Unit)? = null) {
        val oldTitle = playlist.title
        val cleanTitle = newTitle.trim().ifBlank { oldTitle }
        playlistManager.renameYandexPlaylist(playlist, newTitle) { success ->
            if (success) {
                if (currentOpenUserPlaylist?.kind == playlist.kind) {
                    val isOffline = currentScreenTitle.contains("[Офлайн-кеш]")
                    currentScreenTitle = if (isOffline) "$cleanTitle [Офлайн-кеш]" else cleanTitle
                }
            }
            onComplete?.invoke(success)
        }
    }

    fun removeTrackFromLocalPlaylist(playlistId: String, trackPathOrId: String) {
        playlistManager.removeTrackFromLocalPlaylist(
            playlistId = playlistId,
            trackPathOrId = trackPathOrId,
            onTrackRemoved = { cleanPath ->
                val playlist = localPlaylists.firstOrNull { it.id == playlistId }
                if (isDownloadedTracksScreen && currentScreenTitle == playlist?.title) {
                    trackListCoordinator.removeTrackFromLoaded { it.realId == cleanPath || it.id == trackPathOrId }
                }
            }
        )
    }

    /**
     * 📂 Открыть локальный плейлист для просмотра; явный запуск задаётся через autoPlayFirst.
     */
    fun openLocalPlaylist(
        playlist: LocalPlaylist,
        restoreTrackId: String? = null,
        autoPlayFirst: Boolean = false
    ) {
        if (!autoPlayFirst && restoreTrackId == null) {
            browseTrackList(
                LastPlaybackSession(type = LastPlaybackType.LOCAL_PLAYLIST, id = playlist.id, title = playlist.title)
            ) { it.openLocalPlaylist(playlist, previewOnly = true) }
        } else {
            playbackListForNavigation().openLocalPlaylist(playlist, restoreTrackId, autoPlayFirst)
        }
    }

    val activePlaylistDownloadProgress: PlaylistDownloadProgress?
        get() = playlistManager.activeDownloadProgress

    val lastPlaylistDownloadReport: PlaylistDownloadReport?
        get() = playlistManager.lastDownloadReport

    fun dismissPlaylistDownloadReport() {
        playlistManager.dismissDownloadReport()
    }

    val currentTrackListSourceKey: String?
        get() = trackListCoordinator.currentCacheKey

    fun downloadYandexPlaylistToLocal(playlist: PlaylistInfo) {
        playlistManager.downloadYandexPlaylistToLocal(playlist)
    }

    fun downloadCurrentTrackListToLocal() {
        val active = trackListCoordinator
        if (active.isDownloadedTracksScreen) return
        val cleanTitle = active.currentScreenTitle.removeSuffix(" [Офлайн-кеш]").trim().ifBlank { "Мой плейлист" }
        val sourceKey = active.currentCacheKey ?: cleanTitle
        playlistManager.downloadTrackListToLocal(
            title = cleanTitle,
            trackIds = active.allTrackIds.toList(),
            knownTracks = active.loadedTracks.toList(),
            description = active.viewedUserPlaylist?.description ?: "",
            sourceKey = sourceKey
        )
    }

    fun downloadSelectedTracksToLocal(selectedTracks: List<FullTrackInfo>) {
        val active = trackListCoordinator
        if (active.isDownloadedTracksScreen || selectedTracks.isEmpty()) return
        val cleanTitle = active.currentScreenTitle.removeSuffix(" [Офлайн-кеш]").trim().ifBlank { "Мой плейлист" }
        val sourceKey = active.currentCacheKey ?: cleanTitle
        playlistManager.downloadTrackListToLocal(
            title = cleanTitle,
            trackIds = selectedTracks.map { it.id },
            knownTracks = selectedTracks,
            description = active.viewedUserPlaylist?.description ?: "",
            sourceKey = sourceKey,
        )
    }

    fun getUndownloadedExternalTracksInCurrentList(): List<FullTrackInfo> {
        @Suppress("UNUSED_VARIABLE")
        val version = downloadManager.downloadVersion
        val active = trackListCoordinator
        if (active.isDownloadedTracksScreen || active.currentCacheKey != "likes") return emptyList()
        return active.loadedTracks.filter { track ->
            val enabledExternal = (io.github.audiz.external.isYouTubeTrackId(track.id) && settingsManager.isYouTubeEnabled) ||
                (io.github.audiz.external.isSoundCloudTrackId(track.id) && settingsManager.isSoundCloudEnabled)
            if (!enabledExternal || isLocalTrackId(track.realId)) return@filter false
            val artist = track.artists.firstOrNull()?.name?.trim().orEmpty()
            val formattedTitle = LocalTrackResolver.formatTrackTitle(track.title, track.version)
            downloadManager.getDownloadedTrackPath(artist, formattedTitle) == null &&
                downloadManager.getDownloadedTrackPath(track.artists.joinToString(", ") { it.name }, formattedTitle) == null
        }
    }

    fun downloadExternalTracksInCurrentListToLocal() {
        val externalTracks = getUndownloadedExternalTracksInCurrentList()
        if (externalTracks.isEmpty()) {
            showMessage("✅ Все внешние любимые треки уже сохранены на диск")
            return
        }
        val onlyYouTube = externalTracks.all { io.github.audiz.external.isYouTubeTrackId(it.id) }
        val title = if (onlyYouTube) "Любимые из YouTube" else "Любимые внешние треки"
        playlistManager.downloadTrackListToLocal(
            title = title,
            trackIds = externalTracks.map { it.id },
            knownTracks = externalTracks,
            sourceKey = "likes_external",
            createLocalPlaylist = false,
        )
    }

    fun cancelPlaylistDownload() {
        playlistManager.cancelPlaylistDownload()
    }

    fun exportLocalPlaylist(playlistId: String): String {
        return playlistManager.exportLocalPlaylist(playlistId)
    }

    fun addCustomSource(path: String, customName: String? = null): CustomMediaSource? {
        return localMediaManager.addSource(path, customName)?.also {
            refreshDailyTasteScenes()
        }
    }

    fun removeCustomSource(id: String) {
        localMediaManager.removeSource(id)
        refreshDailyTasteScenes()
    }

    fun openCustomSource(source: CustomMediaSource, restoreTrackId: String? = null) {
        if (restoreTrackId == null) {
            browseTrackList(LastPlaybackSession(
                type = LastPlaybackType.CUSTOM_SOURCE, sourceId = source.id, path = source.path, title = source.name
            )) { it.openCustomSource(source, previewOnly = true) }
        } else {
            playbackListForNavigation().openCustomSource(source, restoreTrackId)
        }
    }

    fun browseFolder(folderPath: String, rootPath: String? = null): FolderListing {
        return trackListCoordinator.browseFolder(folderPath, rootPath)
    }

    fun playFolder(
        folderPath: String,
        folderName: String,
        source: CustomMediaSource? = null,
        isRecursive: Boolean = true
    ) = playbackListForNavigation().playFolder(folderPath, folderName, source, isRecursive)

    /**
     * 📁 Просмотреть треки папки или восстановить её сессию по restoreTrackId.
     */
    fun openFolderPlaylist(
        folderPath: String,
        folderName: String,
        source: CustomMediaSource? = null,
        restoreTrackId: String? = null,
        isRecursive: Boolean = true,
        origin: TracksListOrigin = if (source != null) TracksListOrigin.FOLDER_BROWSER else TracksListOrigin.HOME
    ) {
        if (restoreTrackId == null) {
            browseTrackList(
                LastPlaybackSession(
                    type = LastPlaybackType.CUSTOM_FOLDER,
                    sourceId = source?.id,
                    path = folderPath,
                    title = folderName,
                    isRecursive = isRecursive
                )
            ) { it.openFolderPlaylist(folderPath, folderName, source, isRecursive = isRecursive, previewOnly = true, origin = origin) }
        } else {
            playbackListForNavigation().openFolderPlaylist(folderPath, folderName, source, restoreTrackId, isRecursive, origin = origin)
        }
    }

    /**
     * 🎵 Воспроизвести отдельный локальный трек и сформировать очередь из треков папки
     */
    fun playSingleLocalTrack(
        track: FullTrackInfo,
        folderTracks: List<FullTrackInfo> = listOf(track),
        folderName: String? = null,
        folderPath: String? = null,
        source: CustomMediaSource? = null
    ) = playbackListForNavigation().playSingleLocalTrack(track, folderTracks, folderName, folderPath, source)

    fun loadNextPage() = trackListCoordinator.loadNextPage()

    fun loadAllRemainingPages() = trackListCoordinator.loadAllRemainingPages()

    fun downloadTrack(trackId: String, trackTitle: String, artistName: String) =
        downloadManager.downloadTrack(trackId, trackTitle, artistName)

    fun saveTrackToCustomFolder(
        track: FullTrackInfo,
        targetDirectory: String,
        customFileName: String? = null,
        onComplete: ((String?) -> Unit)? = null
    ) = downloadManager.saveTrackToCustomFolder(track, targetDirectory, customFileName, onComplete)

    fun saveTrackToFilePath(
        track: FullTrackInfo,
        targetFilePath: String,
        onComplete: ((String?) -> Unit)? = null
    ) = downloadManager.saveTrackToFilePath(track, targetFilePath, onComplete)

    fun deleteTrack(trackId: String, trackTitle: String, artistName: String) {
        val cleanId = trackId.removePrefix("local:")
        val foundTrack = loadedTracks.firstOrNull {
            it.id == trackId || it.realId == trackId ||
            it.id.removePrefix("local:") == cleanId ||
            it.realId?.removePrefix("local:") == cleanId
        }
        val effectiveTrackId: String = when {
            isLocalTrackId(trackId) -> trackId
            !foundTrack?.realId.isNullOrBlank() -> foundTrack!!.realId!!
            foundTrack != null && isLocalTrackId(foundTrack.id) -> foundTrack.id
            else -> trackId
        }
        val playingPath = currentPlayingFilePath?.removePrefix("local:")
        val isCurrentlyPlayingThis = (playerTrackId == trackId || playerTrackId?.removePrefix("local:") == cleanId || playingPath == cleanId)
        val finalTrackId = if (isCurrentlyPlayingThis && playingPath != null && !isLocalTrackId(effectiveTrackId)) {
            playingPath
        } else {
            effectiveTrackId
        }
        val effectiveTitle = trackTitle.ifBlank { foundTrack?.title ?: "" }
        val effectiveArtist = artistName.ifBlank { foundTrack?.artists?.joinToString { it.name } ?: "" }
        downloadManager.deleteTrack(finalTrackId, effectiveTitle, effectiveArtist)
    }

    fun clearPlaylistsCache() = downloadManager.clearPlaylistsCache()

    fun clearAllDownloadedMusic() = downloadManager.clearAllDownloadedMusic()

    fun sanitizeKeepSpaces(input: String): String = downloadManager.sanitizeKeepSpaces(input)

    /**
     * Проверка, скачан ли трек на диск (в HQ или LQ или в корневую папку)
     */
    fun isTrackDownloaded(artistName: String, trackTitle: String): Boolean =
        downloadManager.isTrackDownloaded(artistName, trackTitle)



    fun closeArtistTracks() {
        queueScrollRequest = null
        val wasPreview = trackListNavigation.isPreview
        closeTrackListPreview()
        isTracksListVisible = false
        if (!wasPreview) {
            isDownloadedTracksScreen = false
            tracksListOrigin = TracksListOrigin.HOME
            resetBrowsedFolder()
        }
    }

    fun toggleQueueView() {
        queueScrollRequest = null
        val wasPreview = trackListNavigation.isPreview
        closeTrackListPreview()
        if (wasPreview) isTracksListVisible = false
        trackListCoordinator.toggleQueueView(
            isWaveMode = isWaveMode,
            waveTracks = waveTracks,
            waveTitle = currentWaveDisplay?.compactTitle ?: waveManager.currentWaveTitle,
            isTracksListVisible = isTracksListVisible,
            setTracksListVisible = { isTracksListVisible = it }
        )
        if (isTracksListVisible) requestScrollToPlayingTrack()
    }

    fun openQueueView(origin: TracksListOrigin = TracksListOrigin.HOME) {
        queueScrollRequest = null
        closeTrackListPreview()
        trackListCoordinator.openQueueView(
            origin = origin,
            isWaveMode = isWaveMode,
            waveTracks = waveTracks,
            waveTitle = currentWaveDisplay?.compactTitle ?: waveManager.currentWaveTitle
        )
        if (isTracksListVisible) requestScrollToPlayingTrack()
    }

    fun playTrack(
        trackId: String,
        trackTitle: String,
        artistName: String,
        albumId: Long? = null,
        isManualSelection: Boolean = true,
        isWave: Boolean = false,
        source: TrackPlaySource = TrackPlaySource.PLAY,
        coverUriOverride: String? = null,
    ) {
        val cleanId = trackId.removePrefix("local:")
        val targetCoverUri = coverUriOverride ?: loadedTracks.firstOrNull {
            it.id == trackId || it.realId == trackId ||
            it.id.removePrefix("local:") == cleanId ||
            it.realId?.removePrefix("local:") == cleanId
        }?.coverUri
            ?: searchResult?.items?.firstOrNull {
                it.track?.id == trackId || it.track?.id?.removePrefix("local:") == cleanId
            }?.track?.coverUri
            ?: waveManager.currentWaveTrack?.takeIf {
                it.id == trackId || it.id.removePrefix("local:") == cleanId
            }?.coverUri

        if (!isWave) {
            waveManager.resetWaveMode()
            playbackSessionManager.updateLastTrack(
                trackId = trackId,
                trackTitle = trackTitle,
                artistName = artistName,
                coverUri = targetCoverUri
            )
        }

        playbackManager.playTrack(
            targetTrackId = trackId,
            targetTrackTitle = trackTitle,
            targetArtistName = artistName,
            targetAlbumId = albumId,
            targetCoverUri = targetCoverUri,
            isManualSelection = isManualSelection,
            isWave = isWave,
            source = source
        )
    }

    /** Запуск трека вне списка: передаём плееру полные метаданные (обложка, длительность). */
    fun playStandaloneTrack(track: FullTrackInfo) {
        playbackManager.standaloneTrack = track
        playTrack(
            trackId = track.id,
            trackTitle = track.title,
            artistName = track.artists.joinToString(", ") { it.name },
            albumId = track.albums.firstOrNull()?.id,
            coverUriOverride = track.coverUri,
        )
    }

    /**
     * Мгновенно запускает выбранный трек с главной, оставаясь на главной,
     * и параллельно загружает источник в активную очередь воспроизведения без открытия экрана списка.
     */
    fun playHomeFreshTrack(track: FullTrackInfo) {
        closeTrackListPreview()
        val active = trackListNavigation.active
        val trio = homeFreshTracks.toList()
        if (trio.isNotEmpty()) {
            active.loadedTracks.clear()
            active.loadedTracks.addAll(trio)
            playbackManager.refreshUpNextPreload()
        }
        playStandaloneTrack(track)
    }

    fun playStatisticsTrackList(tracks: List<FullTrackInfo>, startTrack: FullTrackInfo? = null) {
        val first = startTrack ?: tracks.firstOrNull() ?: return
        closeTrackListPreview()
        val active = trackListNavigation.active
        if (tracks.isNotEmpty()) {
            active.loadedTracks.clear()
            active.loadedTracks.addAll(tracks)
            playbackManager.refreshUpNextPreload()
        }
        playStandaloneTrack(first)
    }

    fun playTrackByExternalId(trackId: String) =
        playbackListForNavigation().playTrackByExternalId(trackId)

    fun playTrackForceLQ(
        trackId: String,
        trackTitle: String,
        artistName: String,
        source: TrackPlaySource = TrackPlaySource.PLAY
    ) {
        playbackManager.playTrackForceLQ(
            targetTrackId = trackId,
            targetTrackTitle = trackTitle,
            targetArtistName = artistName,
            source = source
        )
    }

    fun togglePlayPause() = playbackManager.togglePlayPause()

    fun stopPlayback() = playbackManager.stopPlayback()

    fun seekPlayer(positionMs: Long) = playbackManager.seekTo(positionMs)

    fun setAppForeground(inForeground: Boolean) = playbackManager.setAppForeground(inForeground)

    val upNextState get() = playbackManager.upNextQueue.state
    val upNextContinuationTitle get() = if (isWaveMode) {
        currentWaveDisplay?.compactTitle?.takeIf { it.isNotBlank() } ?: "Моя Волна"
    } else {
        trackListNavigation.active.currentScreenTitle
    }

    fun addToUpNext(track: FullTrackInfo, first: Boolean = false) {
        playbackManager.addToUpNext(track, first)
        showMessage(if (first) "Трек будет играть следующим" else "Трек добавлен в очередь «Далее»")
    }

    fun removeFromUpNext(key: Long) {
        playbackManager.upNextQueue.remove(key)
        playbackManager.refreshUpNextPreload()
    }

    fun moveUpNext(key: Long, offset: Int) {
        playbackManager.upNextQueue.move(key, offset)
        playbackManager.refreshUpNextPreload()
    }

    fun moveUpNextTo(fromIndex: Int, toIndex: Int, refreshPreload: Boolean = true) {
        playbackManager.upNextQueue.moveTo(fromIndex, toIndex)
        if (refreshPreload) {
            playbackManager.refreshUpNextPreload()
        }
    }

    fun finishUpNextReorder() {
        playbackManager.refreshUpNextPreload()
    }

    fun clearUpNext() {
        playbackManager.upNextQueue.clearPending()
        playbackManager.refreshUpNextPreload()
    }

    fun playNextTrack(currentId: String? = playerTrackId, source: TrackPlaySource = TrackPlaySource.NEXT) {
        try {
            playbackManager.playNextTrack(currentId, source)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            AppLogger.e("SearchViewModel", "Ошибка playNextTrack: ${t.message}")
        }
    }

    fun playPrevTrack(currentId: String? = playerTrackId, source: TrackPlaySource = TrackPlaySource.PREV) {
        try {
            playbackManager.playPrevTrack(currentId, source)
        } catch (t: Throwable) {
            AppLogger.e("SearchViewModel", "Ошибка playPrevTrack: ${t.message}")
        }
    }

    val trackDetailsCoordinator: io.github.audiz.player.TrackDetailsCoordinator by lazy {
        io.github.audiz.player.TrackDetailsCoordinator(
            repository = repository,
            downloadManager = downloadManager,
            getActiveTrack = ::playerActionTrack,
            isTranslationEnabled = { isLyricsTranslationEnabled },
            getEditorialCharts = { editorialCharts },
            getLocalPlaylists = { localPlaylists },
            isTrackInLocalPlaylist = ::isTrackInLocalPlaylist,
            getUserPlaylists = { userPlaylists },
            getUserPlaylistsTrackIds = { userPlaylistsTrackIds },
        )
    }

    val tasteStatistics: io.github.audiz.wave.TasteStatisticsSnapshot?
        get() = waveRuntime.diagnosticsCoordinator.tasteStatistics
    val isTasteStatisticsLoading: Boolean
        get() = waveRuntime.diagnosticsCoordinator.isTasteStatisticsLoading
    val isTasteExporting: Boolean
        get() = waveRuntime.diagnosticsCoordinator.isTasteExporting
    val tasteExportPath: String?
        get() = waveRuntime.diagnosticsCoordinator.tasteExportPath
    val tasteExportMessage: String?
        get() = waveRuntime.diagnosticsCoordinator.tasteExportMessage

    fun refreshTasteStatistics() {
        waveRuntime.diagnosticsCoordinator.refreshTasteStatistics()
    }

    fun exportWaveDiagnostics() {
        waveRuntime.diagnosticsCoordinator.exportWaveDiagnostics()
    }

    override fun onCleared() {
        super.onCleared()
        artistAlbumsCoordinator.dispose()
        waveRuntime.close()
        trackPlayStatsStore.close()
        listeningDailyStore.close()
        trackLoudnessStore.close()
        playbackManager.release()
    }
}

