package io.github.audiz.wave

import io.github.audiz.addons.AiFilterMode
import io.github.audiz.dsp.TrackAudioFeatures
import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.UserCollectionTasteBundle
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.player.RecentPlaybackHistory
import io.github.audiz.player.TrackPlayStatsStore
import io.github.audiz.player.TrackPlayStatsView
import io.github.audiz.wave.microai.AggregatedTasteModel
import io.github.audiz.wave.microai.ArtistVectorMap
import io.github.audiz.wave.microai.DeadTrackIdsStore
import io.github.audiz.wave.microai.LocalTrackCatalog
import io.github.audiz.wave.microai.MicroAiCrdt
import io.github.audiz.wave.microai.OfflineWaveEngine32d
import io.github.audiz.wave.microai.SeedCatalog
import io.github.audiz.wave.microai.SessionRepulsionRing
import io.github.audiz.wave.microai.TasteClusterSnapshot
import io.github.audiz.wave.microai.TasteModelStore
import io.github.audiz.wave.microai.VectorCatalogPoolCollector
import io.github.audiz.wave.microai.WaveRankerExperimentMode
import io.github.audiz.wave.remote.RemoteWaveCoordinator
import kotlinx.coroutines.CancellationException

internal class OurWaveLibraryBatchBuilder(
    private val recentPlaybackHistory: RecentPlaybackHistory,
    private val artistSimilarityStore: ArtistSimilarityStore?,
    private val getLocalPlaylists: () -> List<LocalPlaylist>,
    private val checkYouTubeAvailable: suspend () -> Boolean,
    private val traceLogger: OurWaveTraceLogger?,
    private val trackPlayStatsStore: TrackPlayStatsStore?,
    private val getArtistVectorMap: () -> ArtistVectorMap?,
    private val getSeedCatalog: () -> SeedCatalog?,
    private val deadTrackIdsStore: DeadTrackIdsStore?,
    private val tasteModelStore: TasteModelStore?,
    private val getSessionRepulsionRing: () -> SessionRepulsionRing?,
    private val getLikedTracksVersion: () -> Long,
    private val getCollectionVersion: () -> Long = { 0L },
    private val getCollectionSignals: () -> UserCollectionTasteBundle = { UserCollectionTasteBundle.EMPTY },
    private val getHiddenArtistsVersion: () -> Long,
    private val getHiddenArtists: () -> Set<String>,
    private val getAiFilterMode: () -> AiFilterMode,
    private val hasYandexAccessToken: () -> Boolean,
    private val remoteWaveCoordinator: RemoteWaveCoordinator?,
    private val getAudioFeaturesByTaste: () -> Map<String, TrackAudioFeatures>,
    private val rankerExperimentMode: () -> WaveRankerExperimentMode,
    private val isTrackDisliked: (FullTrackInfo) -> Boolean,
    private val shouldSkipTrack: (FullTrackInfo) -> Boolean,
    private val isRecentRepeat: (FullTrackInfo) -> Boolean,
    private val candidateFilter: OurWaveCandidateFilter,
    private val libraryCollectorProvider: () -> UserLibraryPoolCollector,
    private val vectorCatalogCollector: VectorCatalogPoolCollector,
    private val radioCollector: OurWaveRadioCollector,
    private val getWaveDiversityMode: () -> WaveDiversityMode = { WaveDiversityMode.AUTO },
) {
    fun generateOfflineBatch(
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
        val filtered = candidateFilter.filter(enrichedDownloaded, excludedNormalized, excludedTasteKeys)
        val recentArtists = recentPastTracks.mapNotNull { it.artists.firstOrNull()?.name }
        val vectorMap = getArtistVectorMap()

        val offlineOrigins: Map<String, String>
        val offlineAnchorOriginKeys: Set<String>
        val rankedResult = if (vectorMap != null) {
            val hidden = getHiddenArtists()
            val aggTaste = tasteModelStore?.snapshotAggregated() ?: MicroAiCrdt.aggregate(emptyMap())
            val baseClusters = resolveClusters(vectorMap, aggTaste, likes, hidden, now)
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
            OurWaveBatchSupport.rankPool(
                candidates = offlinePlan.candidates,
                profile = profile,
                mode = OurWaveMode.OFFLINE,
                limit = batchSize,
                recentArtistNames = recentArtists,
                sessionMood = sessionMood,
                similarityGraph = combinedGraph,
                originSeedsByTrackId = offlinePlan.originSeedsByTrackId,
                anchorOriginSeedKeys = offlinePlan.anchorOriginSeedKeys,
                lastPlayedAtByTasteKey = lastPlayedAt,
                trackStats = statsView,
                nowMs = now,
                audioFeaturesByTaste = getAudioFeaturesByTaste(),
                vectorMap = vectorMap,
                useModelRanker = true,
                aggregatedTaste = aggTaste,
                clusters = offlinePlan.effectiveClusters,
                repulsionRing = repulsionRing,
                resolveTrackVector = remoteWaveCoordinator?.let { rc -> { id -> rc.trackVectorFor(id) } },
                experimentLabel = "offline_local",
                minArtistSpacingOverride = offlinePlan.dynamicMinArtistSpacing,
                diversityMode = getWaveDiversityMode(),
            )
        } else {
            offlineOrigins = emptyMap()
            offlineAnchorOriginKeys = emptySet()
            OurWaveBatchSupport.rankPool(
                candidates = OfflineWaveEngine32d.capLargeCandidatePool(filtered),
                profile = profile,
                mode = OurWaveMode.OFFLINE,
                limit = batchSize,
                recentArtistNames = recentArtists,
                sessionMood = sessionMood,
                similarityGraph = combinedGraph,
                lastPlayedAtByTasteKey = lastPlayedAt,
                trackStats = statsView,
                nowMs = now,
                audioFeaturesByTaste = getAudioFeaturesByTaste(),
                fallbackExperimentMode = rankerExperimentMode(),
                diversityMode = getWaveDiversityMode(),
            )
        }

        return OurWaveBatchSupport.finalizeAndRecordBatch(
            traceLogger = traceLogger,
            mode = OurWaveMode.OFFLINE,
            effectiveSource = WaveEngineSource.OUR_OFFLINE,
            finalTracks = rankedResult.tracks,
            origins = offlineOrigins,
            anchorOriginKeys = offlineAnchorOriginKeys,
            traceItems = rankedResult.traceItems,
            topPoolCandidates = rankedResult.topPoolCandidates,
            poolSize = filtered.size,
            explorationEpsilon = rankedResult.explorationEpsilon,
            experimentName = rankedResult.experimentName,
            sessionMood = sessionMood,
            now = now,
        )
    }

    suspend fun generateLibraryWaveBatch(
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
        val snapshot = libraryCollectorProvider().collectSnapshot(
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
        val eligibleLibrary = resolveEligibleLibraryTracks(
            snapshotTracks = snapshot.tracks,
            excludedNormalized = excludedNormalized,
            excludedTasteKeys = excludedTasteKeys,
            recentPastTracks = recentPastTracks,
            likedKeys = profile.likedKeys,
            allowYandex = allowYmNow,
            allowYouTube = youtubeAvailable,
        )

        val vectorMap = getArtistVectorMap()
        val hidden = getHiddenArtists()
        val aggTaste = tasteModelStore?.snapshotAggregated() ?: MicroAiCrdt.aggregate(emptyMap())
        val repulsionRing = getSessionRepulsionRing() ?: SessionRepulsionRing()
        val baseClusters = if (vectorMap != null) {
            resolveClusters(vectorMap, aggTaste, likes, hidden, now)
        } else {
            TasteClusterSnapshot.EMPTY
        }
        val localPlaylistsSnapshot = try {
            getLocalPlaylists().filterNot { it.sourceKey.equals("history", ignoreCase = true) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyList()
        }

        val coreOrigins: Map<String, String>
        val coreAnchorOriginKeys: Set<String>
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
            OurWaveBatchSupport.rankPool(
                candidates = libraryPlan.candidates,
                profile = profile,
                mode = OurWaveMode.LIBRARY,
                limit = batchSize,
                recentArtistNames = recentArtists,
                sessionMood = sessionMood,
                similarityGraph = combinedGraph,
                originSeedsByTrackId = libraryPlan.originSeedsByTrackId,
                anchorOriginSeedKeys = libraryPlan.anchorOriginSeedKeys,
                lastPlayedAtByTasteKey = lastPlayedAt,
                trackStats = statsView,
                nowMs = now,
                audioFeaturesByTaste = getAudioFeaturesByTaste(),
                vectorMap = vectorMap,
                useModelRanker = true,
                aggregatedTaste = aggTaste,
                clusters = libraryPlan.effectiveClusters,
                repulsionRing = repulsionRing,
                resolveTrackVector = remoteWaveCoordinator?.let { rc -> { id -> rc.trackVectorFor(id) } },
                experimentLabel = "library_wave",
                minArtistSpacingOverride = libraryPlan.dynamicMinArtistSpacing,
                diversityMode = getWaveDiversityMode(),
            )
        } else {
            coreOrigins = emptyMap()
            coreAnchorOriginKeys = emptySet()
            OurWaveBatchSupport.rankPool(
                candidates = OfflineWaveEngine32d.capLargeCandidatePool(eligibleLibrary),
                profile = profile,
                mode = OurWaveMode.LIBRARY,
                limit = batchSize,
                recentArtistNames = recentArtists,
                sessionMood = sessionMood,
                similarityGraph = combinedGraph,
                lastPlayedAtByTasteKey = lastPlayedAt,
                trackStats = statsView,
                nowMs = now,
                audioFeaturesByTaste = getAudioFeaturesByTaste(),
                fallbackExperimentMode = rankerExperimentMode(),
                diversityMode = getWaveDiversityMode(),
            )
        }

        if (mode == OurWaveMode.LIBRARY) {
            val effectiveSource = if (coreRanked.tracks.isNotEmpty() && coreRanked.tracks.all { it.id.startsWith("local:") }) {
                WaveEngineSource.OUR_OFFLINE
            } else {
                WaveEngineSource.OUR_MICROAI
            }
            return OurWaveBatchSupport.finalizeAndRecordBatch(
                traceLogger = traceLogger,
                mode = OurWaveMode.LIBRARY,
                effectiveSource = effectiveSource,
                finalTracks = coreRanked.tracks,
                origins = coreOrigins,
                anchorOriginKeys = coreAnchorOriginKeys,
                traceItems = coreRanked.traceItems,
                topPoolCandidates = coreRanked.topPoolCandidates,
                poolSize = eligibleLibrary.size,
                explorationEpsilon = coreRanked.explorationEpsilon,
                experimentName = coreRanked.experimentName,
                sessionMood = sessionMood,
                now = now,
            )
        }

        return buildLibraryPlusOneBatch(
            snapshot = snapshot,
            eligibleLibrarySize = eligibleLibrary.size,
            coreRanked = coreRanked,
            coreOrigins = coreOrigins,
            coreAnchorOriginKeys = coreAnchorOriginKeys,
            likes = likes,
            profile = profile,
            statsView = statsView,
            excludedNormalized = excludedNormalized,
            excludedTasteKeys = excludedTasteKeys,
            recentArtists = recentArtists,
            lastPlayedAt = lastPlayedAt,
            sessionMood = sessionMood,
            combinedGraph = combinedGraph,
            vectorMap = vectorMap,
            aggTaste = aggTaste,
            baseClusters = baseClusters,
            repulsionRing = repulsionRing,
            hidden = hidden,
            allowYmNow = allowYmNow,
            youtubeAvailable = youtubeAvailable,
            batchSize = batchSize,
            now = now,
        )
    }

    private suspend fun buildLibraryPlusOneBatch(
        snapshot: UserLibrarySnapshot,
        eligibleLibrarySize: Int,
        coreRanked: OurWaveRanker.RankedWaveResult,
        coreOrigins: Map<String, String>,
        coreAnchorOriginKeys: Set<String>,
        likes: List<LikedTrackEntry>,
        profile: OurWaveTasteProfile,
        statsView: TrackPlayStatsView,
        excludedNormalized: Set<String>,
        excludedTasteKeys: Set<String>,
        recentArtists: List<String>,
        lastPlayedAt: Map<String, Long>,
        sessionMood: OurWaveSessionSnapshot,
        combinedGraph: ArtistSimilarityGraph,
        vectorMap: ArtistVectorMap?,
        aggTaste: AggregatedTasteModel,
        baseClusters: TasteClusterSnapshot,
        repulsionRing: SessionRepulsionRing,
        hidden: Set<String>,
        allowYmNow: Boolean,
        youtubeAvailable: Boolean,
        batchSize: Int,
        now: Long,
    ): OurWaveBatchResult {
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

        val collected = collectPlusOneCandidates(
            plusOneTarget = plusOneTarget,
            coreTracks = coreRanked.tracks,
            snapshot = snapshot,
            likes = likes,
            profile = profile,
            statsView = statsView,
            recentArtists = recentArtists,
            hidden = hidden,
            plusOneExcludedIds = plusOneExcludedIds,
            plusOneExcludedTaste = plusOneExcludedTaste,
            sessionMood = sessionMood,
            combinedGraph = combinedGraph,
            vectorMap = vectorMap,
            baseClusters = baseClusters,
            repulsionRing = repulsionRing,
            allowYmNow = allowYmNow,
            youtubeAvailable = youtubeAvailable,
        )

        val plusOneAnchorOriginKeys = LinkedHashSet<String>(coreAnchorOriginKeys).apply {
            addAll(collected.anchorOriginKeys)
        }
        val plusOneOrigins = HashMap<String, String>(collected.candidates.size * 2)
        val plusOneRawTracks = ArrayList<FullTrackInfo>(collected.candidates.size)
        for ((origin, track) in collected.candidates) {
            if (LibraryPlusOneInterleaver.isTrackInUserLibrary(track, snapshot)) continue
            val normId = normalizeCanonicalTrackId(track.id)
            if (normId.isNotEmpty() && normId !in plusOneOrigins) {
                plusOneOrigins[normId] = origin
            }
            plusOneRawTracks.add(track)
        }
        val filteredPlusOne = candidateFilter.filter(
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
            OurWaveBatchSupport.rankPool(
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
                audioFeaturesByTaste = getAudioFeaturesByTaste(),
                vectorMap = vectorMap,
                useModelRanker = vectorMap != null,
                aggregatedTaste = aggTaste,
                clusters = baseClusters,
                repulsionRing = repulsionRing,
                resolveTrackVector = remoteWaveCoordinator?.let { rc -> { id -> rc.trackVectorFor(id) } },
                experimentLabel = "library_plus_one",
                fallbackExperimentMode = rankerExperimentMode(),
                diversityMode = getWaveDiversityMode(),
            )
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
            collected.usedYouTubeRadioFallback && vectorMap == null -> WaveEngineSource.OUR_YOUTUBE
            else -> WaveEngineSource.OUR_MICROAI
        }
        return OurWaveBatchSupport.finalizeAndRecordBatch(
            traceLogger = traceLogger,
            mode = OurWaveMode.LIBRARY_PLUS_ONE,
            effectiveSource = effectiveSource,
            finalTracks = finalTracks,
            origins = mergedOrigins,
            anchorOriginKeys = plusOneAnchorOriginKeys,
            traceItems = finalTraceItems,
            topPoolCandidates = coreRanked.topPoolCandidates,
            poolSize = eligibleLibrarySize + filteredPlusOne.size,
            explorationEpsilon = coreRanked.explorationEpsilon,
            experimentName = "library_plus_one",
            sessionMood = sessionMood,
            now = now,
        )
    }

    private data class PlusOneCollectionResult(
        val candidates: List<Pair<String, FullTrackInfo>>,
        val anchorOriginKeys: Set<String>,
        val usedYouTubeRadioFallback: Boolean,
    )

    private suspend fun collectPlusOneCandidates(
        plusOneTarget: Int,
        coreTracks: List<FullTrackInfo>,
        snapshot: UserLibrarySnapshot,
        likes: List<LikedTrackEntry>,
        profile: OurWaveTasteProfile,
        statsView: TrackPlayStatsView,
        recentArtists: List<String>,
        hidden: Set<String>,
        plusOneExcludedIds: Set<String>,
        plusOneExcludedTaste: Set<String>,
        sessionMood: OurWaveSessionSnapshot,
        combinedGraph: ArtistSimilarityGraph,
        vectorMap: ArtistVectorMap?,
        baseClusters: TasteClusterSnapshot,
        repulsionRing: SessionRepulsionRing,
        allowYmNow: Boolean,
        youtubeAvailable: Boolean,
    ): PlusOneCollectionResult {
        if (plusOneTarget <= 0 || coreTracks.isEmpty() || (!allowYmNow && !youtubeAvailable)) {
            return PlusOneCollectionResult(emptyList(), emptySet(), false)
        }
        val rawCandidates = ArrayList<Pair<String, FullTrackInfo>>()
        val anchorOriginKeys = LinkedHashSet<String>()
        var usedYouTubeFallback = false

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
                referenceTracks = coreTracks.take(10),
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
            rawCandidates.addAll(vecPlusOne.candidates)
            anchorOriginKeys.addAll(vecPlusOne.anchorOriginSeedKeys)
        }

        if (rawCandidates.size < plusOneTarget && youtubeAvailable) {
            val radioSeeds = if (sessionMood.phase != WaveMoodPhase.EXPLORING && sessionMood.positiveAnchors.isNotEmpty()) {
                sessionMood.positiveAnchors.take(2)
            } else {
                coreTracks.take(2)
            }
            val (userLikesCyrillicRatio, _) = OurWaveRanker.computeScriptRatios(
                likes = likes,
                fallbackArtistNames = getCollectionSignals().artistSignals.map { it.displayName },
            )
            val ytRadio = radioCollector.collectYouTubeRadioCandidates(
                seedTracks = radioSeeds,
                userLikesCyrillicRatio = userLikesCyrillicRatio,
                maxSeeds = 2,
                limitPerSeed = 12,
                targetCandidates = 20,
                maxPerArtistPerSeed = 2,
            )
            val refSlots = if (vectorMap != null) {
                (sessionMood.positiveAnchors.take(3) + coreTracks.take(8)).mapNotNullTo(HashSet()) { t ->
                    vectorMap.resolveTrackSlots(t.artists, t.artists.firstOrNull()?.name.orEmpty())?.primarySlot
                }
            } else {
                emptySet()
            }
            val beforeSize = rawCandidates.size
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
                rawCandidates.add(origin to track)
            }
            if (rawCandidates.size > beforeSize) {
                usedYouTubeFallback = true
            }
        }
        return PlusOneCollectionResult(rawCandidates, anchorOriginKeys, usedYouTubeFallback)
    }

    private fun resolveEligibleLibraryTracks(
        snapshotTracks: List<FullTrackInfo>,
        excludedNormalized: Set<String>,
        excludedTasteKeys: Set<String>,
        recentPastTracks: List<FullTrackInfo>,
        likedKeys: Set<String>,
        allowYandex: Boolean,
        allowYouTube: Boolean,
    ): List<FullTrackInfo> {
        var eligible = candidateFilter.filter(
            candidates = snapshotTracks,
            excludedNormalizedIds = excludedNormalized,
            excludedTasteKeys = excludedTasteKeys,
            likedKeys = likedKeys,
            filterLowQualityUploads = false,
            filterHolidayTracks = false,
            enforceOnlineSources = true,
            allowYandex = allowYandex,
            allowYouTube = allowYouTube,
        )
        if (eligible.isNotEmpty()) return eligible

        val recentTailLimit = minOf(8, (snapshotTracks.size - 1).coerceAtLeast(0))
        val softPast = recentPastTracks.takeLast(recentTailLimit)
        val softExcludedIds = softPast.mapTo(HashSet()) { normalizeCanonicalTrackId(it.id) }
        val softExcludedKeys = HashSet<String>(softPast.size * 2).apply {
            for (p in softPast) addAll(OurWaveRanker.trackTasteKeys(p))
        }
        eligible = candidateFilter.filter(
            candidates = snapshotTracks,
            excludedNormalizedIds = softExcludedIds,
            excludedTasteKeys = softExcludedKeys,
            likedKeys = likedKeys,
            filterLowQualityUploads = false,
            filterHolidayTracks = false,
            enforceOnlineSources = true,
            allowYandex = allowYandex,
            allowYouTube = allowYouTube,
        )
        if (eligible.isNotEmpty()) return eligible

        return candidateFilter.filter(
            candidates = snapshotTracks,
            excludedNormalizedIds = softExcludedIds,
            excludedTasteKeys = softExcludedKeys,
            likedKeys = likedKeys,
            filterLowQualityUploads = false,
            filterHolidayTracks = false,
            enforceOnlineSources = true,
            allowYandex = allowYandex,
            allowYouTube = allowYouTube,
            ignoreRecentRepeat = true,
        )
    }

    private fun resolveClusters(
        vectorMap: ArtistVectorMap,
        aggTaste: AggregatedTasteModel,
        likes: List<LikedTrackEntry>,
        hidden: Set<String>,
        now: Long,
    ): TasteClusterSnapshot {
        val signals = getCollectionSignals()
        return tasteModelStore?.clustersFor(
            map = vectorMap,
            likesVersion = getLikedTracksVersion(),
            getLikes = { likes },
            hiddenVersion = getHiddenArtistsVersion(),
            getHiddenArtists = { hidden },
            collectionVersion = getCollectionVersion(),
            getCollectionSignals = { signals },
        ) ?: MicroAiCrdt.rebuildClusters(
            map = vectorMap,
            aggregated = aggTaste,
            likes = likes,
            hiddenArtistNames = hidden,
            nowMs = now,
            collectionSignals = signals,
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
}
