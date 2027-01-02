package io.github.audiz

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.runtime.snapshots.SnapshotStateSet
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.audiz.addons.AiFilterCoordinator
import io.github.audiz.addons.TrackOverrideCoordinator
import io.github.audiz.api.MusicRepository
import io.github.audiz.download.AutoSaveToDiskMode
import io.github.audiz.download.DownloadManager
import io.github.audiz.likes.ExternalLikeSyncCoordinator
import io.github.audiz.likes.UserCollectionStore
import io.github.audiz.local.LocalMediaManager
import io.github.audiz.models.ArtistAlbumInfo
import io.github.audiz.models.ChartCollection
import io.github.audiz.models.ChartPositionInfo
import io.github.audiz.models.CustomMediaSource
import io.github.audiz.models.FolderListing
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LastPlaybackSession
import io.github.audiz.models.LastPlaybackType
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.models.NewReleaseAlbum
import io.github.audiz.models.PersonalPlaylistItemData
import io.github.audiz.models.PlaylistInfo
import io.github.audiz.models.SearchResults
import io.github.audiz.models.ThematicWavePreset
import io.github.audiz.models.WaveThemeCategory
import io.github.audiz.models.WaveThemeOption
import io.github.audiz.models.YandexPlaylistDetails
import io.github.audiz.network.ProxySettings
import io.github.audiz.network.ProxyTestResult
import io.github.audiz.player.ListeningDailyStore
import io.github.audiz.player.LocalTrackResolver
import io.github.audiz.player.PlaybackAnalyticsRecorder
import io.github.audiz.player.PlaybackManager
import io.github.audiz.player.PlaybackQueueManager
import io.github.audiz.player.PlaybackQueueSource
import io.github.audiz.player.PlaybackRepeatMode
import io.github.audiz.player.PlaybackSessionManager
import io.github.audiz.player.PlayerPresentationCoordinator
import io.github.audiz.player.PlayerTrackRemovalCoordinator
import io.github.audiz.player.PlayerUiState
import io.github.audiz.player.RecentPlaybackHistory
import io.github.audiz.player.SleepTimerController
import io.github.audiz.player.SleepTimerState
import io.github.audiz.player.TrackDetailsCoordinator
import io.github.audiz.player.TrackLoudnessStore
import io.github.audiz.player.TrackPlayStatsStore
import io.github.audiz.playlist.PlaylistDownloadProgress
import io.github.audiz.playlist.PlaylistDownloadReport
import io.github.audiz.playlist.PlaylistManager
import io.github.audiz.releases.HomeFeedCoordinator
import io.github.audiz.releases.YouTubeAvailabilityMonitor
import io.github.audiz.search.SearchCoordinator
import io.github.audiz.search.SearchSource
import io.github.audiz.search.SearchSuggestion
import io.github.audiz.settings.HomeMediaCoordinator
import io.github.audiz.settings.SettingsManager
import io.github.audiz.settings.WallpaperCoordinator
import io.github.audiz.stream.LocalStreamProxy
import io.github.audiz.sync.YamSyncManager
import io.github.audiz.tracklist.ArtistAlbumsCoordinator
import io.github.audiz.tracklist.TrackListActionsCoordinator
import io.github.audiz.tracklist.TrackListCoordinator
import io.github.audiz.tracklist.TrackListNavigation
import io.github.audiz.tracklist.TrackListScrollRequest
import io.github.audiz.tracklist.TrackListSort
import io.github.audiz.tracklist.TrackListSortField
import io.github.audiz.ui.CoverImageLoader
import io.github.audiz.ui.HomeLayout
import io.github.audiz.ui.TrackTitleMarqueeMode
import io.github.audiz.util.AppLogger
import io.github.audiz.wave.OurWaveSeeds
import io.github.audiz.wave.TasteSceneKind
import io.github.audiz.wave.TasteSceneWave
import io.github.audiz.wave.TasteStatisticsSnapshot
import io.github.audiz.wave.WaveDisplayInfo
import io.github.audiz.wave.WaveEngineSource
import io.github.audiz.wave.WaveLoopProtectionStore
import io.github.audiz.wave.WaveManager
import io.github.audiz.wave.WaveRuntimeGraph
import io.github.audiz.wave.WaveTitleFormatter
import io.github.audiz.wave.remote.RemoteWaveConnectionUiState
import io.github.audiz.wave.telemetry.WaveTelemetryPreview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

enum class TrackPlaySource {
    PLAY,
    NEXT,
    PREV,
}

enum class TracksListOrigin {
    HOME,
    SEARCH,
    COLLECTIONS,
    ARTIST_ALBUMS,
    FOLDER_BROWSER,
    MEDIA_LIBRARY,
    MOBILE_PLAYER,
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
    val searchSource: SearchSource
        get() = searchCoordinator.searchSource

    fun selectSearchSource(source: SearchSource) = searchCoordinator.selectSearchSource(source)

    val loadedTracks: SnapshotStateList<FullTrackInfo>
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

    val personalPlaylists: SnapshotStateList<PersonalPlaylistItemData>
        get() = playlistManager.personalPlaylists
    val isPersonalPlaylistsLoading: Boolean
        get() = playlistManager.isPersonalPlaylistsLoading

    val editorialCharts: SnapshotStateList<ChartCollection>
        get() = playlistManager.editorialCharts
    val editorialPlaylists: SnapshotStateList<PlaylistInfo>
        get() = playlistManager.editorialPlaylists
    val editorialNewReleases: SnapshotStateList<NewReleaseAlbum>
        get() = playlistManager.editorialNewReleases
    val isEditorialShowcaseLoading: Boolean
        get() = playlistManager.isEditorialShowcaseLoading
    val chartTrackPositions: Map<String, ChartPositionInfo>
        get() = trackListCoordinator.chartTrackPositions

    val localPlaylists: SnapshotStateList<LocalPlaylist>
        get() = playlistManager.localPlaylists
    val isLocalPlaylistsLoading: Boolean
        get() = playlistManager.isLocalPlaylistsLoading

    val userPlaylists: SnapshotStateList<PlaylistInfo>
        get() = playlistManager.userPlaylists
    val isUserPlaylistsLoading: Boolean
        get() = playlistManager.isUserPlaylistsLoading
    var currentOpenUserPlaylist: PlaylistInfo?
        get() = if (trackListNavigation.isPreview) trackListCoordinator.viewedUserPlaylist else playlistManager.currentOpenUserPlaylist
        set(value) { playlistManager.currentOpenUserPlaylist = value }

    val userPlaylistsTrackIds: SnapshotStateMap<Long, Set<String>>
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

    fun toggleShuffle() = playbackManager.toggleShuffle()

    fun setShuffleEnabled(enabled: Boolean) = playbackManager.setShuffleEnabled(enabled)

    val repeatMode: PlaybackRepeatMode
        get() = playbackManager.repeatMode

    fun cycleRepeatMode(): PlaybackRepeatMode = playbackManager.cycleRepeatMode()

    fun setRepeatMode(mode: PlaybackRepeatMode) = playbackManager.setRepeatMode(mode)

    internal val musicRepository: MusicRepository
        get() = repository

    suspend fun getLocalHistoryTracksSnapshot(): List<FullTrackInfo> {
        recentPlaybackHistory.awaitLoaded()
        return recentPlaybackHistory.toUniqueTracksNewestFirst(onlyMeaningfulListens = true)
    }

    val allTrackIds: List<String> get() = trackListCoordinator.allTrackIds
    val totalTracksCount: Int get() = trackListCoordinator.totalTracksCount
    val isLoadingAllPages: Boolean get() = trackListCoordinator.isLoadingAllPages
    val canLoadMore: Boolean get() = trackListCoordinator.canLoadMore
    val currentTrackListSort: TrackListSort get() = trackListCoordinator.sortOrder

    fun selectTrackListSort(field: TrackListSortField) = trackListCoordinator.selectSortField(field)

    val downloadingTrackId: String? get() = downloadManager.downloadingTrackId
    val isTrackDownloading: Boolean get() = downloadManager.isTrackDownloading
    val downloadVersion: Int get() = downloadManager.downloadVersion

    val currentAccessToken: String get() = settingsManager.currentAccessToken
    var currentSessionCookie: String
        get() = settingsManager.currentSessionCookie
        set(value) { settingsManager.currentSessionCookie = value }

    val ynisonWaveSessionId: String? get() = waveManager.ynisonWaveSessionId
    val isFetchingYnison: Boolean get() = waveManager.isFetchingYnison
    val ynisonHost: String? get() = waveManager.ynisonHost
    val ynisonError: String? get() = waveManager.ynisonError
    val waveRadioSessionId: String? get() = waveManager.waveRadioSessionId
    val waveBatchId: String? get() = waveManager.waveBatchId
    val waveTracks: SnapshotStateList<FullTrackInfo> get() = waveManager.waveTracks
    val waveCurrentIndex: Int get() = waveManager.waveCurrentIndex
    val isWaveMode: Boolean get() = waveManager.isWaveMode
    val isWaveLoading: Boolean get() = waveManager.isWaveLoading
    val activeWaveTrack: FullTrackInfo? get() = waveManager.activeWaveTrack
    val currentWaveTrack: FullTrackInfo? get() = waveManager.currentWaveTrack
    val wavePastTracks: SnapshotStateList<FullTrackInfo> get() = waveManager.wavePastTracks
    val waveFutureTracks: SnapshotStateList<FullTrackInfo> get() = waveManager.waveFutureTracks
    val currentWaveTitle: String? get() = waveManager.currentWaveTitle
    val currentWaveSeeds: List<String> get() = waveManager.currentWaveSeeds
    val activeWaveSource: WaveEngineSource get() = waveManager.activeWaveSource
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

    val selectedQuality: String get() = settingsManager.selectedQuality
    val appTheme: String get() = settingsManager.appTheme
    val accentColor: String get() = settingsManager.accentColor
    val accentShade: Float get() = settingsManager.accentShade
    val accentTone: Float get() = settingsManager.accentTone

    val wallpaperCoordinator = WallpaperCoordinator(launchSafe = ::launchSafe)

    fun saveQuality(quality: String) = settingsManager.saveQuality(quality)
    fun saveTheme(theme: String) = settingsManager.saveTheme(theme)
    fun saveAccentColor(color: String) = settingsManager.saveAccentColor(color)
    fun updateAccentShade(shade: Float, persist: Boolean) = settingsManager.updateAccentShade(shade, persist)
    fun updateAccentTone(tone: Float, persist: Boolean) = settingsManager.updateAccentTone(tone, persist)

    val uiMode: String get() = settingsManager.uiMode
    fun saveUiMode(mode: String) = settingsManager.saveUiMode(mode)
    val isMobileUi: Boolean get() = settingsManager.isMobileUi

    val autoSaveToDiskMode: AutoSaveToDiskMode get() = downloadManager.autoSaveMode
    fun setAutoSaveToDiskMode(mode: AutoSaveToDiskMode) = downloadManager.updateAutoSaveMode(mode)

    val isRecordToDiskActive: Boolean get() = downloadManager.isRecordToDiskActive
    fun toggleRecordToDisk(active: Boolean = !isRecordToDiskActive) = downloadManager.toggleRecordToDisk(active)

    val isRecordOnlyListenedActive: Boolean get() = downloadManager.isRecordOnlyListenedActive
    fun toggleRecordOnlyListened(active: Boolean = !isRecordOnlyListenedActive) =
        downloadManager.toggleRecordOnlyListened(active)

    fun saveExternalTrackFromPrompt(track: FullTrackInfo) =
        externalLikeSyncCoordinator.saveExternalTrackFromPrompt(track)

    fun enableAutoSaveExternalLikesAndSave(track: FullTrackInfo) {
        downloadManager.updateAutoSaveMode(AutoSaveToDiskMode.EXTERNAL_LIKES_ONLY)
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

    val homeMediaCoordinator: HomeMediaCoordinator by lazy {
        HomeMediaCoordinator(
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

    val homeLayout: HomeLayout get() = settingsManager.homeLayout
    fun saveHomeLayout(layout: HomeLayout) = settingsManager.saveHomeLayout(layout)

    val homeFreshSourceKey: String? get() = settingsManager.homeFreshSourceKey
    fun saveHomeFreshSource(key: String?) = settingsManager.saveHomeFreshSource(key)

    val proxySettings: ProxySettings get() = settingsManager.proxySettings
    val isYouTubeEnabled: Boolean get() = settingsManager.isYouTubeEnabled
    val isSoundCloudEnabled: Boolean get() = settingsManager.isSoundCloudEnabled
    val isTestingProxy: Boolean get() = settingsManager.isTestingProxy
    val proxyTestResult: ProxyTestResult? get() = settingsManager.proxyTestResult
    val isTestingGateway: Boolean get() = settingsManager.isTestingGateway
    val gatewayTestResult: ProxyTestResult? get() = settingsManager.gatewayTestResult
    private var proxyTestJob: Job? = null
    private var gatewayTestJob: Job? = null

    fun saveProxySettings(settings: ProxySettings) {
        proxyTestJob?.cancel()
        gatewayTestJob?.cancel()
        settingsManager.saveProxySettings(settings)
        youTubeAvailabilityMonitor.invalidate()
        homeFeedCoordinator.clearYouTubePool()
        waveManager.onNetworkOrProxyChanged(forceRebuildTail = true)
        if (settingsManager.isYouTubeEnabled) {
            refreshYouTubeNewReleases(force = true)
        }
    }

    fun setYouTubeEnabled(enabled: Boolean) {
        if (settingsManager.isYouTubeEnabled == enabled) return
        settingsManager.toggleYouTubeEnabled(enabled)
        youTubeAvailabilityMonitor.invalidate()
        homeFeedCoordinator.clearYouTubePool()
        if (!enabled) {
            if (searchCoordinator.searchSource == SearchSource.YOUTUBE) {
                searchCoordinator.selectSearchSource(SearchSource.YANDEX)
            }
            homeFeedCoordinator.onYouTubeDisabled()
            waveManager.onNetworkOrProxyChanged(forceRebuildTail = true)
        } else {
            waveManager.onNetworkOrProxyChanged(forceRebuildTail = true)
            refreshYouTubeNewReleases(force = true)
        }
        refreshLikesListIfOpen()
    }

    private fun onManagedYouTubeAccessChanged(active: Boolean, shouldAutoEnableYouTube: Boolean) {
        viewModelScope.launch {
            repository.youTubeMusicClient.onProxyChanged()
            if (active && shouldAutoEnableYouTube) {
                waveRuntime.remoteWaveCoordinator.markManagedYouTubeAutoEnabledApplied()
                if (!settingsManager.isYouTubeEnabled) {
                    setYouTubeEnabled(true)
                    return@launch
                }
            }
            youTubeAvailabilityMonitor.invalidate()
            homeFeedCoordinator.clearYouTubePool()
            waveManager.onNetworkOrProxyChanged(forceRebuildTail = true)
            if (active && settingsManager.isYouTubeEnabled) {
                refreshYouTubeNewReleases(force = true)
            }
        }
    }

    fun setSoundCloudEnabled(enabled: Boolean) {
        if (settingsManager.isSoundCloudEnabled == enabled) return
        settingsManager.toggleSoundCloudEnabled(enabled)
        if (!enabled) {
            if (searchCoordinator.searchSource == SearchSource.SOUNDCLOUD) {
                searchCoordinator.selectSearchSource(SearchSource.YANDEX)
            }
            homeFeedCoordinator.clearDisallowedHistoryCoverIfNeeded()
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

    fun testProxyConnection(settings: ProxySettings) {
        proxyTestJob?.cancel()
        proxyTestJob = viewModelScope.launch {
            settingsManager.testProxyConnection(settings)
            if (settingsManager.proxyTestResult is ProxyTestResult.Success) {
                if (settings.normalized() == repository.externalHttpClientHolder.currentProxy) {
                    repository.resetExternalSession()
                }
                youTubeAvailabilityMonitor.invalidate()
                waveManager.onNetworkOrProxyChanged(forceRebuildTail = true)
            }
        }
    }

    fun testYouTubeGateway(settings: ProxySettings) {
        gatewayTestJob?.cancel()
        gatewayTestJob = viewModelScope.launch {
            settingsManager.testYouTubeGateway(settings)
            if (settingsManager.gatewayTestResult is ProxyTestResult.Success) {
                val draftNorm = settings.normalized()
                val current = settingsManager.proxySettings.normalized()
                if (draftNorm.youtubeGatewayUrl != current.youtubeGatewayUrl ||
                    draftNorm.youtubeGatewayToken != current.youtubeGatewayToken
                ) {
                    val updated = current.copy(
                        youtubeGatewayUrl = draftNorm.youtubeGatewayUrl,
                        youtubeGatewayToken = draftNorm.youtubeGatewayToken,
                    )
                    settingsManager.saveProxySettings(updated, preserveGatewayTestResult = true)
                    homeFeedCoordinator.clearYouTubePool()
                } else {
                    repository.resetExternalSession()
                }
                youTubeAvailabilityMonitor.invalidate()
                waveManager.onNetworkOrProxyChanged(forceRebuildTail = true)
                if (settingsManager.isYouTubeEnabled) {
                    refreshYouTubeNewReleases(force = true)
                }
            }
        }
    }

    val trackTitleMarqueeMode: TrackTitleMarqueeMode get() = settingsManager.trackTitleMarqueeMode
    fun saveTrackTitleMarqueeMode(mode: TrackTitleMarqueeMode) = settingsManager.saveTrackTitleMarqueeMode(mode)

    val isCurrentTrackSavingToDisk: Boolean get() = downloadManager.isCurrentTrackSavingToDisk
    val isCurrentTrackLocal: Boolean get() = playerPresentation.isCurrentTrackLocal
    val isSharingTrack: Boolean get() = playerPresentation.isSharingTrack

    internal fun saveOrManagePlayerTrack(onManage: (FullTrackInfo) -> Unit) =
        playerPresentation.saveOrManagePlayerTrack(onManage)

    fun shareCurrentTrack() = playerPresentation.shareCurrentTrack()

    val musicStoragePath: String get() = settingsManager.musicStoragePath

    val likedTrackIds: SnapshotStateSet<String> get() = playlistManager.likedTrackIds
    val dislikedTrackIds: SnapshotStateSet<String> get() = playlistManager.dislikedTrackIds
    val likesRevision: Long get() = playlistManager.likesRevision
    val likedTracksCount: Int get() = playlistManager.totalLikedCount

    fun isTrackLiked(track: FullTrackInfo): Boolean = playlistManager.isTrackLiked(track)

    fun isTrackResolvedAsWebFallback(trackId: String): Boolean {
        if (!io.github.audiz.external.isYouTubeTrackId(trackId)) return false
        playbackManager.resolvedRemoteFallbackForTrack(trackId)?.let { return it }
        return when (waveRuntime.remoteWaveCoordinator.fallbackAudioModeState) {
            io.github.audiz.external.RemoteAudioResolveMode.OFF -> false
            io.github.audiz.external.RemoteAudioResolveMode.FALLBACK_ONLY -> !settingsManager.isYouTubeEnabled
            io.github.audiz.external.RemoteAudioResolveMode.PREFER -> true
        }
    }

    val isCurrentTrackLiked: Boolean get() = playerPresentation.isCurrentTrackLiked
    val isCurrentTrackDisliked: Boolean get() = playerPresentation.isCurrentTrackDisliked
    val playlistsVersion: Long get() = playlistManager.playlistsVersion

    fun toggleLikeCurrentTrack() = playerPresentation.toggleLikeCurrentTrack()
    fun toggleLikeTrack(track: FullTrackInfo) = playerPresentation.toggleLikeTrack(track)
    fun dislikeCurrentTrackAndSkip() = playerPresentation.dislikeCurrentTrackAndSkip()
    fun toggleDislikeCurrentTrack() = playerPresentation.toggleDislikeCurrentTrack()

    internal val playerTrackRemovalCoordinator: PlayerTrackRemovalCoordinator by lazy {
        PlayerTrackRemovalCoordinator(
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

    fun syncLikedTrackIds() = playlistManager.syncLikedTrackIds()

    val settingsManager: SettingsManager = SettingsManager(
        repository = repository,
        onTokenUpdated = { newToken ->
            userCollectionStore.clearForAccountChange()
            playlistManager.syncLikedTrackIds()
            if (newToken.isNotBlank()) {
                userCollectionStore.syncFromYandex(force = true)
            }
            playlistManager.loadPersonalPlaylists()
            playlistManager.loadEditorialShowcase(forceRefresh = true)
            playlistManager.loadUserPlaylists()
            refreshLatestHistoryCover()
            waveManager.loadWaveCatalog(forceRefresh = true)
            val savedWave = waveManager.currentWaveSeeds.takeIf { it.isNotEmpty() }
                ?.let { waveManager.currentWaveTitle to it }
                ?: waveManager.loadSavedWaveStyle()?.takeIf { it.seeds.isNotEmpty() }?.let { it.title to it.seeds }
            if (savedWave != null) {
                waveManager.startThematicWave(savedWave.first, savedWave.second, autoPlay = false)
            } else {
                loadInitialWave(autoPlay = false)
            }
            refreshPlusSubscription()
        },
        onStoragePathUpdated = { _ ->
            localTrackResolver.invalidateCache()
            viewModelScope.launch(DispatcherIO) { localTrackResolver.preloadIndex() }
            launchSafe {
                userCollectionStore.loadFromDisk(force = true)
                playlistManager.likedTracksStore.loadFromDisk(force = true)
                playlistManager.hiddenRecommendationsStore.loadFromDisk(force = true)
                trackPlayStatsStore.loadFromDisk(force = true)
                waveRuntime.reloadOnStoragePathChanged()
            }
            playlistManager.loadPersonalPlaylists()
            playlistManager.loadEditorialShowcase()
            playlistManager.loadUserPlaylists()
            playlistManager.loadLocalPlaylistsFromDisk()
            waveManager.loadWaveCatalog()
        },
    )

    internal val userCollectionStore: UserCollectionStore by lazy {
        UserCollectionStore(
            scope = viewModelScope,
            repository = repository,
            getMusicStoragePath = { settingsManager.musicStoragePath },
            getAccessToken = { settingsManager.currentAccessToken },
            getUserPlaylists = { userPlaylists.toList() },
            getLikedTracksCount = { playlistManager.likedTracksStore.count },
            hydrateUserPlaylists = { playlists -> waveRuntime.hydrateUserPlaylistsForCollection(playlists) },
            onCollectionUpdated = {
                waveRuntime.onUserCollectionUpdated()
                homeFeedCoordinator.refreshYouTubeNewReleasesIfEmpty()
                if (waveManager.isWaveMode && playerIsPlaying) playbackManager.onQueueUpdated()
            },
        )
    }

    val aiFilterCoordinator: AiFilterCoordinator by lazy {
        AiFilterCoordinator(
            scope = viewModelScope,
            getLikedArtistIds = { userCollectionStore.likedArtistIdsOrNull() },
            onSyncRequested = { userCollectionStore.syncFromYandex() },
        )
    }

    val trackOverrideCoordinator: TrackOverrideCoordinator by lazy {
        TrackOverrideCoordinator(
            scope = viewModelScope,
            getHttpClient = { repository.externalHttpClientHolder.client },
            getStorageBasePath = { settingsManager.musicStoragePath },
            onCatalogChanged = {
                LocalStreamProxy.invalidateAllSessions()
                playbackManager.clearResolvedStreamMetaCache()
            },
        )
    }

    private val recentPlaybackHistory = RecentPlaybackHistory(viewModelScope)

    private val waveLoopProtectionStore: WaveLoopProtectionStore = WaveLoopProtectionStore(
        scope = viewModelScope,
        recentPlaybackHistory = recentPlaybackHistory,
        onQueueRefreshNeeded = {
            if (waveManager.isWaveMode && playerIsPlaying) playbackManager.onQueueUpdated()
        },
    )

    val waveLoopProtectionEnabled: Boolean get() = waveLoopProtectionStore.enabled
    val waveLoopHistoryLimit: Int get() = waveLoopProtectionStore.historyLimit

    fun setWaveLoopProtection(enabled: Boolean) = waveLoopProtectionStore.updateEnabled(enabled)
    fun saveWaveLoopHistoryLimit(limit: Int) = waveLoopProtectionStore.updateHistoryLimit(limit)

    private var trackStatsVersion by mutableStateOf(0)

    private val trackPlayStatsStore = TrackPlayStatsStore(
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

    private val listeningDailyStore = ListeningDailyStore(
        scope = viewModelScope,
        getMusicStoragePath = { settingsManager.musicStoragePath },
    ).also { store ->
        viewModelScope.launch { store.loadFromDisk() }
    }

    private val trackLoudnessStore = TrackLoudnessStore(
        scope = viewModelScope,
        getMusicStoragePath = { settingsManager.musicStoragePath },
    ).also { store ->
        viewModelScope.launch { store.loadFromDisk() }
    }

    private val youTubeAvailabilityMonitor = YouTubeAvailabilityMonitor(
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
        getWaveDiversityMode = { settingsManager.waveDiversityMode },
        getMyWaveConfig = { settingsManager.myWaveConfig },
        proxyHttpClientProvider = {
            if (settingsManager.proxySettings.appliesToExternal()) {
                repository.externalHttpClientHolder.client
            } else {
                null
            }
        },
        getLikedTracksStore = { playlistManager.likedTracksStore },
        getHiddenRecommendationsStore = { playlistManager.hiddenRecommendationsStore },
        getUserCollectionStore = { userCollectionStore },
        isTrackLiked = { track -> playlistManager.isTrackLiked(track) },
        isTrackOrArtistHidden = { track ->
            playlistManager.isTrackOrArtistHidden(track) || userCollectionStore.hasDislikedArtist(track)
        },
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
        getLikedArtists = { userCollectionStore.likedArtistFullInfos },
        shouldSkipInAiFilter = { track, likedCheck -> aiFilterCoordinator.shouldSkipInWave(track, likedCheck) },
        isArtistIdLikedInAiFilter = { artists -> aiFilterCoordinator.isArtistIdLiked(artists) },
        isArtistFlaggedInAiFilter = { artistId -> aiFilterCoordinator.isArtistFlaggedOrSuspect(artistId) },
        getAudioFeaturesByTaste = { trackLoudnessStore.featuresByTasteSnapshot() },
        getSessionRepulsionRing = { waveManager.sessionRepulsionRing },
        isRecentRepeat = waveLoopProtectionStore::isRecentRepeat,
        getLoopProtectionExcludedEntries = waveLoopProtectionStore::excludedEntries,
        onManagedYouTubeAccessChanged = ::onManagedYouTubeAccessChanged,
    )

    private val homeFeedCoordinator = HomeFeedCoordinator(
        scope = viewModelScope,
        launchSafe = ::launchSafe,
        repository = repository,
        availability = youTubeAvailabilityMonitor,
        recentPlaybackHistory = recentPlaybackHistory,
        artistSimilarityStore = waveRuntime.artistSimilarityStore,
        getLikedTracksStore = { playlistManager.likedTracksStore },
        getHiddenRecommendationsStore = { playlistManager.hiddenRecommendationsStore },
        getMusicStoragePath = { settingsManager.musicStoragePath },
        getAccessToken = { currentAccessToken },
        isYouTubeEnabled = { settingsManager.isYouTubeEnabled },
        getEditorialNewReleases = { editorialNewReleases.toList() },
        getEditorialPlaylists = { editorialPlaylists.toList() },
        fetchEditorialTracks = homeMediaCoordinator::fetchPlaylistTracksForHome,
        isTrackExcluded = { track ->
            playlistManager.isTrackOrArtistHidden(track) ||
                userCollectionStore.hasDislikedArtist(track) ||
                aiFilterCoordinator.shouldSkipInWave(track) { playlistManager.isTrackLiked(track) }
        },
        isArtistHidden = { artist ->
            playlistManager.isArtistHiddenFromRecommendations(artist) ||
                userCollectionStore.isArtistDisliked(artist)
        },
        awaitCollectionStoreLoaded = { userCollectionStore.awaitLoaded() },
        getCollectionSignals = { userCollectionStore.tasteBundle() },
    )

    val homeFreshTracks: SnapshotStateList<FullTrackInfo> get() = homeFeedCoordinator.homeFreshTracks
    val canReshuffleHomeFreshTracks: Boolean get() = homeFeedCoordinator.canReshuffleHomeFreshTracks
    val combinedNewReleases: List<NewReleaseAlbum> get() = homeFeedCoordinator.combinedNewReleases
    val latestHistoryCoverUri: String? get() = homeFeedCoordinator.latestHistoryCoverUri

    fun refreshYouTubeNewReleases(force: Boolean = false) = homeFeedCoordinator.refreshYouTubeNewReleases(force)
    fun refreshHomeFreshTracks() = homeFeedCoordinator.refreshHomeFreshTracks()
    fun reshuffleHomeFreshTracks() = homeFeedCoordinator.reshuffleHomeFreshTracks()
    fun refreshLatestHistoryCover() = homeFeedCoordinator.refreshLatestHistoryCover()

    val remoteWaveConnectionState: RemoteWaveConnectionUiState get() = waveRuntime.remoteConnectionState
    val isWaveTelemetryOptIn: Boolean get() = settingsManager.isWaveTelemetryOptIn
    val waveDiversityMode: io.github.audiz.wave.WaveDiversityMode get() = settingsManager.waveDiversityMode
    val myWaveConfig: io.github.audiz.wave.MyWaveConfig get() = settingsManager.myWaveConfig
    val waveTelemetryQueuedCount: Int get() = waveRuntime.telemetryQueueStore.queuedEventsCount
    val shouldShowOnboarding: Boolean get() = !settingsManager.isOnboardingCompleted
    val artistCatalogRevision: Int get() = waveRuntime.artistCatalogRevision

    fun defaultOnboardingStarterArtists(): List<String> = waveRuntime.defaultOnboardingStarterArtists()
    fun searchOnboardingArtists(query: String): List<String> = waveRuntime.searchOnboardingArtists(query)
    fun applyOnboardingStarterArtists(artists: List<String>) = waveRuntime.applyOnboardingStarterArtists(artists)

    fun completeOnboarding(startWave: Boolean) {
        settingsManager.markOnboardingCompleted()
        if (startWave) {
            loadInitialWave(autoPlay = true)
        }
    }

    suspend fun loadWaveTelemetryPreview(): WaveTelemetryPreview = waveRuntime.loadWaveTelemetryPreview()

    fun activateRemoteWaveTicket(
        rawTicketOrUri: String,
        onComplete: ((Boolean, String) -> Unit)? = null,
    ) = waveRuntime.activateRemoteWaveTicket(rawTicketOrUri, waveManager, onComplete)

    fun toggleRemoteWaveEnabled(enabled: Boolean) = waveRuntime.toggleRemoteWaveEnabled(enabled, waveManager)
    fun toggleRemoteWaveAbTestEnabled(enabled: Boolean) = waveRuntime.toggleRemoteWaveAbTestEnabled(enabled, waveManager)
    fun toggleWaveTelemetryOptIn(enabled: Boolean) =
        waveRuntime.toggleWaveTelemetryOptIn(enabled, settingsManager::toggleWaveTelemetryOptIn)
    fun saveWaveDiversityMode(mode: io.github.audiz.wave.WaveDiversityMode) =
        waveRuntime.updateWaveDiversityMode(mode, settingsManager::saveWaveDiversityMode, waveManager)
    fun saveMyWaveConfig(config: io.github.audiz.wave.MyWaveConfig) =
        waveRuntime.updateMyWaveConfig(config, settingsManager::saveMyWaveConfig, waveManager, rebuildTailIfActive = true)
    fun startMyWaveWithConfig(config: io.github.audiz.wave.MyWaveConfig) {
        val sanitized = config.sanitized()
        waveRuntime.updateMyWaveConfig(sanitized, settingsManager::saveMyWaveConfig, waveManager, rebuildTailIfActive = false)
        val scene = io.github.audiz.wave.TasteSceneCatalog
            .buildLibraryVibes(hasLibraryTracks = true, config = sanitized)
            .firstOrNull() ?: return
        startTasteSceneWave(scene)
    }
    suspend fun loadMyWaveConfiguratorPreview(
        draftConfig: io.github.audiz.wave.MyWaveConfig,
    ): io.github.audiz.wave.MyWaveConfiguratorPreview = waveRuntime.buildMyWavePreview(draftConfig)
    fun disconnectRemoteWave() = waveRuntime.disconnectRemoteWave(waveManager)
    fun autoConnectRemoteWave() = waveRuntime.autoConnectRemoteWave(waveManager)
    fun refreshRemoteWavePersonalPack(force: Boolean = true) = waveRuntime.refreshRemotePersonalPack(force = force)

    val dailyTasteScenes: List<TasteSceneWave> get() = waveRuntime.homeScenesCoordinator.dailyTasteScenes
    fun refreshDailyTasteScenes() = waveRuntime.refreshDailyTasteScenes()

    fun startTasteSceneWave(scene: TasteSceneWave) {
        if (scene.kind == TasteSceneKind.MY_WAVE ||
            scene.kind == TasteSceneKind.LIBRARY_ONLY ||
            scene.kind == TasteSceneKind.LIBRARY_PLUS_ONE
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
    val customMediaSources: SnapshotStateList<CustomMediaSource> get() = localMediaManager.customSources
    val localMediaStatusMessage: String? get() = localMediaManager.statusMessage
    val localTrackResolver = LocalTrackResolver { settingsManager.musicStoragePath }

    val downloadManager: DownloadManager = DownloadManager(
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
            trackListActions.handleTrackDeleted(trackId, wasPlaying, removePlaylistEntries)
        },
        onAllTracksCleared = {
            trackListNavigation.active.clearAll()
            if (trackListNavigation.isPreview) trackListCoordinator.clearAll()
            stopPlayback()
            waveRuntime.refreshLocalAudioPresence()
        },
        onError = { errorMessage = it },
        onStatusMessage = ::showMessage,
        onStorageStatusMessage = { storageStatusMessage = it },
        findTrackInfo = { playbackManager.findTrackInfo(it) },
        getPlayingTrackCoverUrl = { playerCoverUri },
    ).also { it.trackLoudnessStore = trackLoudnessStore }

    val playbackSessionManager = PlaybackSessionManager(viewModelScope)

    private val playbackAnalyticsRecorder = PlaybackAnalyticsRecorder(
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
        getLatestHistoryCoverUri = { homeFeedCoordinator.latestHistoryCoverUri },
        setLatestHistoryCoverUri = { homeFeedCoordinator.latestHistoryCoverUri = it },
        onCoListenTransition = { prevArtist, prevGenre, targetArtist, targetGenre, liked ->
            viewModelScope.launch(DispatcherIO) {
                waveRuntime.tasteGraphHelper.recordCoListenTransition(
                    prevArtist = prevArtist,
                    prevGenre = prevGenre,
                    targetArtist = targetArtist,
                    targetGenre = targetGenre,
                    liked = liked,
                )
            }
        },
        onCoListenSkip = { prevArtist, skippedArtist ->
            viewModelScope.launch(DispatcherIO) {
                waveRuntime.tasteGraphHelper.weakenCoListenTransition(prevArtist, skippedArtist)
            }
        },
    )

    val playbackManager: PlaybackManager = PlaybackManager(
        scope = viewModelScope,
        repository = repository,
        localTrackResolver = localTrackResolver,
        queueSource = object : PlaybackQueueSource {
            override fun getLoadedTracks(): List<FullTrackInfo> = trackListNavigation.active.loadedTracks
            override fun findLoadedTrack(trackId: String): FullTrackInfo? = trackListNavigation.active.findTrackById(trackId)
            override fun findLoadedTrackIndex(trackId: String): Int = trackListNavigation.active.findTrackIndexById(trackId)
            override fun getSearchTracks(): List<FullTrackInfo> =
                searchResult?.items?.filter { it.type == "track" }?.mapNotNull { it.track?.toFullTrackInfo() } ?: emptyList()
            override fun canLoadMoreTracks(): Boolean = trackListNavigation.active.canLoadMore
            override suspend fun loadMoreTracks(): Boolean = trackListNavigation.active.loadNextPageChunk()
        },
        waveBridge = waveManager,
        getSelectedQuality = { settingsManager.selectedQuality },
        isRecordToDisk = { downloadManager.isRecordToDiskActive },
        onTrackSavedToDisk = {
            downloadManager.incrementDownloadVersion()
            waveRuntime.refreshLocalAudioPresence()
        },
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
                    trackInfo = playbackManager.findTrackInfo(trackId),
                )
            }
        },
        onError = { playbackErrorEvents.trySend(it) },
        onTrackMetadataChanged = { track ->
            if (playbackManager.upNextQueue.state.current?.inserted != true) {
                playbackSessionManager.updateTrackMetadata(track)
            }
        },
    ).also {
        it.trackLoudnessStore = trackLoudnessStore
        it.checkYouTubeAvailable = {
            youTubeAvailabilityMonitor.checkAvailability() || waveRuntime.remoteWaveCoordinator.isFallbackAudioEnabled
        }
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

    private val externalLikeSyncCoordinator: ExternalLikeSyncCoordinator by lazy {
        ExternalLikeSyncCoordinator(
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
            onPlaylistCacheSaved = { userCollectionStore.refreshCachedPlaylistsSnapshot() },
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
        val isInQueue = if (isShowingWaveQueue) {
            waveTracks.any { PlaybackQueueManager.isSameTrack(it, trackId) }
        } else {
            trackListCoordinator.findTrackById(trackId) != null ||
                allTrackIds.any { PlaybackQueueManager.isSameTrackId(it, trackId) }
        }
        if (isInQueue) {
            requestScrollToTrack(trackId)
        }
    }

    fun consumeQueueScrollRequest(request: TrackListScrollRequest) {
        if (queueScrollRequest == request) queueScrollRequest = null
    }

    val isPreviewingTrackList: Boolean get() = trackListNavigation.isPreview
    val isShowingWaveQueue: Boolean get() = isWaveMode && !isPreviewingTrackList
    val displayedTracks: List<FullTrackInfo>
        get() = if (isShowingWaveQueue) waveTracks.toList() else trackListCoordinator.loadedTracksSnapshot

    private fun browseTrackList(session: LastPlaybackSession, load: (TrackListCoordinator) -> Unit) {
        queueScrollRequest = null
        closeTrackListPreview()
        val coordinator = createTrackListCoordinator().apply { isBrowsingPreview = true }
        trackListNavigation.browse(coordinator, session)
        load(coordinator)
    }

    val hasPlaybackQueue: Boolean
        get() = trackListNavigation.active.loadedTracks.isNotEmpty() || (isWaveMode && waveTracks.isNotEmpty())

    val yamSyncManager: YamSyncManager = YamSyncManager(
        scope = viewModelScope,
        getMusicStoragePath = { settingsManager.musicStoragePath },
        onPlaylistsUpdated = { playlistManager.loadLocalPlaylistsFromDisk() },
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

    private val playerPresentation = PlayerPresentationCoordinator(
        scope = viewModelScope,
        launchSafe = ::launchSafe,
        playbackManager = playbackManager,
        playlistManager = playlistManager,
        downloadManager = downloadManager,
        waveManager = waveManager,
        trackPlayStatsStore = trackPlayStatsStore,
        getTrackStatsVersion = { trackStatsVersion },
        getCurrentWaveDisplay = { currentWaveDisplay },
        isMobileUi = { isMobileUi },
        isSpectrumVisualizerEnabled = { isSpectrumVisualizerEnabled },
        onPlayNextTrack = { source -> playNextTrack(source = source) },
        onShowMessage = ::showMessage,
        onError = { errorMessage = it },
    )

    private val trackListActions: TrackListActionsCoordinator = TrackListActionsCoordinator(
        launchSafe = ::launchSafe,
        repository = repository,
        searchCoordinator = { searchCoordinator },
        playlistManager = playlistManager,
        downloadManager = downloadManager,
        localMediaManager = localMediaManager,
        playbackManager = playbackManager,
        playbackSessionManager = playbackSessionManager,
        waveManager = waveManager,
        trackListNavigation = trackListNavigation,
        getMusicStoragePath = { settingsManager.musicStoragePath },
        isYouTubeEnabled = { settingsManager.isYouTubeEnabled },
        isSoundCloudEnabled = { settingsManager.isSoundCloudEnabled },
        getSearchResult = { searchResult },
        getCurrentPlayingTrackInfo = ::getCurrentPlayingTrackInfo,
        getHomeFreshTracks = { homeFreshTracks.toList() },
        onCloseTrackListPreview = ::closeTrackListPreview,
        onCloseArtistTracks = ::closeArtistTracks,
        onLoadArtistTracks = { artistId, artistName -> loadArtistTracks(artistId, artistName) },
        onOpenLocalPlaylist = { openLocalPlaylist(it) },
        onLoadPlaylist = { loadPlaylist(it) },
        onOpenFolderPlaylist = { folderPath, folderName, source, origin ->
            openFolderPlaylist(
                folderPath = folderPath,
                folderName = folderName,
                source = source,
                restoreTrackId = null,
                isRecursive = true,
                origin = origin,
            )
        },
        onOpenCustomSource = { openCustomSource(it) },
        onLoadDownloadedTracksPlaylist = { loadDownloadedTracksPlaylist() },
        onRequestScrollToTrack = ::requestScrollToTrack,
        onHighlightTrack = ::highlightTrack,
        onPlayNextTrack = { source -> playNextTrack(source = source) },
        onShowMessage = ::showMessage,
        onError = { errorMessage = it },
    )

    val audioPlayer: AudioPlayer get() = playbackManager.audioPlayer
    val systemMediaControls: SystemMediaControls get() = playbackManager.systemMediaControls

    internal val sleepTimerController = SleepTimerController(
        scope = viewModelScope,
        isActivelyPlaying = { playbackManager.isPlaying && !playbackManager.isPaused },
        onFadeMultiplierChange = playbackManager::setSleepFadeMultiplier,
        onPausePlayback = playbackManager::pause,
        onShowMessage = ::showMessage,
    )

    val sleepTimerState: SleepTimerState get() = sleepTimerController.state
    val sleepTimerChipLabel: String? get() = sleepTimerController.state.chipLabel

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
    internal val playerTrackArtists: List<FullArtistInfo> get() = playerPresentation.playerTrackArtists
    val playerAlbumId: Long? get() = playbackManager.albumId
    val playerIsPlaying: Boolean get() = playbackManager.isPlaying
    val playerIsPaused: Boolean get() = playbackManager.isPaused
    val playerTrackTitle: String get() = playbackManager.trackTitle
    val playerArtistName: String get() = playbackManager.artistName
    val playerDurationMs: Long get() = playbackManager.durationMs
    val playerPositionMs: Long get() = playbackManager.positionMs
    val playerBitrate: Int? get() = playbackManager.bitrate
    val currentPlayingFilePath: String? get() = playbackManager.currentPlayingFilePath
    val playerCoverUri: String? get() = playerPresentation.playerCoverUri

    val isNextTrackLoading: Boolean get() = playbackManager.isNextLoading
    val isPrevTrackLoading: Boolean get() = playbackManager.isPrevLoading
    val isPlayTrackLoading: Boolean get() = playbackManager.isPlayLoading
    val plannedNextTrack: FullTrackInfo? get() = playbackManager.plannedNextTrack

    fun getCurrentPlayingTrackInfo(): FullTrackInfo? = playerPresentation.getCurrentPlayingTrackInfo()
    internal fun playerActionTrack(): FullTrackInfo? = playerPresentation.playerActionTrack()
    internal fun playerUiState(showWavePreview: Boolean): PlayerUiState = playerPresentation.playerUiState(showWavePreview)

    init {
        wallpaperCoordinator.loadInitial()
        playerPresentation.startObservingLibraryState()
        viewModelScope.launch(DispatcherIO) { localTrackResolver.preloadIndex() }
        waveLoopProtectionStore.loadInitialConfig()
        userCollectionStore.preload()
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
        if (!settingsManager.isOnboardingCompleted &&
            (settingsManager.currentAccessToken.isNotBlank() ||
                (waveRuntime.remoteConnectionState.isConnected && !waveRuntime.remoteConnectionState.isAutoProvisioned))
        ) {
            settingsManager.markOnboardingCompleted()
        }
        CoverImageLoader.repository = repository
        waveManager.attachPlayback(playbackManager)
        playbackManager.isTrackLiked = { id ->
            if (id != null) playlistManager.isTrackLiked(id) else false
        }
        playbackManager.shouldStopAtTrackEnd = sleepTimerController::shouldStopAtTrackEnd
        playbackManager.onTrackNaturallyCompletedForSleepTimer = sleepTimerController::onTrackNaturallyCompleted
        playbackManager.onPlaybackProgressTick = sleepTimerController::onPlaybackTick
        playbackManager.onPlaybackResumedOrStarted = sleepTimerController::onPlaybackResumedOrStarted
        playbackManager.systemMediaControls.setCustomActions(
            onToggleLike = { toggleLikeCurrentTrack() },
            onDislike = { dislikeCurrentTrackAndSkip() },
        )

        loadLocalPlaylistsFromDisk()
        viewModelScope.launch {
            snapshotFlow { userPlaylists.size to playlistManager.playlistsVersion }
                .distinctUntilChanged()
                .collect { (count, _) ->
                    if (count > 0) userCollectionStore.refreshCachedPlaylistsSnapshot()
                }
        }
        if (currentAccessToken.isNotBlank()) {
            syncLikedTrackIds()
            userCollectionStore.syncFromYandex()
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
        // Pre-populate saved wave header synchronously so early media-button PLAY (e.g. car head unit auto-resume)
        // never hits an empty header and resets the user's genre before async startup restore completes.
        val (initialWaveTitle, initialWaveSeeds) = resolveRestoredWaveHeader(
            session = playbackSessionManager.currentSession,
            savedWaveStyle = waveManager.loadSavedWaveStyle(),
        )
        if (initialWaveSeeds.isNotEmpty()) {
            waveManager.restoreWaveHeader(initialWaveTitle, initialWaveSeeds)
        }
        viewModelScope.launch {
            playbackManager.restoreUpNextQueue()
            waveLoopProtectionStore.awaitLoaded()
            recentPlaybackHistory.awaitLoaded()
            restoreLastPlaybackSession()
        }
    }

    private fun resolveRestoredWaveHeader(
        session: LastPlaybackSession?,
        savedWaveStyle: ThematicWavePreset?,
    ): Pair<String?, List<String>> = when {
        session?.type == LastPlaybackType.WAVE && session.waveSeeds.isNotEmpty() ->
            session.waveTitle to session.waveSeeds
        savedWaveStyle != null && savedWaveStyle.seeds.isNotEmpty() ->
            savedWaveStyle.title to savedWaveStyle.seeds
        else -> null to emptyList()
    }

    private fun restoreLastPlaybackSession() {
        try {
            val alreadyActive = playbackManager.isPlaying ||
                playbackManager.isPaused ||
                playbackManager.isPlayLoading ||
                playbackManager.isNextLoading ||
                playbackManager.isPrevLoading ||
                waveManager.isWaveLoading ||
                waveManager.waveTracks.isNotEmpty() ||
                loadedTracks.isNotEmpty()
            if (alreadyActive) return

            val session = playbackSessionManager.loadSession()
            val wasTracksListVisible = loadAppConfig(AppConfigKeys.TRACKS_LIST_VISIBLE) == "true"
            val savedWaveStyle = waveManager.loadSavedWaveStyle()

            if (session == null || session.type == LastPlaybackType.WAVE) {
                isTracksListVisible = false
                if (currentAccessToken.isNotBlank() || !session?.lastTrackId.isNullOrBlank()) {
                    val (title, seeds) = resolveRestoredWaveHeader(session, savedWaveStyle)
                    waveManager.restoreSession(
                        (session ?: LastPlaybackSession(type = LastPlaybackType.WAVE)).copy(
                            waveTitle = title,
                            waveSeeds = seeds,
                        )
                    )
                }
                return
            }

            if (savedWaveStyle != null && savedWaveStyle.seeds.isNotEmpty()) {
                waveManager.restoreWaveHeader(savedWaveStyle.title, savedWaveStyle.seeds)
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
            val savedStyle = waveManager.loadSavedWaveStyle()
            if (waveManager.waveTracks.isNotEmpty()) {
                playWaveTrack(waveManager.waveCurrentIndex)
            } else if (session.waveSeeds.isNotEmpty()) {
                startThematicWave(session.waveTitle, session.waveSeeds, autoPlay = true)
            } else if (waveManager.currentWaveSeeds.isNotEmpty()) {
                startThematicWave(waveManager.currentWaveTitle, waveManager.currentWaveSeeds, autoPlay = true)
            } else if (savedStyle != null && savedStyle.seeds.isNotEmpty()) {
                startThematicWave(savedStyle.title, savedStyle.seeds, autoPlay = true)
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

    fun fetchYnisonSession() = waveManager.refreshYnisonSession()

    fun loadInitialWave(autoPlay: Boolean = false, source: TrackPlaySource = TrackPlaySource.PLAY) {
        userCollectionStore.syncFromYandex()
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

    fun togglePlayPauseWave() = waveManager.togglePlayPauseWave()

    fun skipWaveTrack() = waveManager.skipWaveTrack()

    fun startThematicWave(
        title: String?,
        seeds: List<String>,
        autoPlay: Boolean = true,
        anchorTrack: FullTrackInfo? = null,
    ) {
        userCollectionStore.syncFromYandex()
        if (autoPlay) playbackManager.clearUpNextForSelection()
        playbackSessionManager.recordWave(title, seeds)
        val resolvedAnchor = anchorTrack
            ?: OurWaveSeeds.extractAnchorTrackId(seeds)?.let { anchorId ->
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

    fun loadWaveCatalog(forceRefresh: Boolean = false) = waveManager.loadWaveCatalog(forceRefresh = forceRefresh)

    fun startArtistWave(artistId: String, artistName: String) {
        val cleanId = artistId.trim()
        if (cleanId.isBlank() || cleanId == "0") return
        val title = artistName.trim().ifBlank { "Волна по артисту" }
        startThematicWave(title, listOf("artist:$cleanId"))
    }

    fun refreshDefaultThematicWaves() = waveManager.refreshDefaultThematicWaves()

    private fun buildCurrentTrackWaveCandidate(): WaveThemeOption? =
        waveRuntime.homeScenesCoordinator.buildCurrentTrackWaveCandidate(
            track = getCurrentPlayingTrackInfo(),
            hasYandexAccessToken = currentAccessToken.isNotBlank(),
        )

    private fun buildSuggestedWaveArtists(): List<WaveThemeOption> =
        waveRuntime.homeScenesCoordinator.buildSuggestedWaveArtists(
            likedArtists = userCollectionStore.likedArtistFullInfos,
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

    fun saveNewToken(tokenOrUrl: String, onComplete: ((Boolean) -> Unit)? = null) =
        settingsManager.saveNewToken(tokenOrUrl, onComplete)

    fun saveNewSession(tokenOrCookie: String) = settingsManager.saveNewSession(tokenOrCookie)

    fun exchangeTokenForSession(tokenOrUrl: String, onComplete: ((Boolean) -> Unit)? = null) =
        settingsManager.exchangeTokenForSession(tokenOrUrl, onComplete)

    fun saveMusicPath(newPath: String) = settingsManager.saveMusicPath(newPath)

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

    private val searchCoordinator: SearchCoordinator by lazy {
        SearchCoordinator(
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

    fun selectSearchSuggestion(suggestion: SearchSuggestion) =
        trackListActions.selectSearchSuggestion(suggestion)

    fun openLocalTrackInDownloadedList(track: FullTrackInfo) =
        trackListActions.openLocalTrackInDownloadedList(track)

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
                title = if (!artistName.isNullOrBlank()) "Треки: $artistName" else "Треки исполнителя",
            ),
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

    fun openCurrentTrackArtist(
        artist: FullArtistInfo? = null,
        onOpened: () -> Unit = {},
    ) = trackListActions.openCurrentTrackArtist(artist, onOpened)

    private fun browseOrRestore(
        session: LastPlaybackSession,
        restoreTrackId: String?,
        load: (TrackListCoordinator) -> Unit,
    ) {
        if (restoreTrackId == null) browseTrackList(session, load) else load(playbackListForNavigation())
    }

    fun loadPlaylist(playlist: PlaylistInfo, restoreTrackId: String? = null, origin: TracksListOrigin? = null) = browseOrRestore(
        LastPlaybackSession(
            type = LastPlaybackType.YANDEX_USER_PLAYLIST,
            uid = playlist.uid,
            kind = playlist.kind,
            uuid = playlist.playlistUuid,
            title = playlist.title,
        ),
        restoreTrackId,
    ) { it.loadPlaylist(playlist, restoreTrackId, origin) }

    fun loadAlbumTracks(
        albumId: Long,
        albumTitle: String,
        restoreTrackId: String? = null,
        origin: TracksListOrigin? = null,
    ) = browseOrRestore(
        LastPlaybackSession(type = LastPlaybackType.ALBUM, albumId = albumId, title = albumTitle),
        restoreTrackId,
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
        chart: ChartCollection,
        origin: TracksListOrigin? = null,
        restoreTrackId: String? = null,
    ) = browseOrRestore(
        LastPlaybackSession(type = LastPlaybackType.YANDEX_CHART, chartId = chart.chartId, title = chart.title),
        restoreTrackId,
    ) { it.loadChart(chart.chartId, chart.title, preloadedChart = chart, origin = origin, restoreTrackId = restoreTrackId) }

    fun loadPlaylistTracks(
        uid: Long,
        kind: Long,
        playlistTitle: String? = null,
        restoreTrackId: String? = null,
        origin: TracksListOrigin? = null,
    ) = browseOrRestore(
        LastPlaybackSession(type = LastPlaybackType.YANDEX_USER_PLAYLIST, uid = uid, kind = kind, title = playlistTitle),
        restoreTrackId,
    ) { it.loadPlaylistTracks(uid, kind, playlistTitle, restoreTrackId, origin) }

    fun loadPlaylistByUuid(
        uuid: String,
        playlistTitle: String? = null,
        restoreTrackId: String? = null,
        origin: TracksListOrigin? = null,
    ) = browseOrRestore(
        LastPlaybackSession(type = LastPlaybackType.YANDEX_UUID, uuid = uuid, title = playlistTitle),
        restoreTrackId,
    ) { it.loadPlaylistByUuid(uuid, playlistTitle, restoreTrackId, origin) }

    fun loadLikesPlaylist(restoreTrackId: String? = null) = browseOrRestore(
        LastPlaybackSession(type = LastPlaybackType.YANDEX_LIKES, title = "Мне нравится"),
        restoreTrackId,
    ) { it.loadLikesPlaylist(restoreTrackId) }

    fun loadHistory(restoreTrackId: String? = null) = browseOrRestore(
        LastPlaybackSession(type = LastPlaybackType.YANDEX_HISTORY, title = "История прослушиваний"),
        restoreTrackId,
    ) { it.loadHistory(restoreTrackId) }

    fun loadPersonalPlaylists() = playlistManager.loadPersonalPlaylists()

    fun loadEditorialShowcase(forceRefresh: Boolean = false) {
        playlistManager.loadEditorialShowcase(forceRefresh = forceRefresh)
        refreshYouTubeNewReleases(force = forceRefresh)
        refreshHomeFreshTracks()
        refreshDailyTasteScenes()
    }

    fun openNewRelease(
        release: NewReleaseAlbum,
        origin: TracksListOrigin = TracksListOrigin.HOME,
    ) {
        val browseId = release.externalBrowseId
        if (!browseId.isNullOrBlank()) {
            loadPlaylistByUuid(browseId, release.title, origin = origin)
        } else {
            loadAlbumTracks(release.id, release.title, origin = origin)
        }
    }

    fun loadUserPlaylists() = playlistManager.loadUserPlaylists()
    fun loadLocalPlaylistsFromDisk() = playlistManager.loadLocalPlaylistsFromDisk()
    fun createLocalPlaylist(title: String, description: String = ""): LocalPlaylist =
        playlistManager.createLocalPlaylist(title, description)
    fun renameLocalPlaylist(playlistId: String, newTitle: String) = playlistManager.renameLocalPlaylist(playlistId, newTitle)
    fun deleteLocalPlaylist(playlistId: String, deleteDownloadedTracks: Boolean = false) =
        playlistManager.deleteLocalPlaylist(playlistId, deleteDownloadedTracks)
    fun applyLocalPlaylistRemoval(playlistId: String, deletePlaylist: Boolean, deleteDownloadedTracks: Boolean) =
        playlistManager.applyLocalPlaylistRemoval(playlistId, deletePlaylist, deleteDownloadedTracks)
    fun addTrackToLocalPlaylist(playlistId: String, track: FullTrackInfo, onComplete: ((Boolean) -> Unit)? = null) =
        playlistManager.addTrackToLocalPlaylist(playlistId, track, onComplete)
    fun addTrackToYandexPlaylist(playlist: PlaylistInfo, track: FullTrackInfo, onComplete: ((Boolean) -> Unit)? = null) =
        playlistManager.addTrackToYandexPlaylist(playlist, track, onComplete)

    fun removeTrackFromYandexPlaylist(
        playlist: PlaylistInfo,
        track: FullTrackInfo,
        onComplete: ((Boolean) -> Unit)? = null,
    ): Job? = playlistManager.removeTrackFromYandexPlaylist(
        playlist = playlist,
        track = track,
        onTrackRemoved = { cleanTrackId ->
            if (currentOpenUserPlaylist?.kind == playlist.kind) {
                trackListCoordinator.removeTrack(cleanTrackId)
                trackListCoordinator.removeTrack(track.id)
            }
        },
        onComplete = onComplete,
    )

    suspend fun loadYandexPlaylistDetails(playlist: PlaylistInfo): YandexPlaylistDetails? =
        playlistManager.loadYandexPlaylistDetails(playlist)
    fun isTrackInLocalPlaylist(playlist: LocalPlaylist, track: FullTrackInfo): Boolean =
        playlistManager.isTrackInLocalPlaylist(playlist, track)
    fun isTrackInAnyPlaylist(track: FullTrackInfo): Boolean = playlistManager.isTrackInAnyPlaylist(track)
    fun getTrackPlaylistsCount(track: FullTrackInfo): Int = playlistManager.getTrackPlaylistsCount(track)

    fun removeTrackFromLocalPlaylist(playlistId: String, track: FullTrackInfo) {
        playlistManager.removeTrackFromLocalPlaylist(
            playlistId = playlistId,
            track = track,
            onTrackRemoved = { cleanPath ->
                val playlist = localPlaylists.firstOrNull { it.id == playlistId }
                if (isDownloadedTracksScreen && currentScreenTitle == playlist?.title) {
                    trackListCoordinator.removeTrackFromLoaded { it.realId == cleanPath || it.id == track.id }
                }
            },
        )
    }

    fun createYandexPlaylist(title: String, onComplete: ((PlaylistInfo?) -> Unit)? = null) =
        playlistManager.createYandexPlaylist(title, onComplete)

    fun renameYandexPlaylist(playlist: PlaylistInfo, newTitle: String, onComplete: ((Boolean) -> Unit)? = null) {
        val oldTitle = playlist.title
        val cleanTitle = newTitle.trim().ifBlank { oldTitle }
        playlistManager.renameYandexPlaylist(playlist, newTitle) { success ->
            if (success && currentOpenUserPlaylist?.kind == playlist.kind) {
                val isOffline = currentScreenTitle.contains("[Офлайн-кеш]")
                currentScreenTitle = if (isOffline) "$cleanTitle [Офлайн-кеш]" else cleanTitle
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
            },
        )
    }

    fun openLocalPlaylist(
        playlist: LocalPlaylist,
        restoreTrackId: String? = null,
        autoPlayFirst: Boolean = false,
    ) {
        if (!autoPlayFirst && restoreTrackId == null) {
            browseTrackList(
                LastPlaybackSession(type = LastPlaybackType.LOCAL_PLAYLIST, id = playlist.id, title = playlist.title),
            ) { it.openLocalPlaylist(playlist, previewOnly = true) }
        } else {
            playbackListForNavigation().openLocalPlaylist(playlist, restoreTrackId, autoPlayFirst)
        }
    }

    val activePlaylistDownloadProgress: PlaylistDownloadProgress? get() = playlistManager.activeDownloadProgress
    val lastPlaylistDownloadReport: PlaylistDownloadReport? get() = playlistManager.lastDownloadReport
    fun dismissPlaylistDownloadReport() = playlistManager.dismissDownloadReport()
    val currentTrackListSourceKey: String? get() = trackListCoordinator.currentCacheKey

    fun downloadYandexPlaylistToLocal(playlist: PlaylistInfo) = playlistManager.downloadYandexPlaylistToLocal(playlist)
    fun downloadCurrentTrackListToLocal() = trackListActions.downloadCurrentTrackListToLocal()
    fun downloadSelectedTracksToLocal(selectedTracks: List<FullTrackInfo>) =
        trackListActions.downloadSelectedTracksToLocal(selectedTracks)
    fun getUndownloadedExternalTracksInCurrentList(): List<FullTrackInfo> =
        trackListActions.getUndownloadedExternalTracksInCurrentList()
    fun downloadExternalTracksInCurrentListToLocal() = trackListActions.downloadExternalTracksInCurrentListToLocal()
    fun cancelPlaylistDownload() = playlistManager.cancelPlaylistDownload()
    fun exportLocalPlaylist(playlistId: String): String = playlistManager.exportLocalPlaylist(playlistId)

    fun addCustomSource(path: String, customName: String? = null): CustomMediaSource? =
        localMediaManager.addSource(path, customName)?.also {
            waveRuntime.refreshLocalAudioPresence()
            refreshDailyTasteScenes()
        }

    suspend fun addCustomSourceAsync(path: String, customName: String? = null): CustomMediaSource? =
        localMediaManager.addSourceAsync(path, customName)?.also {
            waveRuntime.refreshLocalAudioPresence()
            refreshDailyTasteScenes()
        }

    fun addCustomSourceInBackground(path: String, customName: String? = null) {
        launchSafe {
            val added = addCustomSourceAsync(path, customName)
            val msg = localMediaManager.statusMessage
            if (added != null && !msg.isNullOrBlank()) {
                showMessage(msg)
            } else if (added == null && !msg.isNullOrBlank()) {
                errorMessage = msg
            }
        }
    }

    fun removeCustomSource(id: String) {
        localMediaManager.removeSource(id)
        waveRuntime.refreshLocalAudioPresence()
        refreshDailyTasteScenes()
    }

    fun openCustomSource(source: CustomMediaSource, restoreTrackId: String? = null) {
        if (restoreTrackId == null) {
            browseTrackList(
                LastPlaybackSession(
                    type = LastPlaybackType.CUSTOM_SOURCE,
                    sourceId = source.id,
                    path = source.path,
                    title = source.name,
                ),
            ) { it.openCustomSource(source, previewOnly = true) }
        } else {
            playbackListForNavigation().openCustomSource(source, restoreTrackId)
        }
    }

    fun browseFolder(folderPath: String, rootPath: String? = null): FolderListing =
        trackListCoordinator.browseFolder(folderPath, rootPath)

    fun playFolder(
        folderPath: String,
        folderName: String,
        source: CustomMediaSource? = null,
        isRecursive: Boolean = true,
    ) = playbackListForNavigation().playFolder(folderPath, folderName, source, isRecursive)

    fun openFolderPlaylist(
        folderPath: String,
        folderName: String,
        source: CustomMediaSource? = null,
        restoreTrackId: String? = null,
        isRecursive: Boolean = true,
        origin: TracksListOrigin = if (source != null) TracksListOrigin.FOLDER_BROWSER else TracksListOrigin.HOME,
    ) {
        if (restoreTrackId == null) {
            browseTrackList(
                LastPlaybackSession(
                    type = LastPlaybackType.CUSTOM_FOLDER,
                    sourceId = source?.id,
                    path = folderPath,
                    title = folderName,
                    isRecursive = isRecursive,
                ),
            ) { it.openFolderPlaylist(folderPath, folderName, source, isRecursive = isRecursive, previewOnly = true, origin = origin) }
        } else {
            playbackListForNavigation().openFolderPlaylist(folderPath, folderName, source, restoreTrackId, isRecursive, origin = origin)
        }
    }

    fun playSingleLocalTrack(
        track: FullTrackInfo,
        folderTracks: List<FullTrackInfo> = listOf(track),
        folderName: String? = null,
        folderPath: String? = null,
        source: CustomMediaSource? = null,
    ) = playbackListForNavigation().playSingleLocalTrack(track, folderTracks, folderName, folderPath, source)

    fun loadNextPage() = trackListCoordinator.loadNextPage()
    fun loadAllRemainingPages() = trackListCoordinator.loadAllRemainingPages()

    fun downloadTrack(trackId: String, trackTitle: String, artistName: String) =
        downloadManager.downloadTrack(trackId, trackTitle, artistName)

    fun saveTrackToCustomFolder(
        track: FullTrackInfo,
        targetDirectory: String,
        customFileName: String? = null,
        onComplete: ((String?) -> Unit)? = null,
    ) = downloadManager.saveTrackToCustomFolder(track, targetDirectory, customFileName, onComplete)

    fun saveTrackToFilePath(
        track: FullTrackInfo,
        targetFilePath: String,
        onComplete: ((String?) -> Unit)? = null,
    ) = downloadManager.saveTrackToFilePath(track, targetFilePath, onComplete)

    fun deleteTrack(trackId: String, trackTitle: String, artistName: String) =
        trackListActions.deleteTrack(trackId, trackTitle, artistName)

    fun clearPlaylistsCache() = downloadManager.clearPlaylistsCache()
    fun clearAllDownloadedMusic() = downloadManager.clearAllDownloadedMusic()
    fun sanitizeKeepSpaces(input: String): String = downloadManager.sanitizeKeepSpaces(input)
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
            setTracksListVisible = { isTracksListVisible = it },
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
            waveTitle = currentWaveDisplay?.compactTitle ?: waveManager.currentWaveTitle,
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
    ) = trackListActions.playTrack(
        trackId = trackId,
        trackTitle = trackTitle,
        artistName = artistName,
        albumId = albumId,
        isManualSelection = isManualSelection,
        isWave = isWave,
        source = source,
        coverUriOverride = coverUriOverride,
    )

    fun playStandaloneTrack(track: FullTrackInfo) = trackListActions.playStandaloneTrack(track)
    fun playHomeFreshTrack(track: FullTrackInfo) = trackListActions.playHomeFreshTrack(track)
    fun playStatisticsTrackList(tracks: List<FullTrackInfo>, startTrack: FullTrackInfo? = null) =
        trackListActions.playStatisticsTrackList(tracks, startTrack)

    fun playPreparedTrackList(
        tracks: List<FullTrackInfo>,
        allTrackIds: List<String> = tracks.map { it.id },
        startTrackId: String? = null,
        title: String,
        cacheKey: String? = null,
        isDownloaded: Boolean = false,
        userPlaylist: PlaylistInfo? = null,
        queueSource: CustomMediaSource? = null,
        queueFolderPath: String? = null,
        session: LastPlaybackSession? = null,
        shuffle: Boolean? = null,
    ) {
        if (tracks.isEmpty()) return
        val active = playbackListForNavigation()
        active.installPreparedTrackList(
            tracks = tracks,
            allIds = allTrackIds,
            title = title,
            cacheKey = cacheKey,
            isDownloaded = isDownloaded,
            userPlaylist = userPlaylist,
            queueSource = queueSource,
            queueFolderPath = queueFolderPath,
            session = session,
        )
        if (shuffle != null) {
            setShuffleEnabled(shuffle)
        }
        val target = when {
            !startTrackId.isNullOrBlank() -> tracks.firstOrNull {
                PlaybackQueueManager.isSameTrack(it, startTrackId)
            } ?: tracks.first()
            shuffle == true && tracks.size > 1 -> tracks.random()
            else -> tracks.first()
        }
        playTrack(
            trackId = target.id,
            trackTitle = target.title,
            artistName = target.artists.joinToString(", ") { it.name }.ifBlank { "Unknown Artist" },
            albumId = target.albums.firstOrNull()?.id,
            isManualSelection = true,
            isWave = false,
            source = TrackPlaySource.PLAY,
            coverUriOverride = target.coverUri,
        )
    }

    fun playActiveQueueTrack(trackId: String) {
        val pendingItem = upNextState.pending.firstOrNull { PlaybackQueueManager.isSameTrack(it.track, trackId) }
        if (pendingItem != null) {
            playbackManager.upNextQueue.remove(pendingItem.key)
            playStandaloneTrack(pendingItem.track)
            return
        }
        if (isWaveMode) {
            val waveIdx = waveTracks.indexOfFirst { PlaybackQueueManager.isSameTrack(it, trackId) }
            if (waveIdx >= 0) {
                playWaveTrack(waveIdx, manualPick = true)
                return
            }
            val pastTrack = wavePastTracks.firstOrNull { PlaybackQueueManager.isSameTrack(it, trackId) }
            if (pastTrack != null) {
                playStandaloneTrack(pastTrack)
                return
            }
        }
        val track = trackListNavigation.active.findTrackById(trackId) ?: return
        playTrack(
            trackId = track.id,
            trackTitle = track.title,
            artistName = track.artists.joinToString(", ") { it.name }.ifBlank { "Unknown Artist" },
            albumId = track.albums.firstOrNull()?.id,
            isManualSelection = true,
            isWave = false,
            source = TrackPlaySource.PLAY,
            coverUriOverride = track.coverUri,
        )
    }

    fun activeQueueWindow(maxBefore: Int = 5, maxAfter: Int = 30): Pair<List<FullTrackInfo>, Int> {
        val currentId = playerTrackId
        val upNextPending = upNextState.pending.map { it.track }
        val insertedCurrent = upNextState.current?.takeIf { it.inserted }?.track
        if (insertedCurrent != null) {
            val upcoming = if (isWaveMode) {
                val tracks = waveTracks.toList()
                val startAfter = (waveCurrentIndex + 1).coerceAtMost(tracks.size)
                tracks.drop(startAfter).take(maxAfter)
            } else {
                trackListNavigation.active.loadedTracks.take(maxAfter)
            }
            val combined = ArrayList<FullTrackInfo>(1 + upNextPending.size + upcoming.size)
            combined.add(insertedCurrent)
            combined.addAll(upNextPending)
            combined.addAll(upcoming)
            return combined to 0
        }
        if (isWaveMode) {
            val tracks = waveTracks.toList()
            val curIdx = when {
                currentId != null -> tracks.indexOfFirst { PlaybackQueueManager.isSameTrack(it, currentId) }
                else -> -1
            }.takeIf { it >= 0 } ?: waveCurrentIndex.coerceIn(0, (tracks.size - 1).coerceAtLeast(0))
            if (tracks.isEmpty()) {
                val fallback = getCurrentPlayingTrackInfo() ?: return emptyList<FullTrackInfo>() to -1
                return (listOf(fallback) + upNextPending.take(maxAfter)) to 0
            }
            val start = (curIdx - maxBefore).coerceAtLeast(0)
            val end = (curIdx + maxAfter).coerceAtMost(tracks.lastIndex)
            val before = tracks.subList(start, curIdx)
            val current = tracks[curIdx]
            val after = tracks.subList((curIdx + 1).coerceAtMost(tracks.size), end + 1)
            val combined = ArrayList<FullTrackInfo>(before.size + 1 + upNextPending.size + after.size)
            combined.addAll(before)
            combined.add(current)
            combined.addAll(upNextPending)
            combined.addAll(after)
            return combined to before.size
        }

        val activeCoordinator = trackListNavigation.active
        val activeTracks = activeCoordinator.loadedTracksSnapshot
        if (activeTracks.isNotEmpty()) {
            val curIdx = if (currentId != null) {
                activeCoordinator.findTrackIndexById(currentId)
            } else {
                -1
            }
            if (curIdx >= 0) {
                val start = (curIdx - maxBefore).coerceAtLeast(0)
                val end = (curIdx + maxAfter).coerceAtMost(activeTracks.lastIndex)
                val before = activeTracks.subList(start, curIdx)
                val current = activeTracks[curIdx]
                val after = activeTracks.subList((curIdx + 1).coerceAtMost(activeTracks.size), end + 1)
                val combined = ArrayList<FullTrackInfo>(before.size + 1 + upNextPending.size + after.size)
                combined.addAll(before)
                combined.add(current)
                combined.addAll(upNextPending)
                combined.addAll(after)
                return combined to before.size
            }
            val currentInfo = getCurrentPlayingTrackInfo()
            if (currentInfo != null) {
                val combined = ArrayList<FullTrackInfo>(1 + upNextPending.size + maxAfter)
                combined.add(currentInfo)
                combined.addAll(upNextPending)
                combined.addAll(activeTracks.take(maxAfter))
                return combined to 0
            }
            return activeTracks.take(maxAfter + 1) to 0
        }

        val currentInfo = getCurrentPlayingTrackInfo() ?: return emptyList<FullTrackInfo>() to -1
        return (listOf(currentInfo) + upNextPending.take(maxAfter)) to 0
    }

    fun playTrackByExternalId(trackId: String) = playbackListForNavigation().playTrackByExternalId(trackId)

    fun playTrackForceLQ(
        trackId: String,
        trackTitle: String,
        artistName: String,
        source: TrackPlaySource = TrackPlaySource.PLAY,
    ) = playbackManager.playTrackForceLQ(
        targetTrackId = trackId,
        targetTrackTitle = trackTitle,
        targetArtistName = artistName,
        source = source,
    )

    fun togglePlayPause() = playbackManager.togglePlayPause()
    fun stopPlayback() = playbackManager.stopPlayback()
    fun seekPlayer(positionMs: Long) = playbackManager.seekTo(positionMs)
    fun setAppForeground(inForeground: Boolean) {
        playbackManager.setAppForeground(inForeground)
        if (inForeground) sleepTimerController.onPlaybackTick()
    }

    val upNextState get() = playbackManager.upNextQueue.state
    val upNextContinuationTitle
        get() = if (isWaveMode) {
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

    fun finishUpNextReorder() = playbackManager.refreshUpNextPreload()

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
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            AppLogger.e("SearchViewModel", "Ошибка playPrevTrack: ${t.message}")
        }
    }

    val trackDetailsCoordinator: TrackDetailsCoordinator by lazy {
        TrackDetailsCoordinator(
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

    val tasteStatistics: TasteStatisticsSnapshot? get() = waveRuntime.diagnosticsCoordinator.tasteStatistics
    val isTasteStatisticsLoading: Boolean get() = waveRuntime.diagnosticsCoordinator.isTasteStatisticsLoading
    val isTasteExporting: Boolean get() = waveRuntime.diagnosticsCoordinator.isTasteExporting
    val tasteExportPath: String? get() = waveRuntime.diagnosticsCoordinator.tasteExportPath
    val tasteExportMessage: String? get() = waveRuntime.diagnosticsCoordinator.tasteExportMessage

    fun refreshTasteStatistics() = waveRuntime.diagnosticsCoordinator.refreshTasteStatistics()
    fun exportWaveDiagnostics() = waveRuntime.diagnosticsCoordinator.exportWaveDiagnostics()

    override fun onCleared() {
        super.onCleared()
        sleepTimerController.release()
        artistAlbumsCoordinator.dispose()
        waveRuntime.close()
        userCollectionStore.close()
        trackPlayStatsStore.close()
        listeningDailyStore.close()
        trackLoudnessStore.close()
        playbackManager.release()
    }
}
