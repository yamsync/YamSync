package io.github.audiz.wave

import io.github.audiz.dsp.TrackAudioFeatures
import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.localTimezoneOffsetMs
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.TrackPlayStatsView
import io.github.audiz.wave.microai.AggregatedTasteModel
import io.github.audiz.wave.microai.ArtistVectorMap
import io.github.audiz.wave.microai.LocalTimeContext
import io.github.audiz.wave.microai.MicroAiRanker
import io.github.audiz.wave.microai.MicroAiRankingContext
import io.github.audiz.wave.microai.MicroAiWeightSpec
import io.github.audiz.wave.microai.SessionRepulsionRing
import io.github.audiz.wave.microai.TasteClusterSnapshot
import io.github.audiz.wave.remote.RemoteTrackDto
import io.github.audiz.wave.remote.RemoteWaveCoordinator
import kotlin.math.round
import kotlin.math.sqrt

internal class RemoteWaveReranker(
    private val getSessionRepulsionRing: () -> SessionRepulsionRing? = { null },
    private val getAudioFeaturesByTaste: () -> Map<String, TrackAudioFeatures> = { emptyMap() },
) {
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

    fun rerankAndBuildTraces(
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
        diversityMode: WaveDiversityMode = WaveDiversityMode.AUTO,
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
            .mapNotNull { it.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart)?.takeIf { k -> k.isNotEmpty() } }
            .toHashSet()
        val audioFeatures = getAudioFeaturesByTaste()
        val acousticTarget = OurWaveRanker.buildAcousticTarget(sessionMood, audioFeatures)
        val isPersonalExploring = mode == OurWaveMode.PERSONAL && sessionMood.phase == WaveMoodPhase.EXPLORING
        val isLockedNonDiscover = sessionMood.phase == WaveMoodPhase.LOCKED && mode != OurWaveMode.DISCOVER
        val (remoteRankWeight, localScoreWeight) = resolveBlendingWeights(
            isLockedNonDiscover = isLockedNonDiscover,
            diversityMode = diversityMode,
        )
        val wideRecentPenalties = if (isLockedNonDiscover && diversityMode == WaveDiversityMode.WIDE) {
            buildWideRecentArtistPenalties(recentArtists)
        } else {
            emptyMap()
        }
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
            val wideRecentPen = wideRecentPenalties[normArt] ?: 0f
            val coreTasteBonus = if (isPersonalExploring &&
                rawArtW >= EXPLORING_CORE_TASTE_WEIGHT &&
                normArt !in sessionMood.cooledArtists
            ) {
                EXPLORING_CORE_TASTE_BONUS
            } else {
                0f
            }
            val clientScore = remoteRankWeight * zRank +
                localScoreWeight * bd.logit.coerceIn(-4f, 4f) +
                (acousticOffset ?: 0f) +
                negArtistPen +
                wideRecentPen +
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
            isActiveAnchor = { it.isActiveAnchor },
            primaryArtistKey = { item ->
                normalizeTrackTastePart(item.track.artists.firstOrNull()?.name.orEmpty())
            },
            familyIdOf = { it.familyId },
            avoidFirstArtistKeys = avoidFirstArtistKeys,
            diversityMode = diversityMode,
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

    private fun round4(value: Float): Float = round(value * 10_000f) / 10_000f

    companion object {
        internal const val REMOTE_RANK_WEIGHT = 0.65f
        internal const val LOCAL_SCORE_WEIGHT = 0.55f
        internal const val HARD_REJECT_SIGNAL_THRESHOLD = 0.85f
        internal const val LOCKED_TAIL_MIN_SCORE = -1.20f
        internal const val FOCUSED_LOCKED_TAIL_MIN_SCORE = -1.10f
        internal const val WIDE_LOCKED_TAIL_MIN_SCORE = -2.00f
        internal const val MIN_LOCKED_REMOTE_BATCH = 5
        internal const val EXPLORING_DIVERSE_FAMILY_TOP_SLOTS = 6
        internal const val EXPLORING_CORE_TASTE_WEIGHT = 2.0f
        internal const val EXPLORING_CORE_TASTE_BONUS = 0.55f

        internal fun resolveBlendingWeights(
            isLockedNonDiscover: Boolean,
            diversityMode: WaveDiversityMode,
        ): Pair<Float, Float> {
            if (!isLockedNonDiscover) return REMOTE_RANK_WEIGHT to LOCAL_SCORE_WEIGHT
            return when (diversityMode) {
                WaveDiversityMode.FOCUSED -> 0.60f to 0.60f
                WaveDiversityMode.AUTO -> 0.68f to 0.52f
                WaveDiversityMode.WIDE -> 0.85f to 0.25f
            }
        }

        internal fun buildWideRecentArtistPenalties(recentArtists: List<String>): Map<String, Float> {
            if (recentArtists.isEmpty()) return emptyMap()
            val out = HashMap<String, Float>(recentArtists.size * 2)
            val total = recentArtists.size
            for (i in 0 until total) {
                val key = normalizeTrackTastePart(recentArtists[i])
                if (key.isEmpty()) continue
                val fromEnd = total - 1 - i
                val pen = when (fromEnd) {
                    0, 1 -> -0.85f
                    2, 3 -> -0.50f
                    else -> -0.25f
                }
                val prev = out[key]
                if (prev == null || pen < prev) {
                    out[key] = pen
                }
            }
            return out
        }

        internal fun lockedTailMinScore(diversityMode: WaveDiversityMode): Float = when (diversityMode) {
            WaveDiversityMode.FOCUSED -> FOCUSED_LOCKED_TAIL_MIN_SCORE
            WaveDiversityMode.AUTO -> LOCKED_TAIL_MIN_SCORE
            WaveDiversityMode.WIDE -> WIDE_LOCKED_TAIL_MIN_SCORE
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
            isActiveAnchor: (T) -> Boolean = { false },
            diversityMode: WaveDiversityMode = WaveDiversityMode.AUTO,
        ): List<T> {
            if (scored.isEmpty() || batchSize <= 0) return emptyList()
            val withoutRejected = scored.filterNot(isHardRejected).ifEmpty { scored }
            val sorted = withoutRejected.sortedByDescending(scoreOf)
            val trimmed = if (phase == WaveMoodPhase.LOCKED && mode != OurWaveMode.DISCOVER) {
                val minKeep = minOf(MIN_LOCKED_REMOTE_BATCH, batchSize, sorted.size)
                val maxPerArtist = lockedPerArtistCap(batchSize, diversityMode)
                val tailMinScore = lockedTailMinScore(diversityMode)
                val eligibleRaw = sorted.filter { item ->
                    isProtected(item) || localScoreOf(item) >= tailMinScore
                }
                val cappedEligible = applyPerArtistCap(eligibleRaw, maxPerArtist, primaryArtistKey)
                val artistAdjusted = if (cappedEligible.size in minKeep until batchSize) {
                    val relaxedCap = relaxedPerArtistCap(batchSize, diversityMode)
                    if (relaxedCap > maxPerArtist && eligibleRaw.size > cappedEligible.size) {
                        val relaxed = applyPerArtistCap(eligibleRaw, relaxedCap, primaryArtistKey)
                        if (relaxed.size >= batchSize || diversityMode == WaveDiversityMode.WIDE) {
                            relaxed
                        } else {
                            cappedEligible
                        }
                    } else {
                        val tightenedCap = lockedPerArtistCap(cappedEligible.size, diversityMode)
                        if (tightenedCap < maxPerArtist) {
                            applyPerArtistCap(eligibleRaw, tightenedCap, primaryArtistKey)
                        } else {
                            cappedEligible
                        }
                    }
                } else {
                    cappedEligible
                }
                val anchorAdjusted = applyActiveAnchorCap(
                    items = artistAdjusted,
                    batchSize = batchSize,
                    diversityMode = diversityMode,
                    isActiveAnchor = isActiveAnchor,
                )
                if (anchorAdjusted.size >= minKeep) {
                    anchorAdjusted
                } else {
                    val fallbackCap = lockedPerArtistCap(minKeep, diversityMode)
                    val cappedFallback = applyPerArtistCap(sorted, fallbackCap, primaryArtistKey)
                    val usableFallback = if (cappedFallback.size >= minKeep) {
                        cappedFallback
                    } else if (fallbackCap < 2) {
                        applyPerArtistCap(sorted, 2, primaryArtistKey)
                    } else {
                        cappedFallback
                    }
                    if (usableFallback.size >= minKeep) usableFallback.take(minKeep) else sorted.take(minKeep)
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

        internal fun lockedPerArtistCap(
            batchSize: Int,
            diversityMode: WaveDiversityMode = WaveDiversityMode.AUTO,
        ): Int = when (diversityMode) {
            WaveDiversityMode.FOCUSED -> maxOf(2, (batchSize * 3) / 7)
            WaveDiversityMode.AUTO -> maxOf(2, (batchSize * 2) / 7)
            WaveDiversityMode.WIDE -> if (batchSize <= 10) 1 else maxOf(1, batchSize / 7)
        }

        private fun relaxedPerArtistCap(batchSize: Int, diversityMode: WaveDiversityMode): Int = when (diversityMode) {
            WaveDiversityMode.FOCUSED -> lockedPerArtistCap(batchSize, WaveDiversityMode.FOCUSED)
            WaveDiversityMode.AUTO -> maxOf(2, (batchSize * 3) / 7)
            WaveDiversityMode.WIDE -> 2
        }

        private fun <T> applyActiveAnchorCap(
            items: List<T>,
            batchSize: Int,
            diversityMode: WaveDiversityMode,
            isActiveAnchor: (T) -> Boolean,
        ): List<T> {
            val anchorCap = when (diversityMode) {
                WaveDiversityMode.FOCUSED -> return items
                WaveDiversityMode.AUTO -> maxOf(2, (batchSize * 3) / 7)
                WaveDiversityMode.WIDE -> maxOf(1, batchSize / 3)
            }
            val selected = ArrayList<T>(items.size)
            val deferredAnchors = ArrayList<T>()
            var anchorsTaken = 0
            for (item in items) {
                if (isActiveAnchor(item)) {
                    if (anchorsTaken < anchorCap) {
                        anchorsTaken++
                        selected.add(item)
                    } else {
                        deferredAnchors.add(item)
                    }
                } else {
                    selected.add(item)
                }
            }
            val targetSize = minOf(batchSize, items.size)
            if (selected.size < targetSize && deferredAnchors.isNotEmpty()) {
                selected.addAll(deferredAnchors.take(targetSize - selected.size))
            }
            return selected
        }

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

        internal fun <T> spaceConsecutiveSameArtist(
            items: List<T>,
            limit: Int,
            primaryArtistKey: (T) -> String,
            avoidFirstArtistKeys: Set<String> = emptySet(),
        ): List<T> {
            if (items.size <= 1 || limit <= 0) return items.take(limit.coerceAtLeast(0))
            val targetCount = minOf(limit, items.size)
            val remaining = items.toMutableList()
            val remainingCounts = HashMap<String, Int>(items.size * 2)
            for (item in items) {
                val k = primaryArtistKey(item)
                if (k.isNotEmpty()) {
                    remainingCounts[k] = (remainingCounts[k] ?: 0) + 1
                }
            }
            val result = ArrayList<T>(targetCount)
            var prevArtist = ""
            while (result.size < targetCount && remaining.isNotEmpty()) {
                val slotsLeft = targetCount - result.size
                val remainingSize = remaining.size
                // Place an artist as soon as deferring it another slot would leave too few
                // non-matching tracks to separate its remaining forced occurrences.
                var forcedArtist: String? = null
                for ((artist, count) in remainingCounts) {
                    if (artist == prevArtist) continue
                    if (prevArtist.isEmpty() && artist in avoidFirstArtistKeys) continue
                    val forcedOccurrences = slotsLeft - (remainingSize - count)
                    if (forcedOccurrences > slotsLeft / 2) {
                        forcedArtist = artist
                        break
                    }
                }
                val pickIdx = if (forcedArtist != null) {
                    remaining.indexOfFirst { primaryArtistKey(it) == forcedArtist }.coerceAtLeast(0)
                } else if (prevArtist.isEmpty()) {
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
                if (prevArtist.isNotEmpty()) {
                    val left = (remainingCounts[prevArtist] ?: 1) - 1
                    if (left > 0) remainingCounts[prevArtist] = left else remainingCounts.remove(prevArtist)
                }
            }
            return result
        }
    }
}
