package io.github.audiz.wave

import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.models.FullTrackInfo
import kotlin.math.round
import kotlin.random.Random

internal data class RankedWaveCandidate(
    val track: FullTrackInfo,
    val primaryArtist: String,
    val originSeed: String?,
    val isFamiliar: Boolean,
    val baseScore: Float,
    val vecScore: Float,
    val artistW: Float,
    val genreW: Float,
    val moodW: Float,
    val graphPos: Float,
    val graphCool: Float,
    val modeW: Float,
    val freshW: Float,
    val cooldownW: Float,
    val vecW: Float,
    val vecPos: Float,
    val vecRep: Float,
    val vecMeta: Float,
    val jitter: Float,
    val isHook: Boolean = isFamiliar,
    val hookSource: String? = null,
    val frozenFeatures: List<Float>? = null,
    val priorScore: Float? = null,
    val personalOffset: Float? = null,
    val acousticOffset: Float? = null,
    val reasonCode: String? = null,
) {
    fun toTraceItem(
        scoreOverride: Float = baseScore,
        propensity: Float = 1f,
        explored: Boolean = false,
        tdiTeam: String? = null,
        tdiRankA: Int = -1,
        tdiRankB: Int = -1,
    ): WaveScoreTraceItem = WaveScoreTraceItem(
        id = track.id,
        artist = track.artists.joinToString(", ") { it.name },
        title = track.title,
        genre = track.albums.firstOrNull()?.genre,
        year = track.albums.firstOrNull()?.year,
        originSeed = originSeed,
        isLiked = isFamiliar,
        score = round2(scoreOverride),
        artistW = round2(artistW),
        genreW = round2(genreW),
        moodW = round2(moodW),
        graphPos = round2(graphPos),
        graphCool = round2(graphCool),
        modeW = round2(modeW),
        freshW = round2(freshW),
        cooldownW = round2(cooldownW),
        vecW = round2(vecW),
        vecPos = round2(vecPos),
        vecRep = round2(vecRep),
        vecMeta = round2(vecMeta),
        jitter = round2(jitter),
        propensity = propensity,
        explored = explored,
        tdiTeam = tdiTeam,
        tdiRankA = tdiRankA,
        tdiRankB = tdiRankB,
        hookSource = hookSource,
        frozenFeatures = frozenFeatures,
        priorScore = priorScore,
        personalOffset = personalOffset,
        acousticOffset = acousticOffset,
        reasonCode = reasonCode,
    )

    fun toMlPoolItem(
        scoreOverride: Float = baseScore,
        pickedPos: Int,
        propensity: Float,
        explored: Boolean,
        tdiTeam: String? = null,
        tdiRankA: Int = -1,
        tdiRankB: Int = -1,
    ): WaveMlPoolItem = WaveMlPoolItem(
        id = track.id,
        artist = track.artists.joinToString(", ") { it.name },
        score = round2(scoreOverride),
        propensity = propensity,
        pickedPos = pickedPos,
        explored = explored,
        artistW = round2(artistW),
        genreW = round2(genreW),
        moodW = round2(moodW),
        graphPos = round2(graphPos),
        graphCool = round2(graphCool),
        modeW = round2(modeW),
        freshW = round2(freshW),
        cooldownW = round2(cooldownW),
        vecW = round2(vecW),
        vecPos = round2(vecPos),
        vecRep = round2(vecRep),
        vecMeta = round2(vecMeta),
        tdiTeam = tdiTeam,
        tdiRankA = tdiRankA,
        tdiRankB = tdiRankB,
        hookSource = hookSource,
    )

    private fun round2(value: Float): Float = round(value * 100f) / 100f
}

internal data class DiversifiedWavePick(
    val candidate: RankedWaveCandidate,
    val effectiveScore: Float,
    val propensity: Float,
    val explored: Boolean,
)

internal object WaveQueueDiversifier {
    private const val EXPLORATION_TOP_K = 5
    private const val FAMILIAR_MIN_SPACING = 5
    private const val EXPLORING_FAMILIAR_MIN_SPACING = 3
    private const val LOCKED_ANCHOR_MIN_SPACING = 2
    private const val FLAGSHIP_HOOK_TRACE_KEY = "popular_flagship"
    private const val FLAGSHIP_EXPLORING_PARITY_BOOST = 0.85f

    internal fun lockedAnchorMaxInBatch(
        limit: Int,
        effectiveDiversity: Float = 0.50f,
    ): Int = when {
        effectiveDiversity >= 0.65f -> maxOf(1, limit / 6)
        effectiveDiversity < 0.38f -> maxOf(2, (limit * 3) / 7)
        else -> maxOf(2, (limit * 2) / 7)
    }

    fun selectDiversified(
        candidates: List<RankedWaveCandidate>,
        useVectorScore: Boolean,
        limit: Int,
        mode: OurWaveMode,
        focusedArtist: String?,
        maxPerArtistInBatch: Int,
        hardMaxPerArtist: Int?,
        minArtistSpacing: Int,
        recentArtistNames: List<String>,
        startsAfterFamiliar: Boolean,
        interleaveClusters: Boolean,
        canExplore: Boolean,
        safeEpsilon: Float,
        random: Random,
        primaryAnchorArtistNorm: String? = null,
        effectiveDiversity: Float = 0.50f,
    ): List<DiversifiedWavePick> {
        val poolSize = candidates.size
        if (poolSize == 0 || limit <= 0) return emptyList()
        val pickedMask = BooleanArray(poolSize)
        var remaining = poolSize
        val effectiveBatchSize = minOf(limit, poolSize)
        val lockedAnchorCap = lockedAnchorMaxInBatch(effectiveBatchSize, effectiveDiversity)
        val lockedAnchorSpacing = if (effectiveDiversity >= 0.55f) LOCKED_ANCHOR_MIN_SPACING + 1 else LOCKED_ANCHOR_MIN_SPACING
        val pickedList = ArrayList<DiversifiedWavePick>(effectiveBatchSize)
        val recentWindow = ArrayDeque<String>()
        val recentWindowCounts = HashMap<String, Int>(minArtistSpacing.coerceAtLeast(1) * 2)
        for (name in recentArtistNames.takeLast(minArtistSpacing)) {
            val norm = normalizeTrackTastePart(name)
            if (norm.isNotEmpty()) {
                recentWindow.addLast(norm)
                recentWindowCounts[norm] = (recentWindowCounts[norm] ?: 0) + 1
            }
        }
        val artistCountsInBatch = HashMap<String, Int>()
        val originCountsInBatch = HashMap<String, Int>()
        var lastOriginSeed: String? = null
        var lastSelectedArtist: String? = null
        var pickedFlagshipHook = false
        val immediatePrevPlayedArtist = recentArtistNames.lastOrNull()?.let(::normalizeTrackTastePart).orEmpty()
        val effectiveFamiliarSpacing = if (interleaveClusters && mode == OurWaveMode.PERSONAL) {
            EXPLORING_FAMILIAR_MIN_SPACING
        } else when {
            effectiveDiversity >= 0.65f -> FAMILIAR_MIN_SPACING + 1
            effectiveDiversity < 0.38f -> maxOf(2, FAMILIAR_MIN_SPACING - 2)
            else -> FAMILIAR_MIN_SPACING
        }
        var tracksSinceLastFamiliar = if (startsAfterFamiliar) 0 else effectiveFamiliarSpacing
        val strictTopIdx = if (canExplore) IntArray(EXPLORATION_TOP_K) else null
        val strictTopScore = if (canExplore) FloatArray(EXPLORATION_TOP_K) else null
        val fallbackTopIdx = if (canExplore) IntArray(EXPLORATION_TOP_K) else null
        val fallbackTopScore = if (canExplore) FloatArray(EXPLORATION_TOP_K) else null

        while (pickedList.size < limit && remaining > 0) {
            var bestStrictIdx = -1
            var bestStrictScore = Float.NEGATIVE_INFINITY
            var bestFallbackIdx = -1
            var bestFallbackScore = Float.NEGATIVE_INFINITY
            var bestSpacedStrongIdx = -1
            var bestSpacedStrongBase = Float.NEGATIVE_INFINITY
            var bestAdjacentFallbackIdx = -1
            var bestAdjacentFallbackScore = Float.NEGATIVE_INFINITY
            var strictTopCount = 0
            var fallbackTopCount = 0

            for (i in 0 until poolSize) {
                if (pickedMask[i]) continue
                val cand = candidates[i]
                val artist = cand.primaryArtist
                val isFocused = focusedArtist != null && artist == focusedArtist
                val isPrimaryAnchor = primaryAnchorArtistNorm != null && artist == primaryAnchorArtistNorm
                val batchCount = if (artist.isEmpty()) 0 else artistCountsInBatch[artist] ?: 0
                val effectiveHardMax = if (isPrimaryAnchor) lockedAnchorCap else hardMaxPerArtist
                val effectiveMaxInBatch = if (isPrimaryAnchor) lockedAnchorCap else maxPerArtistInBatch
                if (!isFocused && effectiveHardMax != null && artist.isNotEmpty() && batchCount >= effectiveHardMax) {
                    continue
                }
                val recentOccurrences = if (artist.isEmpty()) {
                    0
                } else if (isPrimaryAnchor) {
                    val tailSize = minOf(recentWindow.size, lockedAnchorSpacing)
                    (recentWindow.size - tailSize until recentWindow.size).count { recentWindow[it] == artist }
                } else {
                    recentWindowCounts[artist] ?: 0
                }
                val familiarSpacingOk = isFocused || !(cand.isFamiliar || cand.isHook) ||
                    mode == OurWaveMode.OFFLINE || mode == OurWaveMode.LIBRARY ||
                    tracksSinceLastFamiliar >= effectiveFamiliarSpacing
                val isImmediateBoundaryRepeat = !isFocused &&
                    pickedList.isEmpty() &&
                    artist.isNotEmpty() &&
                    artist == immediatePrevPlayedArtist
                val isAdjacentSameArtist = !isFocused &&
                    artist.isNotEmpty() &&
                    (artist == lastSelectedArtist || isImmediateBoundaryRepeat)
                val satisfiesStrict = isFocused || (
                    !isAdjacentSameArtist &&
                        (artist.isEmpty() || (batchCount < effectiveMaxInBatch && recentOccurrences == 0)) &&
                        familiarSpacingOk
                    )
                val clusterBonus = if (interleaveClusters && cand.originSeed != null) {
                    val originCount = originCountsInBatch[cand.originSeed] ?: 0
                    val coverageBoost = when (originCount) {
                        0 -> 1.4f
                        1 -> 0.4f
                        else -> 0f
                    }
                    val alternateBoost = if (lastOriginSeed != null && cand.originSeed != lastOriginSeed) 0.55f else 0f
                    coverageBoost + alternateBoost
                } else {
                    0f
                }
                val hookBonus = if (interleaveClusters && mode == OurWaveMode.PERSONAL && (cand.isFamiliar || cand.isHook) && familiarSpacingOk) {
                    val originParity = if (cand.originSeed == null) 1.4f else 0f
                    val leadHook = if (pickedList.isEmpty()) 0.55f else 0f
                    val flagshipParity = if (
                        pickedList.size >= 2 &&
                        !pickedFlagshipHook &&
                        cand.hookSource == FLAGSHIP_HOOK_TRACE_KEY
                    ) {
                        FLAGSHIP_EXPLORING_PARITY_BOOST
                    } else {
                        0f
                    }
                    originParity + leadHook + flagshipParity
                } else {
                    0f
                }
                val candScore = if (useVectorScore) cand.vecScore else cand.baseScore
                val effectiveBase = candScore + clusterBonus + hookBonus

                if (satisfiesStrict) {
                    if (strictTopIdx != null && strictTopScore != null) {
                        strictTopCount = insertTopK(strictTopIdx, strictTopScore, strictTopCount, i, effectiveBase)
                    }
                    if (effectiveBase > bestStrictScore) {
                        bestStrictScore = effectiveBase
                        bestStrictIdx = i
                    }
                }

                val familiarPenalty = if (!familiarSpacingOk) 5.0f else 0f
                val boundaryPenalty = if (isImmediateBoundaryRepeat) 10.0f else 0f
                val fallbackScore = effectiveBase - recentOccurrences * 8.0f - batchCount * 6.0f - familiarPenalty - boundaryPenalty
                if (!satisfiesStrict &&
                    !isAdjacentSameArtist &&
                    !isImmediateBoundaryRepeat &&
                    (artist.isEmpty() || batchCount == 0) &&
                    effectiveBase > bestSpacedStrongBase
                ) {
                    bestSpacedStrongBase = effectiveBase
                    bestSpacedStrongIdx = i
                }
                if (isAdjacentSameArtist) {
                    if (fallbackScore > bestAdjacentFallbackScore) {
                        bestAdjacentFallbackScore = fallbackScore
                        bestAdjacentFallbackIdx = i
                    }
                } else {
                    if (fallbackTopIdx != null && fallbackTopScore != null) {
                        fallbackTopCount = insertTopK(fallbackTopIdx, fallbackTopScore, fallbackTopCount, i, fallbackScore)
                    }
                    if (fallbackScore > bestFallbackScore) {
                        bestFallbackScore = fallbackScore
                        bestFallbackIdx = i
                    }
                }
            }

            // Avoid letting weak off-vibe tracks jump ahead of much stronger non-adjacent candidates held only by spacing.
            val preferStrongFallback = bestStrictIdx >= 0 &&
                bestSpacedStrongIdx >= 0 &&
                bestStrictScore < 1.25f &&
                bestSpacedStrongBase >= bestStrictScore + 1.8f
            val greedyIdx = when {
                preferStrongFallback -> bestSpacedStrongIdx
                bestStrictIdx >= 0 -> bestStrictIdx
                bestFallbackIdx >= 0 -> bestFallbackIdx
                // Allow same-artist backfill in open-cap modes only when no other artist remains.
                (pickedList.isEmpty() || hardMaxPerArtist == null) && bestAdjacentFallbackIdx >= 0 -> bestAdjacentFallbackIdx
                else -> break
            }

            var chosenIdx = greedyIdx
            var propensity = 1f
            var explored = false
            if (canExplore && !preferStrongFallback) {
                val activeTopIdx: IntArray?
                val activeCount: Int
                when {
                    bestStrictIdx >= 0 -> {
                        activeTopIdx = strictTopIdx
                        activeCount = strictTopCount
                    }
                    bestFallbackIdx >= 0 -> {
                        activeTopIdx = fallbackTopIdx
                        activeCount = fallbackTopCount
                    }
                    else -> {
                        activeTopIdx = null
                        activeCount = 0
                    }
                }
                if (activeTopIdx != null && activeCount >= 2) {
                    val k = activeCount
                    if (random.nextFloat() < safeEpsilon) {
                        val slot = random.nextInt(k)
                        chosenIdx = activeTopIdx[slot]
                        explored = chosenIdx != greedyIdx
                    }
                    propensity = if (chosenIdx == greedyIdx) {
                        (1f - safeEpsilon) + safeEpsilon / k.toFloat()
                    } else {
                        safeEpsilon / k.toFloat()
                    }
                }
            }

            pickedMask[chosenIdx] = true
            remaining--
            val picked = candidates[chosenIdx]
            val chosenScore = if (useVectorScore) picked.vecScore else picked.baseScore
            pickedList.add(
                DiversifiedWavePick(
                    candidate = picked,
                    effectiveScore = chosenScore,
                    propensity = round4(propensity),
                    explored = explored,
                )
            )
            if (picked.hookSource == FLAGSHIP_HOOK_TRACE_KEY) {
                pickedFlagshipHook = true
            }
            lastOriginSeed = picked.originSeed
            if (picked.originSeed != null) {
                originCountsInBatch[picked.originSeed] = (originCountsInBatch[picked.originSeed] ?: 0) + 1
            }
            tracksSinceLastFamiliar = if (picked.isFamiliar || picked.isHook) 0 else (tracksSinceLastFamiliar + 1)
            if (picked.primaryArtist.isNotEmpty()) {
                lastSelectedArtist = picked.primaryArtist
                artistCountsInBatch[picked.primaryArtist] = (artistCountsInBatch[picked.primaryArtist] ?: 0) + 1
                if (minArtistSpacing > 0) {
                    if (recentWindow.size >= minArtistSpacing) {
                        val evicted = recentWindow.removeFirst()
                        val prevCount = recentWindowCounts[evicted] ?: 0
                        if (prevCount <= 1) recentWindowCounts.remove(evicted) else recentWindowCounts[evicted] = prevCount - 1
                    }
                    recentWindow.addLast(picked.primaryArtist)
                    recentWindowCounts[picked.primaryArtist] = (recentWindowCounts[picked.primaryArtist] ?: 0) + 1
                }
            } else {
                lastSelectedArtist = null
            }
        }
        return pickedList
    }

    private fun insertTopK(
        indices: IntArray,
        scores: FloatArray,
        currentCount: Int,
        candIdx: Int,
        score: Float,
    ): Int {
        val maxK = indices.size
        if (currentCount >= maxK && !(score > scores[maxK - 1])) {
            return currentCount
        }
        val newCount = if (currentCount < maxK) currentCount + 1 else maxK
        var pos = newCount - 1
        // Strict `>` keeps earlier indices ahead on equal scores, matching stable descending sort.
        while (pos > 0 && score > scores[pos - 1]) {
            indices[pos] = indices[pos - 1]
            scores[pos] = scores[pos - 1]
            pos--
        }
        indices[pos] = candIdx
        scores[pos] = score
        return newCount
    }

    private fun round4(value: Float): Float = round(value * 10_000f) / 10_000f
}
