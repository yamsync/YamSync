package io.github.audiz.wave

import io.github.audiz.addons.AiFilterMode
import io.github.audiz.dsp.TrackAudioFeatures
import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.UserCollectionTasteBundle
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.PlaybackHistoryEntry
import io.github.audiz.player.TrackPlayStatsView
import io.github.audiz.wave.microai.AggregatedTasteModel
import io.github.audiz.wave.microai.ArtistCatalogGateway
import io.github.audiz.wave.microai.ArtistVectorMap
import io.github.audiz.wave.microai.DeadTrackIdsStore
import io.github.audiz.wave.microai.MicroAiCrdt
import io.github.audiz.wave.microai.SessionRepulsionRing
import io.github.audiz.wave.microai.SwitchbackAssignment
import io.github.audiz.wave.microai.TasteClusterSnapshot
import io.github.audiz.wave.microai.TasteModelStore
import io.github.audiz.wave.remote.RecSysWaveClient
import io.github.audiz.wave.remote.RemoteWaveCoordinator
import kotlin.math.round

internal class OurWaveRemoteBatchBuilder(
    catalogGateway: ArtistCatalogGateway,
    private val deadTrackIdsStore: DeadTrackIdsStore? = null,
    private val tasteModelStore: TasteModelStore? = null,
    private val traceLogger: OurWaveTraceLogger? = null,
    private val getSessionRepulsionRing: () -> SessionRepulsionRing? = { null },
    private val getLikedTracksVersion: () -> Long = { -1L },
    private val getCollectionVersion: () -> Long = { 0L },
    private val getHiddenArtistsVersion: () -> Long = { -1L },
    private val getHiddenArtists: () -> Set<String> = { emptySet() },
    private val getAiFilterMode: () -> AiFilterMode = { AiFilterMode.LABELS },
    private val getAllowedAiArtistIds: () -> List<Int> = { emptyList() },
    private val getAudioFeaturesByTaste: () -> Map<String, TrackAudioFeatures> = { emptyMap() },
    private val getLoopProtectionExcludedEntries: () -> List<PlaybackHistoryEntry> = { emptyList() },
    private val getWaveDiversityMode: () -> WaveDiversityMode = { WaveDiversityMode.AUTO },
    private val nextBatchId: (Long) -> String,
    private val formatTraceTrack: (FullTrackInfo) -> String,
    private val filterBatchCandidates: (
        candidates: List<FullTrackInfo>,
        excludedNormalizedIds: Set<String>,
        excludedTasteKeys: Set<String>,
        likedKeys: Set<String>,
        filterLowQualityUploads: Boolean,
        filterHolidayTracks: Boolean,
        enforceOnlineSources: Boolean,
        allowYandex: Boolean,
        allowYouTube: Boolean,
    ) -> List<FullTrackInfo>,
) {
    private val metadataEnricher = RemoteTrackMetadataEnricher(
        catalogGateway = catalogGateway,
        deadTrackIdsStore = deadTrackIdsStore,
    )
    private val requestBuilder = RemoteWaveRequestBuilder(
        deadTrackIdsStore = deadTrackIdsStore,
        getLoopProtectionExcludedEntries = getLoopProtectionExcludedEntries,
    )
    private val reranker = RemoteWaveReranker(
        getSessionRepulsionRing = getSessionRepulsionRing,
        getAudioFeaturesByTaste = getAudioFeaturesByTaste,
    )

    suspend fun tryGenerateRemoteServerBatch(
        coordinator: RemoteWaveCoordinator,
        mode: OurWaveMode,
        anchorTrack: FullTrackInfo?,
        likes: List<LikedTrackEntry>,
        profile: OurWaveTasteProfile,
        statsView: TrackPlayStatsView,
        excludedNormalized: Set<String>,
        excludedTasteKeys: Set<String>,
        recentPastTracks: List<FullTrackInfo>,
        sessionMood: OurWaveSessionSnapshot,
        batchSize: Int,
        now: Long,
        vectorMap: ArtistVectorMap?,
        onlineSimilarityGraph: ArtistSimilarityGraph,
        allowYm: Boolean,
        youtubeAvailable: Boolean,
        isBackgroundPrefetch: Boolean,
        sbAssignment: SwitchbackAssignment?,
        abTestEnabled: Boolean? = null,
        collectionSignals: UserCollectionTasteBundle = UserCollectionTasteBundle.EMPTY,
    ): OurWaveBatchResult? {
        val allowYtCatalog = youtubeAvailable || coordinator.isFallbackAudioEnabled
        val allowedSources = buildList {
            if (allowYm) add("yandex")
            if (allowYtCatalog) add("youtube")
        }
        if (allowedSources.isEmpty()) return null

        val hiddenArtists = getHiddenArtists()
        val aggTaste = tasteModelStore?.snapshotAggregated() ?: MicroAiCrdt.aggregate(emptyMap())
        val clusters = resolveClusters(vectorMap, aggTaste, likes, hiddenArtists, collectionSignals, now)
        val tasteArtists = RemoteWaveRequestBuilder.buildRemoteTasteArtists(
            profile = profile,
            likes = likes,
            aggTaste = aggTaste,
            sessionMood = sessionMood,
            vectorMap = vectorMap,
            limit = RecSysWaveClient.MAX_TASTE_ARTISTS,
            clusters = clusters,
            collectionSignals = collectionSignals,
        )
        val clusterAnchors = requestBuilder.buildClusterAnchors(vectorMap, clusters)
        val suppression = RemoteWaveRequestBuilder.buildSuppressionLists(
            hiddenArtists = hiddenArtists,
            likes = likes,
            profile = profile,
            aggTaste = aggTaste,
            sessionMood = sessionMood,
            vectorMap = vectorMap,
            repulsionRing = getSessionRepulsionRing(),
            collectionSignals = collectionSignals,
        )
        val diversityMode = getWaveDiversityMode()
        val recentArtists = recentPastTracks
            .takeLast(6)
            .mapNotNull { it.artists.firstOrNull()?.name?.trim()?.takeIf { n -> n.isNotEmpty() } }
            .asReversed()
            .distinct()
            .asReversed()
        val avoidFirstCount = if (diversityMode == WaveDiversityMode.WIDE) 4 else 2
        val avoidFirstArtistKeys = recentPastTracks
            .takeLast(avoidFirstCount)
            .mapNotNull { it.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart)?.takeIf { k -> k.isNotEmpty() } }
            .toHashSet()
        val batchId = nextBatchId(now)
        val aiFilterMode = getAiFilterMode()
        val allowedAiIds = getAllowedAiArtistIds().take(100)
        val request = requestBuilder.buildNextRequest(
            coordinator = coordinator,
            mode = mode,
            anchorTrack = anchorTrack,
            likes = likes,
            excludedNormalized = excludedNormalized,
            recentPastTracks = recentPastTracks,
            sessionMood = sessionMood,
            batchSize = batchSize,
            now = now,
            vectorMap = vectorMap,
            aggTaste = aggTaste,
            tasteArtists = tasteArtists,
            suppression = suppression,
            recentArtists = recentArtists,
            allowedSources = allowedSources,
            preferSource = if (allowYm) "yandex" else "youtube",
            aiFilterMode = aiFilterMode,
            allowedAiIds = allowedAiIds,
            batchId = batchId,
            diversityMode = diversityMode,
        )

        var triggerAssetUpdate = false
        val isDead: (String) -> Boolean = { id -> deadTrackIdsStore?.isDead(id) == true }
        val responsePair = coordinator.requestNextBatch(
            request = request,
            isBackgroundPrefetch = isBackgroundPrefetch,
            allowYandex = allowYm,
            allowYouTube = allowYtCatalog,
            preferYandex = allowYm,
            isDeadTrackId = isDead,
            clientBasisEpoch = vectorMap?.basisEpoch,
            onUpdateAvailable = { triggerAssetUpdate = true },
        ) ?: return null

        val rawTracks = enrichRemoteServerTracks(
            rawTracks = responsePair.first,
            allowYandex = allowYm,
            allowYouTube = allowYtCatalog,
        )
        val filtered = filterRemoteTracks(
            rawTracks = rawTracks,
            mode = mode,
            excludedNormalized = excludedNormalized,
            excludedTasteKeys = excludedTasteKeys,
            likedKeys = profile.likedKeys,
            allowYm = allowYm,
            youtubeAvailable = allowYtCatalog,
        )
        if (filtered.isEmpty()) return null

        val (orderedTracks, traceItems) = reranker.rerankAndBuildTraces(
            coordinator = coordinator,
            filtered = filtered,
            remoteDtos = responsePair.second.tracks,
            mode = mode,
            anchorTrack = anchorTrack,
            profile = profile,
            statsView = statsView,
            sessionMood = sessionMood,
            recentArtists = recentArtists,
            avoidFirstArtistKeys = avoidFirstArtistKeys,
            batchSize = batchSize,
            now = now,
            vectorMap = vectorMap,
            aggTaste = aggTaste,
            clusters = clusters,
            onlineSimilarityGraph = onlineSimilarityGraph,
            diversityMode = diversityMode,
        )

        val traceItemsByTrackId = HashMap<String, WaveScoreTraceItem>(traceItems.size * 2).apply {
            for (item in traceItems) {
                put(normalizeCanonicalTrackId(item.id), item)
            }
        }
        // Assign per-artist origin keys rather than one shared key so skipping 2 tracks from different
        // artists never triggers dropOriginSeedFromTail and wipes the remaining queue.
        val origins = HashMap<String, String>(orderedTracks.size * 2).apply {
            for (t in orderedTracks) {
                val artNorm = normalizeTrackTastePart(t.artists.firstOrNull()?.name.orEmpty())
                if (artNorm.isNotEmpty()) {
                    put(normalizeCanonicalTrackId(t.id), "remote:art:$artNorm")
                }
            }
        }
        recordRemoteBatchTrace(
            now = now,
            batchId = batchId,
            mode = mode,
            sessionMood = sessionMood,
            modelVersion = responsePair.second.modelVersion,
            rawPoolSize = rawTracks.size,
            abTestEnabled = abTestEnabled,
            sbAssignment = sbAssignment,
            traceItems = traceItems,
        )

        coordinator.scheduleBackgroundMaintenance(
            vectorMap = vectorMap,
            tasteArtists = tasteArtists,
            clusterAnchors = clusterAnchors,
            dislikedArtists = suppression.dislikedArtists,
            allowedSources = allowedSources,
            aiFilterMode = aiFilterMode,
            allowedAiArtistIds = allowedAiIds,
            forceAssetUpdate = triggerAssetUpdate,
        )

        return OurWaveBatchResult(
            tracks = orderedTracks,
            trackOriginSeeds = origins,
            effectiveSource = WaveEngineSource.OUR_SERVER,
            batchId = batchId,
            traceItemsByTrackId = traceItemsByTrackId,
            abTestEnabled = abTestEnabled,
            switchbackExp = sbAssignment?.experimentName,
            switchbackArm = sbAssignment?.arm?.id,
            switchbackBlockId = sbAssignment?.blockId,
            batchPhase = sessionMood.phase,
            batchShiftRatio = sessionMood.shiftRatio,
            remoteModelVersion = responsePair.second.modelVersion,
        )
    }

    internal suspend fun enrichRemoteServerTracks(
        rawTracks: List<FullTrackInfo>,
        allowYandex: Boolean,
        allowYouTube: Boolean,
    ): List<FullTrackInfo> = metadataEnricher.enrich(
        rawTracks = rawTracks,
        allowYandex = allowYandex,
        allowYouTube = allowYouTube,
    )

    private fun resolveClusters(
        vectorMap: ArtistVectorMap?,
        aggTaste: AggregatedTasteModel,
        likes: List<LikedTrackEntry>,
        hiddenArtists: Set<String>,
        collectionSignals: UserCollectionTasteBundle,
        now: Long,
    ): TasteClusterSnapshot {
        if (vectorMap == null) return TasteClusterSnapshot.EMPTY
        return tasteModelStore?.clustersFor(
            map = vectorMap,
            likesVersion = getLikedTracksVersion(),
            getLikes = { likes },
            hiddenVersion = getHiddenArtistsVersion(),
            getHiddenArtists = { hiddenArtists },
            collectionVersion = getCollectionVersion(),
            getCollectionSignals = { collectionSignals },
        ) ?: MicroAiCrdt.rebuildClusters(
            map = vectorMap,
            aggregated = aggTaste,
            likes = likes,
            hiddenArtistNames = hiddenArtists,
            nowMs = now,
            collectionSignals = collectionSignals,
        )
    }

    private fun filterRemoteTracks(
        rawTracks: List<FullTrackInfo>,
        mode: OurWaveMode,
        excludedNormalized: Set<String>,
        excludedTasteKeys: Set<String>,
        likedKeys: Set<String>,
        allowYm: Boolean,
        youtubeAvailable: Boolean,
    ): List<FullTrackInfo> {
        val filteredBase = filterBatchCandidates(
            rawTracks,
            excludedNormalized,
            excludedTasteKeys,
            likedKeys,
            true,
            true,
            true,
            allowYm,
            youtubeAvailable,
        )
        if (mode != OurWaveMode.DISCOVER) return filteredBase
        return filteredBase.filterNot { track ->
            OurWaveRanker.trackTasteKeys(track).any { it in likedKeys }
        }.ifEmpty { filteredBase }
    }

    private fun recordRemoteBatchTrace(
        now: Long,
        batchId: String,
        mode: OurWaveMode,
        sessionMood: OurWaveSessionSnapshot,
        modelVersion: Int,
        rawPoolSize: Int,
        abTestEnabled: Boolean?,
        sbAssignment: SwitchbackAssignment?,
        traceItems: List<WaveScoreTraceItem>,
    ) {
        traceLogger?.recordBatch(
            WaveBatchTrace(
                ts = now,
                batchId = batchId,
                mode = mode.name,
                source = WaveEngineSource.OUR_SERVER.name,
                isFallback = false,
                fallbackReason = null,
                phase = sessionMood.phase.name,
                moodConfidence = round(sessionMood.moodConfidence * 100f) / 100f,
                seedTracks = listOf("remote_v$modelVersion"),
                positiveAnchors = sessionMood.positiveAnchors.map(formatTraceTrack),
                cooledArtists = sessionMood.cooledArtists.toList(),
                lockedGenres = sessionMood.lockedGenres.toList(),
                cooledGenres = sessionMood.cooledGenres.toList(),
                poolSize = rawPoolSize,
                abTest = abTestEnabled,
                switchbackExp = sbAssignment?.experimentName,
                switchbackArm = sbAssignment?.arm?.id,
                switchbackBlockId = sbAssignment?.blockId,
                shiftRatio = round(sessionMood.shiftRatio * 100f) / 100f,
                picked = traceItems,
            )
        )
    }
}
