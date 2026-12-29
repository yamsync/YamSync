package io.github.audiz.wave

import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.isValidTrackCompletion
import io.github.audiz.synchronized
import kotlin.math.abs

enum class WaveMoodPhase {
    EXPLORING,
    SHIFTING,
    LOCKED,
}

enum class TrackListenVerdict {
    SKIP_NOT_IN_MOOD,
    NEUTRAL,
    POSITIVE_VIBE,
}

data class SessionMoodAction(
    val shouldRebuildTail: Boolean = false,
    val dropOriginSeedId: String? = null,
    val reason: String? = null,
    val triggeredSkipStreak: Int = 0,
)

data class OurWaveSessionSnapshot(
    val phase: WaveMoodPhase = WaveMoodPhase.EXPLORING,
    val moodConfidence: Float = 0f,
    val positiveAnchors: List<FullTrackInfo> = emptyList(),
    val softAttentionAnchors: List<FullTrackInfo> = emptyList(),
    val rejectedSeedIds: Set<String> = emptySet(),
    val cooledGenres: Set<String> = emptySet(),
    val cooledArtists: Set<String> = emptySet(),
    val lockedGenres: Set<String> = emptySet(),
    val lockedYears: List<Int> = emptyList(),
    val triedExploreClusters: Set<String> = emptySet(),
    val cooledFamilies: Set<Int> = emptySet(),
    val shiftRatio: Float = 0f,
) {
    companion object {
        val EMPTY = OurWaveSessionSnapshot()
    }
}

fun classifyTrackListen(
    listenedMs: Long,
    durationMs: Long,
    completed: Boolean,
    liked: Boolean = false,
    seekForwardCount: Int = 0,
): TrackListenVerdict {
    val safeListened = listenedMs.coerceAtLeast(0L)
    if (liked || isValidTrackCompletion(safeListened, durationMs, completed, seekForwardCount)) {
        return TrackListenVerdict.POSITIVE_VIBE
    }
    if (durationMs > 0L) {
        val ratio = safeListened.toDouble() / durationMs.toDouble()
        if (ratio >= 0.65 && (safeListened >= 90_000L || ratio >= 0.85)) return TrackListenVerdict.POSITIVE_VIBE
        val skipCutoffMs = minOf(65_000L, (durationMs * 0.40).toLong().coerceAtLeast(15_000L))
        if (safeListened < skipCutoffMs) return TrackListenVerdict.SKIP_NOT_IN_MOOD
        return TrackListenVerdict.NEUTRAL
    }
    return when {
        safeListened >= 90_000L -> TrackListenVerdict.POSITIVE_VIBE
        safeListened < 60_000L -> TrackListenVerdict.SKIP_NOT_IN_MOOD
        else -> TrackListenVerdict.NEUTRAL
    }
}

internal class OurWaveSessionMood {
    private data class WeightedAnchor(
        val track: FullTrackInfo,
        var weight: Float,
        var familyId: Int = 0,
        var sceneId: Int = 0,
    )

    private data class WeightedYear(
        val year: Int,
        var weight: Float,
    )

    private val lock = Any()

    private var _moodConfidence: Float = 0f
    private var _shiftRatio: Float = 0f
    private var _consecutiveMoodSkips: Int = 0
    private var _consecutiveAnchorSkips: Int = 0
    private var _consecutiveMoodSkipWeight: Float = 0f
    private var _consecutiveAnchorSkipWeight: Float = 0f
    private var nextSceneId: Int = 1
    private var activeSceneId: Int = 0
    // Непрерывная серия скипов до первого положительного/нейтрального трека (не сбрасывается на промежуточных rebuild).
    private var _totalSkipStreak: Int = 0
    private var skipStreakStartConfidence: Float = 0f
    private var _generation: Long = 0L
    // Меняется только при сбросе, AI-recovery или позитивном/нейтральном отклике — не инвалидирует rebuild на очередном скипе.
    private var _positiveMoodGeneration: Long = 0L

    val moodConfidence: Float
        get() = synchronized(lock) { _moodConfidence }
    val consecutiveMoodSkips: Int
        get() = synchronized(lock) { _consecutiveMoodSkips }
    val totalSkipStreak: Int
        get() = synchronized(lock) { _totalSkipStreak }
    val generation: Long
        get() = synchronized(lock) { _generation }
    val positiveMoodGeneration: Long
        get() = synchronized(lock) { _positiveMoodGeneration }

    val phase: WaveMoodPhase
        get() = synchronized(lock) { currentPhaseLocked() }

    private fun currentPhaseLocked(): WaveMoodPhase = when {
        _moodConfidence < LOCK_CONFIDENCE_THRESHOLD || weightedAnchors.isEmpty() -> WaveMoodPhase.EXPLORING
        _shiftRatio > 0f -> WaveMoodPhase.SHIFTING
        else -> WaveMoodPhase.LOCKED
    }

    private val weightedAnchors = LinkedHashMap<String, WeightedAnchor>()
    private val sessionArtistScores = HashMap<String, Float>()
    private val genreWeights = HashMap<String, Float>()
    private val cooledArtistWeights = LinkedHashMap<String, Float>()
    private val activeAnchorSkipCounts = HashMap<String, Int>()
    private val cooledFamilyWeights = HashMap<Int, Float>()
    private val weightedYears = ArrayList<WeightedYear>()
    private val trackOriginSeeds = HashMap<String, String>()
    private val seedSkipCounts = HashMap<String, Int>()
    private val rejectedSeedIds = LinkedHashSet<String>()
    private val activeAnchorOriginKeys = HashSet<String>()
    private val triedExploreClusters = LinkedHashSet<String>()
    private val unconfirmedStartAnchorIds = HashSet<String>()
    private val skippedStartAnchorIds = HashSet<String>()

    fun reset() = synchronized(lock) {
        _generation++
        _positiveMoodGeneration++
        _moodConfidence = 0f
        _shiftRatio = 0f
        _consecutiveMoodSkips = 0
        _consecutiveAnchorSkips = 0
        _consecutiveMoodSkipWeight = 0f
        _consecutiveAnchorSkipWeight = 0f
        nextSceneId = 1
        activeSceneId = 0
        _totalSkipStreak = 0
        skipStreakStartConfidence = 0f
        weightedAnchors.clear()
        sessionArtistScores.clear()
        genreWeights.clear()
        cooledArtistWeights.clear()
        activeAnchorSkipCounts.clear()
        cooledFamilyWeights.clear()
        weightedYears.clear()
        trackOriginSeeds.clear()
        seedSkipCounts.clear()
        rejectedSeedIds.clear()
        activeAnchorOriginKeys.clear()
        triedExploreClusters.clear()
        unconfirmedStartAnchorIds.clear()
        skippedStartAnchorIds.clear()
    }

    fun seedRestoredStartAnchor(
        track: FullTrackInfo,
        familyId: Int = 0,
    ): SessionMoodAction = synchronized(lock) {
        val action = applyPositiveVibe(
            track = track,
            liked = false,
            reason = "старт сессии",
            familyId = familyId,
            isRestoredSeed = true,
        )
        val normId = normalizeCanonicalTrackId(track.id)
        if (normId.isNotEmpty()) {
            unconfirmedStartAnchorIds.add(normId)
            skippedStartAnchorIds.remove(normId)
        }
        action
    }

    fun recordActiveAnchorOrigins(keys: Collection<String>) = synchronized(lock) {
        if (keys.isEmpty()) return@synchronized
        activeAnchorOriginKeys.clear()
        activeAnchorOriginKeys.addAll(keys)
    }

    fun recordExploredClusters(clusters: Collection<String>, totalAvailableClusters: Int = 0) = synchronized(lock) {
        if (clusters.isEmpty()) return@synchronized
        val clean = clusters.filter { it.isNotBlank() }
        if (clean.isEmpty()) return@synchronized
        // Once every taste cluster in the library has been probed, start a new cycle keeping only
        // the latest batch so the immediately following rebuild never repeats the same clusters.
        val newUnvisited = clean.count { it !in triedExploreClusters }
        if (totalAvailableClusters > 0 && triedExploreClusters.size + newUnvisited >= totalAvailableClusters) {
            triedExploreClusters.clear()
        }
        for (cluster in clean) {
            triedExploreClusters.add(cluster)
        }
        while (triedExploreClusters.size > MAX_TRIED_CLUSTERS) {
            val first = triedExploreClusters.firstOrNull() ?: break
            triedExploreClusters.remove(first)
        }
    }

    /** Pure in-session mood rejection ("Не в настроение сейчас"): cools artist & genre without long-term penalty. */
    fun onNotInMood(track: FullTrackInfo, familyId: Int = 0): SessionMoodAction = synchronized(lock) {
        _generation++
        val artist = normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty())
        if (artist.isNotEmpty()) {
            cooledArtistWeights[artist] = maxOf(cooledArtistWeights[artist] ?: 0f, 1.5f)
        }
        val genre = track.albums.firstOrNull()?.genre?.let(::normalizeTrackTastePart).orEmpty()
        if (genre.isNotEmpty()) {
            genreWeights[genre] = minOf((genreWeights[genre] ?: 0f) - 0.8f, -0.8f)
        }
        if (familyId > 0) {
            cooledFamilyWeights[familyId] = maxOf(cooledFamilyWeights[familyId] ?: 0f, FAMILY_SHIFT_COOLDOWN_WEIGHT)
        }
        val normTrack = normalizeCanonicalTrackId(track.id)
        val originSeed = if (normTrack.isNotEmpty()) trackOriginSeeds[normTrack] else null
        if (originSeed != null) {
            rejectedSeedIds.add(originSeed)
        }
        SessionMoodAction(
            shouldRebuildTail = true,
            dropOriginSeedId = originSeed,
            reason = "not_in_mood",
        )
    }

    fun registerBatchOrigins(origins: Map<String, String>) = synchronized(lock) {
        if (origins.isEmpty()) return@synchronized
        for ((trackId, seedId) in origins) {
            val normTrack = normalizeCanonicalTrackId(trackId)
            if (normTrack.isNotEmpty() && seedId.isNotBlank()) {
                trackOriginSeeds[normTrack] = seedId
            }
        }
        if (trackOriginSeeds.size > MAX_TRACKED_ORIGINS) {
            val toDrop = trackOriginSeeds.size - MAX_TRACKED_ORIGINS
            val iterator = trackOriginSeeds.keys.iterator()
            repeat(toDrop) {
                if (iterator.hasNext()) {
                    iterator.next()
                    iterator.remove()
                }
            }
        }
    }

    fun originSeedFor(trackId: String): String? = synchronized(lock) {
        trackOriginSeeds[normalizeCanonicalTrackId(trackId)]
    }

    fun onTrackLiked(
        track: FullTrackInfo,
        familyId: Int = 0,
        isRelatedAnchor: ((FullTrackInfo) -> Boolean)? = null,
    ): SessionMoodAction = synchronized(lock) {
        if (familyId > 0) cooledFamilyWeights.remove(familyId)
        applyPositiveVibe(
            track = track,
            liked = true,
            reason = "лайк «${track.title}»",
            familyId = familyId,
            isRelatedAnchor = isRelatedAnchor,
        )
    }

    // Confirmed manual pick from the visible wave list: refocuses immediately on the chosen artist/scene
    // without cooling the previous vibe when switching across incompatible families.
    fun onManualTrackFocus(
        track: FullTrackInfo,
        familyId: Int = 0,
        isRelatedAnchor: ((FullTrackInfo) -> Boolean)? = null,
    ): SessionMoodAction = synchronized(lock) {
        _generation++
        _positiveMoodGeneration++
        val primaryArtist = normalizedPrimaryArtist(track)
        val normId = normalizeCanonicalTrackId(track.id)
        if (normId.isNotEmpty()) {
            unconfirmedStartAnchorIds.remove(normId)
            skippedStartAnchorIds.remove(normId)
        }
        val prevPhase = currentPhaseLocked()
        val hasRelatedExisting = weightedAnchors.values.any { anc ->
            val ancArtist = normalizedPrimaryArtist(anc.track)
            (primaryArtist.isNotEmpty() && ancArtist == primaryArtist) ||
                isRelatedAnchor?.invoke(anc.track) == true ||
                (familyId > 0 && anc.familyId > 0 && areCompatibleSessionFamilies(familyId, anc.familyId))
        }
        val switchingAcrossScenes = prevPhase != WaveMoodPhase.EXPLORING &&
            weightedAnchors.isNotEmpty() &&
            !hasRelatedExisting
        val sceneId = if (switchingAcrossScenes) {
            clearActiveVibeStateLocked(clearStartAnchorTracking = true)
            nextSceneId++
        } else {
            val resolved = resolveSceneIdLocked(
                primaryArtist = primaryArtist,
                familyId = familyId,
                isRelatedAnchor = isRelatedAnchor,
            )
            decayAll(anchorFactor = STEP_DECAY, positiveGenreFactor = GENRE_STEP_DECAY)
            resolved
        }
        activeSceneId = sceneId
        _shiftRatio = 0f
        resetSkipCountersLocked(resetTotalStreak = true)
        _moodConfidence = maxOf(_moodConfidence, MANUAL_FOCUS_CONFIDENCE)
        if (familyId > 0) cooledFamilyWeights.remove(familyId)
        if (primaryArtist.isNotEmpty()) {
            cooledArtistWeights.remove(primaryArtist)
            activeAnchorSkipCounts.remove(primaryArtist)
            sessionArtistScores[primaryArtist] = (sessionArtistScores[primaryArtist] ?: 0f) + 1.2f
        }
        recordWeightedTrack(
            track = track,
            targetWeight = 1.15f,
            genreDelta = 1.0f,
            yearWeight = 1.0f,
            familyId = familyId,
            sceneId = sceneId,
        )
        SessionMoodAction(
            shouldRebuildTail = true,
            reason = if (switchingAcrossScenes) {
                "ручная перефокусировка («${track.title}»)"
            } else {
                "ручной выбор («${track.title}»)"
            },
        )
    }

    fun onTrackOutcome(
        track: FullTrackInfo,
        listenedMs: Long,
        durationMs: Long,
        completed: Boolean,
        seekForwardCount: Int = 0,
        familyId: Int = 0,
        isKnownFavorite: Boolean = false,
        isRelatedAnchor: ((FullTrackInfo) -> Boolean)? = null,
    ): SessionMoodAction = synchronized(lock) {
        val verdict = classifyTrackListen(
            listenedMs = listenedMs,
            durationMs = durationMs,
            completed = completed,
            seekForwardCount = seekForwardCount,
        )
        when (verdict) {
            TrackListenVerdict.POSITIVE_VIBE -> {
                if (familyId > 0) cooledFamilyWeights.remove(familyId)
                applyPositiveVibe(
                    track = track,
                    liked = false,
                    reason = "дослушивание «${track.title}»",
                    familyId = familyId,
                    isRelatedAnchor = isRelatedAnchor,
                )
            }
            TrackListenVerdict.NEUTRAL -> handleNeutralOutcomeLocked(
                track = track,
                familyId = familyId,
                isRelatedAnchor = isRelatedAnchor,
            )
            TrackListenVerdict.SKIP_NOT_IN_MOOD -> handleSkipOutcomeLocked(
                track = track,
                listenedMs = listenedMs,
                familyId = familyId,
                isKnownFavorite = isKnownFavorite,
            )
        }
    }

    private fun handleNeutralOutcomeLocked(
        track: FullTrackInfo,
        familyId: Int,
        isRelatedAnchor: ((FullTrackInfo) -> Boolean)?,
    ): SessionMoodAction {
        _generation++
        _positiveMoodGeneration++
        val prevPhase = currentPhaseLocked()
        val wasLockedOrShifting = prevPhase != WaveMoodPhase.EXPLORING
        val normId = normalizeCanonicalTrackId(track.id)
        val primaryArtist = normalizedPrimaryArtist(track)
        val isExistingAnchorArtist = primaryArtist.isNotEmpty() && weightedAnchors.values.any {
            normalizedPrimaryArtist(it.track) == primaryArtist
        }
        val matchedSceneId = resolveSceneIdLocked(
            primaryArtist = primaryArtist,
            familyId = familyId,
            isRelatedAnchor = isRelatedAnchor,
        )
        decayAll(NEUTRAL_DECAY)
        if (familyId > 0) cooledFamilyWeights.remove(familyId)
        if (primaryArtist.isNotEmpty()) {
            cooledArtistWeights.remove(primaryArtist)
            activeAnchorSkipCounts.remove(primaryArtist)
        }
        resetSkipCountersLocked(resetTotalStreak = true)
        _moodConfidence = (_moodConfidence + 0.18f).coerceAtMost(1.0f)
        val recoveredFromShift = prevPhase == WaveMoodPhase.SHIFTING && isExistingAnchorArtist
        if (recoveredFromShift) {
            _shiftRatio = 0f
        }
        // Do not let a lukewarm listen introduce a brand-new anchor or genre when already locked on another vibe.
        if (!wasLockedOrShifting || weightedAnchors.isEmpty() || (normId.isNotEmpty() && normId in weightedAnchors) || isExistingAnchorArtist) {
            if (primaryArtist.isNotEmpty()) {
                sessionArtistScores[primaryArtist] = (sessionArtistScores[primaryArtist] ?: 0f) + 0.4f
            }
            recordWeightedTrack(
                track = track,
                targetWeight = 0.52f,
                genreDelta = 0.45f,
                yearWeight = 0.50f,
                familyId = familyId,
                sceneId = matchedSceneId,
            )
            if (activeSceneId == 0 && matchedSceneId > 0) {
                activeSceneId = matchedSceneId
            }
        }
        val newlyLocked = prevPhase == WaveMoodPhase.EXPLORING && currentPhaseLocked() == WaveMoodPhase.LOCKED
        if (newlyLocked) {
            // Leave headroom for stray stale-tail skips while the LOCKED rebuild is in flight.
            _moodConfidence = maxOf(_moodConfidence, 0.46f)
        }
        return SessionMoodAction(
            shouldRebuildTail = newlyLocked || recoveredFromShift,
            reason = when {
                recoveredFromShift -> "возврат в текущий вайб («${track.title}»)"
                newlyLocked -> "вайб пойман (внимательное прослушивание «${track.title}»)"
                else -> null
            },
        )
    }

    private data class SkipTransition(
        val shouldExitToExploring: Boolean,
        val nextShiftRatio: Float,
        val enteredOrAdvancedShift: Boolean,
    )

    private fun computeShiftTransitionLocked(wasLockedOrShifting: Boolean): SkipTransition {
        val shouldExitToExploring = when {
            wasLockedOrShifting -> _consecutiveAnchorSkipWeight >= ANCHOR_SKIP_WEIGHT_TO_EXPLORING ||
                _consecutiveMoodSkipWeight >= NEIGHBOR_SKIP_WEIGHT_TO_EXPLORING
            else -> _consecutiveMoodSkips >= EXPLORING_SKIPS_TO_SHIFT
        }
        val prevShiftRatio = _shiftRatio
        val targetShiftRatio = when {
            !wasLockedOrShifting || shouldExitToExploring -> 0f
            _consecutiveAnchorSkipWeight >= ANCHOR_SKIP_WEIGHT_SHIFT_HIGH ||
                _consecutiveMoodSkipWeight >= NEIGHBOR_SKIP_WEIGHT_SHIFT_HIGH -> SHIFT_RATIO_HIGH
            _consecutiveAnchorSkipWeight >= ANCHOR_SKIP_WEIGHT_SHIFT_LOW ||
                _consecutiveMoodSkipWeight >= NEIGHBOR_SKIP_WEIGHT_SHIFT_LOW -> SHIFT_RATIO_LOW
            else -> 0f
        }
        val nextShiftRatio = if (wasLockedOrShifting && !shouldExitToExploring) {
            maxOf(prevShiftRatio, targetShiftRatio)
        } else {
            0f
        }
        val enteredOrAdvancedShift = wasLockedOrShifting && !shouldExitToExploring && nextShiftRatio > prevShiftRatio
        return SkipTransition(shouldExitToExploring, nextShiftRatio, enteredOrAdvancedShift)
    }

    private fun handleSkipOutcomeLocked(
        track: FullTrackInfo,
        listenedMs: Long,
        familyId: Int,
        isKnownFavorite: Boolean,
    ): SessionMoodAction {
        _generation++
        val prevPhase = currentPhaseLocked()
        val wasLockedOrShifting = prevPhase != WaveMoodPhase.EXPLORING
        if (_consecutiveMoodSkips == 0) {
            skipStreakStartConfidence = _moodConfidence
        }
        val normId = normalizeCanonicalTrackId(track.id)
        val originSeed = trackOriginSeeds[normId]
        val primaryArtist = normalizedPrimaryArtist(track)
        val activeAnchors = if (wasLockedOrShifting) selectActiveAnchorsLocked(prevPhase) else emptyList()
        val dominantAnchorArtist = activeAnchors.firstOrNull()?.track?.let(::normalizedPrimaryArtist).orEmpty()
        val activeAnchorArtists = activeAnchors
            .mapNotNull { normalizedPrimaryArtist(it.track).takeIf { name -> name.isNotEmpty() } }
            .toHashSet()
        val isActiveAnchorSeed = originSeed != null &&
            wasLockedOrShifting &&
            (normalizeCanonicalTrackId(originSeed) in weightedAnchors ||
                originSeed in activeAnchorOriginKeys)
        val hasKnownCrossFamilyConflict = activeAnchors.any { anc ->
            familyId > 0 && anc.familyId > 0 && !areCompatibleSessionFamilies(familyId, anc.familyId)
        }
        // Unrelated favorites surfaced during SHIFTING (or cross-family tracks) should not count as rejecting the active anchor.
        val isAnchorOrFavSkip = wasLockedOrShifting &&
            primaryArtist.isNotEmpty() &&
            (primaryArtist in activeAnchorArtists ||
                (prevPhase == WaveMoodPhase.LOCKED && isKnownFavorite && !hasKnownCrossFamilyConflict))

        val skipWeight = if (listenedMs.coerceAtLeast(0L) < FAST_SKIP_THRESHOLD_MS) {
            FAST_SKIP_WEIGHT
        } else {
            SLOW_SKIP_WEIGHT
        }
        if (isAnchorOrFavSkip) {
            _consecutiveAnchorSkips++
            _consecutiveAnchorSkipWeight += skipWeight
        }
        _consecutiveMoodSkips++
        _consecutiveMoodSkipWeight += skipWeight
        _totalSkipStreak++

        val transition = computeShiftTransitionLocked(wasLockedOrShifting)
        val shouldExitToExploring = transition.shouldExitToExploring

        // Neighbor skips never erode confirmed session anchors; only skipping the anchor/favorites repeatedly or a long dead streak shifts or exits.
        val anchorDecayFactor = if (wasLockedOrShifting && !shouldExitToExploring) 1.0f else SKIP_DECAY
        val skipPenalty = when {
            wasLockedOrShifting && !isAnchorOrFavSkip -> 0.04f * skipWeight
            wasLockedOrShifting && isAnchorOrFavSkip -> 0.07f * skipWeight
            else -> 0.16f
        }

        decayAll(anchorFactor = anchorDecayFactor, negativeFactor = COOLED_SKIP_DECAY)
        val confidenceFloor = if (wasLockedOrShifting && !shouldExitToExploring) {
            LOCK_CONFIDENCE_THRESHOLD
        } else {
            0f
        }
        _moodConfidence = (_moodConfidence - skipPenalty).coerceAtLeast(confidenceFloor)
        _shiftRatio = transition.nextShiftRatio

        val isActiveAnchorArtist = wasLockedOrShifting &&
            primaryArtist.isNotEmpty() &&
            primaryArtist in activeAnchorArtists
        val anchorArtistSkipCount = if (isActiveAnchorArtist) {
            val next = (activeAnchorSkipCounts[primaryArtist] ?: 0) + 1
            activeAnchorSkipCounts[primaryArtist] = next
            next
        } else {
            0
        }
        val isSkippedUnconfirmedStart = normId.isNotEmpty() && unconfirmedStartAnchorIds.remove(normId)
        if (isSkippedUnconfirmedStart) {
            skippedStartAnchorIds.add(normId)
        }
        val isTrackOnlyAnchorSkip = isActiveAnchorArtist && anchorArtistSkipCount <= 2 && !isSkippedUnconfirmedStart
        var seedSkips = 0
        if (originSeed != null && !isActiveAnchorSeed && !isTrackOnlyAnchorSkip) {
            seedSkips = (seedSkipCounts[originSeed] ?: 0) + 1
            seedSkipCounts[originSeed] = seedSkips
            if (seedSkips >= 2) {
                addRejectedSeed(originSeed)
            }
        }
        if (primaryArtist.isNotEmpty() && !isTrackOnlyAnchorSkip) {
            val nextCool = ((cooledArtistWeights.remove(primaryArtist) ?: 0f) + 1.0f).coerceAtMost(2.5f)
            cooledArtistWeights[primaryArtist] = nextCool
            if (!wasLockedOrShifting) {
                while (cooledArtistWeights.size > MAX_EXPLORING_COOLED_ARTISTS) {
                    val oldest = cooledArtistWeights.keys.firstOrNull() ?: break
                    cooledArtistWeights.remove(oldest)
                }
            }
        }
        val genre = track.albums.firstOrNull()?.genre?.let(::normalizeTrackTastePart).orEmpty()
        if (genre.isNotEmpty() && !isTrackOnlyAnchorSkip) {
            genreWeights[genre] = ((genreWeights[genre] ?: 0f) - 0.80f).coerceAtLeast(-2.0f)
        }
        if (familyId > 0 && !wasLockedOrShifting) {
            cooledFamilyWeights[familyId] = ((cooledFamilyWeights[familyId] ?: 0f) + 1.0f)
                .coerceAtMost(MAX_FAMILY_COOLDOWN_WEIGHT)
        }

        return when {
            shouldExitToExploring -> exitToExploringLocked(
                originSeed = originSeed,
                familyId = familyId,
                wasLockedOrShifting = wasLockedOrShifting,
                dominantAnchorArtist = dominantAnchorArtist,
            )
            transition.enteredOrAdvancedShift -> {
                if (originSeed != null && !isActiveAnchorSeed) {
                    addRejectedSeed(originSeed)
                }
                val pct = (transition.nextShiftRatio * 100f).toInt()
                SessionMoodAction(
                    shouldRebuildTail = true,
                    dropOriginSeedId = originSeed.takeUnless { isActiveAnchorSeed },
                    reason = "плавный переход вайба ($pct% новые хуки)",
                    triggeredSkipStreak = _totalSkipStreak,
                )
            }
            originSeed != null && !isActiveAnchorSeed && seedSkips >= 2 -> SessionMoodAction(
                shouldRebuildTail = false,
                dropOriginSeedId = originSeed,
                reason = "убран кластер после 2 скипов",
                triggeredSkipStreak = _totalSkipStreak,
            )
            else -> SessionMoodAction(triggeredSkipStreak = _totalSkipStreak)
        }
    }

    private fun exitToExploringLocked(
        originSeed: String?,
        familyId: Int,
        wasLockedOrShifting: Boolean,
        dominantAnchorArtist: String,
    ): SessionMoodAction {
        if (familyId > 0 && !wasLockedOrShifting) {
            cooledFamilyWeights[familyId] = maxOf(
                cooledFamilyWeights[familyId] ?: 0f,
                FAMILY_SHIFT_COOLDOWN_WEIGHT,
            )
        }
        val anchorWasSkipped = _consecutiveAnchorSkips > 0 || (activeAnchorSkipCounts[dominantAnchorArtist] ?: 0) > 0
        if (dominantAnchorArtist.isNotEmpty() && anchorWasSkipped) {
            cooledArtistWeights[dominantAnchorArtist] = maxOf(cooledArtistWeights[dominantAnchorArtist] ?: 0f, 2.0f)
        }
        val exitedViaAnchorSkips = _consecutiveAnchorSkipWeight >= ANCHOR_SKIP_WEIGHT_TO_EXPLORING
        val skippedCount = if (exitedViaAnchorSkips) _consecutiveAnchorSkips else _consecutiveMoodSkips
        val streakSnapshot = _totalSkipStreak
        for ((anchorId, weighted) in weightedAnchors) {
            addRejectedSeed(anchorId)
            trackOriginSeeds[anchorId]?.let(::addRejectedSeed)
            val anchorCluster = OurWaveRanker.clusterKeyFor(
                genre = weighted.track.albums.firstOrNull()?.genre,
                year = weighted.track.albums.firstOrNull()?.year,
            )
            if (anchorCluster.isNotEmpty()) {
                triedExploreClusters.add(anchorCluster)
            }
        }
        if (originSeed != null) addRejectedSeed(originSeed)
        // Reject active anchor origin keys (e.g. "anchor:<slot>") so stale tail pruning removes dead-vibe tracks.
        for (activeOrigin in activeAnchorOriginKeys) {
            addRejectedSeed(activeOrigin)
        }
        clearActiveVibeStateLocked(clearStartAnchorTracking = true)
        _shiftRatio = 0f
        resetSkipCountersLocked(resetTotalStreak = false)
        activeSceneId = 0
        return SessionMoodAction(
            shouldRebuildTail = true,
            dropOriginSeedId = originSeed,
            reason = if (exitedViaAnchorSkips) {
                "полный переход в поиск после $skippedCount скипов якоря"
            } else {
                "смена настроения после $skippedCount скипов"
            },
            triggeredSkipStreak = streakSnapshot,
        )
    }

    private fun sortedAnchorsLocked(): List<WeightedAnchor> =
        weightedAnchors.values.sortedWith(
            compareByDescending<WeightedAnchor> { anc ->
                val primary = anc.track.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart).orEmpty()
                if (primary.isNotEmpty()) sessionArtistScores[primary] ?: 0f else 0f
            }.thenByDescending { it.weight }
        )

    private fun dedupAnchorsByArtist(sorted: List<WeightedAnchor>): List<WeightedAnchor> {
        if (sorted.size <= 1) return sorted
        val seenArtists = HashSet<String>(sorted.size)
        val out = ArrayList<WeightedAnchor>(sorted.size)
        for (anc in sorted) {
            val primary = anc.track.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart).orEmpty()
            if (primary.isEmpty() || seenArtists.add(primary)) {
                out.add(anc)
            }
        }
        return out
    }

    private fun selectActiveAnchorsLocked(
        currentPhase: WaveMoodPhase,
        sortedAnchors: List<WeightedAnchor> = sortedAnchorsLocked(),
    ): List<WeightedAnchor> {
        val distinctArtistAnchors = dedupAnchorsByArtist(sortedAnchors)
        val weightThreshold = if (currentPhase == WaveMoodPhase.EXPLORING) {
            STRONG_ANCHOR_THRESHOLD
        } else {
            COEXIST_ANCHOR_THRESHOLD
        }
        val eligible = distinctArtistAnchors.filter { anc ->
            if (anc.weight >= weightThreshold) return@filter true
            val primary = anc.track.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart).orEmpty()
            primary.isNotEmpty() &&
                (cooledArtistWeights[primary] ?: 0f) < ACTIVE_GENRE_THRESHOLD &&
                (sessionArtistScores[primary] ?: 0f) >= DOMINANT_SESSION_ARTIST_SCORE &&
                anc.weight >= MIN_DOMINANT_ANCHOR_WEIGHT
        }
        val pool = if (currentPhase != WaveMoodPhase.EXPLORING && eligible.isEmpty()) {
            distinctArtistAnchors.take(1)
        } else {
            eligible
        }
        // Keep active positive anchors focused on the single active vibe/scene instead of blending
        // multiple disparate genres simultaneously.
        val focusedPool = if (activeSceneId > 0) {
            pool.filter { it.sceneId == activeSceneId }.ifEmpty { pool }
        } else {
            pool
        }
        return focusedPool.take(MAX_POSITIVE_ANCHORS)
    }

    private fun resolveSceneIdLocked(
        primaryArtist: String,
        familyId: Int,
        isRelatedAnchor: ((FullTrackInfo) -> Boolean)?,
        trackOrigin: String? = null,
        isFromActiveAnchorOrigin: Boolean = false,
    ): Int {
        val sorted = sortedAnchorsLocked()
        val isRemoteBatchTrack = trackOrigin != null && trackOrigin.startsWith("remote:")
        for (anc in sorted) {
            if (anc.sceneId <= 0) continue
            val ancArtist = anc.track.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart).orEmpty()
            if (primaryArtist.isNotEmpty() && ancArtist == primaryArtist) return anc.sceneId
            if (isRelatedAnchor != null && isRelatedAnchor(anc.track)) return anc.sceneId
            if (familyId > 0 && anc.familyId > 0 && areCompatibleSessionFamilies(familyId, anc.familyId)) return anc.sceneId
            if (isRelatedAnchor == null && (familyId <= 0 || anc.familyId <= 0)) return anc.sceneId
            if (isRemoteBatchTrack && (familyId <= 0 || anc.familyId <= 0)) return anc.sceneId
            if (isFromActiveAnchorOrigin && trackOrigin != null && normalizeCanonicalTrackId(anc.track.id) == normalizeCanonicalTrackId(trackOrigin)) {
                return anc.sceneId
            }
        }
        return nextSceneId++
    }

    fun snapshot(): OurWaveSessionSnapshot = synchronized(lock) {
        val currentPhase = currentPhaseLocked()
        val sortedAnchors = sortedAnchorsLocked()
        val effectiveStrong = selectActiveAnchorsLocked(currentPhase, sortedAnchors)
        val strongIds = effectiveStrong.mapTo(HashSet()) { it.track.id }
        val strong = effectiveStrong.map { it.track }
        val soft = sortedAnchors.filter { it.track.id !in strongIds }.take(MAX_SOFT_ANCHORS).map { it.track }
        val lockedGenres = genreWeights.entries
            .filter { it.value >= ACTIVE_GENRE_THRESHOLD }
            .sortedByDescending { it.value }
            .mapTo(LinkedHashSet()) { it.key }
        val cooledGenres = genreWeights.entries
            .filter { it.value <= -ACTIVE_GENRE_THRESHOLD }
            .sortedBy { it.value }
            .mapTo(LinkedHashSet()) { it.key }
        val cooledArtists = cooledArtistWeights.entries
            .filter { it.value >= ACTIVE_GENRE_THRESHOLD }
            .sortedByDescending { it.value }
            .mapTo(LinkedHashSet()) { it.key }
        val cooledFamilies = cooledFamilyWeights.entries
            .filter { it.value >= COOLED_FAMILY_THRESHOLD }
            .sortedByDescending { it.value }
            .mapTo(LinkedHashSet()) { it.key }
        val years = weightedYears
            .filter { it.weight >= ACTIVE_GENRE_THRESHOLD }
            .sortedByDescending { it.weight }
            .map { it.year }
            .distinct()
            .take(MAX_POSITIVE_ANCHORS)

        OurWaveSessionSnapshot(
            phase = currentPhase,
            moodConfidence = _moodConfidence,
            positiveAnchors = strong,
            softAttentionAnchors = soft,
            rejectedSeedIds = rejectedSeedIds.toSet(),
            cooledGenres = cooledGenres,
            cooledArtists = cooledArtists,
            lockedGenres = lockedGenres,
            lockedYears = years,
            triedExploreClusters = triedExploreClusters.toSet(),
            cooledFamilies = cooledFamilies,
            shiftRatio = if (currentPhase == WaveMoodPhase.SHIFTING) _shiftRatio else 0f,
        )
    }

    private data class StartAnchorReconcile(
        val replacedSkippedStartAnchor: Boolean,
        val confirmedDirectionFromStart: Boolean,
    )

    private fun applyPositiveVibe(
        track: FullTrackInfo,
        liked: Boolean,
        reason: String,
        familyId: Int = 0,
        isRelatedAnchor: ((FullTrackInfo) -> Boolean)? = null,
        isRestoredSeed: Boolean = false,
    ): SessionMoodAction {
        _generation++
        _positiveMoodGeneration++
        val prevPhase = currentPhaseLocked()
        val primaryArtist = normalizedPrimaryArtist(track)
        val dominantAnchorArtist = sortedAnchorsLocked().firstOrNull()?.track?.let(::normalizedPrimaryArtist).orEmpty()
        val isExistingAnchorArtist = primaryArtist.isNotEmpty() && weightedAnchors.values.any {
            normalizedPrimaryArtist(it.track) == primaryArtist
        }
        val isSameSceneAnchor = isExistingAnchorArtist || weightedAnchors.values.any { anc ->
            (isRelatedAnchor?.invoke(anc.track) == true) ||
                (familyId > 0 && anc.familyId > 0 && familyId == anc.familyId)
        }
        val pivotedFromShift = prevPhase == WaveMoodPhase.SHIFTING &&
            primaryArtist.isNotEmpty() &&
            !isSameSceneAnchor
        val recoveredFromShift = prevPhase == WaveMoodPhase.SHIFTING && isSameSceneAnchor

        val normTrackId = normalizeCanonicalTrackId(track.id)
        val startReconcile = if (!isRestoredSeed) {
            reconcileRestoredStartAnchorsLocked(normTrackId, primaryArtist, isExistingAnchorArtist)
        } else {
            StartAnchorReconcile(replacedSkippedStartAnchor = false, confirmedDirectionFromStart = false)
        }
        val trackOrigin = if (normTrackId.isNotEmpty()) trackOriginSeeds[normTrackId] else null
        val isFromActiveAnchorOrigin = trackOrigin != null && (
            trackOrigin in activeAnchorOriginKeys ||
                normalizeCanonicalTrackId(trackOrigin) in weightedAnchors
            )
        var addedCrossSceneDirection = false
        val sceneId = if (pivotedFromShift) {
            pivotFromShiftLocked(dominantAnchorArtist)
        } else {
            val resolved = resolveSceneIdLocked(
                primaryArtist = primaryArtist,
                familyId = familyId,
                isRelatedAnchor = isRelatedAnchor,
                trackOrigin = trackOrigin,
                isFromActiveAnchorOrigin = isFromActiveAnchorOrigin,
            )
            if (prevPhase == WaveMoodPhase.LOCKED && weightedAnchors.isNotEmpty()) {
                addedCrossSceneDirection = decayLockedSceneAnchorsLocked(
                    primaryArtist = primaryArtist,
                    familyId = familyId,
                    isRelatedAnchor = isRelatedAnchor,
                    trackOrigin = trackOrigin,
                    isFromActiveAnchorOrigin = isFromActiveAnchorOrigin,
                )
            } else {
                decayAll(anchorFactor = STEP_DECAY, positiveGenreFactor = GENRE_STEP_DECAY)
            }
            resolved
        }
        activeSceneId = sceneId
        _shiftRatio = 0f
        resetSkipCountersLocked(resetTotalStreak = true)
        _moodConfidence = (_moodConfidence + if (liked) 0.65f else 0.55f).coerceAtMost(1.0f)
        if (primaryArtist.isNotEmpty()) {
            cooledArtistWeights.remove(primaryArtist)
            activeAnchorSkipCounts.remove(primaryArtist)
            sessionArtistScores[primaryArtist] = (sessionArtistScores[primaryArtist] ?: 0f) + if (liked) 1.5f else 1.0f
        }
        recordWeightedTrack(
            track = track,
            targetWeight = if (liked) 1.2f else 1.0f,
            genreDelta = if (liked) 1.2f else 1.0f,
            yearWeight = 1.0f,
            familyId = familyId,
            sceneId = sceneId,
        )
        val newlyLocked = prevPhase == WaveMoodPhase.EXPLORING && currentPhaseLocked() == WaveMoodPhase.LOCKED
        return SessionMoodAction(
            shouldRebuildTail = newlyLocked ||
                pivotedFromShift ||
                recoveredFromShift ||
                addedCrossSceneDirection ||
                startReconcile.replacedSkippedStartAnchor ||
                startReconcile.confirmedDirectionFromStart,
            reason = when {
                pivotedFromShift -> "переход на новый вайб ($reason)"
                startReconcile.replacedSkippedStartAnchor -> "вайб уточнён ($reason)"
                startReconcile.confirmedDirectionFromStart -> "вайб подтверждён ($reason)"
                addedCrossSceneDirection -> "добавлено направление ($reason)"
                recoveredFromShift -> "возврат в текущий вайб ($reason)"
                newlyLocked -> "вайб пойман ($reason)"
                else -> null
            },
        )
    }

    private fun reconcileRestoredStartAnchorsLocked(
        normTrackId: String,
        primaryArtist: String,
        isExistingAnchorArtist: Boolean,
    ): StartAnchorReconcile {
        if (normTrackId.isNotEmpty()) {
            unconfirmedStartAnchorIds.remove(normTrackId)
            skippedStartAnchorIds.remove(normTrackId)
        }
        if (skippedStartAnchorIds.isNotEmpty()) {
            val removedArtists = HashSet<String>()
            for (skippedId in skippedStartAnchorIds) {
                val removed = weightedAnchors.remove(skippedId)
                removed?.track?.let(::normalizedPrimaryArtist)
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { removedArtists.add(it) }
            }
            for (remArt in removedArtists) {
                if (remArt != primaryArtist) {
                    sessionArtistScores.remove(remArt)
                }
            }
            skippedStartAnchorIds.clear()
            unconfirmedStartAnchorIds.clear()
            return StartAnchorReconcile(replacedSkippedStartAnchor = true, confirmedDirectionFromStart = false)
        }
        if (unconfirmedStartAnchorIds.isNotEmpty() && !isExistingAnchorArtist) {
            unconfirmedStartAnchorIds.clear()
            return StartAnchorReconcile(replacedSkippedStartAnchor = false, confirmedDirectionFromStart = true)
        }
        return StartAnchorReconcile(replacedSkippedStartAnchor = false, confirmedDirectionFromStart = false)
    }

    private fun pivotFromShiftLocked(dominantAnchorArtist: String): Int {
        if (dominantAnchorArtist.isNotEmpty()) {
            val anchorWasSkipped = (activeAnchorSkipCounts[dominantAnchorArtist] ?: 0) > 0
            val coolWeight = if (anchorWasSkipped) 1.0f else 0.55f
            cooledArtistWeights[dominantAnchorArtist] = maxOf(cooledArtistWeights[dominantAnchorArtist] ?: 0f, coolWeight)
        }
        clearActiveVibeStateLocked(clearStartAnchorTracking = false)
        return nextSceneId++
    }

    // Softly decay unrelated incompatible scenes instead of hard-wiping anchors,
    // and never flag active-seed children or close neighbors as a direction conflict.
    private fun decayLockedSceneAnchorsLocked(
        primaryArtist: String,
        familyId: Int,
        isRelatedAnchor: ((FullTrackInfo) -> Boolean)?,
        trackOrigin: String?,
        isFromActiveAnchorOrigin: Boolean,
    ): Boolean {
        var matchedAnyRelatedAnchor = false
        var hasIncompatibleExistingAnchor = false
        val isRemoteBatchTrack = trackOrigin != null && trackOrigin.startsWith("remote:")
        val anchorIt = weightedAnchors.entries.iterator()
        while (anchorIt.hasNext()) {
            val anc = anchorIt.next().value
            val ancArtist = normalizedPrimaryArtist(anc.track)
            val isSameArtist = primaryArtist.isNotEmpty() && ancArtist == primaryArtist
            val isNeighbor = isRelatedAnchor?.invoke(anc.track) == true
            val isCompatibleFamily = areCompatibleSessionFamilies(familyId, anc.familyId)
            val isRemoteUnknownFamilyChild = isRemoteBatchTrack && (familyId <= 0 || anc.familyId <= 0)
            val isRelated = isSameArtist || isFromActiveAnchorOrigin || isNeighbor || isCompatibleFamily || isRemoteUnknownFamilyChild
            if (isRelated) {
                matchedAnyRelatedAnchor = true
                anc.weight *= STEP_DECAY
            } else {
                hasIncompatibleExistingAnchor = true
                anc.weight *= CROSS_SCENE_DECAY
            }
            if (anc.weight < MIN_WEIGHT_CUTOFF) {
                anchorIt.remove()
            }
        }
        val survivingArtists = weightedAnchors.values
            .mapNotNull { normalizedPrimaryArtist(it.track).takeIf { name -> name.isNotEmpty() } }
            .toHashSet()
        sessionArtistScores.keys.removeAll { it !in survivingArtists }
        decayNonAnchors(anchorFactor = STEP_DECAY, positiveGenreFactor = GENRE_STEP_DECAY)
        val addedCrossSceneDirection = !isFromActiveAnchorOrigin &&
            !matchedAnyRelatedAnchor &&
            hasIncompatibleExistingAnchor
        if (addedCrossSceneDirection) {
            genreWeights.entries.removeAll { it.value > 0f }
            sessionArtistScores.clear()
        }
        return addedCrossSceneDirection
    }

    private fun clearActiveVibeStateLocked(clearStartAnchorTracking: Boolean) {
        weightedAnchors.clear()
        sessionArtistScores.clear()
        activeAnchorSkipCounts.clear()
        weightedYears.clear()
        activeAnchorOriginKeys.clear()
        if (clearStartAnchorTracking) {
            unconfirmedStartAnchorIds.clear()
            skippedStartAnchorIds.clear()
        }
        genreWeights.entries.removeAll { it.value > 0f }
        _moodConfidence = 0f
        nextSceneId = 1
    }

    private fun resetSkipCountersLocked(resetTotalStreak: Boolean) {
        _consecutiveMoodSkips = 0
        _consecutiveAnchorSkips = 0
        _consecutiveMoodSkipWeight = 0f
        _consecutiveAnchorSkipWeight = 0f
        skipStreakStartConfidence = 0f
        if (resetTotalStreak) {
            _totalSkipStreak = 0
        }
    }

    private fun normalizedPrimaryArtist(track: FullTrackInfo): String =
        track.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart).orEmpty()

    private fun recordWeightedTrack(
        track: FullTrackInfo,
        targetWeight: Float,
        genreDelta: Float,
        yearWeight: Float,
        familyId: Int = 0,
        sceneId: Int = 0,
    ) {
        val normId = normalizeCanonicalTrackId(track.id)
        if (normId.isNotEmpty()) {
            val resolvedSceneId = if (sceneId > 0) sceneId else nextSceneId++
            val existing = weightedAnchors[normId]
            if (existing != null) {
                existing.weight = maxOf(existing.weight, targetWeight)
                if (familyId > 0) existing.familyId = familyId
                if (existing.sceneId <= 0) existing.sceneId = resolvedSceneId
            } else {
                weightedAnchors[normId] = WeightedAnchor(track, targetWeight, familyId, resolvedSceneId)
            }
            rejectedSeedIds.remove(normId)
            trimAnchors()
        }
        val primaryArtist = track.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart).orEmpty()
        if (primaryArtist.isNotEmpty()) {
            cooledArtistWeights.remove(primaryArtist)
        }
        val genre = track.albums.firstOrNull()?.genre?.let(::normalizeTrackTastePart).orEmpty()
        if (genre.isNotEmpty()) {
            val base = (genreWeights[genre] ?: 0f).coerceAtLeast(0f)
            genreWeights[genre] = (base + genreDelta).coerceAtMost(2.5f)
        }
        val year = track.albums.firstOrNull()?.year?.takeIf { it > 1900 }
        if (year != null) {
            val existingYear = weightedYears.firstOrNull { it.year == year }
            if (existingYear != null) {
                existingYear.weight = maxOf(existingYear.weight, yearWeight)
            } else {
                weightedYears.add(WeightedYear(year, yearWeight))
            }
        }
    }

    private fun decayAll(
        anchorFactor: Float,
        negativeFactor: Float = anchorFactor,
        positiveGenreFactor: Float = anchorFactor,
    ) {
        val anchorIt = weightedAnchors.entries.iterator()
        while (anchorIt.hasNext()) {
            val entry = anchorIt.next()
            entry.value.weight *= anchorFactor
            if (entry.value.weight < MIN_WEIGHT_CUTOFF) {
                anchorIt.remove()
            }
        }
        decayNonAnchors(anchorFactor, negativeFactor, positiveGenreFactor)
    }

    private fun decayNonAnchors(
        anchorFactor: Float,
        negativeFactor: Float = anchorFactor,
        positiveGenreFactor: Float = anchorFactor,
    ) {
        val genreIt = genreWeights.entries.iterator()
        while (genreIt.hasNext()) {
            val entry = genreIt.next()
            val factor = if (entry.value < 0f) negativeFactor else positiveGenreFactor
            entry.setValue(entry.value * factor)
            if (abs(entry.value) < MIN_WEIGHT_CUTOFF) {
                genreIt.remove()
            }
        }
        val cooledIt = cooledArtistWeights.entries.iterator()
        while (cooledIt.hasNext()) {
            val entry = cooledIt.next()
            entry.setValue(entry.value * negativeFactor)
            if (entry.value < MIN_WEIGHT_CUTOFF) {
                cooledIt.remove()
            }
        }
        val cooledFamilyFactor = if (negativeFactor > anchorFactor) COOLED_FAMILY_SKIP_DECAY else anchorFactor
        val cooledFamIt = cooledFamilyWeights.entries.iterator()
        while (cooledFamIt.hasNext()) {
            val entry = cooledFamIt.next()
            entry.setValue(entry.value * cooledFamilyFactor)
            if (entry.value < MIN_WEIGHT_CUTOFF) {
                cooledFamIt.remove()
            }
        }
        val yearIt = weightedYears.iterator()
        while (yearIt.hasNext()) {
            val item = yearIt.next()
            item.weight *= anchorFactor
            if (item.weight < MIN_WEIGHT_CUTOFF) {
                yearIt.remove()
            }
        }
    }

    private fun trimAnchors() {
        while (weightedAnchors.size > MAX_STORED_ANCHORS) {
            val confirmedLeaders = sessionArtistScores.entries
                .asSequence()
                .filter { it.value >= DOMINANT_SESSION_ARTIST_SCORE }
                .sortedByDescending { it.value }
                .take(MAX_POSITIVE_ANCHORS)
                .map { it.key }
                .toHashSet()
            val artistCounts = HashMap<String, Int>(weightedAnchors.size)
            for (anc in weightedAnchors.values) {
                val art = anc.track.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart).orEmpty()
                if (art.isNotEmpty()) {
                    artistCounts[art] = (artistCounts[art] ?: 0) + 1
                }
            }
            val protectedArtists = confirmedLeaders.filterTo(HashSet()) { (artistCounts[it] ?: 0) <= 1 }
            val evictionPool = if (protectedArtists.isNotEmpty()) {
                weightedAnchors.entries.filter {
                    val art = it.value.track.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart).orEmpty()
                    art !in protectedArtists
                }.ifEmpty { weightedAnchors.entries }
            } else {
                weightedAnchors.entries
            }
            val weakestKey = evictionPool.minByOrNull { it.value.weight }?.key ?: break
            weightedAnchors.remove(weakestKey)
        }
    }

    private fun addRejectedSeed(seedId: String) {
        rejectedSeedIds.add(seedId)
        while (rejectedSeedIds.size > MAX_REJECTED_SEEDS) {
            val first = rejectedSeedIds.firstOrNull() ?: break
            rejectedSeedIds.remove(first)
        }
    }

    private companion object {
        const val LOCK_CONFIDENCE_THRESHOLD = 0.35f
        const val MANUAL_FOCUS_CONFIDENCE = 0.78f
        const val FAST_SKIP_THRESHOLD_MS = 15_000L
        const val FAST_SKIP_WEIGHT = 1.0f
        const val SLOW_SKIP_WEIGHT = 0.5f
        const val ANCHOR_SKIP_WEIGHT_SHIFT_LOW = 3.0f
        const val ANCHOR_SKIP_WEIGHT_SHIFT_HIGH = 5.0f
        const val ANCHOR_SKIP_WEIGHT_TO_EXPLORING = 7.0f
        const val NEIGHBOR_SKIP_WEIGHT_SHIFT_LOW = 5.0f
        const val NEIGHBOR_SKIP_WEIGHT_SHIFT_HIGH = 7.0f
        const val NEIGHBOR_SKIP_WEIGHT_TO_EXPLORING = 9.0f
        const val SHIFT_RATIO_LOW = 0.35f
        const val SHIFT_RATIO_HIGH = 0.65f
        const val EXPLORING_SKIPS_TO_SHIFT = 4
        const val MAX_EXPLORING_COOLED_ARTISTS = 28
        const val STEP_DECAY = 0.84f
        const val CROSS_SCENE_DECAY = 0.30f
        const val GENRE_STEP_DECAY = 0.55f
        const val NEUTRAL_DECAY = 0.82f
        const val SKIP_DECAY = 0.65f
        const val COOLED_SKIP_DECAY = 0.94f
        const val COOLED_FAMILY_SKIP_DECAY = 0.90f
        const val COOLED_FAMILY_THRESHOLD = 1.5f
        const val FAMILY_SHIFT_COOLDOWN_WEIGHT = 2.0f
        const val MAX_FAMILY_COOLDOWN_WEIGHT = 3.5f
        const val MIN_WEIGHT_CUTOFF = 0.12f
        const val STRONG_ANCHOR_THRESHOLD = 0.60f
        const val COEXIST_ANCHOR_THRESHOLD = 0.45f
        const val DOMINANT_SESSION_ARTIST_SCORE = 1.9f
        const val MIN_DOMINANT_ANCHOR_WEIGHT = 0.22f
        const val ACTIVE_GENRE_THRESHOLD = 0.25f
        const val MAX_POSITIVE_ANCHORS = 3
        const val MAX_SOFT_ANCHORS = 2
        const val MAX_STORED_ANCHORS = 8
        const val MAX_REJECTED_SEEDS = 40
        const val MAX_TRACKED_ORIGINS = 300
        const val MAX_TRIED_CLUSTERS = 64

        private val COMPATIBLE_FAMILY_PAIRS: Set<Int> = setOf(
            familyPairKey(1, 2), // electronic <-> pop
            familyPairKey(1, 7), // electronic <-> ambient/newage
            familyPairKey(2, 4), // pop <-> rock
            familyPairKey(2, 8), // pop <-> jazz/blues
            familyPairKey(4, 5), // rock <-> metal
            familyPairKey(4, 10), // rock <-> country
            familyPairKey(6, 7), // folk/classical <-> ambient/newage
            familyPairKey(6, 13), // folk/classical <-> world
            familyPairKey(7, 8), // ambient/newage <-> jazz/blues
        )

        private fun familyPairKey(a: Int, b: Int): Int {
            val lo = minOf(a, b)
            val hi = maxOf(a, b)
            return (lo shl 8) or hi
        }

        internal fun areCompatibleSessionFamilies(famA: Int, famB: Int): Boolean {
            if (famA <= 0 || famB <= 0 || famA == famB) return true
            return familyPairKey(famA, famB) in COMPATIBLE_FAMILY_PAIRS
        }
    }
}
