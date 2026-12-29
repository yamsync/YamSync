package io.github.audiz.wave

import io.github.audiz.addons.AiFilterMode
import io.github.audiz.dsp.TrackAudioFeatures
import io.github.audiz.external.extractYouTubeVideoId
import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.localTimezoneOffsetMs
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.PlaybackHistoryEntry
import io.github.audiz.player.TrackPlayStatsView
import io.github.audiz.wave.microai.AggregatedTasteModel
import io.github.audiz.wave.microai.ArtistCatalogGateway
import io.github.audiz.wave.microai.ArtistVectorMap
import io.github.audiz.wave.microai.DeadTrackIdsStore
import io.github.audiz.wave.microai.LocalTimeContext
import io.github.audiz.wave.microai.MicroAiCrdt
import io.github.audiz.wave.microai.MicroAiRanker
import io.github.audiz.wave.microai.MicroAiRankingContext
import io.github.audiz.wave.microai.MicroAiWeightSpec
import io.github.audiz.wave.microai.SessionRepulsionRing
import io.github.audiz.wave.microai.SwitchbackAssignment
import io.github.audiz.wave.microai.TasteClusterSnapshot
import io.github.audiz.wave.microai.TasteModelStore
import io.github.audiz.wave.remote.ExcludeBloomEncoder
import io.github.audiz.wave.remote.RecSysWaveClient
import io.github.audiz.wave.remote.RemoteAnchorTrack
import io.github.audiz.wave.remote.RemoteNextFilters
import io.github.audiz.wave.remote.RemoteNextRequest
import io.github.audiz.wave.remote.RemotePlaybackEvent
import io.github.audiz.wave.remote.RemoteTasteArtist
import io.github.audiz.wave.remote.RemoteTrackDto
import io.github.audiz.wave.remote.RemoteWaveCoordinator
import kotlin.math.round
import kotlin.math.sqrt

internal class OurWaveRemoteBatchBuilder(
    catalogGateway: ArtistCatalogGateway,
    private val deadTrackIdsStore: DeadTrackIdsStore? = null,
    private val tasteModelStore: TasteModelStore? = null,
    private val traceLogger: OurWaveTraceLogger? = null,
    private val getSessionRepulsionRing: () -> SessionRepulsionRing? = { null },
    private val getLikedTracksVersion: () -> Long = { -1L },
    private val getHiddenArtistsVersion: () -> Long = { -1L },
    private val getHiddenArtists: () -> Set<String> = { emptySet() },
    private val getAiFilterMode: () -> AiFilterMode = { AiFilterMode.LABELS },
    private val getAllowedAiArtistIds: () -> List<Int> = { emptyList() },
    private val getAudioFeaturesByTaste: () -> Map<String, TrackAudioFeatures> = { emptyMap() },
    private val getLoopProtectionExcludedEntries: () -> List<PlaybackHistoryEntry> = { emptyList() },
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

    internal data class RemoteSuppressionLists(
        val dislikedArtists: List<String>,
        val cooledArtists: List<String>,
    )

    private data class ScoredRemoteTrack(
        val track: FullTrackInfo,
        val clientScore: Float,
        val localScore: Float,
        val familyId: Int,
        val isLiked: Boolean,
        val isActiveAnchor: Boolean,
        val hardRejected: Boolean,
        val frozenFeatures: List<Float>,
        val priorScore: Float,
        val personalOffset: Float,
        val acousticOffset: Float?,
        val reasonCode: String?,
        val itemVerifyToken: ULong?,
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
    ): OurWaveBatchResult? {
        val allowedSources = buildList {
            if (allowYm) add("yandex")
            if (youtubeAvailable) add("youtube")
        }
        if (allowedSources.isEmpty()) return null

        val hiddenArtists = getHiddenArtists()
        val aggTaste = tasteModelStore?.snapshotAggregated() ?: MicroAiCrdt.aggregate(emptyMap())
        val clusters = resolveClusters(vectorMap, aggTaste, likes, hiddenArtists, now)
        val tasteArtists = buildRemoteTasteArtists(
            profile = profile,
            likes = likes,
            aggTaste = aggTaste,
            sessionMood = sessionMood,
            vectorMap = vectorMap,
            limit = RecSysWaveClient.MAX_TASTE_ARTISTS,
        )
        val clusterAnchors = buildClusterAnchors(vectorMap, clusters)
        val suppression = buildSuppressionLists(
            hiddenArtists = hiddenArtists,
            likes = likes,
            profile = profile,
            aggTaste = aggTaste,
            sessionMood = sessionMood,
            vectorMap = vectorMap,
            repulsionRing = getSessionRepulsionRing(),
        )
        val recentArtists = recentPastTracks
            .takeLast(6)
            .mapNotNull { it.artists.firstOrNull()?.name?.trim()?.takeIf { n -> n.isNotEmpty() } }
            .asReversed()
            .distinct()
            .asReversed()
        val avoidFirstArtistKeys = recentPastTracks
            .takeLast(2)
            .mapNotNull { it.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart)?.takeIf { k -> k.isNotEmpty() } }
            .toHashSet()
        val batchId = nextBatchId(now)
        val aiFilterMode = getAiFilterMode()
        val allowedAiIds = getAllowedAiArtistIds().take(100)
        val request = buildNextRequest(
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
        )

        var triggerAssetUpdate = false
        val isDead: (String) -> Boolean = { id -> deadTrackIdsStore?.isDead(id) == true }
        val responsePair = coordinator.requestNextBatch(
            request = request,
            isBackgroundPrefetch = isBackgroundPrefetch,
            allowYandex = allowYm,
            allowYouTube = youtubeAvailable,
            preferYandex = allowYm,
            isDeadTrackId = isDead,
            clientBasisEpoch = vectorMap?.basisEpoch,
            onUpdateAvailable = { triggerAssetUpdate = true },
        ) ?: return null

        val rawTracks = enrichRemoteServerTracks(
            rawTracks = responsePair.first,
            allowYandex = allowYm,
            allowYouTube = youtubeAvailable,
        )
        val filtered = filterRemoteTracks(
            rawTracks = rawTracks,
            mode = mode,
            excludedNormalized = excludedNormalized,
            excludedTasteKeys = excludedTasteKeys,
            likedKeys = profile.likedKeys,
            allowYm = allowYm,
            youtubeAvailable = youtubeAvailable,
        )
        if (filtered.isEmpty()) return null

        val (orderedTracks, traceItems) = rerankAndBuildTraces(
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
        now: Long,
    ): TasteClusterSnapshot {
        if (vectorMap == null) return TasteClusterSnapshot.EMPTY
        return tasteModelStore?.clustersFor(
            map = vectorMap,
            likesVersion = getLikedTracksVersion(),
            getLikes = { likes },
            hiddenVersion = getHiddenArtistsVersion(),
            getHiddenArtists = { hiddenArtists },
        ) ?: MicroAiCrdt.rebuildClusters(vectorMap, aggTaste, likes, hiddenArtists, now)
    }

    private fun buildClusterAnchors(
        vectorMap: ArtistVectorMap?,
        clusters: TasteClusterSnapshot,
    ): List<RemoteTasteArtist> {
        if (vectorMap == null) return emptyList()
        return clusters.clusters.take(12).map { cl ->
            val ymAid = vectorMap.ymArtistId(cl.medoidSlot).takeIf { it > 0L && it <= Int.MAX_VALUE }?.toInt()
            RemoteTasteArtist(
                artist = vectorMap.displayName(cl.medoidSlot),
                yandexArtistId = ymAid,
                weight = cl.weight.coerceIn(0.5f, 10f),
            )
        }
    }

    private fun buildSuppressionLists(
        hiddenArtists: Set<String>,
        likes: List<LikedTrackEntry>,
        profile: OurWaveTasteProfile,
        aggTaste: AggregatedTasteModel,
        sessionMood: OurWaveSessionSnapshot,
        vectorMap: ArtistVectorMap?,
        repulsionRing: SessionRepulsionRing? = null,
    ): RemoteSuppressionLists = Companion.buildSuppressionLists(
        hiddenArtists = hiddenArtists,
        likes = likes,
        profile = profile,
        aggTaste = aggTaste,
        sessionMood = sessionMood,
        vectorMap = vectorMap,
        repulsionRing = repulsionRing,
    )

    private fun buildExcludeBloom(
        mode: OurWaveMode,
        likes: List<LikedTrackEntry>,
        recentPastTracks: List<FullTrackInfo>,
        excludeIds: List<String>,
    ): String? {
        val loopExcludedEntries = getLoopProtectionExcludedEntries()
        if (mode != OurWaveMode.DISCOVER && loopExcludedEntries.isEmpty()) return null
        val bloomBytes = if (mode == OurWaveMode.DISCOVER) {
            ExcludeBloomEncoder.BYTES_64K
        } else {
            ExcludeBloomEncoder.BYTES_32K
        }
        val bloom = ExcludeBloomEncoder(byteSize = bloomBytes)
        if (mode == OurWaveMode.DISCOVER) {
            for (entry in likes.take(1_500)) {
                bloom.insertSong(entry.artist.substringBefore(","), entry.title)
                for (sid in entry.sourceIds.values) {
                    bloom.insertTrackId(sid)
                }
            }
        }
        for (entry in loopExcludedEntries) {
            bloom.insertTrackId(normalizeCanonicalTrackId(entry.trackId))
            if (entry.artist.isNotBlank() && entry.title.isNotBlank()) {
                bloom.insertSong(entry.artist.substringBefore(","), entry.title)
            }
        }
        for (past in recentPastTracks.takeLast(300)) {
            bloom.insertTrackId(normalizeCanonicalTrackId(past.id))
            bloom.insertSong(past.artists.firstOrNull()?.name.orEmpty(), past.title)
        }
        for (ex in excludeIds) {
            bloom.insertTrackId(ex)
        }
        return if (bloom.insertedKeys > 0) bloom.toBase64Url() else null
    }

    private fun buildNextRequest(
        coordinator: RemoteWaveCoordinator,
        mode: OurWaveMode,
        anchorTrack: FullTrackInfo?,
        likes: List<LikedTrackEntry>,
        excludedNormalized: Set<String>,
        recentPastTracks: List<FullTrackInfo>,
        sessionMood: OurWaveSessionSnapshot,
        batchSize: Int,
        now: Long,
        vectorMap: ArtistVectorMap?,
        aggTaste: AggregatedTasteModel,
        tasteArtists: List<RemoteTasteArtist>,
        suppression: RemoteSuppressionLists,
        recentArtists: List<String>,
        allowedSources: List<String>,
        preferSource: String,
        aiFilterMode: AiFilterMode,
        allowedAiIds: List<Int>,
        batchId: String,
    ): RemoteNextRequest {
        val excludeIds = excludedNormalized
            .asSequence()
            .filter { it.isNotBlank() && !it.startsWith("local:") && !it.startsWith("liked:") }
            .take(RecSysWaveClient.MAX_EXCLUDE_TRACK_IDS)
            .toList()
        val unplayableIds = deadTrackIdsStore
            ?.exportUnplayableIds(RecSysWaveClient.MAX_UNPLAYABLE_TRACK_IDS)
            .orEmpty()
            .mapNotNull { raw ->
                when {
                    raw.startsWith("yt:") -> raw
                    raw.all { it.isDigit() } && raw.isNotEmpty() -> "ym:$raw"
                    else -> null
                }
            }
        val bloomB64 = buildExcludeBloom(mode, likes, recentPastTracks, excludeIds)
        val remoteAnchor = if (mode == OurWaveMode.TRACK && anchorTrack != null) {
            val primaryArt = anchorTrack.artists.firstOrNull()
            RemoteAnchorTrack(
                trackId = normalizeCanonicalTrackId(anchorTrack.id).takeIf { it.isNotBlank() },
                yandexTrackId = RemoteWaveCoordinator.parseYandexTrackId(anchorTrack.id)
                    ?: anchorTrack.realId?.let(RemoteWaveCoordinator::parseYandexTrackId),
                ytVideoId = extractYouTubeVideoId(anchorTrack.id)
                    ?: anchorTrack.realId?.let(::extractYouTubeVideoId),
                artist = primaryArt?.name?.trim()?.takeIf { it.isNotEmpty() },
                yandexArtistId = primaryArt?.id?.takeIf { it > 0L && it <= Int.MAX_VALUE }?.toInt(),
                title = anchorTrack.title.trim().takeIf { it.isNotEmpty() },
            )
        } else {
            null
        }
        val effectiveEvents = syncActiveAnchorEvents(
            exportedEvents = coordinator.exportSessionEvents(now),
            sessionMood = sessionMood,
        )
        return RemoteNextRequest(
            sessionId = "w_${now / 3_600_000L}",
            requestId = batchId,
            clientBasisEpoch = vectorMap?.basisEpoch,
            mode = mode.name,
            anchorTrack = remoteAnchor,
            filters = RemoteNextFilters(),
            allowedSources = allowedSources,
            preferSource = preferSource,
            aiPolicy = RemoteWaveCoordinator.aiPolicyFor(aiFilterMode),
            allowedAiArtistIds = allowedAiIds,
            temperature = if (sessionMood.phase == WaveMoodPhase.EXPLORING) 0.45f else 0.30f,
            limit = maxOf(batchSize + REMOTE_ENRICH_HEADROOM, MIN_REMOTE_REQUEST_LIMIT)
                .coerceIn(1, RecSysWaveClient.MAX_NEXT_LIMIT),
            events = effectiveEvents,
            userSkipRate = aggTaste.userSkipRate,
            tasteArtists = tasteArtists,
            dislikedArtists = suppression.dislikedArtists,
            cooledArtists = suppression.cooledArtists,
            recentArtists = recentArtists,
            excludeTrackIds = excludeIds,
            excludeBloomB64 = bloomB64,
            unplayableTrackIds = unplayableIds,
            sessionPhase = sessionMood.phase.name,
            shiftRatio = sessionMood.shiftRatio,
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

    private fun rerankAndBuildTraces(
        coordinator: RemoteWaveCoordinator,
        filtered: List<FullTrackInfo>,
        remoteDtos: List<RemoteTrackDto>,
        mode: OurWaveMode,
        anchorTrack: FullTrackInfo?,
        profile: OurWaveTasteProfile,
        statsView: TrackPlayStatsView,
        sessionMood: OurWaveSessionSnapshot,
        recentArtists: List<String>,
        avoidFirstArtistKeys: Set<String>,
        batchSize: Int,
        now: Long,
        vectorMap: ArtistVectorMap?,
        aggTaste: AggregatedTasteModel,
        clusters: TasteClusterSnapshot,
        onlineSimilarityGraph: ArtistSimilarityGraph,
    ): Pair<List<FullTrackInfo>, List<WaveScoreTraceItem>> {
        val remoteDtoByTrackId = HashMap<String, RemoteTrackDto>(remoteDtos.size * 4).apply {
            for (dto in remoteDtos) {
                dto.yandexTrackId?.takeIf { it > 0L }?.let { put(normalizeCanonicalTrackId(it.toString()), dto) }
                dto.ytVideoId?.trim()?.takeIf { it.isNotEmpty() }?.let { put(normalizeCanonicalTrackId("yt:$it"), dto) }
            }
        }
        fun findRemoteDto(track: FullTrackInfo): RemoteTrackDto? =
            remoteDtoByTrackId[normalizeCanonicalTrackId(track.id)]
                ?: track.realId?.let { remoteDtoByTrackId[normalizeCanonicalTrackId(it)] }

        if (vectorMap == null) {
            val ordered = filtered.take(batchSize)
            val traces = ordered.mapIndexed { idx, track ->
                val dto = findRemoteDto(track)
                WaveScoreTraceItem(
                    id = track.id,
                    artist = track.artists.joinToString(", ") { it.name },
                    title = track.title,
                    genre = track.albums.firstOrNull()?.genre,
                    year = track.albums.firstOrNull()?.year,
                    originSeed = "remote_server",
                    isLiked = OurWaveRanker.trackTasteKeys(track).any { it in profile.likedKeys },
                    score = (ordered.size - idx).toFloat(),
                    reasonCode = dto?.reasonCode?.takeIf { it.isNotBlank() },
                    itemVerifyToken = dto?.itemVerifyToken,
                )
            }
            return ordered to traces
        }

        val repulsionRing = getSessionRepulsionRing() ?: SessionRepulsionRing()
        val timeCtx = LocalTimeContext.fromEpochMs(now, localTimezoneOffsetMs())
        val rankingCtx = MicroAiRankingContext.build(
            map = vectorMap,
            aggregated = aggTaste,
            clusters = clusters,
            sessionMood = sessionMood,
            repulsionRing = repulsionRing,
            similarityGraph = onlineSimilarityGraph,
            mode = mode,
            focusedArtist = null,
            recentArtistNames = recentArtists,
            timeContext = timeCtx,
            seedAnchorTracks = if (mode == OurWaveMode.TRACK) listOfNotNull(anchorTrack) else emptyList(),
            resolveTrackVector = coordinator::trackVectorFor,
        )
        val n = filtered.size
        val meanRank = (n - 1) / 2f
        val stdRank = if (n > 1) {
            var sumSq = 0f
            for (i in 0 until n) {
                val d = i - meanRank
                sumSq += d * d
            }
            sqrt(sumSq / n).coerceAtLeast(1e-3f)
        } else {
            1f
        }
        val activeAnchorArtistKeys = sessionMood.positiveAnchors
            .mapNotNull { it.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart)?.takeIf { n -> n.isNotEmpty() } }
            .toHashSet()
        val audioFeatures = getAudioFeaturesByTaste()
        val acousticTarget = OurWaveRanker.buildAcousticTarget(sessionMood, audioFeatures)
        val isPersonalExploring = mode == OurWaveMode.PERSONAL && sessionMood.phase == WaveMoodPhase.EXPLORING
        val scored = filtered.mapIndexed { idx, track ->
            val rawArt = track.artists.firstOrNull()?.name.orEmpty()
            val normArt = normalizeTrackTastePart(rawArt)
            val rawArtW = profile.artistWeights[normArt] ?: 0f
            val keys = OurWaveRanker.trackTasteKeys(track)
            val freshAdj = statsView.freshnessAdjustment(keys, now, isOffline = false)
            val isLiked = keys.any { it in profile.likedKeys }
            val isSoft = keys.any { it in profile.softLikedKeys }
            val isActiveAnchorArtist = normArt.isNotEmpty() && normArt in activeAnchorArtistKeys
            val candSlot = vectorMap.resolveTrackSlots(track.artists, rawArt)?.primarySlot ?: -1
            val familyId = if (candSlot >= 0) vectorMap.familyId(candSlot) else 0
            val bd = MicroAiRanker.scoreCandidate(
                track = track,
                context = rankingCtx,
                rawArtistWeight = rawArtW,
                freshnessAdjustment = freshAdj,
                isAnchorOrigin = false,
                isLiked = isLiked,
                isSoftLiked = isSoft,
            )
            val acousticOffset = if (acousticTarget != null) {
                OurWaveRanker.scoreAcousticAlignmentOrNull(keys, acousticTarget, audioFeatures)
            } else {
                null
            }
            val zRank = (meanRank - idx) / stdRank
            val negArtistPen = if (rawArtW <= -0.5f) -1.5f else 0f
            val coreTasteBonus = if (isPersonalExploring &&
                rawArtW >= EXPLORING_CORE_TASTE_WEIGHT &&
                normArt !in sessionMood.cooledArtists
            ) {
                EXPLORING_CORE_TASTE_BONUS
            } else {
                0f
            }
            val clientScore = REMOTE_RANK_WEIGHT * zRank +
                LOCAL_SCORE_WEIGHT * bd.logit.coerceIn(-4f, 4f) +
                (acousticOffset ?: 0f) +
                negArtistPen +
                coreTasteBonus
            val hardRejected = !isLiked && !isActiveAnchorArtist &&
                (bd.features[MicroAiWeightSpec.IDX_DISLIKE_SIM] >= HARD_REJECT_SIGNAL_THRESHOLD ||
                    bd.features[MicroAiWeightSpec.IDX_REPULSION_TWIN] >= HARD_REJECT_SIGNAL_THRESHOLD)
            val dto = findRemoteDto(track)
            ScoredRemoteTrack(
                track = track,
                clientScore = clientScore,
                localScore = bd.logit,
                familyId = familyId,
                isLiked = isLiked,
                isActiveAnchor = isActiveAnchorArtist,
                hardRejected = hardRejected,
                frozenFeatures = bd.features.map { v ->
                    val clean = if (v.isFinite()) v.coerceIn(-10f, 10f) else 0f
                    round4(clean)
                },
                priorScore = round4(bd.priorScore.coerceIn(-25f, 25f)),
                personalOffset = round4(bd.personalOffset.coerceIn(-25f, 25f)),
                acousticOffset = acousticOffset?.let { round4(it.coerceIn(-0.5f, 0.5f)) },
                reasonCode = dto?.reasonCode?.takeIf { it.isNotBlank() },
                itemVerifyToken = dto?.itemVerifyToken,
            )
        }

        val spaced = selectRerankedRemoteItems(
            scored = scored,
            phase = sessionMood.phase,
            mode = mode,
            batchSize = batchSize,
            scoreOf = { it.clientScore },
            localScoreOf = { it.localScore },
            isHardRejected = { it.hardRejected },
            isProtected = { it.isLiked || it.isActiveAnchor },
            primaryArtistKey = { item ->
                normalizeTrackTastePart(item.track.artists.firstOrNull()?.name.orEmpty())
            },
            familyIdOf = { it.familyId },
            avoidFirstArtistKeys = avoidFirstArtistKeys,
        )
        val orderedTracks = spaced.map { it.track }
        val traceItems = spaced.map { item ->
            WaveScoreTraceItem(
                id = item.track.id,
                artist = item.track.artists.joinToString(", ") { it.name },
                title = item.track.title,
                genre = item.track.albums.firstOrNull()?.genre,
                year = item.track.albums.firstOrNull()?.year,
                originSeed = "remote_server",
                isLiked = item.isLiked,
                score = item.clientScore,
                frozenFeatures = item.frozenFeatures,
                priorScore = item.priorScore,
                personalOffset = item.personalOffset,
                acousticOffset = item.acousticOffset,
                reasonCode = item.reasonCode,
                itemVerifyToken = item.itemVerifyToken,
            )
        }
        return orderedTracks to traceItems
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

    private fun round4(value: Float): Float = round(value * 10_000f) / 10_000f

    companion object {
        private const val REMOTE_ENRICH_HEADROOM = 10
        private const val MIN_REMOTE_REQUEST_LIMIT = 19
        internal const val REMOTE_RANK_WEIGHT = 0.65f
        internal const val LOCAL_SCORE_WEIGHT = 0.55f
        internal const val HARD_REJECT_SIGNAL_THRESHOLD = 0.85f
        internal const val LOCKED_TAIL_MIN_SCORE = -0.45f
        internal const val MIN_LOCKED_REMOTE_BATCH = 5
        internal const val EXPLORING_SESSION_COOLED_CAP = 28
        internal const val EXPLORING_TOTAL_COOLED_CAP = 76
        internal const val EXPLORING_DIVERSE_FAMILY_TOP_SLOTS = 6
        internal const val EXPLORING_CORE_TASTE_WEIGHT = 2.0f
        internal const val EXPLORING_CORE_TASTE_BONUS = 0.55f

        internal fun isPersistentlyRejectedArtist(
            negW: Float,
            posW: Float,
            isLikedArtist: Boolean,
        ): Boolean {
            val persistentRejection = negW >= 2.0f && negW > posW * 1.5f
            if (isLikedArtist) return persistentRejection
            val strictZeroListenSkip = negW >= 1.5f && posW <= 0.01f
            return strictZeroListenSkip || persistentRejection
        }

        internal fun buildRemoteTasteArtists(
            profile: OurWaveTasteProfile,
            likes: List<LikedTrackEntry>,
            aggTaste: AggregatedTasteModel,
            sessionMood: OurWaveSessionSnapshot,
            vectorMap: ArtistVectorMap?,
            limit: Int,
        ): List<RemoteTasteArtist> {
            val positiveAnchorArtistKeys = sessionMood.positiveAnchors
                .mapNotNull { it.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart)?.takeIf { n -> n.isNotEmpty() } }
                .toHashSet()
            val likedArtistKeys = HashSet<String>(likes.size * 2).apply {
                for (entry in likes) {
                    for (rawArt in entry.artist.split(",")) {
                        val norm = normalizeTrackTastePart(rawArt)
                        if (norm.isNotEmpty()) add(norm)
                    }
                }
            }
            return profile.artistWeights.entries
                .asSequence()
                .filter { (normName, w) ->
                    if (normName.isBlank() || w <= 0f) return@filter false
                    if (normName in positiveAnchorArtistKeys) return@filter true
                    val at = aggTaste.artistTaste[normName] ?: return@filter true
                    !isPersistentlyRejectedArtist(at.negW, at.posW, isLikedArtist = normName in likedArtistKeys)
                }
                .sortedByDescending { it.value }
                .take(limit)
                .map { (normName, w) ->
                    val slot = vectorMap?.findSlotByName(normName) ?: -1
                    val displayName = if (slot >= 0 && vectorMap != null) vectorMap.displayName(slot) else normName
                    val ymAid = if (slot >= 0 && vectorMap != null) {
                        vectorMap.ymArtistId(slot).takeIf { it > 0L && it <= Int.MAX_VALUE }?.toInt()
                    } else {
                        null
                    }
                    RemoteTasteArtist(
                        artist = displayName,
                        yandexArtistId = ymAid,
                        weight = w.coerceIn(0.1f, 10f),
                    )
                }
                .toList()
        }

        internal fun buildSuppressionLists(
            hiddenArtists: Set<String>,
            likes: List<LikedTrackEntry>,
            profile: OurWaveTasteProfile,
            aggTaste: AggregatedTasteModel,
            sessionMood: OurWaveSessionSnapshot,
            vectorMap: ArtistVectorMap?,
            repulsionRing: SessionRepulsionRing? = null,
        ): RemoteSuppressionLists {
            val positiveAnchorArtistKeys = sessionMood.positiveAnchors
                .mapNotNull { it.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart)?.takeIf { n -> n.isNotEmpty() } }
                .toHashSet()
            val likedArtistKeys = HashSet<String>(likes.size * 2).apply {
                for (entry in likes) {
                    for (rawArt in entry.artist.split(",")) {
                        val norm = normalizeTrackTastePart(rawArt)
                        if (norm.isNotEmpty()) add(norm)
                    }
                }
            }

            val dislikedSet = LinkedHashSet<String>(RecSysWaveClient.MAX_DISLIKED_ARTISTS)
            val dislikedLower = HashSet<String>(RecSysWaveClient.MAX_DISLIKED_ARTISTS * 2)
            fun addDislikedArtist(rawName: String, allowProtected: Boolean = false) {
                val trimmed = rawName.trim()
                if (trimmed.isEmpty() || dislikedSet.size >= RecSysWaveClient.MAX_DISLIKED_ARTISTS) return
                val norm = normalizeTrackTastePart(trimmed)
                if (!allowProtected && norm in positiveAnchorArtistKeys) return
                if (dislikedLower.add(trimmed.lowercase())) {
                    dislikedSet.add(trimmed)
                }
            }

            // Reserve disliked_artists for explicit hides and severe zero-listen rejections so
            // ordinary skips never suppress nearby scenes the user still wants.
            for (h in hiddenArtists) addDislikedArtist(h, allowProtected = true)
            val sortedArtistTasteNeg = aggTaste.artistTaste.entries
                .asSequence()
                .filter { it.key.isNotBlank() && it.value.negW >= 1.5f }
                .sortedByDescending { it.value.negW }
                .toList()
            for ((normName, at) in sortedArtistTasteNeg) {
                if (normName in likedArtistKeys) continue
                if (at.negW >= 4.0f && at.posW <= 0.01f) {
                    val display = vectorMap?.findSlotByName(normName)?.takeIf { it >= 0 }?.let { vectorMap.displayName(it) } ?: normName
                    addDislikedArtist(display)
                }
            }

            // Suppress session-skipped and chronically skipped exact artists via cooled_artists
            // without penalizing neighboring artists in the active scene.
            val sessionCooledCap = if (sessionMood.phase == WaveMoodPhase.EXPLORING) EXPLORING_SESSION_COOLED_CAP else 24
            val totalCooledCap = if (sessionMood.phase == WaveMoodPhase.EXPLORING) EXPLORING_TOTAL_COOLED_CAP else RecSysWaveClient.MAX_COOLED_ARTISTS
            val cooledSet = LinkedHashSet<String>(totalCooledCap)
            val cooledLower = HashSet<String>(totalCooledCap * 2)
            fun addCooledArtist(rawName: String, cap: Int = totalCooledCap) {
                if (cooledSet.size >= cap) return
                val trimmed = rawName.trim()
                val norm = normalizeTrackTastePart(trimmed)
                if (norm.isEmpty() || norm in positiveAnchorArtistKeys) return
                val display = vectorMap?.findSlotByName(norm)?.takeIf { it >= 0 }?.let { vectorMap.displayName(it) } ?: trimmed
                val key = display.lowercase()
                if (key !in dislikedLower && cooledLower.add(key)) {
                    cooledSet.add(display)
                }
            }
            for (cooled in sessionMood.cooledArtists) {
                addCooledArtist(cooled, cap = sessionCooledCap)
            }
            if (repulsionRing != null) {
                for (entry in repulsionRing.activeEntriesNewestFirst()) {
                    val name = when {
                        entry.slot >= 0 && vectorMap != null -> vectorMap.displayName(entry.slot)
                        else -> entry.artistKey
                    }
                    addCooledArtist(name, cap = sessionCooledCap)
                }
            }
            for ((normName, at) in sortedArtistTasteNeg) {
                if (cooledSet.size >= totalCooledCap) break
                val isLiked = normName in likedArtistKeys
                if (isPersistentlyRejectedArtist(at.negW, at.posW, isLikedArtist = isLiked)) {
                    addCooledArtist(normName)
                }
            }
            profile.artistWeights.entries
                .asSequence()
                .filter { it.key.isNotBlank() && it.value <= -1.2f }
                .sortedBy { it.value }
                .forEach { (normName, _) ->
                    if (cooledSet.size >= totalCooledCap) return@forEach
                    if (normName in likedArtistKeys) return@forEach
                    val existingPos = aggTaste.artistTaste[normName]?.posW ?: 0f
                    if (existingPos <= 0.05f) {
                        addCooledArtist(normName)
                    }
                }
            return RemoteSuppressionLists(
                dislikedArtists = dislikedSet.toList(),
                cooledArtists = cooledSet.toList(),
            )
        }

        internal fun <T> selectRerankedRemoteItems(
            scored: List<T>,
            phase: WaveMoodPhase,
            mode: OurWaveMode,
            batchSize: Int,
            scoreOf: (T) -> Float,
            localScoreOf: (T) -> Float,
            isHardRejected: (T) -> Boolean,
            isProtected: (T) -> Boolean,
            primaryArtistKey: (T) -> String,
            familyIdOf: (T) -> Int = { 0 },
            avoidFirstArtistKeys: Set<String> = emptySet(),
        ): List<T> {
            if (scored.isEmpty() || batchSize <= 0) return emptyList()
            val withoutRejected = scored.filterNot(isHardRejected).ifEmpty { scored }
            val sorted = withoutRejected.sortedByDescending(scoreOf)
            val trimmed = if (phase == WaveMoodPhase.LOCKED && mode != OurWaveMode.DISCOVER) {
                val minKeep = minOf(MIN_LOCKED_REMOTE_BATCH, batchSize, sorted.size)
                val maxPerArtist = lockedPerArtistCap(batchSize)
                val eligibleRaw = sorted.filter { item ->
                    isProtected(item) || localScoreOf(item) >= LOCKED_TAIL_MIN_SCORE
                }
                val cappedEligible = applyPerArtistCap(eligibleRaw, maxPerArtist, primaryArtistKey)
                if (cappedEligible.size >= minKeep) {
                    cappedEligible
                } else {
                    val cappedFallback = applyPerArtistCap(sorted, maxPerArtist, primaryArtistKey)
                    if (cappedFallback.size >= minKeep) cappedFallback.take(minKeep) else sorted.take(minKeep)
                }
            } else {
                sorted
            }
            if (phase == WaveMoodPhase.EXPLORING && mode == OurWaveMode.PERSONAL && trimmed.size > 2) {
                return diversifyExploringFront(
                    items = trimmed,
                    limit = batchSize,
                    primaryArtistKey = primaryArtistKey,
                    familyIdOf = familyIdOf,
                )
            }
            return spaceConsecutiveSameArtist(
                items = trimmed,
                limit = batchSize,
                primaryArtistKey = primaryArtistKey,
                avoidFirstArtistKeys = avoidFirstArtistKeys,
            )
        }

        internal fun lockedPerArtistCap(batchSize: Int): Int =
            maxOf(2, (batchSize * 3) / 7)

        private fun <T> applyPerArtistCap(
            items: List<T>,
            maxPerArtist: Int,
            primaryArtistKey: (T) -> String,
        ): List<T> {
            if (maxPerArtist <= 0 || items.size <= maxPerArtist) return items
            val counts = HashMap<String, Int>(items.size)
            val out = ArrayList<T>(items.size)
            for (item in items) {
                val key = primaryArtistKey(item)
                if (key.isEmpty()) {
                    out.add(item)
                    continue
                }
                val used = counts[key] ?: 0
                if (used < maxPerArtist) {
                    counts[key] = used + 1
                    out.add(item)
                }
            }
            return out
        }

        private fun <T> diversifyExploringFront(
            items: List<T>,
            limit: Int,
            primaryArtistKey: (T) -> String,
            familyIdOf: (T) -> Int,
        ): List<T> {
            val remaining = items.toMutableList()
            val result = ArrayList<T>(minOf(limit, items.size))
            val usedTopFamilies = HashSet<Int>(EXPLORING_DIVERSE_FAMILY_TOP_SLOTS * 2)
            val usedTopArtists = HashSet<String>(EXPLORING_DIVERSE_FAMILY_TOP_SLOTS * 2)
            var prevArtist = ""
            while (result.size < limit && remaining.isNotEmpty()) {
                val inFrontWindow = result.size < EXPLORING_DIVERSE_FAMILY_TOP_SLOTS
                val pickIdx = if (inFrontWindow) {
                    val distinctFamIdx = remaining.indexOfFirst { item ->
                        val art = primaryArtistKey(item)
                        val fam = familyIdOf(item)
                        (art.isEmpty() || art !in usedTopArtists) &&
                            (fam > 0 && fam !in usedTopFamilies)
                    }
                    if (distinctFamIdx >= 0) {
                        distinctFamIdx
                    } else {
                        val distinctArtIdx = remaining.indexOfFirst { item ->
                            val art = primaryArtistKey(item)
                            art.isEmpty() || art !in usedTopArtists
                        }
                        if (distinctArtIdx >= 0) distinctArtIdx else 0
                    }
                } else if (prevArtist.isEmpty()) {
                    0
                } else {
                    val altIdx = remaining.indexOfFirst { item ->
                        val k = primaryArtistKey(item)
                        k.isEmpty() || k != prevArtist
                    }
                    if (altIdx >= 0) altIdx else 0
                }
                val picked = remaining.removeAt(pickIdx)
                result.add(picked)
                prevArtist = primaryArtistKey(picked)
                if (inFrontWindow) {
                    if (prevArtist.isNotEmpty()) usedTopArtists.add(prevArtist)
                    val fam = familyIdOf(picked)
                    if (fam > 0) usedTopFamilies.add(fam)
                }
            }
            return result
        }

        internal fun syncActiveAnchorEvents(
            exportedEvents: List<RemotePlaybackEvent>,
            sessionMood: OurWaveSessionSnapshot,
        ): List<RemotePlaybackEvent> {
            if (sessionMood.phase == WaveMoodPhase.EXPLORING || sessionMood.positiveAnchors.isEmpty()) {
                return exportedEvents
            }
            val primaryAnchor = sessionMood.positiveAnchors.first()

            fun isPositiveEvent(ev: RemotePlaybackEvent): Boolean =
                !ev.disliked && !ev.notInMood && (ev.manualPick || ev.endReason == "NATURAL_END" || ev.liked)

            fun matchesAnchor(ev: RemotePlaybackEvent, anc: FullTrackInfo): Boolean {
                val ancId = normalizeCanonicalTrackId(anc.id)
                val ancArtist = anc.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart).orEmpty()
                val evId = ev.trackId?.let(::normalizeCanonicalTrackId).orEmpty()
                val evYm = ev.yandexTrackId?.takeIf { it > 0L }?.toString().orEmpty()
                if (ancId.isNotEmpty() && !ancId.startsWith("scene:")) {
                    if (evId == ancId || (evYm.isNotEmpty() && (ancId == evYm || ancId == "ym:$evYm"))) {
                        return true
                    }
                    if (evId.isNotEmpty() || evYm.isNotEmpty()) return false
                }
                val evArtist = ev.artist?.let(::normalizeTrackTastePart).orEmpty()
                return ancArtist.isNotEmpty() && evArtist == ancArtist
            }

            fun toSyntheticEvent(anc: FullTrackInfo, tsAgoSec: Long): RemotePlaybackEvent {
                val primaryArt = anc.artists.firstOrNull()
                return RemotePlaybackEvent(
                    trackId = normalizeCanonicalTrackId(anc.id).takeIf { it.isNotBlank() && !it.startsWith("scene:") },
                    yandexTrackId = RemoteWaveCoordinator.parseYandexTrackId(anc.id)
                        ?: anc.realId?.let(RemoteWaveCoordinator::parseYandexTrackId),
                    ytVideoId = extractYouTubeVideoId(anc.id)
                        ?: anc.realId?.let(::extractYouTubeVideoId),
                    artist = primaryArt?.name?.trim()?.takeIf { it.isNotEmpty() },
                    yandexArtistId = primaryArt?.id?.takeIf { it > 0L && it <= Int.MAX_VALUE }?.toInt(),
                    title = anc.title.trim().takeIf { it.isNotEmpty() && !anc.id.startsWith("scene:") },
                    endReason = "NATURAL_END",
                    isForeground = true,
                    actualListenedMs = anc.durationMs.takeIf { it > 0L } ?: 210_000L,
                    durationMs = anc.durationMs.takeIf { it > 0L } ?: 210_000L,
                    manualPick = true,
                    phase = sessionMood.phase.name,
                    tsAgoSec = tsAgoSec,
                )
            }

            if (sessionMood.phase == WaveMoodPhase.LOCKED) {
                val primaryPresent = exportedEvents.any { ev ->
                    isPositiveEvent(ev) && matchesAnchor(ev, primaryAnchor)
                }
                val lastPositive = exportedEvents.lastOrNull(::isPositiveEvent)
                val lastMatchesActiveAnchor = lastPositive != null &&
                    sessionMood.positiveAnchors.any { anc -> matchesAnchor(lastPositive, anc) }
                if (primaryPresent && lastMatchesActiveAnchor) {
                    return exportedEvents
                }
                // Append newly locked or mid-track anchor at the tail so the latest positive event
                // matches the current active mood instead of an older completed track.
                val synth = toSyntheticEvent(primaryAnchor, tsAgoSec = 0L)
                return (exportedEvents + synth).takeLast(RecSysWaveClient.MAX_EVENTS)
            }

            val anchorKeys = sessionMood.positiveAnchors
                .mapNotNull { it.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart)?.takeIf { n -> n.isNotEmpty() } }
                .toHashSet()
            val hasAnyPositiveAnchor = exportedEvents.any { ev ->
                isPositiveEvent(ev) && ev.artist?.let(::normalizeTrackTastePart).orEmpty() in anchorKeys
            }
            if (hasAnyPositiveAnchor) return exportedEvents
            val oldestTs = exportedEvents.firstOrNull()?.tsAgoSec ?: 0L
            val syntheticAnchors = sessionMood.positiveAnchors.take(2).mapIndexed { idx, anc ->
                toSyntheticEvent(anc, tsAgoSec = oldestTs + (idx + 1) * 30L)
            }
            return (syntheticAnchors + exportedEvents).takeLast(RecSysWaveClient.MAX_EVENTS)
        }

        internal fun <T> spaceConsecutiveSameArtist(
            items: List<T>,
            limit: Int,
            primaryArtistKey: (T) -> String,
            avoidFirstArtistKeys: Set<String> = emptySet(),
        ): List<T> {
            if (items.size <= 1 || limit <= 0) return items.take(limit.coerceAtLeast(0))
            val remaining = items.toMutableList()
            val result = ArrayList<T>(minOf(limit, items.size))
            var prevArtist = ""
            while (result.size < limit && remaining.isNotEmpty()) {
                val pickIdx = if (prevArtist.isEmpty()) {
                    if (avoidFirstArtistKeys.isNotEmpty()) {
                        val nonRecentIdx = remaining.indexOfFirst { item ->
                            val k = primaryArtistKey(item)
                            k.isEmpty() || k !in avoidFirstArtistKeys
                        }
                        if (nonRecentIdx >= 0) nonRecentIdx else 0
                    } else {
                        0
                    }
                } else {
                    val altIdx = remaining.indexOfFirst { item ->
                        val k = primaryArtistKey(item)
                        k.isEmpty() || k != prevArtist
                    }
                    if (altIdx >= 0) altIdx else 0
                }
                val picked = remaining.removeAt(pickIdx)
                result.add(picked)
                prevArtist = primaryArtistKey(picked)
            }
            return result
        }
    }
}
