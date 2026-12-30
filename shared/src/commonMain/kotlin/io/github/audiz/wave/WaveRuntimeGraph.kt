package io.github.audiz.wave

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import io.github.audiz.addons.AiFilterMode
import io.github.audiz.api.MusicRepository
import io.github.audiz.dsp.TrackAudioFeatures
import io.github.audiz.likes.HiddenRecommendationsStore
import io.github.audiz.likes.LikedTracksStore
import io.github.audiz.models.CustomMediaSource
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.models.PlaylistInfo
import io.github.audiz.player.PlaybackHistoryEntry
import io.github.audiz.player.RecentPlaybackHistory
import io.github.audiz.player.TrackLoudnessStore
import io.github.audiz.player.TrackPlayStatsStore
import io.github.audiz.util.AppLogger
import io.github.audiz.wave.microai.ArtistNameNormalizer
import io.github.audiz.wave.microai.ArtistVectorMap
import io.github.audiz.wave.microai.DeadTrackIdsStore
import io.github.audiz.wave.microai.MicroAiAssetLoader
import io.github.audiz.wave.microai.MicroAiRanker
import io.github.audiz.wave.microai.PersonalPackStore
import io.github.audiz.wave.microai.SeedCatalog
import io.github.audiz.wave.microai.SessionRepulsionRing
import io.github.audiz.wave.microai.TasteModelStore
import io.github.audiz.wave.microai.WaveSwitchbackController
import io.github.audiz.wave.remote.RecSysWaveClient
import io.github.audiz.wave.remote.RemoteActivationResult
import io.github.audiz.wave.remote.RemoteWaveConnectionUiState
import io.github.audiz.wave.remote.RemoteWaveCoordinator
import io.github.audiz.wave.telemetry.WaveTelemetryPreview
import io.github.audiz.wave.telemetry.WaveTelemetryQueueStore
import io.github.audiz.wave.telemetry.WaveTelemetryUploader
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

internal class WaveRuntimeGraph(
    private val scope: CoroutineScope,
    private val repository: MusicRepository,
    private val recentPlaybackHistory: RecentPlaybackHistory,
    private val trackPlayStatsStore: TrackPlayStatsStore,
    private val launchSafe: (suspend CoroutineScope.() -> Unit) -> Job,
    private val getMusicStoragePath: () -> String,
    private val isWaveTelemetryOptIn: () -> Boolean,
    private val proxyHttpClientProvider: () -> HttpClient?,
    private val getLikedTracksStore: () -> LikedTracksStore,
    private val getHiddenRecommendationsStore: () -> HiddenRecommendationsStore,
    private val isTrackLiked: (FullTrackInfo) -> Boolean,
    private val isTrackOrArtistHidden: (FullTrackInfo) -> Boolean,
    private val awaitLikedStoreLoaded: suspend () -> Unit,
    private val awaitHiddenStoreLoaded: suspend () -> Unit,
    private val getPlaylistsVersion: () -> Long,
    private val getDownloadVersion: () -> Int,
    private val getLocalPlaylists: () -> List<LocalPlaylist>,
    private val getUserPlaylists: () -> List<PlaylistInfo>,
    private val getUserPlaylistTrackIds: () -> Map<Long, Set<String>>,
    private val getCustomMediaSources: () -> List<CustomMediaSource>,
    private val getCustomSourceTracks: (CustomMediaSource) -> List<FullTrackInfo>,
    private val getDownloadedTracks: () -> List<FullTrackInfo>,
    private val hasYandexAccessToken: () -> Boolean,
    private val isYouTubeEnabled: () -> Boolean,
    private val checkYouTubeAvailable: suspend () -> Boolean,
    private val getAiFilterMode: () -> AiFilterMode,
    private val getLikedArtists: () -> List<FullArtistInfo>,
    private val shouldSkipInAiFilter: (FullTrackInfo, () -> Boolean) -> Boolean,
    private val isArtistIdLikedInAiFilter: (List<FullArtistInfo>) -> Boolean,
    private val getAudioFeaturesByTaste: () -> Map<String, TrackAudioFeatures>,
    private val getSessionRepulsionRing: () -> SessionRepulsionRing,
    private val isRecentRepeat: (FullTrackInfo) -> Boolean,
    private val getLoopProtectionExcludedEntries: () -> List<PlaybackHistoryEntry>,
    private val onManagedYouTubeAccessChanged: (active: Boolean, shouldAutoEnableYouTube: Boolean) -> Unit = { _, _ -> },
) {
    @Volatile
    var artistVectorMap: ArtistVectorMap? = null
        private set

    var artistCatalogRevision by mutableIntStateOf(0)
        private set

    @Volatile
    var seedCatalog: SeedCatalog? = null
        private set

    val traceLogger: OurWaveTraceLogger = OurWaveTraceLogger(
        scope = scope,
        getMusicStoragePath = getMusicStoragePath,
    )

    val artistSimilarityStore: ArtistSimilarityStore = ArtistSimilarityStore(
        scope = scope,
        getMusicStoragePath = getMusicStoragePath,
        coreArtistsProvider = { tasteGraphHelper.collectCoreTasteArtists() },
    ).also { store ->
        scope.launch { store.loadFromDisk() }
    }

    val tasteGraphHelper: WaveTasteGraphHelper by lazy {
        WaveTasteGraphHelper(
            likedTracksStore = getLikedTracksStore(),
            trackPlayStatsStore = trackPlayStatsStore,
            artistSimilarityStore = artistSimilarityStore,
        )
    }

    val tasteModelStore: TasteModelStore = TasteModelStore(
        scope = scope,
        getMusicStoragePath = getMusicStoragePath,
    )

    val deadTrackIdsStore: DeadTrackIdsStore = DeadTrackIdsStore(
        scope = scope,
        getMusicStoragePath = getMusicStoragePath,
    )

    val switchbackController: WaveSwitchbackController = WaveSwitchbackController()

    private val assetLoader: MicroAiAssetLoader = MicroAiAssetLoader(
        getMusicStoragePath = getMusicStoragePath,
    )

    private val personalPackStore: PersonalPackStore = PersonalPackStore(
        getMusicStoragePath = getMusicStoragePath,
    )

    private val recSysWaveClient: RecSysWaveClient = RecSysWaveClient()

    val remoteWaveCoordinator: RemoteWaveCoordinator = RemoteWaveCoordinator(
        scope = scope,
        client = recSysWaveClient,
        personalPackStore = personalPackStore,
        assetLoader = assetLoader,
        onAssetsUpdated = { updated ->
            artistVectorMap = updated.vectorMap
            if (updated.seedCatalog != null) {
                seedCatalog = updated.seedCatalog
            }
            artistCatalogRevision++
            refreshDailyTasteScenes()
        },
        onManagedYouTubeAccessChanged = onManagedYouTubeAccessChanged,
    )

    val remoteConnectionState: RemoteWaveConnectionUiState
        get() = remoteWaveCoordinator.uiState

    val telemetryQueueStore: WaveTelemetryQueueStore = WaveTelemetryQueueStore(
        scope = scope,
        getMusicStoragePath = getMusicStoragePath,
        isOptInEnabled = isWaveTelemetryOptIn,
        getArtistVectorMap = { artistVectorMap },
        onEventRecorded = { queuedCount ->
            telemetryUploader.onEventRecorded(queuedCount)
        },
    )

    val diagnosticsCoordinator: WaveDiagnosticsCoordinator by lazy {
        WaveDiagnosticsCoordinator(
            scope = scope,
            getMusicStoragePath = getMusicStoragePath,
            likedTracksStore = getLikedTracksStore(),
            trackPlayStatsStore = trackPlayStatsStore,
            artistSimilarityStore = artistSimilarityStore,
            tasteModelStore = tasteModelStore,
            waveTelemetryQueueStore = telemetryQueueStore,
            remoteWaveCoordinator = remoteWaveCoordinator,
            isWaveTelemetryOptIn = isWaveTelemetryOptIn,
            getArtistVectorMap = { artistVectorMap },
        )
    }

    val telemetryUploader: WaveTelemetryUploader = WaveTelemetryUploader(
        scope = scope,
        queueStore = telemetryQueueStore,
        isOptInEnabled = isWaveTelemetryOptIn,
        recSysClient = recSysWaveClient,
        modelDeltaProvider = { diagnosticsCoordinator.buildTelemetryModelDelta() },
        proxyHttpClientProvider = proxyHttpClientProvider,
    )

    val homeScenesCoordinator: WaveHomeScenesCoordinator by lazy {
        WaveHomeScenesCoordinator(
            launchSafe = { block -> launchSafe { block() } },
            awaitLikedStoreLoaded = awaitLikedStoreLoaded,
            likedTracksStore = getLikedTracksStore(),
            hiddenRecommendationsStore = getHiddenRecommendationsStore(),
            tasteModelStore = tasteModelStore,
            remoteWaveCoordinator = remoteWaveCoordinator,
            getArtistVectorMap = { artistVectorMap },
            getMusicStoragePath = getMusicStoragePath,
            getLocalPlaylists = getLocalPlaylists,
            getUserPlaylists = getUserPlaylists,
            getCustomMediaSources = getCustomMediaSources,
        )
    }

    private val userLibraryPoolCollector: UserLibraryPoolCollector by lazy {
        UserLibraryPoolCollector(
            repository = repository,
            getMusicStoragePath = getMusicStoragePath,
            getDownloadedTracks = getDownloadedTracks,
            getLocalPlaylists = getLocalPlaylists,
            getCustomMediaSources = getCustomMediaSources,
            getCustomSourceTracks = getCustomSourceTracks,
            getUserPlaylists = getUserPlaylists,
            getUserPlaylistTrackIds = getUserPlaylistTrackIds,
            getLibraryVersionSignature = {
                val customSig = getCustomMediaSources().joinToString(",") { "${it.id}:${it.path}:${it.trackCount}" }
                val userPlSig = getUserPlaylists().joinToString(",") { "${it.uid}:${it.kind}:${it.trackCount}" }
                "${getLikedTracksStore().currentMutationVersion}|${getPlaylistsVersion()}|${getDownloadVersion()}|${getMusicStoragePath()}|$customSig|$userPlSig"
            },
            backgroundScope = scope,
        )
    }

    val ourWaveEngine: OurWaveEngine by lazy {
        OurWaveEngine(
            repository = repository,
            likedTracksStore = getLikedTracksStore(),
            recentPlaybackHistory = recentPlaybackHistory,
            getDownloadedTracks = getDownloadedTracks,
            isTrackDisliked = isTrackOrArtistHidden,
            shouldSkipTrack = ::shouldSkipTrackByAi,
            isRecentRepeat = isRecentRepeat,
            awaitHiddenStoreLoaded = awaitHiddenStoreLoaded,
            artistSimilarityStore = artistSimilarityStore,
            getLocalPlaylists = getLocalPlaylists,
            checkYouTubeAvailable = checkYouTubeAvailable,
            traceLogger = traceLogger,
            trackPlayStatsStore = trackPlayStatsStore,
            getArtistVectorMap = { artistVectorMap },
            getSeedCatalog = { seedCatalog },
            deadTrackIdsStore = deadTrackIdsStore,
            tasteModelStore = tasteModelStore,
            getSessionRepulsionRing = getSessionRepulsionRing,
            getLikedTracksVersion = { getLikedTracksStore().currentMutationVersion },
            getHiddenArtistsVersion = { getHiddenRecommendationsStore().revision },
            getHiddenArtists = { getHiddenRecommendationsStore().allHiddenArtists().mapTo(HashSet()) { it.name } },
            getAiFilterMode = getAiFilterMode,
            hasYandexAccessToken = hasYandexAccessToken,
            switchbackController = switchbackController,
            remoteWaveCoordinator = remoteWaveCoordinator,
            getAllowedAiArtistIds = {
                getLikedArtists().mapNotNull {
                    it.id.takeIf { id -> id > 0L && id <= Int.MAX_VALUE }?.toInt()
                }
            },
            getAudioFeaturesByTaste = getAudioFeaturesByTaste,
            userLibraryPoolCollector = userLibraryPoolCollector,
            getLoopProtectionExcludedEntries = getLoopProtectionExcludedEntries,
        )
    }

    fun shouldSkipTrackByAi(track: FullTrackInfo): Boolean {
        val likedCheck: () -> Boolean = { isTrackLiked(track) }
        if (shouldSkipInAiFilter(track, likedCheck)) return true
        val map = artistVectorMap ?: return false
        val slots = map.resolveTrackSlots(track.artists, track.artists.firstOrNull()?.name.orEmpty()) ?: return false
        val aiLevel = maxOf(
            map.aiLevel(slots.primarySlot),
            if (slots.secondarySlot >= 0) map.aiLevel(slots.secondarySlot) else 0,
        )
        if (aiLevel < 2) return false
        return MicroAiRanker.shouldBlockByAiLevel(
            aiLevel = aiLevel,
            aiFilterMode = getAiFilterMode(),
            isTrackOrArtistLiked = isArtistIdLikedInAiFilter(track.artists) || likedCheck(),
        )
    }

    fun attachAndStart(
        waveManager: WaveManager,
        trackLoudnessStore: TrackLoudnessStore,
        isWavePlaybackActiveFlow: Flow<Boolean>,
    ) {
        tasteModelStore.preload()
        deadTrackIdsStore.preload()
        repository.setManagedYouTubeGatewayAuthProvider(remoteWaveCoordinator.createManagedYouTubeAuthProvider())
        remoteWaveCoordinator.preloadPersonalPack()
        remoteWaveCoordinator.syncManagedYouTubeOnStartup()
        val optIn = isWaveTelemetryOptIn()
        if (remoteWaveCoordinator.uiState.feedbackOptIn != optIn) {
            remoteWaveCoordinator.toggleFeedbackOptIn(optIn)
        }
        waveManager.attachRemoteWaveCoordinator(remoteWaveCoordinator)
        waveManager.attachTelemetryQueue(
            queueStore = telemetryQueueStore,
            getAudioFeatures = { track ->
                trackLoudnessStore.findAudioFeatures(
                    filePath = track.id.takeIf { it.startsWith("local:") }?.removePrefix("local:"),
                    artist = track.artists.joinToString(", ") { it.name },
                    title = track.title,
                )
            },
        )
        if (optIn) {
            telemetryQueueStore.preload()
            telemetryUploader.scheduleStartupFlush()
        }
        scope.launch {
            isWavePlaybackActiveFlow
                .distinctUntilChanged()
                .collect { active ->
                    telemetryUploader.onWavePlaybackActiveChanged(active)
                }
        }
        waveManager.attachMicroAi(
            tasteModelStore = tasteModelStore,
            getArtistVectorMap = { artistVectorMap },
            getLikedTracksVersion = { getLikedTracksStore().currentMutationVersion },
            getLikedTracks = { getLikedTracksStore().allEntriesUnorderedSnapshot().second },
            getHiddenArtistsVersion = { getHiddenRecommendationsStore().revision },
            getHiddenArtists = { getHiddenRecommendationsStore().allHiddenArtists().mapTo(HashSet()) { it.name } },
            getSimilarityGraph = { artistSimilarityStore.snapshotGraph() },
            isTrackLiked = isTrackLiked,
            switchbackController = switchbackController,
        )
        scope.launch {
            try {
                val loaded = assetLoader.loadAssets()
                artistVectorMap = loaded.vectorMap
                seedCatalog = loaded.seedCatalog
                artistCatalogRevision++
                AppLogger.i(
                    "WaveAssets",
                    "Загружены данные рекомендаций (артистов=${loaded.vectorMap.artistCount}, " +
                        "треков=${loaded.seedCatalog?.trackCount ?: 0})",
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w("WaveAssets", "Не удалось загрузить локальные данные рекомендаций: ${e.message}")
            } finally {
                refreshDailyTasteScenes()
            }
        }
    }

    suspend fun loadWaveTelemetryPreview(): WaveTelemetryPreview =
        diagnosticsCoordinator.loadWaveTelemetryPreview()

    fun activateRemoteWaveTicket(
        rawTicketOrUri: String,
        waveManager: WaveManager,
        onComplete: ((Boolean, String) -> Unit)? = null,
    ) {
        scope.launch {
            val res = remoteWaveCoordinator.activateWithTicket(rawTicketOrUri)
            when (res) {
                is RemoteActivationResult.Success -> {
                    refreshRemotePersonalPack(force = true)
                    waveManager.onRemoteWaveModeChanged("сервер рекомендаций подключён")
                    onComplete?.invoke(true, "Сервер рекомендаций подключён (устройств: ${res.devicesUsed}/${res.devicesLimit})")
                }
                is RemoteActivationResult.Failure -> {
                    onComplete?.invoke(false, res.userMessage)
                }
            }
        }
    }

    fun toggleRemoteWaveEnabled(enabled: Boolean, waveManager: WaveManager) {
        remoteWaveCoordinator.toggleEnabled(enabled)
        waveManager.onRemoteWaveModeChanged(if (enabled) "сервер рекомендаций включён" else "сервер рекомендаций выключен")
    }

    fun toggleRemoteWaveAbTestEnabled(enabled: Boolean, waveManager: WaveManager) {
        remoteWaveCoordinator.toggleAbTestEnabled(enabled)
        waveManager.onRemoteWaveModeChanged(if (enabled) "A/B-тест включён" else "режим только ИИ+")
    }

    fun toggleWaveTelemetryOptIn(enabled: Boolean, persistSetting: (Boolean) -> Unit) {
        persistSetting(enabled)
        remoteWaveCoordinator.toggleFeedbackOptIn(enabled)
        telemetryUploader.onOptInChanged(enabled)
        if (!enabled) {
            telemetryQueueStore.clearImmediately()
        } else {
            telemetryQueueStore.preload()
        }
    }

    fun disconnectRemoteWave(waveManager: WaveManager) {
        remoteWaveCoordinator.disconnect()
        waveManager.onRemoteWaveModeChanged("сервер рекомендаций отключён")
    }

    fun refreshRemotePersonalPack(force: Boolean = true) {
        homeScenesCoordinator.refreshRemotePersonalPack(
            force = force,
            allowYandex = hasYandexAccessToken(),
            allowYouTube = isYouTubeEnabled(),
            aiFilterMode = getAiFilterMode(),
            likedArtists = getLikedArtists(),
        )
    }

    fun refreshDailyTasteScenes() {
        homeScenesCoordinator.refreshDailyTasteScenes()
    }

    fun defaultOnboardingStarterArtists(limit: Int = 20): List<String> =
        artistVectorMap?.starterOnboardingArtists(DEFAULT_STARTER_ARTISTS, limit).orEmpty()

    fun searchOnboardingArtists(query: String, limit: Int = 24): List<String> =
        artistVectorMap?.searchArtistsByName(query, limit).orEmpty()

    fun applyOnboardingStarterArtists(artistNames: List<String>) {
        val unique = artistNames
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
            .take(12)
            .toList()
        if (unique.isEmpty()) return
        for (name in unique) {
            val key = ArtistNameNormalizer.normalizeArtistMatchKey(name)
            if (key.isNotEmpty()) {
                tasteModelStore.recordExplicitArtistPreference(
                    artistKey = key,
                    positive = true,
                    weight = 3.0f,
                )
            }
        }
        refreshDailyTasteScenes()
        refreshRemotePersonalPack(force = true)
    }

    fun close() {
        artistSimilarityStore.close()
        tasteModelStore.close()
        deadTrackIdsStore.close()
        traceLogger.close()
        telemetryUploader.close()
        telemetryQueueStore.close()
    }

    companion object {
        private val DEFAULT_STARTER_ARTISTS = listOf(
            "Кино",
            "Король и Шут",
            "Земфира",
            "Сплин",
            "Би-2",
            "Miyagi & Эндшпиль",
            "Скриптонит",
            "Баста",
            "Монеточка",
            "Три дня дождя",
            "Linkin Park",
            "Imagine Dragons",
            "Coldplay",
            "Arctic Monkeys",
            "The Weeknd",
            "Billie Eilish",
            "Daft Punk",
            "Depeche Mode",
            "Metallica",
            "Rammstein",
            "Hans Zimmer",
            "Ludovico Einaudi",
            "Nirvana",
            "Queen",
        )
    }
}
