package io.github.audiz.wave

import io.github.audiz.currentTimeMillis
import io.github.audiz.dsp.TrackAudioFeatures
import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.UserCollectionTasteBundle
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.localTimezoneOffsetMs
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.PlaybackEndReason
import io.github.audiz.player.PlaybackInteractionSnapshot
import io.github.audiz.player.PlaybackOutcomeDetails
import io.github.audiz.player.PlaybackQueueManager
import io.github.audiz.wave.microai.ArtistNameNormalizer
import io.github.audiz.wave.microai.ArtistVectorMap
import io.github.audiz.wave.microai.LocalTimeContext
import io.github.audiz.wave.microai.MicroAiTrainingEvent
import io.github.audiz.wave.microai.SessionRepulsionRing
import io.github.audiz.wave.microai.TasteModelStore
import io.github.audiz.wave.microai.WaveSwitchbackController
import io.github.audiz.wave.remote.RemoteWaveCoordinator
import io.github.audiz.wave.telemetry.WaveTelemetryQueueStore

internal data class OurWaveRuntimeDeps(
    val traceLogger: OurWaveTraceLogger? = null,
    val telemetryQueueStore: WaveTelemetryQueueStore? = null,
    val getTrackAudioFeatures: (FullTrackInfo) -> TrackAudioFeatures? = { null },
    val tasteModelStore: TasteModelStore? = null,
    val remoteWaveCoordinator: RemoteWaveCoordinator? = null,
    val experimentController: WaveSwitchbackController? = null,
    val getArtistVectorMap: () -> ArtistVectorMap? = { null },
    val getLikedTracksVersion: () -> Long = { -1L },
    val getLikedTracksSnapshot: () -> List<LikedTrackEntry> = { emptyList() },
    val getCollectionVersion: () -> Long = { 0L },
    val getCollectionSignalsSnapshot: () -> UserCollectionTasteBundle = { UserCollectionTasteBundle.EMPTY },
    val getHiddenArtistsVersion: () -> Long = { -1L },
    val getHiddenArtistsSnapshot: () -> Set<String> = { emptySet() },
    val getSimilarityGraphSnapshot: () -> ArtistSimilarityGraph = { ArtistSimilarityGraph.EMPTY },
    val isTrackCurrentlyLiked: (FullTrackInfo) -> Boolean = { true },
)

internal class OurWaveFeedbackCoordinator(
    private val onWaveAnchorSkip: ((anchorArtists: List<String>, skippedArtist: String) -> Unit)?,
    private val onWaveAnchorPositive: ((anchorTracks: List<FullTrackInfo>, targetTrack: FullTrackInfo, liked: Boolean) -> Unit)?,
    private val getCurrentWaveSeeds: () -> List<String>,
    private val getEffectiveWaveSource: () -> WaveEngineSource?,
    private val getCurrentWaveTrack: () -> FullTrackInfo?,
    private val getOurWaveAnchorTrack: () -> FullTrackInfo?,
    private val getTrackPlayId: (String) -> String?,
    private val isOurWaveActiveNow: () -> Boolean,
    private val onDropOriginSeedFromTail: (String) -> Unit,
    private val onPruneRejectedTracksFromTail: (Boolean) -> Unit,
    private val onPruneSimilarTracksFromTail: (Int, String, String?) -> Unit,
    private val onBoostSimilarTracksInTail: (FullTrackInfo) -> Unit,
    private val onRebuildTail: (FullTrackInfo?, FullTrackInfo, String?) -> Unit,
) {
    val sessionMood = OurWaveSessionMood()
    val sessionRepulsionRing = SessionRepulsionRing()
    var deps: OurWaveRuntimeDeps = OurWaveRuntimeDeps()
        private set

    private var preLockedTrackId: String? = null
    private var preLockedMoodAction: SessionMoodAction? = null
    private var pendingManualFocusTrackId: String? = null
    private val sessionReinforcedTrackKeys = LinkedHashSet<String>()
    private val sessionArtistOutcomeCounts = HashMap<String, Int>()
    private val batchMetaByTrackId = LinkedHashMap<String, WaveQueuedTrackMeta>()
    private var activeWaveStartSnapshot: WaveTrackStartSnapshot? = null
    private var likedDuringCurrentPlayTrackId: String? = null
    private var dislikedDuringCurrentPlayTrackId: String? = null
    private var lastEvaluatedOurWavePlayId: String? = null

    fun updateDeps(transform: OurWaveRuntimeDeps.() -> OurWaveRuntimeDeps) {
        deps = deps.transform()
    }

    fun resetOnInstallInitialTracks(seeds: List<String>) {
        preLockedTrackId = null
        preLockedMoodAction = null
        pendingManualFocusTrackId = null
        sessionReinforcedTrackKeys.clear()
        sessionArtistOutcomeCounts.clear()
        sessionMood.reset()
        sessionRepulsionRing.reset()
        deps.remoteWaveCoordinator?.resetSessionEvents()
        likedDuringCurrentPlayTrackId = null
        dislikedDuringCurrentPlayTrackId = null
        lastEvaluatedOurWavePlayId = null
        if (OurWaveSeeds.isOurWaveSeeds(seeds)) {
            deps.telemetryQueueStore?.startNewSession()
            val soloRemoteMode = deps.remoteWaveCoordinator?.isConnectedAndEnabled == true &&
                deps.remoteWaveCoordinator?.isAbTestEnabled == false
            if (!soloRemoteMode) {
                deps.experimentController?.onNewSessionStarted()
            }
        }
    }

    fun resetForNewBatchStart(
        seeds: List<String>,
        restoredTrack: FullTrackInfo?,
        anchorTrack: FullTrackInfo?,
        sceneAnchorTracks: List<FullTrackInfo>,
        sceneFamilyId: Int,
    ) {
        preLockedTrackId = null
        preLockedMoodAction = null
        pendingManualFocusTrackId = null
        sessionReinforcedTrackKeys.clear()
        sessionArtistOutcomeCounts.clear()
        sessionMood.reset()
        sessionRepulsionRing.reset()
        deps.tasteModelStore?.resetSessionLearningWindow()
        deps.remoteWaveCoordinator?.resetSessionEvents()
        deps.telemetryQueueStore?.startNewSession()
        dislikedDuringCurrentPlayTrackId = null

        val waveModeForSeed = OurWaveSeeds.modeForSeeds(seeds)
        val initialAnchors: List<Pair<FullTrackInfo, Int>> = when {
            sceneAnchorTracks.isNotEmpty() -> sceneAnchorTracks.take(2).map { it to sceneFamilyId }
            restoredTrack != null &&
                restoredTrack.artists.firstOrNull()?.name?.isNotBlank() == true &&
                (waveModeForSeed == OurWaveMode.PERSONAL || waveModeForSeed == OurWaveMode.TRACK) -> {
                val map = deps.getArtistVectorMap()
                val rawArtist = restoredTrack.artists.firstOrNull()?.name.orEmpty()
                val slot = map?.resolveTrackSlots(restoredTrack.artists, rawArtist)?.primarySlot ?: -1
                val fam = if (slot >= 0 && map != null) map.familyId(slot) else 0
                listOf(restoredTrack to fam)
            }
            else -> emptyList()
        }
        val isRestoredPersonalAnchor = sceneAnchorTracks.isEmpty() &&
            restoredTrack != null &&
            waveModeForSeed == OurWaveMode.PERSONAL
        for ((anc, ancFamilyId) in initialAnchors) {
            val dur = anc.durationMs.takeIf { it > 0L } ?: 210_000L
            if (isRestoredPersonalAnchor) {
                sessionMood.seedRestoredStartAnchor(
                    track = anc,
                    familyId = ancFamilyId,
                )
            } else {
                sessionMood.onTrackOutcome(
                    track = anc,
                    listenedMs = dur,
                    durationMs = dur,
                    completed = true,
                    familyId = ancFamilyId,
                )
            }
            deps.remoteWaveCoordinator?.recordSessionEvent(
                track = anc,
                endReason = PlaybackEndReason.NATURAL_END,
                isForeground = true,
                listenedMs = dur,
                durationMs = dur,
                replays = 0,
                seekBack = 0,
                seekForward = 0,
                liked = false,
                manualPick = true,
                phase = WaveMoodPhase.LOCKED.name,
            )
        }
        lastEvaluatedOurWavePlayId = null
        deps.traceLogger?.recordSessionStart(
            mode = OurWaveSeeds.modeForSeeds(seeds),
            seeds = seeds,
            anchor = (anchorTrack ?: restoredTrack)?.let { t ->
                val a = t.artists.firstOrNull()?.name?.trim().orEmpty()
                if (a.isNotEmpty()) "$a — ${t.title}" else t.title
            },
        )
    }

    fun clearReinforcedKeys() {
        sessionReinforcedTrackKeys.clear()
    }

    fun recordBatchMoodFeedback(result: OurWaveBatchResult) {
        sessionMood.registerBatchOrigins(result.trackOriginSeeds)
        if (result.anchorOriginSeedKeys.isNotEmpty()) {
            sessionMood.recordActiveAnchorOrigins(result.anchorOriginSeedKeys)
        }
        sessionMood.recordExploredClusters(result.exploredClusterKeys, result.totalAvailableClusters)
        result.tracks.forEachIndexed { idx, track ->
            val normId = normalizeCanonicalTrackId(track.id)
            if (normId.isNotEmpty()) {
                batchMetaByTrackId[normId] = WaveQueuedTrackMeta(
                    batchId = result.batchId,
                    batchPos = idx,
                    traceItem = result.traceItemsByTrackId[normId],
                    source = result.effectiveSource.name,
                    abTest = result.abTestEnabled,
                    experimentName = result.switchbackExp,
                    experimentArm = result.switchbackArm,
                    experimentBlockId = result.switchbackBlockId,
                    batchPhase = result.batchPhase,
                    batchShiftRatio = result.batchShiftRatio,
                    remoteModelVersion = result.remoteModelVersion,
                )
            }
        }
        while (batchMetaByTrackId.size > MAX_SESSION_REINFORCED_KEYS) {
            val it = batchMetaByTrackId.entries.iterator()
            if (!it.hasNext()) break
            it.next()
            it.remove()
        }
    }

    fun captureTrackStartSnapshot(
        trackId: String,
        currentTrack: FullTrackInfo?,
        waveCurrentIndex: Int,
        wavePastTracks: List<FullTrackInfo>,
        freshBeforePlay: Float?,
        artistWeightBeforePlay: Float?,
        isLikedBeforePlay: Boolean,
        isSoftLikedBeforePlay: Boolean,
    ) {
        val normId = normalizeCanonicalTrackId(trackId)
        val meta = if (normId.isNotEmpty()) batchMetaByTrackId[normId] else null
        val current = currentTrack?.takeIf { PlaybackQueueManager.isSameTrack(it, trackId) }
        activeWaveStartSnapshot = WaveSessionOutcomeReporter.buildTrackStartSnapshot(
            trackId = trackId,
            currentTrack = current,
            waveCurrentIndex = waveCurrentIndex,
            meta = meta,
            sessionSnapshot = sessionMood.snapshot(),
            originSeedFor = sessionMood::originSeedFor,
            wavePastTracks = wavePastTracks,
            currentWaveSeeds = getCurrentWaveSeeds(),
            effectiveWaveSource = getEffectiveWaveSource(),
            ourWaveAnchorTrack = getOurWaveAnchorTrack(),
            freshBeforePlay = freshBeforePlay,
            artistWeightBeforePlay = artistWeightBeforePlay,
            isLikedBeforePlay = isLikedBeforePlay,
            isSoftLikedBeforePlay = isSoftLikedBeforePlay,
            artistMap = deps.getArtistVectorMap(),
            tasteStore = deps.tasteModelStore,
            repulsionRing = sessionRepulsionRing,
            similarityGraph = deps.getSimilarityGraphSnapshot(),
            likesVersion = deps.getLikedTracksVersion(),
            getLikes = deps.getLikedTracksSnapshot,
            collectionVersion = deps.getCollectionVersion(),
            getCollectionSignals = deps.getCollectionSignalsSnapshot,
            hiddenVersion = deps.getHiddenArtistsVersion(),
            getHiddenArtists = deps.getHiddenArtistsSnapshot,
            resolveTrackVector = deps.remoteWaveCoordinator?.let { rc -> { id -> rc.trackVectorFor(id) } },
        )
        likedDuringCurrentPlayTrackId = null
        dislikedDuringCurrentPlayTrackId = null
        if (pendingManualFocusTrackId != null &&
            current?.let { PlaybackQueueManager.isSameTrack(it, pendingManualFocusTrackId) } != true
        ) {
            pendingManualFocusTrackId = null
        }
    }

    fun markPendingManualFocus(track: FullTrackInfo) {
        pendingManualFocusTrackId = track.id
    }

    fun onManualFocusMilestone(
        current: FullTrackInfo,
        listenedMs: Long,
        durationMs: Long,
        interaction: PlaybackInteractionSnapshot?,
    ) {
        val pendingId = pendingManualFocusTrackId ?: return
        if (!PlaybackQueueManager.isSameTrack(current, pendingId)) return
        pendingManualFocusTrackId = null
        val vectorMap = deps.getArtistVectorMap()
        val rawArtist = current.artists.firstOrNull()?.name.orEmpty()
        val artistSlot = vectorMap?.resolveTrackSlots(current.artists, rawArtist)?.primarySlot ?: -1
        val familyId = if (artistSlot >= 0 && vectorMap != null) vectorMap.familyId(artistSlot) else 0
        val action = sessionMood.onManualTrackFocus(
            track = current,
            familyId = familyId,
            isRelatedAnchor = buildAnchorRelationMatcher(vectorMap, artistSlot),
        )
        val dur = durationMs.takeIf { it > 0L } ?: current.durationMs.takeIf { it > 0L } ?: 210_000L
        deps.remoteWaveCoordinator?.recordSessionEvent(
            track = current,
            endReason = PlaybackEndReason.NATURAL_END,
            isForeground = interaction?.isForeground ?: true,
            listenedMs = listenedMs.coerceAtLeast(10_000L),
            durationMs = dur,
            replays = interaction?.replayCount ?: 0,
            seekBack = interaction?.seekBackCount ?: 0,
            seekForward = interaction?.seekForwardCount ?: 0,
            liked = likedDuringCurrentPlayTrackId?.let { PlaybackQueueManager.isSameTrack(current, it) } == true,
            manualPick = true,
            phase = sessionMood.phase.name,
        )
        if (action.shouldRebuildTail) {
            onRebuildTail(
                current,
                current,
                action.reason ?: "ручной выбор «${current.title}»",
            )
        }
    }

    fun onTrackListenMilestone(
        current: FullTrackInfo,
        listenedMs: Long,
        durationMs: Long,
        interaction: PlaybackInteractionSnapshot?,
    ) {
        if (preLockedTrackId == current.id) return
        val currentPhase = sessionMood.phase
        if (currentPhase != WaveMoodPhase.EXPLORING && currentPhase != WaveMoodPhase.SHIFTING) return
        preLockedTrackId = current.id
        val moodAction = evaluateOutcome(
            track = current,
            listenedMs = listenedMs,
            durationMs = durationMs,
            completed = false,
            endReason = PlaybackEndReason.NATURAL_END,
            seekBackCount = interaction?.seekBackCount ?: 0,
            seekForwardCount = interaction?.seekForwardCount ?: 0,
            replayCount = interaction?.replayCount ?: 0,
            isForeground = interaction?.isForeground ?: true,
            consumeStartSnapshot = false,
            updateSessionMood = true,
            trainAndLogDetailed = false,
            recordOutcomeTrace = false,
        )
        if (moodAction.shouldRebuildTail) {
            // Tail rebuild runs now while the track is still playing; prevent a duplicate rebuild at 100% completion.
            preLockedMoodAction = moodAction.copy(shouldRebuildTail = false)
            onRebuildTail(
                current,
                current,
                moodAction.reason ?: "вайб пойман заранее",
            )
        } else {
            preLockedMoodAction = moodAction
        }
    }

    fun processNotInMoodFeedback(
        track: FullTrackInfo,
        isStillCurrent: Boolean,
        interaction: PlaybackInteractionSnapshot?,
    ): SessionMoodAction {
        val rawArtist = track.artists.firstOrNull()?.name.orEmpty()
        val artistKey = ArtistNameNormalizer.normalizeArtistMatchKey(rawArtist)
        val map = deps.getArtistVectorMap()
        val artistSlot = map?.resolveTrackSlots(track.artists, rawArtist)?.primarySlot ?: -1

        sessionRepulsionRing.recordSkip(
            artistKey = artistKey,
            artistSlot = artistSlot,
            artistAffinity = 0f,
            explicitNotInMood = true,
        )
        deps.tasteModelStore?.resetAutoplayStreak()

        val snapBefore = sessionMood.snapshot()
        val famId = if (artistSlot >= 0 && map != null) map.familyId(artistSlot) else 0
        val action = sessionMood.onNotInMood(track, familyId = famId)
        onPruneSimilarTracksFromTail(artistSlot, artistKey, track.id)
        onPruneRejectedTracksFromTail(true)
        deps.remoteWaveCoordinator?.recordSessionEvent(
            track = track,
            endReason = PlaybackEndReason.NOT_IN_MOOD,
            isForeground = interaction?.isForeground ?: true,
            listenedMs = interaction?.listenedMs ?: 0L,
            durationMs = track.durationMs,
            replays = interaction?.replayCount ?: 0,
            seekBack = interaction?.seekBackCount ?: 0,
            seekForward = interaction?.seekForwardCount ?: 0,
            liked = false,
            notInMood = true,
            phase = sessionMood.phase.name,
        )

        if (isStillCurrent) {
            val startSnap = activeWaveStartSnapshot?.takeIf { PlaybackQueueManager.isSameTrack(track, it.trackId) }
            recordTelemetryOutcome(
                track = track,
                startSnap = startSnap,
                snapBefore = snapBefore,
                listenedMs = interaction?.listenedMs ?: 0L,
                durationMs = track.durationMs,
                endReason = "NOT_IN_MOOD",
                verdict = "SKIP",
                liked = false,
                disliked = false,
                notInMood = true,
                isForeground = interaction?.isForeground ?: true,
                seekBack = interaction?.seekBackCount ?: 0,
                seekForward = interaction?.seekForwardCount ?: 0,
                replays = interaction?.replayCount ?: 0,
            )
            recordOutcomeTrace(
                track = track,
                listenedMs = interaction?.listenedMs ?: 0L,
                durationMs = track.durationMs,
                completed = false,
                liked = false,
                verdict = "NOT_IN_MOOD",
                endReason = PlaybackEndReason.NOT_IN_MOOD.name,
                isForeground = interaction?.isForeground ?: true,
                seekBackCount = interaction?.seekBackCount ?: 0,
                seekForwardCount = interaction?.seekForwardCount ?: 0,
                replayCount = interaction?.replayCount ?: 0,
                phaseBefore = snapBefore.phase,
                confBefore = snapBefore.moodConfidence,
                action = action,
                consumeStartSnapshot = true,
                recordDetailedOutcome = true,
            )
            if (preLockedTrackId == track.id) {
                preLockedTrackId = null
                preLockedMoodAction = null
            }
            if (likedDuringCurrentPlayTrackId?.let { PlaybackQueueManager.isSameTrack(track, it) } == true) {
                likedDuringCurrentPlayTrackId = null
            }
            if (dislikedDuringCurrentPlayTrackId?.let { PlaybackQueueManager.isSameTrack(track, it) } == true) {
                dislikedDuringCurrentPlayTrackId = null
            }
        }
        return action
    }

    fun onTrackLikeChanged(
        track: FullTrackInfo,
        liked: Boolean,
        isCurrent: Boolean,
        interaction: PlaybackInteractionSnapshot?,
    ) {
        if (!liked) {
            if (isCurrent && likedDuringCurrentPlayTrackId?.let { PlaybackQueueManager.isSameTrack(track, it) } == true) {
                likedDuringCurrentPlayTrackId = null
            }
            return
        }
        if (!isOurWaveActiveNow()) return
        val snapBefore = sessionMood.snapshot()
        val phaseBefore = snapBefore.phase
        val confBefore = snapBefore.moodConfidence
        if (phaseBefore == WaveMoodPhase.LOCKED) {
            maybeReinforceLockedVibe(snapBefore, track, liked = true)
        } else {
            markTrackReinforcedOnceInSession(track)
        }
        val likedMap = deps.getArtistVectorMap()
        val likedSlot = likedMap?.resolveTrackSlots(track.artists, track.artists.firstOrNull()?.name.orEmpty())?.primarySlot ?: -1
        val likedFamilyId = if (likedSlot >= 0 && likedMap != null) likedMap.familyId(likedSlot) else 0
        val action = sessionMood.onTrackLiked(
            track = track,
            familyId = likedFamilyId,
            isRelatedAnchor = buildAnchorRelationMatcher(likedMap, likedSlot),
        )
        if (isCurrent) {
            // Defer preference update to final outcome so accidental like->unlike does not pollute taste.
            likedDuringCurrentPlayTrackId = track.id
        }
        val activeInteraction = interaction.takeIf { isCurrent }
        recordOutcomeTrace(
            track = track,
            listenedMs = activeInteraction?.listenedMs ?: 0L,
            durationMs = track.durationMs,
            completed = false,
            liked = true,
            verdict = "LIKED",
            endReason = "LIKED",
            isForeground = activeInteraction?.isForeground ?: true,
            seekBackCount = activeInteraction?.seekBackCount ?: 0,
            seekForwardCount = activeInteraction?.seekForwardCount ?: 0,
            replayCount = activeInteraction?.replayCount ?: 0,
            phaseBefore = phaseBefore,
            confBefore = confBefore,
            action = action,
            consumeStartSnapshot = false,
            recordDetailedOutcome = false,
        )
        if (action.shouldRebuildTail) {
            val current = getCurrentWaveTrack() ?: track
            onRebuildTail(track, current, action.reason)
        } else {
            onBoostSimilarTracksInTail(track)
        }
    }

    fun markActiveTrackDisliked(trackId: String) {
        if (!isOurWaveActiveNow()) return
        val current = getCurrentWaveTrack() ?: return
        if (PlaybackQueueManager.isSameTrack(current, trackId)) {
            dislikedDuringCurrentPlayTrackId = current.id
        }
    }

    fun onRecommendationHiddenFeedback(
        track: FullTrackInfo,
        hiddenArtistName: String?,
        normArtist: String,
        isOurWaveActive: Boolean,
    ) {
        if (isOurWaveActive) {
            val current = getCurrentWaveTrack()
            val currentMatchesTrack = current != null && PlaybackQueueManager.isSameTrack(current, track.id)
            val currentMatchesArtist = current != null && normArtist.isNotEmpty() &&
                current.artists.flatMap { it.name.split(",") }.any {
                    normalizeTrackTastePart(it) == normArtist
                }
            if (currentMatchesTrack || currentMatchesArtist) {
                dislikedDuringCurrentPlayTrackId = current?.id
            }
        }
        if (hiddenArtistName != null) {
            val hiddenKey = ArtistNameNormalizer.normalizeArtistMatchKey(hiddenArtistName)
            if (hiddenKey.isNotEmpty()) {
                deps.tasteModelStore?.recordExplicitArtistPreference(
                    artistKey = hiddenKey,
                    positive = false,
                    weight = 1.5f,
                )
            }
            val map = deps.getArtistVectorMap()
            val hiddenSlot = map?.findSlotByName(hiddenArtistName) ?: -1
            onPruneSimilarTracksFromTail(hiddenSlot, hiddenKey, null)
        }
        if (isOurWaveActive) {
            // Do not evaluate outcome here: removing an active track triggers skipWaveTrack() with actual listenedMs.
            sessionMood.originSeedFor(track.id)?.let(onDropOriginSeedFromTail)
        }
    }

    fun evaluateSkipOutcome(
        oldTrack: FullTrackInfo,
        flushedStreamError: PlaybackOutcomeDetails?,
        interaction: PlaybackInteractionSnapshot?,
    ): SessionMoodAction {
        val oldListenedMs = flushedStreamError?.listenedMs ?: interaction?.listenedMs ?: 0L
        val oldDurationMs = flushedStreamError?.durationMs?.takeIf { it > 0L }
            ?: oldTrack.durationMs.takeIf { it > 0L }
            ?: (interaction?.durationMs ?: 0L)
        val (wasPreLocked, savedPreLockedAction) = consumePreLockedState(oldTrack.id)
        val skippedBeforeAudio = flushedStreamError == null &&
            interaction != null &&
            !interaction.playbackConfirmed
        return evaluateOutcome(
            track = oldTrack,
            listenedMs = oldListenedMs,
            durationMs = oldDurationMs,
            completed = false,
            endReason = flushedStreamError?.endReason ?: PlaybackEndReason.USER_SKIP,
            seekBackCount = flushedStreamError?.seekBackCount ?: interaction?.seekBackCount ?: 0,
            seekForwardCount = flushedStreamError?.seekForwardCount ?: interaction?.seekForwardCount ?: 0,
            replayCount = flushedStreamError?.replayCount ?: interaction?.replayCount ?: 0,
            isForeground = flushedStreamError?.isForeground ?: interaction?.isForeground ?: true,
            skippedBeforeAudio = skippedBeforeAudio,
            updateSessionMood = !wasPreLocked,
            trainAndLogDetailed = true,
            precomputedMoodAction = savedPreLockedAction,
        )
    }

    fun evaluateNaturalCompletion(
        current: FullTrackInfo,
        flushed: PlaybackOutcomeDetails?,
        fallbackDurationMs: Long,
    ): SessionMoodAction {
        val (wasPreLocked, savedPreLockedAction) = consumePreLockedState(current.id)
        val dur = flushed?.durationMs?.takeIf { it > 0L }
            ?: current.durationMs.takeIf { it > 0L }
            ?: fallbackDurationMs
        val actualListened = flushed?.listenedMs ?: dur
        return evaluateOutcome(
            track = current,
            listenedMs = actualListened,
            durationMs = dur,
            completed = flushed?.completed ?: true,
            endReason = flushed?.endReason ?: PlaybackEndReason.NATURAL_END,
            seekBackCount = flushed?.seekBackCount ?: 0,
            seekForwardCount = flushed?.seekForwardCount ?: 0,
            replayCount = flushed?.replayCount ?: 0,
            isForeground = flushed?.isForeground ?: true,
            updateSessionMood = !wasPreLocked,
            trainAndLogDetailed = true,
            precomputedMoodAction = savedPreLockedAction,
        )
    }

    private fun consumePreLockedState(trackId: String): Pair<Boolean, SessionMoodAction?> {
        val wasPreLocked = preLockedTrackId == trackId
        val savedAction = if (wasPreLocked) preLockedMoodAction else null
        preLockedTrackId = null
        preLockedMoodAction = null
        return wasPreLocked to savedAction
    }

    private fun evaluateOutcome(
        track: FullTrackInfo,
        listenedMs: Long,
        durationMs: Long,
        completed: Boolean,
        endReason: PlaybackEndReason = if (completed) PlaybackEndReason.NATURAL_END else PlaybackEndReason.USER_SKIP,
        seekBackCount: Int = 0,
        seekForwardCount: Int = 0,
        replayCount: Int = 0,
        isForeground: Boolean = true,
        skippedBeforeAudio: Boolean = false,
        consumeStartSnapshot: Boolean = true,
        updateSessionMood: Boolean = true,
        trainAndLogDetailed: Boolean = true,
        recordOutcomeTrace: Boolean = true,
        precomputedMoodAction: SessionMoodAction? = null,
    ): SessionMoodAction {
        val snapBefore = sessionMood.snapshot()
        val phaseBefore = snapBefore.phase
        val confBefore = snapBefore.moodConfidence
        if (consumeStartSnapshot && trainAndLogDetailed) {
            val playId = getTrackPlayId(track.id)
            if (playId != null) {
                if (playId == lastEvaluatedOurWavePlayId) {
                    return SessionMoodAction()
                }
                lastEvaluatedOurWavePlayId = playId
            }
        }
        if (isIgnoredEndReason(endReason)) {
            recordIgnoredOutcome(
                track = track,
                snapBefore = snapBefore,
                listenedMs = listenedMs,
                durationMs = durationMs,
                endReason = endReason,
                seekBackCount = seekBackCount,
                seekForwardCount = seekForwardCount,
                replayCount = replayCount,
                isForeground = isForeground,
                consumeStartSnapshot = consumeStartSnapshot,
                trainAndLogDetailed = trainAndLogDetailed,
            )
            return SessionMoodAction()
        }

        val verdict = classifyTrackListen(
            listenedMs = listenedMs,
            durationMs = durationMs,
            completed = completed,
            seekForwardCount = seekForwardCount,
        )
        val startSnap = activeWaveStartSnapshot?.takeIf { PlaybackQueueManager.isSameTrack(track, it.trackId) }
        val rawArtist = track.artists.firstOrNull()?.name.orEmpty()
        val artistKey = startSnap?.candidateArtistKey?.takeIf { it.isNotEmpty() }
            ?: ArtistNameNormalizer.normalizeArtistMatchKey(rawArtist)
        val vectorMap = deps.getArtistVectorMap()
        val artistSlot = startSnap?.candidateArtistSlot?.takeIf { it >= 0 }
            ?: vectorMap?.resolveTrackSlots(track.artists, rawArtist)?.primarySlot
            ?: -1
        val outcomeFamilyId = if (artistSlot >= 0 && vectorMap != null) {
            vectorMap.familyId(artistSlot)
        } else {
            0
        }

        val action = if (updateSessionMood) {
            applySessionMoodUpdate(
                track = track,
                snapBefore = snapBefore,
                verdict = verdict,
                listenedMs = listenedMs,
                durationMs = durationMs,
                completed = completed,
                seekForwardCount = seekForwardCount,
                artistKey = artistKey,
                artistSlot = artistSlot,
                outcomeFamilyId = outcomeFamilyId,
                vectorMap = vectorMap,
            )
        } else {
            precomputedMoodAction ?: SessionMoodAction()
        }

        val likedFlag = likedDuringCurrentPlayTrackId?.let { PlaybackQueueManager.isSameTrack(track, it) } == true &&
            deps.isTrackCurrentlyLiked(track)
        val dislikedFlag = dislikedDuringCurrentPlayTrackId?.let { PlaybackQueueManager.isSameTrack(track, it) } == true
        if (consumeStartSnapshot && likedDuringCurrentPlayTrackId?.let { PlaybackQueueManager.isSameTrack(track, it) } == true) {
            likedDuringCurrentPlayTrackId = null
        }
        if (consumeStartSnapshot && dislikedFlag) {
            dislikedDuringCurrentPlayTrackId = null
        }

        if (trainAndLogDetailed) {
            recordLearningAndRemoteOutcome(
                track = track,
                startSnap = startSnap,
                snapBefore = snapBefore,
                vectorMap = vectorMap,
                artistKey = artistKey,
                artistSlot = artistSlot,
                verdict = verdict,
                endReason = endReason,
                listenedMs = listenedMs,
                durationMs = durationMs,
                completed = completed,
                likedFlag = likedFlag,
                dislikedFlag = dislikedFlag,
                isForeground = isForeground,
                skippedBeforeAudio = skippedBeforeAudio,
                seekBackCount = seekBackCount,
                seekForwardCount = seekForwardCount,
                replayCount = replayCount,
            )
        }
        if (recordOutcomeTrace) {
            recordOutcomeTrace(
                track = track,
                listenedMs = listenedMs,
                durationMs = durationMs,
                completed = completed,
                liked = likedFlag,
                verdict = if (dislikedFlag) "DISLIKE" else verdict.name,
                endReason = if (dislikedFlag) "DISLIKE" else endReason.name,
                isForeground = isForeground,
                seekBackCount = seekBackCount,
                seekForwardCount = seekForwardCount,
                replayCount = replayCount,
                phaseBefore = startSnap?.phaseAtStart ?: phaseBefore,
                confBefore = confBefore,
                action = action,
                consumeStartSnapshot = consumeStartSnapshot,
                recordDetailedOutcome = trainAndLogDetailed,
            )
        }
        return action
    }

    private fun isIgnoredEndReason(endReason: PlaybackEndReason): Boolean =
        endReason == PlaybackEndReason.STREAM_ERROR ||
            endReason == PlaybackEndReason.STOPPED_OR_CLOSED ||
            endReason == PlaybackEndReason.FOCUS_LOSS ||
            endReason == PlaybackEndReason.NOT_IN_MOOD ||
            endReason == PlaybackEndReason.USER_PICKED_OTHER

    private fun recordIgnoredOutcome(
        track: FullTrackInfo,
        snapBefore: OurWaveSessionSnapshot,
        listenedMs: Long,
        durationMs: Long,
        endReason: PlaybackEndReason,
        seekBackCount: Int,
        seekForwardCount: Int,
        replayCount: Int,
        isForeground: Boolean,
        consumeStartSnapshot: Boolean,
        trainAndLogDetailed: Boolean,
    ) {
        if (trainAndLogDetailed && endReason == PlaybackEndReason.USER_PICKED_OTHER) {
            val ignoredStartSnap = activeWaveStartSnapshot?.takeIf { PlaybackQueueManager.isSameTrack(track, it.trackId) }
            recordTelemetryOutcome(
                track = track,
                startSnap = ignoredStartSnap,
                snapBefore = snapBefore,
                listenedMs = listenedMs,
                durationMs = durationMs,
                endReason = "USER_PICKED_OTHER",
                verdict = "IGN",
                liked = false,
                disliked = false,
                notInMood = false,
                isForeground = isForeground,
                seekBack = seekBackCount,
                seekForward = seekForwardCount,
                replays = replayCount,
            )
        }
        recordOutcomeTrace(
            track = track,
            listenedMs = listenedMs,
            durationMs = durationMs,
            completed = false,
            liked = false,
            verdict = "IGNORED",
            endReason = endReason.name,
            isForeground = isForeground,
            seekBackCount = seekBackCount,
            seekForwardCount = seekForwardCount,
            replayCount = replayCount,
            phaseBefore = snapBefore.phase,
            confBefore = snapBefore.moodConfidence,
            action = SessionMoodAction(),
            consumeStartSnapshot = consumeStartSnapshot,
            recordDetailedOutcome = trainAndLogDetailed,
        )
    }

    private fun applySessionMoodUpdate(
        track: FullTrackInfo,
        snapBefore: OurWaveSessionSnapshot,
        verdict: TrackListenVerdict,
        listenedMs: Long,
        durationMs: Long,
        completed: Boolean,
        seekForwardCount: Int,
        artistKey: String,
        artistSlot: Int,
        outcomeFamilyId: Int,
        vectorMap: ArtistVectorMap?,
    ): SessionMoodAction {
        // Update artist similarity graph only inside a locked vibe so exploring probes do not merge unrelated genres.
        if (snapBefore.phase == WaveMoodPhase.LOCKED && snapBefore.positiveAnchors.isNotEmpty()) {
            if (verdict == TrackListenVerdict.SKIP_NOT_IN_MOOD && listenedMs < 20_000L) {
                val skippedArtist = track.artists.firstOrNull()?.name?.trim().orEmpty()
                if (skippedArtist.isNotEmpty()) {
                    val anchors = snapBefore.positiveAnchors
                        .mapNotNull { it.artists.firstOrNull()?.name?.trim()?.takeIf { n -> n.isNotEmpty() } }
                        .distinct()
                    if (anchors.isNotEmpty()) {
                        onWaveAnchorSkip?.invoke(anchors, skippedArtist)
                    }
                }
            } else if (verdict == TrackListenVerdict.POSITIVE_VIBE) {
                maybeReinforceLockedVibe(snapBefore, track, liked = false)
            }
        }
        val isKnownFav = deps.isTrackCurrentlyLiked(track) ||
            (artistKey.isNotEmpty() && deps.tasteModelStore?.snapshotAggregated()?.artistTaste?.get(artistKey)
                ?.let { it.posW > it.negW && it.posW >= 1.0f } == true)
        return sessionMood.onTrackOutcome(
            track = track,
            listenedMs = listenedMs,
            durationMs = durationMs,
            completed = completed,
            seekForwardCount = seekForwardCount,
            familyId = outcomeFamilyId,
            isKnownFavorite = isKnownFav,
            isRelatedAnchor = buildAnchorRelationMatcher(vectorMap, artistSlot),
        )
    }

    private fun recordLearningAndRemoteOutcome(
        track: FullTrackInfo,
        startSnap: WaveTrackStartSnapshot?,
        snapBefore: OurWaveSessionSnapshot,
        vectorMap: ArtistVectorMap?,
        artistKey: String,
        artistSlot: Int,
        verdict: TrackListenVerdict,
        endReason: PlaybackEndReason,
        listenedMs: Long,
        durationMs: Long,
        completed: Boolean,
        likedFlag: Boolean,
        dislikedFlag: Boolean,
        isForeground: Boolean,
        skippedBeforeAudio: Boolean = false,
        seekBackCount: Int,
        seekForwardCount: Int,
        replayCount: Int,
    ) {
        val itemVecForLearning = deps.remoteWaveCoordinator?.trackVectorFor(track.id)
            ?: vectorMap?.let { vMap ->
                val buf = FloatArray(ArtistVectorMap.DIM)
                if (vMap.resolveTrackVectorInto(track.artists, track.artists.firstOrNull()?.name.orEmpty(), buf) != null) {
                    buf
                } else if (artistSlot >= 0) {
                    vMap.decodeVector(artistSlot)
                } else {
                    null
                }
            }
        val effectiveSourceName = startSnap?.source
            ?: batchMetaByTrackId[normalizeCanonicalTrackId(track.id)]?.source
            ?: getEffectiveWaveSource()?.name
        val effectiveMode = startSnap?.candidateMode ?: OurWaveSeeds.modeForSeeds(getCurrentWaveSeeds())
        val isActiveAnchorArtist = artistKey.isNotEmpty() && snapBefore.positiveAnchors.any { anc ->
            normalizeTrackTastePart(anc.artists.firstOrNull()?.name.orEmpty()) == artistKey
        }
        val isLikedBeforePlay = startSnap?.isLikedBeforePlay ?: deps.isTrackCurrentlyLiked(track)
        val isSoftLikedBeforePlay = startSnap?.isSoftLikedBeforePlay ?: false
        val learnRes = deps.tasteModelStore?.recordOutcome(
            event = MicroAiTrainingEvent(
                artistKey = artistKey,
                artistSlot = artistSlot,
                artistAffinityBeforePlay = startSnap?.candidateArtistAffinity ?: 0f,
                featuresBeforePlay = startSnap?.candidateFeatures,
                mode = effectiveMode,
                phaseAtStart = startSnap?.frozenPhase ?: startSnap?.phaseAtStart ?: snapBefore.phase,
                isFocusedArtist = startSnap?.candidateFocusedArtist ?: false,
                endReason = endReason,
                listenedMs = listenedMs,
                durationMs = durationMs,
                completed = completed,
                liked = likedFlag,
                isForeground = isForeground,
                seekBackCount = seekBackCount,
                seekForwardCount = seekForwardCount,
                replayCount = replayCount,
                timeContext = LocalTimeContext.fromEpochMs(currentTimeMillis(), localTimezoneOffsetMs()),
                itemVector = itemVecForLearning,
                vectorEpoch = vectorMap?.basisEpoch ?: 0,
                isLikedBeforePlay = isLikedBeforePlay,
                isActiveAnchorArtist = isActiveAnchorArtist,
                // Keep calibrated feature weights fixed online; personal taste vector and artist deltas still adapt.
                updateFeatureWeights = false,
                skippedBeforeAudio = skippedBeforeAudio,
            ),
            repulsionRing = sessionRepulsionRing,
        )
        val isDiversityTrackableMode = effectiveMode == OurWaveMode.PERSONAL ||
            effectiveMode == OurWaveMode.TRACK ||
            effectiveMode == OurWaveMode.DISCOVER
        val isCleanOutcome = !skippedBeforeAudio && (
            verdict == TrackListenVerdict.POSITIVE_VIBE ||
                (verdict == TrackListenVerdict.SKIP_NOT_IN_MOOD && listenedMs >= 1_500L)
            )
        if (isDiversityTrackableMode && isCleanOutcome && artistKey.isNotEmpty()) {
            val prevCount = sessionArtistOutcomeCounts[artistKey] ?: 0
            sessionArtistOutcomeCounts[artistKey] = prevCount + 1
            val isFreshArtist = prevCount == 0 && !isActiveAnchorArtist && !isLikedBeforePlay && !isSoftLikedBeforePlay
            val isRepeatCore = prevCount >= 2 || (isActiveAnchorArtist && prevCount >= 1)
            if (isFreshArtist || isRepeatCore) {
                val famId = if (artistSlot >= 0 && vectorMap != null) vectorMap.familyId(artistSlot) else 0
                deps.tasteModelStore?.recordDiversityOutcome(
                    familyId = famId,
                    isFreshArtist = isFreshArtist,
                    isRepeatCore = isRepeatCore,
                    isPositive = verdict == TrackListenVerdict.POSITIVE_VIBE,
                )
            }
        }
        if (learnRes?.enteredRepulsionRing == true) {
            onPruneSimilarTracksFromTail(artistSlot, artistKey, track.id)
        }
        deps.remoteWaveCoordinator?.recordSessionEvent(
            track = track,
            endReason = endReason,
            isForeground = isForeground,
            listenedMs = listenedMs,
            durationMs = durationMs,
            replays = replayCount,
            seekBack = seekBackCount,
            seekForward = seekForwardCount,
            liked = likedFlag,
            disliked = dislikedFlag,
            phase = sessionMood.phase.name,
        )
        val telemetryEnd = if (dislikedFlag) "DISLIKE" else endReason.name
        val telemetryVerdict = when {
            dislikedFlag -> "SKIP"
            verdict == TrackListenVerdict.POSITIVE_VIBE -> "POS"
            verdict == TrackListenVerdict.SKIP_NOT_IN_MOOD -> "SKIP"
            else -> "NEUTRAL"
        }
        recordTelemetryOutcome(
            track = track,
            startSnap = startSnap,
            snapBefore = snapBefore,
            listenedMs = listenedMs,
            durationMs = durationMs,
            endReason = telemetryEnd,
            verdict = telemetryVerdict,
            liked = likedFlag,
            disliked = dislikedFlag,
            notInMood = false,
            isForeground = isForeground,
            skippedBeforeAudio = skippedBeforeAudio,
            seekBack = seekBackCount,
            seekForward = seekForwardCount,
            replays = replayCount,
        )
        val fallbackTrackMeta = batchMetaByTrackId[normalizeCanonicalTrackId(track.id)]
        val expName = startSnap?.experimentName ?: fallbackTrackMeta?.experimentName
        val expArm = startSnap?.experimentArm ?: fallbackTrackMeta?.experimentArm
        if (!expName.isNullOrBlank()) {
            deps.experimentController?.onEvaluatedOutcome(expArm)
        }
    }

    private fun recordOutcomeTrace(
        track: FullTrackInfo,
        listenedMs: Long,
        durationMs: Long,
        completed: Boolean,
        liked: Boolean,
        verdict: String,
        endReason: String = "",
        isForeground: Boolean = true,
        seekBackCount: Int = 0,
        seekForwardCount: Int = 0,
        replayCount: Int = 0,
        phaseBefore: WaveMoodPhase,
        confBefore: Float,
        action: SessionMoodAction,
        consumeStartSnapshot: Boolean = true,
        recordDetailedOutcome: Boolean = true,
    ) {
        val startSnap = activeWaveStartSnapshot?.takeIf { PlaybackQueueManager.isSameTrack(track, it.trackId) }
        if (consumeStartSnapshot && startSnap != null) {
            activeWaveStartSnapshot = null
        }
        val normId = normalizeCanonicalTrackId(track.id)
        val fallbackMeta = if (normId.isNotEmpty()) batchMetaByTrackId[normId] else null
        WaveSessionOutcomeReporter.recordOutcomeTrace(
            logger = deps.traceLogger,
            track = track,
            startSnap = startSnap,
            fallbackMeta = fallbackMeta,
            effectiveWaveSource = getEffectiveWaveSource(),
            sessionSnapshotAfter = sessionMood.snapshot(),
            originSeed = sessionMood.originSeedFor(track.id),
            listenedMs = listenedMs,
            durationMs = durationMs,
            completed = completed,
            liked = liked,
            verdict = verdict,
            endReason = endReason,
            isForeground = isForeground,
            seekBackCount = seekBackCount,
            seekForwardCount = seekForwardCount,
            replayCount = replayCount,
            phaseBefore = phaseBefore,
            confBefore = confBefore,
            action = action,
            recordDetailedOutcome = recordDetailedOutcome,
        )
    }

    private fun recordTelemetryOutcome(
        track: FullTrackInfo,
        startSnap: WaveTrackStartSnapshot?,
        snapBefore: OurWaveSessionSnapshot,
        listenedMs: Long,
        durationMs: Long,
        endReason: String,
        verdict: String,
        liked: Boolean,
        disliked: Boolean,
        notInMood: Boolean,
        isForeground: Boolean,
        skippedBeforeAudio: Boolean = false,
        seekBack: Int,
        seekForward: Int,
        replays: Int,
    ) {
        val normId = normalizeCanonicalTrackId(track.id)
        val fallbackMeta = if (normId.isNotEmpty()) batchMetaByTrackId[normId] else null
        WaveSessionOutcomeReporter.recordTelemetryOutcome(
            store = deps.telemetryQueueStore,
            track = track,
            currentWaveSeeds = getCurrentWaveSeeds(),
            startSnap = startSnap,
            fallbackMeta = fallbackMeta,
            effectiveWaveSource = getEffectiveWaveSource(),
            snapBefore = snapBefore,
            listenedMs = listenedMs,
            durationMs = durationMs,
            endReason = endReason,
            verdict = verdict,
            liked = liked,
            disliked = disliked,
            notInMood = notInMood,
            isForeground = isForeground,
            skippedBeforeAudio = skippedBeforeAudio,
            seekBack = seekBack,
            seekForward = seekForward,
            replays = replays,
            isTrackCurrentlyLiked = deps.isTrackCurrentlyLiked,
            audioFeatures = deps.getTrackAudioFeatures(track),
            artistMap = deps.getArtistVectorMap(),
            weightsEpoch = deps.tasteModelStore?.snapshotAggregated()?.weightsEpoch ?: 0,
            lastServerModelVersion = deps.remoteWaveCoordinator?.lastServerModelVersion,
        )
    }

    private fun buildAnchorRelationMatcher(
        map: ArtistVectorMap?,
        trackSlot: Int,
    ): ((FullTrackInfo) -> Boolean)? {
        if (map == null || trackSlot < 0) return null
        return { anchor ->
            val anchorRaw = anchor.artists.firstOrNull()?.name.orEmpty()
            val anchorSlot = map.resolveTrackSlots(anchor.artists, anchorRaw)?.primarySlot ?: -1
            if (anchorSlot < 0) {
                false
            } else {
                anchorSlot == trackSlot ||
                    map.localSimilarityToAnchor(trackSlot, anchorSlot) >= ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD
            }
        }
    }

    private fun maybeReinforceLockedVibe(
        snap: OurWaveSessionSnapshot,
        track: FullTrackInfo,
        liked: Boolean,
    ) {
        val callback = onWaveAnchorPositive ?: return
        if (snap.positiveAnchors.isEmpty()) return
        if (!markTrackReinforcedOnceInSession(track)) return
        callback.invoke(snap.positiveAnchors, track, liked)
    }

    private fun markTrackReinforcedOnceInSession(track: FullTrackInfo): Boolean {
        val key = track.id.trim().lowercase().ifEmpty {
            "${track.artists.firstOrNull()?.name.orEmpty().lowercase()}|${track.title.lowercase()}"
        }
        if (key.isEmpty() || !sessionReinforcedTrackKeys.add(key)) return false
        while (sessionReinforcedTrackKeys.size > MAX_SESSION_REINFORCED_KEYS) {
            val first = sessionReinforcedTrackKeys.firstOrNull() ?: break
            sessionReinforcedTrackKeys.remove(first)
        }
        return true
    }

    companion object {
        private const val MAX_SESSION_REINFORCED_KEYS = 256
    }
}
