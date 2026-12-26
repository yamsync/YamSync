package io.github.audiz.wave

import io.github.audiz.currentTimeMillis
import io.github.audiz.dsp.TrackAudioFeatures
import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.localTimezoneOffsetMs
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.isValidTrackCompletion
import io.github.audiz.wave.ai.AiWavePromptBuilder
import io.github.audiz.wave.ai.AiWaveSessionContext
import io.github.audiz.wave.microai.ArtistNameNormalizer
import io.github.audiz.wave.microai.ArtistVectorMap
import io.github.audiz.wave.microai.LocalTimeContext
import io.github.audiz.wave.microai.MicroAiRanker
import io.github.audiz.wave.microai.MicroAiRankingContext
import io.github.audiz.wave.microai.SessionRepulsionRing
import io.github.audiz.wave.microai.TasteModelStore
import io.github.audiz.wave.telemetry.WaveTelemetryOutcomeInput
import io.github.audiz.wave.telemetry.WaveTelemetryQueueStore
import kotlin.math.round
import kotlin.math.tanh

internal data class WaveQueuedTrackMeta(
    val batchId: String?,
    val batchPos: Int,
    val traceItem: WaveScoreTraceItem?,
    val source: String? = null,
    val abTest: Boolean? = null,
    val experimentName: String? = null,
    val experimentArm: String? = null,
    val experimentBlockId: String? = null,
    val batchPhase: WaveMoodPhase? = null,
    val batchShiftRatio: Float? = null,
    val remoteModelVersion: Int? = null,
)

internal class WaveTrackStartSnapshot(
    val trackId: String,
    val batchId: String?,
    val queuePos: Int,
    val phaseAtStart: WaveMoodPhase,
    val confidenceAtStart: Float,
    val propensity: Float,
    val explored: Boolean,
    val freshBeforePlay: Float?,
    val artistWeightBeforePlay: Float?,
    val isLikedBeforePlay: Boolean,
    val isSoftLikedBeforePlay: Boolean,
    val sessionArtistCooldownBeforePlay: Boolean,
    val scoreBreakdown: WaveScoreTraceItem?,
    val source: String?,
    val abTest: Boolean?,
    val experimentName: String?,
    val experimentArm: String?,
    val experimentBlockId: String?,
    val candidateScore: Float?,
    val candidateFeatures: FloatArray?,
    val candidateMode: OurWaveMode,
    val candidateArtistKey: String,
    val candidateArtistSlot: Int,
    val candidateArtistAffinity: Float,
    val candidateFocusedArtist: Boolean,
    val priorScore: Float?,
    val personalOffset: Float?,
    val acousticOffset: Float?,
    val reasonCode: String?,
    val itemVerifyToken: ULong?,
    val frozenPhase: WaveMoodPhase?,
    val frozenShiftRatio: Float?,
    val remoteModelVersion: Int?,
)

internal object WaveSessionOutcomeReporter {

    fun resolveTelemetryMode(currentWaveSeeds: List<String>): String =
        if (OurWaveSeeds.extractSceneMedoidSlot(currentWaveSeeds) != null) {
            "SCENE"
        } else {
            OurWaveSeeds.modeForSeeds(currentWaveSeeds).name
        }

    fun buildTrackStartSnapshot(
        trackId: String,
        currentTrack: FullTrackInfo?,
        waveCurrentIndex: Int,
        meta: WaveQueuedTrackMeta?,
        sessionSnapshot: OurWaveSessionSnapshot,
        originSeedFor: (String) -> String?,
        wavePastTracks: List<FullTrackInfo>,
        currentWaveSeeds: List<String>,
        effectiveWaveSource: WaveEngineSource?,
        ourWaveAnchorTrack: FullTrackInfo?,
        activeAiWaveContext: AiWaveSessionContext?,
        freshBeforePlay: Float?,
        artistWeightBeforePlay: Float?,
        isLikedBeforePlay: Boolean,
        isSoftLikedBeforePlay: Boolean,
        artistMap: ArtistVectorMap?,
        tasteStore: TasteModelStore?,
        repulsionRing: SessionRepulsionRing,
        similarityGraph: ArtistSimilarityGraph,
        likesVersion: Long,
        getLikes: () -> List<LikedTrackEntry>,
        hiddenVersion: Long,
        getHiddenArtists: () -> Set<String>,
        resolveTrackVector: ((String) -> FloatArray?)?,
    ): WaveTrackStartSnapshot {
        val primaryArtist = currentTrack?.artists?.firstOrNull()?.name
            ?.let { normalizeTrackTastePart(it) }
            .orEmpty()
        val cooledByRecentWindow = primaryArtist.isNotEmpty() && wavePastTracks.takeLast(6).any { past ->
            normalizeTrackTastePart(past.artists.firstOrNull()?.name.orEmpty()) == primaryArtist
        }
        val mode = OurWaveSeeds.modeForSeeds(currentWaveSeeds)
        val rawArtistWeight = artistWeightBeforePlay ?: 0f
        val artistAffinity = tanh((rawArtistWeight / 3.0f).toDouble()).toFloat()
        val matchArtistKey = currentTrack?.artists?.firstOrNull()?.name
            ?.let(ArtistNameNormalizer::normalizeArtistMatchKey)
            .orEmpty()
        val artistSlot = if (artistMap != null && currentTrack != null) {
            artistMap.resolveTrackSlots(currentTrack.artists, currentTrack.artists.firstOrNull()?.name.orEmpty())?.primarySlot ?: -1
        } else {
            -1
        }
        val focusedArtistRaw = activeAiWaveContext?.takeIf {
            mode == OurWaveMode.AI_PROMPT && AiWavePromptBuilder.isStrictSingleArtistPrompt(it.prompt)
        }?.resolvedSeeds
            ?.mapNotNull { it.artists.firstOrNull()?.name?.trim()?.takeIf { n -> n.isNotEmpty() } }
            ?.groupingBy { normalizeTrackTastePart(it) }
            ?.eachCount()
            ?.maxByOrNull { it.value }
            ?.key
            ?.takeIf { it.isNotEmpty() }
        val isFocused = focusedArtistRaw != null && primaryArtist == focusedArtistRaw

        val frozenFromBatch = meta?.traceItem?.takeIf {
            it.frozenFeatures?.size == 16 && it.priorScore != null && it.personalOffset != null
        }
        val computedBreakdown = if (frozenFromBatch == null && currentTrack != null && tasteStore != null) {
            val agg = tasteStore.snapshotAggregated()
            val clusters = tasteStore.clustersFor(
                map = artistMap,
                likesVersion = likesVersion,
                getLikes = getLikes,
                hiddenVersion = hiddenVersion,
                getHiddenArtists = getHiddenArtists,
            )
            val timeCtx = LocalTimeContext.fromEpochMs(currentTimeMillis(), localTimezoneOffsetMs())
            val recentNames = wavePastTracks.takeLast(6).mapNotNull { it.artists.firstOrNull()?.name }
            val seedAnchorTracks = when (mode) {
                OurWaveMode.TRACK -> listOfNotNull(ourWaveAnchorTrack)
                OurWaveMode.AI_PROMPT -> activeAiWaveContext?.resolvedSeeds.orEmpty()
                else -> emptyList()
            }
            val rankingCtx = MicroAiRankingContext.build(
                map = artistMap,
                aggregated = agg,
                clusters = clusters,
                sessionMood = sessionSnapshot,
                repulsionRing = repulsionRing,
                similarityGraph = similarityGraph,
                mode = mode,
                focusedArtist = focusedArtistRaw,
                recentArtistNames = recentNames,
                timeContext = timeCtx,
                seedAnchorTracks = seedAnchorTracks,
                resolveTrackVector = resolveTrackVector,
            )
            val originSeed = originSeedFor(currentTrack.id)
            val isAnchorOrigin = sessionSnapshot.phase == WaveMoodPhase.LOCKED &&
                originSeed != null &&
                (sessionSnapshot.positiveAnchors.any { anchor ->
                    val ancNorm = normalizeCanonicalTrackId(anchor.id)
                    ancNorm.isNotEmpty() && ancNorm == originSeed
                } || (originSeed.startsWith("anchor:") && artistMap != null && sessionSnapshot.positiveAnchors.any { anchor ->
                    val slot = artistMap.resolveTrackSlots(anchor.artists, anchor.artists.firstOrNull()?.name.orEmpty())?.primarySlot
                    slot != null && originSeed == "anchor:$slot"
                }))
            MicroAiRanker.scoreCandidate(
                track = currentTrack,
                context = rankingCtx,
                rawArtistWeight = rawArtistWeight,
                freshnessAdjustment = freshBeforePlay ?: 0f,
                isAnchorOrigin = isAnchorOrigin,
                isLiked = isLikedBeforePlay,
                isSoftLiked = isSoftLikedBeforePlay,
            )
        } else {
            null
        }
        val effectiveFeatures = frozenFromBatch?.frozenFeatures?.toFloatArray() ?: computedBreakdown?.features
        val effectivePriorScore = frozenFromBatch?.priorScore ?: computedBreakdown?.priorScore
        val effectivePersonalOffset = frozenFromBatch?.personalOffset ?: computedBreakdown?.personalOffset
        val effectiveLogit = if (effectivePriorScore != null && effectivePersonalOffset != null) {
            effectivePriorScore + effectivePersonalOffset
        } else {
            computedBreakdown?.logit
        }
        return WaveTrackStartSnapshot(
            trackId = trackId,
            batchId = meta?.batchId,
            queuePos = meta?.batchPos ?: waveCurrentIndex,
            phaseAtStart = sessionSnapshot.phase,
            confidenceAtStart = sessionSnapshot.moodConfidence,
            propensity = meta?.traceItem?.propensity ?: 1f,
            explored = meta?.traceItem?.explored ?: false,
            freshBeforePlay = freshBeforePlay,
            artistWeightBeforePlay = artistWeightBeforePlay,
            isLikedBeforePlay = isLikedBeforePlay,
            isSoftLikedBeforePlay = isSoftLikedBeforePlay,
            sessionArtistCooldownBeforePlay = cooledByRecentWindow,
            scoreBreakdown = meta?.traceItem,
            source = meta?.source ?: effectiveWaveSource?.name,
            abTest = meta?.abTest,
            experimentName = meta?.experimentName,
            experimentArm = meta?.experimentArm,
            experimentBlockId = meta?.experimentBlockId,
            candidateScore = effectiveLogit,
            candidateFeatures = effectiveFeatures,
            candidateMode = mode,
            candidateArtistKey = matchArtistKey,
            candidateArtistSlot = artistSlot,
            candidateArtistAffinity = artistAffinity,
            candidateFocusedArtist = isFocused,
            priorScore = effectivePriorScore,
            personalOffset = effectivePersonalOffset,
            acousticOffset = meta?.traceItem?.acousticOffset,
            reasonCode = meta?.traceItem?.reasonCode
                ?: OurWaveRanker.mapHookSourceToReasonCode(meta?.traceItem?.hookSource),
            itemVerifyToken = meta?.traceItem?.itemVerifyToken,
            frozenPhase = if (frozenFromBatch != null) meta.batchPhase else null,
            frozenShiftRatio = if (frozenFromBatch != null) meta.batchShiftRatio else null,
            remoteModelVersion = meta?.remoteModelVersion,
        )
    }

    fun recordOutcomeTrace(
        logger: OurWaveTraceLogger?,
        track: FullTrackInfo,
        startSnap: WaveTrackStartSnapshot?,
        fallbackMeta: WaveQueuedTrackMeta?,
        effectiveWaveSource: WaveEngineSource?,
        sessionSnapshotAfter: OurWaveSessionSnapshot,
        originSeed: String?,
        listenedMs: Long,
        durationMs: Long,
        completed: Boolean,
        liked: Boolean,
        verdict: String,
        endReason: String,
        isForeground: Boolean,
        seekBackCount: Int,
        seekForwardCount: Int,
        replayCount: Int,
        phaseBefore: WaveMoodPhase,
        confBefore: Float,
        action: SessionMoodAction,
        recordDetailedOutcome: Boolean,
    ) {
        if (logger == null) return
        val effectiveBatchId = startSnap?.batchId ?: fallbackMeta?.batchId
        val effectiveQueuePos = startSnap?.queuePos ?: fallbackMeta?.batchPos ?: -1
        val effectivePropensity = startSnap?.propensity ?: fallbackMeta?.traceItem?.propensity ?: 1f
        val effectiveExplored = startSnap?.explored ?: fallbackMeta?.traceItem?.explored ?: false
        val effectiveBreakdown = startSnap?.scoreBreakdown ?: fallbackMeta?.traceItem
        val effectiveSourceName = startSnap?.source ?: fallbackMeta?.source ?: effectiveWaveSource?.name
        val effectiveAbTest = startSnap?.abTest ?: fallbackMeta?.abTest
        val effectiveExp = startSnap?.experimentName ?: fallbackMeta?.experimentName
        val effectiveArm = startSnap?.experimentArm ?: fallbackMeta?.experimentArm
        val effectiveBlock = startSnap?.experimentBlockId ?: fallbackMeta?.experimentBlockId
        val now = currentTimeMillis()
        val actionName = when {
            action.shouldRebuildTail -> "rebuild_tail"
            action.dropOriginSeedId != null -> "drop_cluster"
            else -> "none"
        }
        logger.recordOutcome(
            WaveOutcomeTrace(
                ts = now,
                batchId = effectiveBatchId,
                source = effectiveSourceName,
                abTest = effectiveAbTest,
                trackId = track.id,
                artist = track.artists.joinToString(", ") { it.name },
                title = track.title,
                queuePos = effectiveQueuePos,
                originSeed = originSeed,
                listenedMs = listenedMs,
                durationMs = durationMs,
                completed = completed,
                liked = liked,
                verdict = verdict,
                endReason = endReason,
                isForeground = isForeground,
                seekBack = seekBackCount,
                seekForward = seekForwardCount,
                replays = replayCount,
                propensity = effectivePropensity,
                explored = effectiveExplored,
                freshBefore = startSnap?.freshBeforePlay,
                artistWeightBefore = startSnap?.artistWeightBeforePlay,
                phaseBefore = phaseBefore.name,
                phaseAfter = sessionSnapshotAfter.phase.name,
                confidenceBefore = round(confBefore * 100f) / 100f,
                confidenceAfter = round(sessionSnapshotAfter.moodConfidence * 100f) / 100f,
                action = actionName,
                reason = action.reason,
                tdiTeam = effectiveBreakdown?.tdiTeam,
                switchbackExp = effectiveExp,
                switchbackArm = effectiveArm,
                switchbackBlockId = effectiveBlock,
                shiftRatio = round(sessionSnapshotAfter.shiftRatio * 100f) / 100f,
                cooledArtists = sessionSnapshotAfter.cooledArtists.toList(),
            )
        )
        if (!recordDetailedOutcome) return
        val roundedFeatures = startSnap?.candidateFeatures?.map { v -> round(v * 10_000f) / 10_000f }
        val roundedScore = startSnap?.candidateScore?.let { v -> round(v * 10_000f) / 10_000f }
        logger.recordMlOutcome(
            WaveMlOutcomeTrace(
                ts = now,
                batchId = effectiveBatchId,
                source = effectiveSourceName,
                abTest = effectiveAbTest,
                trackId = track.id,
                artist = track.artists.joinToString(", ") { it.name },
                title = track.title,
                queuePos = effectiveQueuePos,
                listenedMs = listenedMs,
                durationMs = durationMs,
                completed = completed,
                validCompletion = isValidTrackCompletion(listenedMs, durationMs, completed, seekForwardCount),
                liked = liked,
                endReason = endReason,
                verdict = verdict,
                isForeground = isForeground,
                seekBack = seekBackCount,
                seekForward = seekForwardCount,
                replays = replayCount,
                phaseAtStart = (startSnap?.phaseAtStart ?: phaseBefore).name,
                confidenceAtStart = round((startSnap?.confidenceAtStart ?: confBefore) * 100f) / 100f,
                propensity = effectivePropensity,
                explored = effectiveExplored,
                scoreAtPick = effectiveBreakdown?.score,
                freshBeforePlay = startSnap?.freshBeforePlay,
                artistWeightBeforePlay = startSnap?.artistWeightBeforePlay,
                isLikedBeforePlay = startSnap?.isLikedBeforePlay ?: false,
                isSoftLikedBeforePlay = startSnap?.isSoftLikedBeforePlay ?: false,
                sessionArtistCooldownBeforePlay = startSnap?.sessionArtistCooldownBeforePlay ?: false,
                tdiTeam = effectiveBreakdown?.tdiTeam,
                tdiRankA = effectiveBreakdown?.tdiRankA ?: -1,
                tdiRankB = effectiveBreakdown?.tdiRankB ?: -1,
                switchbackExp = effectiveExp,
                switchbackArm = effectiveArm,
                switchbackBlockId = effectiveBlock,
                scoreBreakdown = effectiveBreakdown,
                microAiLogit = roundedScore,
                microAiFeatures = roundedFeatures,
            )
        )
    }

    fun recordTelemetryOutcome(
        store: WaveTelemetryQueueStore?,
        track: FullTrackInfo,
        currentWaveSeeds: List<String>,
        startSnap: WaveTrackStartSnapshot?,
        fallbackMeta: WaveQueuedTrackMeta?,
        effectiveWaveSource: WaveEngineSource?,
        snapBefore: OurWaveSessionSnapshot,
        listenedMs: Long,
        durationMs: Long,
        endReason: String,
        verdict: String,
        liked: Boolean,
        disliked: Boolean,
        notInMood: Boolean,
        isForeground: Boolean,
        seekBack: Int,
        seekForward: Int,
        replays: Int,
        isTrackCurrentlyLiked: (FullTrackInfo) -> Boolean,
        audioFeatures: TrackAudioFeatures?,
        artistMap: ArtistVectorMap?,
        weightsEpoch: Int,
        lastServerModelVersion: Int?,
    ) {
        if (store == null) return
        val effectiveSource = startSnap?.source ?: fallbackMeta?.source ?: effectiveWaveSource?.name ?: return
        val effectivePhase = (startSnap?.frozenPhase ?: startSnap?.phaseAtStart ?: snapBefore.phase).name
        val effectiveShift = startSnap?.frozenShiftRatio ?: fallbackMeta?.batchShiftRatio ?: snapBefore.shiftRatio
        val effectiveFeatures = startSnap?.candidateFeatures?.toList()
            ?: fallbackMeta?.traceItem?.frozenFeatures
        val effectivePrior = startSnap?.priorScore ?: fallbackMeta?.traceItem?.priorScore
        val effectivePersonal = startSnap?.personalOffset ?: fallbackMeta?.traceItem?.personalOffset
        val effectiveAcoustic = startSnap?.acousticOffset ?: fallbackMeta?.traceItem?.acousticOffset
        val effectiveReason = startSnap?.reasonCode
            ?: fallbackMeta?.traceItem?.reasonCode
            ?: OurWaveRanker.mapHookSourceToReasonCode(fallbackMeta?.traceItem?.hookSource)
        val effectiveVerifyToken = startSnap?.itemVerifyToken ?: fallbackMeta?.traceItem?.itemVerifyToken
        val primaryNorm = normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty())
        val isActiveAnchorArtist = primaryNorm.isNotEmpty() && snapBefore.positiveAnchors.any { anc ->
            normalizeTrackTastePart(anc.artists.firstOrNull()?.name.orEmpty()) == primaryNorm
        }
        val resolvedModelVer = if (effectiveSource == WaveEngineSource.OUR_SERVER.name) {
            startSnap?.remoteModelVersion
                ?: fallbackMeta?.remoteModelVersion
                ?: lastServerModelVersion?.takeIf { it > 0 }
                ?: (artistMap?.version ?: 0)
        } else {
            artistMap?.version ?: 0
        }
        store.recordOutcome(
            WaveTelemetryOutcomeInput(
                track = track,
                mode = resolveTelemetryMode(currentWaveSeeds),
                source = effectiveSource,
                phase = effectivePhase,
                shiftRatio = effectiveShift,
                reasonCode = effectiveReason,
                listenedMs = listenedMs,
                durationMs = durationMs,
                endReason = endReason,
                verdict = verdict,
                liked = liked,
                disliked = disliked,
                notInMood = notInMood,
                isForeground = isForeground,
                likedBefore = startSnap?.isLikedBeforePlay ?: isTrackCurrentlyLiked(track),
                softLikedBefore = startSnap?.isSoftLikedBeforePlay ?: false,
                activeAnchorArtist = isActiveAnchorArtist,
                seekBack = seekBack,
                seekForward = seekForward,
                replays = replays,
                audioFeatures = audioFeatures,
                itemVerifyToken = effectiveVerifyToken,
                frozenFeatures = effectiveFeatures,
                priorScore = effectivePrior,
                personalOffset = effectivePersonal,
                propensity = startSnap?.propensity ?: fallbackMeta?.traceItem?.propensity ?: 1f,
                explored = startSnap?.explored ?: fallbackMeta?.traceItem?.explored ?: false,
                queuePos = (startSnap?.queuePos ?: fallbackMeta?.batchPos ?: 0).coerceAtLeast(0),
                acousticOffset = effectiveAcoustic,
                experimentName = startSnap?.experimentName ?: fallbackMeta?.experimentName,
                experimentArm = startSnap?.experimentArm ?: fallbackMeta?.experimentArm,
                basisEpoch = artistMap?.basisEpoch ?: 0,
                weightsEpoch = weightsEpoch,
                modelVer = resolvedModelVer,
            )
        )
    }
}
