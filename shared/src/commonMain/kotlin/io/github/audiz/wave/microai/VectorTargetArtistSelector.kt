package io.github.audiz.wave.microai

import io.github.audiz.addons.AiFilterMode
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.wave.ArtistSimilarityGraph
import io.github.audiz.wave.OurWaveMode
import io.github.audiz.wave.OurWaveRanker
import io.github.audiz.wave.OurWaveSessionSnapshot
import io.github.audiz.wave.OurWaveTasteProfile
import io.github.audiz.wave.WaveMoodPhase
import io.github.audiz.wave.normalizeGraphArtist
import kotlin.math.abs
import kotlin.math.tanh
import kotlin.random.Random

internal object VectorTargetArtistSelector {
    const val DEFAULT_TARGET_ARTISTS = 12
    private const val MIN_NEIGHBOR_LOCAL_SIM = 0.10f
    private const val MIN_COLLAB_LOCAL_SIM = 0.08f
    private const val MIN_ALIAS_DEDUP_LOCAL_SIM = 0.25f
    private const val DIRECT_ANCHOR_SCORE = 0.34f
    private const val GRAPH_NEIGHBOR_MIN_WEIGHT = 0.28f
    private const val GRAPH_NEIGHBOR_STANDALONE_WEIGHT = 0.35f
    private const val GRAPH_NEIGHBOR_BONUS_SCALE = 0.28f
    private const val MIN_SAME_FAMILY_GRAPH_LOCAL_SIM = 0.03f
    private const val MEDOID_KEY_PREFIX = "medoid:"

    private const val FAMILY_POP = 2
    private const val FAMILY_HIPHOP = 3
    private const val FAMILY_METAL = 5
    private const val FAMILY_FOLK_CLASSICAL = 6
    private const val FAMILY_AMBIENT_NEWAGE = 7
    private const val FAMILY_JAZZ_BLUES = 8

    private val SOFT_NON_HEAVY_FAMILIES = setOf(
        FAMILY_POP,
        FAMILY_FOLK_CLASSICAL,
        FAMILY_AMBIENT_NEWAGE,
        FAMILY_JAZZ_BLUES,
        9, 10, 11, 13,
    )

    private data class CandidateAgg(
        val slot: Int,
        var bestSim: Float,
        var bestGraphWeight: Float,
        var bestOrigin: String,
        var isDirectAnchor: Boolean,
    )

    fun hasHardFamilyConflict(candFam: Int, anchorFamilies: Set<Int>): Boolean {
        if (candFam <= 0 || anchorFamilies.isEmpty() || candFam in anchorFamilies) return false
        if (candFam == FAMILY_METAL && anchorFamilies.all { it in SOFT_NON_HEAVY_FAMILIES }) return true
        if (candFam == FAMILY_HIPHOP && anchorFamilies.all {
                it in setOf(FAMILY_METAL, FAMILY_FOLK_CLASSICAL, FAMILY_AMBIENT_NEWAGE, FAMILY_JAZZ_BLUES)
            }
        ) {
            return true
        }
        return false
    }

    fun hasMismatchedCollaboration(
        track: FullTrackInfo,
        targetSlot: Int,
        map: ArtistVectorMap,
    ): Boolean {
        if (track.artists.size <= 1 || targetSlot < 0 || targetSlot >= map.artistCount) return false
        val targetFam = map.familyId(targetSlot)
        if (targetFam <= 0) return false
        for (artist in track.artists) {
            val coSlot = map.findSlot(artist)
            if (coSlot < 0 || coSlot == targetSlot) continue
            val coFam = map.familyId(coSlot)
            if (coFam > 0 && coFam != targetFam &&
                map.localSimilarityToAnchor(coSlot, targetSlot) < MIN_COLLAB_LOCAL_SIM
            ) {
                return true
            }
        }
        return false
    }

    fun artistMatchesCatalogTarget(
        track: FullTrackInfo,
        targetDisplayName: String,
        targetMatchKey: String,
    ): Boolean {
        if (targetMatchKey.isBlank()) return false
        val targetKeys = ArtistNameNormalizer.lookupCandidates(targetDisplayName).toHashSet().apply {
            add(targetMatchKey)
        }
        val targetTaste = normalizeTrackTastePart(targetDisplayName)
        for (artist in track.artists) {
            val candKeys = ArtistNameNormalizer.lookupCandidates(artist.name)
            if (candKeys.any { it in targetKeys }) return true
            val candTaste = normalizeTrackTastePart(artist.name)
            if (targetTaste.isNotEmpty() && candTaste == targetTaste) return true
        }
        return false
    }

    fun clusterOriginKey(medoidSlot: Int): String = "$MEDOID_KEY_PREFIX$medoidSlot"

    fun parseMedoidSlotKey(key: String): Int? = when {
        key.startsWith(MEDOID_KEY_PREFIX) -> key.removePrefix(MEDOID_KEY_PREFIX).substringBefore(':').toIntOrNull()
        key.startsWith("cluster:") -> {
            val rest = key.removePrefix("cluster:")
            if (':' in rest) rest.substringAfter(':').substringBefore(':').toIntOrNull() else null
        }
        else -> null
    }

    fun selectTargetArtists(
        map: ArtistVectorMap,
        clusters: TasteClusterSnapshot,
        repulsionRing: SessionRepulsionRing,
        sessionMood: OurWaveSessionSnapshot,
        profile: OurWaveTasteProfile,
        mode: OurWaveMode,
        anchorTrack: FullTrackInfo?,
        seedTracks: List<FullTrackInfo>,
        recentArtistNames: List<String>,
        hiddenArtists: Set<String>,
        aiFilterMode: AiFilterMode,
        similarityGraph: ArtistSimilarityGraph = ArtistSimilarityGraph.EMPTY,
        preferYandexIds: Boolean = true,
        requireYandexId: Boolean = false,
        maxArtists: Int = DEFAULT_TARGET_ARTISTS,
        tasteVector: FloatArray = FloatArray(0),
        tasteVectorEpoch: Int = 0,
        random: Random = Random.Default,
    ): SelectedArtistsPlan {
        val excludeConfirmedAi = aiFilterMode == AiFilterMode.SKIP_IN_WAVE
        val hiddenKeys = hiddenArtists.mapTo(HashSet()) { ArtistNameNormalizer.normalizeArtistMatchKey(it) }
        val cooledTaste = sessionMood.cooledArtists
        val recentCooldownTaste = recentArtistNames
            .takeLast(8)
            .map(::normalizeTrackTastePart)
            .filterTo(HashSet()) { it.isNotEmpty() }
        val veryRecentTaste = recentArtistNames
            .takeLast(4)
            .map(::normalizeTrackTastePart)
            .filterTo(HashSet()) { it.isNotEmpty() }
        val (protectedSlots, protectedKeys) = collectProtectedArtists(map, sessionMood, profile)
        val dislikedSlotSet = clusters.dislikedSlots.toHashSet()

        val isSlotBlocked: (Int, Boolean) -> Boolean = { slot, allowRecentAnchor ->
            isTargetSlotBlocked(
                slot = slot,
                allowRecentAnchor = allowRecentAnchor,
                map = map,
                excludeConfirmedAi = excludeConfirmedAi,
                requireYandexId = requireYandexId,
                hiddenKeys = hiddenKeys,
                cooledTaste = cooledTaste,
                profile = profile,
                sessionMood = sessionMood,
                mode = mode,
                veryRecentTaste = veryRecentTaste,
                recentCooldownTaste = recentCooldownTaste,
                protectedSlots = protectedSlots,
                protectedKeys = protectedKeys,
                repulsionRing = repulsionRing,
                dislikedSlotSet = dislikedSlotSet,
                dislikedSlots = clusters.dislikedSlots,
            )
        }

        val isLockedOrTrack = mode == OurWaveMode.TRACK || sessionMood.phase != WaveMoodPhase.EXPLORING
        if (isLockedOrTrack) {
            val lockedPlan = selectLockedOrTrackTargets(
                map = map,
                repulsionRing = repulsionRing,
                sessionMood = sessionMood,
                profile = profile,
                mode = mode,
                anchorTrack = anchorTrack,
                excludeConfirmedAi = excludeConfirmedAi,
                similarityGraph = similarityGraph,
                preferYandexIds = preferYandexIds,
                maxArtists = maxArtists,
                tasteVector = tasteVector,
                tasteVectorEpoch = tasteVectorEpoch,
                isSlotBlocked = isSlotBlocked,
                random = random,
            )
            if (lockedPlan != null) return lockedPlan
        }

        return selectExploreTargets(
            map = map,
            clusters = clusters,
            sessionMood = sessionMood,
            mode = mode,
            seedTracks = seedTracks,
            excludeConfirmedAi = excludeConfirmedAi,
            preferYandexIds = preferYandexIds,
            maxArtists = maxArtists,
            isSlotBlocked = isSlotBlocked,
            random = random,
        )
    }

    fun selectPlusOneTargetArtists(
        map: ArtistVectorMap,
        clusters: TasteClusterSnapshot,
        repulsionRing: SessionRepulsionRing,
        sessionMood: OurWaveSessionSnapshot,
        profile: OurWaveTasteProfile,
        referenceTracks: List<FullTrackInfo>,
        recentArtistNames: List<String>,
        hiddenArtists: Set<String>,
        aiFilterMode: AiFilterMode,
        similarityGraph: ArtistSimilarityGraph,
        requireYandexId: Boolean,
        maxArtists: Int,
    ): SelectedArtistsPlan {
        val excludeConfirmedAi = aiFilterMode == AiFilterMode.SKIP_IN_WAVE
        val hiddenKeys = hiddenArtists.mapTo(HashSet()) { ArtistNameNormalizer.normalizeArtistMatchKey(it) }
        val cooledTaste = sessionMood.cooledArtists
        val recentCooldownTaste = recentArtistNames
            .takeLast(6)
            .map(::normalizeTrackTastePart)
            .filterTo(HashSet()) { it.isNotEmpty() }
        val dislikedSlotSet = clusters.dislikedSlots.toHashSet()

        val anchorSlots = LinkedHashSet<Int>(6)
        val anchorFamilies = HashSet<Int>(6)
        val orderedRefs = if (sessionMood.phase != WaveMoodPhase.EXPLORING && sessionMood.positiveAnchors.isNotEmpty()) {
            sessionMood.positiveAnchors.take(3) + referenceTracks
        } else {
            referenceTracks
        }
        for (track in orderedRefs) {
            if (anchorSlots.size >= 6) break
            val rawName = track.artists.firstOrNull()?.name.orEmpty()
            val slot = map.resolveAnchorSlotForSession(track.artists, rawName, anchorFamilies)
            if (slot < 0) continue
            if (anchorSlots.add(slot)) {
                val fam = map.familyId(slot)
                if (fam > 0) anchorFamilies.add(fam)
            }
        }
        if (anchorSlots.isEmpty()) {
            return SelectedArtistsPlan(emptyList(), emptySet(), emptyList())
        }

        fun isBlocked(slot: Int, isSameLibraryArtist: Boolean): Boolean {
            if (slot < 0 || slot >= map.artistCount) return true
            if (excludeConfirmedAi && map.aiLevel(slot) >= 2) return true
            if (requireYandexId && map.ymArtistId(slot) <= 0L) return true
            val display = map.displayName(slot)
            if (display.isBlank()) return true
            if (!isSameLibraryArtist && OurWaveRanker.isLowQualityArtistName(display)) return true
            val matchKey = ArtistNameNormalizer.normalizeArtistMatchKey(display)
            val tasteKey = normalizeTrackTastePart(display)
            if (matchKey in hiddenKeys || tasteKey in cooledTaste || tasteKey in profile.highSkipArtists) return true
            if (!isSameLibraryArtist && tasteKey in recentCooldownTaste) return true
            if (slot in dislikedSlotSet) return true
            val rep = repulsionRing.evaluate(
                map = map,
                candSlots = TrackSlotMatch(slot),
                candArtistKey = matchKey,
                protectedSlots = if (isSameLibraryArtist) setOf(slot) else emptySet(),
                protectedArtistKeys = if (isSameLibraryArtist) setOf(matchKey) else emptySet(),
            )
            if (rep.twinHit > 0f) return true
            if (!isSameLibraryArtist) {
                for (dSlot in clusters.dislikedSlots) {
                    if (map.localSimilarityToAnchor(slot, dSlot) >= ArtistVectorMap.LOCAL_TWIN_THRESHOLD) return true
                }
            }
            return false
        }

        val anchorOriginKeys = LinkedHashSet<String>(anchorSlots.size)
        val level1Targets = ArrayList<CatalogTargetArtist>(4)
        val selectedAliases = ArrayList<Pair<Int, String>>(maxArtists)
        val usedSlots = HashSet<Int>(maxArtists * 2)
        val neighborsBySlot = LinkedHashMap<Int, CandidateAgg>()

        for (aSlot in anchorSlots) {
            val origin = "anchor:$aSlot"
            anchorOriginKeys.add(origin)
            val anchorFam = map.familyId(aSlot)
            val anchorFamSet = if (anchorFam > 0) setOf(anchorFam) else emptySet()

            if (level1Targets.size < 4 && !isBlocked(aSlot, true) && usedSlots.add(aSlot)) {
                val target = makeTarget(map, aSlot, origin, DIRECT_ANCHOR_SCORE, isDirectAnchor = true)
                level1Targets.add(target)
                selectedAliases.add(aSlot to target.matchKey)
            }

            val topNeighbors = map.topKLocalNeighborsOfSlot(aSlot, k = 16, excludeConfirmedAi = excludeConfirmedAi)
            for (nbr in topNeighbors) {
                if (nbr.slot in anchorSlots || nbr.score < ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD) continue
                if (nbr.score < ArtistVectorMap.LOCAL_TWIN_THRESHOLD &&
                    hasHardFamilyConflict(map.familyId(nbr.slot), anchorFamSet)
                ) {
                    continue
                }
                if (isBlocked(nbr.slot, false)) continue
                val prev = neighborsBySlot[nbr.slot]
                if (prev == null || nbr.score > prev.bestSim) {
                    neighborsBySlot[nbr.slot] = CandidateAgg(
                        slot = nbr.slot,
                        bestSim = nbr.score,
                        bestGraphWeight = prev?.bestGraphWeight ?: 0f,
                        bestOrigin = origin,
                        isDirectAnchor = false,
                    )
                }
            }

            if (!similarityGraph.isEmpty()) {
                val anchorName = map.displayName(aSlot)
                val graphNeighbors = similarityGraph.topSimilarArtists(anchorName, limit = 6, minWeight = 0.45f)
                for (gName in graphNeighbors) {
                    val gSlot = map.findSlotByName(gName)
                    if (gSlot < 0 || gSlot in anchorSlots || isBlocked(gSlot, false)) continue
                    val gWeight = similarityGraph.directSimilarity(anchorName, gName)
                    val localSim = map.localSimilarityToAnchor(gSlot, aSlot)
                    val gFam = map.familyId(gSlot)
                    if (hasHardFamilyConflict(gFam, anchorFamSet)) continue
                    val sameFam = anchorFam > 0 && gFam == anchorFam
                    if (localSim < ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD &&
                        !(sameFam && localSim >= MIN_SAME_FAMILY_GRAPH_LOCAL_SIM)
                    ) {
                        continue
                    }
                    val prev = neighborsBySlot[gSlot]
                    if (prev == null) {
                        neighborsBySlot[gSlot] = CandidateAgg(gSlot, localSim, gWeight, origin, isDirectAnchor = false)
                    } else if (gWeight > prev.bestGraphWeight) {
                        prev.bestGraphWeight = gWeight
                    }
                }
            }
        }

        val sortedNeighbors = neighborsBySlot.values.sortedByDescending {
            it.bestSim + it.bestGraphWeight * GRAPH_NEIGHBOR_BONUS_SCALE
        }
        val combined = ArrayList<CatalogTargetArtist>(maxArtists)
        combined.addAll(level1Targets)
        for (cand in sortedNeighbors) {
            if (combined.size >= maxArtists) break
            if (cand.slot in usedSlots) continue
            val canonName = ArtistNameNormalizer.normalizeArtistMatchKey(map.displayName(cand.slot))
            if (isAliasOfSelected(cand.slot, canonName, selectedAliases, map)) continue
            usedSlots.add(cand.slot)
            selectedAliases.add(cand.slot to canonName)
            combined.add(makeTarget(map, cand.slot, cand.bestOrigin, cand.bestSim, isDirectAnchor = false))
        }
        return SelectedArtistsPlan(combined, anchorOriginKeys, emptyList())
    }

    private fun selectLockedOrTrackTargets(
        map: ArtistVectorMap,
        repulsionRing: SessionRepulsionRing,
        sessionMood: OurWaveSessionSnapshot,
        profile: OurWaveTasteProfile,
        mode: OurWaveMode,
        anchorTrack: FullTrackInfo?,
        excludeConfirmedAi: Boolean,
        similarityGraph: ArtistSimilarityGraph,
        preferYandexIds: Boolean,
        maxArtists: Int,
        tasteVector: FloatArray,
        tasteVectorEpoch: Int,
        isSlotBlocked: (Int, Boolean) -> Boolean,
        random: Random,
    ): SelectedArtistsPlan? {
        val anchors = if (mode == OurWaveMode.TRACK) {
            (listOfNotNull(anchorTrack) + sessionMood.positiveAnchors).distinctBy { it.id }.take(3)
        } else {
            sessionMood.positiveAnchors.ifEmpty { sessionMood.softAttentionAnchors.take(2) }.take(3)
        }
        val anchorSlots = LinkedHashSet<Int>()
        val anchorFamilies = HashSet<Int>()
        val anchorYears = ArrayList<Int>()
        val (soloAnchors, collabAnchors) = anchors.partition { it.artists.size <= 1 }
        for (anc in soloAnchors + collabAnchors) {
            val slot = map.resolveAnchorSlotForSession(
                artists = anc.artists,
                fallbackArtistName = anc.artists.firstOrNull()?.name.orEmpty(),
                referenceFamilies = anchorFamilies,
            )
            if (slot < 0) continue
            anchorSlots.add(slot)
            val fam = map.familyId(slot)
            if (fam > 0) anchorFamilies.add(fam)
            val yr = anc.albums.firstOrNull()?.year?.takeIf { it in 1900..2150 }
                ?: map.canonicalYear(slot).takeIf { it > 0 }
            if (yr != null) anchorYears.add(yr)
        }
        if (anchorSlots.isEmpty()) return null

        val anchorOriginKeys = LinkedHashSet<String>(anchorSlots.size)
        val bySlot = LinkedHashMap<Int, CandidateAgg>()
        for (aSlot in anchorSlots) {
            val origin = "anchor:$aSlot"
            anchorOriginKeys.add(origin)
            if (mode != OurWaveMode.DISCOVER && !isSlotBlocked(aSlot, true)) {
                bySlot[aSlot] = CandidateAgg(aSlot, DIRECT_ANCHOR_SCORE, 0f, origin, isDirectAnchor = true)
            }
            val neighbors = map.topKLocalNeighborsOfSlot(aSlot, k = 40, excludeConfirmedAi = excludeConfirmedAi)
            for (nbr in neighbors) {
                if (nbr.score < MIN_NEIGHBOR_LOCAL_SIM) continue
                if (nbr.score < ArtistVectorMap.LOCAL_TWIN_THRESHOLD &&
                    hasHardFamilyConflict(map.familyId(nbr.slot), anchorFamilies)
                ) {
                    continue
                }
                if (isSlotBlocked(nbr.slot, false)) continue
                val prev = bySlot[nbr.slot]
                if (prev == null || nbr.score > prev.bestSim) {
                    bySlot[nbr.slot] = CandidateAgg(
                        slot = nbr.slot,
                        bestSim = nbr.score,
                        bestGraphWeight = prev?.bestGraphWeight ?: 0f,
                        bestOrigin = origin,
                        isDirectAnchor = false,
                    )
                }
            }
            if (!similarityGraph.isEmpty()) {
                collectLockedGraphNeighbors(
                    aSlot = aSlot,
                    origin = origin,
                    map = map,
                    anchorFamilies = anchorFamilies,
                    similarityGraph = similarityGraph,
                    isSlotBlocked = isSlotBlocked,
                    bySlot = bySlot,
                )
            }
        }

        val ranked = bySlot.values
            .map { agg ->
                val famBonus = if (anchorFamilies.isNotEmpty() && map.familyId(agg.slot) in anchorFamilies) 0.06f else 0f
                val yr = map.canonicalYear(agg.slot)
                val eraBonus = if (yr > 0 && anchorYears.isNotEmpty()) {
                    val minDiff = anchorYears.minOf { abs(it - yr) }
                    (1f - minDiff / 15f).coerceIn(0f, 1f) * 0.04f
                } else {
                    0f
                }
                val ymBonus = if (preferYandexIds && map.ymArtistId(agg.slot) > 0L) 0.04f else 0f
                val graphBonus = agg.bestGraphWeight * GRAPH_NEIGHBOR_BONUS_SCALE
                val displayName = map.displayName(agg.slot)
                val matchKey = ArtistNameNormalizer.normalizeArtistMatchKey(displayName)
                val tasteKey = normalizeTrackTastePart(displayName)
                val affinityBonus = if (mode == OurWaveMode.DISCOVER) {
                    0f
                } else {
                    val rawW = profile.artistWeights[tasteKey] ?: 0f
                    (tanh((rawW / 3.0).toDouble()).toFloat() * 0.14f).coerceIn(-0.18f, 0.14f)
                }
                val suspectPenalty = if (map.aiLevel(agg.slot) == 1 && (profile.artistWeights[tasteKey] ?: 0f) <= 0.35f) {
                    0.15f
                } else {
                    0f
                }
                val subRep = repulsionRing.evaluate(map, TrackSlotMatch(agg.slot), matchKey).subgenreRamp
                val tasteDirBonus = if (
                    !agg.isDirectAnchor &&
                    tasteVector.size == ArtistVectorMap.DIM &&
                    tasteVectorEpoch == map.basisEpoch
                ) {
                    val slotVec = map.decodeVector(agg.slot)
                    if (slotVec != null) {
                        var dot = 0f
                        for (i in 0 until ArtistVectorMap.DIM) dot += tasteVector[i] * slotVec[i]
                        (dot * 0.20f).coerceIn(-0.20f, 0.20f)
                    } else {
                        0f
                    }
                } else {
                    0f
                }
                val score = agg.bestSim + graphBonus + famBonus + eraBonus + ymBonus + affinityBonus + tasteDirBonus -
                    suspectPenalty - subRep * 0.35f + random.nextFloat() * 0.06f
                agg to score
            }
            .sortedWith(
                compareByDescending<Pair<CandidateAgg, Float>> { it.first.isDirectAnchor }
                    .thenByDescending { it.second }
            )
            .map { it.first }

        val targets = ArrayList<CatalogTargetArtist>(maxArtists)
        val selectedAliases = ArrayList<Pair<Int, String>>(maxArtists)
        for (agg in ranked) {
            if (targets.size >= maxArtists) break
            val canon = normalizeGraphArtist(map.displayName(agg.slot))
            if (isAliasOfSelected(agg.slot, canon, selectedAliases, map)) continue
            selectedAliases.add(agg.slot to canon)
            targets.add(makeTarget(map, agg.slot, agg.bestOrigin, agg.bestSim, agg.isDirectAnchor))
        }
        return SelectedArtistsPlan(
            targets = targets,
            anchorOriginSeedKeys = anchorOriginKeys,
            exploredClusterKeys = emptyList(),
        )
    }

    private fun collectLockedGraphNeighbors(
        aSlot: Int,
        origin: String,
        map: ArtistVectorMap,
        anchorFamilies: Set<Int>,
        similarityGraph: ArtistSimilarityGraph,
        isSlotBlocked: (Int, Boolean) -> Boolean,
        bySlot: MutableMap<Int, CandidateAgg>,
    ) {
        val anchorName = map.displayName(aSlot)
        val graphNeighbors = similarityGraph.topSimilarArtists(
            artist = anchorName,
            limit = 16,
            minWeight = GRAPH_NEIGHBOR_MIN_WEIGHT,
        )
        for (nbrName in graphNeighbors) {
            val gWeight = similarityGraph.directSimilarity(anchorName, nbrName)
            if (gWeight < GRAPH_NEIGHBOR_MIN_WEIGHT) continue
            val gSlot = map.findSlotByName(nbrName)
            if (gSlot < 0 || gSlot == aSlot || isSlotBlocked(gSlot, false)) continue
            val vecSim = map.localSimilarityToAnchor(gSlot, aSlot)
            val gFam = map.familyId(gSlot)
            val famConflict = gFam > 0 && anchorFamilies.isNotEmpty() && gFam !in anchorFamilies
            val sameFam = gFam > 0 && anchorFamilies.isNotEmpty() && gFam in anchorFamilies
            if (vecSim < ArtistVectorMap.LOCAL_TWIN_THRESHOLD && hasHardFamilyConflict(gFam, anchorFamilies)) continue
            // Prevent noisy co-occurrence edges from bypassing macro-family conflicts without close proximity.
            if (famConflict && vecSim < ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD) continue
            val passesGraphGate = vecSim >= MIN_NEIGHBOR_LOCAL_SIM ||
                (sameFam && vecSim >= MIN_SAME_FAMILY_GRAPH_LOCAL_SIM) ||
                (!famConflict && gWeight >= GRAPH_NEIGHBOR_STANDALONE_WEIGHT && vecSim >= MIN_SAME_FAMILY_GRAPH_LOCAL_SIM)
            if (!passesGraphGate) continue
            val prev = bySlot[gSlot]
            if (prev == null) {
                bySlot[gSlot] = CandidateAgg(gSlot, vecSim, gWeight, origin, isDirectAnchor = false)
            } else {
                if (gWeight > prev.bestGraphWeight) prev.bestGraphWeight = gWeight
                if (vecSim > prev.bestSim) {
                    prev.bestSim = vecSim
                    prev.bestOrigin = origin
                }
            }
        }
    }

    private fun selectExploreTargets(
        map: ArtistVectorMap,
        clusters: TasteClusterSnapshot,
        sessionMood: OurWaveSessionSnapshot,
        mode: OurWaveMode,
        seedTracks: List<FullTrackInfo>,
        excludeConfirmedAi: Boolean,
        preferYandexIds: Boolean,
        maxArtists: Int,
        isSlotBlocked: (Int, Boolean) -> Boolean,
        random: Random,
    ): SelectedArtistsPlan {
        // Key rotation and rejection by stable medoidSlot rather than list index so rebuilds never renumber history.
        val rejectedMedoidSlots = sessionMood.rejectedSeedIds.mapNotNullTo(HashSet(), ::parseMedoidSlotKey)
        val triedMedoidSlots = sessionMood.triedExploreClusters.mapNotNullTo(HashSet(), ::parseMedoidSlotKey)
        val targetClusterCount = minOf(3, clusters.clusters.size)
        val pickedClusters = ArrayList<TasteCluster>(targetClusterCount)
        val pickedMedoidSlots = HashSet<Int>(targetClusterCount)
        val pickedFamilies = HashSet<Int>(targetClusterCount)
        val unvisitedExcluded = HashSet<Int>(rejectedMedoidSlots.size + triedMedoidSlots.size).apply {
            addAll(rejectedMedoidSlots)
            addAll(triedMedoidSlots)
        }
        val cooledAndPickedFamilies = HashSet<Int>(sessionMood.cooledFamilies.size + targetClusterCount).apply {
            addAll(sessionMood.cooledFamilies)
        }
        var primaryPropensity = 1.0f

        fun tryPick(excludedMedoids: Set<Int>, excludedFamilies: Set<Int>, coreOnly: Boolean): ThompsonClusterPick? =
            MicroAiCrdt.sampleExploreCluster(
                clusters = clusters.clusters,
                excludedMedoidSlots = excludedMedoids,
                excludedFamilies = excludedFamilies,
                coreOnly = coreOnly,
                random = random,
            )

        repeat(targetClusterCount) { slotIdx ->
            val preferCore = slotIdx < 2
            val relaxedExcluded = HashSet<Int>(rejectedMedoidSlots).apply { addAll(pickedMedoidSlots) }
            val pick = (if (preferCore) tryPick(unvisitedExcluded, cooledAndPickedFamilies, coreOnly = true) else null)
                ?: tryPick(unvisitedExcluded, cooledAndPickedFamilies, coreOnly = false)
                ?: tryPick(unvisitedExcluded, pickedFamilies, coreOnly = false)
                ?: tryPick(unvisitedExcluded, sessionMood.cooledFamilies, coreOnly = false)
                ?: tryPick(unvisitedExcluded, emptySet(), coreOnly = false)
                ?: (if (preferCore) tryPick(relaxedExcluded, cooledAndPickedFamilies, coreOnly = true) else null)
                ?: tryPick(relaxedExcluded, cooledAndPickedFamilies, coreOnly = false)
                ?: tryPick(relaxedExcluded, pickedFamilies, coreOnly = false)
                ?: tryPick(relaxedExcluded, sessionMood.cooledFamilies, coreOnly = false)
                ?: tryPick(pickedMedoidSlots, pickedFamilies, coreOnly = false)
                ?: tryPick(pickedMedoidSlots, emptySet(), coreOnly = false)
                ?: return@repeat
            if (slotIdx == 0) primaryPropensity = pick.propensity
            pickedClusters.add(pick.cluster)
            pickedMedoidSlots.add(pick.cluster.medoidSlot)
            unvisitedExcluded.add(pick.cluster.medoidSlot)
            if (pick.cluster.familyId > 0) {
                pickedFamilies.add(pick.cluster.familyId)
                cooledAndPickedFamilies.add(pick.cluster.familyId)
            }
        }

        val perClusterBuckets = ArrayList<List<CatalogTargetArtist>>()
        val usedSlots = HashSet<Int>()
        val exploreSelectedAliases = ArrayList<Pair<Int, String>>(maxArtists)
        for (cluster in pickedClusters) {
            val origin = clusterOriginKey(cluster.medoidSlot)
            val bucket = ArrayList<CatalogTargetArtist>()
            if (mode != OurWaveMode.DISCOVER && !isSlotBlocked(cluster.medoidSlot, true)) {
                val medoidCanon = normalizeGraphArtist(map.displayName(cluster.medoidSlot))
                if (!isAliasOfSelected(cluster.medoidSlot, medoidCanon, exploreSelectedAliases, map) &&
                    usedSlots.add(cluster.medoidSlot)
                ) {
                    exploreSelectedAliases.add(cluster.medoidSlot to medoidCanon)
                    bucket.add(makeTarget(map, cluster.medoidSlot, origin, 1.0f, isDirectAnchor = true))
                }
            }
            if (mode != OurWaveMode.DISCOVER && bucket.size < 4) {
                for (anchorSlot in cluster.anchorSlots) {
                    if (anchorSlot == cluster.medoidSlot || anchorSlot in usedSlots || isSlotBlocked(anchorSlot, false)) continue
                    val ancCanon = normalizeGraphArtist(map.displayName(anchorSlot))
                    if (isAliasOfSelected(anchorSlot, ancCanon, exploreSelectedAliases, map)) continue
                    if (usedSlots.add(anchorSlot)) {
                        exploreSelectedAliases.add(anchorSlot to ancCanon)
                        val sim = map.localSimilarityToAnchor(anchorSlot, cluster.medoidSlot)
                        bucket.add(makeTarget(map, anchorSlot, origin, sim, isDirectAnchor = true))
                        break
                    }
                }
            }
            val neighbors = map.topKLocalNeighborsOfSlot(cluster.medoidSlot, k = 36, excludeConfirmedAi = excludeConfirmedAi)
                .filter { nbr ->
                    nbr.score >= MIN_NEIGHBOR_LOCAL_SIM &&
                        nbr.slot !in usedSlots &&
                        !isSlotBlocked(nbr.slot, false) &&
                        (mode != OurWaveMode.DISCOVER || nbr.score <= 0.88f)
                }
                .map { nbr ->
                    val ymBonus = if (preferYandexIds && map.ymArtistId(nbr.slot) > 0L) 0.05f else 0f
                    nbr to (nbr.score + ymBonus + random.nextFloat() * 0.14f)
                }
                .sortedByDescending { it.second }
                .map { it.first }
            for (nbr in neighbors) {
                if (bucket.size >= 4) break
                val nbrCanon = normalizeGraphArtist(map.displayName(nbr.slot))
                if (isAliasOfSelected(nbr.slot, nbrCanon, exploreSelectedAliases, map)) continue
                if (usedSlots.add(nbr.slot)) {
                    exploreSelectedAliases.add(nbr.slot to nbrCanon)
                    bucket.add(makeTarget(map, nbr.slot, origin, nbr.score, isDirectAnchor = false))
                }
            }
            if (bucket.isNotEmpty()) {
                perClusterBuckets.add(bucket)
            }
        }

        val interleaved = ArrayList<CatalogTargetArtist>(maxArtists)
        if (perClusterBuckets.isNotEmpty()) {
            var depth = 0
            while (interleaved.size < maxArtists) {
                var added = false
                for (bucket in perClusterBuckets) {
                    if (depth < bucket.size && interleaved.size < maxArtists) {
                        interleaved.add(bucket[depth])
                        added = true
                    }
                }
                if (!added) break
                depth++
            }
        }

        if (interleaved.size < 3 && seedTracks.isNotEmpty()) {
            for (seed in seedTracks.take(3)) {
                val slot = map.resolveTrackSlots(seed.artists, seed.artists.firstOrNull()?.name.orEmpty())?.primarySlot
                    ?: continue
                val origin = "seed_slot:$slot"
                if (mode != OurWaveMode.DISCOVER && !isSlotBlocked(slot, false) && usedSlots.add(slot)) {
                    interleaved.add(makeTarget(map, slot, origin, 1.0f, isDirectAnchor = true))
                }
                val nbrs = map.topKLocalNeighborsOfSlot(slot, k = 20, excludeConfirmedAi = excludeConfirmedAi)
                for (nbr in nbrs) {
                    if (interleaved.size >= maxArtists) break
                    if (nbr.score < MIN_NEIGHBOR_LOCAL_SIM || nbr.slot in usedSlots || isSlotBlocked(nbr.slot, false)) continue
                    if (usedSlots.add(nbr.slot)) {
                        interleaved.add(makeTarget(map, nbr.slot, origin, nbr.score, isDirectAnchor = false))
                    }
                }
            }
        }

        return SelectedArtistsPlan(
            targets = interleaved.take(maxArtists),
            anchorOriginSeedKeys = emptySet(),
            exploredClusterKeys = pickedClusters.map { clusterOriginKey(it.medoidSlot) },
            thompsonPropensity = primaryPropensity,
        )
    }

    private fun collectProtectedArtists(
        map: ArtistVectorMap,
        sessionMood: OurWaveSessionSnapshot,
        profile: OurWaveTasteProfile,
    ): Pair<Set<Int>, Set<String>> {
        val protectedSlots = HashSet<Int>()
        val protectedKeys = HashSet<String>()
        val (initSolo, initCollab) = sessionMood.positiveAnchors.partition { it.artists.size <= 1 }
        val initFams = HashSet<Int>()
        for (anc in initSolo + initCollab) {
            val rawName = anc.artists.firstOrNull()?.name.orEmpty()
            val matchKey = ArtistNameNormalizer.normalizeArtistMatchKey(rawName)
            if (matchKey.isNotEmpty()) protectedKeys.add(matchKey)
            val slot = map.resolveAnchorSlotForSession(anc.artists, rawName, initFams)
            if (slot >= 0) {
                protectedSlots.add(slot)
                val fam = map.familyId(slot)
                if (fam > 0) initFams.add(fam)
            }
        }
        for ((artistTaste, weight) in profile.artistWeights) {
            if (weight > 0.35f) {
                val mk = ArtistNameNormalizer.normalizeArtistMatchKey(artistTaste)
                if (mk.isNotEmpty()) protectedKeys.add(mk)
            }
        }
        return protectedSlots to protectedKeys
    }

    private fun isTargetSlotBlocked(
        slot: Int,
        allowRecentAnchor: Boolean,
        map: ArtistVectorMap,
        excludeConfirmedAi: Boolean,
        requireYandexId: Boolean,
        hiddenKeys: Set<String>,
        cooledTaste: Set<String>,
        profile: OurWaveTasteProfile,
        sessionMood: OurWaveSessionSnapshot,
        mode: OurWaveMode,
        veryRecentTaste: Set<String>,
        recentCooldownTaste: Set<String>,
        protectedSlots: Set<Int>,
        protectedKeys: Set<String>,
        repulsionRing: SessionRepulsionRing,
        dislikedSlotSet: Set<Int>,
        dislikedSlots: IntArray,
    ): Boolean {
        if (slot < 0 || slot >= map.artistCount) return true
        if (excludeConfirmedAi && map.aiLevel(slot) >= 2) return true
        if (requireYandexId && map.ymArtistId(slot) <= 0L) return true
        val display = map.displayName(slot)
        if (display.isBlank()) return true
        if (!allowRecentAnchor && OurWaveRanker.isLowQualityArtistName(display)) return true
        val matchKey = ArtistNameNormalizer.normalizeArtistMatchKey(display)
        val tasteKey = normalizeTrackTastePart(display)
        if (matchKey in hiddenKeys || tasteKey in cooledTaste || tasteKey in profile.highSkipArtists) return true
        val skipRecentForLockedAnchor = allowRecentAnchor &&
            sessionMood.phase != WaveMoodPhase.EXPLORING &&
            mode == OurWaveMode.PERSONAL
        if (!skipRecentForLockedAnchor) {
            if (allowRecentAnchor) {
                if (tasteKey in veryRecentTaste) return true
            } else {
                if (tasteKey in recentCooldownTaste) return true
            }
        }
        if (mode == OurWaveMode.DISCOVER && (profile.artistWeights[tasteKey] ?: 0f) > 0.35f) return true
        val isProtected = slot in protectedSlots || matchKey in protectedKeys || (profile.artistWeights[tasteKey] ?: 0f) > 0.35f
        val rep = repulsionRing.evaluate(
            map = map,
            candSlots = TrackSlotMatch(slot),
            candArtistKey = matchKey,
            protectedSlots = if (isProtected) setOf(slot) else emptySet(),
            protectedArtistKeys = if (isProtected) setOf(matchKey) else emptySet(),
        )
        if (rep.twinHit > 0f) return true
        if (slot in dislikedSlotSet) return true
        if (!isProtected) {
            for (dSlot in dislikedSlots) {
                if (map.localSimilarityToAnchor(slot, dSlot) >= ArtistVectorMap.LOCAL_TWIN_THRESHOLD) return true
            }
        }
        return false
    }

    private fun isAliasOfSelected(
        slot: Int,
        canonicalName: String,
        selectedAliases: List<Pair<Int, String>>,
        map: ArtistVectorMap,
    ): Boolean {
        if (canonicalName.isEmpty()) return false
        for ((existingSlot, existingName) in selectedAliases) {
            if (existingName == canonicalName) return true
            val short = if (existingName.length <= canonicalName.length) existingName else canonicalName
            val long = if (existingName.length <= canonicalName.length) canonicalName else existingName
            if (short.length >= 4 &&
                (long.startsWith("$short ") || long.endsWith(" $short")) &&
                map.localSimilarityToAnchor(slot, existingSlot) >= MIN_ALIAS_DEDUP_LOCAL_SIM
            ) {
                return true
            }
        }
        return false
    }

    private fun makeTarget(
        map: ArtistVectorMap,
        slot: Int,
        originSeed: String,
        similarity: Float,
        isDirectAnchor: Boolean,
    ): CatalogTargetArtist {
        val display = map.displayName(slot)
        return CatalogTargetArtist(
            slot = slot,
            displayName = display,
            matchKey = ArtistNameNormalizer.normalizeArtistMatchKey(display),
            ymArtistId = map.ymArtistId(slot),
            originSeed = originSeed,
            similarity = similarity,
            isDirectAnchor = isDirectAnchor,
        )
    }
}
