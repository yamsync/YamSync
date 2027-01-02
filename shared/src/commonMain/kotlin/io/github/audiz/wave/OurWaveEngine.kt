package io.github.audiz.wave

import io.github.audiz.DispatcherIO
import io.github.audiz.addons.AiFilterMode
import io.github.audiz.api.MusicRepository
import io.github.audiz.currentTimeMillis
import io.github.audiz.dsp.TrackAudioFeatures
import io.github.audiz.external.extractYouTubeVideoId
import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.likes.LikedArtistEntry
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.LikedTracksStore
import io.github.audiz.likes.UserCollectionTasteBundle
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.player.PlaybackHistoryEntry
import io.github.audiz.player.RecentPlaybackHistory
import io.github.audiz.player.TrackPlayStatsStore
import io.github.audiz.player.TrackPlayStatsView
import io.github.audiz.util.AppLogger
import io.github.audiz.wave.microai.AggregatedTasteModel
import io.github.audiz.wave.microai.ArtistCatalogGateway
import io.github.audiz.wave.microai.ArtistVectorMap
import io.github.audiz.wave.microai.DeadTrackIdsStore
import io.github.audiz.wave.microai.LocalTrackCatalog
import io.github.audiz.wave.microai.MicroAiCrdt
import io.github.audiz.wave.microai.RepositoryArtistCatalogGateway
import io.github.audiz.wave.microai.SeedCatalog
import io.github.audiz.wave.microai.SessionRepulsionRing
import io.github.audiz.wave.microai.TasteClusterSnapshot
import io.github.audiz.wave.microai.TasteModelStore
import io.github.audiz.wave.microai.VectorCatalogPoolCollector
import io.github.audiz.wave.microai.WavePoolArm
import io.github.audiz.wave.microai.WaveRankerExperimentMode
import io.github.audiz.wave.microai.WaveSwitchbackController
import io.github.audiz.wave.remote.RemoteWaveCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.round

data class OurWaveBatchResult internal constructor(
    val tracks: List<FullTrackInfo>,
    val trackOriginSeeds: Map<String, String> = emptyMap(),
    val effectiveSource: WaveEngineSource = WaveEngineSource.OUR_YOUTUBE,
    val failureReason: String? = null,
    val exploredClusterKeys: Set<String> = emptySet(),
    val totalAvailableClusters: Int = 0,
    val batchId: String? = null,
    internal val traceItemsByTrackId: Map<String, WaveScoreTraceItem> = emptyMap(),
    val abTestEnabled: Boolean? = null,
    val switchbackExp: String? = null,
    val switchbackArm: String? = null,
    val switchbackBlockId: String? = null,
    val anchorOriginSeedKeys: Set<String> = emptySet(),
    val batchPhase: WaveMoodPhase? = null,
    val batchShiftRatio: Float? = null,
    val remoteModelVersion: Int? = null,
)

class OurWaveEngine internal constructor(
    private val repository: MusicRepository,
    private val likedTracksStore: LikedTracksStore,
    private val recentPlaybackHistory: RecentPlaybackHistory,
    private val getDownloadedTracks: suspend () -> List<FullTrackInfo>,
    private val isTrackDisliked: (FullTrackInfo) -> Boolean,
    private val shouldSkipTrack: (FullTrackInfo) -> Boolean,
    private val isRecentRepeat: (FullTrackInfo) -> Boolean,
    private val awaitHiddenStoreLoaded: suspend () -> Unit = {},
    private val awaitCollectionStoreLoaded: suspend () -> Unit = {},
    private val awaitInitialCollectionSyncIfNeeded: suspend () -> Unit = {},
    private val getCollectionVersion: () -> Long = { 0L },
    private val getCollectionSignals: (likedTracksCount: Int, localFallbackTracks: List<FullTrackInfo>) -> UserCollectionTasteBundle = { _, _ -> UserCollectionTasteBundle.EMPTY },
    private val artistSimilarityStore: ArtistSimilarityStore? = null,
    private val getLocalPlaylists: () -> List<LocalPlaylist> = { emptyList() },
    private val checkYouTubeAvailable: suspend () -> Boolean = { true },
    private val traceLogger: OurWaveTraceLogger? = null,
    private val trackPlayStatsStore: TrackPlayStatsStore? = null,
    private val getArtistVectorMap: () -> ArtistVectorMap? = { null },
    private val getSeedCatalog: () -> SeedCatalog? = { null },
    private val deadTrackIdsStore: DeadTrackIdsStore? = null,
    private val tasteModelStore: TasteModelStore? = null,
    private val getSessionRepulsionRing: () -> SessionRepulsionRing? = { null },
    private val getLikedTracksVersion: () -> Long = { -1L },
    private val getHiddenArtistsVersion: () -> Long = { -1L },
    private val getHiddenArtists: () -> Set<String> = { emptySet() },
    private val getAiFilterMode: () -> AiFilterMode = { AiFilterMode.LABELS },
    private val hasYandexAccessToken: () -> Boolean = { repository.getAccessToken().isNotBlank() },
    private val switchbackController: WaveSwitchbackController? = null,
    private val remoteWaveCoordinator: RemoteWaveCoordinator? = null,
    private val getAllowedAiArtistIds: () -> List<Int> = { emptyList() },
    private val getAudioFeaturesByTaste: () -> Map<String, TrackAudioFeatures> = { emptyMap() },
    private val catalogGateway: ArtistCatalogGateway = RepositoryArtistCatalogGateway(repository),
    private val rankerExperimentMode: () -> WaveRankerExperimentMode = { WaveRankerExperimentMode.TEAM_DRAFT_INTERLEAVING },
    private val userLibraryPoolCollector: UserLibraryPoolCollector? = null,
    private val getLoopProtectionExcludedEntries: () -> List<PlaybackHistoryEntry> = { emptyList() },
    private val getWaveDiversityMode: () -> WaveDiversityMode = { WaveDiversityMode.AUTO },
    private val getMyWaveConfig: () -> MyWaveConfig = { MyWaveConfig.DEFAULT },
    private val getLikedArtists: () -> List<LikedArtistEntry> = { emptyList() },
    private val nowMs: () -> Long = ::currentTimeMillis,
) {
    private val effectiveLibraryCollector: UserLibraryPoolCollector by lazy {
        userLibraryPoolCollector ?: UserLibraryPoolCollector(
            getDownloadedTracks = getDownloadedTracks,
            getLocalPlaylists = getLocalPlaylists,
            nowMs = nowMs,
        )
    }
    private val candidateFilter = OurWaveCandidateFilter(
        deadTrackIdsStore = deadTrackIdsStore,
        isTrackDisliked = isTrackDisliked,
        shouldSkipTrack = shouldSkipTrack,
        isRecentRepeat = isRecentRepeat,
    )
    private val vectorCatalogCollector = VectorCatalogPoolCollector(
        gateway = catalogGateway,
        nowMs = nowMs,
    )
    private val radioCollector = OurWaveRadioCollector(
        repository = repository,
        likedTracksStore = likedTracksStore,
        artistSimilarityStore = artistSimilarityStore,
        nowMs = nowMs,
    )
    private val familiarHooksBuilder = OurWaveFamiliarHooksBuilder(
        tasteModelStore = tasteModelStore,
        getLocalPlaylists = getLocalPlaylists,
        isTrackDisliked = isTrackDisliked,
        shouldSkipTrack = shouldSkipTrack,
        isRecentRepeat = isRecentRepeat,
    )
    private val remoteBatchBuilder = OurWaveRemoteBatchBuilder(
        catalogGateway = catalogGateway,
        deadTrackIdsStore = deadTrackIdsStore,
        tasteModelStore = tasteModelStore,
        traceLogger = traceLogger,
        getSessionRepulsionRing = getSessionRepulsionRing,
        getLikedTracksVersion = getLikedTracksVersion,
        getCollectionVersion = getCollectionVersion,
        getHiddenArtistsVersion = getHiddenArtistsVersion,
        getHiddenArtists = getHiddenArtists,
        getAiFilterMode = getAiFilterMode,
        getAllowedAiArtistIds = getAllowedAiArtistIds,
        getAudioFeaturesByTaste = getAudioFeaturesByTaste,
        getLoopProtectionExcludedEntries = getLoopProtectionExcludedEntries,
        getWaveDiversityMode = getWaveDiversityMode,
        nextBatchId = OurWaveBatchSupport::newBatchId,
        formatTraceTrack = OurWaveBatchSupport::formatTraceTrack,
        filterBatchCandidates = { candidates, exIds, exKeys, lk, lowQ, hol, enf, ym, yt ->
            candidateFilter.filter(
                candidates = candidates,
                excludedNormalizedIds = exIds,
                excludedTasteKeys = exKeys,
                likedKeys = lk,
                filterLowQualityUploads = lowQ,
                filterHolidayTracks = hol,
                enforceOnlineSources = enf,
                allowYandex = ym,
                allowYouTube = yt,
            )
        },
    )
    private val libraryBatchBuilder = OurWaveLibraryBatchBuilder(
        recentPlaybackHistory = recentPlaybackHistory,
        artistSimilarityStore = artistSimilarityStore,
        getLocalPlaylists = getLocalPlaylists,
        checkYouTubeAvailable = checkYouTubeAvailable,
        traceLogger = traceLogger,
        trackPlayStatsStore = trackPlayStatsStore,
        getArtistVectorMap = getArtistVectorMap,
        getSeedCatalog = getSeedCatalog,
        deadTrackIdsStore = deadTrackIdsStore,
        tasteModelStore = tasteModelStore,
        getSessionRepulsionRing = getSessionRepulsionRing,
        getLikedTracksVersion = getLikedTracksVersion,
        getCollectionVersion = getCollectionVersion,
        getCollectionSignals = { getCollectionSignals(likedTracksStore.count, emptyList()) },
        getHiddenArtistsVersion = getHiddenArtistsVersion,
        getHiddenArtists = getHiddenArtists,
        getAiFilterMode = getAiFilterMode,
        hasYandexAccessToken = hasYandexAccessToken,
        remoteWaveCoordinator = remoteWaveCoordinator,
        getAudioFeaturesByTaste = getAudioFeaturesByTaste,
        rankerExperimentMode = rankerExperimentMode,
        isTrackDisliked = isTrackDisliked,
        shouldSkipTrack = shouldSkipTrack,
        isRecentRepeat = isRecentRepeat,
        candidateFilter = candidateFilter,
        libraryCollectorProvider = { effectiveLibraryCollector },
        vectorCatalogCollector = vectorCatalogCollector,
        radioCollector = radioCollector,
        getWaveDiversityMode = getWaveDiversityMode,
        getMyWaveConfig = getMyWaveConfig,
        getLikedArtists = getLikedArtists,
        tryFetchRemotePlusOneTracks = ::fetchRemotePlusOneTracks,
    )

    private suspend fun fetchRemotePlusOneTracks(
        referenceTracks: List<FullTrackInfo>,
        excludedIds: Set<String>,
        excludedTasteKeys: Set<String>,
        recentPastTracks: List<FullTrackInfo>,
        sessionMood: OurWaveSessionSnapshot,
        allowYm: Boolean,
        youtubeAvailable: Boolean,
        limit: Int,
        now: Long,
    ): List<FullTrackInfo> {
        val coordinator = remoteWaveCoordinator ?: return emptyList()
        if (!coordinator.isConnectedAndEnabled || !coordinator.isAvailableForRequests) return emptyList()
        if (!allowYm && !youtubeAvailable && !coordinator.isFallbackAudioEnabled) return emptyList()

        val cfg = getMyWaveConfig().sanitized()
        val isNarrowedConfig = !cfg.includeLikedTracks ||
            cfg.includeLikedArtists ||
            cfg.selectedPlaylistKeys.isNotEmpty() ||
            cfg.selectedDiskSourceIds.isNotEmpty() ||
            cfg.selectedGenreFamilies.isNotEmpty() ||
            cfg.selectedRawGenres.isNotEmpty() ||
            cfg.artistFilterMode == MyWaveArtistFilterMode.INCLUDE_ONLY

        val rawLikes = likedTracksStore.allEntriesSortedNewestFirst()
        val effectiveLikes = if (isNarrowedConfig && referenceTracks.isNotEmpty()) {
            referenceTracks.mapIndexed { idx, track ->
                LikedTrackEntry(
                    key = "mywave_ref:$idx:${track.id}",
                    artist = track.artists.joinToString(", ") { it.name },
                    title = track.title,
                    genre = track.albums.firstOrNull()?.genre,
                    durationMs = track.durationMs,
                    likedAt = now - idx * 1_000L,
                )
            }
        } else {
            rawLikes
        }
        val effectiveCollection = if (isNarrowedConfig) {
            UserCollectionTasteBundle.EMPTY
        } else {
            getCollectionSignals(rawLikes.size, emptyList())
        }
        val statsView = trackPlayStatsStore?.snapshot() ?: TrackPlayStatsView.EMPTY
        val profile = OurWaveRanker.buildTasteProfile(
            likes = effectiveLikes,
            implicitArtistScores = emptyMap(),
            nowMs = now,
            collectionSignals = effectiveCollection,
        )
        val anchoredMood = if (referenceTracks.isNotEmpty()) {
            sessionMood.copy(
                positiveAnchors = (referenceTracks.take(4) + sessionMood.positiveAnchors)
                    .distinctBy { it.id }
                    .take(6),
                phase = WaveMoodPhase.LOCKED,
            )
        } else {
            sessionMood
        }
        val remoteResult = remoteBatchBuilder.tryGenerateRemoteServerBatch(
            coordinator = coordinator,
            mode = OurWaveMode.PERSONAL,
            anchorTrack = referenceTracks.firstOrNull(),
            likes = effectiveLikes,
            profile = profile,
            statsView = statsView,
            excludedNormalized = excludedIds,
            excludedTasteKeys = excludedTasteKeys,
            recentPastTracks = recentPastTracks,
            sessionMood = anchoredMood,
            batchSize = limit.coerceIn(6, 18),
            now = now,
            vectorMap = getArtistVectorMap(),
            onlineSimilarityGraph = artistSimilarityStore?.snapshotGraph() ?: ArtistSimilarityGraph.EMPTY,
            allowYm = allowYm,
            youtubeAvailable = youtubeAvailable,
            isBackgroundPrefetch = false,
            sbAssignment = null,
            abTestEnabled = null,
            collectionSignals = effectiveCollection,
        )
        return remoteResult?.tracks.orEmpty()
    }

    private data class VectorPoolAttempt(
        val used: Boolean,
        val preCollectedResult: RadioCollectionResult?,
        val anchorOriginKeys: Set<String> = emptySet(),
        val exploredClusterKeys: Set<String> = emptySet(),
        val selectedArtistNames: List<String> = emptyList(),
        val clustersSnapshot: TasteClusterSnapshot? = null,
        val aggTaste: AggregatedTasteModel? = null,
        val repulsionRing: SessionRepulsionRing? = null,
        val localCatalog: LocalTrackCatalog? = null,
    )

    fun clearYouTubeFailureCaches() {
        radioCollector.clearYouTubeFailureCaches()
        vectorCatalogCollector.clearFailureCaches()
    }

    internal suspend fun enrichRemoteServerTracks(
        rawTracks: List<FullTrackInfo>,
        allowYandex: Boolean,
        allowYouTube: Boolean,
    ): List<FullTrackInfo> = remoteBatchBuilder.enrichRemoteServerTracks(
        rawTracks = rawTracks,
        allowYandex = allowYandex,
        allowYouTube = allowYouTube,
    )

    suspend fun generateBatch(
        seeds: List<String>,
        anchorTrack: FullTrackInfo? = null,
        excludedIds: Set<String> = emptySet(),
        recentPastTracks: List<FullTrackInfo> = emptyList(),
        sessionMood: OurWaveSessionSnapshot = OurWaveSessionSnapshot.EMPTY,
        batchSize: Int = ADAPTIVE_BATCH_SIZE,
    ): List<FullTrackInfo> = generateBatchWithMeta(
        seeds = seeds,
        anchorTrack = anchorTrack,
        excludedIds = excludedIds,
        recentPastTracks = recentPastTracks,
        sessionMood = sessionMood,
        batchSize = batchSize,
    ).tracks

    suspend fun generateBatchWithMeta(
        seeds: List<String>,
        anchorTrack: FullTrackInfo? = null,
        excludedIds: Set<String> = emptySet(),
        recentPastTracks: List<FullTrackInfo> = emptyList(),
        sessionMood: OurWaveSessionSnapshot = OurWaveSessionSnapshot.EMPTY,
        allowCalibrationAnchor: Boolean = false,
        batchSize: Int = ADAPTIVE_BATCH_SIZE,
        isBackgroundPrefetch: Boolean = false,
    ): OurWaveBatchResult = withContext(Dispatchers.Default) {
        generateBatchWithMetaInternal(
            seeds = seeds,
            anchorTrack = anchorTrack,
            excludedIds = excludedIds,
            recentPastTracks = recentPastTracks,
            sessionMood = sessionMood,
            allowCalibrationAnchor = allowCalibrationAnchor,
            batchSize = batchSize,
            isBackgroundPrefetch = isBackgroundPrefetch,
        )
    }

    private suspend fun generateBatchWithMetaInternal(
        seeds: List<String>,
        anchorTrack: FullTrackInfo?,
        excludedIds: Set<String>,
        recentPastTracks: List<FullTrackInfo>,
        sessionMood: OurWaveSessionSnapshot,
        allowCalibrationAnchor: Boolean,
        batchSize: Int,
        isBackgroundPrefetch: Boolean,
    ): OurWaveBatchResult {
        likedTracksStore.awaitLoaded()
        recentPlaybackHistory.awaitLoaded()
        awaitHiddenStoreLoaded()
        awaitCollectionStoreLoaded()
        artistSimilarityStore?.awaitLoaded()
        trackPlayStatsStore?.awaitLoaded()

        val mode = OurWaveSeeds.modeForSeeds(seeds)
        val now = nowMs()
        val statsView = trackPlayStatsStore?.snapshot() ?: TrackPlayStatsView.EMPTY
        val fatiguedKeys = statsView.fatiguedKeys(now)
        val softLikedEntries = statsView.softLikedEntries(minCompletions = 2)
        val likes = likedTracksStore.allEntriesSortedNewestFirst()
        if (likes.isEmpty() && !isBackgroundPrefetch && mode != OurWaveMode.OFFLINE && !OurWaveSeeds.isLibraryMode(mode)) {
            awaitInitialCollectionSyncIfNeeded()
        }
        val baseCollectionSignals = getCollectionSignals(likes.size, emptyList())
        val explicitPositiveArtists = tasteModelStore?.snapshotAggregated()?.artistTaste
            ?.entries
            ?.asSequence()
            ?.filter { it.key.isNotBlank() && it.value.posW >= 0.45f && it.value.posW > it.value.negW * 1.5f }
            ?.associate { it.key to it.value.posW.coerceAtMost(3.0f) }
            .orEmpty()
        val implicitArtistScores = recentPlaybackHistory.artistImplicitScores(
            currentNowMs = now,
            fatiguedTrackKeys = fatiguedKeys,
        )
        val recentHighSkipArtists = recentPlaybackHistory.artistRecentSkipRatios(
            currentNowMs = now,
            fatiguedTrackKeys = fatiguedKeys,
        )
        var collectionSignals = baseCollectionSignals
        var profile = OurWaveRanker.buildTasteProfile(
            likes = likes,
            implicitArtistScores = implicitArtistScores,
            nowMs = now,
            softLikedEntries = softLikedEntries,
            recentHighSkipArtists = recentHighSkipArtists,
            explicitPositiveArtists = explicitPositiveArtists,
            collectionSignals = collectionSignals,
        )
        val excludedNormalized = excludedIds.mapTo(HashSet()) { normalizeCanonicalTrackId(it) }
        val excludedTasteKeys = HashSet<String>(recentPastTracks.size * 2)
        for (past in recentPastTracks) {
            excludedNormalized.add(normalizeCanonicalTrackId(past.id))
            excludedTasteKeys.addAll(OurWaveRanker.trackTasteKeys(past))
        }

        if (OurWaveSeeds.isLibraryMode(mode)) {
            val libraryBatchSize = resolveBatchSize(batchSize, mode, sessionMood.phase, WaveEngineSource.OUR_OFFLINE)
            return libraryBatchBuilder.generateLibraryWaveBatch(
                mode = mode,
                likes = likes,
                profile = profile,
                statsView = statsView,
                excludedNormalized = excludedNormalized,
                excludedTasteKeys = excludedTasteKeys,
                recentPastTracks = recentPastTracks,
                sessionMood = sessionMood,
                batchSize = libraryBatchSize,
                now = now,
            )
        }

        var downloadedLoaded = false
        var downloadedCache: List<FullTrackInfo> = emptyList()
        suspend fun loadDownloaded(): List<FullTrackInfo> {
            if (!downloadedLoaded) {
                downloadedLoaded = true
                downloadedCache = withContext(DispatcherIO) {
                    try {
                        getDownloadedTracks()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        AppLogger.w(TAG, "Не удалось просканировать офлайн-библиотеку: ${e.message}")
                        emptyList()
                    }
                }
            }
            return downloadedCache
        }

        if (mode == OurWaveMode.OFFLINE) {
            val offlineBatchSize = resolveBatchSize(batchSize, mode, sessionMood.phase, WaveEngineSource.OUR_OFFLINE)
            return libraryBatchBuilder.generateOfflineBatch(
                downloaded = loadDownloaded(),
                likes = likes,
                profile = profile,
                excludedNormalized = excludedNormalized,
                excludedTasteKeys = excludedTasteKeys,
                recentPastTracks = recentPastTracks,
                sessionMood = sessionMood,
                batchSize = offlineBatchSize,
                now = now,
            )
        }

        if (likes.size + collectionSignals.protectedArtistKeys.size < 10) {
            val downloadedFallback = loadDownloaded()
            if (downloadedFallback.isNotEmpty()) {
                collectionSignals = getCollectionSignals(likes.size, downloadedFallback)
                profile = OurWaveRanker.buildTasteProfile(
                    likes = likes,
                    implicitArtistScores = implicitArtistScores,
                    nowMs = now,
                    softLikedEntries = softLikedEntries,
                    recentHighSkipArtists = recentHighSkipArtists,
                    explicitPositiveArtists = explicitPositiveArtists,
                    collectionSignals = collectionSignals,
                )
            }
        }

        val (userLikesCyrillicRatio, _) = OurWaveRanker.computeScriptRatios(
            likes = likes,
            fallbackArtistNames = collectionSignals.artistSignals.map { it.displayName },
        )
        val isExploringRotation = sessionMood.phase == WaveMoodPhase.EXPLORING && mode != OurWaveMode.TRACK
        val onlineSimilarityGraph = artistSimilarityStore?.snapshotGraph() ?: ArtistSimilarityGraph.EMPTY

        val vectorMap = getArtistVectorMap()
        val youtubeAvailable = checkYouTubeAvailable()
        val allowYm = hasYandexAccessToken()
        val remoteCoordinator = remoteWaveCoordinator
        val remoteEligibleMode = mode == OurWaveMode.PERSONAL || mode == OurWaveMode.DISCOVER || mode == OurWaveMode.TRACK
        val remoteConfigured = remoteCoordinator != null &&
            remoteCoordinator.isConnectedAndEnabled &&
            remoteEligibleMode &&
            (allowYm || youtubeAvailable || remoteCoordinator.isFallbackAudioEnabled)
        val remoteAbTestEnabled = remoteCoordinator?.isAbTestEnabled ?: false
        val batchAbTestFlag: Boolean? = if (remoteConfigured) remoteAbTestEnabled else null
        val remoteAvailable = remoteConfigured && remoteCoordinator.isAvailableForRequests
        val forceYandexLocalOnly = !youtubeAvailable && allowYm && !remoteAvailable
        val expAssignment = if (forceYandexLocalOnly) {
            null
        } else {
            switchbackController?.currentAssignment(
                mode = mode,
                mapAvailable = vectorMap != null,
                remoteServerAvailable = remoteAvailable,
                remoteAbTestEnabled = remoteAbTestEnabled,
            )
        }
        val wantRemoteServer = remoteAvailable && (expAssignment == null || expAssignment.arm == WavePoolArm.REMOTE_SERVER)
        var remoteServerFailedFallback = false

        if (wantRemoteServer && remoteCoordinator != null) {
            val remoteBatchSize = resolveBatchSize(batchSize, mode, sessionMood.phase, WaveEngineSource.OUR_SERVER)
            val remoteResult = remoteBatchBuilder.tryGenerateRemoteServerBatch(
                coordinator = remoteCoordinator,
                mode = mode,
                anchorTrack = anchorTrack,
                likes = likes,
                profile = profile,
                statsView = statsView,
                excludedNormalized = excludedNormalized,
                excludedTasteKeys = excludedTasteKeys,
                recentPastTracks = recentPastTracks,
                sessionMood = sessionMood,
                batchSize = remoteBatchSize,
                now = now,
                vectorMap = vectorMap,
                onlineSimilarityGraph = onlineSimilarityGraph,
                allowYm = allowYm,
                youtubeAvailable = youtubeAvailable,
                isBackgroundPrefetch = isBackgroundPrefetch,
                sbAssignment = expAssignment,
                abTestEnabled = batchAbTestFlag,
                collectionSignals = collectionSignals,
            )
            if (remoteResult != null) return remoteResult
            remoteServerFailedFallback = true
        }
        val remoteUnavailableFallback = remoteServerFailedFallback || (remoteConfigured && !remoteAvailable)

        val downloaded = loadDownloaded()
        val seedTracks = OurWaveSeedPlanner.selectSeedTracks(
            mode = mode,
            anchorTrack = anchorTrack,
            likes = likes,
            historyTracks = recentPlaybackHistory.toUniqueTracksNewestFirst(onlyMeaningfulListens = true),
            downloaded = downloaded,
            softLikedEntries = softLikedEntries,
            profile = profile,
            recentPastTracks = recentPastTracks,
            sessionMood = sessionMood,
            similarityGraph = onlineSimilarityGraph,
            isTrackDisliked = isTrackDisliked,
            now = now,
            collectionSignals = collectionSignals,
        )

        val wantVectorCatalog = vectorMap != null &&
            (forceYandexLocalOnly || remoteUnavailableFallback || expAssignment?.arm == WavePoolArm.VECTOR_CATALOG)
        val vectorAttempt = if (wantVectorCatalog && vectorMap != null) {
            collectVectorCatalogPool(
                vectorMap = vectorMap,
                likes = likes,
                downloaded = downloaded,
                statsView = statsView,
                profile = profile,
                mode = mode,
                anchorTrack = anchorTrack,
                seedTracks = seedTracks,
                recentPastTracks = recentPastTracks,
                sessionMood = sessionMood,
                excludedNormalized = excludedNormalized,
                excludedTasteKeys = excludedTasteKeys,
                allowYm = allowYm,
                youtubeAvailable = youtubeAvailable,
                onlineSimilarityGraph = onlineSimilarityGraph,
                remoteCoordinator = remoteCoordinator,
                collectionSignals = collectionSignals,
                now = now,
            )
        } else {
            VectorPoolAttempt(used = false, preCollectedResult = null)
        }

        val fallbackInvalidatedArm = remoteUnavailableFallback || (wantVectorCatalog && !vectorAttempt.used)
        val effectiveExpName = if (fallbackInvalidatedArm) null else expAssignment?.experimentName
        val effectiveExpArm = if (fallbackInvalidatedArm) null else expAssignment?.arm?.id
        val effectiveExpBlockId = if (fallbackInvalidatedArm) null else expAssignment?.blockId

        val radioResult = vectorAttempt.preCollectedResult ?: collectYouTubeRadioPool(
            seedTracks = seedTracks,
            userLikesCyrillicRatio = userLikesCyrillicRatio,
            isExploringRotation = isExploringRotation,
            youtubeAvailable = youtubeAvailable,
            cooledArtists = sessionMood.cooledArtists,
        )
        if (radioResult.candidates.isEmpty()) {
            return buildEmptyOnlineResult(mode, radioResult.failureReason, seedTracks, sessionMood, now)
        }
        if (!vectorAttempt.used) {
            radioCollector.recordRadioSimilarityEdges(seedTracks, radioResult, likes)
        }

        val calibrationAnchors = if (allowCalibrationAnchor && !vectorAttempt.used) {
            OurWaveRanker.buildCalibrationAnchors(
                seedTracks = seedTracks,
                resolvedVideoIdsBySeedId = radioResult.resolvedVideoIdsBySeedId,
                mode = mode,
                sessionMood = sessionMood,
                excludedNormalizedIds = excludedNormalized,
                excludedTasteKeys = excludedTasteKeys,
                isDisliked = isTrackDisliked,
            )
        } else {
            emptyList()
        }

        val combinedPool = LinkedHashMap<String, FullTrackInfo>()
        val originByTrackId = HashMap<String, String>()
        val seenIds = HashSet<String>()
        for ((originSeed, anchor) in calibrationAnchors) {
            val normId = normalizeCanonicalTrackId(anchor.id)
            excludedNormalized.add(normId)
            excludedTasteKeys.addAll(OurWaveRanker.trackTasteKeys(anchor))
            originByTrackId[normId] = originSeed
        }
        fun addCandidate(track: FullTrackInfo, originSeed: String? = null) {
            val normId = normalizeCanonicalTrackId(track.id)
            if (!seenIds.add(normId)) return
            val tasteKey = OurWaveRanker.trackTasteKeys(track).firstOrNull() ?: normId
            if (!combinedPool.containsKey(tasteKey)) {
                combinedPool[tasteKey] = track
                if (!originSeed.isNullOrBlank()) {
                    originByTrackId[normId] = originSeed
                }
            }
        }
        for ((originSeed, candidate) in radioResult.candidates) {
            addCandidate(candidate, originSeed = originSeed)
        }

        val effectiveSource = if (vectorAttempt.used) WaveEngineSource.OUR_MICROAI else WaveEngineSource.OUR_YOUTUBE
        val effectiveBatchSize = resolveBatchSize(batchSize, mode, sessionMood.phase, effectiveSource)
        val hooksResult = familiarHooksBuilder.injectHooksAndFamiliar(
            mode = mode,
            usingVectorCatalogPool = vectorAttempt.used,
            calibrationAnchorCount = calibrationAnchors.size,
            radioCandidates = radioResult.candidates,
            likes = likes,
            softLikedEntries = softLikedEntries,
            downloaded = downloaded,
            profile = profile,
            statsView = statsView,
            fatiguedKeys = fatiguedKeys,
            sessionMood = sessionMood,
            onlineSimilarityGraph = onlineSimilarityGraph,
            vectorMap = vectorMap,
            vectorLocalCatalog = vectorAttempt.localCatalog,
            vectorClustersSnapshot = vectorAttempt.clustersSnapshot,
            excludedNormalized = excludedNormalized,
            excludedTasteKeys = excludedTasteKeys,
            allowYandex = allowYm,
            youtubeAvailable = youtubeAvailable,
            batchSize = effectiveBatchSize,
            now = now,
            combinedPool = combinedPool,
            addCandidate = { addCandidate(it) },
        )

        val anchorTracks = calibrationAnchors.map { it.second }
        val tailLimit = (effectiveBatchSize - anchorTracks.size).coerceAtLeast(0)
        val rawFiltered = candidateFilter.filter(
            candidates = combinedPool.values.toList(),
            excludedNormalizedIds = excludedNormalized,
            excludedTasteKeys = excludedTasteKeys,
            likedKeys = profile.likedKeys,
            filterLowQualityUploads = true,
            filterHolidayTracks = true,
            enforceOnlineSources = true,
            allowYandex = allowYm,
            allowYouTube = youtubeAvailable,
        )
        val filtered = if (mode == OurWaveMode.DISCOVER) {
            rawFiltered.filterNot { track ->
                OurWaveRanker.trackTasteKeys(track).any { it in profile.likedKeys }
            }.ifEmpty { rawFiltered }
        } else {
            rawFiltered
        }

        val recentArtists = recentPastTracks.mapNotNull { it.artists.firstOrNull()?.name } +
            anchorTracks.mapNotNull { it.artists.firstOrNull()?.name }
        val keepLeadHookInExplore = vectorAttempt.used &&
            mode == OurWaveMode.PERSONAL &&
            sessionMood.phase == WaveMoodPhase.EXPLORING
        val delayFamiliarAtFront = anchorTracks.isNotEmpty() || (!allowCalibrationAnchor && !keepLeadHookInExplore)
        val anchorOriginSeedKeys = resolveAnchorOriginSeedKeys(
            sessionMood = sessionMood,
            resolvedVideoIdsBySeedId = radioResult.resolvedVideoIdsBySeedId,
            vectorAnchorOriginKeys = vectorAttempt.anchorOriginKeys,
        )
        val tailResult = OurWaveBatchSupport.rankPool(
            candidates = filtered,
            profile = profile,
            mode = mode,
            limit = tailLimit,
            recentArtistNames = recentArtists,
            sessionMood = sessionMood,
            similarityGraph = onlineSimilarityGraph,
            originSeedsByTrackId = originByTrackId,
            anchorOriginSeedKeys = anchorOriginSeedKeys,
            startsAfterFamiliar = delayFamiliarAtFront,
            trackStats = statsView,
            nowMs = now,
            audioFeaturesByTaste = getAudioFeaturesByTaste(),
            vectorMap = vectorMap,
            useModelRanker = vectorAttempt.used,
            aggregatedTaste = vectorAttempt.aggTaste,
            clusters = vectorAttempt.clustersSnapshot,
            repulsionRing = vectorAttempt.repulsionRing,
            seedAnchorTracks = if (mode == OurWaveMode.TRACK) listOfNotNull(anchorTrack) else emptyList(),
            resolveTrackVector = remoteWaveCoordinator?.let { rc -> { id -> rc.trackVectorFor(id) } },
            experimentLabel = effectiveExpName ?: "local_v1",
            fallbackExperimentMode = if (effectiveExpName != null) {
                WaveRankerExperimentMode.VECTOR32D_ONLY
            } else {
                rankerExperimentMode()
            },
            hookSourcesByTrackId = hooksResult.hookSourcesByTrackId,
            shiftHookIds = hooksResult.shiftHookIds,
            diversityMode = getWaveDiversityMode(),
        )

        val finalTracks = anchorTracks + tailResult.tracks
        val rankedOrigins = buildMap {
            for (track in finalTracks) {
                val normId = normalizeCanonicalTrackId(track.id)
                originByTrackId[normId]?.let { put(normId, it) }
            }
        }
        val pickedTraceItems = anchorTracks.map { anchor ->
            WaveScoreTraceItem(
                id = anchor.id,
                artist = anchor.artists.joinToString(", ") { it.name },
                title = anchor.title,
                genre = anchor.albums.firstOrNull()?.genre,
                year = anchor.albums.firstOrNull()?.year,
                originSeed = originByTrackId[normalizeCanonicalTrackId(anchor.id)] ?: "calibration_anchor",
                isLiked = true,
                score = 99f,
            )
        } + tailResult.traceItems
        val (exploredClusterKeys, totalAvailableClusters) = resolveExploredClusters(
            isExploringRotation = isExploringRotation,
            vectorAttempt = vectorAttempt,
            radioResult = radioResult,
            seedTracks = seedTracks,
            likes = likes,
        )

        return OurWaveBatchSupport.finalizeAndRecordBatch(
            traceLogger = traceLogger,
            mode = mode,
            effectiveSource = effectiveSource,
            finalTracks = finalTracks,
            origins = rankedOrigins,
            anchorOriginKeys = anchorOriginSeedKeys,
            traceItems = pickedTraceItems,
            topPoolCandidates = tailResult.topPoolCandidates,
            poolSize = filtered.size,
            explorationEpsilon = tailResult.explorationEpsilon,
            experimentName = tailResult.experimentName,
            sessionMood = sessionMood,
            now = now,
            seedTracksForTrace = if (vectorAttempt.used && vectorAttempt.selectedArtistNames.isNotEmpty()) {
                vectorAttempt.selectedArtistNames
            } else {
                seedTracks.map(OurWaveBatchSupport::formatTraceTrack)
            },
            isFallback = remoteUnavailableFallback,
            fallbackReason = if (remoteUnavailableFallback) "remote_server_unavailable" else null,
            abTestEnabled = batchAbTestFlag,
            experimentGroup = effectiveExpName,
            experimentArm = effectiveExpArm,
            experimentBlockId = effectiveExpBlockId,
            exploredClusterKeys = exploredClusterKeys,
            totalAvailableClusters = totalAvailableClusters,
            includeShiftRatioInTrace = true,
        )
    }

    private suspend fun collectVectorCatalogPool(
        vectorMap: ArtistVectorMap,
        likes: List<LikedTrackEntry>,
        downloaded: List<FullTrackInfo>,
        statsView: TrackPlayStatsView,
        profile: OurWaveTasteProfile,
        mode: OurWaveMode,
        anchorTrack: FullTrackInfo?,
        seedTracks: List<FullTrackInfo>,
        recentPastTracks: List<FullTrackInfo>,
        sessionMood: OurWaveSessionSnapshot,
        excludedNormalized: Set<String>,
        excludedTasteKeys: Set<String>,
        allowYm: Boolean,
        youtubeAvailable: Boolean,
        onlineSimilarityGraph: ArtistSimilarityGraph,
        remoteCoordinator: RemoteWaveCoordinator?,
        collectionSignals: UserCollectionTasteBundle = UserCollectionTasteBundle.EMPTY,
        now: Long,
    ): VectorPoolAttempt {
        val hidden = getHiddenArtists()
        val aggTaste = tasteModelStore?.snapshotAggregated() ?: MicroAiCrdt.aggregate(emptyMap())
        val clusters = tasteModelStore?.clustersFor(
            map = vectorMap,
            likesVersion = getLikedTracksVersion(),
            getLikes = { likes },
            hiddenVersion = getHiddenArtistsVersion(),
            getHiddenArtists = { hidden },
            collectionVersion = getCollectionVersion(),
            getCollectionSignals = { collectionSignals },
        ) ?: MicroAiCrdt.rebuildClusters(
            map = vectorMap,
            aggregated = aggTaste,
            likes = likes,
            hiddenArtistNames = hidden,
            nowMs = now,
            collectionSignals = collectionSignals,
        )
        val repulsionRing = getSessionRepulsionRing() ?: SessionRepulsionRing()
        val recentNamesForSelect = recentPastTracks.mapNotNull { it.artists.firstOrNull()?.name }
        val localCatalog = LocalTrackCatalog(
            map = vectorMap,
            seedCatalog = getSeedCatalog(),
            downloadedTracks = downloaded,
            likes = likes,
            trackStats = statsView,
            deadTrackIds = deadTrackIdsStore,
            personalPack = remoteCoordinator?.currentPersonalPack(),
            recentRemoteTracks = remoteCoordinator?.recentTracksSnapshot().orEmpty(),
        )
        val vecResult = vectorCatalogCollector.collect(
            map = vectorMap,
            clusters = clusters,
            repulsionRing = repulsionRing,
            sessionMood = sessionMood,
            profile = profile,
            mode = mode,
            anchorTrack = anchorTrack,
            seedTracks = seedTracks,
            recentArtistNames = recentNamesForSelect,
            hiddenArtists = hidden,
            excludedNormalizedIds = excludedNormalized,
            excludedTasteKeys = excludedTasteKeys,
            isTrackDisliked = isTrackDisliked,
            shouldSkipTrack = shouldSkipTrack,
            isRecentRepeat = isRecentRepeat,
            hasYandexAccessToken = allowYm,
            isYouTubeAvailable = { youtubeAvailable },
            aiFilterMode = getAiFilterMode(),
            similarityGraph = onlineSimilarityGraph,
            localCatalog = localCatalog,
            deadTrackIds = deadTrackIdsStore,
            trackStats = statsView,
            tasteVector = aggTaste.tasteVector,
            tasteVectorEpoch = aggTaste.tasteVectorEpoch,
        )
        if (vecResult.candidates.size < MIN_VECTOR_CATALOG_CANDIDATES) {
            AppLogger.w(
                TAG,
                "Каталог рекомендаций вернул мало кандидатов (${vecResult.candidates.size}) — пробуем YouTube Radio",
            )
            return VectorPoolAttempt(used = false, preCollectedResult = null, localCatalog = localCatalog)
        }
        return VectorPoolAttempt(
            used = true,
            preCollectedResult = RadioCollectionResult(
                candidates = vecResult.candidates,
                resolvedVideoIdsBySeedId = emptyMap(),
                failureReason = vecResult.failureReason,
            ),
            anchorOriginKeys = vecResult.anchorOriginSeedKeys,
            exploredClusterKeys = vecResult.exploredClusterKeys.toCollection(LinkedHashSet()),
            selectedArtistNames = vecResult.selectedArtists.map { "vec: ${it.displayName}" },
            clustersSnapshot = clusters,
            aggTaste = aggTaste,
            repulsionRing = repulsionRing,
            localCatalog = localCatalog,
        )
    }

    private suspend fun collectYouTubeRadioPool(
        seedTracks: List<FullTrackInfo>,
        userLikesCyrillicRatio: Float,
        isExploringRotation: Boolean,
        youtubeAvailable: Boolean,
        cooledArtists: Set<String>,
    ): RadioCollectionResult {
        if (!youtubeAvailable) {
            AppLogger.w(TAG, "YouTube недоступен — пропускаем YouTube Radio")
            return RadioCollectionResult(
                candidates = emptyList(),
                resolvedVideoIdsBySeedId = emptyMap(),
                failureReason = "YouTube Music недоступен (проверьте сеть или прокси)",
            )
        }
        val ytRadioResult = radioCollector.collectYouTubeRadioCandidates(
            seedTracks = seedTracks,
            userLikesCyrillicRatio = userLikesCyrillicRatio,
            maxSeeds = if (isExploringRotation) OurWaveRadioCollector.EXPLORE_RADIO_SEEDS_PER_BATCH else OurWaveRadioCollector.MAX_RADIO_SEEDS_PER_BATCH,
            limitPerSeed = if (isExploringRotation) OurWaveRadioCollector.EXPLORE_CANDIDATES_PER_SEED else OurWaveRadioCollector.RADIO_FETCH_LIMIT,
            targetCandidates = if (isExploringRotation) {
                OurWaveRadioCollector.EXPLORE_TARGET_RADIO_CANDIDATES
            } else {
                OurWaveRadioCollector.TARGET_RADIO_CANDIDATES
            },
            maxPerArtistPerSeed = OurWaveRadioCollector.MAX_TRACKS_PER_ARTIST_PER_SEED,
        )
        if (ytRadioResult.candidates.isEmpty()) return ytRadioResult

        val ytOrigins = ytRadioResult.candidates.mapTo(HashSet()) { it.first }
        val ytUniqueArtistSet = ytRadioResult.candidates.mapNotNullTo(HashSet()) { (_, track) ->
            normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty()).takeIf { it.isNotEmpty() }
        }
        val needsDiversitySupplement = ytUniqueArtistSet.size < OurWaveRadioCollector.MIN_HEALTHY_YT_UNIQUE_ARTISTS ||
            (isExploringRotation && seedTracks.size >= 2 && ytOrigins.size < 2)
        if (!needsDiversitySupplement) return ytRadioResult

        val ytSupplement = radioCollector.supplementYouTubeDiversity(
            seedTracks = seedTracks,
            existingArtists = ytUniqueArtistSet,
            cooledArtists = cooledArtists,
        )
        if (ytSupplement.isEmpty()) return ytRadioResult
        AppLogger.i(
            TAG,
            "Дополнили YouTube-пул (${ytUniqueArtistSet.size} уник. артистов) похожими артистами YouTube (+${ytSupplement.size} кандидатов)",
        )
        return ytRadioResult.copy(candidates = ytRadioResult.candidates + ytSupplement)
    }

    private fun buildEmptyOnlineResult(
        mode: OurWaveMode,
        failureReason: String?,
        seedTracks: List<FullTrackInfo>,
        sessionMood: OurWaveSessionSnapshot,
        now: Long,
    ): OurWaveBatchResult {
        val reason = failureReason ?: "YouTube Music не вернул рекомендации"
        traceLogger?.recordBatch(
            WaveBatchTrace(
                ts = now,
                mode = mode.name,
                source = WaveEngineSource.OUR_YOUTUBE.name,
                isFallback = false,
                fallbackReason = reason,
                phase = sessionMood.phase.name,
                moodConfidence = round(sessionMood.moodConfidence * 100f) / 100f,
                seedTracks = seedTracks.map(OurWaveBatchSupport::formatTraceTrack),
                positiveAnchors = sessionMood.positiveAnchors.map(OurWaveBatchSupport::formatTraceTrack),
                cooledArtists = sessionMood.cooledArtists.toList(),
                lockedGenres = sessionMood.lockedGenres.toList(),
                cooledGenres = sessionMood.cooledGenres.toList(),
                poolSize = 0,
                picked = emptyList(),
            )
        )
        return OurWaveBatchResult(
            tracks = emptyList(),
            effectiveSource = WaveEngineSource.OUR_YOUTUBE,
            failureReason = reason,
        )
    }

    private fun resolveAnchorOriginSeedKeys(
        sessionMood: OurWaveSessionSnapshot,
        resolvedVideoIdsBySeedId: Map<String, String>,
        vectorAnchorOriginKeys: Set<String>,
    ): Set<String> {
        if (sessionMood.phase == WaveMoodPhase.EXPLORING) return emptySet()
        val activeAnchors = sessionMood.positiveAnchors.ifEmpty { sessionMood.softAttentionAnchors.take(2) }
        val keys = activeAnchors.flatMapTo(HashSet()) { anchor ->
            buildList {
                val vid = resolvedVideoIdsBySeedId[anchor.id] ?: extractYouTubeVideoId(anchor.id)
                vid?.let { add("yt:$it") }
                val normId = normalizeCanonicalTrackId(anchor.id)
                if (normId.isNotBlank()) add(normId)
            }
        }
        keys.addAll(vectorAnchorOriginKeys)
        return keys
    }

    private fun resolveExploredClusters(
        isExploringRotation: Boolean,
        vectorAttempt: VectorPoolAttempt,
        radioResult: RadioCollectionResult,
        seedTracks: List<FullTrackInfo>,
        likes: List<LikedTrackEntry>,
    ): Pair<Set<String>, Int> {
        if (!isExploringRotation) return emptySet<String>() to 0
        if (vectorAttempt.used) {
            return vectorAttempt.exploredClusterKeys to (vectorAttempt.clustersSnapshot?.clusters?.size ?: 0)
        }
        val activeOrigins = radioResult.candidates.mapTo(HashSet()) { it.first }
        val clusterByLikeKey = HashMap<String, String>(likes.size)
        val allClusters = HashSet<String>()
        for (entry in likes) {
            val ck = OurWaveRanker.clusterKeyFor(entry.genre, entry.year)
            if (ck.isNotEmpty()) {
                allClusters.add(ck)
                clusterByLikeKey[entry.key] = ck
            }
        }
        val explored = LinkedHashSet<String>().apply {
            for (seed in seedTracks) {
                val vid = radioResult.resolvedVideoIdsBySeedId[seed.id] ?: extractYouTubeVideoId(seed.id)
                val seedActive = vid != null && "yt:$vid" in activeOrigins
                if (!seedActive) continue
                val directCluster = OurWaveRanker.clusterKeyFor(
                    genre = seed.albums.firstOrNull()?.genre,
                    year = seed.albums.firstOrNull()?.year,
                )
                val resolvedCluster = directCluster.ifEmpty {
                    OurWaveRanker.trackTasteKeys(seed).firstNotNullOfOrNull { clusterByLikeKey[it] }.orEmpty()
                }
                if (resolvedCluster.isNotEmpty()) add(resolvedCluster)
            }
        }
        return explored to allClusters.size
    }

    companion object {
        private const val TAG = "OurWaveEngine"
        private const val MIN_VECTOR_CATALOG_CANDIDATES = 4
        const val ADAPTIVE_BATCH_SIZE = 0
        internal const val ADAPTIVE_LOCKED_BATCH_SIZE = 7
        internal const val ADAPTIVE_SHIFTING_BATCH_SIZE = 7
        internal const val ADAPTIVE_EXPLORING_BATCH_SIZE = 9

        internal fun resolveBatchSize(
            requestedBatchSize: Int,
            mode: OurWaveMode,
            phase: WaveMoodPhase,
            source: WaveEngineSource,
        ): Int {
            if (requestedBatchSize > 0) return requestedBatchSize
            return when (phase) {
                WaveMoodPhase.EXPLORING -> ADAPTIVE_EXPLORING_BATCH_SIZE
                WaveMoodPhase.SHIFTING -> ADAPTIVE_SHIFTING_BATCH_SIZE
                WaveMoodPhase.LOCKED -> ADAPTIVE_LOCKED_BATCH_SIZE
            }
        }

        internal fun sanitizeTrackForAllowedSources(
            track: FullTrackInfo,
            allowYandex: Boolean,
            allowYouTube: Boolean,
        ): FullTrackInfo? {
            fun isIdAllowed(id: String): Boolean {
                if (id.isBlank() || id.startsWith("liked:")) return false
                if (id.startsWith("local:")) return true
                if (id.startsWith("yt:")) return allowYouTube
                if (id.startsWith("sc:") || id.startsWith("dz:")) return false
                return allowYandex
            }
            if (!isIdAllowed(track.id)) return null
            val backup = track.realId
            if (!backup.isNullOrBlank() && !track.id.startsWith("local:") && !isIdAllowed(backup)) {
                return track.copy(realId = null)
            }
            return track
        }
    }
}
