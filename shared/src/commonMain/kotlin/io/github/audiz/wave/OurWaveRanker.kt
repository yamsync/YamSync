package io.github.audiz.wave

import io.github.audiz.dsp.TrackAudioFeatures
import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.UserCollectionTasteBundle
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.ThematicWavePreset
import io.github.audiz.player.TrackPlayStatEntry
import io.github.audiz.player.TrackPlayStatsView
import io.github.audiz.wave.microai.ArtistVectorMap
import io.github.audiz.wave.microai.MicroAiRanker
import io.github.audiz.wave.microai.MicroAiRankingContext
import io.github.audiz.wave.microai.MicroAiWeightSpec
import io.github.audiz.wave.microai.TeamDraftInterleaver
import io.github.audiz.wave.microai.Vector32dBreakdown
import io.github.audiz.wave.microai.Vector32dScoringContext
import io.github.audiz.wave.microai.WaveHookSource
import io.github.audiz.wave.microai.WaveRankerExperimentMode
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.round
import kotlin.random.Random

enum class OurWaveMode {
    PERSONAL,
    DISCOVER,
    OFFLINE,
    TRACK,
    LIBRARY,
    LIBRARY_PLUS_ONE,
}

object OurWaveSeeds {
    const val PREFIX = "our:"
    const val PERSONAL = "our:personal"
    const val DISCOVER = "our:discover"
    const val OFFLINE = "our:offline"
    const val LIBRARY = "our:library"
    const val LIBRARY_PLUS_ONE = "our:library_plus_one"
    const val TRACK_PREFIX = "our:track:"
    const val SCENE_PREFIX = "our:scene:"

    val PRESETS: List<ThematicWavePreset> = listOf(
        ThematicWavePreset("Наша Волна", listOf(PERSONAL), "По лайкам, истории и библиотеке"),
        ThematicWavePreset("Открытия", listOf(DISCOVER), "Свежие похожие треки без повторов"),
        ThematicWavePreset("Офлайн-волна", listOf(OFFLINE), "Умный поток с диска без интернета"),
    )

    fun isOurWaveSeeds(seeds: List<String>): Boolean =
        seeds.any { it.startsWith(PREFIX) }

    fun isLibraryMode(mode: OurWaveMode): Boolean =
        mode == OurWaveMode.LIBRARY || mode == OurWaveMode.LIBRARY_PLUS_ONE

    fun isLibrarySeeds(seeds: List<String>): Boolean =
        seeds.any { it == LIBRARY || it == LIBRARY_PLUS_ONE }

    fun isEphemeralVibeSeeds(seeds: List<String>): Boolean =
        extractSceneMedoidSlot(seeds) != null || isLibrarySeeds(seeds)

    fun trackSeed(trackId: String): String = "$TRACK_PREFIX$trackId"

    fun sceneSeed(medoidSlot: Int): String = "$SCENE_PREFIX$medoidSlot"

    fun extractAnchorTrackId(seeds: List<String>): String? =
        seeds.firstOrNull { it.startsWith(TRACK_PREFIX) }?.removePrefix(TRACK_PREFIX)?.takeIf { it.isNotBlank() }

    fun extractSceneMedoidSlot(seeds: List<String>): Int? =
        seeds.firstOrNull { it.startsWith(SCENE_PREFIX) }?.removePrefix(SCENE_PREFIX)?.toIntOrNull()

    fun modeForSeeds(seeds: List<String>): OurWaveMode {
        val first = seeds.firstOrNull { it.startsWith(PREFIX) }.orEmpty()
        return when {
            first == OFFLINE -> OurWaveMode.OFFLINE
            first == DISCOVER -> OurWaveMode.DISCOVER
            first == LIBRARY -> OurWaveMode.LIBRARY
            first == LIBRARY_PLUS_ONE -> OurWaveMode.LIBRARY_PLUS_ONE
            first.startsWith(TRACK_PREFIX) -> OurWaveMode.TRACK
            else -> OurWaveMode.PERSONAL
        }
    }
}

internal data class OurWaveTasteProfile(
    val artistWeights: Map<String, Float>,
    val genreWeights: Map<String, Float>,
    val likedKeys: Set<String>,
    val softLikedKeys: Set<String> = emptySet(),
    val highSkipArtists: Set<String> = emptySet(),
)

internal object OurWaveRanker {

    internal val BROAD_UMBRELLA_GENRES: Set<String> get() = OurWaveSeedSelector.BROAD_UMBRELLA_GENRES

    fun buildTasteProfile(
        likes: List<LikedTrackEntry>,
        implicitArtistScores: Map<String, Float>,
        nowMs: Long,
        softLikedEntries: List<TrackPlayStatEntry> = emptyList(),
        recentHighSkipArtists: Map<String, Float> = emptyMap(),
        explicitPositiveArtists: Map<String, Float> = emptyMap(),
        collectionSignals: UserCollectionTasteBundle = UserCollectionTasteBundle.EMPTY,
    ): OurWaveTasteProfile = OurWaveSeedSelector.buildTasteProfile(
        likes = likes,
        implicitArtistScores = implicitArtistScores,
        nowMs = nowMs,
        softLikedEntries = softLikedEntries,
        recentHighSkipArtists = recentHighSkipArtists,
        explicitPositiveArtists = explicitPositiveArtists,
        collectionSignals = collectionSignals,
    )

    internal fun eraBucketFor(year: Int?): String? = OurWaveSeedSelector.eraBucketFor(year)
    internal fun clusterKeyFor(genre: String?, year: Int?): String = OurWaveSeedSelector.clusterKeyFor(genre, year)

    internal fun containsCyrillic(text: String): Boolean = WaveTrackQualityFilter.containsCyrillic(text)
    internal fun hasCyrillicText(track: FullTrackInfo): Boolean = WaveTrackQualityFilter.hasCyrillicText(track)
    internal fun containsOtherNonLatinScript(text: String): Boolean = WaveTrackQualityFilter.containsOtherNonLatinScript(text)
    internal fun hasOtherNonLatinScript(track: FullTrackInfo): Boolean = WaveTrackQualityFilter.hasOtherNonLatinScript(track)
    internal fun computeScriptRatios(
        likes: List<LikedTrackEntry>,
        fallbackArtistNames: Collection<String> = emptyList(),
    ): Pair<Float, Float> = WaveTrackQualityFilter.computeScriptRatios(likes, fallbackArtistNames)
    internal fun isKidsDefaultRadioTrack(track: FullTrackInfo): Boolean =
        WaveTrackQualityFilter.isKidsDefaultRadioTrack(track)
    internal fun filterPoisonedRadioTracks(
        seed: FullTrackInfo?,
        tracks: List<FullTrackInfo>,
        userLikesCyrillicRatio: Float,
    ): List<FullTrackInfo> = WaveTrackQualityFilter.filterPoisonedRadioTracks(seed, tracks, userLikesCyrillicRatio)
    internal fun extractTitleArtistPrefix(title: String): String = WaveTrackQualityFilter.extractTitleArtistPrefix(title)
    internal fun effectiveArtistKey(track: FullTrackInfo, knownArtists: Set<String> = emptySet()): String =
        WaveTrackQualityFilter.effectiveArtistKey(track, knownArtists)
    internal fun capSameArtistPerSeed(tracks: List<FullTrackInfo>, maxPerArtist: Int = 3): List<FullTrackInfo> =
        WaveTrackQualityFilter.capSameArtistPerSeed(tracks, maxPerArtist)
    fun isLowQualityArtistName(rawName: String): Boolean = WaveTrackQualityFilter.isLowQualityArtistName(rawName)
    fun isLowQualityUpload(track: FullTrackInfo): Boolean = WaveTrackQualityFilter.isLowQualityUpload(track)
    fun isLivePerformanceTrack(track: FullTrackInfo): Boolean = WaveTrackQualityFilter.isLivePerformanceTrack(track)
    internal fun isShortNonMusicClip(track: FullTrackInfo): Boolean = WaveTrackQualityFilter.isShortNonMusicClip(track)
    fun trackTasteKeys(track: FullTrackInfo): List<String> = WaveTrackQualityFilter.trackTasteKeys(track)

    internal fun isCompatibleLockedExtraSeed(
        entry: LikedTrackEntry,
        anchorArtists: Set<String>,
        anchorGenres: Set<String>,
        anchorYears: Set<Int>,
        avoidArtists: Set<String>,
        cooledGenres: Set<String>,
        similarityGraph: ArtistSimilarityGraph,
    ): Boolean = OurWaveSeedSelector.isCompatibleLockedExtraSeed(
        entry, anchorArtists, anchorGenres, anchorYears, avoidArtists, cooledGenres, similarityGraph,
    )

    internal fun isCompatibleLockedSoftAnchor(
        candidate: FullTrackInfo,
        anchorArtists: Set<String>,
        anchorGenres: Set<String>,
        anchorYears: Set<Int>,
        cooledArtists: Set<String>,
        cooledGenres: Set<String>,
        similarityGraph: ArtistSimilarityGraph,
    ): Boolean = OurWaveSeedSelector.isCompatibleLockedSoftAnchor(
        candidate, anchorArtists, anchorGenres, anchorYears, cooledArtists, cooledGenres, similarityGraph,
    )

    internal fun isVibeMatchedLike(
        entry: LikedTrackEntry,
        radioArtists: Set<String>,
        anchorArtists: Set<String>,
        lockedGenres: Set<String>,
        lockedYears: Collection<Int>,
        similarityGraph: ArtistSimilarityGraph,
    ): Boolean = OurWaveSeedSelector.isVibeMatchedLike(
        entry, radioArtists, anchorArtists, lockedGenres, lockedYears, similarityGraph,
    )

    fun selectDiverseSeeds(
        likes: List<LikedTrackEntry>,
        historyFallback: List<FullTrackInfo>,
        maxSeeds: Int = 5,
        nowMs: Long,
        avoidArtists: Set<String> = emptySet(),
        cooledArtists: Set<String> = emptySet(),
        preferredGenres: Set<String> = emptySet(),
        avoidGenres: Set<String> = emptySet(),
        avoidSeedIds: Set<String> = emptySet(),
        avoidClusters: Set<String> = emptySet(),
        artistWeights: Map<String, Float> = emptyMap(),
        highSkipArtists: Set<String> = emptySet(),
        similarityGraph: ArtistSimilarityGraph = ArtistSimilarityGraph.EMPTY,
        preferDistinctGenres: Boolean = false,
        softLikeSeeds: List<FullTrackInfo> = emptyList(),
        allowSoftLikeSeed: Boolean = true,
        allowDuplicateArtists: Boolean = true,
        random: Random = Random.Default,
    ): List<FullTrackInfo> = OurWaveSeedSelector.selectDiverseSeeds(
        likes = likes,
        historyFallback = historyFallback,
        maxSeeds = maxSeeds,
        nowMs = nowMs,
        avoidArtists = avoidArtists,
        cooledArtists = cooledArtists,
        preferredGenres = preferredGenres,
        avoidGenres = avoidGenres,
        avoidSeedIds = avoidSeedIds,
        avoidClusters = avoidClusters,
        artistWeights = artistWeights,
        highSkipArtists = highSkipArtists,
        similarityGraph = similarityGraph,
        preferDistinctGenres = preferDistinctGenres,
        softLikeSeeds = softLikeSeeds,
        allowSoftLikeSeed = allowSoftLikeSeed,
        allowDuplicateArtists = allowDuplicateArtists,
        random = random,
    )

    fun buildCalibrationAnchors(
        seedTracks: List<FullTrackInfo>,
        resolvedVideoIdsBySeedId: Map<String, String>,
        mode: OurWaveMode,
        sessionMood: OurWaveSessionSnapshot,
        excludedNormalizedIds: Set<String>,
        excludedTasteKeys: Set<String>,
        isDisliked: (FullTrackInfo) -> Boolean = { false },
    ): List<Pair<String, FullTrackInfo>> = OurWaveSeedSelector.buildCalibrationAnchors(
        seedTracks, resolvedVideoIdsBySeedId, mode, sessionMood, excludedNormalizedIds, excludedTasteKeys, isDisliked,
    )

    internal fun buildAcousticTarget(
        sessionMood: OurWaveSessionSnapshot,
        audioFeaturesByTaste: Map<String, TrackAudioFeatures>,
        sceneArtistKeys: Set<String> = emptySet(),
    ): AcousticAnchorTarget? = WaveAcousticMatcher.buildAcousticTarget(sessionMood, audioFeaturesByTaste, sceneArtistKeys)

    internal fun scoreAcousticAlignment(
        tasteKeys: List<String>,
        target: AcousticAnchorTarget,
        audioFeaturesByTaste: Map<String, TrackAudioFeatures>,
    ): Float = WaveAcousticMatcher.scoreAcousticAlignment(tasteKeys, target, audioFeaturesByTaste)

    internal fun scoreAcousticAlignmentOrNull(
        tasteKeys: List<String>,
        target: AcousticAnchorTarget,
        audioFeaturesByTaste: Map<String, TrackAudioFeatures>,
    ): Float? = WaveAcousticMatcher.scoreAcousticAlignmentOrNull(tasteKeys, target, audioFeaturesByTaste)

    internal data class RankedWaveResult(
        val tracks: List<FullTrackInfo>,
        val traceItems: List<WaveScoreTraceItem>,
        val topPoolCandidates: List<WaveMlPoolItem> = emptyList(),
        val explorationEpsilon: Float = 0f,
        val experimentName: String? = null,
    )

    private data class MoodBreakdown(
        val moodOther: Float,
        val graphPos: Float,
        val graphCool: Float,
    ) {
        val total: Float get() = moodOther + graphPos + graphCool
    }

    private data class BatchArtistLimits(
        val maxPerArtistInBatch: Int,
        val hardMaxPerArtist: Int?,
        val minArtistSpacing: Int,
    )

    fun rankAndDiversify(
        candidates: List<FullTrackInfo>,
        profile: OurWaveTasteProfile,
        mode: OurWaveMode,
        limit: Int,
        recentArtistNames: List<String> = emptyList(),
        sessionMood: OurWaveSessionSnapshot = OurWaveSessionSnapshot.EMPTY,
        originSeedsByTrackId: Map<String, String> = emptyMap(),
        anchorOriginSeedKeys: Set<String> = emptySet(),
        startsAfterFamiliar: Boolean = false,
        similarityGraph: ArtistSimilarityGraph = ArtistSimilarityGraph.EMPTY,
        lastPlayedAtByTasteKey: Map<String, Long> = emptyMap(),
        trackStats: TrackPlayStatsView = TrackPlayStatsView.EMPTY,
        nowMs: Long = 0L,
        random: Random = Random.Default,
    ): List<FullTrackInfo> = rankAndDiversifyDetailed(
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
        nowMs = nowMs,
        random = random,
    ).tracks

    internal fun rankAndDiversifyDetailed(
        candidates: List<FullTrackInfo>,
        profile: OurWaveTasteProfile,
        mode: OurWaveMode,
        limit: Int,
        recentArtistNames: List<String> = emptyList(),
        sessionMood: OurWaveSessionSnapshot = OurWaveSessionSnapshot.EMPTY,
        originSeedsByTrackId: Map<String, String> = emptyMap(),
        anchorOriginSeedKeys: Set<String> = emptySet(),
        startsAfterFamiliar: Boolean = false,
        similarityGraph: ArtistSimilarityGraph = ArtistSimilarityGraph.EMPTY,
        lastPlayedAtByTasteKey: Map<String, Long> = emptyMap(),
        trackStats: TrackPlayStatsView = TrackPlayStatsView.EMPTY,
        focusedArtist: String? = null,
        nowMs: Long = 0L,
        explorationEpsilon: Float = 0f,
        artistVectorMap: ArtistVectorMap? = null,
        experimentMode: WaveRankerExperimentMode = WaveRankerExperimentMode.BASELINE_ONLY,
        audioFeaturesByTaste: Map<String, TrackAudioFeatures> = emptyMap(),
        effectiveDiversity: Float = 0.50f,
        extraTrackScoreOffset: ((FullTrackInfo) -> Float)? = null,
        random: Random = Random.Default,
    ): RankedWaveResult {
        if (candidates.isEmpty() || limit <= 0) return RankedWaveResult(emptyList(), emptyList())
        val acousticTarget = buildAcousticTarget(sessionMood, audioFeaturesByTaste)
        val safeEpsilon = explorationEpsilon.coerceIn(0f, 0.5f)
        val effectiveExperiment = when {
            artistVectorMap == null -> WaveRankerExperimentMode.BASELINE_ONLY
            experimentMode == WaveRankerExperimentMode.TEAM_DRAFT_INTERLEAVING && focusedArtist != null ->
                WaveRankerExperimentMode.VECTOR32D_ONLY
            else -> experimentMode
        }
        val vectorContext = if (artistVectorMap != null && effectiveExperiment != WaveRankerExperimentMode.BASELINE_ONLY) {
            Vector32dScoringContext.build(artistVectorMap, profile, sessionMood)
        } else {
            null
        }
        val limits = resolveBatchArtistLimits(mode, focusedArtist, minArtistSpacingOverride = null, effectiveDiversity = effectiveDiversity)
        val sessionCooldownArtists = recentArtistNames
            .takeLast(SESSION_COOLDOWN_WINDOW)
            .map(::normalizeTrackTastePart)
            .filterTo(HashSet()) { it.isNotEmpty() }
        val knownBatchArtists = buildKnownBatchArtists(candidates, recentArtistNames)
        val effectiveCandidates = filterCooledCandidates(candidates, knownBatchArtists, focusedArtist, sessionMood)

        val scored = effectiveCandidates.map { track ->
            val base = scoreHeuristicCandidate(
                track = track,
                knownBatchArtists = knownBatchArtists,
                profile = profile,
                mode = mode,
                sessionMood = sessionMood,
                originSeedsByTrackId = originSeedsByTrackId,
                anchorOriginSeedKeys = anchorOriginSeedKeys,
                similarityGraph = similarityGraph,
                lastPlayedAtByTasteKey = lastPlayedAtByTasteKey,
                trackStats = trackStats,
                focusedArtist = focusedArtist,
                sessionCooldownArtists = sessionCooldownArtists,
                acousticTarget = acousticTarget,
                audioFeaturesByTaste = audioFeaturesByTaste,
                vectorContext = vectorContext,
                nowMs = nowMs,
                random = random,
            )
            val extra = extraTrackScoreOffset?.invoke(track) ?: 0f
            if (extra != 0f) {
                base.copy(baseScore = base.baseScore + extra, vecScore = base.vecScore + extra)
            } else {
                base
            }
        }

        val interleaveClusters = sessionMood.phase == WaveMoodPhase.EXPLORING && originSeedsByTrackId.isNotEmpty()
        val canExplore = safeEpsilon > 0f && focusedArtist == null

        fun runSelect(useVectorScore: Boolean): List<DiversifiedWavePick> = WaveQueueDiversifier.selectDiversified(
            candidates = scored,
            useVectorScore = useVectorScore,
            limit = limit,
            mode = mode,
            focusedArtist = focusedArtist,
            maxPerArtistInBatch = limits.maxPerArtistInBatch,
            hardMaxPerArtist = limits.hardMaxPerArtist,
            minArtistSpacing = limits.minArtistSpacing,
            recentArtistNames = recentArtistNames,
            startsAfterFamiliar = startsAfterFamiliar,
            interleaveClusters = interleaveClusters,
            canExplore = canExplore,
            safeEpsilon = safeEpsilon,
            random = random,
            effectiveDiversity = effectiveDiversity,
        )

        return assembleDetailedResult(
            effectiveExperiment = effectiveExperiment,
            scored = scored,
            limit = limit,
            focusedArtist = focusedArtist,
            safeEpsilon = safeEpsilon,
            runSelect = ::runSelect,
            random = random,
        )
    }

    internal fun rankAndDiversifyWithMicroAi(
        candidates: List<FullTrackInfo>,
        profile: OurWaveTasteProfile,
        rankingContext: MicroAiRankingContext,
        mode: OurWaveMode,
        limit: Int,
        recentArtistNames: List<String>,
        sessionMood: OurWaveSessionSnapshot,
        originSeedsByTrackId: Map<String, String> = emptyMap(),
        anchorOriginSeedKeys: Set<String> = emptySet(),
        startsAfterFamiliar: Boolean = false,
        lastPlayedAtByTasteKey: Map<String, Long> = emptyMap(),
        trackStats: TrackPlayStatsView = TrackPlayStatsView.EMPTY,
        focusedArtist: String? = null,
        nowMs: Long = 0L,
        explorationEpsilon: Float = 0f,
        experimentLabel: String? = EXPERIMENT_LOCAL_V1,
        minArtistSpacingOverride: Int? = null,
        hookSourcesByTrackId: Map<String, String> = emptyMap(),
        shiftHookIds: Set<String> = emptySet(),
        audioFeaturesByTaste: Map<String, TrackAudioFeatures> = emptyMap(),
        effectiveDiversity: Float = 0.50f,
        extraTrackScoreOffset: ((FullTrackInfo) -> Float)? = null,
        random: Random = Random.Default,
    ): RankedWaveResult {
        if (candidates.isEmpty() || limit <= 0) return RankedWaveResult(emptyList(), emptyList())
        val sceneAnchorArtistKeys = WaveAcousticMatcher.collectSceneAcousticArtistKeys(rankingContext)
        val acousticTarget = buildAcousticTarget(sessionMood, audioFeaturesByTaste, sceneAnchorArtistKeys)
        val safeEpsilon = explorationEpsilon.coerceIn(0f, 0.5f)
        val limits = resolveBatchArtistLimits(mode, focusedArtist, minArtistSpacingOverride, effectiveDiversity)
        val knownBatchArtists = buildKnownBatchArtists(candidates, recentArtistNames)
        val effectiveCandidates = filterCooledCandidates(candidates, knownBatchArtists, focusedArtist, sessionMood)

        val scored = effectiveCandidates.map { track ->
            val base = scoreModelCandidate(
                track = track,
                knownBatchArtists = knownBatchArtists,
                profile = profile,
                rankingContext = rankingContext,
                mode = mode,
                sessionMood = sessionMood,
                originSeedsByTrackId = originSeedsByTrackId,
                anchorOriginSeedKeys = anchorOriginSeedKeys,
                hookSourcesByTrackId = hookSourcesByTrackId,
                lastPlayedAtByTasteKey = lastPlayedAtByTasteKey,
                trackStats = trackStats,
                acousticTarget = acousticTarget,
                audioFeaturesByTaste = audioFeaturesByTaste,
                nowMs = nowMs,
                random = random,
            )
            val extra = extraTrackScoreOffset?.invoke(track) ?: 0f
            if (extra != 0f) {
                base.copy(baseScore = base.baseScore + extra, vecScore = base.vecScore + extra)
            } else {
                base
            }
        }

        val interleaveClusters = sessionMood.phase == WaveMoodPhase.EXPLORING && originSeedsByTrackId.isNotEmpty()
        val primaryAnchorArtistNorm = if (
            sessionMood.phase != WaveMoodPhase.EXPLORING &&
            mode == OurWaveMode.PERSONAL &&
            focusedArtist == null
        ) {
            rankingContext.positiveAnchorArtists.firstOrNull()?.let(::normalizeTrackTastePart)?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        val canExplore = safeEpsilon > 0f && focusedArtist == null
        val (selectionCandidates, effectiveLimit) = trimWeakLockedCandidates(
            scored = scored,
            phase = sessionMood.phase,
            mode = mode,
            limit = limit,
            focusedArtist = focusedArtist,
            primaryAnchorArtistNorm = primaryAnchorArtistNorm,
            maxPerArtistInBatch = limits.maxPerArtistInBatch,
            effectiveDiversity = effectiveDiversity,
        )
        val picks = if (
            sessionMood.phase == WaveMoodPhase.SHIFTING &&
            shiftHookIds.isNotEmpty() &&
            sessionMood.shiftRatio > 0f
        ) {
            blendShiftingPicks(
                scored = scored,
                shiftHookIds = shiftHookIds,
                shiftRatio = sessionMood.shiftRatio,
                limit = limit,
                mode = mode,
                focusedArtist = focusedArtist,
                limits = limits,
                recentArtistNames = recentArtistNames,
                startsAfterFamiliar = startsAfterFamiliar,
                canExplore = canExplore,
                safeEpsilon = safeEpsilon,
                primaryAnchorArtistNorm = primaryAnchorArtistNorm,
                effectiveDiversity = effectiveDiversity,
                random = random,
            )
        } else {
            WaveQueueDiversifier.selectDiversified(
                candidates = selectionCandidates,
                useVectorScore = true,
                limit = effectiveLimit,
                mode = mode,
                focusedArtist = focusedArtist,
                maxPerArtistInBatch = limits.maxPerArtistInBatch,
                hardMaxPerArtist = limits.hardMaxPerArtist,
                minArtistSpacing = limits.minArtistSpacing,
                recentArtistNames = recentArtistNames,
                startsAfterFamiliar = startsAfterFamiliar,
                interleaveClusters = interleaveClusters,
                canExplore = canExplore,
                safeEpsilon = safeEpsilon,
                random = random,
                primaryAnchorArtistNorm = primaryAnchorArtistNorm,
                effectiveDiversity = effectiveDiversity,
            )
        }

        val selected = ArrayList<FullTrackInfo>(picks.size)
        val traceItems = ArrayList<WaveScoreTraceItem>(picks.size)
        val pickedMetaByTrackId = HashMap<String, Triple<Int, Float, Boolean>>(picks.size * 2)
        picks.forEachIndexed { pos, dp ->
            selected.add(dp.candidate.track)
            traceItems.add(
                dp.candidate.toTraceItem(
                    scoreOverride = dp.effectiveScore,
                    propensity = dp.propensity,
                    explored = dp.explored,
                )
            )
            pickedMetaByTrackId[dp.candidate.track.id] = Triple(pos, dp.propensity, dp.explored)
        }
        val topPoolCandidates = topKByScore(scored, ML_POOL_LOG_LIMIT) { it.vecScore }
            .map { cand ->
                val pickedMeta = pickedMetaByTrackId[cand.track.id]
                cand.toMlPoolItem(
                    scoreOverride = cand.vecScore,
                    pickedPos = pickedMeta?.first ?: -1,
                    propensity = pickedMeta?.second ?: 0f,
                    explored = pickedMeta?.third ?: false,
                )
            }
        return RankedWaveResult(
            tracks = selected,
            traceItems = traceItems,
            topPoolCandidates = topPoolCandidates,
            explorationEpsilon = safeEpsilon,
            experimentName = experimentLabel,
        )
    }

    internal fun mapHookSourceToReasonCode(hookSource: String?): String? = when (hookSource) {
        WaveHookSource.LIKE.traceKey -> "hook_like"
        WaveHookSource.SOFT_LIKE.traceKey -> "hook_soft_like"
        WaveHookSource.PLAYLIST.traceKey -> "hook_playlist"
        WaveHookSource.POPULAR_FLAGSHIP.traceKey -> "hook_flagship"
        WaveHookSource.ANCHOR.traceKey -> "direct_anchor"
        WaveHookSource.NEIGHBOR.traceKey -> "anchor_neighbor"
        else -> null
    }

    internal fun trimWeakLockedCandidates(
        scored: List<RankedWaveCandidate>,
        phase: WaveMoodPhase,
        mode: OurWaveMode,
        limit: Int,
        focusedArtist: String?,
        primaryAnchorArtistNorm: String?,
        maxPerArtistInBatch: Int,
        effectiveDiversity: Float = 0.50f,
    ): Pair<List<RankedWaveCandidate>, Int> {
        if (phase != WaveMoodPhase.LOCKED ||
            mode == OurWaveMode.DISCOVER ||
            mode == OurWaveMode.OFFLINE ||
            mode == OurWaveMode.LIBRARY ||
            focusedArtist != null ||
            scored.isEmpty() ||
            limit <= 0
        ) {
            return scored to limit
        }
        val minKeep = minOf(MIN_LOCKED_LOCAL_BATCH, limit, scored.size)
        val eligible = scored.filter { cand ->
            cand.isFamiliar ||
                (primaryAnchorArtistNorm != null && cand.primaryArtist == primaryAnchorArtistNorm) ||
                cand.baseScore >= LOCKED_TAIL_MIN_SCORE
        }
        if (eligible.size < minKeep || eligible.size == scored.size) return scored to limit
        val anchorCap = WaveQueueDiversifier.lockedAnchorMaxInBatch(limit, effectiveDiversity)
        val counts = HashMap<String, Int>(eligible.size * 2)
        var selectable = 0
        var nonAnchorSelectable = 0
        for (cand in eligible) {
            val artist = cand.primaryArtist
            val isAnchor = primaryAnchorArtistNorm != null && artist == primaryAnchorArtistNorm
            val cap = if (isAnchor) anchorCap else maxPerArtistInBatch
            if (artist.isEmpty()) {
                selectable++
                nonAnchorSelectable++
                continue
            }
            val used = counts[artist] ?: 0
            if (used < cap) {
                counts[artist] = used + 1
                selectable++
                if (!isAnchor) nonAnchorSelectable++
            }
        }
        // Require at least two artists and enough non-anchor separators so spacing cannot stall on a single anchor.
        val hasEnoughSeparators = counts.size >= 2 && nonAnchorSelectable >= (minKeep / 2)
        return if (selectable >= minKeep && hasEnoughSeparators) {
            eligible to minOf(limit, selectable)
        } else {
            scored to limit
        }
    }

    private const val LOCKED_TAIL_MIN_SCORE = -1.20f
    private const val MIN_LOCKED_LOCAL_BATCH = 5

    internal fun resolveEffectiveDiversity(
        diversityMode: WaveDiversityMode,
        learnedPref: Float?,
        candidates: List<FullTrackInfo>,
        anchorArtistKeys: Set<String>,
    ): Float = when (diversityMode) {
        WaveDiversityMode.FOCUSED -> 0.15f
        WaveDiversityMode.WIDE -> 0.85f
        WaveDiversityMode.AUTO -> {
            val distinctFresh = HashSet<String>()
            for (cand in candidates) {
                val key = normalizeTrackTastePart(cand.artists.firstOrNull()?.name.orEmpty())
                if (key.isNotEmpty() && key !in anchorArtistKeys) {
                    distinctFresh.add(key)
                }
            }
            val densityPrior = (0.25f + 0.50f * ((distinctFresh.size - 2f) / 10f).coerceIn(0f, 1f))
            if (learnedPref != null && learnedPref.isFinite()) {
                (0.70f * learnedPref.coerceIn(0.12f, 0.88f) + 0.30f * densityPrior).coerceIn(0.12f, 0.90f)
            } else {
                densityPrior
            }
        }
    }

    private fun resolveBatchArtistLimits(
        mode: OurWaveMode,
        focusedArtist: String?,
        minArtistSpacingOverride: Int?,
        effectiveDiversity: Float = 0.50f,
    ): BatchArtistLimits {
        val maxPerArtist = if (mode == OurWaveMode.DISCOVER) {
            1
        } else when {
            effectiveDiversity >= 0.65f -> 1
            effectiveDiversity < 0.38f -> 3
            else -> 2
        }
        val hardMax = if (focusedArtist != null || mode == OurWaveMode.OFFLINE || mode == OurWaveMode.LIBRARY) {
            null
        } else {
            maxPerArtist
        }
        val minSpacing = minArtistSpacingOverride ?: if (mode == OurWaveMode.DISCOVER) {
            10
        } else when {
            effectiveDiversity >= 0.65f -> 8
            effectiveDiversity < 0.38f -> 4
            else -> 6
        }
        return BatchArtistLimits(maxPerArtist, hardMax, minSpacing)
    }

    private fun buildKnownBatchArtists(
        candidates: List<FullTrackInfo>,
        recentArtistNames: List<String>,
    ): HashSet<String> = HashSet<String>(candidates.size + recentArtistNames.size).apply {
        for (c in candidates) {
            normalizeTrackTastePart(c.artists.firstOrNull()?.name.orEmpty()).takeIf { it.isNotEmpty() }?.let(::add)
        }
        for (name in recentArtistNames) {
            normalizeTrackTastePart(name).takeIf { it.isNotEmpty() }?.let(::add)
        }
    }

    private fun filterCooledCandidates(
        candidates: List<FullTrackInfo>,
        knownBatchArtists: Set<String>,
        focusedArtist: String?,
        sessionMood: OurWaveSessionSnapshot,
    ): List<FullTrackInfo> {
        if (focusedArtist != null || sessionMood.cooledArtists.isEmpty()) return candidates
        val nonCooled = candidates.filter { track ->
            val artist = effectiveArtistKey(track, knownBatchArtists)
            artist.isEmpty() || artist !in sessionMood.cooledArtists
        }
        return if (nonCooled.size >= 4) nonCooled else candidates
    }

    private fun resolveFreshnessAdjustment(
        tasteKeys: List<String>,
        mode: OurWaveMode,
        nowMs: Long,
        trackStats: TrackPlayStatsView,
        lastPlayedAtByTasteKey: Map<String, Long>,
    ): Float {
        val isClosedLibraryMode = mode == OurWaveMode.OFFLINE || mode == OurWaveMode.LIBRARY
        return when {
            nowMs > 0L && !trackStats.isEmpty() ->
                trackStats.freshnessAdjustment(tasteKeys, nowMs, isOffline = isClosedLibraryMode)
            isClosedLibraryMode && nowMs > 0L && lastPlayedAtByTasteKey.isNotEmpty() ->
                computeOfflineFreshness(tasteKeys, lastPlayedAtByTasteKey, nowMs)
            else -> 0f
        }
    }

    private fun scoreHeuristicCandidate(
        track: FullTrackInfo,
        knownBatchArtists: Set<String>,
        profile: OurWaveTasteProfile,
        mode: OurWaveMode,
        sessionMood: OurWaveSessionSnapshot,
        originSeedsByTrackId: Map<String, String>,
        anchorOriginSeedKeys: Set<String>,
        similarityGraph: ArtistSimilarityGraph,
        lastPlayedAtByTasteKey: Map<String, Long>,
        trackStats: TrackPlayStatsView,
        focusedArtist: String?,
        sessionCooldownArtists: Set<String>,
        acousticTarget: AcousticAnchorTarget?,
        audioFeaturesByTaste: Map<String, TrackAudioFeatures>,
        vectorContext: Vector32dScoringContext?,
        nowMs: Long,
        random: Random,
    ): RankedWaveCandidate {
        val primaryArtist = effectiveArtistKey(track, knownBatchArtists)
        val rawArtistScore = profile.artistWeights[primaryArtist] ?: 0f
        val normTrackId = normalizeCanonicalTrackId(track.id)
        val originSeed = originSeedsByTrackId[normTrackId]
        val anchorOriginBoost = if (sessionMood.phase == WaveMoodPhase.LOCKED &&
            originSeed != null &&
            originSeed in anchorOriginSeedKeys
        ) {
            2.4f
        } else {
            0f
        }
        val isNonAnchorInLocked = sessionMood.phase == WaveMoodPhase.LOCKED &&
            anchorOriginSeedKeys.isNotEmpty() &&
            anchorOriginBoost == 0f
        val normGenre = track.albums.firstOrNull()?.genre?.let(::normalizeTrackTastePart).orEmpty()
        val rawGenreScore = if (normGenre.isNotEmpty()) profile.genreWeights[normGenre] ?: 0f else 0f
        // Online candidates rarely have genre tags; keep genre multiplier modest so tagged likes do not dominate.
        val genreMultiplier = if (mode == OurWaveMode.OFFLINE || mode == OurWaveMode.LIBRARY) 0.45f else 0.15f
        val genreContribution = if (rawGenreScore > 0f) ln(1.0 + rawGenreScore.toDouble()).toFloat() * genreMultiplier else 0f
        val moodBreakdown = computeMoodAdjustment(
            track = track,
            primaryArtist = primaryArtist,
            normGenre = normGenre,
            mode = mode,
            sessionMood = sessionMood,
            similarityGraph = similarityGraph,
        ).let { base ->
            if (anchorOriginBoost > 0f) base.copy(moodOther = base.moodOther + anchorOriginBoost) else base
        }
        val baseArtistContribution = when (mode) {
            OurWaveMode.DISCOVER -> when {
                rawArtistScore < 0f -> rawArtistScore * 1.3f
                rawArtistScore == 0f -> 0.9f
                else -> 0.25f * minOf(rawArtistScore, 2.0f)
            }
            OurWaveMode.PERSONAL, OurWaveMode.OFFLINE, OurWaveMode.TRACK, OurWaveMode.LIBRARY, OurWaveMode.LIBRARY_PLUS_ONE -> {
                val posMult = if (isNonAnchorInLocked) 0.7f else 1.1f
                if (rawArtistScore > 0f) ln(1.0 + rawArtistScore.toDouble()).toFloat() * posMult
                else rawArtistScore * 1.2f
            }
        }
        val artistContribution = if (moodBreakdown.graphCool <= -0.6f && baseArtistContribution > 0f) {
            baseArtistContribution * 0.30f
        } else {
            baseArtistContribution
        }
        val tasteKeys = trackTasteKeys(track)
        val isLiked = tasteKeys.any { it in profile.likedKeys }
        val isSoftLiked = !isLiked && tasteKeys.any { it in profile.softLikedKeys }
        val isVibeMatchedLike = isLiked && originSeed != null
        val modeAdjustment = when (mode) {
            OurWaveMode.DISCOVER -> when {
                isLiked -> -4.5f
                isSoftLiked -> -2.0f
                else -> 0.5f
            }
            OurWaveMode.OFFLINE -> if (isLiked) 1.2f else 0.2f
            OurWaveMode.LIBRARY -> if (isLiked) 1.2f else 0.4f
            OurWaveMode.PERSONAL, OurWaveMode.LIBRARY_PLUS_ONE -> when {
                isVibeMatchedLike -> 0.85f
                isLiked -> 0.35f
                else -> 0.4f
            }
            OurWaveMode.TRACK -> 0.2f
        }
        val freshnessAdjustment = resolveFreshnessAdjustment(tasteKeys, mode, nowMs, trackStats, lastPlayedAtByTasteKey)
        val isFocusedArtist = focusedArtist != null && primaryArtist == focusedArtist
        val sessionCooldown = if (!isFocusedArtist && primaryArtist.isNotEmpty() && primaryArtist in sessionCooldownArtists) {
            -1.8f
        } else {
            0f
        }
        val acousticOffset = acousticTarget?.let { scoreAcousticAlignmentOrNull(tasteKeys, it, audioFeaturesByTaste) }
        val jitter = random.nextFloat() * 0.65f
        val baseScore = artistContribution + genreContribution + moodBreakdown.total + modeAdjustment +
            freshnessAdjustment + sessionCooldown + (acousticOffset ?: 0f) + jitter
        val vecBreakdown = vectorContext?.score(
            track = track,
            primaryArtistKey = primaryArtist,
            rawArtistScore = rawArtistScore,
            mode = mode,
            phase = sessionMood.phase,
        ) ?: Vector32dBreakdown.ZERO
        return RankedWaveCandidate(
            track = track,
            primaryArtist = primaryArtist,
            originSeed = originSeed,
            isFamiliar = isLiked,
            baseScore = baseScore,
            vecScore = baseScore + vecBreakdown.total,
            artistW = artistContribution,
            genreW = genreContribution,
            moodW = moodBreakdown.moodOther,
            graphPos = moodBreakdown.graphPos,
            graphCool = moodBreakdown.graphCool,
            modeW = modeAdjustment,
            freshW = freshnessAdjustment,
            cooldownW = sessionCooldown,
            vecW = vecBreakdown.total,
            vecPos = vecBreakdown.positive,
            vecRep = vecBreakdown.repulsion,
            vecMeta = vecBreakdown.metaAdj,
            jitter = jitter,
            acousticOffset = acousticOffset?.let { round4(it.coerceIn(-0.5f, 0.5f)) },
        )
    }

    private fun scoreModelCandidate(
        track: FullTrackInfo,
        knownBatchArtists: Set<String>,
        profile: OurWaveTasteProfile,
        rankingContext: MicroAiRankingContext,
        mode: OurWaveMode,
        sessionMood: OurWaveSessionSnapshot,
        originSeedsByTrackId: Map<String, String>,
        anchorOriginSeedKeys: Set<String>,
        hookSourcesByTrackId: Map<String, String>,
        lastPlayedAtByTasteKey: Map<String, Long>,
        trackStats: TrackPlayStatsView,
        acousticTarget: AcousticAnchorTarget?,
        audioFeaturesByTaste: Map<String, TrackAudioFeatures>,
        nowMs: Long,
        random: Random,
    ): RankedWaveCandidate {
        val primaryArtist = effectiveArtistKey(track, knownBatchArtists)
        val rawArtistScore = profile.artistWeights[primaryArtist] ?: 0f
        val normTrackId = normalizeCanonicalTrackId(track.id)
        val originSeed = originSeedsByTrackId[normTrackId]
        val isAnchorOrigin = sessionMood.phase != WaveMoodPhase.EXPLORING &&
            originSeed != null &&
            originSeed in anchorOriginSeedKeys
        val tasteKeys = trackTasteKeys(track)
        val isLiked = tasteKeys.any { it in profile.likedKeys }
        val isSoftLiked = !isLiked && tasteKeys.any { it in profile.softLikedKeys }
        val explicitHookSource = hookSourcesByTrackId[normTrackId]
        val resolvedHookSource = explicitHookSource ?: when {
            isAnchorOrigin -> WaveHookSource.ANCHOR.traceKey
            sessionMood.phase != WaveMoodPhase.EXPLORING -> WaveHookSource.NEIGHBOR.traceKey
            else -> null
        }
        val freshnessAdjustment = resolveFreshnessAdjustment(tasteKeys, mode, nowMs, trackStats, lastPlayedAtByTasteKey)
        val breakdown = MicroAiRanker.scoreCandidate(
            track = track,
            context = rankingContext,
            rawArtistWeight = rawArtistScore,
            freshnessAdjustment = freshnessAdjustment,
            isAnchorOrigin = isAnchorOrigin,
            isLiked = isLiked,
            isSoftLiked = isSoftLiked,
        )
        val acousticOffset = acousticTarget?.let { scoreAcousticAlignmentOrNull(tasteKeys, it, audioFeaturesByTaste) }
        val acousticAdjustment = acousticOffset ?: 0f
        val jitter = random.nextFloat() * 0.45f
        val c = breakdown.contributions
        val vecPos = c[MicroAiWeightSpec.IDX_COS_ACTIVE] + c[MicroAiWeightSpec.IDX_BEST_CLUSTER_SIM]
        val vecRep = c[MicroAiWeightSpec.IDX_REPULSION_TWIN] + c[MicroAiWeightSpec.IDX_REPULSION_SUBGENRE]
        val vecMeta = c[MicroAiWeightSpec.IDX_ERA_PROXIMITY] +
            c[MicroAiWeightSpec.IDX_SCRIPT_COMFORT] +
            c[MicroAiWeightSpec.IDX_TIME_OF_DAY_AFFINITY] +
            breakdown.seasonalAdj +
            acousticAdjustment
        val adjustedLogit = breakdown.logit + acousticAdjustment
        val frozenFeatures = breakdown.features.map { v ->
            val clean = if (v.isFinite()) v.coerceIn(-10f, 10f) else 0f
            round4(clean)
        }
        return RankedWaveCandidate(
            track = track,
            primaryArtist = primaryArtist,
            originSeed = originSeed,
            isFamiliar = isLiked,
            baseScore = adjustedLogit,
            vecScore = adjustedLogit + jitter,
            artistW = c[MicroAiWeightSpec.IDX_ARTIST_AFFINITY],
            genreW = c[MicroAiWeightSpec.IDX_FAMILY_MATCH],
            moodW = c[MicroAiWeightSpec.IDX_ANCHOR_ORIGIN],
            graphPos = c[MicroAiWeightSpec.IDX_DIRECT_GRAPH_POS],
            graphCool = c[MicroAiWeightSpec.IDX_DISLIKE_SIM],
            modeW = c[MicroAiWeightSpec.IDX_IS_FAMILIAR_LIKE],
            freshW = c[MicroAiWeightSpec.IDX_TRACK_FRESHNESS],
            cooldownW = c[MicroAiWeightSpec.IDX_SESSION_COOLDOWN],
            vecW = adjustedLogit,
            vecPos = vecPos,
            vecRep = vecRep,
            vecMeta = vecMeta,
            jitter = jitter,
            isHook = isLiked || explicitHookSource != null,
            hookSource = resolvedHookSource,
            frozenFeatures = frozenFeatures,
            priorScore = round4(breakdown.priorScore.coerceIn(-25f, 25f)),
            personalOffset = round4(breakdown.personalOffset.coerceIn(-25f, 25f)),
            acousticOffset = acousticOffset?.let { round4(it.coerceIn(-0.5f, 0.5f)) },
            reasonCode = mapHookSourceToReasonCode(resolvedHookSource),
        )
    }

    private fun assembleDetailedResult(
        effectiveExperiment: WaveRankerExperimentMode,
        scored: List<RankedWaveCandidate>,
        limit: Int,
        focusedArtist: String?,
        safeEpsilon: Float,
        runSelect: (Boolean) -> List<DiversifiedWavePick>,
        random: Random,
    ): RankedWaveResult {
        val selected = ArrayList<FullTrackInfo>(minOf(limit, scored.size))
        val traceItems = ArrayList<WaveScoreTraceItem>(minOf(limit, scored.size))
        data class PickedLogMeta(
            val pos: Int,
            val propensity: Float,
            val explored: Boolean,
            val tdiTeam: String?,
            val tdiRankA: Int,
            val tdiRankB: Int,
        )
        val pickedMetaByTrackId = HashMap<String, PickedLogMeta>(minOf(limit, scored.size) * 2)

        val experimentName: String?
        val topPoolSnapshot: List<RankedWaveCandidate>
        val poolUsesVectorScore: Boolean

        when (effectiveExperiment) {
            WaveRankerExperimentMode.TEAM_DRAFT_INTERLEAVING -> {
                experimentName = EXPERIMENT_TDI_V1_VEC32D
                poolUsesVectorScore = true
                val picksA = runSelect(false)
                val picksB = runSelect(true)
                val interleaved = TeamDraftInterleaver.interleave(
                    listA = picksA,
                    listB = picksB,
                    limit = limit,
                    idOf = { it.candidate.track.id },
                    artistKeyOf = { it.candidate.primaryArtist },
                    allowAdjacentSameArtist = focusedArtist != null,
                    random = random,
                )
                interleaved.forEachIndexed { pos, pick ->
                    val dp = pick.item
                    selected.add(dp.candidate.track)
                    traceItems.add(
                        dp.candidate.toTraceItem(
                            scoreOverride = dp.effectiveScore,
                            propensity = dp.propensity,
                            explored = dp.explored,
                            tdiTeam = pick.team,
                            tdiRankA = pick.rankA,
                            tdiRankB = pick.rankB,
                        )
                    )
                    pickedMetaByTrackId[dp.candidate.track.id] = PickedLogMeta(
                        pos = pos,
                        propensity = dp.propensity,
                        explored = dp.explored,
                        tdiTeam = pick.team,
                        tdiRankA = pick.rankA,
                        tdiRankB = pick.rankB,
                    )
                }
                val topA = topKByScore(scored, ML_POOL_LOG_LIMIT) { it.baseScore }
                val topB = topKByScore(scored, ML_POOL_LOG_LIMIT) { it.vecScore }
                val merged = LinkedHashMap<String, RankedWaveCandidate>(ML_POOL_LOG_LIMIT * 2)
                for (c in topB) if (merged.size < ML_POOL_LOG_LIMIT) merged[c.track.id] = c
                for (c in topA) if (merged.size < ML_POOL_LOG_LIMIT && c.track.id !in merged) merged[c.track.id] = c
                topPoolSnapshot = merged.values.toList()
            }
            WaveRankerExperimentMode.VECTOR32D_ONLY -> {
                experimentName = EXPERIMENT_VEC32D_V1
                poolUsesVectorScore = true
                runSelect(true).forEachIndexed { pos, dp ->
                    selected.add(dp.candidate.track)
                    traceItems.add(dp.candidate.toTraceItem(dp.effectiveScore, dp.propensity, dp.explored))
                    pickedMetaByTrackId[dp.candidate.track.id] = PickedLogMeta(pos, dp.propensity, dp.explored, null, -1, pos)
                }
                topPoolSnapshot = topKByScore(scored, ML_POOL_LOG_LIMIT) { it.vecScore }
            }
            WaveRankerExperimentMode.BASELINE_ONLY -> {
                experimentName = null
                poolUsesVectorScore = false
                runSelect(false).forEachIndexed { pos, dp ->
                    selected.add(dp.candidate.track)
                    traceItems.add(dp.candidate.toTraceItem(dp.effectiveScore, dp.propensity, dp.explored))
                    pickedMetaByTrackId[dp.candidate.track.id] = PickedLogMeta(pos, dp.propensity, dp.explored, null, pos, -1)
                }
                topPoolSnapshot = topKByScore(scored, ML_POOL_LOG_LIMIT) { it.baseScore }
            }
        }

        val topPoolCandidates = topPoolSnapshot.map { cand ->
            val pickedMeta = pickedMetaByTrackId[cand.track.id]
            cand.toMlPoolItem(
                scoreOverride = if (poolUsesVectorScore) cand.vecScore else cand.baseScore,
                pickedPos = pickedMeta?.pos ?: -1,
                propensity = pickedMeta?.propensity ?: 0f,
                explored = pickedMeta?.explored ?: false,
                tdiTeam = pickedMeta?.tdiTeam,
                tdiRankA = pickedMeta?.tdiRankA ?: -1,
                tdiRankB = pickedMeta?.tdiRankB ?: -1,
            )
        }
        return RankedWaveResult(
            tracks = selected,
            traceItems = traceItems,
            topPoolCandidates = topPoolCandidates,
            explorationEpsilon = safeEpsilon,
            experimentName = experimentName,
        )
    }

    private inline fun topKByScore(
        list: List<RankedWaveCandidate>,
        k: Int,
        crossinline scoreOf: (RankedWaveCandidate) -> Float,
    ): List<RankedWaveCandidate> {
        if (list.isEmpty() || k <= 0) return emptyList()
        if (list.size <= k) return list.sortedByDescending(scoreOf)
        val topItems = arrayOfNulls<RankedWaveCandidate>(k)
        val topScores = FloatArray(k)
        var count = 0
        for (item in list) {
            val score = scoreOf(item)
            if (count >= k && !(score > topScores[k - 1])) continue
            val newCount = if (count < k) count + 1 else k
            var pos = newCount - 1
            while (pos > 0 && score > topScores[pos - 1]) {
                topItems[pos] = topItems[pos - 1]
                topScores[pos] = topScores[pos - 1]
                pos--
            }
            topItems[pos] = item
            topScores[pos] = score
            count = newCount
        }
        val out = ArrayList<RankedWaveCandidate>(count)
        for (i in 0 until count) {
            topItems[i]?.let(out::add)
        }
        return out
    }

    private fun blendShiftingPicks(
        scored: List<RankedWaveCandidate>,
        shiftHookIds: Set<String>,
        shiftRatio: Float,
        limit: Int,
        mode: OurWaveMode,
        focusedArtist: String?,
        limits: BatchArtistLimits,
        recentArtistNames: List<String>,
        startsAfterFamiliar: Boolean,
        canExplore: Boolean,
        safeEpsilon: Float,
        primaryAnchorArtistNorm: String?,
        effectiveDiversity: Float = 0.50f,
        random: Random,
    ): List<DiversifiedWavePick> {
        val anchorScored = scored.filter { normalizeCanonicalTrackId(it.track.id) !in shiftHookIds }
        val hookOrder = shiftHookIds.withIndex().associate { (idx, id) -> id to idx }
        val hookPicks = scored
            .filter { normalizeCanonicalTrackId(it.track.id) in shiftHookIds }
            .sortedBy { hookOrder[normalizeCanonicalTrackId(it.track.id)] ?: Int.MAX_VALUE }
            .map { DiversifiedWavePick(it, it.vecScore, 1f, explored = false) }
        val anchorPicks = WaveQueueDiversifier.selectDiversified(
            candidates = anchorScored,
            useVectorScore = true,
            limit = limit,
            mode = mode,
            focusedArtist = focusedArtist,
            maxPerArtistInBatch = limits.maxPerArtistInBatch,
            hardMaxPerArtist = limits.hardMaxPerArtist,
            minArtistSpacing = limits.minArtistSpacing,
            recentArtistNames = recentArtistNames,
            startsAfterFamiliar = startsAfterFamiliar,
            interleaveClusters = false,
            canExplore = canExplore,
            safeEpsilon = safeEpsilon,
            random = random,
            primaryAnchorArtistNorm = primaryAnchorArtistNorm,
            effectiveDiversity = effectiveDiversity,
        )
        // Proportional cross-fade accumulator blends fading anchor picks with curated alternative hooks.
        val merged = ArrayList<DiversifiedWavePick>(limit)
        var aIdx = 0
        var hIdx = 0
        var acc = if (shiftRatio >= 0.60f) 1.0f else 0.65f
        while (merged.size < limit && (aIdx < anchorPicks.size || hIdx < hookPicks.size)) {
            val wantHook = acc >= 1.0f
            if ((wantHook && hIdx < hookPicks.size) || aIdx >= anchorPicks.size) {
                merged.add(hookPicks[hIdx++])
                if (wantHook) acc -= 1.0f
            } else {
                merged.add(anchorPicks[aIdx++])
            }
            acc += shiftRatio
        }
        return merged
    }

    private fun computeMoodAdjustment(
        track: FullTrackInfo,
        primaryArtist: String,
        normGenre: String,
        mode: OurWaveMode,
        sessionMood: OurWaveSessionSnapshot,
        similarityGraph: ArtistSimilarityGraph,
    ): MoodBreakdown {
        var moodOther = 0f
        var graphPos = 0f
        var graphCool = 0f
        val isOffline = mode == OurWaveMode.OFFLINE || mode == OurWaveMode.LIBRARY
        if (normGenre.isNotEmpty()) {
            if (sessionMood.phase == WaveMoodPhase.LOCKED && normGenre in sessionMood.lockedGenres) {
                moodOther += if (isOffline) 1.5f else 0.7f
            } else if (normGenre in sessionMood.cooledGenres) {
                moodOther -= if (isOffline) 1.3f else 0.75f
            }
        }
        if (sessionMood.phase == WaveMoodPhase.LOCKED && sessionMood.lockedYears.isNotEmpty()) {
            val year = track.albums.firstOrNull()?.year?.takeIf { it > 1900 }
            val genreCompatible = normGenre.isEmpty() ||
                sessionMood.lockedGenres.isEmpty() ||
                normGenre in sessionMood.lockedGenres
            if (year != null && genreCompatible && sessionMood.lockedYears.any { abs(it - year) <= 7 }) {
                moodOther += if (isOffline) 0.65f else 0.4f
            }
        }
        if (primaryArtist.isNotEmpty()) {
            var bestPositiveSim = 0f
            var bestDirectPositiveSim = 0f
            if (!similarityGraph.isEmpty()) {
                for (anchor in sessionMood.positiveAnchors) {
                    val anchorArtist = normalizeTrackTastePart(anchor.artists.firstOrNull()?.name.orEmpty())
                    if (anchorArtist.isEmpty() || anchorArtist == primaryArtist) continue
                    val sim = similarityGraph.similarity(anchorArtist, primaryArtist)
                    if (sim > bestPositiveSim) bestPositiveSim = sim
                    val directSim = similarityGraph.directSimilarity(anchorArtist, primaryArtist)
                    if (directSim > bestDirectPositiveSim) bestDirectPositiveSim = directSim
                }
                if (bestPositiveSim > 0f) {
                    val lockedMult = if (isOffline) 2.6f else 1.8f
                    val exploringMult = if (isOffline) 1.5f else 1.0f
                    graphPos += bestPositiveSim * if (sessionMood.phase == WaveMoodPhase.LOCKED) lockedMult else exploringMult
                }
                var bestSoftSim = 0f
                for (anchor in sessionMood.softAttentionAnchors) {
                    val anchorArtist = normalizeTrackTastePart(anchor.artists.firstOrNull()?.name.orEmpty())
                    if (anchorArtist.isEmpty() || anchorArtist == primaryArtist) continue
                    val sim = similarityGraph.similarity(anchorArtist, primaryArtist)
                    if (sim > bestSoftSim) bestSoftSim = sim
                }
                if (bestSoftSim > 0f) {
                    graphPos += bestSoftSim * if (isOffline) 1.1f else 0.75f
                }
            }
            if (primaryArtist in sessionMood.cooledArtists) {
                moodOther -= if (isOffline) 2.2f else 2.6f
            } else if (!similarityGraph.isEmpty() && bestDirectPositiveSim < 0.2f && sessionMood.cooledArtists.isNotEmpty()) {
                var maxCooledSim = 0f
                for (cooled in sessionMood.cooledArtists) {
                    val sim = similarityGraph.directSimilarity(cooled, primaryArtist)
                    if (sim > maxCooledSim) maxCooledSim = sim
                }
                if (maxCooledSim > 0.35f) {
                    graphCool -= maxCooledSim * if (isOffline) 1.3f else 2.2f
                }
            }
        }
        return MoodBreakdown(moodOther = moodOther, graphPos = graphPos, graphCool = graphCool)
    }

    private fun computeOfflineFreshness(
        tasteKeys: List<String>,
        lastPlayedAtByTasteKey: Map<String, Long>,
        nowMs: Long,
    ): Float {
        var latestPlayedAt = 0L
        for (k in tasteKeys) {
            val ts = lastPlayedAtByTasteKey[k] ?: continue
            if (ts > latestPlayedAt) latestPlayedAt = ts
        }
        if (latestPlayedAt <= 0L) return 0.55f
        val ageHours = (nowMs - latestPlayedAt).coerceAtLeast(0L) / 3_600_000.0
        return when {
            ageHours < 12.0 -> -0.95f
            ageHours < 48.0 -> -0.35f
            ageHours > 24.0 * 14 -> 0.45f
            else -> 0f
        }
    }

    private fun round4(value: Float): Float = round(value * 10_000f) / 10_000f

    private const val ML_POOL_LOG_LIMIT = 25
    private const val SESSION_COOLDOWN_WINDOW = 14
    private const val EXPERIMENT_TDI_V1_VEC32D = "tdi_v1_vec32d"
    private const val EXPERIMENT_VEC32D_V1 = "vec32d_v1"
    private const val EXPERIMENT_LOCAL_V1 = "local_v1"
}
