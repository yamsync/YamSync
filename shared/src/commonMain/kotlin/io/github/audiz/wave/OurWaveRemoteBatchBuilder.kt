package io.github.audiz.wave

import io.github.audiz.DispatcherIO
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
import io.github.audiz.util.AppLogger
import io.github.audiz.wave.microai.ArtistCatalogGateway
import io.github.audiz.wave.microai.ArtistVectorMap
import io.github.audiz.wave.microai.DeadTrackIdsStore
import io.github.audiz.wave.microai.LocalTimeContext
import io.github.audiz.wave.microai.MicroAiCrdt
import io.github.audiz.wave.microai.MicroAiRanker
import io.github.audiz.wave.microai.MicroAiRankingContext
import io.github.audiz.wave.microai.MicroAiWeightSpec
import io.github.audiz.wave.microai.SessionRepulsionRing
import io.github.audiz.wave.microai.TasteModelStore
import io.github.audiz.wave.remote.ExcludeBloomEncoder
import io.github.audiz.wave.remote.RecSysWaveClient
import io.github.audiz.wave.remote.RemoteAnchorTrack
import io.github.audiz.wave.remote.RemoteNextFilters
import io.github.audiz.wave.remote.RemoteNextRequest
import io.github.audiz.wave.remote.RemotePlaybackEvent
import io.github.audiz.wave.remote.RemoteTasteArtist
import io.github.audiz.wave.remote.RemoteWaveCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

internal class OurWaveRemoteBatchBuilder(
    private val catalogGateway: ArtistCatalogGateway,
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
        sbAssignment: io.github.audiz.wave.microai.SwitchbackAssignment?,
        abTestEnabled: Boolean? = null,
    ): OurWaveBatchResult? {
        val allowedSources = buildList {
            if (allowYm) add("yandex")
            if (youtubeAvailable) add("youtube")
        }
        if (allowedSources.isEmpty()) return null

        val preferSource = if (allowYm) "yandex" else "youtube"
        val hiddenArtists = getHiddenArtists()
        val aggTaste = tasteModelStore?.snapshotAggregated() ?: MicroAiCrdt.aggregate(emptyMap())
        val clusters = if (vectorMap != null) {
            tasteModelStore?.clustersFor(
                map = vectorMap,
                likesVersion = getLikedTracksVersion(),
                getLikes = { likes },
                hiddenVersion = getHiddenArtistsVersion(),
                getHiddenArtists = { hiddenArtists },
            ) ?: MicroAiCrdt.rebuildClusters(vectorMap, aggTaste, likes, hiddenArtists, now)
        } else {
            io.github.audiz.wave.microai.TasteClusterSnapshot.EMPTY
        }

        val tasteArtists = buildRemoteTasteArtists(profile, vectorMap, RecSysWaveClient.MAX_TASTE_ARTISTS)
        val clusterAnchors = if (vectorMap != null) {
            clusters.clusters.take(12).map { cl ->
                val ymAid = vectorMap.ymArtistId(cl.medoidSlot).takeIf { it > 0L && it <= Int.MAX_VALUE }?.toInt()
                RemoteTasteArtist(
                    artist = vectorMap.displayName(cl.medoidSlot),
                    yandexArtistId = ymAid,
                    weight = cl.weight.coerceIn(0.5f, 10f),
                )
            }
        } else {
            emptyList()
        }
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
        val dislikedList = dislikedSet.toList()

        // Suppress session-skipped and chronically skipped exact artists via cooled_artists
        // without penalizing neighboring artists in the active scene.
        val sessionCooledCap = if (sessionMood.phase == WaveMoodPhase.EXPLORING) 12 else 20
        val totalCooledCap = if (sessionMood.phase == WaveMoodPhase.EXPLORING) 48 else RecSysWaveClient.MAX_COOLED_ARTISTS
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
        for ((normName, at) in sortedArtistTasteNeg) {
            if (cooledSet.size >= totalCooledCap) break
            if (normName in likedArtistKeys) continue
            val strictZeroListenSkip = at.negW >= 1.5f && at.posW <= 0.01f
            val persistentRejection = at.negW >= 2.75f && at.negW >= at.posW * 1.8f
            if (strictZeroListenSkip || persistentRejection) {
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
        val cooledList = cooledSet.toList()
        val recentArtists = recentPastTracks
            .takeLast(6)
            .mapNotNull { it.artists.firstOrNull()?.name?.trim()?.takeIf { n -> n.isNotEmpty() } }
            .distinct()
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

        val loopExcludedEntries = getLoopProtectionExcludedEntries()
        val bloomB64 = if (mode == OurWaveMode.DISCOVER || loopExcludedEntries.isNotEmpty()) {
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
            if (bloom.insertedKeys > 0) bloom.toBase64Url() else null
        } else {
            null
        }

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

        val exportedEvents = coordinator.exportSessionEvents(now)
        val effectiveEvents = syncActiveAnchorEvents(
            exportedEvents = exportedEvents,
            sessionMood = sessionMood,
        )

        val batchId = nextBatchId(now)
        val aiFilterMode = getAiFilterMode()
        val allowedAiIds = getAllowedAiArtistIds().take(100)
        val req = RemoteNextRequest(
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
            limit = (batchSize + REMOTE_ENRICH_HEADROOM).coerceIn(1, RecSysWaveClient.MAX_NEXT_LIMIT),
            events = effectiveEvents,
            userSkipRate = aggTaste.userSkipRate,
            tasteArtists = tasteArtists,
            dislikedArtists = dislikedList,
            cooledArtists = cooledList,
            recentArtists = recentArtists,
            excludeTrackIds = excludeIds,
            excludeBloomB64 = bloomB64,
            unplayableTrackIds = unplayableIds,
            sessionPhase = sessionMood.phase.name,
            shiftRatio = sessionMood.shiftRatio,
        )

        var triggerAssetUpdate = false
        val isDead: (String) -> Boolean = { id -> deadTrackIdsStore?.isDead(id) == true }
        val responsePair = coordinator.requestNextBatch(
            request = req,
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
        val filteredBase = filterBatchCandidates(
            rawTracks,
            excludedNormalized,
            excludedTasteKeys,
            profile.likedKeys,
            true,
            true,
            true,
            allowYm,
            youtubeAvailable,
        )
        val filtered = if (mode == OurWaveMode.DISCOVER) {
            filteredBase.filterNot { track ->
                OurWaveRanker.trackTasteKeys(track).any { it in profile.likedKeys }
            }.ifEmpty { filteredBase }
        } else {
            filteredBase
        }
        if (filtered.isEmpty()) return null

        val remoteDtoByTrackId = HashMap<String, io.github.audiz.wave.remote.RemoteTrackDto>(
            responsePair.second.tracks.size * 4,
        ).apply {
            for (dto in responsePair.second.tracks) {
                dto.yandexTrackId?.takeIf { it > 0L }?.let { put(normalizeCanonicalTrackId(it.toString()), dto) }
                dto.ytVideoId?.trim()?.takeIf { it.isNotEmpty() }?.let { put(normalizeCanonicalTrackId("yt:$it"), dto) }
            }
        }
        fun findRemoteDto(track: FullTrackInfo): io.github.audiz.wave.remote.RemoteTrackDto? =
            remoteDtoByTrackId[normalizeCanonicalTrackId(track.id)]
                ?: track.realId?.let { remoteDtoByTrackId[normalizeCanonicalTrackId(it)] }

        val orderedTracks: List<FullTrackInfo>
        val traceItems: List<WaveScoreTraceItem>
        if (vectorMap != null) {
            val repulsionRing = getSessionRepulsionRing() ?: SessionRepulsionRing()
            val timeCtx = LocalTimeContext.fromEpochMs(now, localTimezoneOffsetMs())
            val microAiCtx = MicroAiRankingContext.build(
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
                kotlin.math.sqrt(sumSq / n).coerceAtLeast(1e-3f)
            } else {
                1f
            }
            val audioFeatures = getAudioFeaturesByTaste()
            val acousticTarget = OurWaveRanker.buildAcousticTarget(sessionMood, audioFeatures)
            data class ScoredRemoteTrack(
                val track: FullTrackInfo,
                val clientScore: Float,
                val isLiked: Boolean,
                val frozenFeatures: List<Float>,
                val priorScore: Float,
                val personalOffset: Float,
                val acousticOffset: Float?,
                val reasonCode: String?,
                val itemVerifyToken: ULong?,
            )
            val scored = filtered.mapIndexed { idx, track ->
                val rawArt = track.artists.firstOrNull()?.name.orEmpty()
                val normArt = normalizeTrackTastePart(rawArt)
                val rawArtW = profile.artistWeights[normArt] ?: 0f
                val keys = OurWaveRanker.trackTasteKeys(track)
                val freshAdj = statsView.freshnessAdjustment(keys, now, isOffline = false)
                val isLiked = keys.any { it in profile.likedKeys }
                val isSoft = keys.any { it in profile.softLikedKeys }
                val bd = MicroAiRanker.scoreCandidate(
                    track = track,
                    context = microAiCtx,
                    rawArtistWeight = rawArtW,
                    freshnessAdjustment = freshAdj,
                    isAnchorOrigin = false,
                    isLiked = isLiked,
                    isSoftLiked = isSoft,
                )
                var deltaDot = 0f
                for (k in 0 until MicroAiWeightSpec.FEATURE_COUNT) {
                    deltaDot += aggTaste.deltaWeights[k] * bd.features[k]
                }
                val acousticOffset = if (acousticTarget != null) {
                    OurWaveRanker.scoreAcousticAlignmentOrNull(keys, acousticTarget, audioFeatures)
                } else {
                    null
                }
                val acousticAdj = acousticOffset ?: 0f
                val zRank = (meanRank - idx) / stdRank
                val negArtistPen = if (rawArtW <= -0.5f) -1.5f else 0f
                val clientScore = zRank +
                    0.35f * deltaDot.coerceIn(-4f, 4f) +
                    0.50f * bd.tasteDirAdj +
                    0.25f * freshAdj.coerceIn(-2f, 2f) +
                    acousticAdj +
                    negArtistPen
                val dto = findRemoteDto(track)
                ScoredRemoteTrack(
                    track = track,
                    clientScore = clientScore,
                    isLiked = isLiked,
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
            }.sortedByDescending { it.clientScore }
            val spaced = spaceConsecutiveSameArtist(
                items = scored,
                limit = batchSize,
                primaryArtistKey = { item ->
                    normalizeTrackTastePart(item.track.artists.firstOrNull()?.name.orEmpty())
                },
            )

            orderedTracks = spaced.map { it.track }
            traceItems = spaced.map { item ->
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
        } else {
            orderedTracks = filtered.take(batchSize)
            traceItems = orderedTracks.mapIndexed { idx, track ->
                val dto = findRemoteDto(track)
                WaveScoreTraceItem(
                    id = track.id,
                    artist = track.artists.joinToString(", ") { it.name },
                    title = track.title,
                    genre = track.albums.firstOrNull()?.genre,
                    year = track.albums.firstOrNull()?.year,
                    originSeed = "remote_server",
                    isLiked = OurWaveRanker.trackTasteKeys(track).any { it in profile.likedKeys },
                    score = (orderedTracks.size - idx).toFloat(),
                    reasonCode = dto?.reasonCode?.takeIf { it.isNotBlank() },
                    itemVerifyToken = dto?.itemVerifyToken,
                )
            }
        }

        val traceItemsByTrackId = HashMap<String, WaveScoreTraceItem>(traceItems.size * 2).apply {
            for (item in traceItems) {
                put(normalizeCanonicalTrackId(item.id), item)
            }
        }
        // Assign per-artist origin keys rather than one shared "remote_server" key so skipping 2 tracks
        // from different artists never triggers dropOriginSeedFromTail and wipes the entire remaining queue.
        val origins = HashMap<String, String>(orderedTracks.size * 2).apply {
            for (t in orderedTracks) {
                val artNorm = normalizeTrackTastePart(t.artists.firstOrNull()?.name.orEmpty())
                if (artNorm.isNotEmpty()) {
                    put(normalizeCanonicalTrackId(t.id), "remote:art:$artNorm")
                }
            }
        }
        traceLogger?.recordBatch(
            WaveBatchTrace(
                ts = now,
                batchId = batchId,
                mode = mode.name,
                source = WaveEngineSource.OUR_SERVER.name,
                isFallback = false,
                fallbackReason = null,
                phase = sessionMood.phase.name,
                moodConfidence = kotlin.math.round(sessionMood.moodConfidence * 100f) / 100f,
                seedTracks = listOf("remote_v${responsePair.second.modelVersion}"),
                positiveAnchors = sessionMood.positiveAnchors.map { formatTraceTrack(it) },
                cooledArtists = sessionMood.cooledArtists.toList(),
                lockedGenres = sessionMood.lockedGenres.toList(),
                cooledGenres = sessionMood.cooledGenres.toList(),
                poolSize = rawTracks.size,
                abTest = abTestEnabled,
                switchbackExp = sbAssignment?.experimentName,
                switchbackArm = sbAssignment?.arm?.id,
                switchbackBlockId = sbAssignment?.blockId,
                shiftRatio = kotlin.math.round(sessionMood.shiftRatio * 100f) / 100f,
                picked = traceItems,
            )
        )

        coordinator.scheduleBackgroundMaintenance(
            vectorMap = vectorMap,
            tasteArtists = tasteArtists,
            clusterAnchors = clusterAnchors,
            dislikedArtists = dislikedList,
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

    private fun round4(value: Float): Float = kotlin.math.round(value * 10_000f) / 10_000f

    private fun buildRemoteTasteArtists(
        profile: OurWaveTasteProfile,
        vectorMap: ArtistVectorMap?,
        limit: Int,
    ): List<RemoteTasteArtist> {
        return profile.artistWeights.entries
            .asSequence()
            .filter { it.key.isNotBlank() && it.value > 0f }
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

    internal suspend fun enrichRemoteServerTracks(
        rawTracks: List<FullTrackInfo>,
        allowYandex: Boolean,
        allowYouTube: Boolean,
    ): List<FullTrackInfo> {
        if (rawTracks.isEmpty() || !allowYandex) return rawTracks
        val ymIds = ArrayList<String>(rawTracks.size)
        for (track in rawTracks) {
            val ymId = RemoteWaveCoordinator.parseYandexTrackId(track.id) ?: continue
            ymIds.add(ymId.toString())
        }
        if (ymIds.isEmpty()) return rawTracks

        val details = try {
            withContext(DispatcherIO) {
                catalogGateway.fetchYandexTracksDetails(ymIds.distinct())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLogger.w(TAG, "Не удалось обогатить метаданные пачки (${ymIds.size} шт): ${e.message}")
            return rawTracks
        }
        if (details.isEmpty()) return rawTracks

        val detailsByNumericId = HashMap<String, FullTrackInfo>(details.size * 2)
        for (item in details) {
            val num = item.id.substringBefore(':').trim()
            if (num.isNotEmpty()) detailsByNumericId[num] = item
        }

        val enriched = ArrayList<FullTrackInfo>(rawTracks.size)
        for (raw in rawTracks) {
            val ymId = RemoteWaveCoordinator.parseYandexTrackId(raw.id)?.toString()
            if (ymId == null) {
                enriched.add(raw)
                continue
            }
            val detail = detailsByNumericId[ymId]
            if (detail != null && detail.available) {
                val backup = raw.realId?.takeIf { allowYouTube && it.startsWith("yt:") }
                val mergedAlbums = if (detail.albums.isNotEmpty()) {
                    val primary = detail.albums.first()
                    val fallbackAlb = raw.albums.firstOrNull()
                    val mergedPrimary = primary.copy(
                        year = primary.year ?: fallbackAlb?.year,
                        genre = primary.genre?.takeIf { it.isNotBlank() } ?: fallbackAlb?.genre,
                    )
                    listOf(mergedPrimary) + detail.albums.drop(1)
                } else {
                    raw.albums
                }
                enriched.add(
                    detail.copy(
                        realId = backup ?: detail.realId,
                        albums = mergedAlbums,
                        durationMs = detail.durationMs.takeIf { it > 0L } ?: raw.durationMs,
                    )
                )
            } else {
                // Region-locked or removed on Yandex: mark dead and fall back to YouTube backup if enabled.
                deadTrackIdsStore?.markDead(ymId, reason = "region_unavailable")
                val ytBackup = raw.realId?.takeIf { allowYouTube && it.startsWith("yt:") }
                if (ytBackup != null) {
                    enriched.add(raw.copy(id = ytBackup, realId = null))
                }
            }
        }
        return enriched
    }


    companion object {
        private const val TAG = "OurWaveRemote"
        private const val REMOTE_ENRICH_HEADROOM = 8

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
        ): List<T> {
            if (items.size <= 2 || limit <= 1) return items.take(limit)
            val remaining = items.toMutableList()
            val result = ArrayList<T>(minOf(limit, items.size))
            var prevArtist = ""
            while (result.size < limit && remaining.isNotEmpty()) {
                val pickIdx = if (prevArtist.isEmpty()) {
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
            }
            return result
        }
    }
}
