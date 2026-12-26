package io.github.audiz.wave.microai

import io.github.audiz.addons.AiFilterMode
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.wave.ArtistSimilarityGraph
import io.github.audiz.wave.OurWaveMode
import io.github.audiz.wave.OurWaveSessionSnapshot
import io.github.audiz.wave.WaveMoodPhase
import kotlin.math.abs
import kotlin.math.tanh

internal data class MicroAiRankingContext(
    val map: ArtistVectorMap?,
    val aggregated: AggregatedTasteModel,
    val clusters: TasteClusterSnapshot,
    val sessionMood: OurWaveSessionSnapshot,
    val repulsionRing: SessionRepulsionRing,
    val similarityGraph: ArtistSimilarityGraph,
    val mode: OurWaveMode,
    val focusedArtistNorm: String?,
    val recentCooldownArtists: Set<String>,
    val timeContext: LocalTimeContext,
    val positiveAnchorSlots: IntArray,
    val positiveAnchorArtists: List<String>,
    val dominantFamilyIds: Set<Int>,
    val anchorYears: IntArray,
    val resolveTrackVector: ((String) -> FloatArray?)? = null,
) {
    companion object {
        fun build(
            map: ArtistVectorMap?,
            aggregated: AggregatedTasteModel,
            clusters: TasteClusterSnapshot,
            sessionMood: OurWaveSessionSnapshot,
            repulsionRing: SessionRepulsionRing,
            similarityGraph: ArtistSimilarityGraph,
            mode: OurWaveMode,
            focusedArtist: String?,
            recentArtistNames: List<String>,
            timeContext: LocalTimeContext,
            seedAnchorTracks: List<FullTrackInfo> = emptyList(),
            resolveTrackVector: ((String) -> FloatArray?)? = null,
        ): MicroAiRankingContext {
            val effectiveAnchors = when {
                sessionMood.positiveAnchors.isNotEmpty() -> sessionMood.positiveAnchors
                mode == OurWaveMode.TRACK || mode == OurWaveMode.AI_PROMPT -> seedAnchorTracks
                else -> emptyList()
            }
            val posSlots = LinkedHashSet<Int>()
            val anchorArtists = ArrayList<String>(effectiveAnchors.size)
            val seenAnchorNorm = HashSet<String>(effectiveAnchors.size * 2)
            val domFams = HashSet<Int>()
            val years = ArrayList<Int>(effectiveAnchors.size + sessionMood.lockedYears.size)
            for (y in sessionMood.lockedYears) {
                if (y in 1900..2150) years.add(y)
            }
            val (soloAnchors, collabAnchors) = effectiveAnchors.partition { it.artists.size <= 1 }
            for (anchor in soloAnchors + collabAnchors) {
                val rawAnchorArtist = anchor.artists.firstOrNull()?.name?.trim().orEmpty()
                val normAnchorArtist = normalizeTrackTastePart(rawAnchorArtist)
                if (normAnchorArtist.isNotEmpty() && seenAnchorNorm.add(normAnchorArtist)) {
                    anchorArtists.add(rawAnchorArtist)
                }
                if (map != null) {
                    val slot = map.resolveAnchorSlotForSession(anchor.artists, rawAnchorArtist, domFams)
                    if (slot < 0) continue
                    posSlots.add(slot)
                    val fam = map.familyId(slot)
                    if (fam > 0) domFams.add(fam)
                    val yr = anchor.albums.firstOrNull()?.year?.takeIf { it in 1900..2150 }
                        ?: map.canonicalYear(slot).takeIf { it > 0 }
                    if (yr != null) years.add(yr)
                } else {
                    val yr = anchor.albums.firstOrNull()?.year?.takeIf { it in 1900..2150 }
                    if (yr != null) years.add(yr)
                }
            }
            val recentCooldown = recentArtistNames
                .takeLast(6)
                .map(::normalizeTrackTastePart)
                .filterTo(HashSet()) { it.isNotEmpty() }

            return MicroAiRankingContext(
                map = map,
                aggregated = aggregated,
                clusters = clusters,
                sessionMood = sessionMood,
                repulsionRing = repulsionRing,
                similarityGraph = similarityGraph,
                mode = mode,
                focusedArtistNorm = focusedArtist?.let(::normalizeTrackTastePart)?.takeIf { it.isNotEmpty() },
                recentCooldownArtists = recentCooldown,
                timeContext = timeContext,
                positiveAnchorSlots = posSlots.toIntArray(),
                positiveAnchorArtists = anchorArtists,
                dominantFamilyIds = domFams,
                anchorYears = years.distinct().toIntArray(),
                resolveTrackVector = resolveTrackVector,
            )
        }
    }
}

// Evaluates localSimilarity only against concrete anchor/medoid slots (never averaged cross-scene centroids).
internal object MicroAiRanker {

    fun shouldBlockByAiLevel(
        aiLevel: Int,
        aiFilterMode: AiFilterMode,
        isTrackOrArtistLiked: Boolean,
    ): Boolean = aiFilterMode == AiFilterMode.SKIP_IN_WAVE && aiLevel >= 2 && !isTrackOrArtistLiked

    fun scoreCandidate(
        track: FullTrackInfo,
        context: MicroAiRankingContext,
        rawArtistWeight: Float,
        freshnessAdjustment: Float,
        isAnchorOrigin: Boolean,
        isLiked: Boolean,
        isSoftLiked: Boolean,
        externalAiLevel: Int = 0,
    ): MicroAiScoreBreakdown {
        val map = context.map
        val primaryArtistRaw = track.artists.firstOrNull()?.name.orEmpty()
        val primaryArtistNorm = normalizeTrackTastePart(primaryArtistRaw)
        val isFocused = context.focusedArtistNorm != null && primaryArtistNorm == context.focusedArtistNorm
        val phase = context.sessionMood.phase

        val candSlots = map?.resolveTrackSlots(track.artists, primaryArtistRaw)
        val candPrimary = candSlots?.primarySlot ?: -1

        val x = FloatArray(MicroAiWeightSpec.FEATURE_COUNT)

        // 0: cos_active (density-normalized max over concrete positive anchors, 0 in EXPLORING).
        var maxActiveSim = 0f
        if (map != null && candSlots != null && context.positiveAnchorSlots.isNotEmpty()) {
            for (ancSlot in context.positiveAnchorSlots) {
                val s = map.trackToAnchorLocalSimilarity(candSlots, ancSlot)
                if (s > maxActiveSim) maxActiveSim = s
            }
        }
        x[MicroAiWeightSpec.IDX_COS_ACTIVE] = if (
            phase == WaveMoodPhase.EXPLORING &&
            context.mode != OurWaveMode.TRACK &&
            context.mode != OurWaveMode.AI_PROMPT
        ) {
            0f
        } else {
            maxActiveSim.coerceIn(0f, 1f)
        }

        // 1: best_cluster_sim = max_k (s_loc(cand, M_k) * p_hat_k) over medoid clusters M1..M8.
        var bestClusterScore = 0f
        var bestClusterRawSim = 0f
        var bestCluster: TasteCluster? = null
        if (map != null && candSlots != null) {
            for (cluster in context.clusters.clusters) {
                val sim = map.trackToAnchorLocalSimilarity(candSlots, cluster.medoidSlot)
                val weighted = sim * cluster.meanPreference
                if (weighted > bestClusterScore) {
                    bestClusterScore = weighted
                    bestClusterRawSim = sim
                    bestCluster = cluster
                }
            }
        }
        val bestClusterIdx = bestCluster?.index ?: -1
        x[MicroAiWeightSpec.IDX_BEST_CLUSTER_SIM] = bestClusterScore.coerceIn(0f, 1f)

        val isProtectedAnchorOrLiked = isLiked ||
            rawArtistWeight > 0.35f ||
            (candPrimary >= 0 && candPrimary in context.positiveAnchorSlots)
        val protectedSlotsForCand = if (isProtectedAnchorOrLiked && candPrimary >= 0) {
            setOf(candPrimary)
        } else {
            emptySet()
        }
        val protectedKeysForCand = if (isProtectedAnchorOrLiked && primaryArtistRaw.isNotEmpty()) {
            setOf(ArtistNameNormalizer.normalizeArtistMatchKey(primaryArtistRaw))
        } else {
            emptySet()
        }

        // 2 & 3: repulsion_twin & repulsion_subgenre from SessionRepulsionRing.
        val allArtistNames = if (track.artists.size > 1) track.artists.map { it.name } else emptyList()
        val rep = context.repulsionRing.evaluate(
            map = map,
            candSlots = candSlots,
            candArtistKey = primaryArtistRaw,
            candAllArtistKeys = allArtistNames,
            protectedSlots = protectedSlotsForCand,
            protectedArtistKeys = protectedKeysForCand,
        )
        if (rep.twinHit > 0f || rep.subgenreRamp > 0f) {
            x[MicroAiWeightSpec.IDX_REPULSION_TWIN] = rep.twinHit
            x[MicroAiWeightSpec.IDX_REPULSION_SUBGENRE] = rep.subgenreRamp
        } else if (primaryArtistNorm.isNotEmpty() && primaryArtistNorm in context.sessionMood.cooledArtists) {
            x[MicroAiWeightSpec.IDX_REPULSION_TWIN] = 1f
            x[MicroAiWeightSpec.IDX_REPULSION_SUBGENRE] = 1f
        }

        // 4: dislike_sim against V_dislike slots (never spread a neighbor's dislike onto anchors/liked artists).
        var maxDislikeRamp = 0f
        if (map != null && candSlots != null && context.clusters.dislikedSlots.isNotEmpty()) {
            for (dSlot in context.clusters.dislikedSlots) {
                val isExactDislike = candSlots.primarySlot == dSlot || candSlots.secondarySlot == dSlot
                if (!isExactDislike && isProtectedAnchorOrLiked) continue
                val s = if (isExactDislike) 1f else map.trackToAnchorMaxLocalSimilarity(candSlots, dSlot)
                if (s > ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD) {
                    val ramp = ((s - ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD) /
                        (1f - ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD)).coerceIn(0f, 1f)
                    if (ramp > maxDislikeRamp) maxDislikeRamp = ramp
                }
            }
        }
        x[MicroAiWeightSpec.IDX_DISLIKE_SIM] = maxDislikeRamp

        // 5: direct_graph_pos from local ArtistSimilarityGraph.
        var bestDirectGraph = 0f
        if (!context.similarityGraph.isEmpty() && primaryArtistRaw.isNotEmpty()) {
            for (anchorArtistRaw in context.positiveAnchorArtists) {
                if (normalizeTrackTastePart(anchorArtistRaw) == primaryArtistNorm) continue
                val s = context.similarityGraph.directSimilarity(anchorArtistRaw, primaryArtistRaw)
                if (s > bestDirectGraph) bestDirectGraph = s
            }
        }
        x[MicroAiWeightSpec.IDX_DIRECT_GRAPH_POS] = bestDirectGraph.coerceIn(0f, 1f)

        // 6: anchor_origin (1.0 for direct child of active LOCKED seed).
        x[MicroAiWeightSpec.IDX_ANCHOR_ORIGIN] = if (
            isAnchorOrigin && phase != WaveMoodPhase.EXPLORING && context.mode != OurWaveMode.OFFLINE
        ) {
            1f
        } else {
            0f
        }

        // 7 & 8: family_match (+1/-1/0) and family-compatible era_proximity (0..1).
        var familyCompatible = true
        if (map != null && candPrimary >= 0) {
            val candFam = map.familyId(candPrimary)
            if (candFam > 0 && context.dominantFamilyIds.isNotEmpty()) {
                if (candFam in context.dominantFamilyIds) {
                    x[MicroAiWeightSpec.IDX_FAMILY_MATCH] = 1f
                } else {
                    x[MicroAiWeightSpec.IDX_FAMILY_MATCH] = -1f
                    familyCompatible = maxActiveSim >= 0.25f
                }
            }
            val candYear = track.albums.firstOrNull()?.year?.takeIf { it in 1900..2150 }
                ?: map.canonicalYear(candPrimary).takeIf { it > 0 }
                ?: 0
            if (familyCompatible && candYear > 0 && context.anchorYears.isNotEmpty()) {
                var minDiff = Int.MAX_VALUE
                for (ay in context.anchorYears) {
                    val d = abs(candYear - ay)
                    if (d < minDiff) minDiff = d
                }
                x[MicroAiWeightSpec.IDX_ERA_PROXIMITY] = (1f - minDiff / 15f).coerceIn(0f, 1f)
            }
        }

        // 9: script_comfort across 3 classes (Latin / Cyrillic / OtherNonLatin).
        val script = MicroAiTextClassifier.detectScript("$primaryArtistRaw ${track.title}")
        x[MicroAiWeightSpec.IDX_SCRIPT_COMFORT] = context.clusters.scriptComfortByClass[script] ?: 0f

        // 10: artist_affinity = tanh(artistWeight / 3).
        x[MicroAiWeightSpec.IDX_ARTIST_AFFINITY] = tanh((rawArtistWeight / 3.0f).toDouble()).toFloat()

        // 11: track_freshness = freshnessAdjustment / 3.0.
        x[MicroAiWeightSpec.IDX_TRACK_FRESHNESS] = (freshnessAdjustment / 3.0f).coerceIn(-1f, 1f)

        // 12: session_artist_cooldown (1.0 if in last 6 tracks; 0 when focusedArtist).
        x[MicroAiWeightSpec.IDX_SESSION_COOLDOWN] = if (
            !isFocused && primaryArtistNorm.isNotEmpty() && primaryArtistNorm in context.recentCooldownArtists
        ) {
            1f
        } else {
            0f
        }

        // 13: is_familiar_like (1.0 liked / 0.5 soft-like / 0.0).
        x[MicroAiWeightSpec.IDX_IS_FAMILIAR_LIKE] = when {
            isLiked -> 1.0f
            isSoftLiked -> 0.5f
            else -> 0.0f
        }

        // 14: ai_level_norm (0.0 clean / 0.5 suspect / 1.0 confirmed AI).
        val mapAiLevel = if (map != null && candSlots != null) {
            val l1 = map.aiLevel(candSlots.primarySlot)
            val l2 = if (candSlots.secondarySlot >= 0) map.aiLevel(candSlots.secondarySlot) else 0
            maxOf(l1, l2)
        } else {
            0
        }
        val effectiveAiLevel = maxOf(mapAiLevel, externalAiLevel).coerceIn(0, 2)
        x[MicroAiWeightSpec.IDX_AI_LEVEL_NORM] = effectiveAiLevel * 0.5f

        // 15: time_of_day_affinity from best-matching cluster's smoothed hour_hist[2][4], scaled by cluster similarity.
        if (bestCluster != null && bestClusterRawSim > 0f) {
            val bucketProb = bestCluster.hourHist.getOrElse(context.timeContext.hourHistIndex) { 0f }
            val excess = ((bucketProb - 0.125f) / 0.375f).coerceIn(0f, 1f)
            x[MicroAiWeightSpec.IDX_TIME_OF_DAY_AFFINITY] = (excess * bestClusterRawSim).coerceIn(0f, 1f)
        }

        val contributions = FloatArray(MicroAiWeightSpec.FEATURE_COUNT)
        var priorScore = MicroAiWeightSpec.PRIOR_BIAS
        var logit = MicroAiWeightSpec.PRIOR_BIAS + context.aggregated.bias
        for (k in 0 until MicroAiWeightSpec.FEATURE_COUNT) {
            if (MicroAiWeightSpec.isFeatureActive(k, context.mode, phase, isFocused)) {
                priorScore += MicroAiWeightSpec.priorWeight(
                    index = k,
                    mode = context.mode,
                    phase = phase,
                    featureValue = x[k],
                ) * x[k]
            }
            val wEff = MicroAiWeightSpec.effectiveWeight(
                index = k,
                mode = context.mode,
                phase = phase,
                isFocusedArtist = isFocused,
                deltaW = context.aggregated.deltaWeights[k],
                featureValue = x[k],
            )
            val c = wEff * x[k]
            contributions[k] = c
            logit += c
        }
        val seasonal = MicroAiTextClassifier.seasonalAdjustment(track, context.timeContext)
        logit += seasonal

        val tasteDirAdj = computeTasteDirectionAdjustment(
            track = track,
            candPrimary = candPrimary,
            context = context,
            phase = phase,
        )
        logit += tasteDirAdj

        return MicroAiScoreBreakdown(
            logit = logit,
            bias = context.aggregated.bias,
            seasonalAdj = seasonal,
            features = x,
            contributions = contributions,
            aiLevel = effectiveAiLevel,
            bestClusterIndex = bestClusterIdx,
            isOov = candSlots == null,
            tasteDirAdj = tasteDirAdj,
            priorScore = priorScore,
            personalOffset = logit - priorScore,
        )
    }

    private fun computeTasteDirectionAdjustment(
        track: FullTrackInfo,
        candPrimary: Int,
        context: MicroAiRankingContext,
        phase: WaveMoodPhase,
    ): Float {
        val map = context.map ?: return 0f
        val tasteVec = context.aggregated.tasteVector
        if (tasteVec.size != ArtistVectorMap.DIM || context.aggregated.tasteVectorEpoch != map.basisEpoch) return 0f
        val itemVec = context.resolveTrackVector?.invoke(track.id)?.takeIf { it.size == ArtistVectorMap.DIM }
            ?: run {
                if (candPrimary < 0) return 0f
                val buf = FloatArray(ArtistVectorMap.DIM)
                if (map.resolveTrackVectorInto(track.artists, track.artists.firstOrNull()?.name.orEmpty(), buf) != null) {
                    buf
                } else {
                    map.decodeVector(candPrimary) ?: return 0f
                }
            }
        var dot = 0f
        for (i in 0 until ArtistVectorMap.DIM) {
            dot += tasteVec[i] * itemVec[i]
        }
        val phaseScale = if (phase == WaveMoodPhase.EXPLORING) 0.50f else 1.0f
        return (dot * 0.35f * phaseScale).coerceIn(-0.65f, 0.65f)
    }
}
