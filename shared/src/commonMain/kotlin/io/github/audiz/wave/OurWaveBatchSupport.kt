package io.github.audiz.wave

import io.github.audiz.dsp.TrackAudioFeatures
import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.generateRandomSessionToken
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.localTimezoneOffsetMs
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.TrackPlayStatsView
import io.github.audiz.wave.microai.AggregatedTasteModel
import io.github.audiz.wave.microai.ArtistVectorMap
import io.github.audiz.wave.microai.DeadTrackIdsStore
import io.github.audiz.wave.microai.LocalTimeContext
import io.github.audiz.wave.microai.MicroAiRankingContext
import io.github.audiz.wave.microai.MicroAiTextClassifier
import io.github.audiz.wave.microai.SessionRepulsionRing
import io.github.audiz.wave.microai.TasteClusterSnapshot
import io.github.audiz.wave.microai.WaveRankerExperimentMode
import kotlin.math.round

internal class OurWaveCandidateFilter(
    private val deadTrackIdsStore: DeadTrackIdsStore?,
    private val isTrackDisliked: (FullTrackInfo) -> Boolean,
    private val shouldSkipTrack: (FullTrackInfo) -> Boolean,
    private val isRecentRepeat: (FullTrackInfo) -> Boolean,
) {
    fun filter(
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
                OurWaveEngine.sanitizeTrackForAllowedSources(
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
                MicroAiTextClassifier.isWinterHolidayTrack(track)
            ) continue
            if (!seenIds.add(normId)) continue
            val primaryKey = keys.firstOrNull() ?: normId
            if (!seenTaste.add(primaryKey)) continue
            deduped.add(track)
        }
        return deduped
    }
}

internal object OurWaveBatchSupport {
    const val DEFAULT_EXPLORATION_EPSILON = 0.05f

    fun newBatchId(now: Long): String = "b_${now}_${generateRandomSessionToken().take(6)}"

    fun formatTraceTrack(track: FullTrackInfo): String {
        val artist = track.artists.firstOrNull()?.name?.trim().orEmpty()
        return if (artist.isNotEmpty()) "$artist — ${track.title}" else track.title
    }

    fun rankPool(
        candidates: List<FullTrackInfo>,
        profile: OurWaveTasteProfile,
        mode: OurWaveMode,
        limit: Int,
        recentArtistNames: List<String>,
        sessionMood: OurWaveSessionSnapshot,
        similarityGraph: ArtistSimilarityGraph,
        originSeedsByTrackId: Map<String, String> = emptyMap(),
        anchorOriginSeedKeys: Set<String> = emptySet(),
        startsAfterFamiliar: Boolean = false,
        lastPlayedAtByTasteKey: Map<String, Long> = emptyMap(),
        trackStats: TrackPlayStatsView = TrackPlayStatsView.EMPTY,
        nowMs: Long,
        audioFeaturesByTaste: Map<String, TrackAudioFeatures> = emptyMap(),
        vectorMap: ArtistVectorMap? = null,
        useModelRanker: Boolean = false,
        aggregatedTaste: AggregatedTasteModel? = null,
        clusters: TasteClusterSnapshot? = null,
        repulsionRing: SessionRepulsionRing? = null,
        seedAnchorTracks: List<FullTrackInfo> = emptyList(),
        resolveTrackVector: ((String) -> FloatArray?)? = null,
        experimentLabel: String = "local_v1",
        fallbackExperimentMode: WaveRankerExperimentMode = WaveRankerExperimentMode.TEAM_DRAFT_INTERLEAVING,
        minArtistSpacingOverride: Int? = null,
        hookSourcesByTrackId: Map<String, String> = emptyMap(),
        shiftHookIds: Set<String> = emptySet(),
        diversityMode: WaveDiversityMode = WaveDiversityMode.AUTO,
        extraTrackScoreOffset: ((FullTrackInfo) -> Float)? = null,
    ): OurWaveRanker.RankedWaveResult {
        val activeFamilyId = if (vectorMap != null) {
            val seedTrack = seedAnchorTracks.firstOrNull() ?: sessionMood.positiveAnchors.firstOrNull()
            val slot = seedTrack?.let { t ->
                val rawArtist = t.artists.firstOrNull()?.name.orEmpty()
                vectorMap.resolveTrackSlots(t.artists, rawArtist)?.primarySlot
            } ?: -1
            if (slot >= 0) vectorMap.familyId(slot) else 0
        } else {
            0
        }
        val learnedDiversityPref = aggregatedTaste?.resolvedDiversityPreference(activeFamilyId)
        val anchorArtistKeys = buildSet {
            for (t in seedAnchorTracks) {
                val key = normalizeTrackTastePart(t.artists.firstOrNull()?.name.orEmpty())
                if (key.isNotEmpty()) add(key)
            }
            for (t in sessionMood.positiveAnchors) {
                val key = normalizeTrackTastePart(t.artists.firstOrNull()?.name.orEmpty())
                if (key.isNotEmpty()) add(key)
            }
        }
        val effectiveDiversity = OurWaveRanker.resolveEffectiveDiversity(
            diversityMode = diversityMode,
            learnedPref = learnedDiversityPref,
            candidates = candidates,
            anchorArtistKeys = anchorArtistKeys,
        )
        val explorationEpsilon = when (diversityMode) {
            WaveDiversityMode.FOCUSED -> 0.02f
            WaveDiversityMode.WIDE -> 0.16f
            WaveDiversityMode.AUTO -> when {
                effectiveDiversity >= 0.70f -> 0.12f
                effectiveDiversity <= 0.30f -> 0.02f
                else -> DEFAULT_EXPLORATION_EPSILON
            }
        }
        if (useModelRanker &&
            vectorMap != null &&
            aggregatedTaste != null &&
            clusters != null &&
            repulsionRing != null
        ) {
            val timeCtx = LocalTimeContext.fromEpochMs(nowMs, localTimezoneOffsetMs())
            val rankingCtx = MicroAiRankingContext.build(
                map = vectorMap,
                aggregated = aggregatedTaste,
                clusters = clusters,
                sessionMood = sessionMood,
                repulsionRing = repulsionRing,
                similarityGraph = similarityGraph,
                mode = mode,
                focusedArtist = null,
                recentArtistNames = recentArtistNames,
                timeContext = timeCtx,
                seedAnchorTracks = seedAnchorTracks,
                resolveTrackVector = resolveTrackVector,
            )
            return OurWaveRanker.rankAndDiversifyWithMicroAi(
                candidates = candidates,
                profile = profile,
                rankingContext = rankingCtx,
                mode = mode,
                limit = limit,
                recentArtistNames = recentArtistNames,
                sessionMood = sessionMood,
                originSeedsByTrackId = originSeedsByTrackId,
                anchorOriginSeedKeys = anchorOriginSeedKeys,
                startsAfterFamiliar = startsAfterFamiliar,
                lastPlayedAtByTasteKey = lastPlayedAtByTasteKey,
                trackStats = trackStats,
                focusedArtist = null,
                nowMs = nowMs,
                explorationEpsilon = explorationEpsilon,
                experimentLabel = experimentLabel,
                minArtistSpacingOverride = minArtistSpacingOverride,
                hookSourcesByTrackId = hookSourcesByTrackId,
                shiftHookIds = shiftHookIds,
                audioFeaturesByTaste = audioFeaturesByTaste,
                effectiveDiversity = effectiveDiversity,
                extraTrackScoreOffset = extraTrackScoreOffset,
            )
        }
        return OurWaveRanker.rankAndDiversifyDetailed(
            candidates = candidates,
            profile = profile,
            mode = mode,
            limit = limit,
            recentArtistNames = recentArtistNames,
            sessionMood = sessionMood,
            originSeedsByTrackId = originSeedsByTrackId,
            anchorOriginSeedKeys = anchorOriginSeedKeys,
            startsAfterFamiliar = startsAfterFamiliar,
            similarityGraph = similarityGraph,
            lastPlayedAtByTasteKey = lastPlayedAtByTasteKey,
            trackStats = trackStats,
            focusedArtist = null,
            nowMs = nowMs,
            explorationEpsilon = explorationEpsilon,
            artistVectorMap = vectorMap,
            experimentMode = fallbackExperimentMode,
            audioFeaturesByTaste = audioFeaturesByTaste,
            effectiveDiversity = effectiveDiversity,
            extraTrackScoreOffset = extraTrackScoreOffset,
        )
    }

    fun finalizeAndRecordBatch(
        traceLogger: OurWaveTraceLogger?,
        mode: OurWaveMode,
        effectiveSource: WaveEngineSource,
        finalTracks: List<FullTrackInfo>,
        origins: Map<String, String>,
        anchorOriginKeys: Set<String>,
        traceItems: List<WaveScoreTraceItem>,
        topPoolCandidates: List<WaveMlPoolItem>,
        poolSize: Int,
        explorationEpsilon: Float,
        experimentName: String?,
        sessionMood: OurWaveSessionSnapshot,
        now: Long,
        seedTracksForTrace: List<String> = emptyList(),
        isFallback: Boolean = false,
        fallbackReason: String? = null,
        abTestEnabled: Boolean? = null,
        experimentGroup: String? = null,
        experimentArm: String? = null,
        experimentBlockId: String? = null,
        exploredClusterKeys: Set<String> = emptySet(),
        totalAvailableClusters: Int = 0,
        includeShiftRatioInTrace: Boolean = false,
    ): OurWaveBatchResult {
        val batchId = newBatchId(now)
        val roundedMoodConfidence = round(sessionMood.moodConfidence * 100f) / 100f
        val roundedShiftRatio = if (includeShiftRatioInTrace) round(sessionMood.shiftRatio * 100f) / 100f else 0f
        traceLogger?.recordBatch(
            WaveBatchTrace(
                ts = now,
                batchId = batchId,
                mode = mode.name,
                source = effectiveSource.name,
                isFallback = isFallback,
                fallbackReason = fallbackReason,
                phase = sessionMood.phase.name,
                moodConfidence = roundedMoodConfidence,
                seedTracks = seedTracksForTrace,
                positiveAnchors = sessionMood.positiveAnchors.map(::formatTraceTrack),
                cooledArtists = sessionMood.cooledArtists.toList(),
                lockedGenres = sessionMood.lockedGenres.toList(),
                cooledGenres = sessionMood.cooledGenres.toList(),
                poolSize = poolSize,
                abTest = abTestEnabled,
                switchbackExp = experimentGroup,
                switchbackArm = experimentArm,
                switchbackBlockId = experimentBlockId,
                shiftRatio = roundedShiftRatio,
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
                    abTest = abTestEnabled,
                    switchbackExp = experimentGroup,
                    switchbackArm = experimentArm,
                    switchbackBlockId = experimentBlockId,
                    shiftRatio = roundedShiftRatio,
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
            exploredClusterKeys = exploredClusterKeys,
            totalAvailableClusters = totalAvailableClusters,
            batchId = batchId,
            traceItemsByTrackId = traceItemsByTrackId,
            abTestEnabled = abTestEnabled,
            switchbackExp = experimentGroup,
            switchbackArm = experimentArm,
            switchbackBlockId = experimentBlockId,
            anchorOriginSeedKeys = anchorOriginKeys,
            batchPhase = sessionMood.phase,
            batchShiftRatio = sessionMood.shiftRatio,
        )
    }
}
