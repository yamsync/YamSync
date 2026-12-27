package io.github.audiz.wave

import io.github.audiz.DispatcherIO
import io.github.audiz.addons.AiFilterMode
import io.github.audiz.dsp.TrackAudioFeatures
import io.github.audiz.api.MusicRepository
import io.github.audiz.currentTimeMillis
import io.github.audiz.generateRandomSessionToken
import io.github.audiz.localTimezoneOffsetMs
import io.github.audiz.synchronized
import io.github.audiz.external.extractYouTubeVideoId
import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.LikedTracksStore
import io.github.audiz.likes.PROVIDER_YOUTUBE
import io.github.audiz.likes.buildTrackTasteLookupKeys
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.likes.toPlaybackTrackInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.models.ThematicWavePreset
import io.github.audiz.player.PlaybackHistoryEntry
import io.github.audiz.player.RecentPlaybackHistory
import io.github.audiz.player.TrackPlayStatEntry
import io.github.audiz.player.TrackPlayStatsStore
import io.github.audiz.player.TrackPlayStatsView
import io.github.audiz.util.AppLogger
import io.github.audiz.wave.microai.ArtistCatalogGateway
import io.github.audiz.wave.microai.ArtistVectorMap
import io.github.audiz.wave.microai.DeadTrackIdsStore
import io.github.audiz.wave.microai.ExploreHookQuotaSelector
import io.github.audiz.wave.microai.LocalTimeContext
import io.github.audiz.wave.microai.LocalTrackCatalog
import io.github.audiz.wave.microai.MicroAiCrdt
import io.github.audiz.wave.microai.MicroAiRanker
import io.github.audiz.wave.microai.MicroAiRankingContext
import io.github.audiz.wave.microai.MicroAiWeightSpec
import io.github.audiz.wave.microai.OfflineWaveEngine32d
import io.github.audiz.wave.microai.RepositoryArtistCatalogGateway
import io.github.audiz.wave.microai.SeedCatalog
import io.github.audiz.wave.microai.SessionRepulsionRing
import io.github.audiz.wave.microai.TasteModelStore
import io.github.audiz.wave.microai.TeamDraftInterleaver
import io.github.audiz.wave.microai.Vector32dBreakdown
import io.github.audiz.wave.microai.WaveHookSource
import io.github.audiz.wave.microai.Vector32dScoringContext
import io.github.audiz.wave.microai.VectorCatalogPoolCollector
import io.github.audiz.wave.microai.WavePoolArm
import io.github.audiz.wave.microai.WaveRankerExperimentMode
import io.github.audiz.wave.microai.WaveSwitchbackController
import io.github.audiz.wave.remote.ExcludeBloomEncoder
import io.github.audiz.wave.remote.RecSysWaveClient
import io.github.audiz.wave.remote.RemoteAnchorTrack
import io.github.audiz.wave.remote.RemoteNextFilters
import io.github.audiz.wave.remote.RemoteNextRequest
import io.github.audiz.wave.remote.RemoteTasteArtist
import io.github.audiz.wave.remote.RemoteWaveCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.ln
import kotlin.random.Random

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
    private val nowMs: () -> Long = ::currentTimeMillis,
) {
    private val effectiveLibraryCollector: UserLibraryPoolCollector by lazy {
        userLibraryPoolCollector ?: UserLibraryPoolCollector(
            getDownloadedTracks = getDownloadedTracks,
            getLocalPlaylists = getLocalPlaylists,
            nowMs = nowMs,
        )
    }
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
    private val remoteBatchBuilder = OurWaveRemoteBatchBuilder(
        catalogGateway = catalogGateway,
        deadTrackIdsStore = deadTrackIdsStore,
        tasteModelStore = tasteModelStore,
        traceLogger = traceLogger,
        getSessionRepulsionRing = getSessionRepulsionRing,
        getLikedTracksVersion = getLikedTracksVersion,
        getHiddenArtistsVersion = getHiddenArtistsVersion,
        getHiddenArtists = getHiddenArtists,
        getAiFilterMode = getAiFilterMode,
        getAllowedAiArtistIds = getAllowedAiArtistIds,
        getAudioFeaturesByTaste = getAudioFeaturesByTaste,
        getLoopProtectionExcludedEntries = getLoopProtectionExcludedEntries,
        nextBatchId = ::newBatchId,
        formatTraceTrack = ::formatTraceTrack,
        filterBatchCandidates = { candidates, exIds, exKeys, lk, lowQ, hol, enf, ym, yt ->
            filterCandidates(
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
    private val hookHistoryLock = Any()
    private val recentShownHookIds = LinkedHashSet<String>()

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
        batchSize: Int = 18,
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
        batchSize: Int = 18,
        isBackgroundPrefetch: Boolean = false,
    ): OurWaveBatchResult {
        likedTracksStore.awaitLoaded()
        recentPlaybackHistory.awaitLoaded()
        awaitHiddenStoreLoaded()
        artistSimilarityStore?.awaitLoaded()
        trackPlayStatsStore?.awaitLoaded()

        val mode = OurWaveSeeds.modeForSeeds(seeds)
        val now = nowMs()
        val statsView = trackPlayStatsStore?.snapshot() ?: TrackPlayStatsView.EMPTY
        val fatiguedKeys = statsView.fatiguedKeys(now)
        val softLikedEntries = statsView.softLikedEntries(minCompletions = 2)
        val likes = likedTracksStore.allEntriesSortedNewestFirst()
        val implicitScores = recentPlaybackHistory.artistImplicitScores(
            currentNowMs = now,
            fatiguedTrackKeys = fatiguedKeys,
        )
        val recentHighSkipArtists = recentPlaybackHistory.artistRecentSkipRatios(
            currentNowMs = now,
            fatiguedTrackKeys = fatiguedKeys,
        )
        val profile = OurWaveRanker.buildTasteProfile(
            likes = likes,
            implicitArtistScores = implicitScores,
            nowMs = now,
            softLikedEntries = softLikedEntries,
            recentHighSkipArtists = recentHighSkipArtists,
        )
        val excludedNormalized = excludedIds.mapTo(HashSet()) { normalizeCanonicalTrackId(it) }
        val excludedTasteKeys = HashSet<String>(recentPastTracks.size * 2)
        for (past in recentPastTracks) {
            excludedNormalized.add(normalizeCanonicalTrackId(past.id))
            excludedTasteKeys.addAll(OurWaveRanker.trackTasteKeys(past))
        }

        if (OurWaveSeeds.isLibraryMode(mode)) {
            return generateLibraryWaveBatch(
                mode = mode,
                likes = likes,
                profile = profile,
                statsView = statsView,
                excludedNormalized = excludedNormalized,
                excludedTasteKeys = excludedTasteKeys,
                recentPastTracks = recentPastTracks,
                sessionMood = sessionMood,
                batchSize = batchSize,
                now = now,
            )
        }

        val downloaded = withContext(DispatcherIO) {
            try {
                getDownloadedTracks()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "Не удалось просканировать офлайн-библиотеку: ${e.message}")
                emptyList()
            }
        }

        if (mode == OurWaveMode.OFFLINE) {
            return generateOfflineBatch(
                downloaded = downloaded,
                likes = likes,
                profile = profile,
                excludedNormalized = excludedNormalized,
                excludedTasteKeys = excludedTasteKeys,
                recentPastTracks = recentPastTracks,
                sessionMood = sessionMood,
                batchSize = batchSize,
                now = now,
            )
        }

        val (userLikesCyrillicRatio, _) = OurWaveRanker.computeScriptRatios(likes)
        val isExploringRotation = sessionMood.phase == WaveMoodPhase.EXPLORING &&
            mode != OurWaveMode.TRACK

        val seedTracks = when {
            mode == OurWaveMode.TRACK -> listOfNotNull(anchorTrack)
            else -> {
                val historyTracks = recentPlaybackHistory.toUniqueTracksNewestFirst(onlyMeaningfulListens = true)
                val avoidArtists = recentPastTracks
                    .takeLast(12)
                    .mapNotNull { it.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart) }
                    .filterTo(HashSet()) { it.isNotEmpty() }
                    .apply { addAll(sessionMood.cooledArtists) }

                val softLikeSeeds = softLikedEntries
                    .filter { it.completedCount >= 3 && it.key !in profile.likedKeys && it.trackId.isNotBlank() && !it.trackId.startsWith("liked:") }
                    .map { it.toFullTrackInfo() }
                    .filterNot { isTrackDisliked(it) }
                val similarityGraph = artistSimilarityStore?.snapshotGraph() ?: ArtistSimilarityGraph.EMPTY

                val lockedAnchors = if (sessionMood.phase != WaveMoodPhase.EXPLORING) {
                    sessionMood.positiveAnchors.ifEmpty { sessionMood.softAttentionAnchors.take(2) }
                } else {
                    emptyList()
                }
                val moodSeeds = if (lockedAnchors.isNotEmpty()) {
                    val anchors = lockedAnchors.take(3)
                    val anchorIds = anchors.mapTo(HashSet()) { normalizeCanonicalTrackId(it.id) }
                    val primaryAnchorArtists = anchors
                        .mapNotNull { it.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart) }
                        .filterTo(HashSet()) { it.isNotEmpty() }
                    val primaryAnchorGenres = HashSet<String>(sessionMood.lockedGenres).apply {
                        for (anchor in anchors) {
                            anchor.albums.firstOrNull()?.genre?.let(::normalizeTrackTastePart)?.takeIf { it.isNotEmpty() }?.let(::add)
                        }
                        for (entry in likes) {
                            val primary = normalizeTrackTastePart(entry.artist.substringBefore(","))
                            if (primary in primaryAnchorArtists) {
                                entry.genre?.let(::normalizeTrackTastePart)?.takeIf { it.isNotEmpty() }?.let(::add)
                            }
                        }
                    }
                    val primaryAnchorYears = HashSet<Int>(sessionMood.lockedYears).apply {
                        for (anchor in anchors) {
                            anchor.albums.firstOrNull()?.year?.takeIf { it > 1900 }?.let(::add)
                        }
                        for (entry in likes) {
                            val primary = normalizeTrackTastePart(entry.artist.substringBefore(","))
                            if (primary in primaryAnchorArtists) {
                                entry.year?.takeIf { it > 1900 }?.let(::add)
                            }
                        }
                    }
                    val softExtra = if (anchors.size < 2) {
                        sessionMood.softAttentionAnchors
                            .filter { cand ->
                                normalizeCanonicalTrackId(cand.id) !in anchorIds &&
                                    OurWaveRanker.isCompatibleLockedSoftAnchor(
                                        candidate = cand,
                                        anchorArtists = primaryAnchorArtists,
                                        anchorGenres = primaryAnchorGenres,
                                        anchorYears = primaryAnchorYears,
                                        cooledArtists = sessionMood.cooledArtists,
                                        cooledGenres = sessionMood.cooledGenres,
                                        similarityGraph = similarityGraph,
                                    )
                            }
                            .take(1)
                    } else {
                        emptyList()
                    }
                    val combinedAnchors = anchors + softExtra
                    val combinedAnchorIds = combinedAnchors.mapTo(HashSet()) { normalizeCanonicalTrackId(it.id) }
                    val anchorArtists = combinedAnchors
                        .mapNotNull { it.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart) }
                        .filterTo(HashSet()) { it.isNotEmpty() }
                    // У YouTube-якорей часто нет тега жанра и года — восстанавливаем их по лайкам того же артиста.
                    val inferredAnchorGenres = HashSet<String>(primaryAnchorGenres).apply {
                        for (anchor in softExtra) {
                            anchor.albums.firstOrNull()?.genre?.let(::normalizeTrackTastePart)?.takeIf { it.isNotEmpty() }?.let(::add)
                        }
                        for (entry in likes) {
                            val primary = normalizeTrackTastePart(entry.artist.substringBefore(","))
                            if (primary in anchorArtists && primary !in primaryAnchorArtists) {
                                entry.genre?.let(::normalizeTrackTastePart)?.takeIf { it.isNotEmpty() }?.let(::add)
                            }
                        }
                    }
                    val inferredAnchorYears = HashSet<Int>(primaryAnchorYears).apply {
                        for (anchor in softExtra) {
                            anchor.albums.firstOrNull()?.year?.takeIf { it > 1900 }?.let(::add)
                        }
                        for (entry in likes) {
                            val primary = normalizeTrackTastePart(entry.artist.substringBefore(","))
                            if (primary in anchorArtists && primary !in primaryAnchorArtists) {
                                entry.year?.takeIf { it > 1900 }?.let(::add)
                            }
                        }
                    }
                    val extraCount = (OurWaveRadioCollector.MAX_RADIO_SEEDS_PER_BATCH - combinedAnchors.size).coerceIn(0, 2)
                    val extra = if (extraCount > 0) {
                        val extraAvoidArtists = avoidArtists + anchorArtists
                        val vibeCompatibleLikes = likes.filter { entry ->
                            OurWaveRanker.isCompatibleLockedExtraSeed(
                                entry = entry,
                                anchorArtists = anchorArtists,
                                anchorGenres = inferredAnchorGenres,
                                anchorYears = inferredAnchorYears,
                                avoidArtists = extraAvoidArtists,
                                cooledGenres = sessionMood.cooledGenres,
                                similarityGraph = similarityGraph,
                            )
                        }
                        if (vibeCompatibleLikes.isNotEmpty()) {
                            OurWaveRanker.selectDiverseSeeds(
                                likes = vibeCompatibleLikes,
                                historyFallback = emptyList(),
                                maxSeeds = extraCount,
                                nowMs = now,
                                avoidArtists = extraAvoidArtists,
                                cooledArtists = sessionMood.cooledArtists,
                                preferredGenres = inferredAnchorGenres,
                                avoidGenres = sessionMood.cooledGenres,
                                avoidSeedIds = sessionMood.rejectedSeedIds + combinedAnchorIds,
                                highSkipArtists = profile.highSkipArtists,
                                similarityGraph = similarityGraph,
                                softLikeSeeds = emptyList(),
                                allowSoftLikeSeed = false,
                                allowDuplicateArtists = false,
                            ).filter { normalizeCanonicalTrackId(it.id) !in combinedAnchorIds }
                        } else {
                            emptyList()
                        }
                    } else {
                        emptyList()
                    }
                    combinedAnchors + extra
                } else {
                    val softProbe = sessionMood.softAttentionAnchors.take(1)
                    val softIds = softProbe.mapTo(HashSet()) { normalizeCanonicalTrackId(it.id) }
                    // Как только пользователь начал скипать в EXPLORING, не занимаем первый слот «мягкими лайками».
                    val allowSoftLike = sessionMood.cooledArtists.isEmpty() && sessionMood.rejectedSeedIds.isEmpty()
                    val exploreSeeds = OurWaveRanker.selectDiverseSeeds(
                        likes = likes,
                        historyFallback = historyTracks,
                        maxSeeds = (OurWaveRadioCollector.EXPLORE_RADIO_SEEDS_PER_BATCH - softProbe.size).coerceAtLeast(1),
                        nowMs = now,
                        avoidArtists = avoidArtists,
                        cooledArtists = sessionMood.cooledArtists,
                        preferredGenres = sessionMood.lockedGenres,
                        avoidGenres = sessionMood.cooledGenres,
                        avoidSeedIds = sessionMood.rejectedSeedIds + softIds,
                        avoidClusters = sessionMood.triedExploreClusters,
                        artistWeights = profile.artistWeights,
                        highSkipArtists = profile.highSkipArtists,
                        similarityGraph = similarityGraph,
                        preferDistinctGenres = true,
                        softLikeSeeds = softLikeSeeds,
                        allowSoftLikeSeed = allowSoftLike,
                    ).filter { normalizeCanonicalTrackId(it.id) !in softIds }
                    softProbe + exploreSeeds
                }

                moodSeeds.ifEmpty {
                    downloaded.shuffled().take(2)
                }
            }
        }

        val onlineSimilarityGraph = artistSimilarityStore?.snapshotGraph() ?: ArtistSimilarityGraph.EMPTY
        val vectorMap = getArtistVectorMap()
        val youtubeAvailable = checkYouTubeAvailable()
        val allowYmNow = hasYandexAccessToken()
        val remoteCoordinator = remoteWaveCoordinator
        val remoteEligibleMode = mode == OurWaveMode.PERSONAL || mode == OurWaveMode.DISCOVER || mode == OurWaveMode.TRACK
        val remoteConfigured = remoteCoordinator != null &&
            remoteCoordinator.isConnectedAndEnabled &&
            remoteEligibleMode &&
            (allowYmNow || youtubeAvailable)
        val remoteAbTestEnabled = remoteCoordinator?.isAbTestEnabled ?: true
        val batchAbTestFlag: Boolean? = if (remoteConfigured) remoteAbTestEnabled else null
        val remoteAvailable = remoteConfigured && remoteCoordinator.isAvailableForRequests
        val forceYandexLocalOnly = !youtubeAvailable && allowYmNow && !remoteAvailable
        val sbAssignment = if (forceYandexLocalOnly) {
            null
        } else {
            switchbackController?.currentAssignment(
                mode = mode,
                mapAvailable = vectorMap != null,
                remoteServerAvailable = remoteAvailable,
                remoteAbTestEnabled = remoteAbTestEnabled,
            )
        }
        val wantRemoteServer = remoteAvailable && (sbAssignment == null || sbAssignment.arm == WavePoolArm.REMOTE_SERVER)
        var remoteServerFailedFallback = false

        if (wantRemoteServer && remoteCoordinator != null) {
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
                batchSize = batchSize,
                now = now,
                vectorMap = vectorMap,
                onlineSimilarityGraph = onlineSimilarityGraph,
                allowYm = allowYmNow,
                youtubeAvailable = youtubeAvailable,
                isBackgroundPrefetch = isBackgroundPrefetch,
                sbAssignment = sbAssignment,
                abTestEnabled = batchAbTestFlag,
            )
            if (remoteResult != null) {
                return remoteResult
            }
            remoteServerFailedFallback = true
        }
        val remoteUnavailableFallback = remoteServerFailedFallback || (remoteConfigured && !remoteAvailable)

        val wantVectorCatalog = vectorMap != null &&
            (forceYandexLocalOnly || remoteUnavailableFallback || sbAssignment?.arm == WavePoolArm.VECTOR_CATALOG)

        var usingVectorCatalogPool = false
        var vectorAnchorOriginKeys: Set<String> = emptySet()
        var vectorExploredClusterKeys: Set<String> = emptySet()
        var vectorSelectedArtistNames: List<String> = emptyList()
        var vectorClustersSnapshot: io.github.audiz.wave.microai.TasteClusterSnapshot? = null
        var vectorAggTaste: io.github.audiz.wave.microai.AggregatedTasteModel? = null
        var vectorRepulsionRing: SessionRepulsionRing? = null
        var vectorLocalCatalog: LocalTrackCatalog? = null

        var preCollectedResult: RadioCollectionResult? = null

        if (wantVectorCatalog && vectorMap != null) {
            val hidden = getHiddenArtists()
            val aggTaste = tasteModelStore?.snapshotAggregated() ?: MicroAiCrdt.aggregate(emptyMap())
            val clusters = tasteModelStore?.clustersFor(
                map = vectorMap,
                likesVersion = getLikedTracksVersion(),
                getLikes = { likes },
                hiddenVersion = getHiddenArtistsVersion(),
                getHiddenArtists = { hidden },
            ) ?: MicroAiCrdt.rebuildClusters(vectorMap, aggTaste, likes, hidden, now)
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
            vectorLocalCatalog = localCatalog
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
                hasYandexAccessToken = hasYandexAccessToken(),
                isYouTubeAvailable = { youtubeAvailable },
                aiFilterMode = getAiFilterMode(),
                similarityGraph = onlineSimilarityGraph,
                localCatalog = localCatalog,
                deadTrackIds = deadTrackIdsStore,
                trackStats = statsView,
                tasteVector = aggTaste.tasteVector,
                tasteVectorEpoch = aggTaste.tasteVectorEpoch,
            )
            if (vecResult.candidates.size >= MIN_VECTOR_CATALOG_CANDIDATES) {
                usingVectorCatalogPool = true
                vectorAnchorOriginKeys = vecResult.anchorOriginSeedKeys
                vectorExploredClusterKeys = vecResult.exploredClusterKeys.toCollection(LinkedHashSet())
                vectorSelectedArtistNames = vecResult.selectedArtists.map { "vec: ${it.displayName}" }
                vectorClustersSnapshot = clusters
                vectorAggTaste = aggTaste
                vectorRepulsionRing = repulsionRing
                preCollectedResult = RadioCollectionResult(
                    candidates = vecResult.candidates,
                    resolvedVideoIdsBySeedId = emptyMap(),
                    failureReason = vecResult.failureReason,
                )
            } else {
                AppLogger.w(
                    TAG,
                    "Каталог рекомендаций вернул мало кандидатов (${vecResult.candidates.size}) — пробуем YouTube Radio",
                )
            }
        }

        val effectiveSwitchbackExp = if (remoteUnavailableFallback || (wantVectorCatalog && !usingVectorCatalogPool)) null else sbAssignment?.experimentName
        val effectiveSwitchbackArm = if (remoteUnavailableFallback || (wantVectorCatalog && !usingVectorCatalogPool)) null else sbAssignment?.arm?.id
        val effectiveSwitchbackBlockId = if (remoteUnavailableFallback || (wantVectorCatalog && !usingVectorCatalogPool)) null else sbAssignment?.blockId

        val radioResult: RadioCollectionResult = if (preCollectedResult != null) {
            preCollectedResult
        } else {
            val ytRadioResult = if (youtubeAvailable) {
                radioCollector.collectYouTubeRadioCandidates(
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
            } else {
                AppLogger.w(TAG, "YouTube недоступен — пропускаем YouTube Radio")
                RadioCollectionResult(
                    candidates = emptyList(),
                    resolvedVideoIdsBySeedId = emptyMap(),
                    failureReason = "YouTube Music недоступен (проверьте сеть или прокси)",
                )
            }
            if (ytRadioResult.candidates.isNotEmpty()) {
                val ytOrigins = ytRadioResult.candidates.mapTo(HashSet()) { it.first }
                val ytUniqueArtistSet = ytRadioResult.candidates.mapNotNullTo(HashSet()) { (_, track) ->
                    normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty()).takeIf { it.isNotEmpty() }
                }
                val ytUniqueArtists = ytUniqueArtistSet.size
                val needsDiversitySupplement = ytUniqueArtists < OurWaveRadioCollector.MIN_HEALTHY_YT_UNIQUE_ARTISTS ||
                    (isExploringRotation && seedTracks.size >= 2 && ytOrigins.size < 2)
                if (needsDiversitySupplement) {
                    val ytSupplement = radioCollector.supplementYouTubeDiversity(
                        seedTracks = seedTracks,
                        existingArtists = ytUniqueArtistSet,
                        cooledArtists = sessionMood.cooledArtists,
                    )
                    if (ytSupplement.isNotEmpty()) {
                        AppLogger.i(
                            TAG,
                            "Дополнили YouTube-пул ($ytUniqueArtists уник. артистов) похожими артистами YouTube (+${ytSupplement.size} кандидатов)",
                        )
                        ytRadioResult.copy(candidates = ytRadioResult.candidates + ytSupplement)
                    } else {
                        ytRadioResult
                    }
                } else {
                    ytRadioResult
                }
            } else {
                ytRadioResult
            }
        }
        if (radioResult.candidates.isEmpty()) {
            val reason = radioResult.failureReason ?: "YouTube Music не вернул рекомендации"
            traceLogger?.recordBatch(
                WaveBatchTrace(
                    ts = now,
                    mode = mode.name,
                    source = WaveEngineSource.OUR_YOUTUBE.name,
                    isFallback = false,
                    fallbackReason = reason,
                    phase = sessionMood.phase.name,
                    moodConfidence = kotlin.math.round(sessionMood.moodConfidence * 100f) / 100f,
                    seedTracks = seedTracks.map { formatTraceTrack(it) },
                    positiveAnchors = sessionMood.positiveAnchors.map { formatTraceTrack(it) },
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
        if (!usingVectorCatalogPool) {
            radioCollector.recordRadioSimilarityEdges(seedTracks, radioResult, likes)
        }
        val calibrationAnchors = if (allowCalibrationAnchor && !usingVectorCatalogPool) {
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

        val allowYm = hasYandexAccessToken()

        fun sanitizeForOnlineSources(rawTrack: FullTrackInfo): FullTrackInfo? =
            sanitizeTrackForAllowedSources(
                track = rawTrack,
                allowYandex = allowYm,
                allowYouTube = youtubeAvailable,
            )

        val hookSourcesByTrackId = HashMap<String, String>()
        val shiftHookIds = LinkedHashSet<String>()
        if (mode == OurWaveMode.PERSONAL && radioResult.candidates.isNotEmpty()) {
            val isVectorExploring = usingVectorCatalogPool && sessionMood.phase == WaveMoodPhase.EXPLORING
            val isVectorShifting = usingVectorCatalogPool &&
                sessionMood.phase == WaveMoodPhase.SHIFTING &&
                sessionMood.shiftRatio > 0f
            val familiarLimit = when {
                isVectorExploring -> 5
                calibrationAnchors.isNotEmpty() -> 2
                else -> 3
            }
            val radioArtists = radioResult.candidates
                .mapNotNull { (_, track) -> track.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart) }
                .filterTo(HashSet()) { it.isNotEmpty() }
            val eligibleLikes = likes.filter { entry ->
                val primaryArtist = normalizeTrackTastePart(entry.artist.substringBefore(","))
                if (primaryArtist in sessionMood.cooledArtists || entry.key in fatiguedKeys) return@filter false
                if ((isVectorExploring || isVectorShifting) && vectorMap != null && sessionMood.cooledFamilies.isNotEmpty()) {
                    val slot = vectorMap.findSlotByName(primaryArtist)
                    val fam = if (slot >= 0) vectorMap.familyId(slot) else 0
                    if (fam > 0 && fam in sessionMood.cooledFamilies) return@filter false
                }
                true
            }
            if ((isVectorExploring || isVectorShifting) && vectorMap != null) {
                val anchorArtistSet = sessionMood.positiveAnchors
                    .mapNotNull { it.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart) }
                    .filterTo(HashSet()) { it.isNotEmpty() }
                val chronicallySkippedArtists = HashSet<String>().apply {
                    addAll(profile.highSkipArtists)
                    val aggregatedTaste = tasteModelStore?.snapshotAggregated()?.artistTaste.orEmpty()
                    for ((artistKey, stat) in aggregatedTaste) {
                        if (stat.negW >= 2.0f && stat.negW > stat.posW * 2.0f) {
                            val norm = normalizeTrackTastePart(artistKey)
                            if (norm.isNotEmpty()) add(norm)
                        }
                    }
                    removeAll(anchorArtistSet)
                }
                val hookCooledArtists = HashSet<String>(sessionMood.cooledArtists.size + anchorArtistSet.size + chronicallySkippedArtists.size).apply {
                    addAll(sessionMood.cooledArtists)
                    addAll(chronicallySkippedArtists)
                    if (isVectorShifting) addAll(anchorArtistSet)
                }
                val hookCooledFamilies = HashSet<Int>(sessionMood.cooledFamilies)
                if (isVectorShifting) {
                    for (ancArt in anchorArtistSet) {
                        val sl = vectorMap.findSlotByName(ancArt)
                        if (sl >= 0) {
                            val fam = vectorMap.familyId(sl)
                            if (fam > 0) hookCooledFamilies.add(fam)
                        }
                    }
                }
                val likesTier = statsView.rediscoveryTracks(now, limit = 24).mapNotNull(::sanitizeForOnlineSources) +
                    eligibleLikes.mapNotNull { entry ->
                        sanitizeForOnlineSources(
                            entry.toPlaybackTrackInfo(
                                allowYandex = allowYm,
                                allowYouTube = youtubeAvailable,
                                allowSoundCloud = false,
                                preferYandex = allowYm,
                            )
                        )
                    }
                val softLikesTier = softLikedEntries
                    .filter { it.key !in profile.likedKeys && it.trackId.isNotBlank() && !it.trackId.startsWith("liked:") }
                    .mapNotNull { sanitizeForOnlineSources(it.toFullTrackInfo()) }
                    .filter { track -> OurWaveRanker.trackTasteKeys(track).none { it in profile.likedKeys } }
                val playlistsSnapshot = withContext(DispatcherIO) {
                    try {
                        getLocalPlaylists()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        emptyList()
                    }
                }
                val downloadedByPath = HashMap<String, FullTrackInfo>(downloaded.size * 2)
                for (t in downloaded) {
                    val normPath = t.id.removePrefix("local:").replace('\\', '/').trim().lowercase()
                    if (normPath.isNotEmpty()) downloadedByPath[normPath] = t
                }
                val playlistTier = ArrayList<FullTrackInfo>()
                for (playlist in playlistsSnapshot) {
                    if (playlist.sourceKey == "likes" || playlist.sourceKey == "history") continue
                    for (path in playlist.trackPaths) {
                        val track = downloadedByPath[path.removePrefix("local:").replace('\\', '/').trim().lowercase()]
                            ?: continue
                        if (OurWaveRanker.trackTasteKeys(track).any { it in profile.likedKeys }) continue
                        playlistTier.add(track)
                    }
                }
                val popularFlagshipTier = ArrayList<FullTrackInfo>()
                for (cand in radioResult.candidates.map { it.second }) {
                    val safeCand = sanitizeForOnlineSources(cand) ?: continue
                    val keys = OurWaveRanker.trackTasteKeys(safeCand)
                    if (keys.any { it in profile.likedKeys }) continue
                    val slot = vectorMap.resolveTrackSlots(safeCand.artists, safeCand.artists.firstOrNull()?.name.orEmpty())?.primarySlot
                        ?: continue
                    if (vectorMap.popularityBucket(slot) == 3 && vectorMap.aiLevel(slot) == 0) {
                        popularFlagshipTier.add(safeCand)
                    }
                }
                val catalogForHooks = vectorLocalCatalog
                val clustersForHooks = vectorClustersSnapshot?.clusters.orEmpty()
                if (catalogForHooks != null && clustersForHooks.isNotEmpty()) {
                    for (cluster in clustersForHooks.shuffled()) {
                        if (popularFlagshipTier.size >= 40) break
                        val slot = cluster.medoidSlot
                        if (vectorMap.aiLevel(slot) != 0 || vectorMap.popularityBucket(slot) < 2) continue
                        if (cluster.familyId > 0 && cluster.familyId in hookCooledFamilies) continue
                        val localTracks = catalogForHooks.tracksForArtistSlot(
                            artistSlot = slot,
                            mode = mode,
                            preferYandex = allowYm,
                            allowYandex = allowYm,
                            allowYouTube = youtubeAvailable,
                            maxTracks = 3,
                        )
                        for (lt in localTracks) {
                            if (OurWaveRanker.trackTasteKeys(lt).none { it in profile.likedKeys }) {
                                popularFlagshipTier.add(lt)
                            }
                        }
                    }
                }
                val hookLimit = if (isVectorShifting) {
                    maxOf(2, kotlin.math.round(batchSize * sessionMood.shiftRatio).toInt())
                } else {
                    familiarLimit
                }
                val recentHookSnapshot = synchronized(hookHistoryLock) { recentShownHookIds.toSet() }
                val hookFamilyResolver: (FullTrackInfo) -> Int = { t ->
                    val sl = vectorMap.resolveTrackSlots(t.artists, t.artists.firstOrNull()?.name.orEmpty())?.primarySlot ?: -1
                    if (sl >= 0) vectorMap.familyId(sl) else 0
                }
                val hookBlockCheck: (FullTrackInfo) -> Boolean = { t ->
                    isTrackDisliked(t) || shouldSkipTrack(t) || isRecentRepeat(t)
                }
                val freshHooks = ExploreHookQuotaSelector.selectHooks(
                    likes = likesTier,
                    softLikes = softLikesTier,
                    playlistTracks = playlistTier,
                    popularFlagshipTracks = popularFlagshipTier,
                    limit = hookLimit,
                    familyResolver = hookFamilyResolver,
                    cooledArtists = hookCooledArtists,
                    cooledFamilies = hookCooledFamilies,
                    excludedNormalizedIds = excludedNormalized + recentHookSnapshot,
                    excludedTasteKeys = excludedTasteKeys,
                    allowYandex = allowYm,
                    allowYouTube = youtubeAvailable,
                    isBlocked = hookBlockCheck,
                )
                val selectedHooks = if (freshHooks.size < hookLimit && recentHookSnapshot.isNotEmpty()) {
                    val alreadyPickedIds = freshHooks.mapTo(HashSet()) { normalizeCanonicalTrackId(it.track.id) }
                    val alreadyPickedArtists = freshHooks.mapNotNullTo(HashSet()) { it.artistKey.takeIf(String::isNotEmpty) }
                    val topUp = ExploreHookQuotaSelector.selectHooks(
                        likes = likesTier,
                        softLikes = softLikesTier,
                        playlistTracks = playlistTier,
                        popularFlagshipTracks = popularFlagshipTier,
                        limit = hookLimit - freshHooks.size,
                        familyResolver = hookFamilyResolver,
                        cooledArtists = hookCooledArtists + alreadyPickedArtists,
                        cooledFamilies = hookCooledFamilies,
                        excludedNormalizedIds = excludedNormalized + alreadyPickedIds,
                        excludedTasteKeys = excludedTasteKeys,
                        allowYandex = allowYm,
                        allowYouTube = youtubeAvailable,
                        isBlocked = hookBlockCheck,
                    )
                    freshHooks + topUp
                } else {
                    freshHooks
                }
                synchronized(hookHistoryLock) {
                    for (hc in selectedHooks) {
                        val normId = normalizeCanonicalTrackId(hc.track.id)
                        if (normId.isNotEmpty()) {
                            recentShownHookIds.remove(normId)
                            recentShownHookIds.add(normId)
                        }
                    }
                    while (recentShownHookIds.size > 24) {
                        val first = recentShownHookIds.firstOrNull() ?: break
                        recentShownHookIds.remove(first)
                    }
                }
                for (hc in selectedHooks) {
                    val normId = normalizeCanonicalTrackId(hc.track.id)
                    hookSourcesByTrackId[normId] = hc.source.traceKey
                    if (isVectorShifting) {
                        shiftHookIds.add(normId)
                    }
                    addCandidate(hc.track)
                }
            } else {
                val anchorArtistsForMix = sessionMood.positiveAnchors
                    .mapNotNull { it.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart) }
                    .filterTo(HashSet()) { it.isNotEmpty() }
                val effectiveLockedGenres = HashSet<String>(sessionMood.lockedGenres).apply {
                    for (anchor in sessionMood.positiveAnchors) {
                        anchor.albums.firstOrNull()?.genre?.let(::normalizeTrackTastePart)?.takeIf { it.isNotEmpty() }?.let(::add)
                    }
                    if (anchorArtistsForMix.isNotEmpty()) {
                        for (entry in likes) {
                            val primary = normalizeTrackTastePart(entry.artist.substringBefore(","))
                            if (primary in anchorArtistsForMix) {
                                entry.genre?.let(::normalizeTrackTastePart)?.takeIf { it.isNotEmpty() }?.let(::add)
                            }
                        }
                    }
                }
                val effectiveLockedYears = HashSet<Int>(sessionMood.lockedYears).apply {
                    for (anchor in sessionMood.positiveAnchors) {
                        anchor.albums.firstOrNull()?.year?.takeIf { it > 1900 }?.let(::add)
                    }
                    if (anchorArtistsForMix.isNotEmpty()) {
                        for (entry in likes) {
                            val primary = normalizeTrackTastePart(entry.artist.substringBefore(","))
                            if (primary in anchorArtistsForMix) {
                                entry.year?.takeIf { it > 1900 }?.let(::add)
                            }
                        }
                    }
                }
                val (vibeMatchedEntries, otherEntries) = if (
                    usingVectorCatalogPool &&
                    sessionMood.phase == WaveMoodPhase.LOCKED &&
                    vectorMap != null &&
                    sessionMood.positiveAnchors.isNotEmpty()
                ) {
                    val domAnchorFams = HashSet<Int>()
                    val activeAnchorSlots = LinkedHashSet<Int>()
                    val (soloAnchors, collabAnchors) = sessionMood.positiveAnchors.partition { it.artists.size <= 1 }
                    for (anc in soloAnchors + collabAnchors) {
                        val slot = vectorMap.resolveAnchorSlotForSession(
                            artists = anc.artists,
                            fallbackArtistName = anc.artists.firstOrNull()?.name.orEmpty(),
                            referenceFamilies = domAnchorFams,
                        )
                        if (slot < 0) continue
                        activeAnchorSlots.add(slot)
                        val fam = vectorMap.familyId(slot)
                        if (fam > 0) domAnchorFams.add(fam)
                    }
                    eligibleLikes.partition { entry ->
                        val primaryArtist = normalizeTrackTastePart(entry.artist.substringBefore(","))
                        if (primaryArtist.isNotEmpty() && primaryArtist in radioArtists) return@partition true
                        val likeSlot = vectorMap.findSlotByName(primaryArtist)
                        val vecMatch = likeSlot >= 0 && activeAnchorSlots.any { ancSlot ->
                            vectorMap.localSimilarityToAnchor(likeSlot, ancSlot) >= ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD
                        }
                        if (vecMatch) return@partition true
                        val likeFam = if (likeSlot >= 0) vectorMap.familyId(likeSlot) else 0
                        val famConflict = likeFam > 0 && domAnchorFams.isNotEmpty() && likeFam !in domAnchorFams
                        !famConflict &&
                            !onlineSimilarityGraph.isEmpty() &&
                            anchorArtistsForMix.any { a ->
                                a != primaryArtist && onlineSimilarityGraph.directSimilarity(a, primaryArtist) >= 0.35f
                            }
                    }
                } else {
                    eligibleLikes.partition { entry ->
                        OurWaveRanker.isVibeMatchedLike(
                            entry = entry,
                            radioArtists = radioArtists,
                            anchorArtists = anchorArtistsForMix,
                            lockedGenres = effectiveLockedGenres,
                            lockedYears = effectiveLockedYears,
                            similarityGraph = onlineSimilarityGraph,
                        )
                    }
                }
                val rediscovery = statsView.rediscoveryTracks(now, limit = 16)
                    .mapNotNull(::sanitizeForOnlineSources)
                    .filter { track ->
                        val primaryArtist = normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty())
                        if (primaryArtist.isEmpty() || primaryArtist in sessionMood.cooledArtists) return@filter false
                        primaryArtist in radioArtists || sessionMood.positiveAnchors.any { anchor ->
                            val anchorArtist = normalizeTrackTastePart(anchor.artists.firstOrNull()?.name.orEmpty())
                            anchorArtist.isNotEmpty() && onlineSimilarityGraph.similarity(anchorArtist, primaryArtist) >= 0.35f
                        }
                    }
                fun toAllowedFamiliar(entry: LikedTrackEntry): FullTrackInfo? =
                    sanitizeForOnlineSources(
                        entry.toPlaybackTrackInfo(
                            allowYandex = allowYm,
                            allowYouTube = youtubeAvailable,
                            allowSoundCloud = false,
                            preferYandex = allowYm,
                        )
                    )
                val prioritizedFamiliar = if (sessionMood.phase == WaveMoodPhase.LOCKED) {
                    rediscovery.shuffled() + vibeMatchedEntries.shuffled().mapNotNull(::toAllowedFamiliar)
                } else {
                    rediscovery.shuffled() +
                        vibeMatchedEntries.shuffled().mapNotNull(::toAllowedFamiliar) +
                        otherEntries.shuffled().mapNotNull(::toAllowedFamiliar)
                }
                val poolArtistCounts = HashMap<String, Int>(combinedPool.size)
                for (existing in combinedPool.values) {
                    val art = normalizeTrackTastePart(existing.artists.firstOrNull()?.name.orEmpty())
                    if (art.isNotEmpty()) {
                        poolArtistCounts[art] = (poolArtistCounts[art] ?: 0) + 1
                    }
                }
                var addedFamiliar = 0
                for (fam in prioritizedFamiliar) {
                    if (addedFamiliar >= familiarLimit) break
                    if (fam.id.startsWith("liked:")) continue
                    val famArtist = normalizeTrackTastePart(fam.artists.firstOrNull()?.name.orEmpty())
                    if (famArtist.isNotEmpty() && (poolArtistCounts[famArtist] ?: 0) >= 2) continue
                    if (normalizeCanonicalTrackId(fam.id) !in excludedNormalized &&
                        !isTrackDisliked(fam) && !shouldSkipTrack(fam) && !isRecentRepeat(fam)
                    ) {
                        val prevSize = combinedPool.size
                        addCandidate(fam)
                        if (combinedPool.size > prevSize) {
                            if (famArtist.isNotEmpty()) {
                                poolArtistCounts[famArtist] = (poolArtistCounts[famArtist] ?: 0) + 1
                            }
                            addedFamiliar++
                        }
                    }
                }
            }
        }

        val anchorTracks = calibrationAnchors.map { it.second }
        val tailLimit = (batchSize - anchorTracks.size).coerceAtLeast(0)
        val allowLowQualityUploads = mode == OurWaveMode.OFFLINE
        val filterHolidayTracks = mode != OurWaveMode.OFFLINE
        val rawFiltered = filterCandidates(
            candidates = combinedPool.values.toList(),
            excludedNormalizedIds = excludedNormalized,
            excludedTasteKeys = excludedTasteKeys,
            likedKeys = profile.likedKeys,
            filterLowQualityUploads = !allowLowQualityUploads,
            filterHolidayTracks = filterHolidayTracks,
            enforceOnlineSources = true,
            allowYandex = allowYm,
            allowYouTube = youtubeAvailable,
        )
        val filtered = if (mode == OurWaveMode.DISCOVER) {
            val nonLiked = rawFiltered.filterNot { track ->
                OurWaveRanker.trackTasteKeys(track).any { it in profile.likedKeys }
            }
            nonLiked.ifEmpty { rawFiltered }
        } else {
            rawFiltered
        }
        val recentArtists = recentPastTracks.mapNotNull { it.artists.firstOrNull()?.name } +
            anchorTracks.mapNotNull { it.artists.firstOrNull()?.name }
        val keepLeadHookInExplore = usingVectorCatalogPool &&
            mode == OurWaveMode.PERSONAL &&
            sessionMood.phase == WaveMoodPhase.EXPLORING
        val delayFamiliarAtFront = anchorTracks.isNotEmpty() || (!allowCalibrationAnchor && !keepLeadHookInExplore)
        val anchorOriginSeedKeys = if (sessionMood.phase != WaveMoodPhase.EXPLORING) {
            val activeAnchors = sessionMood.positiveAnchors.ifEmpty { sessionMood.softAttentionAnchors.take(2) }
            val keys = activeAnchors.flatMapTo(HashSet()) { anchor ->
                buildList {
                    val vid = radioResult.resolvedVideoIdsBySeedId[anchor.id] ?: extractYouTubeVideoId(anchor.id)
                    vid?.let { add("yt:$it") }
                    val normId = normalizeCanonicalTrackId(anchor.id)
                    if (normId.isNotBlank()) add(normId)
                }
            }
            keys.addAll(vectorAnchorOriginKeys)
            keys
        } else {
            emptySet()
        }
        val audioFeaturesByTaste = getAudioFeaturesByTaste()
        val tailResult = if (
            usingVectorCatalogPool &&
            vectorMap != null &&
            vectorClustersSnapshot != null &&
            vectorAggTaste != null &&
            vectorRepulsionRing != null
        ) {
            val timeCtx = LocalTimeContext.fromEpochMs(now, localTimezoneOffsetMs())
            val seedAnchorTracks = if (mode == OurWaveMode.TRACK) listOfNotNull(anchorTrack) else emptyList()
            val microAiCtx = MicroAiRankingContext.build(
                map = vectorMap,
                aggregated = vectorAggTaste,
                clusters = vectorClustersSnapshot,
                sessionMood = sessionMood,
                repulsionRing = vectorRepulsionRing,
                similarityGraph = onlineSimilarityGraph,
                mode = mode,
                focusedArtist = null,
                recentArtistNames = recentArtists,
                timeContext = timeCtx,
                seedAnchorTracks = seedAnchorTracks,
                resolveTrackVector = remoteWaveCoordinator?.let { rc -> { id -> rc.trackVectorFor(id) } },
            )
            OurWaveRanker.rankAndDiversifyWithMicroAi(
                candidates = filtered,
                profile = profile,
                rankingContext = microAiCtx,
                mode = mode,
                limit = tailLimit,
                recentArtistNames = recentArtists,
                sessionMood = sessionMood,
                originSeedsByTrackId = originByTrackId,
                anchorOriginSeedKeys = anchorOriginSeedKeys,
                startsAfterFamiliar = delayFamiliarAtFront,
                trackStats = statsView,
                focusedArtist = null,
                nowMs = now,
                explorationEpsilon = DEFAULT_EXPLORATION_EPSILON,
                experimentLabel = effectiveSwitchbackExp ?: "microai_v1",
                hookSourcesByTrackId = hookSourcesByTrackId,
                shiftHookIds = shiftHookIds,
                audioFeaturesByTaste = audioFeaturesByTaste,
            )
        } else {
            OurWaveRanker.rankAndDiversifyDetailed(
                candidates = filtered,
                profile = profile,
                mode = mode,
                limit = tailLimit,
                recentArtistNames = recentArtists,
                sessionMood = sessionMood,
                originSeedsByTrackId = originByTrackId,
                anchorOriginSeedKeys = anchorOriginSeedKeys,
                startsAfterFamiliar = delayFamiliarAtFront,
                similarityGraph = onlineSimilarityGraph,
                trackStats = statsView,
                focusedArtist = null,
                nowMs = now,
                explorationEpsilon = DEFAULT_EXPLORATION_EPSILON,
                artistVectorMap = vectorMap,
                experimentMode = if (effectiveSwitchbackExp != null) {
                    WaveRankerExperimentMode.VECTOR32D_ONLY
                } else {
                    rankerExperimentMode()
                },
                audioFeaturesByTaste = audioFeaturesByTaste,
            )
        }
        val batchId = newBatchId(now)
        val finalTracks = anchorTracks + tailResult.tracks
        val rankedOrigins = buildMap {
            for (track in finalTracks) {
                val normId = normalizeCanonicalTrackId(track.id)
                originByTrackId[normId]?.let { put(normId, it) }
            }
        }
        val effectiveSource = if (usingVectorCatalogPool) {
            WaveEngineSource.OUR_MICROAI
        } else {
            WaveEngineSource.OUR_YOUTUBE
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
        val traceItemsByTrackId = HashMap<String, WaveScoreTraceItem>(pickedTraceItems.size * 2).apply {
            for (item in pickedTraceItems) {
                put(normalizeCanonicalTrackId(item.id), item)
            }
        }
        val traceFallbackReason = if (remoteUnavailableFallback) "remote_server_unavailable" else null
        val roundedMoodConfidence = kotlin.math.round(sessionMood.moodConfidence * 100f) / 100f
        traceLogger?.recordBatch(
            WaveBatchTrace(
                ts = now,
                batchId = batchId,
                mode = mode.name,
                source = effectiveSource.name,
                isFallback = remoteUnavailableFallback,
                fallbackReason = traceFallbackReason,
                phase = sessionMood.phase.name,
                moodConfidence = roundedMoodConfidence,
                seedTracks = if (usingVectorCatalogPool && vectorSelectedArtistNames.isNotEmpty()) {
                    vectorSelectedArtistNames
                } else {
                    seedTracks.map { formatTraceTrack(it) }
                },
                positiveAnchors = sessionMood.positiveAnchors.map { formatTraceTrack(it) },
                cooledArtists = sessionMood.cooledArtists.toList(),
                lockedGenres = sessionMood.lockedGenres.toList(),
                cooledGenres = sessionMood.cooledGenres.toList(),
                poolSize = filtered.size,
                abTest = batchAbTestFlag,
                switchbackExp = effectiveSwitchbackExp,
                switchbackArm = effectiveSwitchbackArm,
                switchbackBlockId = effectiveSwitchbackBlockId,
                shiftRatio = kotlin.math.round(sessionMood.shiftRatio * 100f) / 100f,
                picked = pickedTraceItems,
            )
        )
        if (tailResult.topPoolCandidates.isNotEmpty()) {
            traceLogger?.recordMlPool(
                WaveMlPoolTrace(
                    ts = now,
                    batchId = batchId,
                    mode = mode.name,
                    source = effectiveSource.name,
                    phase = sessionMood.phase.name,
                    moodConfidence = roundedMoodConfidence,
                    poolSize = filtered.size,
                    epsilon = tailResult.explorationEpsilon,
                    experiment = tailResult.experimentName,
                    abTest = batchAbTestFlag,
                    switchbackExp = effectiveSwitchbackExp,
                    switchbackArm = effectiveSwitchbackArm,
                    switchbackBlockId = effectiveSwitchbackBlockId,
                    shiftRatio = kotlin.math.round(sessionMood.shiftRatio * 100f) / 100f,
                    topCandidates = tailResult.topPoolCandidates,
                )
            )
        }
        val exploredClusterKeys: Set<String>
        val totalAvailableClusters: Int
        if (isExploringRotation && usingVectorCatalogPool) {
            exploredClusterKeys = vectorExploredClusterKeys
            totalAvailableClusters = vectorClustersSnapshot?.clusters?.size ?: 0
        } else if (isExploringRotation) {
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
            totalAvailableClusters = allClusters.size
            exploredClusterKeys = LinkedHashSet<String>().apply {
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
        } else {
            exploredClusterKeys = emptySet()
            totalAvailableClusters = 0
        }
        return OurWaveBatchResult(
            tracks = finalTracks,
            trackOriginSeeds = rankedOrigins,
            effectiveSource = effectiveSource,
            exploredClusterKeys = exploredClusterKeys,
            totalAvailableClusters = totalAvailableClusters,
            batchId = batchId,
            traceItemsByTrackId = traceItemsByTrackId,
            abTestEnabled = batchAbTestFlag,
            switchbackExp = effectiveSwitchbackExp,
            switchbackArm = effectiveSwitchbackArm,
            switchbackBlockId = effectiveSwitchbackBlockId,
            anchorOriginSeedKeys = anchorOriginSeedKeys,
            batchPhase = sessionMood.phase,
            batchShiftRatio = sessionMood.shiftRatio,
        )
    }

    private fun generateOfflineBatch(
        downloaded: List<FullTrackInfo>,
        likes: List<LikedTrackEntry>,
        profile: OurWaveTasteProfile,
        excludedNormalized: Set<String>,
        excludedTasteKeys: Set<String>,
        recentPastTracks: List<FullTrackInfo>,
        sessionMood: OurWaveSessionSnapshot,
        batchSize: Int,
        now: Long,
    ): OurWaveBatchResult {
        val historyTracks = recentPlaybackHistory.toUniqueTracksNewestFirst()
        val enrichedDownloaded = OfflineWaveMetadataTools.enrichLocalTracksMetadata(
            tracks = downloaded,
            likes = likes,
            historyTracks = historyTracks,
        )
        val playlistEdges = OfflineWaveMetadataTools.buildPlaylistCoOccurrenceEdges(
            playlists = getLocalPlaylists(),
            downloadedTracks = enrichedDownloaded,
        )
        val historyEdges = OfflineWaveMetadataTools.buildHistoryCoListeningEdges(
            pairs = recentPlaybackHistory.coListenedArtistPairs(),
        )
        val combinedGraph = (artistSimilarityStore?.snapshotGraph() ?: ArtistSimilarityGraph.EMPTY)
            .mergedWith(playlistEdges)
            .mergedWith(historyEdges)
        val lastPlayedAt = recentPlaybackHistory.lastPlayedAtByTasteKey()
        val statsView = trackPlayStatsStore?.snapshot() ?: TrackPlayStatsView.EMPTY
        val filtered = filterCandidates(enrichedDownloaded, excludedNormalized, excludedTasteKeys)
        val recentArtists = recentPastTracks.mapNotNull { it.artists.firstOrNull()?.name }
        val vectorMap = getArtistVectorMap()
        val offlineOrigins: Map<String, String>
        var offlineAnchorOriginKeys: Set<String> = emptySet()
        val rankedResult = if (vectorMap != null) {
            val hidden = getHiddenArtists()
            val aggTaste = tasteModelStore?.snapshotAggregated() ?: MicroAiCrdt.aggregate(emptyMap())
            val baseClusters = tasteModelStore?.clustersFor(
                map = vectorMap,
                likesVersion = getLikedTracksVersion(),
                getLikes = { likes },
                hiddenVersion = getHiddenArtistsVersion(),
                getHiddenArtists = { hidden },
            ) ?: MicroAiCrdt.rebuildClusters(vectorMap, aggTaste, likes, hidden, now)
            val repulsionRing = getSessionRepulsionRing() ?: SessionRepulsionRing()
            val offlinePlan = OfflineWaveEngine32d.buildOfflinePlan(
                eligibleTracks = filtered,
                localPlaylists = getLocalPlaylists(),
                map = vectorMap,
                clusters = baseClusters,
                sessionMood = sessionMood,
                repulsionRing = repulsionRing,
            )
            offlineOrigins = offlinePlan.originSeedsByTrackId
            offlineAnchorOriginKeys = offlinePlan.anchorOriginSeedKeys
            val timeCtx = LocalTimeContext.fromEpochMs(now, localTimezoneOffsetMs())
            val microAiCtx = MicroAiRankingContext.build(
                map = vectorMap,
                aggregated = aggTaste,
                clusters = offlinePlan.effectiveClusters,
                sessionMood = sessionMood,
                repulsionRing = repulsionRing,
                similarityGraph = combinedGraph,
                mode = OurWaveMode.OFFLINE,
                focusedArtist = null,
                recentArtistNames = recentArtists,
                timeContext = timeCtx,
                resolveTrackVector = remoteWaveCoordinator?.let { rc -> { id -> rc.trackVectorFor(id) } },
            )
            OurWaveRanker.rankAndDiversifyWithMicroAi(
                candidates = offlinePlan.candidates,
                profile = profile,
                rankingContext = microAiCtx,
                mode = OurWaveMode.OFFLINE,
                limit = batchSize,
                recentArtistNames = recentArtists,
                sessionMood = sessionMood,
                originSeedsByTrackId = offlinePlan.originSeedsByTrackId,
                anchorOriginSeedKeys = offlinePlan.anchorOriginSeedKeys,
                lastPlayedAtByTasteKey = lastPlayedAt,
                trackStats = statsView,
                nowMs = now,
                explorationEpsilon = DEFAULT_EXPLORATION_EPSILON,
                experimentLabel = "microai_offline_32d",
                minArtistSpacingOverride = offlinePlan.dynamicMinArtistSpacing,
                audioFeaturesByTaste = getAudioFeaturesByTaste(),
            )
        } else {
            offlineOrigins = emptyMap()
            OurWaveRanker.rankAndDiversifyDetailed(
                candidates = filtered,
                profile = profile,
                mode = OurWaveMode.OFFLINE,
                limit = batchSize,
                recentArtistNames = recentArtists,
                sessionMood = sessionMood,
                similarityGraph = combinedGraph,
                lastPlayedAtByTasteKey = lastPlayedAt,
                trackStats = statsView,
                nowMs = now,
                explorationEpsilon = DEFAULT_EXPLORATION_EPSILON,
                artistVectorMap = null,
                experimentMode = rankerExperimentMode(),
                audioFeaturesByTaste = getAudioFeaturesByTaste(),
            )
        }
        val batchId = newBatchId(now)
        val roundedMoodConfidence = kotlin.math.round(sessionMood.moodConfidence * 100f) / 100f
        traceLogger?.recordBatch(
            WaveBatchTrace(
                ts = now,
                batchId = batchId,
                mode = OurWaveMode.OFFLINE.name,
                source = WaveEngineSource.OUR_OFFLINE.name,
                isFallback = false,
                fallbackReason = null,
                phase = sessionMood.phase.name,
                moodConfidence = roundedMoodConfidence,
                positiveAnchors = sessionMood.positiveAnchors.map { formatTraceTrack(it) },
                cooledArtists = sessionMood.cooledArtists.toList(),
                lockedGenres = sessionMood.lockedGenres.toList(),
                cooledGenres = sessionMood.cooledGenres.toList(),
                poolSize = filtered.size,
                picked = rankedResult.traceItems,
            )
        )
        if (rankedResult.topPoolCandidates.isNotEmpty()) {
            traceLogger?.recordMlPool(
                WaveMlPoolTrace(
                    ts = now,
                    batchId = batchId,
                    mode = OurWaveMode.OFFLINE.name,
                    source = WaveEngineSource.OUR_OFFLINE.name,
                    phase = sessionMood.phase.name,
                    moodConfidence = roundedMoodConfidence,
                    poolSize = filtered.size,
                    epsilon = rankedResult.explorationEpsilon,
                    experiment = rankedResult.experimentName,
                    topCandidates = rankedResult.topPoolCandidates,
                )
            )
        }
        val traceItemsByTrackId = HashMap<String, WaveScoreTraceItem>(rankedResult.traceItems.size * 2).apply {
            for (item in rankedResult.traceItems) {
                put(normalizeCanonicalTrackId(item.id), item)
            }
        }
        return OurWaveBatchResult(
            tracks = rankedResult.tracks,
            trackOriginSeeds = offlineOrigins,
            effectiveSource = WaveEngineSource.OUR_OFFLINE,
            batchId = batchId,
            traceItemsByTrackId = traceItemsByTrackId,
            anchorOriginSeedKeys = offlineAnchorOriginKeys,
            batchPhase = sessionMood.phase,
            batchShiftRatio = sessionMood.shiftRatio,
        )
    }

    private suspend fun generateLibraryWaveBatch(
        mode: OurWaveMode,
        likes: List<LikedTrackEntry>,
        profile: OurWaveTasteProfile,
        statsView: TrackPlayStatsView,
        excludedNormalized: Set<String>,
        excludedTasteKeys: Set<String>,
        recentPastTracks: List<FullTrackInfo>,
        sessionMood: OurWaveSessionSnapshot,
        batchSize: Int,
        now: Long,
    ): OurWaveBatchResult {
        val allowYmNow = hasYandexAccessToken()
        val youtubeAvailable = checkYouTubeAvailable()
        val historyTracks = recentPlaybackHistory.toUniqueTracksNewestFirst()
        val snapshot = effectiveLibraryCollector.collectSnapshot(
            likes = likes,
            historyTracks = historyTracks,
            allowYandex = allowYmNow,
            allowYouTube = youtubeAvailable,
        )
        if (snapshot.tracks.isEmpty()) {
            return OurWaveBatchResult(
                tracks = emptyList(),
                effectiveSource = if (allowYmNow || youtubeAvailable) WaveEngineSource.OUR_MICROAI else WaveEngineSource.OUR_OFFLINE,
                failureReason = "В любимых, плейлистах и на диске не найдено доступных треков",
                batchPhase = sessionMood.phase,
                batchShiftRatio = sessionMood.shiftRatio,
            )
        }

        val historyEdges = OfflineWaveMetadataTools.buildHistoryCoListeningEdges(
            pairs = recentPlaybackHistory.coListenedArtistPairs(),
        )
        val combinedGraph = (artistSimilarityStore?.snapshotGraph() ?: ArtistSimilarityGraph.EMPTY)
            .mergedWith(snapshot.playlistCoOccurrenceEdges)
            .mergedWith(historyEdges)
        val lastPlayedAt = recentPlaybackHistory.lastPlayedAtByTasteKey()
        val recentArtists = recentPastTracks.mapNotNull { it.artists.firstOrNull()?.name }

        var eligibleLibrary = filterCandidates(
            candidates = snapshot.tracks,
            excludedNormalizedIds = excludedNormalized,
            excludedTasteKeys = excludedTasteKeys,
            likedKeys = profile.likedKeys,
            filterLowQualityUploads = false,
            filterHolidayTracks = false,
            enforceOnlineSources = true,
            allowYandex = allowYmNow,
            allowYouTube = youtubeAvailable,
        )
        if (eligibleLibrary.isEmpty()) {
            val recentTailLimit = minOf(8, (snapshot.tracks.size - 1).coerceAtLeast(0))
            val softPast = recentPastTracks.takeLast(recentTailLimit)
            val softExcludedIds = softPast.mapTo(HashSet()) { normalizeCanonicalTrackId(it.id) }
            val softExcludedKeys = HashSet<String>(softPast.size * 2).apply {
                for (p in softPast) addAll(OurWaveRanker.trackTasteKeys(p))
            }
            eligibleLibrary = filterCandidates(
                candidates = snapshot.tracks,
                excludedNormalizedIds = softExcludedIds,
                excludedTasteKeys = softExcludedKeys,
                likedKeys = profile.likedKeys,
                filterLowQualityUploads = false,
                filterHolidayTracks = false,
                enforceOnlineSources = true,
                allowYandex = allowYmNow,
                allowYouTube = youtubeAvailable,
            )
            if (eligibleLibrary.isEmpty()) {
                eligibleLibrary = filterCandidates(
                    candidates = snapshot.tracks,
                    excludedNormalizedIds = softExcludedIds,
                    excludedTasteKeys = softExcludedKeys,
                    likedKeys = profile.likedKeys,
                    filterLowQualityUploads = false,
                    filterHolidayTracks = false,
                    enforceOnlineSources = true,
                    allowYandex = allowYmNow,
                    allowYouTube = youtubeAvailable,
                    ignoreRecentRepeat = true,
                )
            }
        }

        val vectorMap = getArtistVectorMap()
        val hidden = getHiddenArtists()
        val aggTaste = tasteModelStore?.snapshotAggregated() ?: MicroAiCrdt.aggregate(emptyMap())
        val repulsionRing = getSessionRepulsionRing() ?: SessionRepulsionRing()
        val baseClusters = if (vectorMap != null) {
            tasteModelStore?.clustersFor(
                map = vectorMap,
                likesVersion = getLikedTracksVersion(),
                getLikes = { likes },
                hiddenVersion = getHiddenArtistsVersion(),
                getHiddenArtists = { hidden },
            ) ?: MicroAiCrdt.rebuildClusters(vectorMap, aggTaste, likes, hidden, now)
        } else {
            io.github.audiz.wave.microai.TasteClusterSnapshot.EMPTY
        }
        val localPlaylistsSnapshot = try {
            getLocalPlaylists().filterNot { it.sourceKey.equals("history", ignoreCase = true) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyList()
        }

        val coreOrigins: Map<String, String>
        var coreAnchorOriginKeys: Set<String> = emptySet()
        val coreRanked = if (vectorMap != null) {
            val libraryPlan = OfflineWaveEngine32d.buildOfflinePlan(
                eligibleTracks = eligibleLibrary,
                localPlaylists = localPlaylistsSnapshot,
                map = vectorMap,
                clusters = baseClusters,
                sessionMood = sessionMood,
                repulsionRing = repulsionRing,
            )
            coreOrigins = libraryPlan.originSeedsByTrackId
            coreAnchorOriginKeys = libraryPlan.anchorOriginSeedKeys
            val timeCtx = LocalTimeContext.fromEpochMs(now, localTimezoneOffsetMs())
            val microAiCtx = MicroAiRankingContext.build(
                map = vectorMap,
                aggregated = aggTaste,
                clusters = libraryPlan.effectiveClusters,
                sessionMood = sessionMood,
                repulsionRing = repulsionRing,
                similarityGraph = combinedGraph,
                mode = OurWaveMode.LIBRARY,
                focusedArtist = null,
                recentArtistNames = recentArtists,
                timeContext = timeCtx,
                resolveTrackVector = remoteWaveCoordinator?.let { rc -> { id -> rc.trackVectorFor(id) } },
            )
            OurWaveRanker.rankAndDiversifyWithMicroAi(
                candidates = libraryPlan.candidates,
                profile = profile,
                rankingContext = microAiCtx,
                mode = OurWaveMode.LIBRARY,
                limit = batchSize,
                recentArtistNames = recentArtists,
                sessionMood = sessionMood,
                originSeedsByTrackId = libraryPlan.originSeedsByTrackId,
                anchorOriginSeedKeys = libraryPlan.anchorOriginSeedKeys,
                lastPlayedAtByTasteKey = lastPlayedAt,
                trackStats = statsView,
                nowMs = now,
                explorationEpsilon = DEFAULT_EXPLORATION_EPSILON,
                experimentLabel = "library_wave",
                minArtistSpacingOverride = libraryPlan.dynamicMinArtistSpacing,
                audioFeaturesByTaste = getAudioFeaturesByTaste(),
            )
        } else {
            coreOrigins = emptyMap()
            OurWaveRanker.rankAndDiversifyDetailed(
                candidates = eligibleLibrary,
                profile = profile,
                mode = OurWaveMode.LIBRARY,
                limit = batchSize,
                recentArtistNames = recentArtists,
                sessionMood = sessionMood,
                similarityGraph = combinedGraph,
                lastPlayedAtByTasteKey = lastPlayedAt,
                trackStats = statsView,
                nowMs = now,
                explorationEpsilon = DEFAULT_EXPLORATION_EPSILON,
                artistVectorMap = null,
                experimentMode = rankerExperimentMode(),
                audioFeaturesByTaste = getAudioFeaturesByTaste(),
            )
        }

        if (mode == OurWaveMode.LIBRARY) {
            val effectiveSource = if (coreRanked.tracks.isNotEmpty() && coreRanked.tracks.all { it.id.startsWith("local:") }) {
                WaveEngineSource.OUR_OFFLINE
            } else {
                WaveEngineSource.OUR_MICROAI
            }
            return finalizeLibraryBatchResult(
                mode = OurWaveMode.LIBRARY,
                finalTracks = coreRanked.tracks,
                origins = coreOrigins,
                anchorOriginKeys = coreAnchorOriginKeys,
                traceItems = coreRanked.traceItems,
                topPoolCandidates = coreRanked.topPoolCandidates,
                poolSize = eligibleLibrary.size,
                explorationEpsilon = coreRanked.explorationEpsilon,
                experimentName = coreRanked.experimentName,
                effectiveSource = effectiveSource,
                sessionMood = sessionMood,
                now = now,
            )
        }

        // LIBRARY_PLUS_ONE: keep ~70% from user's library and weave ~30% strict close +1 tracks outside the library.
        val plusOneTarget = LibraryPlusOneInterleaver.computePlusOneTargetCount(
            batchSize = batchSize,
            ratio = LibraryPlusOneInterleaver.DEFAULT_PLUS_ONE_RATIO,
        )
        val coreIds = coreRanked.tracks.mapTo(HashSet()) { normalizeCanonicalTrackId(it.id) }
        val coreTasteKeys = HashSet<String>(coreRanked.tracks.size * 2).apply {
            for (t in coreRanked.tracks) addAll(OurWaveRanker.trackTasteKeys(t))
        }
        val plusOneExcludedIds = excludedNormalized + coreIds
        val plusOneExcludedTaste = excludedTasteKeys + coreTasteKeys

        val rawPlusOneCandidates = ArrayList<Pair<String, FullTrackInfo>>()
        val plusOneAnchorOriginKeys = LinkedHashSet<String>(coreAnchorOriginKeys)
        var usedYouTubeRadioFallback = false

        if (plusOneTarget > 0 && coreRanked.tracks.isNotEmpty() && (allowYmNow || youtubeAvailable)) {
            if (vectorMap != null) {
                val localCatalog = LocalTrackCatalog(
                    map = vectorMap,
                    seedCatalog = getSeedCatalog(),
                    downloadedTracks = emptyList(),
                    likes = emptyList(),
                    trackStats = statsView,
                    deadTrackIds = deadTrackIdsStore,
                    personalPack = remoteWaveCoordinator?.currentPersonalPack(),
                    recentRemoteTracks = remoteWaveCoordinator?.recentTracksSnapshot().orEmpty(),
                )
                val vecPlusOne = vectorCatalogCollector.collectPlusOneForLibrary(
                    map = vectorMap,
                    clusters = baseClusters,
                    repulsionRing = repulsionRing,
                    sessionMood = sessionMood,
                    profile = profile,
                    referenceTracks = coreRanked.tracks.take(10),
                    libraryTrackIds = snapshot.allLibraryTrackIds,
                    libraryTasteKeys = snapshot.allLibraryTasteKeys,
                    recentArtistNames = recentArtists,
                    hiddenArtists = hidden,
                    excludedNormalizedIds = plusOneExcludedIds,
                    excludedTasteKeys = plusOneExcludedTaste,
                    isTrackDisliked = isTrackDisliked,
                    shouldSkipTrack = shouldSkipTrack,
                    isRecentRepeat = isRecentRepeat,
                    hasYandexAccessToken = allowYmNow,
                    isYouTubeAvailable = { youtubeAvailable },
                    aiFilterMode = getAiFilterMode(),
                    similarityGraph = combinedGraph,
                    localCatalog = localCatalog,
                    deadTrackIds = deadTrackIdsStore,
                    trackStats = statsView,
                )
                rawPlusOneCandidates.addAll(vecPlusOne.candidates)
                plusOneAnchorOriginKeys.addAll(vecPlusOne.anchorOriginSeedKeys)
            }

            if (rawPlusOneCandidates.size < plusOneTarget && youtubeAvailable) {
                val radioSeeds = if (sessionMood.phase != WaveMoodPhase.EXPLORING && sessionMood.positiveAnchors.isNotEmpty()) {
                    sessionMood.positiveAnchors.take(2)
                } else {
                    coreRanked.tracks.take(2)
                }
                val (userLikesCyrillicRatio, _) = OurWaveRanker.computeScriptRatios(likes)
                val ytRadio = radioCollector.collectYouTubeRadioCandidates(
                    seedTracks = radioSeeds,
                    userLikesCyrillicRatio = userLikesCyrillicRatio,
                    maxSeeds = 2,
                    limitPerSeed = 12,
                    targetCandidates = 20,
                    maxPerArtistPerSeed = 2,
                )
                val refSlots = if (vectorMap != null) {
                    (sessionMood.positiveAnchors.take(3) + coreRanked.tracks.take(8)).mapNotNullTo(HashSet()) { t ->
                        vectorMap.resolveTrackSlots(t.artists, t.artists.firstOrNull()?.name.orEmpty())?.primarySlot
                    }
                } else {
                    emptySet()
                }
                val beforeSize = rawPlusOneCandidates.size
                for ((origin, track) in ytRadio.candidates) {
                    if (LibraryPlusOneInterleaver.isTrackInUserLibrary(track, snapshot)) continue
                    if (vectorMap != null && refSlots.isNotEmpty()) {
                        val candSlots = vectorMap.resolveTrackSlots(track.artists, track.artists.firstOrNull()?.name.orEmpty())
                        val closeEnough = candSlots != null && refSlots.any { aSlot ->
                            candSlots.primarySlot == aSlot ||
                                vectorMap.trackToAnchorLocalSimilarity(candSlots, aSlot) >= ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD
                        }
                        if (!closeEnough) continue
                    }
                    rawPlusOneCandidates.add(origin to track)
                }
                if (rawPlusOneCandidates.size > beforeSize) {
                    usedYouTubeRadioFallback = true
                }
            }
        }

        val plusOneOrigins = HashMap<String, String>(rawPlusOneCandidates.size * 2)
        val plusOneRawTracks = ArrayList<FullTrackInfo>(rawPlusOneCandidates.size)
        for ((origin, track) in rawPlusOneCandidates) {
            if (LibraryPlusOneInterleaver.isTrackInUserLibrary(track, snapshot)) continue
            val normId = normalizeCanonicalTrackId(track.id)
            if (normId.isNotEmpty() && normId !in plusOneOrigins) {
                plusOneOrigins[normId] = origin
            }
            plusOneRawTracks.add(track)
        }
        val filteredPlusOne = filterCandidates(
            candidates = plusOneRawTracks,
            excludedNormalizedIds = plusOneExcludedIds,
            excludedTasteKeys = plusOneExcludedTaste,
            likedKeys = profile.likedKeys,
            filterLowQualityUploads = true,
            filterHolidayTracks = true,
            enforceOnlineSources = true,
            allowYandex = allowYmNow,
            allowYouTube = youtubeAvailable,
        ).filterNot { LibraryPlusOneInterleaver.isTrackInUserLibrary(it, snapshot) }

        val plusOneRanked = if (filteredPlusOne.isNotEmpty() && plusOneTarget > 0) {
            val plusLimit = (plusOneTarget * 2).coerceAtLeast(plusOneTarget)
            if (vectorMap != null) {
                val timeCtx = LocalTimeContext.fromEpochMs(now, localTimezoneOffsetMs())
                val plusCtx = MicroAiRankingContext.build(
                    map = vectorMap,
                    aggregated = aggTaste,
                    clusters = baseClusters,
                    sessionMood = sessionMood,
                    repulsionRing = repulsionRing,
                    similarityGraph = combinedGraph,
                    mode = OurWaveMode.LIBRARY_PLUS_ONE,
                    focusedArtist = null,
                    recentArtistNames = recentArtists,
                    timeContext = timeCtx,
                    resolveTrackVector = remoteWaveCoordinator?.let { rc -> { id -> rc.trackVectorFor(id) } },
                )
                OurWaveRanker.rankAndDiversifyWithMicroAi(
                    candidates = filteredPlusOne,
                    profile = profile,
                    rankingContext = plusCtx,
                    mode = OurWaveMode.LIBRARY_PLUS_ONE,
                    limit = plusLimit,
                    recentArtistNames = recentArtists,
                    sessionMood = sessionMood,
                    originSeedsByTrackId = plusOneOrigins,
                    anchorOriginSeedKeys = plusOneAnchorOriginKeys,
                    lastPlayedAtByTasteKey = lastPlayedAt,
                    trackStats = statsView,
                    nowMs = now,
                    explorationEpsilon = DEFAULT_EXPLORATION_EPSILON,
                    experimentLabel = "library_plus_one",
                    audioFeaturesByTaste = getAudioFeaturesByTaste(),
                )
            } else {
                OurWaveRanker.rankAndDiversifyDetailed(
                    candidates = filteredPlusOne,
                    profile = profile,
                    mode = OurWaveMode.LIBRARY_PLUS_ONE,
                    limit = plusLimit,
                    recentArtistNames = recentArtists,
                    sessionMood = sessionMood,
                    similarityGraph = combinedGraph,
                    originSeedsByTrackId = plusOneOrigins,
                    anchorOriginSeedKeys = plusOneAnchorOriginKeys,
                    lastPlayedAtByTasteKey = lastPlayedAt,
                    trackStats = statsView,
                    nowMs = now,
                    explorationEpsilon = DEFAULT_EXPLORATION_EPSILON,
                    artistVectorMap = null,
                    experimentMode = rankerExperimentMode(),
                    audioFeaturesByTaste = getAudioFeaturesByTaste(),
                )
            }
        } else {
            OurWaveRanker.RankedWaveResult(emptyList(), emptyList())
        }

        val finalTracks = LibraryPlusOneInterleaver.interleave(
            coreTracks = coreRanked.tracks,
            plusOneCandidates = plusOneRanked.tracks,
            batchSize = batchSize,
            ratio = LibraryPlusOneInterleaver.DEFAULT_PLUS_ONE_RATIO,
            similarityBetween = { prevCore, candPlusOne ->
                computeLibraryTrackSimilarity(prevCore, candPlusOne, vectorMap, combinedGraph)
            },
        )
        val mergedOrigins = HashMap<String, String>(coreOrigins.size + plusOneOrigins.size).apply {
            putAll(coreOrigins)
            putAll(plusOneOrigins)
        }
        val traceByNormId = HashMap<String, WaveScoreTraceItem>(coreRanked.traceItems.size + plusOneRanked.traceItems.size).apply {
            for (item in coreRanked.traceItems) put(normalizeCanonicalTrackId(item.id), item)
            for (item in plusOneRanked.traceItems) put(normalizeCanonicalTrackId(item.id), item)
        }
        val finalTraceItems = finalTracks.mapNotNull { traceByNormId[normalizeCanonicalTrackId(it.id)] }
        val effectiveSource = when {
            finalTracks.isNotEmpty() && finalTracks.all { it.id.startsWith("local:") } -> WaveEngineSource.OUR_OFFLINE
            usedYouTubeRadioFallback && vectorMap == null -> WaveEngineSource.OUR_YOUTUBE
            else -> WaveEngineSource.OUR_MICROAI
        }
        return finalizeLibraryBatchResult(
            mode = OurWaveMode.LIBRARY_PLUS_ONE,
            finalTracks = finalTracks,
            origins = mergedOrigins,
            anchorOriginKeys = plusOneAnchorOriginKeys,
            traceItems = finalTraceItems,
            topPoolCandidates = coreRanked.topPoolCandidates,
            poolSize = eligibleLibrary.size + filteredPlusOne.size,
            explorationEpsilon = coreRanked.explorationEpsilon,
            experimentName = "library_plus_one",
            effectiveSource = effectiveSource,
            sessionMood = sessionMood,
            now = now,
        )
    }

    private fun computeLibraryTrackSimilarity(
        prevCore: FullTrackInfo,
        candPlusOne: FullTrackInfo,
        vectorMap: ArtistVectorMap?,
        similarityGraph: ArtistSimilarityGraph,
    ): Float {
        val prevArtist = normalizeTrackTastePart(prevCore.artists.firstOrNull()?.name.orEmpty())
        val candArtist = normalizeTrackTastePart(candPlusOne.artists.firstOrNull()?.name.orEmpty())
        if (prevArtist.isNotEmpty() && prevArtist == candArtist) return 0.85f
        if (vectorMap != null) {
            val prevSlot = vectorMap.resolveTrackSlots(prevCore.artists, prevCore.artists.firstOrNull()?.name.orEmpty())?.primarySlot
            val candSlots = vectorMap.resolveTrackSlots(candPlusOne.artists, candPlusOne.artists.firstOrNull()?.name.orEmpty())
            if (prevSlot != null && candSlots != null) {
                return vectorMap.trackToAnchorLocalSimilarity(candSlots, prevSlot).coerceIn(0f, 1f)
            }
        }
        if (!similarityGraph.isEmpty() && prevArtist.isNotEmpty() && candArtist.isNotEmpty()) {
            return similarityGraph.directSimilarity(prevArtist, candArtist).coerceIn(0f, 1f)
        }
        return 0f
    }

    private fun finalizeLibraryBatchResult(
        mode: OurWaveMode,
        finalTracks: List<FullTrackInfo>,
        origins: Map<String, String>,
        anchorOriginKeys: Set<String>,
        traceItems: List<WaveScoreTraceItem>,
        topPoolCandidates: List<WaveMlPoolItem>,
        poolSize: Int,
        explorationEpsilon: Float,
        experimentName: String?,
        effectiveSource: WaveEngineSource,
        sessionMood: OurWaveSessionSnapshot,
        now: Long,
    ): OurWaveBatchResult {
        val batchId = newBatchId(now)
        val roundedMoodConfidence = kotlin.math.round(sessionMood.moodConfidence * 100f) / 100f
        traceLogger?.recordBatch(
            WaveBatchTrace(
                ts = now,
                batchId = batchId,
                mode = mode.name,
                source = effectiveSource.name,
                isFallback = false,
                fallbackReason = null,
                phase = sessionMood.phase.name,
                moodConfidence = roundedMoodConfidence,
                positiveAnchors = sessionMood.positiveAnchors.map { formatTraceTrack(it) },
                cooledArtists = sessionMood.cooledArtists.toList(),
                lockedGenres = sessionMood.lockedGenres.toList(),
                cooledGenres = sessionMood.cooledGenres.toList(),
                poolSize = poolSize,
                picked = traceItems,
            )
        )
        if (topPoolCandidates.isNotEmpty()) {
            traceLogger?.recordMlPool(
                WaveMlPoolTrace(
                    ts = now,
                    batchId = batchId,
                    mode = mode.name,
                    source = effectiveSource.name,
                    phase = sessionMood.phase.name,
                    moodConfidence = roundedMoodConfidence,
                    poolSize = poolSize,
                    epsilon = explorationEpsilon,
                    experiment = experimentName,
                    topCandidates = topPoolCandidates,
                )
            )
        }
        val traceItemsByTrackId = HashMap<String, WaveScoreTraceItem>(traceItems.size * 2).apply {
            for (item in traceItems) {
                put(normalizeCanonicalTrackId(item.id), item)
            }
        }
        return OurWaveBatchResult(
            tracks = finalTracks,
            trackOriginSeeds = origins,
            effectiveSource = effectiveSource,
            batchId = batchId,
            traceItemsByTrackId = traceItemsByTrackId,
            anchorOriginSeedKeys = anchorOriginKeys,
            batchPhase = sessionMood.phase,
            batchShiftRatio = sessionMood.shiftRatio,
        )
    }

    private fun formatTraceTrack(track: FullTrackInfo): String {
        val artist = track.artists.firstOrNull()?.name?.trim().orEmpty()
        return if (artist.isNotEmpty()) "$artist — ${track.title}" else track.title
    }

    private fun filterCandidates(
        candidates: List<FullTrackInfo>,
        excludedNormalizedIds: Set<String>,
        excludedTasteKeys: Set<String>,
        likedKeys: Set<String> = emptySet(),
        filterLowQualityUploads: Boolean = false,
        filterHolidayTracks: Boolean = false,
        enforceOnlineSources: Boolean = false,
        allowYandex: Boolean = true,
        allowYouTube: Boolean = true,
        ignoreRecentRepeat: Boolean = false,
    ): List<FullTrackInfo> {
        val deduped = ArrayList<FullTrackInfo>(candidates.size)
        val seenIds = HashSet<String>(candidates.size)
        val seenTaste = HashSet<String>(candidates.size)
        for (rawTrack in candidates) {
            val track = if (enforceOnlineSources) {
                sanitizeTrackForAllowedSources(
                    track = rawTrack,
                    allowYandex = allowYandex,
                    allowYouTube = allowYouTube,
                ) ?: continue
            } else {
                rawTrack
            }
            val normId = normalizeCanonicalTrackId(track.id)
            if (normId.isBlank() || normId in excludedNormalizedIds) continue
            if (deadTrackIdsStore?.isDead(track.id) == true) continue
            val keys = OurWaveRanker.trackTasteKeys(track)
            if (keys.any { it in excludedTasteKeys }) continue
            if (isTrackDisliked(track) || shouldSkipTrack(track) || (!ignoreRecentRepeat && isRecentRepeat(track))) continue
            val isLikedTrack = keys.any { it in likedKeys }
            if (filterLowQualityUploads &&
                !isLikedTrack &&
                (OurWaveRanker.isLowQualityUpload(track) ||
                    OurWaveRanker.isLivePerformanceTrack(track) ||
                    OurWaveRanker.isShortNonMusicClip(track))
            ) continue
            if (filterHolidayTracks &&
                !isLikedTrack &&
                io.github.audiz.wave.microai.MicroAiTextClassifier.isWinterHolidayTrack(track)
            ) continue
            if (!seenIds.add(normId)) continue
            val primaryKey = keys.firstOrNull() ?: normId
            if (!seenTaste.add(primaryKey)) continue
            deduped.add(track)
        }
        return deduped
    }

    private fun newBatchId(now: Long): String = "b_${now}_${generateRandomSessionToken().take(6)}"

    companion object {
        private const val TAG = "OurWaveEngine"
        private const val DEFAULT_EXPLORATION_EPSILON = 0.05f
        private const val MIN_VECTOR_CATALOG_CANDIDATES = 4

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
