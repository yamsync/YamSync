package io.github.audiz.wave.microai

import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.player.TrackPlayStatsView
import io.github.audiz.wave.ArtistSimilarityGraph
import io.github.audiz.wave.OurWaveMode
import io.github.audiz.wave.OurWaveRanker
import io.github.audiz.wave.OurWaveSessionSnapshot
import io.github.audiz.wave.OurWaveTasteProfile
import io.github.audiz.wave.WaveMoodPhase
import kotlin.math.sqrt
import kotlin.random.Random

internal data class OfflineDiskVectorIndex(
    val directSlotsByTrackId: Map<String, TrackSlotMatch>,
    val inducedProxySlotByArtistKey: Map<String, Int>,
) {
    fun resolveSlots(track: FullTrackInfo, map: ArtistVectorMap): TrackSlotMatch? {
        directSlotsByTrackId[track.id]?.let { return it }
        val raw = track.artists.firstOrNull()?.name.orEmpty()
        map.resolveTrackSlots(track.artists, raw)?.let { return it }
        val key = ArtistNameNormalizer.normalizeArtistMatchKey(raw)
        val proxy = inducedProxySlotByArtistKey[key]
        return if (proxy != null && proxy >= 0) TrackSlotMatch(proxy) else null
    }
}

internal data class OfflineWavePlan32d(
    val candidates: List<FullTrackInfo>,
    val originSeedsByTrackId: Map<String, String>,
    val anchorOriginSeedKeys: Set<String>,
    val dynamicMinArtistSpacing: Int,
    val effectiveClusters: TasteClusterSnapshot,
)

internal object OfflineWaveEngine32d {

    internal fun indexLocalLibrary(
        tracks: List<FullTrackInfo>,
        localPlaylists: List<LocalPlaylist>,
        map: ArtistVectorMap,
    ): OfflineDiskVectorIndex {
        val directSlots = HashMap<String, TrackSlotMatch>(tracks.size * 2)
        val artistKeyByPath = HashMap<String, String>(tracks.size * 2)
        val mappedSlotByArtistKey = HashMap<String, Int>()
        val oovArtistKeys = HashSet<String>()
        val folderGroups = HashMap<String, MutableList<String>>()

        for (track in tracks) {
            val rawArtist = track.artists.firstOrNull()?.name.orEmpty()
            val matchKey = ArtistNameNormalizer.normalizeArtistMatchKey(rawArtist)
            val pathKey = normalizedLocalPath(track.id)
            if (pathKey.isNotEmpty() && matchKey.isNotEmpty()) {
                artistKeyByPath[pathKey] = matchKey
                val parentDir = pathKey.substringBeforeLast('/', "")
                if (parentDir.isNotEmpty()) {
                    folderGroups.getOrPut(parentDir) { ArrayList() }.add(matchKey)
                }
            }
            val resolved = map.resolveTrackSlots(track.artists, rawArtist)
            if (resolved != null) {
                directSlots[track.id] = resolved
                if (matchKey.isNotEmpty() && matchKey !in mappedSlotByArtistKey) {
                    mappedSlotByArtistKey[matchKey] = resolved.primarySlot
                }
            } else if (matchKey.isNotEmpty()) {
                oovArtistKeys.add(matchKey)
            }
        }

        if (oovArtistKeys.isEmpty()) {
            return OfflineDiskVectorIndex(directSlots, emptyMap())
        }

        // Induce OOV local artists from co-occurring mapped artists in the same LocalPlaylist or folder.
        val coOccurringSlots = HashMap<String, MutableMap<Int, Int>>()
        fun linkGroup(artistKeys: List<String>, weight: Int) {
            if (artistKeys.size < 2) return
            val presentMapped = LinkedHashSet<Int>()
            val presentOov = LinkedHashSet<String>()
            for (k in artistKeys) {
                val sl = mappedSlotByArtistKey[k]
                if (sl != null) {
                    presentMapped.add(sl)
                } else if (k in oovArtistKeys) {
                    presentOov.add(k)
                }
            }
            if (presentMapped.isEmpty() || presentOov.isEmpty()) return
            for (oov in presentOov) {
                val counts = coOccurringSlots.getOrPut(oov) { HashMap() }
                for (sl in presentMapped) {
                    counts[sl] = (counts[sl] ?: 0) + weight
                }
            }
        }

        for (playlist in localPlaylists) {
            val groupKeys = playlist.trackPaths.mapNotNull { artistKeyByPath[normalizedLocalPath(it)] }
            linkGroup(groupKeys, weight = 3)
        }
        for (group in folderGroups.values) {
            // Skip flat root directories containing > 80 distinct artists (e.g. a generic Downloads folder).
            val distinctKeys = group.distinct()
            if (distinctKeys.size in 2..80) {
                linkGroup(distinctKeys, weight = 1)
            }
        }

        val inducedProxy = HashMap<String, Int>(coOccurringSlots.size)
        val accum = FloatArray(ArtistVectorMap.DIM)
        val scratch = FloatArray(ArtistVectorMap.DIM)
        for ((oovKey, slotWeights) in coOccurringSlots) {
            if (slotWeights.size == 1) {
                inducedProxy[oovKey] = slotWeights.keys.first()
                continue
            }
            accum.fill(0f)
            var totalW = 0f
            for ((sl, w) in slotWeights) {
                if (!map.decodeVectorInto(sl, scratch)) continue
                val fw = w.toFloat()
                for (i in 0 until ArtistVectorMap.DIM) accum[i] += scratch[i] * fw
                totalW += fw
            }
            if (totalW <= 0f) continue
            var normSq = 0f
            for (i in 0 until ArtistVectorMap.DIM) normSq += accum[i] * accum[i]
            if (normSq <= 1e-12f) continue
            val inv = 1f / sqrt(normSq)
            for (i in 0 until ArtistVectorMap.DIM) accum[i] *= inv
            // Pick the co-occurring mapped slot closest to the induced centroid (avoids full 60k scan per OOV artist).
            var bestSlot = -1
            var bestCos = Float.NEGATIVE_INFINITY
            for (sl in slotWeights.keys) {
                val c = map.cosineNormalized(accum, sl)
                if (c > bestCos) {
                    bestCos = c
                    bestSlot = sl
                }
            }
            if (bestSlot >= 0) {
                inducedProxy[oovKey] = bestSlot
            }
        }

        return OfflineDiskVectorIndex(directSlots, inducedProxy)
    }

    internal fun buildOfflinePlan(
        eligibleTracks: List<FullTrackInfo>,
        localPlaylists: List<LocalPlaylist>,
        map: ArtistVectorMap,
        clusters: TasteClusterSnapshot,
        sessionMood: OurWaveSessionSnapshot,
        repulsionRing: SessionRepulsionRing,
        random: Random = Random.Default,
    ): OfflineWavePlan32d {
        if (eligibleTracks.isEmpty()) {
            return OfflineWavePlan32d(
                candidates = emptyList(),
                originSeedsByTrackId = emptyMap(),
                anchorOriginSeedKeys = emptySet(),
                dynamicMinArtistSpacing = 1,
                effectiveClusters = clusters,
            )
        }

        val diskIndex = indexLocalLibrary(eligibleTracks, localPlaylists, map)
        val slotsByTrackId = HashMap<String, TrackSlotMatch>(eligibleTracks.size * 2)
        for (track in eligibleTracks) {
            diskIndex.resolveSlots(track, map)?.let { slotsByTrackId[track.id] = it }
        }

        // Synthesize supplementary disk-only clusters if TasteModelStore clusters cover < 2 clusters on disk.
        val diskBackedClusters = buildDiskBackedClusters(eligibleTracks, slotsByTrackId, map, clusters)
        val effectiveSnapshot = clusters.copy(clusters = diskBackedClusters)

        val originByTrackId = HashMap<String, String>(eligibleTracks.size * 2)
        val anchorOriginKeys = HashSet<String>()

        if (sessionMood.phase == WaveMoodPhase.LOCKED && sessionMood.positiveAnchors.isNotEmpty()) {
            val anchorSlots = LinkedHashSet<Int>()
            val anchorFamilies = HashSet<Int>()
            for (anchor in sessionMood.positiveAnchors.take(3)) {
                val sl = diskIndex.resolveSlots(anchor, map)?.primarySlot ?: continue
                anchorSlots.add(sl)
                val fam = map.familyId(sl)
                if (fam > 0) anchorFamilies.add(fam)
                anchorOriginKeys.add("anchor:$sl")
            }

            if (anchorSlots.isNotEmpty()) {
                data class TrackAnchorSim(val track: FullTrackInfo, val bestSim: Float, val bestAnchorSlot: Int, val sameFamily: Boolean)
                val measured = eligibleTracks.map { track ->
                    val tSlots = slotsByTrackId[track.id]
                    var bestSim = 0f
                    var bestAnc = -1
                    if (tSlots != null) {
                        for (aSlot in anchorSlots) {
                            val s = map.trackToAnchorLocalSimilarity(tSlots, aSlot)
                            if (s > bestSim) {
                                bestSim = s
                                bestAnc = aSlot
                            }
                        }
                    }
                    val sameFam = tSlots != null && anchorFamilies.isNotEmpty() && map.familyId(tSlots.primarySlot) in anchorFamilies
                    TrackAnchorSim(track, bestSim, bestAnc, sameFam)
                }

                val totalUniqueArtists = countUniqueArtists(eligibleTracks)
                fun hasRichCone(subset: List<TrackAnchorSim>, minTracks: Int, desiredArtists: Int): Boolean {
                    if (subset.size < minTracks) return false
                    val requiredArtists = minOf(desiredArtists, totalUniqueArtists)
                    if (requiredArtists <= 1) return true
                    val artists = HashSet<String>(requiredArtists * 2)
                    for (item in subset) {
                        val artist = normalizeTrackTastePart(item.track.artists.firstOrNull()?.name.orEmpty())
                        if (artist.isNotEmpty() && artists.add(artist) && artists.size >= requiredArtists) {
                            return true
                        }
                    }
                    return false
                }

                // Require both track count and artist variety so a single well-represented anchor cannot collapse the pool.
                val tier1 = measured.filter { it.bestSim >= 0.25f }
                val coneTracks = if (hasRichCone(tier1, minTracks = 10, desiredArtists = 4)) {
                    tier1
                } else {
                    val tier2 = measured.filter { it.bestSim >= ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD }
                    if (hasRichCone(tier2, minTracks = 8, desiredArtists = 3)) {
                        tier2
                    } else {
                        val tier3 = measured.filter { it.bestSim >= 0.06f || it.sameFamily }
                        if (hasRichCone(tier3, minTracks = 6, desiredArtists = 2)) tier3 else measured
                    }
                }
                for (item in coneTracks) {
                    if (item.bestAnchorSlot >= 0 && item.bestSim >= ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD) {
                        originByTrackId[normalizeCanonicalTrackId(item.track.id)] = "anchor:${item.bestAnchorSlot}"
                    }
                }
                val finalCandidates = capLargeCandidatePool(coneTracks.map { it.track }, random)
                val uniqueArtists = countUniqueArtists(finalCandidates)
                return OfflineWavePlan32d(
                    candidates = finalCandidates,
                    originSeedsByTrackId = originByTrackId,
                    anchorOriginSeedKeys = anchorOriginKeys,
                    dynamicMinArtistSpacing = minOf(6, maxOf(1, uniqueArtists - 1)),
                    effectiveClusters = effectiveSnapshot,
                )
            }
        }

        if (diskBackedClusters.isNotEmpty()) {
            val rejectedIndices = HashSet<Int>()
            for (rej in sessionMood.rejectedSeedIds) {
                if (rej.startsWith("offline_cluster:")) {
                    rej.removePrefix("offline_cluster:").substringBefore(':').toIntOrNull()?.let { rejectedIndices.add(it) }
                }
            }
            val pickedClusters = ArrayList<TasteCluster>(3)
            val excluded = HashSet<Int>(rejectedIndices)
            repeat(minOf(3, diskBackedClusters.size)) {
                val pick = MicroAiCrdt.sampleExploreCluster(
                    clusters = diskBackedClusters,
                    excludedClusterIndices = excluded,
                    random = random,
                ) ?: return@repeat
                pickedClusters.add(pick.cluster)
                excluded.add(pick.cluster.index)
            }
            if (pickedClusters.isEmpty()) {
                val relaxed = HashSet<Int>()
                repeat(minOf(3, diskBackedClusters.size)) {
                    val pick = MicroAiCrdt.sampleExploreCluster(
                        clusters = diskBackedClusters,
                        excludedClusterIndices = relaxed,
                        random = random,
                    ) ?: return@repeat
                    pickedClusters.add(pick.cluster)
                    relaxed.add(pick.cluster.index)
                }
            }

            val clusterTracks = ArrayList<FullTrackInfo>()
            for (track in eligibleTracks) {
                val tSlots = slotsByTrackId[track.id] ?: continue
                val key = ArtistNameNormalizer.normalizeArtistMatchKey(track.artists.firstOrNull()?.name.orEmpty())
                if (repulsionRing.evaluate(map, tSlots, key).twinHit > 0f) continue
                var bestCluster: TasteCluster? = null
                var bestSim = 0f
                for (c in pickedClusters) {
                    val s = map.trackToAnchorLocalSimilarity(tSlots, c.medoidSlot)
                    if (s > bestSim) {
                        bestSim = s
                        bestCluster = c
                    }
                }
                if (bestCluster != null && bestSim >= 0.12f) {
                    originByTrackId[normalizeCanonicalTrackId(track.id)] =
                        "offline_cluster:${bestCluster.index}:${bestCluster.medoidSlot}"
                    clusterTracks.add(track)
                }
            }
            val totalUniqueArtists = countUniqueArtists(eligibleTracks)
            val minClusterArtists = minOf(3, totalUniqueArtists)
            val rawCandidates = if (
                clusterTracks.size >= 8 &&
                (minClusterArtists <= 1 || countUniqueArtists(clusterTracks) >= minClusterArtists)
            ) {
                clusterTracks
            } else {
                eligibleTracks
            }
            val finalCandidates = capLargeCandidatePool(rawCandidates, random)
            val uniqueArtists = countUniqueArtists(finalCandidates)
            return OfflineWavePlan32d(
                candidates = finalCandidates,
                originSeedsByTrackId = originByTrackId,
                anchorOriginSeedKeys = emptySet(),
                dynamicMinArtistSpacing = minOf(6, maxOf(1, uniqueArtists - 1)),
                effectiveClusters = effectiveSnapshot,
            )
        }

        val cappedEligible = capLargeCandidatePool(eligibleTracks, random)
        val uniqueArtists = countUniqueArtists(cappedEligible)
        return OfflineWavePlan32d(
            candidates = cappedEligible,
            originSeedsByTrackId = emptyMap(),
            anchorOriginSeedKeys = emptySet(),
            dynamicMinArtistSpacing = minOf(6, maxOf(1, uniqueArtists - 1)),
            effectiveClusters = effectiveSnapshot,
        )
    }

    internal const val MAX_RANKING_POOL_SIZE: Int = 2_400
    private const val MIN_PER_ARTIST_BUDGET: Int = 8

    internal fun capLargeCandidatePool(
        candidates: List<FullTrackInfo>,
        random: Random = Random.Default,
        maxPoolSize: Int = MAX_RANKING_POOL_SIZE,
    ): List<FullTrackInfo> {
        if (candidates.size <= maxPoolSize) return candidates
        val byArtist = LinkedHashMap<String, MutableList<FullTrackInfo>>()
        for (track in candidates) {
            val key = normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty())
            byArtist.getOrPut(key) { ArrayList() }.add(track)
        }
        val artistCount = byArtist.size.coerceAtLeast(1)
        val perArtistBudget = maxOf(MIN_PER_ARTIST_BUDGET, (maxPoolSize + artistCount - 1) / artistCount)
        val sampledBuckets = ArrayList<List<FullTrackInfo>>(artistCount)
        for (bucket in byArtist.values) {
            if (bucket.size <= perArtistBudget) {
                sampledBuckets.add(bucket)
            } else {
                val picked = ArrayList<FullTrackInfo>(perArtistBudget)
                val used = HashSet<Int>(perArtistBudget * 2)
                while (picked.size < perArtistBudget) {
                    val idx = random.nextInt(bucket.size)
                    if (used.add(idx)) picked.add(bucket[idx])
                }
                sampledBuckets.add(picked)
            }
        }
        sampledBuckets.shuffle(random)
        val out = ArrayList<FullTrackInfo>(maxPoolSize)
        var layer = 0
        while (out.size < maxPoolSize) {
            var addedInLayer = false
            for (bucket in sampledBuckets) {
                if (layer < bucket.size) {
                    out.add(bucket[layer])
                    addedInLayer = true
                    if (out.size >= maxPoolSize) break
                }
            }
            if (!addedInLayer) break
            layer++
        }
        return out
    }

    private fun buildDiskBackedClusters(
        eligibleTracks: List<FullTrackInfo>,
        slotsByTrackId: Map<String, TrackSlotMatch>,
        map: ArtistVectorMap,
        baseSnapshot: TasteClusterSnapshot,
    ): List<TasteCluster> {
        val result = ArrayList<TasteCluster>(MicroAiCrdt.MAX_CLUSTERS)
        val usedMedoids = HashSet<Int>()

        // 1. Keep TasteModelStore clusters that actually have >= 2 tracks on disk.
        for (c in baseSnapshot.clusters) {
            var count = 0
            for (track in eligibleTracks) {
                val sl = slotsByTrackId[track.id] ?: continue
                if (map.trackToAnchorLocalSimilarity(sl, c.medoidSlot) >= ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD) {
                    count++
                    if (count >= 2) break
                }
            }
            if (count >= 2) {
                result.add(c.copy(index = result.size))
                usedMedoids.add(c.medoidSlot)
            }
        }

        // 2. If < 4 clusters on disk, greedily add distinct medoids directly from the disk library.
        if (result.size < 4) {
            val slotCounts = HashMap<Int, Int>()
            for (sl in slotsByTrackId.values) {
                slotCounts[sl.primarySlot] = (slotCounts[sl.primarySlot] ?: 0) + 1
            }
            val sortedSlots = slotCounts.entries.sortedByDescending { it.value }
            for ((slot, cnt) in sortedSlots) {
                if (result.size >= MicroAiCrdt.MAX_CLUSTERS) break
                if (cnt < 2 && result.size >= 2) break
                if (slot in usedMedoids) continue
                val tooClose = result.any { existing ->
                    map.localSimilarityToAnchor(slot, existing.medoidSlot) >= ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD
                }
                if (tooClose) continue
                usedMedoids.add(slot)
                result.add(
                    TasteCluster(
                        index = result.size,
                        medoidSlot = slot,
                        anchorSlots = intArrayOf(slot),
                        label = map.displayName(slot),
                        weight = cnt.toFloat(),
                        alpha = 1f + minOf(cnt, 5) * 0.3f,
                        beta = 1f,
                        hourHist = FloatArray(MicroAiCrdt.HOUR_HIST_BUCKETS),
                    )
                )
            }
        }
        return result
    }

    private fun countUniqueArtists(tracks: List<FullTrackInfo>): Int {
        val set = HashSet<String>(tracks.size)
        for (t in tracks) {
            val a = normalizeTrackTastePart(t.artists.firstOrNull()?.name.orEmpty())
            if (a.isNotEmpty()) set.add(a)
        }
        return set.size
    }

    private fun normalizedLocalPath(idOrPath: String): String =
        idOrPath.removePrefix("local:").replace('\\', '/').trim().lowercase()
}
